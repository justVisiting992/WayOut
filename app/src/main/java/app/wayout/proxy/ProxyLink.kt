package app.wayout.proxy

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

enum class ProxyProtocol { VLESS, VMESS, TROJAN, SHADOWSOCKS, HYSTERIA2 }

enum class Region { NORTH_AMERICA, EUROPE, OTHER, UNKNOWN }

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
 * Parses proxy share links (vless, vmess, trojan, ss, hysteria2) into the metadata the
 * Internal Proxy engine needs for dedupe and priority ranking. The raw link is kept
 * whole: building the core outbound from it is a separate step, so this parser only
 * extracts identity, endpoint, display name and region, and rejects anything malformed.
 */
@OptIn(ExperimentalEncodingApi::class)
object ProxyLink {
    fun parse(rawLink: String): ProxyCandidate? {
        val link = rawLink.trim()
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
     * another cannot. Only verbatim repeats of the same link collapse.
     */
    // Junk guard (slice 3): a list body is a few hundred links.
    // Lines and candidates are capped so a hostile or corrupt
    // body cannot grow memory or the pool without bound; the cap
    // is far above the Collector's published lists.
    private const val MAX_CANDIDATES = 10_000
    private const val MAX_LINE_CHARS = 8_192
    private const val MAX_NAME_CHARS = 256

    fun parseAll(body: String): List<ProxyCandidate> {
        val text = body.trim()
        val lines =
            if (text.contains("://")) {
                text.lines()
            } else {
                decodeBase64(text)?.decodeToString()?.lines() ?: return emptyList()
            }
        val seenRaw = HashSet<String>()
        val parsed = ArrayList<ProxyCandidate>()
        for (line in lines) {
            if (parsed.size >= MAX_CANDIDATES) break
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed.length > MAX_LINE_CHARS) continue
            if (!seenRaw.add(trimmed)) continue
            val candidate = parse(trimmed) ?: continue
            parsed.add(candidate)
        }
        val identitiesPerEndpoint =
            parsed
                .groupBy { "${it.server}:${it.port}" }
                .mapValues { (_, group) -> group.map { it.identity }.toSet().size }
        return parsed.map { it.copy(shares = identitiesPerEndpoint["${it.server}:${it.port}"] ?: 1) }
    }

    private fun parseUriLink(
        raw: String,
        protocol: ProxyProtocol,
        rest: String,
    ): ProxyCandidate? {
        val hash = rest.indexOf('#')
        val name = if (hash >= 0) percentDecode(rest.substring(hash + 1)) else ""
        val beforeFragment = if (hash >= 0) rest.substring(0, hash) else rest
        // The authority ends at the query or at a path slash: harvested links often
        // carry host:port/?query, and query values may themselves contain '@'.
        val authorityEnd =
            listOf(beforeFragment.indexOf('?'), beforeFragment.indexOf('/'))
                .filter { it >= 0 }
                .minOrNull() ?: beforeFragment.length
        val authority = beforeFragment.substring(0, authorityEnd)

        if (protocol == ProxyProtocol.SHADOWSOCKS) return parseShadowsocks(raw, authority, name)

        val at = authority.lastIndexOf('@')
        if (at <= 0) return null
        val userinfo = authority.substring(0, at)
        val hostPort = parseHostPort(authority.substring(at + 1), defaultPort(protocol)) ?: return null
        return candidate(raw, protocol, hostPort, name, "$protocol|${hostPort.first}|${hostPort.second}|$userinfo")
    }

    private fun parseShadowsocks(
        raw: String,
        authority: String,
        name: String,
    ): ProxyCandidate? {
        val at = authority.lastIndexOf('@')
        if (at > 0) {
            val userinfoRaw = authority.substring(0, at)
            val credentials =
                if (userinfoRaw.contains(':')) {
                    percentDecode(userinfoRaw)
                } else {
                    decodeBase64(userinfoRaw)?.decodeToString() ?: return null
                }
            val hostPort = parseHostPort(authority.substring(at + 1), 8388) ?: return null
            return candidate(raw, ProxyProtocol.SHADOWSOCKS, hostPort, name, "ss|${hostPort.first}|${hostPort.second}|$credentials")
        }
        // Legacy form: the whole authority is base64 of method:password@host:port.
        val decoded = decodeBase64(authority)?.decodeToString() ?: return null
        val innerAt = decoded.lastIndexOf('@')
        if (innerAt <= 0) return null
        val hostPort = parseHostPort(decoded.substring(innerAt + 1), 8388) ?: return null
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
        val json = decodeBase64(payload.trim())?.decodeToString() ?: return null
        // PattNG's VmessFmt rejects an empty add, port, id or net
        // outright; a present but unreadable port is malformed,
        // never silently replaced with 443.
        val server = jsonField(json, "add")?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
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
            name = name.take(MAX_NAME_CHARS),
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
            if (host.isEmpty()) return null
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
            return text.lowercase() to defaultPort
        }
        val port = text.substring(colon + 1).toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val host = text.substring(0, colon).lowercase()
        if (host.isEmpty() || host.contains(':')) return null
        return host to port
    }

    private fun defaultPort(protocol: ProxyProtocol): Int =
        when (protocol) {
            ProxyProtocol.SHADOWSOCKS -> 8388
            else -> 443
        }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part -> part.isNotEmpty() && part.all { it.isDigit() } && part.toInt() <= 255 }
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
                return null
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
            return if (i > start) json.substring(start, i) else null
        }
    }

    internal fun decodeBase64(text: String): ByteArray? {
        val cleaned = text.filter { !it.isWhitespace() }.replace('-', '+').replace('_', '/')
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        return runCatching { Base64.Default.decode(padded) }.getOrNull()
    }

    internal fun percentDecode(text: String): String {
        if (!text.contains('%')) return text
        val bytes = ArrayList<Byte>(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 < text.length + 1 && i + 2 <= text.length - 1) {
                val hex = text.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.add(hex.toByte())
                    i += 3
                    continue
                }
            }
            val end = if (c.isHighSurrogate() && i + 1 < text.length) i + 2 else i + 1
            for (b in text.substring(i, end).encodeToByteArray()) bytes.add(b)
            i = end
        }
        return ByteArray(bytes.size) { bytes[it] }.decodeToString()
    }
}
