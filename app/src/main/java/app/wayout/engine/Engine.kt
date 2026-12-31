// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import app.wayout.proxy.Countries
import app.wayout.proxy.ListSeed
import app.wayout.proxy.ProxyCandidate
import app.wayout.proxy.ProxyLink
import dev.zeptun.Zeptun
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Engine: the session owner and the only place where entry, exit pool,
 * serving core, TUN state, watcher verdicts and user intent meet.
 *
 * Data flow on connect: prepare claims a session generation, starts the
 * Aether entry (AetherSupervisor), loads the config list through that
 * entry alone (cache, seed or tunnel fetch, see loadList), checks pool
 * candidates behind the live entry (pickChecked), fills four verified
 * spares beside the serving config (five ready total, user order
 * 2026-12-11), starts the Xray serving core (CoreManager) on the one
 * checked exit, proves the exit, and only then lets the TUN raise.
 * onTunUp starts the stall watcher. Every exit config is dialed through
 * Aether; no exit server is ever dialed directly from the phone.
 *
 * Invariants other agents must not break:
 * - Seamless connection is the purpose. Background work is subordinate
 *   to live traffic and battery: no probing beside a live serving
 *   session (PattNG AetherDelayTester SKIP rule, copied), spare fill
 *   only before serving, inside a rebuild, or inside a switch that
 *   tore serving down, and every probe road is bounded and sequential
 *   where a pileup on a bad Iranian connection would manufacture the
 *   failure it measures.
 * - Ownership is generation plus epoch. Session generation, ownership
 *   epoch, watcher token, spawn capture and network key name exactly
 *   which actor may act; a stale actor drops its work and logs why,
 *   it never stops, serves over, or condemns a newer owner's road.
 * - Evidence, not greeting. Dec 2026 device logs: a MASQUE handshake,
 *   validation, ping and Aether exitloc figure can all pass while bulk
 *   data blackholes (ghost entry, 2026-12-19), and the upload limit
 *   lets small checks pass while bulk dies. Proof is received bytes
 *   past the RX gate or candidates that proved through the chain.
 *   Unknown or busy evidence defers; it condemns nobody.
 * - Learned memory is demoted, never deleted, and is separated by
 *   carrier and network. Insisting on a remembered combination that
 *   ghosts is the failure GhostEntryGuard exists to escape.
 * - A pinned config is never switched away from by the watcher.
 *
 * File map, in order: public state and traffic ring; candidate caches;
 * spares; ghost evidence and incident classification; generations and
 * power intent; narration; selection and cleanness; preferences;
 * connect (prepare, TUN up, proof, spare fill); pools, probe permits
 * and checked selection; stall watcher and verdict handling; entry
 * recovery; wake; exit switching and serving; network state and
 * handover; TUN bridge counters; shutdown; list loading and refresh;
 * shared constants at the end. Section banners mark the large turns.
 * The stall watcher state machine and timings are copied from Mullvad
 * iOS TunnelMonitor, with PattNG real delay as its ping.
 */
enum class StepKind { ENTRY, LIST, TEST, POOL, PROOF, CHAIN, CLEAN, NET, STATE, WARN }

enum class StepTone { NEUTRAL, GOOD, WARN, BAD }

data class NarrationStep(val atMs: Long, val kind: StepKind, val tone: StepTone, val text: String)

object Engine {
    enum class Phase { OFF, ENTRY, LIST, TESTING, PROVING, CONNECTED, FAILED }

    @Volatile
    var phase: Phase = Phase.OFF
        private set

    @Volatile
    var statusLine: String = "Off"
        private set

    @Volatile
    var activeName: String = ""
        private set

    @Volatile
    var exitIp: String = ""
        private set

    /**
     * Proven exit country, empty while unknown. The setter
     * fires the exit identity listener on every real change,
     * set or cleared, because GPS spoofing reconciles on
     * identity and some assignments ride no phase change or
     * narration after them. The state listener keeps its
     * single notification job untouched.
     */
    @Volatile
    var exitCountry: String = ""
        private set(value) {
            if (field == value) return
            field = value
            val listener = exitIdentityListener
            if (listener != null) runCatching { listener() }
        }

    /** GPS reconcile hook, owned by the service, cleared by identity. */
    @Volatile
    var exitIdentityListener: (() -> Unit)? = null

    /** Last watcher ping reply delay, PattNG real delay method. */
    @Volatile
    var pingMs: Long = -1
        private set

    // One manual ping at a time, user order 2026-12-28:
    // the status card ping chip measures on tap.
    private val manualPingRunning = AtomicInteger(0)

    /**
     * Manual ping from the status card chip: the same
     * PattNG real delay road the watcher heartbeat rides
     * (CoreManager.measureServingDelay through the serving
     * outbound, behind the live Aether session), run only
     * because the user tapped, never on a timer. It takes
     * one global probe permit like the watcher ping, binds
     * to epoch, serving config, controller and network, and
     * a result whose ground moved is dropped. A reply
     * publishes pingMs so the chip tweens to it; silence
     * condemns nobody, because a manual measure is a
     * question, not a verdict: watcher suspicion, stall
     * incidents and switching stay the watcher's alone.
     * Returns false at once when not connected or a manual
     * ping already stands; onDone receives the delay, or
     * -1 for no reply, on the measure thread.
     */
    fun manualPing(onDone: (Long) -> Unit): Boolean {
        if (phase != Phase.CONNECTED) return false
        if (!manualPingRunning.compareAndSet(0, 1)) return false
        thread(name = "wayout-manual-ping", isDaemon = true) {
            var delay = -1L
            try {
                if (networkDown || !tryProbePermits(1, "manual ping")) {
                    LivingLog.log("NET", "manual ping refused, gate busy or network down")
                } else {
                    val pingEpoch = ownershipEpoch.get()
                    val pingRaw = activeCandidate?.raw
                    val pingController = CoreManager.controllerSeq()
                    val pingNetworkKey = AetherSupervisor.networkKey
                    delay = try {
                        CoreManager.measureServingDelay()
                    } catch (e: Throwable) {
                        LivingLog.log(
                            "NET", "manual ping measure threw, counted no reply",
                            mapOf(
                                "error" to LivingLog.redact(
                                    (e.message ?: e.javaClass.simpleName).take(512),
                                ),
                            ),
                        )
                        -1L
                    } finally {
                        releaseProbePermits(1, "manual ping")
                    }
                    if (pingEpoch != ownershipEpoch.get() ||
                        pingRaw != activeCandidate?.raw ||
                        pingController != CoreManager.controllerSeq() ||
                        pingNetworkKey != AetherSupervisor.networkKey ||
                        networkDown || phase != Phase.CONNECTED
                    ) {
                        LivingLog.log(
                            "NET", "manual ping result dropped, ground moved during measure",
                            mapOf("delayMs" to delay.toString()),
                        )
                        delay = -1L
                    } else if (delay >= 0) {
                        pingMs = delay
                        LivingLog.log(
                            "NET", "manual ping reply",
                            mapOf("delayMs" to delay.toString()),
                        )
                    } else {
                        LivingLog.log("NET", "manual ping no reply")
                    }
                }
            } finally {
                manualPingRunning.set(0)
                onDone(delay)
            }
        }
        return true
    }

    @Volatile
    var trafficDownRate: String = ""

    @Volatile
    var trafficUpRate: String = ""

    @Volatile
    var trafficDownTotal: String = ""

    @Volatile
    var trafficUpTotal: String = ""

    /** Session traffic totals as raw bytes, published by the service beside the display strings. */
    @Volatile
    var trafficDownTotalBytes: Long = 0L

    @Volatile
    var trafficUpTotalBytes: Long = 0L

    /** Current rates as raw bytes per second, for the traffic graph. */
    @Volatile
    var trafficDownBps: Long = 0L

    @Volatile
    var trafficUpBps: Long = 0L

    /** Bumped on every fresh stats sample, so the graph adds one point per sample. */
    @Volatile
    var trafficSampleSeq: Long = 0L

    /**
     * Last moment received bytes actually rose, TUN download
     * or core downlink, written by the watcher only. Received
     * flow is round-trip proof the chain carries traffic
     * (Psiphon received-bytes principle, the approved
     * heartbeat-suspension refinement), so wake and sleep-gap
     * roads read it and never probe beside a flowing main
     * flow. PattNG measures delay only on a user tap; an
     * automatic probe beside live traffic is the surroundings
     * touching the pipe (device log 2026-12-13: 36 serving
     * measures in 29 minutes, several while download flowed,
     * each a new connection through the serving exit).
     */
    @Volatile
    private var lastReceivedFlowMs: Long = 0L

    // The last 60 seconds of rates live here, fed by the service
    // stats poll, not in the activity (user order, 2026-12-12):
    // backgrounding the app must not lose the plot. The service
    // keeps sampling while connected, so on reopen the graph
    // restores the full minute, background seconds included, and
    // keeps plotting from there instead of restarting at the
    // left edge of the rectangle.
    private val trafficRingDown = LongArray(60)
    private val trafficRingUp = LongArray(60)
    private var trafficRingHead = 0
    private var trafficRingCount = 0

    /** One fresh sample from the service poll: ring plus sequence, atomically. */
    @Synchronized
    fun recordTrafficSample(downBps: Long, upBps: Long) {
        trafficRingDown[trafficRingHead] = downBps.coerceAtLeast(0L)
        trafficRingUp[trafficRingHead] = upBps.coerceAtLeast(0L)
        trafficRingHead = (trafficRingHead + 1) % 60
        if (trafficRingCount < 60) trafficRingCount++
        trafficSampleSeq++
    }

    /** Chronological copy of the ring, oldest first, with its sequence. */
    @Synchronized
    fun trafficSnapshot(): Triple<LongArray, LongArray, Long> {
        val down = LongArray(trafficRingCount)
        val up = LongArray(trafficRingCount)
        for (i in 0 until trafficRingCount) {
            val index = (trafficRingHead - trafficRingCount + i + 60) % 60
            down[i] = trafficRingDown[index]
            up[i] = trafficRingUp[index]
        }
        return Triple(down, up, trafficSampleSeq)
    }

    @Synchronized
    private fun clearTrafficRing() {
        trafficRingHead = 0
        trafficRingCount = 0
    }

    /** Bettbox cleanness of the proven exit, display only. */
    @Volatile
    var cleanPercent: Int = -1
        private set

    @Volatile
    var cleanLevel: String = ""
        private set

    @Volatile
    var exitRisk: Cleanness.Result? = null
        private set

    @Volatile
    var selectedCountryCode: String? = null
        private set

    val socksAddress: String = "127.0.0.1:${CoreManager.SOCKS_PORT}"

    @Volatile
    private var stopped = false

    @Volatile
    private var activeCandidate: ProxyCandidate? = null

    /**
     * The standing serving core is the WARP-only shape, entry
     * as exit with no candidate behind it. Selection alone
     * cannot say this: a failed live switch to WARP restores
     * the chained exit while WARP stays selected, and leaving
     * WARP changes selection before the chained exit serves.
     */
    @Volatile
    private var warpServingActive = false

    /**
     * Gaming mode standing state for the country sheet:
     * the last measured WARP UDP quality, whether an
     * automatic alternate search stands, and its plain
     * status sentence. Quality is measured WARP UDP
     * quality only.
     */
    data class GamingQualitySnapshot(
        val carrierLabel: String,
        val quality: GamingPolicy.Quality,
        val measuredAtMs: Long,
    )

    @Volatile
    var gamingQuality: GamingQualitySnapshot? = null
        private set

    @Volatile
    var gamingSearching: Boolean = false
        private set

    @Volatile
    var gamingSearchStatus: String = ""
        private set

    private val gamingMeasureClaim = AtomicInteger(0)
    private val gamingSearchClaim = AtomicInteger(0)
    private val gamingSearchCancel =
        java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var gamingSearchThread: Thread? = null
    @Volatile
    private var gamingMeasuredGen: Int = 0
    private val gamingScoreLock = Any()

    /**
     * Effective per-app mode of the standing TUN, published
     * by the service at raise: "off", "bypass" or "general".
     * GPS reads the standing TUN, never a staged preference
     * beside it. Gaming never changes this shape.
     */
    @Volatile
    var tunSplitMode: String? = null

    /** Parsed list: the Automatic pool, source of the Country pool. */
    @Volatile
    private var candidates: List<ProxyCandidate> = emptyList()

    /** Country flags present in [candidates], rebuilt with it, so membership is O(1). */
    @Volatile
    private var countryFlagsPresent: Set<String> = emptySet()

    private fun setCandidates(list: List<ProxyCandidate>) {
        candidates = list
        countryFlagsPresent = list.mapNotNull { ProxyLink.countryCodeOf(it.name) }.toHashSet()
        automaticCacheKey = null
        countryPoolCacheKey = null
        savedPoolCacheKey = null
        candidatesRawSetIdentity = 0
    }

    /**
     * Every candidate cache emptied, contents included: nulling
     * the keys alone left the parsed list, pool merges and
     * proven-country memory standing in the process after
     * shutdown, ready to be read as current by a later session
     * or a key collision.
     */
    private fun clearCandidateCaches() {
        setCandidates(emptyList())
        automaticCache = emptyList()
        countryPoolCache = emptyList()
        countryPoolFallback = false
        savedPoolCache = emptyList()
        subPoolCache = emptyList()
        subPoolCacheId = null
        candidatesRawSetCache = emptySet()
        synchronized(listParseLock) {
            parsedCacheBody = null
            parsedCache = emptyList()
        }
        provenCountryByRaw.clear()
    }

    // Parse cache: the list body is validated in loadList or
    // fetchListBody and parsed again in prepare, and saved
    // links are re-parsed on every pool read. One body, one
    // parse; a changed body misses.
    private val listParseLock = Any()
    private var parsedCacheBody: String? = null
    private var parsedCache: List<ProxyCandidate> = emptyList()

    private fun parseListCached(body: String): List<ProxyCandidate> {
        // Snapshot under the lock, full compare and parse
        // outside it: a multi-megabyte body compare or parse
        // never blocks another reader behind the lock.
        val snapshotBody: String?
        val snapshot: List<ProxyCandidate>
        synchronized(listParseLock) {
            snapshotBody = parsedCacheBody
            snapshot = parsedCache
        }
        if (snapshotBody === body || snapshotBody == body) return snapshot
        val parsed = ProxyLink.parseAll(body)
        synchronized(listParseLock) {
            parsedCacheBody = body
            parsedCache = parsed
        }
        return parsed
    }

    // Automatic pool merge cache, keyed by the list identity
    // and the manual raws, so pool reads do not re-merge and
    // re-dedupe the whole list on every call.
    @Volatile
    private var automaticCacheKey: Pair<Int, Int>? = null

    @Volatile
    private var automaticCache: List<ProxyCandidate> = emptyList()

    // Pool read caches, keyed by list identity and pool
    // definition, so a pool read never re-filters or
    // re-parses the whole list. Subscription cache clears
    // on its refresh and removal callbacks.
    @Volatile
    private var countryPoolCacheKey: Pair<Int, String>? = null

    @Volatile
    private var countryPoolCache: List<ProxyCandidate> = emptyList()

    @Volatile
    private var countryPoolFallback = false

    @Volatile
    private var savedPoolCacheKey: Pair<Int, Int>? = null

    @Volatile
    private var savedPoolCache: List<ProxyCandidate> = emptyList()

    @Volatile
    private var subPoolCacheId: String? = null

    @Volatile
    private var subPoolCache: List<ProxyCandidate> = emptyList()

    @Volatile
    private var candidatesRawSetCache: Set<String> = emptySet()

    @Volatile
    private var candidatesRawSetIdentity = 0

    private fun candidatesRawSet(): Set<String> {
        val identity = System.identityHashCode(candidates)
        if (candidatesRawSetIdentity == identity) return candidatesRawSetCache
        val built = candidates.map { it.raw }.toHashSet()
        candidatesRawSetCache = built
        candidatesRawSetIdentity = identity
        return built
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var watcherThread: Thread? = null

    // ---------------------------------------------------------- spares
    // Five total ready configs (user order 2026-12-11): the
    // serving config plus four verified spares, no asleep pool.
    // Spares are filled only before serving starts, at connect
    // prefill and inside a handover rebuild after serving stops
    // and before it restarts. Never beside a live serving
    // session, for every pool: PattNG AetherDelayTester leaves
    // profiles untested beside the live session (Route.SKIP),
    // and candidate measures beside the serving controller
    // killed its pipe on device (2026-12-12 log). No keeper
    // thread probes in the background; a depleted set stays
    // depleted, logged plainly, until the next connect,
    // rebuild or teardown switch. A switch with no spare
    // ready tears serving down first, then batches, then
    // serves, restoring the previous exit on failure.
    // Method copied: PattNG
    // real delay batch behind the live Aether session, same as
    // checked-first selection. Named adaptation: one probe
    // permit is always reserved for the watcher ping and exit
    // proof, so a batch runs at most 15 wide inside PattNG's
    // 16, never starving the watcher that judges the chain.
    /**
     * A verified spare, tagged with the pool and the spare epoch
     * it was verified under (slice 1). takeSpare serves only a
     * spare whose pool still is the selected pool and whose
     * epoch still is current; anything else is dropped.
     * Verification expires on the re-probe interval in every
     * pool: spares are not re-probed beside serving, an
     * expired set drops at the next ground change or take
     * and refills fresh in the next rebuild window, and the
     * switch exit proof validates the spare served.
     */
    private data class Spare(
        val candidate: ProxyCandidate,
        val delayMs: Long,
        val verifiedAtMs: Long,
        val poolCode: String?,
        val epoch: Int,
        // Exit country proven through the candidate chain
        // before this spare was kept, when a country pool
        // required it. Null under Automatic or Saved, where
        // no country proof runs. A country pool serves only
        // spares proven in that country, never name-flagged.
        val provenCountry: String? = null,
    )

    private val spareLock = Any()
    private val spares = ArrayList<Spare>()

    /**
     * Recent served exits, NextExitPolicy memory: Next exit
     * and candidate ordering deprioritize the last few served
     * raws and data centers, relaxing only for tiny pools.
     * Process-lifetime on purpose, so reconnects do not
     * restart the same familiar cycle; pool and country
     * constraints still gate every candidate before this
     * preference reads it. Guarded by spareLock.
     */
    private val recentExits = NextExitPolicy.RecentExits()

    /** Random source for next-exit picks; seeded in policy tests. */
    private val nextExitRandom = kotlin.random.Random.Default

    private fun recordRecentExit(candidate: ProxyCandidate) {
        synchronized(spareLock) {
            recentExits.record(candidate.raw, dataCenterKey(candidate))
        }
    }

    /**
     * Spare epoch: bumped whenever the ground under verified
     * spares moves, pool change, network loss or handover,
     * entry recovery, session start or end. A fill
     * that completes under an old epoch adds nothing, so a
     * cleared spare can never resurrect. Method copied:
     * PattNG's ownership identity, ReloadOutcome.goesOn and
     * handoverReloads, where only the monitor that asked may
     * act while it is still current. Named adaptation: the
     * identity here is an epoch counter, because WayOut has
     * several actors (switch, stall, recovery, handover,
     * wake, spare fill) and no monitor object per actor. The
     * epoch only ever moves inside spareLock, together with
     * the spare list it tags, so no reader can see a new epoch
     * over spares not yet retagged or cleared.
     */
    private val spareEpoch = AtomicInteger(0)

    /**
     * Ownership epoch for serving: bumped on every proven
     * serve, session start or end, and network loss. Switch,
     * stall, entry recovery, handover and wake capture it
     * when they start and recheck it inside rebuildLock
     * before serving; a stale actor drops its work instead
     * of serving over a newer owner. Same PattNG source and
     * named adaptation as spareEpoch above.
     */
    private val ownershipEpoch = AtomicInteger(0)

    private fun owns(gen: Int, epoch: Int): Boolean =
        sessionAlive(gen) && epoch == ownershipEpoch.get()

    /** Watcher suspicion: last ping unanswered. */
    @Volatile
    private var watcherSuspicion = false

    private fun spareCount(): Int = synchronized(spareLock) { spares.size }

    // Verbose diagnostics helpers, logging only. Spare ages are
    // bounded by the spare target (four) and carry name, age,
    // measured delay, due-in and epoch, never an endpoint. The
    // state fields stamp phase, session generation and every
    // epoch and actor token on a transition, so one line shows
    // the whole ground it happened on.
    private fun spareAgesField(): String {
        val now = nowMs()
        return synchronized(spareLock) {
            if (spares.isEmpty()) {
                "none"
            } else {
                spares.joinToString(";") { spare ->
                    val age = if (spare.verifiedAtMs > 0L) (now - spare.verifiedAtMs).toString() else "unverified"
                    spare.candidate.name + ":ageMs=" + age +
                        ":delayMs=" + spare.delayMs +
                        ":epoch=" + spare.epoch +
                        ":provenCountry=" + (spare.provenCountry ?: "none")
                }
            }
        }
    }

    private fun spareAgeMsField(): String {
        val now = nowMs()
        return synchronized(spareLock) {
            if (spares.isEmpty()) {
                "none"
            } else {
                spares.joinToString(",") { spare ->
                    if (spare.verifiedAtMs > 0L) (now - spare.verifiedAtMs).toString() else "unverified"
                }
            }
        }
    }

    private fun stateFields(): Map<String, String> = mapOf(
        "phase" to phase.name,
        "gen" to sessionGen.get().toString(),
        "epoch" to ownershipEpoch.get().toString(),
        "spareEpoch" to spareEpoch.get().toString(),
        "watcherToken" to watcherGen.get().toString(),
        "spares" to spareCount().toString(),
        "bridge" to if (bridgeIsHev) "hev" else "zeptun",
        "servingRunning" to servingRunning().toString(),
        "aetherRunning" to entryRunning().toString(),
        "networkDown" to networkDown.toString(),
        "switching" to switching.get().toString(),
        "suspicion" to watcherSuspicion.toString(),
        "active" to (activeCandidate?.name ?: "none"),
    )

    private fun clearSpares(reason: String) {
        val callerFn = LivingLog.callerName(1)
        val agesBefore = spareAgesField()
        synchronized(spareLock) {
            val epochAfter = spareEpoch.incrementAndGet()
            LivingLog.log(
                "POOL", "spares cleared",
                mapOf(
                    "reason" to reason, "callerFn" to callerFn,
                    "count" to spares.size.toString(),
                    "spareAgesBefore" to agesBefore,
                    "spareEpoch" to epochAfter.toString(),
                ) + stateFields(),
            )
            spares.clear()
        }
    }

    /**
     * Ground changed under the spares (network lost, captive,
     * entry recovery, handover). The epoch moves inside the
     * lock, so a fill from before the change cannot complete
     * into the new ground, and the held spares are retagged to
     * the new epoch keeping their verify time: spares are
     * never re-probed beside serving, so zeroing the verify
     * time only depleted the set permanently with no road
     * back. A retagged spare stays takeable, and the switch
     * exit proof is what validates it on the new ground.
     */
    private fun staleSpares(reason: String) {
        // Fresh spares retag and stay ready. Spares verified
        // longer ago than the re-probe interval drop instead
        // of retagging forever: device log 2026-12-12 showed
        // the exact same four spares, verified 25 minutes
        // earlier, retagged through two entry recoveries and
        // presented as the ready set after every reconnect,
        // because a full set never refills. Dropping the
        // expired ones lets the existing recovery and
        // handover refill windows check a fresh random set
        // before serving resumes, never beside live serving.
        var droppedExpired = 0
        val epoch = synchronized(spareLock) {
            val next = spareEpoch.incrementAndGet()
            val now = nowMs()
            val fresh = spares.filter { now - it.verifiedAtMs <= SPARE_REPROBE_MS }
            droppedExpired = spares.size - fresh.size
            spares.clear()
            spares.addAll(fresh.map { it.copy(epoch = next) })
            next
        }
        LivingLog.log(
            "POOL", "spares retagged after ground change, expired dropped for refill",
            mapOf(
                "reason" to reason, "callerFn" to LivingLog.callerName(1),
                "spareEpoch" to epoch.toString(),
                "droppedExpired" to droppedExpired.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
    }

    /**
     * Pool change spare retention (slice 3): spares whose
     * candidate belongs to the new pool are retagged to it
     * under a fresh epoch and stay ready, so a pool change
     * can serve a checked spare at once; the rest drop.
     * Membership reads the same pool definition selection
     * uses: starred raws, country flag, or the full list.
     */
    private fun retainSparesForPool() {
        val pool = selectedCountryCode
        val context = appContext
        // Automatic membership is the actual automatic pool,
        // mixed list plus manual configs as they stand now: a
        // spare verified from a subscription or Saved set that
        // was since removed is not a member and drops, instead
        // of serving under Automatic from the ready set.
        val automaticRaws = if (pool == null || oneIdOf(pool) != null) {
            automaticCandidates(logPool = false).map { it.raw }.toHashSet()
        } else {
            emptySet()
        }
        synchronized(spareLock) {
            val epoch = spareEpoch.incrementAndGet()
            val kept = spares.filter { spare ->
                when {
                    // WARP-only has no exits and no spares.
                    pool == WARP_CODE -> false
                    pool == null || oneIdOf(pool) != null ->
                        spare.candidate.raw in automaticRaws
                    pool == SAVED_CODE -> context != null &&
                        SavedExits.isStarred(context, spare.candidate.raw)
                    subIdOf(pool) != null -> context != null &&
                        spare.candidate.raw in Subscriptions.subRawSet(context, subIdOf(pool)!!)
                    // Country pool retention reads the proven
                    // exit country, not the name flag: a spare
                    // kept under Automatic was never country
                    // proven and drops here.
                    else -> spare.provenCountry?.equals(pool, ignoreCase = true) == true
                }
            }
            val dropped = spares.size - kept.size
            spares.clear()
            spares.addAll(kept.map { it.copy(poolCode = pool, epoch = epoch) })
            LivingLog.log(
                "POOL", "pool change spares retained",
                mapOf(
                    "kept" to kept.size.toString(), "dropped" to dropped.toString(),
                    "callerFn" to LivingLog.callerName(1),
                    "spareEpoch" to epoch.toString(),
                    "pool" to (pool ?: "automatic"),
                ),
            )
        }
        LivingLog.log(
            "POOL", "pool change spare ages after retain",
            mapOf("spareAges" to spareAgesField()) + stateFields(),
        )
    }

    private fun isPinned(): Boolean {
        val context = appContext ?: return false
        val raw = activeCandidate?.raw ?: return false
        return SavedExits.pinned(context) == raw
    }

    /**
     * Take a ready spare for an instant switch, removing it from
     * the ready set. Different data center than current when
     * [differentDataCenter] and one is ready. Null when none.
     */
    private fun takeSpare(differentDataCenter: Boolean, exactRaw: String? = null): Picked? {
        // WARP-only never takes an exit spare.
        if (isWarpOnly()) return null
        val current = activeCandidate
        synchronized(spareLock) {
            // Validity at take time (slice 1): pool still
            // selected, epoch still current. Invalid spares
            // are dropped here, so a switch never serves a
            // wrong-pool or pre-change spare.
            val now = nowMs()
            val epoch = spareEpoch.get()
            val pool = selectedCountryCode
            // Wrong pool, wrong epoch or expired verification:
            // dropped. The switch proof validates the rest.
            val invalid = spares.filter {
                it.poolCode != pool || it.epoch != epoch ||
                    // Verification expires on the re-probe
                    // interval in every pool, not only country
                    // pools: an old verification never serves.
                    // staleSpares drops expired spares at ground
                    // changes; this is the same rule at take
                    // time for a set that simply aged in place.
                    now - it.verifiedAtMs > SPARE_REPROBE_MS
            }
            if (invalid.isNotEmpty()) {
                val agesBefore = spares.joinToString(";") { spare ->
                    spare.candidate.name + ":ageMs=" +
                        (if (spare.verifiedAtMs > 0L) (now - spare.verifiedAtMs).toString() else "unverified") +
                        ":epoch=" + spare.epoch + ":pool=" + (spare.poolCode ?: "automatic")
                }
                spares.removeAll(invalid)
                LivingLog.log(
                    "POOL", "spares dropped at take, stale or wrong pool or epoch",
                    mapOf(
                        "dropped" to invalid.size.toString(),
                        "sparesLeft" to spares.size.toString(),
                        "spareAgesBefore" to agesBefore,
                        "spareEpoch" to epoch.toString(),
                        "pool" to (pool ?: "automatic"),
                        "differentDataCenter" to differentDataCenter.toString(),
                    ),
                )
            }
            // PattNG leaves profiles untested beside a live
            // Aether session, and device log 2026-12-12 proved
            // candidate measures beside the serving controller
            // kill its pipe. Spares are verified before serving
            // starts and never re-probed beside it; the switch
            // exit proof validates the spare. Verification
            // still expires on the re-probe interval above, so
            // a set verified long ago drops and the next
            // rebuild window refills a fresh random set instead
            // of the exact same nodes after every reconnect.
            val required = requiredCountry()
            val usable = spares.filter {
                (exactRaw == null || it.candidate.raw == exactRaw) &&
                    it.candidate.raw != current?.raw && it.verifiedAtMs > 0L &&
                    (required == null ||
                        it.provenCountry?.equals(required, ignoreCase = true) == true)
            }
            // Uniform random take among the usable spares,
            // deprioritizing recent exits and their data
            // centers (NextExitPolicy tiers, relaxing only
            // when the ready set is too small). Random among
            // four spares alone still cycled the same set;
            // recent memory plus recent-aware ordering below
            // is what breaks the constant-order feel. Exact
            // picks arrive as a one-candidate usable set and
            // pass through untouched.
            val chosen = NextExitPolicy.choose<Spare>(
                candidates = usable,
                rawOf = { it.candidate.raw },
                dataCenterOf = { dataCenterKey(it.candidate) },
                currentRaw = current?.raw,
                currentDataCenter = current?.let { dataCenterKey(it) },
                recent = recentExits,
                differentDataCenter = differentDataCenter,
                random = nextExitRandom,
            ) ?: run {
                LivingLog.log(
                    "POOL", "spare take found none usable",
                    mapOf(
                        "sparesHeld" to spares.size.toString(),
                        "differentDataCenter" to differentDataCenter.toString(),
                        "spareEpoch" to epoch.toString(),
                        "pool" to (pool ?: "automatic"),
                    ),
                )
                return null
            }
            val agesBeforeTake = spares.joinToString(";") { spare ->
                spare.candidate.name + ":ageMs=" +
                    (if (spare.verifiedAtMs > 0L) (now - spare.verifiedAtMs).toString() else "unverified") +
                    ":delayMs=" + spare.delayMs + ":epoch=" + spare.epoch
            }
            spares.remove(chosen)
            LivingLog.log(
                "POOL", "switching to ready spare, already checked",
                mapOf(
                    "name" to chosen.candidate.name,
                    "delayMs" to chosen.delayMs.toString(),
                    "ageMs" to (nowMs() - chosen.verifiedAtMs).toString(),
                    "sparesLeft" to spares.size.toString(),
                    "spareAgesBefore" to agesBeforeTake,
                    "spareEpoch" to epoch.toString(),
                    "differentDataCenter" to differentDataCenter.toString(),
                    "provenCountry" to (chosen.provenCountry ?: "none"),
                    "requiredCountry" to (required ?: "none"),
                ),
            )
            return Picked(chosen.candidate, chosen.delayMs, chosen.provenCountry)
        }
    }

    /** Bridge carrying traffic: false Zeptun, true Hev (audit C4). Set by the service. */
    @Volatile
    var bridgeIsHev: Boolean = false

    /**
     * Kill-switch blocking hold (Windscribe adaptation): the
     * session failed, cores stopped, but the TUN and bridge
     * stay up so other apps' traffic is held instead of
     * leaking direct. Set and cleared by the service, which
     * owns the TUN; the UI and tile read it to offer Retry
     * instead of pretending the session ended.
     */
    @Volatile
    var blockingHold: Boolean = false

    /**
     * A blocking hold still tearing cores down outside the
     * lifecycle lock. Prepare waits for it exactly as it
     * waits for a shutdown: claiming over it let the hold's
     * late core stops and FAILED phase land on the retry
     * session that had already claimed.
     */
    @Volatile
    private var blockingHoldInFlight = false

    /**
     * Android Always-on VPN state for the running service,
     * published by the service (isAlwaysOn is only readable
     * inside it). While it stands, a user stop would only be
     * restarted by Android, so the stop roads explain and
     * offer system VPN settings instead of pretending.
     */
    @Volatile
    var alwaysOnActive: Boolean = false

    /** Android "Block connections without VPN" state, published beside [alwaysOnActive]. */
    @Volatile
    var lockdownActive: Boolean = false

    /**
     * Dead bridge signal (slice 2, item 7): the watcher judges
     * bridge liveness separately from the core probe, because
     * the probe dials inside the core and never crosses the
     * TUN bridge. The service owns the TUN fd, so it registers
     * the one-way Zeptun to Hev switch here, ZedSecure's
     * arrangement; a dead Hev fails closed in the service.
     */
    @Volatile
    var bridgeFailureListener: (() -> Unit)? = null

    /**
     * Alternating stall verdict history (slice 2, item 6):
     * true when the last verdict restarted the entry, false
     * when it switched the exit, null when no verdict stands.
     * A stall that returns after an entry restart alternates
     * to an exit switch even if the entry witnesses still
     * fail, so one wrong entry verdict can never loop entry
     * restarts forever while the exit is the dead leg. Any
     * healthy ping reply or landed exit proof clears it.
     */
    @Volatile
    private var lastVerdictWasEntry: Boolean? = null

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    /**
     * Log redaction, Engine side: the living log is exported and
     * shared, so exit IPs and candidate endpoints never enter it
     * whole. An IPv4 keeps its first octet, an IPv6 its first
     * group, enough to tell two exits apart in one log and no
     * more. SSID and carrier names are hashed into the network
     * key (noteNetworkKey), never stored or logged raw; split
     * tunneling logs a package count, never package names; the
     * LAN gateway address is shown to the user on screen and
     * never logged.
     */
    private fun redactedIp(ip: String): String = when {
        ip.isEmpty() -> "none"
        ip.contains('.') -> ip.substringBefore('.') + ".x.x.x"
        ip.contains(':') -> ip.substringBefore(':') + ":x"
        else -> "present"
    }

    private fun redactedEndpoint(candidate: ProxyCandidate): String =
        "host:" + LivingLog.pseudonym(candidate.server.lowercase(), "endpoint") +
            ":" + candidate.port

    /** Cleanness fetches in flight, deduped by session and IP (slice 3). */
    private val cleannessInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Forced rechecks that arrived while a fetch was in flight; run right after it. */
    private val cleannessForcePending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Last automatic score this session, so one exit is not rescored per proof. */
    @Volatile
    private var cleannessScoredKey: String? = null

    /** Entry paused because device network is down (audit medium). */
    @Volatile
    private var entryPausedOffline = false

    /**
     * Entry restart owed but not yet runnable: the entry died
     * before TUN up, or during a user switch batch, where
     * restarting Aether under the batch would kill the very
     * measurements judging the next exit. Drained at TUN up
     * and after the owning switch, recovery or reload ends,
     * through drainPendingSwitch. Named adaptation: PattNG
     * claimReload coalesces into the running reload; here
     * the owed restart coalesces into one flag.
     */
    private val entryRestartPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Handover change carried by a debouncing network return, kept across a captive transition. */
    @Volatile
    private var pendingReturnChanged = false

    /**
     * Incident-level verdict bound (slice 2). One stall
     * incident shares one scan budget and one verdict count
     * across every watcher cycle, instead of a fresh budget
     * per cycle scanning forever. Backoff between verdicts
     * is Mullvad's establish sequence copied: the watcher
     * restarts in connecting state and its ping timeout
     * grows 4 s, 8 s, then caps at the 15 s ping timeout
     * (initialEstablishTimeout 4, multiplier 2, max
     * pingTimeout 15, TunnelMonitorTimings). After
     * INCIDENT_MAX_VERDICTS verdicts with no healthy ping
     * reply or landed proof between them, the session fails
     * honestly instead of scanning on. A pinned exit is
     * exempt: the pin is the user's order to stay, and no
     * scan runs under it. Any healthy reply, landed proof,
     * network ground change or session change resets the
     * incident. Named adaptation: Mullvad retries its relay
     * without a verdict cap; WayOut's cap is three verdicts,
     * the length of Mullvad's own establish sequence before
     * it caps, applied to verdicts instead of timeouts.
     */
    @Volatile
    private var incidentVerdicts = 0
    private var incidentBudget: ScanBudget? = null

    /**
     * Exit-exhaustion escalation state for this incident:
     * core download baseline and entry spawn at the first
     * trace failure or verdict, consecutive trace failures,
     * and whether the one plain entry restart already ran.
     * Trickle TUN movement and a small entry witness must
     * not protect a half-dead entry forever (device log
     * 2026-12-28); bulk received download still does.
     * Reset with the stall incident, on landed proof and
     * on ground or session change.
     */
    @Volatile
    private var incidentCoreDownBaselineBytes = -1L
    @Volatile
    private var incidentBaselineSpawnGen = -1
    @Volatile
    private var incidentTraceFailures = 0
    @Volatile
    private var entryEscalatedInIncident = false

    private fun resetEntryEscalationIncident() {
        incidentCoreDownBaselineBytes = -1L
        incidentBaselineSpawnGen = -1
        incidentTraceFailures = 0
        entryEscalatedInIncident = false
    }

    private fun noteIncidentBaseline() {
        if (incidentCoreDownBaselineBytes < 0L) {
            incidentCoreDownBaselineBytes = trafficDownTotalBytes
            incidentBaselineSpawnGen = entrySpawnGen.get()
        }
    }

    private fun incidentCoreDownDeltaBytes(): Long =
        if (incidentCoreDownBaselineBytes < 0L) {
            Long.MAX_VALUE
        } else {
            (trafficDownTotalBytes - incidentCoreDownBaselineBytes)
                .coerceAtLeast(0L)
        }

    /**
     * Ghost-entry avoidance for this incident
     * (GhostEntryGuard): combinations that greeted then
     * carried no data, condemned monotonically so the escape
     * progresses peer, scan, other carrier, next SNI, next
     * fingerprint instead of oscillating back to remembered
     * ghosts. One incident shared by every phase (list,
     * selection, watcher, teardown, recovery, handover) with
     * one condemnation budget, so phase-local rounds never
     * stack. Cleared on healthy proof, network ground
     * change and new session, never by waiting out a dead
     * outside road. Learned memory
     * itself is never deleted; persistent effect is only
     * gentle peer demotion after two separate incidents.
     */
    @Volatile
    private var ghostIncident = GhostEntryGuard.Incident.EMPTY
    private val ghostIncidentLock = Any()
    @Volatile
    private var ghostLeadCarrier: AetherSupervisor.Carrier? = null
    @Volatile
    private var lastFailureWasGhost = false

    /**
     * Budget of the switch running right now, user or stall.
     * A stall verdict queued behind a user switch captures
     * this same object, so the queued verdict can never run
     * a second full batch on a fresh budget after the user
     * switch already spent one (2026-12-16 log: two 36 s
     * zero-answer batches, three budgets, one incident).
     */
    @Volatile
    private var activeSwitchBudget: ScanBudget? = null

    // ------------------------------------------------------- ghost evidence
    // Everything between here and narration binds evidence to the exact
    // spawn, session, epoch and network that produced it, classifies a
    // zero-answer shape with GhostEntryGuard, and only then condemns.
    // The three legs: strong zero shape, entry-alone witness failing on
    // every host, outside witness answering sequentially. Outside dead
    // waits, unknown defers, entry alive suspects the pool. A verdict
    // whose ground moved while witnesses ran is stale and moves nobody.

    /** Queue a stall verdict on the running switch's budget, coalesced. */
    private fun queueStallSwitch(gen: Int, epoch: Int, verdictSpent: Boolean = false) {
        val budget = activeSwitchBudget ?: incidentBudget
            ?: ScanBudget().also { incidentBudget = it }
        if (activeSwitchBudget != null) {
            LivingLog.log(
                "NET", "stall verdict coalesced into running switch budget",
                mapOf(
                    "budgetTested" to budget.tested.toString(),
                    "budgetUpTimeMs" to budget.upTimeMs.toString(),
                ),
            )
        }
        queuePendingSwitch(
            PendingSwitch(
                "stall", false, gen, epoch, stall = true, budget = budget,
                verdictSpent = verdictSpent,
            ),
        )
    }

    /**
     * Engine-side spawn capture. AetherSupervisor exposes no
     * spawn snapshot, so the binding is the exact combination
     * plus network key, session generation, ownership epoch
     * and this counter, bumped on every entry start and stop
     * Engine initiates and on entry death. Evidence captured
     * before a phase (list fetch, batch, refill, serve,
     * witnesses) defers when any of these moved, instead of
     * condemning whatever combination stands afterwards.
     * The core also reconnects and revalidates inside one
     * process, bumping no Engine counter: the tunnel
     * validation count the supervisor publishes is that
     * incarnation generation, captured here and rechecked
     * in bindingBound, so evidence from before a
     * revalidation never condemns the incarnation standing
     * after it (2026-12-31 log: revalidated, ghost verdict
     * two seconds later on the previous incarnation). A
     * tunnel death with no revalidation after it is the
     * same incarnation dying and does not unbind; the list
     * road condemns on exactly that death. A reconnect
     * that never prints a validation line cannot be told
     * apart here; the evidence age bound in bindingBound
     * still limits how old a shape may condemn.
     */
    private val entrySpawnGen = AtomicInteger(0)

    private data class SpawnCapture(
        val combination: GhostEntryGuard.Combination,
        val networkKey: String?,
        val sessionGen: Int,
        val ownershipEpoch: Int,
        val entrySpawnGen: Int,
        val tunnelDeaths: Int = 0,
        val tunnelValidations: Int = 0,
    )

    private fun captureSpawn(gen: Int): SpawnCapture? {
        val combo = AetherSupervisor.currentCombination() ?: return null
        // Incarnation counts read last: a revalidation
        // between the combination read and here belongs to
        // the road the phase is about to judge, and any
        // revalidation after this read unbinds the phase.
        val (deaths, validations) = AetherSupervisor.tunnelDeathEvidence()
        return SpawnCapture(
            combination = combo,
            networkKey = AetherSupervisor.networkKey,
            sessionGen = gen,
            ownershipEpoch = ownershipEpoch.get(),
            entrySpawnGen = entrySpawnGen.get(),
            tunnelDeaths = deaths,
            tunnelValidations = validations,
        )
    }

    private fun spawnBound(capture: SpawnCapture?, allowEpochMove: Boolean = false): Boolean {
        if (capture == null) return false
        if (!sessionAlive(capture.sessionGen) || networkDown || !entryRunning()) return false
        if (AetherSupervisor.currentCombination() != capture.combination) return false
        if (AetherSupervisor.networkKey != capture.networkKey) return false
        if (entrySpawnGen.get() != capture.entrySpawnGen) return false
        val epoch = ownershipEpoch.get()
        return epoch == capture.ownershipEpoch ||
            (allowEpochMove && epoch > capture.ownershipEpoch)
    }

    /**
     * One phase's ghost evidence, bound before the phase ran:
     * the spawn capture plus the shape numbers that phase
     * itself produced. Immutable, so a later phase can never
     * mix its tested count into an earlier phase's verdict.
     */
    private data class GhostBinding(
        val kind: String,
        val capture: SpawnCapture?,
        val strongZeroShape: Boolean,
        val proved: Int,
        val tested: Int = 0,
        val poolSize: Int = 0,
        val soleExact: Boolean = false,
        // Serve proof bumps the ownership epoch itself; the
        // serve binding captured before the serve may cross
        // that one move, never a spawn or combination move.
        val allowEpochMove: Boolean = false,
        // When the zero shape completed: batch completion
        // for batch and serve bindings, phase start for a
        // binding captured before its phase ran. Read by
        // bindingBound against the evidence age bound; a
        // missing stamp never condemns.
        val evidenceAtMs: Long = 0L,
    ) {
        val evidence: GhostEntryGuard.Evidence?
            get() = capture?.let {
                GhostEntryGuard.Evidence(
                    combination = it.combination,
                    sessionGen = it.sessionGen,
                    networkKey = it.networkKey,
                    ownershipEpoch = it.ownershipEpoch,
                    strongZeroShape = strongZeroShape,
                    proved = proved,
                    tunnelValidations = it.tunnelValidations,
                    evidenceAtMs = evidenceAtMs,
                )
            }
    }

    private fun captureBinding(
        gen: Int,
        kind: String,
        strongZeroShape: Boolean,
        proved: Int,
        tested: Int = 0,
        poolSize: Int = 0,
        soleExact: Boolean = false,
    ): GhostBinding = GhostBinding(
        kind = kind,
        capture = captureSpawn(gen),
        strongZeroShape = strongZeroShape,
        proved = proved,
        tested = tested,
        poolSize = poolSize,
        soleExact = soleExact,
        evidenceAtMs = nowMs(),
    )

    /**
     * A ghost binding stands only while every ground it was
     * gathered on stands: spawn, combination, network and
     * epoch through spawnBound, the tunnel incarnation
     * through the validation count, and the shape itself
     * inside the evidence age bound. A core-internal
     * revalidation or an aged batch defers here, before
     * witnesses burn and before condemnation, instead of
     * replacing an entry on the previous incarnation's
     * evidence. Fresh evidence on the standing incarnation
     * condemns exactly as before.
     */
    private fun bindingBound(binding: GhostBinding?): Boolean {
        if (binding == null) return false
        val capture = binding.capture ?: return false
        if (!spawnBound(capture, binding.allowEpochMove)) return false
        val (_, validations) = AetherSupervisor.tunnelDeathEvidence()
        return GhostEntryGuard.incarnationBound(
            capture.tunnelValidations, validations,
        ) && GhostEntryGuard.evidenceFresh(binding.evidenceAtMs, nowMs())
    }

    /**
     * Immutable evidence of one checked batch or spare refill.
     * [tested] counts distinct candidates that actually
     * finished a measure; exceptions and our own cancels are
     * never tested. [poolSize] is the distinct eligible pool
     * the batch drew from, so a small pool exhausting whole
     * is a strong shape beside the cluster leg. [batchRan]
     * is false when the budget, gate or pool stopped the
     * batch before it ran: stale evidence from an earlier
     * batch must never classify a later switch.
     */
    private data class BatchEvidence(
        val kind: String,
        val capture: SpawnCapture? = null,
        val tested: Int = 0,
        val proved: Int = 0,
        val poolSize: Int = 0,
        val soleExact: Boolean = false,
        val batchRan: Boolean = false,
        val gateBusy: Boolean = false,
        val condemnedPeer: Boolean = false,
        val completedAtMs: Long = 0L,
    ) {
        val zeroAnswer: Boolean
            get() = batchRan && tested > 0 && proved == 0
        val strongZeroShape: Boolean
            get() = !condemnedPeer && zeroAnswer &&
                (GhostEntryGuard.strongZeroShape(tested, proved, poolSize) ||
                    (soleExact && tested == 1))
        fun binding(): GhostBinding = GhostBinding(
            kind = kind,
            capture = capture,
            strongZeroShape = strongZeroShape,
            proved = proved,
            tested = tested,
            poolSize = poolSize,
            soleExact = soleExact,
            // The batch completion stamp is the evidence
            // age bindingBound judges; it was written and
            // never read before the stale-evidence fix.
            evidenceAtMs = completedAtMs,
        )
        companion object {
            fun empty(kind: String) = BatchEvidence(kind = kind)
        }
    }

    @Volatile
    private var lastPickEvidence = BatchEvidence.empty("pick")
    @Volatile
    private var lastFillEvidence = BatchEvidence.empty("fill")
    /** Latest completed batch or refill, the watcher's only shape source. */
    @Volatile
    private var lastBatchEvidence = BatchEvidence.empty("none")

    private fun publishBatchEvidence(evidence: BatchEvidence) {
        if (evidence.kind == "fill") lastFillEvidence = evidence else lastPickEvidence = evidence
        if (evidence.batchRan) lastBatchEvidence = evidence
    }

    /**
     * Serve evidence captured before the serve: the spawn and
     * the refill snapshot standing at that moment, plus the
     * proof outcome. A refill from an earlier ground can
     * never condemn behind a later serve.
     */
    private data class ServeEvidence(
        val capture: SpawnCapture?,
        val fill: BatchEvidence,
        val proofFailed: Boolean,
        val condemnedPeer: Boolean = false,
    )

    @Volatile
    private var lastServeEvidence: ServeEvidence? = null

    /** Last serve stood unproven because the proof gate was busy. */
    @Volatile
    private var lastServeGateBusy = false

    // Received-bytes baseline for ghost proof: set when a
    // combination is condemned and again when an escape
    // restart starts, so bytes that crossed before the
    // condemnation or on the old road never clear the
    // incident. Only a downlink delta at or past the RX
    // gate since the baseline, or a network or session
    // change, clears it. A ping reply or trace proof is
    // small proof: it resets the stall incident only.
    @Volatile
    private var ghostRxBaselineBytes: Long = -1L
    @Volatile
    private var condemnedMoveRestarts = 0
    @Volatile
    private var lastCondemnedMoveKey: String? = null

    private fun ghostRxDeltaBytes(): Long {
        val baseline = ghostRxBaselineBytes
        if (baseline < 0L) return 0L
        val down = trafficDownTotalBytes
        return if (down >= baseline) down - baseline else 0L
    }

    /**
     * Bulk received proof check, cheap enough for the watcher
     * tick and every small-proof point. Clears the ghost
     * incident only on a real RX delta since the baseline
     * and tells Aether the standing spawn is RX-proved, so a
     * later gateway move is the watcher's to judge. A counter
     * reset rebases instead of faking the gate.
     */
    private fun checkGhostRxProof() {
        synchronized(ghostIncidentLock) {
            if (ghostIncident == GhostEntryGuard.Incident.EMPTY) return
            val down = trafficDownTotalBytes
            val baseline = ghostRxBaselineBytes
            if (baseline < 0L || down < baseline) {
                ghostRxBaselineBytes = down
                return
            }
            val delta = down - baseline
            val cleared = ghostIncident.afterProof(delta)
            if (cleared == ghostIncident) return
            ghostIncident = cleared
            ghostLeadCarrier = null
            ghostRxBaselineBytes = -1L
            condemnedMoveRestarts = 0
            lastCondemnedMoveKey = null
            AetherSupervisor.noteRxProof()
            LivingLog.log(
                "ENTRY", "ghost incident cleared by received bytes proof",
                mapOf(
                    "rxDeltaBytes" to delta.toString(),
                    "rxGateBytes" to GhostEntryGuard.RX_PROOF_BYTES.toString(),
                    "sessionDownBytes" to down.toString(),
                ),
            )
        }
    }

    /**
     * Reset the stall incident counters. [preserveGhost] is
     * the outside-dead wait: avoidance, the recorded set and
     * the spent condemnation budget survive whole. A full
     * reset is a network ground or session change only, the
     * two roads that may clear the ghost incident without
     * received proof.
     */
    private fun resetIncident(preserveGhost: Boolean = false) {
        incidentVerdicts = 0
        incidentBudget = null
        resetEntryEscalationIncident()
        synchronized(ghostIncidentLock) {
            ghostIncident = if (preserveGhost) {
                ghostIncident.afterOutsideWait()
            } else {
                GhostEntryGuard.Incident.EMPTY
            }
            if (!preserveGhost) {
                ghostLeadCarrier = null
                ghostRxBaselineBytes = -1L
                condemnedMoveRestarts = 0
                lastCondemnedMoveKey = null
                lastPickEvidence = BatchEvidence.empty("pick")
                lastFillEvidence = BatchEvidence.empty("fill")
                lastBatchEvidence = BatchEvidence.empty("none")
                lastServeEvidence = null
                entryRestartForgetGateway.set(false)
            }
        }
    }

    /**
     * Small proof landed, a ping reply or a trace: the stall
     * incident resets, the ghost incident stands until bulk
     * received bytes since its baseline clear it.
     */
    private fun resetStallIncident() {
        incidentVerdicts = 0
        incidentBudget = null
        resetEntryEscalationIncident()
        checkGhostRxProof()
    }

    private enum class CondemnResult {
        CONDEMNED, ALREADY_CONDEMNED, NO_COMBINATION, STALE_EVIDENCE, BUDGET_SPENT,
    }

    /** A carrier flip is allowed only on a ghost whose condemnation stands. */
    private fun condemnFlipAllowed(
        verdict: GhostEntryGuard.Verdict,
        result: CondemnResult?,
    ): Boolean = GhostEntryGuard.flipAllowed(
        verdict,
        condemnSucceeded = result == CondemnResult.CONDEMNED,
        alreadyCondemned = result == CondemnResult.ALREADY_CONDEMNED,
    )

    private data class GhostClassification(
        val verdict: GhostEntryGuard.Verdict,
        val outside: NetworkWitness.Verdict?,
        val binding: GhostBinding?,
        val entryWitness: Boolean? = null,
        val entryLegs: String = "entry:not-judged",
        val deferReason: String? = null,
    )

    private fun comboFields(combo: GhostEntryGuard.Combination?): Map<String, String> {
        return if (combo == null) {
            mapOf("combo" to "none")
        } else {
            mapOf(
                "combo" to LivingLog.pseudonym(
                    combo.carrier + "|" + combo.sni + "|" +
                        combo.fingerprint + "|" + (combo.peer ?: "scan"),
                    "combo",
                ),
                "carrier" to combo.carrier,
                "sni" to combo.sni,
                "fp" to combo.fingerprint,
                "peer" to if (combo.pinnedPeer) "pinned" else "scan",
                "peerId" to LivingLog.pseudonym(combo.peer, "peer"),
            )
        }
    }

    private fun comboFields(): Map<String, String> =
        comboFields(AetherSupervisor.currentCombination())

    private fun networkFields(boundKey: String?): Map<String, String> {
        val caps = upstreamCaps
        val transport = when {
            caps == null -> "unknown"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        fun cap(id: Int): String =
            (caps?.hasCapability(id) ?: false).toString()
        return mapOf(
            "net" to LivingLog.pseudonym(boundKey, "network"),
            "netBound" to (boundKey == AetherSupervisor.networkKey).toString(),
            "transport" to transport,
            "validated" to cap(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            "captive" to cap(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
            "metered" to (!(caps?.hasCapability(
                android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
            ) ?: true)).toString(),
            "mci" to AetherSupervisor.mciNetwork.toString(),
        )
    }

    private fun networkFields(): Map<String, String> =
        networkFields(AetherSupervisor.networkKey)

    /** One compact ground line when the upstream road changes. */
    fun logNetworkGround(event: String) {
        LivingLog.log("NET", "network ground", mapOf("event" to event) + networkFields())
    }

    private fun aimGhostLead(combo: GhostEntryGuard.Combination, lead: GhostEntryGuard.Lead) {
        val carrier = AetherSupervisor.Carrier.values()
            .firstOrNull { it.type == combo.carrier }
        ghostLeadCarrier = when {
            carrier == null -> null
            lead == GhostEntryGuard.Lead.SAME_CARRIER -> carrier
            carrier == AetherSupervisor.Carrier.H2 ->
                AetherSupervisor.Carrier.H3_STUN
            else -> AetherSupervisor.Carrier.H2
        }
    }

    /**
     * Condemn the bound combination as a ghost for this
     * incident and aim the next entry start at the escape.
     * An exact combination already recorded in this incident
     * is ALREADY_CONDEMNED: the standing avoidance already
     * aims the escape, so the caller may restart on it, but
     * nothing is recorded, narrated or budgeted again.
     * Refuses, condemning nobody, when the binding no longer
     * stands or the shared incident budget is spent.
     */
    private fun condemnGhostCombination(
        reason: String,
        binding: GhostBinding?,
    ): CondemnResult {
        val capture = binding?.capture ?: return CondemnResult.NO_COMBINATION
        if (!bindingBound(binding)) {
            LivingLog.log(
                "ENTRY", "ghost verdict stale, ground moved during witnesses, nobody condemned",
                mapOf("reason" to reason, "kind" to (binding?.kind ?: "none")) +
                    comboFields(capture.combination),
            )
            return CondemnResult.STALE_EVIDENCE
        }
        val combo = capture.combination
        val outcome = synchronized(ghostIncidentLock) {
            ghostIncident.condemn(combo)?.also { ghostIncident = it.incident }
        } ?: run {
            val jam = GhostEntryGuard.isCloudflareRoadJam(
                ghostIncident.avoidance, ghostIncident.condemnations,
            )
            LivingLog.log(
                "ENTRY", "ghost incident budget spent, nobody condemned",
                mapOf(
                    "reason" to reason,
                    "condemnations" to ghostIncident.condemnations.toString(),
                    "roadClass" to GhostEntryGuard.roadClass(
                        GhostEntryGuard.Verdict.GHOST,
                        ghostIncident.avoidance, ghostIncident.condemnations,
                    ).name.lowercase(),
                ) + comboFields(combo),
            )
            if (jam) {
                narrate(
                    "Road to Cloudflare jammed, not your network",
                    StepKind.ENTRY, StepTone.WARN,
                )
            }
            return CondemnResult.BUDGET_SPENT
        }
        aimGhostLead(combo, outcome.lead)
        if (outcome.alreadyCondemned) {
            LivingLog.log(
                "ENTRY", "ghost combination already condemned in this incident, escape stands",
                mapOf(
                    "reason" to reason,
                    "lead" to outcome.lead.name.lowercase(),
                    "condemnations" to outcome.incident.condemnations.toString(),
                ) + comboFields(combo),
            )
            return CondemnResult.ALREADY_CONDEMNED
        }
        ghostRxBaselineBytes = trafficDownTotalBytes
        if (outcome.firstRecord) {
            appContext?.let { AetherSupervisor.noteGhostCombination(it, combo) }
        }
        val next = outcome.incident.avoidance
        LivingLog.log(
            "ENTRY", "ghost entry combination condemned for this incident",
            mapOf(
                "reason" to reason,
                "lead" to outcome.lead.name.lowercase(),
                "ghostExact" to next.exact.size.toString(),
                "ghostNames" to next.condemnedNames.size.toString(),
                "condemnations" to outcome.incident.condemnations.toString(),
                "entryRttMs" to AetherSupervisor.entryRttMs().toString(),
                "rxBaselineBytes" to ghostRxBaselineBytes.toString(),
            ) + comboFields(combo),
        )
        narrate(
            if (outcome.lead == GhostEntryGuard.Lead.SAME_CARRIER) {
                "Entry road not carrying data, trying another gateway"
            } else {
                "Entry road not carrying data, trying another name"
            },
            StepKind.ENTRY, StepTone.WARN,
        )
        return CondemnResult.CONDEMNED
    }

    /** Bounded escape ghosted on both carriers, outside alive. */
    private fun ghostRoadJam(): Boolean = GhostEntryGuard.isCloudflareRoadJam(
        ghostIncident.avoidance, ghostIncident.condemnations,
    )

    /**
     * The core stands pre-proof on a peer this incident
     * condemned, by listener or by poll at a proof gate. The
     * standing name is not condemned for this and no ghost
     * is recorded: the entry restarts under the same
     * avoidance, bounded per incident, exactly as the
     * greeting-time rejection rescans the same name. While
     * another owner holds the chain the restart is owed and
     * drains after it; before serving the caller owns the
     * rescan and only the bound is spent here.
     */
    private fun noteCondemnedPeerStanding(
        gen: Int,
        combo: GhostEntryGuard.Combination,
        source: String,
    ): Boolean {
        val key = gen.toString() + "|" + entrySpawnGen.get() + "|" +
            combo.carrier + "|" + combo.sni + "|" + combo.fingerprint +
            "|" + (combo.peer ?: "scan")
        synchronized(ghostIncidentLock) {
            if (key == lastCondemnedMoveKey) return true
            if (condemnedMoveRestarts >= INCIDENT_MAX_VERDICTS * 2) {
                LivingLog.log(
                    "ENTRY", "condemned peer move restart bound spent, standing",
                    mapOf("source" to source, "restarts" to condemnedMoveRestarts.toString()) +
                        comboFields(combo),
                )
                return false
            }
            lastCondemnedMoveKey = key
            condemnedMoveRestarts++
        }
        LivingLog.log(
            "ENTRY", "standing on condemned peer before proof, restart under same avoidance",
            mapOf(
                "source" to source,
                "restarts" to condemnedMoveRestarts.toString(),
            ) + comboFields(combo),
        )
        if (!sessionAlive(gen) || networkDown || !tunUp || !servingPhase()) return true
        if (switching.get() || recoveringEntry.get() || reloading.get()) {
            entryRestartPending.set(true)
            return true
        }
        narrate("Entry gateway rejected, reconnecting", StepKind.ENTRY, StepTone.WARN)
        thread(name = "wayout-entry-recovery", isDaemon = true) {
            recoverEntry(gen, "Entry gateway rejected, reconnecting")
            if (sessionAlive(gen) && servingPhase() && !networkDown) {
                startWatcher(gen, "condemned peer restart finished")
            }
        }
        return true
    }

    private fun onCondemnedPeerMove(gen: Int, combo: GhostEntryGuard.Combination) {
        if (!sessionAlive(gen)) return
        noteCondemnedPeerStanding(gen, combo, "listener")
    }

    /**
     * Poll the standing condemned peer at a proof gate, so a
     * move the listener missed still cannot be proved
     * through, clear the incident, or condemn a new name.
     * True when the gate must refuse the proof.
     */
    private fun pollCondemnedPeer(gen: Int, source: String): Boolean {
        val combo = AetherSupervisor.standingCondemnedPeer() ?: return false
        noteCondemnedPeerStanding(gen, combo, source)
        return true
    }

    /**
     * Bounded wait on a jammed Cloudflare road: Mullvad's
     * establish backoff (4 s, 8 s cap steps), at most
     * MAX_JAM_WAITS_PER_INCIDENT waits in the incident, then
     * the phase stops and reports the jam. Avoidance stands
     * through the wait, so the retry scans or escapes, it
     * never insists on the remembered combination again. No
     * probing runs inside the wait; received traffic, a
     * network drop or session end cut it short.
     */
    private fun roadJamWait(gen: Int): Boolean {
        val waited = synchronized(ghostIncidentLock) {
            ghostIncident.noteJamWait()?.also { ghostIncident = it }
        } ?: return false
        val delayMs = minOf(
            INITIAL_ESTABLISH_TIMEOUT_MS * waited.jamWaits, PING_TIMEOUT_MS,
        )
        LivingLog.log(
            "ENTRY", "cloudflare road jam, bounded backoff wait",
            mapOf(
                "jamWaits" to waited.jamWaits.toString(),
                "delayMs" to delayMs.toString(),
                "condemnations" to waited.condemnations.toString(),
            ),
        )
        narrate("Road to Cloudflare jammed, waiting", StepKind.ENTRY, StepTone.WARN)
        var sleptMs = 0L
        while (sleptMs < delayMs) {
            if (!sessionAlive(gen) || networkDown) return false
            if (tunUp && lastReceivedFlowMs > 0L &&
                nowMs() - lastReceivedFlowMs <= HEARTBEAT_PING_INTERVAL_MS
            ) {
                return true
            }
            try {
                Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            sleptMs += CONNECTIVITY_CHECK_INTERVAL_MS
        }
        return sessionAlive(gen) && !networkDown
    }

    /**
     * Three-leg ghost classification, sequential only: the
     * entry-alone witness first, and only when it fails on
     * every host, the outside-tunnel witness (1.1.1.1,
     * 8.8.8.8, 9.9.9.9, one connect at a time, stop at first
     * success). Never beside live serving unless the caller
     * already holds the entry witness. The binding was
     * captured before the phase that produced the shape and
     * is re-checked after each witness: ground that moved
     * defers with its reason named, it never condemns
     * whatever stands now. A standing condemned peer whose
     * exact combination is not recorded defers too: the
     * escape restart under the same avoidance owns it, and
     * the standing name is never condemned for a peer move.
     */
    private fun classifyGhost(
        gen: Int,
        binding: GhostBinding?,
        reason: String,
        knownEntryWitness: Boolean? = null,
        entryWitnessKnown: Boolean = false,
        knownEntryLegs: String = "entry:not-judged",
    ): GhostClassification {
        val result = classifyGhostInner(
            gen, binding, reason, knownEntryWitness, entryWitnessKnown, knownEntryLegs,
        )
        if (binding != null && binding.strongZeroShape) {
            logIncidentVerdict(gen, binding, reason, result)
        }
        return result
    }

    private fun logIncidentVerdict(
        gen: Int,
        binding: GhostBinding,
        reason: String,
        result: GhostClassification,
    ) {
        val verdict = result.verdict
        val outside = result.outside
        // Honest road class: a defer for stale evidence, a
        // busy gate or a condemned peer says nothing about
        // the user network, so it never reads as unknown
        // outside road. Only an outside witness that could
        // not answer earns that class.
        val road = if (verdict == GhostEntryGuard.Verdict.DEFER &&
            result.deferReason != "outside-unknown"
        ) {
            GhostEntryGuard.RoadClass.NO_VERDICT
        } else {
            GhostEntryGuard.roadClass(
                verdict, ghostIncident.avoidance, ghostIncident.condemnations,
            )
        }
        val layer = when (road) {
            GhostEntryGuard.RoadClass.ENTRY_COMBINATION_GHOST -> "entry"
            GhostEntryGuard.RoadClass.CLOUDFLARE_ROAD_JAM -> "cloudflare-road"
            GhostEntryGuard.RoadClass.USER_NETWORK_DEAD,
            GhostEntryGuard.RoadClass.USER_NETWORK_UNKNOWN -> "outside"
            GhostEntryGuard.RoadClass.EXIT_POOL_SUSPECT -> "exit-pool"
            GhostEntryGuard.RoadClass.NO_VERDICT -> "unknown"
        }
        val capture = binding.capture
        val boundNow = bindingBound(binding)
        val rxDelta = ghostRxDeltaBytes()
        val dataProved = binding.proved > 0 || rxDelta >= GhostEntryGuard.RX_PROOF_BYTES
        val zeroLeg = if (binding.strongZeroShape && binding.proved == 0) "pass" else "weak"
        val entryLeg = when (result.entryWitness) {
            true -> "alive"
            false -> "dead"
            null -> "unknown"
        }
        val outsideLeg = outside?.state?.name?.lowercase() ?: "not-judged"
        val memoryFields = if (boundNow) {
            appContext?.let { AetherSupervisor.memoryEvidence(it) }
                ?: mapOf("memLead" to "unknown")
        } else {
            mapOf("memLead" to "stale-binding")
        }
        LivingLog.log(
            "INCIDENT", "verdict",
            mapOf(
                "incidentId" to ("g" + gen + "-e" + ownershipEpoch.get() +
                    "-c" + ghostIncident.condemnations),
                "gen" to gen.toString(),
                "epoch" to ownershipEpoch.get().toString(),
                "condemnations" to ghostIncident.condemnations.toString(),
                "layer" to layer,
                "roadClass" to road.name.lowercase(),
                "verdict" to verdict.name.lowercase(),
                "deferReason" to (result.deferReason ?: "none"),
                "reason" to reason,
                "kind" to binding.kind,
                "tested" to binding.tested.toString(),
                "proved" to binding.proved.toString(),
                "poolSize" to binding.poolSize.toString(),
                "soleExact" to binding.soleExact.toString(),
                "strongZeroShape" to binding.strongZeroShape.toString(),
                "bound" to boundNow.toString(),
                "spawnGen" to (capture?.entrySpawnGen?.toString() ?: "-1"),
                "evidenceAgeMs" to if (binding.evidenceAtMs > 0L) {
                    (nowMs() - binding.evidenceAtMs).toString()
                } else {
                    "-1"
                },
                "tunnelValidations" to
                    (capture?.tunnelValidations?.toString() ?: "-1"),
                "tunnelValidationsNow" to
                    AetherSupervisor.tunnelDeathEvidence().second.toString(),
                "tunnelDeaths" to (capture?.tunnelDeaths?.toString() ?: "-1"),
                "entryLegs" to result.entryLegs,
                "outside" to outsideLeg,
                "outsideMs" to (outside?.latencyMs?.toString() ?: "-1"),
                "outsideAttempts" to (outside?.attempts ?: "none"),
                "sessionDownBytes" to trafficDownTotalBytes.toString(),
                "sessionUpBytes" to trafficUpTotalBytes.toString(),
                "rxBaselineBytes" to ghostRxBaselineBytes.toString(),
                "rxDeltaBytes" to rxDelta.toString(),
                "dataPlane" to if (dataProved) "proven" else "unproven",
                "legs" to ("(zero:" + zeroLeg + ",entry:" + entryLeg +
                    ",outside:" + outsideLeg + ")"),
                "confidence" to when {
                    verdict == GhostEntryGuard.Verdict.GHOST &&
                        outside != null && boundNow -> "high"
                    verdict == GhostEntryGuard.Verdict.WAIT_OUTSIDE && boundNow -> "high"
                    verdict == GhostEntryGuard.Verdict.ENTRY_ALIVE &&
                        (binding.proved > 0 || result.entryWitness == true) -> "high"
                    result.entryWitness == false && boundNow -> "medium"
                    else -> "low"
                },
                "tun" to tunUp.toString(),
                "dns" to if (tunUp) "tun-172.19.0.2" else "not-reached",
                "phase" to phase.name,
            ) + comboFields(capture?.combination) +
                networkFields(capture?.networkKey) + memoryFields,
        )
    }

    private fun classifyGhostInner(
        gen: Int,
        binding: GhostBinding?,
        reason: String,
        knownEntryWitness: Boolean? = null,
        entryWitnessKnown: Boolean = false,
        knownEntryLegs: String = "entry:not-judged",
    ): GhostClassification {
        fun result(
            verdict: GhostEntryGuard.Verdict,
            outside: NetworkWitness.Verdict? = null,
            entryWitness: Boolean? = null,
            entryLegs: String = "entry:not-judged",
            deferReason: String? = null,
        ) = GhostClassification(verdict, outside, binding, entryWitness, entryLegs, deferReason)
        if (!sessionAlive(gen) || networkDown) {
            return result(
                GhostEntryGuard.Verdict.NO_VERDICT,
                deferReason = if (networkDown) "network-down" else "session-ended",
            )
        }
        if (binding == null) {
            return result(GhostEntryGuard.Verdict.DEFER, deferReason = "no-binding")
        }
        if (binding.proved > 0) {
            return result(
                GhostEntryGuard.Verdict.ENTRY_ALIVE,
                entryWitness = knownEntryWitness,
                entryLegs = knownEntryLegs,
            )
        }
        if (!binding.strongZeroShape) {
            return result(GhostEntryGuard.Verdict.NO_VERDICT, deferReason = "weak-shape")
        }
        if (binding.capture == null) {
            return result(GhostEntryGuard.Verdict.DEFER, deferReason = "no-combination")
        }
        if (binding.capture.sessionGen != gen || !bindingBound(binding)) {
            return result(GhostEntryGuard.Verdict.DEFER, deferReason = "stale-evidence")
        }
        // Standing condemned peer, exact combination not
        // recorded: a scan or core move landed on a peer
        // this incident condemned. Restart under the same
        // avoidance, never condemn the standing name. An
        // exact recorded combination classifies normally,
        // so its duplicate verdict escapes as already
        // condemned instead of deferring forever.
        val standing = AetherSupervisor.standingCondemnedPeer()
        if (standing != null && standing !in ghostIncident.recorded) {
            noteCondemnedPeerStanding(gen, standing, "classify:$reason")
            return result(
                GhostEntryGuard.Verdict.DEFER,
                deferReason = "condemned-peer",
            )
        }
        if (servingRunning() && !entryWitnessKnown) {
            return result(GhostEntryGuard.Verdict.NO_VERDICT, deferReason = "serving-live")
        }
        val witness = if (entryWitnessKnown) {
            EntryWitness(knownEntryWitness, knownEntryLegs)
        } else {
            entryAliveWitnessDetail()
        }
        if (!bindingBound(binding)) {
            return result(
                GhostEntryGuard.Verdict.DEFER,
                entryWitness = witness.alive,
                entryLegs = witness.legs,
                deferReason = "stale-evidence",
            )
        }
        if (witness.alive != false) {
            return result(
                GhostEntryGuard.classify(
                    strongZeroShape = true, proved = 0,
                    entryWitness = witness.alive, outside = null,
                ),
                entryWitness = witness.alive,
                entryLegs = witness.legs,
                deferReason = if (witness.alive == null) "gate-busy" else null,
            )
        }
        val context = appContext ?: return result(
            GhostEntryGuard.Verdict.DEFER,
            entryWitness = false,
            entryLegs = witness.legs,
            deferReason = "no-context",
        )
        narrate("Checking network outside tunnel", StepKind.NET, StepTone.WARN)
        val outside = NetworkWitness.judge(context, PING_DELAY_MS)
        LivingLog.log(
            "NET", "outside network witness verdict",
            mapOf(
                "reason" to reason,
                "state" to outside.state.name,
                "target" to outside.target,
                "latencyMs" to outside.latencyMs.toString(),
                "attempts" to outside.attempts,
            ),
        )
        if (!bindingBound(binding)) {
            return result(
                GhostEntryGuard.Verdict.DEFER,
                outside = outside,
                entryWitness = false,
                entryLegs = witness.legs,
                deferReason = "stale-evidence",
            )
        }
        val mapped = when (outside.state) {
            NetworkWitness.State.ONLINE -> GhostEntryGuard.Outside.ONLINE
            NetworkWitness.State.ONLINE_SLOW -> GhostEntryGuard.Outside.ONLINE_SLOW
            NetworkWitness.State.OFFLINE_DEAD,
            NetworkWitness.State.INTERNATIONAL_DEAD -> GhostEntryGuard.Outside.DEAD
            NetworkWitness.State.UNKNOWN -> GhostEntryGuard.Outside.UNKNOWN
        }
        val verdict = GhostEntryGuard.classify(
            strongZeroShape = true, proved = 0,
            entryWitness = false, outside = mapped,
        )
        return result(
            verdict,
            outside = outside,
            entryWitness = false,
            entryLegs = witness.legs,
            deferReason = if (verdict == GhostEntryGuard.Verdict.DEFER) {
                "outside-unknown"
            } else {
                null
            },
        )
    }

    /**
     * Shitty-network waiting (user order 2026-12-14): the
     * outside-tunnel witness (NetworkWitness, mirarr copied
     * sequential) judged every witness dead in two rounds,
     * so the app stops burning battery scanning a dead road
     * and waits plainly instead of failing. One meaning per
     * state, same family as networkDown: while this stands,
     * the watcher suspends, wake rechecks skip, no probe
     * competes, stale numbers clear. It is temporary by
     * construction: backoff re-witnesses on Mullvad's
     * establish sequence (4 s, 8 s, 15 s cap, the incident
     * sequence above), and any received traffic, network
     * ground change or session end clears it at once. The
     * witness is invoked only at repeated-tunnel-failure
     * gates, never beside live traffic, never routine.
     */
    private val networkShitWaiting = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * One witness wait and the outcome its leader reached.
     * Joiners read the leader's outcome whole: a leader that
     * judged the outside road online means the fault is ours,
     * and a joiner reporting RECOVERED there would retry the
     * tunnel road on a verdict nobody reached.
     */
    private class WitnessWait {
        @Volatile
        var outcome: ShitWait? = null
    }

    private val witnessWaitRef =
        java.util.concurrent.atomic.AtomicReference<WitnessWait?>(null)

    private enum class ShitWait {
        /** Witness answered again; retry the tunnel road. */
        RECOVERED,

        /** Outside road lives; the fault is ours, fail honestly. */
        ONLINE_FAULT_OURS,

        /** Device network went down; the offline road owns it. */
        NETWORK_DOWN,

        /** Session ended while judging or waiting. */
        SESSION_ENDED,
    }

    /**
     * Judge the outside road after repeated tunnel failure,
     * and if it is dead, wait it out with backoff instead
     * of failing. Blocks the calling gate thread, which is
     * the point: that gate's probing stops while waiting,
     * no competing probes anywhere. Single-flight: a second
     * gate arriving while waiting joins the same wait by
     * polling the flag, never a second witness.
     */
    private fun witnessAndWait(
        gen: Int,
        reason: String,
        preJudged: NetworkWitness.Verdict? = null,
    ): ShitWait {
        val context = appContext ?: return ShitWait.ONLINE_FAULT_OURS
        if (!sessionAlive(gen)) return ShitWait.SESSION_ENDED
        if (networkDown) return ShitWait.NETWORK_DOWN
        val mine = WitnessWait()
        if (!witnessWaitRef.compareAndSet(null, mine)) {
            val leader = witnessWaitRef.get()
            if (leader == null) {
                // Leader finished between the claim and the
                // read; judge fresh instead of guessing.
                return witnessAndWait(gen, reason, preJudged)
            }
            LivingLog.log("NET", "network witness already waiting, joining", mapOf("reason" to reason))
            while (leader.outcome == null) {
                if (!sessionAlive(gen)) return ShitWait.SESSION_ENDED
                if (networkDown) return ShitWait.NETWORK_DOWN
                try {
                    Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ShitWait.SESSION_ENDED
                }
            }
            val outcome = leader.outcome!!
            return when {
                !sessionAlive(gen) -> ShitWait.SESSION_ENDED
                networkDown -> ShitWait.NETWORK_DOWN
                // The leader's session ended or its network
                // dropped, neither says anything about this
                // caller's road: judge fresh.
                outcome == ShitWait.SESSION_ENDED ||
                    outcome == ShitWait.NETWORK_DOWN ->
                    witnessAndWait(gen, reason, preJudged)
                else -> outcome
            }
        }
        networkShitWaiting.set(true)
        var outcome = ShitWait.ONLINE_FAULT_OURS
        try {
            outcome = witnessAndWaitLeader(gen, reason, preJudged, context)
            return outcome
        } finally {
            mine.outcome = outcome
            witnessWaitRef.compareAndSet(mine, null)
            networkShitWaiting.set(false)
        }
    }

    private fun witnessAndWaitLeader(
        gen: Int,
        reason: String,
        preJudged: NetworkWitness.Verdict?,
        context: Context,
    ): ShitWait {
        try {
            narrate("Checking network outside tunnel", StepKind.NET, StepTone.WARN)
            // A caller that already judged the outside road
            // for ghost classification hands its verdict in:
            // the sequential witnesses never run twice for
            // one failure.
            val verdict = preJudged ?: NetworkWitness.judge(context, PING_DELAY_MS)
            LivingLog.log(
                "NET", "outside network witness verdict",
                mapOf(
                    "reason" to reason,
                    "state" to verdict.state.name,
                    "target" to verdict.target,
                    "latencyMs" to verdict.latencyMs.toString(),
                    "attempts" to verdict.attempts,
                ),
            )
            if (!sessionAlive(gen)) return ShitWait.SESSION_ENDED
            if (networkDown) return ShitWait.NETWORK_DOWN
            when (verdict.state) {
                NetworkWitness.State.ONLINE, NetworkWitness.State.UNKNOWN ->
                    return ShitWait.ONLINE_FAULT_OURS
                NetworkWitness.State.ONLINE_SLOW -> {
                    narrate("Network slow outside tunnel too", StepKind.NET, StepTone.WARN)
                    return ShitWait.ONLINE_FAULT_OURS
                }
                NetworkWitness.State.OFFLINE_DEAD,
                NetworkWitness.State.INTERNATIONAL_DEAD -> Unit
            }
            // Dead outside too: plain waiting, stale numbers
            // cleared like the offline road. Counters reset
            // so recovery is not failed by the wait, but the
            // ghost incident survives whole: avoidance still
            // blocks the remembered ghost after recovery and
            // a recorded combination is never recorded again
            // as a second incident.
            clearOfflineNumbers()
            resetIncident(preserveGhost = true)
            narrate(
                if (verdict.state == NetworkWitness.State.INTERNATIONAL_DEAD) {
                    "International network unreachable, waiting"
                } else {
                    "Network unreachable outside tunnel, waiting"
                },
                StepKind.NET, StepTone.WARN,
            )
            fireStateListener()
            var delayMs = INITIAL_ESTABLISH_TIMEOUT_MS
            while (true) {
                var sleptMs = 0L
                while (sleptMs < delayMs) {
                    if (!sessionAlive(gen)) return ShitWait.SESSION_ENDED
                    if (networkDown) return ShitWait.NETWORK_DOWN
                    // Real received traffic is proof the road
                    // lives, whatever the witness said: clear
                    // the verdict at once, never wait over a
                    // working chain.
                    if (tunUp && lastReceivedFlowMs > 0L &&
                        nowMs() - lastReceivedFlowMs <= HEARTBEAT_PING_INTERVAL_MS
                    ) {
                        LivingLog.log("NET", "network waiting cleared by received traffic")
                        return ShitWait.RECOVERED
                    }
                    try {
                        Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return ShitWait.SESSION_ENDED
                    }
                    sleptMs += CONNECTIVITY_CHECK_INTERVAL_MS
                }
                if (NetworkWitness.probeOnce(context)) {
                    LivingLog.log("NET", "outside network witness recovered", mapOf("reason" to reason))
                    narrate("Network back", StepKind.NET, StepTone.GOOD)
                    return ShitWait.RECOVERED
                }
                delayMs = minOf(delayMs * ESTABLISH_TIMEOUT_MULTIPLIER, PING_TIMEOUT_MS)
            }
        } finally {
            // The claim owner publishes the outcome and
            // clears the wait; the leader body only judges.
        }
    }

    /** Offline honesty: stale ping and rates never stand while the network is down. */
    private fun clearOfflineNumbers() {
        pingMs = -1
        trafficDownRate = ""
        trafficUpRate = ""
    }

    private fun clearTrafficNumbers() {
        clearOfflineNumbers()
        trafficDownTotal = ""
        trafficUpTotal = ""
        trafficDownTotalBytes = 0L
        trafficUpTotalBytes = 0L
        trafficDownBps = 0L
        trafficUpBps = 0L
        lastReceivedFlowMs = 0L
        clearTrafficRing()
    }

    /** Last automatic cleanness failure per identity key, for failure backoff. */
    private val cleannessFailAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // ------------------------------------------------- generations and intent
    // Three different counters, three different questions. sessionGen:
    // which connect session owns the cores. ownershipEpoch: which actor
    // inside that session may serve or switch. powerIntentGen: which
    // user push (key, tile, notification, always-on) stands. Confusing
    // them resurrects stale work over a newer owner.

    private val sessionGen = AtomicInteger(0)

    fun sessionGeneration(): Int = sessionGen.get()

    // Power intent, generation claimed (user order 2026-12-16):
    // every surface that can start or stop WayOut, main key,
    // tile, notification, system always-on, claims the next
    // generation with its desired state. The latest claim is
    // the only intent that stands, so repeated consecutive
    // pushes, however fast or slow the teardown behind them,
    // resolve to the last push and never to a stale retry of
    // an earlier one. The service lifecycle generation then
    // executes exactly that intent: a start behind teardown
    // is recorded pending, a stop cancels the pending start.
    private val powerIntentLock = Any()
    private val powerIntentGen = AtomicInteger(0)

    @Volatile
    var powerDesiredActive: Boolean = false
        private set

    fun powerIntentGeneration(): Int = powerIntentGen.get()

    /**
     * Claims [active] as the standing power intent and returns
     * its generation. A caller that already claimed (the main
     * key paints first, then sends the service intent) passes
     * its [generation] back so the service claim is the same
     * claim, never a second one; a stale generation cannot
     * move the standing intent backward.
     */
    fun claimPowerIntent(active: Boolean, generation: Int? = null): Int =
        synchronized(powerIntentLock) {
            if (generation == null) {
                powerDesiredActive = active
                powerIntentGen.incrementAndGet()
            } else if (generation >= powerIntentGen.get()) {
                powerIntentGen.set(generation)
                powerDesiredActive = active
                generation
            } else {
                powerIntentGen.get()
            }
        }

    /**
     * The one engine lifecycle lock. Prepare claim and
     * shutdown claim are atomic under it, ownership judged
     * before any shared state moves, and shutdown holds it
     * through core and entry stop. PattNG holds startLock
     * through releaseAfterStoppedReload so no start begins
     * while cores stop; named adaptation: prepare body runs
     * outside the lock, because a stop must claim and cancel
     * a long prepare, and its stale cleanup re-enters the
     * lock to stop whatever it started after the shutdown.
     */
    private val lifecycleLock = Any()

    /** Last prepare generation claimed; stale cleanup acts only for this one. */
    private var activeGen = 0

    /** Prepare generation still running, 0 when none. */
    private var prepareInFlightGen = 0

    /** Thread running prepareBody, interrupted by shutdown so a dying prepare actually dies. */
    @Volatile
    private var prepareThread: Thread? = null

    /** Shutdown claimed but teardown not finished; a reconnect waits for it, bounded. */
    @Volatile
    private var shutdownInFlight = false

    @Volatile
    private var connectFloor = 0

    private fun noteConnectFloor(value: Int) {
        if (value > connectFloor) connectFloor = value
    }

    val connectPercent: Int
        get() = when (phase) {
            Phase.CONNECTED -> 100
            Phase.PROVING -> maxOf(connectFloor, 85)
            Phase.TESTING -> maxOf(connectFloor, 45)
            Phase.LIST -> maxOf(connectFloor, 30)
            Phase.ENTRY -> maxOf(connectFloor, 5)
            Phase.FAILED -> connectFloor
            Phase.OFF -> 0
        }

    @Volatile
    private var connectedSinceMs = 0L
    @Volatile private var sessionStartedMs = 0L

    val connectedAtMs: Long
        get() = connectedSinceMs

    @Volatile
    var stateListener: (() -> Unit)? = null

    private fun fireStateListener() {
        val listener = stateListener ?: return
        runCatching { listener() }
    }

    private fun sessionAlive(gen: Int): Boolean = !stopped && gen == sessionGen.get()

    /** Serving core running; a throwing query reads as running, so probing refuses safe. */
    private fun servingRunning(): Boolean =
        runCatching { CoreManager.isServingRunning() }.getOrDefault(true)

    /** Entry process running; a throwing query reads as down, recovery decides. */
    private fun entryRunning(): Boolean =
        runCatching { AetherSupervisor.isRunning() }.getOrDefault(false)

    // Core ownership by session generation (finding 1): every
    // serving start runs under coreStartLock with the alive
    // check inside it, and prepare and shutdown claim their
    // generation under the same lock, so a stale serve can
    // never start over a newer session in ENTRY or TESTING,
    // and a stale stop only stops a core its own generation
    // started, never the newer session's. Entry starts are
    // long and cannot hold the lock; they stamp the owner
    // before starting and stop after starting only while
    // still the stamped owner.
    private val coreStartLock = Any()

    @Volatile
    private var servingOwnerGen = 0

    @Volatile
    private var entryOwnerGen = 0

    private fun startServingOwned(
        gen: Int,
        awake: List<ProxyCandidate>,
        routing: Boolean,
        reason: String,
        warpOnly: Boolean = false,
    ): Boolean = synchronized(coreStartLock) {
        if (!sessionAlive(gen)) {
            LivingLog.log("CHAIN", "serving start refused, stale session", mapOf("reason" to reason))
            return@synchronized false
        }
        servingOwnerGen = gen
        val result = runCatching {
            if (warpOnly) {
                CoreManager.startServingWarpOnly(routing, reason)
            } else {
                CoreManager.startServing(awake, routing, reason)
            }
        }
            .getOrElse { e ->
                LivingLog.log(
                    "CHAIN", "serving start threw, counted failed",
                    mapOf(
                        "reason" to reason,
                        "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                    ),
                )
                CoreManager.ServingStartResult(false)
            }
        if (result.started) {
            // Actual shape, not the requested one: routing
            // state follows the build that landed, LAN posture
            // reads the inbound that really stands, and every
            // fallback drop is narrated plainly once.
            sessionRouting = result.routingActive
            val dropped = buildList {
                if (result.droppedLan) add("LAN sharing")
                if (result.droppedManualBypass) add("manual bypass list")
                if (result.droppedManualGeo) add("manual geo entries")
                if (result.droppedRouting) add("routing")
            }
            if (dropped.isNotEmpty()) {
                LivingLog.log(
                    "CHAIN", "serving started without dropped pieces",
                    mapOf(
                        "dropped" to dropped.joinToString(","),
                        "reason" to reason,
                    ),
                )
                narrate(
                    "Serving without " + dropped.joinToString(", "),
                    StepKind.WARN, StepTone.WARN,
                )
            }
            if (result.lanIncluded) {
                appContext?.let { ctx ->
                    LivingLog.log(
                        "APP", "local network proxy sharing actual at serving start",
                        mapOf(
                            "auth" to lanAuthEffective(ctx).toString(),
                            "port" to lanPort(ctx).toString(),
                            "reason" to reason,
                        ),
                    )
                }
            }
        }
        result.started
    }

    private fun stopServingIfOwned(gen: Int, reason: String): Boolean =
        synchronized(coreStartLock) {
            if (servingOwnerGen != gen) {
                LivingLog.log(
                    "CHAIN", "stale serving stop skipped, newer session owns core",
                    mapOf("reason" to reason),
                )
                return@synchronized false
            }
            // Owner clears only on a confirmed stop: clearing
            // first made an unconfirmed stop unretryable by
            // its owner, the retry reading as stale beside a
            // core still running.
            val stopped = runCatching {
                CoreManager.stopServing(reason)
            }.getOrDefault(false)
            if (stopped) {
                servingOwnerGen = 0
            } else {
                LivingLog.log(
                    "CHAIN", "serving stop unconfirmed, owner kept for retry",
                    mapOf("reason" to reason),
                )
            }
            stopped
        }

    /**
     * Current owner tears its own serving core down before a
     * checked batch. True only on a confirmed stop: a caller
     * about to probe beside the core must know whether the
     * core really went down.
     */
    private fun stopServingForTeardown(reason: String): Boolean =
        synchronized(coreStartLock) {
            val stopped = runCatching {
                CoreManager.stopServing(reason)
            }.getOrDefault(false)
            if (stopped) {
                servingOwnerGen = 0
            } else {
                LivingLog.log(
                    "CHAIN", "serving teardown stop unconfirmed, core may still run",
                    mapOf("reason" to reason),
                )
            }
            stopped
        }

    private fun startEntryOwned(
        gen: Int,
        context: Context,
        reason: String,
        forgetRememberedGateway: Boolean = false,
        scanRoad: Boolean = false,
        verifiedScan: Boolean = false,
        carrierOverride: AetherSupervisor.Carrier? = null,
        candidateOnly: Boolean = false,
        totalBudgetMs: Long? = null,
    ): Boolean {
        if (!sessionAlive(gen)) return false
        entryOwnerGen = gen
        // New spawn ground: evidence captured under the old
        // spawn defers from here, and an escape restart
        // rebases ghost received proof, so bytes from the
        // old road never clear the incident.
        entrySpawnGen.incrementAndGet()
        if (!ghostIncident.avoidance.isEmpty) {
            ghostRxBaselineBytes = trafficDownTotalBytes
        }
        val started = runCatching {
            AetherSupervisor.start(
                context, reason,
                // Ghost avoidance owns the escape lead and the
                // peer list; the generic forget flip would
                // clear the next proven peer and oscillate.
                forgetRememberedGateway =
                    forgetRememberedGateway && ghostIncident.avoidance.isEmpty,
                avoidance = ghostIncident.avoidance,
                escapeLeadCarrier = ghostLeadCarrier,
                // Scan road, PattNG session-versus-scan split
                // adapted: ghost escape, selection rescan and
                // forget-remembered look afresh with
                // --no-quick-reconnect; normal connect and
                // plain recovery keep the remembered ring.
                // Verified scan only on a ghost escape.
                scanRoad = scanRoad || forgetRememberedGateway ||
                    !ghostIncident.avoidance.isEmpty,
                verifiedScan = verifiedScan ||
                    !ghostIncident.avoidance.isEmpty,
                // A preferred carrier is a WARP-only order:
                // the chained road always starts automatic, so
                // a stored protocol can never slow or narrow a
                // normal connect.
                preferredCarrier = when {
                    carrierOverride != null -> carrierOverride
                    // Gaming fast connect: preferred protocol,
                    // else one explored alternate, else the
                    // learned winner on this network. Normal
                    // chained and WARP starts keep their exact
                    // standing roads and speed.
                    isWarpOnly() && gamingMode(context) ->
                        gamingLeadCarrier(context)
                    isWarpOnly() -> preferredCarrier(context)
                    else -> null
                },
                candidateOnlyCarrier = if (candidateOnly) {
                    carrierOverride
                } else {
                    null
                },
                totalBudgetMs = totalBudgetMs,
            )
        }
            .getOrElse { e ->
                LivingLog.log(
                    "ENTRY", "entry start threw, counted failed",
                    mapOf(
                        "reason" to reason,
                        "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                    ),
                )
                false
            }
        if (!sessionAlive(gen)) stopEntryIfOwned(gen, "$reason finished after session ended")
        return started
    }

    private fun stopEntryIfOwned(gen: Int, reason: String): Boolean {
        if (entryOwnerGen != gen) {
            LivingLog.log(
                "ENTRY", "stale entry stop skipped, newer session owns entry",
                mapOf("reason" to reason),
            )
            return false
        }
        entryOwnerGen = 0
        entrySpawnGen.incrementAndGet()
        runCatching { AetherSupervisor.stop(reason) }
        return true
    }

    private fun bumpEpoch(reason: String): Int {
        val callerFn = LivingLog.callerName(1)
        val next = ownershipEpoch.incrementAndGet()
        LivingLog.log(
            "STATE", "ownership epoch changed",
            mapOf(
                "epoch" to next.toString(), "reason" to reason,
                "callerFn" to callerFn,
            ) + stateFields(),
        )
        return next
    }

    private fun logCounters(event: String) {
        val (up, down) = runCatching { bridgeCounters() }.getOrDefault(-1L to -1L)
        LivingLog.log(
            "STATE", "counter snapshot",
            mapOf(
                "event" to event,
                "phase" to phase.name,
                "epoch" to ownershipEpoch.get().toString(),
                "gen" to sessionGen.get().toString(),
                "uploadBytes" to up.toString(),
                "downloadBytes" to down.toString(),
                "spares" to spareCount().toString(),
                "active" to (activeCandidate?.name ?: "none"),
                "pingMs" to pingMs.toString(),
                "networkDown" to networkDown.toString(),
                "switching" to switching.get().toString(),
                "spareEpoch" to spareEpoch.get().toString(),
                "watcherToken" to watcherGen.get().toString(),
                "spareAgesMs" to spareAgeMsField(),
                "bridge" to if (bridgeIsHev) "hev" else "zeptun",
                "servingRunning" to servingRunning().toString(),
                "aetherRunning" to entryRunning().toString(),
                "probeGateFree" to probeGate.availablePermits().toString(),
                "probeGateWaiting" to probeGate.queueLength.toString(),
                "coreDownTotalBytes" to trafficDownTotalBytes.toString(),
                "coreUpTotalBytes" to trafficUpTotalBytes.toString(),
            ),
        )
    }

    private inline fun <T> withRebuildLock(reason: String, block: () -> T): T {
        val waitStart = nowMs()
        rebuildLock.lock()
        try {
            val waited = nowMs() - waitStart
            if (waited >= CONNECTIVITY_CHECK_INTERVAL_MS) {
                LivingLog.log(
                    "LOCK", "rebuild lock acquired after wait",
                    mapOf("reason" to reason, "waitMs" to waited.toString()),
                )
            }
            val result = block()
            val held = nowMs() - waitStart - waited
            if (held >= PING_TIMEOUT_MS) {
                LivingLog.log(
                    "LOCK", "rebuild lock released after long hold",
                    mapOf("reason" to reason, "heldMs" to held.toString()),
                )
            }
            return result
        } finally {
            rebuildLock.unlock()
        }
    }

    private fun setPhase(p: Phase, status: String) {
        val from = phase
        phase = p
        statusLine = status
        narration = status
        recordStep(
            when (p) {
                Phase.ENTRY -> StepKind.ENTRY
                Phase.LIST -> StepKind.LIST
                Phase.TESTING -> StepKind.TEST
                Phase.PROVING -> StepKind.PROOF
                Phase.FAILED -> StepKind.WARN
                Phase.CONNECTED, Phase.OFF -> StepKind.STATE
            },
            when (p) {
                Phase.CONNECTED -> StepTone.GOOD
                Phase.FAILED -> StepTone.WARN
                else -> StepTone.NEUTRAL
            },
            status,
        )
        LivingLog.log(
            "APP", "phase $from -> $p",
            mapOf(
                "from" to from.name, "to" to p.name,
                "status" to status,
                "callerFn" to LivingLog.callerName(1),
                "tunUp" to tunUp.toString(),
            ) + stateFields(),
        )
        logCounters("phase $from -> $p")
        fireStateListener()
    }

    // ------------------------------------------------------------ narration

    @Volatile
    private var narration: String? = null

    val displayStatus: String
        get() = narration ?: statusLine

    private val historyLock = Any()
    private val history = ArrayDeque<NarrationStep>()
    private val endpointHistory =
        ArrayDeque<EntryEndpointHistoryPolicy.Record>()

    /**
     * Established entry endpoint rectangles for this
     * session, chronological, latest last and current.
     * Published only on proven standing entry, never at
     * connecting start. Memory only, same cap as the
     * narration history, cleared with it at prepare.
     */
    val entryEndpointHistory: List<EntryEndpointHistoryPolicy.Record>
        get() = synchronized(historyLock) { ArrayList(endpointHistory) }

    /**
     * Publishes one endpoint rectangle for the entry
     * carrying traffic now. Callers are proof points
     * only: connected on exit proof or watcher reply,
     * WARP and chained serve proof, proof retry landing,
     * gaming winner and restore. During a gaming
     * automatic search candidate entries stand briefly
     * to be measured; they publish nothing unless the
     * caller forces it for the winner or restored road,
     * so a poor or failed candidate never gets a
     * rectangle and the winner appends its own.
     */
    private fun publishEstablishedEntry(gen: Int, force: Boolean = false) {
        if (!sessionAlive(gen) || phase != Phase.CONNECTED) return
        if (gamingSearching && !force) return
        val text = entryStatusText() ?: return
        val record = EntryEndpointHistoryPolicy.Record(
            entryGeneration = entrySpawnGen.get(),
            text = text,
            atMs = System.currentTimeMillis(),
        )
        synchronized(historyLock) {
            val next = EntryEndpointHistoryPolicy.append(
                ArrayList(endpointHistory), record, HISTORY_CAP,
            )
            if (next.size == endpointHistory.size &&
                next.lastOrNull() == endpointHistory.lastOrNull()
            ) {
                return
            }
            endpointHistory.clear()
            endpointHistory.addAll(next)
        }
        LivingLog.log(
            "CHAIN", "established entry endpoint published",
            mapOf("entry" to text),
        )
    }

    val narrationHistory: List<NarrationStep>
        get() = synchronized(historyLock) { ArrayList(history) }

    private fun recordStep(kind: StepKind, tone: StepTone, text: String) {
        synchronized(historyLock) {
            if (history.lastOrNull()?.text == text) return
            history.addLast(NarrationStep(System.currentTimeMillis(), kind, tone, text))
            while (history.size > HISTORY_CAP) history.removeFirst()
        }
    }

    private fun clearHistory() {
        synchronized(historyLock) {
            history.clear()
            endpointHistory.clear()
        }
    }

    private val narrationGen = AtomicInteger(0)

    // One shared scheduler for narration revert and the
    // recovery and reload watchdogs: no thread spawned per
    // narration or per rebuild (finding 28).
    private val engineScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "wayout-engine-scheduler").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    private val narrationRevertFuture =
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<*>?>(null)

    private fun scheduleNarrationRevert(gen: Int, text: String) {
        narrationRevertFuture.getAndSet(
            engineScheduler.schedule(Runnable {
                if (gen != narrationGen.get() || phase != Phase.CONNECTED) return@Runnable
                if (watcherSuspicion || networkDown) {
                    scheduleNarrationRevert(gen, text)
                    return@Runnable
                }
                if (narration == text) {
                    narration = statusLine
                    fireStateListener()
                }
            }, HEARTBEAT_PING_INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS),
        )?.cancel(false)
    }

    private fun scheduleWatchdog(delayMs: Long, action: () -> Unit):
        java.util.concurrent.ScheduledFuture<*> =
        engineScheduler.schedule(Runnable { action() }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    private fun narrate(text: String, kind: StepKind = StepKind.STATE, tone: StepTone? = null) {
        // A FAILED reason stays visible (slice 3): later
        // narration from dying actors never overwrites it.
        if (phase == Phase.FAILED && text != statusLine) {
            LivingLog.log("APP", "narration held behind failure reason", mapOf("held" to text))
            return
        }
        narration = text
        recordStep(kind, tone ?: if (kind == StepKind.WARN) StepTone.WARN else StepTone.NEUTRAL, text)
        fireStateListener()
        // Transient narration reverts to Connected (slice 3)
        // after one Mullvad heartbeat interval, unless a newer
        // narration replaced it, the watcher still suspects a
        // stall, or the network is down, in which case the
        // warning stands and the check repeats.
        if (phase == Phase.CONNECTED && text != statusLine) {
            scheduleNarrationRevert(narrationGen.incrementAndGet(), text)
        } else {
            narrationGen.incrementAndGet()
            narrationRevertFuture.getAndSet(null)?.cancel(false)
        }
    }

    /** Record a step in the history without replacing the display line. */
    fun noteStep(text: String, kind: StepKind = StepKind.STATE) {
        recordStep(kind, StepTone.NEUTRAL, text)
        LivingLog.log("APP", text)
    }

    /** Settings saved while a session runs: say plainly when they land (slice 3). */
    fun narrateSettingsSaved() {
        if (phase == Phase.CONNECTED || phase == Phase.PROVING) {
            narrate("Settings saved, network changes apply at the next connection rebuild", StepKind.STATE)
        } else if (phase != Phase.OFF && phase != Phase.FAILED) {
            narrate("Settings saved, network changes apply at the next connection rebuild", StepKind.STATE)
        }
    }

    /** Favorites changed: spares verified from the old set are invalid (slice 3). */
    fun onFavoritesChanged() {
        if (isWarpOnly()) return
        if (selectedCountryCode == SAVED_CODE) {
            clearSpares("favorites changed")
        } else if (selectedCountryCode == null ||
            oneIdOf(selectedCountryCode) != null
        ) {
            // A Saved-only spare whose star was removed is no
            // longer an automatic member unless the list or a
            // manual config still carries it.
            pruneSparesToPool("favorites changed")
        }
    }

    /** Honest failure with a retained reason (slice 3), for service-side failures. */
    fun markFailed(reason: String) {
        if (phase != Phase.OFF) setPhase(Phase.FAILED, reason)
    }

    /**
     * Kill-switch failure hold, engine side: claim the
     * session dead for every actor (generation bumped,
     * stopped set, watcher and cores stopped) while the
     * service keeps the TUN and bridge standing, so traffic
     * stays held instead of leaking. Unlike [shutdown] the
     * bridges are never stopped here and the failure reason
     * stands; Retry is a fresh [prepare] against the same
     * TUN, Disconnect is the service teardown. Returns the
     * retained failure reason.
     */
    fun enterBlockingHold(): String {
        val reason = statusLine.ifBlank { "Failed" }
        var holdGen = 0
        synchronized(lifecycleLock) {
            if (blockingHold) return reason
            if (shutdownInFlight) {
                // Teardown already owns the session end; a
                // hold claiming over it would resurrect the
                // FAILED phase after shutdown lands OFF.
                LivingLog.log("APP", "blocking hold refused, shutdown in flight")
                return reason
            }
            blockingHold = true
            blockingHoldInFlight = true
            holdGen = sessionGen.get() + 1
            synchronized(coreStartLock) {
                sessionGen.incrementAndGet()
                stopped = true
            }
            pendingHandover.set(false)
            handoverDuringConnect.set(false)
            pendingSwitch.set(null)
            entryPausedOffline = false
            entryRestartPending.set(false)
            pendingReturnChanged = false
            resetIncident()
            switching.set(false)
            recoveringEntry.set(false)
            reloading.set(false)
            proofRetryClaim.set(0)
            wakeClaim.set(0)
            bumpEpoch("state transition")
            AetherSupervisor.deathListener = null
            AetherSupervisor.condemnedPeerMoveListener = null
            cancelAllBatches("kill switch blocking hold")
            val dyingPrepare = prepareThread
            if (dyingPrepare != null && dyingPrepare !== Thread.currentThread()) {
                dyingPrepare.interrupt()
            }
        }
        // Core stops outside the lifecycle lock, the shutdown
        // order: a serve in flight aborts on its generation
        // checks, and no stop here can deadlock a start that
        // is waiting to claim.
        runCatching { stopWatcher("kill switch blocking hold") }
        watcherThread = null
        // Stop results are read, never assumed: an
        // unconfirmed serving stop leaves the core running
        // behind the held TUN. Traffic still cannot leak
        // direct (the TUN and bridge stand), but the hold
        // must not claim cores stopped, and the owner stays
        // named so the retry prepare stops it for real.
        val servingStopped = runCatching {
            CoreManager.stopServing("kill switch blocking hold")
        }.getOrDefault(false)
        if (servingStopped) {
            synchronized(coreStartLock) { servingOwnerGen = 0 }
        }
        entryOwnerGen = 0
        entrySpawnGen.incrementAndGet()
        runCatching { AetherSupervisor.stop("kill switch blocking hold") }
        if (!servingStopped) {
            LivingLog.log(
                "APP",
                "kill switch hold entered with serving core stop unconfirmed, traffic held by tun, retry stops it",
            )
        }
        synchronized(lifecycleLock) {
            // Only while this hold still owns the end: a
            // shutdown or retry that claimed meanwhile owns
            // the phase and identity now.
            if (blockingHold && sessionGen.get() == holdGen) {
                activeCandidate = null
                warpServingActive = false
                activeName = ""
                exitIp = ""
                exitCountry = ""
                pingMs = -1
                connectedSinceMs = 0
                clearCleanness()
                setPhase(Phase.FAILED, reason)
            }
            blockingHoldInFlight = false
        }
        LivingLog.log(
            "APP", "kill switch blocking hold, traffic held, retry or disconnect",
            mapOf("reason" to reason),
        )
        return reason
    }

    /** Retry from the blocking hold: the hold lifts, the TUN stays. */
    fun clearBlockingHold() {
        if (!blockingHold) return
        blockingHold = false
        LivingLog.log("APP", "kill switch blocking hold lifted for retry")
    }

    /** TUN raised by the service; CONNECTED requires this plus exit proof (slice 3). */
    @Volatile
    private var tunUp = false

    @Volatile
    private var staleListRefreshPending = false

    /**
     * The last tunnel list fetch died on the entry road: the
     * SOCKS dial or the body stream failed through a tunnel
     * that had greeted and validated. An HTTP answer, even
     * an unusable one, is not this: the tunnel carried it.
     * Prepare reads it with the tunnel-death evidence to
     * condemn the carrier and flip, h2 to h3, instead
     * of failing No list beside a greeted tunnel (device
     * log 2026-12-16, first run, no cache).
     */
    @Volatile
    private var lastListFetchEntryCondemned = false

    /** Single-flight background list refresh with one pending slot. */
    private val listRefreshRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val listRefreshLock = Any()
    @Volatile
    private var listRefreshGen = -1
    @Volatile
    private var listRefreshPendingGen = -1
    @Volatile
    private var listRefreshPendingContext: Context? = null

    /**
     * Routing preference snapshotted at connect; preference
     * changes apply on the next connection, as the settings
     * narration already says. Whether routing actually rides
     * a serving build is decided per build by
     * [routingForServing]: wanted and geo data ready. Geo
     * readiness is deliberately not snapshotted. The
     * 2026-12-21 armv7 log sat in TESTING on a serial geo
     * ensure after a working exit already answered, so geo
     * downloads in background now and routing joins at the
     * next serving rebuild once the files land, never by
     * blocking serving or TUN and never by rebuilding solely
     * for geo beside live traffic.
     */
    @Volatile
    private var sessionRoutingWanted = false

    /** Routing as the last serving build really ran it. */
    @Volatile
    private var sessionRouting = false

    // One background geo worker at a time, claimed by session
    // generation so a dying session's worker never blocks or
    // clears the next session's claim.
    // AtomicInteger, never AtomicReference<Int?>: that CAS
    // compares boxed Integer identity, which only holds
    // inside the -128..127 cache, so past session 127 the
    // claim could never clear and the worker never ran
    // again. 0 is the unclaimed sentinel; generations start
    // at 1.
    private val geoWorkerClaim =
        java.util.concurrent.atomic.AtomicInteger(0)

    // A geo start refused behind a dead session's claim is
    // owed to the generation that asked: when the old worker
    // finally releases, the pending generation starts instead
    // of the refusal standing for its whole session.
    private val geoWorkerPendingGen =
        java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Routing for the serving build about to start: the
     * connect-time preference and geo files valid on disk
     * right now. A geo set that landed in background since
     * the last build joins here, at a switch, recovery or
     * handover rebuild that was happening anyway.
     */
    private fun routingForServing(): Boolean {
        val ctx = appContext
        val applies = ctx != null && GeoRoadPolicy.routingApplies(
            sessionRoutingWanted,
            GeoAssets.allValid(ctx.filesDir),
        )
        if (applies != sessionRouting) {
            LivingLog.log(
                "APP",
                if (applies) {
                    "routing joins serving build, geo data ready"
                } else {
                    "routing leaves serving build, geo data not ready"
                },
            )
            sessionRouting = applies
        }
        return applies
    }

    /**
     * Background geo download for this session, GeoRoadPolicy
     * shaped: one fetch beside the list download, retry beside
     * a working entry when the spawn it died on is replaced or
     * the road proves itself, bounded rounds on the proven
     * road, then honest give-up. Never blocks serving or TUN;
     * the files landing is enough, routing joins at the next
     * serving rebuild. Started at entry-up during connect and
     * again at TUN up; the claim makes the second start a
     * no-op while the first worker still stands, and that
     * worker's own loop carries it onto the proven road.
     */
    private fun startGeoWorker(context: Context, gen: Int) {
        if (!sessionRoutingWanted) return
        if (gen == 0) return
        if (!geoWorkerClaim.compareAndSet(0, gen)) {
            if (geoWorkerClaim.get() != gen && sessionAlive(gen)) {
                geoWorkerPendingGen.set(gen)
            }
            return
        }
        val appCtx = context.applicationContext
        try {
            thread(name = "wayout-geo-worker", isDaemon = true) {
            var attempted = false
            var attemptedSpawn = -1
            var lastAttemptOnProvenRoad = false
            var provenAttempts = 0
            var refreshAttempted = false
            var readyNarrated = false
            try {
                // Bundled set first, PattNG extraction shape:
                // geo already rides the APK, so routing is
                // ready beside the list download at zero growth
                // instead of after a download through ghosts.
                runCatching { GeoAssets.extractBundled(appCtx) }
                while (sessionAlive(gen) && sessionRoutingWanted) {
                    if (GeoAssets.allValid(appCtx.filesDir)) {
                        if (!readyNarrated) {
                            readyNarrated = true
                            // sessionRouting still names the last
                            // build; routingForServing flips it at
                            // the rebuild that really carries geo.
                            LivingLog.log("APP", "geo data ready")
                            if (servingPhase() && !sessionRouting) {
                                narrate(
                                    "Routing data ready, applies on next exit switch",
                                    StepKind.LIST,
                                )
                            }
                        }
                        // Background refresh: bundled or stale
                        // downloaded data refreshes from the
                        // chosen source on the proven road,
                        // staggered behind first traffic, once
                        // per session, tunnel only. Fresh
                        // downloaded data is left alone.
                        if (refreshAttempted ||
                            !GeoRoadPolicy.refreshDue(
                                GeoAssets.stamp(appCtx),
                                System.currentTimeMillis(),
                            )
                        ) {
                            return@thread
                        }
                        if (!tunUp || exitIp.isEmpty() || networkDown ||
                            gamingBackgroundPaused()
                        ) {
                            try {
                                Thread.sleep(2_000)
                            } catch (e: InterruptedException) {
                                return@thread
                            }
                            continue
                        }
                        val sinceConnected =
                            System.currentTimeMillis() - connectedSinceMs
                        if (connectedSinceMs > 0 && sinceConnected < 20_000) {
                            try {
                                Thread.sleep(20_000 - sinceConnected)
                            } catch (e: InterruptedException) {
                                return@thread
                            }
                            if (!sessionAlive(gen)) return@thread
                        }
                        refreshAttempted = true
                        LivingLog.log(
                            "APP",
                            "geo background refresh on proven road",
                            mapOf(
                                "stamp" to
                                    (GeoAssets.stamp(appCtx) ?: "none"),
                            ),
                        )
                        val done = java.util.concurrent.CountDownLatch(1)
                        var refreshed = false
                        GeoAssets.update(appCtx, tunnelOnly = true) { ok ->
                            refreshed = ok
                            done.countDown()
                        }
                        while (!done.await(
                                2, java.util.concurrent.TimeUnit.SECONDS,
                            )
                        ) {
                            if (!sessionAlive(gen)) return@thread
                        }
                        LivingLog.log(
                            "APP",
                            if (refreshed) {
                                "geo background refresh landed, applies on next serving rebuild"
                            } else {
                                "geo background refresh failed, standing set kept"
                            },
                        )
                        return@thread
                    }
                    val provenRoad = tunUp && exitIp.isNotEmpty()
                    val action = GeoRoadPolicy.nextAction(
                        geoReady = false,
                        entryUp = entryRunning(),
                        networkDown = networkDown,
                        attempted = attempted,
                        spawnChanged = attempted &&
                            entrySpawnGen.get() != attemptedSpawn,
                        selectionRunning = phase == Phase.TESTING,
                        provenRoad = provenRoad,
                        lastAttemptOnProvenRoad = lastAttemptOnProvenRoad,
                        provenAttempts = provenAttempts,
                    )
                    when (action) {
                        GeoRoadPolicy.Action.DONE -> return@thread
                        GeoRoadPolicy.Action.GIVE_UP -> {
                            LivingLog.log(
                                "APP",
                                "geo data ensure gave up on proven road, routing off this session",
                                mapOf(
                                    "provenAttempts" to
                                        provenAttempts.toString(),
                                ),
                            )
                            narrate(
                                "Routing data unavailable, routing off",
                                StepKind.LIST, StepTone.WARN,
                            )
                            return@thread
                        }
                        GeoRoadPolicy.Action.WAIT -> {
                            try {
                                Thread.sleep(2_000)
                            } catch (e: InterruptedException) {
                                return@thread
                            }
                        }
                        GeoRoadPolicy.Action.FETCH -> {
                            while (sessionAlive(gen) &&
                                gamingBackgroundPaused()
                            ) {
                                try {
                                    Thread.sleep(2_000)
                                } catch (e: InterruptedException) {
                                    return@thread
                                }
                            }
                            if (!sessionAlive(gen)) return@thread
                            if (provenRoad) {
                                // Behind the first live traffic,
                                // and spaced between rounds: a
                                // bulk download must not be the
                                // first load on a fresh road or
                                // hammer a road that just refused
                                // it. The connect-time overlap
                                // fetch needs no such stagger.
                                val staggerMs = if (provenAttempts == 0) {
                                    val sinceConnected =
                                        System.currentTimeMillis() -
                                            connectedSinceMs
                                    if (connectedSinceMs > 0 &&
                                        sinceConnected < 20_000
                                    ) {
                                        20_000 - sinceConnected
                                    } else {
                                        0L
                                    }
                                } else {
                                    60_000L
                                }
                                if (staggerMs > 0) {
                                    try {
                                        Thread.sleep(staggerMs)
                                    } catch (e: InterruptedException) {
                                        return@thread
                                    }
                                    if (!sessionAlive(gen)) return@thread
                                }
                                provenAttempts++
                            }
                            attempted = true
                            attemptedSpawn = entrySpawnGen.get()
                            lastAttemptOnProvenRoad = provenRoad
                            val result = runCatching {
                                GeoAssets.ensure(appCtx) { name ->
                                    narrate(
                                        "Downloading routing data: $name",
                                        StepKind.LIST,
                                    )
                                }
                            }.getOrNull()
                            LivingLog.log(
                                "APP",
                                if (result?.allPresent == true) {
                                    "geo data ready"
                                } else {
                                    "geo data fetch failed, background retry stands"
                                },
                                mapOf(
                                    "provenRoad" to provenRoad.toString(),
                                    "provenAttempts" to
                                        provenAttempts.toString(),
                                ),
                            )
                        }
                    }
                }
            } finally {
                geoWorkerClaim.compareAndSet(gen, 0)
                val pending = geoWorkerPendingGen.getAndSet(0)
                if (pending != 0 && pending != gen && sessionAlive(pending)) {
                    (appContext ?: appCtx).let { startGeoWorker(it, pending) }
                }
            }
            }
        } catch (e: Throwable) {
            // A worker that cannot start must not hold the
            // claim for the process.
            geoWorkerClaim.compareAndSet(gen, 0)
            LivingLog.log("APP", "geo worker could not start, claim released")
        }
    }

    private fun servingPhase(): Boolean =
        phase == Phase.CONNECTED || phase == Phase.PROVING

    /**
     * The only road to CONNECTED (slice 3): TUN up and an exit
     * proof landed. Called from onTunUp, from a proven serve,
     * and from the proof retry after TUN up.
     */
    private fun markConnectedIfProven(gen: Int) {
        if (!sessionAlive(gen) || !tunUp || networkDown || phase != Phase.PROVING) return
        if (exitIp.isEmpty()) return
        connectedSinceMs = System.currentTimeMillis()
        countSuccessfulConnection(gen)
        setPhase(Phase.CONNECTED, "Connected")
        publishEstablishedEntry(gen)
        scoreCleanness(gen, exitIp)
        scheduleGamingMeasure()
        logSpareReadiness("connected on exit proof")
    }

    private fun markConnectedOnWatcherReply(gen: Int) {
        if (!sessionAlive(gen) || !tunUp || networkDown || phase != Phase.PROVING) return
        // A watcher reply through the serving chain proves
        // the exact pick serving, so it is consumed here
        // exactly as on a landed trace proof.
        if (isWarpOnly()) activeName = WARP_CODE
        appContext?.let { consumeExactPickOnProof(it, activeCandidate?.raw) }
        // A real delay reply through the serving chain is
        // proof enough for recent memory, same as the
        // exact pick consumption above.
        activeCandidate?.let { recordRecentExit(it) }
        connectedSinceMs = System.currentTimeMillis()
        LivingLog.log("CHAIN", "connected on watcher real delay reply, exit ip proof still retrying")
        countSuccessfulConnection(gen)
        setPhase(Phase.CONNECTED, "Connected")
        publishEstablishedEntry(gen)
        logSpareReadiness("connected on watcher reply")
    }

    /**
     * Counts this session once in the announcement connection
     * counter, before CONNECTED is published, so an entry
     * gated on min_successful_connections can show on the
     * very connection that reaches its threshold. Both roads
     * to CONNECTED pass here and nowhere else counts: a
     * failed try never reaches this, and exit switches,
     * handovers and entry recovery inside the session keep
     * the same generation, which AnnouncementPrefs refuses
     * to count twice. Counting rides no network and never
     * throws into the connect road.
     */
    private fun countSuccessfulConnection(gen: Int) {
        appContext?.let {
            AnnouncementPrefs.recordSuccessfulConnection(it, gen)
        }
    }

    // ------------------------------------------------------------- selection
    // Pools are candidate sets: Automatic is the full list, Country
    // is the flagged configs, Favorites is the starred configs.
    // Selection from a pool is random order, checked first.

    /**
     * Fired after background selection validation clears a
     * stale stored pool, so a surface showing the pool name
     * can redraw. MainActivity does not register it yet; the
     * state listener fires beside it either way.
     */
    @Volatile
    var selectionValidationListener: (() -> Unit)? = null

    private val selectionGen = AtomicInteger(0)

    fun loadSelection(context: Context) {
        appContext = context.applicationContext
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.safeString(KEY_COUNTRY, null)
        // Optimistic: the stored code stands at once and no
        // subscription store parse runs on the calling
        // thread, which is the UI thread at app start. A
        // subscription or single removed while the app was
        // dead leaves a stored code pointing nowhere; the
        // background validation below clears it to Automatic
        // instead of selecting an empty pool. It shares the
        // Subscriptions storage lock with the menu prewarm,
        // so the store parses once, off the UI thread,
        // whichever of the two reaches it first.
        selectedCountryCode = stored
        // Gaming stands only under WARP-only selection. A
        // stored gaming flag beside any other pool is an
        // upgrade or torn-pref shape and clears here, at
        // reload, never silently reviving beside Automatic.
        if (stored != WARP_CODE &&
            prefs.safeBoolean(KEY_GAMING_MODE, false)
        ) {
            prefs.edit().putBoolean(KEY_GAMING_MODE, false).apply()
            LivingLog.log("APP", "gaming mode cleared, selection is not warp only")
        }
        val subId = subIdOf(stored)
        val oneId = oneIdOf(stored)
        if (subId == null && oneId == null) return
        val gen = selectionGen.incrementAndGet()
        val appCtx = context.applicationContext
        thread(name = "wayout-selection-validate", isDaemon = true) {
            val stale = runCatching {
                (subId != null &&
                    Subscriptions.kindOf(appCtx, subId) != Subscriptions.Kind.SUB) ||
                    (oneId != null &&
                        Subscriptions.kindOf(appCtx, oneId) != Subscriptions.Kind.SINGLE)
            }.getOrDefault(false)
            if (!stale) return@thread
            // Only the exact stored code this validation
            // judged may clear: a newer user choice stands.
            if (gen != selectionGen.get() || selectedCountryCode != stored) return@thread
            LivingLog.log(
                "POOL", "stored subscription selection gone, cleared to automatic",
                mapOf("pool" to (stored ?: "automatic")),
            )
            selectedCountryCode = null
            prefs.edit().putString(KEY_COUNTRY, null)
                .putBoolean(KEY_GAMING_MODE, false).apply()
            fireStateListener()
            runCatching { selectionValidationListener?.invoke() }
        }
    }

    /**
     * Connect-thread backstop for the optimistic selection:
     * before selection judges a pool, a stored subscription
     * code that points nowhere clears to Automatic here, on
     * the connect thread where a store parse is allowed, so
     * the background validation race can never select an
     * empty pool. No-op for every other pool.
     */
    private fun validateSelectionForConnect(context: Context) {
        val stored = selectedCountryCode ?: return
        if (stored == SAVED_CODE) {
            // A standing exact Saved selection whose star is
            // gone (removed while the process was dead, or a
            // torn store) clears to Automatic by name. It
            // never silently reverts to the whole Saved pool
            // and chooses another saved exit at random, and
            // the stale raw is never served.
            val exact = SavedExits.exactPick(context)
            if (exact != null && !SavedExits.isStarred(context, exact)) {
                LivingLog.log(
                    "POOL",
                    "exact saved selection gone at connect, cleared to automatic",
                )
                narrate("Config not found", StepKind.POOL, StepTone.WARN)
                clearSavedExactSelectionToAutomatic(
                    context, "exact saved exit gone at connect",
                )
            }
            return
        }
        val subId = subIdOf(stored)
        val oneId = oneIdOf(stored)
        if (subId == null && oneId == null) return
        val stale = runCatching {
            (subId != null &&
                Subscriptions.kindOf(context, subId) != Subscriptions.Kind.SUB) ||
                (oneId != null &&
                    Subscriptions.kindOf(context, oneId) != Subscriptions.Kind.SINGLE)
        }.getOrDefault(false)
        if (!stale || selectedCountryCode != stored) return
        LivingLog.log(
            "POOL", "stored subscription selection gone at connect, cleared to automatic",
            mapOf("pool" to stored),
        )
        selectionGen.incrementAndGet()
        selectedCountryCode = null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_COUNTRY, null)
            .putBoolean(KEY_GAMING_MODE, false).apply()
    }

    /**
     * WARP-only pool code: the entry itself is the exit, no
     * config chain behind it. Stored in the same country slot
     * as every other pool; never a country code, so country
     * proof and mismatch roads never claim it.
     */
    const val WARP_CODE: String = "WARP"

    /** Entry protocol order for WARP-only; AUTOMATIC is the founded entry road. */
    enum class WarpProtocol { AUTOMATIC, MASQUE_H2, MASQUE_H3, WIREGUARD }

    /** True while the selected pool is WARP-only. */
    fun isWarpOnly(): Boolean = selectedCountryCode == WARP_CODE

    fun warpProtocol(context: Context): WarpProtocol {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY_WARP_PROTOCOL, null)
        return WarpProtocol.values().firstOrNull { it.name == stored }
            ?: WarpProtocol.AUTOMATIC
    }

    /**
     * Persist the WARP protocol order. While WARP-only is
     * live the entry restarts on the new protocol at once;
     * while off or chained it is stored only and lands on
     * the next WARP-only connect.
     */
    fun setWarpProtocol(context: Context, protocol: WarpProtocol) {
        appContext = context.applicationContext
        val changed = warpProtocol(context) != protocol
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_WARP_PROTOCOL, protocol.name).apply()
        LivingLog.log("APP", "warp protocol selection", mapOf("protocol" to protocol.name))
        if (changed && isWarpOnly() && phase != Phase.OFF && phase != Phase.FAILED) {
            queueWarpLiveSwitch("warp protocol change")
        }
    }

    /** Supervisor carrier for the stored protocol; AUTOMATIC prefers none. */
    private fun preferredCarrier(context: Context): AetherSupervisor.Carrier? =
        when (warpProtocol(context)) {
            WarpProtocol.AUTOMATIC -> null
            WarpProtocol.MASQUE_H2 -> AetherSupervisor.Carrier.H2
            WarpProtocol.MASQUE_H3 -> AetherSupervisor.Carrier.H3_STUN
            WarpProtocol.WIREGUARD -> AetherSupervisor.Carrier.WG
        }


    // ------------------------------------------------------------- gaming mode
    // WARP-only gaming (user orders 2026-12-28): no game
    // identification, catalog, launcher offer or app
    // picker. Saved split tunneling applies exactly,
    // background silence, fast
    // connect on the preferred or learned road, sequential
    // STUN quality, automatic alternate search only when
    // the standing road measures poor or unknown (user
    // rulings 2026-12-28: no separate button),
    // and the standing watcher/ghost escape as survival
    // authority.

    /** True only while gaming stands under WARP-only selection. */
    fun gamingMode(context: Context): Boolean =
        isWarpOnly() && context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeBoolean(KEY_GAMING_MODE, false)

    /**
     * Background silence while a gaming WARP session
     * connects or stands connected. Every background road
     * consults this one answer; the gentle heartbeat and
     * watcher never do.
     */
    fun gamingBackgroundPaused(): Boolean {
        val context = appContext ?: return false
        return GamingPolicy.backgroundPaused(
            gamingMode(context), isWarpOnly(), phase.name,
        )
    }

    /**
     * Gaming switch meaning, one everywhere: on selects
     * WARP-only with gaming standing; off keeps WARP-only
     * selected and ends gaming. Neither touches the TUN
     * per-app shape: the saved split policy applies in
     * gaming exactly as in normal WARP-only (user
     * correction 2026-12-28). Background work resumes
     * at once on off.
     */
    fun setGamingMode(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (enabled) {
            prefs.edit().putBoolean(KEY_GAMING_MODE, true).apply()
            LivingLog.log("APP", "gaming mode on")
            if (!isWarpOnly()) {
                selectPool(context, WARP_CODE)
            }
            narrate("Gaming mode on", StepKind.POOL)
            scheduleGamingMeasure()
        } else {
            cancelGamingSearch()
            gamingQuality = null
            gamingSearchStatus = ""
            prefs.edit().putBoolean(KEY_GAMING_MODE, false).apply()
            LivingLog.log("APP", "gaming mode off")
            narrate("Gaming mode off", StepKind.POOL)
            resumeBackgroundAfterGaming()
        }
        fireStateListener()
    }

    /**
     * Selecting anything but WARP-only ends gaming. Called
     * by every selection road before its own switch work,
     * so no pool can stand beside a stale gaming flag.
     */
    private fun clearGamingForNonWarpSelection(
        context: Context,
        reason: String,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.safeBoolean(KEY_GAMING_MODE, false)) return
        cancelGamingSearch()
        gamingQuality = null
        gamingSearchStatus = ""
        prefs.edit().putBoolean(KEY_GAMING_MODE, false).apply()
        LivingLog.log(
            "APP", "gaming mode off by selection",
            mapOf("reason" to reason),
        )
        noteStep("Gaming mode off", StepKind.POOL)
    }

    /** Deferred display work resumes when gaming ends. */
    private fun resumeBackgroundAfterGaming() {
        if (phase == Phase.CONNECTED && exitIp.isNotEmpty()) {
            scoreCleanness(sessionGen.get(), exitIp)
            appContext?.let { startListRefresh(it, sessionGen.get()) }
        }
        if (AetherSupervisor.isRunning() ||
            CoreManager.isServingRunning()
        ) {
            appContext?.let {
                Subscriptions.refreshDueAsync(it, SUB_REFRESH_MAX_AGE_MS)
            }
        }
        // List, geo and subscription workers wait inside
        // their own loops while paused and resume there;
        // update and announcement checks re-ask on the
        // activity refresh beat. Nothing restarts here
        // beside live traffic.
    }

    private fun carrierOf(type: String): AetherSupervisor.Carrier? =
        AetherSupervisor.Carrier.values().firstOrNull { it.type == type }

    private fun carrierLabel(type: String): String = when (type) {
        "wg" -> "WireGuard"
        "h3-stun" -> "MASQUE h3"
        "h2" -> "MASQUE h2"
        else -> type
    }

    private fun gamingScores(context: Context): List<GamingPolicy.Score> =
        synchronized(gamingScoreLock) {
            val file = File(context.filesDir, "gaming-scores.txt")
            if (!file.isFile || file.length() > 256 * 1024) {
                emptyList()
            } else {
                runCatching {
                    GamingPolicy.decodeScores(file.readText())
                }.getOrDefault(emptyList())
            }
        }

    private fun recordGamingScore(
        context: Context,
        score: GamingPolicy.Score,
    ) {
        synchronized(gamingScoreLock) {
            val file = File(context.filesDir, "gaming-scores.txt")
            val current = if (file.isFile && file.length() <= 256 * 1024) {
                runCatching {
                    GamingPolicy.decodeScores(file.readText())
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val next = GamingPolicy.recordScore(current, score)
            val tmp = File(
                context.filesDir,
                "gaming-scores.txt." +
                    UUID.randomUUID().toString().take(8) + ".tmp",
            )
            try {
                tmp.writeText(GamingPolicy.encodeScores(next))
                runCatching {
                    java.io.RandomAccessFile(tmp, "rw").use { it.fd.sync() }
                }
                if (!tmp.renameTo(file)) {
                    LivingLog.log("APP", "gaming score store rename failed")
                }
            } catch (e: Exception) {
                LivingLog.log(
                    "APP", "gaming score store failed",
                    mapOf("error" to e.javaClass.simpleName),
                )
            } finally {
                tmp.delete()
            }
        }
    }

    /** Standing road identity, gateway hashed, or null. */
    private fun gamingRoadIdentity(): GamingPolicy.Road? {
        val combo = AetherSupervisor.currentCombination() ?: return null
        return GamingPolicy.Road(
            carrier = combo.carrier,
            family = combo.family,
            gatewayHash = combo.peer?.let { hashedNetworkName(it) } ?: "",
            sni = combo.sni,
            fingerprint = combo.fingerprint,
        )
    }

    /**
     * Fast-connect carrier for a gaming WARP start: the
     * user's preferred protocol first, else one alternate
     * to explore after a poor measured road, else the
     * learned winner on this network, else automatic.
     * Chained and normal WARP starts never read this.
     */
    private fun gamingLeadCarrier(
        context: Context,
    ): AetherSupervisor.Carrier? {
        preferredCarrier(context)?.let { return it }
        val scores = gamingScores(context)
        val network = AetherSupervisor.networkKey
        val now = System.currentTimeMillis()
        val explore = GamingPolicy.exploreCarrier(scores, network, now)
        if (explore != null) {
            LivingLog.log(
                "APP", "gaming exploring alternate road",
                mapOf("carrier" to explore),
            )
            return carrierOf(explore)
        }
        return GamingPolicy.learnedWinnerCarrier(scores, network, now)
            ?.let { carrierOf(it) }
    }

    /**
     * One STUN quality measure through the serving SOCKS
     * UDP association, Xray, Aether and WARP. Sequential,
     * single-flight, one probe permit, bound to session,
     * epoch, network and standing road; ground moved
     * drops the result whole. Silence records an unknown
     * quality and condemns nobody.
     */
    private fun measureGamingQuality(
        gen: Int,
    ): GamingPolicy.Quality? {
        val context = appContext ?: return null
        if (!gamingMode(context) || !warpServingActive) return null
        if (!gamingMeasureClaim.compareAndSet(0, 1)) return null
        val epoch = ownershipEpoch.get()
        val network = AetherSupervisor.networkKey
        val road = gamingRoadIdentity() ?: run {
            gamingMeasureClaim.set(0)
            return null
        }
        fun bound(): Boolean =
            sessionAlive(gen) && epoch == ownershipEpoch.get() &&
                network == AetherSupervisor.networkKey &&
                gamingRoadIdentity() == road &&
                gamingMode(context) && warpServingActive &&
                !networkDown && !gamingSearchCancel.get()
        var control: Socket? = null
        var udp: DatagramSocket? = null
        try {
            if (!tryProbePermits(1, "gaming stun")) {
                LivingLog.log("NET", "gaming stun yielded, probe gate busy")
                return null
            }
            try {
                val relay = socksUdpAssociate().also { control = it.first }
                    .second
                val socket = DatagramSocket(
                    InetSocketAddress("127.0.0.1", 0),
                )
                udp = socket
                socket.connect(relay)
                val header = GamingPolicy.socksUdpDomainHeader(
                    "stun.cloudflare.com", 3478,
                )
                val random = SecureRandom()
                val samples = ArrayList<Long?>()
                for (index in 0 until GamingPolicy.REQUESTS) {
                    if (!bound()) return null
                    if (index > 0) {
                        val spacing = if (
                            index % GamingPolicy.REQUESTS_PER_ROUND == 0
                        ) {
                            100L
                        } else {
                            GamingPolicy.REQUEST_SPACING_MS
                        }
                        try {
                            Thread.sleep(spacing)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return null
                        }
                    }
                    val transactionId = ByteArray(12)
                    random.nextBytes(transactionId)
                    val payload = GamingPolicy.stunRequest(transactionId)
                    val packet = header + payload
                    val sentAt = SystemClock.elapsedRealtime()
                    socket.send(
                        DatagramPacket(packet, packet.size, relay),
                    )
                    var replyMs: Long? = null
                    val deadline = sentAt + GamingPolicy.REQUEST_DEADLINE_MS
                    while (true) {
                        val remaining = deadline -
                            SystemClock.elapsedRealtime()
                        if (remaining <= 0) break
                        socket.soTimeout = remaining.toInt().coerceAtLeast(1)
                        val buffer = ByteArray(2048)
                        val incoming = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(incoming)
                        } catch (e: java.net.SocketTimeoutException) {
                            break
                        }
                        val offset = GamingPolicy.socksUdpPayloadOffset(
                            incoming.data, incoming.length,
                        )
                        if (offset < 0) continue
                        val body = incoming.data.copyOfRange(
                            offset, incoming.length,
                        )
                        if (!GamingPolicy.stunReplyValid(
                                body, body.size, transactionId,
                            )
                        ) {
                            continue
                        }
                        replyMs = SystemClock.elapsedRealtime() - sentAt
                        break
                    }
                    samples.add(replyMs)
                }
                if (!bound()) return null
                val quality = GamingPolicy.summarize(samples)
                val now = System.currentTimeMillis()
                gamingQuality = GamingQualitySnapshot(
                    carrierLabel(road.carrier), quality, now,
                )
                if (network != null) {
                    recordGamingScore(
                        context,
                        GamingPolicy.Score(network, road, quality, now),
                    )
                }
                LivingLog.log(
                    "NET", "WARP UDP quality measured",
                    mapOf(
                        "carrier" to road.carrier,
                        "family" to road.family,
                        "replies" to quality.replies.toString(),
                        "sent" to quality.sent.toString(),
                        "medianMs" to quality.medianMs.toString(),
                        "jitterMs" to quality.jitterMs.toString(),
                        "p95Ms" to quality.p95Ms.toString(),
                        "lossPercent" to quality.lossPercent.toString(),
                        "word" to quality.word.name.lowercase(),
                    ),
                )
                fireStateListener()
                return quality
            } finally {
                releaseProbePermits(1, "gaming stun")
            }
        } catch (e: Throwable) {
            if (bound()) {
                val unknown = GamingPolicy.Quality(
                    GamingPolicy.REQUESTS, 0, -1L, -1L, -1L,
                )
                val now = System.currentTimeMillis()
                gamingQuality = GamingQualitySnapshot(
                    carrierLabel(road.carrier), unknown, now,
                )
                if (network != null) {
                    recordGamingScore(
                        context,
                        GamingPolicy.Score(network, road, unknown, now),
                    )
                }
                fireStateListener()
                LivingLog.log(
                    "NET", "gaming stun measure failed, counted unknown",
                    mapOf(
                        "error" to LivingLog.redact(
                            (e.message ?: e.javaClass.simpleName).take(512),
                        ),
                    ),
                )
                return unknown
            }
            LivingLog.log(
                "NET", "gaming stun measure failed, counted unknown",
                mapOf(
                    "error" to LivingLog.redact(
                        (e.message ?: e.javaClass.simpleName).take(512),
                    ),
                ),
            )
            return null
        } finally {
            runCatching { udp?.close() }
            runCatching { control?.close() }
            gamingMeasureClaim.set(0)
        }
    }

    /**
     * SOCKS5 UDP ASSOCIATE on the serving inbound, the
     * Connections tap's founded shape read from the client
     * side: greeting, command 3, relay address from the
     * reply. The control socket stands for the whole
     * association; closing it ends the relay.
     */
    private fun socksUdpAssociate(): Pair<Socket, InetSocketAddress> {
        val control = Socket()
        try {
            control.tcpNoDelay = true
            control.soTimeout = 3_000
            control.connect(
                InetSocketAddress("127.0.0.1", CoreManager.SOCKS_PORT),
                3_000,
            )
            val out = control.getOutputStream()
            val input = control.getInputStream()
            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            val greeting = ByteArray(2)
            readFullyOrThrow(input, greeting)
            check(greeting[0] == 5.toByte() && greeting[1] == 0.toByte()) {
                "socks greeting refused"
            }
            out.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            out.flush()
            val head = ByteArray(4)
            readFullyOrThrow(input, head)
            check(head[0] == 5.toByte() && head[1] == 0.toByte()) {
                "socks udp associate refused"
            }
            val host: String
            when (head[3].toInt() and 0xff) {
                1 -> {
                    val addr = ByteArray(4)
                    readFullyOrThrow(input, addr)
                    host = addr.joinToString(".") {
                        (it.toInt() and 0xff).toString()
                    }
                }
                3 -> {
                    val len = ByteArray(1)
                    readFullyOrThrow(input, len)
                    val name = ByteArray(len[0].toInt() and 0xff)
                    readFullyOrThrow(input, name)
                    host = name.toString(Charsets.UTF_8)
                }
                4 -> {
                    val addr = ByteArray(16)
                    readFullyOrThrow(input, addr)
                    host = java.net.InetAddress.getByAddress(addr)
                        .hostAddress ?: "::1"
                }
                else -> error("socks udp reply address unknown")
            }
            val portBytes = ByteArray(2)
            readFullyOrThrow(input, portBytes)
            val port = ((portBytes[0].toInt() and 0xff) shl 8) or
                (portBytes[1].toInt() and 0xff)
            check(port in 1..65535) { "socks udp relay port unknown" }
            val relayHost = if (host == "0.0.0.0" || host == "::") {
                "127.0.0.1"
            } else {
                host
            }
            control.soTimeout = 0
            return control to InetSocketAddress(relayHost, port)
        } catch (e: Throwable) {
            runCatching { control.close() }
            throw e
        }
    }

    private fun readFullyOrThrow(
        input: java.io.InputStream,
        buffer: ByteArray,
    ) {
        var read = 0
        while (read < buffer.size) {
            val count = input.read(buffer, read, buffer.size - read)
            check(count > 0) { "socks reply ended early" }
            read += count
        }
    }

    /**
     * Measure once per gaming session after proof, never
     * on a timer and never beside a match on repeat. A
     * good or fair road is kept with no further work. A
     * poor or unknown road starts the automatic alternate
     * search at once; there is no separate button and no
     * pending state (user rulings 2026-12-28).
     */
    private fun scheduleGamingMeasure() {
        val context = appContext ?: return
        if (!gamingMode(context) || !warpServingActive || !tunUp) return
        if (phase != Phase.CONNECTED) return
        val gen = sessionGen.get()
        if (gamingMeasuredGen == gen) return
        gamingMeasuredGen = gen
        thread(name = "wayout-gaming-measure", isDaemon = true) {
            try {
                Thread.sleep(1_000)
            } catch (e: InterruptedException) {
                return@thread
            }
            if (!sessionAlive(gen) || phase != Phase.CONNECTED) {
                return@thread
            }
            val carrier = gamingRoadIdentity()?.carrier
                ?: return@thread
            val quality = measureGamingQuality(gen)
                ?: return@thread
            if (GamingPolicy.needsAlternate(quality) &&
                sessionAlive(gen) && phase == Phase.CONNECTED &&
                gamingMode(context) && warpServingActive && tunUp
            ) {
                startGamingAutomaticSearch(
                    gen, context, carrier, quality,
                )
            }
        }
    }

    /** Cancel a standing automatic alternate search. */
    fun cancelGamingSearch() {
        if (gamingSearching) {
            gamingSearchCancel.set(true)
            gamingSearchThread?.interrupt()
            gamingSearchStatus = ""
            fireStateListener()
        }
    }

    /**
     * Automatic alternate search, entered only from the
     * connect-proof measure when the standing road
     * measured poor or unknown. It runs under the
     * switching claim, sequentially, and never falls into
     * chained exit selection. When another switch already
     * holds the claim, the measure mark is released so the
     * next connected proof can measure and search again;
     * nothing stands pending beside live traffic.
     */
    private fun startGamingAutomaticSearch(
        gen: Int,
        context: Context,
        initialCarrier: String,
        initialQuality: GamingPolicy.Quality,
    ): Boolean {
        if (!gamingSearchClaim.compareAndSet(0, 1)) return false
        if (!switching.compareAndSet(false, true)) {
            gamingSearchClaim.set(0)
            gamingMeasuredGen = 0
            LivingLog.log(
                "NET",
                "gaming automatic search yielded, switch in flight",
            )
            return false
        }
        gamingSearchCancel.set(false)
        gamingSearching = true
        // Honest phase at once: the standing road measured
        // poor and candidates stand unproven until trace
        // proof lands. Staying CONNECTED through a 24 s
        // candidate start dressed an unproven road as
        // connected in the 2026-12-28 log.
        setPhase(Phase.PROVING, "Trying a better WARP road")
        gamingSearchStatus =
            "WARP road measures poor, trying a better road"
        narrate(gamingSearchStatus, StepKind.POOL)
        fireStateListener()
        val worker = thread(
            name = "wayout-gaming-search", isDaemon = true,
        ) {
            try {
                runGamingAutomaticSearch(
                    gen, context.applicationContext,
                    initialCarrier, initialQuality,
                )
            } catch (e: Throwable) {
                LivingLog.log(
                    "NET", "gaming automatic search threw",
                    mapOf(
                        "error" to LivingLog.redact(
                            (e.message ?: e.javaClass.simpleName)
                                .take(512),
                        ),
                    ),
                )
                if (sessionAlive(gen)) {
                    gamingSearchStatus =
                        "Automatic WARP search failed, staying on WARP"
                    narrate(
                        gamingSearchStatus, StepKind.POOL,
                        StepTone.WARN,
                    )
                }
            } finally {
                gamingSearching = false
                gamingSearchThread = null
                gamingSearchClaim.set(0)
                if (gen == sessionGen.get()) switching.set(false)
                if (sessionAlive(gen) && servingPhase() &&
                    !networkDown
                ) {
                    startWatcher(
                        gen, "gaming automatic search finished",
                    )
                }
                drainPendingSwitch(gen)
                fireStateListener()
            }
        }
        gamingSearchThread = worker
        return true
    }

    /**
     * The search itself, caller holds the switching claim.
     * The standing road already measured poor or unknown,
     * so only alternates start, in automatic order without
     * duplicates, candidate-only with remembered gateways
     * first inside the founded entry plan, forced family
     * only where a route stands, scan only inside that
     * plan when remembered roads die or ghost. The first
     * good or fair alternate stops the search; when none
     * keeps, the least-bad measured road stands. The
     * winner re-proves by trace and STUN; failure restores
     * the previous road where possible. The user's
     * preferred protocol is never rewritten here: the
     * winner is learned per network through its score.
     */
    private fun runGamingAutomaticSearch(
        gen: Int,
        context: Context,
        initialCarrier: String,
        initialQuality: GamingPolicy.Quality,
    ) {
        val networkAtStart = AetherSupervisor.networkKey
        val explicitPreferred = preferredCarrier(context)?.type
        val scores = gamingScores(context)
        val order = GamingPolicy.automaticOrder(
            standingCarrier = initialCarrier,
            preferredCarrier = explicitPreferred,
            learnedCarrier = GamingPolicy.learnedWinnerCarrier(
                scores, networkAtStart, System.currentTimeMillis(),
            ),
        )
        LivingLog.log(
            "NET", "gaming automatic search",
            mapOf(
                "order" to order.joinToString(","),
                "previous" to initialCarrier,
                "initialWord" to
                    initialQuality.word.name.lowercase(),
            ),
        )
        val results = ArrayList<Pair<String, GamingPolicy.Quality>>()
        results.add(initialCarrier to initialQuality)
        var aborted = false
        for (carrierType in order) {
            if (carrierType == initialCarrier) continue
            if (gamingSearchCancel.get() || !sessionAlive(gen) ||
                !gamingMode(context) || networkDown ||
                AetherSupervisor.networkKey != networkAtStart
            ) {
                aborted = true
                break
            }
            // Candidate bound from the founded contracts:
            // 75 s entry start plus 12 s trace proof.
            gamingSearchStatus =
                "Trying a better WARP road: ${carrierLabel(carrierType)}, " +
                    "proof within 87 seconds"
            setPhase(Phase.PROVING, "Trying a better WARP road")
            fireStateListener()
            val carrier = carrierOf(carrierType) ?: continue
            val served = withRebuildLock("rebuild") {
                if (!sessionAlive(gen) || networkDown) {
                    return@withRebuildLock false
                }
                noteNetworkKey(context)
                if (AetherSupervisor.networkKey != networkAtStart) {
                    return@withRebuildLock false
                }
                exitIp = ""
                exitCountry = ""
                if (!startEntryOwned(
                        gen, context, "gaming automatic entry",
                        carrierOverride = carrier,
                        candidateOnly = true,
                        totalBudgetMs = GAMING_SEARCH_START_BUDGET_MS,
                    )
                ) {
                    return@withRebuildLock false
                }
                if (!sessionAlive(gen)) return@withRebuildLock false
                serveWarpLocked(
                    gen, "Trying a better WARP road",
                    StepTone.NEUTRAL,
                    requireProof = true,
                ) && exitIp.isNotEmpty()
            }
            if (!served) {
                LivingLog.log(
                    "NET",
                    "gaming automatic candidate did not prove",
                    mapOf("carrier" to carrierType),
                )
                if (gamingSearchCancel.get() ||
                    AetherSupervisor.networkKey != networkAtStart
                ) {
                    aborted = true
                    break
                }
                continue
            }
            val quality = measureGamingQuality(gen)
            if (quality != null) {
                results.add(carrierType to quality)
                // Early stop: a keeping alternate ends the
                // search, so no further candidate starts
                // beside live traffic for a few milliseconds.
                if (quality.keepsRoad) break
            } else if (gamingSearchCancel.get() ||
                AetherSupervisor.networkKey != networkAtStart
            ) {
                aborted = true
                break
            }
        }
        val winner = GamingPolicy.automaticWinner(results)
        if (aborted || winner == null) {
            val restored = restoreGamingRoad(
                gen, context, initialCarrier, networkAtStart,
            )
            if (restored) publishEstablishedEntry(gen, force = true)
            gamingSearchStatus = if (restored) {
                "No better WARP road found, staying on WARP"
            } else {
                "Automatic WARP search failed, staying on WARP"
            }
            if (sessionAlive(gen) && !gamingSearchCancel.get()) {
                narrate(
                    gamingSearchStatus, StepKind.POOL,
                    StepTone.WARN,
                )
            }
            return
        }
        if (winner.first == initialCarrier) {
            // No alternate beat the standing road: restore
            // it when a candidate stands in its place.
            val restored = restoreGamingRoad(
                gen, context, initialCarrier, networkAtStart,
            )
            if (restored) publishEstablishedEntry(gen, force = true)
            gamingSearchStatus = if (restored) {
                "No better WARP road found, staying on WARP"
            } else {
                "Automatic WARP search failed, staying on WARP"
            }
            if (sessionAlive(gen)) {
                narrate(
                    gamingSearchStatus, StepKind.POOL,
                    StepTone.WARN,
                )
            }
            return
        }
        // Final winner re-proof: restart it when another
        // road stands, then trace plus STUN once more.
        if (AetherSupervisor.runningCarrier?.type != winner.first ||
            exitIp.isEmpty()
        ) {
            val carrier = carrierOf(winner.first)
            val served = carrier != null && withRebuildLock("rebuild") {
                if (!sessionAlive(gen) || networkDown) {
                    return@withRebuildLock false
                }
                noteNetworkKey(context)
                exitIp = ""
                exitCountry = ""
                startEntryOwned(
                    gen, context, "gaming automatic winner entry",
                    carrierOverride = carrier,
                    candidateOnly = true,
                    totalBudgetMs = GAMING_SEARCH_START_BUDGET_MS,
                ) && sessionAlive(gen) && serveWarpLocked(
                    gen, "WARP connected", StepTone.GOOD,
                    requireProof = true,
                ) && exitIp.isNotEmpty()
            }
            if (!served) {
                restoreGamingRoad(
                    gen, context, initialCarrier, networkAtStart,
                )
                gamingSearchStatus =
                    "Automatic WARP search failed, staying on WARP"
                if (sessionAlive(gen)) {
                    narrate(
                        gamingSearchStatus, StepKind.POOL,
                        StepTone.WARN,
                    )
                }
                return
            }
        }
        var finalQuality = measureGamingQuality(gen)
        // Remeasure honesty: a winner that remeasures worse
        // than the measurement that won earns one recheck,
        // never a celebration dressed as the same road. A
        // confirmed drop out of good or fair, or a road no
        // better than the poor standing one, restores the
        // standing road below.
        if (finalQuality != null &&
            GamingPolicy.remeasureNeedsRecheck(winner.second, finalQuality)
        ) {
            LivingLog.log(
                "NET", "gaming winner remeasure worse, rechecking once",
                mapOf(
                    "carrier" to winner.first,
                    "measuredReplies" to winner.second.replies.toString(),
                    "measuredMedianMs" to winner.second.medianMs.toString(),
                    "remeasureReplies" to finalQuality.replies.toString(),
                    "remeasureMedianMs" to finalQuality.medianMs.toString(),
                    "remeasureLossPercent" to
                        finalQuality.lossPercent.toString(),
                ),
            )
            finalQuality = measureGamingQuality(gen) ?: finalQuality
        }
        val remeasureAcceptable = finalQuality != null &&
            GamingPolicy.remeasureAcceptable(
                initialQuality, winner.second, finalQuality,
            )
        val trace = if (finalQuality != null &&
            finalQuality.replies > 0 && remeasureAcceptable
        ) {
            runCatching {
                CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 12_000)
            }.getOrNull()
        } else {
            null
        }
        if (finalQuality == null || finalQuality.replies == 0 ||
            !remeasureAcceptable || trace == null
        ) {
            val restored = restoreGamingRoad(
                gen, context, initialCarrier, networkAtStart,
            )
            if (restored) publishEstablishedEntry(gen, force = true)
            gamingSearchStatus = if (restored) {
                "Automatic WARP search failed, staying on WARP"
            } else {
                "Exit unproven, watcher checking"
            }
            if (sessionAlive(gen)) {
                narrate(
                    gamingSearchStatus, StepKind.POOL,
                    StepTone.WARN,
                )
            }
            return
        }
        exitIp = trace.ip
        exitCountry = trace.country
        setPhase(Phase.CONNECTED, "WARP connected")
        publishEstablishedEntry(gen, force = true)
        // Preference contract: automatic search never
        // rewrites the preferred protocol. The winner
        // stands learned per network through its score; an
        // explicit preference leads again next connect and
        // the search steps in again only if it measures
        // poor. The status says so when they differ.
        gamingMeasuredGen = gen
        gamingSearchStatus =
            "Best WARP road: ${carrierLabel(winner.first)}. " +
                "WARP UDP quality " +
                "${finalQuality.word.name.lowercase()}, " +
                "${finalQuality.medianMs} ms, " +
                "${finalQuality.lossPercent}% loss" +
                if (explicitPreferred != null &&
                    explicitPreferred != winner.first
                ) {
                    ". Preferred protocol unchanged"
                } else {
                    ""
                }
        LivingLog.log(
            "NET", "gaming automatic winner",
            mapOf(
                "carrier" to winner.first,
                "initialWord" to initialQuality.word.name.lowercase(),
                "measuredReplies" to winner.second.replies.toString(),
                "measuredMedianMs" to winner.second.medianMs.toString(),
                "finalReplies" to finalQuality.replies.toString(),
                "medianMs" to finalQuality.medianMs.toString(),
                "lossPercent" to finalQuality.lossPercent.toString(),
                "preferenceKept" to
                    (!GamingPolicy.rewritesPreferredProtocol())
                        .toString(),
            ),
        )
        narrate(gamingSearchStatus, StepKind.POOL, StepTone.GOOD)
    }

    /**
     * Restore the road the automatic search started from. True when
     * that road stands serving again, proven or honestly
     * unproven under the watcher; never a chained exit.
     */
    private fun restoreGamingRoad(
        gen: Int,
        context: Context,
        previousCarrier: String?,
        networkAtStart: String?,
    ): Boolean {
        if (!sessionAlive(gen) || !isWarpOnly()) return false
        if (AetherSupervisor.networkKey != networkAtStart) {
            // Ground moved: the handover road owns the
            // entry now; restoring an old-network road
            // would fight it.
            if (exitIp.isEmpty()) entryRestartPending.set(true)
            return warpServingActive
        }
        if (previousCarrier != null &&
            AetherSupervisor.runningCarrier?.type == previousCarrier &&
            warpServingActive && exitIp.isNotEmpty()
        ) {
            setPhase(Phase.CONNECTED, "WARP connected")
            return true
        }
        val carrier = previousCarrier?.let { carrierOf(it) }
        return withRebuildLock("rebuild") {
            if (!sessionAlive(gen) || networkDown) {
                return@withRebuildLock false
            }
            noteNetworkKey(context)
            val started = if (carrier != null) {
                startEntryOwned(
                    gen, context, "gaming automatic restore entry",
                    carrierOverride = carrier,
                    candidateOnly = true,
                    totalBudgetMs = GAMING_SEARCH_RESTORE_BUDGET_MS,
                )
            } else {
                startEntryOwned(gen, context, "gaming automatic restore entry")
            }
            if (!started || !sessionAlive(gen)) {
                entryRestartPending.set(true)
                return@withRebuildLock false
            }
            exitIp = ""
            exitCountry = ""
            serveWarpLocked(
                gen, "WARP connected", StepTone.GOOD,
                requireProof = false,
            ) && exitIp.isNotEmpty()
        }
    }

    /**
     * Actual standing entry, protocol and gateway, as one
     * display line ("MASQUE h3 · 162.159.1.1:443", IPv6
     * bracketed). Null while no entry stands; never the
     * requested protocol dressed as the actual one.
     */
    fun entryStatusText(): String? {
        val status = runCatching { AetherSupervisor.entryStatus() }.getOrNull()
            ?: return null
        val ip = status.gatewayIp.trim()
        if (ip.isEmpty() || status.gatewayPort !in 1..65535) return null
        val host = if (':' in ip && !ip.startsWith("[")) "[$ip]" else ip
        val label = status.protocolLabel.trim()
        return if (label.isEmpty()) {
            "$host:${status.gatewayPort}"
        } else {
            "$label · $host:${status.gatewayPort}"
        }
    }

    const val SAVED_CODE: String = "SAVED"

    /** Selected pool code for one subscription: SUB:<id>. */
    const val SUB_CODE_PREFIX: String = "SUB:"

    /** Selected pool code for one picked single config: ONE:<id>. */
    const val ONE_CODE_PREFIX: String = "ONE:"

    private fun subIdOf(code: String?): String? =
        code?.takeIf { it.startsWith(SUB_CODE_PREFIX) }
            ?.removePrefix(SUB_CODE_PREFIX)?.ifEmpty { null }

    private fun oneIdOf(code: String?): String? =
        code?.takeIf { it.startsWith(ONE_CODE_PREFIX) }
            ?.removePrefix(ONE_CODE_PREFIX)?.ifEmpty { null }

    /** Country pool codes are two letters; SAVED, SUB:<id> and ONE:<id> never are. */
    private fun isCountryCode(code: String?): Boolean =
        code != null && code.length == 2 && code.all { it in 'A'..'Z' }

    fun activeStarred(context: Context): Boolean {
        val raw = activeCandidate?.raw ?: return false
        return SavedExits.isStarred(context, raw)
    }

    fun activePinned(context: Context): Boolean {
        val raw = activeCandidate?.raw ?: return false
        return SavedExits.pinned(context) == raw
    }

    fun toggleStarActive(context: Context): Boolean? {
        if (phase != Phase.CONNECTED || exitIp.isEmpty()) return null
        // One capture, verified whole: candidate, IP and
        // country must still be the same serving exit, or the
        // star would pair one config with another exit's proof.
        val candidate = activeCandidate ?: return null
        val ip = exitIp
        val country = exitCountry
        if (phase != Phase.CONNECTED || activeCandidate !== candidate ||
            exitIp != ip || exitCountry != country
        ) {
            return null
        }
        val wasExactSavedSelection =
            selectedCountryCode == SAVED_CODE &&
                SavedExits.exactPick(context) == candidate.raw
        val starred = SavedExits.toggleStar(
            context,
            SavedExits.Saved(candidate.raw, candidate.name, ip, country),
        )
        if (!starred && wasExactSavedSelection) {
            clearSavedExactSelectionToAutomatic(
                context, "exact saved exit unstarred",
            )
        }
        onFavoritesChanged()
        narrate(if (starred) "Exit saved" else "Exit removed from saved", StepKind.POOL)
        return starred
    }

    fun togglePinActive(context: Context): Boolean? {
        if (phase != Phase.CONNECTED || exitIp.isEmpty()) return null
        val candidate = activeCandidate ?: return null
        val ip = exitIp
        if (phase != Phase.CONNECTED || activeCandidate !== candidate ||
            exitIp != ip
        ) {
            return null
        }
        val raw = candidate.raw
        val nowPinned = SavedExits.pinned(context) != raw
        SavedExits.setPinned(context, if (nowPinned) raw else null)
        LivingLog.log("POOL", if (nowPinned) "pinned, spare fill skipped at rebuild" else "unpinned, spare fill resumes at rebuild")
        narrate(if (nowPinned) "Exit pinned" else "Exit unpinned", StepKind.POOL)
        return nowPinned
    }

    /**
     * Pool selection: Automatic, a country, or Saved exits. Stored
     * for connect; while connected, changing pool unpins and
     * switches to a checked config from the new pool at once.
     */
    fun setCountry(context: Context, code: String?) {
        // Subscription codes arriving through the country road take
        // their own roads, so no caller can land in a pool state the
        // exact pick and refresh logic never armed.
        subIdOf(code)?.let {
            selectSubscription(context, it)
            return
        }
        oneIdOf(code)?.let {
            pickSubscriptionConfig(context, it)
            return
        }
        selectPool(context, code)
    }

    /**
     * Subscription pool selection: only that subscription's cached
     * configs rotate, checked first, spares and watcher included.
     * A cache stale past the Collector cadence refreshes in the
     * background through the tunnel, never blocking selection or
     * connect; offline it waits for connect, after TUN up.
     */
    fun selectSubscription(context: Context, id: String) {
        appContext = context.applicationContext
        if (Subscriptions.kindOf(context, id) != Subscriptions.Kind.SUB) {
            LivingLog.log("POOL", "subscription selection refused, unknown subscription")
            narrate("Subscription not found", StepKind.POOL, StepTone.WARN)
            return
        }
        selectPool(context, SUB_CODE_PREFIX + id)
        // PattNG auto update is per subscription, not per
        // selection: every due link refreshes, selected or not.
        Subscriptions.refreshDueAsync(context, SUB_REFRESH_MAX_AGE_MS)
    }

    /**
     * Exact single config pick, the starred exact road: checked
     * before serving, dead fails honest with no silent fallback,
     * consumed on proven serve, never a pin. The selected code
     * stays ONE:<id> for display; after consumption the pool is
     * the automatic pool, so spares, Next exit and the watcher
     * rotate freely instead of being trapped on one config.
     */
    fun pickSubscriptionConfig(context: Context, id: String) {
        appContext = context.applicationContext
        clearGamingForNonWarpSelection(context, "exact selection")
        val raw = Subscriptions.singleRaw(context, id)
        if (raw == null) {
            LivingLog.log("POOL", "single config pick refused, unknown config")
            narrate("Config not found", StepKind.POOL, StepTone.WARN)
            return
        }
        if (activeCandidate?.raw == raw && servingPhase()) {
            narrate("Already on this config", StepKind.POOL)
            return
        }
        val code = ONE_CODE_PREFIX + id
        val poolChanged = selectedCountryCode != code
        selectionGen.incrementAndGet()
        selectedCountryCode = code
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_COUNTRY, code).apply()
        SavedExits.setExactPick(context, raw)
        if (SavedExits.pinned(context) != null && SavedExits.pinned(context) != raw) {
            SavedExits.setPinned(context, null)
            LivingLog.log("POOL", "pin cleared by exact single config pick")
        }
        if (poolChanged) retainSparesForPool()
        LivingLog.log(
            "POOL", "exact single config picked",
            mapOf(
                "name" to (Subscriptions.entryName(context, id) ?: "config"),
                "phase" to phase.name,
                "live" to (phase != Phase.OFF && phase != Phase.FAILED).toString(),
            ),
        )
        if (phase == Phase.OFF || phase == Phase.FAILED) {
            narrate("Config picked for next connection", StepKind.POOL)
            return
        }
        switchFromPool(reason = "exact single config pick", differentDataCenter = false, exactRaw = raw)
    }

    /**
     * Exact sole pick of one config contained in a subscription
     * or pasted list, PattNG's server-row tap inside its group
     * (setSelectServer on that guid alone) on WayOut's founded
     * exact road: the pool becomes that subscription, the exact
     * pick is the sole checked candidate, dead fails honest
     * with no silent fallback to a sibling, and consumption on
     * exit proof leaves rotation inside the same subscription,
     * never trapped on the one config and never spilled into
     * Automatic. A config no longer contained, or unreadable,
     * is refused plainly; membership is judged here, never
     * trusted from the row that was tapped. Tapping the
     * subscription itself afterwards is the pool choice and
     * clears the sole pick, the escape from a dead exact.
     */
    fun pickSubscriptionExact(context: Context, id: String, raw: String) {
        appContext = context.applicationContext
        clearGamingForNonWarpSelection(context, "exact selection")
        if (Subscriptions.kindOf(context, id) != Subscriptions.Kind.SUB ||
            raw !in Subscriptions.subRawSet(context, id)
        ) {
            LivingLog.log("POOL", "contained config pick refused, not in subscription")
            narrate("Config not found", StepKind.POOL, StepTone.WARN)
            return
        }
        val candidate = ProxyLink.parse(raw)
        if (candidate == null) {
            LivingLog.log("POOL", "contained config pick refused, unreadable")
            narrate("Picked config unreadable", StepKind.POOL, StepTone.WARN)
            return
        }
        val code = SUB_CODE_PREFIX + id
        val poolChanged = selectedCountryCode != code
        selectionGen.incrementAndGet()
        selectedCountryCode = code
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_COUNTRY, code).apply()
        if (SavedExits.pinned(context) != null && SavedExits.pinned(context) != raw) {
            SavedExits.setPinned(context, null)
            LivingLog.log("POOL", "pin cleared by exact contained config pick")
        }
        if (poolChanged) retainSparesForPool()
        LivingLog.log(
            "POOL", "exact contained config picked",
            mapOf(
                "subscription" to (Subscriptions.entryName(context, id) ?: "subscription"),
                "protocol" to candidate.protocol.name,
                "phase" to phase.name,
                "live" to (phase != Phase.OFF && phase != Phase.FAILED).toString(),
            ),
        )
        // A URL subscription keeps its link and its 12 hour
        // auto update armed; a pasted list has no link and the
        // due filter passes it by, honestly.
        Subscriptions.refreshDueAsync(context, SUB_REFRESH_MAX_AGE_MS)
        if (activeCandidate?.raw == raw && servingPhase()) {
            // Already serving it proven: no exact pick to spend,
            // the subscription pool alone is the new order.
            SavedExits.setExactPick(context, null)
            narrate("Already on this config", StepKind.POOL)
            return
        }
        SavedExits.setExactPick(context, raw)
        if (phase == Phase.OFF || phase == Phase.FAILED) {
            narrate("Config picked for next connection", StepKind.POOL)
            return
        }
        switchFromPool(reason = "exact contained config pick", differentDataCenter = false, exactRaw = raw)
    }

    /**
     * A subscription entry was removed in storage. Selection or an
     * exact pick pointing at it clears to Automatic, switching live
     * through the one intent road; spares holding removed configs
     * drop so a removed config is never served from the ready set.
     */
    fun onSubscriptionRemoved(context: Context, id: String, raw: String?) {
        appContext = context.applicationContext
        subPoolCacheId = null
        if (raw != null && SavedExits.exactPick(context) == raw) {
            SavedExits.setExactPick(context, null)
            LivingLog.log("POOL", "exact pick cleared, its config was removed")
        }
        if (selectedCountryCode == SUB_CODE_PREFIX + id ||
            selectedCountryCode == ONE_CODE_PREFIX + id
        ) {
            LivingLog.log("POOL", "selected subscription removed, pool cleared to automatic")
            selectPool(context, null)
        } else {
            pruneSparesToPool("subscription removed")
        }
    }

    /** A subscription cache refreshed: ready spares outside the current pool drop, serving never moves. */
    fun onSubscriptionRefreshed(context: Context, id: String) {
        appContext = context.applicationContext
        subPoolCacheId = null
        // A sole pick whose config the refresh removed is
        // spent, never served from a stale raw the panel no
        // longer lists; rotation stays in the subscription.
        if (selectedCountryCode == SUB_CODE_PREFIX + id) {
            val exact = SavedExits.exactPick(context)
            if (exact != null && exact !in Subscriptions.subRawSet(context, id)) {
                SavedExits.setExactPick(context, null)
                LivingLog.log("POOL", "exact pick cleared, refresh removed its config")
            }
        }
        if (selectedCountryCode == null || oneIdOf(selectedCountryCode) != null ||
            selectedCountryCode == SUB_CODE_PREFIX + id
        ) {
            pruneSparesToPool("subscription refreshed")
        }
    }

    /**
     * Drop ready spares whose config left the current pool, retagging
     * the kept ones under a fresh epoch like retainSparesForPool.
     * Automatic, ONE and SUB pools only; country spares answer to
     * their proven country and Saved spares to the star, untouched.
     */
    private fun pruneSparesToPool(reason: String) {
        if (isWarpOnly()) {
            clearSpares("warp only, no spares")
            return
        }
        val pool = selectedCountryCode
        if (pool != null && oneIdOf(pool) == null && subIdOf(pool) == null) return
        val context = appContext ?: return
        val poolRaws = poolCandidates().map { it.raw }.toHashSet()
        synchronized(spareLock) {
            val epoch = spareEpoch.incrementAndGet()
            val kept = spares.filter { it.candidate.raw in poolRaws }
            val dropped = spares.size - kept.size
            spares.clear()
            spares.addAll(kept.map { it.copy(poolCode = pool, epoch = epoch) })
            LivingLog.log(
                "POOL", "spares pruned to pool",
                mapOf(
                    "reason" to reason, "kept" to kept.size.toString(),
                    "dropped" to dropped.toString(),
                    "pool" to (pool ?: "automatic"),
                ),
            )
        }
    }

    private fun selectPool(context: Context, code: String?) {
        if (code != WARP_CODE) {
            clearGamingForNonWarpSelection(context, "pool selection")
        }
        // A pool choice supersedes any exact starred pick.
        if (SavedExits.exactPick(context) != null) {
            SavedExits.setExactPick(context, null)
            LivingLog.log("POOL", "exact saved pick cleared by pool choice")
        }
        val changed = selectedCountryCode != code
        val wasWarp = selectedCountryCode == WARP_CODE
        selectionGen.incrementAndGet()
        selectedCountryCode = code
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_COUNTRY, code).apply()
        LivingLog.log("APP", "pool selection", mapOf("pool" to (code ?: "automatic")))
        if (changed) retainSparesForPool()
        if (changed && tunUp && servingPhase() && !switching.get()) {
            val active = activeCandidate
            if (active != null && poolMember(active)) {
                // Live pool change, serving exit already a
                // member of the new pool: keep serving it.
                // Spares retained above; spares still short
                // refill at the next connect, rebuild or
                // teardown switch, never beside live serving.
                LivingLog.log(
                    "POOL", "pool change satisfied, serving exit belongs to new pool, staying",
                    mapOf(
                        "name" to active.name,
                        "pool" to (code ?: "automatic"),
                        "spares" to spareCount().toString(),
                        "sparesOwed" to (SPARE_TARGET - spareCount()).coerceAtLeast(0).toString(),
                    ),
                )
                narrate("Exit already in this pool, staying", StepKind.POOL)
                return
            }
        }
        if ((changed && (code == WARP_CODE || wasWarp)) ||
            (!changed && code == WARP_CODE && !warpServingActive)
        ) {
            // To WARP, from WARP, or WARP re-picked after a
            // failed live switch restored the chained exit:
            // the dedicated live switch, queued whole while
            // connecting, offline or rebuilding.
            if (phase != Phase.OFF && phase != Phase.FAILED) {
                appContext = context.applicationContext
                queueWarpLiveSwitch("pool change")
            }
            return
        }
        if (changed && phase != Phase.OFF && phase != Phase.FAILED) {
            // Pool change in any live phase goes through the
            // one intent road: switchFromPool runs it now when
            // serving, queues it during connect, entry
            // recovery, reload or offline, and the drain
            // rechecks pool membership and pin at serve time,
            // so a connect that already picked from the new
            // pool never switches a second time after TUN up
            // and a pin standing through connect is preserved.
            appContext = context.applicationContext
            switchFromPool(
                reason = "pool change",
                differentDataCenter = false,
                preservePin = !tunUp,
                duringConnect = !tunUp,
            )
        }
    }

    /**
     * Next exit: next random data center config from the active
     * pool, checked before serving, unpins.
     */
    fun nextExit() {
        LivingLog.log("APP", "next exit pressed")
        if (isWarpOnly()) {
            narrate("WARP only, no next exit", StepKind.POOL)
            return
        }
        switchFromPool(reason = "next exit", differentDataCenter = true)
    }

    /**
     * Exact pick proof verdict, only on exit proof: a pick
     * that merely started serving, or whose proof has not
     * landed, is never spent, so a failed proof never
     * silently spends the user's exact order. A Saved exact
     * row is the standing selection and proof keeps it for
     * the next connection and the next process; a single or
     * contained subscription pick keeps its one-shot road
     * and is consumed here. The proof retry and the serving
     * proof both land here.
     */
    private fun consumeExactPickOnProof(context: Context, raw: String?) {
        val exact = SavedExits.exactPick(context)
        val after = SavedExits.exactPickAfterProof(
            selectedCountryCode, exact, raw,
        )
        if (exact != null && after == null) {
            SavedExits.setExactPick(context, null)
            LivingLog.log("POOL", "exact pick consumed on exit proof")
        }
    }

    /**
     * The standing Saved exact config was removed or
     * unstarred. Selection clears to Automatic for the next
     * connection instead of silently reverting to the whole
     * Saved pool and choosing another saved config at
     * random. A live serving exit is not switched by the
     * removal itself; spares from the old Saved selection
     * drop, and the country surface shows Automatic at once.
     */
    fun clearSavedExactSelectionToAutomatic(
        context: Context,
        reason: String,
    ) {
        appContext = context.applicationContext
        clearGamingForNonWarpSelection(context, "saved exact removed")
        if (selectedCountryCode != SAVED_CODE) return
        selectionGen.incrementAndGet()
        selectedCountryCode = null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_COUNTRY, null).apply()
        SavedExits.setExactPick(context, null)
        clearSpares(reason)
        LivingLog.log(
            "POOL",
            "exact saved selection removed, selection cleared to automatic",
            mapOf("reason" to reason),
        )
        fireStateListener()
    }

    /**
     * Exact starred pick from the Saved exits list, the
     * standing selection: stored with the Saved pool code,
     * sole checked candidate at every connect, never
     * consumed by proven serve, never a pin (watcher and
     * Next exit stay free inside a session, and the next
     * connection still returns to this config). Live: switch
     * to that exact config, checked then exit-proven, staying
     * on the current exit when it does not answer or prove,
     * with the exact selection still standing for the next
     * connection. Already serving it still records the
     * selection before saying so. Tapping the Saved header
     * is the pool choice and clears this pick in selectPool.
     * A standing pin on another exit is cleared: this pick
     * is the newer order. A row whose star was removed
     * meanwhile is refused plainly, never served from a
     * stale raw and never replaced by a random saved exit.
     */
    fun pickSavedExact(context: Context, raw: String) {
        appContext = context.applicationContext
        clearGamingForNonWarpSelection(context, "exact selection")
        if (!SavedExits.isStarred(context, raw)) {
            LivingLog.log("POOL", "exact saved pick refused, not starred")
            narrate("Config not found", StepKind.POOL, StepTone.WARN)
            return
        }
        val alreadyServing =
            activeCandidate?.raw == raw && servingPhase()
        val poolChanged = selectedCountryCode != SAVED_CODE
        selectionGen.incrementAndGet()
        selectedCountryCode = SAVED_CODE
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_COUNTRY, SAVED_CODE).apply()
        SavedExits.setExactPick(context, raw)
        if (SavedExits.pinned(context) != null && SavedExits.pinned(context) != raw) {
            SavedExits.setPinned(context, null)
            LivingLog.log("POOL", "pin cleared by exact saved pick")
        }
        if (poolChanged) retainSparesForPool()
        LivingLog.log(
            "POOL", "exact saved exit picked",
            mapOf("phase" to phase.name, "live" to (phase != Phase.OFF && phase != Phase.FAILED).toString()),
        )
        if (alreadyServing) {
            narrate("Already on this saved exit", StepKind.POOL)
            return
        }
        if (phase == Phase.OFF || phase == Phase.FAILED) {
            narrate("Saved exit picked for next connection", StepKind.POOL)
            return
        }
        switchFromPool(reason = "exact saved pick", differentDataCenter = false, exactRaw = raw)
    }

    /** Manual cleanness recheck: forced fetch, cache bypassed. */
    fun checkCleannessNow() {
        if (gamingBackgroundPaused()) {
            narrate(
                "Cleanness waits until gaming ends",
                StepKind.CLEAN, StepTone.WARN,
            )
            return
        }
        if (phase != Phase.CONNECTED || networkDown) return
        val gen = sessionGen.get()
        val ip = exitIp
        if (ip.isNotEmpty()) {
            LivingLog.log("CLEAN", "manual cleanness recheck", mapOf("ip" to redactedIp(ip)))
            scoreCleanness(gen, ip, force = true)
            return
        }
        // Audit medium: recheck works even when proof never landed.
        // Identity guard: the proof lands only for the exit and
        // ownership epoch that asked; a switch or stop meanwhile
        // drops it instead of overwriting the new exit identity.
        val epoch = ownershipEpoch.get()
        val activeRaw = activeCandidate?.raw
        thread(name = "wayout-cleanness-proof", isDaemon = true) {
            // Global probe gate, one permit, bounded wait:
            // a manual recheck never stacks on a batch.
            val got = acquireProbePermitsTimed(1, PING_DELAY_MS, "cleanness proof")
            if (!got) {
                LivingLog.log("CLEAN", "cleanness proof yielded, probe gate busy")
                return@thread
            }
            val proof = try {
                CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 12_000)
            } catch (e: Throwable) {
                LivingLog.log("CLEAN", "cleanness proof threw, counted no proof")
                null
            } finally {
                releaseProbePermits(1, "cleanness proof")
            } ?: return@thread
            if (!owns(gen, epoch) || activeCandidate?.raw != activeRaw) {
                LivingLog.log("CLEAN", "cleanness proof stale, ownership moved, dropped")
                return@thread
            }
            if (isWarpOnly()) activeName = WARP_CODE
            exitIp = proof.ip
            exitCountry = proof.country
            fireStateListener()
            scoreCleanness(gen, proof.ip, force = true)
        }
    }

    /**
     * Automatic cleanness after exit proof, Bettbox copy in
     * Cleanness: per-IP cache-first, 30-day TTL, 1024 entries,
     * Scamalytics page through the serving chain. Display only,
     * no selection influence. Runs on its own thread, never in
     * the connect path; a stale result for an exit no longer
     * serving is dropped.
     */
    private fun scoreCleanness(gen: Int, ip: String, force: Boolean = false) {
        if (networkDown || gamingBackgroundPaused()) return
        val context = appContext ?: return
        // Identity captured at ask time: session, ownership
        // epoch and serving config. The same IP on a newer exit
        // is a different identity and never inherits this score.
        val epoch = ownershipEpoch.get()
        val activeRaw = activeCandidate?.raw
        val key = "$gen:$epoch:$ip"
        if (!force && cleannessScoredKey == key && exitRisk?.ip == ip) return
        // Failure backoff (slice 2): an automatic fetch that
        // just failed does not refetch on every proof. The
        // wait is Mullvad's traffic timeout; a manual forced
        // recheck bypasses it, the press is the order.
        if (!force) {
            val failedAt = cleannessFailAtMs[key]
            if (failedAt != null && nowMs() - failedAt < TRAFFIC_TIMEOUT_MS) {
                LivingLog.log("CLEAN", "cleanness automatic fetch in failure backoff")
                return
            }
        }
        if (!cleannessInFlight.add(key)) {
            // A forced recheck is never dropped behind an
            // in-flight automatic fetch (slice 3): it runs as
            // soon as that fetch lands.
            if (force) {
                cleannessForcePending.add(key)
                LivingLog.log("CLEAN", "forced cleanness recheck queued behind in-flight fetch")
            }
            return
        }
        thread(name = "wayout-cleanness", isDaemon = true) {
          try {
            // Global probe budget seam: cleanness is display
            // only, so its fetch waits behind a switch batch,
            // entry recovery or reload instead of stacking on
            // the entry beside them. Identity is rechecked
            // after the wait; a moved exit drops the fetch.
            // Cancel by identity: the wait ends the moment
            // the exit it was scoring stops serving, instead
            // of holding a thread behind a rebuild for an
            // exit nobody shows any more. The fetch itself
            // is deadline-bounded in SocksHttp and its
            // result is dropped by the same identity check.
            while (sessionAlive(gen) && owns(gen, epoch) && exitIp == ip &&
                activeCandidate?.raw == activeRaw &&
                (switching.get() || recoveringEntry.get() || reloading.get() || networkDown)
            ) {
                try {
                    Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    return@thread
                }
            }
            if (!owns(gen, epoch) || exitIp != ip || activeCandidate?.raw != activeRaw) return@thread
            // Global probe gate, one permit: cleanness is
            // display only and yields to every other probe.
            // A cache hit needs no permit and no fetch, so it
            // is read before the gate when not forced.
            val cached = if (force) null else Cleanness.cached(context, ip)
            val result = if (cached != null) {
                cached
            } else {
                if (!tryProbePermits(1, "cleanness fetch")) {
                    LivingLog.log("CLEAN", "cleanness fetch yielded, probe gate busy")
                    cleannessFailAtMs[key] = nowMs()
                    return@thread
                }
                try {
                    Cleanness.resultFor(context, ip, CoreManager.SOCKS_PORT, force)
                } catch (e: Throwable) {
                    LivingLog.log(
                        "CLEAN", "cleanness fetch threw, counted failed",
                        mapOf(
                            "error" to LivingLog.redact(
                                (e.message ?: e.javaClass.simpleName).take(512),
                            ),
                        ),
                    )
                    null
                } finally {
                    releaseProbePermits(1, "cleanness fetch")
                }
            }
            if (result == null) {
                cleannessFailAtMs[key] = nowMs()
                return@thread
            }
            cleannessFailAtMs.remove(key)
            if (!owns(gen, epoch) || exitIp != ip ||
                activeCandidate?.raw != activeRaw
            ) return@thread
            exitRisk = result
            cleanPercent = result.percent
            cleanLevel = result.level.name
            cleannessScoredKey = key
            LivingLog.log(
                "CLEAN",
                "cleanness scored",
                mapOf(
                    "ip" to redactedIp(ip),
                    "percent" to result.percent.toString(),
                    "level" to result.level.name,
                ),
            )
            fireStateListener()
          } finally {
            cleannessInFlight.remove(key)
            if (cleannessForcePending.remove(key) && owns(gen, epoch) && exitIp == ip &&
                activeCandidate?.raw == activeRaw
            ) {
                scoreCleanness(gen, ip, force = true)
            }
          }
        }
    }

    private fun clearCleanness() {
        cleanPercent = -1
        cleanLevel = ""
        exitRisk = null
        cleannessScoredKey = null
    }

    // ------------------------------------------------------------- prefs

    fun routingEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeBoolean(KEY_ROUTING_ENABLED, true)

    fun setRoutingEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ROUTING_ENABLED, enabled).apply()
        LivingLog.log("APP", if (enabled) "routing turned on" else "routing turned off")
    }

    // Manual bypass (ManualRouting): the stored text is the
    // user's own list, so it is never logged, only its parsed
    // counts. CoreManager re-reads it at every serving build,
    // so an exit switch or reconnect picks up an edit; nothing
    // polls beside live traffic. The user-chosen DNS feature
    // was removed completely on 2026-12-26: its old preference
    // keys are never read again and stand ignored on upgrade,
    // harmless beside the v0.9.19 road (DnsConfig).
    fun manualBypass(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY_MANUAL_BYPASS, "") ?: ""

    fun setManualBypass(context: Context, text: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MANUAL_BYPASS, text).apply()
        val parsed = ManualRouting.parse(text)
        LivingLog.log(
            "APP", "manual bypass list saved",
            mapOf(
                "entries" to parsed.entries.toString(),
                "invalid" to parsed.invalid.size.toString(),
            ),
        )
    }

    // PattNG SettingsManager.isVpnMode copy: pref_mode, VPN default,
    // anything else is proxy only. Named adaptation: SharedPreferences
    // store instead of MMKV, same values.
    fun isVpnMode(context: Context): Boolean {
        val mode = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeString(KEY_MODE, null)
        return mode == null || mode == "VPN"
    }

    fun setVpnMode(context: Context, vpn: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, if (vpn) "VPN" else "Proxy").apply()
        LivingLog.log("APP", if (vpn) "mode set to VPN" else "mode set to proxy only")
    }

    /**
     * Kill switch (Windscribe's Auto-Connect blocking,
     * adapted): in VPN mode the TUN is raised before the
     * search and held through failure, so other apps'
     * traffic cannot leak direct while WayOut searches,
     * rotates exits, or sits failed. Default off: a blocking
     * failure holds the phone until the user retries or
     * disconnects, so it is a chosen posture, never a
     * surprise. Proxy only has no TUN to hold and ignores it.
     */
    fun killSwitch(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeBoolean(KEY_KILL_SWITCH, false)

    fun setKillSwitch(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_KILL_SWITCH, enabled).apply()
        LivingLog.log("APP", if (enabled) "kill switch turned on" else "kill switch turned off")
    }

    // GPS spoofing (GpsSpoof): desired state only. The
    // service owns applying and restoring, reconciling on
    // exit identity, the settings tick and teardown. The
    // picked point is stored as the text the user typed,
    // validated on every read: an unknown source reads as
    // follow-exit and an out of range point reads as no
    // picked point, never a guessed place. Coordinates are
    // location data and are never logged, only mode and
    // source, the manual bypass counts-only rule.
    fun gpsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeBoolean(KEY_GPS_ENABLED, false)

    fun gpsSource(context: Context): GpsSpoofPolicy.Source =
        GpsSpoofPolicy.sourceOf(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .safeString(KEY_GPS_SOURCE, null),
        )

    fun gpsPickedLatitude(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY_GPS_PICKED_LAT, "") ?: ""

    fun gpsPickedLongitude(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY_GPS_PICKED_LNG, "") ?: ""

    fun gpsDesired(context: Context): GpsSpoofPolicy.Desired =
        // Simplified GPS (user order): one switch, the
        // point always follows the proven exit country.
        // A picked point saved by an older build is
        // ignored here and cleared on the next save.
        GpsSpoofPolicy.Desired(
            enabled = gpsEnabled(context),
            source = GpsSpoofPolicy.Source.FOLLOW_EXIT,
            picked = null,
        )

    fun setGpsSpoofing(
        context: Context,
        enabled: Boolean,
        source: GpsSpoofPolicy.Source,
        pickedLatitude: String,
        pickedLongitude: String,
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_GPS_ENABLED, enabled)
            .putString(KEY_GPS_SOURCE, "follow")
            .remove(KEY_GPS_PICKED_LAT)
            .remove(KEY_GPS_PICKED_LNG)
            .apply()
        LivingLog.log(
            "APP", "gps spoofing settings saved",
            mapOf(
                "enabled" to enabled.toString(),
                "source" to GpsSpoofPolicy.storedSource(source),
            ),
        )
    }

    // PattNG proxy sharing copy: PREF_PROXY_SHARING gates the LAN
    // listen, PREF_SOCKS_PORT, PREF_SOCKS_USERNAME and
    // PREF_SOCKS_PASSWORD carry the shared inbound's port and
    // credentials, SettingsManager trims credentials and treats
    // empty as absent. Named adaptations: SharedPreferences store
    // instead of MMKV, a credentials switch of its own (off means
    // no auth whatever the fields hold), and the LAN inbound is
    // its own inbound beside the loopback one, so credentials
    // never lock the TUN bridge and the internal proofs out of
    // the serving SOCKS they dial without auth. Sharing defaults
    // off, PattNG's own default, per user order 2026-12-21: the
    // guest inbound and its screen-off wake lock kept the CPU
    // awake on fresh installs that never asked to share, and
    // Android battery use showed it. The stored value is read
    // as a choice, not a default: an explicitly stored on or off
    // stands, an absent key resolves off, so fresh installs and
    // existing implicit-on installs land off together and only a
    // deliberate Settings choice turns sharing on. Disabled, no
    // socks-lan inbound is built and no LAN wake lock is taken;
    // both roads read this one fact (LanSharingPolicy).
    fun lanSharing(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = if (prefs.contains(KEY_LAN_SHARING)) {
            prefs.safeBoolean(KEY_LAN_SHARING, false)
        } else {
            null
        }
        return LanSharingPolicy.resolve(stored)
    }

    fun lanAuthEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeBoolean(KEY_LAN_AUTH, false)

    /**
     * The auth the LAN inbound really runs: the switch on and
     * both credentials non-blank after trim, PattNG
     * SettingsManager's empty-is-absent rule. Contract for the
     * core chunk: build the socks-lan inbound from this, never
     * from lanAuthEnabled alone, blank or default credentials
     * mean no-auth sharing and never refuse or kill sharing,
     * Routing and DNS for socks-lan are CoreManager's LAN
     * guard: guests chain, never direct, loopback and reserved
     * blocked, private LAN destinations reachable by chain.
     */
    /**
     * The SOCKS5 credential shape CoreManager enforces:
     * 1 to 255 UTF-8 bytes each after trim, no control
     * characters, no colon in the username (the share
     * shape splits user:pass on its first colon). One
     * definition here so posture, share text and the core
     * can never disagree about whether auth stands.
     * Named limit: the settings screen itself is outside
     * these files, so field-level validation there is
     * still owed; this gate is what keeps a bad stored
     * pair from being presented as working auth.
     */
    fun lanCredentialShapeOk(username: String, password: String): Boolean {
        val user = username.trim()
        val pass = password.trim()
        return user.toByteArray(Charsets.UTF_8).size in 1..255 &&
            pass.toByteArray(Charsets.UTF_8).size in 1..255 &&
            user.none { it.isISOControl() } &&
            pass.none { it.isISOControl() } &&
            ':' !in user
    }

    fun lanAuthEffective(context: Context): Boolean =
        lanAuthEnabled(context) &&
            lanCredentialShapeOk(lanUsername(context), lanPassword(context))

    /**
     * Plain LAN posture log at every serving start and LAN
     * settings save: sharing and auth both default off (user
     * order), so an open LAN proxy is said out loud, and auth
     * requested with blank credentials runs as no-auth
     * sharing, named plainly, never refused and never silent.
     */
    @Volatile
    private var lastLanPostureLog: String = ""

    private fun logLanPosture(context: Context, where: String) {
        if (!lanSharing(context)) {
            lastLanPostureLog = ""
            return
        }
        // Unchanged posture logs once; a changed posture
        // or port logs again. The where tag alone is not
        // a state change worth a line every serve.
        val posture = when {
            lanAuthEffective(context) -> "auth-on"
            lanAuthEnabled(context) &&
                lanUsername(context).trim().isNotEmpty() &&
                lanPassword(context).trim().isNotEmpty() -> "auth-refused"
            lanAuthEnabled(context) -> "auth-blank"
            else -> "auth-off"
        } + "|" + lanPort(context)
        if (posture == lastLanPostureLog) return
        lastLanPostureLog = posture
        when {
            lanAuthEffective(context) -> LivingLog.log(
                "APP", "local network proxy sharing on, authentication on",
                mapOf("where" to where, "port" to lanPort(context).toString()),
            )
            lanAuthEnabled(context) &&
                lanUsername(context).trim().isNotEmpty() &&
                lanPassword(context).trim().isNotEmpty() -> LivingLog.log(
                "APP",
                "local network proxy authentication requested but credentials outside the socks shape, sharing refused by core",
                mapOf("where" to where, "port" to lanPort(context).toString()),
            )
            lanAuthEnabled(context) -> LivingLog.log(
                "APP",
                "local network proxy authentication requested but credentials blank, sharing on without authentication",
                mapOf("where" to where, "port" to lanPort(context).toString()),
            )
            else -> LivingLog.log(
                "APP",
                "local network proxy sharing on without authentication, anyone on the local network can use it",
                mapOf("where" to where, "port" to lanPort(context).toString()),
            )
        }
    }

    fun lanUsername(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeString(KEY_LAN_USERNAME, "") ?: ""

    fun lanPassword(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeString(KEY_LAN_PASSWORD, "") ?: ""

    fun lanPort(context: Context): Int {
        val port = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeInt(KEY_LAN_PORT, DEFAULT_LAN_PORT)
        return if (port in 1..65535) port else DEFAULT_LAN_PORT
    }

    fun setLanProxy(
        context: Context, sharing: Boolean, auth: Boolean,
        username: String, password: String, port: Int,
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_LAN_SHARING, sharing)
            .putBoolean(KEY_LAN_AUTH, auth)
            .putString(KEY_LAN_USERNAME, username)
            .putString(KEY_LAN_PASSWORD, password)
            .putInt(KEY_LAN_PORT, port)
            .apply()
        LivingLog.log(
            "APP", "local network proxy settings saved",
            mapOf(
                "sharing" to sharing.toString(), "auth" to auth.toString(),
                "port" to port.toString(),
                "credentialsSet" to (username.isNotBlank() && password.isNotBlank()).toString(),
            ),
        )
        logLanPosture(context, "settings save")
        if (sharing && auth && username.isNotBlank() && password.isNotBlank() &&
            !lanCredentialShapeOk(username, password)
        ) {
            narrate(
                "Local network proxy credentials not usable, sharing refused",
                StepKind.WARN, StepTone.WARN,
            )
        }
        if (sharing && !(auth && lanCredentialShapeOk(username, password)) &&
            !(auth && username.isNotBlank() && password.isNotBlank()) &&
            phase != Phase.OFF && phase != Phase.FAILED
        ) {
            narrate(
                "Local network proxy open without authentication",
                StepKind.WARN, StepTone.WARN,
            )
        }
    }

    /** The address a guest device dials: hotspot gateway or LAN IP. */
    data class LanShareAddress(val ip: String, val hotspot: Boolean)

    /**
     * The phone address other devices reach the shared SOCKS at.
     * Hotspot first: Android tethering raises its own interface
     * (ap, softap, swlan, a second wlan, rndis for USB) holding the
     * gateway address guests see as their default gateway, usually
     * the .1 of its subnet, so a tethering interface address wins
     * over the Wi-Fi client address. Then the active non-VPN
     * Wi-Fi or Ethernet network's own link address, then a
     * Wi-Fi, Ethernet or Wi-Fi Direct interface address. No
     * such road, no address: the TUN and cellular interfaces
     * carry site-local addresses no guest can dial, and
     * dressing one as the share QR would be a fake address,
     * so null stands and the panel says no local network
     * (LanSharingPolicy). Named limit: Android publishes no
     * hotspot address API, the interface name and gateway
     * shape are the evidence.
     */
    fun lanShareAddress(context: Context): LanShareAddress? {
        val interfaces = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        }.getOrDefault(emptyList())
        data class Candidate(val name: String, val ip: String)
        val candidates = ArrayList<Candidate>()
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses) {
                if (addr is java.net.Inet4Address && addr.isSiteLocalAddress) {
                    candidates.add(Candidate(iface.name.lowercase(), addr.hostAddress ?: continue))
                }
            }
        }
        val tethering = candidates.filter { LanSharingPolicy.isTetheringInterface(it.name) }
        if (tethering.isNotEmpty()) {
            val gateway = tethering.firstOrNull { it.ip.endsWith(".1") } ?: tethering.first()
            return LanShareAddress(gateway.ip, hotspot = true)
        }
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) continue
                val link = cm.getLinkProperties(network) ?: continue
                for (linkAddress in link.linkAddresses) {
                    val addr = linkAddress.address
                    if (addr is java.net.Inet4Address && addr.isSiteLocalAddress) {
                        return LanShareAddress(addr.hostAddress ?: continue, hotspot = false)
                    }
                }
            }
        }
        val lan = candidates.firstOrNull { LanSharingPolicy.isLanInterface(it.name) }
        return lan?.let { LanShareAddress(it.ip, hotspot = false) }
    }

    /**
     * PattNG SocksFmt.toUri copy, the v2rayNG family share format:
     * socks:// plus base64 of user:pass (or a bare colon with no
     * credentials) as userinfo, host, port and the remark. The
     * same shape v2rayN parses, plain or base64 userinfo.
     */
    fun lanShareUri(ip: String, port: Int, auth: Boolean, username: String, password: String): String {
        val user = username.trim()
        val pass = password.trim()
        val pw = if (auth && lanCredentialShapeOk(user, pass)) "$user:$pass" else ":"
        val userInfo = android.util.Base64.encodeToString(
            pw.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP,
        ).trimEnd('=')
        val encoded = java.net.URLEncoder.encode(userInfo, Charsets.UTF_8.toString())
            .replace("+", "%20")
        return "socks://$encoded@$ip:$port#WayOut"
    }

    /** LAN IPv4 of this phone for the shared SOCKS address, or null off LAN. */
    fun lanSocksAddress(context: Context): String? =
        lanShareAddress(context)?.let { "${it.ip}:${lanPort(context)}" }

    fun bypassLan(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeBoolean(KEY_BYPASS_LAN, true)

    fun appThemeId(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY_APP_THEME, "system") ?: "system"

    fun appAccentId(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY_APP_ACCENT, "default") ?: "default"

    fun setAppAccentId(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_APP_ACCENT, id).apply()
        LivingLog.log("APP", "accent set to $id")
    }

    fun pureBlack(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeBoolean(KEY_PURE_BLACK, false)

    fun setPureBlack(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PURE_BLACK, enabled).apply()
        LivingLog.log("APP", if (enabled) "pure black turned on" else "pure black turned off")
    }

    fun setAppThemeId(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_APP_THEME, id).apply()
        LivingLog.log("APP", "theme set to $id")
    }

    fun setBypassLan(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_BYPASS_LAN, enabled).apply()
        LivingLog.log("APP", if (enabled) "bypass lan turned on" else "bypass lan turned off")
    }

    fun geoSource(context: Context): String {
        // A source an older build offered and this one no
        // longer carries must not ride into the download URL:
        // every geo fetch would fail against a dead repo and
        // the settings row would name a source no picker
        // holds. Unknown reads as the default; the stored
        // value itself is left alone
        // until the user picks again.
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY_GEO_SOURCE, GeoAssets.DEFAULT_SOURCE)
        // The removed Global row's stored id resolves to the
        // Iran default here, the preset it actually ran; the
        // stored value itself is left alone until the user
        // picks again, and nothing else is cleared.
        return GeoAssets.resolveSourceId(stored)
    }

    fun setGeoSource(context: Context, source: String) {
        val stored = GeoAssets.resolveSourceId(source)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_GEO_SOURCE, stored).apply()
        LivingLog.log(
            "APP", "routing data source changed",
            mapOf(
                "source" to stored,
                "preset" to GeoAssets.presetFor(stored).id,
            ),
        )
    }

    fun geoUpdatedAt(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeLong(KEY_GEO_UPDATED_AT, 0L)

    fun setGeoUpdatedAt(context: Context, atMs: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_GEO_UPDATED_AT, atMs).apply()
    }

    fun perAppEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeBoolean(KEY_PER_APP_ENABLED, false)

    fun setPerAppEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PER_APP_ENABLED, enabled).apply()
        LivingLog.log("APP", if (enabled) "split tunneling turned on" else "split tunneling turned off")
    }

    fun perAppSet(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeStringSet(KEY_PER_APP_SET, emptySet()) ?: emptySet()

    fun setPerAppSet(context: Context, packages: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_PER_APP_SET, packages).apply()
        LivingLog.log("APP", "split tunneling selection changed", mapOf("apps" to packages.size.toString()))
    }

    fun perAppBypass(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).safeBoolean(KEY_PER_APP_BYPASS, false)

    fun setPerAppBypass(context: Context, bypass: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PER_APP_BYPASS, bypass).apply()
        LivingLog.log("APP", if (bypass) "split tunneling bypass mode on" else "split tunneling bypass mode off")
    }

    // ------------------------------------------------------------- connect

    /**
     * The connect road, blocking on the caller's thread: claim the
     * session, entry up, list through the entry, checked selection from
     * the selected pool, spare fill, serving core, exit proof, then
     * PROVING until the TUN raises and onTunUp completes the session.
     * Returns false on entry, list, no answering config, or core
     * failure, with the phase and narration saying which. A failed
     * display proof alone does not fail the connect; the watcher and
     * proof retry judge it from PROVING. Stale cleanup stops only the
     * cores this generation owns.
     */
    fun prepare(context: Context): Boolean {
        // Build identity in the log itself: version code
        // alone cannot tell the arm64 and armv7 packages
        // apart (header code 36 against arm64 APK code 35
        // in the 2026-12-28 log), so ABI rides beside it.
        // No versionCode scheme change.
        runCatching {
            val info = context.packageManager.getPackageInfo(
                context.packageName, 0,
            )
            LivingLog.log(
                "APP", "build identity",
                mapOf(
                    "versionName" to (info.versionName ?: "unknown"),
                    "versionCode" to info.longVersionCode.toString(),
                    "supportedAbis" to
                        android.os.Build.SUPPORTED_ABIS.joinToString(","),
                ),
            )
        }
        // Reconnect against a dying prepare or a shutdown still
        // tearing down: interrupt the dying thread and wait for
        // it bounded, outside the lifecycle lock, instead of
        // refusing forever behind a prepare that shutdown
        // already claimed. A prepare still alive after the
        // bound refuses honestly; claiming over it could let
        // its stale starts replace the new session's cores.
        val waitDeadline = nowMs() + PING_TIMEOUT_MS
        while (true) {
            var claimFree = false
            var dying: Thread? = null
            synchronized(lifecycleLock) {
                when {
                    shutdownInFlight || blockingHoldInFlight -> Unit
                    prepareInFlightGen == 0 -> claimFree = true
                    sessionAlive(prepareInFlightGen) -> {
                        LivingLog.log("APP", "prepare refused, earlier prepare still running")
                        return false
                    }
                    else -> dying = prepareThread
                }
            }
            if (claimFree) break
            dying?.interrupt()
            if (nowMs() >= waitDeadline) {
                LivingLog.log(
                    "APP",
                    "prepare refused, previous connect or shutdown still stopping past bound",
                )
                narrate("Previous connection still stopping", StepKind.STATE, StepTone.WARN)
                return false
            }
            try {
                dying?.join(CONNECTIVITY_CHECK_INTERVAL_MS)
                    ?: Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS / 10)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        val gen: Int
        synchronized(lifecycleLock) {
            if (prepareInFlightGen != 0 || shutdownInFlight || blockingHoldInFlight) {
                LivingLog.log("APP", "prepare refused, lifecycle moved during wait")
                return false
            }
            val previousGen: Int
            synchronized(coreStartLock) {
                stopped = false
                previousGen = sessionGen.get()
                gen = sessionGen.incrementAndGet()
            }
            LivingLog.log(
                "APP", "session generation changed, prepare claimed",
                mapOf(
                    "previousGen" to previousGen.toString(),
                    "batchGen" to gen.toString(),
                    "callerFn" to LivingLog.callerName(1),
                    "spareAgesBefore" to spareAgesField(),
                ) + stateFields(),
            )
            activeGen = gen
            sessionStartedMs = nowMs()
            prepareInFlightGen = gen
            // A serving or entry core still running at claim
            // is a stale leftover of the ended session: stop
            // it now, so checked selection never probes beside
            // it and it never serves into this session.
            if (servingRunning() &&
                !stopServingForTeardown("stale serving stopped at prepare claim")
            ) {
                // Named, not hidden: selection probes may run
                // beside the leftover until the serving start
                // stops it first or refuses, which is the
                // hard gate against serving over it.
                LivingLog.log(
                    "APP", "stale serving stop unconfirmed at prepare claim",
                )
            }
            if (entryOwnerGen != gen && entryRunning()) {
                entryOwnerGen = 0
                entrySpawnGen.incrementAndGet()
                runCatching { AetherSupervisor.stop("stale entry stopped at prepare claim") }
            }
            AetherSupervisor.deathListener = null
            AetherSupervisor.condemnedPeerMoveListener = null
            // New session, new ground (slice 1): queued switches,
            // epochs and single-flight flags from any earlier
            // session are reset, never carried into this one.
            if (gamingSearching) {
                gamingSearchCancel.set(true)
                gamingSearchThread?.interrupt()
            }
            pendingSwitch.set(null)
            pendingHandover.set(false)
            handoverDuringConnect.set(false)
            switching.set(false)
            recoveringEntry.set(false)
            reloading.set(false)
            proofRetryClaim.set(0)
            wakeClaim.set(0)
            deadCandidates.clear()
            cleannessInFlight.clear()
            cleannessForcePending.clear()
            bumpEpoch("state transition")
            captiveDown = false
            entryPausedOffline = false
            entryRestartPending.set(false)
            pendingReturnChanged = false
            resetIncident()
            cleannessFailAtMs.clear()
            clearTrafficNumbers()
            tunUp = false
            blockingHold = false
            appContext = context.applicationContext
            LivingLog.init(context)
            loadSelection(context)
            clearHistory()
            connectFloor = 0
            connectedSinceMs = 0
            activeName = ""
            exitIp = ""
            exitCountry = ""
            pingMs = -1
            lastPolledUpstream = -1L
            clearCleanness()
            LivingLog.log(
                "POOL", "spares cleared at prepare",
                mapOf(
                    "reason" to "new session prepare",
                    "spareAgesBefore" to spareAgesField(),
                ) + stateFields(),
            )
            synchronized(spareLock) {
                spareEpoch.incrementAndGet()
                spares.clear()
            }
            staleListRefreshPending = false
            sessionRoutingWanted = false
            sessionRouting = false
            watcherSuspicion = false
            lastVerdictWasEntry = null
            activeCandidate = null
            warpServingActive = false
            noteConnectFloor(5)
            setPhase(Phase.ENTRY, "Connecting entry")
        }
        prepareThread = Thread.currentThread()
        var result = false
        try {
            result = prepareBody(context, gen)
            return result
        } catch (e: Throwable) {
            // A throwing connect is a failed connect, logged,
            // never a dead service thread with phase stranded.
            LivingLog.log(
                "APP", "prepare failed with error",
                mapOf(
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                    "batchGen" to gen.toString(),
                ),
            )
            if (sessionAlive(gen)) setPhase(Phase.FAILED, "Connect failed")
            return false
        } finally {
            if (prepareThread === Thread.currentThread()) prepareThread = null
            finishPrepare(gen, result)
        }
    }

    /**
     * Prepare exit, success or not: a stale or failed prepare
     * stops the entry and serving core it started, under the
     * lifecycle lock, only while its generation is still the
     * last claimed. A newer prepare owns the cores and this
     * cleanup leaves them alone; its own starts replace any
     * stale ones. No SOCKS is left running while phase is
     * OFF or FAILED.
     */
    private fun finishPrepare(gen: Int, succeeded: Boolean) {
        synchronized(lifecycleLock) {
            if (prepareInFlightGen == gen) prepareInFlightGen = 0
            if (succeeded && sessionAlive(gen)) return
            // Stop only cores this generation started, even
            // when a newer session already stands in ENTRY or
            // TESTING: ownership, not phase, decides.
            LivingLog.log("APP", "prepare stale or failed cleanup, stopping owned entry and core")
            stopServingIfOwned(gen, "prepare stale or failed cleanup")
            stopEntryIfOwned(gen, "prepare stale or failed cleanup")
        }
    }

    /** Entry start for prepare, with post-start stale cleanup. */
    private fun startEntryForPrepare(
        gen: Int,
        context: Context,
        forgetRememberedGateway: Boolean = false,
    ): Boolean {
        val started = startEntryOwned(
            gen, context, "connect prepare entry",
            forgetRememberedGateway = forgetRememberedGateway,
        )
        if (!sessionAlive(gen)) {
            finishPrepareCleanup(gen)
            return false
        }
        return started
    }

    /** Serving start for prepare, with post-start stale cleanup. */
    private fun startServingForPrepare(
        gen: Int,
        awake: List<ProxyCandidate>,
        routing: Boolean,
    ): Boolean {
        cancelInFlightProbesBeforeServing("connect prepare serving")
        val started = startServingOwned(gen, awake, routing, "connect prepare serving")
        if (!sessionAlive(gen)) {
            finishPrepareCleanup(gen)
            return false
        }
        return started
    }

    private fun finishPrepareCleanup(gen: Int) {
        stopServingIfOwned(gen, "prepare stale cleanup after start")
        stopEntryIfOwned(gen, "prepare stale cleanup after start")
    }


    /**
     * Serve WARP-only and prove it through the serving SOCKS,
     * serveCheckedLocked's shape with no candidate: the entry
     * is the exit, so the trace proof names the WARP exit
     * itself (IP and country feed the card, cleanness and GPS
     * exactly as a chained exit's proof does). Caller holds
     * rebuildLock, except prepare, which owns the session
     * alone. With [requireProof] and a chained exit standing
     * behind, a failed proof or core start restores that exit
     * unproven and returns false; otherwise the WARP serve
     * stands unproven, honestly PROVING, and the watcher and
     * proof retry judge it. False only when no WARP serving
     * stands at the end.
     */
    private fun serveWarpLocked(
        gen: Int,
        narrationText: String,
        tone: StepTone,
        requireProof: Boolean,
    ): Boolean {
        val context = appContext ?: return false
        if (!sessionAlive(gen)) return false
        lastServeGateBusy = false
        val epochAtStart = ownershipEpoch.get()
        val previous = activeCandidate
        lastServeEvidence = ServeEvidence(
            captureSpawn(gen), BatchEvidence.empty("fill"), proofFailed = false,
        )
        cancelInFlightProbesBeforeServing("warp serving")
        if (!startServingOwned(
                gen, emptyList(), routingForServing(), "warp serving", warpOnly = true,
            )
        ) {
            LivingLog.log("NET", "warp serving start failed")
            if (!sessionAlive(gen) || epochAtStart != ownershipEpoch.get()) {
                stopServingIfOwned(gen, "warp start failed after session ended")
                return false
            }
            if (requireProof && previous != null &&
                startServingOwned(
                    gen, listOf(previous), routingForServing(),
                    "restore previous exit after warp start failure",
                )
            ) {
                activeCandidate = previous
                warpServingActive = false
                activeName = previous.name
                exitIp = ""
                exitCountry = ""
                pingMs = -1
                clearCleanness()
                watcherSuspicion = true
                if (phase == Phase.CONNECTED && tunUp) {
                    setPhase(Phase.PROVING, "Switch failed, staying")
                    if (!networkDown) retryProof(gen)
                } else {
                    narrate("Switch failed, staying", StepKind.CHAIN, StepTone.WARN)
                }
                LivingLog.log("NET", "previous exit restored after warp start failure, unproven")
            }
            return false
        }
        warpServingActive = true
        if (!sessionAlive(gen)) {
            stopServingIfOwned(gen, "warp serving started after session ended")
            return false
        }
        // No candidate stands behind WARP; the published name
        // waits for the proof below, exactly as a chained
        // switch waits.
        activeCandidate = null
        activeName = ""
        pingMs = -1
        exitIp = ""
        exitCountry = ""
        clearCleanness()
        logLanPosture(context, "warp serve")
        LivingLog.log("CHAIN", "serving warp only, entry is the exit")
        val proofPermit = acquireProbePermitsTimed(1, PING_DELAY_MS, "warp serving proof")
        if (!proofPermit) {
            lastServeGateBusy = true
            lastServeEvidence = lastServeEvidence?.copy(
                proofFailed = false, condemnedPeer = false,
            )
            LivingLog.log("CHAIN", "warp proof gate busy, serve stands unproven, retrying proof")
            watcherSuspicion = true
            if (phase == Phase.CONNECTED && tunUp) {
                setPhase(Phase.PROVING, "Exit unproven, watcher checking")
            } else {
                narrate("Exit unproven, watcher checking", StepKind.PROOF, StepTone.WARN)
            }
            bumpEpoch("state transition")
            if (tunUp && !networkDown) retryProof(gen)
            fireStateListener()
            return true
        }
        val proof = run {
            try {
                CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 12_000)
            } catch (e: Throwable) {
                LivingLog.log(
                    "CHAIN", "warp serving proof threw, counted no proof",
                    mapOf(
                        "error" to LivingLog.redact(
                            (e.message ?: e.javaClass.simpleName).take(512),
                        ),
                    ),
                )
                null
            } finally {
                releaseProbePermits(1, "warp serving proof")
            }
        }
        if (!sessionAlive(gen)) {
            stopServingIfOwned(gen, "warp proof finished after session ended")
            return false
        }
        val condemnedStanding = proof != null && pollCondemnedPeer(gen, "warp serve proof")
        if (proof != null && !condemnedStanding &&
            epochAtStart == ownershipEpoch.get() && !networkDown
        ) {
            activeName = WARP_CODE
            exitIp = proof.ip
            exitCountry = proof.country
            watcherSuspicion = false
            lastServeEvidence = lastServeEvidence?.copy(
                proofFailed = false, condemnedPeer = false,
            )
            lastVerdictWasEntry = null
            resetStallIncident()
            bumpEpoch("state transition")
            LivingLog.log(
                "CHAIN", "warp exit proven through serving socks",
                mapOf(
                    "ip" to redactedIp(proof.ip), "loc" to proof.country,
                    "warp" to proof.warp,
                    "entry" to (entryStatusText() ?: "unknown"),
                ),
            )
            markConnectedIfProven(gen)
            publishEstablishedEntry(gen)
            narrate(narrationText, StepKind.CHAIN, tone)
            if (phase == Phase.CONNECTED) scoreCleanness(gen, proof.ip)
            fireStateListener()
            return true
        }
        pingMs = -1
        watcherSuspicion = true
        lastServeEvidence = lastServeEvidence?.copy(
            proofFailed = proof == null, condemnedPeer = condemnedStanding,
        )
        if (condemnedStanding) entryRestartPending.set(true)
        LivingLog.log(
            "CHAIN", "warp exit proof did not land",
            mapOf(
                "condemnedPeer" to condemnedStanding.toString(),
                "entry" to (entryStatusText() ?: "unknown"),
            ),
        )
        if (!requireProof || previous == null) {
            if (phase == Phase.CONNECTED && tunUp) {
                setPhase(Phase.PROVING, "Exit unproven, watcher checking")
            } else {
                narrate("Exit unproven, watcher checking", StepKind.PROOF, StepTone.WARN)
            }
            bumpEpoch("state transition")
            if (tunUp && !networkDown) retryProof(gen)
            fireStateListener()
            return true
        }
        // Live switch to WARP unproven: the chained exit
        // behind it is restored, shown unproven, never left
        // claimed under a WARP name that did not prove.
        if (!sessionAlive(gen) || epochAtStart != ownershipEpoch.get()) {
            stopServingIfOwned(gen, "failed warp switch restore skipped after session ended")
            return false
        }
        if (startServingOwned(
                gen, listOf(previous), routingForServing(),
                "restore previous exit after failed warp switch",
            )
        ) {
            if (!sessionAlive(gen)) {
                stopServingIfOwned(gen, "previous exit restored after session ended")
                return false
            }
            activeCandidate = previous
            warpServingActive = false
            activeName = previous.name
            exitIp = ""
            exitCountry = ""
            pingMs = -1
            clearCleanness()
            LivingLog.log("NET", "previous exit restored after warp proof failure, unproven")
            if (phase == Phase.CONNECTED && tunUp) {
                setPhase(Phase.PROVING, "Switch unproven, staying")
                if (!networkDown) retryProof(gen)
            } else {
                narrate("Switch unproven, staying", StepKind.PROOF, StepTone.WARN)
            }
        } else if (!networkDown && sessionAlive(gen)) {
            setPhase(Phase.FAILED, "Core failed")
            reloadFailureListener?.invoke()
        } else if (sessionAlive(gen)) {
            narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
        }
        fireStateListener()
        return false
    }

    /**
     * Ghost judgement for a WARP serve whose proof failed:
     * the trace through the serving SOCKS is the whole chain,
     * so its silence is the zero-answer shape, and the entry
     * and outside witnesses inside classifyGhost decide the
     * rest exactly as on the chained roads. True when a
     * condemned combination was escaped and the caller should
     * restart the entry flipped; WAIT_OUTSIDE waits here.
     */
    private fun warpGhostEscape(gen: Int, reason: String): Boolean {
        if (networkDown || !sessionAlive(gen) || exitIp.isNotEmpty()) return false
        val binding = captureBinding(
            gen, "warp-serve", strongZeroShape = true, proved = 0,
        )
        val classified = classifyGhost(gen, binding, reason)
        return when (classified.verdict) {
            GhostEntryGuard.Verdict.GHOST -> {
                lastFailureWasGhost = true
                val condemnResult = condemnGhostCombination(reason, classified.binding)
                if (condemnFlipAllowed(classified.verdict, condemnResult)) {
                    true
                } else {
                    if (condemnResult == CondemnResult.BUDGET_SPENT && ghostRoadJam()) {
                        roadJamWait(gen)
                    }
                    false
                }
            }
            GhostEntryGuard.Verdict.WAIT_OUTSIDE -> {
                when (witnessAndWait(
                    gen, "$reason, outside dead", preJudged = classified.outside,
                )) {
                    ShitWait.RECOVERED -> entryRestartPending.set(true)
                    ShitWait.NETWORK_DOWN -> entryPausedOffline = true
                    ShitWait.SESSION_ENDED, ShitWait.ONLINE_FAULT_OURS -> Unit
                }
                false
            }
            else -> false
        }
    }

    /** True when the selected pool holds configs without the mixed list. */
    private fun hasPoolWithoutList(context: Context): Boolean {
        val selected = selectedCountryCode
        return when {
            // WARP-only needs no list at all.
            selected == WARP_CODE -> true
            subIdOf(selected) != null ->
                Subscriptions.subCandidates(context, subIdOf(selected)!!).isNotEmpty()
            oneIdOf(selected) != null ->
                Subscriptions.singleRaw(context, oneIdOf(selected)!!) != null
            selected == SAVED_CODE -> SavedExits.all(context).isNotEmpty()
            selected == null -> Subscriptions.manualCandidates(context).isNotEmpty()
            else -> false
        }
    }


    /**
     * WARP-only connect, prepareBody's sibling: wait for the
     * network, start the entry on the preferred carrier, run
     * the geo worker beside it, serve WARP and prove the exit
     * through the serving SOCKS. Ends PROVING exactly like the
     * chained connect; TUN up and the watcher finish it. A
     * proof that does not land on a ghost entry escapes the
     * condemned combination bounded, an offline spell waits
     * and arms recovery, and a dead outside road waits instead
     * of failing the connect.
     */
    private fun prepareWarpBody(context: Context, gen: Int): Boolean {
        var ghostRounds = 0
        var forgetPending = false
        while (true) {
            if (!waitForNetwork(gen)) return false
            setPhase(Phase.ENTRY, "Connecting entry")
            noteNetworkKey(context)
            val forgetEntry = forgetPending
            forgetPending = false
            if (!startEntryForPrepare(gen, context, forgetEntry)) {
                if (!sessionAlive(gen)) return false
                if (networkDown) {
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    continue
                }
                when (witnessAndWait(gen, "warp connect entry start failed")) {
                    ShitWait.RECOVERED, ShitWait.NETWORK_DOWN -> continue
                    ShitWait.SESSION_ENDED -> return false
                    ShitWait.ONLINE_FAULT_OURS -> {
                        setPhase(Phase.FAILED, "Entry down")
                        return false
                    }
                }
            }
            noteConnectFloor(85)
            if (!sessionAlive(gen)) return false
            startGeoWorker(context, gen)
            logLanPosture(context, "warp connect serve")
            setPhase(Phase.PROVING, "Proving exit")
            if (handoverDuringConnect.get()) {
                handoverDuringConnect.set(false)
                LivingLog.log("NET", "handover during warp connect, restarting entry before proof")
                if (!waitForNetwork(gen)) return false
                noteNetworkKey(context)
                if (!startEntryForPrepare(gen, context)) {
                    if (!sessionAlive(gen)) return false
                    if (networkDown) {
                        entryRestartPending.set(true)
                        entryPausedOffline = true
                        narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                        setPhase(Phase.PROVING, "Proving exit")
                        return true
                    }
                    setPhase(Phase.FAILED, "Entry down")
                    stopEntryIfOwned(gen, "warp connect failed, handover entry restart")
                    return false
                }
                if (!sessionAlive(gen)) return false
            }
            val served = serveWarpLocked(
                gen, "WARP exit proven", StepTone.GOOD, requireProof = false,
            )
            if (!sessionAlive(gen)) return false
            if (!served) {
                if (networkDown) {
                    entryRestartPending.set(true)
                    entryPausedOffline = true
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    setPhase(Phase.PROVING, "Proving exit")
                    return true
                }
                setPhase(Phase.FAILED, "Core failed")
                stopEntryIfOwned(gen, "warp connect failed, core failed")
                return false
            }
            if (exitIp.isEmpty() && !networkDown &&
                ghostRounds < INCIDENT_MAX_VERDICTS * 2 &&
                warpGhostEscape(gen, "warp connect proof failed")
            ) {
                ghostRounds++
                forgetPending = true
                continue
            }
            if (!sessionAlive(gen)) return false
            setPhase(
                Phase.PROVING,
                if (exitIp.isNotEmpty()) "Raising tunnel" else "Proving exit",
            )
            return true
        }
    }

    private fun prepareBody(context: Context, gen: Int): Boolean {
        CoreManager.init(context)
        // Routing preference snapshot for this session; geo
        // readiness is judged per serving build, never here.
        sessionRoutingWanted = routingEnabled(context)
        sessionRouting = false
        AetherSupervisor.stageListener = { stage ->
            // Honest narration in every entry restart, not
            // only first connect: recovery and handover
            // reload narrate Aether's own stages too.
            if (phase == Phase.ENTRY || recoveringEntry.get() || reloading.get()) {
                narrate(stage, StepKind.ENTRY)
            }
        }
        AetherSupervisor.deathListener = { onEntryDied(gen) }
        AetherSupervisor.condemnedPeerMoveListener = { combo -> onCondemnedPeerMove(gen, combo) }
        noteNetworkKey(context)
        noteInitialNetwork(context)
        // WARP-only connect: entry, geo worker, warp serving,
        // proof. No list, no selection, no spares, ever.
        if (isWarpOnly()) return prepareWarpBody(context, gen)
        // Offline pause in every connect phase (slice 1):
        // entry and list wait quietly while the device
        // network is down, captive included, and resume on
        // its return, instead of scanning a dead network or
        // failing the connect. The loop ends only on a
        // loaded list, a real failure with network up, or
        // the session ending.
        var body: String? = null
        var listSource = ListSeed.Source.NONE
        // List rounds on a dead entry road, bounded by the
        // same incident verdict count as selection: a fetch
        // that dies on the entry retries the fetch, never a
        // terminal No list beside a tunnel that greeted
        // fine. Only a confirmed ghost whose condemnation
        // stands flips the remembered gateway; every other
        // verdict retries plain on the same road, so a defer
        // or a live entry never flips blind back to a
        // remembered ghost.
        var listRounds = 0
        var listForgetPending = false
        // Geo overlap: routing data downloads beside the list,
        // never serially after a config already answered.
        // Fresh install log 2026-12-16: exit found in 775 ms,
        // then 100 s of serial geo before serving. The
        // 2026-12-21 armv7 log showed the overlap alone was
        // not enough: the fetch died on ghost entries, the
        // fourth entry carried list and exit, and the join
        // plus serial re-ensure still held TUN. The worker
        // now retries beside the working entry in background
        // and nothing in this connect waits on it.
        while (body == null) {
            if (!waitForNetwork(gen)) return false
            setPhase(Phase.ENTRY, "Connecting entry")
            noteNetworkKey(context)
            val forgetEntry = listForgetPending
            listForgetPending = false
            if (!startEntryForPrepare(gen, context, forgetEntry)) {
                if (!sessionAlive(gen)) return false
                if (networkDown) {
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    continue
                }
                // Entry start already rotated names and
                // fingerprints repeatedly before failing. If
                // the outside road is dead too, wait it out
                // and retry instead of failing the connect
                // over a shitty network; if the outside road
                // lives, the fault is ours and fails honestly.
                when (witnessAndWait(gen, "connect entry start failed")) {
                    ShitWait.RECOVERED, ShitWait.NETWORK_DOWN -> continue
                    ShitWait.SESSION_ENDED -> return false
                    ShitWait.ONLINE_FAULT_OURS -> {
                        setPhase(Phase.FAILED, "Entry down")
                        return false
                    }
                }
            }
            noteConnectFloor(30)
            if (!sessionAlive(gen)) return false
            startGeoWorker(context, gen)
            setPhase(Phase.LIST, "Parsing list")
            val (listDeathBase, _) = AetherSupervisor.tunnelDeathEvidence()
            // Bound before the list phase runs: a fetch that
            // dies condemns the combination that stood when
            // it started, never whatever stands afterwards.
            val listBinding = captureBinding(
                gen, "list", strongZeroShape = true, proved = 0,
            )
            val loaded = loadList(context, gen)
            body = loaded.body
            listSource = loaded.source
            if (body != null && staleListRefreshPending &&
                startListRefresh(context, gen)
            ) {
                // Seed or stale cache already serves selection.
                // Refresh runs in background through Aether and
                // never blocks it; ghost escape stays in the
                // zero-answer selection road below.
                staleListRefreshPending = false
            }
            if (body == null) {
                if (!sessionAlive(gen)) return false
                if (networkDown) {
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    continue
                }
                // A pool that stands on cached configs alone, a
                // subscription, a picked single, Saved exits, or
                // Automatic with manual configs, still connects
                // when the mixed list cannot be fetched; the cache
                // is always available by design. A country pool
                // reads the mixed list only and still fails here.
                if (hasPoolWithoutList(context)) {
                    LivingLog.log(
                        "LIST", "mixed list unavailable, connecting on cached pool configs",
                        mapOf("pool" to (selectedCountryCode ?: "automatic")),
                    )
                    narrate("List unavailable, using cached configs", StepKind.LIST, StepTone.WARN)
                    body = ""
                    listSource = ListSeed.Source.NONE
                    break
                }
                // Entry-death evidence during the fetch, or a
                // SOCKS dial or body failure through the
                // validated tunnel, condemns this carrier
                // road exactly as a zero-answer selection
                // round does: flip carrier, h2 to h3
                // here, and fetch again, bounded by the
                // incident rounds. First run is the case:
                // no cache, h2 greets, the edge blackholes
                // mid-download, and the old code failed No
                // list with the h3 road never tried.
                val (listDeaths, _) = AetherSupervisor.tunnelDeathEvidence()
                val entryCondemned = lastListFetchEntryCondemned ||
                    listDeaths > listDeathBase
                // Ghost classification on the list road too:
                // entry witness, then sequential outside
                // witness. A ghost condemns the exact
                // combination and escapes peer, scan, name,
                // instead of flipping back to remembered
                // ghosts. Bounded by two carriers times the
                // incident verdict length.
                if (entryCondemned) {
                    val classified = classifyGhost(
                        gen, listBinding, "list fetch died on entry road",
                    )
                    val ghostVerdict = classified.verdict
                    if (ghostVerdict == GhostEntryGuard.Verdict.GHOST) {
                        lastFailureWasGhost = true
                        // Phase rounds are a local safety only;
                        // the shared incident budget inside the
                        // condemnation is the total bound.
                        val condemnResult = condemnGhostCombination(
                            "list fetch died on entry road", classified.binding,
                        )
                        if (listRounds < INCIDENT_MAX_VERDICTS * 2 &&
                            condemnFlipAllowed(ghostVerdict, condemnResult)
                        ) {
                            listRounds++
                            listForgetPending = true
                            continue
                        }
                        if (ghostRoadJam() && roadJamWait(gen)) {
                            listForgetPending = false
                            continue
                        }
                        setPhase(
                            Phase.FAILED,
                            if (ghostRoadJam()) {
                                "Road to Cloudflare jammed"
                            } else {
                                "Entry road not carrying data"
                            },
                        )
                        stopEntryIfOwned(gen, "connect failed, ghost entry list road")
                        return false
                    }
                    if (ghostVerdict == GhostEntryGuard.Verdict.WAIT_OUTSIDE) {
                        when (witnessAndWait(
                            gen, "list ghost check, outside dead",
                            preJudged = classified.outside,
                        )) {
                            ShitWait.RECOVERED, ShitWait.NETWORK_DOWN -> {
                                listRounds = 0
                                listForgetPending = false
                                continue
                            }
                            ShitWait.SESSION_ENDED -> return false
                            ShitWait.ONLINE_FAULT_OURS -> Unit
                        }
                    }
                }
                if (entryCondemned && listRounds < INCIDENT_MAX_VERDICTS - 1) {
                    // No ghost verdict stands, so no flip: a
                    // plain retry on the same road, bounded.
                    listRounds++
                    LivingLog.log(
                        "LIST", "list fetch died on entry road, retrying plain",
                        mapOf(
                            "round" to listRounds.toString(),
                            "carrier" to (AetherSupervisor.runningCarrier?.type ?: "none"),
                            "deathsDuringFetch" to (listDeaths - listDeathBase).toString(),
                        ),
                    )
                    narrate(
                        "List fetch failed, retrying",
                        StepKind.LIST, StepTone.WARN,
                    )
                    listForgetPending = false
                    continue
                }
                if (entryCondemned) {
                    // Rounds spent on dying roads: the outside
                    // witness splits a dead network from a
                    // condemned carrier, same gate as
                    // selection. Dead outside waits and the
                    // fetch retries fresh; a live outside road
                    // keeps the honest failure below.
                    when (witnessAndWait(gen, "list fetch entry death rounds spent")) {
                        ShitWait.RECOVERED, ShitWait.NETWORK_DOWN -> {
                            listRounds = 0
                            listForgetPending = false
                            continue
                        }
                        ShitWait.SESSION_ENDED -> return false
                        ShitWait.ONLINE_FAULT_OURS -> Unit
                    }
                }
                setPhase(Phase.FAILED, "No list")
                stopEntryIfOwned(gen, "connect failed, no list")
                return false
            }
        }
        narrate("Parsing list", StepKind.LIST)
        val candidates = parseListCached(body.orEmpty())
        setCandidates(candidates)
        LivingLog.log(
            "LIST", "candidates parsed",
            mapOf(
                "count" to candidates.size.toString(),
                "possiblyTruncated" to
                    (candidates.size >= ProxyLink.MAX_CANDIDATES).toString(),
            ),
        )
        noteConnectFloor(45)
        if (!sessionAlive(gen)) return false
        validateSelectionForConnect(context)
        setPhase(Phase.TESTING, "Checking configs")
        // One scan budget per selection round, across
        // pool-change re-picks: 48 tested, 36 s of network-up
        // time, never reset per pickChecked call. A round
        // that answers nothing on a poor entry road does not
        // fail the connect: the gateway is rescanned
        // endpoint-less and a fresh round runs, bounded by
        // the incident verdict count, Mullvad's establish
        // sequence length. Pinned and exact picks are exempt:
        // their failure is honest, no pool fallback. Device
        // log 2026-12-13: 2400 ms road, zero of 41 answered,
        // connect failed with thousands untried.
        var scanBudget = ScanBudget()
        var picked: Picked? = null
        var first: ProxyCandidate? = null
        var selectionAttempts = 0
        var selectionRounds = 0
        var ghostRounds = 0
        var ghostEscapeStartedAtMs = 0L
        lastFailureWasGhost = false
        var poorRoadRescanned = false
        var geoNarrated = false
        var staleListRecovered = false
        fun rescanGateway(reason: String, forget: Boolean = false): Boolean {
            if (!sessionAlive(gen) || networkDown) return false
            LivingLog.log(
                "ENTRY", "selection gateway rescan",
                mapOf(
                    "reason" to reason,
                    "entryRttMs" to AetherSupervisor.entryRttMs().toString(),
                    "round" to selectionRounds.toString(),
                ),
            )
            narrate("Hunting for a working gateway", StepKind.ENTRY, StepTone.WARN)
            setPhase(Phase.ENTRY, "Connecting entry")
            clearDeadMemory("gateway rescan, $reason")
            val started = startEntryOwned(
                gen, context, "selection gateway rescan, $reason",
                // Forget only on a confirmed ghost escape;
                // poor road, pool suspect, defer and outside
                // recovery rescan plain.
                forgetRememberedGateway = forget,
                scanRoad = true,
                verifiedScan = forget,
            )
            if (!sessionAlive(gen)) return false
            if (!started) return false
            scanBudget = ScanBudget()
            setPhase(Phase.TESTING, "Checking configs")
            return true
        }
        while (first == null && selectionAttempts < SPARE_TARGET + 1) {
            val solePick = SavedExits.pinned(context) != null ||
                SavedExits.exactPick(context) != null
            if (!solePick && !poorRoadRescanned &&
                AetherSupervisor.entryRttMs() > ENTRY_POOR_ROAD_MS
            ) {
                poorRoadRescanned = true
                if (rescanGateway("poor entry road before selection")) continue
                if (!sessionAlive(gen)) return false
                if (networkDown) {
                    if (!waitForNetwork(gen)) return false
                    continue
                }
                setPhase(Phase.FAILED, "Entry down")
                return false
            }
            selectionAttempts++
            picked = pickChecked(gen, exclude = null, budget = scanBudget)
            if (picked == null) {
                // Ghost classification before any rescan: a
                // greeted entry that carries no data must not
                // flip carriers back to remembered ghosts
                // (2026-12-19 log). The batch evidence was
                // bound before the batch ran; a sole pick is
                // the pool-of-one shape, a small pool
                // exhausting whole is the whole-pool shape,
                // and neither is fabricated from the pick
                // merely failing.
                val pickEvidence = lastPickEvidence
                var ghostVerdict = GhostEntryGuard.Verdict.NO_VERDICT
                var outsideVerdict: NetworkWitness.Verdict? = null
                var ghostBinding: GhostBinding? = null
                var deferReason: String? = null
                if (pickEvidence.zeroAnswer && sessionAlive(gen) && !networkDown) {
                    val classified = classifyGhost(
                        gen, pickEvidence.binding(), "zero-answer selection round",
                    )
                    ghostVerdict = classified.verdict
                    outsideVerdict = classified.outside
                    ghostBinding = classified.binding
                    deferReason = classified.deferReason
                    LivingLog.log(
                        "ENTRY", "ghost classification, selection round",
                        mapOf(
                            "verdict" to ghostVerdict.name.lowercase(),
                            "deferReason" to (deferReason ?: "none"),
                            "tested" to pickEvidence.tested.toString(),
                            "proved" to pickEvidence.proved.toString(),
                            "poolSize" to pickEvidence.poolSize.toString(),
                            "solePick" to solePick.toString(),
                            "ghostRounds" to ghostRounds.toString(),
                            "listSource" to listSource.name.lowercase(),
                        ),
                    )
                }
                if (ghostVerdict == GhostEntryGuard.Verdict.GHOST) {
                    lastFailureWasGhost = true
                    if (ghostEscapeStartedAtMs == 0L) {
                        ghostEscapeStartedAtMs = nowMs()
                    }
                    // Escape bound: two carriers times the
                    // incident verdict length, inside the
                    // reload budget. Each round condemns one
                    // more combination, so the sequence always
                    // progresses and always ends. An already
                    // condemned duplicate escapes on the
                    // standing avoidance without recording or
                    // narrating again.
                    val withinBound = ghostRounds <
                        INCIDENT_MAX_VERDICTS * 2 &&
                        nowMs() - ghostEscapeStartedAtMs < RELOAD_BUDGET_MS
                    val condemnResult = condemnGhostCombination(
                        "zero-answer selection round", ghostBinding,
                    )
                    if (withinBound && condemnFlipAllowed(ghostVerdict, condemnResult)) {
                        ghostRounds++
                        selectionAttempts = 0
                        if (rescanGateway("ghost entry escape", forget = true)) continue
                        if (!sessionAlive(gen)) return false
                        if (networkDown) {
                            if (!waitForNetwork(gen)) return false
                            continue
                        }
                    }
                    if (ghostRoadJam() && roadJamWait(gen)) {
                        selectionAttempts = 0
                        if (rescanGateway("cloudflare road jam backoff")) continue
                        if (!sessionAlive(gen)) return false
                        if (networkDown) {
                            if (!waitForNetwork(gen)) return false
                            continue
                        }
                    }
                    break
                }
                if (ghostVerdict == GhostEntryGuard.Verdict.WAIT_OUTSIDE) {
                    when (witnessAndWait(
                        gen, "selection ghost check, outside dead",
                        preJudged = outsideVerdict,
                    )) {
                        ShitWait.RECOVERED -> {
                            selectionRounds = 0
                            ghostRounds = 0
                            ghostEscapeStartedAtMs = 0L
                            selectionAttempts = 0
                            poorRoadRescanned = false
                            scanBudget = ScanBudget()
                            if (rescanGateway("network recovered after waiting")) continue
                            if (!sessionAlive(gen)) return false
                            if (networkDown) {
                                if (!waitForNetwork(gen)) return false
                                continue
                            }
                        }
                        ShitWait.NETWORK_DOWN -> {
                            if (!waitForNetwork(gen)) return false
                            selectionRounds = 0
                            ghostRounds = 0
                            ghostEscapeStartedAtMs = 0L
                            selectionAttempts = 0
                            scanBudget = ScanBudget()
                            continue
                        }
                        ShitWait.SESSION_ENDED -> return false
                        ShitWait.ONLINE_FAULT_OURS -> Unit
                    }
                    break
                }
                // Stale-cache recovery, once per connect,
                // after the ghost verdict: neither ghost nor
                // outside-dead, so the list itself is suspect.
                // A stale cache that proved zero exits would
                // otherwise serve every later connect the
                // same dead list, because the refresh queued
                // after TUN up never arrives. Seed at once,
                // download in background, latch set before it
                // so failure cannot loop. Sole picks and
                // pools that do not draw on the mixed list
                // (Saved, subscription) never recover here.
                val recoverySource = if (
                    selectedCountryCode == SAVED_CODE ||
                    subIdOf(selectedCountryCode) != null ||
                    oneIdOf(selectedCountryCode) != null
                ) {
                    ListSeed.Source.NONE
                } else {
                    listSource
                }
                if (ListSeed.staleCacheRecovery(
                        source = recoverySource,
                        zeroProved = pickEvidence.zeroAnswer,
                        solePick = solePick,
                        alreadyRecovered = staleListRecovered,
                    ) == ListSeed.StaleRecovery.DOWNLOAD_THEN_SEED &&
                    sessionAlive(gen) && !networkDown
                ) {
                    staleListRecovered = true
                    LivingLog.log(
                        "LIST", "stale cached list proved zero exits, recovering once in connect path",
                        mapOf(
                            "tested" to pickEvidence.tested.toString(),
                            "verdict" to ghostVerdict.name.lowercase(),
                            "pool" to (selectedCountryCode ?: "automatic"),
                        ),
                    )
                    narrate("Cached list may be stale, fetching fresh list", StepKind.LIST, StepTone.WARN)
                    setPhase(Phase.LIST, "Parsing list")
                    val seedText = ListSeed.read(context)
                    val seedUsable = seedText != null && ListSeed.isUsableListBody(seedText)
                    var recoveredBody: String? = null
                    var recoveredSource = ListSeed.Source.NONE
                    if (seedUsable && seedText != null) {
                        // Never wait: seed selection retries at
                        // once, fresh list refreshes in
                        // background through Aether.
                        LivingLog.log(
                            "LIST", "stale list recovery on built-in seed, refresh in background",
                            mapOf("bytes" to seedText.length.toString()),
                        )
                        recoveredBody = seedText
                        recoveredSource = ListSeed.Source.SEED
                        staleListRefreshPending = true
                        if (startListRefresh(context, gen)) {
                            staleListRefreshPending = false
                        }
                    } else {
                        // No usable seed stands: download is
                        // the only road left.
                        val recoveryCapture = captureSpawn(gen)
                        lastListFetchEntryCondemned = false
                        val downloaded = fetchListBody(
                            timeoutMs = ListSeed.FETCH_TIMEOUT_WITHOUT_SEED_MS,
                            capture = recoveryCapture,
                        )
                        if (downloaded != null && ListSeed.isUsableListBody(downloaded)) {
                            if (sessionAlive(gen) &&
                                spawnBound(recoveryCapture, allowEpochMove = true)
                            ) {
                                storeCache(context, downloaded)
                            }
                            recoveredBody = downloaded
                            recoveredSource = ListSeed.Source.DOWNLOADED
                            staleListRefreshPending = false
                        }
                    }
                    if (!sessionAlive(gen)) return false
                    if (networkDown) {
                        if (!waitForNetwork(gen)) return false
                        continue
                    }
                    if (recoveredBody != null) {
                        body = recoveredBody
                        listSource = recoveredSource
                        setCandidates(parseListCached(recoveredBody))
                        clearDeadMemory("stale list recovered")
                        LivingLog.log(
                            "LIST", "stale list recovered, selection retries on recovered list",
                            mapOf(
                                "source" to recoveredSource.name.lowercase(),
                                "candidates" to candidates.size.toString(),
                            ),
                        )
                        narrate("Checking configs from fresh list", StepKind.LIST)
                        selectionAttempts = 0
                        selectionRounds = 0
                        scanBudget = ScanBudget()
                        setPhase(Phase.TESTING, "Checking configs")
                        continue
                    }
                    LivingLog.log("LIST", "stale list recovery found no usable list, keeping stale list")
                    setPhase(Phase.TESTING, "Checking configs")
                }
                // Standing condemned peer: plain rescan under
                // the same avoidance, bounded like a selection
                // round, never a name condemnation.
                if ((pickEvidence.condemnedPeer || deferReason == "condemned-peer") &&
                    !solePick && selectionRounds < INCIDENT_MAX_VERDICTS - 1 &&
                    sessionAlive(gen) && !networkDown
                ) {
                    selectionRounds++
                    selectionAttempts = 0
                    if (rescanGateway("condemned peer rescan")) continue
                    if (!sessionAlive(gen)) return false
                    if (networkDown) {
                        if (!waitForNetwork(gen)) return false
                        continue
                    }
                }
                if (!solePick && pickEvidence.zeroAnswer &&
                    selectionRounds < INCIDENT_MAX_VERDICTS - 1 &&
                    sessionAlive(gen) && !networkDown
                ) {
                    // Entry alive, deferred or no verdict: the
                    // pool or the road is suspect, nobody is
                    // condemned and the rescan is plain.
                    selectionRounds++
                    selectionAttempts = 0
                    if (rescanGateway("zero-answer selection round")) continue
                    if (!sessionAlive(gen)) return false
                    if (networkDown) {
                        if (!waitForNetwork(gen)) return false
                        continue
                    }
                }
                // Selection exhausted after repeated rounds:
                // before failing, the outside witness splits
                // a dead network from dead configs, unless the
                // entry witness already crossed and proved the
                // pool suspect. Dead outside waits and retries
                // selection fresh; a live outside road keeps
                // the honest failure below. Empty pools never
                // reach the witness: zeroAnswer is false when
                // nothing was tested.
                if (pickEvidence.zeroAnswer && sessionAlive(gen) && !networkDown &&
                    ghostVerdict != GhostEntryGuard.Verdict.ENTRY_ALIVE
                ) {
                    when (witnessAndWait(gen, "selection exhausted zero answers")) {
                        ShitWait.RECOVERED -> {
                            selectionRounds = 0
                            ghostRounds = 0
                            ghostEscapeStartedAtMs = 0L
                            selectionAttempts = 0
                            poorRoadRescanned = false
                            scanBudget = ScanBudget()
                            if (rescanGateway("network recovered after waiting")) continue
                            if (!sessionAlive(gen)) return false
                            if (networkDown) {
                                if (!waitForNetwork(gen)) return false
                                continue
                            }
                        }
                        ShitWait.NETWORK_DOWN -> {
                            if (!waitForNetwork(gen)) return false
                            selectionRounds = 0
                            ghostRounds = 0
                            ghostEscapeStartedAtMs = 0L
                            selectionAttempts = 0
                            scanBudget = ScanBudget()
                            continue
                        }
                        ShitWait.SESSION_ENDED -> return false
                        ShitWait.ONLINE_FAULT_OURS -> Unit
                    }
                }
                break
            }
            if (sessionRoutingWanted && !geoNarrated) {
                geoNarrated = true
                // Geo never blocks this serve. Ready files ride
                // the build through routingForServing; missing
                // files download in background beside the
                // working entry and routing joins at the next
                // serving rebuild. Said once, plainly, instead
                // of the old serial ensure that held TUN after
                // a working exit already answered.
                if (!GeoAssets.allValid(context.filesDir)) {
                    LivingLog.log(
                        "APP",
                        "geo data not ready at serve, routing off for now, background download stands",
                    )
                    narrate(
                        "Routing data downloading in background, routing off for now",
                        StepKind.LIST, StepTone.WARN,
                    )
                    startGeoWorker(context, gen)
                }
            }
            if (!sessionAlive(gen)) return false
            // Pool snapshot recheck at the serve moment: a
            // pool change during checking
            // means this pick may belong to the old pool.
            // Re-pick from the new pool inside the same scan
            // budget instead of serving stale and switching
            // a second time after TUN up. A pinned pick is a
            // pool member by definition, pin preserved.
            if (poolMember(picked.candidate)) {
                first = picked.candidate
            } else {
                LivingLog.log(
                    "POOL", "pool changed during connect, re-picking from new pool",
                    mapOf("name" to picked.candidate.name, "pool" to (selectedCountryCode ?: "automatic")),
                )
                narrate("Pool changed, checking new pool", StepKind.POOL)
                setPhase(Phase.TESTING, "Checking configs")
            }
        }
        if (picked == null || first == null) {
            if (sessionAlive(gen)) {
                val emptyFavorites = selectedCountryCode == SAVED_CODE &&
                    appContext?.let { SavedExits.all(it).isEmpty() } == true
                val emptySubscription = subIdOf(selectedCountryCode)?.let { id ->
                    appContext?.let { Subscriptions.subCandidates(it, id).isEmpty() } == true
                } == true
                val pinnedDead = appContext?.let { SavedExits.pinned(it) } != null
                val exactDead = appContext?.let { SavedExits.exactPick(it) } != null
                setPhase(
                    Phase.FAILED,
                    when {
                        lastFailureWasGhost && ghostRoadJam() ->
                            "Road to Cloudflare jammed"
                        lastFailureWasGhost -> "Entry road not carrying data"
                        emptyFavorites -> "No saved exits"
                        emptySubscription -> "Subscription has no configs"
                        exactDead && (oneIdOf(selectedCountryCode) != null ||
                            subIdOf(selectedCountryCode) != null) ->
                            "Picked config not answering"
                        exactDead -> "Saved exit not answering"
                        pinnedDead -> "Pinned exit not answering"
                        else -> "No answering config"
                    },
                )
                stopEntryIfOwned(gen, "connect failed, no answering config")
            }
            return false
        }
        // Internal candidate only: the published identity,
        // name and ping, waits for the exit proof below, so
        // the screen never shows an exit that has not proven.
        activeCandidate = first
        // Recent memory records on exit proof below, not
        // at serve start: a candidate that never proves
        // was never a served exit and must not deprioritize
        // itself or its data center for the next press.
        // Prefill the four spares now, before the serving
        // controller starts: PattNG leaves profiles
        // untested beside a live Aether session, and
        // candidate measures beside serving killed its
        // pipe on device (2026-12-12 log: initial watcher
        // ping replied 385 ms, spare fill ran, every
        // serving measure then died closed pipe and the
        // exit looped). Checked batch here is the same
        // road as checked-first selection, nothing live
        // to stall yet.
        if (!isPinned()) {
            narrate("Checking spare exits", StepKind.POOL)
            fillSpares(gen)
        }
        LivingLog.log(
            "CHAIN",
            "serving first answering config, checked before selection",
            mapOf("name" to first.name, "endpoint" to redactedEndpoint(first)),
        )
        logLanPosture(context, "connect serve")
        lastServeEvidence = ServeEvidence(captureSpawn(gen), lastFillEvidence, proofFailed = false)
        val servingStarted = startServingForPrepare(gen, listOf(first), routingForServing())
        if (!servingStarted) {
            if (sessionAlive(gen)) {
                setPhase(Phase.FAILED, "Core failed")
                stopEntryIfOwned(gen, "connect failed, core failed")
            }
            return false
        }
        // Name and ping publish only when a proof lands: the
        // candidate delay was measured before serving started,
        // it is not proof through the serving instance.
        noteConnectFloor(85)
        setPhase(Phase.PROVING, "Proving exit")
        // Handover that landed during connect folds into the
        // connect itself: entry restarts on the new network
        // and serving rebuilds on the same config before the
        // proof, no redundant reload after TUN up.
        if (handoverDuringConnect.get()) {
            handoverDuringConnect.set(false)
            LivingLog.log("NET", "handover during connect, restarting entry before proof")
            if (!waitForNetwork(gen)) return false
            noteNetworkKey(context)
            if (!startEntryForPrepare(gen, context)) {
                if (!sessionAlive(gen)) return false
                if (networkDown) {
                    // Recovery armed for TUN up; the offline
                    // proof road below also retries the pair.
                    entryRestartPending.set(true)
                    entryPausedOffline = true
                    LivingLog.log("NET", "handover entry restart failed offline, recovery armed")
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                } else {
                    setPhase(Phase.FAILED, "Entry down")
                    stopEntryIfOwned(gen, "connect failed, handover entry restart")
                    return false
                }
            } else {
                if (!sessionAlive(gen)) return false
                if (!startServingForPrepare(gen, listOf(first), routingForServing())) {
                    if (!sessionAlive(gen)) return false
                    if (networkDown) {
                        entryRestartPending.set(true)
                        LivingLog.log("NET", "handover serving restart failed offline, recovery armed")
                        narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    } else {
                        setPhase(Phase.FAILED, "Core failed")
                        stopEntryIfOwned(gen, "connect failed, handover serving restart")
                        return false
                    }
                }
            }
        }
        val proofEpoch = ownershipEpoch.get()
        var proof = runCatching { CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 12_000) }.getOrNull()
        if (proof == null && networkDown && sessionAlive(gen)) {
            // Offline during proving pauses like every other
            // phase: wait, then prove again on return.
            narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
            if (!waitForNetwork(gen)) return false
            if (!entryRunning()) {
                noteNetworkKey(context)
                if (!startEntryForPrepare(gen, context)) {
                    if (!sessionAlive(gen)) return false
                    if (!networkDown) {
                        setPhase(Phase.FAILED, "Entry down")
                        return false
                    }
                    // Offline again: recovery armed for TUN
                    // up, and no serving start beside a dead
                    // entry pretending the chain stands.
                    entryRestartPending.set(true)
                    entryPausedOffline = true
                    LivingLog.log("NET", "proof entry restart failed offline, recovery armed")
                } else if (!startServingForPrepare(gen, listOf(first), routingForServing())) {
                    if (!sessionAlive(gen)) return false
                    if (!networkDown) {
                        setPhase(Phase.FAILED, "Core failed")
                        return false
                    }
                    entryRestartPending.set(true)
                    LivingLog.log("NET", "proof serving restart failed offline, recovery armed")
                }
            }
            proof = if (entryRunning()) {
                runCatching { CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 12_000) }.getOrNull()
            } else {
                null
            }
        }
        val condemnedStanding = proof != null && pollCondemnedPeer(gen, "connect proof")
        if (condemnedStanding) entryRestartPending.set(true)
        lastServeEvidence = lastServeEvidence?.copy(
            proofFailed = proof == null || condemnedStanding,
            condemnedPeer = condemnedStanding,
        )
        if (proof != null && !condemnedStanding && owns(gen, proofEpoch) &&
            activeCandidate?.raw == first.raw
        ) {
            activeName = first.name
            pingMs = picked.delayMs
            exitIp = proof.ip
            exitCountry = proof.country
            rememberProvenCountry(first.raw, proof.country)
            recordRecentExit(first)
            consumeExactPickOnProof(context, first.raw)
            resetStallIncident()
            LivingLog.log(
                "CHAIN",
                "exit proven through serving socks",
                mapOf("ip" to redactedIp(proof.ip), "loc" to proof.country, "warp" to proof.warp),
            )
            narrateCountryMismatch(proof.country)
        } else {
            LivingLog.log("CHAIN", "exit proof did not land yet, staying proving")
            narrate("Exit unproven, watcher checking", StepKind.PROOF, StepTone.WARN)
        }
        if (!sessionAlive(gen)) return false
        bumpEpoch("state transition")
        // Slice 3: prepare ends PROVING, never CONNECTED. The
        // service raises the TUN next, and CONNECTED is set
        // only once the TUN is up and the exit proof stands
        // (markConnectedIfProven). An unproven exit stays
        // PROVING while the watcher and the proof retry judge
        // it, instead of claiming Connected over no proof.
        setPhase(
            Phase.PROVING,
            if (exitIp.isNotEmpty()) "Raising tunnel" else "Proving exit",
        )
        return true
    }

    /** TUN is up for the proving session. Watcher starts; spares were filled before serving. */
    fun onTunUp(context: Context) {
        // Session and phase guard: TUN up is only meaningful
        // for the session prepare just proved, in PROVING. A
        // stale or duplicate call, after Off, after failure, or
        // a second raise in one session, starts no watcher, no
        // drain and no refresh, and says so.
        // Session identity claimed atomically: two TUN up
        // calls for one session, or a stale call racing a
        // reconnect, claim once or not at all, so the owed
        // work below drains exactly once for this session.
        val gen: Int
        synchronized(lifecycleLock) {
            if (stopped || phase != Phase.PROVING || tunUp) {
                LivingLog.log(
                    "TUN", "tun up ignored, no proving session waiting for it",
                    mapOf(
                        "phase" to phase.name, "tunUp" to tunUp.toString(),
                        "stopped" to stopped.toString(),
                    ) + stateFields(),
                )
                return
            }
            gen = sessionGen.get()
            tunUp = true
            appContext = context.applicationContext
        }
        logLanPosture(context, "tun up")
        LivingLog.log("TUN", "tun up, stall watcher starting")
        if (bypassLan(context) && !(isVpnMode(context) && killSwitch(context))) {
            // Named leak surface (slice 3): bypass LAN is the
            // user's setting, and its meaning is recorded where
            // the steps are read, not hidden. Kill switch
            // overrides it to full routes, so the step would
            // lie there and stays silent.
            noteStep("Bypass LAN on, local traffic direct", StepKind.NET)
        }
        markConnectedIfProven(gen)
        // Geo download beside the proven road if the connect
        // overlap died on ghost entries; no-op while that
        // worker still stands, its loop retries on proof.
        startGeoWorker(context, gen)
        if (!isWarpOnly() && staleListRefreshPending && startListRefresh(context, gen)) {
            staleListRefreshPending = false
        }
        // Every due auto-update subscription refreshes in
        // background through the tunnel after TUN up, delayed
        // like the stale list refresh so it never competes
        // with the first traffic; cached configs serve connect.
        // PattNG schedules each link on its own interval; here
        // the sweep is tunnel-bound, so connect is its clock.
        run {
            thread(name = "wayout-sub-refresh-delay", isDaemon = true) {
                try {
                    Thread.sleep(30_000)
                } catch (e: InterruptedException) {
                    return@thread
                }
                if (!sessionAlive(gen) || networkDown || isWarpOnly()) return@thread
                Subscriptions.refreshDueAsync(context, SUB_REFRESH_MAX_AGE_MS)
            }
        }
        // Work owed from before TUN up lands now, in order:
        // a handover that folded into connect after the last
        // connect checkpoint reloads through the normal
        // debounced claim road, an entry that died or paused
        // before TUN up recovers, and only then does the
        // watcher start judging a serving chain. Nothing
        // verdicts, recovers or reloads before this point,
        // so none of it can race the TUN raise.
        if (handoverDuringConnect.compareAndSet(true, false)) {
            if (!networkDown) {
                LivingLog.log("NET", "handover owed from connect, reloading after tun up")
                onNetworkAvailable(changed = true)
                drainPendingSwitch(gen)
                return
            }
            pendingHandover.set(true)
        }
        if ((entryRestartPending.get() || entryPausedOffline) && !networkDown && servingPhase()) {
            entryRestartPending.set(false)
            entryPausedOffline = false
            LivingLog.log("NET", "entry restart owed from before tun up, recovering")
            thread(name = "wayout-entry-recovery", isDaemon = true) {
                recoverEntry(gen, "Entry down, reconnecting")
                if (sessionAlive(gen) && servingPhase() && !networkDown) startWatcher(gen, "entry recovery owed at tun up finished")
            }
            if (phase == Phase.PROVING && exitIp.isEmpty()) retryProof(gen)
            drainPendingSwitch(gen)
            return
        }
        startWatcher(gen, "tun up")
        if (phase == Phase.PROVING && exitIp.isEmpty()) retryProof(gen)
        drainPendingSwitch(gen)
    }

    /**
     * Exit proof retry while PROVING after TUN up: CONNECTED
     * waits for proof, and a network return re-arms this from
     * the watcher's ping reply, so an offline spell cannot
     * strand the session in PROVING forever.
     */
    // Single-flight proof retry, claimed by session generation
    // so a dying session's retry can never clear or block the
    // next session's claim.
    private val proofRetryClaim = java.util.concurrent.atomic.AtomicInteger(0)

    private fun retryProof(gen: Int) {
        if (gen == 0 || !proofRetryClaim.compareAndSet(0, gen)) return
        val activeRaw = activeCandidate?.raw
        val retryStartedAt = nowMs()
        try {
            thread(name = "wayout-proof-retry", isDaemon = true) {
            try {
                // Identity is session plus serving config, not
                // the ownership epoch: an unproven re-serve
                // bumps the epoch, and an epoch-bound retry
                // exited there while its claim blocked the
                // re-arm, stranding PROVING. Offline spells
                // wait inside the loop instead of ending it,
                // and a throwing trace fetch is one failed
                // round, never the end of the retry.
                // Bounded display proof retry: one Mullvad
                // traffic timeout of rounds, then the watcher
                // reply and manual recheck own the proof.
                while (sessionAlive(gen) && activeCandidate?.raw == activeRaw &&
                    exitIp.isEmpty() && servingPhase() &&
                    nowMs() - retryStartedAt < TRAFFIC_TIMEOUT_MS
                ) {
                    if (networkDown || switching.get() || recoveringEntry.get() ||
                        reloading.get() || !tryProbePermits(1, "proof retry", quiet = true)
                    ) {
                        try {
                            Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
                        } catch (e: InterruptedException) {
                            return@thread
                        }
                        continue
                    }
                    val proof = try {
                        CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 12_000)
                    } catch (e: Throwable) {
                        LivingLog.log(
                            "CHAIN", "exit proof retry threw, retrying",
                            mapOf(
                                "error" to LivingLog.redact(
                                    (e.message ?: e.javaClass.simpleName).take(512),
                                ),
                            ),
                        )
                        null
                    } finally {
                        releaseProbePermits(1, "proof retry")
                    }
                    if (!sessionAlive(gen) || activeCandidate?.raw != activeRaw) return@thread
                    if (proof != null && pollCondemnedPeer(gen, "proof retry")) {
                        return@thread
                    }
                    if (proof != null) {
                        if (isWarpOnly()) {
                            activeName = WARP_CODE
                        } else {
                            activeCandidate?.let { activeName = it.name }
                        }
                        exitIp = proof.ip
                        exitCountry = proof.country
                        rememberProvenCountry(activeRaw ?: "", proof.country)
                        activeCandidate?.let { recordRecentExit(it) }
                        appContext?.let { consumeExactPickOnProof(it, activeRaw) }
                        watcherSuspicion = false
                        lastVerdictWasEntry = null
                        resetStallIncident()
                        LivingLog.log(
                            "CHAIN", "exit proven after tun up",
                            mapOf("ip" to redactedIp(proof.ip), "loc" to proof.country),
                        )
                        if (phase == Phase.PROVING) {
                            markConnectedIfProven(gen)
                        } else {
                            publishEstablishedEntry(gen)
                            scoreCleanness(gen, proof.ip)
                        }
                        narrateCountryMismatch(proof.country)
                        fireStateListener()
                        return@thread
                    }
                    try {
                        Thread.sleep(HEARTBEAT_PING_INTERVAL_MS)
                    } catch (e: InterruptedException) {
                        return@thread
                    }
                }
                if (sessionAlive(gen) && activeCandidate?.raw == activeRaw &&
                    exitIp.isEmpty() && servingPhase()
                ) {
                    LivingLog.log(
                        "CHAIN", "exit proof retry bound spent, watcher and manual recheck remain",
                    )
                }
            } finally {
                proofRetryClaim.compareAndSet(gen, 0)
            }
            }
        } catch (e: Throwable) {
            proofRetryClaim.compareAndSet(gen, 0)
            LivingLog.log("CHAIN", "proof retry worker could not start, claim released")
        }
    }

    /**
     * Country honesty (slice 3): when the proven exit country
     * is not the selected country, say so plainly. Another
     * country is never served silently, whether the pool fell
     * back to the full list or a flagged config exits elsewhere.
     */
    private fun narrateCountryMismatch(provenCountry: String) {
        // WARP exits where it exits; no country was ordered.
        if (provenCountry.isEmpty() || isWarpOnly()) return
        val selected = selectedCountryCode
        if (selected != null && isCountryCode(selected) &&
            !selected.equals(provenCountry, ignoreCase = true)
        ) {
            LivingLog.log(
                "LIST", "proven exit country differs from selection",
                mapOf("selected" to selected, "proven" to provenCountry),
            )
            narrate("Exit is in $provenCountry, not $selected", StepKind.POOL, StepTone.WARN)
            return
        }
        // Automatic and Saved have no selected country to
        // differ from, but the config name can still claim a
        // country the proven exit is not in: a config named
        // UAE exiting in the Netherlands read as two lying
        // screens, cleanness Netherlands against speed sheet
        // UAE, when the name is only a label and the trace
        // proof is the exit. Say it plainly in the steps.
        val named = activeCandidate?.let { ProxyLink.countryCodeOf(it.name) }
        if (named != null && !named.equals(provenCountry, ignoreCase = true)) {
            LivingLog.log(
                "LIST", "config name country differs from proven exit",
                mapOf(
                    "name" to (activeCandidate?.name ?: "none"),
                    "named" to named, "proven" to provenCountry,
                ),
            )
            narrate(
                "Config named $named, exit is in $provenCountry",
                StepKind.POOL, StepTone.WARN,
            )
        }
    }

    /**
     * Spare readiness at connect, said plainly once: spares are
     * filled before serving and never probed beside it, so a
     * short set is not a background job, it waits for the next
     * connect, rebuild or teardown switch. No keeper exists.
     */
    private fun logSpareReadiness(reason: String) {
        if (isWarpOnly()) {
            LivingLog.log("POOL", "warp only, no spares", mapOf("reason" to reason))
            return
        }
        val count = spareCount()
        LivingLog.log(
            "POOL",
            if (count >= SPARE_TARGET) {
                "spares ready beside serving, no probing beside live session"
            } else {
                "spares short beside serving, refill at next connect, rebuild or teardown switch"
            },
            mapOf(
                "reason" to reason, "spares" to count.toString(),
                "target" to SPARE_TARGET.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
    }

    /**
     * Genuine candidate failure gate for dead-candidate
     * memory: the entry process runs, the device network is
     * up, no switch, recovery or reload is tearing the chain
     * down, and this thread was not interrupted or cancelled.
     * Entry failure, offline and our own cancels never brand
     * a candidate dead.
     */
    private fun genuineFailure(checkRebuild: Boolean = true): Boolean =
        !networkDown && entryRunning() &&
            (!checkRebuild ||
                (!switching.get() && !recoveringEntry.get() && !reloading.get())) &&
            !Thread.currentThread().isInterrupted

    /**
     * Entry-alive witness through the global probe gate, for
     * dead-candidate memory and the stall verdict: failures
     * enter memory only once the entry is proven alive by its
     * witnesses, so an entry failure never poisons candidates.
     * Null when the gate is busy: unknown, never read as entry
     * dead. A verdict that cannot witness defers instead of
     * condemning the entry on a busy gate.
     */
    /**
     * Ghost classification after a re-serve, the same three
     * legs as every other road: serve proof failed, the
     * refill bound to this serve met the strong zero shape
     * proving none (added spares and country rejections
     * both prove the entry carried traffic, and a small
     * refill pool exhausting whole counts beside the
     * cluster leg), the entry-alone witness fails on every
     * host, and the sequential outside witness answers.
     * Proof failure alone, a refill under the shape or no
     * refill at all never condemns: the exit itself may
     * have died, and the watcher judges from there. The
     * binding was captured before the serve, so a refill or
     * combination from earlier ground defers instead of
     * condemning behind this serve.
     */
    private fun classifyServeGhost(gen: Int, reason: String): GhostClassification {
        val serve = lastServeEvidence
        if (serve == null || !serve.proofFailed || networkDown || !sessionAlive(gen)) {
            return GhostClassification(
                GhostEntryGuard.Verdict.NO_VERDICT, null, null,
                deferReason = "no-serve-proof-failure",
            )
        }
        if (serve.condemnedPeer) {
            return GhostClassification(
                GhostEntryGuard.Verdict.DEFER, null, null,
                deferReason = "condemned-peer",
            )
        }
        val fill = serve.fill
        val serveCapture = serve.capture
        val fillCapture = fill.capture
        if (serveCapture != null && fillCapture != null &&
            (serveCapture.sessionGen != fillCapture.sessionGen ||
                serveCapture.combination != fillCapture.combination ||
                serveCapture.networkKey != fillCapture.networkKey ||
                serveCapture.entrySpawnGen != fillCapture.entrySpawnGen ||
                serveCapture.ownershipEpoch != fillCapture.ownershipEpoch ||
                // A revalidation between refill and serve
                // puts the serve on a new incarnation; the
                // refill shape belongs to the previous one.
                serveCapture.tunnelValidations !=
                fillCapture.tunnelValidations)
        ) {
            return GhostClassification(
                GhostEntryGuard.Verdict.DEFER, null, null,
                deferReason = "stale-fill-evidence",
            )
        }
        val binding = GhostBinding(
            kind = "serve",
            capture = serve.capture ?: fill.capture,
            strongZeroShape = fill.strongZeroShape,
            proved = fill.proved,
            tested = fill.tested,
            poolSize = fill.poolSize,
            soleExact = fill.soleExact,
            allowEpochMove = true,
            // The refill completion stamp ages the shape;
            // the serve proof failure does not refresh it.
            evidenceAtMs = fill.completedAtMs,
        )
        if (!fill.batchRan || (!fill.strongZeroShape && fill.proved == 0)) {
            return GhostClassification(
                GhostEntryGuard.Verdict.NO_VERDICT, null, binding,
                deferReason = "weak-shape",
            )
        }
        if (fill.proved > 0) {
            return GhostClassification(
                GhostEntryGuard.Verdict.ENTRY_ALIVE, null, binding,
            )
        }
        if (!bindingBound(binding)) {
            return GhostClassification(
                GhostEntryGuard.Verdict.DEFER, null, binding,
                deferReason = "stale-evidence",
            )
        }
        val witness = entryAliveWitnessDetail()
        return classifyGhost(
            gen, binding, reason,
            knownEntryWitness = witness.alive, entryWitnessKnown = true,
            knownEntryLegs = witness.legs,
        )
    }

    /** Entry witness verdict with its legs, bound to the call that ran it. */
    private data class EntryWitness(val alive: Boolean?, val legs: String)

    private fun entryAliveWitness(timeoutMs: Long = PING_TIMEOUT_MS): Boolean? =
        entryAliveWitnessDetail(timeoutMs).alive

    private fun entryAliveWitnessDetail(timeoutMs: Long = PING_TIMEOUT_MS): EntryWitness {
        if (!entryRunning()) return EntryWitness(false, "entry:not-running")
        if (timeoutMs <= 0L) return EntryWitness(null, "entry:no-budget")
        if (!tryProbePermits(1, "entry witness")) {
            return EntryWitness(null, "entry:gate-busy")
        }
        return try {
            // The verdict witness gets Mullvad's full ping
            // timeout, not the 5 s flow timeout: entryAlive
            // splits its budget across five witnesses, so
            // 5 s left each trace host about 0.83 s and each
            // delay URL about 1.25 s. On the 2026-12-12
            // device log the entry itself reported 450 to
            // 1057 ms to Cloudflare and every trace witness
            // read-timed-out at its share boundary, so a
            // slow-but-living entry read as dead on every
            // witness and was restarted under a working
            // exit. 15 s leaves each trace host about 2.5 s
            // and each delay URL about 3.75 s.
            val (alive, legs) = CoreManager.entryAliveDetail(
                timeoutMs.coerceAtMost(PING_TIMEOUT_MS).toInt(),
            )
            EntryWitness(alive, legs)
        } catch (e: Throwable) {
            LivingLog.log(
                "NET", "entry witness threw, counted not alive",
                mapOf(
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                ),
            )
            EntryWitness(false, "entry:witness-threw")
        } finally {
            releaseProbePermits(1, "entry witness")
        }
    }

    /**
     * Fill ready spares from the active pool, before serving
     * starts only: connect prefill and handover rebuild. Random
     * order, different data centers than serving and each other
     * first, PattNG real delay batch behind the live Aether
     * session. Never beside a live serving session, for every
     * pool (PattNG AetherDelayTester Route.SKIP, copied), and
     * no sleep anywhere in the round: a short fill returns at
     * once and the connect or rebuild proceeds, spares are a
     * luxury and never delay serving past the round deadline.
     * The round is bounded by [deadlineMs] of wall time and by
     * the scan cap, launched probes are windowed to the permits
     * held, and the batch is cancelled and awaited bounded
     * before this returns, so no candidate measure is still in
     * flight when serving starts.
     */
    private fun fillSpares(
        gen: Int,
        deadlineMs: Long = PING_TIMEOUT_MS,
        refillWindow: Boolean = false,
        excludeRaw: String? = null,
    ): Boolean = try {
        if (isWarpOnly() || gamingBackgroundPaused()) {
            false
        } else {
            fillSparesInner(gen, deadlineMs, refillWindow, excludeRaw)
        }
    } catch (e: Throwable) {
        LivingLog.log(
            "POOL", "spare fill threw, spares short, serving proceeds",
            mapOf(
                "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
            ),
        )
        false
    }

    private fun fillSparesInner(
        gen: Int,
        deadlineMs: Long,
        refillWindow: Boolean,
        excludeRaw: String?,
    ): Boolean {
        // Evidence resets before the phase: a skipped or
        // gate-busy fill leaves no shape behind for a later
        // serve or watcher verdict to borrow.
        lastFillEvidence = BatchEvidence.empty("fill")
        // Total deadline from here: listening wait, permit
        // yield, batch, country proof, cancel and witness
        // all spend the same deadlineMs (finding 4).
        val fillStartedAt = nowMs()
        fun fillRemainingMs(): Long = deadlineMs - (nowMs() - fillStartedAt)
        if (servingRunning()) {
            LivingLog.log(
                "POOL", "spare fill skipped beside live serving session, PattNG rule",
                mapOf("batchGen" to gen.toString(), "spareAges" to spareAgesField()) +
                    stateFields(),
            )
            return false
        }
        if (networkDown || isPinned()) {
            LivingLog.log(
                "POOL", "spare fill skipped, network down or exit pinned",
                mapOf("batchGen" to gen.toString(), "spareAges" to spareAgesField()) +
                    stateFields(),
            )
            return false
        }
        // Aether listening gate before any candidate measure,
        // PattNG measureV2rayDelay's awaitListening shape with
        // its 12 s test budget: a process alive with its SOCKS
        // listener down would burn every measure's permit wait
        // and join against a dead listener and brand the pool.
        if (!entryRunning() || fillRemainingMs() <= 0L ||
            !runCatching {
                AetherSupervisor.awaitListening(minOf(12_000L, fillRemainingMs()))
            }.getOrDefault(false)
        ) {
            LivingLog.log(
                "POOL", "spare fill skipped, entry not listening",
                mapOf("batchGen" to gen.toString(), "spareAges" to spareAgesField()) +
                    stateFields(),
            )
            return false
        }
        if (fillRemainingMs() <= 0L) return false
        val need = SPARE_TARGET - spareCount()
        if (need <= 0) return true
        val required = requiredCountry()
        if (required != null &&
            candidates.none { ProxyLink.countryCodeOf(it.name) == required }
        ) {
            // Country fallback pool is the full list; filling
            // spares from it would spend the whole scan budget
            // tracing name-unflagged configs that almost all
            // exit elsewhere. Selection still falls back,
            // narrated; spare fill does not.
            LivingLog.log(
                "POOL", "spare fill skipped, no configs flagged for chosen country",
                mapOf("requiredCountry" to required, "need" to need.toString()),
            )
            return false
        }
        // Ground this fill verifies under, snapshotted inside
        // the lock with the held set it must not duplicate; a
        // completion under any other epoch or pool adds nothing.
        val epochAtStart: Int
        val poolAtStart = selectedCountryCode
        val usedHosts = HashSet<String>()
        val held: Set<String>
        synchronized(spareLock) {
            epochAtStart = spareEpoch.get()
            activeCandidate?.let { usedHosts.add(dataCenterKey(it)) }
            spares.forEach { usedHosts.add(dataCenterKey(it.candidate)) }
            held = spares.map { it.candidate.raw }.toHashSet()
        }
        // Spare fill never refills a remembered-dead config
        // before its memory expires, even in a small pool:
        // spares are a luxury, and the last-resort dead
        // fallback belongs to selection when nothing serves.
        val pool = orderedCandidates(
            exclude = activeCandidate, strictDead = true,
            limit = MAX_TESTED_CANDIDATES * 4,
            excludeRaws = held + setOfNotNull(excludeRaw),
        ).filter { it.raw !in held && it.raw != excludeRaw }
        // Different data centers first, same-host candidates
        // after as reserve, and the scan cap is the selection
        // cap: a 16-candidate cap dead-ended the fill whenever
        // the first round was dead or same-host, with the rest
        // of the pool never tried.
        val differentDc = pool.filter { dataCenterKey(it) !in usedHosts }
        val sameDc = pool.filter { dataCenterKey(it) in usedHosts }
        val ordered = (differentDc + sameDc).take(MAX_TESTED_CANDIDATES)
        if (ordered.isEmpty()) {
            LivingLog.log(
                "POOL", "spare fill: pool holds no candidates",
                mapOf(
                    "need" to need.toString(),
                    "epochAtStart" to epochAtStart.toString(),
                    "spareAges" to spareAgesField(),
                ) + stateFields(),
            )
            return false
        }
        LivingLog.log(
            "POOL", "spare fill starting",
            mapOf(
                "need" to need.toString(), "candidates" to ordered.size.toString(),
                "batchGen" to gen.toString(),
                "epochAtStart" to epochAtStart.toString(),
                "pool" to (poolAtStart ?: "automatic"),
                "poolCandidates" to pool.size.toString(),
                "differentDataCenterCandidates" to differentDc.size.toString(),
                "deadlineMs" to deadlineMs.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        // Global probe gate, the whole round or yield whole.
        // One permit stays reserved for the watcher ping and
        // exit proof, named adaptation inside PattNG's 16.
        // Windowed to the need: at most two launched probes
        // per spare slot, replacements only as probes finish,
        // so filling one spare never launches fifteen measures.
        val concurrency = minOf(REAL_PING_CONCURRENCY - 1, ordered.size, need * 2)
        // Distinct eligible pool this refill draws from:
        // pool minus serving, held spares, the excluded
        // config, country-proven-outside and remembered
        // dead, exactly the orderedCandidates strict road.
        val eligiblePoolSize = poolCandidates()
            .distinctBy { it.raw }
            .count { candidate ->
                candidate.raw != activeCandidate?.raw &&
                    candidate.raw !in held && candidate.raw != excludeRaw &&
                    !isDeadRemembered(candidate.raw) &&
                    (required == null ||
                        provenCountryKnown(candidate.raw)?.equals(required, ignoreCase = true) != false)
            }
        if (!tryProbePermits(concurrency, "spare fill")) {
            lastFillEvidence = BatchEvidence(
                kind = "fill", capture = captureSpawn(gen),
                poolSize = eligiblePoolSize, gateBusy = true,
            )
            LivingLog.log(
                "POOL", "spare fill yielded, probe gate busy",
                mapOf(
                    "need" to need.toString(), "candidates" to ordered.size.toString(),
                    "concurrency" to concurrency.toString(),
                    "spareAges" to spareAgesField(),
                ) + stateFields(),
            )
            return false
        }
        return try {
            fillSparesGated(
                gen, need, epochAtStart, poolAtStart, ordered, concurrency,
                usedHosts, deadlineMs, fillStartedAt, refillWindow,
                captureSpawn(gen), eligiblePoolSize,
            )
        } finally {
            releaseProbePermits(concurrency, "spare fill")
        }
    }

    private fun fillSparesGated(
        gen: Int,
        need: Int,
        epochAtStart: Int,
        poolAtStart: String?,
        ordered: List<ProxyCandidate>,
        concurrency: Int,
        usedHosts: HashSet<String>,
        deadlineMs: Long,
        fillStartedAt: Long,
        refillWindow: Boolean,
        capture: SpawnCapture?,
        eligiblePoolSize: Int,
    ): Boolean {
        val batch = UUID.randomUUID().toString()
        checkBatches.add(batch)
        spareBatches.add(batch)
        logBatchStart(
            "spare-fill", batch,
            mapOf(
                "candidates" to ordered.size.toString(),
                "need" to need.toString(),
                "concurrency" to concurrency.toString(),
                "batchGen" to gen.toString(),
                "epochAtStart" to epochAtStart.toString(),
                "pool" to (poolAtStart ?: "automatic"),
            ),
        )
        val executor = Executors.newFixedThreadPool(concurrency)
        val completion =
            ExecutorCompletionService<Triple<ProxyCandidate, Long, String?>>(executor)
        var submitted = 0
        var finished = 0
        var added = 0
        val failedRaws = ArrayList<String>()
        var batchCancelled = false
        var countryRejected = 0
        // Distinct identities actually tested and proved.
        // Exceptions are neither: a measure that threw did
        // not test its candidate.
        val testedRaws = HashSet<String>()
        val provedRaws = HashSet<String>()
        val addedRaws = HashSet<String>()
        val required = requiredCountry()
        // Work stops one connectivity interval before the
        // total deadline, reserving it for cancel and witness.
        fun fillWorkRemainingMs(): Long =
            deadlineMs - CONNECTIVITY_CHECK_INTERVAL_MS - (nowMs() - fillStartedAt)
        // Verified same-host spares held back while different
        // hosts may still land; they fill any remaining slot
        // at the end instead of crowding the set early.
        val reserve = ArrayList<Triple<ProxyCandidate, Long, String?>>()
        fun submitNext(): Boolean {
            if (submitted >= ordered.size) return false
            if (fillWorkRemainingMs() <= 0L) return false
            if (epochAtStart != spareEpoch.get() || poolAtStart != selectedCountryCode) {
                return false
            }
            if (networkDown ||
                (reloading.get() && !rebuildLock.isHeldByCurrentThread && !refillWindow) ||
                (switching.get() && !refillWindow) ||
                (recoveringEntry.get() && !refillWindow) || isPinned() ||
                servingRunning() || !sessionAlive(gen)
            ) {
                return false
            }
            val candidate = ordered[submitted]
            submitted++
            completion.submit {
                // Country proof runs inside the batch worker,
                // never on the poll thread: other completions
                // keep flowing while one candidate traces.
                // Delay -2 is a country rejection, not a
                // candidate failure.
                val delay = try {
                    CoreManager.measureCandidateDelay(candidate, batch)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    -3L
                } catch (e: Throwable) {
                    LivingLog.log(
                        "POOL", "spare candidate measure threw, not tested",
                        mapOf(
                            "name" to candidate.name,
                            "error" to LivingLog.redact(
                                (e.message ?: e.javaClass.simpleName).take(512),
                            ),
                        ),
                    )
                    -3L
                }
                if (delay < 0 || required == null) {
                    Triple(candidate, delay, null)
                } else {
                    val remainingMs = fillWorkRemainingMs()
                    val proven = if (remainingMs < COUNTRY_PROOF_MIN_MS) {
                        CountryProof(null, gateBusy = true)
                    } else {
                        proveCountry(
                            candidate, required,
                            remainingMs.coerceIn(
                                COUNTRY_PROOF_MIN_MS, COUNTRY_PROOF_TIMEOUT_MS,
                            ).toInt(),
                            "spare-fill",
                        )
                    }
                    when {
                        proven.country != null -> Triple(candidate, delay, proven.country)
                        proven.gateBusy -> Triple(candidate, -4L, null)
                        else -> Triple(candidate, -2L, null)
                    }
                }
            }
            return true
        }
        try {
            var inFlight = 0
            while (inFlight < concurrency && submitNext()) inFlight++
            while (inFlight > 0 && spareCount() < SPARE_TARGET && sessionAlive(gen)) {
                if (fillWorkRemainingMs() <= 0L) {
                    LivingLog.log(
                        "POOL", "spare fill deadline, stopping",
                        mapOf(
                            "spares" to spareCount().toString(),
                            "countryRejected" to countryRejected.toString(),
                            "elapsedMs" to (nowMs() - fillStartedAt).toString(),
                            "deadlineMs" to deadlineMs.toString(),
                        ),
                    )
                    break
                }
                val done = completion.poll(
                    minOf(CONNECTIVITY_CHECK_INTERVAL_MS, fillWorkRemainingMs().coerceAtLeast(1L)),
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                ) ?: continue
                inFlight--
                finished++
                val (candidate, delay, provenCountry) = try {
                    done.get()
                } catch (e: Exception) {
                    LivingLog.log(
                        "POOL", "spare fill measure result threw, counted no reply",
                        mapOf(
                            "error" to LivingLog.redact(
                                (e.message ?: e.javaClass.simpleName).take(512),
                            ),
                        ),
                    )
                    if (spareCount() < SPARE_TARGET && submitNext()) inFlight++
                    continue
                }
                if (delay != -3L) testedRaws.add(candidate.raw)
                if (delay == -2L) {
                    countryRejected++
                    provedRaws.add(candidate.raw)
                }
                // Gate busy: delay answered, country unjudged.
                if (delay == -4L) provedRaws.add(candidate.raw)
                if (delay >= 0) provedRaws.add(candidate.raw)
                if (delay == -1L && epochAtStart == spareEpoch.get() &&
                    batch !in cancelledBatches && genuineFailure(checkRebuild = false)
                ) {
                    failedRaws.add(candidate.raw)
                }
                if (delay >= 0 && spareCount() < SPARE_TARGET) {
                    if (dataCenterKey(candidate) in usedHosts && submitted < ordered.size) {
                        reserve.add(Triple(candidate, delay, provenCountry))
                    } else {
                        synchronized(spareLock) {
                            if (epochAtStart == spareEpoch.get() &&
                                poolAtStart == selectedCountryCode &&
                                spares.none { it.candidate.raw == candidate.raw } &&
                                candidate.raw != activeCandidate?.raw &&
                                spares.size < SPARE_TARGET && sessionAlive(gen)
                            ) {
                                spares.add(
                                    Spare(
                                        candidate, delay, nowMs(), poolAtStart,
                                        epochAtStart, provenCountry = provenCountry,
                                    ),
                                )
                                usedHosts.add(dataCenterKey(candidate))
                                added++
                                addedRaws.add(candidate.raw)
                            }
                        }
                        LivingLog.log(
                            "POOL", "spare verified ready",
                            mapOf(
                                "name" to candidate.name,
                                "delayMs" to delay.toString(),
                                "spares" to spareCount().toString(),
                                "submitted" to submitted.toString(),
                                "finished" to finished.toString(),
                                "added" to added.toString(),
                                "provenCountry" to (provenCountry ?: "none"),
                                "requiredCountry" to (required ?: "none"),
                                "spareAges" to spareAgesField(),
                            ) + stateFields(),
                        )
                    }
                }
                if (spareCount() < SPARE_TARGET && submitNext()) inFlight++
            }
            // Same-host reserves fill slots no different host
            // landed in, still under the epoch and pool gate.
            for ((candidate, delay, provenCountry) in reserve) {
                synchronized(spareLock) {
                    if (epochAtStart == spareEpoch.get() &&
                        poolAtStart == selectedCountryCode &&
                        spares.none { it.candidate.raw == candidate.raw } &&
                        candidate.raw != activeCandidate?.raw &&
                        spares.size < SPARE_TARGET && sessionAlive(gen)
                    ) {
                        spares.add(
                            Spare(
                                candidate, delay, nowMs(), poolAtStart,
                                epochAtStart, provenCountry = provenCountry,
                            ),
                        )
                        usedHosts.add(dataCenterKey(candidate))
                        added++
                        addedRaws.add(candidate.raw)
                    }
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            LivingLog.log("POOL", "spare fill interrupted, round ended")
        } finally {
            batchCancelled = batch in cancelledBatches
            cancelAndAwaitBatch(
                batch, executor, "spare fill round ended",
                awaitMs = (deadlineMs - (nowMs() - fillStartedAt))
                    .coerceIn(0L, PING_TIMEOUT_MS),
            )
            logBatchEnd(
                "spare-fill", batch,
                mapOf(
                    "candidates" to ordered.size.toString(),
                    "submitted" to submitted.toString(),
                    "finished" to finished.toString(),
                    "added" to added.toString(),
                    "failed" to failedRaws.size.toString(),
                    "cancelled" to batchCancelled.toString(),
                    "need" to need.toString(),
                    "concurrency" to concurrency.toString(),
                ),
            )
            checkBatches.remove(batch)
            spareBatches.remove(batch)
            cancelledBatches.remove(batch)
        }
        // Dead memory flush: a verified spare this round proves
        // the entry carried traffic; otherwise the entry
        // witnesses must answer first. Our own cancel, a dead
        // entry and a busy probe gate brand nobody. Outage
        // cluster guard (Bettbox v1.20.5, see
        // DeadMemoryGuard): a round that tested at least 5
        // distinct candidates, proved none and failed them
        // all brands nobody, witness or not, because that
        // shape is the road collapsing, not 5 dead configs.
        // A country rejection still proves the chain carried
        // traffic, so it counts as proved beside added spares.
        val clusterGuardBlocks = !DeadMemoryGuard.shouldBrandFailures(
            distinctTested = testedRaws.size,
            proved = provedRaws.size,
            distinctFailed = failedRaws.distinct().size,
            cancelled = batchCancelled,
        )
        if (clusterGuardBlocks && failedRaws.isNotEmpty() && !batchCancelled) {
            LivingLog.log(
                "POOL",
                "outage cluster guard: all-fail spare round, nobody branded dead",
                mapOf(
                    "tested" to testedRaws.size.toString(),
                    "failed" to failedRaws.distinct().size.toString(),
                    "added" to added.toString(),
                    "countryRejected" to countryRejected.toString(),
                ),
            )
        }
        val witnessRemainingMs = deadlineMs - (nowMs() - fillStartedAt)
        if (!clusterGuardBlocks && failedRaws.isNotEmpty() && !batchCancelled &&
            epochAtStart == spareEpoch.get() && genuineFailure(checkRebuild = false) &&
            (added > 0 || (witnessRemainingMs > 0L &&
                entryAliveWitness(witnessRemainingMs) == true))
        ) {
            for (raw in failedRaws) rememberDead(raw)
        }
        LivingLog.log(
            "POOL", "spare fill round done",
            mapOf(
                "spares" to spareCount().toString(), "tested" to testedRaws.size.toString(),
                "submitted" to submitted.toString(), "added" to added.toString(),
                "failed" to failedRaws.size.toString(),
                "countryRejected" to countryRejected.toString(),
                "requiredCountry" to (required ?: "none"),
                "cancelled" to batchCancelled.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        // Proof gate poll: spares proved through a peer
        // this incident condemned are not proof and do not
        // stand in the ready set.
        val condemnedStanding = provedRaws.isNotEmpty() &&
            pollCondemnedPeer(gen, "spare fill")
        if (condemnedStanding && addedRaws.isNotEmpty()) {
            synchronized(spareLock) {
                spares.removeAll { it.candidate.raw in addedRaws }
            }
            added = 0
        }
        if (provedRaws.isNotEmpty() && !condemnedStanding &&
            spawnBound(capture, allowEpochMove = true)
        ) {
            AetherSupervisor.noteRxProof()
            checkGhostRxProof()
        }
        publishBatchEvidence(
            BatchEvidence(
                kind = "fill",
                capture = capture,
                tested = testedRaws.size,
                proved = provedRaws.size,
                poolSize = eligiblePoolSize,
                batchRan = submitted > 0 && !batchCancelled,
                condemnedPeer = condemnedStanding,
                completedAtMs = nowMs(),
            ),
        )
        if (spareCount() < SPARE_TARGET) {
            LivingLog.log(
                "POOL",
                "spares short after fill, no probing beside serving, refill at next connect or handover rebuild",
                mapOf("spares" to spareCount().toString(), "target" to SPARE_TARGET.toString()),
            )
        }
        return added > 0 && !condemnedStanding
    }

    /**
     * Bridge failure signal latch, pure: the first frozen
     * or dead verdict signals at once, then the same
     * standing verdict re-signals at most once per Mullvad
     * ping timeout, so a listener that could not act is
     * not stranded silent and a frozen bridge never probes
     * and logs every one-second watcher tick. Both bridges
     * set the latch; only the verdict differs, Zeptun
     * signals the Hev switch, Hev logs and judges ping-only
     * with no switch to signal. Counter movement and a
     * bridge change clear the latch in the watcher loop.
     */
    internal fun bridgeSignalDueAt(
        signalled: Boolean,
        lastSignalMs: Long,
        nowMs: Long,
    ): Boolean = !signalled || nowMs - lastSignalMs >= PING_TIMEOUT_MS

    // ---------------------------------------------------------- stall watcher
    // Copied from Mullvad iOS TunnelMonitor (TunnelMonitor.swift,
    // TunnelMonitorState.swift, TunnelMonitorTimings.swift): the
    // state machine, evaluation order and every timing value below
    // are Mullvad's defaults, unchanged. Adaptations, named:
    // Mullvad's ICMP ping to the WireGuard gateway becomes PattNG's
    // real delay measurement through the serving chain
    // (CoreManager.measureServingDelay, copied from PattNG
    // CoreServiceManager.measureV2rayDelay), because an Xray chain
    // has no gateway address to ping; the ping is therefore a
    // blocking call on this thread instead of an async socket, and
    // its reply is a delay >= 0. Mullvad rx (bytesReceived) is the
    // Zeptun download counter, tx (bytesSent) the upload counter.
    // Mullvad connection recovery (delegate reconfigures the relay
    // and calls start again) becomes a switch to the first
    // answering config in random order, checked before selection,
    // then monitoring restarts; a pinned config negates
    // recovery, monitoring restarts on the same config. Network
    // change is PattNG's handover reload, below: the watcher is
    // interrupted for it and restarted after, monitoring fresh.
    // User-approved adaptation, exactly one: while traffic flows
    // fresh in both directions (rx and tx both within
    // trafficFlowTimeout), the periodic heartbeat ping is
    // suspended, because flowing traffic is proof (Psiphon
    // received-bytes principle). Mullvad's own idle suspension
    // stands beside it (slice 2, item 9); one fresh direction
    // still earns a heartbeat ping. Every constant and the
    // evaluation order are otherwise Mullvad's, untouched.
    // Seam adaptations are named where they sit: the blocking
    // ping refreshes the seen timestamps as Mullvad's ping
    // packets move its counters, counter-blind monitoring
    // pings on Mullvad's timings when bridge counters are
    // unreadable, bridge liveness is judged separately from
    // the core probe, and a doze tick gap restarts monitoring
    // fresh so no verdict falls on pre-sleep time.

    // ------------------------------------------- pools and checked selection
    // Pool membership (automatic, country, saved, subscription, exact
    // pick) decides who may be checked; probe permits decide how much
    // checking may run at once; pickChecked decides who proved. Dead
    // memory brands failures only when DeadMemoryGuard allows it: a
    // whole round dying together is the road, not every config in it.

    private enum class WatchEvaluation {
        OK, SEND_INITIAL_PING, SEND_NEXT_PING, SEND_HEARTBEAT_PING,
        RETRY_HEARTBEAT_PING, SUSPEND_HEARTBEAT, INBOUND_TRAFFIC_TIMEOUT,
        TRAFFIC_TIMEOUT, PING_TIMEOUT
    }

    /**
     * Automatic pool: the mixed list plus every manual single and
     * every subscription cache, deduped by raw link. A picked
     * single (ONE:<id>) rotates over this same pool once its exact
     * serve is consumed.
     */
    private fun automaticCandidates(logPool: Boolean = true): List<ProxyCandidate> {
        val manual = appContext?.let { Subscriptions.manualCandidates(it) }.orEmpty()
        if (manual.isEmpty()) return candidates
        val key = System.identityHashCode(candidates) to
            manual.fold(0) { acc, candidate -> acc * 31 + candidate.raw.hashCode() }
        if (automaticCacheKey == key) return automaticCache
        val merged = (candidates + manual).distinctBy { it.raw }
        automaticCacheKey = key
        automaticCache = merged
        if (logPool) LivingLog.log(
            "LIST", "automatic pool",
            mapOf(
                "mixed" to candidates.size.toString(),
                "manual" to manual.size.toString(),
                "candidates" to merged.size.toString(),
            ),
        )
        return merged
    }

    /**
     * The active pool, a candidate set, never tested spares:
     * Automatic pool is the mixed list plus manual configs, Country
     * pool is the chosen country's flagged configs from the mixed
     * list only, Favorites pool is the starred configs, a
     * subscription pool is only that subscription's cached configs
     * with no silent fallback, and a picked single rotates over
     * Automatic after its exact serve. A country with no flagged
     * config falls back to the full mixed list. Starred configs
     * absent from the current list are parsed from their saved
     * links, so Favorites works even when the list rotated them out.
     */
    private fun poolCandidates(): List<ProxyCandidate> {
        val selected = selectedCountryCode
        return when {
            // WARP-only selects no config, ever.
            selected == WARP_CODE -> emptyList()
            selected == null || oneIdOf(selected) != null -> automaticCandidates()
            subIdOf(selected) != null -> {
                val context = appContext ?: return emptyList()
                val subId = subIdOf(selected)!!
                val sub = if (subPoolCacheId == subId) {
                    subPoolCache
                } else {
                    val built = Subscriptions.subCandidates(context, subId)
                    subPoolCache = built
                    subPoolCacheId = subId
                    LivingLog.log(
                        "LIST", "subscription pool",
                        mapOf("candidates" to built.size.toString()),
                    )
                    built
                }
                if (sub.isEmpty()) {
                    narrate("Subscription has no configs", StepKind.POOL, StepTone.WARN)
                    emptyList()
                } else {
                    sub
                }
            }
            selected == SAVED_CODE -> {
                val context = appContext ?: return emptyList()
                val starred = SavedExits.all(context)
                if (starred.isEmpty()) {
                    LivingLog.log("LIST", "favorites pool empty, no starred configs")
                    narrate("No saved exits", StepKind.POOL, StepTone.WARN)
                    return emptyList()
                }
                val savedKey = System.identityHashCode(candidates) to
                    starred.fold(0) { acc, saved -> acc * 31 + saved.raw.hashCode() }
                if (savedPoolCacheKey == savedKey) return savedPoolCache
                val starredRaws = starred.map { it.raw }.toHashSet()
                val inList = candidates.filter { it.raw in starredRaws }
                val inListRaws = inList.map { it.raw }.toHashSet()
                val missing = starred.filter { it.raw !in inListRaws }
                val parsed = if (missing.isEmpty()) {
                    emptyList()
                } else {
                    parseListCached(missing.joinToString("\n") { it.raw })
                }
                if (parsed.size < missing.size) {
                    LivingLog.log(
                        "LIST", "some saved exits unparseable, omitted",
                        mapOf("omitted" to (missing.size - parsed.size).toString()),
                    )
                }
                LivingLog.log(
                    "LIST",
                    "favorites pool",
                    mapOf("starred" to starred.size.toString(), "candidates" to (inList.size + parsed.size).toString()),
                )
                val built = inList + parsed
                savedPoolCache = built
                savedPoolCacheKey = savedKey
                built
            }
            else -> {
                val countryKey = System.identityHashCode(candidates) to selected
                if (countryPoolCacheKey == countryKey) {
                    if (countryPoolFallback) {
                        narrate(
                            "No configs for chosen country, checking all",
                            StepKind.POOL, StepTone.WARN,
                        )
                    }
                    return countryPoolCache
                }
                val matches = candidates.filter { ProxyLink.countryCodeOf(it.name) == selected }
                val built: List<ProxyCandidate>
                if (matches.isEmpty()) {
                    narrate("No configs for chosen country, checking all", StepKind.POOL, StepTone.WARN)
                    LivingLog.log(
                        "LIST",
                        "no configs flagged for selected country, checking full list",
                        mapOf("country" to selected, "candidates" to candidates.size.toString()),
                    )
                    countryPoolFallback = true
                    built = candidates
                } else {
                    LivingLog.log(
                        "LIST",
                        "country pool",
                        mapOf("country" to selected, "matches" to matches.size.toString()),
                    )
                    countryPoolFallback = false
                    built = matches
                }
                countryPoolCache = built
                countryPoolCacheKey = countryKey
                built
            }
        }
    }

    /**
     * Pool candidates in uniformly random order, current excluded.
     * With [differentDataCenterFrom], candidates on the same
     * server host are excluded too, that host is the identifiable
     * data center; if that empties the pool, the pool minus
     * current stands. Random order is the only ordering; no
     * priority, no ranking.
     */
    /**
     * Pool membership at this moment, the same definition
     * selection uses: Automatic takes all, Favorites takes
     * starred, Country takes flagged configs and falls back
     * to the full list when none are flagged. A pinned
     * candidate is a member by definition, so the pin is
     * preserved across a pool change during connect.
     */
    private fun poolMember(candidate: ProxyCandidate): Boolean {
        val selected = selectedCountryCode
        // No config is a member of WARP-only, pin or exact
        // pick included: the entry alone serves.
        if (selected == WARP_CODE) return false
        val context = appContext
        if (context != null && SavedExits.pinned(context) == candidate.raw) return true
        if (context != null && SavedExits.exactPick(context) == candidate.raw) return true
        // Automatic membership is actual: the mixed list plus
        // manual configs standing now. A config from a removed
        // subscription or an unstarred Saved set is outside,
        // so a pool change to Automatic switches off it.
        if (selected == null) {
            return candidate.raw in candidatesRawSet() ||
                (context != null &&
                    Subscriptions.manualCandidates(context).any { it.raw == candidate.raw })
        }
        return when {
            selected == SAVED_CODE ->
                context != null && SavedExits.isStarred(context, candidate.raw)
            subIdOf(selected) != null -> context != null &&
                candidate.raw in Subscriptions.subRawSet(context, subIdOf(selected)!!)
            // A picked single rotates over Automatic; membership is
            // the automatic pool, manual configs included.
            oneIdOf(selected) != null ->
                candidate.raw in candidatesRawSet() ||
                    (context != null &&
                        Subscriptions.manualCandidates(context).any { it.raw == candidate.raw })
            else -> ProxyLink.countryCodeOf(candidate.name) == selected ||
                selected !in countryFlagsPresent
        }
    }

    private fun orderedCandidates(
        exclude: ProxyCandidate?,
        differentDataCenterFrom: ProxyCandidate? = null,
        strictDead: Boolean = false,
        exactRaw: String? = null,
        limit: Int = MAX_TESTED_CANDIDATES,
        excludeRaws: Set<String> = emptySet(),
    ): List<ProxyCandidate> {
        val pool = poolCandidates()
        // Audit H4: a pinned config is the connect candidate,
        // checked first like any other. Slice 3: a pin outside
        // the selected pool is still used, parsed from its
        // saved link, and narrated as outside the pool, never
        // silently ignored in favor of a random pool config.
        // Exact starred pick: sole checked candidate, at
        // connect from storage, live from the switch intent.
        // Dead exact fails honestly, no silent pool fallback.
        val exact = exactRaw ?: if (
            exclude == null &&
            (selectedCountryCode == SAVED_CODE ||
                oneIdOf(selectedCountryCode) != null ||
                subIdOf(selectedCountryCode) != null)
        ) {
            appContext?.let { SavedExits.exactPick(it) }
        } else {
            null
        }
        if (exact != null) {
            val pickedSingle = oneIdOf(selectedCountryCode) != null ||
                subIdOf(selectedCountryCode) != null
            val candidate = pool.firstOrNull { it.raw == exact }
                ?: ProxyLink.parseAll(exact).firstOrNull()
            if (candidate != null) {
                LivingLog.log(
                    "LIST", "exact picked config is the checked candidate",
                    mapOf("name" to candidate.name, "single" to pickedSingle.toString()),
                )
                return listOf(candidate)
            }
            LivingLog.log("LIST", "exact picked link unparseable, not falling back to pool")
            narrate(
                if (pickedSingle) "Picked config unreadable" else "Saved exit unreadable",
                StepKind.POOL, StepTone.WARN,
            )
            appContext?.let { SavedExits.setExactPick(it, null) }
            return emptyList()
        }
        if (exclude == null) {
            val pinnedRaw = appContext?.let { SavedExits.pinned(it) }
            if (pinnedRaw != null) {
                val pinned = pool.firstOrNull { it.raw == pinnedRaw }
                    ?: ProxyLink.parseAll(pinnedRaw).firstOrNull()
                if (pinned != null) {
                    val inPool = pool.any { it.raw == pinnedRaw }
                    LivingLog.log(
                        "LIST", "pinned config is the connect candidate",
                        mapOf("inPool" to inPool.toString()),
                    )
                    if (!inPool) {
                        narrate("Pinned exit outside pool, using it", StepKind.POOL, StepTone.WARN)
                    }
                    return listOf(pinned)
                }
                LivingLog.log("LIST", "pinned link unparseable, not falling back to pool")
                narrate("Pinned exit unreadable", StepKind.POOL, StepTone.WARN)
                return emptyList()
            }
        }
        // Uniform random sample of at most limit candidates in
        // one pass, reservoir sampling: no whole-pool distinct,
        // filter lists or shuffle when only one batch is ever
        // tested. Country-proven-outside configs never
        // re-enter a country batch, remembered-dead configs
        // are the last resort only, and a different data
        // center sample stands beside the base sample.
        // Recent served exits sit between live and dead:
        // a batch or spare refill draws fresh candidates
        // first and only falls back to a recent exit when
        // the pool holds nothing fresher, so successive
        // Next exit presses cannot cycle the same set while
        // a tiny pool still switches.
        val sampleLimit = limit.coerceAtLeast(1)
        val required = requiredCountry()
        val seen = HashSet<String>()
        val liveBase = ArrayList<ProxyCandidate>(sampleLimit)
        val liveOther = ArrayList<ProxyCandidate>(sampleLimit)
        val recentBase = ArrayList<ProxyCandidate>(sampleLimit)
        val recentOther = ArrayList<ProxyCandidate>(sampleLimit)
        val deadBase = ArrayList<ProxyCandidate>(sampleLimit)
        val deadOther = ArrayList<ProxyCandidate>(sampleLimit)
        var liveBaseCount = 0
        var liveOtherCount = 0
        var recentBaseCount = 0
        var recentOtherCount = 0
        var deadBaseCount = 0
        var deadOtherCount = 0
        val recentRaws = synchronized(spareLock) { recentExits.raws() }
        val random = java.util.concurrent.ThreadLocalRandom.current()
        fun offer(
            reservoir: ArrayList<ProxyCandidate>,
            offeredBefore: Int,
            candidate: ProxyCandidate,
        ) {
            if (reservoir.size < sampleLimit) {
                reservoir.add(candidate)
            } else {
                val slot = random.nextInt(offeredBefore + 1)
                if (slot < sampleLimit) reservoir[slot] = candidate
            }
        }
        for (candidate in pool) {
            if (candidate.raw == exclude?.raw) continue
            // Tried candidates leave before tier choice, not
            // after sampling: filtering a sampled top tier
            // afterwards emptied the batch while untried
            // recent or dead tiers still stood.
            if (candidate.raw in excludeRaws) continue
            if (!seen.add(candidate.raw)) continue
            if (required != null) {
                val known = provenCountryKnown(candidate.raw)
                if (known != null && !known.equals(required, ignoreCase = true)) continue
            }
            val otherDc = differentDataCenterFrom == null ||
                !sameDataCenter(candidate, differentDataCenterFrom)
            if (isDeadRemembered(candidate.raw)) {
                offer(deadBase, deadBaseCount, candidate)
                deadBaseCount++
                if (otherDc) {
                    offer(deadOther, deadOtherCount, candidate)
                    deadOtherCount++
                }
            } else if (candidate.raw in recentRaws) {
                offer(recentBase, recentBaseCount, candidate)
                recentBaseCount++
                if (otherDc) {
                    offer(recentOther, recentOtherCount, candidate)
                    recentOtherCount++
                }
            } else {
                offer(liveBase, liveBaseCount, candidate)
                liveBaseCount++
                if (otherDc) {
                    offer(liveOther, liveOtherCount, candidate)
                    liveOtherCount++
                }
            }
        }
        // Tier order, freshest first. With a different data
        // center asked, a recent exit on another host beats
        // a fresh config on the current host: the press
        // asked to leave this data center. Without it, any
        // fresh config beats any recent one.
        if (differentDataCenterFrom != null) {
            when {
                liveOtherCount > 0 -> return liveOther.shuffled()
                recentOtherCount > 0 -> return recentOther.shuffled()
                liveBaseCount > 0 -> {
                    LivingLog.log("LIST", "pool holds no other data center, checking pool minus current")
                    return liveBase.shuffled()
                }
                recentBaseCount > 0 -> return recentBase.shuffled()
                strictDead -> return emptyList()
                deadOtherCount > 0 -> return deadOther.shuffled()
                else -> return deadBase.shuffled()
            }
        }
        return when {
            liveBaseCount > 0 -> liveBase.shuffled()
            recentBaseCount > 0 -> recentBase.shuffled()
            strictDead -> emptyList()
            else -> {
                if (deadBaseCount > 0) {
                    LivingLog.log(
                        "LIST", "pool holds only remembered-dead configs, checking them as last resort",
                        mapOf("pool" to deadBaseCount.toString()),
                    )
                }
                deadBase.shuffled()
            }
        }
    }

    /** Batches of checked selections in flight, for shutdown/handover cancel (audit H1). */
    private val checkBatches = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Spare fill batches, cancelled before a switch batch (slice 3). */
    private val spareBatches = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Batches we cancelled ourselves. A cancelled measurement
     * returns no reply, and that no-reply must never enter
     * dead-candidate memory as a candidate failure.
     */
    private val cancelledBatches = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // Verbose diagnostics: every candidate batch logs its start
    // and end with the short batch id and its counts, and every
    // cancel names its reason and caller, so a batch killed by
    // a switch, a handover or shutdown is never mistaken for a
    // batch of dead candidates. Logging only.
    private fun logBatchStart(kind: String, batch: String, counts: Map<String, String>) {
        LivingLog.log(
            "CHAIN", "candidate batch start",
            mapOf(
                "kind" to kind, "batch" to batch.take(8),
                "callerFn" to LivingLog.callerName(1),
                "checkBatches" to checkBatches.size.toString(),
                "spareBatches" to spareBatches.size.toString(),
                "probeGateFree" to probeGate.availablePermits().toString(),
                "probeGateWaiting" to probeGate.queueLength.toString(),
                "spareAges" to spareAgesField(),
            ) + counts + stateFields(),
        )
    }

    private fun logBatchEnd(kind: String, batch: String, counts: Map<String, String>) {
        LivingLog.log(
            "CHAIN", "candidate batch end",
            mapOf(
                "kind" to kind, "batch" to batch.take(8),
                "cancelled" to (batch in cancelledBatches).toString(),
                "checkBatches" to checkBatches.size.toString(),
                "spareBatches" to spareBatches.size.toString(),
                "probeGateFree" to probeGate.availablePermits().toString(),
                "probeGateWaiting" to probeGate.queueLength.toString(),
                "spareAges" to spareAgesField(),
            ) + counts + stateFields(),
        )
    }

    private fun cancelBatch(batch: String, reason: String) {
        LivingLog.log(
            "CHAIN", "candidate batch cancel",
            mapOf(
                "batch" to batch.take(8), "reason" to reason,
                "callerFn" to LivingLog.callerName(1),
                "checkBatches" to checkBatches.size.toString(),
                "spareBatches" to spareBatches.size.toString(),
            ) + stateFields(),
        )
        // Synchronous on the caller's worker thread, named
        // adaptation: PattNG spawns a thread because its
        // cancel() is often called on a service main thread;
        // every Engine caller is already a worker, and a
        // fire-forget cancel left measures in flight beside
        // the serving session that started next.
        try {
            CoreManager.cancelCandidateDelays(batch, reason)
        } catch (e: Throwable) {
            LivingLog.log(
                "CHAIN", "candidate batch cancel threw",
                mapOf(
                    "batch" to batch.take(8), "reason" to reason,
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                ),
            )
        }
    }

    /**
     * Cancel a batch PattNG's way and wait bounded for its
     * workers to actually end, before permits release or
     * serving starts: no candidate measure may still be in
     * flight beside a live serving session. The bound is
     * Mullvad's ping timeout; a worker past it is logged
     * plainly and the caller proceeds, because the native
     * cancel already ended the batch in the core and only a
     * wedged thread lingers, capped by the core's own measure
     * permits in CoreManager.
     */
    private fun cancelAndAwaitBatch(
        batch: String,
        executor: java.util.concurrent.ExecutorService,
        reason: String,
        awaitMs: Long = PING_TIMEOUT_MS,
    ) {
        cancelledBatches.add(batch)
        cancelBatch(batch, reason)
        executor.shutdownNow()
        val drained = if (awaitMs <= 0L) {
            executor.isTerminated
        } else {
            try {
                executor.awaitTermination(awaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
        if (!drained) {
            LivingLog.log(
                "CHAIN", "candidate batch workers still in flight past cancel bound",
                mapOf("batch" to batch.take(8), "reason" to reason),
            )
        }
    }

    /**
     * The one global probe budget gate (slice 2). Every
     * probe through the entry takes permits from this single
     * semaphore before it runs: a checked batch or spare
     * fill takes up to 15 and sizes its pool to the permits
     * it actually got, one permit always reserved for the
     * watcher ping and exit proof; watcher ping, exit proof,
     * entry witnesses and cleanness take 1 each. Total
     * concurrent probing therefore never exceeds PattNG's
     * real ping concurrency (16), whatever mix of actors is
     * awake, and the watcher is never starved by a batch.
     * Low actors (cleanness, proof retry, watcher ping) only
     * try the gate and yield when it is full; a checked batch
     * first cancels spare probing and awaits it bounded
     * (cancelSpareProbes), then takes what is free, waiting
     * bounded for at least one permit. Named adaptation:
     * PattNG bounds its list test at its concurrency setting
     * and has no background actors beside live traffic; the
     * shared permit pool with its reserve is how its 16
     * stays honest with WayOut's actors added.
     * User Next exit is the one named exception to the
     * busy-traffic yield: the press itself is the order, so
     * its batch takes the gate at once (spares cancelled
     * and awaited, cleanness and proof yielding) instead of
     * waiting for traffic to quiet.
     */
    private val probeGate = java.util.concurrent.Semaphore(REAL_PING_CONCURRENCY, true)

    // Verbose diagnostics: every gate acquire and release logs
    // permits available and waiting before and after, with the
    // purpose that asked, so a probe starved by a batch (or a
    // batch starved by background probes) reads directly off
    // the log. Logging only; the semaphore calls are unchanged.
    private fun probeGateFields(purpose: String): Map<String, String> = mapOf(
        "purpose" to purpose,
        "probeGateFree" to probeGate.availablePermits().toString(),
        "probeGateWaiting" to probeGate.queueLength.toString(),
        "phase" to phase.name,
        "gen" to sessionGen.get().toString(),
        "epoch" to ownershipEpoch.get().toString(),
    )

    // Gate logging is failure-only: acquire and release run on
    // the watcher ping and every batch round, and a map, a
    // stack walk and a file line per permit is hot-path
    // allocation for no decision. A refused or waited acquire
    // still logs with the gate state, which is the line that
    // explains a yielded probe.
    private fun tryProbePermits(
        count: Int,
        purpose: String = "unspecified",
        quiet: Boolean = false,
    ): Boolean {
        val got = probeGate.tryAcquire(count)
        if (!got && !quiet) {
            LivingLog.log(
                "PROBE", "probe gate acquire refused",
                probeGateFields(purpose) + mapOf(
                    "requested" to count.toString(),
                    "callerFn" to LivingLog.callerName(1),
                ),
            )
        }
        return got
    }

    /** Bounded-wait gate acquire; only a refusal or a real wait logs. */
    private fun acquireProbePermitsTimed(
        count: Int, timeoutMs: Long, purpose: String,
    ): Boolean {
        val waitStart = nowMs()
        val got = try {
            probeGate.tryAcquire(count, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        val waited = nowMs() - waitStart
        if (!got || waited >= CONNECTIVITY_CHECK_INTERVAL_MS) {
            LivingLog.log(
                "PROBE", "probe gate acquire timed",
                probeGateFields(purpose) + mapOf(
                    "requested" to count.toString(), "acquired" to got.toString(),
                    "timeoutMs" to timeoutMs.toString(),
                    "waitMs" to waited.toString(),
                    "interrupted" to Thread.currentThread().isInterrupted.toString(),
                    "callerFn" to LivingLog.callerName(1),
                ),
            )
        }
        return got
    }

    private fun releaseProbePermits(count: Int, purpose: String = "unspecified") {
        if (count <= 0) return
        probeGate.release(count)
    }

    /**
     * Permits for one checked batch: everything free up to
     * 15, one permit always reserved for the watcher ping and
     * exit proof so a batch can never starve the watcher that
     * judges the chain, named adaptation inside PattNG's 16.
     * At least one waited for bounded by Mullvad's ping
     * timeout. Zero when the gate stayed full past the
     * bound; the caller then does not scan at all.
     */
    private fun acquireBatchPermits(waitMs: Long = PING_TIMEOUT_MS): Int {
        val free = (probeGate.availablePermits() - 1).coerceIn(0, REAL_PING_CONCURRENCY - 1)
        if (free > 0 && probeGate.tryAcquire(free)) {
            LivingLog.log(
                "PROBE", "probe gate batch acquire",
                probeGateFields("checked batch") + mapOf(
                    "requested" to free.toString(), "acquired" to "true",
                    "held" to free.toString(), "waitMs" to "0",
                ),
            )
            return free
        }
        val waitStart = nowMs()
        val got = if (waitMs <= 0L) {
            false
        } else {
            try {
                probeGate.tryAcquire(1, waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
        if (!got) {
            LivingLog.log(
                "CHAIN", "probe gate full past bound, checked batch not started",
                probeGateFields("checked batch") + mapOf(
                    "waitMs" to (nowMs() - waitStart).toString(),
                ),
            )
            return 0
        }
        // Top up with whatever else freed while waiting.
        var held = 1
        val more = (probeGate.availablePermits() - 1).coerceIn(0, REAL_PING_CONCURRENCY - 1 - held)
        if (more > 0 && probeGate.tryAcquire(more)) held += more
        LivingLog.log(
            "PROBE", "probe gate batch acquire after wait",
            probeGateFields("checked batch") + mapOf(
                "held" to held.toString(),
                "waitMs" to (nowMs() - waitStart).toString(),
            ),
        )
        return held
    }

    /**
     * Global probe budget seam (slice 3): spare probing yields
     * the entry to a switch or stall batch. Its batch is
     * cancelled PattNG's way and awaited bounded before the
     * switch batch starts, so fill concurrency never stacks
     * on top of the checked batch.
     */
    private fun cancelSpareProbes(
        await: Boolean = false,
        reason: String = "unspecified",
        awaitMs: Long = PING_TIMEOUT_MS,
    ) {
        LivingLog.log(
            "POOL", "cancelling spare probes",
            mapOf(
                "reason" to reason, "callerFn" to LivingLog.callerName(1),
                "await" to await.toString(),
                "spareBatches" to spareBatches.size.toString(),
                "batches" to spareBatches.joinToString(",") { it.take(8) },
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        for (batch in spareBatches) {
            cancelledBatches.add(batch)
            cancelBatch(batch, "spare probes cancelled: $reason")
        }
        if (!await) return
        // Global probe budget: a switch batch starts only
        // after spare probing has actually stopped, not
        // merely been asked to. The wait is bounded by
        // Mullvad's ping timeout, the same bound the fill
        // itself awaits its workers; past it the switch
        // proceeds logged, because the cancel already ended
        // the batch in the core and only a thread lingers.
        val deadline = nowMs() + awaitMs.coerceAtLeast(0L)
        while (spareBatches.isNotEmpty() && nowMs() < deadline) {
            try {
                Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS / 10)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        if (spareBatches.isNotEmpty()) {
            LivingLog.log(
                "POOL", "spare probes still in flight past cancel bound, switch proceeding",
                mapOf("batches" to spareBatches.size.toString()),
            )
        }
    }

    /**
     * Dead-candidate memory (slice 3): a config that just
     * failed a real delay test is not retested by refill or
     * the next switch for one memory interval, Mullvad-scale
     * backoff from a copied value.
     * Expiry is lazy, checked at read.
     */
    private val deadCandidates = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun rememberDead(raw: String) {
        deadCandidates[raw] = nowMs()
    }

    private fun isDeadRemembered(raw: String): Boolean {
        val at = deadCandidates[raw] ?: return false
        if (nowMs() - at > SPARE_REPROBE_MS) {
            deadCandidates.remove(raw)
            return false
        }
        return true
    }

    /**
     * Data-center identity (slice 3): the normalized server
     * host is the only pre-proof identity the source data
     * carries. Named limit: two hosts in one data center read
     * as different, and one hostname fronting several data
     * centers reads as one; the exit IP that would settle it
     * exists only after a config serves.
     */
    private fun dataCenterKey(candidate: ProxyCandidate): String =
        candidate.server.lowercase().trimEnd('.')

    private fun sameDataCenter(a: ProxyCandidate, b: ProxyCandidate): Boolean =
        a.server.trimEnd('.').equals(b.server.trimEnd('.'), ignoreCase = true)

    private fun cancelAllBatches(reason: String = "unspecified") {
        LivingLog.log(
            "CHAIN", "cancelling all candidate batches",
            mapOf(
                "reason" to reason, "callerFn" to LivingLog.callerName(1),
                "checkBatches" to checkBatches.size.toString(),
                "batches" to checkBatches.joinToString(",") { it.take(8) },
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        for (batch in checkBatches) {
            cancelledBatches.add(batch)
            cancelBatch(batch, "all batches cancelled: $reason")
        }
    }

    /**
     * No candidate measure in flight beside a serving start
     * (finding 5): spare and checked batches are cancelled
     * and awaited inside one ping-delay bound before serving
     * starts. The native cancel ends the batch in the core;
     * a thread past the bound is logged and serving proceeds.
     */
    private fun cancelInFlightProbesBeforeServing(reason: String) {
        if (spareBatches.isEmpty() && checkBatches.isEmpty()) return
        val deadline = nowMs() + PING_DELAY_MS
        cancelSpareProbes(await = false, reason = reason)
        for (batch in checkBatches) {
            if (batch !in spareBatches) {
                cancelledBatches.add(batch)
                cancelBatch(batch, "probes cancelled before serving: $reason")
            }
        }
        while ((spareBatches.isNotEmpty() || checkBatches.isNotEmpty()) &&
            nowMs() < deadline
        ) {
            try {
                Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS / 10)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        if (spareBatches.isNotEmpty() || checkBatches.isNotEmpty()) {
            LivingLog.log(
                "CHAIN", "probe batches still in flight past cancel bound before serving",
                mapOf("reason" to reason),
            )
        }
    }

    /** Dead memory clears when the ground changes: session, network, entry. */
    private fun clearDeadMemory(reason: String) {
        if (deadCandidates.isNotEmpty()) {
            LivingLog.log(
                "POOL", "dead-candidate memory cleared",
                mapOf("reason" to reason, "count" to deadCandidates.size.toString()),
            )
            deadCandidates.clear()
        }
    }

    /** A config proven answering, with its measured delay. Ping is published only after serving starts (audit low). */
    private data class Picked(
        val candidate: ProxyCandidate,
        val delayMs: Long,
        // Exit country proven through the candidate chain
        // before serving, when a country pool required it.
        val provenCountry: String? = null,
    )

    /**
     * Chosen country a candidate must prove before serving.
     * Automatic, Saved, subscription and picked-single pools
     * require none; only a two-letter country code does, so a
     * SUB:<id> or ONE:<id> code can never enter the proof gate.
     */
    private fun requiredCountry(): String? =
        if (isWarpOnly()) {
            null
        } else {
            selectedCountryCode?.takeIf { isCountryCode(it) }
        }

    // Proven exit country per config raw with its proof time,
    // learned at candidate and serving proof. A config proven
    // outside the chosen country is skipped by later country
    // batches instead of being traced again, and a fresh proof
    // inside the chosen country skips the trace, the serving
    // proof backstop still judges. Entries expire after one
    // spare interval, SPARE_REPROBE_MS: an exit can move, and
    // a country verdict never stands forever. Automatic never
    // reads this. Bounded, oldest ground purged first.
    private val provenCountryByRaw =
        java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    private fun provenCountryKnown(raw: String): String? {
        val entry = provenCountryByRaw[raw] ?: return null
        if (nowMs() - entry.second > SPARE_REPROBE_MS) {
            provenCountryByRaw.remove(raw, entry)
            return null
        }
        return entry.first
    }

    private fun rememberProvenCountry(raw: String, country: String) {
        if (country.isEmpty()) return
        if (provenCountryByRaw.size >= 1024) {
            val now = nowMs()
            provenCountryByRaw.entries.removeIf { now - it.value.second > SPARE_REPROBE_MS }
            if (provenCountryByRaw.size >= 1024) provenCountryByRaw.clear()
        }
        provenCountryByRaw[raw] = country to nowMs()
    }

    /**
     * Country proof gate for one answering candidate: trace
     * loc through the candidate chain (CoreManager
     * .proveCandidateExit, PattNG openExit) must equal the
     * chosen country. Mismatch and unlanded trace both
     * reject, logged with name, required and proven; the
     * batch continues. A pinned candidate is exempt: the
     * pin is the user's explicit config order, and the
     * serving proof narration still names a mismatch.
     * Returns the proven country, null on reject, and
     * gateBusy when the exit gate never let this candidate
     * be judged: batch delay -4, tested and proved by its
     * delay answer, never a country rejection.
     */
    private data class CountryProof(val country: String?, val gateBusy: Boolean = false)

    private fun proveCountry(
        candidate: ProxyCandidate,
        required: String,
        timeoutMs: Int,
        road: String,
    ): CountryProof {
        val pinnedRaw = appContext?.let { SavedExits.pinned(it) }
        if (pinnedRaw == candidate.raw) {
            LivingLog.log(
                "POOL", "country proof skipped, pinned config is the user order",
                mapOf("name" to candidate.name, "requiredCountry" to required, "road" to road),
            )
            return CountryProof(required)
        }
        val known = provenCountryKnown(candidate.raw)
        if (known != null && known.equals(required, ignoreCase = true)) {
            LivingLog.log(
                "POOL", "candidate country proven recently, trace skipped",
                mapOf(
                    "name" to candidate.name, "requiredCountry" to required,
                    "provenCountry" to known, "road" to road,
                ),
            )
            return CountryProof(known)
        }
        if (known != null) {
            LivingLog.log(
                "POOL", "candidate country mismatch, known proven country, rejected",
                mapOf(
                    "name" to candidate.name, "requiredCountry" to required,
                    "provenCountry" to known, "road" to road,
                ),
            )
            return CountryProof(null)
        }
        val detailed = try {
            CoreManager.proveCandidateExitDetailed(candidate, timeoutMs)
        } catch (e: Throwable) {
            LivingLog.log(
                "POOL", "candidate country proof threw, rejected",
                mapOf(
                    "name" to candidate.name, "requiredCountry" to required,
                    "road" to road,
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                ),
            )
            CoreManager.CandidateExitProof(null)
        }
        if (detailed.gateBusy) {
            LivingLog.log(
                "POOL", "candidate country proof gate busy, not judged, not rejected",
                mapOf(
                    "name" to candidate.name, "requiredCountry" to required,
                    "road" to road,
                ),
            )
            return CountryProof(null, gateBusy = true)
        }
        val proof = detailed.proof
        if (proof == null || proof.country.isEmpty()) {
            LivingLog.log(
                "POOL", "candidate country unproven, trace did not land, rejected",
                mapOf(
                    "name" to candidate.name, "requiredCountry" to required,
                    "road" to road, "timeoutMs" to timeoutMs.toString(),
                ),
            )
            return CountryProof(null)
        }
        rememberProvenCountry(candidate.raw, proof.country)
        if (!proof.country.equals(required, ignoreCase = true)) {
            LivingLog.log(
                "POOL", "candidate country mismatch, rejected, batch continues",
                mapOf(
                    "name" to candidate.name, "requiredCountry" to required,
                    "provenCountry" to proof.country, "ip" to redactedIp(proof.ip),
                    "road" to road,
                ),
            )
            if (road == "checked-selection") {
                narrate(
                    "Exit is in ${proof.country}, not $required, checking next",
                    StepKind.POOL, StepTone.WARN,
                )
            }
            return CountryProof(null)
        }
        LivingLog.log(
            "POOL", "candidate country proven before serving",
            mapOf(
                "name" to candidate.name, "requiredCountry" to required,
                "provenCountry" to proof.country, "ip" to redactedIp(proof.ip),
                "road" to road,
            ),
        )
        return CountryProof(proof.country)
    }

    /**
     * Checked-first selection, PattNG's real ping batch copied:
     * RealPingWorkerService runs every guid on a fixed thread pool
     * at SettingsManager.getRealPingConcurrency (default 16,
     * clamped 1..128), each measurement named by one batch UUID so
     * cancel ends the batch and no other. Chained configs are
     * measured behind the live Aether session by the native batch
     * measurement (CoreManager.measureCandidateDelay); the limiter
     * serializes only custom profiles, ours are share links, so
     * nothing serializes here.
     *
     * Adaptations, named: PattNG tests the whole list for display.
     * Here the first answering config wins and is served at once;
     * the batch is cancelled PattNG's way and queued candidates
     * never start. Scan budget (audit H3): at most
     * MAX_TESTED_CANDIDATES tested, three PattNG-concurrency
     * rounds of 16, inside BATCH_DEADLINE_MS, three PattNG
     * AetherDelayTester test budgets of 12 s. No proven source
     * caps a first-answer scan; these multiples of copied values
     * are the named adaptation, so a dead entry or dead pool can
     * never saturate the entry with a whole-pool scan, and failed
     * watcher cycles back off on Mullvad's establish timeouts
     * before scanning again.
     */
    /**
     * Scan budget for one selection act: one connect, one
     * switch, one stall verdict. Tested count and network-up
     * time accumulate across every pickChecked call inside
     * that act, across proof-failed attempts and network
     * flaps, so five attempts can never scan five budgets.
     * 48 tested, 36 s total, the audit H3 multiples of
     * PattNG values named at pickChecked.
     */
    // Owed entry restart flip authorization: set only when
    // a switch ghost condemnation stands, cleared on drain,
    // network ground change and session change. Plain owed
    // restarts never set it.
    private val entryRestartForgetGateway =
        java.util.concurrent.atomic.AtomicBoolean(false)

    private class ScanBudget {
        var tested = 0
        var upTimeMs = 0L
        fun spent(): Boolean = tested >= MAX_TESTED_CANDIDATES || upTimeMs >= BATCH_DEADLINE_MS
    }

    /**
     * Entry up before any checked batch, and after every
     * offline spell or connect-time handover: the offline
     * pause stops Aether, so return must restart it before
     * candidates are measured behind it, in TESTING exactly
     * as while connected. A handover folded into connect
     * restarts it on the new network here. False when the
     * entry could not start; the caller waits if offline,
     * fails honestly if the network is up.
     */
    private fun ensureEntryUp(
        gen: Int,
        context: Context,
        awaitMs: Long = 30_000L,
    ): Boolean {
        if (!sessionAlive(gen)) return false
        if (entryRunning() && !handoverDuringConnect.get()) {
            // Process alive is not readiness: Aether reconnects
            // internally with its SOCKS listener down, and a
            // batch dialed into that gap hung 16 workers and
            // burned the scan budget on refusals (device log
            // 2026-12-12). PattNG awaitListening gate, 30 s
            // warm-up round.
            if (awaitMs > 0L && runCatching {
                    AetherSupervisor.awaitListening(minOf(30_000L, awaitMs))
                }.getOrDefault(false)
            ) return true
            if (awaitMs <= 0L) return false
            if (!sessionAlive(gen) || networkDown) return false
            LivingLog.log("ENTRY", "aether process alive but socks not listening, restarting entry")
        }
        val handover = handoverDuringConnect.get()
        handoverDuringConnect.set(false)
        clearDeadMemory(if (handover) "handover during connect" else "entry restart")
        noteNetworkKey(context)
        LivingLog.log(
            "ENTRY", "restarting entry before checked selection",
            mapOf("handover" to handover.toString()),
        )
        val started = startEntryOwned(gen, context, "entry restart before checked selection")
        if (!sessionAlive(gen)) {
            finishPrepareCleanup(gen)
            return false
        }
        if (started) entryPausedOffline = false
        return started
    }

    /**
     * Distinct eligible pool one checked batch draws from,
     * mirroring orderedCandidates: a sole exact or pinned
     * pick is a pool of one, country-proven-outside configs
     * never enter, remembered dead enter only when nothing
     * live stands, and a different-data-center batch draws
     * from the other-host subset when one exists.
     */
    private fun eligiblePickPoolSize(
        exclude: ProxyCandidate?,
        differentDataCenterFrom: ProxyCandidate?,
        excludeRaws: Set<String>,
        exactRaw: String?,
        required: String?,
    ): Int {
        if (exactRaw != null) return 1
        if (exclude == null) {
            val context = appContext
            if (context != null && SavedExits.pinned(context) != null) return 1
            if (context != null &&
                (selectedCountryCode == SAVED_CODE ||
                    oneIdOf(selectedCountryCode) != null ||
                    subIdOf(selectedCountryCode) != null) &&
                SavedExits.exactPick(context) != null
            ) return 1
        }
        val seen = HashSet<String>()
        var live = 0
        var liveOther = 0
        var dead = 0
        var deadOther = 0
        for (candidate in poolCandidates()) {
            if (candidate.raw == exclude?.raw) continue
            if (candidate.raw in excludeRaws) continue
            if (!seen.add(candidate.raw)) continue
            if (required != null) {
                val known = provenCountryKnown(candidate.raw)
                if (known != null && !known.equals(required, ignoreCase = true)) continue
            }
            val otherDc = differentDataCenterFrom == null ||
                !sameDataCenter(candidate, differentDataCenterFrom)
            if (isDeadRemembered(candidate.raw)) {
                dead++
                if (otherDc) deadOther++
            } else {
                live++
                if (otherDc) liveOther++
            }
        }
        return when {
            live > 0 && differentDataCenterFrom != null && liveOther > 0 -> liveOther
            live > 0 -> live
            differentDataCenterFrom != null && deadOther > 0 -> deadOther
            else -> dead
        }
    }

    /**
     * Checked selection contract. Draws distinct candidates from the
     * selected pool in founded order, measures each behind the live
     * Aether entry with PattNG real delay, country-proves when a
     * country is required, and returns the first candidate that proved,
     * or null when the scan budget (tested count and up-time, shared by
     * the caller across one incident) is spent or the session died.
     * Never probes beside a live serving session. Batch evidence is
     * published for the ghost classifier exactly as gathered: distinct
     * tested, proved (country rejections count as proved traffic),
     * cancelled or not. A zero-proved round is suspicion about the
     * entry road first, never by itself a verdict on the pool.
     */
    private fun pickChecked(
        gen: Int,
        exclude: ProxyCandidate?,
        differentDataCenterFrom: ProxyCandidate? = null,
        excludeRaws: Set<String> = emptySet(),
        budget: ScanBudget = ScanBudget(),
        exactRaw: String? = null,
        // Teardown switches run at the spare-fill width, 8.
        // Every checked batch, connect included, runs the
        // evidence gate below: replacements beyond the first
        // window submit only after the entry proves it
        // carries candidate traffic. The 2026-12-16 connect
        // log fed 48 candidates at width 15 into a tunnel
        // whose edge stopped answering about 15 s in.
        widthCap: Int = REAL_PING_CONCURRENCY - 1,
        evidenceGate: Boolean = true,
        // Next exit only: the winner is uniform random among
        // the candidates that prove inside a short collect
        // window after the first proof, instead of the
        // fastest answerer every time. No extra probes are
        // launched for it: submissions stop at the first
        // proof and only already in-flight measures can add
        // a proven candidate. Connect and stall recovery
        // keep first-answering speed.
        randomizeWinner: Boolean = false,
    ): Picked? {
        // Never probe beside a live serving session, for every
        // pool: PattNG AetherDelayTester leaves profiles
        // untested beside the live session (Route.SKIP), and
        // candidate measures beside the serving controller
        // killed its pipe on device (2026-12-12 log). The
        // guard is unconditional, TUN up or not: a switch with
        // no spare ready tears serving down first and only
        // then batches, never a fallback batch beside serving.
        // Evidence resets before the phase: a budget-spent,
        // gate-busy or empty-pool pick leaves no shape
        // behind for a later switch to classify.
        lastPickEvidence = BatchEvidence.empty("pick")
        if (isWarpOnly()) {
            LivingLog.log("POOL", "checked selection refused, warp only")
            return null
        }
        if (servingRunning()) {
            LivingLog.log(
                "POOL", "checked selection beside live serving refused, ready spares only",
                mapOf(
                    "pool" to (selectedCountryCode ?: "automatic"),
                    "spares" to spareCount().toString(),
                    "exact" to (exactRaw != null).toString(),
                ) + stateFields(),
            )
            return null
        }
        // Total scan budget segment (finding 4): spare cancel
        // wait, entry listening wait, permit wait, batch,
        // country proof, witness and cancel await all spend
        // the one 36 s network-up budget. Offline waiting is
        // the only time outside it.
        var effectiveWidthCap = widthCap
        // One entry-death resume per pick: the dead segment's
        // tested count and time are both refunded, so the
        // resumed narrower batch behind the recovered carrier
        // actually runs. A second death in the same pick is
        // not refunded again; it reports zero-answer so the
        // caller rescans the gateway and flips carrier
        // instead of failing beside a validated tunnel with
        // nothing tested behind it (2026-12-16 log: count
        // refunded, 34.47 s of the 36 s budget kept, entry
        // recovered on h3, zero candidates tested, FAILED).
        var entryDeathResumeGranted = false
        var entryDeathResumePending = false
        var segmentStartMs = nowMs()
        fun budgetElapsedMs(): Long = budget.upTimeMs + (nowMs() - segmentStartMs)
        fun budgetRemainingMs(): Long = BATCH_DEADLINE_MS - budgetElapsedMs()
        fun commitBudgetSegment() {
            budget.upTimeMs += nowMs() - segmentStartMs
            segmentStartMs = nowMs()
        }
        // Global probe budget: spare probing is cancelled and
        // awaited before this batch, so fill concurrency never
        // stacks on the checked batch.
        if (spareBatches.isNotEmpty()) {
            cancelSpareProbes(
                await = true, reason = "checked selection batch starting",
                awaitMs = budgetRemainingMs().coerceIn(0L, PING_TIMEOUT_MS),
            )
        }
        while (true) {
            if (!waitForNetwork(gen)) return null
            segmentStartMs = nowMs()
            val context = appContext ?: return null
            if (budgetRemainingMs() <= 0L) {
                commitBudgetSegment()
                LivingLog.log("CHAIN", "checked selection scan budget spent before batch")
                return null
            }
            if (!ensureEntryUp(gen, context, budgetRemainingMs())) {
                if (!sessionAlive(gen)) return null
                if (networkDown) {
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    continue
                }
                LivingLog.log("CHAIN", "checked selection cannot run, entry down")
                commitBudgetSegment()
                return null
            }
            if (budgetRemainingMs() <= 0L) {
                commitBudgetSegment()
                LivingLog.log("CHAIN", "checked selection scan budget spent in entry wait")
                return null
            }
            if (servingRunning()) {
                LivingLog.log(
                    "POOL", "checked selection beside live serving refused after entry check",
                    mapOf("spares" to spareCount().toString()) + stateFields(),
                )
                return null
            }
            val required = requiredCountry()
            if (budget.spent()) {
                LivingLog.log(
                    "CHAIN", "checked selection scan budget spent for this switch",
                    mapOf("tested" to budget.tested.toString(), "upTimeMs" to budget.upTimeMs.toString()),
                )
                return null
            }
            val ordered = orderedCandidates(
                exclude, differentDataCenterFrom, exactRaw = exactRaw,
                limit = MAX_TESTED_CANDIDATES - budget.tested,
                excludeRaws = excludeRaws,
            ).filter { it.raw !in excludeRaws }
                .take(MAX_TESTED_CANDIDATES - budget.tested)
            if (ordered.isEmpty()) {
                commitBudgetSegment()
                return null
            }
            // Global probe gate: the batch pool is sized to the
            // permits actually held, at most 15 with one permit
            // reserved for the watcher ping and exit proof, so
            // batch plus every background probe stays inside
            // PattNG's 16. No permit past the bounded wait
            // means no scan this round.
            var permits = acquireBatchPermits(
                budgetRemainingMs().coerceIn(0L, PING_TIMEOUT_MS),
            )
            if (permits == 0) {
                // Gate busy is not no-answering: the caller
                // narrates busy and no candidate is branded.
                lastPickEvidence = BatchEvidence(
                    kind = "pick", capture = captureSpawn(gen),
                    poolSize = eligiblePickPoolSize(
                        exclude, differentDataCenterFrom, excludeRaws, exactRaw, required,
                    ),
                    soleExact = exactRaw != null,
                    gateBusy = true,
                )
                commitBudgetSegment()
                return null
            }
            // Entry quality gate: Aether's exitloc road past
            // PattNG's 1 s tcping budget (RealPingWorkerService
            // socketConnectTime 1000) is a seconds-class road;
            // 15 concurrent handshakes through it pile up and
            // every one times out (2026-12-13 log, 2400 ms).
            // A missing exitloc (entryRttMs -1) is a poor road
            // too, not a fast one: the probe that prints it
            // never landed, and the 2026-12-16 connect batch
            // ran width 15 on exactly that missing evidence
            // until the edge stopped answering. Batch width
            // drops to the spare-fill shape, need times two,
            // named adaptation from copied values. Excess
            // permits return to the gate.
            val entryRttMs = AetherSupervisor.entryRttMs()
            val widthLimit = if (entryRttMs < 0L || entryRttMs > ENTRY_POOR_ROAD_MS) {
                minOf(effectiveWidthCap, SPARE_TARGET * 2)
            } else {
                effectiveWidthCap
            }
            if (permits > widthLimit) {
                releaseProbePermits(permits - widthLimit, "checked batch width cap")
                permits = widthLimit
                LivingLog.log(
                    "CHAIN", "checked batch width capped",
                    mapOf(
                        "entryRttMs" to entryRttMs.toString(),
                        "permits" to permits.toString(),
                        "evidenceGate" to evidenceGate.toString(),
                    ),
                )
            }
            entryDeathResumePending = false
            val batch = UUID.randomUUID().toString()
            checkBatches.add(batch)
            logBatchStart(
                "checked-selection", batch,
                mapOf(
                    "candidates" to ordered.size.toString(),
                    "permits" to permits.toString(),
                    "entryRttMs" to entryRttMs.toString(),
                    "budgetTested" to budget.tested.toString(),
                    "budgetUpTimeMs" to budget.upTimeMs.toString(),
                    "exclude" to (exclude?.name ?: "none"),
                    "differentDataCenter" to (differentDataCenterFrom != null).toString(),
                    "excludedCount" to excludeRaws.size.toString(),
                    "requiredCountry" to (required ?: "none"),
                ),
            )
            val pool = Executors.newFixedThreadPool(permits)
            val completion =
                ExecutorCompletionService<Triple<ProxyCandidate, Long, String?>>(pool)
            val startedAt = nowMs()
            // Bound before the batch runs: combination,
            // network, epoch and spawn this segment judges.
            val segmentCapture = captureSpawn(gen)
            val segmentPoolSize = eligiblePickPoolSize(
                exclude, differentDataCenterFrom, excludeRaws, exactRaw, required,
            )
            val segmentSoleExact = exactRaw != null || segmentPoolSize == 1
            var submitted = 0
            var notTestedRefunded = 0
            var tested = 0
            var completed = 0
            var countryRejected = 0
            val testedRaws = HashSet<String>()
            val provedRaws = HashSet<String>()
            var condemnedStanding = false
            var rxProofNoted = false
            var networkLost = false
            var entryLost = false
            var entryDeathCancelAwaitMs: Long? = null
            // Evidence gate (every checked batch): replacements
            // beyond the first window submit only once a
            // candidate proves the entry carries traffic, by
            // answering or by answering in the wrong country.
            // A first window of pure failures stops the batch
            // instead of feeding more handshakes into a road
            // that just refused a whole window (2026-12-16
            // log: 15-wide, replacements for 36 s, zero
            // answers, edge PING dead mid-batch). Same
            // evidence principle as smart SNI rotation; the
            // window is the batch width itself, no new number.
            val initialWindow = minOf(permits, ordered.size)
            var entryProvenInBatch = false
            var evidenceGateStopped = false
            // Entry tunnel death evidence at batch start: a
            // death after this with no validation after it
            // pauses submission and refunds the batch.
            val (deathBase, validatedBase) = AetherSupervisor.tunnelDeathEvidence()
            fun entryDiedSinceBatch(): Boolean {
                val (deaths, validations) = AetherSupervisor.tunnelDeathEvidence()
                return deaths > deathBase && validations == validatedBase
            }
            // Failures are held, not remembered on sight: they
            // enter dead memory only once the entry is proven
            // alive, by a success in this batch or by the entry
            // witnesses after it. An entry failure, a network
            // loss, a busy witness gate or our own cancel
            // brands nobody.
            val failedRaws = ArrayList<String>()
            fun flushDead(entryProven: Boolean, provedInRound: Int) {
                if (!entryProven || batch in cancelledBatches) return
                if (!sessionAlive(gen) || networkDown) return
                // Outage cluster guard (Bettbox v1.20.5, see
                // DeadMemoryGuard): a round that tested at
                // least 5 distinct candidates, proved none
                // and failed them all brands nobody, witness
                // or not. A country rejection proves the
                // chain carried traffic, so it counts as
                // proved; the success flush below passes a
                // proved candidate by construction. The
                // failures stay listed for the batch-end log.
                val proved = provedRaws.size + provedInRound
                if (!DeadMemoryGuard.shouldBrandFailures(
                        distinctTested = testedRaws.size,
                        proved = proved,
                        distinctFailed = failedRaws.distinct().size,
                        cancelled = batch in cancelledBatches,
                    )
                ) {
                    LivingLog.log(
                        "CHAIN",
                        "outage cluster guard: all-fail checked round, nobody branded dead",
                        mapOf(
                            "tested" to tested.toString(),
                            "failed" to failedRaws.distinct().size.toString(),
                            "countryRejected" to countryRejected.toString(),
                        ),
                    )
                    return
                }
                for (raw in failedRaws) rememberDead(raw)
                failedRaws.clear()
            }
            // Witness flush inside the gate: one batch permit
            // is handed back first, so the witness probe runs
            // inside the same budget, never as an extra probe.
            fun flushDeadWithWitness() {
                if (failedRaws.isEmpty()) return
                // Cluster guard first: an all-fail round
                // brands nobody, so the witness probe itself
                // is not spent either.
                if (!DeadMemoryGuard.shouldBrandFailures(
                        distinctTested = testedRaws.size,
                        proved = provedRaws.size,
                        distinctFailed = failedRaws.distinct().size,
                        cancelled = batch in cancelledBatches,
                    )
                ) {
                    LivingLog.log(
                        "CHAIN",
                        "outage cluster guard: all-fail checked round, nobody branded dead",
                        mapOf(
                            "tested" to tested.toString(),
                            "failed" to failedRaws.distinct().size.toString(),
                            "countryRejected" to countryRejected.toString(),
                        ),
                    )
                    return
                }
                if (permits > 0) {
                    releaseProbePermits(1, "checked batch witness flush")
                    permits--
                }
                val witnessRemainingMs = budgetRemainingMs()
                flushDead(
                    witnessRemainingMs > 0L &&
                        entryAliveWitness(witnessRemainingMs) == true,
                    provedInRound = 0,
                )
            }
            // Launched probes are windowed to the permits held
            // and the scan budget is spent at submit, never at
            // completion: the budget bounds what was launched,
            // not only what happened to finish.
            // Proven candidates collected for the randomized
            // Next exit winner; empty on every other road.
            val provenWinners = ArrayList<Picked>()
            var winnerCollectUntilMs = 0L
            fun submitNext(): Boolean {
                if (provenWinners.isNotEmpty()) return false
                if (submitted >= ordered.size) return false
                if (evidenceGate && !entryProvenInBatch && submitted >= initialWindow) {
                    return false
                }
                if (entryDiedSinceBatch()) return false
                if (budget.tested >= MAX_TESTED_CANDIDATES) return false
                if (budgetRemainingMs() <= CONNECTIVITY_CHECK_INTERVAL_MS) return false
                if (!sessionAlive(gen) || networkDown || handoverDuringConnect.get()) return false
                if (servingRunning()) return false
                val candidate = ordered[submitted]
                submitted++
                budget.tested++
                completion.submit {
                    // Country proof inside the batch worker,
                    // never blocking the poll thread. Delay -2
                    // is a country rejection, not a failure.
                    val delay = try {
                        CoreManager.measureCandidateDelay(candidate, batch)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        -3L
                    } catch (e: Throwable) {
                        LivingLog.log(
                            "CHAIN", "candidate measure threw, not tested",
                            mapOf(
                                "name" to candidate.name,
                                "error" to LivingLog.redact(
                                    (e.message ?: e.javaClass.simpleName).take(512),
                                ),
                            ),
                        )
                        // -3 is not tested, exactly as in
                        // fillSparesGated: a measure that threw
                        // tested nobody, so the candidate is
                        // neither counted nor branded dead. -1
                        // here branded it for a local failure
                        // that says nothing about the road in
                        // Iran or anywhere else.
                        -3L
                    }
                    if (delay < 0 || required == null) {
                        Triple(candidate, delay, null)
                    } else {
                        val remainingMs = budgetRemainingMs() -
                            CONNECTIVITY_CHECK_INTERVAL_MS
                        val proven = if (remainingMs < COUNTRY_PROOF_MIN_MS) {
                            CountryProof(null, gateBusy = true)
                        } else {
                            proveCountry(
                                candidate, required,
                                remainingMs.coerceIn(
                                    COUNTRY_PROOF_MIN_MS, COUNTRY_PROOF_TIMEOUT_MS,
                                ).toInt(),
                                "checked-selection",
                            )
                        }
                        when {
                            proven.country != null -> Triple(candidate, delay, proven.country)
                            proven.gateBusy -> Triple(candidate, -4L, null)
                            else -> Triple(candidate, -2L, null)
                        }
                    }
                }
                return true
            }
            fun pickProvenWinner(): Picked? {
                if (pollCondemnedPeer(gen, "checked selection")) {
                    condemnedStanding = true
                    return null
                }
                flushDead(entryProven = true, provedInRound = 0)
                // Raw-aware winner: duplicate raws are one
                // exit, and the current exit (this batch's
                // exclude), the recent exits and their data
                // centers stand down while a fresh proven
                // candidate exists, tiers relaxing for a
                // tiny pool. A different data center than
                // current is preferred exactly when this
                // batch was asked for one. recentExits is
                // guarded by spareLock, so the read rides
                // the same lock as every other access.
                val winner = synchronized(spareLock) {
                    NextExitPolicy.chooseProven(
                        proven = provenWinners,
                        rawOf = { it.candidate.raw },
                        recent = recentExits,
                        currentRaw = exclude?.raw,
                        random = nextExitRandom,
                        dataCenterOf = { dataCenterKey(it.candidate) },
                        currentDataCenter = (differentDataCenterFrom ?: exclude)
                            ?.let { dataCenterKey(it) },
                        differentDataCenter = differentDataCenterFrom != null,
                    )
                } ?: return null
                LivingLog.log(
                    "CHAIN",
                    "random proven config checked and selected",
                    mapOf(
                        "name" to winner.candidate.name,
                        "endpoint" to redactedEndpoint(winner.candidate),
                        "delayMs" to winner.delayMs.toString(),
                        "provenCandidates" to provenWinners.size.toString(),
                        "tested" to tested.toString(),
                        "submitted" to submitted.toString(),
                        "candidates" to ordered.size.toString(),
                        "elapsedMs" to (nowMs() - startedAt).toString(),
                        "requiredCountry" to (required ?: "none"),
                        "provenCountry" to (winner.provenCountry ?: "none"),
                    ),
                )
                return winner
            }
            try {
                var inFlight = 0
                while (inFlight < permits && submitNext()) inFlight++
                while (inFlight > 0) {
                    if (!sessionAlive(gen)) return null
                    if (Thread.currentThread().isInterrupted) return null
                    // A proven winner in hand is never thrown
                    // away for a collect-window network or
                    // entry event; the serving proof judges it.
                    if (provenWinners.isNotEmpty() &&
                        (nowMs() >= winnerCollectUntilMs ||
                            networkDown || handoverDuringConnect.get() ||
                            entryDiedSinceBatch())
                    ) {
                        return pickProvenWinner()
                    }
                    if (networkDown || handoverDuringConnect.get()) { networkLost = true; break }
                    if (entryDiedSinceBatch()) { entryLost = true; break }
                    if (budgetRemainingMs() <= CONNECTIVITY_CHECK_INTERVAL_MS) {
                        LivingLog.log(
                            "CHAIN", "checked selection batch deadline, no answer yet",
                            mapOf(
                                "tested" to tested.toString(),
                                "submitted" to submitted.toString(),
                                "budgetTested" to budget.tested.toString(),
                            ),
                        )
                        flushDeadWithWitness()
                        return null
                    }
                    val pollMs = minOf(
                        CONNECTIVITY_CHECK_INTERVAL_MS,
                        (budgetRemainingMs() - CONNECTIVITY_CHECK_INTERVAL_MS)
                            .coerceAtLeast(1L),
                        if (provenWinners.isNotEmpty()) {
                            (winnerCollectUntilMs - nowMs()).coerceAtLeast(1L)
                        } else {
                            Long.MAX_VALUE
                        },
                    )
                    val finished = completion.poll(
                        pollMs,
                        java.util.concurrent.TimeUnit.MILLISECONDS,
                    ) ?: continue
                    inFlight--
                    val (candidate, delay, provenCountry) = try {
                        finished.get()
                    } catch (e: Exception) {
                        // A thrown result tested nobody.
                        LivingLog.log(
                            "CHAIN", "candidate measure result threw, not tested",
                            mapOf(
                                "error" to LivingLog.redact(
                                    (e.message ?: e.javaClass.simpleName).take(512),
                                ),
                            ),
                        )
                        completed++
                        if (evidenceGate && !entryProvenInBatch &&
                            completed >= initialWindow
                        ) {
                            evidenceGateStopped = true
                        }
                        if (submitNext()) inFlight++
                        continue
                    }
                    completed++
                    if (delay == -3L) {
                        // Not tested spends no scan budget: the
                        // submit-time count refunds here, once,
                        // on the poll thread that owns submits.
                        budget.tested = (budget.tested - 1).coerceAtLeast(0)
                        notTestedRefunded++
                    } else {
                        testedRaws.add(candidate.raw)
                        tested = testedRaws.size
                    }
                    if (delay == -1L) failedRaws.add(candidate.raw)
                    if (delay == -2L) {
                        countryRejected++
                        provedRaws.add(candidate.raw)
                        entryProvenInBatch = true
                    }
                    if (delay == -4L) {
                        provedRaws.add(candidate.raw)
                        entryProvenInBatch = true
                    }
                    if (delay >= 0) provedRaws.add(candidate.raw)
                    if (provedRaws.isNotEmpty() && !rxProofNoted &&
                        spawnBound(segmentCapture, allowEpochMove = true)
                    ) {
                        rxProofNoted = true
                        AetherSupervisor.noteRxProof()
                        checkGhostRxProof()
                    }
                    if (evidenceGate && !entryProvenInBatch &&
                        completed >= initialWindow
                    ) {
                        evidenceGateStopped = true
                    }
                    if (delay >= 0 && randomizeWinner && exactRaw == null) {
                        // Collect, do not crown the fastest:
                        // submissions already stopped through
                        // submitNext, in-flight measures get
                        // the bounded window to prove too.
                        if (provenWinners.isEmpty()) {
                            winnerCollectUntilMs =
                                nowMs() + NEXT_EXIT_COLLECT_MS
                        }
                        provenWinners.add(Picked(candidate, delay, provenCountry))
                        if (inFlight == 0 ||
                            nowMs() >= winnerCollectUntilMs
                        ) {
                            return pickProvenWinner()
                        }
                        continue
                    }
                    if (delay >= 0) {
                        if (pollCondemnedPeer(gen, "checked selection")) {
                            condemnedStanding = true
                            return null
                        }
                        flushDead(entryProven = true, provedInRound = 0)
                        LivingLog.log(
                            "CHAIN",
                            "first answering config checked and selected",
                            mapOf(
                                "name" to candidate.name,
                                "endpoint" to redactedEndpoint(candidate),
                                "delayMs" to delay.toString(),
                                "tested" to tested.toString(),
                                "submitted" to submitted.toString(),
                                "candidates" to ordered.size.toString(),
                                "elapsedMs" to (nowMs() - startedAt).toString(),
                                "requiredCountry" to (required ?: "none"),
                                "provenCountry" to (provenCountry ?: "none"),
                            ),
                        )
                        return Picked(candidate, delay, provenCountry)
                    }
                    if (submitNext()) inFlight++
                }
                if (provenWinners.isNotEmpty() && sessionAlive(gen)) {
                    return pickProvenWinner()
                }
                if (!entryLost && !networkLost && entryDiedSinceBatch()) {
                    entryLost = true
                }
                if (entryLost) {
                    // Entry tunnel died under the batch and
                    // has not validated again: candidates
                    // measured into it are not failures.
                    // Refund their count and the dead
                    // segment's time, brand nobody, and
                    // pause: the loop top waits for the entry
                    // to listen again (internal reconnect or
                    // restart) and resumes at width 8 with
                    // the refunded budget. Refunding the
                    // count alone left 34.47 s spent of 36 s
                    // in the 2026-12-16 log, so the resumed
                    // batch never ran behind the recovered
                    // h3 tunnel. One resume per pick; a
                    // second death reports zero-answer for
                    // the caller's gateway rescan instead.
                    failedRaws.clear()
                    budget.tested = (budget.tested - (submitted - notTestedRefunded))
                        .coerceAtLeast(0)
                    effectiveWidthCap = minOf(effectiveWidthCap, SPARE_TARGET * 2)
                    val resume = !entryDeathResumeGranted &&
                        budget.upTimeMs < BATCH_DEADLINE_MS
                    val refundedMs = if (resume) {
                        entryDeathResumeGranted = true
                        entryDeathResumePending = true
                        val deadSegmentMs = nowMs() - segmentStartMs
                        // The cancel await in finally keeps
                        // only the time the dead segment had
                        // left, so it cannot eat the refund.
                        entryDeathCancelAwaitMs =
                            budgetRemainingMs().coerceIn(0L, PING_TIMEOUT_MS)
                        segmentStartMs = nowMs()
                        deadSegmentMs
                    } else {
                        0L
                    }
                    LivingLog.log(
                        "CHAIN",
                        "entry tunnel died during checked selection, batch paused, candidates refunded",
                        mapOf(
                            "tested" to tested.toString(),
                            "submitted" to submitted.toString(),
                            "budgetTested" to budget.tested.toString(),
                            "budgetUpTimeMs" to budget.upTimeMs.toString(),
                            "refundedMs" to refundedMs.toString(),
                            "resumeGranted" to resume.toString(),
                            "elapsedMs" to (nowMs() - startedAt).toString(),
                        ),
                    )
                    if (!resume) return null
                } else if (!networkLost) {
                    LivingLog.log(
                        "CHAIN",
                        if (evidenceGateStopped) {
                            "evidence gate: first window zero answers, batch stopped"
                        } else {
                            "no config answered the real delay test"
                        },
                        mapOf(
                            "tested" to tested.toString(),
                            "submitted" to submitted.toString(),
                            "countryRejected" to countryRejected.toString(),
                            "requiredCountry" to (required ?: "none"),
                            "evidenceGate" to evidenceGate.toString(),
                            "elapsedMs" to (nowMs() - startedAt).toString(),
                        ),
                    )
                    flushDeadWithWitness()
                    return null
                }
                // Network lost or handover mid-batch: failures
                // behind a dead entry are not candidate
                // failures, and the recheck after return runs
                // inside the same scan budget.
                failedRaws.clear()
                LivingLog.log("NET", "network lost during checked selection, waiting to recheck")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } finally {
                // Immutable segment evidence, published on
                // every exit road. A network-lost or
                // entry-died segment ran on dead ground and
                // publishes no shape; the resumed segment
                // captures and publishes its own.
                publishBatchEvidence(
                    BatchEvidence(
                        kind = "pick",
                        capture = segmentCapture,
                        tested = testedRaws.size,
                        proved = provedRaws.size,
                        poolSize = segmentPoolSize,
                        soleExact = segmentSoleExact,
                        batchRan = submitted > 0 && !networkLost && !entryLost &&
                            batch !in cancelledBatches,
                        condemnedPeer = condemnedStanding,
                        completedAtMs = nowMs(),
                    ),
                )
                // Cancel and await bounded before permits
                // release and before any serving start: no
                // measure from this batch is in flight beside
                // the serving session that follows.
                cancelAndAwaitBatch(
                    batch, pool, "checked selection batch ended",
                    awaitMs = entryDeathCancelAwaitMs
                        ?: budgetRemainingMs().coerceIn(0L, PING_TIMEOUT_MS),
                )
                logBatchEnd(
                    "checked-selection", batch,
                    mapOf(
                        "candidates" to ordered.size.toString(),
                        "submitted" to submitted.toString(),
                        "tested" to tested.toString(),
                        "failed" to failedRaws.size.toString(),
                        "permits" to permits.toString(),
                        "networkLost" to networkLost.toString(),
                        "entryLost" to entryLost.toString(),
                        "evidenceGateStopped" to evidenceGateStopped.toString(),
                        "elapsedMs" to (nowMs() - startedAt).toString(),
                        "budgetTested" to budget.tested.toString(),
                        "budgetUpTimeMs" to budgetElapsedMs().toString(),
                    ),
                )
                checkBatches.remove(batch)
                cancelledBatches.remove(batch)
                releaseProbePermits(permits, "checked batch")
                commitBudgetSegment()
            }
            // Iterative recheck after network return, no recursion
            // growth per flap (audit low).
        }
    }

    private val watcherGen = AtomicInteger(0)

    private val watcherLock = Any()

    /**
     * Interrupt-safe watcher replacement (slice 2, item 5):
     * the old watcher's token is invalidated first, it is
     * interrupted, and joined for one Mullvad connectivity
     * check interval before its successor starts. The
     * interrupt wakes the old watcher out of its tick sleep
     * and out of a measure join, which CoreManager catches,
     * so replacement never stacks two live watchers and
     * never throws into the caller. A watcher stuck past the
     * join, inside a verdict rebuild, is left to its token
     * and ownership checks; the successor monitors fresh.
     * Callers include the main thread, so the join is bounded
     * by the copied interval, never open-ended.
     */
    private fun startWatcher(gen: Int, reason: String = "unspecified") {
        val callerFn = LivingLog.callerName(1)
        synchronized(watcherLock) {
            val previousToken = watcherGen.get()
            val token = watcherGen.incrementAndGet()
            val previous = watcherThread
            LivingLog.log(
                "NET", "stall watcher start requested",
                mapOf(
                    "reason" to reason, "callerFn" to callerFn,
                    "batchGen" to gen.toString(),
                    "previousWatcherToken" to previousToken.toString(),
                    "watcherToken" to token.toString(),
                    "previousThreadAlive" to (previous?.isAlive ?: false).toString(),
                    "spareAges" to spareAgesField(),
                ) + stateFields(),
            )
            if (previous != null && previous !== Thread.currentThread()) {
                LivingLog.log(
                    "NET", "stall watcher stop requested, replaced by successor",
                    mapOf(
                        "reason" to reason, "callerFn" to callerFn,
                        "previousWatcherToken" to previousToken.toString(),
                        "watcherToken" to token.toString(),
                    ) + stateFields(),
                )
                previous.interrupt()
                try {
                    previous.join(CONNECTIVITY_CHECK_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                if (previous.isAlive) {
                    LivingLog.log(
                        "NET", "previous watcher still finishing, successor starting on fresh token",
                        mapOf(
                            "reason" to reason,
                            "previousWatcherToken" to previousToken.toString(),
                            "watcherToken" to token.toString(),
                        ) + stateFields(),
                    )
                }
            }
            val thread = Thread({
                try {
                    watcherLoop(gen, token)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (e: Throwable) {
                    LivingLog.log(
                        "NET", "stall watcher error",
                        mapOf(
                            "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                            "batchGen" to gen.toString(),
                            "watcherToken" to token.toString(),
                        ) + stateFields(),
                    )
                }
            }, "wayout-stall-watcher")
            thread.isDaemon = true
            thread.priority = Thread.MIN_PRIORITY + 1
            watcherThread = thread
            thread.start()
            LivingLog.log(
                "NET", "stall watcher started",
                mapOf(
                    "reason" to reason, "callerFn" to callerFn,
                    "batchGen" to gen.toString(), "watcherToken" to token.toString(),
                ) + stateFields(),
            )
        }
    }

    /** Watcher stop outside replacement: token invalidated first, then interrupt, both logged with reason and caller. */
    private fun stopWatcher(reason: String) {
        val callerFn = LivingLog.callerName(1)
        val previousToken = watcherGen.get()
        val tokenAfter = watcherGen.incrementAndGet()
        LivingLog.log(
            "NET", "stall watcher stop requested",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "previousWatcherToken" to previousToken.toString(),
                "watcherToken" to tokenAfter.toString(),
                "threadAlive" to (watcherThread?.isAlive ?: false).toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        // Never interrupt ourselves: the stall verdict runs
        // on the watcher thread and its failure road stops
        // the watcher before stopping serving; a self
        // interrupt made the bounded core-stop join throw
        // at once and lie budget spent at 2 ms (log
        // 2026-12-28 23:08 Tehran). Token invalidation
        // already retires this watcher logically.
        if (watcherThread !== Thread.currentThread()) {
            watcherThread?.interrupt()
        }
    }

    /**
     * TUN counters as (upload, download) bytes, direction
     * verified in the counter table at zeptunCarrying: Zeptun
     * rx_bytes (1) is from apps, tx_bytes (3) is to apps; Hev
     * tx_bytes (1) is from apps, rx_bytes (3) is to apps. Both
     * map to (upload, download) here, so the watcher's tx is
     * Mullvad's bytesSent and rx its bytesReceived either way.
     * Negative when unreadable; the watcher skips that tick,
     * Mullvad's way, and never dies.
     */
    private fun bridgeCounters(): Pair<Long, Long> = try {
        if (bridgeIsHev) {
            val stats = HevBridge.stats()
            if (stats == null || stats.size < 4) -1L to -1L else stats[1] to stats[3]
        } else {
            counter(1) to counter(3)
        }
    } catch (e: Throwable) {
        // A throwing counter read is a blind tick, never a
        // dead watcher.
        -1L to -1L
    }

    /**
     * The stall watcher loop: one thread per token, Mullvad
     * TunnelMonitor copied. Bridge counters are the primary traffic
     * evidence; the PattNG real delay ping runs on Mullvad timings
     * when traffic is expected and absent. A verdict separates, in
     * order, live traffic, a dead user network (sequential outside
     * witness), a ghost entry (GhostEntryGuard three legs), and a dead
     * exit, and hands each to its one road: wait, recover entry, or
     * switch exit. It never switches a pinned config, never probes
     * beside live traffic beyond its heartbeat ping, and a replaced
     * watcher's verdict drops on token and epoch checks. Background
     * cost stays one counter read and at most one ping per interval,
     * subordinate to the live connection and the battery.
     */
    private fun watcherLoop(gen: Int, token: Int) {
        var connecting = true
        var netRx = 0L
        var netTx = 0L
        var lastSeenRxMs: Long? = null
        var lastSeenTxMs: Long? = null
        var lastRequestMs: Long? = null
        var lastReplyMs: Long? = null
        var timeoutReferenceMs = nowMs()
        var heartbeatSuspended = false
        // Incident backoff survives watcher replacement:
        // Mullvad's establish timeout grows with the retry
        // attempt, and the attempt count is the incident's
        // verdict count, so a restarted watcher does not
        // restart the 4 s, 8 s, 15 s sequence from zero.
        var retryAttempt = incidentVerdicts
        // Counter-derived traffic freshness, separate from
        // the probe-refreshed seen timestamps below: only a
        // bridge counter actually rising moves these, so a
        // successful core probe can never manufacture the
        // expected-traffic evidence the bridge verdict needs.
        var lastCounterRxMs: Long? = null
        var lastCounterTxMs: Long? = null
        // Bulk received TUN flow, the verdict floor core
        // flow already had: retry trickle both directions
        // read as flowing and protected a half-dead entry
        // through six verdicts (device log 2026-12-28).
        // Bulk stamps only when received bytes rise by
        // CORE_FLOW_MIN_BYTES inside one ping timeout;
        // trickle never accumulates into bulk because an
        // aged baseline rebases silently. Heartbeat
        // suspension still reads plain received freshness.
        var lastBulkCounterRxMs: Long? = null
        var bulkRxBaselineBytes = -1L
        var bulkRxBaselineMs = 0L
        // Core traffic flow, the LAN seam: guests on the
        // local network proxy ride the serving core without
        // moving one TUN counter, so TUN freshness alone
        // read a chain carrying megabytes for a guest as
        // idle and the verdict condemned its entry
        // (2026-12-12 log: core downlink rose 1.6 MB in the
        // window before the second entry restart while TUN
        // counters stood frozen). Published core totals
        // rising in both directions is the same flowing
        // proof the TUN counters give, judged at verdict
        // time only; heartbeat timing is untouched.
        var lastCoreDownMs: Long? = null
        var lastCoreUpMs: Long? = null
        var prevCoreDownBytes = -1L
        var prevCoreUpBytes = -1L
        var counterBaselinePending = true
        var counterBlind = false
        var counterBlindSinceMs = 0L
        var bridgeModeHev = bridgeIsHev
        var bridgeFailureSignalled = false
        // Bridge signal re-arm: the latch is not once per
        // session. While the bridge stays dead or frozen the
        // service is re-signalled once per Mullvad ping
        // timeout, so a listener that could not act on the
        // first signal is not stranded silent forever.
        var lastBridgeSignalMs = 0L
        fun bridgeSignalDue(now: Long): Boolean =
            bridgeSignalDueAt(bridgeFailureSignalled, lastBridgeSignalMs, now)
        var lastTickEndMs = nowMs()
        // Frozen-counter bridge watch: TUN byte counters
        // unchanged while traffic is expected and the core
        // probe still answers means the bridge, not the
        // chain, is suspect. Expected traffic evidence, named
        // adaptation, no proven source judges this seam:
        // Zeptun upstream bytes moving while TUN bytes stand
        // still, or the published core traffic totals moving
        // while bridge bytes stand still, is strong evidence
        // on either bridge. Active flows are never evidence:
        // open flows idle legitimately and that weak leg
        // condemned Zeptun in every session. An idle phone
        // freezes its counters legitimately and signals
        // nothing.
        var frozenSinceMs = 0L
        var frozenTx = -1L
        var frozenRx = -1L
        var frozenUpstream = -1L
        var frozenTotalsBytes = -1L
        var frozenTotalsBridgeHev: Boolean? = null
        // Published core traffic totals as raw bytes, the
        // numbers the service publishes beside the display
        // strings, never parsed back out of formatted text.
        // Only a rise past the spare busy threshold counts
        // as user traffic expected: the watcher probes and
        // a cleanness fetch move the totals by far less.
        fun publishedTotalsBytes(): Long =
            trafficDownTotalBytes + trafficUpTotalBytes
        var frozenFlowFresh = false
        var frozenBlind = false

        // Window traffic totals summarized at most once per
        // heartbeat interval, accumulated as numbers only:
        // no per-tick string or list churn on the watcher
        // hot path. Logging only; no decision reads this.
        var tickSeq = 0L
        var summaryTickStartSeq = 0L
        var summaryWindowStartMs = nowMs()
        var summaryLastMs = summaryWindowStartMs
        var prevTickTx = -1L
        var prevTickRx = -1L
        var windowTxBytes = 0L
        var windowRxBytes = 0L
        var windowCoreDownStart = trafficDownTotalBytes
        var windowCoreUpStart = trafficUpTotalBytes
        var lastEvaluation = "none"
        var lastUpstreamBaselineMs = 0L
        var lastBridgeDeadCheckMs = 0L
        var bridgeDeadCached = false

        fun noteWatcherTick(tx: Long, rx: Long) {
            tickSeq++
            if (tx >= 0L && rx >= 0L) {
                if (prevTickTx >= 0L && prevTickRx >= 0L &&
                    tx >= prevTickTx && rx >= prevTickRx
                ) {
                    windowTxBytes += tx - prevTickTx
                    windowRxBytes += rx - prevTickRx
                }
                prevTickTx = tx
                prevTickRx = rx
            }
        }

        fun maybeLogTickSummary(now: Long, force: Boolean = false) {
            if (!force && now - summaryLastMs < HEARTBEAT_PING_INTERVAL_MS * 6) return
            if (tickSeq == summaryTickStartSeq) return
            val windowMs = (now - summaryWindowStartMs).coerceAtLeast(1L)
            val coreDownDelta = (trafficDownTotalBytes - windowCoreDownStart).coerceAtLeast(0L)
            val coreUpDelta = (trafficUpTotalBytes - windowCoreUpStart).coerceAtLeast(0L)
            LivingLog.log(
                "NET", "watcher tick summary",
                mapOf(
                    "windowMs" to windowMs.toString(),
                    "ticks" to (tickSeq - summaryTickStartSeq).toString(),
                    "txBytes" to windowTxBytes.toString(),
                    "rxBytes" to windowRxBytes.toString(),
                    "coreDownBytes" to coreDownDelta.toString(),
                    "coreUpBytes" to coreUpDelta.toString(),
                    "eval" to lastEvaluation,
                    "pingMs" to pingMs.toString(),
                    "suspended" to heartbeatSuspended.toString(),
                    "blind" to counterBlind.toString(),
                    "frozenBlind" to frozenBlind.toString(),
                ),
            )
            summaryLastMs = now
            summaryWindowStartMs = now
            summaryTickStartSeq = tickSeq
            windowTxBytes = 0L
            windowRxBytes = 0L
            windowCoreDownStart = trafficDownTotalBytes
            windowCoreUpStart = trafficUpTotalBytes
        }

        fun restartMonitoring() {
            netRx = 0L
            netTx = 0L
            lastSeenRxMs = null
            lastSeenTxMs = null
            lastRequestMs = null
            lastReplyMs = null
            heartbeatSuspended = false
            connecting = true
            timeoutReferenceMs = nowMs()
            frozenSinceMs = 0L
            frozenTx = -1L
            frozenRx = -1L
            frozenBlind = false
            lastCounterRxMs = null
            lastCounterTxMs = null
            lastCoreDownMs = null
            lastCoreUpMs = null
            prevCoreDownBytes = -1L
            prevCoreUpBytes = -1L
            counterBaselinePending = true
        }

        fun sendPing(flowGuard: Boolean = true) {
            if (token != watcherGen.get()) return
            // Last-line flow guard: received bytes rising
            // inside the flow timeout is proof the chain
            // carries the main flow, and a probe beside it
            // is a new connection through the serving exit
            // competing with that flow. The frozen-bridge
            // probe passes flowGuard false: its whole
            // purpose is probing while TUN counters stand
            // still and only core totals move.
            if (flowGuard && !watcherSuspicion) {
                val counterRx = lastCounterRxMs
                val coreDown = lastCoreDownMs
                val nowGuard = nowMs()
                val receivedFresh =
                    (counterRx != null && nowGuard - counterRx <= TRAFFIC_FLOW_TIMEOUT_MS) ||
                        (coreDown != null && nowGuard - coreDown <= PING_TIMEOUT_MS)
                if (receivedFresh) {
                    heartbeatSuspended = true
                    connecting = false
                    timeoutReferenceMs = nowGuard
                    return
                }
            }
            // Global probe budget seam: the watcher ping
            // waits behind a switch batch, entry recovery or
            // reload, which prove the chain themselves,
            // instead of stacking a second probe on the entry.
            // The verdict path runs on this thread after its
            // own ping, so this gate never blocks a verdict.
            if (switching.get() || recoveringEntry.get() || reloading.get()) {
                // A rebuild owner proves the chain itself; the
                // verdict clock restarts from here so no ping
                // timeout is manufactured out of its window.
                timeoutReferenceMs = nowMs()
                return
            }
            // Global probe gate, one permit or skip this ping:
            // the next tick retries, lastRequest is untouched
            // and the verdict clock restarts, so a busy gate
            // can never manufacture a ping timeout verdict
            // without a ping ever being sent.
            if (!tryProbePermits(1, "watcher ping", quiet = true)) {
                timeoutReferenceMs = nowMs()
                return
            }
            // Bind the ping to the ground it measures: epoch,
            // serving config, controller and network. A reply
            // or silence from a core or road that has since
            // been replaced judges nothing standing now.
            val pingEpoch = ownershipEpoch.get()
            val pingRaw = activeCandidate?.raw
            val pingController = CoreManager.controllerSeq()
            val pingNetworkKey = AetherSupervisor.networkKey
            if (networkDown) {
                timeoutReferenceMs = nowMs()
                releaseProbePermits(1, "watcher ping")
                return
            }
            lastRequestMs = nowMs()
            val delay = try {
                CoreManager.measureServingDelay(singleAttempt = true)
            } catch (e: Throwable) {
                // A throwing measure is one unanswered ping,
                // never a dead watcher.
                LivingLog.log(
                    "NET", "watcher ping measure threw, counted no reply",
                    mapOf(
                        "error" to LivingLog.redact(
                            (e.message ?: e.javaClass.simpleName).take(512),
                        ),
                    ),
                )
                -1L
            } finally {
                releaseProbePermits(1, "watcher ping")
            }
            if (!sessionAlive(gen) || token != watcherGen.get() ||
                Thread.currentThread().isInterrupted
            ) return
            if (pingEpoch != ownershipEpoch.get() ||
                pingRaw != activeCandidate?.raw ||
                pingController != CoreManager.controllerSeq() ||
                pingNetworkKey != AetherSupervisor.networkKey || networkDown
            ) {
                LivingLog.log(
                    "NET", "watcher ping result dropped, ground moved during measure",
                    mapOf("delayMs" to delay.toString()),
                )
                timeoutReferenceMs = nowMs()
                return
            }
            if (delay >= 0) {
                if (pollCondemnedPeer(gen, "watcher ping")) {
                    watcherSuspicion = true
                    LivingLog.log("NET", "watcher ping reply on condemned peer, proof refused")
                    return
                }
                activeCandidate?.let { activeName = it.name }
                watcherSuspicion = false
                lastVerdictWasEntry = null
                // Small proof: stall incident resets, ghost
                // incident stands until bulk RX clears it.
                resetStallIncident()
                val now = nowMs()
                lastReplyMs = now
                timeoutReferenceMs = now
                // Seam adaptation, named: Mullvad's ping travels
                // the tunnel and refreshes tx/rx counters. Our
                // probe dials inside the core and moves no TUN
                // counter, so a successful probe refreshes the
                // seen timestamps itself, exactly as Mullvad's
                // ping packets move its counters. Bridge
                // liveness below never reads these timestamps;
                // it reads the bridge itself.
                lastSeenRxMs = now
                lastSeenTxMs = now
                pingMs = delay
                if (phase == Phase.PROVING && exitIp.isEmpty()) {
                    // PattNG proves a chain by measureDelay alone;
                    // the trace fetch only names the exit IP. A
                    // watcher reply through the serving chain is
                    // proof the chain carries traffic, so the
                    // session connects on it and the trace retry
                    // keeps running for the IP display instead of
                    // stranding PROVING (device log 2026-12-12).
                    markConnectedOnWatcherReply(gen)
                    retryProof(gen)
                }
                LivingLog.log(
                    "NET", "watcher ping reply",
                    mapOf(
                        "delayMs" to delay.toString(),
                        "batchGen" to gen.toString(),
                        "loopWatcherToken" to token.toString(),
                        "connecting" to connecting.toString(),
                        "retryAttempt" to retryAttempt.toString(),
                    ),
                )
                if (connecting) {
                    connecting = false
                    retryAttempt = 0
                    LivingLog.log("NET", "watcher connection established")
                }
            } else {
                // An unanswered ping cancels flow suspension:
                // trickle retry bytes after a no-reply are not
                // proof of life (2026-12-14 log: heartbeat
                // re-suspended one second after the second
                // no-reply and no verdict ever fell). Mullvad
                // suspends only when idle; our flow suspension
                // stands only with no suspicion outstanding.
                watcherSuspicion = true
                heartbeatSuspended = false
                LivingLog.log(
                    "NET", "watcher ping no reply",
                    mapOf(
                        "batchGen" to gen.toString(),
                        "loopWatcherToken" to token.toString(),
                        "connecting" to connecting.toString(),
                        "retryAttempt" to retryAttempt.toString(),
                        "sinceLastReplyMs" to (lastReplyMs?.let { nowMs() - it } ?: -1L).toString(),
                    ),
                )
            }
        }

        LivingLog.log(
            "NET", "stall watcher up, Mullvad TunnelMonitor copy",
            mapOf(
                "batchGen" to gen.toString(), "loopWatcherToken" to token.toString(),
                "retryAttempt" to retryAttempt.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        var wasNetworkDown = false
        while (sessionAlive(gen) && servingPhase() && token == watcherGen.get()) {
            // Sleep-gap detection before any verdict (slice 2,
            // item 9), named adaptation: Mullvad stops its
            // timer on sleep and restarts it on wake. A tick
            // gap past two connectivity intervals means the
            // process was frozen in doze, and that span is not
            // stall time. Monitoring restarts fresh, so a new
            // ping is sent and judged before any verdict can
            // fall on pre-sleep timestamps.
            val tickStartMs = nowMs()
            val tickGapMs = tickStartMs - lastTickEndMs
            if (tickGapMs > CONNECTIVITY_CHECK_INTERVAL_MS * 2 && !wasNetworkDown) {
                // Received counters rising across the gap is
                // flow proof: the main flow carried traffic
                // while this thread slept, so no fresh ping
                // beside it and no monitoring restart. Only a
                // gap with no received rise restarts fresh,
                // Mullvad's wake shape. Device log
                // 2026-12-13: 39 sleep gaps forced 25 initial
                // pings, several beside flowing download.
                val (_, gapRx) = bridgeCounters()
                val receivedAcrossGap =
                    (prevTickRx >= 0L && gapRx > prevTickRx) ||
                        (prevCoreDownBytes >= 0L &&
                            trafficDownTotalBytes - prevCoreDownBytes >= CORE_FLOW_MIN_BYTES)
                if (receivedAcrossGap) {
                    LivingLog.log(
                        "NET", "watcher sleep gap, received flow across gap, no probe",
                        mapOf("gapMs" to tickGapMs.toString()),
                    )
                    connecting = false
                    heartbeatSuspended = true
                    timeoutReferenceMs = tickStartMs
                    lastCounterRxMs = tickStartMs
                    lastSeenRxMs = tickStartMs
                    lastReceivedFlowMs = tickStartMs
                } else {
                    LivingLog.log(
                        "NET", "watcher sleep gap, fresh ping before any verdict",
                        mapOf("gapMs" to tickGapMs.toString()),
                    )
                    pingMs = -1
                    restartMonitoring()
                }
            }
            // Shitty-network waiting suspends the watcher
            // exactly like device network down: one waiting
            // meaning, no heartbeat, no competing probes
            // while the witness backoff owns the road.
            if (networkDown || networkShitWaiting.get()) {
                if (!wasNetworkDown) {
                    wasNetworkDown = true
                    LivingLog.log(
                        "NET", "watcher suspended, device network down",
                        mapOf(
                            "batchGen" to gen.toString(),
                            "loopWatcherToken" to token.toString(),
                        ) + stateFields(),
                    )
                }
                // Suspended while down: no counter reads, no
                // tick summary, one ping-delay sleep. Network
                // return restarts monitoring through its own
                // road or the wasNetworkDown check below.
                try {
                    Thread.sleep(PING_DELAY_MS)
                } catch (e: InterruptedException) {
                    return
                }
                lastTickEndMs = nowMs()
                continue
            }
            if (wasNetworkDown) {
                wasNetworkDown = false
                LivingLog.log("NET", "network back, watcher probing chain again")
                restartMonitoring()
            }
            // Bridge switch under the watcher, Zeptun to Hev:
            // counters restart from the new bridge, monitoring
            // restarts fresh on it.
            if (bridgeIsHev != bridgeModeHev) {
                bridgeModeHev = bridgeIsHev
                bridgeFailureSignalled = false
                lastBridgeDeadCheckMs = 0L
                bridgeDeadCached = false
                counterBlind = false
                frozenBlind = false
                frozenSinceMs = 0L
                frozenTx = -1L
                frozenRx = -1L
                frozenUpstream = -1L
                frozenTotalsBytes = -1L
                frozenTotalsBridgeHev = null
                frozenFlowFresh = false
                LivingLog.log("NET", "bridge changed under watcher, monitoring fresh")
                restartMonitoring()
            }
            val (tx, rx) = bridgeCounters()
            val countersReadable = tx >= 0 && rx >= 0
            val now = nowMs()
            noteWatcherTick(tx, rx)
            // Core flow timestamps: a rise past a small
            // threshold in each direction, so the watcher
            // probe and a cleanness fetch alone never read
            // as guest traffic. Totals only rise when the
            // stats poll publishes, screen-on every second
            // and screen-off every five, so freshness at
            // verdict time allows the ping timeout below.
            val coreDownNow = trafficDownTotalBytes
            val coreUpNow = trafficUpTotalBytes
            if (prevCoreDownBytes >= 0L &&
                coreDownNow - prevCoreDownBytes >= CORE_FLOW_MIN_BYTES
            ) {
                lastCoreDownMs = now
                lastReceivedFlowMs = now
                checkGhostRxProof()
            }
            if (prevCoreUpBytes >= 0L &&
                coreUpNow - prevCoreUpBytes >= CORE_FLOW_MIN_BYTES
            ) {
                lastCoreUpMs = now
            }
            prevCoreDownBytes = coreDownNow
            prevCoreUpBytes = coreUpNow
            if (!countersReadable && !counterBlind) {
                counterBlind = true
                counterBlindSinceMs = now
                LivingLog.log("NET", "bridge counters unreadable, watcher ping-only")
            } else if (countersReadable && counterBlind) {
                counterBlind = false
                LivingLog.log("NET", "bridge counters back, monitoring fresh")
                restartMonitoring()
            }
            // Frozen counters, separate from unreadable ones:
            // readable but unchanged. Track the freeze, and
            // once it outlasts Mullvad's ping timeout with
            // traffic expected, probe the core once: probe
            // success plus frozen counters is the bridge
            // suspect verdict, signalled to the service for
            // the Hev fallback or fail-closed path, and the
            // watcher falls back to counter-blind ping-only
            // judging until counters move or the bridge
            // changes, so frozen timestamps never verdict the
            // exit. Probe failure is the chain's own stall
            // and the normal evaluation below judges it.
            if (countersReadable && !networkDown) {
                // Baseline resets only on real movement past
                // the core-flow floor. Trickle retry bytes
                // moved the counters every few seconds in
                // the 2026-12-14 log and restarted the freeze
                // clock each time, so the bridge verdict
                // waited on a probe reply instead of its own
                // timer. Movement under the floor inside one
                // ping timeout is frozen for this watch.
                val counterMoved = frozenTx < 0L || frozenRx < 0L ||
                    tx < frozenTx || rx < frozenRx ||
                    (tx - frozenTx) + (rx - frozenRx) >= CORE_FLOW_MIN_BYTES
                if (counterMoved) {
                    frozenTx = tx
                    frozenRx = rx
                    frozenSinceMs = now
                    // Upstream baseline at the freeze start,
                    // every real movement: the old once-per-
                    // heartbeat refresh left the baseline up to
                    // 10 s older than the freeze, so legitimate
                    // pre-freeze movement read as movement
                    // during the freeze and idle phones lost
                    // Zeptun 15 s after traffic stopped
                    // (2026-12-16 logs, both phones).
                    if (!bridgeIsHev) {
                        val upstreamRx = counter(28)
                        val upstreamTx = counter(29)
                        frozenUpstream = if (upstreamRx >= 0L && upstreamTx >= 0L) {
                            upstreamRx + upstreamTx
                        } else {
                            -1L
                        }
                    }
                    frozenTotalsBytes = publishedTotalsBytes()
                    frozenTotalsBridgeHev = bridgeIsHev
                    // Expected-traffic evidence from counters
                    // alone: both directions actually rose
                    // inside the flow timeout before the
                    // freeze. Probe-refreshed timestamps are
                    // synthetic and never count here, so an
                    // idle phone with a long-lived flow and
                    // answering probes signals nothing.
                    val seenRx0 = lastCounterRxMs
                    val seenTx0 = lastCounterTxMs
                    frozenFlowFresh = seenRx0 != null && seenTx0 != null &&
                        now - seenRx0 <= TRAFFIC_FLOW_TIMEOUT_MS &&
                        now - seenTx0 <= TRAFFIC_FLOW_TIMEOUT_MS
                    frozenBlind = false
                    bridgeFailureSignalled = false
                } else if (bridgeSignalDue(now) && frozenSinceMs > 0L &&
                    now - frozenSinceMs >= PING_TIMEOUT_MS &&
                    sessionAlive(gen) && servingPhase() && token == watcherGen.get() &&
                    !switching.get() && !recoveringEntry.get() && !reloading.get()
                ) {
                    val upstreamRxNow = if (bridgeIsHev) -1L else counter(28)
                    val upstreamTxNow = if (bridgeIsHev) -1L else counter(29)
                    // Same busy threshold as totalsMoved, and
                    // fresh flow before the freeze required
                    // for every road: any-movement upstream
                    // bytes are keepalives on an idle phone,
                    // not expected traffic.
                    val upstreamMoved = frozenFlowFresh && frozenUpstream >= 0L &&
                        upstreamRxNow >= 0L && upstreamTxNow >= 0L &&
                        upstreamRxNow + upstreamTxNow - frozenUpstream >
                        SPARE_BUSY_BYTES_PER_SEC
                    val totalsMoved = frozenFlowFresh && frozenTotalsBytes >= 0L &&
                        BridgeVerdictPolicy.totalsMovedLeg(
                            baselineBridgeIsHev = frozenTotalsBridgeHev,
                            bridgeIsHev = bridgeIsHev,
                            totalsDeltaBytes =
                                publishedTotalsBytes() - frozenTotalsBytes,
                            busyThresholdBytes = SPARE_BUSY_BYTES_PER_SEC,
                        )
                    val activeFlows = if (bridgeIsHev) 0L else counter(12) + counter(19)
                    // Active flows alone never condemn the
                    // bridge: open flows idle legitimately,
                    // frozen counters are ordinary quiet and
                    // the probe bypasses the TUN. That weak
                    // leg switched Zeptun to Hev about 15 s
                    // after traffic stopped in every session
                    // (latest23 log 2026-12-28 23:03 and
                    // 23:12 Tehran, weak only, no strong leg).
                    // Only strong movement may probe and signal.
                    val strongExpected = BridgeVerdictPolicy.frozenSuspect(
                        frozenFlowFresh = frozenFlowFresh,
                        upstreamMoved = upstreamMoved,
                        totalsMoved = totalsMoved,
                        activeFlows = activeFlows,
                        probeOk = true,
                    )
                    if (strongExpected) {
                        val replyBefore = lastReplyMs ?: 0L
                        val probeStartedMs = nowMs()
                        sendPing(flowGuard = false)
                        if (!sessionAlive(gen) || token != watcherGen.get()) return
                        val probeOk = (lastReplyMs ?: 0L) > replyBefore &&
                            (lastReplyMs ?: 0L) >= frozenSinceMs
                        if (BridgeVerdictPolicy.frozenSuspect(
                                frozenFlowFresh = frozenFlowFresh,
                                upstreamMoved = upstreamMoved,
                                totalsMoved = totalsMoved,
                                activeFlows = activeFlows,
                                probeOk = probeOk,
                            )
                        ) {
                            if (bridgeIsHev) {
                                // Hev has no bridge to switch
                                // to and the service stands a
                                // running Hev down, so totals
                                // movement alone logs and sets
                                // ping-only judging, never
                                // narrates or signals a switch
                                // that cannot happen. The latch
                                // is Zeptun's discipline all the
                                // same: without it this branch
                                // probed and logged every tick
                                // while frozen. Counter movement
                                // or a bridge change re-arms it,
                                // and the standing freeze
                                // re-logs once per ping timeout.
                                bridgeFailureSignalled = true
                                lastBridgeSignalMs = now
                                frozenBlind = true
                                LivingLog.log(
                                    "NET",
                                    "hev counters frozen while totals move, ping-only judging, no switch",
                                    mapOf(
                                        "totalsDeltaBytes" to
                                            (publishedTotalsBytes() - frozenTotalsBytes).toString(),
                                    ),
                                )
                            } else {
                            val firstSignal = !bridgeFailureSignalled
                            bridgeFailureSignalled = true
                            lastBridgeSignalMs = now
                            frozenBlind = true
                            LivingLog.log(
                                "NET", "bridge counters frozen while probe answers, bridge suspect",
                                mapOf(
                                    "bridge" to if (bridgeIsHev) "hev" else "zeptun",
                                    "frozenMs" to (now - frozenSinceMs).toString(),
                                    "frozenFlowFresh" to frozenFlowFresh.toString(),
                                    "weakExpected" to "false",
                                    "upstreamMoved" to upstreamMoved.toString(),
                                    "totalsMoved" to totalsMoved.toString(),
                                    "activeFlows" to activeFlows.toString(),
                                    "tunDeltaBytes" to ((tx - frozenTx) + (rx - frozenRx)).toString(),
                                    "upstreamDeltaBytes" to if (frozenUpstream >= 0L &&
                                        upstreamRxNow >= 0L && upstreamTxNow >= 0L
                                    ) {
                                        (upstreamRxNow + upstreamTxNow - frozenUpstream).toString()
                                    } else {
                                        "-1"
                                    },
                                    "totalsDeltaBytes" to if (frozenTotalsBytes >= 0L) {
                                        (publishedTotalsBytes() - frozenTotalsBytes).toString()
                                    } else {
                                        "-1"
                                    },
                                    "moveFloorBytes" to CORE_FLOW_MIN_BYTES.toString(),
                                    "busyFloorBytes" to SPARE_BUSY_BYTES_PER_SEC.toString(),
                                    "sinceCounterRxMs" to (lastCounterRxMs?.let { now - it } ?: -1L).toString(),
                                    "sinceCounterTxMs" to (lastCounterTxMs?.let { now - it } ?: -1L).toString(),
                                    "probeMs" to (nowMs() - probeStartedMs).toString(),
                                    "screenOn" to screenOn().toString(),
                                ),
                            )
                            if (firstSignal) {
                                narrate(
                                    BridgeVerdictPolicy.narration(bridgeIsHev),
                                    StepKind.NET, StepTone.WARN,
                                )
                            }
                            runCatching { bridgeFailureListener?.invoke() }
                            if (!sessionAlive(gen) || token != watcherGen.get()) return
                            }
                        }
                    }
                }
            }
            // Bridge liveness, separate from the core probe
            // (slice 2, item 7): Hev reports its own running
            // state; Zeptun has no running query, so counters
            // unreadable for a full Mullvad ping timeout are
            // its death evidence. Either way the service is
            // signalled once per bridge: Zeptun death engages
            // the Hev fallback, Hev death fails closed there.
            // Until then, counter-blind ping-only monitoring
            // below keeps judging the chain; bad counters
            // never skip ticks forever.
            val bridgeDead = if (bridgeIsHev) {
                if (now - lastBridgeDeadCheckMs >= PING_DELAY_MS) {
                    lastBridgeDeadCheckMs = now
                    bridgeDeadCached =
                        runCatching { HevBridge.isRunning() }.getOrNull() == false
                }
                bridgeDeadCached
            } else {
                counterBlind && now - counterBlindSinceMs >= PING_TIMEOUT_MS
            }
            if (bridgeDead && bridgeSignalDue(now) &&
                sessionAlive(gen) && servingPhase() && token == watcherGen.get()
            ) {
                bridgeFailureSignalled = true
                lastBridgeSignalMs = now
                LivingLog.log(
                    "NET", "bridge dead, signalling service",
                    mapOf(
                        "bridge" to if (bridgeIsHev) "hev" else "zeptun",
                        "counterBlind" to counterBlind.toString(),
                        "blindMs" to if (counterBlindSinceMs > 0L) {
                            (now - counterBlindSinceMs).toString()
                        } else {
                            "-1"
                        },
                        "frozenFlowFresh" to frozenFlowFresh.toString(),
                        "screenOn" to screenOn().toString(),
                    ),
                )
                runCatching { bridgeFailureListener?.invoke() }
                if (!sessionAlive(gen) || token != watcherGen.get()) return
            }
            var countersReset = false
            if (countersReadable) {
                if (counterBaselinePending) {
                    // First readable tick after monitoring
                    // (re)starts adopts the cumulative
                    // counters as the baseline and skips
                    // evaluation, Mullvad's counter-reset
                    // shape: bytes moved before this watcher
                    // are not fresh traffic for it.
                    netRx = rx
                    netTx = tx
                    counterBaselinePending = false
                    countersReset = true
                } else if (rx < netRx || tx < netTx) {
                    // Mullvad: counters were reset, adopt and
                    // skip this tick's evaluation.
                    netRx = rx
                    netTx = tx
                    countersReset = true
                } else {
                    if (rx > netRx) {
                        lastSeenRxMs = now
                        lastCounterRxMs = now
                        lastReceivedFlowMs = now
                    }
                    if (bulkRxBaselineBytes < 0L ||
                        now - bulkRxBaselineMs >= PING_TIMEOUT_MS
                    ) {
                        bulkRxBaselineBytes = rx
                        bulkRxBaselineMs = now
                    } else if (rx - bulkRxBaselineBytes >= CORE_FLOW_MIN_BYTES) {
                        lastBulkCounterRxMs = now
                        bulkRxBaselineBytes = rx
                        bulkRxBaselineMs = now
                    }
                    if (tx > netTx) {
                        lastSeenTxMs = now
                        lastCounterTxMs = now
                    }
                    netRx = rx
                    netTx = tx
                }
            }
            if (!countersReset) {
                val pingTimeoutMs = if (connecting) {
                    var timeout = INITIAL_ESTABLISH_TIMEOUT_MS
                    repeat(retryAttempt) { if (timeout < PING_TIMEOUT_MS) timeout *= ESTABLISH_TIMEOUT_MULTIPLIER }
                    minOf(timeout, PING_TIMEOUT_MS)
                } else {
                    PING_TIMEOUT_MS
                }

                // Mullvad evaluateConnection, order and
                // conditions copied, with the approved
                // adaptation, widened 2026-12-13 on device
                // evidence: heartbeat suspends while received
                // traffic flows fresh, because received bytes
                // are round-trip proof the chain carries the
                // main flow, and a probe beside it competes
                // with that flow through the serving exit.
                // Download-heavy flow often leaves upload
                // stale past the flow timeout; the old
                // both-directions rule pinged beside it every
                // heartbeat interval. Upload-only flow earns
                // its ping still: sent bytes prove nothing
                // about the return road, Mullvad's inbound
                // timeout shape. Counter timestamps only,
                // never probe-refreshed seen timestamps, so a
                // probe can never manufacture its own proof.
                // Core downlink freshness allows the ping
                // timeout because stats publish at most every
                // five seconds screen-off. Mullvad's idle
                // suspension stands beside it.
                val counterRxSeen = lastCounterRxMs
                val coreDownSeenEval = lastCoreDownMs
                // Suspicion outstanding cancels flow proof: a
                // ping unanswered past Mullvad's heartbeat
                // reply timeout means trickle bytes are
                // retries, not life, and the retry and
                // ping-timeout evaluations below must run.
                val pingUnanswered = watcherSuspicion ||
                    (lastRequestMs != null &&
                        (lastReplyMs == null || lastRequestMs!! > lastReplyMs!!) &&
                        now - lastRequestMs!! >= HEARTBEAT_REPLY_TIMEOUT_MS)
                val receivedFresh = !pingUnanswered && (
                    (counterRxSeen != null && now - counterRxSeen <= TRAFFIC_FLOW_TIMEOUT_MS) ||
                        (coreDownSeenEval != null && now - coreDownSeenEval <= PING_TIMEOUT_MS)
                    )
                val evaluation = if (connecting) {
                    when {
                        receivedFresh ->
                            WatchEvaluation.SUSPEND_HEARTBEAT
                        now - timeoutReferenceMs >= pingTimeoutMs ->
                            WatchEvaluation.PING_TIMEOUT
                        lastRequestMs == null ->
                            WatchEvaluation.SEND_INITIAL_PING
                        now - lastRequestMs!! >= PING_DELAY_MS ->
                            WatchEvaluation.SEND_NEXT_PING
                        else -> WatchEvaluation.OK
                    }
                } else if (counterBlind || frozenBlind) {
                    val lastRequest = lastRequestMs
                    val lastReply = lastReplyMs
                    when {
                        receivedFresh ->
                            WatchEvaluation.SUSPEND_HEARTBEAT
                        now - timeoutReferenceMs >= pingTimeoutMs ->
                            WatchEvaluation.PING_TIMEOUT
                        lastRequest == null ->
                            WatchEvaluation.SEND_INITIAL_PING
                        lastReply != null &&
                            lastRequest - lastReply >= HEARTBEAT_REPLY_TIMEOUT_MS &&
                            now - lastRequest >= PING_DELAY_MS ->
                            WatchEvaluation.RETRY_HEARTBEAT_PING
                        now - lastRequest >= HEARTBEAT_PING_INTERVAL_MS ->
                            WatchEvaluation.SEND_HEARTBEAT_PING
                        else -> WatchEvaluation.OK
                    }
                } else {
                    val lastRequest = lastRequestMs
                    val seenRx = lastSeenRxMs
                    val seenTx = lastSeenTxMs
                    when {
                        receivedFresh ->
                            WatchEvaluation.SUSPEND_HEARTBEAT
                        now - timeoutReferenceMs >= pingTimeoutMs &&
                            (!heartbeatSuspended || pingUnanswered) ->
                            WatchEvaluation.PING_TIMEOUT
                        lastRequest == null ->
                            WatchEvaluation.SEND_INITIAL_PING
                        lastReplyMs != null &&
                            lastRequest - lastReplyMs!! >= HEARTBEAT_REPLY_TIMEOUT_MS &&
                            now - lastRequest >= PING_DELAY_MS &&
                            (!heartbeatSuspended || pingUnanswered) ->
                            WatchEvaluation.RETRY_HEARTBEAT_PING
                        seenRx == null || seenTx == null ->
                            WatchEvaluation.OK
                        else -> {
                            val sincePing = now - lastRequest
                            val rxElapsed = now - seenRx
                            val txElapsed = now - seenTx
                            when {
                                sincePing >= HEARTBEAT_PING_INTERVAL_MS &&
                                    txElapsed <= TRAFFIC_FLOW_TIMEOUT_MS ->
                                    WatchEvaluation.SEND_HEARTBEAT_PING
                                sincePing >= HEARTBEAT_PING_INTERVAL_MS && !heartbeatSuspended ->
                                    WatchEvaluation.SUSPEND_HEARTBEAT
                                sincePing >= PING_DELAY_MS &&
                                    (txElapsed >= TRAFFIC_TIMEOUT_MS ||
                                        rxElapsed >= TRAFFIC_TIMEOUT_MS) ->
                                    WatchEvaluation.TRAFFIC_TIMEOUT
                                sincePing >= PING_DELAY_MS &&
                                    seenTx > seenRx &&
                                    rxElapsed >= INBOUND_TRAFFIC_TIMEOUT_MS ->
                                    WatchEvaluation.INBOUND_TRAFFIC_TIMEOUT
                                else -> WatchEvaluation.OK
                            }
                        }
                    }
                }

                lastEvaluation = evaluation.name
                when (evaluation) {
                    WatchEvaluation.OK -> {}
                    WatchEvaluation.SUSPEND_HEARTBEAT -> {
                        // Mullvad suspendHeartbeat: the flag
                        // alone, timeout reference untouched.
                        // Received-flow suspension also ends
                        // the connecting state: flow is the
                        // establishment proof a ping would
                        // have given.
                        connecting = false
                        if (!heartbeatSuspended) {
                            heartbeatSuspended = true
                            LivingLog.log("NET", "watcher heartbeat suspended")
                        }
                    }
                    WatchEvaluation.PING_TIMEOUT -> {
                        retryAttempt++
                        // Flowing means counters rose, not
                        // probe-refreshed timestamps. TUN
                        // counters prove phone traffic; core
                        // totals prove guest traffic through
                        // the LAN proxy, which never touches
                        // the TUN. Either both-direction flow
                        // protects the entry from condemnation
                        // and lets the exit trace decide.
                        val seenRx = lastBulkCounterRxMs
                        val seenTx = lastCounterTxMs
                        val tunFlowing = !counterBlind && !frozenBlind &&
                            seenRx != null && seenTx != null &&
                            now - seenRx <= PING_TIMEOUT_MS &&
                            now - seenTx <= TRAFFIC_FLOW_TIMEOUT_MS
                        val coreDownSeen = lastCoreDownMs
                        val coreUpSeen = lastCoreUpMs
                        val coreFlowing = coreDownSeen != null && coreUpSeen != null &&
                            now - coreDownSeen <= PING_TIMEOUT_MS &&
                            now - coreUpSeen <= PING_TIMEOUT_MS
                        val flowingBothFresh = tunFlowing || coreFlowing
                        try {
                            handleStallVerdict(gen, token, retryAttempt, flowingBothFresh)
                        } catch (e: Throwable) {
                            // A throwing verdict is logged and
                            // monitoring restarts fresh; the
                            // watcher itself never dies on it.
                            LivingLog.log(
                                "NET", "stall verdict threw, watcher restarting monitoring",
                                mapOf(
                                    "error" to LivingLog.redact(
                                        (e.message ?: e.javaClass.simpleName).take(512),
                                    ),
                                ),
                            )
                        }
                        if (!sessionAlive(gen)) return
                        restartMonitoring()
                    }
                    else -> {
                        if (heartbeatSuspended) {
                            heartbeatSuspended = false
                            // Mullvad's timeout reference moves
                            // on reply only. Resuming under an
                            // unanswered ping must not restart
                            // the verdict clock, or trickle
                            // suspend-resume cycles postpone the
                            // verdict forever.
                            if (!pingUnanswered) timeoutReferenceMs = now
                            LivingLog.log("NET", "watcher heartbeat resumed")
                        }
                        LivingLog.log(
                            "NET", "watcher evaluation",
                            mapOf(
                                "evaluation" to evaluation.name,
                                "batchGen" to gen.toString(),
                                "loopWatcherToken" to token.toString(),
                                "txTotalBytes" to tx.toString(),
                                "rxTotalBytes" to rx.toString(),
                                "connecting" to connecting.toString(),
                                "counterBlind" to counterBlind.toString(),
                                "frozenBlind" to frozenBlind.toString(),
                            ),
                        )
                        sendPing()
                        if (!sessionAlive(gen)) return
                    }
                }
            }
            maybeLogTickSummary(nowMs())
            lastTickEndMs = nowMs()
            try {
                Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
            } catch (e: InterruptedException) {
                maybeLogTickSummary(nowMs(), force = true)
                LivingLog.log(
                    "NET", "stall watcher loop exit, interrupted",
                    mapOf(
                        "batchGen" to gen.toString(),
                        "loopWatcherToken" to token.toString(),
                        "tickSeq" to tickSeq.toString(),
                    ) + stateFields(),
                )
                return
            }
        }
        maybeLogTickSummary(nowMs(), force = true)
        LivingLog.log(
            "NET", "stall watcher loop exit",
            mapOf(
                "batchGen" to gen.toString(), "loopWatcherToken" to token.toString(),
                "sessionAlive" to sessionAlive(gen).toString(),
                "servingPhase" to servingPhase().toString(),
                "tickSeq" to tickSeq.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
    }

    /**
     * Stall verdict, entry versus exit distinguished first
     * (audit C1, slice 2 items 6 and 9): the entry alone is
     * probed through its own SOCKS by every witness
     * CoreManager.entryAlive holds, never one trace fetch.
     * Entry dead: restart entry, keep exit, unless the last
     * verdict already restarted the entry and the stall
     * returned anyway; then the verdict alternates to an
     * exit switch, so a wrong entry call cannot loop entry
     * restarts while the exit leg is dead. Entry alive,
     * exit dead: pinned stays, otherwise checked switch.
     * Flowing traffic in both directions is not switched on
     * a generate_204 failure alone: the exit trace through
     * the serving SOCKS must also fail before the switch,
     * and a landed trace clears the suspicion instead.
     * Single-flight with every other switch (audit H1).
     * Ownership gate (slice 1): the verdict captures the
     * ownership epoch and the serving config; if a switch,
     * recovery or handover served meanwhile, the verdict is
     * stale and drops, it never switches away from a config
     * it did not judge. PattNG ReloadOutcome.goesOn copied in
     * spirit, epoch identity as the named adaptation.
     */
    private fun handleStallVerdict(
        gen: Int,
        token: Int,
        retryAttempt: Int,
        flowingBothFresh: Boolean,
    ) {
        // Verdict token guard: only the watcher that judged
        // may act, and only while it is still the current
        // watcher. A replaced or stopped watcher's verdict
        // drops at every checkpoint below, before any entry
        // restart or exit switch, PattNG ReloadOutcome.goesOn
        // with the watcher token as the identity.
        fun verdictCurrent(): Boolean =
            sessionAlive(gen) && token == watcherGen.get() &&
                !Thread.currentThread().isInterrupted
        val epoch = ownershipEpoch.get()
        val current = activeCandidate
        if (!verdictCurrent()) {
            LivingLog.log("NET", "watcher verdict stale, watcher replaced or stopped, dropped")
            return
        }
        if (!tunUp) {
            // PROVING before TUN up is not serving: no
            // verdict, no entry restart, no switch may race
            // the connect or the TUN raise. The watcher
            // starts at TUN up and judges from there.
            LivingLog.log("NET", "watcher verdict deferred, tun not up yet")
            return
        }
        if (networkDown || reloading.get() || recoveringEntry.get() ||
            networkShitWaiting.get()
        ) {
            LivingLog.log("NET", "watcher verdict deferred, network down or rebuild under way")
            return
        }
        if (switching.get()) {
            // Single-flight against a user switch: no entry
            // witness probes and no Aether restart under its
            // 16-wide batch. The stall intent queues behind
            // it and drains only if suspicion still stands.
            LivingLog.log("NET", "switch already under way, watcher verdict queued behind it")
            queueStallSwitch(gen, epoch)
            return
        }
        // Incident bound: verdicts already spent in this
        // incident with no healthy reply or proof between
        // them fail honestly instead of scanning forever.
        // A pinned exit never reaches the scan and is
        // exempt, the pin check below stands for it.
        val pinnedNow = current != null && appContext != null &&
            SavedExits.pinned(appContext!!) == current.raw
        if (!pinnedNow && incidentVerdicts >= INCIDENT_MAX_VERDICTS) {
            // Incident bound spent after repeated verdicts:
            // the outside witness decides whether this is a
            // shitty network to wait out or a stall to fail
            // honestly. Waiting blocks this watcher thread,
            // so heartbeat and probing suspend with it, one
            // state, no competing probes. Recovery resets
            // the incident inside the wait and the watcher
            // resumes judging from a clean slate.
            when (witnessAndWait(gen, "stall incident bound spent")) {
                ShitWait.RECOVERED, ShitWait.NETWORK_DOWN -> return
                ShitWait.SESSION_ENDED -> return
                ShitWait.ONLINE_FAULT_OURS -> Unit
            }
            LivingLog.log(
                "NET", "stall incident bound spent, failing honestly",
                mapOf("verdicts" to incidentVerdicts.toString()),
            )
            narrate("Exit stalled, giving up", StepKind.NET, StepTone.BAD)
            setPhase(Phase.FAILED, "Exit stalled")
            val listener = reloadFailureListener
            if (listener != null) listener() else shutdown(preserveFailure = true)
            return
        }
        if (!pinnedNow) {
            incidentVerdicts++
            if (incidentBudget == null) incidentBudget = ScanBudget()
            noteIncidentBaseline()
        }
        // WARP-only stall: there is no exit to switch, the
        // entry is the exit, so every stall verdict is entry
        // recovery, ghost condemnation inside it included.
        if (isWarpOnly() || warpServingActive) {
            lastVerdictWasEntry = true
            LivingLog.log(
                "NET", "watcher verdict: warp only stall, entry recovery",
                mapOf("retryAttempt" to retryAttempt.toString()),
            )
            recoverEntry(
                gen, "Entry down, reconnecting", epoch, token,
                forgetRememberedGateway = false,
            )
            return
        }
        // Probe budget: verdict probes outrank spare
        // probing, cancelled and awaited bounded before
        // the witnesses run.
        cancelSpareProbes(await = true, reason = "stall verdict witnesses")
        // Flowing traffic protection, before any entry
        // condemnation: traffic fresh in both directions is
        // proof the chain carries user traffic, so no entry
        // witness failure restarts the entry under it. The
        // exit trace through the serving SOCKS decides: a
        // landed trace clears the suspicion, a failed trace
        // switches the exit, never the entry.
        if (flowingBothFresh) {
            val trace = gatedTrace()
            if (trace.gateBusy) {
                // No proof was attempted; the verdict defers
                // and the incident verdict is refunded, a busy
                // gate condemns neither entry nor exit.
                if (!pinnedNow) incidentVerdicts = (incidentVerdicts - 1).coerceAtLeast(0)
                LivingLog.log("NET", "watcher verdict deferred, probe gate busy for exit trace")
                return
            }
            val proof = trace.proof
            if (!verdictCurrent() || !owns(gen, epoch) || activeCandidate?.raw != current?.raw) {
                LivingLog.log("NET", "watcher verdict stale, ownership moved during exit proof")
                return
            }
            if (proof != null) {
                if (pollCondemnedPeer(gen, "watcher flowing trace")) {
                    watcherSuspicion = true
                    return
                }
                exitIp = proof.ip
                exitCountry = proof.country
                watcherSuspicion = false
                lastVerdictWasEntry = null
                // Small proof: stall resets, ghost stands
                // until bulk RX clears it.
                resetStallIncident()
                LivingLog.log(
                    "NET",
                    "traffic flowing and exit proven, entry not condemned, no switch",
                    mapOf("ip" to redactedIp(proof.ip), "loc" to proof.country),
                )
                fireStateListener()
                return
            }
            noteIncidentBaseline()
            incidentTraceFailures++
            LivingLog.log(
                "NET",
                "traffic flowing but exit trace failed, switching exit, entry not restarted",
                mapOf(
                    "traceLegs" to trace.legs,
                    "traceFailures" to incidentTraceFailures.toString(),
                    "coreDownDeltaBytes" to incidentCoreDownDeltaBytes().toString(),
                    "bulkReceivedFresh" to "true",
                    "entryEscalated" to entryEscalatedInIncident.toString(),
                ),
            )
            lastVerdictWasEntry = false
        } else {
            // Entry process not running is plain recovery:
            // no witness, no classification, no condemnation.
            if (!entryRunning()) {
                lastVerdictWasEntry = true
                LivingLog.log(
                    "NET",
                    "watcher verdict: entry process not running, plain entry recovery, no classification",
                    mapOf("retryAttempt" to retryAttempt.toString()),
                )
                recoverEntry(
                    gen, "Entry down, reconnecting", epoch, token,
                    forgetRememberedGateway = false,
                )
                return
            }
            val witness = entryAliveWitnessDetail()
            if (witness.alive == null) {
                // DEFER refunds the verdict and moves nothing.
                if (!pinnedNow) incidentVerdicts = (incidentVerdicts - 1).coerceAtLeast(0)
                LivingLog.log("NET", "watcher verdict deferred, probe gate busy for entry witness")
                return
            }
            val entryAlive = witness.alive
            if (!verdictCurrent() || !owns(gen, epoch) || activeCandidate?.raw != current?.raw) {
                LivingLog.log("NET", "watcher verdict stale, ownership moved during entry probe")
                return
            }
            if (switching.get()) {
                LivingLog.log("NET", "user switch started during verdict probes, verdict queued")
                queueStallSwitch(gen, epoch, verdictSpent = !pinnedNow)
                return
            }
            if (entryAlive) {
                // ENTRY_ALIVE switches the exit.
                val action = GhostEntryGuard.watcherAction(
                    entryAlive = true,
                    verdict = GhostEntryGuard.Verdict.ENTRY_ALIVE,
                    condemnSucceeded = false,
                    alreadyCondemned = false,
                    lastVerdictWasEntry = lastVerdictWasEntry == true,
                )
                LivingLog.log(
                    "NET", "watcher verdict: entry alive, switching exit",
                    mapOf("action" to action.name, "retryAttempt" to retryAttempt.toString()),
                )
                lastVerdictWasEntry = false
            } else {
                // Bound strong shape only: the last completed
                // cluster refill or teardown batch, same
                // combination and epoch. No batch, no shape,
                // restart without condemning. The watcher
                // never fabricates a zero shape.
                val batch = lastBatchEvidence
                val comboNow = AetherSupervisor.currentCombination()
                val boundStrong = batch.batchRan && batch.strongZeroShape &&
                    batch.capture?.sessionGen == gen &&
                    batch.capture?.combination == comboNow &&
                    batch.capture?.ownershipEpoch == epoch &&
                    batch.capture?.networkKey == AetherSupervisor.networkKey
                var verdict = GhostEntryGuard.Verdict.NO_VERDICT
                var condemnResult: CondemnResult? = null
                var outsideVerdict: NetworkWitness.Verdict? = null
                var deferReason: String? = null
                if (boundStrong) {
                    val outcome = classifyGhost(
                        gen, batch.binding(),
                        reason = "watcher entry dead verdict",
                        knownEntryWitness = false,
                        knownEntryLegs = witness.legs,
                    )
                    verdict = outcome.verdict
                    outsideVerdict = outcome.outside
                    deferReason = outcome.deferReason
                    if (verdict == GhostEntryGuard.Verdict.GHOST) {
                        condemnResult = condemnGhostCombination(
                            "watcher entry dead verdict", outcome.binding,
                        )
                        if (condemnResult == CondemnResult.BUDGET_SPENT && ghostRoadJam()) {
                            roadJamWait(gen)
                        }
                    }
                } else {
                    LivingLog.log(
                        "NET",
                        "watcher verdict: entry dead, no bound strong shape, restart without condemning",
                        mapOf(
                            "batchKind" to batch.kind,
                            "batchRan" to batch.batchRan.toString(),
                            "tested" to batch.tested.toString(),
                            "proved" to batch.proved.toString(),
                            "poolSize" to batch.poolSize.toString(),
                        ),
                    )
                }
                val action = GhostEntryGuard.watcherAction(
                    entryAlive = false,
                    verdict = verdict,
                    condemnSucceeded = condemnResult == CondemnResult.CONDEMNED,
                    alreadyCondemned = condemnResult == CondemnResult.ALREADY_CONDEMNED,
                    lastVerdictWasEntry = lastVerdictWasEntry == true,
                )
                LivingLog.log(
                    "NET", "watcher verdict action",
                    mapOf(
                        "action" to action.name,
                        "verdict" to verdict.name,
                        "deferReason" to (deferReason ?: "none"),
                        "condemn" to (condemnResult?.name ?: "none"),
                        "boundStrong" to boundStrong.toString(),
                        "retryAttempt" to retryAttempt.toString(),
                    ),
                )
                when (action) {
                    GhostEntryGuard.WatcherAction.WAIT_OUTSIDE -> {
                        witnessAndWait(
                            gen, "watcher ghost check, outside dead",
                            preJudged = outsideVerdict,
                        )
                        return
                    }
                    GhostEntryGuard.WatcherAction.DEFER -> {
                        if (deferReason == "stale-evidence") {
                            // The batch shape aged out or the
                            // core revalidated after it: nobody
                            // is condemned on that shape, and
                            // refunding would judge the same
                            // stale batch every verdict forever.
                            // Fall through to the switch road,
                            // whose fresh batch gathers shape
                            // on the standing incarnation and
                            // can condemn it fresh. The verdict
                            // stays spent; the switch budget is
                            // the incident budget.
                            lastVerdictWasEntry = false
                        } else {
                            if (!pinnedNow) {
                                incidentVerdicts =
                                    (incidentVerdicts - 1).coerceAtLeast(0)
                            }
                            return
                        }
                    }
                    GhostEntryGuard.WatcherAction.RECOVER_ENTRY -> {
                        val flip = condemnFlipAllowed(verdict, condemnResult)
                        lastVerdictWasEntry = true
                        recoverEntry(
                            gen, "Entry down, reconnecting", epoch, token,
                            forgetRememberedGateway = flip,
                        )
                        return
                    }
                    GhostEntryGuard.WatcherAction.SWITCH_EXIT -> {
                        // Second verdict alternates only after
                        // fresh classification above, never by
                        // bypassing it.
                        lastVerdictWasEntry = false
                    }
                }
            }
        }
        // Pin check before consuming spares or a batch: a pin
        // set at any point up to here aborts the switch
        // cleanly, spares untouched.
        val context = appContext
        if (current != null && context != null && SavedExits.pinned(context) == current.raw) {
            LivingLog.log(
                "NET", "watcher ping timeout, config pinned, watcher stays",
                mapOf("name" to current.name, "retryAttempt" to retryAttempt.toString()),
            )
            narrate("Exit stalled, pinned", StepKind.NET, StepTone.WARN)
            return
        }
        if (!verdictCurrent() || !owns(gen, epoch)) {
            LivingLog.log("NET", "watcher verdict stale before switch, dropped")
            return
        }
        LivingLog.log(
            "NET", "watcher ping timeout, exit not answering, switching",
            mapOf("name" to (current?.name ?: ""), "retryAttempt" to retryAttempt.toString()),
        )
        if (!switching.compareAndSet(false, true)) {
            LivingLog.log("NET", "switch already under way, watcher verdict queued behind it")
            queueStallSwitch(gen, epoch, verdictSpent = !pinnedNow)
            return
        }
        try {
            switchChecked(
                gen, epoch, token, incidentBudget ?: ScanBudget(),
                verdictSpent = !pinnedNow,
            )
        } finally {
            if (gen == sessionGen.get()) switching.set(false)
            drainPendingSwitch(gen)
        }
    }

    /** Exit trace outcome: proof, or gate busy as its own fact, never read as proof failure. */
    private data class TraceOutcome(
        val proof: CoreManager.ExitProof?,
        val gateBusy: Boolean,
        val legs: String = "trace:not-run",
    )

    private fun gatedTrace(): TraceOutcome {
        val got = acquireProbePermitsTimed(1, PING_DELAY_MS, "exit trace proof")
        if (!got) return TraceOutcome(null, gateBusy = true, legs = "trace:gate-busy")
        return try {
            val (proof, legs) = CoreManager.fetchTraceLegs(
                CoreManager.SOCKS_PORT, TRAFFIC_FLOW_TIMEOUT_MS.toInt(),
            )
            TraceOutcome(
                proof,
                gateBusy = false,
                legs = legs.joinToString(",") { it.text }
                    .ifEmpty { "trace:no-legs" },
            )
        } catch (e: Throwable) {
            LivingLog.log(
                "NET", "exit trace threw, counted no proof",
                mapOf(
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                ),
            )
            TraceOutcome(null, gateBusy = false)
        } finally {
            releaseProbePermits(1, "exit trace proof")
        }
    }

    /**
     * Aether process died on its own (audit C1). The
     * supervisor already gates mid-start and mid-rotation
     * deaths; here a death during a claimed reload or entry
     * recovery is that owner's work, never a second recovery.
     */
    // ------------------------------------------------------ entry recovery
    // Death, ghost escape and handover all rebuild through the same
    // serialized road: restart entry under the standing avoidance,
    // re-serve the current exit, re-prove, refill spares inside the
    // rebuild. One owner at a time; rivals coalesce or owe the work.

    private fun onEntryDied(gen: Int) {
        if (sessionAlive(gen)) entrySpawnGen.incrementAndGet()
        if (!sessionAlive(gen) || !servingPhase() || networkDown) return
        if (!tunUp) {
            // Death before TUN up is owed work for TUN up,
            // never a recovery racing the connect or the
            // TUN raise.
            entryRestartPending.set(true)
            LivingLog.log("NET", "entry died before tun up, restart owed at tun up")
            return
        }
        if (reloading.get() || recoveringEntry.get()) {
            LivingLog.log("NET", "entry death inside recovery or reload, owner handles it")
            return
        }
        if (switching.get()) {
            // Never restart Aether under a user switch
            // batch: the restart is owed and drains after
            // the switch ends.
            entryRestartPending.set(true)
            LivingLog.log("NET", "entry died during switch, restart owed after it")
            return
        }
        val epoch = ownershipEpoch.get()
        LivingLog.log("NET", "entry process died while connected, recovering")
        thread(name = "wayout-entry-recovery", isDaemon = true) {
            recoverEntry(gen, "Entry died, reconnecting", epoch)
            if (sessionAlive(gen) && servingPhase() && !networkDown) startWatcher(gen, "entry death recovery finished")
        }
    }

    /** Single-flight entry recovery (slice 1): one owner at a time. */
    private val recoveringEntry = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Entry recovery: restart Aether fresh, re-serve the same
     * exit config, re-prove. Serialized on rebuildLock with
     * switches and handover, and single-flight: a second
     * caller coalesces into the running recovery instead of
     * queueing a rival restart behind it. The serving config
     * is recaptured inside rebuildLock, so a switch that
     * served while recovery waited is the config re-served,
     * never the stale one captured outside. Honest phase on
     * failure: FAILED plus service stop, never connected
     * looking dead (C1/H7), unless the device network is
     * down, which waits quietly for its return instead of
     * stopping the service fail-open (slice 1).
     */
    private fun recoverEntry(
        gen: Int,
        narrationText: String,
        epoch: Int = ownershipEpoch.get(),
        verdictToken: Int = -1,
        forgetRememberedGateway: Boolean = false,
    ): Boolean = try {
        recoverEntryInner(gen, narrationText, epoch, verdictToken, forgetRememberedGateway)
    } catch (e: Throwable) {
        // A throwing recovery never kills the watcher or the
        // session while a picked config exists (finding 7).
        LivingLog.log(
            "NET", "entry recovery threw, watcher restarting",
            mapOf(
                "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
            ),
        )
        if (sessionAlive(gen) && servingPhase() && tunUp && !networkDown) {
            startWatcher(gen, "entry recovery threw")
        }
        false
    }

    private fun recoverEntryInner(
        gen: Int,
        narrationText: String,
        epoch: Int = ownershipEpoch.get(),
        verdictToken: Int = -1,
        forgetRememberedGateway: Boolean = false,
    ): Boolean {
        val context = appContext ?: return false
        if (!sessionAlive(gen) ||
            (activeCandidate == null && !isWarpOnly() && !warpServingActive)
        ) {
            return false
        }
        if (verdictToken >= 0 && verdictToken != watcherGen.get()) {
            LivingLog.log("NET", "entry recovery stale, watcher replaced, dropped")
            return false
        }
        if (reloading.get()) {
            LivingLog.log("NET", "entry recovery coalesced into handover reload")
            return true
        }
        if (!tunUp) {
            entryRestartPending.set(true)
            LivingLog.log("NET", "entry recovery owed at tun up, not racing connect")
            return true
        }
        if (switching.get()) {
            entryRestartPending.set(true)
            LivingLog.log("NET", "entry recovery owed after switch, not under its batch")
            return true
        }
        if (!recoveringEntry.compareAndSet(false, true)) {
            LivingLog.log("NET", "entry recovery already under way, coalesced")
            return true
        }
        cancelSpareProbes(await = true, reason = "entry recovery")
        // Bounded recovery: the same watchdog shape as the
        // handover reload, two Aether attempt budgets, so no
        // recovery hunts forever behind an honest phase.
        val recoveryDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = scheduleWatchdog(RELOAD_BUDGET_MS) {
            if (!recoveryDone.get() && sessionAlive(gen) && !networkDown) {
                timedOut.set(true)
                LivingLog.log("NET", "entry recovery budget spent, cancelling entry start")
                narrate("Reconnect timed out", StepKind.NET, StepTone.WARN)
                stopEntryIfOwned(gen, "entry recovery budget spent")
            }
        }
        try {
            pingMs = -1
            var ok = false
            var stale = false
            var ghostWaitOutside: NetworkWitness.Verdict? = null
            withRebuildLock("rebuild") {
                if (!sessionAlive(gen)) return@withRebuildLock
                if (epoch != ownershipEpoch.get() ||
                    (verdictToken >= 0 && verdictToken != watcherGen.get())
                ) {
                    // A newer owner served meanwhile; recovery
                    // of the old ground would undo it. The
                    // entry is checked by that owner's proof
                    // and the watcher, so drop quietly.
                    stale = true
                    return@withRebuildLock
                }
                if (networkDown) {
                    entryPausedOffline = true
                    return@withRebuildLock
                }
                // Recapture inside the lock (slice 1). WARP
                // serving recaptures as no candidate at all.
                val current = activeCandidate
                if (current == null && !isWarpOnly() && !warpServingActive) {
                    return@withRebuildLock
                }
                // Honest phase during the recovery blackhole:
                // not CONNECTED, no old exit identity shown,
                // until the re-serve proves again. Existing
                // phases only, PROVING is the blackhole phase.
                exitIp = ""
                exitCountry = ""
                clearCleanness()
                if (phase == Phase.CONNECTED) {
                    setPhase(Phase.PROVING, narrationText)
                } else {
                    narrate(narrationText, StepKind.ENTRY, StepTone.WARN)
                }
                staleSpares("entry recovery")
                clearDeadMemory("entry recovery")
                // Ghost escape inside recovery: only the
                // full three-leg verdict condemns (cluster
                // refill proving none, entry witness dead,
                // outside witness answering), then the next
                // start progresses peer, scan, name. Local
                // rounds are a safety; the shared incident
                // budget is the total bound, and the recovery
                // watchdog bounds the time.
                var ghostRounds = 0
                var flipAuthorized = forgetRememberedGateway
                while (true) {
                    noteNetworkKey(context)
                    val startFlip = flipAuthorized
                    flipAuthorized = false
                    if (!startEntryOwned(
                            gen, context, "entry recovery",
                            forgetRememberedGateway = startFlip,
                        )
                    ) {
                        LivingLog.log("NET", "entry recovery restart failed")
                        break
                    }
                    if (!sessionAlive(gen)) {
                        stopEntryIfOwned(gen, "entry recovery finished after session ended")
                        break
                    }
                    lastFillEvidence = BatchEvidence.empty("fill")
                    if (current == null || isWarpOnly()) {
                        // WARP recovery: no spares, no exit
                        // re-serve, the entry re-proves as the
                        // exit itself. A proof failure on a
                        // ghost entry condemns and escapes
                        // flipped, bounded like the chained
                        // ghost loop below.
                        ok = serveWarpLocked(
                            gen, "Entry reconnected", StepTone.GOOD,
                            requireProof = false,
                        )
                        if (!ok || networkDown || !sessionAlive(gen)) break
                        if (exitIp.isNotEmpty()) break
                        if (ghostRounds >= INCIDENT_MAX_VERDICTS) break
                        if (!warpGhostEscape(gen, "warp recovery proof failed")) break
                        ghostRounds++
                        flipAuthorized = true
                        staleSpares("warp recovery ghost escape")
                        clearDeadMemory("warp recovery ghost escape")
                        continue
                    }
                    if (!isPinned() && spareCount() < SPARE_TARGET && !networkDown) {
                        // Refill probes only beside a confirmed
                        // teardown; an unconfirmed stop skips
                        // the refill and the serve below
                        // restarts serving through its own
                        // stop-first road.
                        if (stopServingForTeardown("entry recovery spare refill")) {
                            narrate("Checking spare exits", StepKind.POOL)
                            fillSpares(
                                gen, deadlineMs = PING_TIMEOUT_MS,
                                refillWindow = true, excludeRaw = current.raw,
                            )
                        }
                    }
                    ok = serveCheckedLocked(
                        gen, current, null, "Entry reconnected", StepTone.GOOD,
                        guardPin = false, requireProof = false,
                    )
                    if (!ok || networkDown || !sessionAlive(gen)) break
                    val classified = classifyServeGhost(
                        gen, "recovery serve proof failed",
                    )
                    if (classified.verdict == GhostEntryGuard.Verdict.WAIT_OUTSIDE) {
                        ghostWaitOutside = classified.outside
                        break
                    }
                    // Entry alive, deferred or no shape: nobody
                    // is condemned and the watcher judges the
                    // unproven serve from here.
                    if (classified.verdict != GhostEntryGuard.Verdict.GHOST ||
                        ghostRounds >= INCIDENT_MAX_VERDICTS
                    ) {
                        break
                    }
                    ghostRounds++
                    val fill = lastServeEvidence?.fill ?: lastFillEvidence
                    LivingLog.log(
                        "NET", "recovery entry greeted but carries nothing, ghost escape",
                        mapOf(
                            "carrier" to (AetherSupervisor.runningCarrier?.type ?: "none"),
                            "refillTested" to fill.tested.toString(),
                            "refillProved" to fill.proved.toString(),
                            "refillPoolSize" to fill.poolSize.toString(),
                            "ghostRounds" to ghostRounds.toString(),
                        ),
                    )
                    // A refused condemnation (stale evidence or
                    // shared budget spent) never flips blind:
                    // flipping without avoidance could oscillate
                    // back to the remembered ghost. An already
                    // condemned duplicate escapes on the
                    // standing avoidance, recording nothing.
                    val condemnResult = condemnGhostCombination(
                        "recovery serve proof failed", classified.binding,
                    )
                    if (!condemnFlipAllowed(classified.verdict, condemnResult)) {
                        if (condemnResult == CondemnResult.BUDGET_SPENT &&
                            ghostRoadJam()
                        ) {
                            roadJamWait(gen)
                        }
                        break
                    }
                    flipAuthorized = true
                    staleSpares("entry recovery ghost escape")
                    clearDeadMemory("entry recovery ghost escape")
                }
            }
            if (stale) {
                LivingLog.log("NET", "entry recovery stale, ownership moved, dropped")
                return true
            }
            if (ghostWaitOutside != null && sessionAlive(gen) && !networkDown) {
                // Ghost shape but the outside road is dead too:
                // wait it out (watchdog disarmed first), then
                // the owed restart runs fresh. Nobody was
                // condemned.
                recoveryDone.set(true)
                when (witnessAndWait(
                    gen, "recovery ghost check, outside dead",
                    preJudged = ghostWaitOutside,
                )) {
                    ShitWait.RECOVERED -> {
                        entryRestartPending.set(true)
                        narrate("Entry down, reconnecting", StepKind.ENTRY, StepTone.WARN)
                        return false
                    }
                    ShitWait.NETWORK_DOWN -> {
                        entryPausedOffline = true
                        narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                        return false
                    }
                    ShitWait.SESSION_ENDED -> return false
                    ShitWait.ONLINE_FAULT_OURS -> Unit
                }
            }
            if (ok && networkDown) {
                entryPausedOffline = true
                narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
            }
            if (!ok && sessionAlive(gen) && servingPhase()) {
                if (networkDown) {
                    // Transient offline mid-recovery: quiet
                    // waiting, entry resumes on return, the
                    // service and TUN stay up fail-closed.
                    entryPausedOffline = true
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    LivingLog.log("NET", "entry recovery paused, device network down")
                    return false
                }
                // Recovery already rotated the entry
                // repeatedly before failing. Dead outside
                // road waits instead of failing the session:
                // watchdog disarmed first so the wait is not
                // read as a hung recovery, and on recovery
                // the owed-restart drain in the finally
                // below runs the entry restart fresh.
                recoveryDone.set(true)
                when (witnessAndWait(gen, "entry recovery failed")) {
                    ShitWait.RECOVERED -> {
                        entryRestartPending.set(true)
                        narrate("Entry down, reconnecting", StepKind.ENTRY, StepTone.WARN)
                        return false
                    }
                    ShitWait.NETWORK_DOWN -> {
                        entryPausedOffline = true
                        narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                        return false
                    }
                    ShitWait.SESSION_ENDED -> return false
                    ShitWait.ONLINE_FAULT_OURS -> Unit
                }
                setPhase(
                    Phase.FAILED,
                    if (timedOut.get()) "Reconnect timed out" else "Entry down",
                )
                val listener = reloadFailureListener
                if (listener != null) listener() else shutdown(preserveFailure = true)
            }
            return ok
        } finally {
            recoveryDone.set(true)
            watchdog.cancel(false)
            if (gen == sessionGen.get()) recoveringEntry.set(false)
            // Intent queued during entry recovery, pool change
            // or Next exit, drains now that recovery owns
            // nothing, in intent order, never lost behind it.
            if (sessionAlive(gen) && !networkDown) drainPendingSwitch(gen)
        }
    }

    /**
     * Wake recheck (audit C5, slice 2 item 9): screen on or
     * app resumed. Stale ping cleared, entry checked, watcher
     * restarted so its initial ping re-proves the chain at
     * once instead of the app claiming connected over a
     * sleep-killed tunnel. Wake signals coalesce: screen on,
     * unlock and app resume arrive together, and only the
     * first runs a recheck, throttled to once per heartbeat
     * interval from when a recheck actually ran. A wake that
     * finds a rebuild owning the chain does not consume the
     * throttle; that owner proves and restarts the watcher
     * itself, and a later wake still rechecks. Ownership
     * gate (slice 1) as before.
     */
    @Volatile
    private var lastWakeMs = 0L

    // Wake claim by session generation, like proof retry: a
    // dying session's wake thread never clears or blocks the
    // next session's claim.
    private val wakeClaim = java.util.concurrent.atomic.AtomicInteger(0)

    fun onWake() {
        logCounters("wake")
        if (!servingPhase()) return
        // Wake before TUN up: the TUN raise and its watcher
        // start are imminent, a wake recheck here would
        // race them and could double-restart the entry.
        if (!tunUp) return
        val gen = sessionGen.get()
        if (gen == 0 || !wakeClaim.compareAndSet(0, gen)) return
        var handedOff = false
        try {
            val now = nowMs()
            if (now - lastWakeMs < HEARTBEAT_PING_INTERVAL_MS) return
            val epoch = ownershipEpoch.get()
            if (switching.get() || recoveringEntry.get() || reloading.get() ||
                networkShitWaiting.get()
            ) {
                LivingLog.log("NET", "wake recheck skipped, rebuild under way")
                return
            }
            if (pendingHandover.get()) {
                // A pending handover claim owns the rebuild
                // on the new ground. Wake recovery beside it
                // rebuilt entry and serving, then the pending
                // reload rebuilt again (earlier boot log
                // 2026-12-28 22:44 Tehran). Resume the claim
                // road instead of a second recovery.
                LivingLog.log(
                    "NET", "wake recheck coalesced into pending handover",
                )
                onNetworkAvailable(changed = true)
                return
            }
            // Received flow inside the heartbeat interval
            // is proof the chain is alive right now: no
            // watcher replacement, no initial ping beside
            // the main flow, ping display untouched. Wake
            // recheck exists for a sleep-killed tunnel,
            // which by definition shows no received rise.
            if (entryRunning() && lastReceivedFlowMs > 0L &&
                now - lastReceivedFlowMs <= HEARTBEAT_PING_INTERVAL_MS
            ) {
                lastWakeMs = now
                LivingLog.log("NET", "wake recheck skipped, received flow fresh")
                return
            }
            lastWakeMs = now
            pingMs = -1
            LivingLog.log("NET", "wake recheck")
            fireStateListener()
            if (networkDown) return
            if (!entryRunning()) {
                handedOff = true
                try {
                    thread(name = "wayout-wake-recovery", isDaemon = true) {
                        try {
                            recoverEntry(gen, "Entry died in sleep, reconnecting", epoch)
                            if (sessionAlive(gen) && servingPhase() && !networkDown) startWatcher(gen, "wake entry recovery finished")
                        } finally {
                            wakeClaim.compareAndSet(gen, 0)
                        }
                    }
                } catch (e: Throwable) {
                    handedOff = false
                    throw e
                }
                return
            }
            startWatcher(gen, "wake recheck")
        } finally {
            if (!handedOff) wakeClaim.compareAndSet(gen, 0)
        }
    }

    /**
     * Stall switch: ready spares first, each already checked,
     * then checked batches. Proof failure is a failed switch
     * (slice 1): the previous exit is restored inside
     * serveCheckedLocked and the next spare or batch is
     * tried, bounded by the five ready configs. Watcher
     * suspicion clears only on a proven switch, never on a
     * proof failure.
     */
    /**
     * No spare ready: tear the serving core down first, then
     * run the checked batch, refill spares in the same
     * pre-serving window, and only then serve. Never probe
     * beside a running serving core, and never silently stay
     * put forever for want of a spare. Returns the pick and
     * whether serving was torn down, so failure restores the
     * previous exit honestly instead of leaving a blackhole.
     */
    private fun pickWithTeardown(
        gen: Int,
        epoch: Int,
        current: ProxyCandidate?,
        differentDataCenter: Boolean,
        excludeRaws: Set<String>,
        budget: ScanBudget,
        exactRaw: String?,
        guardPin: Boolean,
        findingText: String,
        randomizeWinner: Boolean = false,
    ): Pair<Picked?, Boolean> {
        // Evidence resets at entry, every road: a budget-spent,
        // gate-busy or unconfirmed-teardown return leaves no
        // earlier batch shape for the caller to classify.
        lastPickEvidence = BatchEvidence.empty("pick")
        if (budget.spent()) {
            // Shared budget already spent by the switch this
            // one coalesced into: never tear a working exit
            // down for a batch that cannot run.
            LivingLog.log(
                "POOL", "teardown batch skipped, shared scan budget spent",
                mapOf(
                    "budgetTested" to budget.tested.toString(),
                    "budgetUpTimeMs" to budget.upTimeMs.toString(),
                ),
            )
            return null to false
        }
        if (!servingRunning()) {
            return pickChecked(
                gen, exclude = current,
                differentDataCenterFrom = if (differentDataCenter) current else null,
                excludeRaws = excludeRaws, budget = budget, exactRaw = exactRaw,
                widthCap = SPARE_TARGET * 2, evidenceGate = true,
                randomizeWinner = randomizeWinner,
            ) to false
        }
        if (!owns(gen, epoch) || networkDown) return null to false
        if (guardPin && isPinned()) return null to false
        // Teardown precheck: with no untried candidate in
        // the pool (a one-config subscription, saved list
        // or country pool whose only config already
        // serves, or every other config already tried in
        // this switch), tearing serving down can only
        // batch an empty set and restore. Stay standing.
        // Exact picks are exempt: their candidate differs
        // from the serving config by the caller's check.
        if (exactRaw == null && eligiblePickPoolSize(
                current,
                if (differentDataCenter) current else null,
                excludeRaws, null, requiredCountry(),
            ) == 0
        ) {
            lastPickEvidence = BatchEvidence.empty("pick")
            LivingLog.log(
                "POOL", "no untried candidate in pool, staying without teardown",
                mapOf(
                    "pool" to (selectedCountryCode ?: "automatic"),
                    "tried" to excludeRaws.size.toString(),
                ) + stateFields(),
            )
            return null to false
        }
        LivingLog.log(
            "POOL", "no ready spare, tearing serving down before checked batch",
            mapOf(
                "pool" to (selectedCountryCode ?: "automatic"),
                "exact" to (exactRaw != null).toString(),
            ) + stateFields(),
        )
        // Stop first, clear identity only on a confirmed
        // stop: an unconfirmed teardown leaves the standing
        // exit serving with its identity, phase and proof
        // whole, instead of PROVING over a live core with no
        // IP and no proof retry armed.
        if (!stopServingForTeardown("no ready spare, checked batch after teardown")) {
            LivingLog.log(
                "POOL", "checked batch skipped, serving teardown unconfirmed, standing exit kept whole",
            )
            narrate("Switch failed, staying", StepKind.POOL, StepTone.WARN)
            return null to false
        }
        exitIp = ""
        exitCountry = ""
        pingMs = -1
        clearCleanness()
        watcherSuspicion = true
        if (phase == Phase.CONNECTED) {
            setPhase(Phase.PROVING, findingText)
        } else {
            narrate(findingText, StepKind.POOL, StepTone.WARN)
        }
        // Teardown switch batch: spare-fill width 8 and the
        // evidence gate, never the 15-wide pileup that
        // killed the edge road in the 2026-12-16 log. Width
        // 8 filled four spares in 6.36 s in that same log.
        val picked = pickChecked(
            gen, exclude = current,
            differentDataCenterFrom = if (differentDataCenter) current else null,
            excludeRaws = excludeRaws, budget = budget, exactRaw = exactRaw,
            widthCap = SPARE_TARGET * 2, evidenceGate = true,
            randomizeWinner = randomizeWinner,
        )
        if (picked != null && sessionAlive(gen) && !networkDown &&
            !isPinned() && spareCount() < SPARE_TARGET
        ) {
            narrate("Checking spare exits", StepKind.POOL)
            fillSpares(
                gen, deadlineMs = PING_TIMEOUT_MS,
                refillWindow = true, excludeRaw = picked.candidate.raw,
            )
        }
        return picked to true
    }

    /** Restore the previous exit after a teardown batch found nothing. */
    private fun restoreAfterTeardown(
        gen: Int,
        previous: ProxyCandidate?,
        stayingText: String,
    ): Boolean {
        if (previous == null || !sessionAlive(gen)) return false
        return withRebuildLock("rebuild") {
            if (!sessionAlive(gen)) return@withRebuildLock false
            cancelInFlightProbesBeforeServing("restore after teardown batch")
            val restored = startServingOwned(
                gen, listOf(previous), routingForServing(),
                "restore previous exit after teardown batch found nothing",
            )
            if (restored) {
                activeCandidate = previous
                activeName = previous.name
                exitIp = ""
                exitCountry = ""
                pingMs = -1
                clearCleanness()
                watcherSuspicion = true
                if (tunUp && servingPhase()) {
                    setPhase(Phase.PROVING, stayingText)
                    if (!networkDown) retryProof(gen)
                } else {
                    narrate(stayingText, StepKind.CHAIN, StepTone.WARN)
                }
                LivingLog.log("NET", "previous exit restored after teardown batch, unproven")
            } else if (!networkDown && sessionAlive(gen)) {
                setPhase(Phase.FAILED, "Core failed")
                reloadFailureListener?.invoke()
            }
            restored
        }
    }


    /** Shared switch ghost outcome, stall and user alike. */
    private enum class SwitchGhostAction {
        NONE, ESCAPE_OWED, WAIT_OUTSIDE, DEFER, POOL_SUSPECT, JAM, CONDEMNED_PEER,
    }

    private data class SwitchGhostOutcome(
        val action: SwitchGhostAction,
        val classification: GhostClassification? = null,
        val condemnResult: CondemnResult? = null,
    )

    private fun switchGhostOutcome(
        gen: Int,
        classified: GhostClassification,
        reason: String,
    ): SwitchGhostOutcome = when (classified.verdict) {
        GhostEntryGuard.Verdict.GHOST -> {
            val result = condemnGhostCombination(reason, classified.binding)
            when {
                condemnFlipAllowed(classified.verdict, result) ->
                    SwitchGhostOutcome(SwitchGhostAction.ESCAPE_OWED, classified, result)
                result == CondemnResult.BUDGET_SPENT && ghostRoadJam() ->
                    SwitchGhostOutcome(SwitchGhostAction.JAM, classified, result)
                else -> SwitchGhostOutcome(SwitchGhostAction.DEFER, classified, result)
            }
        }
        GhostEntryGuard.Verdict.WAIT_OUTSIDE ->
            SwitchGhostOutcome(SwitchGhostAction.WAIT_OUTSIDE, classified)
        GhostEntryGuard.Verdict.DEFER ->
            SwitchGhostOutcome(SwitchGhostAction.DEFER, classified)
        GhostEntryGuard.Verdict.ENTRY_ALIVE,
        GhostEntryGuard.Verdict.NO_VERDICT ->
            SwitchGhostOutcome(SwitchGhostAction.POOL_SUSPECT, classified)
    }

    /**
     * Classify a switch batch whenever it actually ran,
     * teardown or not, from its immutable evidence. A
     * budget-spent or gate-busy pick ran no batch and
     * classifies nothing; a condemned peer owes the plain
     * restart under the same avoidance, never a name
     * condemnation.
     */
    private fun classifySwitchBatch(
        gen: Int,
        evidence: BatchEvidence,
        reason: String,
    ): SwitchGhostOutcome {
        if (evidence.condemnedPeer) {
            entryRestartPending.set(true)
            return SwitchGhostOutcome(SwitchGhostAction.CONDEMNED_PEER)
        }
        if (!evidence.batchRan || networkDown || !sessionAlive(gen)) {
            return SwitchGhostOutcome(SwitchGhostAction.NONE)
        }
        val classified = classifyGhost(gen, evidence.binding(), reason)
        LivingLog.log(
            "NET", "switch batch ghost classification",
            mapOf(
                "reason" to reason,
                "verdict" to classified.verdict.name.lowercase(),
                "deferReason" to (classified.deferReason ?: "none"),
                "tested" to evidence.tested.toString(),
                "proved" to evidence.proved.toString(),
                "poolSize" to evidence.poolSize.toString(),
                "soleExact" to evidence.soleExact.toString(),
            ),
        )
        return switchGhostOutcome(gen, classified, reason)
    }

    /** Serve-proof ghost classification inside a switch. */
    private fun classifySwitchServeProof(
        gen: Int,
        reason: String,
    ): SwitchGhostOutcome {
        val serve = lastServeEvidence
        if (serve == null || !serve.proofFailed || networkDown || !sessionAlive(gen)) {
            return SwitchGhostOutcome(SwitchGhostAction.NONE)
        }
        if (serve.condemnedPeer) {
            entryRestartPending.set(true)
            return SwitchGhostOutcome(SwitchGhostAction.CONDEMNED_PEER)
        }
        val classified = classifyServeGhost(gen, reason)
        LivingLog.log(
            "NET", "switch serve proof ghost classification",
            mapOf(
                "reason" to reason,
                "verdict" to classified.verdict.name.lowercase(),
                "deferReason" to (classified.deferReason ?: "none"),
                "refillTested" to serve.fill.tested.toString(),
                "refillProved" to serve.fill.proved.toString(),
                "refillPoolSize" to serve.fill.poolSize.toString(),
            ),
        )
        return switchGhostOutcome(gen, classified, reason)
    }

    /**
     * Act on a switch ghost outcome after the previous exit
     * stands restored. True when the switch stops here:
     * escape owed with flip authorization, outside wait,
     * jam wait, condemned-peer restart, or a defer that
     * must not pile another batch onto a busy or unknown
     * road. Pool suspect and stale-evidence defer return
     * false, the plain next attempt or staying road.
     */
    private fun handleSwitchGhostOutcome(
        gen: Int,
        outcome: SwitchGhostOutcome,
        reason: String,
    ): Boolean = when (outcome.action) {
        SwitchGhostAction.ESCAPE_OWED -> {
            entryRestartForgetGateway.set(true)
            entryRestartPending.set(true)
            LivingLog.log(
                "NET", "switch ghost entry, escape restart owed",
                mapOf(
                    "reason" to reason,
                    "condemn" to (outcome.condemnResult?.name ?: "none"),
                    "carrier" to (AetherSupervisor.runningCarrier?.type ?: "none"),
                ),
            )
            true
        }
        SwitchGhostAction.WAIT_OUTSIDE -> {
            when (witnessAndWait(
                gen, reason,
                preJudged = outcome.classification?.outside,
            )) {
                ShitWait.RECOVERED -> {
                    entryRestartPending.set(true)
                    narrate("Entry down, reconnecting", StepKind.ENTRY, StepTone.WARN)
                }
                ShitWait.NETWORK_DOWN ->
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                ShitWait.SESSION_ENDED, ShitWait.ONLINE_FAULT_OURS -> Unit
            }
            true
        }
        SwitchGhostAction.JAM -> {
            roadJamWait(gen)
            true
        }
        SwitchGhostAction.CONDEMNED_PEER -> {
            entryRestartPending.set(true)
            narrate("Entry gateway rejected, reconnecting", StepKind.ENTRY, StepTone.WARN)
            true
        }
        // Stale fill evidence condemns nobody, and it must
        // not stop the switch either: the exit proof failure
        // is real and the next spare is the standing road.
        // Stopping on it burned one spare per verdict and
        // refunded the incident cap four times in the
        // 2026-12-28 log. Gate-busy, outside-unknown and
        // condemned-peer still stop.
        SwitchGhostAction.DEFER -> outcome.classification?.deferReason in
            setOf("gate-busy", "outside-unknown", "condemned-peer")
        SwitchGhostAction.NONE, SwitchGhostAction.POOL_SUSPECT -> false
    }

    // --------------------------------------------------- switching and serving
    // A switch spends the incident scan budget once, tries spares
    // before fresh batches, and serves only through serveChecked under
    // rebuildLock with ownership rechecked inside. Proof failure on a
    // switch restores the previous exit; it never leaves the TUN
    // pointing at an unproven or dead SOCKS while claiming connected.

    /**
     * One plain entry restart after exit-side exhaustion:
     * whole eligible pool proved none while the small entry
     * witness crossed and core download stayed frozen, or
     * repeated trace failure reached the incident length.
     * No combination is condemned and no gateway is
     * forgotten; the owed restart drains after this switch
     * through recoverEntry, remembered lead first, exactly
     * the fresh spawn that cured the 2026-12-28 log.
     * Spawn-bound: an entry restart by any other road in
     * this incident already spent the escalation.
     */
    private fun maybeEscalateEntryRestart(
        evidence: BatchEvidence,
        outcome: SwitchGhostOutcome,
    ): Boolean {
        noteIncidentBaseline()
        val wholePool = GhostEntryGuard.wholePoolExhaustedShape(
            evidence.tested, evidence.proved, evidence.poolSize,
        )
        val entryAlive = outcome.classification?.verdict ==
            GhostEntryGuard.Verdict.ENTRY_ALIVE
        val spawnBound = incidentBaselineSpawnGen < 0 ||
            incidentBaselineSpawnGen == entrySpawnGen.get()
        val escalate = spawnBound && (wholePool && entryAlive ||
            incidentTraceFailures >= INCIDENT_MAX_VERDICTS) &&
            GhostEntryGuard.shouldEscalateEntryRestart(
                traceFailures = incidentTraceFailures,
                incidentVerdictLimit = INCIDENT_MAX_VERDICTS,
                wholePoolExhausted = wholePool,
                coreDownloadDeltaBytes = incidentCoreDownDeltaBytes(),
                bulkReceivedThresholdBytes = GhostEntryGuard.RX_PROOF_BYTES,
                alreadyEscalated = entryEscalatedInIncident,
                bulkReceivedFresh = false,
            )
        LivingLog.log(
            "NET", "exit exhaustion entry escalation judged",
            mapOf(
                "escalate" to escalate.toString(),
                "wholePoolExhausted" to wholePool.toString(),
                "entryAlive" to entryAlive.toString(),
                "tested" to evidence.tested.toString(),
                "proved" to evidence.proved.toString(),
                "poolSize" to evidence.poolSize.toString(),
                "traceFailures" to incidentTraceFailures.toString(),
                "coreDownDeltaBytes" to incidentCoreDownDeltaBytes().toString(),
                "alreadyEscalated" to entryEscalatedInIncident.toString(),
                "spawnBound" to spawnBound.toString(),
                "entryLegs" to (outcome.classification?.entryLegs ?: "entry:not-judged"),
            ),
        )
        if (!escalate) return false
        entryEscalatedInIncident = true
        lastVerdictWasEntry = true
        entryRestartForgetGateway.set(false)
        entryRestartPending.set(true)
        narrate("Entry down, reconnecting", StepKind.ENTRY, StepTone.WARN)
        return true
    }

    private fun switchChecked(
        gen: Int,
        epoch: Int = ownershipEpoch.get(),
        verdictToken: Int = -1,
        // One scan budget for the whole stall incident,
        // shared across verdict cycles by the caller: 48
        // tested, 36 s total, never refreshed per cycle.
        budget: ScanBudget = ScanBudget(),
        verdictSpent: Boolean = false,
    ): Boolean {
        activeSwitchBudget = budget
        try {
            return switchCheckedInner(gen, epoch, verdictToken, budget, verdictSpent)
        } finally {
            if (activeSwitchBudget === budget) activeSwitchBudget = null
        }
    }

    private fun switchCheckedInner(
        gen: Int,
        epoch: Int,
        verdictToken: Int,
        budget: ScanBudget,
        verdictSpent: Boolean = false,
    ): Boolean {
        // A queued stall verdict landing on WARP-only recovers
        // the entry; it never batches exits.
        if (isWarpOnly() || warpServingActive) {
            return recoverEntry(
                gen, "Entry down, reconnecting", epoch, verdictToken,
                forgetRememberedGateway = false,
            )
        }
        cancelSpareProbes(await = true, reason = "stall switch")
        var deferRefunded = false
        var tornDownPrevious: ProxyCandidate? = null
        val tried = HashSet<String>()
        activeCandidate?.let { tried.add(it.raw) }
        var attempts = 0
        while (attempts < SPARE_TARGET + 1 && owns(gen, epoch) && !networkDown &&
            !Thread.currentThread().isInterrupted &&
            (verdictToken < 0 || verdictToken == watcherGen.get())
        ) {
            // Pin check before consuming a spare or a batch,
            // every attempt: a pin set during the previous
            // attempt aborts cleanly, spares untouched.
            if (isPinned()) {
                LivingLog.log("NET", "stall switch aborted, exit pinned, spares untouched")
                narrate("Exit pinned, staying", StepKind.POOL, StepTone.WARN)
                return false
            }
            attempts++
            val current = activeCandidate
            val spare = takeSpare(differentDataCenter = false)
            val (picked, tornDown) = if (spare != null) {
                spare to false
            } else {
                pickWithTeardown(
                    gen, epoch, current, differentDataCenter = false,
                    excludeRaws = tried, budget = budget, exactRaw = null,
                    guardPin = true, findingText = "Exit stalled, switching",
                )
            }
            if (tornDown) tornDownPrevious = current
            if (picked == null) {
                val evidence = lastPickEvidence
                // Classify before restoring serving whenever
                // the batch ran, teardown or not, while no
                // live session stands beside the witnesses.
                val outcome = classifySwitchBatch(
                    gen, evidence, "stall switch batch found no answering config",
                )
                if (tornDown) {
                    restoreAfterTeardown(gen, current, "Switch failed, staying")
                    tornDownPrevious = null
                }
                if (outcome.action == SwitchGhostAction.DEFER &&
                    GhostEntryGuard.deferRefundsIncidentVerdict(
                        outcome.classification?.deferReason,
                    ) && verdictSpent && !deferRefunded
                ) {
                    // Deferred verdict refunds the incident
                    // verdict this switch spent, once, and
                    // only when it actually spent one.
                    deferRefunded = true
                    incidentVerdicts = (incidentVerdicts - 1).coerceAtLeast(0)
                }
                if (handleSwitchGhostOutcome(
                        gen, outcome, "stall switch ghost check, outside dead",
                    )
                ) {
                    if (outcome.action == SwitchGhostAction.DEFER) {
                        narrate("Checking busy, staying", StepKind.POOL, StepTone.WARN)
                    }
                    return false
                }
                if (maybeEscalateEntryRestart(evidence, outcome)) {
                    return false
                }
                if (evidence.gateBusy) {
                    // Busy gate is not a verdict: refund the
                    // incident verdict this switch spent, once.
                    if (verdictSpent && !deferRefunded) {
                        deferRefunded = true
                        incidentVerdicts = (incidentVerdicts - 1).coerceAtLeast(0)
                    }
                    LivingLog.log("NET", "stall switch deferred, probe gate busy, staying")
                    narrate("Checking busy, staying", StepKind.POOL, StepTone.WARN)
                } else {
                    LivingLog.log("NET", "stall switch found no answering config, staying")
                    narrate("No answering config, staying", StepKind.POOL, StepTone.WARN)
                }
                return false
            }
            tried.add(picked.candidate.raw)
            if (!owns(gen, epoch)) {
                if (tornDown && !servingRunning()) {
                    restoreAfterTeardown(gen, current, "Switch failed, staying")
                }
                return false
            }
            val ok = serveChecked(
                gen, picked, "Exit stalled, switched", StepTone.WARN,
                guardPin = true, epoch = epoch,
            )
            if (ok) {
                // A gate-busy serve stands unproven with
                // suspicion set inside serveChecked; clearing
                // it here would call the exit proven on a
                // proof that never ran.
                if (!lastServeGateBusy) watcherSuspicion = false
                return true
            }
            tornDownPrevious = null
            val serveOutcome = classifySwitchServeProof(
                gen, "stall switch serve proof failed",
            )
            if (serveOutcome.action == SwitchGhostAction.DEFER &&
                GhostEntryGuard.deferRefundsIncidentVerdict(
                    serveOutcome.classification?.deferReason,
                ) && verdictSpent && !deferRefunded
            ) {
                deferRefunded = true
                incidentVerdicts = (incidentVerdicts - 1).coerceAtLeast(0)
            }
            if (handleSwitchGhostOutcome(
                    gen, serveOutcome, "stall switch serve ghost check, outside dead",
                )
            ) {
                if (serveOutcome.action == SwitchGhostAction.DEFER) {
                    narrate("Checking busy, staying", StepKind.POOL, StepTone.WARN)
                }
                return false
            }
            LivingLog.log(
                "POOL", "switch attempt failed proof or serving, trying next",
                mapOf("name" to picked.candidate.name, "attempt" to attempts.toString()),
            )
        }
        if (tornDownPrevious != null && !servingRunning() && sessionAlive(gen)) {
            restoreAfterTeardown(gen, tornDownPrevious, "Switch failed, staying")
        }
        return false
    }

    private fun serveChecked(
        gen: Int,
        picked: Picked,
        narrationText: String,
        tone: StepTone,
        guardPin: Boolean,
        epoch: Int = ownershipEpoch.get(),
        pinAtStart: String? = null,
        pinAtStartKnown: Boolean = false,
    ): Boolean = withRebuildLock("rebuild") {
        // Ownership gate inside the lock (slice 1): a switch
        // that waited behind a recovery, handover or another
        // serve drops instead of serving over the new owner.
        if (!owns(gen, epoch)) {
            LivingLog.log("NET", "switch stale inside rebuild lock, dropped")
            false
        } else {
            serveCheckedLocked(
                gen, picked.candidate, picked.delayMs, narrationText, tone,
                guardPin, requireProof = true,
                pinAtStart = pinAtStart, pinAtStartKnown = pinAtStartKnown,
            )
        }
    }

    /**
     * Serve [next] and prove the exit through it. With
     * [requireProof], a switch, proof failure restores the
     * previous exit and returns false, so the caller tries
     * the next spare; watcher suspicion is set, never
     * cleared, and the restored exit is shown unproven, no
     * old IP, ping or cleanness, until it proves again.
     * Without it, entry recovery and handover re-serve the
     * same config, proof failure is narrated plainly and
     * the watcher verdicts from there, because restoring
     * the same config behind a restarted entry proves
     * nothing. A proven serve bumps the ownership epoch:
     * every older actor is stale. Pool membership and pin
     * are rechecked at the serve moment inside the lock.
     * Restore after stop never resurrects: session and
     * epoch are checked before any restore start, and a
     * stopped session releases the core instead.
     */
    private fun serveCheckedLocked(
        gen: Int,
        next: ProxyCandidate,
        delayMs: Long?,
        narrationText: String,
        tone: StepTone,
        guardPin: Boolean,
        requireProof: Boolean,
        pinAtStart: String? = null,
        pinAtStartKnown: Boolean = false,
    ): Boolean {
        val context = appContext ?: return false
        if (!sessionAlive(gen)) return false
        lastServeGateBusy = false
        val epochAtStart = ownershipEpoch.get()
        // Audit H4: pin rechecked at serving moment, inside the lock.
        if (guardPin && SavedExits.pinned(context) == activeCandidate?.raw &&
            activeCandidate?.raw != next.raw
        ) {
            LivingLog.log("NET", "pin set during check, switch cancelled")
            narrate("Exit pinned, staying", StepKind.POOL, StepTone.WARN)
            return false
        }
        // Pin coherence for user switches: a pin set during
        // the switch, pointing at the exit serving now, is
        // the user's newer order and aborts the serve, so
        // the pin never ends pointing at a non-serving exit
        // the switch just left. The pin that stood at switch
        // start is the one the switch may clear after proof.
        if (pinAtStartKnown && SavedExits.pinned(context) != pinAtStart &&
            SavedExits.pinned(context) == activeCandidate?.raw &&
            activeCandidate?.raw != next.raw
        ) {
            LivingLog.log("NET", "pin set during switch, serve aborted, pin kept on serving exit")
            narrate("Exit pinned, staying", StepKind.POOL, StepTone.WARN)
            return false
        }
        // Pool snapshot recheck at the serve moment: a pool
        // change during the batch means this candidate may
        // belong to the old pool. Abort this serve; the
        // caller's next attempt re-picks from the new pool
        // inside the same scan budget, and the queued pool
        // intent drains satisfied if that serve lands in
        // the new pool. Re-serves of the same config and a
        // pinned candidate are members by definition.
        if (requireProof && activeCandidate?.raw != next.raw && !poolMember(next)) {
            LivingLog.log(
                "POOL", "candidate outside current pool at serve moment, not serving",
                mapOf("name" to next.name, "pool" to (selectedCountryCode ?: "automatic")),
            )
            narrate("Pool changed, checking new pool", StepKind.POOL)
            return false
        }
        // Recapture the previous exit inside the lock (slice 1).
        val previous = activeCandidate
        // Bound before the serve: spawn plus refill snapshot.
        lastServeEvidence = ServeEvidence(
            captureSpawn(gen), lastFillEvidence, proofFailed = false,
        )
        cancelInFlightProbesBeforeServing("serve checked switch candidate")
        if (!startServingOwned(gen, listOf(next), routingForServing(), "serve checked switch candidate")) {
            LivingLog.log("NET", "switch serving start failed", mapOf("name" to next.name))
            if (!sessionAlive(gen) || epochAtStart != ownershipEpoch.get()) {
                // Stopped meanwhile: no restore resurrection.
                stopServingIfOwned(gen, "switch start failed after session ended")
                return false
            }
            // Audit H2: restore the previous serving config.
            if (previous != null && previous.raw != next.raw &&
                startServingOwned(gen, listOf(previous), routingForServing(), "restore previous exit after switch start failure")
            ) {
                // The restore proves the core itself works, so
                // the failed candidate is remembered dead; a
                // core-wide failure remembers nobody.
                if (genuineFailure(checkRebuild = false)) rememberDead(next.raw)
                activeCandidate = previous
                activeName = previous.name
                // Restored exit shown unproven: no old IP,
                // ping or cleanness until it proves again.
                exitIp = ""
                exitCountry = ""
                pingMs = -1
                clearCleanness()
                watcherSuspicion = true
                if (phase == Phase.CONNECTED && tunUp) {
                    setPhase(Phase.PROVING, "Switch failed, staying")
                    if (!networkDown) retryProof(gen)
                } else {
                    narrate("Switch failed, staying", StepKind.CHAIN, StepTone.WARN)
                }
                LivingLog.log("NET", "previous exit restored after failed switch, unproven")
            } else if (previous != null && previous.raw != next.raw &&
                !networkDown && sessionAlive(gen)
            ) {
                setPhase(Phase.FAILED, "Core failed")
                reloadFailureListener?.invoke()
            }
            return false
        }
        if (!sessionAlive(gen)) {
            stopServingIfOwned(gen, "switch serving started after session ended")
            return false
        }
        // Internal candidate moves now, published identity
        // waits for the serving proof: name and ping below
        // publish only in the proven branch, so an unproven
        // switch never shows the new exit as the exit.
        activeCandidate = next
        warpServingActive = false
        // Recent memory waits for the serving proof below:
        // a switch candidate whose proof fails and rolls
        // back was never served.
        val spareAgesBeforeServe = spareAgesField()
        val removedFromSpares = synchronized(spareLock) {
            spares.removeAll { it.candidate.raw == next.raw }
        }
        if (removedFromSpares) {
            LivingLog.log(
                "POOL", "serving candidate removed from spares",
                mapOf(
                    "name" to next.name,
                    "spareAgesBefore" to spareAgesBeforeServe,
                    "spareAges" to spareAgesField(),
                ) + stateFields(),
            )
        }
        activeName = ""
        pingMs = -1
        exitIp = ""
        exitCountry = ""
        clearCleanness()
        logLanPosture(context, "switch serve")
        LivingLog.log(
            "CHAIN",
            "switch serving first answering config",
            mapOf("name" to next.name, "endpoint" to redactedEndpoint(next)),
        )
        // Serving proof through the global probe gate: one
        // permit waited for one Mullvad ping delay, then the
        // trace inside PattNG's 12 s test budget, 15 s total.
        // A gate still busy is not proof failure and never
        // restores or brands the checked candidate: the serve
        // stands unproven and the proof retry judges it.
        val proofPermit = acquireProbePermitsTimed(1, PING_DELAY_MS, "serving proof")
        if (!proofPermit) {
            lastServeGateBusy = true
            lastServeEvidence = lastServeEvidence?.copy(
                proofFailed = false, condemnedPeer = false,
            )
            LivingLog.log("CHAIN", "serving proof gate busy, serve stands unproven, retrying proof")
            watcherSuspicion = true
            if (phase == Phase.CONNECTED && tunUp) {
                setPhase(Phase.PROVING, "Exit unproven, watcher checking")
            } else {
                narrate("Exit unproven, watcher checking", StepKind.PROOF, StepTone.WARN)
            }
            bumpEpoch("state transition")
            if (tunUp && !networkDown) retryProof(gen)
            fireStateListener()
            return true
        }
        val proof = run {
            try {
                CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 12_000)
            } catch (e: Throwable) {
                LivingLog.log(
                    "CHAIN", "serving proof threw, counted no proof",
                    mapOf(
                        "error" to LivingLog.redact(
                            (e.message ?: e.javaClass.simpleName).take(512),
                        ),
                    ),
                )
                null
            } finally {
                releaseProbePermits(1, "serving proof")
            }
        }
        if (!sessionAlive(gen)) {
            // Stopped during proof: release, never resurrect
            // or overwrite the stopped state with this proof.
            stopServingIfOwned(gen, "switch proof finished after session ended")
            return false
        }
        // Country backstop at the serving proof: selection
        // and spares are country-proven before serving, so
        // a mismatch here means the exit moved under the
        // proof or an unproven road served. In a country
        // pool that is a failed switch, restored like a
        // proof failure, never narrated and kept. A pinned
        // candidate is exempt, the pin is the user order.
        val condemnedStanding = pollCondemnedPeer(gen, "serve proof")
        val requiredAtServe = requiredCountry()
        val countryMismatch = proof != null && !condemnedStanding && requireProof &&
            requiredAtServe != null && proof.country.isNotEmpty() &&
            !proof.country.equals(requiredAtServe, ignoreCase = true) &&
            SavedExits.pinned(context) != next.raw
        if (countryMismatch) {
            rememberProvenCountry(next.raw, proof.country)
            LivingLog.log(
                "POOL", "serving proof country mismatch, switch failed, restoring",
                mapOf(
                    "name" to next.name, "requiredCountry" to requiredAtServe,
                    "provenCountry" to proof.country, "ip" to redactedIp(proof.ip),
                ),
            )
            narrate(
                "Exit is in ${proof.country}, not $requiredAtServe, checking next",
                StepKind.POOL, StepTone.WARN,
            )
        }
        if (proof != null && !condemnedStanding && !countryMismatch &&
            activeCandidate?.raw == next.raw &&
            epochAtStart == ownershipEpoch.get() && !networkDown
        ) {
            activeName = next.name
            if (delayMs != null) pingMs = delayMs
            exitIp = proof.ip
            exitCountry = proof.country
            rememberProvenCountry(next.raw, proof.country)
            recordRecentExit(next)
            consumeExactPickOnProof(context, next.raw)
            watcherSuspicion = false
            lastServeEvidence = lastServeEvidence?.copy(
                proofFailed = false, condemnedPeer = false,
            )
            lastVerdictWasEntry = null
            // Small proof: stall resets, ghost stands until
            // bulk received bytes since its baseline clear it.
            resetStallIncident()
            bumpEpoch("state transition")
            LivingLog.log(
                "CHAIN",
                "exit proven through serving socks",
                mapOf("ip" to redactedIp(proof.ip), "loc" to proof.country, "warp" to proof.warp),
            )
            markConnectedIfProven(gen)
            publishEstablishedEntry(gen)
            narrate(narrationText, StepKind.CHAIN, tone)
            narrateCountryMismatch(proof.country)
            val pinNow = SavedExits.pinned(context)
            if (pinNow != null && pinNow != next.raw) {
                LivingLog.log("POOL", "pin points at a non-serving exit, kept for next connection")
            }
            if (phase == Phase.CONNECTED) scoreCleanness(gen, proof.ip)
            fireStateListener()
            return true
        }
        // Proof failure. A genuine proof failure, entry up
        // and network up, is remembered like a failed delay
        // test, so refill and the next switch skip it for
        // one re-probe interval.
        pingMs = -1
        watcherSuspicion = true
        // Country mismatch proof landed through the entry,
        // so it is not serve proof failure for ghost shape.
        lastServeEvidence = lastServeEvidence?.copy(
            proofFailed = !countryMismatch,
            condemnedPeer = condemnedStanding,
        )
        if (condemnedStanding) entryRestartPending.set(true)
        LivingLog.log(
            "CHAIN", "switch exit proof did not land",
            mapOf(
                "name" to next.name,
                "condemnedPeer" to condemnedStanding.toString(),
                "countryMismatch" to countryMismatch.toString(),
                "requiredCountry" to (requiredAtServe ?: "none"),
                "provenCountry" to (proof?.country ?: "none"),
            ),
        )
        // Dead memory only when the entry witnesses answer:
        // a proof failure behind a dead entry, a network
        // loss epoch move, or our own teardown brands
        // nobody.
        if (requireProof && !countryMismatch && !condemnedStanding &&
            epochAtStart == ownershipEpoch.get() &&
            genuineFailure(checkRebuild = false) && entryAliveWitness() == true
        ) {
            rememberDead(next.raw)
        }
        if (!requireProof || previous == null || previous.raw == next.raw) {
            // Same config re-served, or nothing to restore:
            // said plainly, watcher verdicts from here, phase
            // stays honestly PROVING until proof lands.
            if (phase == Phase.CONNECTED && tunUp) {
                setPhase(Phase.PROVING, "Exit unproven, watcher checking")
            } else {
                narrate("Exit unproven, watcher checking", StepKind.PROOF, StepTone.WARN)
            }
            bumpEpoch("state transition")
            if (tunUp && !networkDown) retryProof(gen)
            fireStateListener()
            return true
        }
        // Failed switch: restore the previous exit, shown
        // unproven with no old IP or ping; the caller tries
        // the next spare. Restore checks the session first:
        // after Off there is no resurrection.
        if (!sessionAlive(gen) || epochAtStart != ownershipEpoch.get()) {
            stopServingIfOwned(gen, "failed switch restore skipped after session ended")
            return false
        }
        if (startServingOwned(gen, listOf(previous), routingForServing(), "restore previous exit after failed switch")) {
            if (!sessionAlive(gen)) {
                stopServingIfOwned(gen, "previous exit restored after session ended")
                return false
            }
            activeCandidate = previous
            activeName = previous.name
            exitIp = ""
            exitCountry = ""
            pingMs = -1
            clearCleanness()
            LivingLog.log("NET", "previous exit restored after proof failure, unproven")
            if (phase == Phase.CONNECTED && tunUp) {
                setPhase(Phase.PROVING, "Switch unproven, staying")
                if (!networkDown) retryProof(gen)
            } else {
                narrate("Switch unproven, staying", StepKind.PROOF, StepTone.WARN)
            }
        } else if (!networkDown && sessionAlive(gen)) {
            setPhase(Phase.FAILED, "Core failed")
            reloadFailureListener?.invoke()
        } else if (sessionAlive(gen)) {
            narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
        }
        fireStateListener()
        return false
    }

    private val switching = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * One queued switch (slice 1): an atomic slot, latest
     * user intent wins, tagged with its session and the
     * ownership epoch it was queued under. A queued stall
     * switch is valid only while that epoch and the watcher
     * suspicion still stand; after a healthy switch it is
     * stale, drops, and can never unpin or switch again.
     * Pool and next-exit intent survives an epoch move, it
     * is the user's standing order, but never a session move.
     */
    private data class PendingSwitch(
        val reason: String,
        val differentDataCenter: Boolean,
        val gen: Int,
        val epoch: Int,
        val stall: Boolean = false,
        // Intent sequence: every user intent and stall
        // verdict takes the next number at queue or direct
        // execution time. Latest user intent wins the slot,
        // and an intent older than the last executed one
        // never runs after a newer one.
        val seq: Long = 0L,
        val preservePin: Boolean = false,
        val duringConnect: Boolean = false,
        // Set when an executed intent requeues because
        // ownership moved under it: its sequence equals the
        // last executed one by design, and the drain must
        // still run it once under the new epoch.
        val requeued: Boolean = false,
        val exactRaw: String? = null,
        // Stall intent carries the budget it coalesced into;
        // the drain spends that same budget, never a fresh one.
        val budget: ScanBudget? = null,
        // True only when this verdict already spent an
        // incident verdict before queueing. A queued verdict
        // that never spent refunds nothing on a defer.
        val verdictSpent: Boolean = false,
    )

    private val pendingSwitch = java.util.concurrent.atomic.AtomicReference<PendingSwitch?>(null)
    private val intentSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val intentLock = Any()

    @Volatile
    private var lastExecutedIntentSeq = 0L

    private fun queuePendingSwitch(pending: PendingSwitch) {
        synchronized(intentLock) {
            val sequenced = if (pending.seq > 0L) pending
                else pending.copy(seq = intentSeq.incrementAndGet())
            val standing = pendingSwitch.get()
            when {
                // An older intent never overwrites a newer
                // queued one, whatever road requeued it:
                // latest intent wins in sequence order.
                standing != null && standing.seq > sequenced.seq &&
                    standing.gen == sequenced.gen -> {
                    LivingLog.log(
                        "APP", "older intent not queued behind newer intent",
                        mapOf("old" to sequenced.reason, "new" to standing.reason),
                    )
                }
                // A stall verdict never overwrites queued
                // user intent; a newer stall replaces an
                // older queued stall.
                sequenced.stall && standing != null && !standing.stall -> {
                    LivingLog.log("APP", "stall switch not queued behind user intent")
                }
                sequenced.stall && standing != null && standing.seq > sequenced.seq -> Unit
                // Latest user intent wins, coherently: the
                // older queued intent is superseded whole,
                // never merged and never run afterwards.
                else -> {
                    if (standing != null && !standing.stall && !sequenced.stall) {
                        LivingLog.log(
                            "APP", "queued intent superseded by newer intent",
                            mapOf("old" to standing.reason, "new" to sequenced.reason),
                        )
                    }
                    pendingSwitch.set(sequenced)
                }
            }
        }
    }

    /**
     * Drain the queued intent after whatever owned the chain:
     * a switch, entry recovery, handover reload, network
     * return, TUN up. Order is intent order: an intent older
     * than the last executed one drops, a stall intent drops
     * when its epoch or suspicion no longer stands, and a
     * pool change queued during connect drops satisfied when
     * the serving exit already belongs to the new pool or
     * the pin it must preserve is serving.
     */
    private fun drainPendingSwitch(gen: Int) {
        // Owed entry restart drains before queued intent:
        // it was owed because a switch, connect or TUN
        // raise owned the chain, and that owner just ended.
        // Intent queued behind it drains after recovery.
        if (sessionAlive(gen) && tunUp && !networkDown &&
            servingPhase() && !switching.get() && !recoveringEntry.get() &&
            !reloading.get() && entryRestartPending.compareAndSet(true, false)
        ) {
            val forgetGateway = entryRestartForgetGateway.getAndSet(false)
            LivingLog.log(
                "NET", "owed entry restart draining",
                mapOf("flipCarrier" to forgetGateway.toString()),
            )
            thread(name = "wayout-entry-recovery", isDaemon = true) {
                recoverEntry(
                    gen, "Entry down, reconnecting",
                    forgetRememberedGateway = forgetGateway,
                )
                if (sessionAlive(gen) && servingPhase() && !networkDown) startWatcher(gen, "owed entry restart drained")
            }
            return
        }
        // A handover deferred under a switch or before TUN
        // up resumes through the debounced claim road once
        // the owner ends, never stands pending forever.
        if (pendingHandover.get() && sessionAlive(gen) && tunUp && !networkDown &&
            servingPhase() && !switching.get() && !recoveringEntry.get() &&
            !reloading.get()
        ) {
            LivingLog.log("NET", "pending handover resuming after owner ended")
            onNetworkAvailable(changed = true)
            return
        }
        val pending: PendingSwitch
        synchronized(intentLock) {
            val standing = pendingSwitch.get() ?: return
            // A newer session's queued switch is not this
            // drain's to take or drop.
            if (standing.gen != gen) return
            if (!pendingSwitch.compareAndSet(standing, null)) return
            if (standing.seq in 1 until lastExecutedIntentSeq ||
                (standing.seq == lastExecutedIntentSeq && !standing.requeued)
            ) {
                LivingLog.log(
                    "APP", "queued intent older than executed intent, dropped",
                    mapOf("reason" to standing.reason),
                )
                return
            }
            pending = standing
        }
        if (!sessionAlive(gen)) return
        if (networkDown) {
            // Offline intent stays queued and reapplies on
            // return; the network-return road drains it.
            queuePendingSwitch(pending)
            return
        }
        if (!servingPhase() || !tunUp) {
            // Still connecting: keep the intent for TUN up,
            // unless the session has ended or failed.
            if (phase != Phase.OFF && phase != Phase.FAILED) {
                queuePendingSwitch(pending)
            }
            return
        }
        if (pending.stall) {
            if (pending.epoch != ownershipEpoch.get() || !watcherSuspicion) {
                LivingLog.log("APP", "queued stall switch stale after healthy switch, dropped")
                return
            }
            if (isPinned()) {
                LivingLog.log("APP", "queued stall switch dropped, exit pinned")
                return
            }
            if (!switching.compareAndSet(false, true)) {
                queuePendingSwitch(pending)
                return
            }
            lastExecutedIntentSeq = pending.seq
            val budget = pending.budget ?: incidentBudget ?: ScanBudget()
            incidentBudget = budget
            if (budget.spent()) {
                LivingLog.log(
                    "APP", "queued stall switch coalesced, shared budget already spent",
                    mapOf(
                        "budgetTested" to budget.tested.toString(),
                        "budgetUpTimeMs" to budget.upTimeMs.toString(),
                        "spares" to spareCount().toString(),
                    ),
                )
            }
            try {
                switchChecked(
                    gen, pending.epoch, budget = budget,
                    verdictSpent = pending.verdictSpent,
                )
            } finally {
                if (gen == sessionGen.get()) switching.set(false)
                drainPendingSwitch(gen)
            }
            return
        }
        if (pending.reason == "pool change") {
            if (isWarpOnly() && warpServingActive && exitIp.isNotEmpty()) {
                LivingLog.log("APP", "queued pool change satisfied, warp already serving")
                narrate("Already on WARP, staying", StepKind.POOL)
                return
            }
            val active = activeCandidate
            if (active != null && poolMember(active)) {
                LivingLog.log(
                    "APP", "queued pool change satisfied, serving exit belongs to new pool, staying",
                    mapOf(
                        "name" to active.name,
                        "pool" to (selectedCountryCode ?: "automatic"),
                        "spares" to spareCount().toString(),
                    ),
                )
                narrate("Exit already in this pool, staying", StepKind.POOL)
                if (isPinned()) {
                    LivingLog.log("POOL", "pin preserved through pool change during connect")
                }
                return
            }
            if (pending.preservePin && isPinned()) {
                LivingLog.log("APP", "pool change during connect held by pin, pin preserved")
                narrate("Exit pinned, staying", StepKind.POOL, StepTone.WARN)
                return
            }
        }
        LivingLog.log("APP", "running queued switch", mapOf("reason" to pending.reason))
        switchFromPool(
            pending.reason, pending.differentDataCenter,
            preservePin = pending.preservePin,
            duringConnect = pending.duringConnect,
            seq = pending.seq,
            exactRaw = pending.exactRaw,
        )
    }


    /**
     * Live switch to or from WARP-only, and a protocol change
     * while WARP stands, on one dedicated thread under the
     * switching claim: entry restart on the ordered carrier
     * road, then WARP serving and proof, or automatic entry,
     * list load when the pool has none standing, a checked
     * pick and a proven chained serve. Busy, offline or
     * still connecting queues as pool-change intent and drains
     * through switchFromPool's warp guard, never dropped.
     */
    private fun queueWarpLiveSwitch(reason: String, exactRaw: String? = null) {
        val context = appContext ?: return
        val gen = sessionGen.get()
        if (phase == Phase.OFF || phase == Phase.FAILED) return
        if (!servingPhase() || !tunUp || networkDown ||
            reloading.get() || recoveringEntry.get() ||
            !switching.compareAndSet(false, true)
        ) {
            LivingLog.log(
                "APP", "warp live switch queued behind current state",
                mapOf(
                    "reason" to reason, "phase" to phase.name,
                    "networkDown" to networkDown.toString(),
                ),
            )
            queuePendingSwitch(
                PendingSwitch(
                    "pool change", false, gen, ownershipEpoch.get(),
                    exactRaw = exactRaw,
                ),
            )
            return
        }
        try {
            thread(name = "wayout-warp-switch", isDaemon = true) {
                try {
                    runWarpLiveSwitch(gen, context, reason, exactRaw)
                } catch (e: Throwable) {
                    LivingLog.log(
                        "POOL", "warp live switch threw",
                        mapOf(
                            "reason" to reason,
                            "error" to LivingLog.redact(
                                (e.message ?: e.javaClass.simpleName).take(512),
                            ),
                        ),
                    )
                    if (sessionAlive(gen)) {
                        narrate("Switch failed, staying", StepKind.POOL, StepTone.WARN)
                    }
                } finally {
                    if (gen == sessionGen.get()) switching.set(false)
                    drainPendingSwitch(gen)
                }
            }
        } catch (e: Throwable) {
            if (gen == sessionGen.get()) switching.set(false)
            LivingLog.log("POOL", "warp switch thread could not start, intent requeued")
            queuePendingSwitch(
                PendingSwitch(
                    "pool change", false, gen, ownershipEpoch.get(),
                    exactRaw = exactRaw, requeued = true,
                ),
            )
        }
    }

    private fun runWarpLiveSwitch(
        gen: Int, context: Context, reason: String, exactRaw: String?,
    ) {
        if (isWarpOnly()) {
            narrate("Switching to WARP", StepKind.POOL)
            cancelSpareProbes(await = true, reason = "warp live switch")
            clearSpares("warp only live switch")
            withRebuildLock("rebuild") {
                if (!sessionAlive(gen)) return@withRebuildLock
                if (networkDown) {
                    entryRestartPending.set(true)
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    return@withRebuildLock
                }
                noteNetworkKey(context)
                // Entry restarts on the preferred carrier;
                // startEntryOwned reads the protocol only
                // because WARP-only stands selected.
                if (!startEntryOwned(gen, context, "warp live switch entry")) {
                    if (sessionAlive(gen)) {
                        entryRestartPending.set(true)
                        narrate("Entry down, reconnecting", StepKind.ENTRY, StepTone.WARN)
                    }
                    return@withRebuildLock
                }
                if (!sessionAlive(gen)) return@withRebuildLock
                serveWarpLocked(gen, "WARP connected", StepTone.GOOD, requireProof = true)
            }
            if (sessionAlive(gen) && servingPhase() && !networkDown) {
                startWatcher(gen, "warp live switch finished")
            }
            return
        }
        // Leaving WARP for a chained pool.
        narrate("Finding next exit", StepKind.POOL)
        cancelSpareProbes(await = true, reason = "leaving warp switch")
        withRebuildLock("rebuild") {
            if (!sessionAlive(gen)) return@withRebuildLock
            if (networkDown) {
                entryRestartPending.set(true)
                narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                return@withRebuildLock
            }
            noteNetworkKey(context)
            // Entry back to the automatic chained road: no
            // preferred carrier rides a chained connect.
            if (!startEntryOwned(gen, context, "leaving warp entry restart")) {
                if (sessionAlive(gen)) {
                    entryRestartPending.set(true)
                    narrate("Entry down, reconnecting", StepKind.ENTRY, StepTone.WARN)
                }
                return@withRebuildLock
            }
            if (!sessionAlive(gen)) return@withRebuildLock
            // A WARP-only session may never have loaded the
            // list; load it now, seed or cache first, before
            // any checked selection judges an empty pool.
            if (candidates.isEmpty()) {
                val loaded = loadList(context, gen)
                val body = loaded.body
                if (body != null) {
                    setCandidates(parseListCached(body))
                    if (staleListRefreshPending && startListRefresh(context, gen)) {
                        staleListRefreshPending = false
                    }
                } else if (!hasPoolWithoutList(context)) {
                    LivingLog.log("LIST", "leaving warp, no list, staying on warp")
                    narrate("No list, staying on WARP", StepKind.LIST, StepTone.WARN)
                    exitIp = ""
                    exitCountry = ""
                    clearCleanness()
                    if (phase == Phase.CONNECTED) {
                        setPhase(Phase.PROVING, "Proving exit")
                    }
                    retryProof(gen)
                    return@withRebuildLock
                }
            }
            if (!sessionAlive(gen) || networkDown) return@withRebuildLock
            // Checked selection never probes beside serving:
            // the WARP core tears down first, and a pick that
            // finds nothing restores WARP serving whole.
            if (!stopServingForTeardown("leaving warp checked batch")) {
                narrate("Switch failed, staying on WARP", StepKind.POOL, StepTone.WARN)
                return@withRebuildLock
            }
            exitIp = ""
            exitCountry = ""
            pingMs = -1
            clearCleanness()
            watcherSuspicion = true
            if (phase == Phase.CONNECTED) {
                setPhase(Phase.PROVING, "Finding next exit")
            }
            val picked = pickChecked(
                gen, exclude = null, budget = ScanBudget(),
                exactRaw = exactRaw, widthCap = SPARE_TARGET * 2,
            )
            if (picked == null) {
                LivingLog.log("POOL", "leaving warp found no answering config, restoring warp")
                serveWarpLocked(gen, "WARP connected", StepTone.GOOD, requireProof = false)
                if (sessionAlive(gen)) {
                    narrate("No answering config, staying on WARP", StepKind.POOL, StepTone.WARN)
                }
                return@withRebuildLock
            }
            if (sessionAlive(gen) && !networkDown && spareCount() < SPARE_TARGET) {
                narrate("Checking spare exits", StepKind.POOL)
                fillSpares(
                    gen, deadlineMs = PING_TIMEOUT_MS,
                    refillWindow = true, excludeRaw = picked.candidate.raw,
                )
            }
            val served = serveCheckedLocked(
                gen, picked.candidate, picked.delayMs, "Exit switched",
                StepTone.GOOD, guardPin = false, requireProof = true,
            )
            if (!served && !servingRunning() && sessionAlive(gen) && !networkDown) {
                serveWarpLocked(gen, "WARP connected", StepTone.GOOD, requireProof = false)
            }
        }
        if (sessionAlive(gen) && servingPhase() && !networkDown) {
            startWatcher(gen, "leaving warp switch finished")
        }
    }

    private fun switchFromPool(
        reason: String,
        differentDataCenter: Boolean,
        preservePin: Boolean = false,
        duringConnect: Boolean = false,
        seq: Long = 0L,
        exactRaw: String? = null,
    ) {
        val context = appContext ?: return
        val gen = sessionGen.get()
        val epoch = ownershipEpoch.get()
        // One intent road for every state: during connect,
        // offline, entry recovery, reload or another switch,
        // pool change and Next exit queue as the latest user
        // intent and drain after, never silently dropped and
        // never run into a dead network or a rebuild.
        if (phase == Phase.OFF || phase == Phase.FAILED) return
        // To WARP, from WARP, or an exact pick out of WARP:
        // the dedicated live switch owns it, never an exit
        // batch beside or instead of the WARP serve.
        if (isWarpOnly() || warpServingActive) {
            queueWarpLiveSwitch(reason, exactRaw)
            return
        }
        if (!servingPhase() || !tunUp || networkDown ||
            reloading.get() || recoveringEntry.get() ||
            !switching.compareAndSet(false, true)
        ) {
            LivingLog.log(
                "APP", "switch queued behind current state",
                mapOf(
                    "reason" to reason,
                    "phase" to phase.name,
                    "networkDown" to networkDown.toString(),
                ),
            )
            queuePendingSwitch(
                PendingSwitch(
                    reason, differentDataCenter, gen, epoch,
                    seq = seq, preservePin = preservePin, duringConnect = duringConnect,
                    exactRaw = exactRaw,
                ),
            )
            return
        }
        // Direct execution is the newest intent: it supersedes
        // any older queued intent whole.
        val mySeq = if (seq > 0L) seq else intentSeq.incrementAndGet()
        synchronized(intentLock) {
            val standing = pendingSwitch.get()
            if (standing != null && standing.seq < mySeq && standing.gen == gen) {
                pendingSwitch.compareAndSet(standing, null)
                LivingLog.log(
                    "APP", "queued intent superseded by direct intent",
                    mapOf("old" to standing.reason, "new" to reason),
                )
            }
            if (mySeq > lastExecutedIntentSeq) lastExecutedIntentSeq = mySeq
        }
        // One scan budget for the whole switch, published
        // before the thread starts so a stall verdict queued
        // behind this switch coalesces into this same budget
        // instead of running a second full batch after it.
        val budget = ScanBudget()
        activeSwitchBudget = budget
        try {
        thread(name = "wayout-switch", isDaemon = true) {
            var tornDownPrevious: ProxyCandidate? = null
            try {
                if (exactRaw != null && activeCandidate?.raw == exactRaw) {
                    // Queued exact pick whose config already
                    // serves by execution time: satisfied, never
                    // re-measured or re-served. Consumption
                    // waits for proof like every exact road.
                    LivingLog.log("POOL", "queued exact pick already serving, satisfied")
                    narrate("Already on this config", StepKind.POOL)
                    if (exitIp.isNotEmpty()) consumeExactPickOnProof(context, exactRaw)
                    return@thread
                }
                if (reason == "pool change") {
                    val active0 = activeCandidate
                    if (active0 != null && poolMember(active0)) {
                        // The serving exit already belongs to
                        // the new pool: keep serving it, spares
                        // owed refill at the next rebuild, never
                        // tear a working exit down to re-find
                        // one (2026-12-16 log).
                        LivingLog.log(
                            "APP", "pool change satisfied, serving exit belongs to new pool, staying",
                            mapOf(
                                "name" to active0.name,
                                "pool" to (selectedCountryCode ?: "automatic"),
                                "spares" to spareCount().toString(),
                            ),
                        )
                        narrate("Exit already in this pool, staying", StepKind.POOL)
                        return@thread
                    }
                    if (duringConnect && preservePin && isPinned()) {
                        LivingLog.log("APP", "pool change held by pin, pin preserved")
                        narrate("Exit pinned, staying", StepKind.POOL, StepTone.WARN)
                        return@thread
                    }
                }
                narrate(
                    when {
                        exactRaw == null -> "Finding next exit"
                        (oneIdOf(selectedCountryCode) != null ||
                            subIdOf(selectedCountryCode) != null) -> "Finding picked config"
                        else -> "Finding saved exit"
                    },
                    StepKind.POOL,
                )
                // Named adaptation: a user Next exit or pool
                // change does not yield to busy traffic, the
                // press is the order. Spare probing is
                // cancelled and awaited, cleanness and proof
                // yield through the gate, and the batch
                // itself stays inside the shared 16.
                cancelSpareProbes(await = true, reason = "user switch batch")
                val pinAtStart = SavedExits.pinned(context)
                // Recapture inside the switch, not at press
                // time: the config excluded is the one serving
                // when the switch actually runs.
                val current = activeCandidate
                val tried = HashSet<String>()
                current?.let { tried.add(it.raw) }
                // The budget above spans proof-failed
                // attempts too: 48 tested, 36 s total.
                var attempts = 0
                while (attempts < SPARE_TARGET + 1 && owns(gen, epoch) && !networkDown &&
                    !Thread.currentThread().isInterrupted
                ) {
                    attempts++
                    // A ready spare serves pool change too
                    // (slice 3), not only Next exit; spares are
                    // pool-tagged, so a wrong-pool spare is
                    // dropped by takeSpare, never served.
                    val spare = takeSpare(
                        differentDataCenter = differentDataCenter && exactRaw == null,
                        exactRaw = exactRaw,
                    )
                    val (picked, tornDown) = if (spare != null) {
                        spare to false
                    } else {
                        pickWithTeardown(
                            gen, epoch, current,
                            differentDataCenter = differentDataCenter,
                            excludeRaws = tried, budget = budget,
                            exactRaw = exactRaw, guardPin = false,
                            // Only the Next exit press randomizes
                            // the proven winner; pool change and
                            // exact picks keep their roads.
                            randomizeWinner = reason == "next exit" &&
                                exactRaw == null,
                            findingText = when {
                                exactRaw == null -> "Finding next exit"
                                oneIdOf(selectedCountryCode) != null ||
                                    subIdOf(selectedCountryCode) != null ->
                                    "Finding picked config"
                                else -> "Finding saved exit"
                            },
                        )
                    }
                    if (tornDown) tornDownPrevious = current
                    if (picked == null) {
                        val evidence = lastPickEvidence
                        val outcome = classifySwitchBatch(
                            gen, evidence, "user switch batch found no answering config",
                        )
                        if (tornDown) {
                            restoreAfterTeardown(gen, current, "Switch failed, staying")
                            tornDownPrevious = null
                        }
                        if (handleSwitchGhostOutcome(
                                gen, outcome, "user switch ghost check, outside dead",
                            )
                        ) {
                            if (outcome.action == SwitchGhostAction.DEFER &&
                                sessionAlive(gen)
                            ) {
                                narrate("Checking busy, staying", StepKind.POOL, StepTone.WARN)
                            }
                            return@thread
                        }
                        if (sessionAlive(gen)) {
                            narrate(
                                when {
                                    evidence.gateBusy -> "Checking busy, staying"
                                    exactRaw == null -> "No answering config, staying"
                                    oneIdOf(selectedCountryCode) != null ||
                                        subIdOf(selectedCountryCode) != null ->
                                        "Picked config not answering, staying"
                                    else -> "Saved exit not answering, staying"
                                },
                                StepKind.POOL, StepTone.WARN,
                            )
                        }
                        return@thread
                    }
                    tried.add(picked.candidate.raw)
                    if (!owns(gen, epoch)) {
                        if (tornDown) {
                            restoreAfterTeardown(gen, current, "Switch failed, staying")
                            tornDownPrevious = null
                        }
                        // Ownership moved while checking: user
                        // intent requeues once under the new
                        // epoch instead of serving stale, keeping
                        // its sequence so no older intent can
                        // run after it.
                        queuePendingSwitch(
                            PendingSwitch(
                                reason, differentDataCenter, gen, ownershipEpoch.get(),
                                seq = mySeq, preservePin = preservePin,
                                duringConnect = duringConnect, requeued = true,
                                exactRaw = exactRaw,
                            ),
                        )
                        return@thread
                    }
                    // Audit H4: unpin only after a proven switch.
                    // A pin set during the switch aborts the
                    // serve inside serveCheckedLocked, so the
                    // pin that stands here is pinAtStart or a
                    // pin on another exit, kept and narrated.
                    // A pool change during connect preserves
                    // the pin whole, never clears it.
                    if (serveChecked(
                            gen, picked, "Exit switched", StepTone.GOOD,
                            guardPin = false, epoch = epoch,
                            pinAtStart = pinAtStart, pinAtStartKnown = true,
                        )
                    ) {
                        tornDownPrevious = null
                        when {
                            preservePin -> {
                                if (pinAtStart != null) {
                                    LivingLog.log("POOL", "pin preserved through pool change")
                                }
                            }
                            SavedExits.pinned(context) == pinAtStart -> {
                                SavedExits.setPinned(context, null)
                            }
                            else -> {
                                LivingLog.log("POOL", "pin set during switch kept")
                                narrate("Pin kept for next connection", StepKind.POOL)
                            }
                        }
                        return@thread
                    }
                    if (tornDown && !servingRunning()) {
                        restoreAfterTeardown(gen, current, "Switch failed, staying")
                    }
                    tornDownPrevious = null
                    val serveOutcome = classifySwitchServeProof(
                        gen, "user switch serve proof failed",
                    )
                    if (handleSwitchGhostOutcome(
                            gen, serveOutcome, "user switch serve ghost check, outside dead",
                        )
                    ) {
                        if (serveOutcome.action == SwitchGhostAction.DEFER &&
                            sessionAlive(gen)
                        ) {
                            narrate("Checking busy, staying", StepKind.POOL, StepTone.WARN)
                        }
                        return@thread
                    }
                    if (exactRaw != null) {
                        narrate(
                            if (oneIdOf(selectedCountryCode) != null ||
                                subIdOf(selectedCountryCode) != null
                            ) {
                                "Picked config not proven, staying"
                            } else {
                                "Saved exit not proven, staying"
                            },
                            StepKind.POOL, StepTone.WARN,
                        )
                        return@thread
                    }
                    LivingLog.log(
                        "POOL", "switch attempt failed proof or serving, trying next",
                        mapOf("name" to picked.candidate.name, "attempt" to attempts.toString()),
                    )
                    if (!owns(gen, epoch) && sessionAlive(gen)) {
                        queuePendingSwitch(
                            PendingSwitch(
                                reason, differentDataCenter, gen, ownershipEpoch.get(),
                                seq = mySeq, preservePin = preservePin,
                                duringConnect = duringConnect, requeued = true,
                                exactRaw = exactRaw,
                            ),
                        )
                        return@thread
                    }
                }
                if (attempts == 0 && sessionAlive(gen) &&
                    (!owns(gen, epoch) || networkDown)
                ) {
                    // Zero attempts: epoch or network moved
                    // before the first try, so the intent was
                    // never executed. Requeue it whole under
                    // the standing epoch instead of dropping
                    // the user's order silently.
                    LivingLog.log(
                        "APP", "direct switch ran zero attempts, intent requeued",
                        mapOf(
                            "reason" to reason,
                            "networkDown" to networkDown.toString(),
                        ),
                    )
                    queuePendingSwitch(
                        PendingSwitch(
                            reason, differentDataCenter, gen, ownershipEpoch.get(),
                            seq = mySeq, preservePin = preservePin,
                            duringConnect = duringConnect, requeued = true,
                            exactRaw = exactRaw,
                        ),
                    )
                }
                if (tornDownPrevious != null && !servingRunning() && sessionAlive(gen)) {
                    restoreAfterTeardown(gen, tornDownPrevious, "Switch failed, staying")
                    tornDownPrevious = null
                }
            } catch (e: Throwable) {
                LivingLog.log(
                    "POOL", "switch threw, staying on serving exit",
                    mapOf(
                        "reason" to reason,
                        "error" to LivingLog.redact(
                            (e.message ?: e.javaClass.simpleName).take(512),
                        ),
                    ),
                )
                if (tornDownPrevious != null && !servingRunning()) {
                    restoreAfterTeardown(gen, tornDownPrevious, "Switch failed, staying")
                }
                if (sessionAlive(gen)) {
                    narrate("Switch failed, staying", StepKind.POOL, StepTone.WARN)
                }
            } finally {
                if (gen == sessionGen.get()) switching.set(false)
                if (activeSwitchBudget === budget) activeSwitchBudget = null
                drainPendingSwitch(gen)
            }
        }
        } catch (e: Throwable) {
            // A switch thread that never starts must not hold
            // the switching claim or the budget for the process.
            if (gen == sessionGen.get()) switching.set(false)
            if (activeSwitchBudget === budget) activeSwitchBudget = null
            LivingLog.log(
                "POOL", "switch thread could not start, claim cleared, intent requeued",
                mapOf("reason" to reason),
            )
            queuePendingSwitch(
                PendingSwitch(
                    reason, differentDataCenter, gen, ownershipEpoch.get(),
                    seq = mySeq, preservePin = preservePin,
                    duringConnect = duringConnect, requeued = true,
                    exactRaw = exactRaw,
                ),
            )
        }
    }

    // ------------------------------------------------------- network state
    // PattNG NetworkMonitor plus CoreServiceManager handover,
    // copied: the service requests the underlying network by
    // capability (INTERNET, NOT_RESTRICTED) and tracks the
    // upstream network; onAvailable with a different previous
    // upstream is a handover (cellular to Wi-Fi is
    // make-before-break, so the core keeps a dead connection
    // unless it is restarted), onLost of the upstream means the
    // device has no network at all. A handover is debounced
    // HANDOVER_DEBOUNCE_MS, a newer schedule cancels the pending
    // one, and after the debounce it is claimed only while the
    // asking session is still current, the core runs, and no
    // reload is under way (PattNG claimReload and
    // ReloadOutcome.handoverReloads; the monitor identity there
    // is the session generation here). The reload restarts the
    // cores in place: service, notification and TUN stay up.
    // While down: no probe, no auto selection, no scanning into
    // a dead network, wait quietly; return after the same
    // debounce probes the chain again, and return on a different
    // network is a handover reload. Adaptations, named: no
    // coroutines here, so PattNG's handover Job and HandoverGate
    // become a debounced thread, a generation token and the
    // claim check; losing the upstream during the debounce
    // cancels the pending handover into the offline wait, where
    // PattNG would reload and stop the service on failure; the
    // reload order is entry first, then serving, WayOut's
    // connect order, where PattNG stops Aether, starts Xray,
    // then starts Aether inside launchCore.

    @Volatile
    private var networkDown = false

    @Volatile
    private var upstreamPresent = false

    private val networkReturnGen = AtomicInteger(0)

    /** PattNG isReloading: one handover reload at a time, claimed after the debounce. */
    private val reloading = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Handover that could not claim yet; retried, never dropped (audit H5). */
    private val pendingHandover = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Handover that arrived during connect, before TUN up:
     * coalesced into the connect itself. The next connect
     * checkpoint, checked selection, geo ensure or proof,
     * restarts the entry on the new network, so no redundant
     * reload runs after TUN up for a network the entry
     * already started on.
     */
    private val handoverDuringConnect = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Serializes serving rebuilds: switches and the handover reload. */
    private val rebuildLock = java.util.concurrent.locks.ReentrantLock()

    /**
     * PattNG ReloadOutcome.STOP_SERVICE: a reload that leaves no
     * core running stops the service as a whole. The service
     * registers its stop here; without it the engine shuts down
     * alone and the TUN would swallow traffic fail-closed.
     */
    @Volatile
    var reloadFailureListener: (() -> Unit)? = null

    /** Captive portal is why the network reads down; its clearing resumes (slice 1). */
    @Volatile
    private var captiveDown = false

    /**
     * Last handover reload completion, for flap coalescing:
     * the minimum interval is measured from when the last
     * reload finished, not when it started, so a long reload
     * never earns an immediate second one.
     */
    @Volatile
    private var lastReloadCompletedMs = 0L

    /**
     * Device network lost. Probes and selection wait, the entry pauses
     * instead of scanning into a dead road, spares go stale and dead
     * memory clears, because evidence from the old road names nothing
     * on the next one. This is waiting, never a failure verdict: the
     * return road (onNetworkAvailable) resumes or hands over.
     */
    fun onNetworkLost() {
        upstreamPresent = false
        captiveDown = false
        pendingReturnChanged = false
        networkReturnGen.incrementAndGet()
        clearOfflineNumbers()
        resetIncident()
        if (networkDown) return
        networkDown = true
        pendingHandover.set(false)
        bumpEpoch("state transition")
        staleSpares("network lost")
        clearDeadMemory("network lost")
        LivingLog.log("NET", "device network lost, probes and selection waiting")
        if (phase != Phase.OFF) narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
        // Offline pause in every phase (slice 1): Aether does
        // not scan into a dead network during connect any
        // more than while connected. Entry pauses; return
        // restarts it, through recovery when connected and
        // through the prepare loop while connecting.
        if (phase != Phase.OFF && phase != Phase.FAILED) {
            entryPausedOffline = true
            val pauseGen = sessionGen.get()
            thread(name = "wayout-entry-pause", isDaemon = true) {
                if (networkDown && pauseGen == sessionGen.get()) {
                    stopEntryIfOwned(pauseGen, "device network lost, entry pause")
                }
            }
        }
    }

    /**
     * Captive portal discernment (audit H6): captive reads
     * as down, waiting. Clearing captive on the same network,
     * the portal login landing, resumes exactly like a plain
     * network return (slice 1): the offline wait clears
     * after PattNG's debounce, a paused entry recovers, the
     * watcher probes again, a waiting connect proceeds. A
     * captive-false with no captive wait standing, or with
     * the upstream truly gone, changes nothing.
     */
    fun onCaptivePortal(captive: Boolean) {
        if (captive) {
            if (captiveDown && networkDown) return
            if (networkDown) {
                // Offline-to-captive and loss-to-captive
                // (slice 2): the down state gains its reason.
                // captiveDown is set while already down, the
                // debouncing return is cancelled so it can
                // never proceed into the portal, and the
                // handover change it carried stays pending
                // for the portal clearing to resume. Without
                // this, a return debounce cleared networkDown
                // into a portal and the later clearing found
                // no captive wait to resume from.
                captiveDown = true
                upstreamPresent = true
                networkReturnGen.incrementAndGet()
                if (pendingReturnChanged) pendingHandover.set(true)
                clearOfflineNumbers()
                LivingLog.log("NET", "captive portal while down, waiting for login")
                if (phase != Phase.OFF) {
                    narrate("Captive portal, waiting for login", StepKind.NET, StepTone.WARN)
                }
                if (phase != Phase.OFF && phase != Phase.FAILED) {
                    entryPausedOffline = true
                    val pauseGen = sessionGen.get()
                    thread(name = "wayout-entry-pause", isDaemon = true) {
                        if (networkDown && pauseGen == sessionGen.get()) {
                            stopEntryIfOwned(pauseGen, "captive portal while down, entry pause")
                        }
                    }
                }
                return
            }
            captiveDown = true
            upstreamPresent = true
            networkDown = true
            bumpEpoch("state transition")
            staleSpares("captive portal")
            clearDeadMemory("captive portal")
            // A pending handover survives the captive wait:
            // its claim loop pauses while networkDown, and
            // captive clearing resumes it as the handover it
            // is, one reload, never a plain recovery plus a
            // second reload behind it.
            clearOfflineNumbers()
            resetIncident()
            LivingLog.log("NET", "captive portal network, waiting for real internet")
            if (phase != Phase.OFF) {
                narrate("Captive portal, waiting for login", StepKind.NET, StepTone.WARN)
            }
            if (phase != Phase.OFF && phase != Phase.FAILED) {
                entryPausedOffline = true
                val pauseGen = sessionGen.get()
                thread(name = "wayout-entry-pause", isDaemon = true) {
                    if (networkDown && pauseGen == sessionGen.get()) {
                        stopEntryIfOwned(pauseGen, "captive portal network, entry pause")
                    }
                }
            }
            return
        }
        if (!captiveDown) return
        captiveDown = false
        if (!upstreamPresent) {
            LivingLog.log("NET", "captive cleared but upstream gone, still waiting")
            return
        }
        LivingLog.log(
            "NET", "captive portal cleared, resuming",
            mapOf("pendingHandover" to pendingHandover.get().toString()),
        )
        onNetworkAvailable(changed = pendingHandover.get() || pendingReturnChanged)
    }

    /**
     * Upstream network available. [changed] is PattNG's handover
     * test, previous upstream present and different. A plain
     * return clears the offline wait after the debounce; a
     * handover claims and reloads after it. Flaps coalesce
     * (slice 1): a newer return supersedes the pending one
     * by generation, PattNG's cancelled handover Job, and
     * reloads start at most once per RELOAD_MIN_INTERVAL_MS,
     * extra handovers inside the interval fold into the one
     * pending reload instead of restarting the entry per
     * flap. Named adaptation: PattNG has only the 1 s
     * debounce; the minimum interval is Mullvad's ping
     * timeout, the watcher's own verdict horizon, so a
     * flapping network cannot restart the entry faster than
     * the watcher could judge the last restart.
     */
    fun onNetworkAvailable(changed: Boolean = false) {
        val wasDown = networkDown
        upstreamPresent = true
        // A handover still pending from a captive wait or a
        // superseded claim schedule makes this return a
        // handover return, never a plain one that would
        // leave pendingHandover standing forever.
        val effectiveChanged = changed || pendingHandover.get()
        if (captiveDown) {
            if (effectiveChanged) pendingHandover.set(true)
            LivingLog.log("NET", "network available but captive, still waiting for login")
            return
        }
        if (!wasDown && !effectiveChanged) return
        pendingReturnChanged = effectiveChanged
        val gen = networkReturnGen.incrementAndGet()
        val session = sessionGen.get()
        if (effectiveChanged) {
            LivingLog.log("NET", "upstream network changed, handover debouncing")
        }
        thread(name = "wayout-network-return", isDaemon = true) {
            try {
                Thread.sleep(HANDOVER_DEBOUNCE_MS)
            } catch (e: InterruptedException) {
                return@thread
            }
            if (!upstreamPresent || gen != networkReturnGen.get()) return@thread
            if (captiveDown) {
                // Handover onto a captive network: the down
                // state stands until the portal clears, the
                // handover stays pending, and captive clearing
                // resumes it. Clearing networkDown here would
                // probe into a portal and call it internet.
                if (effectiveChanged) pendingHandover.set(true)
                LivingLog.log("NET", "network changed but captive, handover pending, still waiting")
                return@thread
            }
            if (wasDown) {
                networkDown = false
                LivingLog.log("NET", "device network back after debounce, resuming")
                if (phase != Phase.OFF && !effectiveChanged) {
                    narrate("Network back", StepKind.NET, StepTone.GOOD)
                }
            }
            if (phase == Phase.OFF || phase == Phase.FAILED) {
                pendingHandover.set(false)
                pendingReturnChanged = false
                return@thread
            }
            if (effectiveChanged && !tunUp) {
                // Handover during connect coalesces into the
                // connect: entry restarts on the new network
                // at the next connect checkpoint, no claim
                // loop haunting the session, no redundant
                // reload after TUN up.
                handoverDuringConnect.set(true)
                pendingReturnChanged = false
                clearDeadMemory("handover during connect")
                LivingLog.log("NET", "handover during connect, coalesced into connect")
                return@thread
            }
            if (!effectiveChanged) {
                pendingReturnChanged = false
                // Plain return after offline entry pause: restart
                // entry, re-serve same exit (audit medium/C1).
                // While connecting, the prepare loop owns the
                // restart and this thread only cleared the wait.
                if (entryPausedOffline && servingPhase() && !tunUp) {
                    entryRestartPending.set(true)
                    LivingLog.log("NET", "network back before tun up, entry restart owed at tun up")
                } else if (entryPausedOffline && servingPhase()) {
                    entryPausedOffline = false
                    recoverEntry(session, "Network back, reconnecting entry")
                    if (sessionAlive(session) && servingPhase() && !networkDown) {
                        startWatcher(session, "network back entry recovery finished")
                    }
                }
                // Offline intent reapplies on return whether
                // or not the entry was paused; while still
                // connecting the drain requeues for TUN up.
                drainPendingSwitch(session)
                return@thread
            }
            entryPausedOffline = false
            // PattNG claimReload after debounce; audit H5: an
            // unclaimed handover stays pending and retries each
            // connectivity interval until claimed, network
            // lost, or session ends. Bounded (slice 1): the
            // claim wait ends after HANDOVER_CLAIM_BUDGET_MS
            // of network-up time, narrated, instead of a
            // pending reload haunting a later session state.
            // Offline time does not spend the budget, it pauses.
            pendingHandover.set(true)
            var claimWaitedMs = 0L
            var coalesceNarrated = false
            while (pendingHandover.get() && upstreamPresent && sessionAlive(session)) {
                if (gen != networkReturnGen.get()) {
                    // A newer flap superseded this schedule;
                    // its thread owns the one pending reload.
                    LivingLog.log("NET", "handover schedule superseded, coalesced")
                    return@thread
                }
                if (networkDown) {
                    try {
                        Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
                    } catch (e: InterruptedException) {
                        return@thread
                    }
                    continue
                }
                if (!tunUp && phase != Phase.OFF && phase != Phase.FAILED) {
                    // Connect or the TUN raise still owns the
                    // chain, PROVING included: fold the
                    // handover into it instead of claiming a
                    // reload against a half-built session or
                    // double-restarting the entry beside the
                    // TUN raise. TUN up consumes the fold.
                    handoverDuringConnect.set(true)
                    pendingHandover.set(false)
                    pendingReturnChanged = false
                    LivingLog.log("NET", "handover claim folded into connect")
                    break
                }
                val sinceReload = nowMs() - lastReloadCompletedMs
                val intervalReady = lastReloadCompletedMs == 0L ||
                    sinceReload >= RELOAD_MIN_INTERVAL_MS
                if (!intervalReady && !coalesceNarrated && servingPhase()) {
                    coalesceNarrated = true
                    narrate("Network changed again, reconnecting soon", StepKind.NET, StepTone.WARN)
                    LivingLog.log(
                        "NET", "handover coalesced inside minimum reload interval",
                        mapOf("sinceReloadMs" to sinceReload.toString()),
                    )
                }
                val claimed = intervalReady &&
                    servingPhase() &&
                    (activeCandidate != null || isWarpOnly() || warpServingActive) &&
                    !switching.get() && !recoveringEntry.get() &&
                    reloading.compareAndSet(false, true)
                if (claimed) {
                    pendingHandover.set(false)
                    pendingReturnChanged = false
                    try {
                        // Flap stamp only when a reload
                        // actually ran: a claim that found
                        // nothing to reload earns no minimum
                        // interval against the next handover.
                        if (reloadAfterHandover(session)) {
                            lastReloadCompletedMs = nowMs()
                        }
                    } finally {
                        if (session == sessionGen.get()) reloading.set(false)
                        drainPendingSwitch(session)
                    }
                    break
                }
                if (claimWaitedMs >= HANDOVER_CLAIM_BUDGET_MS) {
                    pendingHandover.set(false)
                    pendingReturnChanged = false
                    LivingLog.log("NET", "handover claim budget spent, reload dropped")
                    if (servingPhase()) {
                        narrate("Network change not applied, watcher checking", StepKind.NET, StepTone.WARN)
                        startWatcher(session, "handover claim budget spent")
                    }
                    drainPendingSwitch(session)
                    break
                }
                try {
                    Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
                    // Flap coalescing inside the minimum
                    // reload interval is not claim failure
                    // and does not spend the claim budget:
                    // the pending reload is waiting its
                    // turn, not failing to claim.
                    if (intervalReady) claimWaitedMs += CONNECTIVITY_CHECK_INTERVAL_MS
                } catch (e: InterruptedException) {
                    return@thread
                }
            }
        }
    }

    /**
     * PattNG reloadCore, adapted to the chain: serving stops,
     * the entry restarts fresh on the new network (its learned
     * fingerprint, SNI and gateway are read under the new
     * network key), serving restarts on the same config, the
     * exit is re-proved, the watcher restarts monitoring. TUN,
     * service and notification stay up throughout, so the bridge
     * keeps targeting the same SOCKS port. A stop that comes
     * meanwhile owns what follows (PattNG goesOn, checked before
     * each restart); a reload that leaves no core running stops
     * the service whole (ReloadOutcome.STOP_SERVICE), unless
     * the device network dropped transiently mid-reload, which
     * waits quietly fail-closed and resumes on return instead
     * of stopping the service fail-open (slice 1). Bounded
     * and honestly narrated: Aether's own stages narrate
     * through the stage listener, and a watchdog cancels the
     * entry start at RELOAD_BUDGET_MS, two Aether attempt
     * budgets, named adaptation, so no reload hunts forever
     * behind a frozen status line.
     */
    /** True when a reload actually ran, for the flap stamp. */
    private fun reloadAfterHandover(gen: Int): Boolean = try {
        reloadAfterHandoverInner(gen)
    } catch (e: Throwable) {
        // A throwing reload never kills the watcher while a
        // picked config exists (finding 7).
        LivingLog.log(
            "NET", "handover reload threw, watcher restarting",
            mapOf(
                "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
            ),
        )
        if (sessionAlive(gen) && servingPhase() && tunUp && !networkDown) {
            startWatcher(gen, "handover reload threw")
        }
        false
    }

    private fun reloadAfterHandoverInner(gen: Int): Boolean {
        logCounters("handover reload start")
        val context = appContext ?: return false
        if (!tunUp || switching.get()) {
            // Never reload before TUN up or under a switch
            // batch: the handover stays pending for the
            // owner that ends next.
            pendingHandover.set(true)
            LivingLog.log("NET", "handover reload deferred, tun down or switch under way")
            return false
        }
        resetIncident()
        val epoch = ownershipEpoch.get()
        LivingLog.log("NET", "handover reload start, restarting entry and serving in place")
        narrate("Network changed, reconnecting", StepKind.NET)
        stopWatcher("handover reload")

        var served = false
        var failed = false
        var ghostWaitOutside: NetworkWitness.Verdict? = null
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        cancelAllBatches("handover reload")
        val reloadDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = scheduleWatchdog(RELOAD_BUDGET_MS) {
            if (!reloadDone.get() && sessionAlive(gen) && !networkDown) {
                timedOut.set(true)
                LivingLog.log("NET", "handover reload budget spent, cancelling entry start")
                narrate("Reconnect timed out", StepKind.NET, StepTone.WARN)
                stopEntryIfOwned(gen, "handover reload budget spent")
            }
        }
        try {
            withRebuildLock("rebuild") {
                if (!sessionAlive(gen)) return@withRebuildLock
                if (networkDown) {
                    entryPausedOffline = true
                    return@withRebuildLock
                }
                // Recapture inside the lock (slice 1): serve
                // the config serving now, never a stale one.
                // WARP serving recaptures as no candidate.
                val current = activeCandidate
                if (current == null && !isWarpOnly() && !warpServingActive) {
                    return@withRebuildLock
                }
                LivingLog.log(
                    "NET", "handover reload serving recaptured",
                    mapOf(
                        "name" to (current?.name ?: WARP_CODE),
                        "epochMoved" to (epoch != ownershipEpoch.get()).toString(),
                    ),
                )
                // Audit H7 adaptation: entry restarts first while the
                // old serving core still stands; serving rebuilds
                // only once entry is up, minimizing the blackhole gap.
                // Honest phase during the reload blackhole:
                // not CONNECTED until the re-serve proves.
                pingMs = -1
                exitIp = ""
                exitCountry = ""
                clearCleanness()
                if (phase == Phase.CONNECTED) {
                    setPhase(Phase.PROVING, "Network changed, reconnecting")
                }
                clearDeadMemory("handover reload")
                // Ghost escape inside the reload: only the
                // full three-leg verdict condemns (cluster
                // refill proving none, entry witness dead,
                // outside witness answering), then the next
                // start progresses peer, scan, name. Without
                // it the 2026-12-16 handover greeted into a
                // blackhole and rotated exits behind a dead
                // entry until FAILED. Local rounds are a
                // safety; the shared incident budget is the
                // total bound, the reload watchdog the time.
                var flipAuthorized = false
                var ghostRounds = 0
                while (true) {
                    noteNetworkKey(context)
                    if (!sessionAlive(gen)) return@withRebuildLock
                    val startFlip = flipAuthorized
                    flipAuthorized = false
                    if (!startEntryOwned(
                            gen, context, "handover reload entry restart",
                            forgetRememberedGateway = startFlip,
                        )
                    ) {
                        LivingLog.log("NET", "handover reload entry restart failed")
                        failed = true
                        return@withRebuildLock
                    }
                    if (!sessionAlive(gen)) {
                        stopServingIfOwned(gen, "handover reload finished after session ended")
                        stopEntryIfOwned(gen, "handover reload finished after session ended")
                        return@withRebuildLock
                    }
                    staleSpares("handover rebuild")
                    lastFillEvidence = BatchEvidence.empty("fill")
                    if (current == null || isWarpOnly()) {
                        // WARP handover: entry restarted above
                        // on the preferred carrier, WARP
                        // re-serves and re-proves, ghost
                        // escape flipped and bounded.
                        logLanPosture(context, "handover warp serve")
                        served = serveWarpLocked(
                            gen, "Network changed, reconnected", StepTone.GOOD,
                            requireProof = false,
                        )
                        if (!served) {
                            failed = true
                            break
                        }
                        if (networkDown || !sessionAlive(gen)) break
                        if (exitIp.isNotEmpty()) break
                        if (ghostRounds >= INCIDENT_MAX_VERDICTS) break
                        if (!warpGhostEscape(gen, "warp handover proof failed")) break
                        ghostRounds++
                        flipAuthorized = true
                        clearDeadMemory("warp handover ghost escape")
                        continue
                    }
                    if (!isPinned() && spareCount() < SPARE_TARGET && !networkDown) {
                        if (stopServingForTeardown("handover spare refill")) {
                            narrate("Checking spare exits", StepKind.POOL)
                            fillSpares(
                                gen, deadlineMs = PING_TIMEOUT_MS,
                                refillWindow = true, excludeRaw = current.raw,
                            )
                        }
                    }
                    if (!sessionAlive(gen)) {
                        stopServingIfOwned(gen, "handover refill finished after session ended")
                        stopEntryIfOwned(gen, "handover refill finished after session ended")
                        return@withRebuildLock
                    }
                    logLanPosture(context, "handover serve")
                    served = serveCheckedLocked(
                        gen, current, null, "Network changed, reconnected", StepTone.GOOD,
                        guardPin = false, requireProof = false,
                    )
                    if (!served) {
                        LivingLog.log("NET", "handover reload serving restart failed")
                        failed = true
                        break
                    }
                    if (networkDown || !sessionAlive(gen)) break
                    val classified = classifyServeGhost(
                        gen, "handover serve proof failed",
                    )
                    if (classified.verdict == GhostEntryGuard.Verdict.WAIT_OUTSIDE) {
                        ghostWaitOutside = classified.outside
                        break
                    }
                    // Entry alive, deferred or no shape: nobody
                    // is condemned and the watcher judges the
                    // unproven serve from here.
                    if (classified.verdict != GhostEntryGuard.Verdict.GHOST ||
                        ghostRounds >= INCIDENT_MAX_VERDICTS
                    ) {
                        break
                    }
                    ghostRounds++
                    val fill = lastServeEvidence?.fill ?: lastFillEvidence
                    LivingLog.log(
                        "NET", "handover entry greeted but carries nothing, ghost escape",
                        mapOf(
                            "carrier" to (AetherSupervisor.runningCarrier?.type ?: "none"),
                            "refillTested" to fill.tested.toString(),
                            "refillProved" to fill.proved.toString(),
                            "refillPoolSize" to fill.poolSize.toString(),
                            "ghostRounds" to ghostRounds.toString(),
                        ),
                    )
                    // A refused condemnation (stale evidence or
                    // shared budget spent) never flips blind:
                    // flipping without avoidance could oscillate
                    // back to the remembered ghost. An already
                    // condemned duplicate escapes on the
                    // standing avoidance, recording nothing.
                    val condemnResult = condemnGhostCombination(
                        "handover serve proof failed", classified.binding,
                    )
                    if (!condemnFlipAllowed(classified.verdict, condemnResult)) {
                        if (condemnResult == CondemnResult.BUDGET_SPENT &&
                            ghostRoadJam()
                        ) {
                            roadJamWait(gen)
                        }
                        break
                    }
                    flipAuthorized = true
                    clearDeadMemory("handover ghost escape")
                }
            }
        } finally {
            reloadDone.set(true)
            watchdog.cancel(false)
        }
        if (ghostWaitOutside != null && sessionAlive(gen) && !networkDown) {
            // Ghost shape but the outside road is dead too:
            // wait it out, then the owed entry restart runs
            // fresh. Nobody was condemned.
            when (witnessAndWait(
                gen, "handover ghost check, outside dead",
                preJudged = ghostWaitOutside,
            )) {
                ShitWait.RECOVERED -> {
                    entryRestartPending.set(true)
                    narrate("Entry down, reconnecting", StepKind.ENTRY, StepTone.WARN)
                    drainPendingSwitch(gen)
                }
                ShitWait.NETWORK_DOWN -> {
                    entryPausedOffline = true
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                }
                ShitWait.SESSION_ENDED -> Unit
                ShitWait.ONLINE_FAULT_OURS ->
                    startWatcher(gen, "handover ghost check, outside online")
            }
            return served || failed
        }
        if (served && sessionAlive(gen)) {
            LivingLog.log("NET", "handover reload finished, watcher restarting")
            logSpareReadiness("handover reload finished")
            if (networkDown) {
                entryPausedOffline = true
                narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
            } else {
                startWatcher(gen, "handover reload finished")
            }
        } else if (failed && sessionAlive(gen)) {
            if (networkDown) {
                // Transient offline mid-reload: quiet waiting,
                // TUN and service stay up fail-closed, entry
                // recovery resumes on return. Never a
                // fail-open service stop (slice 1).
                entryPausedOffline = true
                narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                LivingLog.log("NET", "handover reload paused, device network down")
            } else {
                // Same repeated-failure gate as entry
                // recovery: dead outside road waits, then
                // the owed entry restart runs fresh; a live
                // outside road fails honestly below.
                when (witnessAndWait(gen, "handover reload failed")) {
                    ShitWait.RECOVERED -> {
                        entryRestartPending.set(true)
                        narrate("Entry down, reconnecting", StepKind.ENTRY, StepTone.WARN)
                        drainPendingSwitch(gen)
                    }
                    ShitWait.NETWORK_DOWN -> {
                        entryPausedOffline = true
                        narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    }
                    ShitWait.SESSION_ENDED -> Unit
                    ShitWait.ONLINE_FAULT_OURS -> {
                        setPhase(
                            Phase.FAILED,
                            if (timedOut.get()) "Reconnect timed out" else "Entry down",
                        )
                        val listener = reloadFailureListener
                        if (listener != null) listener() else shutdown(preserveFailure = true)
                    }
                }
            }
        } else if (sessionAlive(gen) && servingPhase() && networkDown) {
            narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
        }
        return served || failed
    }

    /**
     * Polling discernment fallback (slice 2): when the
     * network callback could not register, the service
     * polls this snapshot on Mullvad's ping-delay cadence
     * and retries registration beside it. Transitions feed
     * the same roads the callback feeds, captive included,
     * so a registration failure degrades to polling, never
     * to snapshot-only blindness for the whole session.
     */
    // Last upstream network handle the poll saw, for handover
    // detection on the polling road. The handle itself is
    // never logged, only that it changed.
    @Volatile
    private var lastPolledUpstream: Long = -1L

    fun pollNetworkSnapshot(context: Context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        var captiveOnly = false
        var upstream: Long = -1L
        val present = cm.allNetworks.any { network ->
            val caps = cm.getNetworkCapabilities(network)
            val usable = caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            if (usable && upstream < 0L) upstream = network.networkHandle
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                captiveOnly = true
            }
            usable
        }
        // Handover on the polling road: a different upstream
        // handle than the last poll, present throughout, is
        // the same changed-network fact the callback road
        // reports. Without this the poll was blind to Wi-Fi to
        // cellular moves and the entry kept a dead road.
        val changed = present && lastPolledUpstream >= 0L && upstream >= 0L &&
            upstream != lastPolledUpstream
        if (present) lastPolledUpstream = upstream
        when {
            present && captiveDown -> onCaptivePortal(false)
            present && (networkDown || changed) -> {
                if (changed && !networkDown) {
                    LivingLog.log("NET", "polled upstream changed, handover")
                }
                onNetworkAvailable(changed = changed)
            }
            !present && captiveOnly && !captiveDown -> onCaptivePortal(true)
            !present && !captiveOnly && (!networkDown || captiveDown) -> onNetworkLost()
        }
    }

    /** Initial discernment before entry: any non-VPN internet network. */
    private fun noteInitialNetwork(context: Context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        // Audit H6: INTERNET, non-VPN, and not a captive portal.
        // VALIDATED is logged but not required: Android validation
        // probes may be filtered on Iranian networks that carry
        // real traffic, so requiring it would wait forever on a
        // usable network. Named adaptation.
        var validated = false
        var captiveOnly = false
        val present = cm?.allNetworks?.any { network ->
            val caps = cm.getNetworkCapabilities(network)
            val usable = caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            if (usable && caps!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                validated = true
            }
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                captiveOnly = true
            }
            usable
        } ?: false
        LivingLog.log(
            "NET", "initial network discernment",
            mapOf("present" to present.toString(), "validated" to validated.toString()),
        )
        upstreamPresent = present || captiveOnly
        captiveDown = !present && captiveOnly
        networkDown = !present
        if (networkDown) {
            LivingLog.log(
                "NET", "no device network at connect, waiting quietly",
                mapOf("captive" to captiveDown.toString()),
            )
            narrate(
                if (captiveDown) "Captive portal, waiting for login" else "Network down, waiting",
                StepKind.NET, StepTone.WARN,
            )
        }
    }

    /** Quiet wait while the device has no network; false if session ends. */
    private fun waitForNetwork(gen: Int): Boolean {
        while (networkDown) {
            if (!sessionAlive(gen)) return false
            try {
                Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return sessionAlive(gen)
    }

    /** SHA-256 prefix of a network name, equality without the name. */
    private fun hashedNetworkName(name: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(name.toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }

    /**
     * Caps of the upstream the service actually pinned
     * (WayOutVpnService evaluateUpstream), published here so
     * classification reads the road traffic rides, never the
     * first cellular-or-WiFi network in arbitrary order.
     * ADSL WiFi plus IR-MCI cellular both present read the
     * SIM while traffic rode WiFi in the 2026-12-16 logs,
     * poisoning learned SNI, fingerprint and carrier memory
     * under the wrong network key.
     */
    @Volatile
    var upstreamCaps: NetworkCapabilities? = null

    private fun noteNetworkKey(context: Context) {
        var mci = false
        AetherSupervisor.networkKey = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = upstreamCaps?.takeIf {
                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } ?: cm.activeNetwork
                ?.takeIf { cm.getNetworkCapabilities(it)?.hasTransport(
                    NetworkCapabilities.TRANSPORT_VPN) != true }
                ?.let { cm.getNetworkCapabilities(it) }
                ?: cm.allNetworks
                    .mapNotNull { cm.getNetworkCapabilities(it) }
                    .filter {
                        !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    }
                    .maxWithOrNull(
                        compareBy<NetworkCapabilities> {
                            when {
                                it.hasCapability(
                                    NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> 0
                                it.hasCapability(
                                    NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> 3
                                else -> 2
                            }
                        }.thenBy {
                            // Android default-route preference:
                            // WiFi and Ethernet over cellular.
                            when {
                                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 3
                                it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                                else -> 0
                            }
                        },
                    )
            when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> {
                    val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
                    val operator = tm.networkOperatorName?.trim().orEmpty()
                    // MCI classification for the SNI order (Patt
                    // post 258: grok.com first on the MCI
                    // firewall, chatgpt.com on Irancell). The
                    // registered PLMN is the exact signal, 43211
                    // is IR-MCI (43235 would be Irancell); the
                    // operator name is the fallback for a PLMN
                    // the modem does not report. Only the
                    // boolean leaves here, never the name.
                    val operatorCode = tm.networkOperator?.trim().orEmpty()
                    val operatorName = operator.lowercase()
                    mci = operatorCode == "43211" ||
                        operatorName.contains("mci") ||
                        operatorName.contains("hamrah") ||
                        operator.contains("همراه اول")
                    // Hashed: the key only needs equality, the
                    // carrier name itself never enters storage
                    // or the log. Learned entries under the old
                    // raw key are orphaned once, by design.
                    if (operator.isNotEmpty()) "cell:" + hashedNetworkName(operator) else "cell"
                }
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> {
                    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                    @Suppress("DEPRECATION")
                    val ssid = wm.connectionInfo?.ssid?.trim()?.trim('"').orEmpty()
                    if (ssid.isNotEmpty() && ssid != "<unknown ssid>") {
                        "wifi:" + hashedNetworkName(ssid)
                    } else {
                        "wifi"
                    }
                }
                else -> "other"
            }
        }.getOrNull() ?: "other"
        AetherSupervisor.mciNetwork = mci
    }

    // ------------------------------------------------------------- bridge

    // Zeptun counter table (slice 3, verified against
    // research/zeptun src/stats.zig Counter enum and the JNI
    // bridge, which indexes ZeptunStats fields from rx_packets):
    // 0 rx_packets, 1 rx_bytes, 2 tx_packets, 3 tx_bytes,
    // 12 tcp_active, 13 tcp_opened, 14 tcp_closed, 15 tcp_reset,
    // 16 tcp_retransmits, 17 tcp_connect_failed, 19 udp_active,
    // 20 udp_opened, 28 upstream_rx_bytes, 29 upstream_tx_bytes.
    // Direction, from src/device/linux.zig: rx is read from the
    // TUN fd, packets from apps, the upload direction; tx is
    // written to the TUN fd, packets to apps, the download
    // direction. Hev names the same directions from the other
    // side (hev-socks5-tunnel.c: tx is read from the TUN, rx is
    // written to it), so bridgeCounters maps both to
    // (upload, download) consistently for the watcher.

    /**
     * ZedSecure's carrying check, copied, with the counter
     * indices corrected to the table above (ZedSecure's own
     * constants read tcp_reset and udp_active). Idle is not
     * death: no packets from apps in the proof window returns
     * carrying, because nothing was asked of the bridge.
     * Packets from apps with none back and no opened TCP is
     * the carried-nothing verdict.
     */
    @Volatile
    private var zeptunProofBaseline: BridgeVerdictPolicy.ZeptunCounters? = null

    private fun zeptunCountersSnapshot(): BridgeVerdictPolicy.ZeptunCounters =
        BridgeVerdictPolicy.ZeptunCounters(
            fromAppsPackets = counter(0),
            toAppsPackets = counter(2),
            tcpOpened = counter(13),
            tcpFailed = counter(17),
            upstreamRxBytes = counter(28),
            upstreamTxBytes = counter(29),
        )

    /** Capture the serving-ready baseline the proof judges deltas from. */
    fun captureZeptunProofBaseline() {
        zeptunProofBaseline = zeptunCountersSnapshot()
        LivingLog.log(
            "TUN", "zeptun proof baseline captured",
            mapOf("stats" to zeptunStatsLine()),
        )
    }

    /**
     * Carrying since the proof baseline, never cumulative:
     * local replies and resets from the kill-switch TUN
     * window read carrying in the 2026-12-28 log while
     * upstream bytes stood at zero and every TCP open had
     * failed. Upstream movement or a successful TCP open
     * inside the window is the proof; idle is not death.
     */
    fun zeptunCarrying(): Boolean {
        val now = zeptunCountersSnapshot()
        logZeptunCounters()
        val baseline = zeptunProofBaseline ?: now
        return BridgeVerdictPolicy.zeptunCarryingSince(baseline, now)
    }

    fun logZeptunCounters() {
        LivingLog.log(
            "TUN",
            "zeptun counters",
            mapOf(
                "rxPacketsFromApps" to counter(0).toString(),
                "rxBytesFromApps" to counter(1).toString(),
                "txPacketsToApps" to counter(2).toString(),
                "txBytesToApps" to counter(3).toString(),
                "tcpActive" to counter(12).toString(),
                "tcpOpened" to counter(13).toString(),
                "tcpClosed" to counter(14).toString(),
                "tcpReset" to counter(15).toString(),
                "tcpRetransmits" to counter(16).toString(),
                "tcpFailed" to counter(17).toString(),
                "udpActive" to counter(19).toString(),
                "udpOpened" to counter(20).toString(),
                "upstreamRxBytes" to counter(28).toString(),
                "upstreamTxBytes" to counter(29).toString(),
            ),
        )
    }

    fun zeptunStatsLine(): String =
        "fromApps=${counter(0)} toApps=${counter(2)} tcp=${counter(13)} failed=${counter(17)}"

    private fun counter(index: Int): Long = runCatching { Zeptun.counterSafe(index) }.getOrDefault(-1L)

    private fun screenOn(): Boolean = runCatching {
        val pm = appContext?.getSystemService(Context.POWER_SERVICE)
            as? android.os.PowerManager
        pm?.isInteractive ?: false
    }.getOrDefault(false)

    // -------------------------------------------------------------- shutdown

    /**
     * Shutdown contract: claim first (generation bumped, stopped set)
     * so every checkpoint reads this session as dead, then tear down
     * bounded and in lock order. Idempotent and coalescing; a stale
     * shutdown never stops a newer session's cores. preserveFailure
     * keeps the failure phase and narration standing for the user.
     */
    fun shutdown(preserveFailure: Boolean = false, initiator: String = "internal") {
        // Claim first under the lifecycle lock, generation
        // bumped and stopped set, so every actor checkpoint
        // from here reads this session as dead. Teardown then
        // waits bounded for rebuildLock outside the lifecycle
        // lock: a serve in flight finishes or aborts on its
        // generation checks before cores stop, so a stale exit
        // can never serve into the next session, and the lock
        // order never inverts against a serve that calls back
        // into shutdown through the failure listener. A
        // reconnect arriving meanwhile waits on
        // shutdownInFlight in prepare, bounded.
        var failedReason: String? = null
        synchronized(lifecycleLock) {
            // A blocking hold also stands stopped, but it is
            // not torn down: TUN up, phase FAILED, bridges
            // standing. Shutdown after a hold is a real
            // teardown, never the stale no-op below.
            if (stopped && prepareInFlightGen == 0 && !shutdownInFlight &&
                !blockingHold && !blockingHoldInFlight && !tunUp &&
                (phase == Phase.OFF || (preserveFailure && phase == Phase.FAILED))
            ) {
                LivingLog.log("APP", "stale engine shutdown ignored")
                return
            }
            if (shutdownInFlight) {
                LivingLog.log("APP", "engine shutdown already in flight, coalesced")
                return
            }
            shutdownInFlight = true
            if (gamingSearching) {
                gamingSearchCancel.set(true)
                gamingSearchThread?.interrupt()
            }
            gamingQuality = null
            gamingSearchStatus = ""
            blockingHold = false
            alwaysOnActive = false
            lockdownActive = false
            failedReason = if (preserveFailure && phase == Phase.FAILED) statusLine else null
            val previousGen: Int
            val genAfter: Int
            synchronized(coreStartLock) {
                previousGen = sessionGen.get()
                genAfter = sessionGen.incrementAndGet()
                stopped = true
            }
            LivingLog.log(
                "INCIDENT", "stop",
                mapOf(
                    "initiator" to initiator,
                    "phase" to phase.name,
                    "elapsedMs" to if (sessionStartedMs > 0L) {
                        (nowMs() - sessionStartedMs).toString()
                    } else {
                        "-1"
                    },
                    "preserveFailure" to preserveFailure.toString(),
                ) + comboFields() + networkFields(),
            )
            LivingLog.log(
                "APP", "session generation changed, shutdown claimed",
                mapOf(
                    "previousGen" to previousGen.toString(),
                    "batchGen" to genAfter.toString(),
                    "preserveFailure" to preserveFailure.toString(),
                    "callerFn" to LivingLog.callerName(1),
                    "spareAgesBefore" to spareAgesField(),
                ) + stateFields(),
            )
            pendingHandover.set(false)
            handoverDuringConnect.set(false)
            pendingSwitch.set(null)
            entryPausedOffline = false
            entryRestartPending.set(false)
            pendingReturnChanged = false
            resetIncident()
            cleannessFailAtMs.clear()
            clearTrafficNumbers()
            captiveDown = false
            switching.set(false)
            recoveringEntry.set(false)
            reloading.set(false)
            proofRetryClaim.set(0)
            wakeClaim.set(0)
            deadCandidates.clear()
            cleannessInFlight.clear()
            cleannessForcePending.clear()
            bumpEpoch("state transition")
            AetherSupervisor.deathListener = null
            AetherSupervisor.condemnedPeerMoveListener = null
            cancelAllBatches("engine shutdown")
            // Interrupt the dying prepare so its waits, batch
            // polls and measure joins end now; reconnect then
            // claims instead of refusing behind it.
            val dyingPrepare = prepareThread
            if (dyingPrepare != null && dyingPrepare !== Thread.currentThread()) {
                dyingPrepare.interrupt()
            }
        }
        // User stop cancels the in-flight entry start
        // before the rebuild lock wait below: recovery
        // holding that lock sees the generation-scoped
        // cancel, ends its greeting wait and releases the
        // lock, instead of teardown waiting out its bound
        // behind remembered-gateway verifies. Kill and
        // newer-session guards stay with the stop below.
        runCatching {
            AetherSupervisor.cancelInFlightStart("engine shutdown, $initiator")
        }
        var rebuildHeld = false
        try {
            rebuildHeld = try {
                rebuildLock.tryLock(PING_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!rebuildHeld) {
                LivingLog.log(
                    "APP",
                    "shutdown proceeding without rebuild lock past bound, stale serve checkpoints own the rest",
                )
            }
            synchronized(lifecycleLock) {
            synchronized(spareLock) {
                spareEpoch.incrementAndGet()
                spares.clear()
            }
            LivingLog.log(
                "POOL", "spares cleared at shutdown",
                mapOf("reason" to "engine shutdown") + stateFields(),
            )
            watcherSuspicion = false
            lastVerdictWasEntry = null
            stopWatcher("engine shutdown")

            watcherThread = null
            networkDown = false
            upstreamPresent = false
            networkReturnGen.incrementAndGet()
            clearCandidateCaches()
            AetherSupervisor.stageListener = null
            if (counter(0) >= 0) logZeptunCounters()
            LivingLog.log(
                "TUN", "bridge stop requested",
                mapOf(
                    "reason" to "engine shutdown",
                    "callerFn" to LivingLog.callerName(1),
                    "bridge" to if (bridgeIsHev) "hev" else "zeptun",
                ) + stateFields(),
            )
            runCatching { Zeptun.stopSafe() }
            runCatching { HevBridge.stop("engine shutdown") }
            entryOwnerGen = 0
            val servingStopped = runCatching {
                CoreManager.stopServing("engine shutdown")
            }.getOrDefault(false)
            if (servingStopped) {
                synchronized(coreStartLock) { servingOwnerGen = 0 }
            } else {
                LivingLog.log(
                    "APP",
                    "engine shutdown with serving stop unconfirmed, next prepare stops it",
                )
            }
            entrySpawnGen.incrementAndGet()
            runCatching { AetherSupervisor.stop("engine shutdown") }
            activeCandidate = null
            warpServingActive = false
            activeName = ""
            exitIp = ""
            exitCountry = ""
            pingMs = -1
            connectFloor = 0
            cleanPercent = -1
            cleanLevel = ""
            exitRisk = null
            connectedSinceMs = 0
            tunUp = false
            narrationGen.incrementAndGet()
            staleListRefreshPending = false
            sessionRoutingWanted = false
            sessionRouting = false
            if (failedReason != null) {
                setPhase(Phase.FAILED, failedReason)
            } else {
                setPhase(Phase.OFF, "Off")
            }
            }
        } finally {
            if (rebuildHeld) rebuildLock.unlock()
            synchronized(lifecycleLock) { shutdownInFlight = false }
        }
    }

    // ------------------------------------------------------------------ list

    /** The list serving a connect and where it came from. */
    private data class LoadedList(val body: String?, val source: ListSeed.Source)

    /**
     * List loading, cache first. A usable cache serves the connect at
     * once, fresh or stale: under the Collector 12 hour cadence with no
     * download at all, older with a background refresh queued after TUN
     * up, because refreshing in the connect path stalled the entry and
     * killed the tunnel before testing started (device log
     * 2026-12-12). No usable cache serves the built-in seed list
     * shipped in the APK at once, fresh install or old, and the
     * download runs as background refresh through Aether (user
     * order 2026-12-26: never wait for the list). Only with no
     * usable cache and no usable seed does a bounded tunnel
     * download stand in the connect path. The
     * seed is never written to the cache file. A zero-proved round on
     * a stale cache recovers once in the connect path. Fetching is
     * tunnel-only, never direct, and side effects land only for the
     * bound generation and spawn.
     */
    private fun loadList(context: Context, gen: Int): LoadedList {
        val cache = File(context.filesDir, "mixed_cache.txt")
        // Junk guard: an oversized cache is never read whole, and
        // a body counts as the list only at ListSeed's usable
        // floor. One parseable config in a torn or truncated
        // body is not a list and must never lock out the seed
        // or a fresh download (blocker 4).
        val cachedText = if (cache.isFile && cache.length() in 1..LIST_CACHE_MAX_BYTES) {
            StoredFileGuard.readTextCapped(cache, LIST_CACHE_MAX_BYTES)
                .orEmpty()
        } else {
            ""
        }
        val cachedCount = if (cachedText.isEmpty()) 0 else parseListCached(cachedText).size
        val usable = ListSeed.isUsableList(cachedCount)
        if (cachedText.isNotEmpty() && !usable) {
            LivingLog.log(
                "LIST", "on-device cache below usable floor, not serving it",
                mapOf("candidates" to cachedCount.toString()),
            )
        }
        val ageMs = if (usable) System.currentTimeMillis() - cache.lastModified() else Long.MAX_VALUE
        // The built-in seed is read only when no usable
        // cache exists, so an existing cache, fresh or
        // stale, wins exactly as before and never pays the
        // asset read or parse. Precedence lives in
        // ListSeed.plan, tested there.
        val seedText = if (usable) null else ListSeed.read(context)
        val seedUsable = seedText != null &&
            ListSeed.isUsableList(parseListCached(seedText).size)
        val plan = ListSeed.plan(usable, ageMs, LIST_CACHE_MAX_AGE_MS, seedUsable)
        if (plan.useCache && !plan.queueRefreshAfterConnect) {
            LivingLog.log(
                "LIST", "list from fresh cache",
                mapOf("bytes" to cachedText.length.toString(), "ageMs" to ageMs.toString()),
            )
            narrate("Reading cached list", StepKind.LIST)
            staleListRefreshPending = false
            return LoadedList(cachedText, ListSeed.Source.FRESH_CACHE)
        }
        if (plan.useCache) {
            // Stale cache serves connect at once; the refresh
            // runs in background after TUN up. Refreshing in
            // the connect path stalled the entry for 32 s and
            // killed the tunnel before testing even started
            // (device log 2026-12-12). Named adaptation:
            // PattNG subscription updates never block connect.
            // A zero-proved selection round on this stale
            // list recovers once in the connect path instead,
            // ListSeed.staleCacheRecovery, because TUN up and
            // its refresh never arrive when nothing connects.
            LivingLog.log(
                "LIST", "cached list stale, using it now, refresh queued after connect",
                mapOf("ageMs" to ageMs.toString()),
            )
            narrate("Reading cached list", StepKind.LIST)
            staleListRefreshPending = true
            return LoadedList(cachedText, ListSeed.Source.STALE_CACHE)
        }
        if (plan.seedFallback && seedText != null) {
            // User order 2026-12-26: never wait for the list,
            // fresh install or old. A usable seed serves
            // selection at once; the download is background
            // refresh through Aether, queued by prepare and
            // stored as cache on first success. The seed is
            // never written to the cache file.
            LivingLog.log(
                "LIST", "built-in seed list serves now, refresh in background",
                mapOf("bytes" to seedText.length.toString()),
            )
            // Seed truth: no cache stands on this road, so
            // the narration names the built-in list, never
            // a cached list that does not exist.
            narrate(
                "Fresh list unavailable, using built-in list", StepKind.LIST,
            )
            staleListRefreshPending = true
            return LoadedList(seedText, ListSeed.Source.SEED)
        }
        if (cache.exists()) {
            LivingLog.log("LIST", "on-device cache unusable, fetching")
        }
        lastListFetchEntryCondemned = false
        val capture = captureSpawn(gen)
        val body = fetchListBody(plan.fetchTimeoutMs, capture)
        if (body != null) {
            // Store is a fetch side effect: only the bound
            // generation and spawn may write the cache.
            if (sessionAlive(gen) && spawnBound(capture, allowEpochMove = true)) {
                storeCache(context, body)
            } else {
                LivingLog.log("LIST", "downloaded list not stored, generation or spawn moved")
            }
            staleListRefreshPending = false
            return LoadedList(body, ListSeed.Source.DOWNLOADED)
        }
        LivingLog.log("LIST", "no list available from any route")
        return LoadedList(null, ListSeed.Source.NONE)
    }

    /**
     * Tunnel-only list fetch, user ruling 2026-12-11: no
     * direct fallback. Side effects, the entry-death flag
     * and the received-bytes winner credit, land only while
     * the bound generation and spawn still stand: a fetch
     * that finishes after an entry restart must not credit
     * or condemn the road that replaced it.
     */
    private fun fetchListBody(
        timeoutMs: Int = ListSeed.FETCH_TIMEOUT_WITHOUT_SEED_MS,
        capture: SpawnCapture? = null,
    ): String? {
        fun bound(): Boolean =
            capture != null && spawnBound(capture, allowEpochMove = true)
        try {
            val response = SocksHttp.get(
                AetherSupervisor.PORT,
                "raw.githubusercontent.com",
                "/justVisiting992/xray-Config-Collector/main/mixed_iran.txt",
                timeoutMs,
            )
            val fetchedCount = if (response.status == 200) {
                parseListCached(response.body).size
            } else {
                0
            }
            if (response.status == 200 && ListSeed.isUsableList(fetchedCount)) {
                LivingLog.log("LIST", "list fetched through tunnel", mapOf("bytes" to response.body.length.toString()))
                if (bound()) {
                    // The whole body arrived through this
                    // entry spawn: received-bytes proof at
                    // the same 4096 gate, so this carrier,
                    // SNI and fingerprint commit as the
                    // network winner before selection starts.
                    AetherSupervisor.noteEntryReceivedBytes(
                        response.body.length.toLong(), "list fetch",
                    )
                    if (response.body.length >= GhostEntryGuard.RX_PROOF_BYTES) {
                        AetherSupervisor.noteRxProof()
                    }
                    lastListFetchEntryCondemned = false
                } else {
                    LivingLog.log("LIST", "list fetch proof dropped, spawn moved during fetch")
                }
                return response.body
            }
            // An HTTP answer rode the tunnel whole, even an
            // unusable one: the road carried, not condemned.
            if (bound()) lastListFetchEntryCondemned = false
            LivingLog.log(
                "LIST", "tunnel fetch unusable",
                mapOf(
                    "status" to response.status.toString(),
                    "candidates" to fetchedCount.toString(),
                ),
            )
        } catch (e: Exception) {
            // Dial or body failure through a greeted tunnel:
            // the entry road died under the fetch.
            if (bound()) lastListFetchEntryCondemned = true
            LivingLog.log("LIST", "tunnel fetch failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
        return null
    }

    /**
     * Background list refresh (major 10): single-flight with
     * one pending slot, generation and spawn bound, bounded
     * retry with backoff while this session lives, and never
     * overwriting a cache stored after the fetch began. A
     * refresh asked for while another runs queues and drains
     * when the old one finishes, so a new session's stale
     * list is never dropped behind a dying session's refresh.
     * Offline time burns no attempt: the attempt waits for
     * the network instead of spending its delay into it.
     * Fetch side effects land only for the bound generation
     * and spawn. Never in connect path. True when started or
     * queued; the caller clears its pending flag only then.
     */
    private fun startListRefresh(context: Context, gen: Int): Boolean {
        if (gamingBackgroundPaused()) return false
        synchronized(listRefreshLock) {
            if (listRefreshRunning.get()) {
                if (listRefreshGen == gen) return true
                listRefreshPendingGen = gen
                listRefreshPendingContext = context.applicationContext
                LivingLog.log(
                    "LIST", "list refresh queued behind running refresh",
                    mapOf("gen" to gen.toString(), "runningGen" to listRefreshGen.toString()),
                )
                return true
            }
            listRefreshRunning.set(true)
            listRefreshGen = gen
        }
        val appCtx = context.applicationContext
        thread(name = "wayout-list-refresh", isDaemon = true) {
            try {
                val delaysMs = longArrayOf(30_000L, 120_000L, 300_000L)
                var attempt = 0
                while (attempt < delaysMs.size) {
                    try {
                        Thread.sleep(delaysMs[attempt])
                    } catch (e: InterruptedException) {
                        return@thread
                    }
                    // Offline waits inside the same attempt.
                    while (sessionAlive(gen) && networkDown) {
                        try {
                            Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
                        } catch (e: InterruptedException) {
                            return@thread
                        }
                    }
                    if (!sessionAlive(gen)) return@thread
                    var capture = captureSpawn(gen)
                    while (capture == null && sessionAlive(gen)) {
                        // Entry restarting or not greeted yet:
                        // wait inside this attempt instead of
                        // fetching unbound or burning it.
                        try {
                            Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
                        } catch (e: InterruptedException) {
                            return@thread
                        }
                        if (!networkDown) capture = captureSpawn(gen)
                    }
                    while (sessionAlive(gen) && gamingBackgroundPaused()) {
                        try {
                            Thread.sleep(2_000)
                        } catch (e: InterruptedException) {
                            return@thread
                        }
                    }
                    if (!sessionAlive(gen)) return@thread
                    val cache = File(appCtx.filesDir, "mixed_cache.txt")
                    val stampBefore = cache.length() to cache.lastModified()
                    val fetchStartedAt = System.currentTimeMillis()
                    val body = fetchListBody(capture = capture)
                    if (!sessionAlive(gen)) return@thread
                    if (body == null && networkDown) {
                        // The network died under the fetch:
                        // not a failed attempt, wait and retry
                        // the same one on return.
                        LivingLog.log(
                            "LIST", "list refresh fetch interrupted by network loss, attempt kept",
                            mapOf("attempt" to (attempt + 1).toString()),
                        )
                        continue
                    }
                    if (body != null) {
                        if (!spawnBound(capture, allowEpochMove = true)) {
                            LivingLog.log(
                                "LIST", "list refresh result dropped, spawn moved during fetch",
                            )
                            attempt++
                            continue
                        }
                        val stampNow = cache.length() to cache.lastModified()
                        if (stampNow != stampBefore &&
                            cache.lastModified() >= fetchStartedAt
                        ) {
                            LivingLog.log(
                                "LIST",
                                "list refresh result dropped, newer cache already stored",
                            )
                            return@thread
                        }
                        storeCache(appCtx, body)
                        staleListRefreshPending = false
                        LivingLog.log(
                            "LIST",
                            "stale list refreshed in background for next connect",
                            mapOf("attempt" to (attempt + 1).toString()),
                        )
                        return@thread
                    }
                    LivingLog.log(
                        "LIST", "background list refresh attempt failed",
                        mapOf("attempt" to (attempt + 1).toString()),
                    )
                    attempt++
                }
            } finally {
                val pendingGen: Int
                val pendingContext: Context?
                synchronized(listRefreshLock) {
                    listRefreshRunning.set(false)
                    listRefreshGen = -1
                    pendingGen = listRefreshPendingGen
                    pendingContext = listRefreshPendingContext
                    listRefreshPendingGen = -1
                    listRefreshPendingContext = null
                }
                if (pendingGen >= 0 && pendingContext != null && sessionAlive(pendingGen)) {
                    LivingLog.log(
                        "LIST", "queued list refresh draining",
                        mapOf("gen" to pendingGen.toString()),
                    )
                    startListRefresh(pendingContext, pendingGen)
                }
            }
        }
        return true
    }

    private val storeCacheLock = Any()

    private fun storeCache(context: Context, text: String) {
        // Unique tmp per store under one lock: concurrent
        // refreshes shared one tmp name and renamed each
        // other's half-written bodies, and the fallback
        // truncated the good cache in place. A failed rename
        // keeps the old cache whole and says so.
        synchronized(storeCacheLock) {
            val cache = File(context.filesDir, "mixed_cache.txt")
            val tmp = File(
                context.filesDir,
                "mixed_cache.txt." + UUID.randomUUID().toString().take(8) + ".tmp",
            )
            try {
                tmp.writeText(text)
                runCatching {
                    java.io.RandomAccessFile(tmp, "rw").use { it.fd.sync() }
                }
                if (!tmp.renameTo(cache)) {
                    LivingLog.log("LIST", "list cache rename failed, old cache kept")
                }
            } catch (e: Exception) {
                LivingLog.log(
                    "LIST", "list cache store failed, old cache kept",
                    mapOf("error" to (e.message ?: e.javaClass.simpleName)),
                )
            } finally {
                tmp.delete()
            }
        }
        // Fresh list stored: recount selectable countries in the
        // background now, so the country menu never pays the parse
        // on open (user report 2026-12-12).
        Countries.prewarm(context)
    }

    private const val PREFS = "wayout_prefs"
    private const val KEY_COUNTRY = "country"
    private const val KEY_WARP_PROTOCOL = "warp_protocol"
    private const val KEY_GAMING_MODE = "gaming_mode"
    private const val GAMING_SEARCH_START_BUDGET_MS = 75_000L
    private const val GAMING_SEARCH_RESTORE_BUDGET_MS = 90_000L
    private const val KEY_ROUTING_ENABLED = "routing_enabled"
    private const val KEY_MANUAL_BYPASS = "manual_bypass"
    private const val KEY_BYPASS_LAN = "bypass_lan"
    private const val KEY_MODE = "pref_mode"
    private const val KEY_KILL_SWITCH = "pref_kill_switch"
    private const val KEY_GPS_ENABLED = "gps_spoof_enabled"
    private const val KEY_GPS_SOURCE = "gps_spoof_source"
    private const val KEY_GPS_PICKED_LAT = "gps_spoof_picked_lat"
    private const val KEY_GPS_PICKED_LNG = "gps_spoof_picked_lng"
    private const val KEY_LAN_SHARING = "pref_proxy_sharing_enabled"
    private const val KEY_LAN_AUTH = "pref_socks_auth_enabled"
    private const val KEY_LAN_USERNAME = "pref_socks_username"
    private const val KEY_LAN_PASSWORD = "pref_socks_password"
    private const val KEY_LAN_PORT = "pref_socks_port"
    const val DEFAULT_LAN_PORT = 11080
    private const val KEY_APP_THEME = "app_theme"
    private const val KEY_PURE_BLACK = "pure_black"
    private const val KEY_APP_ACCENT = "app_accent"
    private const val KEY_GEO_SOURCE = "geo_source"
    private const val KEY_GEO_UPDATED_AT = "geo_updated_at"
    private const val KEY_PER_APP_ENABLED = "per_app_enabled"
    private const val KEY_PER_APP_SET = "per_app_set"
    private const val KEY_PER_APP_BYPASS = "per_app_bypass"
    private const val HISTORY_CAP = 120
    // PattNG SettingsManager.getRealPingConcurrency default,
    // clamped 1..128 there; no setting here, the default itself.
    private const val REAL_PING_CONCURRENCY = 16
    // Incident verdict cap: the length of Mullvad's establish
    // sequence (4 s, 8 s, 15 s cap) applied to verdicts.
    private const val INCIDENT_MAX_VERDICTS = 3
    // Audit H3 scan budget, named adaptation from copied values:
    // three concurrency rounds, three PattNG 12 s test budgets.
    private const val MAX_TESTED_CANDIDATES = REAL_PING_CONCURRENCY * 3
    private const val BATCH_DEADLINE_MS = 36_000L
    // Poor entry road: Aether exitloc past PattNG's 1 s
    // tcping budget (RealPingWorkerService socketConnectTime
    // 1000). Selection rescans the gateway and caps batch
    // width on such a road instead of failing the connect.
    private const val ENTRY_POOR_ROAD_MS = 1_000L
    // Country proof trace bound: PattNG's 12 s test budget,
    // never past the batch deadline still standing. The
    // minimum is three trace hosts at their 2 s floor.
    private const val COUNTRY_PROOF_TIMEOUT_MS = 12_000L
    private const val COUNTRY_PROOF_MIN_MS = 6_000L
    // PattNG NetworkMonitor HANDOVER_DEBOUNCE_MS, copied unchanged.
    private const val HANDOVER_DEBOUNCE_MS = 1_000L
    // Slice 1 named adaptations from copied values: minimum
    // reload interval is Mullvad's ping timeout below, claim
    // budget is Mullvad's traffic timeout below, reload
    // budget is two Aether attempt budgets of 120 s.
    private const val RELOAD_MIN_INTERVAL_MS = 15_000L
    private const val HANDOVER_CLAIM_BUDGET_MS = 120_000L
    private const val RELOAD_BUDGET_MS = 240_000L
    // Mullvad TunnelMonitorTimings defaults, copied unchanged.
    private const val HEARTBEAT_PING_INTERVAL_MS = 10_000L
    private const val HEARTBEAT_REPLY_TIMEOUT_MS = 3_000L
    private const val TRAFFIC_FLOW_TIMEOUT_MS = HEARTBEAT_PING_INTERVAL_MS / 2
    private const val PING_TIMEOUT_MS = 15_000L
    private const val PING_DELAY_MS = 3_000L
    private const val INITIAL_ESTABLISH_TIMEOUT_MS = 4_000L
    private const val ESTABLISH_TIMEOUT_MULTIPLIER = 2L
    private const val CONNECTIVITY_CHECK_INTERVAL_MS = 1_000L
    private const val INBOUND_TRAFFIC_TIMEOUT_MS = 5_000L
    private const val TRAFFIC_TIMEOUT_MS = 120_000L
    // Core-flow rise that counts as guest traffic at verdict
    // time: above one probe or cleanness fetch, far below
    // one second of real LAN use.
    private const val CORE_FLOW_MIN_BYTES = 4_096L
    // Spares (user order 2026-12-11): five total ready configs,
    // serving plus four spares, filled before serving only.
    private const val SPARE_TARGET = 4

    /**
     * Next exit winner collect window after the first proof:
     * in-flight measures only, no new probes, so the random
     * winner costs at most this much switch time and usually
     * far less when the window drains first.
     */
    private const val NEXT_EXIT_COLLECT_MS = 1_200L
    // Five-minute memory interval, named adaptation from the
    // original spare re-probe cadence: dead-candidate memory
    // and the proven-country cache expire on it. Spares
    // themselves are never re-probed beside serving.
    private const val SPARE_REPROBE_MS = 300_000L
    // Expected-traffic threshold for the frozen-bridge watch,
    // named adaptation: far above a probe's own bytes, far
    // below a stream the user would feel.
    private const val SPARE_BUSY_BYTES_PER_SEC = 128L * 1024
    // Collector publish cadence, see loadList.
    private const val LIST_CACHE_MAX_AGE_MS = 12L * 60 * 60 * 1000
    // Subscription refresh age: PattNG SubscriptionItem update
    // interval defaults to 24 hours; 12 hours here matches the
    // Collector cadence above, the named adaptation.
    private const val SUB_REFRESH_MAX_AGE_MS = 12L * 60 * 60 * 1000
    // The SocksHttp text cap: a cache larger than a fetch could
    // ever have produced is junk, not a list.
    private const val LIST_CACHE_MAX_BYTES = 16L * 1024 * 1024
}
