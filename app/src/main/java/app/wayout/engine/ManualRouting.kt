// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Manual bypass list, the core half. Pure parsing and JSON
 * construction: no preferences, no logging, no dialing.
 * Engine owns the stored text, CoreManager reads it at every
 * serving build (so an exit switch, a reconnect and a fallback
 * rebuild all see the current list, and an edit beside a live
 * session applies at the next serving rebuild, never by polling),
 * and DnsConfig scopes its FakeDNS and domestic localhost
 * resolution to the parsed domains. There is no manual DNS:
 * the user-chosen DNS feature was removed completely on
 * 2026-12-26 (DnsConfig class doc).
 *
 * Rule shapes are Xray's founded ones, the same RoutingRules
 * already rides: domain rules domain:/full:/keyword:/regexp:/
 * geosite:, ip rules geoip: and CIDR.
 *
 * Named limits, stated once here:
 * - A domain entry matches only when the core sees a name: TLS,
 *   HTTP or QUIC sniffing, or a fakedns address it handed out.
 *   A destination dialed by bare IP with no SNI (sniffing
 *   failure, encrypted ClientHello, a literal-IP URL) cannot
 *   match a domain entry and chains; an ip/CIDR entry is the
 *   road for those. QUIC sniffing is on (CoreManager
 *   destOverride), so a QUIC SNI matches like a TLS one.
 * - Manual direct rides only while the serving core runs, the
 *   same as the preset. With the kill switch holding the TUN
 *   and the core stopped, manual destinations are held with
 *   everything else, never leaked direct; with the core
 *   running, a manual destination goes direct by the user's
 *   explicit order, kill switch or not.
 * - Every manual rule names the internal socks inbound only, so
 *   a LAN guest never takes a manual direct road, private and
 *   reserved manual entries included; guests chain or are
 *   blocked by the LAN guard exactly as before.
 * - Per-app split sits outside the core: an app excluded from
 *   the TUN never reaches these rules and is direct by the
 *   split choice alone; an app inside the TUN gets manual
 *   bypass like any internal traffic.
 * - Candidate testing, speedtest, subscription and saved-config
 *   roads never read this list: it shapes the serving config
 *   only, so a manual entry can never make a dead exit look
 *   alive or change which exit is picked.
 * - Non-ASCII names are refused with reason "idn": the punycode
 *   xn-- spelling is the accepted form, never a silent
 *   conversion the user cannot see.
 */
// File map: bypass parser, rule and DNS-scope builders,
// host/IP/CIDR validation at the end.
object ManualRouting {

    /** Valid unique bypass entries kept; further valid lines are invalid with reason "limit", never silently dropped. */
    const val MAX_ENTRIES = 500


    // Input caps (manual cap): the stored text is re-parsed at
    // every serving build beside live traffic, so an oversized
    // paste must not make each rebuild scan, regexp-compile or
    // retain an unbounded invalid list. Text past the cap is
    // refused as one "limit" invalid entry naming the first
    // line past it; entries before it still parse, and nothing
    // past it is silently kept or silently dropped. 500 kept
    // entries at the longest accepted shape fit well inside.
    const val MAX_TEXT_CHARS = 65_536
    const val MAX_LINES = 2_000
    const val MAX_INVALID = 500

    private const val MAX_REGEXP_LENGTH = 256
    private const val MAX_KEYWORD_LENGTH = 253

    /** One refused line: 1-based line, the trimmed text as entered, and a stable reason code for the UI. */
    data class Invalid(val line: Int, val text: String, val reason: String)

    /**
     * A parsed bypass list. [domainRules] and [ipRules] hold
     * normalized Xray entries in entry order, deduped. [entries]
     * is the kept count (domain plus ip). [invalid] holds every
     * refused non-comment line, in line order.
     */
    data class Parsed(
        val domainRules: List<String>,
        val ipRules: List<String>,
        val invalid: List<Invalid>,
        val entries: Int,
        // Kept entries the user should see named before
        // they stand: broad scopes ("broad") and geo
        // categories this pure parser cannot prove exist
        // in the geo files ("geo-unknown"). Warnings ride
        // the same validation result as invalid lines, so
        // a surface that reads one can read both; the
        // entry itself still stands, user ordered.
        val warnings: List<Invalid> = emptyList(),
    )

    /**
     * Text bounded to [MAX_TEXT_CHARS]; the refused tail is one
     * "limit" invalid entry at its first line, so the UI can
     * name the cap instead of the tail vanishing. The invalid
     * text kept is itself capped: an invalid entry is UI text,
     * never a second copy of a huge paste.
     */
    private fun capText(text: String, invalid: InvalidCollector): String {
        if (text.length <= MAX_TEXT_CHARS) return text
        // Never keep a partial line: a truncated domain
        // can parse as a different valid entry the
        // user never wrote. The kept text ends at the last
        // complete line inside the cap, and the whole
        // refused tail, partial line included, is the one
        // "limit" entry.
        val head = text.substring(0, MAX_TEXT_CHARS)
        val kept = when {
            head.endsWith("\n") -> head
            text[MAX_TEXT_CHARS] == '\n' -> head + "\n"
            else -> head.substring(0, head.lastIndexOf('\n') + 1)
        }
        val lineNo = kept.count { it == '\n' } + 1
        val tailFirstLine = text.substring(kept.length)
            .substringBefore('\n').trim().take(253)
        invalid.add(Invalid(lineNo, tailFirstLine, "limit"))
        return kept
    }

    /**
     * Invalid list bounded at exactly [MAX_INVALID]: the
     * first entries stand detailed, and only when one more
     * arrives past a full list does the last detailed entry
     * give way to one "limit" summary naming the first
     * omitted line. Exactly at the cap nothing is replaced.
     */
    private class InvalidCollector {
        val list = ArrayList<Invalid>()
        private var summarized = false

        fun add(entry: Invalid) {
            val bounded = if (entry.text.length > 512) {
                entry.copy(text = entry.text.take(512))
            } else {
                entry
            }
            when {
                list.size < MAX_INVALID -> list.add(bounded)
                !summarized -> {
                    summarized = true
                    list[list.lastIndex] =
                        Invalid(bounded.line, bounded.text, "limit")
                }
                else -> Unit
            }
        }
    }

    private val DOMAIN_PREFIXES = setOf("domain", "full", "keyword", "regexp", "geosite", "sni")
    private val IP_PREFIXES = setOf("geoip", "ip", "cidr")

    /**
     * Parse the bypass text, one entry per line. Blank lines and
     * lines starting with # are ignored. Accepted: a bare domain
     * or SNI hostname (suffix match, domain:), a pasted http(s)
     * URL, a host with port or path, a *. wildcard host, a bare
     * IPv4/IPv6 address, a CIDR, and the prefixed Xray shapes
     * domain:/full:/keyword:/regexp:/geosite:/geoip:/ip:/cidr:/
     * sni: (sni: is domain:). Everything else is invalid with a
     * reason code, never dropped quietly.
     */
    fun parse(text: String): Parsed {
        val domains = LinkedHashSet<String>()
        val ips = LinkedHashSet<String>()
        val invalid = InvalidCollector()
        val warnings = InvalidCollector()
        val capped = capText(text, invalid)
        val lines = capped.split('\n')
        for ((index, rawLine) in lines.withIndex()) {
            if (index >= MAX_LINES) {
                invalid.add(Invalid(index + 1, rawLine.trim().take(253), "limit"))
                break
            }
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val lineNo = index + 1
            when (val result = parseEntry(line)) {
                is EntryResult.Refused ->
                    invalid.add(Invalid(lineNo, line, result.reason))
                is EntryResult.Domain -> {
                    if (result.rule in domains) continue
                    if (domains.size + ips.size >= MAX_ENTRIES) {
                        invalid.add(Invalid(lineNo, line, "limit"))
                    } else {
                        domains.add(result.rule)
                        warningFor(result.rule)?.let {
                            warnings.add(Invalid(lineNo, line, it))
                        }
                    }
                }
                is EntryResult.Ip -> {
                    if (result.rule in ips) continue
                    if (domains.size + ips.size >= MAX_ENTRIES) {
                        invalid.add(Invalid(lineNo, line, "limit"))
                    } else {
                        ips.add(result.rule)
                        warningFor(result.rule)?.let {
                            warnings.add(Invalid(lineNo, line, it))
                        }
                    }
                }
            }
        }
        return Parsed(
            domains.toList(), ips.toList(), invalid.list,
            domains.size + ips.size, warnings.list,
        )
    }

    // Geo categories this code itself names elsewhere, so
    // their existence in the bundled geo files is the
    // standing assumption of the preset and the private
    // scope. Any other category may be real, but this pure
    // parser holds no geo file to prove it, and an unknown
    // category refuses the core start or drops with geo:
    // that is a distinct warning, never a silent keep and
    // never a refusal of a category that may exist.
    private val KNOWN_GEO_CATEGORIES = setOf(
        "private", "cn", "ir", "ru", "google",
        "category-ads-all", "category-ir", "category-ru",
    )

    /**
     * Warning reason for a kept rule, or null. Broad means
     * the entry plausibly bypasses far more than one site:
     * a whole TLD or single label, a short keyword, an
     * everything regexp, a wide CIDR, a whole-country or
     * private geoip. The entry stands; the warning is the
     * surface naming its reach.
     */
    private fun warningFor(rule: String): String? {
        when {
            rule.startsWith("geosite:") || rule.startsWith("geoip:") -> {
                val category = rule.substringAfter(':')
                    .substringBefore('@')
                if (category !in KNOWN_GEO_CATEGORIES) {
                    return "geo-unknown"
                }
                if (rule.startsWith("geoip:")) return "broad"
                return null
            }
            rule.startsWith("domain:") -> {
                val host = rule.removePrefix("domain:")
                // A single label reads private for the DNS
                // scope, but domain:ir is still a whole-TLD
                // bypass and warns broad; a reserved local
                // label does not.
                if ('.' !in host && host !in PRIVATE_SUFFIXES) {
                    return "broad"
                }
            }
            rule.startsWith("keyword:") -> {
                if (rule.removePrefix("keyword:").length < 4) {
                    return "broad"
                }
            }
            rule.startsWith("regexp:") -> {
                val pattern = rule.removePrefix("regexp:")
                if (pattern in setOf(
                        ".*", ".+", "^.*$", "^.+$", "^.*", ".*$",
                    )
                ) {
                    return "broad"
                }
            }
            '/' in rule -> {
                val bits = rule.substringAfter('/').toIntOrNull()
                    ?: return null
                val wide = if (':' in rule) bits <= 16 else bits <= 8
                if (wide) return "broad"
            }
        }
        return null
    }

    private sealed interface EntryResult {
        data class Domain(val rule: String) : EntryResult
        data class Ip(val rule: String) : EntryResult
        data class Refused(val reason: String) : EntryResult
    }

    private fun parseEntry(line: String): EntryResult {
        if (line.any { it.code > 127 }) return EntryResult.Refused("idn")
        if (line.any { it.isWhitespace() }) return EntryResult.Refused("format")
        if ('%' in line && !line.lowercase().startsWith("regexp:")) {
            // An IPv6 zone id (fe80::1%eth0) names an interface
            // the core cannot route by; a percent anywhere else
            // is not a host either. A regexp pattern is the one
            // shape where a percent is plain literal text.
            return EntryResult.Refused(if (line.contains(':')) "zone" else "format")
        }
        val lower = line.lowercase()
        // Pasted URL: scheme, host, optional port and path. Only
        // http/https name a web host a bypass entry can mean.
        val schemeEnd = lower.indexOf("://")
        if (schemeEnd > 0) {
            val scheme = lower.substring(0, schemeEnd)
            if (scheme != "http" && scheme != "https") return EntryResult.Refused("scheme")
            return bareHostOrIp(line.substring(schemeEnd + 3), fromUrl = true)
        }
        // Prefixed shapes. A bare IPv6 address also carries
        // colons and can start with a hex word (abcd::1), so an
        // unknown prefix is only refused after the IP road fails.
        val colon = line.indexOf(':')
        if (colon > 0) {
            val prefix = lower.substring(0, colon)
            val rest = line.substring(colon + 1)
            when (prefix) {
                in DOMAIN_PREFIXES -> return prefixedDomain(prefix, rest)
                in IP_PREFIXES -> return prefixedIp(prefix, rest)
            }
            if (prefix.all { it.isLetter() || it == '-' || it == '_' }) {
                // ipOrCidr first: abcd::1 is an address, not a prefix.
                ipOrCidrRule(line)?.let { return EntryResult.Ip(it) }
                return EntryResult.Refused("prefix")
            }
        }
        return bareHostOrIp(line)
    }

    private fun prefixedDomain(prefix: String, rest: String): EntryResult {
        if (rest.isEmpty()) {
            return EntryResult.Refused(if (prefix == "geosite") "geosite" else "domain")
        }
        return when (prefix) {
            "domain", "sni" -> hostRule(rest, "domain", requireDot = false)
            "full" -> hostRule(rest, "full", requireDot = false)
            "keyword" -> {
                val keyword = rest.lowercase()
                // A one-character or punctuation-only keyword
                // (keyword:a, keyword:.) matches nearly every
                // name and would bypass the whole tunnel by
                // accident; refuse it by name like any other
                // invalid line instead of warning past it.
                if (keyword.length < 2 || keyword.length > MAX_KEYWORD_LENGTH ||
                    keyword.none { it.isLetterOrDigit() } ||
                    keyword.any { !(it.isLetterOrDigit() || it == '-' || it == '.' || it == '_') }
                ) {
                    EntryResult.Refused("keyword")
                } else {
                    EntryResult.Domain("keyword:$keyword")
                }
            }
            "regexp" -> {
                // Xray compiles with Go RE2 and matches the
                // pattern against the lowercased domain. Java
                // alone accepts shapes RE2 refuses or reads
                // differently (\G, \h, \R, \v, class
                // intersection [a-z&&[^e]], \p{Is...}, the
                // (?x)/(?u)/(?U) flags, repeat counts over
                // 1000), and one such entry makes the core
                // refuse the whole config, so validation is
                // the RE2-safe subset in isRe2SafeRegexp plus
                // the Java compile. The stored pattern is
                // lowercased outside escapes, so an uppercase
                // literal can still match a domain.
                // Java refuses [\b] where RE2 reads backspace,
                // so the compile check alone spells it hex.
                val normalized = lowerRegexp(rest)
                if (rest.length > MAX_REGEXP_LENGTH || !isRe2SafeRegexp(rest) ||
                    runCatching { Regex(normalized.replace("[\\b]", "[\\x08]")) }.isFailure
                ) {
                    EntryResult.Refused("regexp")
                } else {
                    EntryResult.Domain("regexp:" + normalized)
                }
            }
            "geosite" -> categoryRule(rest, "geosite")?.let { EntryResult.Domain(it) }
                ?: EntryResult.Refused("geosite")
            else -> EntryResult.Refused("prefix")
        }
    }

    private fun prefixedIp(prefix: String, rest: String): EntryResult {
        if (rest.isEmpty()) {
            return EntryResult.Refused(if (prefix == "geoip") "geoip" else "ip")
        }
        return when (prefix) {
            "geoip" -> categoryRule(rest, "geoip")?.let { EntryResult.Ip(it) }
                ?: EntryResult.Refused("geoip")
            "ip", "cidr" -> ipOrCidrRule(rest)?.let { EntryResult.Ip(it) }
                ?: EntryResult.Refused(if ('/' in rest) "cidr" else "ip")
            else -> EntryResult.Refused("prefix")
        }
    }

    // RE2-safe regexp subset. The scanner is an allowlist, not
    // a denylist of the shapes seen so far: an escape, group
    // form, class form or flag outside the list is refused,
    // because Java accepting it proves nothing about RE2.
    // Named subset limits: \p names are Unicode general
    // categories only (RE2 script names like \p{Greek} do not
    // compile in Java, and Java script forms like \p{IsGreek}
    // do not compile in RE2, so neither rides), (?P<name>)
    // stays refused as before, and \v is refused because Java
    // reads it as vertical whitespace where RE2 reads the
    // vertical-tab character.
    private val REGEXP_CATEGORIES = setOf(
        "C", "Cc", "Cf", "Cn", "Co", "Cs",
        "L", "Ll", "Lm", "Lo", "Lt", "Lu",
        "M", "Mc", "Me", "Mn",
        "N", "Nd", "Nl", "No",
        "P", "Pc", "Pd", "Pe", "Pf", "Pi", "Po", "Ps",
        "S", "Sc", "Sk", "Sm", "So",
        "Z", "Zl", "Zp", "Zs",
    )
    private val REGEXP_POSIX = setOf(
        "alnum", "alpha", "ascii", "blank", "cntrl", "digit",
        "graph", "lower", "print", "punct", "space", "upper",
        "word", "xdigit",
    )

    private fun isRe2SafeRegexp(pattern: String): Boolean {
        var i = 0
        var inClass = false
        var classFirst = false
        var prevQuantifier = false
        var lazyUsed = false
        while (i < pattern.length) {
            val c = pattern[i]
            if (inClass) {
                when {
                    c == '\\' -> {
                        i = regexpEscapeEnd(pattern, i, inClass = true)
                        if (i < 0) return false
                        classFirst = false
                    }
                    c == '[' -> {
                        // Only a POSIX class may open inside a
                        // class. A nested class is union in
                        // Java and literal text in RE2, and
                        // [a-z&&[^e]] is intersection in Java
                        // where RE2 reads plain union.
                        if (!pattern.startsWith("[:", i)) return false
                        val close = pattern.indexOf(":]", i + 2)
                        if (close < 0) return false
                        val name = pattern.substring(i + 2, close).removePrefix("^")
                        if (name.lowercase() !in REGEXP_POSIX) return false
                        i = close + 2
                        classFirst = false
                    }
                    c == '&' && pattern.getOrNull(i + 1) == '&' -> return false
                    c == ']' && !classFirst -> {
                        inClass = false
                        prevQuantifier = false
                        i++
                    }
                    else -> {
                        if (!(classFirst && c == '^')) classFirst = false
                        i++
                    }
                }
                continue
            }
            when (c) {
                '\\' -> {
                    i = regexpEscapeEnd(pattern, i, inClass = false)
                    if (i < 0) return false
                    prevQuantifier = false
                }
                '[' -> {
                    inClass = true
                    classFirst = true
                    prevQuantifier = false
                    i++
                }
                '(' -> {
                    if (pattern.getOrNull(i + 1) != '?') {
                        i++
                    } else if (pattern.startsWith("(?:", i)) {
                        i += 3
                    } else if (pattern.startsWith("(?<", i)) {
                        // Named group. (?<= and (?<! land here
                        // too and fail the name shape, which is
                        // the lookbehind refusal.
                        val close = pattern.indexOf('>', i + 3)
                        if (close < 0) return false
                        val name = pattern.substring(i + 3, close)
                        if (name.isEmpty() || !name.first().isLetter() ||
                            name.any { !(it.isLetterOrDigit() || it == '_') }
                        ) {
                            return false
                        }
                        i = close + 1
                    } else {
                        // Flag group (?ims), (?ims:...) or with a
                        // minus part. Every other (? form is
                        // refused: lookahead, atomic groups,
                        // (?P, comments, and the Java-only or
                        // differently-read flags x, u, d and U.
                        var j = i + 2
                        var flags = 0
                        while (j < pattern.length && pattern[j] in "ims") {
                            j++; flags++
                        }
                        if (pattern.getOrNull(j) == '-') {
                            j++
                            var offFlags = 0
                            while (j < pattern.length && pattern[j] in "ims") {
                                j++; offFlags++
                            }
                            if (offFlags == 0) return false
                            flags += offFlags
                        }
                        if (flags == 0 || pattern.getOrNull(j) !in listOf(')', ':')) {
                            return false
                        }
                        i = j + 1
                    }
                    prevQuantifier = false
                }
                '*', '+' -> {
                    // A second quantifier is possessive in Java
                    // (a++, a*+) and a refusal in RE2.
                    if (prevQuantifier) return false
                    prevQuantifier = true
                    lazyUsed = false
                    i++
                }
                '?' -> {
                    if (prevQuantifier) {
                        if (lazyUsed) return false
                        lazyUsed = true
                    } else {
                        prevQuantifier = true
                        lazyUsed = false
                    }
                    i++
                }
                '{' -> {
                    val repeat = Regex("""\{(\d+)(,(\d*))?\}""")
                        .matchAt(pattern, i)
                    if (repeat == null) {
                        prevQuantifier = false
                        i++
                    } else {
                        if (prevQuantifier) return false
                        val min = repeat.groupValues[1].toLongOrNull() ?: return false
                        val maxText = repeat.groupValues[3]
                        val max = if (maxText.isEmpty()) {
                            null
                        } else {
                            maxText.toLongOrNull() ?: return false
                        }
                        // RE2 caps repeat counts at 1000.
                        if (min > 1000 || (max != null && (max > 1000 || max < min))) {
                            return false
                        }
                        prevQuantifier = true
                        lazyUsed = false
                        i = repeat.range.last + 1
                    }
                }
                else -> {
                    prevQuantifier = false
                    i++
                }
            }
        }
        return !inClass
    }

    /** Index just past the escape at [start], or -1 when RE2 refuses or misreads it. */
    private fun regexpEscapeEnd(pattern: String, start: Int, inClass: Boolean): Int {
        val e = pattern.getOrNull(start + 1) ?: return -1
        return when {
            e in "dDsSwWaftnr" -> start + 2
            // Inside a class [\b] is the backspace character
            // in RE2 and Java alike, a founded shape, not
            // the word boundary it is outside. [\B], [\A]
            // and [\z] have no such class reading and stay
            // refused.
            e == 'b' -> start + 2
            e in "BAz" -> if (inClass) -1 else start + 2
            e == 'p' || e == 'P' -> {
                if (pattern.getOrNull(start + 2) == '{') {
                    val close = pattern.indexOf('}', start + 3)
                    if (close < 0) return -1
                    val name = pattern.substring(start + 3, close).removePrefix("^")
                    if (REGEXP_CATEGORIES.none { it.equals(name, ignoreCase = true) }) {
                        -1
                    } else {
                        close + 1
                    }
                } else {
                    val name = pattern.getOrNull(start + 2) ?: return -1
                    if (name.toString() !in REGEXP_CATEGORIES) -1 else start + 3
                }
            }
            e == 'Q' -> {
                if (inClass) return -1
                val close = pattern.indexOf("\\E", start + 2)
                if (close < 0) pattern.length else close + 2
            }
            e == 'x' -> {
                if (pattern.getOrNull(start + 2) == '{') {
                    val close = pattern.indexOf('}', start + 3)
                    if (close < 0) return -1
                    val hex = pattern.substring(start + 3, close)
                    val value = hex.toIntOrNull(16) ?: return -1
                    if (hex.isEmpty() || hex.length > 6 || value > 0x10FFFF ||
                        value in 0xD800..0xDFFF
                    ) {
                        -1
                    } else {
                        close + 1
                    }
                } else {
                    val hex = pattern.substring(start + 2, minOf(start + 4, pattern.length))
                    if (hex.length == 2 && hex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
                        start + 4
                    } else {
                        -1
                    }
                }
            }
            e == '0' -> {
                // Octal, capped where Java and RE2 still read
                // the same digits: \0 plus at most two more,
                // and a third octal digit would split the two
                // readings, so it is refused.
                var j = start + 2
                var digits = 0
                while (digits < 2 && pattern.getOrNull(j)?.let { it in '0'..'7' } == true) {
                    j++; digits++
                }
                if (digits == 2 &&
                    pattern.getOrNull(j)?.let { it in '0'..'7' } == true
                ) {
                    -1
                } else {
                    j
                }
            }
            // Every other letter or digit escape is Java-only
            // or a backreference: \G \h \H \R \v \V \X \e \c
            // \u \k \C \1 and their kin.
            e.isLetterOrDigit() -> -1
            else -> start + 2
        }
    }

    /**
     * The pattern lowercased for matching against a lowercased
     * domain. Escape letters, \p names, POSIX names, flag
     * letters and group names keep their case, because their
     * case is syntax: \D must not become \d. Literal text,
     * class letters and \Q...\E content lowercase.
     */
    private fun lowerRegexp(pattern: String): String {
        val out = StringBuilder(pattern.length)
        var i = 0
        var inClass = false
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '\\' && pattern.getOrNull(i + 1) == 'Q' -> {
                    val close = pattern.indexOf("\\E", i + 2)
                    val end = if (close < 0) pattern.length else close
                    out.append("\\Q")
                    out.append(pattern.substring(i + 2, end).lowercase())
                    if (close >= 0) out.append("\\E")
                    i = if (close < 0) pattern.length else close + 2
                }
                c == '\\' && pattern.getOrNull(i + 1) in listOf('p', 'P') &&
                    pattern.getOrNull(i + 2) == '{' -> {
                    // Category case is canonicalized (\p{LU}
                    // stores as \p{Lu}), the one uppercase
                    // form lowercasing alone would break.
                    val close = pattern.indexOf('}', i + 3)
                    if (close < 0) {
                        out.append(pattern, i, pattern.length)
                        i = pattern.length
                    } else {
                        val raw = pattern.substring(i + 3, close)
                        val negated = raw.startsWith("^")
                        val name = raw.removePrefix("^")
                        val canonical = REGEXP_CATEGORIES
                            .firstOrNull { it.equals(name, ignoreCase = true) }
                        out.append(pattern[i]).append(pattern[i + 1]).append('{')
                        if (negated) out.append('^')
                        out.append(canonical ?: name).append('}')
                        i = close + 1
                    }
                }
                c == '\\' && pattern.getOrNull(i + 1) in listOf('p', 'P') &&
                    pattern.getOrNull(i + 2)?.isLetter() == true -> {
                    // Single-letter category \pL and \PL: the
                    // category letter is syntax with fixed
                    // case, and lowercasing it stored \pl,
                    // which neither RE2 nor Java compiles.
                    out.append(pattern, i, i + 3)
                    i += 3
                }
                c == '\\' -> {
                    out.append(pattern, i, minOf(i + 2, pattern.length))
                    i += 2
                }
                inClass && pattern.startsWith("[:", i) -> {
                    val close = pattern.indexOf(":]", i + 2)
                    val end = if (close < 0) pattern.length else close + 2
                    out.append(pattern.substring(i, end).lowercase())
                    i = end
                }
                pattern.startsWith("(?<", i) -> {
                    val close = pattern.indexOf('>', i + 3)
                    val end = if (close < 0) pattern.length else close + 1
                    out.append(pattern, i, end)
                    i = end
                }
                pattern.startsWith("(?", i) -> {
                    var j = i + 2
                    while (j < pattern.length && pattern[j] !in listOf(')', ':')) j++
                    val end = minOf(j + 1, pattern.length)
                    out.append(pattern, i, end)
                    i = end
                }
                else -> {
                    if (c == '[') inClass = true
                    if (c == ']') inClass = false
                    out.append(c.lowercaseChar())
                    i++
                }
            }
        }
        return out.toString()
    }

    /** geosite:/geoip: category, with an optional @attribute: lowercase letters, digits, dash, underscore. */
    private fun categoryRule(rest: String, kind: String): String? {
        val category = rest.lowercase()
        val parts = category.split('@')
        if (parts.size > 2) return null
        val validPart = { part: String ->
            part.isNotEmpty() && part.length <= 64 &&
                part.all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
                part.first().isLetterOrDigit()
        }
        if (!validPart(parts[0])) return null
        if (parts.size == 2 && !validPart(parts[1])) return null
        // geoip:private and geoip:cn ride the small ext file
        // by exact category (buildRules rewrite). An
        // @attribute form would slip past that rewrite and
        // name a category the main geoip file may not carry,
        // refusing the whole config, so it is refused here
        // by name and the exact form is the road.
        if (kind == "geoip" && parts.size == 2 && parts[0] in setOf("private", "cn")) {
            return null
        }
        return "$kind:$category"
    }

    /**
     * A bare entry: IP, CIDR, bracketed IPv6 with optional port,
     * or a host with optional *. wildcard, port and path. A bare
     * host needs a dot (a single label is not an SNI), localhost
     * excepted.
     */
    private fun bareHostOrIp(text: String, fromUrl: Boolean = false): EntryResult {
        var rest = text
        // Path, query and fragment of a pasted URL carry no host.
        val pathStart = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        // A slash can also be a CIDR prefix: a bare IP before a
        // slash is a CIDR attempt, valid or refused as one, and
        // never a host with a path. Inside a pasted URL the
        // slash is a path even after an IP host, so the host
        // alone is the entry.
        if (pathStart >= 0) {
            val beforeSlash = rest.substring(0, pathStart)
            val cidrAttempt = !fromUrl && rest[pathStart] == '/' &&
                (parseIpv4(beforeSlash) != null || parseIpv6(beforeSlash) != null)
            if (cidrAttempt) {
                return ipOrCidrRule(rest)?.let { EntryResult.Ip(it) }
                    ?: EntryResult.Refused("cidr")
            }
            if (ipOrCidrRule(rest) == null) {
                rest = beforeSlash
            }
        }
        if (rest.isEmpty()) return EntryResult.Refused("format")
        ipOrCidrRule(rest)?.let { return EntryResult.Ip(it) }
        if ('/' in rest) return EntryResult.Refused("cidr")
        // Bracketed IPv6, optionally with a port: [::1]:443.
        if (rest.startsWith("[")) {
            val close = rest.indexOf(']')
            if (close < 0) return EntryResult.Refused("ip")
            val inside = rest.substring(1, close)
            val tail = rest.substring(close + 1)
            if (tail.isNotEmpty() && !validPortTail(tail)) return EntryResult.Refused("port")
            val rule = ipOrCidrRule(inside) ?: return EntryResult.Refused("ip")
            return EntryResult.Ip(rule)
        }
        // Host with optional port. More than one colon is an
        // IPv6 shape that already failed the IP road.
        var host = rest
        val colon = rest.lastIndexOf(':')
        if (colon >= 0) {
            if (rest.indexOf(':') != colon) return EntryResult.Refused("ip")
            if (!validPortTail(rest.substring(colon))) return EntryResult.Refused("port")
            host = rest.substring(0, colon)
        }
        if (host.startsWith("*.")) {
            host = host.substring(2)
        } else if ('*' in host) {
            return EntryResult.Refused("wildcard")
        }
        if (host.startsWith(".")) host = host.substring(1)
        return hostRule(host, "domain", requireDot = true)
    }

    private fun validPortTail(tail: String): Boolean {
        if (!tail.startsWith(":") || tail.length == 1) return false
        val port = tail.substring(1)
        if (!port.all { it.isDigit() }) return false
        val value = port.toIntOrNull() ?: return false
        return value in 1..65535
    }

    private fun hostRule(rawHost: String, kind: String, requireDot: Boolean): EntryResult {
        // A prefixed host may still arrive pasted with a path, a
        // port or (except full:, where it would change the
        // meaning) a *. wildcard; strip those, keep the host.
        var host = rawHost.substringBefore('/').substringBefore('?').substringBefore('#')
        if (host.startsWith("*.") && kind != "full") host = host.substring(2)
        val colon = host.lastIndexOf(':')
        if (colon >= 0 && host.indexOf(':') == colon && validPortTail(host.substring(colon))) {
            host = host.substring(0, colon)
        }
        val normalized = normalizeHost(host, requireDot)
            ?: return EntryResult.Refused(
                when {
                    '*' in host -> "wildcard"
                    '_' in host -> "domain"
                    requireDot && '.' !in host.trimEnd('.') &&
                        host.trimEnd('.').lowercase() != "localhost" -> "single-label"
                    else -> "domain"
                },
            )
        return EntryResult.Domain("$kind:$normalized")
    }

    /**
     * A validated lowercase hostname, or null. Labels are LDH
     * (letters, digits, hyphen, never leading or trailing),
     * punycode xn-- labels included, plus service labels with
     * one leading underscore (_dmarc, _acme-challenge), the
     * founded DNS shape a bypass entry may name; an underscore
     * anywhere else stays refused. A trailing dot is stripped.
     * An all-numeric last label is an IP shape, not a host.
     */
    private fun normalizeHost(host: String, requireDot: Boolean): String? {
        var name = host.lowercase()
        if (name.endsWith(".")) name = name.dropLast(1)
        if (name.isEmpty() || name.length > 253) return null
        if (name.any { !(it.isLetterOrDigit() || it == '-' || it == '.' || it == '_') }) {
            return null
        }
        val labels = name.split('.')
        if (requireDot && labels.size == 1 && name != "localhost") return null
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            val body = if (label.startsWith("_")) label.substring(1) else label
            if (body.isEmpty() || '_' in body) return null
            if (body.first() == '-' || body.last() == '-') return null
            if (label.startsWith("xn--") && label.length <= 4) return null
        }
        if (labels.last().all { it.isDigit() }) return null
        return name
    }

    /**
     * A normalized CIDR rule for a bare IP or CIDR, or null. A
     * bare address becomes /32 or /128. Host bits in a CIDR are
     * accepted and masked to the network address. An IPv4-mapped
     * IPv6 address becomes the IPv4 rule Xray itself unwraps it
     * to (RoutingRules); a mapped CIDR wider than /96 cannot be
     * said as IPv4 and is refused rather than handed to the core
     * in the spelling it rejects.
     */
    private fun ipOrCidrRule(text: String): String? {
        val slash = text.indexOf('/')
        val address = if (slash >= 0) text.substring(0, slash) else text
        val prefixText = if (slash >= 0) text.substring(slash + 1) else null
        if (prefixText != null && (prefixText.isEmpty() || !prefixText.all { it.isDigit() })) {
            return null
        }
        val prefix = prefixText?.toIntOrNull()
        if (prefixText != null && prefix == null) return null
        parseIpv4(address)?.let { v4 ->
            val bits = prefix ?: 32
            if (bits !in 0..32) return null
            return formatIpv4(maskV4(v4, bits)) + "/" + bits
        }
        parseIpv6(address)?.let { groups ->
            val mapped = isIpv4Mapped(groups)
            if (mapped) {
                val v4 = (groups[6].toLong() shl 16) or groups[7].toLong()
                val bits = when {
                    prefix == null -> 32
                    prefix in 96..128 -> prefix - 96
                    else -> return null
                }
                return formatIpv4(maskV4(v4, bits)) + "/" + bits
            }
            val bits = prefix ?: 128
            if (bits !in 0..128) return null
            return formatIpv6(maskV6(groups, bits)) + "/" + bits
        }
        return null
    }

    private fun parseIpv4(text: String): Long? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
            // A leading zero is the old octal spelling; refusing
            // it keeps one address one meaning.
            if (part.length > 1 && part.first() == '0') return null
            val octet = part.toInt()
            if (octet > 255) return null
            value = (value shl 8) or octet.toLong()
        }
        return value
    }

    private fun formatIpv4(value: Long): String =
        listOf(24, 16, 8, 0).joinToString(".") { ((value shr it) and 0xFF).toString() }

    private fun maskV4(value: Long, bits: Int): Long =
        if (bits == 0) 0L else value and (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL

    /** Eight 16-bit groups, or null. One :: compression, an embedded IPv4 tail allowed. */
    private fun parseIpv6(text: String): IntArray? {
        if (text.isEmpty() || ':' !in text) return null
        var body = text.lowercase()
        var tailGroups: List<Int> = emptyList()
        if ('.' in body) {
            val lastColon = body.lastIndexOf(':')
            if (lastColon < 0) return null
            val v4 = parseIpv4(body.substring(lastColon + 1)) ?: return null
            tailGroups = listOf((v4 shr 16).toInt(), (v4 and 0xFFFF).toInt())
            body = body.substring(0, lastColon)
            // The colon before the tail may be half of a ::.
            if (body.endsWith(":")) body += ":"
        }
        val halves = body.split("::")
        if (halves.size > 2) return null
        fun side(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val groups = ArrayList<Int>()
            for (piece in part.split(':')) {
                if (piece.isEmpty() || piece.length > 4 ||
                    !piece.all { it.isDigit() || it in 'a'..'f' }
                ) {
                    return null
                }
                groups.add(piece.toInt(16))
            }
            return groups
        }
        val head = side(halves[0]) ?: return null
        val groups: List<Int> = if (halves.size == 2) {
            val tail = side(halves[1]) ?: return null
            val zeros = 8 - head.size - tail.size - tailGroups.size
            if (zeros < 1) return null
            head + List(zeros) { 0 } + tail + tailGroups
        } else {
            if (head.size + tailGroups.size != 8) return null
            head + tailGroups
        }
        return groups.toIntArray()
    }

    private fun isIpv4Mapped(groups: IntArray): Boolean =
        groups[0] == 0 && groups[1] == 0 && groups[2] == 0 && groups[3] == 0 &&
            groups[4] == 0 && groups[5] == 0xFFFF

    private fun maskV6(groups: IntArray, bits: Int): IntArray {
        val out = IntArray(8)
        for (i in 0 until 8) {
            val groupBits = bits - i * 16
            out[i] = when {
                groupBits >= 16 -> groups[i]
                groupBits <= 0 -> 0
                else -> groups[i] and (0xFFFF shl (16 - groupBits)) and 0xFFFF
            }
        }
        return out
    }

    /** Canonical compressed form: the longest zero run of two or more becomes ::. */
    private fun formatIpv6(groups: IntArray): String {
        var bestStart = -1
        var bestLength = 0
        var i = 0
        while (i < 8) {
            if (groups[i] == 0) {
                var j = i
                while (j < 8 && groups[j] == 0) j++
                if (j - i > bestLength) {
                    bestStart = i
                    bestLength = j - i
                }
                i = j
            } else {
                i++
            }
        }
        if (bestLength < 2) bestStart = -1
        val out = StringBuilder()
        i = 0
        while (i < 8) {
            if (i == bestStart) {
                if (out.isEmpty() || out.last() != ':') out.append(':')
                out.append(':')
                i += bestLength
                if (i >= 8) break
                continue
            }
            if (out.isNotEmpty() && out.last() != ':') out.append(':')
            out.append(groups[i].toString(16))
            i++
        }
        if (out.isEmpty()) return "::"
        return out.toString()
    }

    /**
     * The manual rules as routing JSON: at most two rules, the
     * domain rule then the ip rule, both direct and both scoped
     * to the internal socks inbound only, so a LAN guest never
     * leaves direct by a manual entry. Geo entries ride only
     * when [includeGeo]: with routing off or geo data refused,
     * the plain entries stand and the geo entries drop, the same
     * fallback shape the preset takes. geoip:private and
     * geoip:cn take PattNG's ext-file rewrite (RoutingRules).
     */
    fun buildRules(parsed: Parsed, includeGeo: Boolean): JsonArray = buildJsonArray {
        // Bounded like the parser bounds its lists: a
        // Parsed handed in by any caller can never multiply
        // rule entries past the manual cap.
        val domains = parsed.domainRules
            .filter { includeGeo || !it.startsWith("geosite:") }
            .distinct().take(MAX_ENTRIES)
        val ips = parsed.ipRules
            .filter { includeGeo || !it.startsWith("geoip:") }
            .distinct().take(MAX_ENTRIES)
            .map { rewriteGeoIp(it) }
        if (domains.isNotEmpty()) {
            add(
                buildJsonObject {
                    put("type", "field")
                    put("domain", strings(domains))
                    put("inboundTag", strings(listOf("socks")))
                    put("outboundTag", "direct")
                },
            )
        }
        if (ips.isNotEmpty()) {
            add(
                buildJsonObject {
                    put("type", "field")
                    put("ip", strings(ips))
                    put("inboundTag", strings(listOf("socks")))
                    put("outboundTag", "direct")
                },
            )
        }
    }

    /**
     * The manual domain rules DnsConfig scopes FakeDNS and
     * the domestic localhost server to, geo-filtered like
     * the rules. Private and localhost names stay out of
     * this scope: they ride [privateDomainScopes] to the
     * localhost resolver only, never to FakeDNS, whose fake
     * answer would send a local name to the direct outbound
     * as a fake address.
     */
    fun directDomainScopes(parsed: Parsed, includeGeo: Boolean): List<String> =
        parsed.domainRules.filter { rule ->
            (includeGeo || !rule.startsWith("geosite:")) && !isPrivateDomainScope(rule)
        }.distinct().take(MAX_ENTRIES)

    /**
     * The manual private and localhost domain rules DnsConfig
     * scopes to the localhost resolver, geo-filtered like the
     * rules, so a manual local name is answered on the phone
     * and never leaks to the remote resolver road.
     */
    fun privateDomainScopes(parsed: Parsed, includeGeo: Boolean): List<String> =
        parsed.domainRules.filter { rule ->
            (includeGeo || !rule.startsWith("geosite:")) && isPrivateDomainScope(rule)
        }.distinct().take(MAX_ENTRIES)

    /**
     * A domain rule naming private or localhost space:
     * geosite:private in exact or @attribute form, and
     * domain:/full: names at or under localhost, local or
     * internal, the reserved local suffixes. DnsConfig
     * partitions its scopes by this same test, so an
     * @attribute form can never slip past the private
     * exclusion the exact form gets.
     */
    // Reserved local suffixes (RFC 6761/6762 special-use and
    // the de facto LAN suffixes routers hand out): a name
    // under any of them is a local name, answered on the
    // phone or not at all, never sent to the domestic
    // scope or the remote road and never faked. .onion and .exit
    // ride here too: leaking them to a resolver is the harm,
    // and the localhost road simply does not answer them.
    // Reverse zones (in-addr.arpa, ip6.arpa) name addresses,
    // not public sites, and a reverse lookup for a LAN
    // address leaked to a remote resolver names the LAN.
    // invalid, test, example and alt are the RFC 6761 and
    // RFC 9476 special-use names that must never resolve
    // on the public road.
    private val PRIVATE_SUFFIXES = listOf(
        "localhost", "local", "internal", "home.arpa", "lan",
        "home", "corp", "intranet", "localdomain", "onion", "exit",
        "in-addr.arpa", "ip6.arpa",
        "invalid", "test", "example", "alt",
    )

    /**
     * The private scope as Xray domain rules, the single
     * source DnsConfig's localhost server and RoutingRules'
     * private direct rule both ride, so the two surfaces
     * can never drift apart. The regexp scopes the
     * single-label names no suffix rule can name: a bare
     * label with an optional trailing dot is a LAN name by
     * shape, answered on the phone or not at all.
     */
    internal fun privateDomainRuleScopes(): List<String> =
        listOf("full:localhost", "regexp:^[^.]+\\.?$") +
            PRIVATE_SUFFIXES.map { "domain:$it" }

    // Public TLDs a single-label domain: rule plausibly
    // names as a whole-TLD bypass, the preset's domain:ir
    // first among them. A single label outside this set
    // reads as a LAN name; a label inside it keeps its
    // public scope, so the Iran preset scope can never be
    // partitioned into the localhost scope by shape.
    private val PUBLIC_TLDS = setOf(
        "ir", "com", "net", "org", "io", "co", "me", "tv",
        "cc", "xyz", "info", "biz", "gov", "edu", "mil",
        "int", "arpa", "app", "dev", "ai", "gg", "to",
        "us", "uk", "de", "fr", "ru", "cn", "jp", "kr",
        "in", "tr", "ae", "sa", "iq", "af", "pk", "az",
        "am", "ge", "by", "ua", "nl", "se", "no", "fi",
        "dk", "es", "it", "pl", "br", "mx", "ar", "au",
        "ca", "ch", "at", "be", "cz", "hu", "gr", "pt",
        "online", "site", "top", "club", "shop", "store",
        "tech", "pro", "name", "mobi", "asia", "eu",
    )

    internal fun isPrivateDomainScope(rule: String): Boolean {
        if (rule == "geosite:private" || rule.startsWith("geosite:private@")) return true
        val rawHost = when {
            rule.startsWith("domain:") -> rule.removePrefix("domain:")
            rule.startsWith("full:") -> rule.removePrefix("full:")
            // A keyword naming a local suffix whole (keyword:local,
            // keyword:.lan) scopes local names; a keyword that
            // merely contains one as a substring stays normal,
            // since it also matches public names.
            rule.startsWith("keyword:") -> {
                val keyword = rule.removePrefix("keyword:")
                    .lowercase().trimStart('.').trimEnd('.')
                return keyword in PRIVATE_SUFFIXES
            }
            else -> return false
        }
        // A trailing dot is the same name in DNS and must
        // not slip the scope: printer.local. is printer.local.
        val host = rawHost.lowercase().trimEnd('.')
        if (host.isEmpty()) return true
        // A single label is a LAN name by shape:
        // domain:printer and full:nas name the phone's
        // own network, never a public site. The exception
        // is a bare public TLD named as a whole-TLD
        // bypass, domain:ir above all, which keeps its
        // public scope; a full: single label is an exact
        // LAN host whatever the label.
        if ('.' !in host) {
            return rule.startsWith("full:") || host !in PUBLIC_TLDS
        }
        return PRIVATE_SUFFIXES.any { host == it || host.endsWith(".$it") }
    }

    /** Whether the list carries any geosite:/geoip: entry, the entries a core start can refuse by category name. */
    fun hasGeoEntries(parsed: Parsed): Boolean =
        parsed.domainRules.any { it.startsWith("geosite:") } ||
            parsed.ipRules.any { it.startsWith("geoip:") }

    /**
     * PattNG's rewrite, shared with RoutingRules: private and
     * cn resolve from the small ext file. The parser refuses
     * the @attribute forms of both; the rewrite still carries
     * one through if a Parsed ever holds it, so the ext road
     * cannot be bypassed by construction either.
     */
    private fun rewriteGeoIp(entry: String): String = when {
        entry == "geoip:private" || entry.startsWith("geoip:private@") ->
            "ext:geoip-only-cn-private.dat:private" +
                entry.removePrefix("geoip:private")
        entry == "geoip:cn" || entry.startsWith("geoip:cn@") ->
            "ext:geoip-only-cn-private.dat:cn" + entry.removePrefix("geoip:cn")
        else -> entry
    }

    private fun strings(values: List<String>): JsonArray = buildJsonArray {
        for (value in values) add(JsonPrimitive(value))
    }
}
