// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.proxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Turns a parsed share link into the Xray outbound for it, chained through the Aether
 * entry: the outbound carries sockopt.dialerProxy pointing at the local Aether SOCKS
 * outbound, so the config's server is only ever reached inside the MASQUE tunnel.
 *
 * The settings shape is the forked core's flat single-endpoint format (address and
 * port at the top level), not upstream's vnext/servers arrays: the fork's config
 * loader rejects the upstream shape. Verified against the fork's own binary.
 *
 * Field shapes are PattNG's config generation, read line by line
 * (CoreOutboundBuilder.populateTransportSettings and populateTlsSettings,
 * FmtBase.getItemFormQuery, ShadowsocksFmt, Hysteria2Fmt, VmessFmt):
 * transport settings per network (tcp header, ws host, httpupgrade, xhttp
 * with its extra JSON object, h2, grpc with authority and PattNG's idle
 * and health timeouts), TLS settings with serverName, fingerprint, alpn,
 * cipherSuites, curvePreferences, enableSessionResumption, echConfigList,
 * verifyPeerCertByName and pinnedPeerCertSha256, Reality with publicKey,
 * shortId, spiderX and mldsa65Verify, Shadowsocks over a transport and
 * its obfs=http plugin as a tcp http header, Hysteria2 salamander and
 * gecko obfs plus port hopping as finalmask udp masks, and its pin from
 * pinSHA256 or pcs.
 *
 * Named adaptations: the fork removed allowInsecure, so an insecure link
 * (insecure, allowInsecure or allow_insecure set to 1 or true) maps to
 * verifyPeerCertByName carrying the intended server name, the migration
 * the core names, and only while no certificate pin is present, which is
 * PattNG's own condition for allowInsecure. Hysteria2 alpn is forced to
 * h3, as PattNG forces it. VMess alterId has no field in PattNG's
 * generation (it writes aid 0 and the core is AEAD only), so a link with
 * a nonzero aid is rejected plainly instead of silently changed.
 *
 * A field this builder cannot honor rejects the candidate with a named
 * reason, never a silently weaker config: kcp and quic transports, a
 * shadowsocks plugin other than obfs=http, an unknown hysteria2 obfs,
 * finalMask (fm), dialMode, tcpUserTimeout (tut) and an ECH outbound
 * (echOutbound, which needs an appended outbound this builder does not
 * own). Unknown query keys with no config meaning are ignored, as
 * PattNG ignores them.
 *
 * Caller contract: the candidate must be the one ProxyLink.parse
 * produced from its own raw link. The builder re-reads the raw
 * link for credentials and parameters but takes protocol,
 * server and port from the candidate, so a hand-forged or
 * edited candidate can build an outbound that matches neither.
 * The caller also owns the tags: [buildOutboundChecked] always
 * stamps streamSettings.sockopt.dialerProxy with aetherTag,
 * replacing any sockopt the protocol road produced and adding
 * streamSettings when a plain shadowsocks link had none, but
 * it cannot prove an outbound with that tag exists in the
 * caller's config or that the tag is unique. The chain holds
 * only when the caller defines that Aether outbound; an exit
 * server must never be dialed direct from Iran, where the
 * direct road is filtered and exposes the attempt.
 *
 * Credential rule: the built outbound, Parts and every
 * userinfo, password, auth and obfs-password value inside them
 * are credentials. Never log the outbound JSON, a Parts value
 * or a candidate whole. Reject reasons can embed an untrusted
 * parameter value (a flow, method, fingerprint or name from
 * the link), so a reason is for the caller's verdict, not for
 * a log line verbatim.
 *
 * Sections: result and Parts, the checked build and chain
 * stamping, field ordering, unsupported-field refusal, one
 * builder per protocol, shared field gates, tlsSettings,
 * streamSettings with its transport and security roads, the
 * xhttp extra guard, then partsOf link re-parsing.
 */
object OutboundBuilder {

    /**
     * The built outbound, or the plain reason the candidate was
     * rejected. Exactly one is non-null. The outbound carries
     * credentials and must never be logged; see the class doc.
     */
    data class Result(val outbound: JsonObject?, val rejectReason: String?)

    private class Reject(val reason: String) : Exception(reason)

    private fun reject(reason: String): Nothing = throw Reject(reason)

    /**
     * The re-parsed pieces of one raw link. Credential-bearing:
     * userinfo is the id, password or auth, params and vmess can
     * carry pins, keys and passwords, so a Parts value must
     * never be logged. For vmess, params is empty and vmess
     * holds only the whitelisted keys partsOf lifted out; a
     * vmess key outside that list is invisible to every road
     * below, including the unsupported-field refusal.
     */
    private class Parts(
        val userinfo: String,
        val params: Map<String, String>,
        val vmess: Map<String, String>?,
    ) {
        /**
         * One field by name: the vmess JSON value wins when
         * present and non-empty, then the query param. An empty
         * value on either road reads as absent, never as an
         * explicit empty setting.
         */
        fun field(param: String, vmessKey: String = param): String? =
            vmess?.get(vmessKey)?.takeIf { it.isNotEmpty() }
                ?: params[param]?.takeIf { it.isNotEmpty() }
    }

    /** The outbound alone; null on rejection, with the reason
     *  dropped. Prefer the checked road when the reason matters. */
    fun buildOutbound(
        candidate: ProxyCandidate,
        aetherTag: String = "proxy-proxy-1",
        tag: String = "proxy",
    ): JsonObject? = buildOutboundChecked(candidate, aetherTag, tag).outbound

    fun buildOutboundChecked(
        candidate: ProxyCandidate,
        aetherTag: String = "proxy-proxy-1",
        tag: String = "proxy",
        includeMux: Boolean = true,
    ): Result {
        return try {
            if (!ProxyLink.isValidHost(candidate.server) || candidate.port !in 1..65535) {
                reject("server endpoint does not parse")
            }
            val parts = partsOf(candidate) ?: reject("link does not parse")
            rejectUnsupported(parts)
            val outbound =
                when (candidate.protocol) {
                    ProxyProtocol.VLESS -> vless(candidate, parts)
                    ProxyProtocol.VMESS -> vmess(candidate, parts)
                    ProxyProtocol.TROJAN -> trojan(candidate, parts)
                    ProxyProtocol.SHADOWSOCKS -> shadowsocks(candidate, parts)
                    ProxyProtocol.HYSTERIA2 -> hysteria2(candidate, parts)
                }
            Result(
                buildJsonObject {
                    for ((key, value) in outbound) {
                        when (key) {
                            "tag" -> put("tag", tag)
                            // PattNG's ensureSockopt: dialerProxy lives inside
                            // streamSettings.sockopt, never at the outbound's
                            // top level. A top-level sockopt is an unknown field
                            // the core ignores, so the config server would be
                            // dialed directly, outside the Aether tunnel.
                            "settings" -> put("settings", reorder(value as JsonObject, SETTINGS_ORDER))
                            "streamSettings" -> put(
                                "streamSettings",
                                buildJsonObject {
                                    val ordered = reorder(value as JsonObject, STREAM_ORDER)
                                    for ((streamKey, streamValue) in ordered) {
                                        if (streamKey == "sockopt") continue
                                        val nestedOrder = NESTED_ORDER[streamKey]
                                        if (nestedOrder != null && streamValue is JsonObject) {
                                            put(streamKey, reorder(streamValue, nestedOrder))
                                        } else {
                                            put(streamKey, streamValue)
                                        }
                                    }
                                    put("sockopt", buildJsonObject { put("dialerProxy", aetherTag) })
                                },
                            )
                            else -> put(key, value)
                        }
                    }
                    // PattNG serving emits mux explicitly disabled;
                    // speedtest trimming removes mux entirely.
                    if (includeMux) {
                        put("mux", buildJsonObject { put("enabled", false); put("concurrency", -1) })
                    }
                    if ("streamSettings" !in outbound) {
                        put(
                            "streamSettings",
                            buildJsonObject {
                                put("sockopt", buildJsonObject { put("dialerProxy", aetherTag) })
                            },
                        )
                    }
                },
                null,
            )
        } catch (e: Reject) {
            Result(null, e.reason)
        }
    }

    // PattNG DTO serialization order (V2rayConfig.kt): Gson emits
    // fields in declaration order, nulls absent.
    private val SETTINGS_ORDER = listOf(
        "address", "port", "level", "email", "userLevel", "user", "pass",
        "headers", "id", "security", "encryption", "flow", "password",
        "method", "version",
    )
    private val STREAM_ORDER = listOf(
        "network", "method", "security", "rawSettings", "tcpSettings",
        "kcpSettings", "wsSettings", "httpupgradeSettings", "xhttpSettings",
        "httpSettings", "tlsSettings", "quicSettings", "realitySettings",
        "grpcSettings", "hysteriaSettings", "masqueSettings",
        "xdriveSettings", "finalmask", "dsSettings", "sockopt",
    )
    private val NESTED_ORDER = mapOf(
        "wsSettings" to listOf("path", "host", "headers"),
        "httpupgradeSettings" to listOf("path", "host"),
        "xhttpSettings" to listOf("path", "host", "mode", "extra"),
        "httpSettings" to listOf("host", "path"),
        "tlsSettings" to listOf(
            "allowInsecure", "serverName", "alpn", "fingerprint",
            "cipherSuites", "curvePreferences", "enableSessionResumption",
            "echConfigList", "verifyPeerCertByName", "pinnedPeerCertSha256",
        ),
        "realitySettings" to listOf(
            "allowInsecure", "serverName", "fingerprint", "publicKey",
            "shortId", "spiderX", "mldsa65Verify",
        ),
    )

    private fun reorder(obj: JsonObject, order: List<String>): JsonObject = buildJsonObject {
        for (key in order) obj[key]?.let { put(key, it) }
        for ((key, value) in obj) if (key !in order) put(key, value)
    }

    /** Fields with config meaning that this builder does not honor reject the candidate by name. */
    private fun rejectUnsupported(parts: Parts) {
        if (!parts.field("fm").isNullOrEmpty()) reject("finalMask (fm) not supported")
        if (!parts.field("dialMode").isNullOrEmpty()) reject("dialMode not supported")
        if (!parts.field("tut").isNullOrEmpty()) reject("tcpUserTimeout (tut) not supported")
        if (!parts.field("echOutbound").isNullOrEmpty()) reject("echOutbound not supported")
    }

    private fun vless(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject {
        if (parts.userinfo.isEmpty()) reject("vless id missing")
        val encryption = parts.params["encryption"]?.takeIf { it.isNotEmpty() } ?: "none"
        if (encryption != "none" &&
            !(encryption.startsWith("mlkem768x25519plus") && encryption.length <= 1024 &&
                encryption.none { it.code <= 32 || it.code == 127 })
        ) {
            reject("vless encryption $encryption not supported")
        }
        val stream = streamSettings(candidate, parts, networkParam(parts, "tcp"))
        return buildJsonObject {
            put("tag", "proxy")
            put("protocol", "vless")
            put(
                "settings",
                buildJsonObject {
                    put("address", candidate.server)
                    put("port", candidate.port)
                    put("id", parts.userinfo)
                    put("encryption", encryption)
                    flow(parts)?.let { put("flow", it) }
                },
            )
            put("streamSettings", stream)
        }
    }

    /** The flows the core speaks; an unknown flow rejects plainly instead of failing the core load. */
    private fun flow(parts: Parts): String? {
        val flow = parts.params["flow"]?.takeIf { it.isNotEmpty() } ?: return null
        if (flow !in setOf("xtls-rprx-vision", "xtls-rprx-vision-udp443")) {
            reject("flow $flow not supported")
        }
        return flow
    }

    private fun vmess(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject {
        val fields = parts.vmess ?: reject("vmess body does not parse")
        // PattNG writes aid 0 and its generation has no alterId
        // field: a nonzero aid names the legacy non-AEAD mode the
        // core no longer speaks, so the candidate is refused
        // instead of silently rebuilt as AEAD.
        val aid = fields["aid"]?.takeIf { it.isNotEmpty() }
        if (aid != null && aid != "0") reject("vmess alterId $aid not supported")
        val stream = streamSettings(candidate, parts, fields["net"] ?: "tcp")
        return buildJsonObject {
            put("tag", "proxy")
            put("protocol", "vmess")
            put(
                "settings",
                buildJsonObject {
                    put("address", candidate.server)
                    put("port", candidate.port)
                    put("id", fields["id"]?.takeIf { it.isNotEmpty() } ?: reject("vmess id missing"))
                    val scy = fields["scy"]?.takeIf { it.isNotEmpty() }?.lowercase() ?: "auto"
                    if (scy !in setOf("auto", "aes-128-gcm", "chacha20-poly1305", "none", "zero")) {
                        reject("vmess security $scy not supported")
                    }
                    put("security", scy)
                },
            )
            put("streamSettings", stream)
        }
    }

    private fun trojan(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject {
        if (parts.userinfo.isEmpty()) reject("trojan password missing")
        val stream = streamSettings(candidate, parts, networkParam(parts, "tcp"))
        return buildJsonObject {
            put("tag", "proxy")
            put("protocol", "trojan")
            put(
                "settings",
                buildJsonObject {
                    put("address", candidate.server)
                    put("port", candidate.port)
                    put("password", parts.userinfo)
                    // PattNG's trojan settings carry flow too.
                    flow(parts)?.let { put("flow", it) }
                },
            )
            put("streamSettings", stream)
        }
    }

    private fun shadowsocks(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject {
        val colon = parts.userinfo.indexOf(':')
        if (colon <= 0 || colon == parts.userinfo.lastIndex) {
            reject("shadowsocks credentials do not parse")
        }
        // PattNG's ShadowsocksFmt: the one plugin it honors is
        // obfs=http, which becomes a tcp http header with the
        // plugin's obfs-host and path. Any other plugin rejects.
        val plugin = parts.params["plugin"]?.takeIf { it.isNotEmpty() }
        var pluginHost: String? = null
        var pluginPath: String? = null
        if (plugin != null) {
            // Exact SIP003 shape: the plugin name first, then
            // key=value pairs, obfs exactly http, no unknown or
            // duplicated keys. A substring match would let
            // plugin=evil;obfs=http or obfs=httpx through.
            val segments = plugin.split(';')
            if (segments.first() !in setOf("obfs-local", "obfs")) {
                reject("shadowsocks plugin not supported")
            }
            var obfsMode: String? = null
            val seenKeys = HashSet<String>()
            for (pair in segments.drop(1)) {
                val eq = pair.indexOf('=')
                if (eq <= 0) reject("shadowsocks plugin not supported")
                val key = pair.substring(0, eq)
                if (!seenKeys.add(key)) reject("shadowsocks plugin not supported")
                when (key) {
                    "obfs" -> obfsMode = pair.substring(eq + 1)
                    "obfs-host" -> pluginHost = pair.substring(eq + 1)
                    "path" -> pluginPath = pair.substring(eq + 1)
                    else -> reject("shadowsocks plugin not supported")
                }
            }
            if (obfsMode != "http") reject("shadowsocks plugin not supported")
            if (pluginHost != null && !ProxyLink.isValidHost(pluginHost.lowercase())) {
                reject("shadowsocks plugin obfs-host not supported")
            }
            if (pluginPath != null && (pluginPath.any { it.code < 32 || it.code == 127 } ||
                    !pluginPath.startsWith("/"))
            ) {
                reject("shadowsocks plugin path not supported")
            }
        }
        // A transport or security in the link is honored through
        // the same stream settings PattNG's shadowsocks builder
        // populates; a plain link carries none.
        val hasTransport = plugin != null ||
            parts.params.keys.any { it in TRANSPORT_PARAMS }
        return buildJsonObject {
            put("tag", "proxy")
            put("protocol", "shadowsocks")
            put(
                "settings",
                buildJsonObject {
                    put("address", candidate.server)
                    put("port", candidate.port)
                    val method = parts.userinfo.substring(0, colon).lowercase()
                    if (method !in SS_METHODS) reject("shadowsocks method $method not supported")
                    put("method", method)
                    put("password", parts.userinfo.substring(colon + 1))
                },
            )
            if (hasTransport) {
                val effective = if (plugin != null) {
                    Parts(
                        parts.userinfo,
                        parts.params + mapOf(
                            "type" to "tcp",
                            "headerType" to "http",
                            "host" to (pluginHost ?: ""),
                            "path" to (pluginPath ?: ""),
                        ),
                        null,
                    )
                } else {
                    parts
                }
                put("streamSettings", streamSettings(candidate, effective, networkParam(effective, "tcp")))
            }
        }
    }

    private val SS_METHODS = setOf(
        "aes-128-gcm", "aes-256-gcm", "chacha20-poly1305", "xchacha20-poly1305",
        "aes-128-ctr", "aes-256-ctr", "aes-128-cfb", "aes-256-cfb",
        "chacha20", "chacha20-ietf", "chacha20-ietf-poly1305", "rc4-md5",
        "plain", "none",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm",
        "2022-blake3-chacha20-poly1305",
    )

    private val TRANSPORT_PARAMS = setOf(
        "type", "network", "security", "headerType", "host", "path", "sni", "fp",
        "alpn", "serviceName", "authority", "mode", "extra", "pbk", "sid", "spx",
        "pcs", "pinSHA256", "ech", "vcn", "insecure", "allowInsecure", "allow_insecure",
    )

    private fun hysteria2(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject {
        val params = parts.params
        if (parts.userinfo.isEmpty()) reject("hysteria2 auth missing")
        val security = params["security"]?.takeIf { it.isNotEmpty() }?.lowercase() ?: "tls"
        if (security != "tls") reject("hysteria2 security $security not supported")
        // PattNG Hysteria2Fmt plus populateTransportSettings: obfs
        // salamander or gecko with its password becomes a
        // finalmask udp mask, mport becomes the udphop mask, and
        // the pin travels as pinSHA256 (or pcs) into
        // pinnedPeerCertSha256. Obfs without its password, or an
        // obfs kind PattNG does not build, rejects plainly.
        val obfs = params["obfs"]?.takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
        val obfsPassword = params["obfs-password"]?.takeIf { it.isNotEmpty() }
        if (obfs != null && obfsPassword == null) reject("hysteria2 obfs without obfs-password")
        if (obfs != null && obfs.lowercase() !in setOf("salamander", "gecko")) {
            reject("hysteria2 obfs $obfs not supported")
        }
        val masks = buildJsonArray {
            if (obfs != null) {
                add(
                    buildJsonObject {
                        put("type", "salamander")
                        put(
                            "settings",
                            buildJsonObject {
                                put("password", obfsPassword)
                                if (obfs.equals("gecko", ignoreCase = true)) {
                                    val min = params["minPacketSize"]?.let {
                                        it.toIntOrNull() ?: reject("hysteria2 gecko packet size not supported")
                                    } ?: 512
                                    val max = params["maxPacketSize"]?.let {
                                        it.toIntOrNull() ?: reject("hysteria2 gecko packet size not supported")
                                    } ?: 1200
                                    if (min !in 1..65535 || max !in 1..65535 || min > max) {
                                        reject("hysteria2 gecko packet size $min-$max not supported")
                                    }
                                    put("packetSize", "$min-$max")
                                }
                            },
                        )
                    },
                )
            }
            params["mport"]?.takeIf { it.isNotEmpty() }?.let { mport ->
                if (!isValidPortHopping(mport)) reject("hysteria2 mport $mport not supported")
                add(
                    buildJsonObject {
                        put("type", "udphop")
                        put(
                            "settings",
                            buildJsonObject {
                                put("mode", "intervallocal,intervalremote")
                                put("interval", hopInterval(params["hopInterval"]))
                                put("remotePorts", mport)
                            },
                        )
                    },
                )
            }
        }
        return buildJsonObject {
            put("tag", "proxy")
            put("protocol", "hysteria")
            put(
                "settings",
                buildJsonObject {
                    put("version", 2)
                    put("address", candidate.server)
                    put("port", candidate.port)
                },
            )
            put(
                "streamSettings",
                buildJsonObject {
                    put("network", "hysteria")
                    put("security", "tls")
                    put("tlsSettings", tlsSettings(candidate, parts, forceAlpn = "h3"))
                    put(
                        "hysteriaSettings",
                        buildJsonObject {
                            put("version", 2)
                            put("auth", parts.userinfo)
                        },
                    )
                    put(
                        "finalmask",
                        buildJsonObject {
                            put("udp", masks)
                            put("quicParams", buildJsonObject { })
                        },
                    )
                },
            )
        }
    }

    /** mport is a comma list of ports and port ranges; anything else would fail the core load whole. */
    private fun isValidPortHopping(mport: String): Boolean =
        mport.split(',').all { item ->
            val bounds = item.trim().split('-')
            when (bounds.size) {
                1 -> bounds[0].trim().toIntOrNull()?.let { it in 1..65535 } == true
                2 -> {
                    val start = bounds[0].trim().toIntOrNull()
                    val end = bounds[1].trim().toIntOrNull()
                    start != null && end != null && start in 1..65535 && end in start..65535
                }
                else -> false
            }
        }

    /** PattNG's port hopping interval rule: a single value under 5 or an unreadable range falls back to 30. */
    private fun hopInterval(raw: String?): String {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return "30"
        val single = value.toIntOrNull()
        if (single != null) return if (single < 5) "30" else value
        val bounds = value.split('-')
        if (bounds.size == 2) {
            val start = bounds[0].trim().toIntOrNull()
            val end = bounds[1].trim().toIntOrNull()
            if (start != null && end != null) {
                val minStart = maxOf(5, start)
                val minEnd = maxOf(minStart, end)
                return "$minStart-$minEnd"
            }
        }
        return "30"
    }

    private fun networkParam(
        parts: Parts,
        fallback: String,
    ): String = parts.vmess?.get("net")?.takeIf { it.isNotEmpty() }
        ?: parts.params["type"]?.takeIf { it.isNotEmpty() }
        ?: parts.params["network"]?.takeIf { it.isNotEmpty() }
        ?: fallback

    /**
     * PattNG's insecure reading (FmtBase.getItemFormQuery): the
     * three key spellings, 1 means on. Adaptation named in the
     * class doc: true is honored exactly like 1, and a value that
     * is neither on nor off rejects instead of guessing.
     */
    private fun insecure(parts: Parts): Boolean {
        var on = false
        for (key in listOf("insecure", "allowInsecure", "allow_insecure")) {
            val value = parts.field(key) ?: continue
            when (value.lowercase()) {
                "1", "true" -> on = true
                "0", "false" -> Unit
                else -> reject("insecure value $value not understood")
            }
        }
        return on
    }

    /** PattNG's pinnedCA256: pcs in the query, pinSHA256 in hysteria2 links. */
    private fun pin(parts: Parts): String? =
        parts.field("pcs") ?: parts.field("pinSHA256")

    /**
     * PattNG's populateTlsSettings field set. allowInsecure is
     * the one field not copied: the fork removed it, so insecure
     * maps to verifyPeerCertByName as the class doc names, and
     * only while no pin is present, PattNG's condition. An
     * explicit vcn always lands as verifyPeerCertByName.
     */
    private val FINGERPRINTS = setOf(
        "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq",
        "random", "randomized", "chrome_psk", "chrome_psk_shuffle",
        "chrome_padding_psk_shuffle", "chrome_pq", "chrome_pq_psk",
    )

    /** A fingerprint the core speaks, exact: a junk value fails the core load whole. */
    private fun fingerprint(parts: Parts): String? {
        val fp = parts.field("fp") ?: return null
        val lower = fp.lowercase()
        if (lower !in FINGERPRINTS) reject("fingerprint $fp not supported")
        return lower
    }

    /** An SNI or verify name: a real hostname or IP literal, no wildcard, no controls. */
    private fun serverNameValue(raw: String, what: String): String {
        val value = raw.trim().lowercase()
        if (value.isEmpty() || value.startsWith("*.") || !ProxyLink.isValidHost(value)) {
            reject("$what $raw not supported")
        }
        return value
    }

    /** ALPN tokens, exact framing: short printable tokens, a few at most. */
    private fun alpnList(raw: String): List<String> {
        val tokens = raw.split(',').map { it.trim() }
        if (tokens.isEmpty() || tokens.size > 8 || tokens.any { token ->
                token.isEmpty() || token.length > 32 ||
                    token.any { it.code <= 32 || it.code >= 127 || it in ",;\"" }
            }
        ) {
            reject("alpn $raw not supported")
        }
        return tokens
    }

    /** A certificate pin: 64 hex digits (colons allowed) or base64 of 32 bytes. */
    private fun pinValue(raw: String): String {
        val compact = raw.replace(":", "").trim()
        if (compact.length == 64 && compact.all { it in "0123456789abcdefABCDEF" }) {
            return raw.trim()
        }
        val decoded = ProxyLink.decodeBase64(raw.trim())
        if (decoded != null && decoded.size == 32) return raw.trim()
        reject("certificate pin not supported")
    }

    /**
     * TLS settings contract. SNI falls back in order: the sni
     * field, the transport host the stream road captured, then
     * the server itself when it is a domain, never a bare IP,
     * and every name passes the hostname gate. The pin reads
     * pcs before pinSHA256 and must be 64 hex digits or base64
     * of 32 bytes. verifyPeerCertByName is the explicit vcn
     * when present; otherwise an insecure flag maps to it only
     * while no pin stands, naming the SNI or the server, so a
     * pinned link never also weakens name verification. A
     * forced ALPN (hysteria2 h3) replaces the link alpn whole;
     * the link value is not read. Fingerprint, ALPN tokens,
     * cipher suites, curve names, session resumption and the
     * ECH list are each gated to the shapes the core accepts,
     * and a value outside them rejects instead of failing the
     * core load or silently dropping a security field.
     */
    private fun tlsSettings(
        candidate: ProxyCandidate,
        parts: Parts,
        sniExt: String? = null,
        forceAlpn: String? = null,
    ): JsonObject {
        // PattNG populateTlsSettings: the SNI falls back to the
        // transport host, then to the server itself when it is a
        // domain, never to a bare IP.
        val sni = (parts.field("sni") ?: sniExt?.takeIf { it.isNotEmpty() }
            ?: candidate.server.takeIf { !candidate.serverIsIp })
            ?.let { serverNameValue(it, "sni") }
        val pinned = pin(parts)?.let { pinValue(it) }
        return buildJsonObject {
            sni?.let { put("serverName", it) }
            fingerprint(parts)?.let { put("fingerprint", it) }
            val alpn = forceAlpn ?: parts.field("alpn")
            alpn?.let {
                put(
                    "alpn",
                    buildJsonArray {
                        alpnList(it).forEach { a -> add(JsonPrimitive(a)) }
                    },
                )
            }
            parts.field("cs")?.let { cs ->
                if (cs.length > 512 || cs.any { c -> c.code < 32 || c.code == 127 }) {
                    reject("cipherSuites not supported")
                }
                put("cipherSuites", cs)
            }
            parts.field("cp")?.let { cp ->
                val curves = cp.split(',').map { a -> a.trim() }
                if (curves.isEmpty() || curves.size > 16 || curves.any { curve ->
                        curve.isEmpty() || curve.any { c -> !c.isLetterOrDigit() && c !in "-_" }
                    }
                ) {
                    reject("curvePreferences not supported")
                }
                put(
                    "curvePreferences",
                    buildJsonArray {
                        curves.forEach { a -> add(JsonPrimitive(a)) }
                    },
                )
            }
            when (parts.field("esr")?.lowercase()) {
                null, "0", "false" -> Unit
                "1", "true" -> put("enableSessionResumption", true)
                else -> reject("esr ${parts.field("esr")} not supported")
            }
            parts.field("ech")?.let { ech ->
                // An ECH config list is base64; junk here would
                // fail the core or silently disable ECH.
                val decoded = ProxyLink.decodeBase64(ech.trim())
                if (ech.length > 8192 || decoded == null || decoded.isEmpty()) {
                    reject("ech config list not supported")
                }
                put("echConfigList", ech.trim())
            }
            val verifyByName = parts.field("vcn")?.let { serverNameValue(it, "vcn") }
                ?: if (insecure(parts) && pinned == null) sni ?: candidate.server else null
            verifyByName?.let { put("verifyPeerCertByName", it) }
            pinned?.let { put("pinnedPeerCertSha256", it) }
        }
    }

    /**
     * Stream settings contract. Network aliases normalize to
     * the core names (raw to tcp, splithttp to xhttp, http and
     * h2 to h2); kcp, quic and any unknown transport reject.
     * Security defaults are per protocol: trojan is tls unless
     * the link says otherwise, vmess reads its tls field, the
     * rest default to none, and only none, tls and reality
     * stand. Fields belonging to the other security road
     * reject by name instead of being dropped into a weaker
     * outbound, and flow stands only on tls or reality over
     * tcp. Transport host and path read the vmess fields
     * before the query params; the captured transport host is
     * only the SNI fallback, never an override of an explicit
     * sni. security none emits no security key at all, which
     * is the fork core's plain road. The xhttp extra object is
     * untrusted JSON passed through to the core except the
     * forbidden routing keys, which reject at any depth.
     * This road never writes sockopt; the checked build stamps
     * the dialerProxy chain over whatever stands here.
     */
    private fun streamSettings(
        candidate: ProxyCandidate,
        parts: Parts,
        networkRaw: String,
    ): JsonObject {
        val params = parts.params
        val fields = parts.vmess
        val network =
            when (networkRaw.lowercase()) {
                "tcp", "raw" -> "tcp"
                "ws" -> "ws"
                "httpupgrade" -> "httpupgrade"
                "grpc" -> "grpc"
                "xhttp", "splithttp" -> "xhttp"
                "http", "h2" -> "h2"
                else -> reject("transport $networkRaw not supported")
            }
        val security =
            when {
                candidate.protocol == ProxyProtocol.VMESS ->
                    when (fields?.get("tls")?.trim()?.lowercase()) {
                        null, "", "none", "false", "0" -> "none"
                        // Panel spellings of the same TLS road.
                        "tls", "ssl", "true", "1" -> "tls"
                        else -> reject("vmess tls ${fields?.get("tls")} not supported")
                    }
                // PattNG TrojanFmt: a trojan link without a
                // security parameter is TLS, its implicit road.
                candidate.protocol == ProxyProtocol.TROJAN ->
                    params["security"]?.takeIf { it.isNotEmpty() }?.lowercase() ?: "tls"
                else -> params["security"]?.takeIf { it.isNotEmpty() }?.lowercase() ?: "none"
            }
        if (security != "none" && security != "tls" && security != "reality") {
            reject("security $security not supported")
        }
        // Fields of the other security road are never silently
        // dropped: a pin or ECH list under reality, or a reality
        // key under TLS, would build a weaker outbound than the
        // link asks for.
        if (security == "reality") {
            for (key in listOf("alpn", "cs", "cp", "ech", "vcn", "pcs", "pinSHA256", "esr")) {
                if (!parts.field(key).isNullOrEmpty()) reject("$key with reality not supported")
            }
            if (insecure(parts)) reject("insecure with reality not supported")
        } else {
            for (key in listOf("pbk", "sid", "spx", "pqv")) {
                if (!parts.field(key).isNullOrEmpty()) reject("$key without reality not supported")
            }
        }
        if (security == "none") {
            // A pin, ECH list, verify name or insecure flag
            // under security=none would be silently dropped,
            // building a weaker outbound than the link asks
            // for. Refuse by name instead.
            for (key in listOf("pcs", "pinSHA256", "ech", "vcn", "cs", "cp", "esr")) {
                if (!parts.field(key).isNullOrEmpty()) reject("$key with security none not supported")
            }
            if (insecure(parts)) reject("insecure with security none not supported")
        }
        if (!parts.params["flow"].isNullOrEmpty() &&
            (security == "none" || network != "tcp")
        ) {
            reject("flow needs tls or reality over tcp")
        }

        val host = fields?.get("host")?.takeIf { it.isNotEmpty() } ?: params["host"]?.takeIf { it.isNotEmpty() }
        val path = fields?.get("path")?.takeIf { it.isNotEmpty() } ?: params["path"]?.takeIf { it.isNotEmpty() }
        var sniExt: String? = null

        return buildJsonObject {
            put("network", network)
            when (network) {
                "tcp" -> {
                    val headerType = (fields?.get("type")?.takeIf { it.isNotEmpty() }
                        ?: params["headerType"]?.takeIf { it.isNotEmpty() } ?: "none").lowercase()
                    if (headerType != "none" && headerType != "http") {
                        reject("tcp headerType $headerType not supported")
                    }
                    put(
                        "tcpSettings",
                        buildJsonObject {
                            put(
                                "header",
                                buildJsonObject {
                                    put("type", headerType)
                                    if (headerType == "http") {
                                        // PattNG createTcpHttpRequest: comma
                                        // lists for Host and path, its
                                        // browser request headers.
                                        val hosts = host.orEmpty().split(',')
                                            .map { it.trim() }.filter { it.isNotEmpty() }
                                        val paths = path.orEmpty().split(',')
                                            .map { it.trim() }.filter { it.isNotEmpty() }
                                        sniExt = hosts.firstOrNull()
                                        put(
                                            "request",
                                            buildJsonObject {
                                                put("version", "1.1")
                                                put("method", "GET")
                                                put(
                                                    "path",
                                                    buildJsonArray {
                                                        (paths.ifEmpty { listOf("/") })
                                                            .forEach { add(JsonPrimitive(it)) }
                                                    },
                                                )
                                                put(
                                                    "headers",
                                                    buildJsonObject {
                                                        if (hosts.isNotEmpty()) {
                                                            put(
                                                                "Host",
                                                                buildJsonArray {
                                                                    hosts.forEach { add(JsonPrimitive(it)) }
                                                                },
                                                            )
                                                        }
                                                        put(
                                                            "User-Agent",
                                                            buildJsonArray {
                                                                add(
                                                                    JsonPrimitive(
                                                                        "Mozilla/5.0 (Linux; Android 10; K) " +
                                                                            "AppleWebKit/537.36 (KHTML, like Gecko) " +
                                                                            "Chrome/126.0.6478.122 Mobile Safari/537.36",
                                                                    ),
                                                                )
                                                            },
                                                        )
                                                        put(
                                                            "Accept-Encoding",
                                                            buildJsonArray { add(JsonPrimitive("gzip, deflate")) },
                                                        )
                                                        put("Connection", JsonPrimitive("keep-alive"))
                                                        put("Pragma", JsonPrimitive("no-cache"))
                                                    },
                                                )
                                            },
                                        )
                                    } else {
                                        sniExt = host
                                    }
                                },
                            )
                        },
                    )
                }
                "ws" -> {
                    sniExt = host
                    put(
                        "wsSettings",
                        buildJsonObject {
                            // PattNG's ws shape: the host field, not a
                            // headers map.
                            put("host", host ?: "")
                            put("path", path ?: "/")
                        },
                    )
                }
                "httpupgrade" -> {
                    sniExt = host
                    put(
                        "httpupgradeSettings",
                        buildJsonObject {
                            put("host", host ?: "")
                            put("path", path ?: "/")
                        },
                    )
                }
                "grpc" -> {
                    // PattNG: serviceName and authority from the
                    // query, vmess carries them as path and host,
                    // multiMode from mode, its two timeouts, and
                    // the authority doubles as the SNI fallback.
                    val authority = params["authority"]?.takeIf { it.isNotEmpty() }
                        ?: if (fields != null) host else null
                    sniExt = authority
                    put(
                        "grpcSettings",
                        buildJsonObject {
                            val service = params["serviceName"]?.takeIf { it.isNotEmpty() }
                                ?: path?.removePrefix("/") ?: ""
                            val grpcMode = params["mode"]?.takeIf { it.isNotEmpty() }?.lowercase()
                                ?: fields?.get("type")?.takeIf { it.isNotEmpty() }?.lowercase()
                            if (grpcMode != null && grpcMode !in setOf("multi", "gun")) {
                                reject("grpc mode $grpcMode not supported")
                            }
                            put("multiMode", grpcMode == "multi")
                            put("serviceName", service)
                            put("authority", authority ?: "")
                            put("idle_timeout", 60)
                            put("health_check_timeout", 20)
                        },
                    )
                }
                "xhttp" -> {
                    sniExt = host
                    put(
                        "xhttpSettings",
                        buildJsonObject {
                            put("host", host ?: "")
                            put("path", path ?: "/")
                            params["mode"]?.takeIf { it.isNotEmpty() }?.let { mode ->
                                if (mode.lowercase() !in setOf("auto", "stream-one", "stream-up", "packet-up")) {
                                    reject("xhttp mode $mode not supported")
                                }
                                put("mode", mode.lowercase())
                            }
                            // PattNG parses extra as a JSON object
                            // (JsonUtil.parseString). An extra that
                            // is not one rejects the candidate
                            // instead of being dropped.
                            params["extra"]?.takeIf { it.isNotEmpty() }?.let { extra ->
                                // Bounded before parsing: a hostile
                                // extra is untrusted JSON, and its
                                // parse plus the guard walk below
                                // are recursive. Real extras are
                                // small tuning objects.
                                if (extra.length > 16_384) {
                                    reject("xhttp extra too large")
                                }
                                val parsed = runCatching {
                                    Json.parseToJsonElement(extra) as? JsonObject
                                }.getOrNull() ?: reject("xhttp extra is not a JSON object")
                                // WayOut chaining axiom: an xhttp
                                // downloadSettings block dials its
                                // own address, and a sockopt or
                                // dialerProxy inside extra could
                                // route around the Aether entry.
                                // Neither is honored; both reject.
                                if (containsForbiddenExtraKey(parsed)) {
                                    reject("xhttp extra downloadSettings or sockopt not supported")
                                }
                                put("extra", parsed)
                            }
                        },
                    )
                }
                "h2" -> {
                    val hosts = host.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    sniExt = hosts.firstOrNull()
                    put(
                        "httpSettings",
                        buildJsonObject {
                            put(
                                "host",
                                buildJsonArray { hosts.forEach { add(JsonPrimitive(it)) } },
                            )
                            put("path", path ?: "/")
                        },
                    )
                }
            }
            when (security) {
                "tls" -> {
                    put("security", "tls")
                    put("tlsSettings", tlsSettings(candidate, parts, sniExt))
                }
                "reality" -> {
                    put("security", "reality")
                    put(
                        "realitySettings",
                        buildJsonObject {
                            val sni = (parts.field("sni") ?: sniExt?.takeIf { it.isNotEmpty() }
                                ?: candidate.server.takeIf { !candidate.serverIsIp })
                                ?.let { serverNameValue(it, "sni") }
                            sni?.let { put("serverName", it) }
                            fingerprint(parts)?.let { put("fingerprint", it) }
                            // A reality link without its public key
                            // cannot connect; refuse it by name
                            // instead of building a dead outbound.
                            // The key is base64url of 32 bytes,
                            // exact: anything else fails the core.
                            val pbk = params["pbk"]?.takeIf { it.isNotEmpty() }
                                ?: reject("reality publicKey (pbk) missing")
                            val pbkBytes = ProxyLink.decodeBase64(pbk.trim())
                            if (pbkBytes == null || pbkBytes.size != 32) {
                                reject("reality publicKey (pbk) not supported")
                            }
                            put("publicKey", pbk.trim())
                            params["sid"]?.takeIf { it.isNotEmpty() }?.let { sid ->
                                // Short ID is hex, at most 8 bytes.
                                if (sid.length > 16 || sid.length % 2 != 0 ||
                                    sid.any { it !in "0123456789abcdefABCDEF" }
                                ) {
                                    reject("reality shortId (sid) not supported")
                                }
                                put("shortId", sid.lowercase())
                            }
                            // Query values arrive percent-decoded
                            // once, PattNG's decodeURIComponent in
                            // getQueryParam; spiderX is written as
                            // decoded, never decoded twice.
                            params["spx"]?.takeIf { it.isNotEmpty() }?.let { spx ->
                                if (spx.length > 512 || spx.any { it.code < 32 || it.code == 127 }) {
                                    reject("reality spiderX (spx) not supported")
                                }
                                put("spiderX", spx)
                            }
                            params["pqv"]?.takeIf { it.isNotEmpty() }?.let { pqv ->
                                if (pqv.length > 8192 || ProxyLink.decodeBase64(pqv.trim()) == null) {
                                    reject("reality mldsa65Verify (pqv) not supported")
                                }
                                put("mldsa65Verify", pqv.trim())
                            }
                        },
                    )
                }
            }
        }
    }

    // Case-insensitive on purpose: the core is Go, and Go's
    // JSON decoder matches object keys to struct fields
    // case-insensitively, so "DownloadSettings" or "SOCKOPT"
    // in an untrusted extra would bind exactly like the
    // canonical spelling and dial around the Aether entry.
    // The guard must judge the key the way the core reads it.
    private fun containsForbiddenExtraKey(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.any { (key, value) ->
            key.lowercase() in setOf("downloadsettings", "sockopt", "dialerproxy") ||
                containsForbiddenExtraKey(value)
        }
        is JsonArray -> element.any { containsForbiddenExtraKey(it) }
        else -> false
    }

    /**
     * Re-reads the candidate raw link into Parts, or null when
     * it no longer parses. Query values percent-decode exactly
     * once and a duplicated query key rejects, since picking
     * one by position could pick the weaker security road.
     * The fragment, the display name, never enters Parts.
     */
    private fun partsOf(candidate: ProxyCandidate): Parts? {
        val raw = candidate.raw.trim()
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd <= 0) return null
        val rest = raw.substring(schemeEnd + 3)
        if (candidate.protocol == ProxyProtocol.VMESS) {
            val payload = rest.substringBefore('#').trim()
            val json = ProxyLink.decodeBase64(payload)?.let { ProxyLink.decodeUtf8Strict(it) } ?: return null
            val keys = listOf(
                "v", "ps", "add", "port", "id", "aid", "scy", "net", "type", "host",
                "path", "tls", "sni", "alpn", "fp", "cs", "cp", "esr", "insecure",
                "allowInsecure", "allow_insecure", "ech", "vcn", "pcs", "dialMode", "tut",
                // fm and echOutbound are lifted only so
                // rejectUnsupported can refuse them by name.
                // Left off this list they were invisible, and a
                // vmess link asking for finalMask or an ECH
                // outbound was silently built without it:
                // weaker TLS than the link requested, on a road
                // where DPI reads exactly that difference.
                "fm", "echOutbound",
            )
            val map = HashMap<String, String>()
            for (key in keys) ProxyLink.jsonField(json, key)?.let { map[key] = it }
            return Parts(map["id"] ?: "", emptyMap(), map)
        }
        val noFragment = rest.substringBefore('#')
        val query = noFragment.substringAfter('?', "")
        val params = LinkedHashMap<String, String>()
        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val key = ProxyLink.percentDecode(if (eq < 0) pair else pair.substring(0, eq))
                // A duplicated key is ambiguous: security=tls
                // beside security=none must not silently pick
                // the weaker road by position.
                if (key in params) reject("duplicate query key $key not supported")
                params[key] = if (eq < 0) "" else ProxyLink.percentDecode(pair.substring(eq + 1))
            }
        }
        val authority = ProxyLink.authorityOf(noFragment)
        val userinfo: String =
            if (candidate.protocol == ProxyProtocol.SHADOWSOCKS) {
                val head = noFragment.substringBefore('?')
                if (head.contains('@')) {
                    val at = authority.lastIndexOf('@')
                    if (at <= 0) return null
                    val rawUserinfo = authority.substring(0, at)
                    if (rawUserinfo.contains(':')) {
                        ProxyLink.percentDecode(rawUserinfo)
                    } else {
                        ProxyLink.decodeBase64(rawUserinfo)?.let { ProxyLink.decodeUtf8Strict(it) }
                            ?: return null
                    }
                } else {
                    // Legacy base64 may carry a slash; the head
                    // stands whole, as in ProxyLink.
                    val decoded = ProxyLink.decodeBase64(head)?.let { ProxyLink.decodeUtf8Strict(it) }
                        ?: head.removeSuffix("/").takeIf { it != head }
                            ?.let { ProxyLink.decodeBase64(it) }?.let { ProxyLink.decodeUtf8Strict(it) }
                        ?: return null
                    val innerAt = decoded.lastIndexOf('@')
                    if (innerAt <= 0) return null
                    decoded.substring(0, innerAt)
                }
            } else {
                val at = authority.lastIndexOf('@')
                if (at <= 0) return null
                ProxyLink.percentDecode(authority.substring(0, at))
            }
        return Parts(userinfo, params, null)
    }
}
