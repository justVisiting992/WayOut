// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Manual bypass list and manual DNS, the core half. Pure parsing
 * and JSON construction: no preferences, no logging, no dialing.
 * Engine owns the stored text, CoreManager reads it at every
 * serving build (so an exit switch, a reconnect and a fallback
 * rebuild all see the current list, and an edit beside a live
 * session applies at the next serving rebuild, never by polling),
 * and DnsConfig scopes resolution to the parsed domains.
 *
 * Rule shapes are Xray's founded ones, the same RoutingRules
 * already rides: domain rules domain:/full:/keyword:/regexp:/
 * geosite:, ip rules geoip: and CIDR. DNS server shapes are
 * PattNG's founded set (Utils.isCoreDNSAddress: https, tcp, quic,
 * localhost, beside a pure IP). There is no tls:// DNS server
 * shape in that set, so tls:// is refused by name instead of
 * handed to the core to reject the whole config. The +local
 * variants (https+local://, tcp+local://) are refused too: in
 * Xray they dial the resolver direct, outside routing, which
 * would leak resolution past the chain; the resolver module's
 * upstream road stays dns-module to proxy (DnsConfig).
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
// File map: bypass parser, rule and DNS-scope builders, DNS
// parser and presets, host/IP/CIDR validation at the end.
object ManualRouting {

    /** Valid unique bypass entries kept; further valid lines are invalid with reason "limit", never silently dropped. */
    const val MAX_ENTRIES = 500

    /** Valid unique custom DNS servers kept; further valid entries are invalid with reason "limit". */
    const val MAX_DNS_SERVERS = 4

    /** PattNG's remote DNS default, the auto and google preset and the custom fallback. */
    const val AUTO_DNS = "https://8.8.8.8/dns-query"

    private const val MAX_REGEXP_LENGTH = 256
    private const val MAX_KEYWORD_LENGTH = 253

    /** One refused line or DNS entry: 1-based line, the trimmed text as entered, and a stable reason code for the UI. */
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
    )

    /** A parsed custom DNS list: normalized servers in entry order, deduped, and every refused entry. */
    data class DnsParsed(val servers: List<String>, val invalid: List<Invalid>)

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
        val invalid = ArrayList<Invalid>()
        val lines = text.split('\n')
        for ((index, rawLine) in lines.withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val lineNo = index + 1
            when (val result = parseEntry(line)) {
                is EntryResult.Refused -> invalid.add(Invalid(lineNo, line, result.reason))
                is EntryResult.Domain -> {
                    if (result.rule in domains) continue
                    if (domains.size + ips.size >= MAX_ENTRIES) {
                        invalid.add(Invalid(lineNo, line, "limit"))
                    } else {
                        domains.add(result.rule)
                    }
                }
                is EntryResult.Ip -> {
                    if (result.rule in ips) continue
                    if (domains.size + ips.size >= MAX_ENTRIES) {
                        invalid.add(Invalid(lineNo, line, "limit"))
                    } else {
                        ips.add(result.rule)
                    }
                }
            }
        }
        return Parsed(domains.toList(), ips.toList(), invalid, domains.size + ips.size)
    }

    private sealed interface EntryResult {
        data class Domain(val rule: String) : EntryResult
        data class Ip(val rule: String) : EntryResult
        data class Refused(val reason: String) : EntryResult
    }

    private fun parseEntry(line: String): EntryResult {
        if (line.any { it.code > 127 }) return EntryResult.Refused("idn")
        if (line.any { it.isWhitespace() }) return EntryResult.Refused("format")
        if ('%' in line) {
            // An IPv6 zone id (fe80::1%eth0) names an interface
            // the core cannot route by; a percent anywhere else
            // is not a host either.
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
                if (keyword.length > MAX_KEYWORD_LENGTH ||
                    keyword.any { !(it.isLetterOrDigit() || it == '-' || it == '.' || it == '_') }
                ) {
                    EntryResult.Refused("keyword")
                } else {
                    EntryResult.Domain("keyword:$keyword")
                }
            }
            "regexp" -> {
                // Xray compiles with Go RE2: lookahead, lookbehind
                // and backreferences compile in Java but make the
                // core refuse the whole config, so refuse them here.
                if (rest.length > MAX_REGEXP_LENGTH ||
                    rest.contains("(?=") || rest.contains("(?!") ||
                    rest.contains("(?<=") || rest.contains("(?<!") || rest.contains("(?>") ||
                    rest.contains("(?P") || rest.contains("\\C") ||
                    Regex("""\\[1-9]""").containsMatchIn(rest) ||
                    // Possessive quantifiers compile in Java,
                    // not in Go RE2.
                    Regex("""[*+?}]\+""").containsMatchIn(rest)
                ) {
                    EntryResult.Refused("regexp")
                } else if (runCatching { Regex(rest) }.isFailure) {
                    EntryResult.Refused("regexp")
                } else {
                    EntryResult.Domain("regexp:$rest")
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
     * punycode xn-- labels included; a trailing dot is stripped.
     * An all-numeric last label is an IP shape, not a host.
     */
    private fun normalizeHost(host: String, requireDot: Boolean): String? {
        var name = host.lowercase()
        if (name.endsWith(".")) name = name.dropLast(1)
        if (name.isEmpty() || name.length > 253) return null
        if (name.any { !(it.isLetterOrDigit() || it == '-' || it == '.') }) return null
        val labels = name.split('.')
        if (requireDot && labels.size == 1 && name != "localhost") return null
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            if (label.first() == '-' || label.last() == '-') return null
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
        val domains = parsed.domainRules.filter { includeGeo || !it.startsWith("geosite:") }
        val ips = parsed.ipRules
            .filter { includeGeo || !it.startsWith("geoip:") }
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
     * The manual domain rules DnsConfig scopes fakedns and the
     * domestic localhost server to, geo-filtered like the rules.
     * geosite:private and the localhost names stay out, the
     * preset's own LAN adaptation (DnsConfig): the dns section
     * cannot scope a server by inbound, so private names are
     * never answered from the phone's domestic resolver scope;
     * the direct routing rule still carries them, resolved by
     * the direct outbound.
     */
    fun directDomainScopes(parsed: Parsed, includeGeo: Boolean): List<String> =
        parsed.domainRules.filter { rule ->
            (includeGeo || !rule.startsWith("geosite:")) &&
                rule != "geosite:private" &&
                rule != "domain:localhost" &&
                rule != "full:localhost"
        }

    /** PattNG's rewrite, shared with RoutingRules: private and cn resolve from the small ext file. */
    private fun rewriteGeoIp(entry: String): String = when (entry) {
        "geoip:private" -> "ext:geoip-only-cn-private.dat:private"
        "geoip:cn" -> "ext:geoip-only-cn-private.dat:cn"
        else -> entry
    }

    /**
     * Parse a custom DNS list, entries separated by lines or
     * commas, # comment lines ignored. Accepted: a bare IPv4 or
     * IPv6 address, an https:// DNS-over-HTTPS URL, tcp:// and
     * quic:// servers (PattNG's founded core shapes). Refused by
     * name: tls:// (no such Xray DNS server shape), the +local
     * variants (they dial direct and leak resolution), a bare
     * hostname or localhost (nothing here may resolve through
     * the phone's own resolver as the remote road), userinfo,
     * query and fragment. At most [MAX_DNS_SERVERS] unique
     * servers; further valid entries are invalid "limit".
     */
    fun parseDns(text: String): DnsParsed {
        val servers = LinkedHashSet<String>()
        val invalid = ArrayList<Invalid>()
        val lines = text.split('\n')
        for ((index, rawLine) in lines.withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            for (token in line.split(',')) {
                val entry = token.trim()
                if (entry.isEmpty()) continue
                val normalized = normalizeDnsServer(entry)
                if (normalized == null) {
                    invalid.add(Invalid(index + 1, entry, dnsRefusalReason(entry)))
                } else if (normalized in servers) {
                    continue
                } else if (servers.size >= MAX_DNS_SERVERS) {
                    invalid.add(Invalid(index + 1, entry, "limit"))
                } else {
                    servers.add(normalized)
                }
            }
        }
        return DnsParsed(servers.toList(), invalid)
    }

    private fun dnsRefusalReason(entry: String): String {
        val lower = entry.lowercase()
        return when {
            entry.any { it.code > 127 } -> "idn"
            lower.startsWith("tls://") -> "unsupported"
            "+local://" in lower -> "local"
            "://" in lower && !lower.startsWith("https://") &&
                !lower.startsWith("tcp://") && !lower.startsWith("quic://") -> "unsupported"
            '%' in entry && ':' in entry -> "zone"
            else -> "dns"
        }
    }

    private fun normalizeDnsServer(entry: String): String? {
        if (entry.any { it.code > 127 || it.isWhitespace() }) return null
        if ('%' in entry) return null
        val lower = entry.lowercase()
        val schemeEnd = lower.indexOf("://")
        if (schemeEnd < 0) {
            // Bare address only. A CIDR is a range, not a server.
            if ('/' in entry) return null
            val bare = if (entry.startsWith("[") && entry.endsWith("]")) {
                entry.substring(1, entry.length - 1)
            } else {
                entry
            }
            parseIpv4(bare)?.let { return formatIpv4(it) }
            parseIpv6(bare)?.let { groups ->
                if (isIpv4Mapped(groups)) {
                    return formatIpv4((groups[6].toLong() shl 16) or groups[7].toLong())
                }
                return formatIpv6(groups)
            }
            return null
        }
        val scheme = lower.substring(0, schemeEnd)
        if (scheme != "https" && scheme != "tcp" && scheme != "quic") return null
        var rest = entry.substring(schemeEnd + 3)
        if (rest.isEmpty() || '@' in rest || '?' in rest || '#' in rest) return null
        var path = ""
        val slash = rest.indexOf('/')
        if (slash >= 0) {
            path = rest.substring(slash)
            rest = rest.substring(0, slash)
        }
        // Split host and port; a bracketed IPv6 host keeps its colons.
        var host: String
        var portTail = ""
        if (rest.startsWith("[")) {
            val close = rest.indexOf(']')
            if (close < 0) return null
            host = rest.substring(1, close)
            portTail = rest.substring(close + 1)
            val groups = parseIpv6(host) ?: return null
            host = if (isIpv4Mapped(groups)) {
                formatIpv4((groups[6].toLong() shl 16) or groups[7].toLong())
            } else {
                "[" + formatIpv6(groups) + "]"
            }
        } else {
            val colon = rest.lastIndexOf(':')
            host = if (colon >= 0) {
                if (rest.indexOf(':') != colon) return null
                portTail = rest.substring(colon)
                rest.substring(0, colon)
            } else {
                rest
            }
            val v4 = parseIpv4(host)
            host = if (v4 != null) {
                formatIpv4(v4)
            } else {
                // A resolver hostname rides the hosts map or the
                // chain's own resolution; a single label or
                // localhost would name the phone itself.
                normalizeHost(host, requireDot = true) ?: return null
            }
        }
        if (portTail.isNotEmpty() && !validPortTail(portTail)) return null
        return when (scheme) {
            "https" -> {
                if (path.isNotEmpty() && !path.all { it.isLetterOrDigit() || it in "/._~-" }) {
                    return null
                }
                "https://$host$portTail" + if (path.isEmpty() || path == "/") "/dns-query" else path
            }
            "tcp" -> if (path.isEmpty() || path == "/") "tcp://$host$portTail" else null
            else -> if (path.isEmpty() || path == "/") "quic://$host$portTail" else null
        }
    }

    /**
     * The remote DNS servers for a mode: auto and google are
     * PattNG's default, cloudflare and quad9 their DoH
     * endpoints, custom the parsed custom list. An unknown mode,
     * or a custom list with no valid server, falls back to auto,
     * never to an empty resolver road. A custom list with some
     * valid servers uses those; the refused ones are the UI's to
     * show from [parseDns].
     */
    fun dnsPresetServers(mode: String, custom: String): List<String> =
        when (mode.trim().lowercase()) {
            "cloudflare" -> listOf("https://1.1.1.1/dns-query")
            "google" -> listOf(AUTO_DNS)
            "quad9" -> listOf("https://9.9.9.9/dns-query")
            // Plain pairs, reached through the tunnel: AdGuard
            // unfiltered DoH exists, but its hostname has no
            // hosts pin in DnsConfig, and an unpinned DoH host
            // would need resolution before the resolver road
            // stands. Dyn (Oracle recursive) and Verisign
            // publish no DoH or DoT endpoint.
            "adguard" -> listOf("94.140.14.140", "94.140.14.141")
            "verisign" -> listOf("64.6.64.6", "64.6.65.6")
            "dyn" -> listOf("216.146.35.35", "216.146.36.36")
            "custom", "manual" -> parseDns(custom).servers.ifEmpty { listOf(AUTO_DNS) }
            else -> listOf(AUTO_DNS)
        }

    /** AliDNS domestic preset: DoH first, plain pair as fallback. */
    val ALIDNS_SERVERS = listOf(
        "https://dns.alidns.com/dns-query",
        "223.5.5.5",
        "223.6.6.6",
    )

    /**
     * Domestic DNS servers for a mode. System is PattNG's
     * "localhost" (the phone resolver, direct road). AliDNS
     * rides DoH first: DnsConfig's hosts map already pins
     * dns.alidns.com to 223.5.5.5 and 223.6.6.6, so the DoH
     * road needs no prior resolution, and the plain pair
     * stands behind it as fallback. Manual is the parsed
     * custom list; empty or unknown falls back to system,
     * never to the remote road, so direct names can never
     * silently resolve through the tunnel.
     */
    fun domesticDnsServers(mode: String, custom: String): List<String> =
        when (mode.trim().lowercase()) {
            "alidns" -> ALIDNS_SERVERS
            "electro" -> ELECTRO_SERVERS
            "radar" -> RADAR_SERVERS
            "shecan" -> SHECAN_SERVERS
            "yandex" -> YANDEX_SERVERS
            "custom", "manual" -> parseDns(custom).servers.ifEmpty { listOf("localhost") }
            else -> listOf("localhost")
        }

    // Iranian domestic presets, plain DNS only: no official
    // DoH endpoint was found for any of the three, so none is
    // invented here. Electro pair from Electro Team's own
    // published post; Shecan pair is dns.shecan.ir's own
    // addresses; Radar pair is private 10.202 space that
    // only Iranian networks route, dead outside them, which
    // the UI note and the test button say plainly.
    val ELECTRO_SERVERS = listOf("78.157.42.100", "78.157.42.101")
    val RADAR_SERVERS = listOf("10.202.10.10", "10.202.10.11")
    val SHECAN_SERVERS = listOf("178.22.122.100", "185.51.200.2")

    // Yandex Basic (unfiltered), for Russian users: DoH
    // first, hosts-pinned in DnsConfig to the plain pair
    // behind it as fallback, same shape as AliDNS.
    val YANDEX_SERVERS = listOf(
        "https://common.dot.dns.yandex.net/dns-query",
        "77.88.8.8",
        "77.88.8.1",
    )

    private fun strings(values: List<String>): JsonArray = buildJsonArray {
        for (value in values) add(JsonPrimitive(value))
    }
}
