// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Outside-tunnel network witness (user order 2026-12-14).
 *
 * Source copied: mirarr-app/network-checker,
 * internet_diagnostics_service.dart, read line by line
 * 2026-12-14. Their IPv4 witness is a raw TCP connect to
 * 1.1.1.1:53, 8.8.8.8:53 and 9.9.9.9:53 with a 3 s timeout,
 * no DNS and no SNI; the same trio over IPv6; and a domestic
 * versus international split (chabokan.net against foreign
 * IP echoes) that separates total offline from a dead
 * international gateway, the Iran-specific case.
 *
 * Named adaptations, each forced by the user's road:
 * - Sequential, never parallel. Mirarr fires the trio at
 *   once; on an already shitty connection parallel tests
 *   pile up and manufacture the failure they measure
 *   (user correction 2026-12-14). One connect at a time,
 *   stop at the first success: a live road usually pays
 *   one connect, a dead road pays the timeouts only after
 *   the tunnel has already failed repeatedly.
 * - Verdict inverted. Mirarr's diagnostics verdict is OR:
 *   any success means online. Declaring a network shit
 *   needs the strict opposite: every independent witness
 *   fails, in two rounds separated by Mullvad's ping delay.
 *   Recovery is OR again: one success forgives.
 * - Bound to the upstream network. WayOut's own package is
 *   excluded from the TUN, so a direct socket truly goes
 *   outside; binding it to the chosen non-VPN upstream
 *   keeps dual-SIM and Wi-Fi plus cellular honest, the
 *   witness tests the road Aether rides, not another one.
 * - Domestic witness is a TCP connect to chabokan.net:443
 *   resolved through the upstream network, not mirarr's
 *   HTTPS fetch: lighter, no TLS, no body. It runs only
 *   after the international witnesses fail in the second
 *   round, only to split the verdict sentence.
 * - No UDP DNS witness: Iranian ISPs transparently
 *   redirect UDP 53, so it proves only the local road,
 *   which the domestic TCP connect proves better.
 * - Slow line is PattNG's founded 1000 ms tcping budget
 *   (RealPingWorkerService socketConnectTime), the same
 *   line the poor-entry-road gate already uses.
 *
 * The witness explains tunnel failure, never overrides it:
 * it runs only after repeated tunnel failure, never beside
 * live traffic, never as routine probing. A dead verdict
 * is temporary waiting with backoff, never a refusal; any
 * real traffic or network change clears it.
 *
 * Place in the evidence chain (Dec 2026): this is the outside leg
 * that separates three roads a zero-answer round cannot tell apart
 * alone. Outside answering plus entry witness dead plus strong zero
 * shape names a ghost entry combination. Outside dead names the
 * user network or its international gateway and means wait, never
 * condemn learned memory. No upstream to bind to is UNKNOWN and
 * defers. The witness itself is small TCP connects, sequential,
 * stop at first success, so it adds the lightest possible load to
 * an already bad connection and never piles parallel tests onto it.
 */
object NetworkWitness {

    enum class State {
        /** A witness answered inside the founded slow line. */
        ONLINE,

        /** A witness answered, slower than PattNG's 1000 ms line. */
        ONLINE_SLOW,

        /** Domestic answered, every international witness failed. */
        INTERNATIONAL_DEAD,

        /** Every witness failed, domestic included, two rounds. */
        OFFLINE_DEAD,

        /** No upstream network to bind to; condemns nothing. */
        UNKNOWN,
    }

    data class Verdict(
        val state: State,
        val target: String,
        val latencyMs: Long,
        val attempts: String,
    ) {
        val dead: Boolean
            get() = state == State.OFFLINE_DEAD || state == State.INTERNATIONAL_DEAD
    }

    // Mirarr's connect timeout, copied unchanged.
    private const val CONNECT_TIMEOUT_MS = 3_000

    // PattNG's tcping budget, the poor-road line already in
    // Engine as ENTRY_POOR_ROAD_MS.
    private const val SLOW_LINE_MS = 1_000L

    private const val DNS_PORT = 53
    private const val DOMESTIC_HOST = "chabokan.net"
    private const val DOMESTIC_PORT = 443

    // Mirarr's trio, order kept: Cloudflare, Google, Quad9.
    private val IPV4_TARGETS = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")
    private val IPV6_TARGETS = listOf(
        "2606:4700:4700::1111",
        "2001:4860:4860::8888",
        "2620:fe::fe",
    )

    /**
     * The upstream road: a non-VPN network with INTERNET,
     * the active one preferred, cellular, Wi-Fi or Ethernet.
     * Captive portals are skipped here; the offline road
     * already owns them.
     */
    private fun upstream(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return null
        fun usable(network: Network?): Boolean {
            if (network == null) return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        val active = cm.activeNetwork
        if (usable(active)) return active
        return cm.allNetworks.firstOrNull { usable(it) }
    }

    /**
     * Witness targets for this upstream, sequential order.
     * IPv6 leads when a default IPv6 route exists, because
     * MASQUE on IR-MCI rides IPv6 and a v4-dead, v6-alive
     * road must never read as a dead network. With both
     * families routed, one IPv6 witness plus the IPv4 trio
     * keeps the dead-road cost at four connects a round;
     * IPv6-only gets the IPv6 trio.
     */
    private fun targets(context: Context, network: Network): List<String> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager
        val routes = cm?.getLinkProperties(network)?.routes.orEmpty()
        val hasV6Default = routes.any {
            it.isDefaultRoute && it.destination.address is Inet6Address
        }
        val hasV4Default = routes.any {
            it.isDefaultRoute && it.destination.address !is Inet6Address
        }
        return when {
            hasV6Default && hasV4Default -> listOf(IPV6_TARGETS[0]) + IPV4_TARGETS
            hasV6Default -> IPV6_TARGETS
            else -> IPV4_TARGETS
        }
    }

    /** One sequential connect; latency ms, or -1 on any failure. */
    private fun connectOnce(network: Network, host: String, port: Int): Long {
        val started = SystemClock.elapsedRealtime()
        return try {
            Socket().use { socket ->
                network.bindSocket(socket)
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            }
            SystemClock.elapsedRealtime() - started
        } catch (e: Exception) {
            -1L
        }
    }

    /**
     * One sequential round, stop at first success.
     * Returns target to latency, or null when every witness
     * failed. Attempts are appended for the log, facts only.
     */
    private fun round(
        network: Network,
        targets: List<String>,
        attempts: StringBuilder,
    ): Pair<String, Long>? {
        for (target in targets) {
            val latency = connectOnce(network, target, DNS_PORT)
            if (attempts.isNotEmpty()) attempts.append(',')
            attempts.append(target).append('=')
                .append(if (latency >= 0L) latency.toString() else "fail")
            if (latency >= 0L) return target to latency
        }
        return null
    }

    private fun onlineVerdict(hit: Pair<String, Long>, attempts: StringBuilder): Verdict =
        Verdict(
            state = if (hit.second > SLOW_LINE_MS) State.ONLINE_SLOW else State.ONLINE,
            target = hit.first,
            latencyMs = hit.second,
            attempts = attempts.toString(),
        )

    /**
     * Full judgement after repeated tunnel failure: round
     * one, and only if every witness failed, a second round
     * after [roundDelayMs] (Mullvad's ping delay, passed by
     * Engine so the constant lives in one place), then the
     * domestic split. A live road pays one connect.
     */
    // Contract: blocking, sequential, bounded by the witness timeouts
    // plus one round delay. Callers run it off the live path, only
    // after repeated tunnel failure, and treat UNKNOWN as defer.
    fun judge(context: Context, roundDelayMs: Long): Verdict {
        val network = upstream(context)
            ?: return Verdict(State.UNKNOWN, "", -1L, "no-upstream")
        val targets = targets(context, network)
        val attempts = StringBuilder()
        round(network, targets, attempts)?.let { return onlineVerdict(it, attempts) }
        try {
            Thread.sleep(roundDelayMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return Verdict(State.UNKNOWN, "", -1L, attempts.toString())
        }
        attempts.append(';')
        round(network, targets, attempts)?.let { return onlineVerdict(it, attempts) }
        // Every international witness failed twice. Domestic
        // split: resolve through the upstream network itself
        // and connect; success means the local road lives and
        // the international gateway is the dead part.
        val domesticLatency = try {
            val address = network.getAllByName(DOMESTIC_HOST).firstOrNull()
            if (address == null) {
                -1L
            } else {
                connectOnce(network, address.hostAddress ?: DOMESTIC_HOST, DOMESTIC_PORT)
            }
        } catch (e: Exception) {
            -1L
        }
        attempts.append(",domestic=")
            .append(if (domesticLatency >= 0L) domesticLatency.toString() else "fail")
        return Verdict(
            state = if (domesticLatency >= 0L) {
                State.INTERNATIONAL_DEAD
            } else {
                State.OFFLINE_DEAD
            },
            target = if (domesticLatency >= 0L) DOMESTIC_HOST else "",
            latencyMs = domesticLatency,
            attempts = attempts.toString(),
        )
    }

    /**
     * Recovery probe while waiting out a dead verdict: one
     * sequential round, stop at first success, OR logic.
     * True the moment any witness answers.
     */
    fun probeOnce(context: Context): Boolean {
        val network = upstream(context) ?: return false
        val attempts = StringBuilder()
        return round(network, targets(context, network), attempts) != null
    }
}
