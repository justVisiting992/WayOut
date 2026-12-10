package app.wayout.proxy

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
 * Deliberate scope: transports tcp, ws, grpc, xhttp and http with tls or reality cover
 * the harvested list. Links needing kcp, quic, a shadowsocks plugin or hysteria2 obfs
 * return null instead of a wrong config; the caller counts and skips them. Hysteria2
 * port hopping (mport) is ignored: the server still listens on the link's main port.
 */
object OutboundBuilder {
    private class Parts(
        val userinfo: String,
        val params: Map<String, String>,
        val vmess: Map<String, String>?,
    )

    fun buildOutbound(
        candidate: ProxyCandidate,
        aetherTag: String = "aether",
        tag: String = "proxy",
    ): JsonObject? {
        val parts = partsOf(candidate) ?: return null
        val outbound =
            when (candidate.protocol) {
                ProxyProtocol.VLESS -> vless(candidate, parts)
                ProxyProtocol.VMESS -> vmess(candidate, parts)
                ProxyProtocol.TROJAN -> trojan(candidate, parts)
                ProxyProtocol.SHADOWSOCKS -> shadowsocks(candidate, parts)
                ProxyProtocol.HYSTERIA2 -> hysteria2(candidate, parts)
            } ?: return null
        return buildJsonObject {
            for ((key, value) in outbound) {
                when (key) {
                    "tag" -> put("tag", tag)
                    // PattNG's ensureSockopt: dialerProxy lives inside
                    // streamSettings.sockopt, never at the outbound's
                    // top level. A top-level sockopt is an unknown field
                    // the core ignores, so the config server would be
                    // dialed directly, outside the Aether tunnel.
                    "streamSettings" -> put(
                        "streamSettings",
                        buildJsonObject {
                            for ((streamKey, streamValue) in (value as JsonObject)) {
                                if (streamKey != "sockopt") put(streamKey, streamValue)
                            }
                            put("sockopt", buildJsonObject { put("dialerProxy", aetherTag) })
                        },
                    )
                    else -> put(key, value)
                }
            }
            if ("streamSettings" !in outbound) {
                put(
                    "streamSettings",
                    buildJsonObject {
                        put("sockopt", buildJsonObject { put("dialerProxy", aetherTag) })
                    },
                )
            }
        }
    }

    /**
     * The config for the library's OpenExit: only outbounds are read, the candidate
     * outbound tagged "exit-node" plus the Aether outbound it dials through. OpenExit
     * injects them into its shared test instance and returns a local port that carries
     * real traffic through exactly this chain, which is what stage 2 measures.
     */
    fun buildExitConfig(
        candidate: ProxyCandidate,
        aetherPort: Int,
    ): JsonObject? {
        val outbound = buildOutbound(candidate, tag = "exit-node") ?: return null
        return buildJsonObject {
            put(
                "outbounds",
                buildJsonArray {
                    add(outbound)
                    add(
                        buildJsonObject {
                            put("tag", "aether")
                            put("protocol", "socks")
                            put(
                                "settings",
                                buildJsonObject {
                                    put("address", "127.0.0.1")
                                    put("port", aetherPort)
                                },
                            )
                        },
                    )
                },
            )
        }
    }

    /** A trimmed single-config test config in PattNG's shape: one SOCKS inbound, the candidate outbound, the Aether outbound it dials through. */
    fun buildTestConfig(
        candidate: ProxyCandidate,
        aetherPort: Int,
        testPort: Int,
    ): JsonObject? {
        val outbound = buildOutbound(candidate) ?: return null
        return buildJsonObject {
            put("log", buildJsonObject { put("loglevel", "none") })
            put(
                "inbounds",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("tag", "in")
                            put("listen", "127.0.0.1")
                            put("port", testPort)
                            put("protocol", "socks")
                            put(
                                "settings",
                                buildJsonObject {
                                    put("auth", "noauth")
                                    put("udp", true)
                                },
                            )
                        },
                    )
                },
            )
            put(
                "outbounds",
                buildJsonArray {
                    add(outbound)
                    add(
                        buildJsonObject {
                            put("tag", "aether")
                            put("protocol", "socks")
                            put(
                                "settings",
                                buildJsonObject {
                                    put("address", "127.0.0.1")
                                    put("port", aetherPort)
                                },
                            )
                        },
                    )
                },
            )
            put(
                "routing",
                buildJsonObject {
                    put(
                        "rules",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "field")
                                    put("inboundTag", buildJsonArray { add(JsonPrimitive("in")) })
                                    put("outboundTag", "proxy")
                                },
                            )
                        },
                    )
                },
            )
        }
    }

    private fun vless(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject? {
        val stream = streamSettings(candidate, parts, networkParam(parts, "tcp")) ?: return null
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
    ): JsonObject? {
        val fields = parts.vmess ?: return null
        val stream = streamSettings(candidate, parts, fields["net"] ?: "tcp") ?: return null
        return buildJsonObject {
            put("tag", "proxy")
            put("protocol", "vmess")
            put(
                "settings",
                buildJsonObject {
                    put("address", candidate.server)
                    put("port", candidate.port)
                    put("id", fields["id"] ?: "")
                    put("security", fields["scy"]?.takeIf { it.isNotEmpty() } ?: "auto")
                },
            )
            put("streamSettings", stream)
        }
    }

    private fun trojan(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject? {
        val stream = streamSettings(candidate, parts, networkParam(parts, "tcp")) ?: return null
        return buildJsonObject {
            put("tag", "proxy")
            put("protocol", "trojan")
            put(
                "settings",
                buildJsonObject {
                    put("address", candidate.server)
                    put("port", candidate.port)
                    put("password", parts.userinfo)
                },
            )
            put("streamSettings", stream)
        }
    }

    private fun shadowsocks(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject? {
        if (parts.params.containsKey("plugin")) return null
        val colon = parts.userinfo.indexOf(':')
        if (colon <= 0) return null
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
        }
    }

    private fun hysteria2(
        candidate: ProxyCandidate,
        parts: Parts,
    ): JsonObject? {
        if (parts.params.containsKey("obfs")) return null
        val insecure = parts.params["insecure"] == "1" || parts.params["insecure"] == "true"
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
                    put(
                        "tlsSettings",
                        buildJsonObject {
                            parts.params["sni"]?.takeIf { it.isNotEmpty() }?.let { put("serverName", it) }
                            if (insecure) {
                                put(
                                    "verifyPeerCertByName",
                                    parts.params["sni"]?.takeIf { it.isNotEmpty() } ?: candidate.server,
                                )
                            }
                            parts.params["alpn"]?.takeIf { it.isNotEmpty() }?.let { alpn ->
                                put("alpn", buildJsonArray { alpn.split(',').forEach { add(JsonPrimitive(it.trim())) } })
                            }
                        },
                    )
                    put(
                        "hysteriaSettings",
                        buildJsonObject {
                            put("version", 2)
                            put("auth", parts.userinfo)
                        },
                    )
                },
            )
        }
    }

    private fun networkParam(
        parts: Parts,
        fallback: String,
    ): String = parts.vmess?.get("net") ?: parts.params["type"] ?: parts.params["network"] ?: fallback

    private fun streamSettings(
        candidate: ProxyCandidate,
        parts: Parts,
        networkRaw: String,
    ): JsonObject? {
        val params = parts.params
        val fields = parts.vmess
        val network =
            when (networkRaw.lowercase()) {
                "tcp", "raw" -> "tcp"
                "ws" -> "ws"
                "grpc" -> "grpc"
                "xhttp", "splithttp" -> "splithttp"
                "http", "h2" -> "http"
                else -> return null
            }
        val security =
            when {
                candidate.protocol == ProxyProtocol.VMESS ->
                    if (fields?.get("tls") == "tls") "tls" else "none"
                else -> (params["security"] ?: "none").lowercase()
            }
        if (security != "none" && security != "tls" && security != "reality") return null

        val host = fields?.get("host") ?: params["host"]
        val path = fields?.get("path") ?: params["path"]
        val sni = fields?.get("sni")?.takeIf { it.isNotEmpty() } ?: params["sni"]?.takeIf { it.isNotEmpty() }
        val fp = fields?.get("fp")?.takeIf { it.isNotEmpty() } ?: params["fp"]?.takeIf { it.isNotEmpty() }
        val alpn = fields?.get("alpn")?.takeIf { it.isNotEmpty() } ?: params["alpn"]?.takeIf { it.isNotEmpty() }

        return buildJsonObject {
            put("network", network)
            when (network) {
                "tcp" -> {
                    val headerType = fields?.get("type") ?: params["headerType"] ?: "none"
                    put(
                        "tcpSettings",
                        buildJsonObject {
                            put(
                                "header",
                                buildJsonObject {
                                    put("type", headerType)
                                    if (headerType == "http") {
                                        put(
                                            "request",
                                            buildJsonObject {
                                                put("path", buildJsonArray { add(JsonPrimitive(path ?: "/")) })
                                                host?.let {
                                                    put(
                                                        "headers",
                                                        buildJsonObject {
                                                            put("Host", buildJsonArray { add(JsonPrimitive(it)) })
                                                        },
                                                    )
                                                }
                                            },
                                        )
                                    }
                                },
                            )
                        },
                    )
                }
                "ws" ->
                    put(
                        "wsSettings",
                        buildJsonObject {
                            put("path", path ?: "/")
                            host?.takeIf { it.isNotEmpty() }?.let {
                                put("headers", buildJsonObject { put("Host", it) })
                            }
                        },
                    )
                "grpc" ->
                    put(
                        "grpcSettings",
                        buildJsonObject {
                            val service = params["serviceName"] ?: path?.removePrefix("/") ?: ""
                            put("serviceName", service)
                            if (params["mode"] == "multi" || fields?.get("type") == "multi") put("multiMode", true)
                        },
                    )
                "splithttp" ->
                    put(
                        "splithttpSettings",
                        buildJsonObject {
                            host?.takeIf { it.isNotEmpty() }?.let { put("host", it) }
                            put("path", path ?: "/")
                            params["mode"]?.takeIf { it.isNotEmpty() }?.let { put("mode", it) }
                        },
                    )
                "http" ->
                    put(
                        "httpSettings",
                        buildJsonObject {
                            host?.takeIf { it.isNotEmpty() }?.let {
                                put("host", buildJsonArray { it.split(',').forEach { h -> add(JsonPrimitive(h.trim())) } })
                            }
                            put("path", path ?: "/")
                        },
                    )
            }
            when (security) {
                "tls" -> {
                    put("security", "tls")
                    put(
                        "tlsSettings",
                        buildJsonObject {
                            sni?.let { put("serverName", it) }
                            fp?.let { put("fingerprint", it) }
                            alpn?.let { put("alpn", buildJsonArray { it.split(',').forEach { a -> add(JsonPrimitive(a.trim())) } }) }
                            // The forked core removed allowInsecure; the
                            // migration it names (and the Collector's
                            // convert.go made for the same core
                            // generation) is verifyPeerCertByName carrying
                            // the server name the link intends.
                            if (params["allowInsecure"] == "1" || params["insecure"] == "1") {
                                put("verifyPeerCertByName", sni ?: candidate.server)
                            }
                        },
                    )
                }
                "reality" -> {
                    put("security", "reality")
                    put(
                        "realitySettings",
                        buildJsonObject {
                            sni?.let { put("serverName", it) }
                            fp?.let { put("fingerprint", it) }
                            params["pbk"]?.let { put("publicKey", it) }
                            params["sid"]?.let { put("shortId", it) }
                            params["spx"]?.let { put("spiderX", ProxyLink.percentDecode(it)) }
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
            val keys = listOf("v", "ps", "add", "port", "id", "aid", "scy", "net", "type", "host", "path", "tls", "sni", "alpn", "fp")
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
