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
 *   internal inbound's sniffing drops "fakedns" with it
 *   (CoreManager; the LAN inbound never carries it in any
 *   state, so a guest fake address meets the LAN guard's
 *   fakedns-pool block instead of reverting to its domain),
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
 *   auto being PattNG's default. Encrypted servers (https
 *   and quic shapes) ride the dns-module rule through the
 *   exit, which cannot read or redirect them. Plain
 *   servers (tcp, udp and bare shapes: Verisign, Dyn and
 *   bare manual addresses, which publish no encrypted
 *   endpoint) carry the plain-dns tag and ride Aether
 *   alone, never the untrusted exit: plain DNS through an
 *   exit can be transparently redirected to the exit's
 *   own resolver whatever address was dialed, and the
 *   latest10 Verisign leak test (2026-12-25, Singapore
 *   Datacamp exit, Chrome BrowserLeaks Google and Tiggee
 *   IPv6, 105 servers, no known-DoH block attempt logged)
 *   is that road answering beside the dropdown. Named
 *   adaptation and tradeoff: plain queries leave through
 *   the WARP entry instead of the exit, so Cloudflare
 *   sees them after the MASQUE egress and the exit sees
 *   none of them; every app byte still chains through
 *   the exit, and routeOnly sniffing (CoreManager) keeps
 *   the exit from re-resolving sniffed domains. A custom
 *   resolver is never dialed direct, and the +local
 *   shapes that would dial it direct are refused at
 *   parse time. This
 *   mirrors PattNG's own fakeDNS-off branch, verified in its source:
 *   configureLocalDns adds the fakedns server only when
 *   PREF_FAKE_DNS_ENABLED is on, and configureInbounds adds
 *   "fakedns" to destOverride only under the same flag, so a config
 *   with no fakedns server and no fakedns destOverride is a shape
 *   the fork already runs. WayOut's internal inbound follows
 *   that pairing; its LAN inbound is the named exception,
 *   carrying no fakedns destOverride in any state, because a
 *   guest must never spend the phone's internal fake tokens.
 *   WayOut maps routing-off onto that off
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
 * Named adaptation: an adjacent same-shape server pair
 * races in parallel (Xray grouping races adjacent
 * servers with identical properties, and the per-shape
 * routing tags below keep unlike shapes, AliDNS and
 * Yandex DoH ahead of their plain pairs above all, out
 * of one race group: a plain answer must never beat the
 * encrypted server the preset put first), every remote
 * and non-localhost domestic server carries a 3 second
 * timeout instead of the 4 second default, and
 * optimistic cache serves an expired answer immediately
 * while refreshing in the background, bounded to 120
 * seconds past expiry. The bound is deliberately short:
 * it only has to cover a transient chained-road stall
 * while the background refresh lands, and every extra
 * minute is a minute a stale private, manual or direct
 * address can stand past the TTL its owner set. A
 * single-server remote (Auto, Google, Cloudflare,
 * Quad9 DoH) keeps the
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
 *   known encrypted-DNS endpoints on every port by
 *   sniffed domain and by address, IPv6 addresses
 *   included, because a listed endpoint on an alternate
 *   port is the same bypass with a different number, and
 *   ECH hides
 *   the inner SNI of a Cloudflare DoH connection and the
 *   IPv6 anycast addresses were the gap in the first
 *   block (latest9 leak test still Google and
 *   Cloudflare, 2026-12-25). Opportunistic Private DNS
 *   and browser Secure
 *   DNS then fall back to system DNS, which is the port-53
 *   hijack into the selected resolver. The core's own
 *   upstream is exempt by inbound tag (the dns-module
 *   and domestic shape tags never match), so selecting
 *   Google or Cloudflare still works through the core.
 *   Port 53 to a listed endpoint meets the hijack ahead
 *   of the block and is answered by the selected
 *   resolver, never blocked and never forwarded. Named
 *   limits:
 *   an unknown or custom encrypted-DNS endpoint still
 *   bypasses, a strict Private DNS hostname breaks
 *   instead of falling back, split-excluded apps bypass
 *   the TUN whole, and LAN guests keep their chained
 *   road. All of 853 is blocked on the internal inbound:
 *   nothing but encrypted DNS legitimately rides that
 *   port, and the known-endpoint-only shape left strict
 *   and unknown DoT hosts answering beside the dropdown.
 *   The known-endpoint half is no longer a hand list:
 *   EncryptedDns carries HaGeZi's maintained encrypted
 *   DNS bypass list (3,582 domains, 1,444 IPv4 addresses
 *   bundled, GPL-3.0, refreshed through the tunnel) over
 *   a hand seed that keeps the IPv6 anycast addresses
 *   and the endpoints the list misses, and counts the
 *   blocked attempts by shape so the status line and
 *   the log can name the bypass.
 * - IPv6: the dns section sets no queryStrategy, PattNG's
 *   shape, so AAAA answers ride as the resolvers give them
 *   and fakedns answers from its default pools. The TUN
 *   advertises a private IPv6 DNS beside the IPv4 one
 *   (WayOutVpnService TUN_DNS6, routed /128 in every
 *   state), so a system resolver query over IPv6 meets
 *   the same port-53 hijack instead of leaving beside
 *   the tunnel under bypass-LAN, and the 853 and listed
 *   endpoint blocks match both families because a field
 *   rule with no network condition matches TCP and UDP
 *   alike. The
 *   LAN inbound listens on IPv4 only (CoreManager), so
 *   LAN sharing has no IPv6 road at all. Whether an AAAA
 *   answer is usable depends on the exit, outside this
 *   file.
 */
// File map: buildDnsSection (servers and hosts), dnsOutbound,
// buildRules (hijack and resolver roads), hosts map. Pure JSON
// construction, built once and reused; CoreManager decides where
// these pieces ride in the serving config and whether routing is
// active. Nothing here dials, resolves, or reads preferences.
object DnsConfig {

    /** Inbound tag of the loopback DNS test SOCKS (CoreManager). */
    const val DNS_TEST_TAG = "socks-dns-test"

    /** Routing tag plain TCP remote servers carry (class doc). */
    const val PLAIN_DNS_TAG = "plain-dns"

    // Per-shape routing tags. The tag is a server
    // property Xray's parallel grouping reads, so unlike
    // shapes carrying unlike tags can never race in one
    // group: AliDNS and Yandex DoH ahead of their plain
    // pairs, a custom https beside a bare address, a tcp
    // server beside a udp one. Every tag here has its
    // road rule in buildRules, by shape family.
    private const val PLAIN_DNS_UDP_TAG = "plain-dns-udp"
    private const val REMOTE_HTTPS_TAG = "dns-module-https"
    private const val REMOTE_QUIC_TAG = "dns-module-quic"
    private const val DOMESTIC_TAG = "domestic-dns"
    private const val DOMESTIC_HTTPS_TAG = "domestic-dns-https"
    private const val DOMESTIC_QUIC_TAG = "domestic-dns-quic"
    private const val DOMESTIC_TCP_TAG = "domestic-dns-tcp"

    /** Shape class of a server string, ManualRouting's parse. */
    private fun shapeOf(server: String): String =
        ManualRouting.dnsDestination(server)?.shape ?: "udp"

    private fun remoteTag(server: String): String = when (shapeOf(server)) {
        "https" -> REMOTE_HTTPS_TAG
        "quic" -> REMOTE_QUIC_TAG
        "tcp" -> PLAIN_DNS_TAG
        else -> PLAIN_DNS_UDP_TAG
    }

    private fun domesticTag(server: String): String = when (shapeOf(server)) {
        "https" -> DOMESTIC_HTTPS_TAG
        "quic" -> DOMESTIC_QUIC_TAG
        "tcp" -> DOMESTIC_TCP_TAG
        else -> DOMESTIC_TAG
    }

    /** Aether outbound tag, CoreManager's chain hop. */
    const val AETHER_TAG = "proxy-proxy-1"

    /**
     * Plain remote shape: anything that is not an
     * encrypted https or quic endpoint. tcp, udp and
     * bare addresses can be redirected by whoever
     * carries them, so they never ride the exit.
     */
    fun isPlainRemote(server: String): Boolean {
        val lower = server.trim().lowercase()
        return !lower.startsWith("https://") &&
            !lower.startsWith("quic://")
    }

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
    private const val SERVE_EXPIRED_TTL_SECONDS = 120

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
     * remote default; an empty list stands no remote server,
     * fail closed, the all-invalid manual shape, and a
     * non-public remote literal is dropped here as a second
     * gate behind the parser. An empty [domesticServers]
     * with a direct scope standing stands a refused
     * finalQuery server for that scope instead of silently
     * system or remote.
     */
    // The plain shapes are constants; built once and reused, the
    // JSON elements are immutable. A manual scope or a chosen
    // remote server builds fresh, once per serving build.
    private val dnsSectionActive: JsonObject by lazy { buildDnsSectionUncached(true, emptyList(), listOf(REMOTE_DNS)) }
    private val dnsSectionOff: JsonObject by lazy { buildDnsSectionUncached(false, emptyList(), listOf(REMOTE_DNS)) }
    // Rules cache keyed by everything the rules read:
    // the encrypted-DNS list version, the routing state,
    // the manual-direct flag and the serving remote
    // destinations the test inbound allows exactly. A
    // refreshed list or a changed resolver applies at the
    // next serving rebuild, never mid-config.
    private data class RulesKey(
        val version: String,
        val routingActive: Boolean,
        val hasManualDirect: Boolean,
        val remoteSignature: String,
    )

    @Volatile
    private var rulesCache: Pair<RulesKey, JsonArray>? = null

    // The serving remote servers the last section build
    // stood. CoreManager builds the dns section ahead of
    // the routing rules in one serving build, so the
    // test-inbound exact rules read the same generation
    // the section carries, custom servers included,
    // without a second channel through the caller.
    @Volatile
    private var servingRemoteServers: List<String> = listOf(REMOTE_DNS)

    /** Contract: immutable section for the routing state and manual scope; callers must not mutate it. */
    fun buildDnsSection(
        routingActive: Boolean,
        manualDomains: List<String> = emptyList(),
        remoteServers: List<String> = listOf(REMOTE_DNS),
        domesticServers: List<String> = listOf(DOMESTIC_DNS),
        privateManualDomains: List<String> = emptyList(),
    ): JsonObject {
        servingRemoteServers = remoteServers.distinct()
            .take(ManualRouting.MAX_DNS_SERVERS)
            .filter { !ManualRouting.isNonPublicDnsServer(it) }
        return if (manualDomains.isEmpty() && privateManualDomains.isEmpty() &&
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
    }

    // Private and localhost names answered on the phone in
    // every state. geosite:private joins only while routing
    // is active, the state where the geo files are proven
    // present; naming the category with the files missing or
    // corrupt would refuse the whole config. The reserved
    // suffix scopes need no geo file and stand routing-off.
    // The scope itself is ManualRouting's single source,
    // the same list it partitions manual scopes by and
    // RoutingRules directs by, single-label regexp and
    // reverse zones included: a suffix present in one
    // surface and absent in another would scope a manual
    // name to localhost while the same name from an app
    // leaked remote.
    private val PRIVATE_LOCAL_DOMAINS =
        ManualRouting.privateDomainRuleScopes()

    private fun buildDnsSectionUncached(
        routingActive: Boolean,
        manualDomains: List<String>,
        remoteServers: List<String>,
        domesticServers: List<String> = listOf(DOMESTIC_DNS),
        privateManualDomains: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        // Bounded like the manual parser bounds its lists: a
        // caller handing duplicates or an oversized list can
        // never multiply server objects in the config. An
        // empty domestic or remote list stays empty, fail
        // closed (buildDnsSection doc); a non-public remote
        // literal drops at this second gate.
        val domestic = domesticServers.distinct()
            .take(ManualRouting.MAX_DNS_SERVERS)
        val remote = remoteServers.distinct()
            .take(ManualRouting.MAX_DNS_SERVERS)
            .filter { !ManualRouting.isNonPublicDnsServer(it) }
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
        // Scopes bounded at the manual cap, preset scopes
        // included in the count: no caller list can grow
        // the config past what the parser would have kept.
        val boundedManual = manualDomains.distinct()
            .take(ManualRouting.MAX_ENTRIES)
        val normalManual = boundedManual
            .filter { !ManualRouting.isPrivateDomainScope(it) }
        val fakednsDomains = (presetDomains + normalManual)
            .distinct().take(ManualRouting.MAX_ENTRIES + 8)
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
                    if (domestic.isEmpty()) {
                        // Fail closed: an all-invalid manual
                        // domestic list stands a refused
                        // finalQuery server for the direct
                        // scope, a TCP dial to the discard
                        // port on loopback that the direct
                        // road refuses at once, so a direct
                        // name fails instead of falling
                        // through to the remote road or
                        // silently to the phone resolver.
                        add(
                            buildJsonObject {
                                put("address", "tcp://127.0.0.1:9")
                                put("domains", strings(fakednsDomains))
                                put("skipFallback", true)
                                put("finalQuery", true)
                                put("tag", DOMESTIC_TCP_TAG)
                                put("timeoutMs", DNS_TIMEOUT_MS)
                            },
                        )
                    }
                    domestic.forEachIndexed { serverIndex, server ->
                        add(
                            buildJsonObject {
                                put("address", server)
                                put("domains", strings(fakednsDomains))
                                put("skipFallback", true)
                                if (serverIndex == domestic.lastIndex) {
                                    put("finalQuery", true)
                                }
                                put("tag", domesticTag(server))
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
                        put("tag", DOMESTIC_TAG)
                    },
                )
                for (server in remote) {
                    // Object shape, not a bare string, so
                    // every remote server carries the
                    // bounded timeout (class doc). Adjacent
                    // objects with identical properties
                    // form one parallel race group in
                    // Xray; address is not a grouping
                    // field, so a same-shape preset pair
                    // races, and the per-shape tag keeps
                    // unlike shapes out of one group. Plain
                    // shapes carry a plain tag, the
                    // Aether-only road in buildRules;
                    // encrypted shapes carry their shape
                    // tag and ride the exit. Xray's
                    // per-server tag overrides the section
                    // tag as the routing inbound tag
                    // (app/dns dns.go, nameserver.go).
                    add(
                        buildJsonObject {
                            put("address", server)
                            put("timeoutMs", DNS_TIMEOUT_MS)
                            put("tag", remoteTag(server))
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
        // Race only an adjacent same-shape pair (class
        // doc): the plain preset pairs, a same-shape
        // custom pair, the plain pair behind AliDNS or
        // Yandex DoH. Unlike shapes never race, so a
        // plain answer cannot beat the encrypted server
        // standing ahead of it.
        fun hasSameShapePair(servers: List<String>): Boolean =
            servers.zipWithNext().any { (a, b) -> shapeOf(a) == shapeOf(b) }
        put(
            "enableParallelQuery",
            hasSameShapePair(remote) ||
                (fakednsDomains.isNotEmpty() && hasSameShapePair(domestic)),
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
     * caller's shape and rides the cache key; the domestic
     * direct rule stands in every state now, because the
     * private localhost server does. [remoteServers] names the
     * serving remote list for the test-inbound exact rules;
     * null reads the list the last section build stood, the
     * CoreManager order.
     */
    fun buildRules(
        routingActive: Boolean,
        hasManualDirect: Boolean = false,
        remoteServers: List<String>? = null,
    ): JsonArray {
        val remote = (remoteServers ?: servingRemoteServers)
            .distinct().take(ManualRouting.MAX_DNS_SERVERS)
            .filter { !ManualRouting.isNonPublicDnsServer(it) }
        val key = RulesKey(
            EncryptedDns.version(), routingActive, hasManualDirect,
            remote.joinToString(","),
        )
        val cached = rulesCache
        if (cached != null && cached.first == key) return cached.second
        val built = buildRulesUncached(remote)
        rulesCache = key to built
        return built
    }

    // Known public encrypted-DNS endpoints blocked on the
    // internal inbound (class doc) come from EncryptedDns:
    // HaGeZi's maintained list over the hand seed. Domain
    // rules ride the TLS and QUIC sniffing the internal
    // inbound already does; address rules catch IP-literal
    // DoH and the ECH-hidden IPv6 anycast road.

    /**
     * Exact test destinations: every remote preset server
     * and the serving remote list, each with the road its
     * serving shape rides, plain shapes to Aether and
     * encrypted shapes to the exit. A staged preset change
     * tests on its exact road before it applies; a staged
     * custom server the serving config does not carry yet
     * rides the narrow shape fallback in the rules below.
     */
    private fun testDestinations(
        remote: List<String>,
    ): List<ManualRouting.DnsDestination> {
        val presets = listOf(
            "auto", "cloudflare", "google", "quad9",
            "adguard", "verisign", "dyn",
        ).flatMap { ManualRouting.dnsPresetServers(it, "") }
        return (presets + remote)
            .mapNotNull { ManualRouting.dnsDestination(it) }
            .filter { !ManualRouting.isNonPublicLiteral(it.host) }
            .distinct()
            .take(32)
    }

    private fun buildRulesUncached(remote: List<String>): JsonArray = buildJsonArray {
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
        // loopback only) is the dedicated test road for
        // every remote leg, mirroring the serving shape
        // without the general internal road: a DoH preset
        // no longer meets the encrypted-DNS block below
        // and false-fails, a plain preset no longer rides
        // the exit that could redirect it, and no leg can
        // fall into a manual or preset direct rule and
        // prove a local road instead of the named server.
        // Security shape, in order: private and reserved
        // destinations and private names block first, so
        // the test road can never probe the phone's LAN;
        // exact preset and serving destinations ride their
        // serving road; a narrow fallback carries a staged
        // custom server on the standard DNS ports only,
        // plain port 53 to Aether and DoH port 443 TCP to
        // the exit, never direct and never an arbitrary
        // port; everything else blocks. Named limit: the
        // inbound is loopback with no auth, so any local
        // app that knows the port can reach those same
        // DNS-shaped destinations through the chain. It
        // cannot reach the LAN, cannot go direct, and
        // cannot use the road as a general proxy, which
        // is the bound the staged-custom test requires:
        // the running core's rules are static and the
        // staged list is not in them until it applies.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "block")
                put("ip", strings(RoutingRules.REBINDING_CIDRS))
                put("inboundTag", strings(listOf(DNS_TEST_TAG)))
            },
        )
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "block")
                put("domain", strings(PRIVATE_LOCAL_DOMAINS))
                put("inboundTag", strings(listOf(DNS_TEST_TAG)))
            },
        )
        for (destination in testDestinations(remote)) {
            val encrypted = destination.shape == "https" ||
                destination.shape == "quic"
            add(
                buildJsonObject {
                    put("type", "field")
                    put(
                        "outboundTag",
                        if (encrypted) "proxy" else AETHER_TAG,
                    )
                    put("port", destination.port.toString())
                    put("inboundTag", strings(listOf(DNS_TEST_TAG)))
                    if (ManualRouting.isNonPublicLiteral(destination.host) ||
                        destination.host.contains(':') ||
                        destination.host.all { it.isDigit() || it == '.' }
                    ) {
                        val bits = if (':' in destination.host) 128 else 32
                        put(
                            "ip",
                            strings(listOf("${destination.host}/$bits")),
                        )
                    } else {
                        put(
                            "domain",
                            strings(listOf("full:${destination.host}")),
                        )
                    }
                },
            )
        }
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", AETHER_TAG)
                put("port", "53")
                put("inboundTag", strings(listOf(DNS_TEST_TAG)))
            },
        )
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "proxy")
                put("port", "443")
                put("network", "tcp")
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
        // destination, and known encrypted-DNS endpoints
        // on every port by sniffed domain and by address,
        // IPv6 included, so an alternate-port DoH or DoT
        // endpoint is the same block as 443 and browser
        // Secure DNS and opportunistic Private DNS fall
        // back to the hijacked system road. Port 53 meets
        // the hijack above first. Ahead of manual and
        // preset rules by construction in CoreManager: a
        // manual bypass entry naming a resolver endpoint
        // cannot reopen the leak. The core upstream rides
        // its shape tags and never matches, and the DNS
        // test inbound keeps its own exact road above,
        // the named limit there.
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
                put("inboundTag", strings(listOf("socks")))
                put("domain", strings(EncryptedDns.ruleDomains()))
            },
        )
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "block")
                put("inboundTag", strings(listOf("socks")))
                put("ip", strings(EncryptedDns.ruleIps()))
            },
        )
        // The domestic resolver's own queries go direct: the
        // preset domestic servers while routing is active, the
        // manual domestic servers whenever manual domains
        // stand, and the private localhost server in every
        // state. This is the one deliberate direct DNS road,
        // scoped to direct and private names only; the remote
        // resolver below still rides the chain. Every
        // domestic shape tag names the same road.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "direct")
                put(
                    "inboundTag",
                    strings(
                        listOf(
                            DOMESTIC_TAG, DOMESTIC_HTTPS_TAG,
                            DOMESTIC_QUIC_TAG, DOMESTIC_TCP_TAG,
                        ),
                    ),
                )
            },
        )
        // Plain remote servers ride Aether alone (class
        // doc): the exit never carries a query it could
        // redirect to its own resolver. Encrypted remote
        // servers ride the exit, which cannot read or
        // redirect them. The section tag stands in the
        // encrypted rule for any server shape that carries
        // no per-server tag.
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", AETHER_TAG)
                put(
                    "inboundTag",
                    strings(listOf(PLAIN_DNS_TAG, PLAIN_DNS_UDP_TAG)),
                )
            },
        )
        add(
            buildJsonObject {
                put("type", "field")
                put("outboundTag", "proxy")
                put(
                    "inboundTag",
                    strings(
                        listOf(
                            "dns-module", REMOTE_HTTPS_TAG,
                            REMOTE_QUIC_TAG,
                        ),
                    ),
                )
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
