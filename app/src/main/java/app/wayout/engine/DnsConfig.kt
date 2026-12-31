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
 * PattNG's DNS mechanism, copied from its CoreConfigManager
 * (configureDns and configureLocalDns) with its AppConfig
 * defaults, adapted only at WayOut's seams: the SOCKS inbound
 * tag is "socks", the serving outbound tag is "proxy", and
 * the only routing ruleset is the Iran preset in
 * RoutingRules. This is the v0.9.19 road, restored whole on
 * 2026-12-26 at Arman's order: the user-chosen DNS feature
 * (remote and domestic dropdowns, manual server lists, the
 * status line and the test button) was removed completely
 * because making a chosen resolver answer foreign names
 * degraded real connections. There is no DNS choice, no
 * selected-resolver routing and no plain DNS road here.
 *
 * The mechanism, in server order:
 *
 * - FakeDNS heads the servers, scoped to the direct names
 *   (the preset's non-blocked domain rules while routing is
 *   active, joined by manual bypass domains in either
 *   routing state) and WITHOUT skipFallback, PattNG's shape.
 *   A foreign name no scope matches falls to FakeDNS in the
 *   fallback list and answers a fake IP instantly; sniffing
 *   on the internal inbound (CoreManager, destOverride
 *   http, tls, quic, fakedns, no routeOnly) reverts the
 *   fake address to its domain, and the exit resolves the
 *   domain itself. That instant fake answer is the speed
 *   of this road: no chained resolver round trip stands
 *   between an app and its connection. Routing off with no
 *   manual domains, the FakeDNS server stands unscoped and
 *   still answers foreign names fake, while the scoped
 *   private server below still claims local names first
 *   (disableFallbackIfMatch).
 * - A domestic "localhost" server scoped to those same
 *   direct names, skipFallback and finalQuery: the direct
 *   outbound resolves Iranian and manual bypass names
 *   through the phone's own resolver, on the phone, and a
 *   name in that scope never falls through to the remote
 *   road. The skipFallback stays on the domestic and
 *   private servers, unlike FakeDNS: a query FakeDNS does
 *   not answer (a type other than A or AAAA) must reach
 *   the remote fallback through the tunnel, never the
 *   phone resolver beside it.
 * - A localhost server scoped to the private and localhost
 *   names in every state, skipFallback and finalQuery, so
 *   local names are answered on the phone and never leak
 *   to the remote road. geosite:private joins that scope
 *   only while routing is active, the state where the geo
 *   files are proven present.
 * - PattNG's remote default last, Google DNS over HTTPS,
 *   the fallback for whatever FakeDNS does not answer. Its
 *   upstream queries ride the dns-module rule through the
 *   exit, inside the tunnel, never direct and never
 *   through Aether alone.
 *
 * There is no top-level "fakedns" block: the core's default
 * fake IP pools apply, PattNG's explicit choice. The
 * port-53 hijack into dns-out answers app queries entering
 * the TUN inside the core instead of riding the exit config
 * as raw UDP an exit may not relay; the TUN advertises
 * private DNS addresses feeding that hijack
 * (WayOutVpnService). A LAN guest's port 53 chains to the
 * exit like its other traffic, never into dns-out, so the
 * domestic localhost scope can never answer a guest from
 * the phone; the LAN inbound carries no fakedns
 * destOverride, so a guest fake address meets the LAN
 * guard's fakedns-pool block instead of reverting.
 *
 * Encrypted DNS: browser Secure DNS and Android Private
 * DNS never touch port 53, so they can answer beside this
 * road. WayOut does not block them: the known-endpoint and
 * port-853 block shipped in v0.9.20-beta degraded real
 * connections and was removed completely on 2026-12-26.
 * A leak test can therefore show the exit's resolver, or a
 * browser or system encrypted-DNS provider the user chose
 * riding the tunnel. That is this road working as ordered,
 * not a leak in it.
 *
 * IPv6: no queryStrategy, PattNG's shape. The TUN
 * advertises a private IPv6 DNS beside the IPv4 one,
 * routed in every state, so a system query over IPv6 meets
 * the same port-53 hijack. The LAN inbound is IPv4 only.
 *
 * The hosts map is PattNG's hardcoded one, verbatim: it
 * pins the well-known DNS provider hostnames to their
 * addresses so resolving them never depends on a resolver
 * that is not up yet.
 */
// File map: buildDnsSection (servers and hosts), dnsOutbound,
// buildRules (hijack and resolver roads), hosts map. Pure JSON
// construction; CoreManager decides where these pieces ride.
// Nothing here dials, resolves, or reads preferences.
object DnsConfig {

    /** PattNG's remote DNS default (AppConfig DNS_PROXY). */
    private const val REMOTE_DNS = "https://8.8.8.8/dns-query"

    /** PattNG's domestic DNS default: the single entry "localhost". */
    private const val DOMESTIC_DNS = "localhost"

    /** Routing tag of the domestic and private localhost servers. */
    private const val DOMESTIC_TAG = "domestic-dns"

    // Private and localhost names answered on the phone in
    // every state. The scope is ManualRouting's single
    // source, the same list it partitions manual scopes by
    // and RoutingRules directs by, single-label regexp and
    // reverse zones included.
    private val PRIVATE_LOCAL_DOMAINS =
        ManualRouting.privateDomainRuleScopes()

    // The plain shapes are constants; built once and reused,
    // the JSON elements are immutable. A manual scope builds
    // fresh, once per serving build.
    private val dnsSectionActive: JsonObject by lazy {
        buildDnsSectionUncached(true, emptyList(), emptyList())
    }
    private val dnsSectionOff: JsonObject by lazy {
        buildDnsSectionUncached(false, emptyList(), emptyList())
    }
    private val dnsRules: JsonArray by lazy { buildRulesUncached() }

    /**
     * The "dns" section (class doc). [manualDomains] are the
     * manual bypass direct scopes (ManualRouting
     * directDomainScopes, already geo-filtered and
     * private-free); [privateManualDomains] joins the
     * private localhost scope. Contract: immutable section;
     * callers must not mutate it.
     */
    fun buildDnsSection(
        routingActive: Boolean,
        manualDomains: List<String> = emptyList(),
        privateManualDomains: List<String> = emptyList(),
        preset: RoutingRules.Preset = RoutingRules.Preset.IRAN,
    ): JsonObject =
        if (manualDomains.isEmpty() && privateManualDomains.isEmpty() &&
            preset == RoutingRules.Preset.IRAN
        ) {
            if (routingActive) dnsSectionActive else dnsSectionOff
        } else {
            buildDnsSectionUncached(
                routingActive, manualDomains, privateManualDomains, preset,
            )
        }

    private fun buildDnsSectionUncached(
        routingActive: Boolean,
        manualDomains: List<String>,
        privateManualDomains: List<String>,
        preset: RoutingRules.Preset = RoutingRules.Preset.IRAN,
    ): JsonObject = buildJsonObject {
        // Private names stay out of the FakeDNS and domestic
        // scopes and ride the localhost scope below.
        // ManualRouting already partitions its scopes; the
        // partition repeats here so a caller handing a
        // private entry in manualDomains cannot widen either
        // scope. Scopes bounded at the manual cap, preset
        // scopes included in the count.
        val presetDomains = if (routingActive) {
            RoutingRules.directDomains(preset)
                .filter { !ManualRouting.isPrivateDomainScope(it) }
        } else {
            emptyList()
        }
        val boundedManual = manualDomains.distinct()
            .take(ManualRouting.MAX_ENTRIES)
        val directDomains = (presetDomains + boundedManual.filter {
            !ManualRouting.isPrivateDomainScope(it)
        }).distinct().take(ManualRouting.MAX_ENTRIES + 8)
        val privateDomains = (
            PRIVATE_LOCAL_DOMAINS +
                (if (routingActive) listOf("geosite:private") else emptyList()) +
                privateManualDomains.distinct()
                    .take(ManualRouting.MAX_ENTRIES) +
                boundedManual.filter { ManualRouting.isPrivateDomainScope(it) }
            ).distinct().take(ManualRouting.MAX_ENTRIES + 32)
        put(
            "servers",
            buildJsonArray {
                // FakeDNS first, no skipFallback (class doc):
                // scoped to the direct names when any stand,
                // unscoped routing-off with none, so a
                // foreign name still answers fake at once
                // and the exit resolves its domain.
                add(
                    buildJsonObject {
                        put("address", "fakedns")
                        if (directDomains.isNotEmpty()) {
                            put("domains", strings(directDomains))
                        }
                    },
                )
                if (directDomains.isNotEmpty()) {
                    // Domestic localhost for the direct
                    // names alone: skipFallback with
                    // finalQuery, so a direct name is
                    // answered on the phone or not at all,
                    // never by the remote road.
                    add(
                        buildJsonObject {
                            put("address", DOMESTIC_DNS)
                            put("domains", strings(directDomains))
                            put("skipFallback", true)
                            put("finalQuery", true)
                            put("tag", DOMESTIC_TAG)
                        },
                    )
                }
                // Private and localhost names, answered by
                // the phone resolver ahead of every other
                // road, scoped the same way.
                add(
                    buildJsonObject {
                        put("address", DOMESTIC_DNS)
                        put("domains", strings(privateDomains))
                        put("skipFallback", true)
                        put("finalQuery", true)
                        put("tag", DOMESTIC_TAG)
                    },
                )
                // PattNG's remote default, the fallback
                // behind FakeDNS, through the exit.
                add(JsonPrimitive(REMOTE_DNS))
            },
        )
        put("hosts", hosts())
        put("disableFallbackIfMatch", true)
        put("tag", "dns-module")
    }

    /** The "dns-out" outbound the port-53 hijack rule names: the core's DNS protocol outbound at PattNG's user level. */
    fun dnsOutbound(): JsonObject = buildJsonObject {
        put("tag", "dns-out")
        put("protocol", "dns")
        put(
            "settings",
            buildJsonObject {
                put("userLevel", 12)
            },
        )
    }

    /**
     * The DNS routing rules, in the order they ride near the
     * top of the serving rule list, behind the LAN guard:
     * guest port 53 chained to the exit, the internal
     * port-53 hijack into dns-out, the domestic localhost
     * queries out direct, and the resolver module's upstream
     * queries through the serving outbound. Contract:
     * immutable rules in serving order.
     */
    fun buildRules(): JsonArray = dnsRules

    private fun buildRulesUncached(): JsonArray = buildJsonArray {
        // LAN guest DNS first: chained to the exit, never
        // into dns-out, so the domestic localhost scope for
        // Iranian domains can never answer a guest from the
        // phone. The LAN guard rides ahead of these rules in
        // CoreManager, so guest DNS to a loopback or
        // reserved resolver is blocked before this rule can
        // chain it.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "proxy")
                put("port", "53")
                put("inboundTag", strings(listOf("socks-lan")))
            },
        )
        // The port-53 hijack: internal app DNS answered by
        // the core resolver (FakeDNS, domestic localhost,
        // remote fallback) instead of raw UDP through the
        // exit config.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "dns-out")
                put("port", "53")
                put("inboundTag", strings(listOf("socks")))
            },
        )
        // The domestic localhost servers' own queries go
        // direct: the direct-name scope and the private
        // scope, the one deliberate direct DNS road, scoped
        // to those names only.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "direct")
                put("inboundTag", strings(listOf(DOMESTIC_TAG)))
            },
        )
        // The resolver module's upstream queries, the
        // remote Google DoH fallback, ride the chain
        // through the exit, never direct.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "proxy")
                put("inboundTag", strings(listOf("dns-module")))
            },
        )
    }

    /** PattNG's hardcoded hosts map, verbatim and in its order. */
    private fun hosts(): JsonObject {
        val ciscoUmbrella = listOf("208.67.220.220", "208.67.222.222", "2620:119:35::35", "2620:119:53::53")
        val cloudflare1111 = listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001")
        val tencent = listOf("1.12.12.12", "120.53.53.53")
        return buildJsonObject {
            put("domain:googleapis.cn", "googleapis.com")
            // AdGuard unfiltered DoH pin (ManualRouting
            // preset): the hostname resolves from this
            // map, never from a resolver road that is
            // not standing yet.
            put(
                "unfiltered.adguard-dns.com",
                strings(
                    listOf(
                        "94.140.14.140", "94.140.14.141",
                        "2a10:50c0::1:ff", "2a10:50c0::2:ff",
                    ),
                ),
            )
            put(
                "dns.alidns.com",
                strings(listOf("223.5.5.5", "223.6.6.6", "2400:3200::1", "2400:3200:baba::1")),
            )
            put("dns.sse.cisco.com", strings(ciscoUmbrella))
            put("dns.umbrella.com", strings(ciscoUmbrella))
            put("one.one.one.one", strings(cloudflare1111))
            put("1dot1dot1dot1.cloudflare-dns.com", strings(cloudflare1111))
            put(
                "dns.cloudflare.com",
                strings(listOf("162.159.61.8", "172.64.41.8", "2a06:98c1:52::8", "2803:f800:53::8")),
            )
            put(
                "cloudflare-dns.com",
                strings(
                    listOf(
                        "104.16.248.249",
                        "104.16.249.249",
                        "2606:4700::6810:f8f9",
                        "2606:4700::6810:f9f9",
                    ),
                ),
            )
            put("engage.cloudflareclient.com", strings(listOf("162.159.192.1", "2606:4700:d0::a29f:c001")))
            put("doh.pub", strings(tencent))
            put("dot.pub", strings(tencent))
            put(
                "dns.google",
                strings(listOf("8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844")),
            )
            put("dns.quad9.net", strings(listOf("9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9")))
            put("dns.sb", strings(listOf("45.11.45.11", "185.222.222.222", "2a09::", "2a11::")))
            put(
                "common.dot.dns.yandex.net",
                strings(listOf("77.88.8.8", "77.88.8.1", "2a02:6b8::feed:0ff", "2a02:6b8:0:1::feed:0ff")),
            )
        }
    }

    private fun strings(values: List<String>): JsonArray = buildJsonArray {
        for (value in values) add(JsonPrimitive(value))
    }
}
