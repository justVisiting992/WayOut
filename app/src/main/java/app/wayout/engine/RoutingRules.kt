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
 * PattNG's country routing presets, copied whole:
 * "custom_routing_white_iran" and "custom_routing_white_russia",
 * the rulesets PattNG ships as assets, in their own order and
 * with their own fields. The settings choice names the preset
 * and its geo data source together (GeoAssets), so a row can
 * never promise a country whose rules do not run. The rules ride at the front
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
    /** The country preset a routing choice runs. PattNG RoutingType WHITE_IRAN / WHITE_RUSSIA. */
    enum class Preset(val id: String) { IRAN("iran"), RUSSIA("russia") }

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
        // Whether this rule's domains join the fakedns and
        // domestic DNS scopes. The private-scope rule is
        // the one direct rule whose names must never be
        // faked or sent to the domestic localhost scope.
        val inDnsScope: Boolean = true,
    )

    // Blocked for LAN guests. RFC 1918 (10/8, 172.16/12,
    // 192.168/16) and unique-local fc00::/7 are absent on
    // purpose: private LAN destinations chain to the exit,
    // user ordered. The fakedns pools (198.18.0.0/15 and
    // fc00::/18, the core's default fake ranges) are
    // present: a fake address is an internal token the
    // core handed the phone's own apps, never a guest
    // destination, and a guest dialing one is probing the
    // internal scope or replaying a leaked token. The LAN
    // inbound carries no fakedns destOverride (CoreManager;
    // the internal inbound keeps its own), so a guest fake
    // address never reverts to its domain before this IP
    // rule matches: the token road is closed whole here.
    // Everything below is loopback, link-local, CGNAT,
    // multicast, documentation, benchmarking, reserved,
    // special-purpose, or a transition or translated form
    // embedding one of those.
    internal val LAN_BLOCKED_CIDRS = listOf(
        "0.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8",
        "169.254.0.0/16", "192.0.0.0/24", "192.0.2.0/24",
        "192.12.109.0/24", "192.31.196.0/24", "192.52.193.0/24",
        "192.88.99.0/24", "192.175.48.0/24", "198.18.0.0/15",
        "198.51.100.0/24", "203.0.113.0/24",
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
        "::/96", "64:ff9b:1::/48", "fc00::/18",
        "100::/64", "2001::/32", "2001:1::1/128", "2001:1::2/128",
        "2001:2::/48", "2001:3::/32", "2001:4:112::/48",
        "2001:db8::/32", "2001:10::/28", "2001:20::/28",
        "2620:4f:8000::/48", "3fff::/20", "5f00::/16",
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
        "64:ff9b::c00c:6d00/120", "64:ff9b::c01f:c400/120",
        "64:ff9b::c034:c100/120", "64:ff9b::c058:6300/120",
        "64:ff9b::c0af:3000/120", "64:ff9b::c612:0/111",
        "64:ff9b::c633:6400/120", "64:ff9b::cb00:7100/120",
        "64:ff9b::e000:0/100", "64:ff9b::f000:0/100",
        "64:ff9b::ffff:ffff/128",
        // IPv4-translated ::ffff:0:0:0/96 (SIIT) embeds an
        // IPv4 address in its last 32 bits the same way, and
        // is not the mapped form Xray unwraps: without these
        // entries a guest could name a blocked IPv4 range in
        // translated spelling and chain past the guard.
        "::ffff:0:0:0/104", "::ffff:0:6440:0/106",
        "::ffff:0:7f00:0/104", "::ffff:0:a9fe:0/112",
        "::ffff:0:c000:0/120", "::ffff:0:c000:200/120",
        "::ffff:0:c00c:6d00/120", "::ffff:0:c01f:c400/120",
        "::ffff:0:c034:c100/120", "::ffff:0:c058:6300/120",
        "::ffff:0:c0af:3000/120", "::ffff:0:c612:0/111",
        "::ffff:0:c633:6400/120", "::ffff:0:cb00:7100/120",
        "::ffff:0:e000:0/100", "::ffff:0:f000:0/100",
        "::ffff:0:ffff:ffff/128",
        // Teredo 2001::/32 is blocked whole above: it embeds a
        // server IPv4 and an XOR-obfuscated client IPv4, so no
        // CIDR can name only its private embeddings. 6to4
        // 2002::/16 embeds an IPv4 address in bits 16 to 48;
        // the blocked embeddings follow the same rule as NAT64.
        "2002:0000::/24", "2002:6440::/26", "2002:7f00::/24",
        "2002:a9fe::/32", "2002:c000:0000::/40",
        "2002:c000:0200::/40", "2002:c00c:6d00::/40",
        "2002:c01f:c400::/40", "2002:c034:c100::/40",
        "2002:c058:6300::/40", "2002:c0af:3000::/40",
        "2002:c612::/31", "2002:c633:6400::/40",
        "2002:cb00:7100::/40", "2002:e000::/20",
        "2002:f000::/20", "2002:ffff:ffff::/48",
    )

    // Rebinding guard addresses: the LAN-blocked set plus
    // the private ranges a public name must never resolve
    // to on the direct road. A sniffed public name dialing
    // one of these is blocked in the preset below, after
    // the private, Iran and (in CoreManager's order,
    // ahead of the preset) manual exemptions have had
    // their direct road.
    internal val REBINDING_CIDRS = LAN_BLOCKED_CIDRS + listOf(
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
        "fc00::/7",
    )

    // PattNG's preset rules, with two named adaptations in
    // order and one added guard. The private-scope and
    // Iran domain direct rules stand ahead of the
    // rebinding guard, and the guard stands ahead of the
    // bittorrent and LAN-IP direct rules: Xray field rules
    // match every named condition together, so a rule
    // naming a sniffed domain and a private destination
    // address together is exactly the rebinding shape, a
    // public name whose answer landed in private space.
    // Manual rules ride ahead of this preset in
    // CoreManager, so a manual name or address is exempt
    // by order; private and Iran names are exempt by the
    // direct rules above the guard; a bare private address
    // with no sniffed name does not match the guard's
    // domain condition and keeps its LAN direct road.
    // Named residual: a private destination dialed with
    // no sniffable name (ECH, a literal-IP URL with no
    // Host the sniffer reads) is indistinguishable from
    // legitimate LAN access by address and stays direct.
    private fun preset(preset: Preset): List<Rule> {
        val countryDomain = when (preset) {
            // "Bypass Iran domains"
            Preset.IRAN -> Rule(outboundTag = "direct", domain = listOf("domain:ir", "geosite:category-ir"), inboundTag = listOf("socks"))
            // "Bypass Russia domains" (PattNG names no domain:ru;
            // category-ru is its whole domain scope, copied as is)
            Preset.RUSSIA -> Rule(outboundTag = "direct", domain = listOf("geosite:category-ru"), inboundTag = listOf("socks"))
        }
        val countryIp = when (preset) {
            // "Bypass Iran IP"
            Preset.IRAN -> Rule(outboundTag = "direct", ip = listOf("geoip:ir"), inboundTag = listOf("socks"))
            // "Bypass Russia IP"
            Preset.RUSSIA -> Rule(outboundTag = "direct", ip = listOf("geoip:ru"), inboundTag = listOf("socks"))
        }
        return listOf(
            // "Block udp443"
            Rule(outboundTag = "block", port = "443", network = "udp"),
            // "Block ads": in PattNG's Iran preset, absent from
            // its Russia preset. Kept for Russia as a named
            // adaptation: ads blocking is standing WayOut
            // behavior under every routing choice, and removing
            // it silently for one country would be a behavior
            // change no label announces.
            Rule(outboundTag = "block", domain = listOf("geosite:category-ads-all")),
            // Private-scope names direct: the reserved local
            // suffixes and single labels, the same scope the
            // localhost DNS server answers, so a local name
            // resolving to a LAN address is exempt from the
            // guard below by name, not by geo category alone.
            Rule(
                outboundTag = "direct",
                domain = ManualRouting.privateDomainRuleScopes(),
                source = listOf("127.0.0.1/32"), inboundTag = listOf("socks"),
                inDnsScope = false,
            ),
            // "Direct LAN domains"
            Rule(outboundTag = "direct", domain = listOf("geosite:private"), source = listOf("127.0.0.1/32"), inboundTag = listOf("socks")),
            countryDomain,
            // Rebinding guard: any sniffed name left, dialing
            // a private or reserved address, blocked. The
            // domain condition is any name at all; the
            // exemptions already matched above, and manual
            // matched ahead of the preset.
            Rule(
                outboundTag = "block",
                domain = listOf("regexp:.+"),
                ip = REBINDING_CIDRS,
                inboundTag = listOf("socks"),
            ),
            // "Bypass bittorrent"
            Rule(outboundTag = "direct", protocol = listOf("bittorrent"), inboundTag = listOf("socks")),
            // "Direct LAN IP"
            Rule(outboundTag = "direct", ip = listOf("geoip:private"), source = listOf("127.0.0.1/32"), inboundTag = listOf("socks")),
            countryIp,
        )
    }

    // Built once: the preset and the guard are constants, and a
    // serving rebuild beside live traffic must not reallocate
    // them. The JSON elements are immutable.
    private val presetRules: Map<Preset, JsonArray> by lazy {
        Preset.entries.associateWith { buildPresetRules(it) }
    }
    private val guardRules: JsonArray by lazy { buildLanGuardRules() }

    /** The preset as routing rules JSON, in preset order, with PattNG's geoip rewrite applied. */
    fun buildRules(preset: Preset): JsonArray = presetRules.getValue(preset)

    private fun buildPresetRules(preset: Preset): JsonArray = buildJsonArray {
        for (rule in preset(preset)) {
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
     * link-local, CGNAT, multicast, documentation, reserved
     * and fakedns-pool destinations, including the blocked
     * addresses embedded in NAT64, translated, Teredo and
     * 6to4 forms, stay blocked.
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
                put("ip", strings(LAN_BLOCKED_CIDRS))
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

    /**
     * The preset's non-blocked domain rules, in preset order and
     * distinct: the domain entries of every rule that goes direct.
     * DnsConfig scopes its fakedns and domestic DNS servers to exactly
     * these domains, taken from here so the strings live in one place.
     */
    private val directDomainLists: Map<Preset, List<String>> by lazy {
        Preset.entries.associateWith { preset ->
            preset(preset).filter { it.outboundTag == "direct" && it.inDnsScope }
                .flatMap { it.domain.orEmpty() }.distinct()
        }
    }

    /** Contract: distinct direct domain scopes of [preset], preset order; DnsConfig is the consumer. */
    fun directDomains(preset: Preset): List<String> = directDomainLists.getValue(preset)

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
