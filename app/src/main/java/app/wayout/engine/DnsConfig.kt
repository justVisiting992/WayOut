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
 * PattNG's DNS mechanism, copied whole from its CoreConfigManager
 * (configureDns and configureLocalDns) with its AppConfig defaults, and
 * adapted only at WayOut's seams: the SOCKS inbound tag is "socks",
 * the serving outbound tag is "proxy", and the only routing ruleset is
 * the Iran preset in RoutingRules.
 *
 * The DNS mechanism rides in the serving config in both routing
 * states, with one named adaptation at the routing seam:
 *
 * - Routing active: a "dns" section whose first server is fakedns,
 *   scoped to the preset's non-blocked domain rules and
 *   skipFallback, then a domestic
 *   "localhost" server for those same domains, and finally PattNG's
 *   remote DNS default, Google DNS over HTTPS. There is no top-level
 *   "fakedns" block: the core's default fake IP pools apply, which
 *   is PattNG's explicit choice (CoreConfigManager.configureLocalDns).
 * - Routing off: the fakedns server is omitted entirely, and the
 *   inbound sniffing drops "fakedns" with it (CoreManager),
 *   unless manual bypass domains stand (ManualRouting): those
 *   join the fakedns scope and get their own domestic server
 *   in either routing state, because a manual direct name
 *   must resolve domestic and answer fake exactly like a
 *   preset direct name, and the preset domestic servers ride
 *   only while routing is active. In both states a localhost
 *   server scoped to the private and localhost names stands
 *   ahead of the remote servers, so dns-out answers those
 *   names on the phone instead of leaking them to the remote
 *   resolver road. The fakedns skipFallback is load-bearing
 *   and named here because PattNG omits it: Xray's sortClients
 *   puts every non-skipFallback client in the fallback list
 *   for a domain no server scope matches, and dns-out queries
 *   with FakeEnable, so an unskipped fakedns answered every
 *   foreign name with a fake IP ahead of the selected remote
 *   server. The connection then carried the domain to the
 *   exit, whose own resolver (Google or Cloudflare on the
 *   leak test, 2026-12-25) answered instead of the dropdown
 *   choice. With skipFallback, fakedns answers only its
 *   scoped direct and manual names, domestic answers those
 *   same names for the direct road, private names stay
 *   localhost, and every other name goes to the selected
 *   remote servers alone. The remote servers are the
 *   user's manual DNS choice (ManualRouting.dnsPresetServers),
 *   auto being PattNG's default; their upstream road is still
 *   the dns-module rule to the proxy outbound, so a custom
 *   resolver is reached through the chain, never direct, and
 *   the +local shapes that would dial it direct are refused at
 *   parse time. This
 *   mirrors PattNG's own fakeDNS-off branch, verified in its source:
 *   configureLocalDns adds the fakedns server only when
 *   PREF_FAKE_DNS_ENABLED is on, and configureInbounds adds
 *   "fakedns" to destOverride only under the same flag, so a config
 *   with no fakedns server and no fakedns destOverride is a shape
 *   the fork already runs. WayOut maps routing-off onto that off
 *   branch because an unscoped fakedns server (empty domain list)
 *   would answer every name with a fake IP while no routing rule
 *   exists to carry the domestic names it exists for. Adaptation
 *   named: PattNG's flag is a user setting defaulting on, WayOut's
 *   is the routing toggle.
 * - A "dns-out" outbound (the core's DNS protocol outbound) that the
 *   port-53 hijack rule feeds, so app DNS queries entering the TUN are
 *   answered by the core resolver instead of riding the exit config as
 *   raw UDP, which an exit server may not relay at all.
 * - Routing rules at the top of the rule list: the port-53 hijack into
 *   dns-out, the domestic resolver's own queries out the direct
 *   outbound (routing active only, the only state where that outbound
 *   exists), and the resolver module's upstream queries through the
 *   serving outbound, so remote resolution rides the chain.
 *
 * The hosts map is PattNG's hardcoded one, verbatim: it pins the
 * well-known DNS provider hostnames to their addresses so resolving
 * them never depends on a resolver that is not up yet.
 *
 * DNS settings adaptations, named: PattNG exposes two
 * free-text preferences, pref_remote_dns and
 * pref_domestic_dns, comma-separated, parsed by
 * SettingsManager.getRemoteDnsServers and
 * getDomesticDnsServers with empty falling back to
 * DNS_PROXY and DNS_DIRECT. WayOut keeps that mechanism
 * and those fallbacks, and puts preset dropdowns in
 * front: a preset is a named server list, Manual is
 * PattNG's free text with line or comma separation and
 * stricter validation (invalid lines named, +local
 * refused). The status line and test button are WayOut
 * additions with no PattNG counterpart. Serve-stale and
 * parallel query were PattNG's defaults, off, until the
 * stall log of 2026-12-25 (build 40b4a2fa, Dyn selected):
 * with fakedns skipFallback the selected resolver really
 * answers foreign names, and Xray's TCP DNS client dials
 * a fresh chained connection per query with no reuse and
 * no retry (nameserver_tcp.go sendQuery), so a plain
 * preset pair queried sequentially stalls a lookup up to
 * the 4 second server timeout twice when the exit or the
 * resolver closes a dial without answering (core log
 * bursts of app/dns failed to read response length EOF
 * at 17:05, 17:11 and 17:13 Tehran while established
 * traffic flowed and the watcher ping replied). The
 * v0.9.19 road never paid this: unskipped fakedns
 * answered instantly and the exit resolved the domain.
 * Named adaptation: a multi-server remote or domestic
 * list races in parallel (Xray grouping races adjacent
 * servers with identical properties, which the preset
 * pairs are), every remote and non-localhost domestic
 * server carries a 3 second timeout instead of the 4
 * second default, and optimistic cache serves an expired
 * answer immediately while refreshing in the background,
 * bounded to 600 seconds past expiry so a stale address
 * cannot stand indefinitely. A single-server remote
 * (Auto, Google, Cloudflare, Quad9 DoH) keeps the
 * sequential PattNG shape; parallel would have nothing
 * to race. The cache lives in the core instance, so a
 * serving rebuild on exit switch or handover clears it.
 *
 * Named limits and adaptations:
 * - The port-53 hijack covers the internal SOCKS inbound
 *   only. A LAN client's plain DNS chains to the exit like
 *   its other traffic (adaptation: PattNG has one SOCKS
 *   inbound), so an Iranian-domain query from a guest is
 *   never answered by the phone's domestic localhost
 *   resolver and never reaches a LAN resolver from the phone.
 *   The dns section cannot scope a server by inbound, which
 *   is why the guest road is the chain instead of dns-out.
 *   Named limit: an exit that does not relay UDP leaves guest
 *   plain DNS unanswered, while guest DNS over TCP and HTTPS
 *   still chain. The private domain scope is left out of the
 *   fakedns scope and the chosen domestic servers' scope, and
 *   scoped to a localhost server instead: a fake answer would
 *   send a local name to the direct outbound as a fake
 *   address, and a chosen domestic resolver is still another
 *   party to leak a local name to. Named LAN limit: the dns
 *   section cannot scope a server by inbound, so a guest
 *   domain destination the core itself resolves could be
 *   answered from the phone's local names; guest port-53
 *   never enters dns-out, no direct rule names the guest
 *   inbound, and the answer still chains to the exit, never
 *   direct to the phone's LAN.
 * - Encrypted DNS bypass (device leak test 2026-12-25,
 *   Dyn selected, Google and Cloudflare answering): the
 *   core road was exact, fakedns skipFallback, domestic and
 *   private scoped, Dyn TCP the only fallback, port 53
 *   hijacked. Browser Secure DNS and Android Private DNS
 *   never touch port 53: DoH on 443 and DoT on 853 ride
 *   the TUN as ordinary TLS to the provider the browser or
 *   system chose, TUN DNS 1.1.1.1 inviting Cloudflare
 *   upgrade, bypassing the dropdown entirely. The TUN
 *   therefore advertises a private DNS address inside its
 *   own subnet (WayOutVpnService TUN_DNS, WhiteDNS's
 *   198.18.0.2 shape), never a known provider address
 *   Chrome or Android can auto-upgrade, and encrypted DNS
 *   is blocked on the internal inbound only, ahead of
 *   manual and preset rules: all of port 853, the
 *   dedicated DoT and DoQ port, to any destination, and
 *   known DoH endpoints on 443 by sniffed domain and by
 *   address, IPv6 addresses included, because ECH hides
 *   the inner SNI of a Cloudflare DoH connection and the
 *   IPv6 anycast addresses were the gap in the first
 *   block (latest9 leak test still Google and
 *   Cloudflare, 2026-12-25). Opportunistic Private DNS
 *   and browser Secure
 *   DNS then fall back to system DNS, which is the port-53
 *   hijack into the selected resolver. The core's own
 *   upstream is exempt by inbound tag (dns-module and
 *   domestic-dns never match), so selecting Google or
 *   Cloudflare still works through the core. Named limits:
 *   an unknown or custom encrypted-DNS endpoint still
 *   bypasses, a strict Private DNS hostname breaks
 *   instead of falling back, split-excluded apps bypass
 *   the TUN whole, and LAN guests keep their chained
 *   road. All of 853 is blocked on the internal inbound:
 *   nothing but encrypted DNS legitimately rides that
 *   port, and the known-endpoint-only shape left strict
 *   and unknown DoT hosts answering beside the dropdown.
 * - IPv6: the dns section sets no queryStrategy, PattNG's
 *   shape, so AAAA answers ride as the resolvers give them,
 *   fakedns answers from its default pools, and the LAN
 *   inbound listens on IPv4 only (CoreManager), so LAN sharing
 *   has no IPv6 road at all. Whether an AAAA answer is usable
 *   depends on the TUN capture and the exit, outside this file.
 */
// File map: buildDnsSection (servers and hosts), dnsOutbound,
// buildRules (hijack and resolver roads), hosts map. Pure JSON
// construction, built once and reused; CoreManager decides where
// these pieces ride in the serving config and whether routing is
// active. Nothing here dials, resolves, or reads preferences.
object DnsConfig {

    /** Inbound tag of the loopback DNS test SOCKS (CoreManager). */
    const val DNS_TEST_TAG = "socks-dns-test"

    /** PattNG's remote DNS default (AppConfig DNS_PROXY). */
    private const val REMOTE_DNS = "https://8.8.8.8/dns-query"

    /** PattNG's domestic DNS default: the single entry "localhost". */
    private const val DOMESTIC_DNS = "localhost"

    /**
     * Per-server DNS timeout, under Xray's 4 second default:
     * the chained road answers in well under this on a
     * healthy exit (watcher delay 288 to 428 ms in the
     * stall log), and a dead dial must fail the lookup
     * fast enough for the parallel peer or the app retry
     * to land instead of reading as a stall.
     */
    private const val DNS_TIMEOUT_MS = 3000

    /** Optimistic-cache bound past expiry, seconds (class doc). */
    private const val SERVE_EXPIRED_TTL_SECONDS = 600

    /**
     * The "dns" section. Server construction order is PattNG's: the
     * fakedns server first, the domestic server next, the remote
     * default last. The fakedns and domestic domain scopes are the
     * preset's non-blocked domain rules, taken from RoutingRules as
     * the single source, joined by [manualDomains] (ManualRouting
     * directDomainScopes, already geo-filtered and private-free).
     * With routing off and no manual domains there is no fakedns
     * server and no chosen domestic server: PattNG's
     * fakeDNS-off shape (see the class doc), plus the private
     * localhost server below. Manual domains alone bring the
     * fakedns server and the chosen domestic servers scoped to
     * them, in either routing state. [privateManualDomains]
     * (ManualRouting privateDomainScopes) joins the private
     * localhost scope. [remoteServers] replaces the single
     * remote default; an empty list falls back to it, never to
     * no resolver.
     */
    // The plain shapes are constants; built once and reused, the
    // JSON elements are immutable. A manual scope or a chosen
    // remote server builds fresh, once per serving build.
    private val dnsSectionActive: JsonObject by lazy { buildDnsSectionUncached(true, emptyList(), listOf(REMOTE_DNS)) }
    private val dnsSectionOff: JsonObject by lazy { buildDnsSectionUncached(false, emptyList(), listOf(REMOTE_DNS)) }
    private val rulesActive: JsonArray by lazy { buildRulesUncached(true, false) }
    private val rulesOff: JsonArray by lazy { buildRulesUncached(false, false) }

    /** Contract: immutable section for the routing state and manual scope; callers must not mutate it. */
    fun buildDnsSection(
        routingActive: Boolean,
        manualDomains: List<String> = emptyList(),
        remoteServers: List<String> = listOf(REMOTE_DNS),
        domesticServers: List<String> = listOf(DOMESTIC_DNS),
        privateManualDomains: List<String> = emptyList(),
    ): JsonObject =
        if (manualDomains.isEmpty() && privateManualDomains.isEmpty() &&
            remoteServers == listOf(REMOTE_DNS) &&
            domesticServers == listOf(DOMESTIC_DNS)
        ) {
            if (routingActive) dnsSectionActive else dnsSectionOff
        } else {
            buildDnsSectionUncached(
                routingActive, manualDomains, remoteServers, domesticServers,
                privateManualDomains,
            )
        }

    // Private and localhost names answered on the phone in
    // every state. geosite:private joins only while routing
    // is active, the state where the geo files are proven
    // present; naming the category with the files missing or
    // corrupt would refuse the whole config. The reserved
    // suffix scopes need no geo file and stand routing-off.
    // Same reserved local scope ManualRouting partitions by:
    // every suffix here is answered on the phone or not at
    // all, never leaked to a chosen domestic or remote
    // resolver. Keep in step with ManualRouting's
    // PRIVATE_SUFFIXES; a suffix present in one and absent
    // in the other would scope a manual name to localhost
    // while the same name from an app leaked remote.
    private val PRIVATE_LOCAL_DOMAINS = listOf(
        "domain:localhost", "full:localhost",
        "domain:local", "domain:internal", "domain:home.arpa",
        "domain:lan", "domain:home", "domain:corp",
        "domain:intranet", "domain:localdomain",
        "domain:onion", "domain:exit",
    )

    private fun buildDnsSectionUncached(
        routingActive: Boolean,
        manualDomains: List<String>,
        remoteServers: List<String>,
        domesticServers: List<String> = listOf(DOMESTIC_DNS),
        privateManualDomains: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        // Bounded like the manual parser bounds its lists: a
        // caller handing duplicates or an oversized list can
        // never multiply server objects in the config.
        val domestic = domesticServers.distinct()
            .take(ManualRouting.MAX_DNS_SERVERS)
            .ifEmpty { listOf(DOMESTIC_DNS) }
        val remote = remoteServers.distinct()
            .take(ManualRouting.MAX_DNS_SERVERS)
            .ifEmpty { listOf(REMOTE_DNS) }
        // Private names stay out of the fakedns and chosen
        // domestic scopes and ride the localhost scope below.
        // ManualRouting already partitions its scopes; the
        // partition repeats here so a caller handing a private
        // entry in manualDomains cannot widen either scope.
        val presetDomains = if (routingActive) {
            RoutingRules.directDomains()
                .filter { !ManualRouting.isPrivateDomainScope(it) }
        } else {
            emptyList()
        }
        val normalManual = manualDomains.filter { !ManualRouting.isPrivateDomainScope(it) }
        val fakednsDomains = (presetDomains + normalManual).distinct()
        val privateDomains = (
            PRIVATE_LOCAL_DOMAINS +
                (if (routingActive) listOf("geosite:private") else emptyList()) +
                privateManualDomains +
                manualDomains.filter { ManualRouting.isPrivateDomainScope(it) }
            ).distinct()
        put(
            "servers",
            buildJsonArray {
                if (fakednsDomains.isNotEmpty()) {
                    add(
                        buildJsonObject {
                            put("address", "fakedns")
                            put("domains", strings(fakednsDomains))
                            // Scoped names only: without this,
                            // Xray's fallback list hands every
                            // unmatched foreign name to fakedns
                            // ahead of the selected remote
                            // server (class doc, leak root).
                            put("skipFallback", true)
                        },
                    )
                }
                if (fakednsDomains.isNotEmpty()) {
                    // Bounded dedupe (audit fix): PattNG emits
                    // one domestic server object per direct
                    // domain rule, and the manual scope added
                    // another set, so a three-server preset
                    // duplicated every scope. The scopes union
                    // is the same set of names, so one object
                    // per domestic server carrying the merged
                    // scope resolves identically with at most
                    // MAX_DNS_SERVERS objects. skipFallback on
                    // every server, finalQuery on the last, so
                    // a dead first resolver still leaves the
                    // last one queried and no name falls
                    // through to the remote road.
                    domestic.forEachIndexed { serverIndex, server ->
                        add(
                            buildJsonObject {
                                put("address", server)
                                put("domains", strings(fakednsDomains))
                                put("skipFallback", true)
                                if (serverIndex == domestic.lastIndex) {
                                    put("finalQuery", true)
                                }
                                put("tag", "domestic-dns")
                                // Direct road, same bound as
                                // remote: a dead domestic
                                // resolver must not stall a
                                // direct name for the 4
                                // second default. Localhost
                                // ignores timeoutMs in Xray.
                                if (server != DOMESTIC_DNS) {
                                    put("timeoutMs", DNS_TIMEOUT_MS)
                                }
                            },
                        )
                    }
                }
                // Private and localhost names, answered by
                // the phone resolver ahead of the remote
                // road. skipFallback with finalQuery: a name
                // in this scope never falls through to the
                // remote servers, so it cannot leak there
                // when the local answer is empty.
                add(
                    buildJsonObject {
                        put("address", DOMESTIC_DNS)
                        put("domains", strings(privateDomains))
                        put("skipFallback", true)
                        put("finalQuery", true)
                        put("tag", "domestic-dns")
                    },
                )
                for (server in remote) {
                    // Object shape, not a bare string, so
                    // every remote server carries the
                    // bounded timeout (class doc). Adjacent
                    // objects with identical properties
                    // form one parallel race group in
                    // Xray; address is not a grouping
                    // field, so a preset pair races.
                    add(
                        buildJsonObject {
                            put("address", server)
                            put("timeoutMs", DNS_TIMEOUT_MS)
                        },
                    )
                }
            },
        )
        put("hosts", hosts())
        put("disableFallbackIfMatch", true)
        // Optimistic cache (class doc): expired answers
        // serve immediately, refresh in background,
        // bounded past expiry.
        put("serveStale", true)
        put("serveExpiredTTL", SERVE_EXPIRED_TTL_SECONDS)
        // Race only where a list can race (class doc):
        // a multi-server remote pair, or a multi-server
        // domestic list standing in the fakedns scope.
        put(
            "enableParallelQuery",
            remote.size > 1 ||
                (fakednsDomains.isNotEmpty() && domestic.size > 1),
        )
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
     * The DNS routing rules, in the order they ride near the top of
     * the serving rule list, behind the LAN guard: guest port-53
     * chained to the exit, the internal port-53 hijack into
     * dns-out, the domestic
     * resolver's queries out direct (routing active only), and the
     * resolver module's upstream queries through the serving outbound.
     */
    /**
     * Contract: immutable rules in serving order, LAN guard ahead
     * of them in CoreManager. [hasManualDirect] is kept for the
     * caller's shape; the domestic direct rule stands in every
     * state now, because the private localhost server does.
     */
    fun buildRules(routingActive: Boolean, hasManualDirect: Boolean = false): JsonArray =
        if (!hasManualDirect) {
            if (routingActive) rulesActive else rulesOff
        } else {
            buildRulesUncached(routingActive, true)
        }

    // Known public encrypted-DNS endpoints blocked on the
    // internal inbound (class doc): browser Secure DNS and
    // opportunistic Private DNS defaults plus every preset
    // provider's encrypted face. Domain rules ride the
    // TLS and QUIC sniffing the internal inbound already
    // does; address rules catch IP-literal DoH and DoT.
    private val ENCRYPTED_DNS_DOMAINS = listOf(
        "domain:dns.google", "domain:cloudflare-dns.com",
        "domain:mozilla.cloudflare-dns.com", "domain:one.one.one.one",
        "domain:dns.quad9.net", "domain:dns.adguard-dns.com",
        "domain:dns.nextdns.io", "domain:doh.opendns.com",
        "domain:dns.umbrella.com", "domain:doh.cleanbrowsing.org",
        "domain:dns.controld.com", "domain:doh.mullvad.net",
        "domain:dns.alidns.com", "domain:common.dot.dns.yandex.net",
        "domain:doh.pub", "domain:dns.sse.cisco.com",
        "domain:dns.umbrella.com", "domain:dns.sb", "domain:dns.cloudflare.com",
        "domain:cloudflare-ech.com",
    ).distinct()
    private val ENCRYPTED_DNS_IPS = listOf(
        "8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844",
        "1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001",
        "162.159.61.8", "172.64.41.8", "104.16.248.249", "104.16.249.249",
        "2606:4700::6810:f8f9", "2606:4700::6810:f9f9",
        "2a06:98c1:52::8", "2803:f800:53::8",
        "9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9",
        "94.140.14.14", "94.140.15.15", "94.140.14.15", "94.140.15.16",
        "208.67.222.222", "208.67.220.220", "2620:119:35::35", "2620:119:53::53",
        "45.90.28.0", "45.90.30.0", "185.228.168.9", "185.228.168.10",
        "76.76.2.0", "76.76.10.0", "194.242.2.2",
        "223.5.5.5", "223.6.6.6", "2400:3200::1", "2400:3200:baba::1",
        "77.88.8.8", "77.88.8.1", "1.12.12.12", "120.53.53.53",
        "45.11.45.11", "185.222.222.222", "2a09::", "2a11::",
    )

    private fun buildRulesUncached(routingActive: Boolean, hasManualDirect: Boolean): JsonArray = buildJsonArray {
        // LAN guest DNS first: chained to the exit, never into
        // dns-out, so the domestic localhost scope for Iranian
        // domains can never answer a guest from the phone. The
        // LAN guard rides ahead of these rules in CoreManager,
        // so guest DNS to a loopback or reserved resolver is
        // blocked before this rule can chain it.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "proxy")
                put("port", "53")
                put("inboundTag", strings(listOf("socks-lan")))
            },
        )
        // The DNS test inbound (CoreManager DNS_TEST_PORT,
        // loopback only): its port-53 traffic chains to the
        // exit instead of meeting the hijack below, so the
        // test button can reach a named plain resolver
        // (Dyn, AdGuard, Verisign, a staged manual server)
        // through the tunnel and prove that server, not the
        // serving resolver. Every other port from that
        // inbound is blocked: it exists for DNS tests alone.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "proxy")
                put("port", "53")
                put("inboundTag", strings(listOf(DNS_TEST_TAG)))
            },
        )
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "block")
                put("port", "0-65535")
                put("inboundTag", strings(listOf(DNS_TEST_TAG)))
            },
        )
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "dns-out")
                put("port", "53")
                put("inboundTag", strings(listOf("socks")))
            },
        )
        // Encrypted-DNS bypass block, internal inbound only
        // (class doc): all of port 853, TCP and UDP, to any
        // destination, and known DoH endpoints on 443 by
        // sniffed domain and by address, IPv6 included, so
        // browser Secure DNS and opportunistic Private DNS
        // fall back to the hijacked system road and the
        // selected resolver answers. Ahead of manual and
        // preset rules by construction in CoreManager: a
        // manual bypass entry naming a resolver endpoint
        // cannot reopen the leak. The core upstream rides
        // dns-module and domestic-dns inbound tags and
        // never matches, and the DNS test inbound keeps
        // its own port-53 road above.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "block")
                put("port", "853")
                put("inboundTag", strings(listOf("socks")))
            },
        )
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "block")
                put("port", "443")
                put("inboundTag", strings(listOf("socks")))
                put("domain", strings(ENCRYPTED_DNS_DOMAINS))
            },
        )
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "block")
                put("port", "443")
                put("inboundTag", strings(listOf("socks")))
                put("ip", strings(ENCRYPTED_DNS_IPS))
            },
        )
        // The domestic resolver's own queries go direct: the
        // preset domestic servers while routing is active, the
        // manual domestic servers whenever manual domains
        // stand, and the private localhost server in every
        // state. This is the one deliberate direct DNS road,
        // scoped to direct and private names only; the remote
        // resolver below still rides the chain.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "direct")
                put("inboundTag", strings(listOf("domestic-dns")))
            },
        )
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
