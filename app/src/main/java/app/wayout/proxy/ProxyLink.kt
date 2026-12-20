// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.proxy

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

enum class ProxyProtocol { VLESS, VMESS, TROJAN, SHADOWSOCKS, HYSTERIA2 }

enum class Region { NORTH_AMERICA, EUROPE, OTHER, UNKNOWN }

/**
 * One parsed share link. Credential-bearing: [raw] is the whole
 * link and [identity] embeds the userinfo or decoded
 * credentials, so a candidate, its raw and its identity must
 * never be logged, and the generated toString prints both.
 * [name] is untrusted display text from the link fragment or
 * vmess ps field; callers clean it before display. A candidate
 * is only a parsed claim: OutboundBuilder may still reject it,
 * the exit may be dead or filtered, and the country flag in
 * the name is the list's claim, not proof of where traffic
 * lands. [shares] counts distinct identities on the same
 * endpoint inside one parseAll body; [workersNative] is a
 * hostname suffix reading only.
 */
data class ProxyCandidate(
    val raw: String,
    val protocol: ProxyProtocol,
    val server: String,
    val port: Int,
    val name: String,
    val region: Region,
    val serverIsIp: Boolean,
    val workersNative: Boolean,
    val shares: Int = 1,
    val identity: String = "",
)

/**
 * Parses proxy share links (vless, vmess, trojan, ss, hysteria2)
 * into the metadata the engine needs for dedupe and priority
 * ranking. The raw link is kept whole: building the core
 * outbound from it is OutboundBuilder's step, so this parser
 * only extracts identity, endpoint, display name and region,
 * and rejects anything malformed. Every body here is untrusted
 * input, from the Collector list, a subscription, a paste or a
 * stale cache or seed: caps bound line and candidate counts,
 * host validation touches no resolver, and junk never stops
 * the scan for the real links behind it. The caller owns the
 * body size cap; parseAll's memory and CPU bounds assume a
 * body already capped upstream, as the junk-guard note below
 * states. Identity is the endpoint plus the credential as
 * written (percent-decoded only on the shadowsocks roads), so
 * two encodings of one credential can read as two identities;
 * verbatim repeats are the only exact collapse. Sections:
 * single-link parse, whole-body parseAll, per-protocol roads,
 * host and port grammar, country and region reading from the
 * name flag, then the vmess JSON field reader and the base64
 * and percent decoders.
 */
@OptIn(ExperimentalEncodingApi::class)
object ProxyLink {
    fun parse(rawLink: String): ProxyCandidate? {
        val link = rawLink.trim()
        if (link.length > MAX_LINE_CHARS) return null
        val schemeEnd = link.indexOf("://")
        if (schemeEnd <= 0) return null
        val protocol =
            when (link.substring(0, schemeEnd).lowercase()) {
                "vless" -> ProxyProtocol.VLESS
                "vmess" -> ProxyProtocol.VMESS
                "trojan" -> ProxyProtocol.TROJAN
                "ss" -> ProxyProtocol.SHADOWSOCKS
                "hysteria2", "hy2" -> ProxyProtocol.HYSTERIA2
                else -> return null
            }
        val rest = link.substring(schemeEnd + 3)
        return if (protocol == ProxyProtocol.VMESS) parseVmess(link, rest) else parseUriLink(link, protocol, rest)
    }

    /**
     * Every distinct link in the body, variants included: lines that share an identity
     * (same endpoint and credential) but differ in parameters such as the Reality short
     * ID or fingerprint are separate candidates, because one variant can connect where
     * another cannot. Only verbatim repeats of the same link collapse. Junk lines and
     * junk base64 blobs anywhere in the body never stop the scan: the real list behind
     * them still parses, bounded only by [MAX_CANDIDATES] parseable distinct links.
     */
    // Junk guard (slice 3), resized 2026-12-19: the old 10,000
    // candidate cap truncated the real Collector list, whose
    // seed alone carries 13,092 configs, so the pool and every
    // country count silently lied about the tail of the list.
    // The cap is now 32,768, about 2.5 times the real list, so
    // Collector growth does not re-truncate it soon. That is
    // safe on memory because every body that reaches parseAll
    // is already capped at 16 MiB upstream (the SocksHttp list
    // fetch, the cache file, the seed asset and subscription
    // bodies all carry that cap): retained raw lines are
    // substrings of that body and identities duplicate only
    // part of a raw line, so retained text is bounded by the
    // body, not by cap times line length. The cap bounds the
    // candidate object count and the downstream pool work.
    // A parse that lands exactly on the cap may have been
    // truncated; callers that log should say so.
    const val MAX_CANDIDATES = 32_768
    private const val MAX_LINE_CHARS = 8_192
    private const val MAX_NAME_CHARS = 256

    fun parseAll(body: String): List<ProxyCandidate> {
        // Only parseable distinct lines are ever stored, at
        // most MAX_CANDIDATES of them, so the dedupe set is
        // bounded by the candidate cap itself. Junk lines and
        // junk blobs are parsed or decoded, judged, and
        // forgotten: no junk count, however large, can fill a
        // budget and hide the real list behind it, and the
        // scan always runs to the end of the body or to the
        // candidate cap. The CPU bound is the body itself:
        // every line is judged once per occurrence, a blob
        // line decodes to fewer bytes than it carries and its
        // lines never expand further, so total work stays
        // linear in a body the caller already capped (16 MiB
        // on every list and subscription road).
        val seenParsedRaw = HashSet<String>()
        val parsed = ArrayList<ProxyCandidate>()
        collectLines(body.lineSequence(), 0, seenParsedRaw, parsed)
        if (parsed.isEmpty() && body.length <= 32 * 1024 * 1024) {
            // A wrapped base64 body: no single line decodes to a
            // config, the whole body does. decodeBase64 strips the
            // wrapping whitespace.
            val decoded = decodeBase64(body.trim())?.let { decodeUtf8Strict(it) }
            if (decoded != null && decoded.contains("://")) {
                collectLines(decoded.lineSequence(), 1, seenParsedRaw, parsed)
            }
        }
        val identitiesPerEndpoint =
            parsed
                .groupBy { it.server to it.port }
                .mapValues { (_, group) -> group.map { it.identity }.toSet().size }
        return parsed.map { it.copy(shares = identitiesPerEndpoint[it.server to it.port] ?: 1) }
    }

    private fun collectLines(
        lines: Sequence<String>,
        depth: Int,
        seenParsedRaw: HashSet<String>,
        parsed: ArrayList<ProxyCandidate>,
    ) {
        for (line in lines) {
            if (parsed.size >= MAX_CANDIDATES) return
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed.length > MAX_LINE_CHARS) continue
            if (trimmed.contains("://")) {
                // Parse first, store only success: a verbatim
                // repeat of a stored line skips the parse, a
                // junk line is never stored and never stops
                // the scan, so distinct junk ahead of the real
                // list cannot hide it at any count.
                if (trimmed in seenParsedRaw) continue
                val candidate = parse(trimmed) ?: continue
                seenParsedRaw.add(trimmed)
                parsed.add(candidate)
                continue
            }
            // Mixed bodies exist: plain lines beside one base64
            // blob line. A blob that decodes to config lines is
            // expanded one level; anything else stays junk and
            // is never stored. There is no expansion count to
            // exhaust and no blob hash to collide with: junk
            // blobs ahead of the real one cost one linear
            // decode each, bounded by their own chars in the
            // capped body, and the real blob still expands.
            // A repeated real blob re-expands, but its configs
            // dedupe against the stored set, so they land once.
            if (depth == 0 && trimmed.length >= 20) {
                val decoded = decodeBase64(trimmed)?.let { decodeUtf8Strict(it) }
                if (decoded != null && decoded.contains("://")) {
                    collectLines(decoded.lineSequence(), depth + 1, seenParsedRaw, parsed)
                }
            }
        }
    }

    private fun parseUriLink(
        raw: String,
        protocol: ProxyProtocol,
        rest: String,
    ): ProxyCandidate? {
        val hash = rest.indexOf('#')
        val name = if (hash >= 0) percentDecode(rest.substring(hash + 1)) else ""
        val beforeFragment = if (hash >= 0) rest.substring(0, hash) else rest
        if (protocol == ProxyProtocol.SHADOWSOCKS) return parseShadowsocks(raw, beforeFragment, name)
        val authority = authorityOf(beforeFragment)

        val at = authority.lastIndexOf('@')
        if (at <= 0) return null
        val userinfo = authority.substring(0, at)
        val hostPort = parseHostPort(authority.substring(at + 1), defaultPort(protocol)) ?: return null
        return candidate(raw, protocol, hostPort, name, "$protocol|${hostPort.first}|${hostPort.second}|$userinfo")
    }

    /**
     * The authority of a link body: up to the query, and up to a
     * path slash only when the slash sits after the last '@'.
     * Harvested links carry host:port/?query, query values may
     * contain '@', and a password or a standard-base64 userinfo
     * may itself contain a slash before the '@'.
     */
    internal fun authorityOf(beforeFragment: String): String {
        val head = beforeFragment.substringBefore('?')
        val at = head.lastIndexOf('@')
        if (at < 0) return head.substringBefore('/')
        val slash = head.indexOf('/', at)
        return if (slash >= 0) head.substring(0, slash) else head
    }

    private fun parseShadowsocks(
        raw: String,
        beforeFragment: String,
        name: String,
    ): ProxyCandidate? {
        val head = beforeFragment.substringBefore('?')
        if (head.contains('@')) {
            val authority = authorityOf(beforeFragment)
            val at = authority.lastIndexOf('@')
            if (at <= 0) return null
            val userinfoRaw = authority.substring(0, at)
            val credentials =
                if (userinfoRaw.contains(':')) {
                    percentDecode(userinfoRaw)
                } else {
                    decodeBase64(userinfoRaw)?.let { decodeUtf8Strict(it) } ?: return null
                }
            val hostPort = parseHostPort(authority.substring(at + 1), 8388) ?: return null
            return candidate(raw, ProxyProtocol.SHADOWSOCKS, hostPort, name, "ss|${hostPort.first}|${hostPort.second}|$credentials")
        }
        // Legacy form: the whole head is base64 of
        // method:password@host:port. Standard base64 may carry a
        // slash, so the head is taken whole, never cut at a slash;
        // one trailing path slash is dropped only when the whole
        // head does not decode, PattNG's legacy pattern road.
        val decoded = decodeBase64(head)?.let { decodeUtf8Strict(it) }
            ?: head.removeSuffix("/").takeIf { it != head }
                ?.let { decodeBase64(it) }?.let { decodeUtf8Strict(it) }
            ?: return null
        val innerAt = decoded.lastIndexOf('@')
        if (innerAt <= 0) return null
        val hostPort = parseHostPort(decoded.substring(innerAt + 1).removeSuffix("/"), 8388) ?: return null
        return candidate(
            raw,
            ProxyProtocol.SHADOWSOCKS,
            hostPort,
            name,
            "ss|${hostPort.first}|${hostPort.second}|${decoded.substring(0, innerAt)}",
        )
    }

    private fun parseVmess(
        raw: String,
        rest: String,
    ): ProxyCandidate? {
        val hash = rest.indexOf('#')
        val payload = if (hash >= 0) rest.substring(0, hash) else rest
        val json = decodeBase64(payload.trim())?.let { decodeUtf8Strict(it) } ?: return null
        // PattNG's VmessFmt rejects an empty add, port, id or net
        // outright; a present but unreadable port is malformed,
        // never silently replaced with 443.
        val server = jsonField(json, "add")?.trim()?.removeSurrounding("[", "]")?.lowercase()
            ?.takeIf { it.isNotEmpty() && isValidHost(it) } ?: return null
        val port = jsonField(json, "port")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (jsonField(json, "net").isNullOrEmpty()) return null
        val name = jsonField(json, "ps") ?: ""
        val id = jsonField(json, "id")?.takeIf { it.isNotEmpty() } ?: return null
        val aid = jsonField(json, "aid") ?: "0"
        return candidate(raw, ProxyProtocol.VMESS, server to port, name, "vmess|$server|$port|$id|$aid")
    }

    private fun candidate(
        raw: String,
        protocol: ProxyProtocol,
        hostPort: Pair<String, Int>,
        name: String,
        identity: String,
    ): ProxyCandidate {
        val (server, port) = hostPort
        return ProxyCandidate(
            raw = raw,
            protocol = protocol,
            server = server,
            port = port,
            name = name.take(MAX_NAME_CHARS).let {
                if (it.isNotEmpty() && it.last().isHighSurrogate()) it.dropLast(1) else it
            },
            region = regionOf(name),
            serverIsIp = isIpLiteral(server),
            workersNative = server.endsWith(".workers.dev") || server.endsWith(".pages.dev"),
            identity = identity,
        )
    }

    internal fun parseHostPort(
        text: String,
        defaultPort: Int,
    ): Pair<String, Int>? {
        if (text.isEmpty()) return null
        if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close < 0) return null
            val host = text.substring(1, close).lowercase()
            if (!isValidHost(host)) return null
            val rest = text.substring(close + 1)
            val port = when {
                rest.isEmpty() -> defaultPort
                rest.startsWith(":") ->
                    rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                else -> return null
            }
            return host to port
        }
        val colon = text.lastIndexOf(':')
        if (colon < 0) {
            // A bare IPv6 literal without brackets or port is
            // ambiguous in a URI authority; the bracketed form is
            // the link standard.
            if (text.contains(':')) return null
            val host = text.lowercase()
            return if (isValidHost(host)) host to defaultPort else null
        }
        val port = text.substring(colon + 1).toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val host = text.substring(0, colon).lowercase()
        if (host.contains(':') || !isValidHost(host)) return null
        return host to port
    }

    private fun defaultPort(protocol: ProxyProtocol): Int =
        when (protocol) {
            ProxyProtocol.SHADOWSOCKS -> 8388
            else -> 443
        }

    private fun isIpLiteral(host: String): Boolean =
        if (host.contains(':')) isValidIpv6(host) else isValidIpv4(host)

    internal fun isValidIpv4(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                (part.length == 1 || part[0] != '0') && part.toInt() <= 255
        }
    }

    /** Manual IPv6 literal check: no resolver is ever touched for a hostile host string. */
    internal fun isValidIpv6(host: String): Boolean {
        if (host.isEmpty() || host.contains('%')) return false
        if (host.count { it == ':' } < 2) return false
        val doubleColon = host.indexOf("::")
        if (doubleColon >= 0 && host.indexOf("::", doubleColon + 2) >= 0) return false
        if (host.contains(":::")) return false
        if (host.startsWith(':') && !host.startsWith("::")) return false
        if (host.endsWith(':') && !host.endsWith("::")) return false
        var groups = 0
        val parts = host.split(':')
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty()) continue
            if (part.contains('.')) {
                if (index != parts.lastIndex || !isValidIpv4(part)) return false
                groups += 2
            } else {
                if (part.length > 4 || part.any { it !in "0123456789abcdefABCDEF" }) return false
                groups++
            }
        }
        return if (doubleColon >= 0) groups <= 7 else groups == 8
    }

    /**
     * A server host this app will dial: an IP literal, or a
     * hostname of LDH labels (underscore kept, harvested panels
     * use it). Spaces, controls, empty labels and a numeric tail
     * that is not a valid IPv4 quad are refused here instead of
     * reaching the core as a dead or reinterpreted address.
     */
    internal fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.contains(':')) return isValidIpv6(host)
        if (host.all { it.isDigit() || it == '.' }) return isValidIpv4(host)
        // A hex inet_aton spelling (0x7f000001) is not a hostname
        // this app dials: a resolver down the road may read it
        // as the loopback address it spells.
        if (host.startsWith("0x") && host.drop(2).all { it in "0123456789abcdefABCDEF" }) {
            return false
        }
        val labels = host.removeSuffix(".").split('.')
        if (labels.any { it.isEmpty() || it.length > 63 }) return false
        if (labels.last().all { it.isDigit() }) return false
        return labels.all { label ->
            label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        }
    }

    internal fun regionOf(name: String): Region {
        val code = countryCodeOf(name) ?: return Region.UNKNOWN
        return regionOfCountry(code)
    }

    /** The two-letter country code carried by the flag emoji in a config name, or null when the name has none. */
    fun countryCodeOf(name: String): String? {
        var i = 0
        while (i + 1 < name.length) {
            // Regional indicator symbols are surrogate pairs: D83C DDE6..DDFF per letter.
            if (name[i].code == 0xD83C && name[i + 1].code in 0xDDE6..0xDDFF) {
                val first = 'A' + (name[i + 1].code - 0xDDE6)
                if (i + 3 < name.length && name[i + 2].code == 0xD83C && name[i + 3].code in 0xDDE6..0xDDFF) {
                    val second = 'A' + (name[i + 3].code - 0xDDE6)
                    return "$first$second"
                }
                // A lone regional indicator is junk before the
                // real flag, not proof there is none: keep looking.
            }
            i++
        }
        return null
    }

    private fun regionOfCountry(code: String): Region =
        when (code) {
            "US", "CA", "MX" -> Region.NORTH_AMERICA
            in EUROPE_CODES -> Region.EUROPE
            else -> Region.OTHER
        }

    private val EUROPE_CODES =
        setOf(
            "AT",
            "BE",
            "BG",
            "HR",
            "CY",
            "CZ",
            "DK",
            "EE",
            "FI",
            "FR",
            "DE",
            "GR",
            "HU",
            "IE",
            "IT",
            "LV",
            "LT",
            "LU",
            "MT",
            "NL",
            "PL",
            "PT",
            "RO",
            "SK",
            "SI",
            "ES",
            "SE",
            "GB",
            "NO",
            "CH",
            "IS",
            "TR",
            "UA",
            "AL",
            "BA",
            "ME",
            "MK",
            "RS",
            "MD",
            "AD",
            "FO",
            "GG",
            "IM",
            "JE",
            "LI",
            "MC",
            "SM",
            "VA",
            "XK",
        )

    /**
     * Reads one flat field ("add", "port", "ps", "id") from a vmess
     * JSON body, quoted or bare. The key must be followed by its
     * colon, so a value that merely contains the key text is never
     * mistaken for the field, and string escapes decode properly,
     * unicode escapes included.
     */
    internal fun jsonField(
        json: String,
        key: String,
    ): String? {
        var searchFrom = 0
        while (true) {
            val keyAt = json.indexOf("\"$key\"", searchFrom)
            if (keyAt < 0) return null
            var i = keyAt + key.length + 2
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != ':') {
                searchFrom = keyAt + 1
                continue
            }
            i++
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length) return null
            if (json[i] == '"') {
                val out = StringBuilder()
                i++
                while (i < json.length) {
                    val c = json[i]
                    when {
                        c == '\\' && i + 1 < json.length -> {
                            when (val esc = json[i + 1]) {
                                'n' -> out.append('\n')
                                't' -> out.append('\t')
                                'r' -> out.append('\r')
                                'b' -> out.append('\b')
                                'f' -> out.append('\u000C')
                                'u' -> {
                                    val hex = json.substring(i + 2, minOf(i + 6, json.length))
                                    val code = hex.takeIf { it.length == 4 }?.toIntOrNull(16)
                                    if (code != null) {
                                        out.append(code.toChar())
                                        i += 4
                                    } else {
                                        out.append('u')
                                    }
                                }
                                else -> out.append(esc)
                            }
                            i += 2
                        }
                        c == '"' -> return out.toString()
                        else -> {
                            out.append(c)
                            i++
                        }
                    }
                }
                return null
            }
            val start = i
            while (i < json.length && (json[i].isDigit() || json[i] == '-')) i++
            if (i == start) return null
            // A float or exponent where an integer field stands is
            // malformed, never silently truncated to its head.
            if (i < json.length && (json[i] == '.' || json[i] == 'e' || json[i] == 'E')) return null
            return json.substring(start, i)
        }
    }

    /** Strict UTF-8: corrupt bytes refuse instead of becoming replacement characters in a credential. */
    internal fun decodeUtf8Strict(bytes: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    internal fun decodeBase64(text: String): ByteArray? {
        val cleaned = text.filter { !it.isWhitespace() }.replace('-', '+').replace('_', '/')
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        return runCatching { Base64.Default.decode(padded) }.getOrNull()
    }

    internal fun percentDecode(text: String): String {
        if (!text.contains('%')) return text
        val bytes = java.io.ByteArrayOutputStream(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 < text.length) {
                // Hex digits only: toIntOrNull(16) alone would
                // read a sign, turning "%+1" into byte 1.
                val hexText = text.substring(i + 1, i + 3)
                val hex = hexText.takeIf { h -> h.all { it in "0123456789abcdefABCDEF" } }
                    ?.toIntOrNull(16)
                if (hex != null) {
                    bytes.write(hex)
                    i += 3
                    continue
                }
            }
            val end = if (c.isHighSurrogate() && i + 1 < text.length) i + 2 else i + 1
            bytes.write(text.substring(i, end).encodeToByteArray())
            i = end
        }
        return bytes.toByteArray().decodeToString()
    }
}
