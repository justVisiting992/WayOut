// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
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
// File map: the preset table, buildRules, the always-on LAN guard,
// blocked CIDRs, direct domain scopes for DnsConfig, and the direct
// and block outbounds. Pure JSON construction, built once and
// reused. CoreManager decides placement: LAN guard first, then DNS
// rules, then this preset when routing is active, then catch-all
// to the chained exit. Direct roads are internal-inbound only, so
// a LAN guest can never leave the phone except through the chain
// or be blocked.
object RoutingRules {
    // LAN SOCKS scoping (named adaptation of PattNG's preset,
    // which has one SOCKS inbound): WayOut has two, the internal
    // loopback inbound tagged "socks" and the shared LAN inbound
    // tagged "socks-lan". Every direct rule below is restricted
    // to the internal inbound by inboundTag, and the private
    // rules also by source 127.0.0.1/32, the TUN bridge road.
    // A LAN client therefore never takes a direct road out of
    // the phone: not to private or loopback destinations, not
    // to Iranian destinations, not as BitTorrent. Its public
    // and private LAN destinations chain to the exit, user
    // ordered with no restriction, while loopback, link-local,
    // reserved and phone-own services stay blocked by
    // lanGuardRules, which CoreManager places ahead of the DNS
    // rules and this preset whether routing is on or off. The
    // block rules (ads, UDP 443) stay unrestricted, so they
    // cover LAN clients too. Named loose end: a private
    // destination reached through the chain is the exit
    // network's private space, never the phone's LAN directly,
    // and a guest can therefore probe that exit-side private
    // space; that reach is the ordered LAN proxy behavior.

    /** One preset rule: the fields Xray matches on, and where a match goes. Absent fields stay absent. */
    private data class Rule(
        val outboundTag: String,
        val protocol: List<String>? = null,
        val source: List<String>? = null,
        val port: String? = null,
        val network: String? = null,
        val domain: List<String>? = null,
        val ip: List<String>? = null,
        val inboundTag: List<String>? = null,
    )

    private val PRESET = listOf(
        // "Bypass bittorrent"
        Rule(outboundTag = "direct", protocol = listOf("bittorrent"), inboundTag = listOf("socks")),
        // "Block udp443"
        Rule(outboundTag = "block", port = "443", network = "udp"),
        // "Block ads"
        Rule(outboundTag = "block", domain = listOf("geosite:category-ads-all")),
        // "Direct LAN IP"
        Rule(outboundTag = "direct", ip = listOf("geoip:private"), source = listOf("127.0.0.1/32"), inboundTag = listOf("socks")),
        // "Direct LAN domains"
        Rule(outboundTag = "direct", domain = listOf("geosite:private"), source = listOf("127.0.0.1/32"), inboundTag = listOf("socks")),
        // "Bypass Iran domains"
        Rule(outboundTag = "direct", domain = listOf("domain:ir", "geosite:category-ir"), inboundTag = listOf("socks")),
        // "Bypass Iran IP"
        Rule(outboundTag = "direct", ip = listOf("geoip:ir"), inboundTag = listOf("socks")),
    )

    // Built once: the preset and the guard are constants, and a
    // serving rebuild beside live traffic must not reallocate
    // them. The JSON elements are immutable.
    private val presetRules: JsonArray by lazy { buildPresetRules() }
    private val guardRules: JsonArray by lazy { buildLanGuardRules() }

    /** The preset as routing rules JSON, in preset order, with PattNG's geoip rewrite applied. */
    fun buildRules(): JsonArray = presetRules

    private fun buildPresetRules(): JsonArray = buildJsonArray {
        for (rule in PRESET) {
            add(
                buildJsonObject {
                    // PattNG RulesBean key order.
                    put("type", "field")
                    rule.ip?.let { put("ip", strings(it.map(::rewriteIp))) }
                    rule.domain?.let { put("domain", strings(it)) }
                    rule.source?.let { put("source", strings(it)) }
                    rule.inboundTag?.let { put("inboundTag", strings(it)) }
                    put("outboundTag", rule.outboundTag)
                    rule.port?.let { put("port", it) }
                    rule.network?.let { put("network", it) }
                    rule.protocol?.let { put("protocol", strings(it)) }
                },
            )
        }
    }

    /**
     * The LAN guard, always present in the serving config, routing
     * on or off. Private LAN destinations (RFC 1918 and
     * unique-local) are restored reachable for LAN guests, user
     * ordered with no restriction, but only through the chain:
     * no direct rule names the LAN inbound, so the catch-all
     * carries them to the exit and they never leave the phone
     * directly or reach the phone's own LAN services. Loopback,
     * link-local, CGNAT, multicast, documentation and reserved
     * destinations, including the private addresses embedded in
     * NAT64, Teredo and 6to4 transition forms, stay blocked.
     * Explicit CIDRs, not geoip:private, so the guard needs no
     * geo file and still holds in the routing-off and
     * geo-refused shapes where the preset is absent. The domain
     * half blocks only the localhost names; other private LAN
     * names chain like private addresses. A public name that
     * resolves to a private address is not resolved by the core
     * for IP matching under the AsIs domain strategy, so it
     * chains to the exit, which resolves it in the exit's
     * network, not the phone's LAN. Named limits: the phone's
     * own public or LAN address dialed by a guest chains to the
     * exit like any destination and does not reach the phone
     * directly, and private space on the exit side is reachable
     * by guests through the chain, the ordered behavior named
     * in the class comment above.
     */
    fun lanGuardRules(): JsonArray = guardRules

    private fun buildLanGuardRules(): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("type", "field")
                put("ip", strings(PRIVATE_CIDRS))
                put("inboundTag", strings(listOf("socks-lan")))
                put("outboundTag", "block")
            },
        )
        add(
            buildJsonObject {
                put("type", "field")
                put(
                    "domain",
                    strings(
                        listOf("full:localhost", "domain:localhost"),
                    ),
                )
                put("inboundTag", strings(listOf("socks-lan")))
                put("outboundTag", "block")
            },
        )
    }

    // Blocked for LAN guests. RFC 1918 (10/8, 172.16/12,
    // 192.168/16) and unique-local fc00::/7 are absent on
    // purpose: private LAN destinations chain to the exit.
    // The fakedns pools (198.18.0.0/15, fc00::/18) are likewise
    // absent, so a fake address the core handed a guest chains
    // with its sniffed domain. Everything below is loopback,
    // link-local, CGNAT, multicast, documentation, reserved,
    // or a transition form embedding one of those.
    private val PRIVATE_CIDRS = listOf(
        "0.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8",
        "169.254.0.0/16", "192.0.0.0/24", "192.0.2.0/24",
        "192.31.196.0/24", "192.52.193.0/24", "192.88.99.0/24",
        "192.175.48.0/24", "198.51.100.0/24", "203.0.113.0/24",
        "224.0.0.0/4", "240.0.0.0/4", "255.255.255.255/32",
        // No ::ffff:0:0/96 entry: Xray's ParseAddress unwraps
        // IPv4-mapped IPv6 to the embedded IPv4 address before
        // ParseIPRules checks the prefix, so that spelling is
        // an IPv4 rule with prefix 96 and the core refuses the
        // whole config ("CIDR prefix length 96 exceeds max
        // 32", device log 2026-12-12, Core failed on every
        // connect). It is also redundant: a mapped destination
        // reaches routing as its embedded IPv4 address, which
        // the IPv4 ranges above already block or chain exactly
        // as the plain address would.
        "::/96", "64:ff9b:1::/48",
        "100::/64", "2001::/32", "2001:2::/48", "2001:db8::/32",
        "2001:10::/28", "2001:20::/28", "5f00::/16",
        "fec0::/10", "fe80::/10", "ff00::/8",
        // NAT64 well-known prefix 64:ff9b::/96 embeds an IPv4
        // address in its last 32 bits. The embeddings of the
        // blocked IPv4 ranges above are blocked; embeddings of
        // private LAN addresses chain like the addresses
        // themselves. 64:ff9b:1::/48, the local-use NAT64
        // prefix, is blocked whole above because its embedding
        // position varies with prefix length.
        "64:ff9b::/104", "64:ff9b::6440:0/106",
        "64:ff9b::7f00:0/104", "64:ff9b::a9fe:0/112",
        "64:ff9b::c000:0/120", "64:ff9b::c000:200/120",
        "64:ff9b::c01f:c400/120", "64:ff9b::c034:c100/120",
        "64:ff9b::c058:6300/120", "64:ff9b::c0af:3000/120",
        "64:ff9b::c633:6400/120", "64:ff9b::cb00:7100/120",
        "64:ff9b::e000:0/100", "64:ff9b::f000:0/100",
        "64:ff9b::ffff:ffff/128",
        // Teredo 2001::/32 is blocked whole above: it embeds a
        // server IPv4 and an XOR-obfuscated client IPv4, so no
        // CIDR can name only its private embeddings. 6to4
        // 2002::/16 embeds an IPv4 address in bits 16 to 48;
        // the blocked embeddings follow the same rule as NAT64.
        "2002:0000::/24", "2002:6440::/26", "2002:7f00::/24",
        "2002:a9fe::/32", "2002:c000:0000::/40",
        "2002:c000:0200::/40", "2002:c01f:c400::/40",
        "2002:c034:c100::/40", "2002:c058:6300::/40",
        "2002:c0af:3000::/40", "2002:c633:6400::/40",
        "2002:cb00:7100::/40", "2002:e000::/20",
        "2002:f000::/20", "2002:ffff:ffff::/48",
    )

    /**
     * The preset's non-blocked domain rules, in preset order and
     * distinct: the domain entries of every rule that goes direct.
     * DnsConfig scopes its fakedns and domestic DNS servers to exactly
     * these domains, taken from here so the strings live in one place.
     */
    private val directDomainList: List<String> by lazy {
        PRESET.filter { it.outboundTag == "direct" }.flatMap { it.domain.orEmpty() }.distinct()
    }

    /** Contract: distinct direct domain scopes, preset order; DnsConfig is the consumer. */
    fun directDomains(): List<String> = directDomainList

    /**
     * The "direct" outbound the preset's direct rules name.
     * domainStrategy UseIP: a direct name that reaches this
     * outbound as a name (sniffed, or a fakedns name restored
     * by destOverride) resolves through the built-in DNS,
     * whose domestic scope answers direct names on the
     * domestic road, instead of the freedom outbound handing
     * the name to the system resolver or failing on it. The
     * fakedns server in that same built-in DNS is scoped to
     * the same direct domains and stands ahead of the
     * domestic servers, so the config shape test pins the
     * domestic scope, skipFallback and finalQuery beside it;
     * that internal resolution never answers a fake address
     * back into this outbound is a device proof, not a
     * shape claim.
     */
    fun directOutbound(): JsonObject = buildJsonObject {
        put("protocol", "freedom")
        put("tag", "direct")
        put(
            "settings",
            buildJsonObject {
                put("domainStrategy", "UseIP")
            },
        )
    }

    /** Direct domain rules as separate lists, PattNG per-rule domestic DNS servers. */
    private val directRuleDomainList: List<List<String>> by lazy {
        PRESET.filter { it.outboundTag == "direct" && !it.domain.isNullOrEmpty() }
            .map { it.domain.orEmpty() }
    }

    fun directRuleDomains(): List<List<String>> = directRuleDomainList

    /**
     * The explicit catch-all, last rule of the serving list:
     * everything no earlier rule claimed goes to the chained
     * exit outbound by rule. Without it the same traffic
     * reached the exit only because Xray defaults to the
     * first outbound, so any future outbound inserted ahead
     * of the exit would silently become the default road for
     * the whole phone. Built once like the preset.
     */
    private val catchAll: JsonObject by lazy {
        buildJsonObject {
            put("type", "field")
            // The founded catch-all shape names the whole
            // port range: a field rule with no condition at
            // all is not a shape to bet the default road on.
            put("port", "0-65535")
            put("outboundTag", "proxy")
        }
    }

    fun catchAllRule(): JsonObject = catchAll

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
