// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Supervises the Aether core as a subprocess, following PattNG's practice:
 * the binary from the app native library directory, identity files in a
 * private working directory named through environment variables, explicit
 * arguments, readiness judged by a SOCKS greeting answer on one held
 * connection, and no app-level reconnect loop (Aether owns reconnect,
 * cooldown and reprovisioning). The MASQUE SNI is rotated through the
 * working list on start failure, always explicit, never auto.
 * SNI guidance is per firewall base, not per provider name (Dec 2026
 * observations): known MCI leads grok.com on h2 and www.chess.com on
 * h3, learned name second, never chrome, --ip both, never --fragment;
 * Irancell and every unknown road lead chatgpt.com. Wi-Fi carrier is
 * unknown from the transport, so Wi-Fi reads not-MCI and grok.com
 * still sits second. www.cloudflare.com was blocked as a MASQUE SNI
 * around 2026-12-07 and is not in the rotation; it remains only a
 * trace host elsewhere, which is a different road.
 *
 * File map: attempt budgets and evidence windows; carriers and the
 * SNI rotation; lifecycle lock, cancel sequences and death callback;
 * spawn state and pending-winner RX gate; start and its rotation plan;
 * per-network learned memory and ghost records; spawn, output reader
 * and greeting; stop and stale-process reaping. Greeting is readiness
 * to try, never proof the road carries: the learned winner commits
 * only after received bytes past the RX gate, because Dec 2026 logs
 * show handshake and validation passing while bulk data blackholes.
 *
 * Every start and stop is serialized on one fair lock, PattNG's
 * single-thread lifecycle executor reduced to our single process: a
 * start asked for while another is running queues behind it instead of
 * spawning a rival. The 2026-12-10 01:02 log showed why: the health
 * check's dead-process restart and the user's connect ran two start
 * loops at once, each killing the other's process about every half
 * second, twelve starts in three seconds, entry declared down on a
 * network where Aether only needed to be left alone.
 */
object AetherSupervisor {
    const val PORT = 10819

    /**
     * One (SNI, fingerprint) attempt's budget before the rotation moves
     * on. Healthy networks in the session logs established in 7 to 50 s;
     * 120 s leaves a slow hunt more than twice the worst of those, while
     * a refused shape is not left hunting for the five minutes the
     * 2026-12-10 01:36 log showed. The data-plane drop evidence below
     * usually ends a refused attempt long before the budget does.
     */
    private const val ATTEMPT_BUDGET_MS = 120_000L

    /**
     * Smart rotation evidence windows, read from the device logs
     * (2026-12-09 to 2026-12-13, 206 scans). When the SNI and
     * fingerprint pass the firewall, the prober's candidate-ok
     * ping lines appear almost at once: first candidate median
     * 1.5 s after the scan line, nine of ten inside 10 s. When
     * they do not pass, Aether usually declares it itself inside
     * a second ("no usable MASQUE gateway found"), and the rest
     * produce no candidate at all. So a scan with no candidate
     * after two per-probe cycles (per_probe=6 s in its own scan
     * line) is a refused hello, not a slow one, and the rotation
     * moves to the next SNI instead of burning the attempt
     * budget. The deep pass below retests the leading names
     * with a long window for the rare slow network (first
     * candidate at 45 s once in the logs), so a quick refusal
     * is a deferral, never a final verdict on a name.
     */
    private const val NO_CANDIDATE_QUICK_MS = 12_000L
    private const val NO_CANDIDATE_DEEP_MS = 45_000L

    /**
     * A quick attempt with no positive evidence at all (no
     * candidate ping, no TLS) ends here even when the scan has
     * not started, for example identity provisioning retrying
     * against a refused hello. Positive evidence earns the
     * full attempt budget: selection finalizing alone takes
     * about 20 s in the logs after the candidate target.
     */
    private const val NO_EVIDENCE_QUICK_MS = 45_000L

    /**
     * The whole start's bound across every rotation attempt.
     * Eight SNIs times five fingerprints at the attempt budget
     * alone was a worst case near an hour of connecting with
     * no verdict. Ten minutes is five full attempt budgets:
     * the learned winner and the early evidence (process death,
     * data-plane drops) end most attempts far sooner, and a
     * network refusing everything gets an honest failure
     * inside this bound instead of an hour of hunting. Named
     * adaptation: PattNG leaves the pick to its user and has
     * no rotation to bound.
     */
    private const val TOTAL_BUDGET_MS = 600_000L

    /**
     * The pinned-endpoint attempt's budget. PattNG's session command
     * names the profile endpoint with --peer and the core connects
     * straight to it, no scan: that is its 2 to 3 second reconnect.
     * WayOut keeps the endpoint the same way, per network, from the
     * core's own selected-gateway line, exactly as PattNG's scanner
     * saves it into the profile. The one seam adaptation: PattNG's
     * user rescans by hand when the endpoint dies, WayOut has no hand
     * in the loop, so a pinned attempt that has not greeted inside
     * this budget is killed and respawned endpoint-less, the scan
     * PattNG's scanner runs, and the gateway it selects becomes the
     * remembered endpoint. A live endpoint greets in seconds; 20 s
     * leaves validation its full room and still bounds a corpse.
     */
    private const val PINNED_BUDGET_MS = 20_000L

    /** Data-plane drop reports in one attempt that end it early for the rotation. */
    private const val DROP_ROTATE_THRESHOLD = 2

    /**
     * Aether 2.5.4's own connect-ip retry count, exact from
     * masque_h2.rs CONNECT_IP_TRIES: on a 400 (or a certificate
     * verify failure) the core reconnects inside the same
     * process, up to four tries, because a 400 can come from a
     * server without MASQUE behind the same address. The reader
     * therefore lets the first three 400s play out and ends the
     * attempt only on the fourth, when the core's founded retry
     * is spent and its next move is reconnecting to the same
     * forced peer. Ending on the first 400 was the 2.4.0 rule
     * and would pre-empt the new core.
     */
    private const val CONNECT_IP_TRIES = 4

    /**
     * Instant-death bound for the local-core verdict. A spawn
     * that dies inside this window having printed nothing, or
     * whose output carries a linker abort, never reached the
     * network: the binary itself cannot run on this device
     * (broken or wrong-ABI core), and rotating SNI and
     * fingerprint combinations cannot fix a core that cannot
     * start. That death ends the start after one attempt as a
     * local core failure. A death with output evidence (scan,
     * candidates, TLS, the core's own verdicts) is a road
     * verdict and keeps the founded rotation exactly.
     */
    private const val INSTANT_DEATH_MS = 5_000L

    /** Bounded wait for a dead spawn's reader to drain its pipe before the death is judged. */
    private const val DEATH_DRAIN_MS = 750L

    /**
     * Asha Scanner's winner gate, exact constant: a greeting
     * alone never learns. The pending winner commits only
     * after 4096 received bytes through the serving chain,
     * or through the entry itself when the list body is the
     * traffic (see noteEntryReceivedBytes), RX only, TX
     * proves nothing. The 2026-12-15 logs are
     * why: grok.com plus Firefox greeted, validated, then
     * the data plane blackholed about 14 s later, and the
     * greeting-time save relearned the dying combination
     * every round. 4096 clears keepalive drip and proves
     * the road carries.
     */
    private const val RX_GATE_BYTES = GhostEntryGuard.RX_PROOF_BYTES

    /**
     * Asha's proven clean-peer list, bounded adaptation: at
     * most four proven gateways per network, tried in order
     * inside the one existing pinned budget, so the worst
     * peer phase costs no more than the single pin did.
     */
    private const val MAX_PROVEN_PEERS = 4

    // Learned store bounds and its one lock. Every read,
    // save and ghost record of aether-networks.json runs
    // under learnedLock: save and ghost record are
    // read-modify-write over the whole file, and two racing
    // writers (an RX commit beside a ghost record) would
    // each rename over the other's update and lose it.
    // The file cap is the load cap on every road, read,
    // save and ghost alike; a store past it is backed up
    // capped and reset, never read whole.
    private const val MAX_LEARNED_FILE_BYTES = 256L * 1024
    private const val MAX_LEARNED_NETWORKS = 32
    private val learnedLock = Any()

    /**
     * The two MASQUE carriers, tested equally since v0.9.14: neither
     * holds priority. H3_STUN is Patt post 266's road (masque-h3 IPv4,
     * opener auto since Arman's order 2026-12-31): the same 2.5.4
     * core, --h2 dropped and --opener auto added in PattNG's
     * buildArguments place, after the fingerprint arguments. Auto is
     * Aether's two-candidate opener (opener.rs): STUN plus a QUIC v2
     * bait packet first, then bait without STUN, and the scan adopts
     * what answers. The STUN half sends two ICE-style binding
     * requests on the UDP flow before the QUIC handshake, so a
     * firewall that drops an unrecognised UDP flow after a dozen
     * packets lets the whole flow through (CluvexStudio Aether docs,
     * Openers); the bait half covers roads where STUN alone does not
     * open the flow. The enum name stays H3_STUN: it is the learned
     * store's carrier key, and renaming it would orphan memory. Which
     * carrier leads a start comes from evidence only: a ghost escape
     * lead, the other carrier after a condemned one, the network's
     * last RX-proven carrier, else an even split by network key. Patt
     * post 272 (2026-12-17) confirms both roads still work; a new h2
     * method is held in reserve, not shipped here.
     */
    enum class Carrier(val type: String) {
        H2("h2"), H3_STUN("h3-stun"), WG("wg"),
    }

    /**
     * Whether WireGuard takes the lead of this start.
     * Explicit preferred WireGuard always leads. A learned
     * WireGuard road leads an automatic start (Arman's
     * order 2026-12-31, his MCI log that evening: manual
     * WireGuard proved in about 2 s and committed under
     * the RX gate, then Automatic ignored it and struggled
     * about 2 minutes through MASQUE ghosts): the last
     * RX-proven carrier on this network is WireGuard and
     * its winner stands. It never overrides an explicit
     * preferred MASQUE protocol, a ghost escape lead, a
     * condemned-road restart, or a gaming candidate-only
     * tournament, and a WireGuard road ghost-demoted on
     * both families does not insist. Failure falls
     * through to the MASQUE order under the same capped
     * budget as preferred WireGuard; memory is demoted
     * only by the standing ghost rules, never deleted.
     */
    internal fun wireGuardLeadDecision(
        preferredCarrier: Carrier?,
        escapeLeadCarrier: Carrier?,
        forgetRememberedGateway: Boolean,
        candidateOnlyCarrier: Carrier?,
        lastCarrier: Carrier?,
        hasWireGuardWinner: Boolean,
        wireGuardDemotedBothFamilies: Boolean,
    ): Boolean {
        if (preferredCarrier == Carrier.WG) return true
        if (preferredCarrier != null) return false
        if (escapeLeadCarrier != null) return false
        if (forgetRememberedGateway) return false
        if (candidateOnlyCarrier != null) return false
        if (wireGuardDemotedBothFamilies) return false
        return lastCarrier == Carrier.WG && hasWireGuardWinner
    }

    /**
     * Which MASQUE carrier leads a start, pure for tests.
     * A fresh start keeps the standing order: an explicit
     * preferred MASQUE protocol first, then a ghost escape
     * lead, then the flip away from a condemned carrier,
     * then the last RX-proven MASQUE carrier, then network
     * key parity. One precedence stands above preference:
     * when ghost evidence aims the escape at the other
     * carrier, or the condemned carrier is the preferred
     * one, the escape carrier leads and the condemned
     * preferred road no longer puts its next same-carrier
     * combination in front of the escape. A peer escape
     * aimed back at the preferred carrier itself is not
     * that case: same-carrier peer progression stands.
     */
    internal fun masqueLeadCarrier(
        preferredCarrier: Carrier?,
        escapeLeadCarrier: Carrier?,
        condemnedCarrier: Carrier?,
        lastMasqueCarrier: Carrier?,
        parityEven: Boolean,
    ): Carrier {
        val preferredMasque = preferredCarrier?.takeIf { it != Carrier.WG }
        val escapeMasque = escapeLeadCarrier?.takeIf { it != Carrier.WG }
        if (escapeMasque != null && escapeMasque != preferredMasque) {
            return escapeMasque
        }
        if (preferredMasque != null && escapeMasque == null &&
            condemnedCarrier == preferredMasque
        ) {
            return if (preferredMasque == Carrier.H2) Carrier.H3_STUN else Carrier.H2
        }
        if (preferredMasque != null) return preferredMasque
        if (escapeMasque != null) return escapeMasque
        if (condemnedCarrier == Carrier.H2) return Carrier.H3_STUN
        if (condemnedCarrier == Carrier.H3_STUN) return Carrier.H2
        if (lastMasqueCarrier != null) return lastMasqueCarrier
        return if (parityEven) Carrier.H2 else Carrier.H3_STUN
    }

    /**
     * Whether the preferred MASQUE lead combinations run
     * whole before the interleaved rotation, pure for
     * tests. Fresh starts and a same-carrier peer escape
     * keep the block first, the user's preference ruling.
     * A ghost escape aimed at the other carrier, or a
     * condemned-road restart condemning the preferred
     * carrier itself, drops the block: the interleaved
     * rotation then leads with the escape carrier and the
     * preferred road follows attempt by attempt, never
     * three same-carrier combinations ahead of the escape.
     */
    internal fun preferredLeadBlockFirst(
        preferredCarrier: Carrier?,
        escapeLeadCarrier: Carrier?,
        condemnedCarrier: Carrier?,
    ): Boolean {
        val preferredMasque = preferredCarrier?.takeIf { it != Carrier.WG }
            ?: return false
        val escapeMasque = escapeLeadCarrier?.takeIf { it != Carrier.WG }
        if (escapeMasque != null) return escapeMasque == preferredMasque
        return condemnedCarrier != preferredMasque
    }

    /**
     * The last RX-proven MASQUE carrier on this network,
     * pure for tests: the learned store's last carrier
     * when it is MASQUE, else the MASQUE winner committed
     * most recently (a WireGuard winner committed after
     * both must not erase which MASQUE road proved last),
     * else null when no MASQUE road ever proved here.
     * Winner stamps of zero are old-store winners; a lone
     * winner still names its carrier, and a tie reads h2,
     * the same fallback the escape aim uses with none.
     */
    internal fun lastProvenMasqueCarrier(
        lastCarrier: Carrier?,
        h2WinnerAtMs: Long?,
        h3WinnerAtMs: Long?,
    ): Carrier? {
        if (lastCarrier == Carrier.H2 || lastCarrier == Carrier.H3_STUN) {
            return lastCarrier
        }
        if (h2WinnerAtMs == null && h3WinnerAtMs == null) return null
        if (h3WinnerAtMs == null) return Carrier.H2
        if (h2WinnerAtMs == null) return Carrier.H3_STUN
        return if (h3WinnerAtMs > h2WinnerAtMs) Carrier.H3_STUN else Carrier.H2
    }

    /**
     * The escape lead this start actually aims at, pure
     * for tests. Engine aims a WireGuard name ghost at h2
     * by a hardcoded flip, because WireGuard has no other
     * carrier to flip to; that aim is re-aimed here, where
     * the learned store lives, at the last proven MASQUE
     * carrier, falling back to h2 when none proved. The
     * re-aim fires only when the incident's avoidance
     * names a condemned WireGuard name and no MASQUE
     * combination at all: a MASQUE ghost in the same
     * incident means the standing h2 aim may be that
     * ghost's own flip or peer progression, and guessing
     * over it could lead back onto a condemned road.
     * Every other aim stands exactly as Engine sent it.
     */
    internal fun effectiveEscapeLeadCarrier(
        escapeLeadCarrier: Carrier?,
        avoidance: GhostEntryGuard.Avoidance,
        lastProvenMasque: Carrier?,
    ): Carrier? {
        if (escapeLeadCarrier != Carrier.H2) return escapeLeadCarrier
        val wireGuardNameCondemned = avoidance.condemnedNames.any {
            it.carrier == Carrier.WG.type
        }
        if (!wireGuardNameCondemned) return escapeLeadCarrier
        if (avoidance.exact.any { it.carrier != Carrier.WG.type }) {
            return escapeLeadCarrier
        }
        return lastProvenMasque ?: Carrier.H2
    }

    /**
     * Quick-rotation fingerprint pairing, pure for tests:
     * each carrier walks its own learned fingerprint
     * order, paired by rotation place. The other carrier
     * never inherits the lead carrier's order, so a shape
     * learned on h3 leads the h3 quick attempts even when
     * h2 leads the start, and the reverse. Both orders
     * are the same rotation permuted, so places line up;
     * a shorter other order holds its last shape rather
     * than borrowing the lead carrier's.
     */
    internal fun <T> quickRotationFingerprints(
        leadOrder: List<T>,
        otherOrder: List<T>,
    ): List<Pair<T, T>> = leadOrder.mapIndexed { index, fingerprint ->
        fingerprint to (
            otherOrder.getOrNull(index) ?: otherOrder.lastOrNull() ?: fingerprint
            )
    }

    /** Which networks the forced-family route gate may read. */
    internal enum class RouteGateScope {
        PINNED_UPSTREAM, ACTIVE_NETWORK, ALL_NETWORKS,
    }

    /**
     * Route gate scope, pure for tests. A pinned upstream
     * is the only road the entry can ride while the VPN
     * service holds the pin, so only its routes open a
     * forced family. With no pin (proxy mode, no TUN) the
     * spawn follows the system default network, so a
     * known non-VPN active network alone decides. Only
     * when neither is known, the active network being a
     * VPN whose upstream nobody published or no default
     * standing at all, does the gate keep its old
     * all-networks read rather than closing every forced
     * road on missing information.
     */
    internal fun routeGateScope(
        pinnedUpstreamPresent: Boolean,
        activeNetworkPresent: Boolean,
        activeNetworkNonVpn: Boolean,
    ): RouteGateScope = when {
        pinnedUpstreamPresent -> RouteGateScope.PINNED_UPSTREAM
        activeNetworkPresent && activeNetworkNonVpn ->
            RouteGateScope.ACTIVE_NETWORK
        else -> RouteGateScope.ALL_NETWORKS
    }

    /**
     * The spawn's --ip road. BOTH is the standing MASQUE
     * lead, unchanged: the core picks the family that
     * answers. V4 and V6 are the forced roads tried only
     * after the both lead and quick rotation, and the only
     * roads WireGuard runs (v6 first, then v4). The flag is
     * Aether's own --ip value, verbatim.
     */
    enum class IpFamily(val flag: String) {
        BOTH("both"), V4("v4"), V6("v6"),
    }

    /**
     * What the running entry actually is, for display:
     * protocol label ("MASQUE h2", "MASQUE h3" or
     * "WireGuard"), the gateway this spawn selected or was
     * pinned to (empty IP and port 0 until the core names
     * one), and the
     * family that gateway actually is. A both-family spawn
     * whose gateway is IPv6 reports V6 here, while its
     * ghost combination still names the both road it was
     * spawned on; before any gateway is known the family
     * is the spawn's own --ip road.
     */
    data class EntryStatus(
        val protocolLabel: String,
        val gatewayIp: String,
        val gatewayPort: Int,
        val family: IpFamily,
    )

    /**
     * The actual running spawn's status, or null when no
     * Aether process stands. Read from the spawn itself,
     * never from remembered or preferred state, so a
     * fallback road reports itself honestly.
     */
    fun entryStatus(): EntryStatus? {
        if (!isRunning()) return null
        val spawn = currentSpawn ?: return null
        val gateway = spawn.gatewayEndpoint ?: spawn.pinnedPeer
        val endpoint = gateway?.let { endpointOf(it) }
        return EntryStatus(
            protocolLabel = when (spawn.carrier) {
                Carrier.H2 -> "MASQUE h2"
                Carrier.H3_STUN -> "MASQUE h3"
                Carrier.WG -> "WireGuard"
            },
            gatewayIp = endpoint?.host ?: "",
            gatewayPort = endpoint?.port ?: 0,
            family = endpoint?.let { familyOfHost(it.host) } ?: spawn.family,
        )
    }

    /**
     * Lead-attempt budget when evidence is positive. Healthy
     * greetings in the logs took 7 to 50 s, candidate pings
     * median 1.5 s and nine of ten inside 10 s, selection
     * finalizing about 20 s after the candidate target. A
     * lead attempt still ungreeted at 60 s is not the fast
     * road this start is hunting, so the other carrier gets
     * its lead turn; the deep pass retests leading
     * combinations at the full 120 s attempt budget, so a
     * slow-but-working road is deferred, never condemned.
     * Silent attempts end far sooner on the evidence windows
     * above: 12 s with no candidate, 45 s with no evidence.
     */
    private const val LEAD_ATTEMPT_BUDGET_MS = 60_000L

    /**
     * Preferred-WireGuard attempt cap. A user-preferred
     * carrier leads, but preference must not slow the
     * fallback: each preferred WG spawn is capped here,
     * the same 45 s the no-evidence window already gives a
     * silent attempt, and the existing evidence cuts end
     * it sooner. No preferred attempt ever burns the full
     * 120 s deep budget before the other roads get a turn.
     */
    private const val WG_PREFERRED_BUDGET_MS = 45_000L

    /**
     * Selected-gateway dial corpse window: Aether's own
     * --validate-secs default. The clock starts only on the
     * h2 connecting-tcp line for a selected gateway, never
     * during remembered verify or scan, and TLS established
     * clears it. Deep pass retests without this cut.
     * Adaptation named: PattNG waits unbounded; WayOut's
     * existing rotation stops waiting out a dead dial
     * (2026-12-24 ghost log, 27 s silent selected dial).
     */
    private const val SELECTED_DIAL_TLS_MS = 10_000L

    /**
     * Spawn-road policy, pure for tests. PattNG copy:
     * session spawns keep --quick-reconnect, manual scan
     * spawns send --no-quick-reconnect. Adaptation named:
     * WayOut has no manual scan; ghost-escape, selection
     * rescan and forget-remembered spawns are its scan
     * road, so the core remembered ring cannot re-lead a
     * condemned ghost. Verified scan is escape-only and
     * lead-pass only; normal and deep stay balanced, so a
     * sparse road still gets the wider scan. A pinned peer
     * skips ring and scan in the core, so it keeps the
     * session shape.
     */
    object EntrySpawnPolicy {
        fun scanMode(scanRoad: Boolean, verifiedScan: Boolean, pass: Int, pinned: Boolean): String =
            if (scanRoad && verifiedScan && pass == 0 && !pinned) "verified" else "balanced"

        fun reconnectFlag(scanRoad: Boolean, pinned: Boolean): String =
            if (scanRoad && !pinned) "--no-quick-reconnect" else "--quick-reconnect"

        fun selectedDialExpired(
            dialStartedAtMs: Long,
            tlsEstablished: Boolean,
            nowMs: Long,
            pass: Int,
        ): Boolean = pass == 0 && dialStartedAtMs != 0L && !tlsEstablished &&
            nowMs - dialStartedAtMs >= SELECTED_DIAL_TLS_MS
    }

    /**
     * One planned rotation attempt. MASQUE plans carry a
     * fingerprint and SNI; WireGuard plans carry neither
     * (null here, empty strings in the ghost combination),
     * because WG has no ClientHello to shape. [family] is
     * the --ip road: both for the standing lead, quick and
     * deep MASQUE rotation, forced v4 or v6 after it, and
     * v6 then v4 for WireGuard.
     */
    private class AttemptPlan(
        val carrier: Carrier,
        val fingerprint: AetherFingerprint?,
        val sni: String?,
        val pass: Int,
        val peers: List<String>,
        val budgetMs: Long,
        val family: IpFamily = IpFamily.BOTH,
    )

    private val SOCKS_GREETING = byteArrayOf(0x05, 0x01, 0x00)

    /**
     * The rotation list in its non-MCI order: chatgpt.com first (the
     * Irancell name, post 258), grok.com second so a network whose
     * firewall is MCI's while its SIM or Wi-Fi says otherwise still
     * reaches the MCI name on the second SNI instead of after the
     * whole chatgpt family, www.chess.com third (the author's
     * standing MASQUE SNI in the edited post 223, and PattNG's
     * current default; added 2026-12-15 on the user's order, the
     * proven firewall names keep their places ahead of it). On a known
     * MCI network the start fronts grok.com on h2 and www.chess.com on
     * h3, with the learned name second on both, unless ghost demotion
     * removes that name's lead; see [mciNetwork] and startBody. Order
     * here is the non-MCI order and must not be re-sorted by taste:
     * each place is a Dec 2026 firewall observation.
     */
    private val SNIS = listOf(
        "chatgpt.com",
        "grok.com",
        "www.chess.com",
        "www.chatgpt.com",
        "chat.openai.com",
        "ws.chatgpt.com",
        "android.chat.openai.com",
        "chess.com",
    )

    @Volatile
    private var process: Process? = null

    /**
     * The one lifecycle lock serializing every start and stop (see the
     * class doc). Fair, so queued callers run in arrival order, the way
     * PattNG's single-thread lifecycle executor queues its tasks.
     */
    private val lifecycleLock = java.util.concurrent.locks.ReentrantLock(true)

    // Slice 3 generation-scoped cancel: every start() call takes
    // a sequence number before it queues on the lifecycle lock.
    // A stop cancels exactly the starts begun up to its call
    // (cancelUpTo) and, once it holds the lock, kills the process
    // only if no newer start has begun since. A stop aimed at an
    // old session therefore can neither be erased by a new start
    // resetting a flag, nor kill the new session's process when
    // it finally acquires the lock. PattNG's ownership identity
    // (ReloadOutcome.goesOn) with a sequence as the named
    // adaptation, the same shape Engine's epochs use.
    private val startSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val cancelUpTo = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var currentStartSeq = 0

    private fun cancelRequestedFor(seq: Int): Boolean = seq <= cancelUpTo.get()

    // Stale-stop ownership (finding 20): a stop that arrives
    // while a newer start is queued or running is deferred,
    // not dropped. If that newer start then dies queued,
    // cancelled or failed without taking ownership, the
    // deferred stop kills the old process it was aimed at, so
    // no Aether is left ownerless. If the newer start succeeds
    // and owns the entry, the deferred stop is spent.
    private val ownershipLock = Any()
    private var startsInFlight = 0
    private var deferredStopTarget = 0
    private var deferredStopForSeq = 0
    @Volatile
    private var lastStartSucceededSeq = 0

    /**
     * Audit C1: entry death callback. Fired when the running
     * process exits on its own (output stream ends, process dead,
     * not an intentional stop). PattNG leaves Aether reconnect to
     * Aether; a dead process cannot reconnect, so the engine
     * restarts the entry. Named adaptation.
     */
    @Volatile
    var deathListener: (() -> Unit)? = null

    /**
     * The core moved (or first revealed) its gateway after
     * greeting acceptance, before bulk RX proof, onto a
     * peer this incident already condemned
     * (GhostEntryGuard.movedToCondemnedPeer). Fired once
     * per spawn from the output reader thread, so the
     * handler must queue its work, never block. The
     * standing name is not condemned for this and no ghost
     * is recorded: the engine restarts the entry under the
     * same avoidance, bounded by its incident, exactly as
     * the greeting-time rejection rescans the same name.
     */
    @Volatile
    var condemnedPeerMoveListener: ((GhostEntryGuard.Combination) -> Unit)? = null

    /**
     * The standing combination when it stands pre-proof on
     * a peer this incident condemned, else null. The
     * engine polls this at its proof gates beside the
     * move listener, so a move the listener missed still
     * cannot be proved through or condemned as a new name.
     */
    /**
     * Bulk RX proof landed on the standing spawn through
     * a road the pending-winner gate does not see (proved
     * candidates, serving traffic): later gateway moves
     * are the watcher's to judge, and
     * [standingCondemnedPeer] stops answering. Small
     * proof must not call this, exactly as
     * GhostEntryGuard.Incident.afterProof preserves the
     * incident under the RX gate.
     */
    fun noteRxProof() {
        currentSpawn?.rxProved = true
    }

    fun standingCondemnedPeer(): GhostEntryGuard.Combination? {
        val spawn = currentSpawn ?: return null
        if (spawn.rxProved) return null
        val combo = currentCombination() ?: return null
        return combo.takeIf {
            GhostEntryGuard.peerCondemned(spawn.avoidance, it.carrier, it.peer)
        }
    }
    @Volatile
    private var intentionalStop = false

    /**
     * Ownership gate for the death callback (slice 1): a process
     * that dies inside a start, one rotation attempt of a start
     * the supervisor itself owns, is not an entry death for the
     * engine to recover. PattNG's claim rule copied in spirit:
     * only the current owner acts (ReloadOutcome.goesOn, askedBy
     * still current). Here the owner is the spawn generation:
     * the callback fires only for the latest spawn, outside any
     * start or rotation, and not after an intentional stop.
     * Named adaptation: PattNG has no death callback at all,
     * Aether reconnects itself there; a dead process cannot.
     */
    @Volatile
    private var startInProgress = false
    private val spawnGen = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * One spawn's own reader state. Gateway, data-plane drops and
     * stage belong to the spawn that printed them, never to shared
     * fields a stale reader can still write after its process was
     * replaced: the reader checks its state is still the current
     * spawn before applying a line, and drains the pipe either way
     * so a dead reader can never block the core on a full pipe.
     * The network key is captured at spawn, so a gateway is saved
     * only for the network and spawn that selected it.
     */
    private class SpawnState(
        val gen: Int,
        val networkKey: String?,
        val carrier: Carrier = Carrier.H2,
        // Ghost avoidance this spawn was started under, and
        // the name it was spawned with: a scan-selected or
        // core-moved condemned peer is rejected against
        // these, never by condemning a new name.
        val avoidance: GhostEntryGuard.Avoidance = GhostEntryGuard.Avoidance.EMPTY,
        val sni: String? = null,
        val fingerprint: AetherFingerprint? = null,
        val pinnedPeer: String? = null,
        val family: IpFamily = IpFamily.BOTH,
    ) {
        // Greeting accepted by the start loop. Before it,
        // a condemned gateway is the greeting rejection's
        // to judge; after it, a core move onto a condemned
        // peer before RX proof is signalled once.
        @Volatile var greeted: Boolean = false
        @Volatile var rxProved: Boolean = false
        @Volatile var condemnedMoveSignalled: Boolean = false
        @Volatile var gatewayEndpoint: String? = null
        @Volatile var dataPlaneDrops: Int = 0
        @Volatile var stage: String? = null
        @Volatile var interrupted: Boolean = false
        // Identity evidence for the greeting: this spawn has
        // printed, and has not reported a bind failure. A
        // greeting with neither is a stranger's listener until
        // proven otherwise (see awaitGreeting).
        @Volatile var sawOutput: Boolean = false
        @Volatile var bindFailed: Boolean = false
        // The reader drained the pipe to its end, and a line
        // named a linker failure: the binary cannot load on
        // this device, a local core failure no rotation fixes.
        @Volatile var outputEnded: Boolean = false
        @Volatile var linkerFailed: Boolean = false
        // Smart rotation evidence, this spawn only, monotonic
        // stamps: when its scan began, when the first candidate
        // ping answered, whether TLS established, and Aether's
        // own refusal verdicts. See NO_CANDIDATE_QUICK_MS.
        @Volatile var scanStartedAtMs: Long = 0L
        @Volatile var firstCandidateAtMs: Long = 0L
        @Volatile var candidateCount: Int = 0
        @Volatile var tlsEstablished: Boolean = false
        // Selected h2 gateway dial clock, see
        // SELECTED_DIAL_TLS_MS. Zero until the connecting
        // line; TLS established clears it.
        @Volatile var selectedDialStartedAtMs: Long = 0L
        @Volatile var noGatewayVerdict: Boolean = false
        @Volatile var tunnelEndedBeforeValidation: Int = 0
        // Consecutive connect-ip 400s this spawn has printed.
        // Aether 2.5.4 retries a 400 inside the process up to
        // CONNECT_IP_TRIES tries (masque_h2.rs), so the count,
        // not the first 400, is the verdict: at the core's own
        // try count its retry is spent, and the start retries
        // the same SNI and fingerprint endpoint-less, the road
        // that cured the 2026-12-14 log. A 200 resets the
        // count, so only an unbroken run of refusals ends the
        // attempt.
        @Volatile var connectIp400Count: Int = 0
        // Aether's own exitloc road figure, milliseconds to
        // Cloudflare through the MASQUE exit. Log 1 read
        // 2400 ms and every candidate handshake timed out;
        // log 2 read 382 ms and spares filled in 3 s. The
        // engine reads this before burning a selection batch
        // on a seconds-class road.
        @Volatile var entryRttMs: Long = -1L
        // Entry tunnel death and recovery evidence, counted
        // separately so a death and its internal reconnect
        // inside one batch poll interval still read in order.
        // The engine pauses candidate submission on a death
        // with no validation after it, instead of branding
        // candidates measured into a dead entry.
        @Volatile var tunnelDeathCount: Int = 0
        @Volatile var tunnelValidatedCount: Int = 0
    }

    /** Running entry's exitloc road figure, or -1 before Aether prints it. */
    fun entryRttMs(): Long = currentSpawn?.entryRttMs ?: -1L

    /** (tunnel deaths, tunnel validations) printed by the running spawn. */
    fun tunnelDeathEvidence(): Pair<Int, Int> {
        val spawn = currentSpawn ?: return 0 to 0
        return spawn.tunnelDeathCount to spawn.tunnelValidatedCount
    }

    @Volatile
    private var currentSpawn: SpawnState? = null

    /** A greeted winner waiting for its 4096 received bytes. */
    private class PendingWinner(
        val workDir: File,
        val key: String,
        // Null on WireGuard: no SNI or fingerprint ran.
        val fingerprint: AetherFingerprint?,
        val sni: String?,
        val gateway: String?,
        val carrier: Carrier,
        val spawnGen: Int,
        var baselineRx: Long,
        val family: IpFamily = IpFamily.BOTH,
    )

    private val pendingLock = Any()
    private var pendingWinner: PendingWinner? = null

    /**
     * Serving downlink total from the service stats poll.
     * Commits the pending winner once 4096 bytes arrived
     * since its greeting, judged against the same spawn and
     * network; anything else discards it.
     */
    fun noteReceivedBytes(totalDownBytes: Long) {
        synchronized(pendingLock) {
            val pending = pendingWinner ?: return
            if (!pendingStillCurrent(pending)) return
            if (totalDownBytes < pending.baselineRx) {
                // Counter reset under the same spawn: rebase,
                // never let the reset itself fake the gate.
                pending.baselineRx = totalDownBytes
                return
            }
            commitPendingWinnerLocked(
                pending, totalDownBytes - pending.baselineRx, "serving downlink",
            )
        }
    }

    /**
     * Received bytes that arrived through the entry SOCKS
     * itself, the list body above all. A whole list through
     * this spawn is received-bytes proof the road carries
     * traffic, the same 4096 gate, so the winner commits
     * before selection even starts. Without it a first run
     * whose list died on h2 learned nothing, discarded the
     * pending winner, and led h2 into the same death next
     * try (device log 2026-12-16). Named adaptation of
     * Asha's gate: the bytes are entry bytes, not serving
     * downlink, because on a first run there is no serving
     * yet and the list is the traffic.
     */
    fun noteEntryReceivedBytes(receivedBytes: Long, source: String) {
        synchronized(pendingLock) {
            val pending = pendingWinner ?: return
            if (!pendingStillCurrent(pending)) return
            commitPendingWinnerLocked(pending, receivedBytes, source)
        }
    }

    /** Caller holds pendingLock. False discards the pending winner. */
    private fun pendingStillCurrent(pending: PendingWinner): Boolean {
        if (networkKey == pending.key &&
            currentSpawn?.gen == pending.spawnGen &&
            process?.isAlive == true
        ) {
            return true
        }
        pendingWinner = null
        LivingLog.log(
            "ENTRY", "pending winner discarded, spawn or network moved",
            mapOf(
                "sni" to (pending.sni ?: ""),
                "fingerprint" to (pending.fingerprint?.type ?: ""),
                "carrier" to pending.carrier.type,
                "family" to pending.family.flag,
            ),
        )
        return false
    }

    /** Caller holds pendingLock and has judged the spawn current. */
    private fun commitPendingWinnerLocked(
        pending: PendingWinner,
        delta: Long,
        source: String,
    ) {
        if (delta < RX_GATE_BYTES) return
        pendingWinner = null
        // Bulk received bytes: this spawn is RX-proved, so a
        // later gateway move is the watcher's to judge, not
        // the condemned-peer rejection's.
        currentSpawn?.takeIf { it.gen == pending.spawnGen }?.rxProved = true
        // Gateway attribution: Aether may have reconnected
        // internally to another gateway since greeting.
        // Bytes cannot be credited to either peer then, so
        // fingerprint and SNI commit and the peer list
        // stands preserved.
        val currentGateway = currentSpawn?.gatewayEndpoint
        val gatewayMoved = pending.gateway != null &&
            currentGateway != null && currentGateway != pending.gateway
        if (gatewayMoved) {
            LivingLog.log(
                "ENTRY", "gateway moved since greeting, peer not credited",
                mapOf("sni" to (pending.sni ?: "")),
            )
        }
        saveLearned(
            pending.workDir, pending.key, pending.fingerprint,
            pending.sni, if (gatewayMoved) null else pending.gateway,
            pending.carrier, pending.family,
        )
        LivingLog.log(
            "ENTRY", "pending winner committed after received bytes",
            mapOf(
                "sni" to (pending.sni ?: ""),
                "carrier" to pending.carrier.type,
                "family" to pending.family.flag,
                "fingerprint" to (pending.fingerprint?.type ?: ""),
                "rxDelta" to delta.toString(),
                "rxGate" to RX_GATE_BYTES.toString(),
                "rxSource" to source,
            ),
        )
    }

    private fun discardPendingWinner(reason: String) {
        synchronized(pendingLock) {
            val pending = pendingWinner ?: return
            pendingWinner = null
            LivingLog.log(
                "ENTRY", "pending winner discarded",
                mapOf(
                    "reason" to reason, "sni" to (pending.sni ?: ""),
                    "fingerprint" to (pending.fingerprint?.type ?: ""),
                    "carrier" to pending.carrier.type,
                    "family" to pending.family.flag,
                ),
            )
        }
    }

    private fun isCurrentSpawn(state: SpawnState, proc: Process): Boolean =
        currentSpawn === state && state.gen == spawnGen.get() && process === proc

    @Volatile
    var runningSni: String? = null
        private set

    /** Peer this spawn was pinned to, or null when it scanned. */
    @Volatile
    private var runningPinnedPeer: String? = null

    /**
     * Exact identity of the greeted spawn, for ghost-entry
     * condemnation (GhostEntryGuard). The peer is the gateway
     * this spawn actually selected; pinnedPeer says whether
     * it was forced with --peer or chosen by scan, because
     * the escape differs: a pinned ghost escapes the peer
     * first, a scan ghost condemns the name. Null when no
     * tunnel stands.
     */
    fun currentCombination(): GhostEntryGuard.Combination? {
        val carrier = runningCarrier ?: return null
        if (!isRunning()) return null
        val gateway = currentSpawn?.gatewayEndpoint ?: runningPinnedPeer
        return GhostEntryGuard.Combination(
            carrier = carrier.type,
            // WireGuard ran no SNI or fingerprint: empty
            // strings name that honestly in the combination.
            sni = runningSni ?: "",
            fingerprint = runningFingerprint?.type ?: "",
            peer = gateway?.let { canonicalGateway(it) ?: it },
            pinnedPeer = runningPinnedPeer != null &&
                (gateway == null || canonicalGateway(gateway) == canonicalGateway(runningPinnedPeer!!)),
            family = runningFamily.flag,
        )
    }

    /**
     * Memory evidence for the incident verdict: whether the
     * standing combination is the learned lead insisting,
     * how old that memory is, and whether this exact
     * combination has ghosted before. Compact fields only,
     * no peer address.
     */
    fun memoryEvidence(context: Context): Map<String, String> {
        val combo = currentCombination()
        val key = networkKey
        if (combo == null || key == null) return mapOf("memLead" to "unknown")
        val workDir = File(context.filesDir, "aether")
        val learned = learnedFor(workDir, key)
            ?: return mapOf("memLead" to "none", "ghostIncidents" to "0")
        val carrier = Carrier.values().firstOrNull { it.type == combo.carrier }
        val winner = carrier?.let { learned.winnerFor(it) }
        val ghosts = carrier?.let { learned.ghostsFor(it) } ?: emptyList()
        val now = System.currentTimeMillis()
        val lead = winner != null && (winner.sni ?: "") == combo.sni &&
            (winner.fingerprint?.type ?: "") == combo.fingerprint &&
            (combo.peer == null || combo.peer in winner.peers)
        // Exact record for this combination, and the name
        // evidence across every peer record of the name.
        val ghost = GhostEntryGuard.memoryRecord(
            ghosts, combo.sni, combo.fingerprint, combo.peer, combo.family,
        )
        val ghostNameIncidents = ghosts
            .filter {
                it.sni == combo.sni && it.fingerprint == combo.fingerprint &&
                    it.family == combo.family
            }
            .maxOfOrNull { it.effectiveNameIncidents(now) } ?: 0
        return mapOf(
            "memLead" to lead.toString(),
            "memAgeMs" to if (winner != null && winner.learnedAtMs > 0L) {
                (now - winner.learnedAtMs).coerceAtLeast(0L).toString()
            } else {
                "-1"
            },
            "memPeers" to (winner?.peers?.size ?: 0).toString(),
            "memLastCarrier" to (learned.lastCarrier?.type ?: "none"),
            "ghostIncidents" to (ghost?.effectiveIncidents(now) ?: 0).toString(),
            "ghostNameIncidents" to ghostNameIncidents.toString(),
            "ghostRecords" to ghosts.size.toString(),
            "memDemoted" to (
                (ghost?.peerDemoted(now) ?: false) ||
                    GhostEntryGuard.nameDemoted(
                        ghosts, combo.sni, combo.fingerprint, now, combo.family,
                    )
                ).toString(),
            "ghostAgeMs" to if (ghost != null && ghost.lastGhostAtMs > 0L) {
                (now - ghost.lastGhostAtMs).coerceAtLeast(0L).toString()
            } else {
                "-1"
            },
        )
    }

    /**
     * The ENTRY stage callback: invoked with a short human status text
     * whenever Aether's own output moves to a new stage (provisioning,
     * registration, gateway hunt, tunnel setup). The engine installs it
     * and surfaces the text as the status line during ENTRY, so a long
     * entry narrates what Aether is doing instead of sitting on one
     * frozen word. Unrecognized lines never fire it: the last stage
     * text stands until a later stage replaces it.
     */
    @Volatile
    var stageListener: ((String) -> Unit)? = null

    /**
     * Maps one Aether 2.5.4 output line to its stage text, or null when
     * the line carries no stage change. The patterns are the lines
     * Aether actually prints (checked against exported session logs):
     * the account ladder's registration and key-enrollment lines, the
     * identity-ready lines, the gateway hunt and selection lines, and
     * the connect-ip / data-plane validation lines. Enrollment is
     * checked before registration, and the full "connect-ip request
     * sent" phrase is used so the hunt banner (which mentions
     * connect-ip in passing) cannot match it.
     */
    private fun stageOf(line: String): String? {
        val lower = line.lowercase()
        val wireGuard = lower.contains("wireguard") || lower.contains(" wg ") ||
            lower.startsWith("wg ")
        return when {
            line.contains("no masque identity found; provisioning") ||
                (wireGuard && lower.contains("provisioning")) ->
                "Provisioning WARP identity"
            line.contains("enrolling MASQUE key") || line.contains("key enrollment") ->
                "Enrolling MASQUE key"
            line.contains("registration") -> "Registering with Cloudflare"
            line.contains("enabling warp") -> "Enabling WARP"
            line.contains("identity ready") ||
                line.contains("loaded existing masque identity") ||
                line.contains("provisioned and saved new masque identity") ||
                (wireGuard && lower.contains("identity ready")) -> "Identity ready"
            wireGuard && (lower.contains("hunting") || lower.contains("scanning") ||
                lower.contains("searching") || lower.contains("ironclad")) ->
                "Trying WireGuard"
            line.contains("hunting for a working MASQUE gateway") ||
                line.contains("rescanning") ||
                line.contains("scanning fresh") -> "Hunting for a working gateway"
            line.contains("connect-ip request sent") ||
                (wireGuard && lower.contains("handshake")) -> "Opening the tunnel"
            line.contains("validating data-plane") ||
                (wireGuard && lower.contains("validat")) -> "Validating tunnel"
            line.contains("selected MASQUE gateway") ||
                (wireGuard && lower.contains("selected") &&
                    (lower.contains("endpoint") || lower.contains("gateway"))) ||
                line.contains("using cloudflare edge") ||
                line.contains("connecting tcp to") ||
                line.contains("cached gateway") ||
                line.contains("retrying last known-good gateway") ||
                line.contains("verifying cached gateway") -> "Connecting to gateway"
            else -> null
        }
    }

    /**
     * The MASQUE gateway Aether last selected, captured from its own
     * output line. The Diagnose ladder's raw-network layer uses it as a
     * direct-connect target: an address Aether itself uses, learned from
     * Aether, never hardcoded here.
     */
    @Volatile
    var lastGatewayHost: String? = null
        private set

    // Both lines name the serving gateway: a fresh scan selects it,
    // a remembered-gateway reuse only says which edge it is using.
    // Capturing the first alone left the endpoint unknown on every
    // cached connect, so nothing was ever saved to pin. Capture
    // shape copied from PattNG's AetherScanner: the whole token,
    // then endpointOf below. The old IPv4-only capture never saw
    // an IPv6 winner, which is exactly the MCI road Patt's post
    // 266 says is open (masque-h2 IPv6), so it never entered the
    // proven peer list.
    private val gatewayReg = Regex(
        """(?:selected MASQUE gateway|selected WireGuard (?:endpoint|gateway):?|using cloudflare edge) (\S+)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * PattNG AetherScanner.endpointOf, copied: try the bracketed
     * parse first, then split at the last colon, which is what
     * reads the selected-gateway line's unbracketed IPv6 form
     * (host:port with colons inside the host). The endpoint's
     * toString re-brackets IPv6, the form --peer takes.
     */
    private fun endpointOf(text: String): AetherEndpoint? {
        AetherEndpoint.parse(text)?.let { return it }
        val separator = text.lastIndexOf(':')
        if (separator <= 0) return null
        return AetherEndpoint.of(text.substring(0, separator), text.substring(separator + 1))
    }

    /** Canonical stored form of a gateway string, or null when it is not an endpoint. */
    private fun canonicalGateway(gateway: String): String? = endpointOf(gateway)?.toString()

    /** Family of a gateway host, or null when it is not an IP literal. */
    private fun familyOfHost(host: String): IpFamily? = when {
        host.contains(':') -> IpFamily.V6
        host.count { it == '.' } == 3 &&
            host.split('.').all { part -> part.toIntOrNull() in 0..255 } -> IpFamily.V4
        else -> null
    }

    /** Family of a stored peer endpoint, or null when unparseable. */
    private fun familyOfPeer(peer: String): IpFamily? =
        endpointOf(peer)?.let { familyOfHost(it.host) }

    /**
     * Route gate for the forced families: a global
     * default route (prefix length zero) of that family
     * on a non-VPN internet network. The TUN's own routes
     * never count, because the entry road must exist
     * outside the tunnel it feeds; a v6 default that only
     * the VPN carries would send the forced spawn into
     * its own tunnel. Prefix length, not RouteInfo's
     * gateway-bearing default test: cellular point-to-
     * point defaults can carry no gateway and are still
     * the road out. No such route, no forced attempt on
     * that family: the spawn could only hunt a road the
     * device does not have. The walk is scoped by
     * [routeGateScope]: the pinned upstream alone while
     * the VPN service holds a pin, else the system
     * default network when it is a known non-VPN road,
     * else every network as before. A family route on
     * some other network the spawn cannot ride, cellular
     * v6 behind v4-only Wi-Fi, no longer opens a forced
     * attempt that could only hunt a road the pinned or
     * default network does not have. One walk per start,
     * at plan build; any failure reads as no forced road
     * and the standing MASQUE rotation runs exactly as
     * before. The scope rides back for the plan log, so
     * a device log names which road judged the gate.
     */
    private fun globalRouteFamilies(
        context: Context,
    ): Pair<Set<IpFamily>, RouteGateScope> =
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager
                ?: return@runCatching emptySet<IpFamily>() to
                    RouteGateScope.ALL_NETWORKS
            val pinned = pinnedUpstreamNetwork
            val active = cm.activeNetwork
            val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
            val scope = routeGateScope(
                pinnedUpstreamPresent = pinned != null,
                activeNetworkPresent = active != null,
                activeNetworkNonVpn = activeCaps != null &&
                    !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            )
            val networks = when (scope) {
                RouteGateScope.PINNED_UPSTREAM -> listOfNotNull(pinned)
                RouteGateScope.ACTIVE_NETWORK -> listOfNotNull(active)
                RouteGateScope.ALL_NETWORKS -> cm.allNetworks.toList()
            }
            val families = HashSet<IpFamily>()
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    continue
                }
                val link = cm.getLinkProperties(network) ?: continue
                for (route in link.routes) {
                    if (route.destination.prefixLength != 0) continue
                    when (route.destination.address) {
                        is Inet6Address -> families.add(IpFamily.V6)
                        is Inet4Address -> families.add(IpFamily.V4)
                    }
                }
            }
            families to scope
        }.getOrDefault(emptySet<IpFamily>() to RouteGateScope.ALL_NETWORKS)

    // "[+] masque exit: <ip>, IR via FRA, 2400ms to cloudflare, warp on"
    // The WireGuard road prints the same exitloc shape under
    // its own name; both feed the one entry road figure.
    private val exitlocReg = Regex(
        """(?:masque|wireguard|wg) exit:.*?, (\d+)ms to cloudflare""",
        RegexOption.IGNORE_CASE,
    )

    /** The full endpoint (host:port) of the gateway last selected, PattNG's scanner capture. */
    @Volatile
    var lastGatewayEndpoint: String? = null
        private set

    fun isRunning(): Boolean = process?.isAlive == true

    /**
     * PattNG awaitListening copy: process alive is not readiness.
     * Aether reconnects internally after a tunnel drop while its
     * SOCKS listener is down (device log 2026-12-12: batch dialed
     * a dead listener, 16 workers hung the full test budget, the
     * rest were refused at the hung cap and counted tested).
     * Poll the SOCKS greeting until it answers or the budget ends.
     */
    fun awaitListening(timeoutMs: Long): Boolean {
        if (timeoutMs <= 0) return isRunning() && answersSocks()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (isRunning()) {
            if (answersSocks()) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            try {
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun answersSocks(): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", PORT), 1_000)
                // PattNG SocksAnswers self-connect guard: a
                // connect given our own port as its source port
                // would read its own greeting back as an answer.
                if (socket.localSocketAddress == socket.remoteSocketAddress) return false
                socket.soTimeout = 1_000
                socket.getOutputStream().write(SOCKS_GREETING)
                socket.getOutputStream().flush()
                val input = socket.getInputStream()
                input.read() == 0x05 && input.read() == 0x00
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * A full start: any current process is stopped and Aether is
     * launched fresh. Serialized on the lifecycle lock; a caller that
     * arrives while another start or stop holds it queues behind that
     * work instead of racing it.
     */
    /**
     * Start contract: serialized on the lifecycle lock, one process at
     * a time, queued callers never spawn rivals. True means a process
     * greeted and still stands at return; it does not mean bulk data
     * crosses, which only RX bytes or proved candidates establish.
     * False means every planned combination was refused, died, was
     * cancelled, or spent its evidence budget, with the log naming the
     * last shape. Avoidance and escape lead come from the ghost
     * incident and only grow inside it; learned memory is demoted by
     * ghost records, never deleted by a start.
     *
     * [preferredCarrier] is the user's carrier choice for
     * this start: its lead attempts run first under the
     * existing evidence cuts (WireGuard capped at 45 s an
     * attempt), then every other road follows as fallback,
     * forced-family and WireGuard included. The one
     * exception is ghost evidence against the preferred
     * road itself: an escape aimed at the other carrier
     * leads, and the preferred road follows in the
     * interleaved rotation instead of putting its next
     * same-carrier combination ahead of the escape.
     * [candidateOnlyCarrier] is the gaming automatic search road:
     * only that carrier's lead and forced-family plans
     * stand, remembered gateways first, ghost avoidance
     * whole, under [totalBudgetMs] instead of the standing
     * total bound, so one tournament candidate can never
     * burn the full rotation. Null keeps the
     * standing order, with one learned exception: when
     * the last RX-proven carrier on this network is
     * WireGuard, its capped lead runs first and the
     * MASQUE order follows as fallback. Otherwise MASQUE
     * both-family lead and quick rotation first at
     * unchanged speed, forced v4/v6 after it, WireGuard
     * v6 then v4, deep MASQUE last. Avoidance still
     * filters every plan, preferred
     * included, so preference never re-enters a condemned
     * name or peer.
     */
    fun start(
        context: Context,
        reason: String = "unspecified",
        forgetRememberedGateway: Boolean = false,
        avoidance: GhostEntryGuard.Avoidance = GhostEntryGuard.Avoidance.EMPTY,
        escapeLeadCarrier: Carrier? = null,
        scanRoad: Boolean = false,
        verifiedScan: Boolean = false,
        preferredCarrier: Carrier? = null,
        candidateOnlyCarrier: Carrier? = null,
        totalBudgetMs: Long? = null,
    ): Boolean {
        val callerFn = LivingLog.callerName(1)
        val seq = startSeq.incrementAndGet()
        synchronized(ownershipLock) { startsInFlight++ }
        LivingLog.log(
            "ENTRY", "aether start requested",
            mapOf(
                "startSeq" to seq.toString(), "reason" to reason, "callerFn" to callerFn,
                "running" to isRunning().toString(),
                "spawnGen" to spawnGen.get().toString(),
                "cancelUpTo" to cancelUpTo.get().toString(),
                "startInProgress" to startInProgress.toString(),
                "preferredCarrier" to (preferredCarrier?.type ?: "none"),
                "escapeLeadCarrier" to (escapeLeadCarrier?.type ?: "none"),
            ),
        )
        try {
            // A start queued behind another lifecycle operation
            // must still answer its caller's shutdown: interrupt
            // while waiting aborts this start before any spawn,
            // flag restored. Stop, by contrast, locks
            // uninterruptibly below, because cleanup must run.
            lifecycleLock.lockInterruptibly()
        } catch (e: InterruptedException) {
            LivingLog.log(
                "ENTRY", "aether start interrupted while queued",
                mapOf("startSeq" to seq.toString(), "reason" to reason, "callerFn" to callerFn),
            )
            // A stop deferred behind this start must not be
            // lost with it: if this start never owned the
            // entry and the process still running is the one
            // that stop was aimed at, kill it now.
            runDeferredStopIfOwnerless(seq, reason)
            synchronized(ownershipLock) { startsInFlight-- }
            Thread.currentThread().interrupt()
            return false
        }
        try {
            if (cancelRequestedFor(seq)) {
                LivingLog.log(
                    "ENTRY", "aether start cancelled before it began",
                    mapOf("startSeq" to seq.toString(), "reason" to reason, "callerFn" to callerFn),
                )
                runDeferredStopLocked(seq, reason)
                return false
            }
            currentStartSeq = seq
            startInProgress = true
            val started = startBody(
                context, seq, reason, callerFn, forgetRememberedGateway,
                avoidance, escapeLeadCarrier, scanRoad, verifiedScan,
                preferredCarrier, candidateOnlyCarrier, totalBudgetMs,
            )
            // A process that died during the start, after the
            // greeting but before this return, had its death
            // suppressed by the reader's startInProgress gate.
            // It is not swallowed: the start reports failure
            // instead of success on a dead process, and says so
            // in the log. The death callback is not fired here:
            // the caller already gets the failure, and firing it
            // under the lifecycle lock would start a second
            // recovery beside the caller's own.
            if (started && process != null && !isRunning() && !intentionalStop &&
                !cancelRequestedFor(seq)
            ) {
                LivingLog.log(
                    "ENTRY", "aether died during start, after greeting",
                    mapOf("startSeq" to seq.toString(), "reason" to reason, "callerFn" to callerFn),
                )
                runDeferredStopLocked(seq, reason)
                return false
            }
            if (started) {
                lastStartSucceededSeq = seq
                synchronized(ownershipLock) {
                    if (deferredStopForSeq == seq) {
                        deferredStopTarget = 0
                        deferredStopForSeq = 0
                    }
                }
            } else {
                runDeferredStopLocked(seq, reason)
            }
            return started
        } finally {
            startInProgress = false
            synchronized(ownershipLock) { startsInFlight-- }
            lifecycleLock.unlock()
        }
    }

    /**
     * Runs a deferred stop when [seq] ended without owning the
     * entry. Caller holds the lifecycle lock. The process is
     * killed only when it still belongs to a start at or
     * before the stop's target and no newer start has begun:
     * a newer session's entry is never this stop's to kill.
     */
    private fun runDeferredStopLocked(seq: Int, reason: String) {
        val target = synchronized(ownershipLock) {
            if (deferredStopForSeq == seq) deferredStopTarget else 0
        }
        if (target == 0) return
        synchronized(ownershipLock) {
            deferredStopTarget = 0
            deferredStopForSeq = 0
        }
        if (startSeq.get() != seq || currentStartSeq > target || !isRunning()) return
        LivingLog.log(
            "ENTRY", "deferred aether stop running, newer start never owned the entry",
            mapOf("startSeq" to seq.toString(), "targetSeq" to target.toString(), "reason" to reason),
        )
        intentionalStop = true
        stopProcess("deferred stale stop: $reason")
    }

    /** runDeferredStopLocked for a start that never took the lifecycle lock. */
    private fun runDeferredStopIfOwnerless(seq: Int, reason: String) {
        val owed = synchronized(ownershipLock) { deferredStopForSeq == seq }
        if (!owed) return
        lifecycleLock.lock()
        try {
            runDeferredStopLocked(seq, reason)
        } finally {
            lifecycleLock.unlock()
        }
    }

    // ---------------------------------------------------------- start plan
    // The plan is built whole before any spawn: carrier order, SNI and
    // fingerprint order per carrier, proven peers on the first plan of
    // a carrier only, lead pass then deep pass. Building it whole is
    // what lets avoidance, demotion and the MCI chrome rule apply to
    // every attempt, not just the first.

    private fun startBody(
        context: Context,
        seq: Int,
        reason: String,
        callerFn: String,
        forgetRememberedGateway: Boolean = false,
        avoidance: GhostEntryGuard.Avoidance = GhostEntryGuard.Avoidance.EMPTY,
        escapeLeadCarrier: Carrier? = null,
        scanRoad: Boolean = false,
        verifiedScan: Boolean = false,
        preferredCarrier: Carrier? = null,
        candidateOnlyCarrier: Carrier? = null,
        totalBudgetMs: Long? = null,
    ): Boolean {
        val effectiveTotalBudgetMs = (totalBudgetMs ?: TOTAL_BUDGET_MS)
            .coerceIn(1_000L, TOTAL_BUDGET_MS)
        val startStartedAt = SystemClock.elapsedRealtime()
        // Captured before the stop clears it: a condemned-road
        // restart must know which carrier just failed.
        val carrierBeforeStop = runningCarrier
        if (!stopProcess("aether restart before spawn: $reason")) {
            LivingLog.log(
                "ENTRY", "aether start aborted, previous process did not stop",
                mapOf("startSeq" to seq.toString(), "reason" to reason, "callerFn" to callerFn),
            )
            return false
        }
        intentionalStop = false
        reapStale(context)
        // Slice 3 foreign-listener guard: readiness is a greeting
        // on our port, so a listener already holding the port
        // before we spawn, an orphan reap could not kill or a
        // foreign process, would fake it while our process dies
        // on bind. Prove the port free first; if it stays held,
        // fail honestly instead of greeting a stranger.
        if (!portFree()) {
            LivingLog.log("ENTRY", "aether port held by a foreign listener, not spawning")
            return false
        }
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaether.so")
        if (!binary.exists()) {
            LivingLog.log("ENTRY", "aether binary missing", mapOf("path" to binary.absolutePath))
            return false
        }
        val workDir = File(context.filesDir, "aether").apply { mkdirs() }
        // The attempt space is (SNI, fingerprint): a network can refuse
        // either one. The fingerprint rotation is the part PattNG leaves
        // to its user (a per-profile pick, chrome by default) and the
        // user's standing order for WayOut is that the system rotates
        // and learns instead: the winner on this network, read from the
        // learned store, goes first, and a validated tunnel writes the
        // winner back. An attempt ends early only on evidence: the
        // process died, the core itself reported its data plane being
        // dropped twice (the IR-MCI signature: control answers, traffic
        // does not), or the attempt budget ran out. Nothing here
        // declares the entry failed until every combination has had
        // its attempt.
        // One network key for the whole start: learned lookup,
        // spawn capture and the winner save all name the same
        // network, even if the engine's key moves mid-start.
        val startNetworkKey = networkKey
        val startMciNetwork = mciNetwork
        val learned = startNetworkKey?.let { learnedFor(workDir, it) }
        // Carrier order, from evidence only, h2 holding NO
        // priority over h3 (user ruling 2026-12-16: both
        // roads tested equally, first impression included).
        // A condemned road flips to the other carrier first.
        // A last RX-proven MASQUE carrier leads, that is
        // evidence. With no evidence either way the first
        // slot goes by network-key parity, stable per
        // network, no systematic h2 bias across networks,
        // and the plan below interleaves carriers attempt
        // by attempt with identical budgets and evidence
        // windows.
        //
        // WireGuard leads only on evidence or order: an
        // explicit preferred WG, a ghost escape aimed at
        // WG, or the learned road, the last RX-proven
        // carrier on this network being WG with its winner
        // standing (Arman's order 2026-12-31). Learned WG
        // never overrides an explicit preferred MASQUE
        // protocol, an escape lead, a condemned restart or
        // a gaming candidate tournament. Every WG lead is
        // capped so the MASQUE fallback is never slowed by
        // a full-budget burn, and failure falls through to
        // the standing MASQUE order, memory intact.
        val condemnedCarrier = if (forgetRememberedGateway) carrierBeforeStop else null
        val lastMasqueCarrier = learned?.lastCarrier
            ?.takeIf { it == Carrier.H2 || it == Carrier.H3_STUN }
        // A WireGuard name ghost arrives aimed at h2 by
        // Engine's hardcoded flip; re-aim it at the last
        // proven MASQUE carrier here, where the learned
        // store lives. Every other aim stands as sent.
        val effectiveEscapeLead = effectiveEscapeLeadCarrier(
            escapeLeadCarrier = escapeLeadCarrier,
            avoidance = avoidance,
            lastProvenMasque = lastProvenMasqueCarrier(
                lastCarrier = learned?.lastCarrier,
                h2WinnerAtMs = learned?.winnerFor(Carrier.H2)?.learnedAtMs,
                h3WinnerAtMs = learned?.winnerFor(Carrier.H3_STUN)?.learnedAtMs,
            ),
        )
        // Ghost escape lead (GhostEntryGuard): peer escape
        // keeps the ghost carrier first, name condemnation
        // flips. It outranks the generic condemned flip,
        // which oscillated back to remembered ghosts, and
        // an escape aimed at the other carrier outranks a
        // preferred MASQUE protocol whose road just
        // ghosted: preference leads fresh starts, never
        // the next same-carrier combination ahead of the
        // escape. See masqueLeadCarrier.
        val leadCarrier = masqueLeadCarrier(
            preferredCarrier = preferredCarrier,
            escapeLeadCarrier = effectiveEscapeLead,
            condemnedCarrier = condemnedCarrier,
            lastMasqueCarrier = lastMasqueCarrier,
            parityEven = (startNetworkKey?.hashCode() ?: 0) % 2 == 0,
        )
        val otherCarrier =
            if (leadCarrier == Carrier.H2) Carrier.H3_STUN else Carrier.H2
        val preferredBlockFirst = preferredLeadBlockFirst(
            preferredCarrier = preferredCarrier,
            escapeLeadCarrier = effectiveEscapeLead,
            condemnedCarrier = condemnedCarrier,
        )
        // Route gates, read once at plan build: a forced
        // family with no global non-TUN default route of
        // that family on the scoped road (pinned upstream,
        // else the default network) is not planned at all.
        val (routeFamilies, routeGateScopeUsed) = globalRouteFamilies(context)
        val hasV4Route = IpFamily.V4 in routeFamilies
        val hasV6Route = IpFamily.V6 in routeFamilies
        fun routeOpen(family: IpFamily): Boolean =
            family == IpFamily.BOTH || family in routeFamilies
        // Persistent name demotion: a name that ghosted in
        // two separate incidents (any peer) stops leading
        // from memory. It stays in the rotation in its
        // natural place, never deleted, and decay or an
        // RX-proven commit restores the lead. Insisting on
        // the remembered name after evidence turned is how
        // the escape used to oscillate home.
        val nowMs = System.currentTimeMillis()
        fun ghostsFor(carrier: Carrier): List<GhostEntryGuard.MemoryEvidence> =
            learned?.ghostsFor(carrier) ?: emptyList()
        // The learned winner's own name demoted in the
        // carrier's record list, any peer record of it.
        // WireGuard has no winner name, so it never demotes
        // here; its family records demote in planNameDemoted.
        fun nameDemoted(carrier: Carrier): Boolean {
            val winner = learned?.winnerFor(carrier) ?: return false
            val winnerSni = winner.sni ?: return false
            val winnerFingerprint = winner.fingerprint ?: return false
            return GhostEntryGuard.nameDemoted(
                ghostsFor(carrier), winnerSni, winnerFingerprint.type, nowMs,
            )
        }
        // Any demoted name, winner or not: no peer pins
        // under it, and prescription never re-fronts it.
        // Family-aware: a both-road demotion does not
        // demote the forced roads, and a forced or WG
        // family demotion does not demote both.
        fun planNameDemoted(
            carrier: Carrier,
            sni: String?,
            fingerprint: AetherFingerprint?,
            family: IpFamily = IpFamily.BOTH,
        ): Boolean = GhostEntryGuard.nameDemoted(
            ghostsFor(carrier), sni ?: "", fingerprint?.type ?: "",
            nowMs, family.flag,
        )
        val wireGuardLeads = wireGuardLeadDecision(
            preferredCarrier = preferredCarrier,
            escapeLeadCarrier = effectiveEscapeLead,
            forgetRememberedGateway = forgetRememberedGateway,
            candidateOnlyCarrier = candidateOnlyCarrier,
            lastCarrier = learned?.lastCarrier,
            hasWireGuardWinner = learned?.winnerFor(Carrier.WG) != null,
            wireGuardDemotedBothFamilies =
                planNameDemoted(Carrier.WG, null, null, IpFamily.V6) &&
                    planNameDemoted(Carrier.WG, null, null, IpFamily.V4),
        ) || (preferredCarrier == null && effectiveEscapeLead == Carrier.WG)
        val learnedWireGuardLead = wireGuardLeads &&
            preferredCarrier == null && effectiveEscapeLead == null
        for (carrier in Carrier.values()) {
            if (nameDemoted(carrier)) {
                LivingLog.log(
                    "ENTRY", "ghost name demoted from memory lead, rotating naturally",
                    mapOf("carrier" to carrier.type),
                )
            }
        }
        fun fingerprintsFor(carrier: Carrier): List<AetherFingerprint> {
            if (carrier == Carrier.WG) return emptyList()
            val list = AetherFingerprint.ROTATION.toMutableList()
            if (!nameDemoted(carrier)) {
                learned?.winnerFor(carrier)?.fingerprint?.let { winner ->
                    list.remove(winner)
                    list.add(0, winner)
                }
            }
            return list
        }
        fun snisFor(carrier: Carrier): List<String> {
            if (carrier == Carrier.WG) return emptyList()
            val list = SNIS.toMutableList()
            if (!nameDemoted(carrier)) {
                learned?.winnerFor(carrier)?.sni?.let { winner ->
                    if (list.remove(winner)) list.add(0, winner)
                }
            }
            if (startMciNetwork) {
                // Post 258: grok.com is the MCI h2 name, first
                // there even over a learned name, learned
                // second. Post 266: www.chess.com is the MCI
                // h3 name, same rule on that carrier. A
                // prescribed name the ghost evidence demoted
                // is not re-fronted by prescription: it keeps
                // its natural rotation place until decay or
                // an RX-proven commit restores it.
                val prescribed =
                    if (carrier == Carrier.H2) "grok.com" else "www.chess.com"
                if (!GhostEntryGuard.sniDemoted(ghostsFor(carrier), prescribed, nowMs)) {
                    list.remove(prescribed)
                    list.add(0, prescribed)
                }
            }
            return list
        }
        // Proven peers are carrier-separated: a gateway proven
        // on TCP may not answer UDP, and the core's own
        // lastconn ring is carrier-gated for the same reason.
        // WireGuard peers are their own list for the same
        // reason. Forgetting condemns only the condemned
        // carrier's peers; the other carriers keep their
        // proven lists, so the flip can pin straight to a
        // known gateway inside the one 20 s peer phase. With
        // no running carrier to condemn, forgetting clears
        // every carrier, the old rule. Cached per carrier:
        // forced and WG phases ask again, and the demotion
        // verdict and its log must not repeat per phase.
        val peersCache = HashMap<Carrier, List<String>>()
        fun peersFor(carrier: Carrier): List<String> =
            peersCache.getOrPut(carrier) {
                val standing = when {
                    !forgetRememberedGateway ->
                        learned?.winnerFor(carrier)?.peers ?: emptyList()
                    condemnedCarrier == null -> emptyList()
                    carrier == condemnedCarrier -> emptyList()
                    else -> learned?.winnerFor(carrier)?.peers ?: emptyList()
                }
                // A demoted winner name pins no peer at all:
                // pinning its proven gateway under another name
                // would still insist on the memory the evidence
                // demoted. The name rotates naturally, scan
                // selected, until decay or RX proof restores it.
                if (nameDemoted(carrier)) {
                    LivingLog.log(
                        "ENTRY", "ghost name demoted, no peer pinned, scanning",
                        mapOf("carrier" to carrier.type),
                    )
                    return@getOrPut emptyList()
                }
                // Ghost avoidance: condemned peers never pin again
                // this incident, and the escape peer behind a
                // condemned head still pins. Persistent
                // demotion: a demoted head peer scans first with
                // no next peer promoted into its lead; a demoted
                // peer behind the head leaves the pin queue. The
                // proven list itself is never touched.
                val allowed =
                    GhostEntryGuard.allowedPeers(avoidance, carrier.type, standing)
                val lead = GhostEntryGuard.leadPeers(ghostsFor(carrier), allowed, nowMs)
                if (lead.size != allowed.size) {
                    LivingLog.log(
                        "ENTRY", "ghost peer demoted from pinned lead, scanning first",
                        mapOf(
                            "carrier" to carrier.type,
                            "pinPeers" to lead.size.toString(),
                        ),
                    )
                }
                lead
            }
        // Proven peers whose own family matches a forced or
        // WG road: pinning an IPv4 peer into an --ip v6
        // spawn, or the reverse, could only fail.
        fun peersForFamily(carrier: Carrier, family: IpFamily): List<String> =
            if (family == IpFamily.BOTH) {
                peersFor(carrier)
            } else {
                peersFor(carrier).filter { familyOfPeer(it) == family }
            }
        if (forgetRememberedGateway) {
            LivingLog.log(
                "ENTRY", "remembered gateway forgotten, other carrier leads",
                mapOf(
                    "startSeq" to seq.toString(), "reason" to reason,
                    "condemnedCarrier" to (condemnedCarrier?.type ?: "none"),
                    "leadCarrier" to leadCarrier.type,
                ),
            )
        }
        // The plan. Normal order, unchanged at the head:
        // MASQUE both-family lead combinations alternate
        // carrier attempt by attempt (top fingerprint over
        // top two names, second fingerprint over top name,
        // each carrier in turn), remaining quick
        // combinations interleave carriers per name, with
        // identical budgets and evidence windows per
        // carrier; a silent attempt is cut at the 12 s
        // no-candidate window, so the other road is reached
        // in seconds, never after a whole carrier rotation.
        // Only after that whole lead and quick rotation do
        // the forced-family roads run (h2 and h3, v4 then
        // v6, learned or lead SNI and fingerprint, route
        // gated, family-matching peers), then WireGuard
        // ironclad v6 then v4 (route gated, remembered WG
        // peers first), then the deep MASQUE pass. A
        // preferred carrier's lead attempts run before all
        // of it under the same evidence cuts, and the rest
        // follows as fallback, deduplicated. The 600 s
        // total bound still caps the whole start.
        val plans = ArrayList<AttemptPlan>()
        val planned = HashSet<List<Any?>>()
        val peersAttached = HashSet<Carrier>()
        fun addPlan(
            carrier: Carrier,
            fingerprint: AetherFingerprint?,
            sni: String?,
            pass: Int,
            budgetMs: Long,
            family: IpFamily = IpFamily.BOTH,
            peersOverride: List<String>? = null,
        ) {
            // Ghost-condemned names never re-enter this
            // incident's plan on the condemned family road,
            // deep pass included: progression to the next
            // name, family or carrier is the escape.
            if (!GhostEntryGuard.planAllowed(
                    avoidance, carrier.type, sni ?: "",
                    fingerprint?.type ?: "", family.flag,
                )
            ) {
                return
            }
            // IR-MCI never chrome (standing rule): no pass,
            // forced roads included, may reach it on a known
            // MCI road.
            if (startMciNetwork && fingerprint == AetherFingerprint.CHROME) return
            if (pass == 0 &&
                !planned.add(listOf(carrier, fingerprint, sni, family))
            ) {
                return
            }
            // Proven peers ride the carrier's first plan
            // whose name is not ghost-demoted: no peer pins
            // under a demoted name, and a demoted lead name
            // does not swallow the pin phase whole. Forced
            // and WG plans name their family-matching peers
            // explicitly instead.
            val peers = when {
                peersOverride != null -> peersOverride
                carrier !in peersAttached &&
                    !planNameDemoted(carrier, sni, fingerprint, family) -> {
                    peersAttached.add(carrier)
                    peersFor(carrier)
                }
                else -> emptyList()
            }
            plans.add(
                AttemptPlan(
                    carrier, fingerprint, sni, pass,
                    peers = peers,
                    budgetMs = budgetMs,
                    family = family,
                ),
            )
        }
        fun leadCombos(carrier: Carrier): List<Pair<AetherFingerprint, String>> {
            val fingerprints = fingerprintsFor(carrier)
            val snis = snisFor(carrier)
            return listOf(
                fingerprints[0] to snis[0],
                fingerprints[0] to snis[1],
                fingerprints[1] to snis[0],
            )
        }
        fun addMasqueLeadQuick() {
            val leadA = leadCombos(leadCarrier)
            val leadB = leadCombos(otherCarrier)
            for (i in leadA.indices) {
                addPlan(leadCarrier, leadA[i].first, leadA[i].second, 0, LEAD_ATTEMPT_BUDGET_MS)
                addPlan(otherCarrier, leadB[i].first, leadB[i].second, 0, LEAD_ATTEMPT_BUDGET_MS)
            }
            // Quick rotation: each carrier walks its own
            // learned fingerprint order, paired by rotation
            // place, so the other carrier's quick attempts
            // lead with the shape learned on that carrier,
            // never the lead carrier's shape order.
            val snisA = snisFor(leadCarrier)
            val snisB = snisFor(otherCarrier)
            for ((fingerprint, otherFingerprint) in quickRotationFingerprints(
                fingerprintsFor(leadCarrier),
                fingerprintsFor(otherCarrier),
            )) {
                for (i in snisA.indices) {
                    addPlan(leadCarrier, fingerprint, snisA[i], 0, LEAD_ATTEMPT_BUDGET_MS)
                    if (i < snisB.size) {
                        addPlan(
                            otherCarrier, otherFingerprint, snisB[i],
                            0, LEAD_ATTEMPT_BUDGET_MS,
                        )
                    }
                }
            }
        }
        fun addForcedFamily(onlyCarrier: Carrier? = null) {
            for (family in listOf(IpFamily.V4, IpFamily.V6)) {
                if (!routeOpen(family)) continue
                for (carrier in listOf(leadCarrier, otherCarrier)) {
                    if (onlyCarrier != null && carrier != onlyCarrier) {
                        continue
                    }
                    // Learned or lead name and shape only:
                    // the forced road changes one variable,
                    // the family, never the whole rotation.
                    // Chrome stays out on MCI even when it
                    // is the learned shape.
                    val fingerprint = fingerprintsFor(carrier).firstOrNull {
                        !(startMciNetwork && it == AetherFingerprint.CHROME)
                    } ?: continue
                    val sni = snisFor(carrier).firstOrNull() ?: continue
                    val peers = if (planNameDemoted(carrier, sni, fingerprint, family)) {
                        emptyList()
                    } else {
                        peersForFamily(carrier, family)
                    }
                    addPlan(
                        carrier, fingerprint, sni, 0, LEAD_ATTEMPT_BUDGET_MS,
                        family = family, peersOverride = peers,
                    )
                }
            }
        }
        fun addWireGuard(budgetMs: Long) {
            for (family in listOf(IpFamily.V6, IpFamily.V4)) {
                if (!routeOpen(family)) continue
                val peers = if (planNameDemoted(Carrier.WG, null, null, family)) {
                    emptyList()
                } else {
                    peersForFamily(Carrier.WG, family)
                }
                addPlan(
                    Carrier.WG, null, null, 0, budgetMs,
                    family = family, peersOverride = peers,
                )
            }
        }
        fun addDeepMasque() {
            val deepA = fingerprintsFor(leadCarrier).take(2).flatMap { fp ->
                snisFor(leadCarrier).take(2).map { fp to it }
            }
            val deepB = fingerprintsFor(otherCarrier).take(2).flatMap { fp ->
                snisFor(otherCarrier).take(2).map { fp to it }
            }
            for (i in deepA.indices) {
                addPlan(leadCarrier, deepA[i].first, deepA[i].second, 1, ATTEMPT_BUDGET_MS)
                if (i < deepB.size) {
                    addPlan(otherCarrier, deepB[i].first, deepB[i].second, 1, ATTEMPT_BUDGET_MS)
                }
            }
        }
        when {
            candidateOnlyCarrier != null -> {
                // Gaming automatic candidate: this carrier
                // alone. MASQUE lead combinations with
                // remembered peers first, then its forced
                // families where a route stands; WireGuard
                // its two ironclad families. No other
                // carrier, no deep pass, no explicit
                // gateway list; ghost avoidance and the
                // MCI chrome rule already filtered addPlan.
                if (candidateOnlyCarrier == Carrier.WG) {
                    addWireGuard(WG_PREFERRED_BUDGET_MS)
                } else {
                    for (combo in leadCombos(candidateOnlyCarrier)) {
                        addPlan(
                            candidateOnlyCarrier, combo.first,
                            combo.second, 0, LEAD_ATTEMPT_BUDGET_MS,
                        )
                    }
                    addForcedFamily(candidateOnlyCarrier)
                }
            }
            wireGuardLeads -> {
                addWireGuard(WG_PREFERRED_BUDGET_MS)
                addMasqueLeadQuick()
                addForcedFamily()
                // Already planned at the preferred cap;
                // deduplication keeps the fallback from
                // repeating WireGuard at a wider budget.
                addWireGuard(LEAD_ATTEMPT_BUDGET_MS)
                addDeepMasque()
            }
            preferredCarrier != null && preferredBlockFirst -> {
                // Preferred MASQUE lead attempts first,
                // whole, under the lead evidence cuts; the
                // interleaved rotation then deduplicates
                // them and every other road follows. A
                // ghost-condemned preferred road never takes
                // this branch: preferredBlockFirst is false
                // then, and the else rotation leads with
                // the escape carrier instead.
                for (combo in leadCombos(preferredCarrier)) {
                    addPlan(
                        preferredCarrier, combo.first, combo.second,
                        0, LEAD_ATTEMPT_BUDGET_MS,
                    )
                }
                addMasqueLeadQuick()
                addForcedFamily()
                addWireGuard(LEAD_ATTEMPT_BUDGET_MS)
                addDeepMasque()
            }
            else -> {
                addMasqueLeadQuick()
                addForcedFamily()
                addWireGuard(LEAD_ATTEMPT_BUDGET_MS)
                addDeepMasque()
            }
        }
        LivingLog.log(
            "ENTRY", "aether carrier plan",
            mapOf(
                "startSeq" to seq.toString(), "reason" to reason,
                "leadCarrier" to leadCarrier.type,
                "preferredCarrier" to (preferredCarrier?.type ?: "none"),
                "preferredBlockFirst" to preferredBlockFirst.toString(),
                "escapeLeadCarrier" to (effectiveEscapeLead?.type ?: "none"),
                "rawEscapeLeadCarrier" to (escapeLeadCarrier?.type ?: "none"),
                "wireGuardLeads" to wireGuardLeads.toString(),
                "learnedWireGuardLead" to learnedWireGuardLead.toString(),
                "routeGateScope" to routeGateScopeUsed.name.lowercase(),
                "hasV4Route" to hasV4Route.toString(),
                "hasV6Route" to hasV6Route.toString(),
                "mciNetwork" to startMciNetwork.toString(),
                "plans" to plans.size.toString(),
                "forcedPlans" to plans.count {
                    it.carrier != Carrier.WG && it.family != IpFamily.BOTH
                }.toString(),
                "wireGuardPlans" to plans.count { it.carrier == Carrier.WG }.toString(),
                "leadBudgetMs" to LEAD_ATTEMPT_BUDGET_MS.toString(),
                "wgPreferredBudgetMs" to WG_PREFERRED_BUDGET_MS.toString(),
                "noCandidateQuickMs" to NO_CANDIDATE_QUICK_MS.toString(),
                "pinnedBudgetMs" to PINNED_BUDGET_MS.toString(),
                "totalBudgetMs" to effectiveTotalBudgetMs.toString(),
                "ghostExact" to avoidance.exact.size.toString(),
                "ghostNames" to avoidance.condemnedNames.size.toString(),
            ),
        )
        var attempt = 0
        // Scan-selected condemned peers rejected at
        // greeting, bounded across the whole start: the
        // same name rescans for a fresh peer, the name is
        // never condemned for the peer's standing verdict,
        // and past the bound the rotation moves to the
        // next plan instead of rescanning forever.
        var condemnedPeerRejections = 0
        for (plan in plans) {
            val carrier = plan.carrier
            val fingerprint = plan.fingerprint
            val sni = plan.sni
            val pass = plan.pass
            val family = plan.family
            // Narrate the escape roads by name; the standing
            // MASQUE both lead keeps its existing stages.
            when {
                carrier == Carrier.WG ->
                    runCatching { stageListener?.invoke("Trying WireGuard") }
                family == IpFamily.V6 ->
                    runCatching { stageListener?.invoke("Trying IPv6") }
            }
            // A pinned attempt that fails retries this same
            // winning combination endpoint-less before any
            // rotation: the endpoint died, not the carrier,
            // fingerprint or SNI. Proven peers ride only the
            // carrier's first combination, in order, inside
            // one pinned budget total.
            val peerQueue = plan.peers.toMutableList()
            var pinRetry = peerQueue.isNotEmpty()
            var gatewayRetry = true
            var peerPhaseDeadlineMs = 0L
            var peerAttempt = 0
              while (true) {
                val elapsedMs = SystemClock.elapsedRealtime() - startStartedAt
                if (elapsedMs >= effectiveTotalBudgetMs) {
                    LivingLog.log(
                        "ENTRY", "aether rotation bound reached, giving up this start",
                        mapOf(
                            "startSeq" to seq.toString(), "attempts" to attempt.toString(),
                            "totalMs" to elapsedMs.toString(),
                            "budgetMs" to effectiveTotalBudgetMs.toString(),
                            "reason" to reason, "callerFn" to callerFn,
                        ),
                    )
                    return false
                }
                if (cancelRequestedFor(seq)) {
                    LivingLog.log(
                        "ENTRY", "aether start cancelled",
                        mapOf(
                            "startSeq" to seq.toString(), "reason" to reason,
                            "callerFn" to callerFn, "attempt" to attempt.toString(),
                        ),
                    )
                    return false
                }
                attempt++
                var peer: String? = null
                if (peerQueue.isNotEmpty()) {
                    val nowMs = SystemClock.elapsedRealtime()
                    if (peerPhaseDeadlineMs == 0L) {
                        peerPhaseDeadlineMs = nowMs + PINNED_BUDGET_MS
                    }
                    if (nowMs < peerPhaseDeadlineMs) {
                        peer = peerQueue.removeAt(0)
                        peerAttempt++
                    } else {
                        LivingLog.log(
                            "ENTRY", "proven peer phase budget spent, scanning endpoint-less",
                            mapOf("startSeq" to seq.toString(), "attempt" to attempt.toString()),
                        )
                        peerQueue.clear()
                    }
                }
                LivingLog.log(
                    "ENTRY",
                    "starting aether",
                    mapOf(
                        "sni" to (sni ?: ""),
                        "carrier" to carrier.type,
                        "family" to family.flag,
                        "attemptPass" to pass.toString(),
                        "budgetMs" to plan.budgetMs.toString(),
                        "mciNetwork" to startMciNetwork.toString(),
                        "fingerprint" to (fingerprint?.type ?: ""),
                        "port" to PORT.toString(),
                        "peer" to if (peer != null) "remembered" else "scan",
                        "peerAttempt" to peerAttempt.toString(),
                        "peersLeft" to peerQueue.size.toString(),
                        "startSeq" to seq.toString(), "attempt" to attempt.toString(),
                        "reason" to reason, "callerFn" to callerFn,
                        "spawnGen" to spawnGen.get().toString(),
                    ),
                )
                val attemptStartedAt = SystemClock.elapsedRealtime()
                val spawned = spawn(
                    context, binary, workDir, sni, fingerprint, peer, startNetworkKey, carrier,
                    seq, attempt, reason, callerFn, avoidance,
                    // WireGuard always scans ironclad; MASQUE
                    // keeps its scan-road policy. Quick or
                    // no-quick follows the scan road on both.
                    scanMode = if (carrier == Carrier.WG) {
                        "ironclad"
                    } else {
                        EntrySpawnPolicy.scanMode(
                            scanRoad, verifiedScan, pass, peer != null,
                        )
                    },
                    reconnectFlag = EntrySpawnPolicy.reconnectFlag(
                        scanRoad, peer != null,
                    ),
                    family = family,
                ) ?: run {
                    // A spawn failure is local (binary, resources),
                    // not a fingerprint or SNI refusal: rotating
                    // thirty combinations cannot fix it, and the
                    // failed spawn has already cleaned up any
                    // process it started.
                    LivingLog.log(
                        "ENTRY", "aether spawn failed, not rotating",
                        mapOf(
                            "startSeq" to seq.toString(), "attempt" to attempt.toString(),
                            "reason" to reason, "callerFn" to callerFn,
                        ),
                    )
                    return false
                }
                val proc = spawned.first
                val spawnState = spawned.second
                val remainingMs = effectiveTotalBudgetMs -
                    (SystemClock.elapsedRealtime() - startStartedAt)
                val peerRemainingMs = if (peer != null) {
                    (peerPhaseDeadlineMs - SystemClock.elapsedRealtime())
                        .coerceAtLeast(1L)
                } else {
                    plan.budgetMs
                }
                val attemptBudgetMs = minOf(
                    peerRemainingMs,
                    remainingMs.coerceAtLeast(1L),
                )
                val end = awaitGreeting(
                    proc, spawnState, PORT, seq, attemptBudgetMs,
                    // WireGuard ironclad has no MASQUE
                    // candidate-ping evidence to judge at
                    // 12 s: its silent bound is the 45 s
                    // no-evidence window and the attempt
                    // budget, the existing cuts. MASQUE,
                    // forced family included, keeps the
                    // candidate window exactly.
                    noCandidateMs = when {
                        carrier == Carrier.WG -> attemptBudgetMs
                        pass == 0 -> NO_CANDIDATE_QUICK_MS
                        else -> NO_CANDIDATE_DEEP_MS
                    },
                    noEvidenceMs = if (pass == 0 && peer == null) NO_EVIDENCE_QUICK_MS else attemptBudgetMs,
                    dropThreshold = if (pass == 0) 1 else DROP_ROTATE_THRESHOLD,
                    pass = pass,
                )
                if (end == AttemptEnd.DIED && !proc.isAlive) {
                    // Judge the death on drained evidence: the
                    // reader may still hold the pipe's last
                    // lines, a linker abort above all, when the
                    // greeting wait notices the dead process.
                    val drainDeadline = SystemClock.elapsedRealtime() + DEATH_DRAIN_MS
                    while (!spawnState.outputEnded &&
                        SystemClock.elapsedRealtime() < drainDeadline
                    ) {
                        try {
                            Thread.sleep(10L)
                        } catch (e: InterruptedException) {
                            spawnState.interrupted = true
                            break
                        }
                    }
                    val attemptMs = SystemClock.elapsedRealtime() - attemptStartedAt
                    val localCoreFailure = spawnState.linkerFailed ||
                        (attemptMs <= INSTANT_DEATH_MS && !spawnState.sawOutput)
                    if (localCoreFailure && !cancelRequestedFor(seq)) {
                        // One attempt: a core that cannot start
                        // locally is not a refused name, and
                        // rotating every combination would only
                        // repeat the same instant death. A death
                        // carrying output evidence never lands
                        // here and rotates as before.
                        LivingLog.log(
                            "ENTRY",
                            "aether local core failure, instant death, not rotating",
                            mapOf(
                                "sni" to (sni ?: ""),
                                "carrier" to carrier.type,
                                "fingerprint" to (fingerprint?.type ?: ""),
                                "attemptMs" to attemptMs.toString(),
                                "sawOutput" to spawnState.sawOutput.toString(),
                                "linkerFailed" to spawnState.linkerFailed.toString(),
                                "exitCode" to runCatching { proc.exitValue().toString() }
                                    .getOrDefault("unknown"),
                                "startSeq" to seq.toString(),
                                "attempt" to attempt.toString(),
                                "spawnGen" to spawnState.gen.toString(),
                                "reason" to reason, "callerFn" to callerFn,
                            ),
                        )
                        stopProcess("aether local core failure: $reason")
                        if (spawnState.interrupted) Thread.currentThread().interrupt()
                        return false
                    }
                }
                if (end == AttemptEnd.GREETING) {
                    // Condemned-peer rejection at greeting
                    // acceptance: avoidance filtered the pin
                    // list and condemned names, but a scan can
                    // still select a peer this incident
                    // condemned, and the core can move to one
                    // before greeting. That greeting stands
                    // the escape back on the ghost, so it is
                    // rejected and the same name rescans,
                    // bounded per start, with the avoidance
                    // and the name's standing unchanged.
                    val greetedPeer = spawnState.gatewayEndpoint
                        ?.let { canonicalGateway(it) ?: it }
                    if (GhostEntryGuard.greetingPeerVerdict(
                            avoidance, carrier.type, greetedPeer,
                        ) == GhostEntryGuard.GreetingPeerVerdict.REJECT_CONDEMNED_PEER
                    ) {
                        condemnedPeerRejections++
                        LivingLog.log(
                            "ENTRY",
                            "scan selected condemned peer, greeting rejected, rescanning same name",
                            mapOf(
                                "sni" to (sni ?: ""),
                                "carrier" to carrier.type,
                                "fingerprint" to (fingerprint?.type ?: ""),
                                "peer" to if (peer != null) "pinned" else "scan",
                                "rejections" to condemnedPeerRejections.toString(),
                                "rejectionBound" to GhostEntryGuard
                                    .MAX_CONDEMNED_PEER_REJECTIONS_PER_START.toString(),
                                "startSeq" to seq.toString(),
                                "attempt" to attempt.toString(),
                                "reason" to reason, "callerFn" to callerFn,
                            ),
                        )
                        if (!stopProcess(
                                "condemned peer greeting rejected: $reason",
                            )
                        ) {
                            return false
                        }
                        if (condemnedPeerRejections >=
                            GhostEntryGuard.MAX_CONDEMNED_PEER_REJECTIONS_PER_START
                        ) {
                            break
                        }
                        continue
                    }
                    if (!proc.isAlive || process !== proc) {
                        LivingLog.log(
                            "ENTRY", "aether died right after greeting, rotating",
                            mapOf(
                                "startSeq" to seq.toString(), "attempt" to attempt.toString(),
                                "spawnGen" to spawnState.gen.toString(),
                                "reason" to reason, "callerFn" to callerFn,
                            ),
                        )
                        if (!stopProcess("aether died after greeting: $reason")) {
                            return false
                        }
                        break
                    }
                    spawnState.greeted = true
                    runningSni = sni
                    runningFingerprint = fingerprint
                    runningCarrier = carrier
                    runningPinnedPeer = peer
                    runningFamily = family
                    // Saved only for the network this spawn ran on,
                    // and only the gateway this spawn selected (or
                    // the peer it was pinned to). If the network
                    // moved during the start, nothing is learned
                    // under either name from this tunnel.
                    if (startNetworkKey != null && networkKey == startNetworkKey) {
                        // RX gate: greeting holds the winner
                        // pending only. It commits after 4096
                        // received serving bytes, or is
                        // discarded with this spawn. The old
                        // learned winner stands until then.
                        synchronized(pendingLock) {
                            pendingWinner = PendingWinner(
                                workDir, startNetworkKey, fingerprint, sni,
                                spawnState.gatewayEndpoint ?: peer,
                                carrier, spawnState.gen, Engine.trafficDownTotalBytes,
                                family,
                            )
                        }
                        LivingLog.log(
                            "ENTRY", "winner pending received-bytes gate",
                            mapOf(
                                "sni" to (sni ?: ""),
                                "carrier" to carrier.type,
                                "family" to family.flag,
                                "fingerprint" to (fingerprint?.type ?: ""),
                                "rxGate" to RX_GATE_BYTES.toString(),
                                "spawnGen" to spawnState.gen.toString(),
                            ),
                        )
                    } else if (startNetworkKey != null) {
                        LivingLog.log("ENTRY", "network changed during aether start, winner not saved")
                    }
                    LivingLog.log(
                        "ENTRY",
                        "aether tunnel up",
                        mapOf(
                            "sni" to (sni ?: ""),
                            "carrier" to carrier.type,
                            "family" to family.flag,
                            "fingerprint" to (fingerprint?.type ?: ""),
                            "attemptMs" to (SystemClock.elapsedRealtime() - attemptStartedAt).toString(),
                            "totalMs" to (SystemClock.elapsedRealtime() - startStartedAt).toString(),
                            "startSeq" to seq.toString(), "attempt" to attempt.toString(),
                            "spawnGen" to spawnState.gen.toString(),
                            "reason" to reason, "callerFn" to callerFn,
                            "dataPlaneDrops" to spawnState.dataPlaneDrops.toString(),
                        ),
                    )
                    return true
                }
                LivingLog.log(
                    "ENTRY",
                    "aether attempt ended, rotating",
                    mapOf(
                        "sni" to (sni ?: ""),
                        "carrier" to carrier.type,
                        "family" to family.flag,
                        "fingerprint" to (fingerprint?.type ?: ""),
                        "attemptMs" to (SystemClock.elapsedRealtime() - attemptStartedAt).toString(),
                        "outcome" to end.name.lowercase(),
                        "startSeq" to seq.toString(), "attempt" to attempt.toString(),
                        "spawnGen" to spawnState.gen.toString(),
                        "reason" to reason, "callerFn" to callerFn,
                        "dataPlaneDrops" to spawnState.dataPlaneDrops.toString(),
                        "candidates" to spawnState.candidateCount.toString(),
                        "attemptPass" to pass.toString(),
                    ),
                )
                if (!stopProcess("aether attempt ended ${end.name.lowercase()}, rotating: $reason")) {
                    LivingLog.log(
                        "ENTRY", "aether rotation aborted, attempt process did not stop",
                        mapOf(
                            "startSeq" to seq.toString(), "attempt" to attempt.toString(),
                            "reason" to reason, "callerFn" to callerFn,
                        ),
                    )
                    return false
                }
                if (end == AttemptEnd.CANCELLED) {
                    LivingLog.log(
                        "ENTRY", "aether start cancelled",
                        mapOf(
                            "startSeq" to seq.toString(), "reason" to reason,
                            "callerFn" to callerFn, "attempt" to attempt.toString(),
                        ),
                    )
                    // Cleanup is done; only now restore the
                    // interrupt that ended the greeting wait.
                    if (spawnState.interrupted) Thread.currentThread().interrupt()
                    return false
                }
                if (spawnState.interrupted) {
                    // Interrupted while draining a dead spawn's
                    // output: cleanup above is done, restore the
                    // flag and end the start instead of rotating
                    // on a stop signal already received.
                    Thread.currentThread().interrupt()
                    return false
                }
                if (peer != null && peerQueue.isNotEmpty() &&
                    SystemClock.elapsedRealtime() < peerPhaseDeadlineMs
                ) {
                    // Gateway verdict, not a name verdict: the
                    // next proven peer, same combination, same
                    // bounded peer phase.
                    LivingLog.log(
                        "ENTRY", "proven peer did not greet, trying next proven peer",
                        mapOf(
                            "peerAttempt" to peerAttempt.toString(),
                            "peersLeft" to peerQueue.size.toString(),
                            "startSeq" to seq.toString(),
                            "attempt" to attempt.toString(), "reason" to reason,
                        ),
                    )
                    continue
                }
                if (peer != null && pinRetry) {
                    pinRetry = false
                    peerQueue.clear()
                    LivingLog.log(
                        "ENTRY", "pinned gateway did not greet, rescanning endpoint-less",
                        mapOf(
                            "peer" to "remembered", "startSeq" to seq.toString(),
                            "attempt" to attempt.toString(), "reason" to reason,
                        ),
                    )
                    continue
                }
                if (end == AttemptEnd.CONNECT_IP_400 && gatewayRetry) {
                    // The gateway refused through every one of
                    // the core's own connect-ip tries, not the
                    // name: same SNI and fingerprint,
                    // endpoint-less scan, never a name rotation
                    // for a gateway verdict.
                    gatewayRetry = false
                    LivingLog.log(
                        "ENTRY", "connect-ip 400, rescanning endpoint-less same name",
                        mapOf(
                            "sni" to (sni ?: ""), "startSeq" to seq.toString(),
                            "attempt" to attempt.toString(), "reason" to reason,
                        ),
                    )
                    continue
                }
                runCatching { stageListener?.invoke("Trying a different name") }
                break
              }
        }
        LivingLog.log(
            "ENTRY", "aether failed on every carrier, sni and fingerprint",
            mapOf(
                "startSeq" to seq.toString(), "attempts" to attempt.toString(),
                "reason" to reason, "callerFn" to callerFn,
                "totalMs" to (SystemClock.elapsedRealtime() - startStartedAt).toString(),
            ),
        )
        return false
    }

    /** How one greeting wait ended; every value but GREETING rotates to the next attempt. */
    private enum class AttemptEnd { GREETING, DIED, CANCELLED, BUDGET, DROPPED, REFUSED, NO_CANDIDATE, CONNECT_IP_400, SELECTED_DIAL_TIMEOUT }

    // ------------------------------------------------------------ per-network learning

    /**
     * The current network's key, set by the engine before a start (a
     * cellular operator name, a Wi-Fi name, or a bare transport word
     * when nothing finer is readable). The learned store is keyed by
     * it, so each network keeps the fingerprint and SNI that passed
     * on it, and only there.
     */
    @Volatile
    var networkKey: String? = null

    /**
     * Whether the current network is known MCI cellular, set by the
     * engine beside [networkKey] (the key itself is a hash and cannot
     * name the carrier). True fronts grok.com on h2 and www.chess.com
     * on h3, learned second, and removes chrome from the plan; false
     * keeps chatgpt.com first, the Irancell name. Wi-Fi and unknown
     * networks read false: the firewall base behind Wi-Fi cannot be
     * named from the transport, so the unknown road keeps the full
     * rotation with grok.com second rather than guessing MCI.
     */
    @Volatile
    var mciNetwork: Boolean = false

    /**
     * The upstream network the VPN service pinned with
     * setUnderlyingNetworks, published beside
     * Engine.upstreamCaps by WayOutVpnService
     * evaluateUpstream and cleared with the pin. Null in
     * proxy mode and whenever no pin stands. The route
     * gate reads only this network's routes while it
     * stands, because it is the only road the entry can
     * ride; see [routeGateScope]. The supervisor never
     * sets it: the service owns the pin, this is only
     * its published copy, the same seam shape as
     * [networkKey] and [mciNetwork].
     */
    @Volatile
    var pinnedUpstreamNetwork: Network? = null

    /** The fingerprint the running tunnel was established with. */
    @Volatile
    var runningFingerprint: AetherFingerprint? = null
        private set

    /** The carrier the running tunnel was established on. */
    @Volatile
    var runningCarrier: Carrier? = null
        private set

    /**
     * The --ip road the running tunnel was spawned on:
     * both for the standing MASQUE lead, the forced family
     * or WireGuard family otherwise. The ghost combination
     * names this road, never the gateway's own family.
     */
    @Volatile
    var runningFamily: IpFamily = IpFamily.BOTH
        private set

    private fun learnedFile(workDir: File) = File(workDir, "aether-networks.json")

    /**
     * One network's learned winner and its proven peer
     * list, newest first. Fingerprint and SNI are null on
     * WireGuard, which ran neither.
     */
    private class LearnedWinner(
        val fingerprint: AetherFingerprint?,
        val sni: String?,
        val peers: List<String>,
        val learnedAtMs: Long = 0L,
    )

    /**
     * One network's learned winners, carrier-separated. The
     * store's top-level fingerprint, sni and peers remain the
     * h2 winner, exactly the pre-h3 shape, so an old store
     * reads unchanged and a downgrade still finds its winner.
     * The h3 winner lives in its own "h3" object with its own
     * proven peers: a TCP-proven gateway is never pinned into
     * a UDP spawn. The WireGuard winner lives in its own
     * "wg" object, peers only, no fingerprint or SNI, and
     * "carrier" names the last RX-proven carrier, "wg"
     * included. MASQUE objects keep their exact old shape.
     */
    // Persistent ghost evidence per carrier is a bounded
    // GhostEntryGuard.MemoryEvidence record list, keyed by
    // name and peer with a null peer name-only: decaying
    // demotion only, never deletion of winner or peers.
    // It rides in the carrier object as "ghosts"; the old
    // single "ghost" object migrates into the list on read
    // and is dropped on the next write of that carrier.

    private class Learned(
        val h2: LearnedWinner?,
        val h3: LearnedWinner?,
        val lastCarrier: Carrier?,
        val ghostsH2: List<GhostEntryGuard.MemoryEvidence> = emptyList(),
        val ghostsH3: List<GhostEntryGuard.MemoryEvidence> = emptyList(),
        val wg: LearnedWinner? = null,
        val ghostsWg: List<GhostEntryGuard.MemoryEvidence> = emptyList(),
    ) {
        fun winnerFor(carrier: Carrier): LearnedWinner? = when (carrier) {
            Carrier.H2 -> h2
            Carrier.H3_STUN -> h3
            Carrier.WG -> wg
        }

        fun ghostsFor(carrier: Carrier): List<GhostEntryGuard.MemoryEvidence> =
            when (carrier) {
                Carrier.H2 -> ghostsH2
                Carrier.H3_STUN -> ghostsH3
                Carrier.WG -> ghostsWg
            }
    }

    /**
     * One carrier object's ghost records: the "ghosts"
     * list, plus the old single "ghost" object migrated
     * in beside it. A record's peer is absent or null for
     * name-only evidence; a present peer must canonicalize
     * to an endpoint this supervisor itself captures.
     * Counts are clamped to the evidence bound, duplicate
     * keys merge to the freshest, and the list is bounded
     * stalest-first, so a hand-edited or torn store can
     * neither grow nor demote without limit.
     */
    private fun parseGhostRecords(
        obj: org.json.JSONObject?,
        carrier: Carrier = Carrier.H2,
    ): List<GhostEntryGuard.MemoryEvidence> {
        if (obj == null) return emptyList()
        fun parseOne(ghost: org.json.JSONObject?): GhostEntryGuard.MemoryEvidence? {
            if (ghost == null) return null
            // Family defaults to both, the pre-forced road,
            // so every old record reads unchanged.
            val family = ghost.optString("family", "both")
                .takeIf { it == "both" || it == "v4" || it == "v6" }
                ?: return null
            // WireGuard records carry empty SNI and
            // fingerprint; MASQUE records must name a real
            // rotation name and shape, exactly as before.
            val sni: String
            val fingerprint: String
            if (carrier == Carrier.WG) {
                if (ghost.optString("sni").isNotEmpty() ||
                    ghost.optString("fingerprint").isNotEmpty()
                ) {
                    return null
                }
                sni = ""
                fingerprint = ""
            } else {
                sni = ghost.optString("sni").takeIf { it in SNIS } ?: return null
                fingerprint = ghost.optString("fingerprint")
                    .takeIf { AetherFingerprint.fromString(it) != null } ?: return null
            }
            val peer = if (ghost.isNull("peer")) {
                null
            } else {
                canonicalGateway(ghost.optString("peer")) ?: return null
            }
            val incidents = ghost.optInt("incidents", 0)
                .coerceIn(0, GhostEntryGuard.MAX_MEMORY_INCIDENTS)
            return GhostEntryGuard.MemoryEvidence(
                sni = sni,
                fingerprint = fingerprint,
                peer = peer,
                incidents = incidents,
                // Old stores counted only the exact
                // combination; that count is the name
                // floor until recurrence teaches more.
                nameIncidents = ghost.optInt("nameIncidents", incidents)
                    .coerceIn(0, GhostEntryGuard.MAX_MEMORY_INCIDENTS),
                lastGhostAtMs = ghost.optLong("lastGhostAtMs", 0L)
                    .coerceAtLeast(0L),
                family = family,
            )
        }
        val records = ArrayList<GhostEntryGuard.MemoryEvidence>()
        val array = obj.optJSONArray("ghosts")
        if (array != null) {
            for (i in 0 until minOf(array.length(), 256)) {
                parseOne(array.optJSONObject(i))?.let { records.add(it) }
            }
        }
        // Migration: the pre-list single record joins the
        // list under its exact key, freshest winning.
        parseOne(obj.optJSONObject("ghost"))?.let { records.add(it) }
        return GhostEntryGuard.MemoryEvidence.boundRecords(
            records, System.currentTimeMillis(),
        )
    }

    /** Ghost records as the carrier object's "ghosts" list. */
    private fun ghostRecordsJson(
        records: List<GhostEntryGuard.MemoryEvidence>,
    ): org.json.JSONArray {
        val array = org.json.JSONArray()
        for (record in records) {
            val obj = org.json.JSONObject()
                .put("sni", record.sni)
                .put("fingerprint", record.fingerprint)
                .put("incidents", record.incidents)
                .put("nameIncidents", record.nameIncidents)
                .put("lastGhostAtMs", record.lastGhostAtMs)
            // Absent peer is the name-only record. Absent
            // family is the both road, so MASQUE both
            // records keep their exact old shape; forced
            // and WireGuard records name their family.
            record.peer?.let { obj.put("peer", it) }
            if (record.family != "both") obj.put("family", record.family)
            array.put(obj)
        }
        return array
    }

    // Stored peers are canonical endpoint strings: plain
    // host:port for IPv4, [host]:port for IPv6, PattNG's
    // AetherEndpoint form. Read-back canonicalizes, so an old
    // IPv4 entry parses unchanged and no spelling of the same
    // IPv6 gateway can enter the list twice.

    /**
     * Corrupt learned store backup, capped and bounded: a
     * fresh name, at most the load cap copied, only the
     * newest few kept. Caller holds learnedLock.
     */
    private fun backupLearnedCorrupt(workDir: File, file: File) {
        var backup = File(workDir, "aether-networks.json.corrupt")
        var suffix = 1
        while (backup.exists()) {
            suffix++
            backup = File(workDir, "aether-networks.json.corrupt-$suffix")
        }
        if (StoredFileGuard.copyCapped(file, backup, MAX_LEARNED_FILE_BYTES)) {
            StoredFileGuard.pruneCorruptBackups(
                workDir, "aether-networks.json",
            )
        }
    }

    /** The learned winner for [key], or null when this network has none yet. */
    private fun learnedFor(workDir: File, key: String): Learned? =
        synchronized(learnedLock) { learnedForLocked(workDir, key) }

    private fun learnedForLocked(workDir: File, key: String): Learned? {
        val file = learnedFile(workDir)
        if (!file.exists()) return null
        if (file.length() > MAX_LEARNED_FILE_BYTES) {
            // Not a store this supervisor wrote: reset it the
            // same way as a corrupt one, never read it whole.
            backupLearnedCorrupt(workDir, file)
            runCatching { file.delete() }
            LivingLog.log("ENTRY", "learned network store oversized, backed up and reset")
            return null
        }
        // One capped read: the old road read the file twice,
        // once to prove it parsed and once to use it.
        val text = StoredFileGuard.readTextCapped(file, MAX_LEARNED_FILE_BYTES)
        val root = text?.let {
            runCatching { org.json.JSONObject(it) }.getOrNull()
        }
        if (root == null) {
            // Corrupt learned store (slice 3): back it up and
            // start fresh, never fail every future save on it.
            backupLearnedCorrupt(workDir, file)
            runCatching { file.delete() }
            LivingLog.log("ENTRY", "learned network store corrupt, backed up and reset")
            return null
        }
        return runCatching {
            val entry = root.optJSONObject(key) ?: return null
            // Proven peers, newest first. Only endpoint
            // shapes this supervisor itself captures may be
            // pinned with --peer. A pre-list store's single
            // gateway migrates to the head of the list.
            fun parsePeers(obj: org.json.JSONObject): List<String> {
                val peers = ArrayList<String>()
                val array = obj.optJSONArray("peers")
                if (array != null) {
                    // Iteration bounded too: a hostile array
                    // of invalid peers must not walk whole.
                    for (i in 0 until minOf(array.length(), 64)) {
                        val gateway = canonicalGateway(array.optString(i))
                        if (gateway != null && gateway !in peers) peers.add(gateway)
                        if (peers.size >= MAX_PROVEN_PEERS) break
                    }
                }
                canonicalGateway(obj.optString("gateway"))?.let { gateway ->
                    if (gateway !in peers) peers.add(0, gateway)
                }
                return peers.take(MAX_PROVEN_PEERS)
            }
            fun parseWinner(obj: org.json.JSONObject?): LearnedWinner? {
                if (obj == null) return null
                val fingerprint =
                    AetherFingerprint.fromString(obj.optString("fingerprint")) ?: return null
                return LearnedWinner(
                    fingerprint,
                    obj.optString("sni").takeIf { it in SNIS },
                    parsePeers(obj),
                    obj.optLong("learnedAtMs", 0L),
                )
            }
            // WireGuard winner: peers only. A ghost-only wg
            // object (records, no winner stamp) is not a
            // winner; a proven WG road with no captured
            // gateway still is, by its learned stamp.
            fun parseWgWinner(obj: org.json.JSONObject?): LearnedWinner? {
                if (obj == null) return null
                val peers = parsePeers(obj)
                if (peers.isEmpty() && !obj.has("learnedAtMs")) return null
                return LearnedWinner(
                    null, null, peers, obj.optLong("learnedAtMs", 0L),
                )
            }
            val h2 = parseWinner(entry)
            val h3 = parseWinner(entry.optJSONObject("h3"))
            val wg = parseWgWinner(entry.optJSONObject("wg"))
            val ghostsH2 = parseGhostRecords(entry, Carrier.H2)
            val ghostsH3 = parseGhostRecords(entry.optJSONObject("h3"), Carrier.H3_STUN)
            val ghostsWg = parseGhostRecords(entry.optJSONObject("wg"), Carrier.WG)
            // A ghost-only entry reads back whole: a network
            // whose first evidence is a ghost has no winner
            // yet, and dropping the entry here would forget
            // the demotion the record exists to teach.
            if (h2 == null && h3 == null && wg == null &&
                ghostsH2.isEmpty() && ghostsH3.isEmpty() && ghostsWg.isEmpty()
            ) {
                return null
            }
            Learned(
                h2, h3,
                Carrier.values().firstOrNull { it.type == entry.optString("carrier") },
                ghostsH2 = ghostsH2,
                ghostsH3 = ghostsH3,
                wg = wg,
                ghostsWg = ghostsWg,
            )
        }.getOrNull()
    }

    /**
     * Records the RX-proven winner on the network named
     * [key]: fingerprint, SNI and serving gateway for
     * MASQUE, gateway peers alone for WireGuard, whose
     * [fingerprint] and [sni] are null. [family] is the
     * road that proved, for ghost-record clearing only;
     * the winner objects keep their carrier shapes.
     */
    private fun saveLearned(
        workDir: File, key: String, fingerprint: AetherFingerprint?,
        sni: String?, gateway: String?, carrier: Carrier,
        family: IpFamily = IpFamily.BOTH,
    ) {
        synchronized(learnedLock) {
            saveLearnedLocked(workDir, key, fingerprint, sni, gateway, carrier, family)
        }
    }

    private fun saveLearnedLocked(
        workDir: File, key: String, fingerprint: AetherFingerprint?,
        sni: String?, gateway: String?, carrier: Carrier,
        family: IpFamily = IpFamily.BOTH,
    ) {
        // A MASQUE commit without its name or shape is a
        // caller bug; writing it would erase the winner.
        if (carrier != Carrier.WG && (fingerprint == null || sni == null)) return
        runCatching {
            val file = learnedFile(workDir)
            val root = if (file.exists()) {
                val parsed = StoredFileGuard.readTextCapped(
                    file, MAX_LEARNED_FILE_BYTES,
                )?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                if (parsed != null) {
                    parsed
                } else {
                    backupLearnedCorrupt(workDir, file)
                    LivingLog.log("ENTRY", "learned network store corrupt at save, backed up and reset")
                    org.json.JSONObject()
                }
            } else {
                org.json.JSONObject()
            }
            // Proven peer list for this carrier only: the
            // newly proven gateway takes the head, older
            // proven peers of the same carrier keep their
            // order behind it, bounded. A commit with no
            // captured gateway preserves the standing list.
            // The other carrier's winner and peers stand
            // untouched.
            val old = root.optJSONObject(key)
            val oldCarrierObj = when (carrier) {
                Carrier.H2 -> old
                Carrier.H3_STUN -> old?.optJSONObject("h3")
                Carrier.WG -> old?.optJSONObject("wg")
            }
            val peers = ArrayList<String>()
            gateway?.let { canonicalGateway(it) }?.let { peers.add(it) }
            val oldArray = oldCarrierObj?.optJSONArray("peers")
            if (oldArray != null) {
                for (i in 0 until minOf(oldArray.length(), 64)) {
                    val peer = canonicalGateway(oldArray.optString(i))
                    if (peer != null && peer !in peers) peers.add(peer)
                }
            }
            canonicalGateway(oldCarrierObj?.optString("gateway").orEmpty())?.let { peer ->
                if (peer !in peers) peers.add(peer)
            }
            val boundedPeers = peers.take(MAX_PROVEN_PEERS)
            // This save is an RX-proven commit: only the
            // matching ghost record clears with it
            // (GhostEntryGuard.clearedByRx), because only
            // this road just carried received bulk bytes.
            // A moved or unknown gateway credits no peer
            // record, and every other combination's
            // evidence rides preserved in the fresh winner
            // object; the other carrier is untouched below.
            val standingGhosts = GhostEntryGuard.clearedByRx(
                parseGhostRecords(oldCarrierObj, carrier),
                sni ?: "", fingerprint?.type ?: "",
                gateway?.let { canonicalGateway(it) },
                family.flag,
            )
            val winnerObj = org.json.JSONObject()
            if (carrier != Carrier.WG) {
                winnerObj.put("fingerprint", fingerprint!!.type)
                winnerObj.put("sni", sni!!)
            }
            winnerObj
                .put("learnedAtMs", System.currentTimeMillis())
                .put("peers", org.json.JSONArray(boundedPeers))
            if (standingGhosts.isNotEmpty()) {
                winnerObj.put("ghosts", ghostRecordsJson(standingGhosts))
            }
            if (boundedPeers.isNotEmpty()) winnerObj.put("gateway", boundedPeers.first())
            val entry = when (carrier) {
                Carrier.H2 -> {
                    // Top level stays the h2 winner, legacy
                    // shape; the standing h3 and wg winners
                    // ride along preserved.
                    old?.optJSONObject("h3")?.let { winnerObj.put("h3", it) }
                    old?.optJSONObject("wg")?.let { winnerObj.put("wg", it) }
                    winnerObj
                }
                Carrier.H3_STUN -> {
                    val preserved = old ?: org.json.JSONObject()
                    preserved.put("h3", winnerObj)
                    preserved
                }
                Carrier.WG -> {
                    val preserved = old ?: org.json.JSONObject()
                    preserved.put("wg", winnerObj)
                    preserved
                }
            }
            entry.put("carrier", carrier.type)
            entry.put("learnedAtMs", System.currentTimeMillis())
            root.put(key, entry)
            // Bounded store: at most 32 networks remembered, the
            // oldest learned entries pruned first, so a life of
            // Wi-Fi names cannot grow the file without limit.
            while (root.length() > MAX_LEARNED_NETWORKS) {
                var oldestKey: String? = null
                var oldestAt = Long.MAX_VALUE
                val keys = root.keys()
                while (keys.hasNext()) {
                    val candidate = keys.next()
                    if (candidate == key) continue
                    val at = root.optJSONObject(candidate)?.optLong("learnedAtMs", 0L) ?: 0L
                    if (at < oldestAt) {
                        oldestAt = at
                        oldestKey = candidate
                    }
                }
                val prune = oldestKey ?: break
                root.remove(prune)
            }
            // Atomic write (slice 3): temp file plus rename, so a
            // kill mid-save can never tear the learned store.
            val temp = File(
                workDir,
                "aether-networks.json.${Thread.currentThread().id}.tmp",
            )
            temp.writeText(root.toString())
            if (!temp.renameTo(file)) {
                temp.delete()
                LivingLog.log("ENTRY", "learned network save failed, previous store kept")
                return@runCatching
            }
            LivingLog.log(
                "ENTRY",
                "learned network winner",
                // The network key is a Wi-Fi name or carrier and
                // the gateway is an address: neither enters the
                // log verbatim, only that a gateway was learned.
                mapOf(
                    "fingerprint" to (fingerprint?.type ?: ""), "sni" to (sni ?: ""),
                    "carrier" to carrier.type, "family" to family.flag,
                    "gatewayLearned" to (!gateway.isNullOrEmpty()).toString(),
                    "provenPeers" to boundedPeers.size.toString(),
                ),
            )
        }
    }

    /**
     * Record one ghost incident against the learned store
     * as bounded, decaying evidence
     * (GhostEntryGuard.MemoryEvidence): peer demotion after
     * two separate incidents of the exact combination, name
     * demotion after two of the name on any peer. The
     * carrier's bounded record list keeps every exact
     * combination, a null peer recording name-only
     * evidence, so alternating ghosts demote instead of
     * forgetting each other. Never deletes the winner or
     * the peer; an RX-proven commit clears only the
     * matching record. Caller records once per incident
     * per combination (an already-condemned duplicate
     * records nothing), and only on a confirmed ghost
     * verdict: dead or unknown outside roads record
     * nothing.
     */
    fun noteGhostCombination(
        context: Context,
        combo: GhostEntryGuard.Combination,
    ) {
        synchronized(learnedLock) { noteGhostCombinationLocked(context, combo) }
    }

    private fun noteGhostCombinationLocked(
        context: Context,
        combo: GhostEntryGuard.Combination,
    ) {
        val key = networkKey ?: return
        // A scan ghost with no revealed gateway records
        // name-only evidence; an uncanonical peer string
        // teaches the name the same way, never a peer the
        // store could not pin or match again.
        val peer = combo.peer?.let { canonicalGateway(it) }
        val carrier = Carrier.values().firstOrNull { it.type == combo.carrier } ?: return
        if (combo.family != "both" && combo.family != "v4" &&
            combo.family != "v6"
        ) {
            return
        }
        // WireGuard ghosts name no SNI or fingerprint;
        // MASQUE ghosts must name a real rotation pair.
        if (carrier == Carrier.WG) {
            if (combo.sni.isNotEmpty() || combo.fingerprint.isNotEmpty()) return
        } else if (combo.sni !in SNIS ||
            AetherFingerprint.fromString(combo.fingerprint) == null
        ) {
            return
        }
        runCatching {
            val workDir = File(context.filesDir, "aether").apply { mkdirs() }
            val file = learnedFile(workDir)
            val root = if (file.exists()) {
                StoredFileGuard.readTextCapped(file, MAX_LEARNED_FILE_BYTES)
                    ?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                    ?: org.json.JSONObject().also {
                        backupLearnedCorrupt(workDir, file)
                    }
            } else {
                org.json.JSONObject()
            }
            val entry = root.optJSONObject(key) ?: org.json.JSONObject()
            val carrierObj = when (carrier) {
                Carrier.H2 -> entry
                Carrier.H3_STUN -> entry.optJSONObject("h3")
                    ?: org.json.JSONObject().also { entry.put("h3", it) }
                Carrier.WG -> entry.optJSONObject("wg")
                    ?: org.json.JSONObject().also { entry.put("wg", it) }
            }
            // Bounded evidence list: the old single record
            // migrates in on read, exact-combination and
            // name recurrence counted separately with decay
            // applied before the increment, capped. The
            // winner and peer list beside these records are
            // never touched, and a ghost-only entry stands
            // until a winner joins it.
            val nowMs = System.currentTimeMillis()
            val records = GhostEntryGuard.MemoryEvidence.recordGhost(
                parseGhostRecords(carrierObj, carrier),
                combo.copy(peer = peer),
                nowMs,
            )
            val evidence = GhostEntryGuard.memoryRecord(
                records, combo.sni, combo.fingerprint, peer, combo.family,
            )!!
            carrierObj.put("ghosts", ghostRecordsJson(records))
            carrierObj.remove("ghost")
            if (!entry.has("learnedAtMs")) {
                entry.put("learnedAtMs", nowMs)
            }
            root.put(key, entry)
            // Same network bound as the winner save: a ghost
            // record must not grow the store past it either.
            while (root.length() > MAX_LEARNED_NETWORKS) {
                var oldestKey: String? = null
                var oldestAt = Long.MAX_VALUE
                val keys = root.keys()
                while (keys.hasNext()) {
                    val candidate = keys.next()
                    if (candidate == key) continue
                    val at = root.optJSONObject(candidate)
                        ?.optLong("learnedAtMs", 0L) ?: 0L
                    if (at < oldestAt) {
                        oldestAt = at
                        oldestKey = candidate
                    }
                }
                val prune = oldestKey ?: break
                root.remove(prune)
            }
            val temp = File(
                workDir,
                "aether-networks.json.${Thread.currentThread().id}.tmp",
            )
            temp.writeText(root.toString())
            if (!temp.renameTo(file)) {
                temp.delete()
                LivingLog.log("ENTRY", "ghost record save failed, previous store kept")
                return@runCatching
            }
            LivingLog.log(
                "ENTRY", "ghost combination recorded",
                mapOf(
                    "carrier" to carrier.type, "family" to combo.family,
                    "sni" to combo.sni,
                    "fingerprint" to combo.fingerprint,
                    "peer" to if (peer != null) "known" else "name-only",
                    "incidents" to evidence.incidents.toString(),
                    "nameIncidents" to evidence.nameIncidents.toString(),
                    "ghostRecords" to records.size.toString(),
                    "peerDemoted" to evidence.peerDemoted(nowMs).toString(),
                    "nameDemoted" to evidence.nameDemoted(nowMs).toString(),
                ),
            )
        }
    }

    // ------------------------------------------------- spawn and greeting
    // One spawn owns its reader, stage evidence and gateway. Lines from
    // a replaced spawn never write the standing spawn's state. The
    // greeting check proves our process answers SOCKS; bulk proof is
    // a separate, later gate.

    private fun spawn(
        context: Context,
        binary: File,
        workDir: File,
        sni: String?,
        fingerprint: AetherFingerprint?,
        peer: String? = null,
        spawnNetworkKey: String? = null,
        carrier: Carrier = Carrier.H2,
        seq: Int = 0,
        attempt: Int = 0,
        reason: String = "unspecified",
        callerFn: String = "unknown",
        avoidance: GhostEntryGuard.Avoidance = GhostEntryGuard.Avoidance.EMPTY,
        scanMode: String = "balanced",
        reconnectFlag: String = "--quick-reconnect",
        family: IpFamily = IpFamily.BOTH,
    ): Pair<Process, SpawnState>? {
        // MASQUE without its name or shape, or WireGuard
        // asked for the both road it never runs, is a plan
        // bug: refuse the spawn instead of inventing flags.
        if (carrier != Carrier.WG && (sni == null || fingerprint == null)) {
            LivingLog.log(
                "ENTRY", "aether spawn refused, MASQUE plan without sni or fingerprint",
                mapOf("carrier" to carrier.type, "family" to family.flag),
            )
            return null
        }
        val effectiveFamily = if (carrier == Carrier.WG && family == IpFamily.BOTH) {
            IpFamily.V6
        } else {
            family
        }
        var spawnedProc: Process? = null
        var spawnedState: SpawnState? = null
        return try {
            val builder = ProcessBuilder(
                buildList {
                    add(binary.absolutePath)
                    // The command is PattNG's own session command for
                    // this profile shape, in its buildArguments order:
                    // bind, protocol, scan, ip, masque-sni, h2, the
                    // fingerprint arguments, quick-reconnect, log level.
                    // Two parts of it are load-bearing and were missing
                    // or wrong here until 2026-12-10:
                    //
                    // --ip both: PattNG always passes the profile's IP
                    // version; without it the core scans IPv4 only. On
                    // IR-MCI the IPv4 road to Cloudflare is filtered:
                    // the 09:28 log walks eight remembered gateways at
                    // 5 s each, none answers, then scans ip=ipv4 for
                    // 80 s and finds nothing, while PattNG on the same
                    // network, passing both, connects at once over the
                    // family that answers.
                    //
                    // No --fragment: the user's working PattNG profile
                    // leaves fragmentation off, so its command sends
                    // the ClientHello whole. WayOut passed the flag
                    // unconditionally from build abe304d5 on a judgment
                    // call; that call is reversed, the profile rules.
                    if (carrier == Carrier.WG) {
                        // WireGuard, exact and bare: protocol
                        // wg, ironclad scan, the forced family,
                        // and nothing else. No MASQUE SNI, no
                        // fingerprint, no opener, no noize:
                        // those shape a ClientHello this road
                        // never sends. No explicit gateway
                        // list either; a remembered peer, when
                        // one rides below, is the only endpoint
                        // named, exactly as on MASQUE.
                        addAll(
                            listOf(
                                "--bind", "127.0.0.1:$PORT",
                                "--protocol", "wg",
                                "--scan", "ironclad",
                                "--ip", effectiveFamily.flag,
                            ),
                        )
                    } else {
                        addAll(
                            listOf(
                                "--bind", "127.0.0.1:$PORT",
                                "--protocol", "masque",
                                "--scan", scanMode,
                                "--ip", effectiveFamily.flag,
                                "--masque-sni", sni!!,
                            ),
                        )
                        // Carrier, PattNG's exact shape: h2 is
                        // the explicit flag; h3 is its
                        // absence, with --opener auto after
                        // the fingerprint arguments below
                        // (Arman's order 2026-12-31, widening
                        // post 266's stun-only prescription:
                        // auto keeps STUN and adds the QUIC
                        // v2 bait candidate, then bait
                        // without STUN; quic-v2 alone would
                        // drop STUN and is never used).
                        // --ip both stays on the
                        // standing lead on both carriers, one
                        // variable changed at a time; post 266
                        // proves IPv4 and both includes it.
                        // Forced v4 and v6 change only --ip.
                        if (carrier == Carrier.H2) add("--h2")
                        // The attempt's ClientHello shape:
                        // PattNG's fingerprint arguments, in
                        // its MASQUE section, shaping the
                        // MASQUE handshakes and the WARP API
                        // calls alike.
                        addAll(fingerprint!!.arguments)
                        if (carrier == Carrier.H3_STUN) {
                            addAll(listOf("--opener", "auto"))
                        }
                    }
                    // PattNG's endpoint, in its buildArguments place:
                    // after the fingerprint arguments, before
                    // quick-reconnect. Named, the core skips the scan
                    // and connects straight to the remembered gateway.
                    if (peer != null) addAll(listOf("--peer", peer))
                    addAll(listOf(reconnectFlag, "--log-level", "info"))
                },
            )
            builder.directory(workDir)
            builder.redirectErrorStream(true)
            val env = builder.environment()
            env["AETHER_CONFIG"] = File(workDir, "aether.toml").absolutePath
            env["AETHER_MASQUE_CONFIG"] = File(workDir, "aether-masque.toml").absolutePath
            env["AETHER_WG_CONFIG"] = File(workDir, "aether-wg.toml").absolutePath
            env["HOME"] = workDir.absolutePath
            env["TMPDIR"] = context.cacheDir.absolutePath
            env["WAYOUT_AETHER_OWNER"] = android.os.Process.myPid().toString()
            LivingLog.log(
                "ENTRY", "aether spawn",
                mapOf(
                    "sni" to if (carrier == Carrier.WG) "" else (sni ?: ""),
                    "carrier" to carrier.type,
                    "family" to effectiveFamily.flag,
                    "fingerprint" to if (carrier == Carrier.WG) {
                        ""
                    } else {
                        fingerprint?.name ?: ""
                    },
                    "peer" to if (peer != null) "remembered" else "scan",
                    "args" to if (carrier == Carrier.WG) {
                        "bind,wg,scan-ironclad,ip-${effectiveFamily.flag}," +
                            reconnectFlag.removePrefix("--")
                    } else {
                        "bind,masque,scan-$scanMode,ip-${effectiveFamily.flag},masque-sni," +
                            (if (carrier == Carrier.H2) "h2," else "") +
                            "fingerprint," +
                            (if (carrier == Carrier.H3_STUN) "opener-auto," else "") +
                            reconnectFlag.removePrefix("--")
                    },
                    "startSeq" to seq.toString(), "attempt" to attempt.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            val proc = builder.start()
            spawnedProc = proc
            val state = SpawnState(
                spawnGen.incrementAndGet(), spawnNetworkKey, carrier,
                avoidance = avoidance,
                sni = if (carrier == Carrier.WG) null else sni,
                fingerprint = if (carrier == Carrier.WG) null else fingerprint,
                pinnedPeer = peer,
                family = effectiveFamily,
            )
            spawnedState = state
            LivingLog.log(
                "ENTRY", "aether spawned",
                mapOf(
                    "alive" to proc.isAlive.toString(),
                    "startSeq" to seq.toString(), "attempt" to attempt.toString(),
                    "spawnGen" to state.gen.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            // Published before the reader starts, so its first
            // lines already belong to the current spawn.
            process = proc
            currentSpawn = state
            intentionalStop = false
            Thread({
                // The reader drains to end of stream no matter
                // what: a line handler failure, a stale spawn, a
                // stopped session, none of them may stop the
                // draining and leave the core blocked on a full
                // pipe. Stale lines are read and discarded; only
                // the current spawn's lines mutate state, log, or
                // narrate a stage.
                runCatching {
                    // One line is capped: a core printing without
                    // a newline must not grow a string without
                    // bound in this reader. The rest of an
                    // overlong line is discarded to its newline
                    // and the truncation is named in the line
                    // that reaches the log.
                    val reader = proc.inputStream.bufferedReader()
                    while (true) {
                        val line = readCappedLine(reader) ?: break
                        runCatching {
                            if (!isCurrentSpawn(state, proc)) return@runCatching
                            state.sawOutput = true
                            val lower = line.lowercase()
                            if (line.contains("address already in use", ignoreCase = true)) {
                                state.bindFailed = true
                            }
                            // Android linker aborts, verbatim shapes:
                            // the executable or one of its libraries
                            // cannot load, so the core never ran.
                            if (line.contains("CANNOT LINK EXECUTABLE") ||
                                line.contains("cannot locate symbol", ignoreCase = true) ||
                                line.contains("dlopen failed", ignoreCase = true) ||
                                line.contains("has text relocations", ignoreCase = true) ||
                                (line.contains("linker", ignoreCase = true) &&
                                    (line.contains("failed", ignoreCase = true) ||
                                        line.contains("abort", ignoreCase = true)))
                            ) {
                                state.linkerFailed = true
                            }
                            gatewayReg.find(line)?.let { match ->
                                endpointOf(match.groupValues[1])?.let { endpoint ->
                                    val previousPeer = state.gatewayEndpoint
                                    val newPeer = endpoint.toString()
                                    state.gatewayEndpoint = newPeer
                                    lastGatewayEndpoint = newPeer
                                    lastGatewayHost = endpoint.host
                                    // A named gateway is positive
                                    // evidence on every road: the
                                    // silent-attempt cuts must not
                                    // kill a spawn that already
                                    // selected its endpoint.
                                    if (state.candidateCount == 0) {
                                        state.candidateCount++
                                        state.firstCandidateAtMs =
                                            SystemClock.elapsedRealtime()
                                    }
                                    // Core moved onto a peer this
                                    // incident condemned, after
                                    // greeting and before RX
                                    // proof: the same rejection
                                    // as at greeting, signalled
                                    // once per spawn. The name is
                                    // not condemned and no ghost
                                    // is recorded; the engine
                                    // restarts under the same
                                    // avoidance. Before greeting
                                    // the greeting rejection
                                    // judges it instead.
                                    if (state.greeted &&
                                        !state.condemnedMoveSignalled &&
                                        GhostEntryGuard.movedToCondemnedPeer(
                                            state.avoidance, state.carrier.type,
                                            previousPeer, newPeer, state.rxProved,
                                        )
                                    ) {
                                        state.condemnedMoveSignalled = true
                                        LivingLog.log(
                                            "ENTRY",
                                            "core moved to condemned peer before proof, signalling rejection",
                                            mapOf(
                                                "carrier" to state.carrier.type,
                                                "family" to state.family.flag,
                                                "sni" to (state.sni ?: "none"),
                                                "spawnGen" to state.gen.toString(),
                                            ),
                                        )
                                        val combo = GhostEntryGuard.Combination(
                                            carrier = state.carrier.type,
                                            sni = state.sni ?: "",
                                            fingerprint = state.fingerprint?.type ?: "",
                                            peer = newPeer,
                                            pinnedPeer = false,
                                            family = state.family.flag,
                                        )
                                        runCatching {
                                            condemnedPeerMoveListener?.invoke(combo)
                                        }
                                    }
                                }
                            }
                            // The core's own verdict that this
                            // ClientHello's traffic is being dropped
                            // while its control plane answers: the
                            // rotation's early evidence, counted on
                            // this spawn alone.
                            if (line.contains("data-plane validation timed out")) {
                                state.dataPlaneDrops++
                            }
                            // Smart rotation evidence (see
                            // NO_CANDIDATE_QUICK_MS): the scan
                            // line starts the evidence clock,
                            // candidate-ok pings are the hello
                            // passing, and Aether's own no-gateway
                            // verdict ends the attempt at once
                            // instead of rescanning the same
                            // refused name inside one process.
                            // The scan clock is MASQUE's
                            // candidate window. WireGuard has
                            // no candidate-ping evidence, so
                            // its scan line must not switch
                            // off the no-evidence bound.
                            if (state.carrier != Carrier.WG &&
                                line.contains("scan mode=")
                            ) {
                                if (state.scanStartedAtMs == 0L) {
                                    state.scanStartedAtMs = SystemClock.elapsedRealtime()
                                }
                            }
                            // Positive evidence: MASQUE
                            // candidate pings, or a WireGuard
                            // handshake actually moving. A
                            // failed or timed-out handshake is
                            // not progress and earns nothing.
                            val wireGuardProgress = state.carrier == Carrier.WG &&
                                lower.contains("handshake") &&
                                !lower.contains("fail") &&
                                !lower.contains("timeout") &&
                                !lower.contains("timed out")
                            if (line.contains("candidate ok") || wireGuardProgress) {
                                state.candidateCount++
                                if (state.firstCandidateAtMs == 0L) {
                                    state.firstCandidateAtMs = SystemClock.elapsedRealtime()
                                }
                            }
                            if (line.contains("connecting tcp to") &&
                                state.selectedDialStartedAtMs == 0L
                            ) {
                                state.selectedDialStartedAtMs =
                                    SystemClock.elapsedRealtime()
                            }
                            if (line.contains("tls established")) {
                                state.tlsEstablished = true
                                state.selectedDialStartedAtMs = 0L
                            }
                            if ((lower.contains("no usable") &&
                                    (lower.contains("gateway") ||
                                        lower.contains("endpoint"))) ||
                                line.contains("scan deadline reached")
                            ) {
                                state.noGatewayVerdict = true
                            }
                            if (lower.contains("failed before validation")) {
                                state.tunnelEndedBeforeValidation++
                            }
                            // 400 counting is h2-only
                            // (masque_h2.rs); an h3 attempt
                            // never ends on it.
                            if (state.carrier == Carrier.H2 &&
                                line.contains("connect-ip status: 400")
                            ) {
                                state.connectIp400Count++
                            }
                            if (line.contains("connect-ip status: 200")) {
                                state.connectIp400Count = 0
                            }
                            // The core's own tunnel-death lines
                            // (2026-12-16 log: PING unanswered,
                            // then MASQUE tunnel ended on h2
                            // keepalive timeout, process alive
                            // and reconnecting internally). No
                            // process death fires for this, so
                            // the batch reads it here.
                            if (line.contains("no PING response from edge") ||
                                line.contains("MASQUE tunnel ended") ||
                                line.contains("h2 keepalive timeout") ||
                                lower.contains("wireguard tunnel ended") ||
                                lower.contains("wg tunnel ended")
                            ) {
                                state.tunnelDeathCount++
                            }
                            if (line.contains("tunnel validated") ||
                                (state.carrier == Carrier.WG &&
                                    lower.contains("handshake") &&
                                    (lower.contains("completed") ||
                                        lower.contains("complete")))
                            ) {
                                state.tunnelValidatedCount++
                            }
                            exitlocReg.find(line)?.let {
                                state.entryRttMs = it.groupValues[1].toLong()
                            }
                            // Never verbatim: Aether lines carry
                            // gateway addresses and can carry
                            // identity paths and tokens. Redacted
                            // and capped before the living log,
                            // the same rule CoreManager applies
                            // to core tails.
                            LivingLog.log(
                                "ENTRY", "aether: " + LivingLog.redact(line.take(1_024)),
                                mapOf(
                                    "spawnGen" to state.gen.toString(),
                                    "dataPlaneDrops" to state.dataPlaneDrops.toString(),
                                ),
                            )
                            val stage = stageOf(line)
                            if (stage != null && stage != state.stage && isCurrentSpawn(state, proc)) {
                                state.stage = stage
                                runCatching { stageListener?.invoke(stage) }
                            }
                        }
                    }
                }
                state.outputEnded = true
                // Output ended: the entry died (C1) only when this
                // spawn is still the latest, no start or rotation
                // owns the lifecycle, no newer start has begun, and
                // nobody stopped it. A death mid-recovery or
                // mid-rotation is the start loop's own attempt
                // ending, never a second recovery trigger.
                if (isCurrentSpawn(state, proc) &&
                    !startInProgress && !proc.isAlive && !intentionalStop &&
                    startSeq.get() == currentStartSeq && !cancelRequestedFor(currentStartSeq)
                ) {
                    LivingLog.log(
                        "ENTRY", "aether process died on its own",
                        mapOf(
                            "spawnGen" to state.gen.toString(),
                            "startSeq" to currentStartSeq.toString(),
                            "dataPlaneDrops" to state.dataPlaneDrops.toString(),
                        ),
                    )
                    runCatching { deathListener?.invoke() }
                }
            }, "aether-output").apply { isDaemon = true }.start()
            proc to state
        } catch (e: Throwable) {
            // A failure after builder.start() (reader thread,
            // logging) must not leak a running Aether nobody
            // holds: kill it and unpublish it before returning.
            spawnedProc?.let { proc ->
                if (process === proc) process = null
                if (currentSpawn === spawnedState) currentSpawn = null
                runCatching { proc.destroy() }
                if (!waitForExit(proc, 2_000L) { }) {
                    runCatching { proc.destroyForcibly() }
                    waitForExit(proc, 2_000L) { }
                }
                LivingLog.log(
                    "ENTRY", "aether spawn failure cleaned up its process",
                    mapOf("aliveAfter" to proc.isAlive.toString()),
                )
            }
            LivingLog.log(
                "ENTRY", "aether spawn failed",
                mapOf(
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                    "startSeq" to seq.toString(), "attempt" to attempt.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            null
        }
    }

    /** One output line, capped at 4096 chars, the rest of the line discarded. Null at end of stream. */
    private fun readCappedLine(reader: java.io.BufferedReader): String? {
        val builder = StringBuilder()
        var truncated = false
        while (true) {
            val c = reader.read()
            if (c < 0) {
                return if (builder.isEmpty() && !truncated) null else builder.toString()
            }
            if (c == '\n'.code) {
                if (truncated) builder.append("...[line truncated]")
                return builder.toString().trimEnd('\r')
            }
            if (builder.length < 4_096) {
                builder.append(c.toChar())
            } else {
                truncated = true
            }
        }
    }

    /**
     * PattNG's readiness rule: hold one probe connection and wait for the
     * greeting on that same connection. A listener bound before its tunnel
     * is up accepts into its backlog and says nothing, so reconnecting in a
     * loop would only queue dead probes.
     *
     * The wait itself has no failure deadline, the way PattNG repeats its
     * 30 s warm-up rounds for as long as its core runs. It ends early only
     * for the rotation: when the core has twice reported this hello's data
     * plane being dropped (DROPPED), or when the attempt budget runs out
     * (BUDGET), the caller rotates to the next fingerprint instead of
     * letting one refused shape hunt forever, which is what a network
     * that filters by ClientHello otherwise gets (the 2026-12-10 01:36
     * log: five minutes inside one process, every gateway dropping the
     * same hello's traffic). The budget is a rotation trigger, never a
     * failure verdict: the start fails only when every SNI and
     * fingerprint combination has had its attempt.
     */
    private fun awaitGreeting(
        proc: Process,
        state: SpawnState,
        port: Int,
        seq: Int,
        budgetMs: Long = ATTEMPT_BUDGET_MS,
        noCandidateMs: Long = NO_CANDIDATE_QUICK_MS,
        noEvidenceMs: Long = NO_EVIDENCE_QUICK_MS,
        dropThreshold: Int = DROP_ROTATE_THRESHOLD,
        pass: Int = 0,
    ): AttemptEnd {
        // Monotonic deadline (slice 3): a wall-clock jump must
        // not stretch or shrink an attempt budget. Every socket
        // operation is capped at what remains of the budget, so
        // the rotation bound is real: no connect, read or sleep
        // inside the wait can carry the attempt past it by more
        // than the scheduling instant after the last check.
        val attemptStartedAt = SystemClock.elapsedRealtime()
        fun remainingMs(): Long = budgetMs - (SystemClock.elapsedRealtime() - attemptStartedAt)
        var socket: Socket? = null
        // Greeting state: 0 expects the version byte, 1 expects
        // the method byte. A read timeout keeps the state, so a
        // method byte arriving after the timeout is read as the
        // method, never as a fresh version byte; an unexpected
        // byte closes the probe and reconnects instead of
        // desyncing the stream one byte at a time.
        var greetingStage = 0
        fun dropProbe() {
            runCatching { socket?.close() }
            socket = null
            greetingStage = 0
        }
        try {
            while (true) {
                if (cancelRequestedFor(seq)) return AttemptEnd.CANCELLED
                if (!proc.isAlive) return AttemptEnd.DIED
                if (state.dataPlaneDrops >= dropThreshold) return AttemptEnd.DROPPED
                // Aether's own verdicts end the attempt now:
                // no usable gateway, or its tunnel failing
                // before validation twice under the same hello.
                // Left alone the core rescans and reconnects
                // with the same refused name indefinitely.
                if (state.noGatewayVerdict) return AttemptEnd.REFUSED
                if (state.connectIp400Count >= CONNECT_IP_TRIES) return AttemptEnd.CONNECT_IP_400
                if (state.tunnelEndedBeforeValidation >= 2) return AttemptEnd.REFUSED
                val nowMs = SystemClock.elapsedRealtime()
                if (EntrySpawnPolicy.selectedDialExpired(
                        state.selectedDialStartedAtMs,
                        state.tlsEstablished, nowMs, pass,
                    )
                ) {
                    return AttemptEnd.SELECTED_DIAL_TIMEOUT
                }
                if (state.scanStartedAtMs != 0L && state.candidateCount == 0 &&
                    !state.tlsEstablished &&
                    nowMs - state.scanStartedAtMs >= noCandidateMs
                ) {
                    return AttemptEnd.NO_CANDIDATE
                }
                // The no-evidence clock governs only an
                // attempt whose scan has not started (cached
                // gateway verification, identity retry). Once
                // the scan line prints, the silent-scan clock
                // above owns the attempt from that line, so
                // seconds spent verifying a dead cached
                // gateway never eat the scan's evidence
                // window (2026-12-16 log: 5 s verify, then
                // the scan line, then the full 12 s window).
                if (state.scanStartedAtMs == 0L &&
                    state.candidateCount == 0 && !state.tlsEstablished &&
                    nowMs - attemptStartedAt >= noEvidenceMs
                ) {
                    return AttemptEnd.NO_CANDIDATE
                }
                if (remainingMs() <= 0) return AttemptEnd.BUDGET
                if (socket == null) {
                    socket = Socket()
                    try {
                        socket!!.connect(
                            InetSocketAddress("127.0.0.1", port),
                            minOf(2_000L, remainingMs()).coerceAtLeast(1L).toInt(),
                        )
                        if (socket!!.localSocketAddress == socket!!.remoteSocketAddress) {
                            // Self-connect, PattNG SocksAnswers:
                            // our own greeting read back is not
                            // a listener answering.
                            dropProbe()
                            if (!sleepOrInterrupt(state, minOf(300L, remainingMs()).coerceAtLeast(1L))) {
                                return AttemptEnd.CANCELLED
                            }
                            continue
                        }
                        socket!!.soTimeout = minOf(500L, remainingMs()).coerceAtLeast(1L).toInt()
                        socket!!.getOutputStream().write(SOCKS_GREETING)
                        socket!!.getOutputStream().flush()
                        greetingStage = 0
                    } catch (e: InterruptedException) {
                        state.interrupted = true
                        return AttemptEnd.CANCELLED
                    } catch (e: Exception) {
                        dropProbe()
                        if (remainingMs() <= 0) return AttemptEnd.BUDGET
                        if (!sleepOrInterrupt(state, minOf(500L, remainingMs()).coerceAtLeast(1L))) {
                            return AttemptEnd.CANCELLED
                        }
                        continue
                    }
                }
                try {
                    socket!!.soTimeout = minOf(500L, remainingMs()).coerceAtLeast(1L).toInt()
                    val byte = socket!!.getInputStream().read()
                    if (byte < 0) {
                        dropProbe()
                        continue
                    }
                    if (greetingStage == 0) {
                        if (byte != 0x05) {
                            // Not a SOCKS greeting at all: this
                            // listener is not answering as one.
                            dropProbe()
                            if (!sleepOrInterrupt(state, minOf(300L, remainingMs()).coerceAtLeast(1L))) {
                                return AttemptEnd.CANCELLED
                            }
                            continue
                        }
                        greetingStage = 1
                        continue
                    }
                    // Method byte.
                    if (byte != 0x00) return AttemptEnd.DIED
                    // The greeting counts only from our own
                    // still-living process, and only with
                    // identity evidence: this spawn has printed
                    // and has not reported a bind failure. A
                    // SOCKS greeting itself carries no identity,
                    // so a foreign listener that took the port
                    // in the race after portFree could otherwise
                    // answer for a tunnel that is not ours while
                    // our process hunts on. Without evidence
                    // yet, drop the probe and ask again inside
                    // the attempt budget. Named limit: a foreign
                    // listener plus our process printing
                    // normally and never binding cannot be told
                    // apart by greeting alone; the bind-failure
                    // line and the process-death check are the
                    // evidence available, and both are required
                    // here.
                    if (state.bindFailed) return AttemptEnd.DIED
                    if (!state.sawOutput) {
                        dropProbe()
                        if (!sleepOrInterrupt(state, minOf(250L, remainingMs()).coerceAtLeast(1L))) {
                            return AttemptEnd.CANCELLED
                        }
                        continue
                    }
                    return if (proc.isAlive && process === proc) {
                        AttemptEnd.GREETING
                    } else {
                        AttemptEnd.DIED
                    }
                } catch (e: java.net.SocketTimeoutException) {
                    // The listener is holding the probe until the
                    // tunnel is up. Keep waiting on it, greeting
                    // stage preserved. At the budget the loop
                    // head returns BUDGET.
                    if (remainingMs() <= 0) return AttemptEnd.BUDGET
                } catch (e: Exception) {
                    // The listener went away under the probe (the
                    // core exited or reset the connection). Drop
                    // the probe and let the loop notice the dead
                    // process; never throw out of here.
                    dropProbe()
                    if (!proc.isAlive) return AttemptEnd.DIED
                    if (remainingMs() <= 0) return AttemptEnd.BUDGET
                    if (!sleepOrInterrupt(state, minOf(300L, remainingMs()).coerceAtLeast(1L))) {
                        return AttemptEnd.CANCELLED
                    }
                }
            }
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * Sleeps, or records the interrupt on [state] and returns
     * false. The flag itself is restored by the caller only after
     * cleanup, so the shutdown signal ends the wait without
     * aborting the kill that follows it.
     */
    private fun sleepOrInterrupt(state: SpawnState, ms: Long): Boolean =
        try {
            Thread.sleep(ms)
            true
        } catch (e: InterruptedException) {
            state.interrupted = true
            false
        }

    /**
     * A user stop: cancel any start in progress, then kill the process.
     * The cancel flag is set before the lock is taken, so a start
     * holding the lock aborts its greeting wait within one read cycle
     * and frees the lock; the kill itself is serialized behind it.
     */
    /**
     * Stop contract: generation-scoped. A stop cancels starts begun up
     * to its call and kills the process only if no newer start owns
     * the entry; a stop aimed at an old session defers behind a newer
     * start and is spent if that start takes ownership. Cleanup never
     * waits unbounded and never kills a newer session's entry.
     */
    /**
     * Cancel the in-flight entry start without taking the
     * lifecycle lock or killing anything: generation-scoped
     * cancel only, the same flag stop() sets first. User
     * shutdown calls this before waiting on the rebuild
     * lock, so recovery releases that lock instead of
     * verifying remembered gateways behind a stop the user
     * already pressed (2026-12-24 log, about 16 s to OFF).
     * The later stop() still owns the kill and its newer
     * session guards.
     */
    fun cancelInFlightStart(reason: String = "unspecified") {
        val target = startSeq.get()
        if (target == 0 || !startInProgress) return
        cancelUpTo.accumulateAndGet(target) { a, b -> maxOf(a, b) }
        LivingLog.log(
            "ENTRY", "aether in-flight start cancelled before rebuild lock wait",
            mapOf(
                "reason" to reason,
                "startSeq" to target.toString(),
                "callerFn" to LivingLog.callerName(1),
            ),
        )
    }

    fun stop(reason: String = "unspecified") {
        val callerFn = LivingLog.callerName(1)
        LivingLog.log(
            "ENTRY", "aether stop requested",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "running" to isRunning().toString(),
                "startSeq" to startSeq.get().toString(),
                "spawnGen" to spawnGen.get().toString(),
                "startInProgress" to startInProgress.toString(),
            ),
        )
        // Cancel the starts begun up to now, and only those.
        val target = startSeq.get()
        cancelUpTo.accumulateAndGet(target) { a, b -> maxOf(a, b) }
        lifecycleLock.lock()
        try {
            if (startSeq.get() != target) {
                val newest = startSeq.get()
                val newerInFlight = synchronized(ownershipLock) { startsInFlight > 0 }
                val newerOwns = lastStartSucceededSeq == newest &&
                    currentStartSeq == newest && isRunning()
                if (newerOwns) {
                    // A newer start succeeded and owns the entry:
                    // it is a new session's process, not this
                    // stop's to kill, and its death must not be
                    // muted either (slice 3).
                    LivingLog.log(
                        "ENTRY", "stale aether stop ignored, newer start owns the entry",
                        mapOf(
                            "reason" to reason, "callerFn" to callerFn,
                            "targetSeq" to target.toString(),
                            "startSeq" to newest.toString(),
                        ),
                    )
                    return
                }
                if (newerInFlight) {
                    // The newer start is queued or running and
                    // may yet own the entry, or may die queued
                    // and leave the old process ownerless. Defer
                    // this stop to its ending instead of
                    // dropping it.
                    synchronized(ownershipLock) {
                        deferredStopTarget = target
                        deferredStopForSeq = newest
                    }
                    LivingLog.log(
                        "ENTRY", "stale aether stop deferred behind newer start",
                        mapOf(
                            "reason" to reason, "callerFn" to callerFn,
                            "targetSeq" to target.toString(),
                            "startSeq" to newest.toString(),
                        ),
                    )
                    return
                }
                // The newer start already ended without owning
                // the entry: whatever process remains is the
                // one this stop was aimed at, ownerless. Kill
                // it below instead of ignoring the stop.
                LivingLog.log(
                    "ENTRY", "stale aether stop proceeding, newer start never owned the entry",
                    mapOf(
                        "reason" to reason, "callerFn" to callerFn,
                        "targetSeq" to target.toString(),
                        "startSeq" to newest.toString(),
                    ),
                )
            }
            intentionalStop = true
            stopProcess(reason, callerFn)
        } finally {
            lifecycleLock.unlock()
        }
    }

    /**
     * True when nothing listens on the entry port. A bind probe
     * with a short wait for a just-reaped orphan to release the
     * port; the probe socket closes before the spawn binds.
     */
    private fun portFree(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        while (true) {
            val free = runCatching {
                java.net.ServerSocket().use { probe ->
                    probe.reuseAddress = true
                    probe.bind(java.net.InetSocketAddress("127.0.0.1", PORT))
                }
                true
            }.getOrDefault(false)
            if (free) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            try {
                Thread.sleep(200)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    /**
     * Kill the process without touching the cancel flag, for
     * start() cleanup and SNI rotation. An interrupt during the
     * wait never aborts the kill: the wait continues to its
     * deadline, forcibly if needed, and the flag is restored at
     * the end.
     */
    private fun stopProcess(reason: String = "unspecified", callerFn: String = "unknown"): Boolean {
        discardPendingWinner("process stop: $reason")
        val stopStartedAt = SystemClock.elapsedRealtime()
        intentionalStop = true
        val genAfter = spawnGen.incrementAndGet()
        currentSpawn = null
        val proc = process ?: run {
            LivingLog.log(
                "ENTRY", "aether stop no-op, no process",
                mapOf(
                    "reason" to reason, "callerFn" to callerFn,
                    "spawnGen" to genAfter.toString(),
                ),
            )
            return true
        }
        runningSni = null
        runningFingerprint = null
        runningCarrier = null
        runningPinnedPeer = null
        runningFamily = IpFamily.BOTH
        var interrupted = false
        runCatching { proc.destroy() }
        if (!waitForExit(proc, 2_000L) { interrupted = true }) {
            runCatching { proc.destroyForcibly() }
            waitForExit(proc, 2_000L) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
        val stopped = !proc.isAlive
        if (stopped) {
            if (process === proc) process = null
        } else {
            // Keep the handle: a survivor still holds the port,
            // isRunning must keep saying so, and a later stop
            // must be able to retry on the same process instead
            // of meeting it as a foreign listener.
            process = proc
        }
        LivingLog.log(
            "ENTRY", if (stopped) "aether stopped" else "aether did not stop, handle kept",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "spawnGen" to genAfter.toString(),
                "aliveAfter" to proc.isAlive.toString(),
                "stopMs" to (SystemClock.elapsedRealtime() - stopStartedAt).toString(),
            ),
        )
        return stopped
    }

    /** Waits up to [timeoutMs] for [proc] to exit, through interrupts. True when it exited. */
    private fun waitForExit(proc: Process, timeoutMs: Long, onInterrupt: () -> Unit): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (proc.isAlive) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            try {
                if (proc.waitFor(remaining, TimeUnit.MILLISECONDS)) return true
            } catch (e: InterruptedException) {
                onInterrupt()
            }
        }
        return true
    }

    /**
     * Kill aether processes left behind by an earlier app process
     * (PattNG's reapStale, widened after the 2026-12-10 01:36 log).
     * This runs at the top of a start, right after the tracked process
     * was stopped, so no living process can be ours: any process whose
     * command line is this app's own aether binary is an orphan of an
     * earlier run, whatever marker it carries. One such orphan held
     * the listener port that night and the first fresh spawn died on
     * "Address already in use" in 79 ms. The binary path lives under
     * this app's private native library directory, so no other app's
     * process can match it.
     */
    private fun reapStale(context: Context) {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaether.so").absolutePath
        val myPid = android.os.Process.myPid()
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == myPid) continue
            try {
                // Exact argv[0], not a substring: a process that
                // merely mentions the binary path in an argument
                // is not our orphan. The owner marker, when
                // readable, must name another app process: a
                // process owned by this process is the tracked
                // one or its sibling, never stale here, since
                // reap runs after the tracked process stopped.
                if (!isOurAether(entry, binary, myPid)) continue
                val startTime = processStartTime(entry) ?: continue
                // PID-reuse guard: re-prove identity immediately
                // before the kill. The pid could have exited and
                // been reused between the scan and the signal;
                // the start time from /proc/<pid>/stat names the
                // exact process instance, and a reused pid has a
                // different one. Named limit: the recheck and the
                // signal still cannot be one atomic step, so a
                // reuse inside that instant remains theoretically
                // possible; it needs the orphan to die and its
                // pid to recycle within microseconds.
                if (!isOurAether(entry, binary, myPid) ||
                    processStartTime(entry) != startTime
                ) {
                    LivingLog.log(
                        "ENTRY", "stale aether identity changed before reap, not killing",
                        mapOf("pid" to entry.name),
                    )
                    continue
                }
                android.os.Process.killProcess(pid)
                // Verify the orphan actually died: a survivor
                // still holds the port, and the foreign-listener
                // guard after this reap is what then fails the
                // start honestly. Survival is judged by the same
                // start time, so a reused pid is not a survivor.
                val deadline = SystemClock.elapsedRealtime() + 2_000L
                while (processStartTime(entry) == startTime &&
                    SystemClock.elapsedRealtime() < deadline
                ) {
                    try {
                        Thread.sleep(100)
                    } catch (e: InterruptedException) {
                        // The orphan is already signalled; restore
                        // and let the port guard judge the result.
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                LivingLog.log(
                    "ENTRY",
                    if (processStartTime(entry) == startTime) {
                        "stale aether survived reap"
                    } else {
                        "reaped stale aether"
                    },
                    mapOf("pid" to entry.name),
                )
            } catch (e: Exception) {
                // Not ours or already gone.
            }
        }
    }

    /** True when /proc/[entry] is this app's Aether binary owned by another app process. */
    private fun isOurAether(entry: File, binary: String, myPid: Int): Boolean {
        val argv0 = runCatching {
            File(entry, "cmdline").readBytes()
                .decodeToString().substringBefore('\u0000')
        }.getOrNull() ?: return false
        if (argv0 != binary) return false
        val owner = runCatching {
            File(entry, "environ").readBytes().decodeToString()
                .split('\u0000')
                .firstOrNull { it.startsWith("WAYOUT_AETHER_OWNER=") }
                ?.substringAfter('=')?.toIntOrNull()
        }.getOrNull()
        // Unreadable owner (older build, permission) still
        // counts: the exact binary path is under this app's
        // private native library directory. Our own owner does
        // not count.
        return owner == null || owner != myPid
    }

    /** Field 22 of /proc/<pid>/stat, the process start time: one process instance's identity. */
    private fun processStartTime(entry: File): String? = runCatching {
        val stat = File(entry, "stat").readText()
        // The command name in parentheses can hold spaces and
        // parentheses; fields after the last ')' start at
        // field 3, so start time (field 22) is index 19 there.
        val close = stat.lastIndexOf(')')
        if (close < 0) return@runCatching null
        stat.substring(close + 1).trim().split(' ').getOrNull(19)
    }.getOrNull()
}
