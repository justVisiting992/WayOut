package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import app.wayout.proxy.Countries
import app.wayout.proxy.ProxyCandidate
import app.wayout.proxy.ProxyLink
import dev.zeptun.Zeptun
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Step 1 teardown state (user-directed, 2026-12-11): every invented
 * probing, heartbeat, pool, priority, sweep, takeover, ladder, refill
 * and diagnosis mechanism is removed. What remains is the plain chain:
 * Aether entry up, list loaded through its tunnel, candidates in
 * random order checked by PattNG's real delay test behind the live
 * Aether session, first answering config serves, one exit proof for
 * display, TUN up. After TUN up, four verified spares are kept
 * ready beside the serving config (five total, user order
 * 2026-12-11), filled and re-probed in the background yielding
 * to live traffic. The stall watcher is copied
 * from Mullvad iOS TunnelMonitor: one counter-reading thread, its
 * state machine and timings, PattNG real delay as the ping, never
 * switching away from a pinned config.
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

    @Volatile
    var exitCountry: String = ""
        private set

    /** Last watcher ping reply delay, PattNG real delay method. */
    @Volatile
    var pingMs: Long = -1
        private set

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

    /** Parsed list: the Automatic pool, source of the Country pool. */
    @Volatile
    private var candidates: List<ProxyCandidate> = emptyList()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var watcherThread: Thread? = null

    // ---------------------------------------------------------- spares
    // Five total ready configs (user order 2026-12-11): the
    // serving config plus four verified spares, no asleep pool.
    // Spares are filled only after the first healthy config is
    // serving and TUN is up, so filling never delays connect.
    // Method copied: PattNG real delay batch behind the live
    // Aether session, same as checked-first selection.
    // Adaptations, named: spare fill concurrency is 2, not
    // PattNG's 16 list-testing concurrency, because fill runs
    // beside live user traffic through the same Aether session
    // and must not make hiccups; re-probe is one spare at a
    // time every SPARE_REPROBE_MS, staggered, skipped while
    // traffic is busy, the watcher suspects a stall, a switch
    // or handover runs, the device is offline, or the serving
    // config is pinned (pinned negates switching, so spare
    // probing would only spend battery; it resumes on unpin).
    /**
     * A verified spare, tagged with the pool and the spare epoch
     * it was verified under (slice 1). takeSpare serves only a
     * spare whose pool still is the selected pool, whose epoch
     * still is current, and whose age is inside the re-probe
     * interval; anything else is dropped, never served stale.
     */
    private data class Spare(
        val candidate: ProxyCandidate,
        val delayMs: Long,
        val verifiedAtMs: Long,
        val poolCode: String?,
        val epoch: Int,
        // Early-refresh due time, staggered by slot (see
        // SPARE_EARLY_MARGIN_MS): re-probe starts before the
        // freshness interval ends, never at expiry, and four
        // spares verified together do not expire together.
        val dueAtMs: Long = 0L,
        // Exit country proven through the candidate chain
        // before this spare was kept, when a country pool
        // required it. Null under Automatic or Saved, where
        // no country proof runs. A country pool serves only
        // spares proven in that country, never name-flagged.
        val provenCountry: String? = null,
    )

    /** Staggered early-refresh due time for the spare taking slot [slot]. */
    private fun spareDueAtMs(verifiedAtMs: Long, slot: Int): Long =
        verifiedAtMs + SPARE_REPROBE_MS - SPARE_EARLY_MARGIN_MS +
            slot.coerceIn(0, SPARE_TARGET - 1) * SPARE_REPROBE_STAGGER_MS

    private val spareLock = Any()
    private val spares = ArrayList<Spare>()
    private val spareGen = AtomicInteger(0)

    /**
     * Spare epoch: bumped whenever the ground under verified
     * spares moves, pool change, network loss or handover,
     * entry recovery, session start or end. A fill or re-probe
     * that completes under an old epoch adds nothing, so a
     * cleared spare can never resurrect. Method copied:
     * PattNG's ownership identity, ReloadOutcome.goesOn and
     * handoverReloads, where only the monitor that asked may
     * act while it is still current. Named adaptation: the
     * identity here is an epoch counter, because WayOut has
     * several actors (switch, stall, recovery, handover,
     * wake, spare keeper) and no monitor object per actor.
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

    @Volatile
    private var spareThread: Thread? = null

    /** Watcher suspicion: last ping unanswered. Spare probing pauses. */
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
                        ":dueInMs=" + (spare.dueAtMs - now) +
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
        "keeperToken" to spareGen.get().toString(),
        "spares" to spareCount().toString(),
        "spareAgesMs" to spareAgeMsField(),
        "bridge" to if (bridgeIsHev) "hev" else "zeptun",
        "servingRunning" to CoreManager.isServingRunning().toString(),
        "aetherRunning" to AetherSupervisor.isRunning().toString(),
        "networkDown" to networkDown.toString(),
        "switching" to switching.get().toString(),
        "suspicion" to watcherSuspicion.toString(),
        "active" to (activeCandidate?.name ?: "none"),
    )

    private fun wakeSpares() {
        spareThread?.interrupt()
    }

    private fun clearSpares(reason: String) {
        val callerFn = LivingLog.callerName(1)
        val agesBefore = spareAgesField()
        val epochAfter = spareEpoch.incrementAndGet()
        synchronized(spareLock) {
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
        wakeSpares()
    }

    /**
     * Mark spares due for re-probe (network changed under
     * them). The epoch moves too, so a fill or re-probe from
     * before the change cannot complete into the new ground;
     * the held spares are retagged to the new epoch with a
     * zeroed verify time, which takeSpare reads as expired
     * until the keeper re-probes them.
     */
    private fun staleSpares(reason: String) {
        val epoch = spareEpoch.incrementAndGet()
        synchronized(spareLock) {
            for (i in spares.indices) spares[i] = spares[i].copy(verifiedAtMs = 0L, epoch = epoch, dueAtMs = 0L)
        }
        LivingLog.log(
            "POOL", "spares marked for re-probe",
            mapOf(
                "reason" to reason, "callerFn" to LivingLog.callerName(1),
                "spareEpoch" to epoch.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        wakeSpares()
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
        val epoch = spareEpoch.incrementAndGet()
        val pool = selectedCountryCode
        val context = appContext
        synchronized(spareLock) {
            val kept = spares.filter { spare ->
                when {
                    // Automatic and a picked single rotate over the
                    // automatic pool, so every spare stays a member.
                    pool == null || oneIdOf(pool) != null -> true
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
        wakeSpares()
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
        val current = activeCandidate
        synchronized(spareLock) {
            // Validity at take time (slice 1): age inside the
            // re-probe interval, pool still selected, epoch
            // still current. Invalid spares are dropped here,
            // so the keeper refills instead of a switch ever
            // serving a stale, wrong-pool or pre-change spare.
            val now = nowMs()
            val epoch = spareEpoch.get()
            val pool = selectedCountryCode
            // Wrong pool or epoch: dropped. Merely old: kept
            // for the keeper to re-probe, just never served.
            val invalid = spares.filter { it.poolCode != pool || it.epoch != epoch }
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
                wakeSpares()
            }
            // No age expiry: PattNG leaves profiles untested
            // beside a live Aether session, and device log
            // 2026-12-12 proved candidate measures beside the
            // serving controller kill its pipe (serving
            // measure closed pipe forever after spare fill,
            // exit proof connection closed, traffic stalled).
            // Spares are verified before serving starts and
            // never re-probed beside it; age is logged and
            // the switch exit proof validates the spare.
            val required = requiredCountry()
            val usable = spares.filter {
                (exactRaw == null || it.candidate.raw == exactRaw) &&
                    it.candidate.raw != current?.raw && it.verifiedAtMs > 0L &&
                    (required == null ||
                        it.provenCountry?.equals(required, ignoreCase = true) == true)
            }
            val chosen = if (differentDataCenter && current != null) {
                usable.firstOrNull { dataCenterKey(it.candidate) != dataCenterKey(current) }
                    ?: usable.firstOrNull()
            } else {
                usable.firstOrNull()
            } ?: run {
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

    /** Monotonic time of last exit-bound proof: exit trace or successful ping (audit H9). */
    @Volatile
    private var lastExitProofMs = 0L

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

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
    @Volatile
    private var entryRestartPending = false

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

    private fun resetIncident() {
        incidentVerdicts = 0
        incidentBudget = null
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
    }

    /** Last automatic cleanness failure per identity key, for failure backoff. */
    private val cleannessFailAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val sessionGen = AtomicInteger(0)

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

    val connectedAtMs: Long
        get() = connectedSinceMs

    @Volatile
    var stateListener: (() -> Unit)? = null

    private fun fireStateListener() {
        val listener = stateListener ?: return
        runCatching { listener() }
    }

    private fun sessionAlive(gen: Int): Boolean = !stopped && gen == sessionGen.get()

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
                "keeperToken" to spareGen.get().toString(),
                "spareAgesMs" to spareAgeMsField(),
                "bridge" to if (bridgeIsHev) "hev" else "zeptun",
                "servingRunning" to CoreManager.isServingRunning().toString(),
                "aetherRunning" to AetherSupervisor.isRunning().toString(),
                "probeGateFree" to probeGate.availablePermits().toString(),
                "probeGateWaiting" to probeGate.queueLength.toString(),
                "coreDownTotalBytes" to trafficDownTotalBytes.toString(),
                "coreUpTotalBytes" to trafficUpTotalBytes.toString(),
            ),
        )
    }

    private inline fun <T> withRebuildLock(reason: String, block: () -> T): T {
        val waitStart = nowMs()
        LivingLog.log("LOCK", "rebuild lock wait", mapOf("reason" to reason))
        rebuildLock.lock()
        try {
            val waited = nowMs() - waitStart
            LivingLog.log(
                "LOCK", "rebuild lock acquired",
                mapOf("reason" to reason, "waitMs" to waited.toString()),
            )
            val result = block()
            LivingLog.log(
                "LOCK", "rebuild lock released",
                mapOf(
                    "reason" to reason,
                    "heldMs" to (nowMs() - waitStart - waited).toString(),
                ),
            )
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
        synchronized(historyLock) { history.clear() }
    }

    private val narrationGen = AtomicInteger(0)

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
            val gen = narrationGen.incrementAndGet()
            thread(name = "wayout-narration-revert", isDaemon = true) {
                while (true) {
                    try {
                        Thread.sleep(HEARTBEAT_PING_INTERVAL_MS)
                    } catch (e: InterruptedException) {
                        return@thread
                    }
                    if (gen != narrationGen.get() || phase != Phase.CONNECTED) return@thread
                    if (watcherSuspicion || networkDown) continue
                    if (narration == text) {
                        narration = statusLine
                        fireStateListener()
                    }
                    return@thread
                }
            }
        } else {
            narrationGen.incrementAndGet()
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
            narrate("Settings saved, network changes apply on next connection", StepKind.STATE)
        } else if (phase != Phase.OFF && phase != Phase.FAILED) {
            narrate("Settings saved, network changes apply on next connection", StepKind.STATE)
        }
    }

    /** Favorites changed: spares verified from the old set are invalid (slice 3). */
    fun onFavoritesChanged() {
        if (selectedCountryCode == SAVED_CODE) {
            clearSpares("favorites changed")
        }
    }

    /** Honest failure with a retained reason (slice 3), for service-side failures. */
    fun markFailed(reason: String) {
        if (phase != Phase.OFF) setPhase(Phase.FAILED, reason)
    }

    /** TUN raised by the service; CONNECTED requires this plus exit proof (slice 3). */
    @Volatile
    private var tunUp = false

    @Volatile
    private var staleListRefreshPending = false

    private fun servingPhase(): Boolean =
        phase == Phase.CONNECTED || phase == Phase.PROVING

    /**
     * The only road to CONNECTED (slice 3): TUN up and an exit
     * proof landed. Called from onTunUp, from a proven serve,
     * and from the proof retry after TUN up.
     */
    private fun markConnectedIfProven(gen: Int) {
        if (!sessionAlive(gen) || !tunUp || phase != Phase.PROVING) return
        if (exitIp.isEmpty()) return
        connectedSinceMs = System.currentTimeMillis()
        setPhase(Phase.CONNECTED, "Connected")
        scoreCleanness(gen, exitIp)
        // The keeper loop runs only while CONNECTED, so a
        // keeper started in PROVING has already exited; start
        // it on the transition itself.
        startSpares(gen, "connected on exit proof")
    }

    private fun markConnectedOnWatcherReply(gen: Int) {
        if (!sessionAlive(gen) || !tunUp || phase != Phase.PROVING) return
        connectedSinceMs = System.currentTimeMillis()
        LivingLog.log("CHAIN", "connected on watcher real delay reply, exit ip proof still retrying")
        setPhase(Phase.CONNECTED, "Connected")
        startSpares(gen, "connected on watcher reply")
    }

    // ------------------------------------------------------------- selection
    // Pools are candidate sets: Automatic is the full list, Country
    // is the flagged configs, Favorites is the starred configs.
    // Selection from a pool is random order, checked first.

    fun loadSelection(context: Context) {
        appContext = context.applicationContext
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        selectedCountryCode = prefs.getString(KEY_COUNTRY, null)
        // A subscription or single removed while the app was dead
        // leaves a stored code pointing nowhere; clear it to
        // Automatic instead of selecting an empty pool.
        val subId = subIdOf(selectedCountryCode)
        val oneId = oneIdOf(selectedCountryCode)
        val stale = (subId != null && Subscriptions.kindOf(context, subId) != Subscriptions.Kind.SUB) ||
            (oneId != null && Subscriptions.kindOf(context, oneId) != Subscriptions.Kind.SINGLE)
        if (stale) {
            LivingLog.log(
                "POOL", "stored subscription selection gone, cleared to automatic",
                mapOf("pool" to (selectedCountryCode ?: "automatic")),
            )
            selectedCountryCode = null
            prefs.edit().putString(KEY_COUNTRY, null).apply()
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
        val candidate = activeCandidate ?: return null
        val starred = SavedExits.toggleStar(
            context,
            SavedExits.Saved(candidate.raw, candidate.name, exitIp, exitCountry),
        )
        onFavoritesChanged()
        narrate(if (starred) "Exit saved" else "Exit removed from saved", StepKind.POOL)
        return starred
    }

    fun togglePinActive(context: Context): Boolean? {
        if (phase != Phase.CONNECTED || exitIp.isEmpty()) return null
        val raw = activeCandidate?.raw ?: return null
        val nowPinned = SavedExits.pinned(context) != raw
        SavedExits.setPinned(context, if (nowPinned) raw else null)
        LivingLog.log("POOL", if (nowPinned) "pinned, spare probing suspended" else "unpinned, spare probing resumed")
        wakeSpares()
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
        Subscriptions.refreshIfStaleAsync(context, id, SUB_REFRESH_MAX_AGE_MS)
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
     * A subscription entry was removed in storage. Selection or an
     * exact pick pointing at it clears to Automatic, switching live
     * through the one intent road; spares holding removed configs
     * drop so a removed config is never served from the ready set.
     */
    fun onSubscriptionRemoved(context: Context, id: String, raw: String?) {
        appContext = context.applicationContext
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
        val pool = selectedCountryCode
        if (pool != null && oneIdOf(pool) == null && subIdOf(pool) == null) return
        val context = appContext ?: return
        val poolRaws = poolCandidates().map { it.raw }.toHashSet()
        val epoch = spareEpoch.incrementAndGet()
        synchronized(spareLock) {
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
        wakeSpares()
    }

    private fun selectPool(context: Context, code: String?) {
        // A pool choice supersedes any exact starred pick.
        if (SavedExits.exactPick(context) != null) {
            SavedExits.setExactPick(context, null)
            LivingLog.log("POOL", "exact saved pick cleared by pool choice")
        }
        val changed = selectedCountryCode != code
        selectedCountryCode = code
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_COUNTRY, code).apply()
        LivingLog.log("APP", "pool selection", mapOf("pool" to (code ?: "automatic")))
        if (changed) retainSparesForPool()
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
        switchFromPool(reason = "next exit", differentDataCenter = true)
    }

    /**
     * Exact starred pick from the Saved exits list. Off: stored
     * for next connect, sole checked candidate then, consumed
     * on serve, never a pin (watcher stays free). Live: switch
     * to that exact config, checked then exit-proven, staying
     * on the current exit when it does not answer or prove.
     * Pool becomes Saved exits either way. A standing pin on
     * another exit is cleared: this pick is the newer order.
     */
    fun pickSavedExact(context: Context, raw: String) {
        appContext = context.applicationContext
        if (activeCandidate?.raw == raw && servingPhase()) {
            narrate("Already on this saved exit", StepKind.POOL)
            return
        }
        val poolChanged = selectedCountryCode != SAVED_CODE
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
        if (phase == Phase.OFF || phase == Phase.FAILED) {
            narrate("Saved exit picked for next connection", StepKind.POOL)
            return
        }
        switchFromPool(reason = "exact saved pick", differentDataCenter = false, exactRaw = raw)
    }

    /** Manual cleanness recheck: forced fetch, cache bypassed. */
    fun checkCleannessNow() {
        if (phase != Phase.CONNECTED || networkDown) return
        val gen = sessionGen.get()
        val ip = exitIp
        if (ip.isNotEmpty()) {
            LivingLog.log("CLEAN", "manual cleanness recheck", mapOf("ip" to ip))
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
                CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 20_000)
            } finally {
                releaseProbePermits(1, "cleanness proof")
            } ?: return@thread
            if (!owns(gen, epoch) || activeCandidate?.raw != activeRaw) {
                LivingLog.log("CLEAN", "cleanness proof stale, ownership moved, dropped")
                return@thread
            }
            exitIp = proof.ip
            exitCountry = proof.country
            lastExitProofMs = nowMs()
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
        if (networkDown) return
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
                    "ip" to ip,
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ROUTING_ENABLED, true)

    fun setRoutingEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ROUTING_ENABLED, enabled).apply()
        LivingLog.log("APP", if (enabled) "routing turned on" else "routing turned off")
    }

    // PattNG SettingsManager.isVpnMode copy: pref_mode, VPN default,
    // anything else is proxy only. Named adaptation: SharedPreferences
    // store instead of MMKV, same values.
    fun isVpnMode(context: Context): Boolean {
        val mode = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MODE, null)
        return mode == null || mode == "VPN"
    }

    fun setVpnMode(context: Context, vpn: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, if (vpn) "VPN" else "Proxy").apply()
        LivingLog.log("APP", if (vpn) "mode set to VPN" else "mode set to proxy only")
    }

    // PattNG proxy sharing copy: PREF_PROXY_SHARING gates the LAN
    // listen, PREF_SOCKS_PORT, PREF_SOCKS_USERNAME and
    // PREF_SOCKS_PASSWORD carry the shared inbound's port and
    // credentials, SettingsManager trims credentials and treats
    // empty as absent. Named adaptations: SharedPreferences store
    // instead of MMKV, sharing defaults on per user order (PattNG
    // defaults off), a credentials switch of its own (off means no
    // auth whatever the fields hold), and the LAN inbound is its
    // own inbound beside the loopback one, so credentials never
    // lock the TUN bridge and the internal proofs out of the
    // serving SOCKS they dial without auth.
    fun lanSharing(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_LAN_SHARING, true)

    fun lanAuthEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_LAN_AUTH, false)

    fun lanUsername(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAN_USERNAME, "") ?: ""

    fun lanPassword(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAN_PASSWORD, "") ?: ""

    fun lanPort(context: Context): Int {
        val port = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_LAN_PORT, DEFAULT_LAN_PORT)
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
     * network's own link address, then any site-local address.
     * Named limit: Android publishes no hotspot address API, the
     * interface name and gateway shape are the evidence.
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
        fun isTethering(name: String): Boolean =
            name.startsWith("ap") || name.startsWith("softap") || name.startsWith("swlan") ||
                name.startsWith("rndis") || name.startsWith("ncm") || name.startsWith("bt-pan") ||
                (name.startsWith("wlan") && name != "wlan0")
        val tethering = candidates.filter { isTethering(it.name) }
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
        val any = candidates.firstOrNull { it.name.startsWith("wlan") || it.name.startsWith("eth") }
            ?: candidates.firstOrNull()
        return any?.let { LanShareAddress(it.ip, hotspot = false) }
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
        val pw = if (auth && user.isNotEmpty() && pass.isNotEmpty()) "$user:$pass" else ":"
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BYPASS_LAN, true)

    fun appThemeId(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_APP_THEME, "system") ?: "system"

    fun pureBlack(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PURE_BLACK, false)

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

    fun geoSource(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GEO_SOURCE, GeoAssets.DEFAULT_SOURCE) ?: GeoAssets.DEFAULT_SOURCE

    fun setGeoSource(context: Context, source: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_GEO_SOURCE, source).apply()
        LivingLog.log("APP", "routing data source changed", mapOf("source" to source))
    }

    fun geoUpdatedAt(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_GEO_UPDATED_AT, 0L)

    fun setGeoUpdatedAt(context: Context, atMs: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_GEO_UPDATED_AT, atMs).apply()
    }

    fun perAppEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PER_APP_ENABLED, false)

    fun setPerAppEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PER_APP_ENABLED, enabled).apply()
        LivingLog.log("APP", if (enabled) "split tunneling turned on" else "split tunneling turned off")
    }

    fun perAppSet(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_PER_APP_SET, emptySet()) ?: emptySet()

    fun setPerAppSet(context: Context, packages: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_PER_APP_SET, packages).apply()
        LivingLog.log("APP", "split tunneling selection changed", mapOf("apps" to packages.size.toString()))
    }

    fun perAppBypass(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PER_APP_BYPASS, false)

    fun setPerAppBypass(context: Context, bypass: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PER_APP_BYPASS, bypass).apply()
        LivingLog.log("APP", if (bypass) "split tunneling bypass mode on" else "split tunneling bypass mode off")
    }

    // ------------------------------------------------------------- connect

    /**
     * The plain connect: entry, list, candidates checked in random
     * order by PattNG's real delay test, first answering config
     * serves, one exit proof for display, connected. No ranking,
     * no pool. Returns false on entry, list, no answering config,
     * or core failure; a failed display proof does not fail the
     * connect.
     */
    fun prepare(context: Context): Boolean {
        val gen: Int
        synchronized(lifecycleLock) {
            if (prepareInFlightGen != 0) {
                LivingLog.log("APP", "prepare refused, earlier prepare still running")
                return false
            }
            stopped = false
            val previousGen = sessionGen.get()
            gen = sessionGen.incrementAndGet()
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
            prepareInFlightGen = gen
            // New session, new ground (slice 1): queued switches,
            // epochs and single-flight flags from any earlier
            // session are reset, never carried into this one.
            pendingSwitch.set(null)
            pendingHandover = false
            handoverDuringConnect = false
            switching.set(false)
            recoveringEntry.set(false)
            reloading.set(false)
            proofRetryClaim.set(null)
            wakeClaim.set(null)
            deadCandidates.clear()
            cleannessInFlight.clear()
            cleannessForcePending.clear()
            bumpEpoch("state transition")
            spareEpoch.incrementAndGet()
            captiveDown = false
            entryPausedOffline = false
            entryRestartPending = false
            pendingReturnChanged = false
            resetIncident()
            cleannessFailAtMs.clear()
            clearTrafficNumbers()
            tunUp = false
            appContext = context.applicationContext
            LivingLog.init(context)
            loadSelection(context)
            clearHistory()
            connectFloor = 0
            connectedSinceMs = 0
            exitIp = ""
            exitCountry = ""
            pingMs = -1
            clearCleanness()
            LivingLog.log(
                "POOL", "spares cleared at prepare",
                mapOf(
                    "reason" to "new session prepare",
                    "spareAgesBefore" to spareAgesField(),
                ) + stateFields(),
            )
            synchronized(spareLock) { spares.clear() }
            watcherSuspicion = false
            lastVerdictWasEntry = null
            lastExitProofMs = 0L
            activeCandidate = null
            noteConnectFloor(5)
            setPhase(Phase.ENTRY, "Connecting entry")
        }
        var result = false
        try {
            result = prepareBody(context, gen)
            return result
        } finally {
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
            if (activeGen != gen) {
                LivingLog.log("APP", "stale prepare cleanup skipped, newer session owns cores")
                return
            }
            LivingLog.log("APP", "prepare stale or failed cleanup, stopping entry and core")
            CoreManager.stopServing("prepare stale or failed cleanup")
            AetherSupervisor.stop("prepare stale or failed cleanup")
        }
    }

    /** Entry start for prepare, with post-start stale cleanup. */
    private fun startEntryForPrepare(gen: Int, context: Context): Boolean {
        if (!sessionAlive(gen)) return false
        val started = AetherSupervisor.start(context, "connect prepare entry")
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
        if (!sessionAlive(gen)) return false
        val started = CoreManager.startServing(awake, routing, "connect prepare serving")
        if (!sessionAlive(gen)) {
            finishPrepareCleanup(gen)
            return false
        }
        return started
    }

    private fun finishPrepareCleanup(gen: Int) {
        synchronized(lifecycleLock) {
            if (activeGen != gen) return
            CoreManager.stopServing("prepare stale cleanup after start")
            AetherSupervisor.stop("prepare stale cleanup after start")
        }
    }

    /** True when the selected pool holds configs without the mixed list. */
    private fun hasPoolWithoutList(context: Context): Boolean {
        val selected = selectedCountryCode
        return when {
            subIdOf(selected) != null ->
                Subscriptions.subCandidates(context, subIdOf(selected)!!).isNotEmpty()
            oneIdOf(selected) != null ->
                Subscriptions.singleRaw(context, oneIdOf(selected)!!) != null
            selected == SAVED_CODE -> SavedExits.all(context).isNotEmpty()
            selected == null -> Subscriptions.manualCandidates(context).isNotEmpty()
            else -> false
        }
    }

    private fun prepareBody(context: Context, gen: Int): Boolean {
        CoreManager.init(context)
        AetherSupervisor.stageListener = { stage ->
            // Honest narration in every entry restart, not
            // only first connect: recovery and handover
            // reload narrate Aether's own stages too.
            if (phase == Phase.ENTRY || recoveringEntry.get() || reloading.get()) {
                narrate(stage, StepKind.ENTRY)
            }
        }
        AetherSupervisor.deathListener = { onEntryDied(gen) }
        noteNetworkKey(context)
        noteInitialNetwork(context)
        // Offline pause in every connect phase (slice 1):
        // entry and list wait quietly while the device
        // network is down, captive included, and resume on
        // its return, instead of scanning a dead network or
        // failing the connect. The loop ends only on a
        // loaded list, a real failure with network up, or
        // the session ending.
        var body: String? = null
        while (body == null) {
            if (!waitForNetwork(gen)) return false
            setPhase(Phase.ENTRY, "Connecting entry")
            noteNetworkKey(context)
            if (!startEntryForPrepare(gen, context)) {
                if (!sessionAlive(gen)) return false
                if (networkDown) {
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    continue
                }
                setPhase(Phase.FAILED, "Entry down")
                return false
            }
            noteConnectFloor(30)
            if (!sessionAlive(gen)) return false
            setPhase(Phase.LIST, "Fetching list")
            body = loadList(context)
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
                    break
                }
                setPhase(Phase.FAILED, "No list")
                AetherSupervisor.stop("connect failed, no list")
                return false
            }
        }
        narrate("Parsing list", StepKind.LIST)
        val candidates = ProxyLink.parseAll(body.orEmpty())
        this.candidates = candidates
        LivingLog.log("LIST", "candidates parsed", mapOf("count" to candidates.size.toString()))
        noteConnectFloor(45)
        if (!sessionAlive(gen)) return false
        setPhase(Phase.TESTING, "Checking configs")
        // One scan budget for the whole connect selection,
        // across pool-change re-picks: 48 tested, 36 s of
        // network-up time, never reset per pickChecked call.
        val scanBudget = ScanBudget()
        var picked: Picked? = null
        var first: ProxyCandidate? = null
        var selectionAttempts = 0
        while (first == null && selectionAttempts < SPARE_TARGET + 1) {
            selectionAttempts++
            picked = pickChecked(gen, exclude = null, budget = scanBudget)
            if (picked == null) break
            if (routingEnabled(context)) {
                // Geo wait hook: offline during the geo ensure
                // waits quietly and retries on return with the
                // entry restarted, exactly like every other
                // connect phase, instead of downloading into a
                // dead network and silently losing routing.
                // Honest narration while geo downloads (slice
                // 3): the phase stays TESTING, the line names
                // the wait and each file.
                var geo: GeoAssets.EnsureResult? = null
                while (geo == null || (!geo.allPresent && networkDown)) {
                    if (!waitForNetwork(gen)) return false
                    if (!ensureEntryUp(gen, context)) {
                        if (networkDown) continue
                        if (sessionAlive(gen)) setPhase(Phase.FAILED, "Entry down")
                        return false
                    }
                    geo = GeoAssets.ensure(context) { name ->
                        narrate("Downloading routing data: $name", StepKind.LIST)
                    }
                    if (!sessionAlive(gen)) return false
                    if (!geo.allPresent && networkDown) {
                        narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    }
                }
                LivingLog.log(
                    "APP",
                    if (geo.allPresent) "geo data ready" else "geo data ensure failed, routing off this session",
                    mapOf("fetched" to geo.fetched.joinToString(",")),
                )
                if (!geo.allPresent) {
                    narrate("Routing data unavailable, routing off", StepKind.LIST, StepTone.WARN)
                }
            }
            if (!sessionAlive(gen)) return false
            // Pool snapshot recheck at the serve moment: a
            // pool change during checking or the geo wait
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
                        emptyFavorites -> "No saved exits"
                        emptySubscription -> "Subscription has no configs"
                        exactDead && oneIdOf(selectedCountryCode) != null ->
                            "Picked config not answering"
                        exactDead -> "Saved exit not answering"
                        pinnedDead -> "Pinned exit not answering"
                        else -> "No answering config"
                    },
                )
                AetherSupervisor.stop("connect failed, no answering config")
            }
            return false
        }
        activeCandidate = first
        activeName = first.name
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
            fillSpares(gen, spareGen.get())
        }
        LivingLog.log(
            "CHAIN",
            "serving first answering config, checked before selection",
            mapOf("name" to first.name, "endpoint" to "${first.server}:${first.port}"),
        )
        val servingStarted = startServingForPrepare(gen, listOf(first), routingEnabled(context))
        if (servingStarted && SavedExits.exactPick(context) == first.raw) {
            SavedExits.setExactPick(context, null)
            LivingLog.log("POOL", "exact pick consumed on connect serve", mapOf("name" to first.name))
        }
        if (!servingStarted) {
            if (sessionAlive(gen)) {
                setPhase(Phase.FAILED, "Core failed")
                AetherSupervisor.stop("connect failed, core failed")
            }
            return false
        }
        pingMs = picked.delayMs
        // Exit proof timestamp only when a proof lands
        // (slice 2, item 9): the candidate delay above was
        // measured before serving started, it is not proof
        // through the serving instance.
        noteConnectFloor(85)
        setPhase(Phase.PROVING, "Proving exit")
        // Handover that landed during connect folds into the
        // connect itself: entry restarts on the new network
        // and serving rebuilds on the same config before the
        // proof, no redundant reload after TUN up.
        if (handoverDuringConnect) {
            handoverDuringConnect = false
            LivingLog.log("NET", "handover during connect, restarting entry before proof")
            if (!waitForNetwork(gen)) return false
            noteNetworkKey(context)
            if (startEntryForPrepare(gen, context)) {
                if (!sessionAlive(gen)) return false
                startServingForPrepare(gen, listOf(first), routingEnabled(context))
            }
        }
        val proofEpoch = ownershipEpoch.get()
        var proof = CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 20_000)
        if (proof == null && networkDown && sessionAlive(gen)) {
            // Offline during proving pauses like every other
            // phase: wait, then prove again on return.
            narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
            if (!waitForNetwork(gen)) return false
            if (!AetherSupervisor.isRunning()) {
                noteNetworkKey(context)
                if (!startEntryForPrepare(gen, context) && !networkDown) {
                    if (sessionAlive(gen)) setPhase(Phase.FAILED, "Entry down")
                    return false
                }
                if (!startServingForPrepare(gen, listOf(first), routingEnabled(context))) {
                    if (sessionAlive(gen) && !networkDown) setPhase(Phase.FAILED, "Core failed")
                    return false
                }
            }
            proof = CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 20_000)
        }
        if (proof != null && owns(gen, proofEpoch) && activeCandidate?.raw == first.raw) {
            exitIp = proof.ip
            exitCountry = proof.country
            lastExitProofMs = nowMs()
            resetIncident()
            LivingLog.log(
                "CHAIN",
                "exit proven through serving socks",
                mapOf("ip" to proof.ip, "loc" to proof.country, "warp" to proof.warp),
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

    /** TUN is up. Watcher starts; spare fill begins in background. */
    fun onTunUp(context: Context) {
        appContext = context.applicationContext
        tunUp = true
        val gen = sessionGen.get()
        LivingLog.log("TUN", "tun up, stall watcher starting, spare fill queued")
        if (bypassLan(context)) {
            // Named leak surface (slice 3): bypass LAN is the
            // user's setting, and its meaning is recorded where
            // the steps are read, not hidden.
            noteStep("Bypass LAN on, local traffic direct", StepKind.NET)
        }
        markConnectedIfProven(gen)
        if (staleListRefreshPending) {
            staleListRefreshPending = false
            thread(name = "wayout-list-refresh", isDaemon = true) {
                // Background refresh for the next connect, well
                // after the user is online; never in the
                // connect path (device log 2026-12-12).
                try {
                    Thread.sleep(30_000)
                } catch (e: InterruptedException) {
                    return@thread
                }
                if (!sessionAlive(gen) || networkDown) return@thread
                val body = fetchListBody()
                if (body != null) {
                    storeCache(context, body)
                    LivingLog.log("LIST", "stale list refreshed in background for next connect")
                }
            }
        }
        // Selected subscription cache stale past the refresh age:
        // refresh in background through the tunnel after TUN up,
        // delayed like the stale list refresh so it never competes
        // with the first traffic; the cached configs serve connect.
        subIdOf(selectedCountryCode)?.let { subId ->
            if (Subscriptions.isStale(context, subId, SUB_REFRESH_MAX_AGE_MS)) {
                thread(name = "wayout-sub-refresh-delay", isDaemon = true) {
                    try {
                        Thread.sleep(30_000)
                    } catch (e: InterruptedException) {
                        return@thread
                    }
                    if (!sessionAlive(gen) || networkDown) return@thread
                    Subscriptions.refreshIfStaleAsync(context, subId, SUB_REFRESH_MAX_AGE_MS)
                }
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
        if (handoverDuringConnect) {
            handoverDuringConnect = false
            if (!networkDown) {
                LivingLog.log("NET", "handover owed from connect, reloading after tun up")
                onNetworkAvailable(changed = true)
                drainPendingSwitch(gen)
                return
            }
            pendingHandover = true
        }
        if ((entryRestartPending || entryPausedOffline) && !networkDown && servingPhase()) {
            entryRestartPending = false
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
    private val proofRetryClaim = java.util.concurrent.atomic.AtomicReference<Int?>(null)

    private fun retryProof(gen: Int) {
        if (!proofRetryClaim.compareAndSet(null, gen)) return
        val epoch = ownershipEpoch.get()
        val activeRaw = activeCandidate?.raw
        thread(name = "wayout-proof-retry", isDaemon = true) {
            try {
                while (owns(gen, epoch) && activeCandidate?.raw == activeRaw &&
                    exitIp.isEmpty() &&
                    (phase == Phase.PROVING || phase == Phase.CONNECTED) && !networkDown
                ) {
                    // Global probe gate: proof fetch takes
                    // one permit or yields this round, and
                    // waits behind a switch batch, recovery
                    // or reload instead of stacking.
                    if (switching.get() || recoveringEntry.get() || reloading.get() ||
                        !tryProbePermits(1, "proof retry")
                    ) {
                        try {
                            Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
                        } catch (e: InterruptedException) {
                            return@thread
                        }
                        continue
                    }
                    val proof = try {
                        CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 20_000)
                    } finally {
                        releaseProbePermits(1, "proof retry")
                    }
                    if (!owns(gen, epoch) || activeCandidate?.raw != activeRaw) return@thread
                    if (proof != null) {
                        exitIp = proof.ip
                        exitCountry = proof.country
                        lastExitProofMs = nowMs()
                        watcherSuspicion = false
                        resetIncident()
                        LivingLog.log(
                            "CHAIN", "exit proven after tun up",
                            mapOf("ip" to proof.ip, "loc" to proof.country),
                        )
                        if (phase == Phase.PROVING) {
                            markConnectedIfProven(gen)
                        } else {
                            scoreCleanness(gen, proof.ip)
                        }
                        narrateCountryMismatch(proof.country)
                        return@thread
                    }
                    try {
                        Thread.sleep(HEARTBEAT_PING_INTERVAL_MS)
                    } catch (e: InterruptedException) {
                        return@thread
                    }
                }
            } finally {
                proofRetryClaim.compareAndSet(gen, null)
            }
        }
    }

    /**
     * Country honesty (slice 3): when the proven exit country
     * is not the selected country, say so plainly. Another
     * country is never served silently, whether the pool fell
     * back to the full list or a flagged config exits elsewhere.
     */
    private fun narrateCountryMismatch(provenCountry: String) {
        val selected = selectedCountryCode ?: return
        if (!isCountryCode(selected) || provenCountry.isEmpty()) return
        if (!selected.equals(provenCountry, ignoreCase = true)) {
            LivingLog.log(
                "LIST", "proven exit country differs from selection",
                mapOf("selected" to selected, "proven" to provenCountry),
            )
            narrate("Exit is in $provenCountry, not $selected", StepKind.POOL, StepTone.WARN)
        }
    }

    private fun startSpares(gen: Int, reason: String = "unspecified") {
        val callerFn = LivingLog.callerName(1)
        val previousToken = spareGen.get()
        val token = spareGen.incrementAndGet()
        LivingLog.log(
            "POOL", "spare keeper start requested",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "batchGen" to gen.toString(),
                "previousKeeperToken" to previousToken.toString(),
                "keeperToken" to token.toString(),
                "previousThreadAlive" to (spareThread?.isAlive ?: false).toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        spareThread?.interrupt()
        val thread = Thread({
            try {
                spareLoop(gen, token)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Throwable) {
                LivingLog.log(
                    "POOL", "spare keeper error",
                    mapOf(
                        "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                        "batchGen" to gen.toString(), "keeperToken" to token.toString(),
                    ) + stateFields(),
                )
            }
        }, "wayout-spares")
        thread.isDaemon = true
        thread.priority = Thread.MIN_PRIORITY + 1
        spareThread = thread
        thread.start()
        LivingLog.log(
            "POOL", "spare keeper started",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "batchGen" to gen.toString(), "keeperToken" to token.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
    }

    /**
     * Spare keeper: one low-priority thread. Fill and re-probe
     * yield to live traffic: a counter sample over the last
     * interval above SPARE_BUSY_BYTES_PER_SEC in either
     * direction defers probing. Named adaptation: the busy
     * threshold is ours, no proven source fills spares beside
     * a live chain; 128 KiB/s is far above a probe's own bytes
     * and far below a stream the user would feel compete.
     */
    private fun spareLoop(gen: Int, token: Int) {
        var lastSampleMs = 0L
        var lastUp = -1L
        var lastDown = -1L
        var nextReprobeNotBeforeMs = 0L
        // Pause transitions only, never per poll: the keeper
        // sits paused beside serving for whole sessions, and
        // one line per reason-set change shows exactly why it
        // is not probing without flooding the log.
        var lastPauseKey = ""
        LivingLog.log(
            "POOL", "spare keeper loop up",
            mapOf(
                "batchGen" to gen.toString(), "keeperToken" to token.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        // Short settle after TUN up / switch before first fill,
        // so connect proof and first user traffic go first.
        sleepQuiet(SPARE_SETTLE_MS)
        while (sessionAlive(gen) && phase == Phase.CONNECTED && token == spareGen.get()) {
            // PattNG AetherDelayTester SKIP rule, copied:
            // profiles are left untested beside a live
            // session. Candidate measures beside the serving
            // controller killed its pipe on device
            // (2026-12-12 log), so the keeper never probes
            // while serving runs. Spares are prefilled
            // before serving starts at connect.
            val paused = networkDown || reloading.get() || switching.get() ||
                watcherSuspicion || isPinned() || !AetherSupervisor.isRunning() ||
                CoreManager.isServingRunning()
            if (paused) {
                val pauseKey = listOf(
                    "networkDown" to networkDown,
                    "reloading" to reloading.get(),
                    "switching" to switching.get(),
                    "suspicion" to watcherSuspicion,
                    "pinned" to isPinned(),
                    "aetherDown" to !AetherSupervisor.isRunning(),
                    "servingRunning" to CoreManager.isServingRunning(),
                ).filter { it.second }.joinToString(",") { it.first }
                if (pauseKey != lastPauseKey) {
                    lastPauseKey = pauseKey
                    LivingLog.log(
                        "POOL", "spare keeper paused",
                        mapOf(
                            "pauseReasons" to pauseKey,
                            "batchGen" to gen.toString(),
                            "keeperToken" to token.toString(),
                            "spareAges" to spareAgesField(),
                        ) + stateFields(),
                    )
                }
                sleepQuiet(SPARE_PAUSE_POLL_MS)
                continue
            }
            if (lastPauseKey.isNotEmpty()) {
                LivingLog.log(
                    "POOL", "spare keeper resumed",
                    mapOf(
                        "previousPauseReasons" to lastPauseKey,
                        "batchGen" to gen.toString(),
                        "keeperToken" to token.toString(),
                        "spareAges" to spareAgesField(),
                    ) + stateFields(),
                )
                lastPauseKey = ""
            }
            // Traffic sample for the yield rule.
            val (up, down) = bridgeCounters()
            val now = nowMs()
            var busy = false
            if (up >= 0 && down >= 0 && lastUp >= 0 && now > lastSampleMs) {
                val elapsed = now - lastSampleMs
                val upRate = (up - lastUp).coerceAtLeast(0) * 1000 / elapsed
                val downRate = (down - lastDown).coerceAtLeast(0) * 1000 / elapsed
                busy = upRate > SPARE_BUSY_BYTES_PER_SEC || downRate > SPARE_BUSY_BYTES_PER_SEC
            }
            if (up >= 0 && down >= 0) {
                lastUp = up
                lastDown = down
                lastSampleMs = now
            }
            if (busy) {
                sleepQuiet(SPARE_BUSY_POLL_MS)
                continue
            }
            // Re-probe the most overdue spare first, one at a
            // time, staggered by SPARE_REPROBE_STAGGER_MS, at
            // any count: a partial set of one to three spares
            // ages exactly like a full set, and fill must not
            // starve its re-probe until the spares it holds
            // are too old for takeSpare to serve (slice 1).
            // Early refresh: due times sit before expiry,
            // staggered by slot, so a spare is re-probed
            // while it is still fresh enough to serve and
            // four verified together never expire together.
            val due = synchronized(spareLock) {
                spares.minByOrNull { it.dueAtMs }
                    ?.takeIf { now >= it.dueAtMs }
            }
            if (due != null && now >= nextReprobeNotBeforeMs) {
                val epochAtStart = spareEpoch.get()
                val poolAtStart = selectedCountryCode
                val delay = measureSpareCandidate(due.candidate)
                if (delay == PROBE_YIELDED) {
                    sleepQuiet(SPARE_PAUSE_POLL_MS)
                    continue
                }
                // Dead memory only on entry-proven failure:
                // a silently dead entry brands nobody. The
                // witness probe takes its own gate permit.
                if (delay < 0 && genuineFailure() && entryAliveWitness()) {
                    rememberDead(due.candidate.raw)
                }
                nextReprobeNotBeforeMs = nowMs() + SPARE_REPROBE_STAGGER_MS
                if (!sessionAlive(gen) || token != spareGen.get()) {
                    LivingLog.log(
                        "POOL", "spare keeper loop exit after re-probe, session or token moved",
                        mapOf(
                            "batchGen" to gen.toString(),
                            "keeperToken" to token.toString(),
                            "spareAges" to spareAgesField(),
                        ) + stateFields(),
                    )
                    return
                }
                // Resurrection gate: the spare must still be
                // held, under the same epoch and pool, or the
                // result is dropped. A clear, pool change or
                // network change during the probe wins.
                var kept = false
                synchronized(spareLock) {
                    val stillHeld = spares.any {
                        it.candidate.raw == due.candidate.raw && it.epoch == epochAtStart
                    }
                    if (stillHeld && epochAtStart == spareEpoch.get() &&
                        poolAtStart == selectedCountryCode &&
                        token == spareGen.get() && sessionAlive(gen)
                    ) {
                        spares.removeAll { it.candidate.raw == due.candidate.raw }
                        if (delay >= 0 && due.candidate.raw != activeCandidate?.raw) {
                            val verifiedAt = nowMs()
                            spares.add(
                                Spare(
                                    due.candidate, delay, verifiedAt, poolAtStart, epochAtStart,
                                    dueAtMs = spareDueAtMs(verifiedAt, spares.size),
                                ),
                            )
                            kept = true
                        }
                    }
                }
                LivingLog.log(
                    "POOL",
                    when {
                        kept -> "spare re-probed, still ready"
                        delay >= 0 -> "spare re-probe dropped, epoch or pool moved"
                        else -> "spare dead on re-probe, replacing"
                    },
                    mapOf(
                        "name" to due.candidate.name, "delayMs" to delay.toString(),
                        "spares" to spareCount().toString(),
                        "spareAges" to spareAgesField(),
                        "epochAtStart" to epochAtStart.toString(),
                    ) + stateFields(),
                )
                continue
            }
            if (spareCount() < SPARE_TARGET) {
                fillSpares(gen, token)
                continue
            }
            sleepQuiet(SPARE_IDLE_POLL_MS)
        }
        LivingLog.log(
            "POOL", "spare keeper loop exit",
            mapOf(
                "batchGen" to gen.toString(), "keeperToken" to token.toString(),
                "sessionAlive" to sessionAlive(gen).toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
    }

    /**
     * One spare re-probe measure (slice 2, item 5): its batch
     * is registered in checkBatches, so shutdown and handover
     * cancel it like every checked batch, and the measure
     * itself is bounded by CoreManager's timeout wrapper, so
     * a hung native call cannot wedge the keeper. An
     * interrupt, the keeper's wake signal, cancels the batch
     * PattNG's way and reports no reply; the keeper loop then
     * rechecks its token and conditions.
     */
    private fun measureSpareCandidate(candidate: ProxyCandidate): Long {
        // Global probe gate, one permit or yield: re-probe
        // beside live traffic never stacks on a batch.
        if (!tryProbePermits(1, "spare re-probe")) return PROBE_YIELDED
        try {
            return measureSpareCandidateGated(candidate)
        } finally {
            releaseProbePermits(1, "spare re-probe")
        }
    }

    private fun measureSpareCandidateGated(candidate: ProxyCandidate): Long {
        val batch = UUID.randomUUID().toString()
        checkBatches.add(batch)
        spareBatches.add(batch)
        logBatchStart(
            "spare-reprobe", batch,
            mapOf("candidates" to "1", "name" to candidate.name),
        )
        try {
            val delay = CoreManager.measureCandidateDelay(candidate, batch)
            // A cancelled batch reports no reply for every
            // candidate; that is our own cancel, never a
            // candidate failure, so it reads as interrupted
            // and rememberDead stays out of it.
            if (delay < 0 && batch in cancelledBatches) {
                Thread.currentThread().interrupt()
            }
            return delay
        } finally {
            logBatchEnd(
                "spare-reprobe", batch,
                mapOf(
                    "candidates" to "1", "name" to candidate.name,
                    "interrupted" to Thread.currentThread().isInterrupted.toString(),
                ),
            )
            if (Thread.currentThread().isInterrupted) {
                cancelBatch(batch, "spare re-probe interrupted")
            }
            checkBatches.remove(batch)
            spareBatches.remove(batch)
            cancelledBatches.remove(batch)
        }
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
        !networkDown && AetherSupervisor.isRunning() &&
            (!checkRebuild ||
                (!switching.get() && !recoveringEntry.get() && !reloading.get())) &&
            !Thread.currentThread().isInterrupted

    /**
     * Entry-alive witness through the global probe gate, for
     * dead-candidate memory: failures enter memory only
     * once the entry is proven alive by its witnesses, so
     * an entry failure never poisons candidates. Gate busy
     * reads as not proven; nobody is branded on a guess.
     */
    private fun entryAliveWitness(): Boolean {
        if (!AetherSupervisor.isRunning()) return false
        if (!tryProbePermits(1, "entry witness")) return false
        return try {
            CoreManager.entryAlive(TRAFFIC_FLOW_TIMEOUT_MS.toInt())
        } finally {
            releaseProbePermits(1, "entry witness")
        }
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            // Wake signal (switch, unpin, pool change): loop rechecks.
        }
    }

    /**
     * Fill ready spares from the active pool: random order,
     * different data centers than serving and each other when
     * identifiable, PattNG real delay at spare concurrency.
     * Stops the moment the target is met, traffic turns busy
     * between rounds, or a pause condition appears; the keeper
     * loop resumes it later. Never in the connect path.
     */
    private fun fillSpares(gen: Int, token: Int) {
        if (CoreManager.isServingRunning()) {
            LivingLog.log(
                "POOL", "spare fill skipped beside live serving session, PattNG rule",
                mapOf(
                    "batchGen" to gen.toString(), "keeperToken" to token.toString(),
                    "spareAges" to spareAgesField(),
                ) + stateFields(),
            )
            sleepQuiet(SPARE_IDLE_POLL_MS)
            return
        }
        logCounters("spare fill start")
        val need = SPARE_TARGET - spareCount()
        if (need <= 0) return
        // Ground this fill verifies under; a completion under
        // any other epoch or pool adds nothing (slice 1).
        val epochAtStart = spareEpoch.get()
        val poolAtStart = selectedCountryCode
        val usedHosts = HashSet<String>()
        activeCandidate?.let { usedHosts.add(dataCenterKey(it)) }
        synchronized(spareLock) { spares.forEach { usedHosts.add(dataCenterKey(it.candidate)) } }
        val held = synchronized(spareLock) { spares.map { it.candidate.raw }.toSet() }
        // Spare fill never refills a remembered-dead config
        // before its memory expires, even in a small pool:
        // spares are a luxury beside live traffic, and the
        // last-resort dead fallback belongs to selection
        // when nothing serves, not to the keeper.
        val pool = orderedCandidates(exclude = activeCandidate, strictDead = true)
            .filter { it.raw !in held }
        val differentDc = pool.filter { dataCenterKey(it) !in usedHosts }
        // A country pool rejects name-flagged mismatches at
        // proof, so its fill round may scan the full scan
        // budget to land four proven spares; Automatic and
        // Saved keep the smaller round. Either way bounded.
        val fillCandidates = if (requiredCountry() != null) {
            MAX_TESTED_CANDIDATES
        } else {
            SPARE_FILL_CANDIDATES
        }
        val ordered = (if (differentDc.size >= need) differentDc else pool)
            .take(fillCandidates)
        if (ordered.isEmpty()) {
            LivingLog.log(
                "POOL", "spare fill: pool holds no candidates",
                mapOf(
                    "need" to need.toString(),
                    "epochAtStart" to epochAtStart.toString(),
                    "spareAges" to spareAgesField(),
                ) + stateFields(),
            )
            sleepQuiet(SPARE_IDLE_POLL_MS)
            return
        }
        LivingLog.log(
            "POOL", "spare fill starting",
            mapOf(
                "need" to need.toString(), "candidates" to ordered.size.toString(),
                "batchGen" to gen.toString(), "keeperToken" to token.toString(),
                "epochAtStart" to epochAtStart.toString(),
                "pool" to (poolAtStart ?: "automatic"),
                "poolCandidates" to pool.size.toString(),
                "differentDataCenterCandidates" to differentDc.size.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        // Global probe gate, two permits for the round or
        // yield whole: fill concurrency 2 is inside the
        // shared 16, never on top of it.
        // Serving is not running here (guard above), so fill
        // runs at PattNG real ping concurrency 16, not the
        // beside-traffic 2: nothing live to make hiccups in.
        val concurrency = 16
        if (!tryProbePermits(concurrency, "spare fill")) {
            LivingLog.log(
                "POOL", "spare fill yielded, probe gate busy",
                mapOf(
                    "need" to need.toString(), "candidates" to ordered.size.toString(),
                    "concurrency" to concurrency.toString(),
                    "spareAges" to spareAgesField(),
                ) + stateFields(),
            )
            sleepQuiet(SPARE_PAUSE_POLL_MS)
            return
        }
        try {
            fillSparesGated(gen, token, need, epochAtStart, poolAtStart, ordered, concurrency)
        } finally {
            releaseProbePermits(concurrency, "spare fill")
        }
    }

    private fun fillSparesGated(
        gen: Int,
        token: Int,
        need: Int,
        epochAtStart: Int,
        poolAtStart: String?,
        ordered: List<ProxyCandidate>,
        concurrency: Int,
    ) {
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
                "keeperToken" to token.toString(),
                "epochAtStart" to epochAtStart.toString(),
                "pool" to (poolAtStart ?: "automatic"),
            ),
        )
        val executor = Executors.newFixedThreadPool(concurrency)
        val completion = ExecutorCompletionService<Pair<ProxyCandidate, Long>>(executor)
        var submitted = 0
        var finished = 0
        var added = 0
        val failedRaws = ArrayList<String>()
        var batchCancelled = false
        var countryRejected = 0
        val fillStartedAt = nowMs()
        val required = requiredCountry()
        var sampleMs = nowMs()
        var (sampleUp, sampleDown) = bridgeCounters()
        try {
            // Submit in small rounds so a busy turn or a filled
            // target stops new probes starting.
            while (spareCount() < SPARE_TARGET && sessionAlive(gen) && token == spareGen.get()) {
                if (required != null && nowMs() - fillStartedAt >= BATCH_DEADLINE_MS) {
                    LivingLog.log(
                        "POOL", "spare fill country round deadline, stopping",
                        mapOf(
                            "requiredCountry" to required,
                            "spares" to spareCount().toString(),
                            "countryRejected" to countryRejected.toString(),
                            "elapsedMs" to (nowMs() - fillStartedAt).toString(),
                        ),
                    )
                    break
                }
                if (epochAtStart != spareEpoch.get() || poolAtStart != selectedCountryCode) break
                if (networkDown || reloading.get() || switching.get() || watcherSuspicion || isPinned()) break
                // Yield mid-round too: traffic turning busy stops
                // new spare probes starting; in-flight two finish.
                val (upNow, downNow) = bridgeCounters()
                val sampleNow = nowMs()
                if (upNow >= 0 && downNow >= 0 && sampleUp >= 0 && sampleNow - sampleMs >= SPARE_BUSY_POLL_MS) {
                    val elapsed = sampleNow - sampleMs
                    val busyNow = (upNow - sampleUp).coerceAtLeast(0) * 1000 / elapsed > SPARE_BUSY_BYTES_PER_SEC ||
                        (downNow - sampleDown).coerceAtLeast(0) * 1000 / elapsed > SPARE_BUSY_BYTES_PER_SEC
                    sampleMs = sampleNow
                    sampleUp = upNow
                    sampleDown = downNow
                    if (busyNow) {
                        LivingLog.log("POOL", "spare fill yielding, traffic busy")
                        break
                    }
                }
                var inFlight = submitted - finished
                while (inFlight < concurrency && submitted < ordered.size) {
                    val candidate = ordered[submitted]
                    completion.submit { candidate to CoreManager.measureCandidateDelay(candidate, batch) }
                    submitted++
                    inFlight++
                }
                if (inFlight == 0) break
                val done = completion.poll(
                    CONNECTIVITY_CHECK_INTERVAL_MS,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                ) ?: continue
                val (candidate, delay) = done.get()
                finished++
                if (delay < 0 && epochAtStart == spareEpoch.get() &&
                    batch !in cancelledBatches && genuineFailure()
                ) {
                    failedRaws.add(candidate.raw)
                }
                if (delay >= 0) {
                    // Country pool spares are country-proven
                    // before they are kept, same gate as
                    // selection: mismatch rejects, fill
                    // continues inside its deadline.
                    var provenCountry: String? = null
                    if (required != null) {
                        val remainingMs = BATCH_DEADLINE_MS - (nowMs() - fillStartedAt)
                        provenCountry = if (remainingMs < COUNTRY_PROOF_MIN_MS) {
                            LivingLog.log(
                                "POOL", "spare country proof skipped, fill deadline spent",
                                mapOf(
                                    "name" to candidate.name,
                                    "requiredCountry" to required,
                                    "remainingMs" to remainingMs.toString(),
                                ),
                            )
                            null
                        } else {
                            proveCountry(
                                candidate, required,
                                remainingMs.coerceIn(
                                    COUNTRY_PROOF_MIN_MS, COUNTRY_PROOF_TIMEOUT_MS,
                                ).toInt(),
                                "spare-fill",
                            )
                        }
                        if (provenCountry == null) {
                            countryRejected++
                            continue
                        }
                    }
                    synchronized(spareLock) {
                        if (epochAtStart == spareEpoch.get() &&
                            poolAtStart == selectedCountryCode &&
                            spares.none { it.candidate.raw == candidate.raw } &&
                            candidate.raw != activeCandidate?.raw && spares.size < SPARE_TARGET &&
                            token == spareGen.get() && sessionAlive(gen)
                        ) {
                            val verifiedAt = nowMs()
                            spares.add(
                                Spare(
                                    candidate, delay, verifiedAt, poolAtStart, epochAtStart,
                                    dueAtMs = spareDueAtMs(verifiedAt, spares.size),
                                    provenCountry = provenCountry,
                                ),
                            )
                            added++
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
        } catch (e: InterruptedException) {
            // Wake signal; keeper loop rechecks conditions.
        } finally {
            batchCancelled = batch in cancelledBatches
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
            cancelBatch(batch, "spare fill round ended")
            executor.shutdownNow()
            checkBatches.remove(batch)
            spareBatches.remove(batch)
            cancelledBatches.remove(batch)
        }
        // Dead memory flush: a verified spare this round
        // proves the entry carried traffic; otherwise the
        // entry witnesses must answer first. Our own cancel
        // and a dead entry brand nobody.
        if (failedRaws.isNotEmpty() && !batchCancelled &&
            epochAtStart == spareEpoch.get() && genuineFailure() &&
            (added > 0 || entryAliveWitness())
        ) {
            for (raw in failedRaws) rememberDead(raw)
        }
        LivingLog.log(
            "POOL", "spare fill round done",
            mapOf(
                "spares" to spareCount().toString(), "tested" to finished.toString(),
                "submitted" to submitted.toString(), "added" to added.toString(),
                "failed" to failedRaws.size.toString(),
                "countryRejected" to countryRejected.toString(),
                "requiredCountry" to (required ?: "none"),
                "cancelled" to batchCancelled.toString(),
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        // A round that verified nothing backs off on Mullvad's
        // traffic timeout instead of re-probing a dead pool
        // beside live traffic every poll.
        if (spareCount() < SPARE_TARGET) {
            sleepQuiet(if (added == 0 && finished > 0) TRAFFIC_TIMEOUT_MS else SPARE_IDLE_POLL_MS)
        }
    }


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
        val merged = (candidates + manual).distinctBy { it.raw }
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
            selected == null || oneIdOf(selected) != null -> automaticCandidates()
            subIdOf(selected) != null -> {
                val context = appContext ?: return emptyList()
                val sub = Subscriptions.subCandidates(context, subIdOf(selected)!!)
                if (sub.isEmpty()) {
                    LivingLog.log("LIST", "subscription pool empty, no cached configs")
                    narrate("Subscription has no configs", StepKind.POOL, StepTone.WARN)
                    emptyList()
                } else {
                    LivingLog.log(
                        "LIST", "subscription pool",
                        mapOf("candidates" to sub.size.toString()),
                    )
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
                val inList = candidates.filter { candidate -> starred.any { it.raw == candidate.raw } }
                val missing = starred.filter { saved -> inList.none { it.raw == saved.raw } }
                val parsed = if (missing.isEmpty()) {
                    emptyList()
                } else {
                    ProxyLink.parseAll(missing.joinToString("\n") { it.raw })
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
                inList + parsed
            }
            else -> {
                val matches = candidates.filter { ProxyLink.countryCodeOf(it.name) == selected }
                if (matches.isEmpty()) {
                    narrate("No configs for chosen country, checking all", StepKind.POOL, StepTone.WARN)
                    LivingLog.log(
                        "LIST",
                        "no configs flagged for selected country, checking full list",
                        mapOf("country" to selected, "candidates" to candidates.size.toString()),
                    )
                    candidates
                } else {
                    LivingLog.log(
                        "LIST",
                        "country pool",
                        mapOf("country" to selected, "matches" to matches.size.toString()),
                    )
                    matches
                }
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
        val selected = selectedCountryCode ?: return true
        val context = appContext
        if (context != null && SavedExits.pinned(context) == candidate.raw) return true
        if (context != null && SavedExits.exactPick(context) == candidate.raw) return true
        return when {
            selected == SAVED_CODE ->
                context != null && SavedExits.isStarred(context, candidate.raw)
            subIdOf(selected) != null -> context != null &&
                candidate.raw in Subscriptions.subRawSet(context, subIdOf(selected)!!)
            // A picked single rotates over Automatic; membership is
            // the automatic pool, manual configs included.
            oneIdOf(selected) != null ->
                automaticCandidates(logPool = false).any { it.raw == candidate.raw }
            else -> ProxyLink.countryCodeOf(candidate.name) == selected ||
                candidates.none { ProxyLink.countryCodeOf(it.name) == selected }
        }
    }

    private fun orderedCandidates(
        exclude: ProxyCandidate?,
        differentDataCenterFrom: ProxyCandidate? = null,
        strictDead: Boolean = false,
        exactRaw: String? = null,
    ): List<ProxyCandidate> {
        val pool = poolCandidates().distinctBy { it.raw }.filter { it !== exclude && it.raw != exclude?.raw }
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
            (selectedCountryCode == SAVED_CODE || oneIdOf(selectedCountryCode) != null)
        ) {
            appContext?.let { SavedExits.exactPick(it) }
        } else {
            null
        }
        if (exact != null) {
            val pickedSingle = oneIdOf(selectedCountryCode) != null
            val candidate = pool.firstOrNull { it.raw == exact }
                ?: ProxyLink.parseAll(exact).firstOrNull()
            if (candidate != null) {
                LivingLog.log(
                    "LIST", "exact picked config is the checked candidate",
                    mapOf("name" to candidate.name, "single" to pickedSingle.toString()),
                )
                return listOf(candidate)
            }
            LivingLog.log("LIST", "exact picked link unparseable, checking pool")
            narrate(
                if (pickedSingle) "Picked config unreadable, checking all"
                else "Saved exit unreadable, checking saved exits",
                StepKind.POOL, StepTone.WARN,
            )
            appContext?.let { SavedExits.setExactPick(it, null) }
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
                LivingLog.log("LIST", "pinned link unparseable, checking pool")
                narrate("Pinned exit unreadable, checking pool", StepKind.POOL, StepTone.WARN)
            }
        }
        // Country pool: a config already proven to exit
        // outside the chosen country never re-enters a
        // country batch. The name flag got it here once;
        // the trace verdict stands.
        val required = requiredCountry()
        val countryPool = if (required == null) {
            pool
        } else {
            pool.filter { candidate ->
                val known = provenCountryByRaw[candidate.raw]
                known == null || known.equals(required, ignoreCase = true)
            }
        }
        val live = countryPool.filter { !isDeadRemembered(it.raw) }
        // Small-pool rule, one rule everywhere: selection
        // falls back to remembered-dead candidates only when
        // no live candidate exists at all, because serving
        // something checked beats serving nothing; spare
        // fill is strict and never refills the dead early.
        val base = when {
            live.isNotEmpty() -> live
            strictDead -> emptyList()
            else -> {
                if (countryPool.isNotEmpty()) {
                    LivingLog.log(
                        "LIST", "pool holds only remembered-dead configs, checking them as last resort",
                        mapOf("pool" to countryPool.size.toString()),
                    )
                }
                countryPool
            }
        }
        if (differentDataCenterFrom == null) return base.shuffled()
        val other = base.filter { dataCenterKey(it) != dataCenterKey(differentDataCenterFrom) }
        if (other.isEmpty()) {
            LivingLog.log("LIST", "pool holds no other data center, checking pool minus current")
            return base.shuffled()
        }
        return other.shuffled()
    }

    /** Batches of checked selections in flight, for shutdown/handover cancel (audit H1). */
    private val checkBatches = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Spare fill and re-probe batches, cancelled before a switch batch (slice 3). */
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
        thread(name = "RealPingCancel") { CoreManager.cancelCandidateDelays(batch, reason) }
    }

    /**
     * The one global probe budget gate (slice 2). Every
     * probe through the entry takes permits from this single
     * semaphore before it runs: a checked batch takes up to
     * PattNG's real ping concurrency (16) and sizes its pool
     * to the permits it actually got, spare fill takes 2,
     * spare re-probe, watcher ping, exit proof, entry
     * witnesses and cleanness take 1 each. Total concurrent
     * probing therefore never exceeds 16, whatever mix of
     * actors is awake, and a batch that starts beside a
     * cleanness fetch runs at 15 wide instead of stacking
     * to 17. Low actors (spare, cleanness, proof retry,
     * watcher ping) only try the gate and yield when it is
     * full; a checked batch first cancels spare probing and
     * awaits it bounded (cancelSpareProbes), then takes what
     * is free, waiting bounded for at least one permit.
     * Named adaptation: PattNG bounds its list test at its
     * concurrency setting and has no spare keeper beside
     * live traffic; the shared permit pool is how its 16
     * stays honest with WayOut's background actors added.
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

    private fun tryProbePermits(count: Int, purpose: String = "unspecified"): Boolean {
        val freeBefore = probeGate.availablePermits()
        val waitingBefore = probeGate.queueLength
        val got = probeGate.tryAcquire(count)
        LivingLog.log(
            "PROBE", "probe gate acquire",
            probeGateFields(purpose) + mapOf(
                "requested" to count.toString(), "acquired" to got.toString(),
                "freeBefore" to freeBefore.toString(),
                "waitingBefore" to waitingBefore.toString(),
                "callerFn" to LivingLog.callerName(1),
            ),
        )
        return got
    }

    /** Bounded-wait gate acquire, same logging as [tryProbePermits]. */
    private fun acquireProbePermitsTimed(
        count: Int, timeoutMs: Long, purpose: String,
    ): Boolean {
        val freeBefore = probeGate.availablePermits()
        val waitingBefore = probeGate.queueLength
        val waitStart = nowMs()
        val got = try {
            probeGate.tryAcquire(count, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        LivingLog.log(
            "PROBE", "probe gate acquire timed",
            probeGateFields(purpose) + mapOf(
                "requested" to count.toString(), "acquired" to got.toString(),
                "freeBefore" to freeBefore.toString(),
                "waitingBefore" to waitingBefore.toString(),
                "timeoutMs" to timeoutMs.toString(),
                "waitMs" to (nowMs() - waitStart).toString(),
                "interrupted" to Thread.currentThread().isInterrupted.toString(),
                "callerFn" to LivingLog.callerName(1),
            ),
        )
        return got
    }

    private fun releaseProbePermits(count: Int, purpose: String = "unspecified") {
        if (count <= 0) return
        val freeBefore = probeGate.availablePermits()
        val waitingBefore = probeGate.queueLength
        probeGate.release(count)
        LivingLog.log(
            "PROBE", "probe gate release",
            probeGateFields(purpose) + mapOf(
                "released" to count.toString(),
                "freeBefore" to freeBefore.toString(),
                "waitingBefore" to waitingBefore.toString(),
                "callerFn" to LivingLog.callerName(1),
            ),
        )
    }

    /**
     * Permits for one checked batch: everything free up to
     * 16, at least one waited for bounded by Mullvad's ping
     * timeout. Zero when the gate stayed full past the
     * bound; the caller then does not scan at all.
     */
    private fun acquireBatchPermits(): Int {
        val free = probeGate.availablePermits().coerceIn(0, REAL_PING_CONCURRENCY)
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
        val got = try {
            probeGate.tryAcquire(1, PING_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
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
        val more = probeGate.availablePermits().coerceIn(0, REAL_PING_CONCURRENCY - held)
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
     * the entry to a switch or stall batch. The keeper is
     * woken and its batch cancelled PattNG's way before the
     * switch batch starts, so fill concurrency never stacks
     * on top of the 16-wide checked batch.
     */
    private fun cancelSpareProbes(await: Boolean = false, reason: String = "unspecified") {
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
        wakeSpares()
        if (!await) return
        // Global probe budget: a switch batch starts only
        // after spare probing has actually stopped, not
        // merely been asked to. The wait is bounded by
        // Mullvad's ping delay; a keeper still inside a
        // native measure past that is logged and the switch
        // proceeds, because the cancel already ended its
        // batch in the core and only its thread lingers.
        val deadline = nowMs() + PING_DELAY_MS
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
                "POOL", "spare probes still winding down after cancel, switch proceeding",
                mapOf("batches" to spareBatches.size.toString()),
            )
        }
    }

    /**
     * Dead-candidate memory (slice 3): a config that just
     * failed a real delay test is not retested by refill,
     * re-probe or the next switch for one spare re-probe
     * interval, Mullvad-scale backoff from a copied value.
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
        selectedCountryCode?.takeIf { isCountryCode(it) }

    // Proven exit country per config raw, learned at
    // candidate proof. A config proven outside the chosen
    // country is skipped by later country batches instead
    // of being traced again; Automatic never reads this.
    private val provenCountryByRaw =
        java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Country proof gate for one answering candidate: trace
     * loc through the candidate chain (CoreManager
     * .proveCandidateExit, PattNG openExit) must equal the
     * chosen country. Mismatch and unlanded trace both
     * reject, logged with name, required and proven; the
     * batch continues. A pinned candidate is exempt: the
     * pin is the user's explicit config order, and the
     * serving proof narration still names a mismatch.
     * Returns the proven country, or null on reject.
     */
    private fun proveCountry(
        candidate: ProxyCandidate,
        required: String,
        timeoutMs: Int,
        road: String,
    ): String? {
        val pinnedRaw = appContext?.let { SavedExits.pinned(it) }
        if (pinnedRaw == candidate.raw) {
            LivingLog.log(
                "POOL", "country proof skipped, pinned config is the user order",
                mapOf("name" to candidate.name, "requiredCountry" to required, "road" to road),
            )
            return required
        }
        val known = provenCountryByRaw[candidate.raw]
        if (known != null && !known.equals(required, ignoreCase = true)) {
            LivingLog.log(
                "POOL", "candidate country mismatch, known proven country, rejected",
                mapOf(
                    "name" to candidate.name, "requiredCountry" to required,
                    "provenCountry" to known, "road" to road,
                ),
            )
            return null
        }
        val proof = CoreManager.proveCandidateExit(candidate, timeoutMs)
        if (proof == null || proof.country.isEmpty()) {
            LivingLog.log(
                "POOL", "candidate country unproven, trace did not land, rejected",
                mapOf(
                    "name" to candidate.name, "requiredCountry" to required,
                    "road" to road, "timeoutMs" to timeoutMs.toString(),
                ),
            )
            return null
        }
        provenCountryByRaw[candidate.raw] = proof.country
        if (!proof.country.equals(required, ignoreCase = true)) {
            LivingLog.log(
                "POOL", "candidate country mismatch, rejected, batch continues",
                mapOf(
                    "name" to candidate.name, "requiredCountry" to required,
                    "provenCountry" to proof.country, "ip" to proof.ip,
                    "road" to road,
                ),
            )
            if (road == "checked-selection") {
                narrate(
                    "Exit is in ${proof.country}, not $required, checking next",
                    StepKind.POOL, StepTone.WARN,
                )
            }
            return null
        }
        LivingLog.log(
            "POOL", "candidate country proven before serving",
            mapOf(
                "name" to candidate.name, "requiredCountry" to required,
                "provenCountry" to proof.country, "ip" to proof.ip,
                "road" to road,
            ),
        )
        return proof.country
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
    private fun ensureEntryUp(gen: Int, context: Context): Boolean {
        if (!sessionAlive(gen)) return false
        if (AetherSupervisor.isRunning() && !handoverDuringConnect) {
            // Process alive is not readiness: Aether reconnects
            // internally with its SOCKS listener down, and a
            // batch dialed into that gap hung 16 workers and
            // burned the scan budget on refusals (device log
            // 2026-12-12). PattNG awaitListening gate, 30 s
            // warm-up round.
            if (AetherSupervisor.awaitListening(30_000)) return true
            if (!sessionAlive(gen) || networkDown) return false
            LivingLog.log("ENTRY", "aether process alive but socks not listening, restarting entry")
        }
        val handover = handoverDuringConnect
        handoverDuringConnect = false
        clearDeadMemory(if (handover) "handover during connect" else "entry restart")
        noteNetworkKey(context)
        LivingLog.log(
            "ENTRY", "restarting entry before checked selection",
            mapOf("handover" to handover.toString()),
        )
        val started = AetherSupervisor.start(context, "entry restart before checked selection")
        if (!sessionAlive(gen)) {
            finishPrepareCleanup(gen)
            return false
        }
        if (started) entryPausedOffline = false
        return started
    }

    private fun pickChecked(
        gen: Int,
        exclude: ProxyCandidate?,
        differentDataCenterFrom: ProxyCandidate? = null,
        excludeRaws: Set<String> = emptySet(),
        budget: ScanBudget = ScanBudget(),
        exactRaw: String? = null,
    ): Picked? {
        // Global probe budget: spare probing is cancelled and
        // awaited before this batch, so fill concurrency
        // never stacks on the 16-wide checked batch.
        if (tunUp) cancelSpareProbes(await = true, reason = "checked selection batch starting")
        while (true) {
            if (!waitForNetwork(gen)) return null
            val context = appContext ?: return null
            if (!ensureEntryUp(gen, context)) {
                if (!sessionAlive(gen)) return null
                if (networkDown) {
                    narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                    continue
                }
                LivingLog.log("CHAIN", "checked selection cannot run, entry down")
                return null
            }
            val required = requiredCountry()
            if (required != null && tunUp && CoreManager.isServingRunning()) {
                // No probing beside live serving: candidate
                // measures beside the serving controller
                // killed its pipe on device, and a country
                // trace is one more probe. A country switch
                // beside traffic rides the country-proven
                // spares prefilled before serving; with none
                // ready it stays and says so, never serving
                // a name-flagged config unproven.
                LivingLog.log(
                    "POOL", "country selection beside live serving refused, proven spares only",
                    mapOf(
                        "requiredCountry" to required,
                        "spares" to spareCount().toString(),
                    ) + stateFields(),
                )
                narrate("No proven $required exit ready, staying", StepKind.POOL, StepTone.WARN)
                return null
            }
            if (budget.spent()) {
                LivingLog.log(
                    "CHAIN", "checked selection scan budget spent for this switch",
                    mapOf("tested" to budget.tested.toString(), "upTimeMs" to budget.upTimeMs.toString()),
                )
                return null
            }
            val ordered = orderedCandidates(exclude, differentDataCenterFrom, exactRaw = exactRaw)
                .filter { it.raw !in excludeRaws }
                .take(MAX_TESTED_CANDIDATES - budget.tested)
            if (ordered.isEmpty()) return null
            // Global probe gate: the batch pool is sized to
            // the permits actually held, up to PattNG's 16,
            // so batch plus every background probe stays
            // inside the one budget. No permit past the
            // bounded wait means no scan this round.
            var permits = acquireBatchPermits()
            if (permits == 0) return null
            val batch = UUID.randomUUID().toString()
            checkBatches.add(batch)
            logBatchStart(
                "checked-selection", batch,
                mapOf(
                    "candidates" to ordered.size.toString(),
                    "permits" to permits.toString(),
                    "budgetTested" to budget.tested.toString(),
                    "budgetUpTimeMs" to budget.upTimeMs.toString(),
                    "exclude" to (exclude?.name ?: "none"),
                    "differentDataCenter" to (differentDataCenterFrom != null).toString(),
                    "excludedCount" to excludeRaws.size.toString(),
                    "requiredCountry" to (required ?: "none"),
                ),
            )
            val pool = Executors.newFixedThreadPool(permits)
            val completion = ExecutorCompletionService<Pair<ProxyCandidate, Long>>(pool)
            val startedAt = nowMs()
            var tested = 0
            var countryRejected = 0
            var networkLost = false
            // Failures are held, not remembered on sight: they
            // enter dead memory only once the entry is proven
            // alive, by a success in this batch or by the
            // entry witnesses after it. An entry failure, a
            // network loss or our own cancel brands nobody.
            val failedRaws = ArrayList<String>()
            fun flushDead(entryProven: Boolean) {
                if (!entryProven || batch in cancelledBatches) return
                if (!sessionAlive(gen) || networkDown) return
                for (raw in failedRaws) rememberDead(raw)
                failedRaws.clear()
            }
            // Witness flush inside the gate: one batch permit
            // is handed back first, so the witness probe
            // runs inside the same 16, never as a 17th.
            fun flushDeadWithWitness() {
                if (failedRaws.isEmpty()) return
                if (permits > 0) {
                    releaseProbePermits(1, "checked batch witness flush")
                    permits--
                }
                flushDead(entryAliveWitness())
            }
            try {
                for (candidate in ordered) {
                    completion.submit {
                        candidate to CoreManager.measureCandidateDelay(candidate, batch)
                    }
                }
                while (tested < ordered.size) {
                    if (!sessionAlive(gen)) return null
                    if (Thread.currentThread().isInterrupted) return null
                    if (networkDown || handoverDuringConnect) { networkLost = true; break }
                    if (budget.upTimeMs + (nowMs() - startedAt) >= BATCH_DEADLINE_MS) {
                        budget.upTimeMs += nowMs() - startedAt
                        LivingLog.log(
                            "CHAIN", "checked selection batch deadline, no answer yet",
                            mapOf("tested" to tested.toString(), "budgetTested" to budget.tested.toString()),
                        )
                        flushDeadWithWitness()
                        return null
                    }
                    val finished = completion.poll(
                        CONNECTIVITY_CHECK_INTERVAL_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS,
                    ) ?: continue
                    val (candidate, delay) = finished.get()
                    tested++
                    budget.tested++
                    if (delay < 0) failedRaws.add(candidate.raw)
                    if (delay >= 0) {
                        // Chosen country: delay alone never
                        // selects. Trace loc through the
                        // candidate chain must equal the
                        // chosen country before serving;
                        // mismatch rejects and the batch
                        // continues inside the same budget.
                        // Proof timeout is bounded by the
                        // batch deadline still standing.
                        var provenCountry: String? = null
                        if (required != null) {
                            val remainingMs = BATCH_DEADLINE_MS -
                                (budget.upTimeMs + (nowMs() - startedAt))
                            if (remainingMs < COUNTRY_PROOF_MIN_MS) {
                                LivingLog.log(
                                    "POOL", "country proof skipped, batch deadline spent",
                                    mapOf(
                                        "name" to candidate.name,
                                        "requiredCountry" to required,
                                        "remainingMs" to remainingMs.toString(),
                                    ),
                                )
                                continue
                            }
                            val proven = proveCountry(
                                candidate, required,
                                remainingMs.coerceIn(
                                    COUNTRY_PROOF_MIN_MS, COUNTRY_PROOF_TIMEOUT_MS,
                                ).toInt(),
                                "checked-selection",
                            )
                            if (proven == null) {
                                countryRejected++
                                continue
                            }
                            provenCountry = proven
                        }
                        budget.upTimeMs += nowMs() - startedAt
                        flushDead(entryProven = true)
                        LivingLog.log(
                            "CHAIN",
                            "first answering config checked and selected",
                            mapOf(
                                "name" to candidate.name,
                                "endpoint" to "${candidate.server}:${candidate.port}",
                                "delayMs" to delay.toString(),
                                "tested" to tested.toString(),
                                "candidates" to ordered.size.toString(),
                                "elapsedMs" to (nowMs() - startedAt).toString(),
                                "requiredCountry" to (required ?: "none"),
                                "provenCountry" to (provenCountry ?: "none"),
                            ),
                        )
                        return Picked(candidate, delay, provenCountry)
                    }
                }
                budget.upTimeMs += nowMs() - startedAt
                if (!networkLost) {
                    LivingLog.log(
                        "CHAIN",
                        "no config answered the real delay test",
                        mapOf(
                            "tested" to tested.toString(),
                            "countryRejected" to countryRejected.toString(),
                            "requiredCountry" to (required ?: "none"),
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
                cancelledBatches.add(batch)
                logBatchEnd(
                    "checked-selection", batch,
                    mapOf(
                        "candidates" to ordered.size.toString(),
                        "tested" to tested.toString(),
                        "failed" to failedRaws.size.toString(),
                        "permits" to permits.toString(),
                        "networkLost" to networkLost.toString(),
                        "elapsedMs" to (nowMs() - startedAt).toString(),
                        "budgetTested" to budget.tested.toString(),
                        "budgetUpTimeMs" to budget.upTimeMs.toString(),
                    ),
                )
                cancelBatch(batch, "checked selection batch ended")
                pool.shutdownNow()
                checkBatches.remove(batch)
                cancelledBatches.remove(batch)
                releaseProbePermits(permits, "checked batch")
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
        watcherThread?.interrupt()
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
    private fun bridgeCounters(): Pair<Long, Long> {
        if (bridgeIsHev) {
            val stats = HevBridge.stats() ?: return -1L to -1L
            if (stats.size < 4) return -1L to -1L
            return stats[1] to stats[3]
        }
        return counter(1) to counter(3)
    }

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
        var counterBaselinePending = true
        var counterBlind = false
        var counterBlindSinceMs = 0L
        var bridgeModeHev = bridgeIsHev
        var bridgeFailureSignalled = false
        var lastTickEndMs = nowMs()
        // Frozen-counter bridge watch: TUN byte counters
        // unchanged while traffic is expected and the core
        // probe still answers means the bridge, not the
        // chain, is suspect. Expected traffic evidence, named
        // adaptation, no proven source judges this seam:
        // Zeptun upstream bytes moving while TUN bytes stand
        // still, or the published core traffic totals moving
        // while bridge bytes stand still, is strong evidence
        // on either bridge; Zeptun active flows with traffic
        // flowing fresh when the freeze began is weaker
        // evidence, enough to engage the Hev fallback but
        // never, on Hev where no fallback remains, to fail
        // closed alone. An idle phone freezes its counters
        // legitimately and signals nothing.
        var frozenSinceMs = 0L
        var frozenTx = -1L
        var frozenRx = -1L
        var frozenUpstream = -1L
        var frozenTotalsBytes = -1L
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

        // Verbose diagnostics: per-tick counter deltas are
        // accumulated and summarized at most every five
        // seconds, so the log holds every tick's tx/rx delta
        // and the window traffic rates without one line per
        // second for a whole session. The delta list is capped
        // and drops are counted, never silent. Logging only;
        // no watcher decision reads any of this.
        var tickSeq = 0L
        var summaryWindowStartMs = nowMs()
        var summaryLastMs = summaryWindowStartMs
        var prevTickTx = -1L
        var prevTickRx = -1L
        var windowTxBytes = 0L
        var windowRxBytes = 0L
        var windowCoreDownStart = trafficDownTotalBytes
        var windowCoreUpStart = trafficUpTotalBytes
        val tickDeltas = ArrayList<String>()
        var droppedTickDeltas = 0
        var lastEvaluation = "none"

        fun noteWatcherTick(tx: Long, rx: Long, marker: String?) {
            tickSeq++
            val entry = when {
                marker != null -> marker
                tx < 0L || rx < 0L -> "blind"
                prevTickTx < 0L || prevTickRx < 0L -> "baseline"
                tx < prevTickTx || rx < prevTickRx -> "reset"
                else -> {
                    val dTx = tx - prevTickTx
                    val dRx = rx - prevTickRx
                    windowTxBytes += dTx
                    windowRxBytes += dRx
                    "$dTx/$dRx"
                }
            }
            if (tx >= 0L && rx >= 0L) {
                prevTickTx = tx
                prevTickRx = rx
            }
            if (tickDeltas.size >= 32) {
                tickDeltas.removeAt(0)
                droppedTickDeltas++
            }
            tickDeltas.add(entry)
        }

        fun maybeLogTickSummary(now: Long, force: Boolean = false) {
            if (!force && now - summaryLastMs < 5_000L) return
            if (tickDeltas.isEmpty()) return
            val windowMs = (now - summaryWindowStartMs).coerceAtLeast(1L)
            val coreDownDelta = (trafficDownTotalBytes - windowCoreDownStart).coerceAtLeast(0L)
            val coreUpDelta = (trafficUpTotalBytes - windowCoreUpStart).coerceAtLeast(0L)
            LivingLog.log(
                "NET", "watcher tick summary",
                mapOf(
                    "batchGen" to gen.toString(),
                    "loopWatcherToken" to token.toString(),
                    "tickSeq" to tickSeq.toString(),
                    "windowMs" to windowMs.toString(),
                    "ticksInWindow" to (tickDeltas.size + droppedTickDeltas).toString(),
                    "tickDeltasTxRx" to tickDeltas.joinToString(","),
                    "droppedTickDeltas" to droppedTickDeltas.toString(),
                    "windowTxBytes" to windowTxBytes.toString(),
                    "windowRxBytes" to windowRxBytes.toString(),
                    "txRateBps" to (windowTxBytes * 1000L / windowMs).toString(),
                    "rxRateBps" to (windowRxBytes * 1000L / windowMs).toString(),
                    "txTotalBytes" to prevTickTx.toString(),
                    "rxTotalBytes" to prevTickRx.toString(),
                    "coreDownDeltaBytes" to coreDownDelta.toString(),
                    "coreUpDeltaBytes" to coreUpDelta.toString(),
                    "coreDownRateBps" to (coreDownDelta * 1000L / windowMs).toString(),
                    "coreUpRateBps" to (coreUpDelta * 1000L / windowMs).toString(),
                    "coreDownTotalBytes" to trafficDownTotalBytes.toString(),
                    "coreUpTotalBytes" to trafficUpTotalBytes.toString(),
                    "evaluation" to lastEvaluation,
                    "connecting" to connecting.toString(),
                    "heartbeatSuspended" to heartbeatSuspended.toString(),
                    "counterBlind" to counterBlind.toString(),
                    "frozenBlind" to frozenBlind.toString(),
                    "retryAttempt" to retryAttempt.toString(),
                    "pingMs" to pingMs.toString(),
                    "sinceLastRequestMs" to (lastRequestMs?.let { now - it } ?: -1L).toString(),
                    "sinceLastReplyMs" to (lastReplyMs?.let { now - it } ?: -1L).toString(),
                    "sinceCounterTxMs" to (lastCounterTxMs?.let { now - it } ?: -1L).toString(),
                    "sinceCounterRxMs" to (lastCounterRxMs?.let { now - it } ?: -1L).toString(),
                    "probeGateFree" to probeGate.availablePermits().toString(),
                    "probeGateWaiting" to probeGate.queueLength.toString(),
                    "spareAges" to spareAgesField(),
                ) + stateFields(),
            )
            summaryLastMs = now
            summaryWindowStartMs = now
            windowTxBytes = 0L
            windowRxBytes = 0L
            windowCoreDownStart = trafficDownTotalBytes
            windowCoreUpStart = trafficUpTotalBytes
            tickDeltas.clear()
            droppedTickDeltas = 0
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
            counterBaselinePending = true
        }

        fun sendPing() {
            if (token != watcherGen.get()) return
            // Global probe budget seam: the watcher ping
            // waits behind a switch batch, entry recovery or
            // reload, which prove the chain themselves,
            // instead of stacking a second probe on the entry.
            // The verdict path runs on this thread after its
            // own ping, so this gate never blocks a verdict.
            if (switching.get() || recoveringEntry.get() || reloading.get()) return
            // Global probe gate, one permit or skip this
            // ping: the next tick retries, and lastRequest
            // is untouched so no timeout is manufactured.
            if (!tryProbePermits(1, "watcher ping")) return
            lastRequestMs = nowMs()
            val delay = try {
                CoreManager.measureServingDelay()
            } finally {
                releaseProbePermits(1, "watcher ping")
            }
            if (!sessionAlive(gen) || token != watcherGen.get() ||
                Thread.currentThread().isInterrupted
            ) return
            if (delay >= 0) {
                watcherSuspicion = false
                lastVerdictWasEntry = null
                resetIncident()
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
                lastExitProofMs = now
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
                    ) + stateFields(),
                )
                if (connecting) {
                    connecting = false
                    retryAttempt = 0
                    LivingLog.log("NET", "watcher connection established")
                }
            } else {
                watcherSuspicion = true
                LivingLog.log(
                    "NET", "watcher ping no reply",
                    mapOf(
                        "batchGen" to gen.toString(),
                        "loopWatcherToken" to token.toString(),
                        "connecting" to connecting.toString(),
                        "retryAttempt" to retryAttempt.toString(),
                        "sinceLastReplyMs" to (lastReplyMs?.let { nowMs() - it } ?: -1L).toString(),
                    ) + stateFields(),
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
                LivingLog.log(
                    "NET", "watcher sleep gap, fresh ping before any verdict",
                    mapOf("gapMs" to tickGapMs.toString()),
                )
                pingMs = -1
                restartMonitoring()
            }
            if (networkDown) {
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
                noteWatcherTick(-1L, -1L, "networkDown")
                maybeLogTickSummary(tickStartMs)
                try {
                    Thread.sleep(CONNECTIVITY_CHECK_INTERVAL_MS)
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
                counterBlind = false
                frozenBlind = false
                frozenSinceMs = 0L
                LivingLog.log("NET", "bridge changed under watcher, monitoring fresh")
                restartMonitoring()
            }
            val (tx, rx) = bridgeCounters()
            val countersReadable = tx >= 0 && rx >= 0
            val now = nowMs()
            noteWatcherTick(tx, rx, null)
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
                if (tx != frozenTx || rx != frozenRx) {
                    frozenTx = tx
                    frozenRx = rx
                    frozenSinceMs = now
                    val upstreamRx = if (bridgeIsHev) -1L else counter(28)
                    val upstreamTx = if (bridgeIsHev) -1L else counter(29)
                    frozenUpstream = if (upstreamRx >= 0L && upstreamTx >= 0L) {
                        upstreamRx + upstreamTx
                    } else {
                        -1L
                    }
                    frozenTotalsBytes = publishedTotalsBytes()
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
                } else if (!bridgeFailureSignalled && frozenSinceMs > 0L &&
                    now - frozenSinceMs >= PING_TIMEOUT_MS &&
                    sessionAlive(gen) && servingPhase() && token == watcherGen.get() &&
                    !switching.get() && !recoveringEntry.get() && !reloading.get()
                ) {
                    val upstreamRxNow = if (bridgeIsHev) -1L else counter(28)
                    val upstreamTxNow = if (bridgeIsHev) -1L else counter(29)
                    val upstreamMoved = frozenUpstream >= 0L &&
                        upstreamRxNow >= 0L && upstreamTxNow >= 0L &&
                        upstreamRxNow + upstreamTxNow > frozenUpstream
                    val totalsMoved = frozenTotalsBytes >= 0L &&
                        publishedTotalsBytes() - frozenTotalsBytes > SPARE_BUSY_BYTES_PER_SEC
                    val activeFlows = if (bridgeIsHev) 0L else counter(12) + counter(19)
                    val weakExpected = !bridgeIsHev && frozenFlowFresh && activeFlows > 0L
                    if (upstreamMoved || totalsMoved || weakExpected) {
                        val replyBefore = lastReplyMs ?: 0L
                        sendPing()
                        if (!sessionAlive(gen) || token != watcherGen.get()) return
                        val probeOk = (lastReplyMs ?: 0L) > replyBefore &&
                            (lastReplyMs ?: 0L) >= frozenSinceMs
                        if (probeOk) {
                            bridgeFailureSignalled = true
                            frozenBlind = true
                            LivingLog.log(
                                "NET", "bridge counters frozen while probe answers, bridge suspect",
                                mapOf(
                                    "bridge" to if (bridgeIsHev) "hev" else "zeptun",
                                    "frozenMs" to (now - frozenSinceMs).toString(),
                                    "upstreamMoved" to upstreamMoved.toString(),
                                    "totalsMoved" to totalsMoved.toString(),
                                    "activeFlows" to activeFlows.toString(),
                                ),
                            )
                            narrate("Bridge stalled, switching bridge", StepKind.NET, StepTone.WARN)
                            runCatching { bridgeFailureListener?.invoke() }
                            if (!sessionAlive(gen) || token != watcherGen.get()) return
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
                !HevBridge.isRunning()
            } else {
                counterBlind && now - counterBlindSinceMs >= PING_TIMEOUT_MS
            }
            if (bridgeDead && !bridgeFailureSignalled &&
                sessionAlive(gen) && servingPhase() && token == watcherGen.get()
            ) {
                bridgeFailureSignalled = true
                LivingLog.log(
                    "NET", "bridge dead, signalling service",
                    mapOf("bridge" to if (bridgeIsHev) "hev" else "zeptun"),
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
                // conditions copied, with exactly one approved
                // adaptation: heartbeat also suspends while
                // traffic flows fresh in both directions,
                // because flowing traffic is proof. Mullvad's
                // own idle suspension stands beside it. One
                // fresh direction still earns a heartbeat ping,
                // Mullvad's way. Counter-blind monitoring is
                // the named seam adaptation above: with no
                // counters, heartbeat never suspends and the
                // ping alone judges, on Mullvad's timings.
                val evaluation = if (connecting) {
                    when {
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
                        now - timeoutReferenceMs >= pingTimeoutMs && !heartbeatSuspended ->
                            WatchEvaluation.PING_TIMEOUT
                        lastRequest == null ->
                            WatchEvaluation.SEND_INITIAL_PING
                        lastReplyMs != null &&
                            lastRequest - lastReplyMs!! >= HEARTBEAT_REPLY_TIMEOUT_MS &&
                            now - lastRequest >= PING_DELAY_MS && !heartbeatSuspended ->
                            WatchEvaluation.RETRY_HEARTBEAT_PING
                        seenRx == null || seenTx == null ->
                            WatchEvaluation.OK
                        else -> {
                            val sincePing = now - lastRequest
                            val rxElapsed = now - seenRx
                            val txElapsed = now - seenTx
                            when {
                                sincePing >= HEARTBEAT_PING_INTERVAL_MS &&
                                    rxElapsed <= TRAFFIC_FLOW_TIMEOUT_MS &&
                                    txElapsed <= TRAFFIC_FLOW_TIMEOUT_MS ->
                                    WatchEvaluation.SUSPEND_HEARTBEAT
                                sincePing >= HEARTBEAT_PING_INTERVAL_MS &&
                                    (rxElapsed <= TRAFFIC_FLOW_TIMEOUT_MS ||
                                        txElapsed <= TRAFFIC_FLOW_TIMEOUT_MS) ->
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
                        if (!heartbeatSuspended) {
                            heartbeatSuspended = true
                            LivingLog.log("NET", "watcher heartbeat suspended")
                        }
                    }
                    WatchEvaluation.PING_TIMEOUT -> {
                        retryAttempt++
                        // Flowing means counters rose, not
                        // probe-refreshed timestamps.
                        val seenRx = lastCounterRxMs
                        val seenTx = lastCounterTxMs
                        val flowingBothFresh = !counterBlind && !frozenBlind &&
                            seenRx != null && seenTx != null &&
                            now - seenRx <= TRAFFIC_FLOW_TIMEOUT_MS &&
                            now - seenTx <= TRAFFIC_FLOW_TIMEOUT_MS
                        handleStallVerdict(gen, token, retryAttempt, flowingBothFresh)
                        if (!sessionAlive(gen)) return
                        restartMonitoring()
                    }
                    else -> {
                        if (heartbeatSuspended) {
                            heartbeatSuspended = false
                            timeoutReferenceMs = now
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
                            ) + stateFields(),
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
        if (networkDown || reloading.get() || recoveringEntry.get()) {
            LivingLog.log("NET", "watcher verdict deferred, network down or rebuild under way")
            return
        }
        if (switching.get()) {
            // Single-flight against a user switch: no entry
            // witness probes and no Aether restart under its
            // 16-wide batch. The stall intent queues behind
            // it and drains only if suspicion still stands.
            LivingLog.log("NET", "switch already under way, watcher verdict queued behind it")
            queuePendingSwitch(PendingSwitch("stall", false, gen, epoch, stall = true))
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
            val proof = gatedTrace()
            if (!verdictCurrent() || !owns(gen, epoch) || activeCandidate?.raw != current?.raw) {
                LivingLog.log("NET", "watcher verdict stale, ownership moved during exit proof")
                return
            }
            if (proof != null) {
                exitIp = proof.ip
                exitCountry = proof.country
                lastExitProofMs = nowMs()
                watcherSuspicion = false
                lastVerdictWasEntry = null
                resetIncident()
                LivingLog.log(
                    "NET",
                    "traffic flowing and exit proven, entry not condemned, no switch",
                    mapOf("ip" to proof.ip, "loc" to proof.country),
                )
                fireStateListener()
                return
            }
            LivingLog.log(
                "NET",
                "traffic flowing but exit trace failed, switching exit, entry not restarted",
            )
            lastVerdictWasEntry = false
        } else {
            val entryAlive = AetherSupervisor.isRunning() && entryAliveWitness()
            if (!verdictCurrent() || !owns(gen, epoch) || activeCandidate?.raw != current?.raw) {
                LivingLog.log("NET", "watcher verdict stale, ownership moved during entry probe")
                return
            }
            if (switching.get()) {
                LivingLog.log("NET", "user switch started during verdict probes, verdict queued")
                queuePendingSwitch(PendingSwitch("stall", false, gen, epoch, stall = true))
                return
            }
            if (!entryAlive && lastVerdictWasEntry != true) {
                lastVerdictWasEntry = true
                LivingLog.log(
                    "NET", "watcher verdict: entry dead on every witness, restarting entry, keeping exit",
                    mapOf("retryAttempt" to retryAttempt.toString()),
                )
                recoverEntry(gen, "Entry down, reconnecting", epoch, token)
                return
            }
            if (!entryAlive) {
                LivingLog.log(
                    "NET",
                    "watcher verdict: entry restart did not cure the stall, alternating to exit switch",
                    mapOf("retryAttempt" to retryAttempt.toString()),
                )
            }
            lastVerdictWasEntry = false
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
            queuePendingSwitch(PendingSwitch("stall", false, gen, epoch, stall = true))
            return
        }
        try {
            switchChecked(gen, epoch, token, incidentBudget ?: ScanBudget())
        } finally {
            if (gen == sessionGen.get()) switching.set(false)
            drainPendingSwitch(gen)
        }
    }

    /** Exit trace through one probe-gate permit; gate busy reads as no proof this round. */
    private fun gatedTrace(): CoreManager.ExitProof? {
        val got = acquireProbePermitsTimed(1, PING_DELAY_MS, "exit trace proof")
        if (!got) return null
        return try {
            CoreManager.fetchTrace(CoreManager.SOCKS_PORT, TRAFFIC_FLOW_TIMEOUT_MS.toInt())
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
    private fun onEntryDied(gen: Int) {
        if (!sessionAlive(gen) || !servingPhase() || networkDown) return
        if (!tunUp) {
            // Death before TUN up is owed work for TUN up,
            // never a recovery racing the connect or the
            // TUN raise.
            entryRestartPending = true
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
            entryRestartPending = true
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
    ): Boolean {
        val context = appContext ?: return false
        if (!sessionAlive(gen) || activeCandidate == null) return false
        if (verdictToken >= 0 && verdictToken != watcherGen.get()) {
            LivingLog.log("NET", "entry recovery stale, watcher replaced, dropped")
            return false
        }
        if (reloading.get()) {
            LivingLog.log("NET", "entry recovery coalesced into handover reload")
            return true
        }
        if (!tunUp) {
            entryRestartPending = true
            LivingLog.log("NET", "entry recovery owed at tun up, not racing connect")
            return true
        }
        if (switching.get()) {
            entryRestartPending = true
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
        thread(name = "wayout-recovery-watchdog", isDaemon = true) {
            try {
                Thread.sleep(RELOAD_BUDGET_MS)
            } catch (e: InterruptedException) {
                return@thread
            }
            if (!recoveryDone.get() && sessionAlive(gen) && !networkDown) {
                timedOut.set(true)
                LivingLog.log("NET", "entry recovery budget spent, cancelling entry start")
                narrate("Reconnect timed out", StepKind.NET, StepTone.WARN)
                AetherSupervisor.stop("entry recovery budget spent")
            }
        }
        try {
            pingMs = -1
            var ok = false
            var stale = false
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
                // Recapture inside the lock (slice 1).
                val current = activeCandidate ?: return@withRebuildLock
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
                noteNetworkKey(context)
                if (!AetherSupervisor.start(context, "entry recovery")) {
                    LivingLog.log("NET", "entry recovery restart failed")
                } else if (!sessionAlive(gen)) {
                    if (phase == Phase.OFF) AetherSupervisor.stop("entry recovery finished after off")
                } else {
                    ok = serveCheckedLocked(
                        gen, current, null, "Entry reconnected", StepTone.GOOD,
                        guardPin = false, requireProof = false,
                    )
                }
            }
            if (stale) {
                LivingLog.log("NET", "entry recovery stale, ownership moved, dropped")
                return true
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
    private val wakeClaim = java.util.concurrent.atomic.AtomicReference<Int?>(null)

    fun onWake() {
        logCounters("wake")
        if (!servingPhase()) return
        // Wake before TUN up: the TUN raise and its watcher
        // start are imminent, a wake recheck here would
        // race them and could double-restart the entry.
        if (!tunUp) return
        val gen = sessionGen.get()
        if (!wakeClaim.compareAndSet(null, gen)) return
        var handedOff = false
        try {
            val now = nowMs()
            if (now - lastWakeMs < HEARTBEAT_PING_INTERVAL_MS) return
            val epoch = ownershipEpoch.get()
            if (switching.get() || recoveringEntry.get() || reloading.get()) {
                LivingLog.log("NET", "wake recheck skipped, rebuild under way")
                return
            }
            lastWakeMs = now
            pingMs = -1
            LivingLog.log("NET", "wake recheck")
            fireStateListener()
            if (networkDown) return
            if (!AetherSupervisor.isRunning()) {
                handedOff = true
                try {
                    thread(name = "wayout-wake-recovery", isDaemon = true) {
                        try {
                            recoverEntry(gen, "Entry died in sleep, reconnecting", epoch)
                            if (sessionAlive(gen) && servingPhase() && !networkDown) startWatcher(gen, "wake entry recovery finished")
                        } finally {
                            wakeClaim.compareAndSet(gen, null)
                        }
                    }
                } catch (e: Exception) {
                    handedOff = false
                    throw e
                }
                return
            }
            startWatcher(gen, "wake recheck")
        } finally {
            if (!handedOff) wakeClaim.compareAndSet(gen, null)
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
    private fun switchChecked(
        gen: Int,
        epoch: Int = ownershipEpoch.get(),
        verdictToken: Int = -1,
        // One scan budget for the whole stall incident,
        // shared across verdict cycles by the caller: 48
        // tested, 36 s total, never refreshed per cycle.
        budget: ScanBudget = ScanBudget(),
    ): Boolean {
        cancelSpareProbes(await = true, reason = "stall switch")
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
            val spare = takeSpare(differentDataCenter = false)
            val picked = spare ?: pickChecked(
                gen, exclude = activeCandidate, excludeRaws = tried, budget = budget,
            )
            if (picked == null) {
                LivingLog.log("NET", "stall switch found no answering config, staying")
                narrate("No answering config, staying", StepKind.POOL, StepTone.WARN)
                return false
            }
            tried.add(picked.candidate.raw)
            if (!owns(gen, epoch)) return false
            val ok = serveChecked(
                gen, picked, "Exit stalled, switched", StepTone.WARN,
                guardPin = true, epoch = epoch,
            )
            wakeSpares()
            if (ok) {
                watcherSuspicion = false
                return true
            }
            LivingLog.log(
                "POOL", "switch attempt failed proof or serving, trying next",
                mapOf("name" to picked.candidate.name, "attempt" to attempts.toString()),
            )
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
        if (!CoreManager.startServing(listOf(next), routingEnabled(context), "serve checked switch candidate")) {
            LivingLog.log("NET", "switch serving start failed", mapOf("name" to next.name))
            if (!sessionAlive(gen) || epochAtStart != ownershipEpoch.get()) {
                // Stopped meanwhile: no restore resurrection.
                if (phase == Phase.OFF) CoreManager.stopServing("switch start failed after off")
                return false
            }
            // Audit H2: restore the previous serving config.
            if (previous != null && previous.raw != next.raw &&
                CoreManager.startServing(listOf(previous), routingEnabled(context), "restore previous exit after switch start failure")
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
                lastExitProofMs = 0L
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
            if (phase == Phase.OFF) CoreManager.stopServing("switch serving started after off")
            return false
        }
        activeCandidate = next
        activeName = next.name
        val spareAgesBeforeServe = spareAgesField()
        synchronized(spareLock) { spares.removeAll { it.candidate.raw == next.raw } }
        LivingLog.log(
            "POOL", "serving candidate removed from spares",
            mapOf(
                "name" to next.name,
                "spareAgesBefore" to spareAgesBeforeServe,
                "spareAges" to spareAgesField(),
            ) + stateFields(),
        )
        wakeSpares()
        if (delayMs != null) pingMs = delayMs
        exitIp = ""
        exitCountry = ""
        clearCleanness()
        LivingLog.log(
            "CHAIN",
            "switch serving first answering config",
            mapOf("name" to next.name, "endpoint" to "${next.server}:${next.port}"),
        )
        // Serving proof through the global probe gate, one
        // permit waited for bounded by Mullvad's ping
        // timeout: the proof is part of the switch, so it
        // waits its turn instead of yielding, and a gate
        // still full past the bound reads as no proof.
        val proofPermit = acquireProbePermitsTimed(1, PING_TIMEOUT_MS, "serving proof")
        val proof = if (!proofPermit) {
            LivingLog.log("CHAIN", "serving proof yielded, probe gate busy past bound")
            null
        } else {
            try {
                CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 20_000)
            } finally {
                releaseProbePermits(1, "serving proof")
            }
        }
        if (!sessionAlive(gen)) {
            // Stopped during proof: release, never resurrect
            // or overwrite the stopped state with this proof.
            if (phase == Phase.OFF) CoreManager.stopServing("switch proof finished after off")
            return false
        }
        // Country backstop at the serving proof: selection
        // and spares are country-proven before serving, so
        // a mismatch here means the exit moved under the
        // proof or an unproven road served. In a country
        // pool that is a failed switch, restored like a
        // proof failure, never narrated and kept. A pinned
        // candidate is exempt, the pin is the user order.
        val requiredAtServe = requiredCountry()
        val countryMismatch = proof != null && requireProof &&
            requiredAtServe != null && proof.country.isNotEmpty() &&
            !proof.country.equals(requiredAtServe, ignoreCase = true) &&
            SavedExits.pinned(context) != next.raw
        if (countryMismatch) {
            provenCountryByRaw[next.raw] = proof.country
            LivingLog.log(
                "POOL", "serving proof country mismatch, switch failed, restoring",
                mapOf(
                    "name" to next.name, "requiredCountry" to requiredAtServe,
                    "provenCountry" to proof.country, "ip" to proof.ip,
                ),
            )
            narrate(
                "Exit is in ${proof.country}, not $requiredAtServe, checking next",
                StepKind.POOL, StepTone.WARN,
            )
        }
        if (proof != null && !countryMismatch && activeCandidate?.raw == next.raw &&
            epochAtStart == ownershipEpoch.get() && !networkDown
        ) {
            exitIp = proof.ip
            exitCountry = proof.country
            lastExitProofMs = nowMs()
            watcherSuspicion = false
            lastVerdictWasEntry = null
            resetIncident()
            bumpEpoch("state transition")
            LivingLog.log(
                "CHAIN",
                "exit proven through serving socks",
                mapOf("ip" to proof.ip, "loc" to proof.country, "warp" to proof.warp),
            )
            markConnectedIfProven(gen)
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
        LivingLog.log(
            "CHAIN", "switch exit proof did not land",
            mapOf(
                "name" to next.name,
                "countryMismatch" to countryMismatch.toString(),
                "requiredCountry" to (requiredAtServe ?: "none"),
                "provenCountry" to (proof?.country ?: "none"),
            ),
        )
        // Dead memory only when the entry witnesses answer:
        // a proof failure behind a dead entry, a network
        // loss epoch move, or our own teardown brands
        // nobody.
        if (requireProof && !countryMismatch && epochAtStart == ownershipEpoch.get() &&
            genuineFailure(checkRebuild = false) && entryAliveWitness()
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
            if (phase == Phase.OFF) CoreManager.stopServing("failed switch restore skipped after off")
            return false
        }
        if (CoreManager.startServing(listOf(previous), routingEnabled(context), "restore previous exit after failed switch")) {
            if (!sessionAlive(gen)) {
                if (phase == Phase.OFF) CoreManager.stopServing("previous exit restored after off")
                return false
            }
            activeCandidate = previous
            activeName = previous.name
            exitIp = ""
            exitCountry = ""
            pingMs = -1
            clearCleanness()
            lastExitProofMs = 0L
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
        if (entryRestartPending && sessionAlive(gen) && tunUp && !networkDown &&
            servingPhase() && !switching.get() && !recoveringEntry.get() &&
            !reloading.get()
        ) {
            entryRestartPending = false
            LivingLog.log("NET", "owed entry restart draining")
            thread(name = "wayout-entry-recovery", isDaemon = true) {
                recoverEntry(gen, "Entry down, reconnecting")
                if (sessionAlive(gen) && servingPhase() && !networkDown) startWatcher(gen, "owed entry restart drained")
            }
            return
        }
        // A handover deferred under a switch or before TUN
        // up resumes through the debounced claim road once
        // the owner ends, never stands pending forever.
        if (pendingHandover && sessionAlive(gen) && tunUp && !networkDown &&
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
            try {
                switchChecked(gen, pending.epoch, budget = incidentBudget ?: ScanBudget())
            } finally {
                if (gen == sessionGen.get()) switching.set(false)
                drainPendingSwitch(gen)
            }
            return
        }
        if (pending.duringConnect && pending.reason == "pool change") {
            val active = activeCandidate
            if (active != null && poolMember(active)) {
                LivingLog.log(
                    "APP", "pool change during connect already satisfied, no second switch",
                    mapOf("name" to active.name, "pool" to (selectedCountryCode ?: "automatic")),
                )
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
        thread(name = "wayout-switch", isDaemon = true) {
            try {
                if (duringConnect && reason == "pool change") {
                    val active0 = activeCandidate
                    if (active0 != null && poolMember(active0)) {
                        LivingLog.log("APP", "pool change already satisfied, no second switch")
                        return@thread
                    }
                    if (preservePin && isPinned()) {
                        LivingLog.log("APP", "pool change held by pin, pin preserved")
                        narrate("Exit pinned, staying", StepKind.POOL, StepTone.WARN)
                        return@thread
                    }
                }
                narrate(
                    when {
                        exactRaw == null -> "Finding next exit"
                        oneIdOf(selectedCountryCode) != null -> "Finding picked config"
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
                // One scan budget for the whole switch, across
                // proof-failed attempts: 48 tested, 36 s total.
                val budget = ScanBudget()
                var attempts = 0
                while (attempts < SPARE_TARGET + 1 && owns(gen, epoch) && !networkDown &&
                    !Thread.currentThread().isInterrupted
                ) {
                    attempts++
                    // A ready spare serves pool change too
                    // (slice 3), not only Next exit; spares are
                    // pool-tagged, so a wrong-pool spare is
                    // dropped by takeSpare, never served.
                    val picked = if (exactRaw != null) {
                        takeSpare(differentDataCenter = false, exactRaw = exactRaw)
                            ?: pickChecked(
                                gen, exclude = current, excludeRaws = tried,
                                budget = budget, exactRaw = exactRaw,
                            )
                    } else if (differentDataCenter) {
                        takeSpare(differentDataCenter = true)
                            ?: pickChecked(
                                gen, exclude = current,
                                differentDataCenterFrom = current, excludeRaws = tried,
                                budget = budget,
                            )
                    } else {
                        takeSpare(differentDataCenter = false)
                            ?: pickChecked(
                                gen, exclude = current, excludeRaws = tried, budget = budget,
                            )
                    }
                    if (picked == null) {
                        if (sessionAlive(gen)) {
                            narrate(
                                when {
                                    exactRaw == null -> "No answering config, staying"
                                    oneIdOf(selectedCountryCode) != null ->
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
                        if (exactRaw != null && SavedExits.exactPick(context) == exactRaw) {
                            SavedExits.setExactPick(context, null)
                            LivingLog.log("POOL", "exact pick consumed on proven switch")
                        }
                        wakeSpares()
                        return@thread
                    }
                    if (exactRaw != null) {
                        narrate(
                            if (oneIdOf(selectedCountryCode) != null) {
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
                            ),
                        )
                        return@thread
                    }
                }
            } finally {
                if (gen == sessionGen.get()) switching.set(false)
                drainPendingSwitch(gen)
            }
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
    @Volatile
    private var pendingHandover = false

    /**
     * Handover that arrived during connect, before TUN up:
     * coalesced into the connect itself. The next connect
     * checkpoint, checked selection, geo ensure or proof,
     * restarts the entry on the new network, so no redundant
     * reload runs after TUN up for a network the entry
     * already started on.
     */
    @Volatile
    private var handoverDuringConnect = false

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

    fun onNetworkLost() {
        upstreamPresent = false
        captiveDown = false
        pendingReturnChanged = false
        networkReturnGen.incrementAndGet()
        clearOfflineNumbers()
        resetIncident()
        if (networkDown) return
        networkDown = true
        pendingHandover = false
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
            thread(name = "wayout-entry-pause", isDaemon = true) {
                if (networkDown) AetherSupervisor.stop("device network lost, entry pause")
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
                if (pendingReturnChanged) pendingHandover = true
                clearOfflineNumbers()
                LivingLog.log("NET", "captive portal while down, waiting for login")
                if (phase != Phase.OFF) {
                    narrate("Captive portal, waiting for login", StepKind.NET, StepTone.WARN)
                }
                if (phase != Phase.OFF && phase != Phase.FAILED) {
                    entryPausedOffline = true
                    thread(name = "wayout-entry-pause", isDaemon = true) {
                        if (networkDown) AetherSupervisor.stop("captive portal while down, entry pause")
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
                thread(name = "wayout-entry-pause", isDaemon = true) {
                    if (networkDown) AetherSupervisor.stop("captive portal network, entry pause")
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
            mapOf("pendingHandover" to pendingHandover.toString()),
        )
        onNetworkAvailable(changed = pendingHandover || pendingReturnChanged)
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
        val effectiveChanged = changed || pendingHandover
        if (captiveDown) {
            if (effectiveChanged) pendingHandover = true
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
                if (effectiveChanged) pendingHandover = true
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
                pendingHandover = false
                pendingReturnChanged = false
                return@thread
            }
            if (effectiveChanged && !tunUp) {
                // Handover during connect coalesces into the
                // connect: entry restarts on the new network
                // at the next connect checkpoint, no claim
                // loop haunting the session, no redundant
                // reload after TUN up.
                handoverDuringConnect = true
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
                    entryRestartPending = true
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
            pendingHandover = true
            var claimWaitedMs = 0L
            var coalesceNarrated = false
            while (pendingHandover && upstreamPresent && sessionAlive(session)) {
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
                    handoverDuringConnect = true
                    pendingHandover = false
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
                    activeCandidate != null &&
                    !switching.get() && !recoveringEntry.get() &&
                    reloading.compareAndSet(false, true)
                if (claimed) {
                    pendingHandover = false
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
                    pendingHandover = false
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
    private fun reloadAfterHandover(gen: Int): Boolean {
        logCounters("handover reload start")
        val context = appContext ?: return false
        if (!tunUp || switching.get()) {
            // Never reload before TUN up or under a switch
            // batch: the handover stays pending for the
            // owner that ends next.
            pendingHandover = true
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
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        cancelAllBatches("handover reload")
        val reloadDone = java.util.concurrent.atomic.AtomicBoolean(false)
        thread(name = "wayout-reload-watchdog", isDaemon = true) {
            try {
                Thread.sleep(RELOAD_BUDGET_MS)
            } catch (e: InterruptedException) {
                return@thread
            }
            if (!reloadDone.get() && sessionAlive(gen) && !networkDown) {
                timedOut.set(true)
                LivingLog.log("NET", "handover reload budget spent, cancelling entry start")
                narrate("Reconnect timed out", StepKind.NET, StepTone.WARN)
                AetherSupervisor.stop("handover reload budget spent")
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
                val current = activeCandidate ?: return@withRebuildLock
                LivingLog.log(
                    "NET", "handover reload serving recaptured",
                    mapOf("name" to current.name, "epochMoved" to (epoch != ownershipEpoch.get()).toString()),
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
                noteNetworkKey(context)
                if (!sessionAlive(gen)) return@withRebuildLock
                if (!AetherSupervisor.start(context, "handover reload entry restart")) {
                    LivingLog.log("NET", "handover reload entry restart failed")
                    failed = true
                    return@withRebuildLock
                }
                if (!sessionAlive(gen)) {
                    // Stopped while the entry restarted: release what
                    // the reload started, unless a new session owns
                    // the cores now (ReloadOutcome.RELEASE_CORES).
                    if (phase == Phase.OFF) {
                        CoreManager.stopServing("handover reload finished after off")
                        AetherSupervisor.stop("handover reload finished after off")
                    }
                    return@withRebuildLock
                }
                served = serveCheckedLocked(
                    gen, current, null, "Network changed, reconnected", StepTone.GOOD,
                    guardPin = false, requireProof = false,
                )
                if (!served) {
                    LivingLog.log("NET", "handover reload serving restart failed")
                    failed = true
                }
            }
        } finally {
            reloadDone.set(true)
        }
        if (served && sessionAlive(gen)) {
            LivingLog.log("NET", "handover reload finished, watcher restarting")
            staleSpares("handover")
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
                setPhase(
                    Phase.FAILED,
                    if (timedOut.get()) "Reconnect timed out" else "Entry down",
                )
                val listener = reloadFailureListener
                if (listener != null) listener() else shutdown(preserveFailure = true)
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
    fun pollNetworkSnapshot(context: Context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        var captiveOnly = false
        val present = cm.allNetworks.any { network ->
            val caps = cm.getNetworkCapabilities(network)
            val usable = caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                captiveOnly = true
            }
            usable
        }
        when {
            present && captiveDown -> onCaptivePortal(false)
            present && networkDown -> onNetworkAvailable(changed = false)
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

    private fun noteNetworkKey(context: Context) {
        AetherSupervisor.networkKey = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.allNetworks
                .mapNotNull { cm.getNetworkCapabilities(it) }
                .firstOrNull {
                    !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        (it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                } ?: cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> {
                    val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
                    val operator = tm.networkOperatorName?.trim().orEmpty()
                    if (operator.isNotEmpty()) "cell:$operator" else "cell"
                }
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> {
                    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                    @Suppress("DEPRECATION")
                    val ssid = wm.connectionInfo?.ssid?.trim()?.trim('"').orEmpty()
                    if (ssid.isNotEmpty() && ssid != "<unknown ssid>") "wifi:$ssid" else "wifi"
                }
                else -> "other"
            }
        }.getOrNull() ?: "other"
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
    fun zeptunCarrying(): Boolean {
        val fromApps = counter(0)
        val toApps = counter(2)
        val opened = counter(13)
        val failed = counter(17)
        logZeptunCounters()
        if (fromApps <= 0) return true
        if (toApps > 0) return true
        return opened > 0 && failed < opened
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

    private fun counter(index: Int): Long = runCatching { Zeptun.nativeCounter(index) }.getOrDefault(-1L)

    // -------------------------------------------------------------- shutdown

    fun shutdown(preserveFailure: Boolean = false) {
        synchronized(lifecycleLock) {
            // Ownership before any shared-state mutation: a
            // shutdown already claimed for the last prepare,
            // with none in flight, owns nothing and touches
            // nothing. A newer session is never shut down by
            // an older claim, because prepare claim and this
            // claim serialize on this lock and shutdown holds
            // it through core and entry stop.
            if (stopped && prepareInFlightGen == 0) {
                LivingLog.log("APP", "stale engine shutdown ignored")
                return
            }
            val failedReason = if (preserveFailure && phase == Phase.FAILED) statusLine else null
            val previousGen = sessionGen.get()
            val genAfter = sessionGen.incrementAndGet()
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
            stopped = true
            pendingHandover = false
            handoverDuringConnect = false
            pendingSwitch.set(null)
            entryPausedOffline = false
            entryRestartPending = false
            pendingReturnChanged = false
            resetIncident()
            cleannessFailAtMs.clear()
            clearTrafficNumbers()
            captiveDown = false
            switching.set(false)
            recoveringEntry.set(false)
            reloading.set(false)
            proofRetryClaim.set(null)
            wakeClaim.set(null)
            deadCandidates.clear()
            cleannessInFlight.clear()
            cleannessForcePending.clear()
            bumpEpoch("state transition")
            spareEpoch.incrementAndGet()
            AetherSupervisor.deathListener = null
            cancelAllBatches("engine shutdown")
            LivingLog.log(
                "POOL", "spare keeper stop requested",
                mapOf(
                    "reason" to "engine shutdown",
                    "callerFn" to LivingLog.callerName(1),
                    "previousKeeperToken" to spareGen.get().toString(),
                    "threadAlive" to (spareThread?.isAlive ?: false).toString(),
                    "spareAgesBefore" to spareAgesField(),
                ) + stateFields(),
            )
            spareGen.incrementAndGet()
            spareThread?.interrupt()
            spareThread = null
            synchronized(spareLock) { spares.clear() }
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
            candidates = emptyList()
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
            runCatching { Zeptun.nativeStop() }
            runCatching { HevBridge.stop("engine shutdown") }
            CoreManager.stopServing("engine shutdown")
            AetherSupervisor.stop("engine shutdown")
            activeCandidate = null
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
            if (failedReason != null) {
                setPhase(Phase.FAILED, failedReason)
            } else {
                setPhase(Phase.OFF, "Off")
            }
        }
    }

    // ------------------------------------------------------------------ list

    /**
     * List cache refresh by age (slice 3): the Collector
     * publishes every 12 hours, so a cache older than that is
     * re-fetched through the tunnel at connect; a fresh cache
     * is read at once, keeping the 2 to 3 second reconnect. A
     * failed refresh falls back to the stale cache, narrated,
     * never to no list while a usable cache exists. PattNG's
     * subscription update interval is 24 hours by default;
     * 12 hours here matches the publisher's own cadence, the
     * named adaptation.
     */
    private fun loadList(context: Context): String? {
        val cache = File(context.filesDir, "mixed_cache.txt")
        // Junk guard: an oversized cache is never read whole, and
        // a body counts as a list only when at least one link in
        // it parses. A body that merely contains "://" (an error
        // page, a torn write) is unusable and never stored.
        val cachedText = if (cache.isFile && cache.length() in 1..LIST_CACHE_MAX_BYTES) {
            runCatching { cache.readText() }.getOrDefault("")
        } else {
            ""
        }
        val usable = cachedText.isNotEmpty() && ProxyLink.parseAll(cachedText).isNotEmpty()
        val ageMs = if (usable) System.currentTimeMillis() - cache.lastModified() else Long.MAX_VALUE
        if (usable && ageMs in 0..LIST_CACHE_MAX_AGE_MS) {
            LivingLog.log(
                "LIST", "list from fresh cache",
                mapOf("bytes" to cachedText.length.toString(), "ageMs" to ageMs.toString()),
            )
            narrate("Reading cached list", StepKind.LIST)
            return cachedText
        }
        if (usable) {
            // Stale cache serves connect at once; the refresh
            // runs in background after TUN up. Refreshing in
            // the connect path stalled the entry for 32 s and
            // killed the tunnel before testing even started
            // (device log 2026-12-12). Named adaptation:
            // PattNG subscription updates never block connect.
            LivingLog.log(
                "LIST", "cached list stale, using it now, refresh queued after connect",
                mapOf("ageMs" to ageMs.toString()),
            )
            narrate("Reading cached list", StepKind.LIST)
            staleListRefreshPending = true
            return cachedText
        } else if (cache.exists()) {
            LivingLog.log("LIST", "on-device cache unusable, fetching")
        }
        val body = fetchListBody()
        if (body != null) {
            storeCache(context, body)
            return body
        }
        if (usable) {
            LivingLog.log("LIST", "list refresh failed, falling back to stale cache")
            narrate("List refresh failed, using cached list", StepKind.LIST, StepTone.WARN)
            return cachedText
        }
        LivingLog.log("LIST", "no list available from any route")
        return null
    }

    /** Tunnel-only list fetch, user ruling 2026-12-11: no direct fallback. */
    private fun fetchListBody(): String? {
        try {
            val response = SocksHttp.get(
                AetherSupervisor.PORT,
                "raw.githubusercontent.com",
                "/justVisiting992/xray-Config-Collector/main/mixed_iran.txt",
                45_000,
            )
            if (response.status == 200 && ProxyLink.parseAll(response.body).isNotEmpty()) {
                LivingLog.log("LIST", "list fetched through tunnel", mapOf("bytes" to response.body.length.toString()))
                return response.body
            }
            LivingLog.log("LIST", "tunnel fetch unusable", mapOf("status" to response.status.toString()))
        } catch (e: Exception) {
            LivingLog.log("LIST", "tunnel fetch failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
        return null
    }

    private fun storeCache(context: Context, text: String) {
        val cache = File(context.filesDir, "mixed_cache.txt")
        val tmp = File(context.filesDir, "mixed_cache.txt.tmp")
        runCatching {
            tmp.writeText(text)
            runCatching {
                java.io.RandomAccessFile(tmp, "rw").use { it.fd.sync() }
            }
            if (!tmp.renameTo(cache)) {
                cache.writeText(text)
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
    private const val KEY_ROUTING_ENABLED = "routing_enabled"
    private const val KEY_BYPASS_LAN = "bypass_lan"
    private const val KEY_MODE = "pref_mode"
    private const val KEY_LAN_SHARING = "pref_proxy_sharing_enabled"
    private const val KEY_LAN_AUTH = "pref_socks_auth_enabled"
    private const val KEY_LAN_USERNAME = "pref_socks_username"
    private const val KEY_LAN_PASSWORD = "pref_socks_password"
    private const val KEY_LAN_PORT = "pref_socks_port"
    const val DEFAULT_LAN_PORT = 11080
    private const val KEY_APP_THEME = "app_theme"
    private const val KEY_PURE_BLACK = "pure_black"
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
    // Spares (user order 2026-12-11): five total ready configs,
    // serving plus four spares, re-probed every five minutes.
    private const val SPARE_TARGET = 4
    // Spare re-probe yielded to the probe gate: not a failure.
    private const val PROBE_YIELDED = -2L
    private const val SPARE_REPROBE_MS = 300_000L
    // Named adaptations: fill concurrency 2 beside live traffic
    // (PattNG 16 is foreground list testing), settle and polls
    // keep the keeper asleep almost always, stagger spreads
    // re-probes so four never fire together.
    private const val SPARE_FILL_CONCURRENCY = 2
    private const val SPARE_FILL_CANDIDATES = 16
    private const val SPARE_SETTLE_MS = 3_000L
    private const val SPARE_BUSY_BYTES_PER_SEC = 128L * 1024
    private const val SPARE_BUSY_POLL_MS = 2_000L
    private const val SPARE_PAUSE_POLL_MS = 5_000L
    private const val SPARE_IDLE_POLL_MS = 15_000L
    private const val SPARE_REPROBE_STAGGER_MS = 30_000L
    // Early-refresh margin: one stagger interval per spare,
    // so the last spare in a staggered set still starts its
    // re-probe one stagger before its freshness expires and
    // no spare is ever served at the edge of expiry.
    private const val SPARE_EARLY_MARGIN_MS = SPARE_REPROBE_STAGGER_MS * SPARE_TARGET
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
