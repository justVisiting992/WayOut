package app.wayout.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * PattNG's routing preset, copied whole: the "custom_routing_white_iran"
 * ruleset PattNG ships as an asset and seeds as the default on first run,
 * in its own order and with its own fields. The rules ride at the front
 * of the serving config's routing rules, ahead of the catch-all, and
 * name two extra outbounds this file also builds: "direct" (freedom)
 * and "block" (blackhole), the standard v2rayNG template pair.
 *
 * PattNG's one transformation comes with it: a rule ip entry of
 * "geoip:private" (and "geoip:cn") is rewritten to the matching category
 * of the small geoip-only-cn-private.dat file,
 * "ext:geoip-only-cn-private.dat:private", which the core resolves
 * beside the geo data in filesDir.
 */
object RoutingRules {
    // LAN SOCKS scoping: private direct rules carry source
    // 127.0.0.1/32, the TUN bridge road. LAN clients arrive from
    // their LAN address, so their private destinations never take
    // the phone direct road; public destinations chain to exit.
    // Bypass LAN TUN routes and LAN inbound do not interfere.

    /** One preset rule: the fields Xray matches on, and where a match goes. Absent fields stay absent. */
    private data class Rule(
        val outboundTag: String,
        val protocol: List<String>? = null,
        val source: List<String>? = null,
        val port: String? = null,
        val network: String? = null,
        val domain: List<String>? = null,
        val ip: List<String>? = null,
    )

    private val PRESET = listOf(
        // "Bypass bittorrent"
        Rule(outboundTag = "direct", protocol = listOf("bittorrent")),
        // "Block udp443"
        Rule(outboundTag = "block", port = "443", network = "udp"),
        // "Block ads"
        Rule(outboundTag = "block", domain = listOf("geosite:category-ads-all")),
        // "Direct LAN IP"
        Rule(outboundTag = "direct", ip = listOf("geoip:private"), source = listOf("127.0.0.1/32")),
        // "Direct LAN domains"
        Rule(outboundTag = "direct", domain = listOf("geosite:private"), source = listOf("127.0.0.1/32")),
        // "Bypass Iran domains"
        Rule(outboundTag = "direct", domain = listOf("domain:ir", "geosite:category-ir")),
        // "Bypass Iran IP"
        Rule(outboundTag = "direct", ip = listOf("geoip:ir")),
    )

    /** The preset as routing rules JSON, in preset order, with PattNG's geoip rewrite applied. */
    fun buildRules(): JsonArray = buildJsonArray {
        for (rule in PRESET) {
            add(
                buildJsonObject {
                    // PattNG RulesBean key order.
                    put("type", "field")
                    rule.ip?.let { put("ip", strings(it.map(::rewriteIp))) }
                    rule.domain?.let { put("domain", strings(it)) }
                    rule.source?.let { put("source", strings(it)) }
                    put("outboundTag", rule.outboundTag)
                    rule.port?.let { put("port", it) }
                    rule.network?.let { put("network", it) }
                    rule.protocol?.let { put("protocol", strings(it)) }
                },
            )
        }
    }

    /**
     * The preset's non-blocked domain rules, in preset order and
     * distinct: the domain entries of every rule that goes direct.
     * DnsConfig scopes its fakedns and domestic DNS servers to exactly
     * these domains, taken from here so the strings live in one place.
     */
    fun directDomains(): List<String> =
        PRESET.filter { it.outboundTag == "direct" }.flatMap { it.domain.orEmpty() }.distinct()

    /** The "direct" outbound the preset's direct rules name: a plain freedom outbound. */
    fun directOutbound(): JsonObject = buildJsonObject {
        put("protocol", "freedom")
        put("tag", "direct")
    }

    /** Direct domain rules as separate lists, PattNG per-rule domestic DNS servers. */
    fun directRuleDomains(): List<List<String>> =
        PRESET.filter { it.outboundTag == "direct" && !it.domain.isNullOrEmpty() }
            .map { it.domain.orEmpty() }

    /** The "block" outbound the preset's block rules name: a blackhole outbound. */
    fun blockOutbound(): JsonObject = buildJsonObject {
        put("protocol", "blackhole")
        put("tag", "block")
    }

    private fun strings(values: List<String>): JsonArray = buildJsonArray {
        for (value in values) add(JsonPrimitive(value))
    }

    /** PattNG's rewrite: the private (and cn) geoip categories resolve from the small ext file, not geoip.dat. */
    private fun rewriteIp(entry: String): String = when (entry) {
        "geoip:private" -> "ext:geoip-only-cn-private.dat:private"
        "geoip:cn" -> "ext:geoip-only-cn-private.dat:cn"
        else -> entry
    }
}
