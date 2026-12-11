package app.wayout.proxy

import kotlinx.serialization.json.Json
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
 */
object OutboundBuilder {

    /** The built outbound, or the plain reason the candidate was rejected. Exactly one is non-null. */
    data class Result(val outbound: JsonObject?, val rejectReason: String?)

    private class Reject(val reason: String) : Exception(reason)

    private fun reject(reason: String): Nothing = throw Reject(reason)

    private class Parts(
        val userinfo: String,
        val params: Map<String, String>,
        val vmess: Map<String, String>?,
    ) {
        /** One field from the query params or the vmess JSON, whichever carries it. */
        fun field(param: String, vmessKey: String = param): String? =
            vmess?.get(vmessKey)?.takeIf { it.isNotEmpty() }
                ?: params[param]?.takeIf { it.isNotEmpty() }
    }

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
                    put("encryption", parts.params["encryption"] ?: "none")
                    parts.params["flow"]?.takeIf { it.isNotEmpty() }?.let { put("flow", it) }
                },
            )
            put("streamSettings", stream)
        }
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
                    put("security", fields["scy"]?.takeIf { it.isNotEmpty() } ?: "auto")
                },
            )
            put("streamSettings", stream)
        }
    }

    private fun trojan(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject {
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
                    parts.params["flow"]?.takeIf { it.isNotEmpty() }?.let { put("flow", it) }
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
        if (colon <= 0) reject("shadowsocks credentials do not parse")
        // PattNG's ShadowsocksFmt: the one plugin it honors is
        // obfs=http, which becomes a tcp http header with the
        // plugin's obfs-host and path. Any other plugin rejects.
        val plugin = parts.params["plugin"]?.takeIf { it.isNotEmpty() }
        var pluginHost: String? = null
        var pluginPath: String? = null
        if (plugin != null) {
            if (!plugin.contains("obfs=http")) reject("shadowsocks plugin not supported")
            for (pair in plugin.split(';')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                when (pair.substring(0, eq)) {
                    "obfs-host" -> pluginHost = pair.substring(eq + 1)
                    "path" -> pluginPath = pair.substring(eq + 1)
                }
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
                    put("method", parts.userinfo.substring(0, colon))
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
        val security = (params["security"] ?: "tls").lowercase()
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
                                    val min = params["minPacketSize"]?.toIntOrNull() ?: 512
                                    val max = params["maxPacketSize"]?.toIntOrNull() ?: 1200
                                    put("packetSize", "$min-$max")
                                }
                            },
                        )
                    },
                )
            }
            params["mport"]?.takeIf { it.isNotEmpty() }?.let { mport ->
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
    ): String = parts.vmess?.get("net") ?: parts.params["type"] ?: parts.params["network"] ?: fallback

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
    private fun tlsSettings(
        candidate: ProxyCandidate,
        parts: Parts,
        sniExt: String? = null,
        forceAlpn: String? = null,
    ): JsonObject {
        val sni = parts.field("sni") ?: sniExt?.takeIf { it.isNotEmpty() }
        val pinned = pin(parts)
        return buildJsonObject {
            sni?.let { put("serverName", it) }
            parts.field("fp")?.let { put("fingerprint", it) }
            val alpn = forceAlpn ?: parts.field("alpn")
            alpn?.let {
                put(
                    "alpn",
                    buildJsonArray {
                        it.split(',').map { a -> a.trim() }.filter { a -> a.isNotEmpty() }
                            .forEach { a -> add(JsonPrimitive(a)) }
                    },
                )
            }
            parts.field("cs")?.let { put("cipherSuites", it) }
            parts.field("cp")?.let { cp ->
                put(
                    "curvePreferences",
                    buildJsonArray {
                        cp.split(',').map { a -> a.trim() }.filter { a -> a.isNotEmpty() }
                            .forEach { a -> add(JsonPrimitive(a)) }
                    },
                )
            }
            if (parts.field("esr") == "1") put("enableSessionResumption", true)
            parts.field("ech")?.let { put("echConfigList", it) }
            val verifyByName = parts.field("vcn")
                ?: if (insecure(parts) && pinned == null) sni ?: candidate.server else null
            verifyByName?.let { put("verifyPeerCertByName", it) }
            pinned?.let { put("pinnedPeerCertSha256", it) }
        }
    }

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
                    if (fields?.get("tls") == "tls") "tls" else "none"
                else -> (params["security"] ?: "none").lowercase()
            }
        if (security != "none" && security != "tls" && security != "reality") {
            reject("security $security not supported")
        }

        val host = fields?.get("host")?.takeIf { it.isNotEmpty() } ?: params["host"]?.takeIf { it.isNotEmpty() }
        val path = fields?.get("path")?.takeIf { it.isNotEmpty() } ?: params["path"]?.takeIf { it.isNotEmpty() }
        var sniExt: String? = null

        return buildJsonObject {
            put("network", network)
            when (network) {
                "tcp" -> {
                    val headerType = fields?.get("type")?.takeIf { it.isNotEmpty() }
                        ?: params["headerType"]?.takeIf { it.isNotEmpty() } ?: "none"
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
                            put("multiMode", params["mode"] == "multi" || fields?.get("type") == "multi")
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
                            params["mode"]?.takeIf { it.isNotEmpty() }?.let { put("mode", it) }
                            // PattNG parses extra as a JSON object
                            // (JsonUtil.parseString). An extra that
                            // is not one rejects the candidate
                            // instead of being dropped.
                            params["extra"]?.takeIf { it.isNotEmpty() }?.let { extra ->
                                val parsed = runCatching {
                                    Json.parseToJsonElement(extra) as? JsonObject
                                }.getOrNull() ?: reject("xhttp extra is not a JSON object")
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
                            val sni = parts.field("sni") ?: sniExt?.takeIf { it.isNotEmpty() }
                            sni?.let { put("serverName", it) }
                            parts.field("fp")?.let { put("fingerprint", it) }
                            // A reality link without its public key
                            // cannot connect; refuse it by name
                            // instead of building a dead outbound.
                            put("publicKey", params["pbk"]?.takeIf { it.isNotEmpty() }
                                ?: reject("reality publicKey (pbk) missing"))
                            params["sid"]?.takeIf { it.isNotEmpty() }?.let { put("shortId", it) }
                            // Query values arrive percent-decoded
                            // once, PattNG's decodeURIComponent in
                            // getQueryParam; spiderX is written as
                            // decoded, never decoded twice.
                            params["spx"]?.takeIf { it.isNotEmpty() }?.let { put("spiderX", it) }
                            params["pqv"]?.takeIf { it.isNotEmpty() }?.let { put("mldsa65Verify", it) }
                        },
                    )
                }
            }
        }
    }

    private fun partsOf(candidate: ProxyCandidate): Parts? {
        val raw = candidate.raw.trim()
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd <= 0) return null
        val rest = raw.substring(schemeEnd + 3)
        if (candidate.protocol == ProxyProtocol.VMESS) {
            val payload = rest.substringBefore('#').trim()
            val json = ProxyLink.decodeBase64(payload)?.decodeToString() ?: return null
            val keys = listOf(
                "v", "ps", "add", "port", "id", "aid", "scy", "net", "type", "host",
                "path", "tls", "sni", "alpn", "fp", "cs", "cp", "esr", "insecure",
                "vcn", "pcs", "dialMode", "tut",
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
                if (eq < 0) {
                    params[ProxyLink.percentDecode(pair)] = ""
                } else {
                    params[ProxyLink.percentDecode(pair.substring(0, eq))] =
                        ProxyLink.percentDecode(pair.substring(eq + 1))
                }
            }
        }
        val authority =
            noFragment.substringBefore('?').let { auth ->
                val slash = auth.indexOf('/')
                if (slash >= 0) auth.substring(0, slash) else auth
            }
        val userinfo: String =
            if (candidate.protocol == ProxyProtocol.SHADOWSOCKS) {
                val at = authority.lastIndexOf('@')
                when {
                    at > 0 -> {
                        val rawUserinfo = authority.substring(0, at)
                        if (rawUserinfo.contains(':')) {
                            ProxyLink.percentDecode(rawUserinfo)
                        } else {
                            ProxyLink.decodeBase64(rawUserinfo)?.decodeToString() ?: return null
                        }
                    }
                    else -> {
                        val decoded = ProxyLink.decodeBase64(authority)?.decodeToString() ?: return null
                        val innerAt = decoded.lastIndexOf('@')
                        if (innerAt <= 0) return null
                        decoded.substring(0, innerAt)
                    }
                }
            } else {
                val at = authority.lastIndexOf('@')
                if (at <= 0) return null
                ProxyLink.percentDecode(authority.substring(0, at))
            }
        return Parts(userinfo, params, null)
    }
}
