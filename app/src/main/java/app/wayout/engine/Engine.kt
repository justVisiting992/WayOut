package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import app.wayout.proxy.Countries
import app.wayout.proxy.PriorityRanker
import app.wayout.proxy.ProxyCandidate
import app.wayout.proxy.ProxyLink
import dev.zeptun.Zeptun
import java.io.File
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The connect sequence, in the order the plan fixes: entry first, list
 * second, configs third. Aether needs no config, so the list is fetched
 * through its tunnel, which also serves users for whom the GitHub address
 * itself is blocked. The first verified config serves at once (First
 * Light); the pool then fills to 5 awake and 20 asleep behind the
 * connection, the exit is proven by trace fetches through the serving
 * SOCKS, and the heartbeat keeps the pool.s lifecycle rules running: a dead
 * active config is replaced by exactly one refill, a sick entry freezes
 * verdicts instead, and a network change costs one entry probe and one
 * re-verification, never a rescan.
 */
/** The kind of a narration step: which part of the flow was speaking. The status history sheet icons and tints key off it. */
enum class StepKind { ENTRY, LIST, TEST, POOL, PROOF, CHAIN, CLEAN, NET, STATE, WARN }

/** How a narration step reads: calm progress, a good outcome, a warning, a failure. */
enum class StepTone { NEUTRAL, GOOD, WARN, BAD }

/** One recorded narration step: when it was shown, its kind and tone, and the exact text the status line carried. */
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

    @Volatile
    var pingMs: Long = -1
        private set

    /** Bettbox cleanness of the current exit: percent is 100 minus the fraud score, -1 while unscored. */
    @Volatile
    var cleanPercent: Int = -1
        private set

    @Volatile
    var cleanLevel: String = ""
        private set

    /** The current exit's full Bettbox IpRisk model, for the detail sheet. Null while the exit is unscored. */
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
    private var pool: PoolManager? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var exitProven = false

    private val proving = AtomicBoolean(false)

    @Volatile
    private var lastNetworkChangeMs = 0L

    /**
     * Session generation: prepare and shutdown both advance it, and every
     * background thread of a session captures its generation and goes
     * quiet the moment the generation moves on. Nothing of a session runs
     * after its shutdown, even when a measurement was in flight across it.
     */
    private val sessionGen = AtomicInteger(0)

    @Volatile
    private var tunUpAtMs = 0L

    /** The proven exit whose cleanness fetch is deferred until the tunnel settles. */
    @Volatile
    private var pendingCleanProof: CoreManager.ExitProof? = null

    /**
     * The exit IP the currently displayed score belongs to. A score is
     * only ever valid for its own IP: every invalidation decision keys
     * off this, never off exitIp, because onActiveChanged copies a new
     * IP into exitIp from the slot's own proof before the serving
     * re-proof lands, which used to hide the change from applyExitProof
     * and let the old exit's score survive every switch.
     */
    @Volatile
    private var scoredForIp: String = ""

    /** A re-proof request that arrived while one was in flight: it runs when the in-flight one ends, never dropped silently. */
    @Volatile
    private var reproofPending = false

    private val netRecovery = AtomicBoolean(false)

    // ------------------------------------------------------------- heartbeat

    @Volatile
    private var heartbeatThread: Thread? = null

    private val heartbeatRunning = AtomicBoolean(false)

    /** The last beat's start, for the watchdog. */
    @Volatile
    private var lastBeatAtMs = 0L

    /** True while a beat's work (or a recovery diagnosis) is on the heartbeat thread. */
    private val beatInProgress = AtomicBoolean(false)

    /** Single-flight guard: at most one active-config measurement exists at any moment. */
    private val activeMeasureInFlight = AtomicBoolean(false)

    private val sweepInFlight = AtomicBoolean(false)

    private val entryRestartInFlight = AtomicBoolean(false)

    private val entryVerifyInFlight = AtomicBoolean(false)

    // ---------------------------------------------------------- session stats

    /**
     * Real in-memory counters for the session summary (item 11): kept as
     * the events happen, never reconstructed. Reset by prepare, read by
     * the periodic and disconnect summaries.
     */
    @Volatile
    private var connectStartedAtMs = 0L

    /**
     * The connect attempt's progress (final interface batch, item 3):
     * the highest milestone the current attempt has reached, on the
     * fixed criteria: ENTRY runs 5 (attempt start) to 30 (tunnel up),
     * LIST 30 to 45 (list parsed), TESTING 45 to 85 (scaled by the
     * verified count toward the pool's 25), PROVING 85 to 100 (exit
     * proven and TUN up = CONNECTED). Milestones only ever rise within
     * an attempt, so the number never decreases; prepare resets it.
     */
    @Volatile
    private var connectFloor = 0

    private fun noteConnectFloor(value: Int) {
        if (value > connectFloor) connectFloor = value
    }

    /** The current connect attempt's percentage, 0 while off, 100 once connected. */
    val connectPercent: Int
        get() = when (phase) {
            Phase.CONNECTED -> 100
            Phase.PROVING -> maxOf(connectFloor, 85).also { noteConnectFloor(it) }
            Phase.TESTING -> {
                val target = PoolManager.AWAKE_TARGET + PoolManager.ASLEEP_TARGET
                val verified = pool?.verifiedCount() ?: 0
                maxOf(connectFloor, minOf(85, 45 + 40 * verified / target))
                    .also { noteConnectFloor(it) }
            }
            Phase.LIST -> maxOf(connectFloor, 30).also { noteConnectFloor(it) }
            Phase.ENTRY -> maxOf(connectFloor, 5).also { noteConnectFloor(it) }
            Phase.FAILED -> connectFloor
            Phase.OFF -> 0
        }

    @Volatile
    private var connectedSinceMs = 0L

    /** Wall-clock moment the current session reached CONNECTED, 0 while not connected. The notification's chronometer reads it. */
    val connectedAtMs: Long
        get() = connectedSinceMs

    /**
     * The VPN service's notification hook, its only subscriber: fired
     * from setPhase on every transition and once per heartbeat beat,
     * always on a thread the engine already runs, so the foreground
     * notification follows the session without any thread of its own.
     * The service installs it on start and clears it on stop.
     */
    @Volatile
    var stateListener: (() -> Unit)? = null

    private fun fireStateListener() {
        val listener = stateListener ?: return
        runCatching { listener() }
    }

    @Volatile
    private var lastSessionSummaryMs = 0L

    private val exitIpsUsed = java.util.Collections.synchronizedSet(HashSet<String>())

    @Volatile
    private var failoverCount = 0

    @Volatile
    private var lastFailoverGapMs = -1L

    @Volatile
    private var worstFailoverGapMs = -1L

    @Volatile
    private var sessionBaselineMinMs = -1L

    @Volatile
    private var sessionBaselineMaxMs = -1L

    @Volatile
    private var sessionListBytes = 0L

    @Volatile
    private var cleanFetchCountAtStart = 0L

    // The heartbeat summary window: the active config's beat delays since
    // the last summary, and how many of those beats were degraded.
    private val beatStatsLock = Any()
    private val beatDelayWindow = ArrayList<Long>()
    private var degradedBeatsInWindow = 0

    @Volatile
    private var counterTotalAtSummary = -1L

    @Volatile
    private var summaryWindowStartedAtMs = 0L

    /** Folds the current baseline into the session's observed range. */
    private fun noteBaselineRange() {
        val baseline = CoreManager.baselineMs() ?: return
        if (sessionBaselineMinMs < 0 || baseline < sessionBaselineMinMs) sessionBaselineMinMs = baseline
        if (baseline > sessionBaselineMaxMs) sessionBaselineMaxMs = baseline
    }

    // ------------------------------------------------------------------ list

    private val listRefetchInFlight = AtomicBoolean(false)

    /** When the list in use was fetched: the cache file's mtime on a cache-first load, the fetch time on a fresh one. */
    @Volatile
    private var cacheFetchedAtMs = 0L

    /** The exit IP whose metered cleanness deferral was already logged, so the log line fires once per pending IP. */
    @Volatile
    private var cleanMeteredLoggedFor: String? = null

    private fun sessionAlive(gen: Int): Boolean = !stopped && gen == sessionGen.get()

    private fun setPhase(p: Phase, status: String) {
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
        LivingLog.log("APP", "phase $p", mapOf("status" to status))
        fireStateListener()
    }

    // ------------------------------------------------------------ narration

    /**
     * The one narration funnel for the status line (the user's standing
     * order: the line must say everything the engine is doing behind the
     * scenes, in short plain words, at the moment it happens). Every
     * meaningful engine event, the same events that go to the living log,
     * updates the line through here or through the pool's onEvent
     * callback: Aether's entry stages, list loading, wave progress and
     * outcomes, proofs, deaths and failovers, takeovers, rotations,
     * retargets, cleanness, diagnosis verdicts, entry events. A phase
     * transition re-anchors the line to the phase's own status; a
     * narration then stands until the next event replaces it, never
     * blanked on a timer. When nothing is happening while connected,
     * the narration is null and the line settles to the phase status,
     * "Connected". Texts never carry a config name, protocol, transport
     * or server detail: configs are referred to by role only; country
     * names and the exit IP are exit properties and allowed.
     */
    @Volatile
    private var narration: String? = null

    /** The status line's live text: the current narration, or the phase status when the engine is at rest. */
    val displayStatus: String
        get() = narration ?: statusLine

    // ------------------------------------------------------ step history

    /**
     * The session's narration steps, in the order the status line
     * showed them: the plain-words semi-log behind the history sheet.
     * It is fed here, inside the one narration funnel (and by setPhase,
     * which also speaks), so it can never diverge from what the line
     * showed. Bounded: the oldest steps drop past the cap. Consecutive
     * identical texts record once, as the line itself only changes
     * once. Cleared when a session's prepare begins; the exported
     * technical log is a separate thing and does not change.
     */
    private val historyLock = Any()
    private val history = ArrayDeque<NarrationStep>()

    /** A snapshot of the session's narration steps, oldest first. */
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

    private fun narrate(text: String, kind: StepKind = StepKind.STATE, tone: StepTone? = null) {
        narration = text
        recordStep(kind, tone ?: if (kind == StepKind.WARN) StepTone.WARN else StepTone.NEUTRAL, text)
        fireStateListener()
    }

    /** Ends a during-action narration, but only while it is still the current one. */
    private fun endNarration(text: String) {
        if (narration == text) {
            narration = null
            fireStateListener()
        }
    }

    /** Ends any of the given during-action narrations, while one of them is still current. */
    private fun endNarration(vararg texts: String) {
        val current = narration ?: return
        if (current in texts) {
            narration = null
            fireStateListener()
        }
    }

    /** A finished wave run hands the line back: its progress caption family clears to the resting status. */
    private fun endTestingCaption() {
        if (narration?.startsWith("Testing configs") == true) {
            narration = null
            fireStateListener()
        }
    }

    fun isStopped(): Boolean = stopped

    // ------------------------------------------------------------- country

    fun loadSelection(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        selectedCountryCode = prefs.getString(KEY_COUNTRY, null)
    }

    private val retargetInFlight = AtomicBoolean(false)

    fun setCountry(context: Context, code: String?) {
        if (code == selectedCountryCode) {
            LivingLog.log("POOL", "country selection unchanged", mapOf("country" to (code ?: "automatic")))
            return
        }
        val previous = selectedCountryCode
        selectedCountryCode = code
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_COUNTRY, code).apply()
        LivingLog.log(
            "POOL",
            "country selection changed",
            mapOf("from" to (previous ?: "automatic"), "country" to (code ?: "automatic")),
        )
        val currentPool = pool
        // The pool's targeting follows the selection at once, connected or
        // not: ordering and refills aim at the new selection from here on,
        // including while a retarget is still proving its switch.
        currentPool?.setTargetCountry(code)
        if (currentPool == null || phase != Phase.CONNECTED) return
        if (code == null) {
            // Back to Automatic while connected: no forced switch (the
            // current exit is a valid priority-pool exit); the priority
            // ordering and the standing top-up resume under Automatic.
            // This branch used to be skipped entirely, which made picking
            // Automatic while connected a guaranteed no-op.
            LivingLog.log("POOL", "country retarget: automatic reselected, priority pool resumes", mapOf("actualExit" to exitCountry))
            ensureTopUp()
            return
        }
        if (!retargetInFlight.compareAndSet(false, true)) {
            LivingLog.log("POOL", "country retarget already in progress, selection and pool target updated", mapOf("country" to code))
            return
        }
        Thread({
            try {
                retargetCountry(context.applicationContext, currentPool, code)
            } finally {
                retargetInFlight.set(false)
            }
        }, "wayout-country").start()
    }

    /**
     * A connected-state country change. The entry is never touched in this
     * path: no AetherSupervisor start or stop, no SNI rotation, no tunnel
     * teardown, no entry-state reset; the MASQUE tunnel and the TUN stay up
     * throughout, and the old exit keeps serving until the switch. Two
     * branches, in order:
     *
     * 1. Pool hit: a config already in the pool (awake or asleep) is proven
     *    for the new country. Serving switches to the best of those
     *    (PoolManager.switchToCountry rebuilds the awake set around them)
     *    with no config loaded or tested for the switch itself.
     * 2. Fresh load: only when the pool holds nothing proven for the
     *    country, a bounded wave of its name-flagged candidates is tested
     *    through the existing entry and each pass is proven through its own
     *    chain; the first proven member switches the same way.
     *
     * The old implementation failed on both counts the user saw: its only
     * switch was setActive, which relabeled one member inside the same
     * five outbounds the balancer kept exiting through (the old country),
     * and it spent minutes proving the old country's awake slots through
     * OpenExit before the targeted wave even started. If neither branch
     * yields a proven exit, the settled fallback applies: the old exit
     * keeps serving (a country change never costs the connection), the
     * pool's targeting stays on the new selection, whose top-up hunts the
     * country first and the priority queue behind it, and the status keeps
     * showing the actual exit country. Every step logs its own POOL line,
     * so the sequence reads as one event chain.
     */
    private fun retargetCountry(context: Context, currentPool: PoolManager, code: String, retriedAfterRefetch: Boolean = false) {
        if (networkWaiting) {
            // The selection is already applied (setCountry ran first);
            // only the pool work waits for the network to return.
            narrate("Network is down, waiting", StepKind.NET, StepTone.WARN)
            return
        }
        val gen = sessionGen.get()
        LivingLog.log(
            "POOL",
            "country retarget started",
            mapOf("from" to exitCountry.ifEmpty { "unproven" }, "to" to code, "actualExit" to exitCountry),
        )
        narrate("Looking for a ${Countries.nameOf(code)} exit in the pool", StepKind.POOL)
        // Branch 1: the pool already holds a proven exit for the country.
        var members = currentPool.countryMembers(code)
        if (members.isNotEmpty()) {
            LivingLog.log(
                "POOL",
                "country retarget: pool hit",
                mapOf("country" to code, "found" to members.size.toString()),
            )
            if (currentPool.switchToCountry(code) != null) {
                narrate("Country switched to ${Countries.nameOf(code)}", StepKind.POOL, StepTone.GOOD)
                if (sessionAlive(gen)) ensureTopUp()
                return
            }
        }
        // Branch 2: load and test fresh candidates targeted at the country.
        LivingLog.log("POOL", "country retarget: fresh load", mapOf("country" to code))
        freshLoad@ run {
            // Test a bounded wave of name-flagged candidates, then prove them.
            val flagged = currentPool.queuedCountrySlots(code).take(16)
            if (flagged.isEmpty() && !retriedAfterRefetch) {
                // The cache holds no flagged candidate for this country at
                // all (item 8a): one background refetch, then one retry.
                LivingLog.log("POOL", "country retarget found no flagged candidates, refetching the list once", mapOf("country" to code))
                maybeRefetchList("country retarget lacks flagged candidates") {
                    if (sessionAlive(gen)) retargetCountry(context, currentPool, code, retriedAfterRefetch = true)
                }
                return
            }
            if (flagged.isNotEmpty()) {
                LivingLog.log("POOL", "country retarget wave", mapOf("country" to code, "candidates" to flagged.size.toString()))
                narrate("Testing ${Countries.nameOf(code)} configs", StepKind.TEST)
                // A wave like the pool's own (the adaptive probe design):
                // the baseline-scaled deadline, no synthesized failures,
                // and an early cancel once one fast result has landed.
                // Candidates the batch never reached stay QUEUED and
                // untouched; slower passes are still accepted when they
                // land, availability over score.
                val fastAtStart = CoreManager.fastThresholdMs()
                val waveDeadlineMs = CoreManager.waveDeadlineMs()
                val deliveredCount = java.util.concurrent.atomic.AtomicInteger(0)
                val passedCount = java.util.concurrent.atomic.AtomicInteger(0)
                val fastPasses = java.util.concurrent.atomic.AtomicInteger(0)
                val waveStartedAt = System.currentTimeMillis()
                CoreManager.measureBatch(
                    flagged.map { it.candidate },
                    shouldStop = { !sessionAlive(gen) || networkWaiting || (fastAtStart != null && fastPasses.get() >= 1) },
                    deadlineMs = waveDeadlineMs,
                    deadlineFailsUnreported = false,
                    lane = "wave",
                ) { candidate, delay ->
                    val slot = currentPool.slotOf(candidate) ?: return@measureBatch
                    deliveredCount.incrementAndGet()
                    if (delay > 0) {
                        passedCount.incrementAndGet()
                        if (fastAtStart != null && delay <= fastAtStart) fastPasses.incrementAndGet()
                        currentPool.recordExternalPass(slot, delay)
                    } else {
                        currentPool.recordExternalFailure(slot)
                    }
                }
                val waveDurationMs = System.currentTimeMillis() - waveStartedAt
                LivingLog.log(
                    "POOL",
                    "wave complete",
                    mapOf(
                        "purpose" to "retarget",
                        "country" to code,
                        "sent" to flagged.size.toString(),
                        "measured" to deliveredCount.get().toString(),
                        "passed" to passedCount.get().toString(),
                        "failed" to (deliveredCount.get() - passedCount.get()).toString(),
                        "unmeasured" to (flagged.size - deliveredCount.get()).toString(),
                        "durationMs" to waveDurationMs.toString(),
                        "outcome" to when {
                            fastAtStart != null && fastPasses.get() >= 1 -> "quota"
                            deliveredCount.get() >= flagged.size -> "exhausted"
                            waveDurationMs >= waveDeadlineMs -> "deadline"
                            else -> "stopped"
                        },
                    ) + CoreManager.baselineFields(),
                )
                for (slot in flagged) {
                    if (!sessionAlive(gen)) return
                    if (slot.state == PoolManager.State.ASLEEP && slot.exitCountry.isEmpty()) {
                        currentPool.proveCountry(context, slot)
                    }
                }
                members = currentPool.countryMembers(code)
            }
        }
        // The fresh load either proved a member or it did not. A proven
        // member switches serving the same way a pool hit does (the
        // switch fires the active-changed callback, which re-proves the
        // exit through the rebuilt serving set).
        if (members.isNotEmpty()) {
            LivingLog.log(
                "POOL",
                "country retarget: fresh load proven",
                mapOf("country" to code, "found" to members.size.toString()),
            )
            if (currentPool.switchToCountry(code) != null) {
                narrate("Country switched to ${Countries.nameOf(code)}", StepKind.POOL, StepTone.GOOD)
                if (sessionAlive(gen)) ensureTopUp()
                return
            }
        }
        // Fallback: nothing proven for the country. The old exit keeps
        // serving; the top-up under the new targeting is the fallback's
        // engine (country-flagged candidates first, the priority queue
        // behind them), and the status keeps showing the actual exit.
        LivingLog.log(
            "POOL",
            "country retarget: no proven exit for the country, keeping the current exit, priority fallback",
            mapOf("country" to code, "actualExit" to exitCountry),
        )
        narrate("No ${Countries.nameOf(code)} exit found, keeping the current exit", StepKind.POOL, StepTone.WARN)
        if (sessionAlive(gen)) ensureTopUp()
    }

    // ------------------------------------------------- pool top-up, next exit

    private val topUpInFlight = AtomicBoolean(false)

    /**
     * The pool's standing resumption rule: while connected, counts below
     * the 5 awake / 20 asleep target resume background waves on their own,
     * under the current selection's targeting (Automatic fills from the
     * automatic priority pool; a selected country fills from that country,
     * its flagged candidates first), until the pool is full again. Death,
     * rotation, retarget and entry-event recovery all land here, and the
     * heartbeat's sweep re-checks as a backstop. Single-flight; the
     * connect-time fill runs the same loop directly with the flag held.
     */
    private fun ensureTopUp() {
        if (networkWaiting) return
        if (phase != Phase.CONNECTED || stopped) return
        val currentPool = pool ?: return
        if (currentPool.verifiedCount() >= PoolManager.AWAKE_TARGET + PoolManager.ASLEEP_TARGET) return
        if (!topUpInFlight.compareAndSet(false, true)) return
        val gen = sessionGen.get()
        Thread({
            try {
                narrate(
                    "Testing configs · ${currentPool.verifiedCount()} of " +
                        "${PoolManager.AWAKE_TARGET + PoolManager.ASLEEP_TARGET} verified",
                    StepKind.TEST,
                )
                if (sessionAlive(gen)) currentPool.topUp { !sessionAlive(gen) || networkWaiting }
                endTestingCaption()
            } finally {
                topUpInFlight.set(false)
            }
        }, "wayout-topup").start()
    }

    private val nextExitInFlight = AtomicBoolean(false)

    /**
     * The user's Next exit (the notification action and the main-screen
     * button): rotate the serving config inside the current awake set,
     * which already holds only configs proven for the selected country (or
     * the fallback pool under Automatic), so the country rule holds by
     * construction and the rotation never reaches outside it. The pool
     * performs the rotation under its lock and fires the usual callbacks:
     * serving is rebuilt without the rotated-out config and the new exit
     * is re-proven by the active-changed path, the same machinery a
     * takeover uses. One top-up then restores the pool under the standing
     * rule. A rotation already in progress makes further presses no-ops;
     * with fewer than two awake configs the press only kicks the top-up,
     * and the live exit is never disturbed either way. The heartbeat,
     * sweeps and rechecks keep running throughout.
     */
    fun nextExit() {
        if (networkWaiting) return
        if (phase != Phase.CONNECTED || stopped) return
        val currentPool = pool ?: return
        if (!nextExitInFlight.compareAndSet(false, true)) return
        val gen = sessionGen.get()
        Thread({
            try {
                if (!sessionAlive(gen)) return@Thread
                narrate("Switching to another exit", StepKind.CHAIN)
                val outcome = currentPool.rotateActive()
                if (outcome !is PoolManager.RotateOutcome.Rotated) {
                    endNarration("Switching to another exit")
                }
                if (sessionAlive(gen)) ensureTopUp()
            } finally {
                nextExitInFlight.set(false)
            }
        }, "wayout-next-exit").start()
    }

    // ---------------------------------------------------- outage waiting

    /**
     * The outage waiting state (the user's ruling after the 2026-12-09
     * total-outage session): when the phone's network is gone entirely,
     * the app goes quiet and waits instead of scanning into a dead
     * network. Tonight's log showed the gap: Aether rescanning for ten
     * minutes while the scheduler threw 39 beats and 14 sweeps at
     * nothing. Waiting is a modifier on the engine, NOT a new phase:
     * the phase keeps its one meaning, the TUN stays up, the panel
     * keeps the last proven exit, and no lane runs and no verdict is
     * produced while it lasts.
     *
     * Detection is the platform's own signal, confirmed: a
     * ConnectivityManager callback watches the physical networks (the
     * request excludes VPN networks, so our own TUN never counts as
     * the network being up). A loss must persist about 3 s and then
     * fail Diagnose's L0 direct check before waiting begins, so
     * callback flicker and VPN rebinds never trigger it. The watcher
     * is registered by prepare and unregistered by shutdown: alive
     * exactly while the engine is not OFF.
     */
    @Volatile
    private var networkWaiting = false

    /** True while the engine is in the outage waiting state. */
    val isNetworkWaiting: Boolean
        get() = networkWaiting

    @Volatile
    private var waitingSinceMs = 0L

    @Volatile
    private var netWatcher: ConnectivityManager.NetworkCallback? = null

    /** The physical networks currently up, per the watcher callback. */
    private val watcherNetworks = java.util.Collections.synchronizedSet(HashSet<Network>())

    private val waitConfirmInFlight = AtomicBoolean(false)

    private val resumeInFlight = AtomicBoolean(false)

    private fun registerNetWatcher(context: Context) {
        if (netWatcher != null) return
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                watcherNetworks.add(network)
                if (networkWaiting) resumeFromOutage()
            }

            override fun onLost(network: Network) {
                watcherNetworks.remove(network)
                if (watcherNetworks.isEmpty()) scheduleOutageConfirm()
            }
        }
        if (runCatching { manager.registerNetworkCallback(request, callback) }.isSuccess) {
            netWatcher = callback
        }
    }

    private fun unregisterNetWatcher() {
        val callback = netWatcher ?: return
        netWatcher = null
        val context = appContext ?: return
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { manager.unregisterNetworkCallback(callback) }
    }

    /** A lost network earns a waiting state only if it stays lost and L0 confirms there is no route at all. */
    private fun scheduleOutageConfirm() {
        if (networkWaiting || stopped) return
        if (phase == Phase.OFF || phase == Phase.FAILED) return
        if (!waitConfirmInFlight.compareAndSet(false, true)) return
        Thread({
            try {
                try {
                    Thread.sleep(OUTAGE_CONFIRM_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (stopped || networkWaiting) return@Thread
                if (watcherNetworks.isNotEmpty()) return@Thread
                if (phase == Phase.OFF || phase == Phase.FAILED) return@Thread
                // L0 is the honest check: the platform callback can
                // flicker, direct connects cannot pretend to fail.
                if (!Diagnose.networkDown()) return@Thread
                if (watcherNetworks.isNotEmpty()) return@Thread
                enterWaiting()
            } finally {
                waitConfirmInFlight.set(false)
            }
        }, "wayout-netwatch").start()
    }

    /**
     * Enters the waiting state: the entry event opens so any verdict
     * already in flight charges the outage, Aether stops instead of
     * rescanning into the void, and the narration settles. The lanes
     * stop through their own guards (the heartbeat idles, pool
     * shouldStop lambdas include the flag); nothing else is torn down.
     */
    private fun enterWaiting() {
        if (networkWaiting) return
        networkWaiting = true
        waitingSinceMs = System.currentTimeMillis()
        LivingLog.log("NET", "network wait started", mapOf("phase" to phase.name))
        pool?.let { if (!it.entryFrozen) it.openEntryEvent(0) }
        AetherSupervisor.stop()
        narrate("Network is down, waiting", StepKind.NET, StepTone.WARN)
    }

    /** Parks the calling engine thread until the network returns or the session ends. */
    private fun awaitNetwork(gen: Int): Boolean {
        while (networkWaiting && sessionAlive(gen)) {
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
                return false
            }
        }
        return sessionAlive(gen)
    }

    /**
     * The network is back: the resume runs on its own thread. While
     * connected, the entry restarts on the saved identity BEFORE the
     * flag clears, so the lanes wake to a live entry; then the
     * existing recovery machinery takes it: one entry check, the entry
     * event closes, the active config is re-verified once, and a failed
     * re-verification falls into the normal failover path. A connect
     * attempt parked in prepare needs only the flag cleared: its loop
     * restarts the connect from ENTRY itself.
     */
    private fun resumeFromOutage() {
        if (!resumeInFlight.compareAndSet(false, true)) return
        Thread({
            try {
                val gen = sessionGen.get()
                if (stopped) return@Thread
                if (phase == Phase.CONNECTED) {
                    val context = appContext ?: return@Thread
                    AetherSupervisor.start(context)
                }
                val waitedMs = if (waitingSinceMs > 0) System.currentTimeMillis() - waitingSinceMs else 0L
                networkWaiting = false
                waitingSinceMs = 0L
                LivingLog.log("NET", "network wait ended", mapOf("durationMs" to waitedMs.toString()))
                if (!sessionAlive(gen)) return@Thread
                val currentPool = pool
                if (phase == Phase.CONNECTED && currentPool != null) {
                    if (Diagnose.entryAnswers()) {
                        currentPool.onEntryRecovered()
                        narrate("Network back, entry recovered", StepKind.NET, StepTone.GOOD)
                        reverifyActiveOnce(currentPool, gen)
                        ensureTopUp()
                    } else {
                        if (!currentPool.entryFrozen) currentPool.openEntryEvent(0)
                        narrate("Entry problem, exits unharmed", StepKind.WARN)
                    }
                } else if (phase == Phase.ENTRY || phase == Phase.LIST ||
                    phase == Phase.TESTING || phase == Phase.PROVING
                ) {
                    narrate("Network back", StepKind.NET, StepTone.GOOD)
                }
            } finally {
                resumeInFlight.set(false)
            }
        }, "wayout-netwait-resume").start()
    }

    // -------------------------------------------------------------- prepare

    private enum class AttemptOutcome { OK, FAILED, PAUSED }

    /**
     * Runs the pre-TUN stages. Returns true when the serving core is up
     * on the First Light config. A connect attempt interrupted by a
     * total outage pauses into the waiting state and restarts from
     * ENTRY when the network returns (issue 1e): the attempt loop runs
     * the stages again from the top, with the session's counters and
     * history kept, because it is one connect, resumed.
     */
    fun prepare(context: Context): Boolean {
        stopped = false
        val gen = sessionGen.incrementAndGet()
        appContext = context.applicationContext
        LivingLog.init(context)
        loadSelection(context)
        // A new session starts its counters from zero (item 11).
        connectStartedAtMs = System.currentTimeMillis()
        exitIpsUsed.clear()
        failoverCount = 0
        lastFailoverGapMs = -1
        worstFailoverGapMs = -1
        sessionBaselineMinMs = -1
        sessionBaselineMaxMs = -1
        sessionListBytes = 0
        cleanFetchCountAtStart = Cleanness.fetchCount
        clearHistory()
        registerNetWatcher(context)
        while (true) {
            when (prepareAttempt(context, gen)) {
                AttemptOutcome.OK -> return true
                AttemptOutcome.FAILED -> return false
                AttemptOutcome.PAUSED -> {
                    // The serving core may already be up (an outage in
                    // PROVING); the restart from ENTRY rebuilds it.
                    CoreManager.stopServing()
                    if (!awaitNetwork(gen)) return false
                }
            }
        }
    }

    /** One run of the pre-TUN stages; PAUSED means an outage parked it and the caller restarts it from ENTRY. */
    private fun prepareAttempt(context: Context, gen: Int): AttemptOutcome {
        // Per-attempt state only: the session counters and the step
        // history live in prepare, so an outage restart from ENTRY
        // continues the same connect instead of faking a new one.
        connectFloor = 0
        connectedSinceMs = 0
        lastSessionSummaryMs = 0
        synchronized(beatStatsLock) {
            beatDelayWindow.clear()
            degradedBeatsInWindow = 0
        }
        counterTotalAtSummary = -1
        summaryWindowStartedAtMs = 0
        exitProven = false
        narration = null
        CoreManager.resetProbeStats()
        noteConnectFloor(5)
        setPhase(Phase.ENTRY, "Connecting entry")
        CoreManager.init(context)
        // The ENTRY narration follows Aether's own stages for as long as
        // the entry is the current phase; later phases re-anchor the
        // line, and the handler checks the phase before speaking.
        AetherSupervisor.stageListener = { stage ->
            if (phase == Phase.ENTRY) narrate(stage, StepKind.ENTRY)
        }
        if (!AetherSupervisor.start(context)) {
            if (!sessionAlive(gen)) return AttemptOutcome.FAILED
            // A start that died because the network is gone is not an
            // entry failure: the attempt parks and restarts from ENTRY
            // when the network returns. Waiting may already be entered
            // (the watcher's stop is what cancelled the start), or the
            // L0 check confirms the outage on the spot.
            if (networkWaiting) return AttemptOutcome.PAUSED
            if (Diagnose.networkDown()) {
                enterWaiting()
                return AttemptOutcome.PAUSED
            }
            setPhase(Phase.FAILED, "Entry down")
            return AttemptOutcome.FAILED
        }
        noteConnectFloor(30)
        LivingLog.log(
            "ENTRY",
            "entry ready",
            mapOf("totalMs" to (System.currentTimeMillis() - connectStartedAtMs).toString()),
        )
        if (!sessionAlive(gen)) return AttemptOutcome.FAILED
        if (networkWaiting) return AttemptOutcome.PAUSED
        setPhase(Phase.LIST, "Fetching list")
        val body = loadList(context)
        if (body == null) {
            if (networkWaiting && sessionAlive(gen)) return AttemptOutcome.PAUSED
            setPhase(Phase.FAILED, "No list")
            AetherSupervisor.stop()
            return AttemptOutcome.FAILED
        }
        narrate("Parsing list", StepKind.LIST)
        val parseStartedAt = System.currentTimeMillis()
        val candidates = ProxyLink.parseAll(body)
        LivingLog.log(
            "LIST",
            "candidates parsed",
            mapOf(
                "count" to candidates.size.toString(),
                "bytes" to body.length.toString(),
                "parseMs" to (System.currentTimeMillis() - parseStartedAt).toString(),
            ),
        )
        noteConnectFloor(45)
        if (candidates.isEmpty()) {
            setPhase(Phase.FAILED, "No configs")
            AetherSupervisor.stop()
            return AttemptOutcome.FAILED
        }
        if (!sessionAlive(gen)) return AttemptOutcome.FAILED
        setPhase(Phase.TESTING, "Testing configs")
        val rankedAll = PriorityRanker.rank(candidates)
        val selected = selectedCountryCode
        val ordered = if (selected != null) {
            val (flagged, rest) = rankedAll.partition {
                ProxyLink.countryCodeOf(it.name).equals(selected, ignoreCase = true)
            }
            LivingLog.log(
                "POOL",
                "country prefilter applied",
                mapOf("country" to selected, "flagged" to flagged.size.toString()),
            )
            flagged + rest
        } else {
            rankedAll
        }
        val newPool = PoolManager(ordered, selected, poolCallbacks)
        pool = newPool
        val first = newPool.fillUntilFirstLight { !sessionAlive(gen) || networkWaiting }
        if (first == null) {
            if (networkWaiting && sessionAlive(gen)) return AttemptOutcome.PAUSED
            if (sessionAlive(gen)) setPhase(Phase.FAILED, "No working config")
            AetherSupervisor.stop()
            return AttemptOutcome.FAILED
        }
        activeName = first.candidate.name
        pingMs = first.delayMs
        if (!CoreManager.startServing(newPool.awakeSet())) {
            setPhase(Phase.FAILED, "Core failed")
            AetherSupervisor.stop()
            return AttemptOutcome.FAILED
        }
        noteConnectFloor(85)
        setPhase(Phase.PROVING, "Proving exit")
        // Connected means proven: the proof attempts run here, inside
        // PROVING, with growing timeouts (20 s, 30 s, 45 s, then cycling
        // at 45 s), and CONNECTED is set only when a proof has actually
        // landed through applyExitProof. The service raises the TUN on
        // CONNECTED, so the TUN now comes up after the proof; the proof
        // path is the serving SOCKS and never needed the TUN (in the
        // working Germany session the proof landed before TUN start
        // too). The build before this one connected after a single 20 s
        // attempt regardless of outcome and left the user with a bare
        // "Connected" over an unproven exit: no IP, no score. A stop
        // during PROVING cancels the loop like every other stage,
        // through the session generation.
        val proofTimeouts = longArrayOf(20_000L, 30_000L, 45_000L)
        var proofAttempt = 0
        while (sessionAlive(gen) && !exitProven && !networkWaiting) {
            proofAttempt++
            val timeoutMs = proofTimeouts[minOf(proofAttempt - 1, proofTimeouts.lastIndex)]
            narrate(
                if (proofAttempt == 1) "Proving exit" else "Proving exit · attempt $proofAttempt",
                StepKind.PROOF,
            )
            if (proofAttempt > 1) {
                LivingLog.log(
                    "CHAIN",
                    "exit proof retry",
                    mapOf("attempt" to proofAttempt.toString(), "timeoutMs" to timeoutMs.toString()),
                )
            }
            val proof = CoreManager.fetchTrace(CoreManager.SOCKS_PORT, timeoutMs.toInt())
            if (proof != null && sessionAlive(gen)) applyExitProof(proof)
        }
        if (!exitProven) {
            // An outage parks the attempt (prepare restarts it from
            // ENTRY on return); a stop ends it outright.
            if (networkWaiting && sessionAlive(gen)) return AttemptOutcome.PAUSED
            return AttemptOutcome.FAILED
        }
        if (!sessionAlive(gen)) return AttemptOutcome.FAILED
        connectedSinceMs = System.currentTimeMillis()
        lastSessionSummaryMs = connectedSinceMs
        setPhase(Phase.CONNECTED, "Connected")
        return AttemptOutcome.OK
    }

    /** Called by the service once the TUN bridge is up: the background fill and the heartbeat. The exit is already proven by then (prepare's PROVING loop), so no proof work lives here anymore. */
    fun onTunUp(context: Context) {
        val currentPool = pool ?: return
        val gen = sessionGen.get()
        tunUpAtMs = System.currentTimeMillis()
        Thread({
            // The connect-time fill is the standing top-up's first run;
            // the flag is held across it so a trigger firing during the
            // fill cannot start a second wave loop over the same pool.
            topUpInFlight.set(true)
            try {
                if (currentPool.verifiedCount() < PoolManager.AWAKE_TARGET + PoolManager.ASLEEP_TARGET) {
                    narrate(
                        "Testing configs · ${currentPool.verifiedCount()} of " +
                            "${PoolManager.AWAKE_TARGET + PoolManager.ASLEEP_TARGET} verified",
                        StepKind.TEST,
                    )
                }
                currentPool.topUp { !sessionAlive(gen) || networkWaiting }
                endTestingCaption()
            } finally {
                topUpInFlight.set(false)
            }
            // Cache-first list upkeep (item 8a): a stale cache, or a pool
            // the cache could not fill to 25, earns one background refetch
            // through the tunnel. It never touches the live pool.
            if (sessionAlive(gen)) {
                val cacheAgeMs = if (cacheFetchedAtMs > 0) System.currentTimeMillis() - cacheFetchedAtMs else 0L
                if (cacheAgeMs > LIST_STALE_MS || currentPool.verifiedCount() < PoolManager.AWAKE_TARGET + PoolManager.ASLEEP_TARGET) {
                    maybeRefetchList("cache stale or pool thin after fill")
                }
            }
            // Prove the awake set's countries through their own chains, so a
            // later country selection can be served from the pool at once.
            for (slot in currentPool.awakeSlots()) {
                if (!sessionAlive(gen)) break
                if (slot.exitCountry.isEmpty()) currentPool.proveCountry(context, slot)
            }
            val selected = selectedCountryCode
            if (selected != null && sessionAlive(gen) && !exitCountry.equals(selected, ignoreCase = true)) {
                retargetCountry(context, currentPool, selected)
            }
        }, "wayout-fill").start()
        startHeartbeat(context, gen)
        startHeartbeatWatchdog(context, gen)
    }

    // ------------------------------------------------------------ heartbeat

    /**
     * The heartbeat (item 9, as corrected): the pulse everything else
     * hangs off, and the only periodic loop of the session. One beat every
     * 2 s while connected, always on, whether or not user traffic flows:
     * probing is how the app knows a config broke, so no beat is ever
     * skipped. Each beat does the local checks (Aether process alive, the
     * held-connection greeting, the TUN counter delta) and dispatches one
     * active-config measurement through the library, single-flight: a
     * measurement still in flight at the next beat means that beat records
     * no config result, and measurements never stack. Two consecutive
     * failed beats for the active config run the death path at once, so
     * worst case from an exit dying to failover starting is about 4 s.
     * Every 30th beat (60 s, the observatory's rhythm) carries the full
     * awake sweep, the due asleep rechecks and the deferred cleanness
     * fetch. All failures are attributed through the Diagnose ladder
     * (PoolManager's death paths and event discipline): a beat that fails
     * while the entry probe fails is charged to the entry event and
     * advances no death counter. Serving health inside the core stays the
     * observatory's and leastLoad balancer's job; the heartbeat owns the
     * test path only, and there is no serving-path death path and no
     * re-proof fetch on a health event (item 2).
     */
    private fun startHeartbeat(context: Context, gen: Int) {
        if (!heartbeatRunning.compareAndSet(false, true)) return
        val thread = Thread({ heartbeatLoop(context, gen) }, "wayout-heartbeat")
        heartbeatThread = thread
        thread.start()
    }

    private fun heartbeatLoop(context: Context, gen: Int) {
        var beat = 0
        var lastGreeting: Boolean? = null
        var lastCounterTotal = -1L
        var counterWasMoving: Boolean? = null
        try {
            while (sessionAlive(gen) && phase == Phase.CONNECTED) {
                val beatStart = System.currentTimeMillis()
                lastBeatAtMs = beatStart
                if (networkWaiting) {
                    // The outage waiting state: the heartbeat idles.
                    // No measurements, no verdicts, nothing thrown at a
                    // dead network; the watcher owns the resume.
                    try {
                        Thread.sleep(500)
                    } catch (e: InterruptedException) {
                        return
                    }
                    continue
                }
                beat++
                beatInProgress.set(true)
                try {
                    beatOnce(context, gen, beat, lastGreeting, lastCounterTotal, counterWasMoving)
                    // beatOnce returns the flip state it observed; read it back.
                    lastGreeting = lastBeatGreeting
                    lastCounterTotal = lastBeatCounterTotal
                    counterWasMoving = lastBeatCounterMoving
                } catch (e: Exception) {
                    LivingLog.log("APP", "heartbeat beat error", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
                } finally {
                    beatInProgress.set(false)
                }
                // The notification's speed poll rides this beat (its
                // only cadence): the service differences the serving
                // stats and re-posts only when its display key changed.
                fireStateListener()
                if (beat % SUMMARY_EVERY_BEATS == 0) {
                    val currentPool = pool
                    // The window's beat-delay shape and degraded count,
                    // aggregated from the beats themselves (item 11): the
                    // summary is the only per-beat record, never a firehose.
                    val windowDelays: List<Long>
                    val windowDegraded: Int
                    synchronized(beatStatsLock) {
                        windowDelays = ArrayList(beatDelayWindow)
                        windowDegraded = degradedBeatsInWindow
                        beatDelayWindow.clear()
                        degradedBeatsInWindow = 0
                    }
                    val fields = LinkedHashMap<String, String>()
                    fields.putAll(currentPool?.counts() ?: emptyMap())
                    fields["beat"] = beat.toString()
                    fields["active"] = activeName
                    fields["activeDelayMs"] = pingMs.toString()
                    fields["exit"] = exitIp
                    if (windowDelays.isNotEmpty()) {
                        fields["activeDelayMinMs"] = windowDelays.min().toString()
                        fields["activeDelayMedianMs"] = CoreManager.medianOf(windowDelays).toString()
                        fields["activeDelayMaxMs"] = windowDelays.max().toString()
                    }
                    fields["degradedBeats"] = windowDegraded.toString()
                    // TUN throughput over the window, as a rate rather
                    // than raw totals; skipped when the counters are
                    // unreadable (the Hev bridge).
                    val nowMs = System.currentTimeMillis()
                    val totalNow = lastBeatCounterTotal
                    if (totalNow >= 0 && counterTotalAtSummary >= 0 && summaryWindowStartedAtMs > 0) {
                        val windowMs = nowMs - summaryWindowStartedAtMs
                        if (windowMs > 0) {
                            fields["tunPacketsPerSec"] =
                                ((totalNow - counterTotalAtSummary) * 1000 / windowMs).toString()
                        }
                    }
                    if (totalNow >= 0) {
                        counterTotalAtSummary = totalNow
                        summaryWindowStartedAtMs = nowMs
                    }
                    LivingLog.log("APP", "heartbeat summary", fields)
                    noteBaselineRange()
                }
                if (System.currentTimeMillis() - lastSessionSummaryMs >= SESSION_SUMMARY_PERIOD_MS) {
                    lastSessionSummaryMs = System.currentTimeMillis()
                    logSessionSummary("periodic")
                }
                val elapsed = System.currentTimeMillis() - beatStart
                val rest = HEARTBEAT_PERIOD_MS - elapsed
                if (rest > 0) {
                    try {
                        Thread.sleep(rest)
                    } catch (e: InterruptedException) {
                        return
                    }
                }
            }
        } finally {
            heartbeatRunning.set(false)
        }
    }

    // The last beat's observations, carried between beats by the loop.
    @Volatile
    private var lastBeatGreeting: Boolean? = null

    @Volatile
    private var lastBeatCounterTotal = -1L

    @Volatile
    private var lastBeatCounterMoving: Boolean? = null

    private fun beatOnce(
        context: Context,
        gen: Int,
        beat: Int,
        prevGreeting: Boolean?,
        prevCounterTotal: Long,
        prevCounterMoving: Boolean?,
    ) {
        val currentPool = pool ?: return
        // (1) Entry liveness: process alive, plus the greeting on a held
        // connection. A dead process is restarted once, off this thread,
        // by the existing dead-process case in probeEntry.
        val alive = AetherSupervisor.isRunning()
        val greeting = alive && AetherSupervisor.probeGreeting(BEAT_GREETING_MS)
        lastBeatGreeting = greeting
        if (prevGreeting != null && prevGreeting != greeting) {
            LivingLog.log(
                "ENTRY",
                "entry greeting flipped",
                mapOf("greeting" to greeting.toString(), "processAlive" to alive.toString()),
            )
        }
        if (!alive && entryRestartInFlight.compareAndSet(false, true)) {
            Thread({
                try {
                    if (sessionAlive(gen)) probeEntry()
                } finally {
                    entryRestartInFlight.set(false)
                }
            }, "wayout-entry-restart").start()
        }
        if (!greeting) {
            // The entry does not answer: blame freezes here, probing does
            // not. Beats keep measuring; their failures charge this event.
            if (!currentPool.entryFrozen) {
                currentPool.openEntryEvent(0)
                LivingLog.log("NET", "heartbeat opened an entry event: the greeting does not answer")
                narrate("Entry problem, exits unharmed", StepKind.WARN)
            }
        } else if (currentPool.entryFrozen) {
            // Recovery is noticed promptly because probing never stopped:
            // one full entry check (greeting plus a real fetch through
            // Aether alone) on its own thread, so a slow fetch eats no
            // beats; then the event closes and the active config is
            // re-verified exactly once.
            if (entryVerifyInFlight.compareAndSet(false, true)) {
                Thread({
                    try {
                        if (sessionAlive(gen) && Diagnose.entryAnswers()) {
                            currentPool.onEntryRecovered()
                            narrate("Entry recovered", StepKind.NET, StepTone.GOOD)
                            reverifyActiveOnce(currentPool, gen)
                            // The event is closed: anything the freeze
                            // held below the pool's target resumes now.
                            ensureTopUp()
                        }
                    } finally {
                        entryVerifyInFlight.set(false)
                    }
                }, "wayout-entry-verify").start()
            }
        }
        // (2) TUN counters: read and record the delta. A flip between
        // moving and stalled is a change worth one log line; the total is
        // -1 when the counters are unreadable (the Hev bridge), and then
        // no stall verdict is recorded either way.
        val total = tunPacketTotal()
        lastBeatCounterTotal = total
        if (total >= 0 && prevCounterTotal >= 0) {
            val moving = total > prevCounterTotal
            lastBeatCounterMoving = moving
            if (prevCounterMoving != null && prevCounterMoving != moving) {
                LivingLog.log(
                    "TUN",
                    if (moving) "tun counters moving again" else "tun counters stalled",
                    mapOf("packets" to total.toString()),
                )
            }
        } else {
            lastBeatCounterMoving = prevCounterMoving
        }
        // (3) The active config, measured through the library,
        // single-flight: a slow network may hold a probe past a beat, and
        // that beat then records no result for the config.
        dispatchActiveMeasure(context, gen, currentPool)
        // (4) Every 30th beat: the 60 s sweep on its own thread, so a long
        // sweep never eats beats.
        if (beat % SWEEP_EVERY_BEATS == 0) {
            dispatchSweep(context, gen, currentPool)
        }
    }

    private fun dispatchActiveMeasure(context: Context, gen: Int, currentPool: PoolManager) {
        if (!activeMeasureInFlight.compareAndSet(false, true)) return
        Thread({
            try {
                val slot = currentPool.activeSlot() ?: return@Thread
                val delay = CoreManager.measureOne(slot.candidate, lane = "beat")
                if (!sessionAlive(gen)) return@Thread
                if (delay > 0) {
                    val degraded = currentPool.onActiveBeatPass(slot, delay)
                    pingMs = delay
                    synchronized(beatStatsLock) {
                        beatDelayWindow.add(delay)
                        if (degraded) degradedBeatsInWindow++
                    }
                    // A degraded beat is a pass, never a death step: it
                    // only asks for one early challenger sweep, which the
                    // normal takeover rule judges.
                    if (degraded) dispatchSweep(context, gen, currentPool)
                } else {
                    currentPool.onActiveBeatFailure { !sessionAlive(gen) || networkWaiting }
                }
            } finally {
                activeMeasureInFlight.set(false)
            }
        }, "wayout-beat-measure").start()
    }

    /** The 60 s work: due asleep rechecks on the ladder, the awake sweep, and the deferred cleanness fetch. */
    private fun dispatchSweep(context: Context, gen: Int, currentPool: PoolManager) {
        if (!sweepInFlight.compareAndSet(false, true)) return
        Thread({
            try {
                if (!sessionAlive(gen)) return@Thread
                currentPool.runRechecks { !sessionAlive(gen) || networkWaiting }
                if (!sessionAlive(gen)) return@Thread
                val active = currentPool.activeSlot()
                val others = currentPool.awakeSlots().filter { it !== active }
                if (others.isNotEmpty()) {
                    CoreManager.measureBatch(
                        others.map { it.candidate },
                        shouldStop = { !sessionAlive(gen) || networkWaiting },
                        lane = "sweep",
                    ) { candidate, delay ->
                        val slot = currentPool.slotOf(candidate) ?: return@measureBatch
                        currentPool.onAwakeSweepResult(slot, delay) { !sessionAlive(gen) || networkWaiting }
                    }
                }
                if (sessionAlive(gen)) scorePendingClean()
                // Backstop for the standing pool target: deaths and
                // recheck expiries call their own triggers, and this
                // once-a-sweep check catches anything they missed, so
                // the pool cannot sit below 5 awake / 20 asleep while
                // connected without waves resuming on their own.
                if (sessionAlive(gen)) ensureTopUp()
            } finally {
                sweepInFlight.set(false)
            }
        }, "wayout-sweep").start()
    }

    /**
     * The heartbeat supervises itself: if its thread died, or no beat has
     * started for 20 s while no beat is in progress (a badly overrun
     * loop), the watchdog restarts the loop and logs the restart. It is
     * tied to the session generation like everything else, so nothing
     * beats after OFF.
     */
    private fun startHeartbeatWatchdog(context: Context, gen: Int) {
        Thread({
            while (sessionAlive(gen)) {
                try {
                    Thread.sleep(WATCHDOG_PERIOD_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!sessionAlive(gen) || phase != Phase.CONNECTED) continue
                if (networkWaiting) continue
                val thread = heartbeatThread
                val stale = System.currentTimeMillis() - lastBeatAtMs > WATCHDOG_STALE_MS
                if (thread == null || !thread.isAlive || (stale && !beatInProgress.get())) {
                    LivingLog.log(
                        "APP",
                        "heartbeat watchdog restarting the loop",
                        mapOf(
                            "threadAlive" to (thread?.isAlive ?: false).toString(),
                            "stale" to stale.toString(),
                        ),
                    )
                    if (stale && thread != null && thread.isAlive) thread.interrupt()
                    heartbeatRunning.set(false)
                    startHeartbeat(context, gen)
                }
            }
        }, "wayout-heartbeat-watchdog").start()
    }

    /** One re-verification of the active config (network change, entry recovery): a single measurement, never a rescan. */
    private fun reverifyActiveOnce(currentPool: PoolManager, gen: Int) {
        val active = currentPool.activeSlot() ?: return
        val delay = CoreManager.measureOne(active.candidate, lane = "reverify")
        if (!sessionAlive(gen)) return
        if (delay > 0) {
            pingMs = delay
            LivingLog.log("NET", "active config re-verified", mapOf("name" to active.candidate.name, "delayMs" to delay.toString()))
        } else {
            LivingLog.log("NET", "active config failed re-verification", mapOf("name" to active.candidate.name))
            currentPool.onActiveFailure { !sessionAlive(gen) || networkWaiting }
        }
    }

    /**
     * The entry probe the pool's fault discipline asks for: the Diagnose
     * ladder's L1 (the greeting on a held connection, plus a real payload,
     * a trace fetch, through the entry alone). A dead Aether process is
     * restarted once: the only app-level Aether restart there is.
     */
    fun probeEntry(): Boolean {
        val ok = Diagnose.entryAnswers()
        LivingLog.log("ENTRY", "entry probe", mapOf("answers" to ok.toString()))
        if (ok) return true
        val context = appContext ?: return false
        if (!AetherSupervisor.isRunning()) {
            LivingLog.log("ENTRY", "aether process is dead, restarting it")
            if (AetherSupervisor.start(context)) {
                return Diagnose.entryAnswers()
            }
        }
        return false
    }

    /** Network change while connected (plan M5): entry re-probe and one re-verification of the active config. Never a rescan. */
    fun onNetworkChanged() {
        if (networkWaiting) return
        if (phase != Phase.CONNECTED || stopped) return
        val now = System.currentTimeMillis()
        // Our own VPN establishment fires a burst of default-network
        // callbacks in its first seconds; those are not network changes,
        // and answering them crowds the fresh tunnel with re-verification
        // traffic. The window is ignored entirely.
        if (tunUpAtMs > 0 && now - tunUpAtMs < ESTABLISHMENT_GUARD_MS) {
            LivingLog.log("NET", "network callback inside the establishment window, ignored")
            return
        }
        if (now - lastNetworkChangeMs < NETWORK_CHANGE_GUARD_MS) return
        // One recovery at a time: a burst while one is already running is
        // the same change still settling.
        if (!netRecovery.compareAndSet(false, true)) return
        lastNetworkChangeMs = now
        val gen = sessionGen.get()
        val currentPool = pool ?: run {
            netRecovery.set(false)
            return
        }
        LivingLog.log("NET", "network changed, short recovery path")
        Thread({
            try {
                if (!sessionAlive(gen)) return@Thread
                val greeting = AetherSupervisor.probeGreeting(10_000)
                LivingLog.log("NET", "entry re-probe after network change", mapOf("greeting" to greeting.toString()))
                if (!sessionAlive(gen)) return@Thread
                if (!greeting && !probeEntry()) {
                    LivingLog.log("NET", "entry did not answer after network change, verdicts frozen")
                    narrate("Entry problem, exits unharmed", StepKind.WARN)
                    return@Thread
                }
                reverifyActiveOnce(currentPool, gen)
            } finally {
                netRecovery.set(false)
            }
        }, "wayout-netchange").start()
    }

    /**
     * One APP session summary line (item 11): at disconnect and every 10
     * minutes while connected. Every number is a real counter kept in
     * memory as the events happened: probe counts by lane from
     * CoreManager's measurement point, failover gaps from the death
     * stamps and their proofs, the baseline range sampled from the live
     * baseline, list bytes actually fetched from the network, cleanness
     * fetches actually performed. Nothing is reconstructed or estimated.
     */
    private fun logSessionSummary(reason: String) {
        if (connectedSinceMs <= 0) return
        noteBaselineRange()
        val fields = LinkedHashMap<String, String>()
        fields["reason"] = reason
        fields["connectedMs"] = (System.currentTimeMillis() - connectedSinceMs).toString()
        fields["exitsUsed"] = exitIpsUsed.size.toString()
        fields["failovers"] = failoverCount.toString()
        fields["lastGapMs"] = lastFailoverGapMs.toString()
        fields["worstGapMs"] = worstFailoverGapMs.toString()
        fields["baselineMinMs"] = sessionBaselineMinMs.toString()
        fields["baselineMaxMs"] = sessionBaselineMaxMs.toString()
        val stats = CoreManager.probeStats()
        fields["probes"] = (stats["total"] ?: 0).toString()
        for ((lane, count) in stats) {
            if (lane != "total") fields["probes_$lane"] = count.toString()
        }
        fields["listBytes"] = sessionListBytes.toString()
        fields["cleanFetches"] = (Cleanness.fetchCount - cleanFetchCountAtStart).toString()
        LivingLog.log("APP", "session summary", fields)
    }

    // ------------------------------------------------------------ exit proof

    private fun applyExitProof(proof: CoreManager.ExitProof) {
        val ipChanged = proof.ip != exitIp
        exitProven = true
        exitIp = proof.ip
        exitCountry = proof.country
        LivingLog.log(
            "CHAIN",
            "exit proven through serving socks",
            mapOf("ip" to proof.ip, "loc" to proof.country, "warp" to proof.warp),
        )
        exitIpsUsed.add(proof.ip)
        // The failover gap closes here: this proof is the first evidence
        // that the replacement exit is actually serving. One CHAIN line
        // carries the headline number, death-to-serving in ms.
        val deathStamp = pool?.consumeActiveDeathStamp() ?: 0
        if (deathStamp > 0) {
            val gapMs = System.currentTimeMillis() - deathStamp
            failoverCount++
            lastFailoverGapMs = gapMs
            if (gapMs > worstFailoverGapMs) worstFailoverGapMs = gapMs
            LivingLog.log(
                "CHAIN",
                "failover complete, replacement exit serving",
                mapOf(
                    "gapMs" to gapMs.toString(),
                    "ip" to proof.ip,
                    "failovers" to failoverCount.toString(),
                    "worstGapMs" to worstFailoverGapMs.toString(),
                ),
            )
        }
        // The failover's closing caption, and the same for any later
        // switch (rotation, takeover, retarget) whose proof just landed:
        // a new exit is actually serving now. During the initial PROVING
        // the phase transition to CONNECTED re-anchors the line instead.
        if (deathStamp > 0 || (ipChanged && phase == Phase.CONNECTED)) {
            narrate("New exit active", StepKind.CHAIN, StepTone.GOOD)
        }
        if (proof.warp == "on") {
            LivingLog.log("CHAIN", "warning: trace reports warp on, traffic may not be leaving through the config")
        }
        if (proof.ip != scoredForIp) {
            // The displayed score belongs to another exit (or to
            // none): it never carries over. Keyed off the score's own
            // IP, not exitIp, for the reason scoredForIp documents.
            invalidateScore(proof)
        } else if (exitRisk == null) {
            pendingCleanProof = proof
        }
        // The cleanness fetch waits for a settled tunnel (the heartbeat's
        // first 60 s sweep) instead of joining the post-connect burst,
        // unless the tunnel has long settled already.
        if (tunnelSettled()) scorePendingClean()
    }

    private fun tunnelSettled(): Boolean =
        tunUpAtMs > 0 && System.currentTimeMillis() - tunUpAtMs >= TUNNEL_SETTLE_MS

    /** True on a metered network (ConnectivityManager): the luxuries defer there (item 8c). */
    private fun isMetered(): Boolean {
        val context = appContext ?: return false
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return runCatching { manager.isActiveNetworkMetered }.getOrDefault(false)
    }

    /**
     * Runs the deferred cleanness fetch for the current exit, if one is
     * pending. Called by the heartbeat's 60 s sweep and by proofs landing
     * late. Two gates, both keeping the pending proof in place: the tunnel
     * must have settled (item 2's anti-crowding window), and on a metered
     * network the fetch waits for an unmetered one or the user's Check
     * now, which is never gated (item 8c).
     */
    private fun scorePendingClean() {
        val proof = pendingCleanProof ?: return
        val context = appContext ?: return
        if (stopped || proof.ip != exitIp) return
        if (!tunnelSettled()) return
        if (isMetered()) {
            if (cleanMeteredLoggedFor != proof.ip) {
                cleanMeteredLoggedFor = proof.ip
                LivingLog.log("CLEAN", "cleanness fetch deferred on a metered network", mapOf("ip" to proof.ip))
            }
            return
        }
        pendingCleanProof = null
        val gen = sessionGen.get()
        Thread({
            if (sessionAlive(gen)) scoreExit(context, proof)
        }, "wayout-clean").start()
    }

    /**
     * The detail sheet's Check now (Bettbox's force-refresh): an on-demand
     * cleanness fetch for the current exit through the chain, cache
     * bypassed, whenever the user asks, settled tunnel or not.
     */
    fun checkCleannessNow() {
        if (phase != Phase.CONNECTED || stopped) return
        val context = appContext ?: return
        val ip = exitIp
        if (ip.isEmpty()) return
        pendingCleanProof = null
        val gen = sessionGen.get()
        Thread({
            narrate("Checking exit cleanness", StepKind.CLEAN)
            val result = Cleanness.resultFor(context, ip, CoreManager.SOCKS_PORT, force = true)
            if (result == null) {
                LivingLog.log("CLEAN", "on-demand check failed, exit stays unscored", mapOf("ip" to ip))
                endNarration("Checking exit cleanness")
                return@Thread
            }
            if (sessionAlive(gen) && ip == exitIp) applyCleanResult(result, ip, exitCountry)
        }, "wayout-clean-now").start()
    }

    /** Bettbox cleanness for the proven exit, plus the D6 country agreement between the trace and the cleanness page. */
    private fun scoreExit(context: Context, proof: CoreManager.ExitProof) {
        narrate("Checking exit cleanness", StepKind.CLEAN)
        val result = Cleanness.resultFor(context, proof.ip, CoreManager.SOCKS_PORT) ?: run {
            LivingLog.log("CLEAN", "exit unscored, will retry later", mapOf("ip" to proof.ip))
            if (proof.ip == exitIp) pendingCleanProof = proof
            endNarration("Checking exit cleanness")
            return
        }
        applyCleanResult(result, proof.ip, proof.country)
    }

    /**
     * The one invalidation funnel for the displayed score: the panel
     * goes back to unscored at once (never the previous exit's number)
     * and scoring re-pends for the new exit when its proof is known.
     */
    private fun invalidateScore(newProof: CoreManager.ExitProof?) {
        val oldIp = scoredForIp
        cleanPercent = -1
        cleanLevel = ""
        exitRisk = null
        scoredForIp = ""
        if (newProof != null) pendingCleanProof = newProof
        if (oldIp.isNotEmpty() && oldIp != newProof?.ip) {
            LivingLog.log(
                "CLEAN",
                "score invalidated by exit change",
                mapOf("oldIp" to oldIp, "newIp" to (newProof?.ip ?: exitIp)),
            )
        }
    }

    private fun applyCleanResult(result: Cleanness.Result, ip: String, traceCountry: String) {
        cleanPercent = result.percent
        cleanLevel = result.level.name
        exitRisk = result
        scoredForIp = ip
        narrate(
            "Exit scored: " + when (result.level) {
                Cleanness.Level.LOW -> "low risk"
                Cleanness.Level.MEDIUM -> "medium risk"
                Cleanness.Level.HIGH -> "high risk"
                Cleanness.Level.VERY_HIGH -> "very high risk"
            },
            StepKind.CLEAN, StepTone.GOOD,
        )
        val agree = result.countryCode != null && result.countryCode.equals(traceCountry, ignoreCase = true)
        LivingLog.log(
            "CLEAN",
            "exit scored",
            mapOf(
                "ip" to ip,
                "fraudScore" to result.fraudScore.toString(),
                "level" to result.level.name,
                "percent" to result.percent.toString(),
                "cleanCountry" to (result.countryCode ?: "none"),
                "traceCountry" to traceCountry,
                "agree" to agree.toString(),
                "homeBroadband" to result.homeBroadband.toString(),
            ),
        )
        val currentPool = pool ?: return
        val active = currentPool.activeSlot() ?: return
        currentPool.setFraudScore(active, result.fraudScore)
        synchronized(active) {
            active.exitIp = ip
            if (agree) active.exitCountry = traceCountry
        }
    }

    /** Re-runs the serving trace after a pool change and refreshes the displayed exit and its score. */
    fun refreshExitProof(reason: String) {
        if (!proving.compareAndSet(false, true)) {
            // Not dropped: a queued request runs when the in-flight
            // re-proof ends (see its finally), so a switch that lands
            // during another re-proof still gets its proof, and with
            // it the score invalidation that keys off the proof.
            reproofPending = true
            return
        }
        val gen = sessionGen.get()
        Thread({
            try {
                if (!sessionAlive(gen)) return@Thread
                LivingLog.log("CHAIN", "exit re-proof", mapOf("reason" to reason))
                val proof = CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 20_000)
                if (!sessionAlive(gen)) return@Thread
                // A failed re-proof never clears the proven exit: the
                // fields below are written only on a landed proof. It
                // only ends the switching caption that was waiting on it,
                // since no switch actually happened.
                proof?.let { applyExitProof(it) }
                    ?: run {
                        LivingLog.log("CHAIN", "exit re-proof failed", mapOf("reason" to reason))
                        endNarration(
                            "Exit stopped answering, switching",
                            "Exit route blocked, switching",
                            "Switching to another exit",
                        )
                    }
            } finally {
                proving.set(false)
                if (reproofPending) {
                    reproofPending = false
                    if (sessionAlive(gen)) refreshExitProof("queued re-proof")
                }
            }
        }, "wayout-reproof").start()
    }

    // ------------------------------------------------------------- callbacks

    private val poolCallbacks = object : PoolManager.Callbacks {
        override fun onFirstLight(slot: PoolManager.Slot) {
            activeName = slot.candidate.name
            pingMs = slot.delayMs
            LivingLog.log("POOL", "first light", mapOf("name" to slot.candidate.name, "delayMs" to slot.delayMs.toString()))
            if (connectStartedAtMs > 0) {
                LivingLog.log(
                    "CHAIN",
                    "time to first light",
                    mapOf(
                        "firstLightMs" to (System.currentTimeMillis() - connectStartedAtMs).toString(),
                        "name" to slot.candidate.name,
                    ),
                )
            }
        }

        override fun onAwakeSetChanged() {
            val currentPool = pool ?: return
            if (phase != Phase.CONNECTED && phase != Phase.PROVING) return
            CoreManager.startServing(currentPool.awakeSet())
        }

        override fun onActiveChanged(slot: PoolManager.Slot?) {
            if (slot == null) {
                activeName = ""
                return
            }
            activeName = slot.candidate.name
            pingMs = slot.delayMs
            if (slot.exitIp.isNotEmpty()) {
                exitIp = slot.exitIp
                exitCountry = slot.exitCountry
                if (slot.exitIp != scoredForIp) {
                    // The slot's own-chain proof already knows the new
                    // exit: the old exit's score dies here, at once,
                    // and scoring pends from the slot's proof (warp
                    // unmeasured on this path, hence empty), so the
                    // sweep fetches the new exit's score even if the
                    // serving re-proof below is queued or fails. The
                    // pending gate (proof.ip == exitIp) holds because
                    // exitIp was just copied from the same slot.
                    invalidateScore(CoreManager.ExitProof(slot.exitIp, slot.exitCountry, ""))
                }
            }
            if (phase == Phase.CONNECTED) refreshExitProof("active changed")
        }

        override fun probeEntry(): Boolean = this@Engine.probeEntry()

        override fun diagnose(candidate: ProxyCandidate?): Diagnose.Verdict {
            val verdict = Diagnose.diagnose(candidate)
            // The session-level verdicts speak on the status line in
            // plain words; per-config verdicts (chain, exit) steer the
            // pool silently, as before.
            when (verdict.layer) {
                Diagnose.Layer.NETWORK_DOWN -> narrate("Network is down, waiting", StepKind.NET, StepTone.WARN)
                Diagnose.Layer.ENTRY_DOWN -> narrate("Entry problem, exits unharmed", StepKind.WARN)
                else -> {}
            }
            return verdict
        }

        override fun onBelowTarget() {
            ensureTopUp()
        }

        override fun onEvent(text: String, kind: StepKind, tone: StepTone) = narrate(text, kind, tone)
    }

    // ------------------------------------------------------------------ tun

    /** Zeptun's own counters, ZedSecure's indices and carrying verdict, read at the proof moment the plan fixes. */
    fun zeptunCarrying(): Boolean {
        val rx = counter(0)
        val tx = counter(2)
        val opened = counter(15)
        val failed = counter(19)
        LivingLog.log(
            "TUN",
            "zeptun counters",
            mapOf("rx" to rx.toString(), "tx" to tx.toString(), "tcpOpened" to opened.toString(), "tcpFailed" to failed.toString()),
        )
        if (rx <= 0) return true
        if (tx > 0) return true
        return opened > 0 && failed < opened
    }

    fun zeptunStatsLine(): String =
        "rx=${counter(0)} tx=${counter(2)} tcp=${counter(15)} failed=${counter(19)}"

    /**
     * Total TUN packets (Zeptun's rx + tx counters), for the heartbeat's
     * per-beat delta. -1 when either counter is unreadable, which is the
     * Hev bridge's normal state: no stall verdict is taken from it there.
     */
    fun tunPacketTotal(): Long {
        val rx = counter(0)
        val tx = counter(2)
        return if (rx < 0 || tx < 0) -1L else rx + tx
    }

    private fun counter(index: Int): Long = runCatching { Zeptun.nativeCounter(index) }.getOrDefault(-1L)

    // -------------------------------------------------------------- shutdown

    fun shutdown() {
        // The session's closing summary is written before anything is
        // torn down, while its counters are still the session's own.
        if (connectedSinceMs > 0) logSessionSummary("disconnect")
        // Advancing the generation first silences every thread of this
        // session (heartbeat, rechecks, proofs, scoring) before anything is
        // torn down, so nothing of the session logs or acts after OFF.
        sessionGen.incrementAndGet()
        stopped = true
        // The outage watcher lives exactly while the engine is not
        // OFF: a user Stop during waiting cancels it with everything
        // else, and the waiting flag resets so no stale wait survives.
        unregisterNetWatcher()
        networkWaiting = false
        waitingSinceMs = 0L
        watcherNetworks.clear()
        AetherSupervisor.stageListener = null
        runCatching { Zeptun.nativeStop() }
        runCatching { HevBridge.stop() }
        CoreManager.stopServing()
        AetherSupervisor.stop()
        pool = null
        activeName = ""
        exitIp = ""
        exitCountry = ""
        pingMs = -1
        connectFloor = 0
        cleanPercent = -1
        cleanLevel = ""
        exitRisk = null
        scoredForIp = ""
        reproofPending = false
        pendingCleanProof = null
        tunUpAtMs = 0L
        netRecovery.set(false)
        exitProven = false
        // The heartbeat and watchdog threads see the advanced generation
        // and stop; the flags reset so a later session starts clean.
        heartbeatThread = null
        lastBeatAtMs = 0L
        activeMeasureInFlight.set(false)
        sweepInFlight.set(false)
        entryRestartInFlight.set(false)
        entryVerifyInFlight.set(false)
        listRefetchInFlight.set(false)
        topUpInFlight.set(false)
        nextExitInFlight.set(false)
        retargetInFlight.set(false)
        cacheFetchedAtMs = 0L
        cleanMeteredLoggedFor = null
        connectedSinceMs = 0
        connectStartedAtMs = 0
        exitIpsUsed.clear()
        setPhase(Phase.OFF, "Off")
    }

    // ------------------------------------------------------------------ list

    /**
     * Cache-first list loading (item 8a): a usable on-device cache is
     * parsed and fills the pool immediately, at any age, so a warm connect
     * fetches zero list bytes. Only a missing or unreadable cache pays for
     * a network fetch on the connect path; freshness is the background
     * refetch's job, never First Light's.
     */
    private fun loadList(context: Context): String? {
        val cache = File(context.filesDir, "mixed_cache.txt")
        if (cache.exists()) {
            val text = runCatching { cache.readText() }.getOrDefault("")
            if (text.contains("://")) {
                cacheFetchedAtMs = cache.lastModified()
                val ageH = (System.currentTimeMillis() - cacheFetchedAtMs) / 3_600_000L
                LivingLog.log(
                    "LIST",
                    "list from cache, cache-first",
                    mapOf("bytes" to text.length.toString(), "ageH" to ageH.toString()),
                )
                narrate("Reading cached list", StepKind.LIST)
                return text
            }
            LivingLog.log("LIST", "on-device cache unusable, fetching")
        }
        val body = fetchListBody(context) ?: run {
            LivingLog.log("LIST", "no list available from any route")
            return null
        }
        storeCache(context, body)
        cacheFetchedAtMs = System.currentTimeMillis()
        return body
    }

    /** The list body from the network: through the MASQUE tunnel first, direct behind it. No cache logic here. */
    private fun fetchListBody(context: Context): String? {
        try {
            val response = SocksHttp.get(
                AetherSupervisor.PORT,
                "raw.githubusercontent.com",
                "/justVisiting992/xray-Config-Collector/main/mixed_iran.txt",
                45_000,
            )
            if (response.status == 200 && response.body.contains("://")) {
                sessionListBytes += response.body.length
                LivingLog.log("LIST", "list fetched through tunnel", mapOf("bytes" to response.body.length.toString()))
                return response.body
            }
            LivingLog.log("LIST", "tunnel fetch unusable", mapOf("status" to response.status.toString()))
        } catch (e: Exception) {
            LivingLog.log("LIST", "tunnel fetch failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
        try {
            val text = URL("https://raw.githubusercontent.com/justVisiting992/xray-Config-Collector/main/mixed_iran.txt").readText()
            if (text.contains("://")) {
                sessionListBytes += text.length
                LivingLog.log("LIST", "list fetched direct", mapOf("bytes" to text.length.toString()))
                return text
            }
        } catch (e: Exception) {
            LivingLog.log("LIST", "direct fetch failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
        return null
    }

    /** Atomic cache replacement: write the temp file, then rename it over the cache, so a killed write never truncates the list. */
    private fun storeCache(context: Context, text: String) {
        val cache = File(context.filesDir, "mixed_cache.txt")
        val tmp = File(context.filesDir, "mixed_cache.txt.tmp")
        runCatching {
            tmp.writeText(text)
            if (!tmp.renameTo(cache)) {
                cache.writeText(text)
                tmp.delete()
            }
        }
    }

    /**
     * One background list refetch (item 8a), guarded single-flight and
     * deferred on metered networks (item 8c). It replaces the cache
     * atomically, re-parses and re-ranks, and adds only NEW candidates to
     * the pool for the next refill; the live pool is never disturbed.
     * onDone runs afterwards when the session is still alive (the country
     * retarget retry).
     */
    private fun maybeRefetchList(reason: String, onDone: (() -> Unit)? = null) {
        val context = appContext ?: return
        if (isMetered()) {
            LivingLog.log("LIST", "background list refetch deferred on a metered network", mapOf("reason" to reason))
            return
        }
        if (!listRefetchInFlight.compareAndSet(false, true)) return
        val gen = sessionGen.get()
        Thread({
            try {
                val body = fetchListBody(context) ?: run {
                    LivingLog.log("LIST", "background list refetch failed", mapOf("reason" to reason))
                    return@Thread
                }
                storeCache(context, body)
                cacheFetchedAtMs = System.currentTimeMillis()
                val parseStartedAt = System.currentTimeMillis()
                val parsed = ProxyLink.parseAll(body)
                val parseMs = System.currentTimeMillis() - parseStartedAt
                val candidates = PriorityRanker.rank(parsed)
                val added = pool?.addCandidates(candidates) ?: 0
                LivingLog.log(
                    "LIST",
                    "background list refetch done",
                    mapOf(
                        "reason" to reason,
                        "bytes" to body.length.toString(),
                        "candidates" to candidates.size.toString(),
                        "parseMs" to parseMs.toString(),
                        "added" to added.toString(),
                    ),
                )
                if (onDone != null && sessionAlive(gen)) onDone.invoke()
            } finally {
                listRefetchInFlight.set(false)
            }
        }, "wayout-list-refetch").start()
    }

    private const val PREFS = "wayout_prefs"
    private const val KEY_COUNTRY = "country"
    private const val TUNNEL_SETTLE_MS = 60_000L
    private const val NETWORK_CHANGE_GUARD_MS = 10_000L
    private const val ESTABLISHMENT_GUARD_MS = 10_000L
    private const val LIST_STALE_MS = 24L * 60 * 60 * 1000
    private const val HEARTBEAT_PERIOD_MS = 2_000L
    private const val BEAT_GREETING_MS = 2_500L
    private const val SWEEP_EVERY_BEATS = 30
    private const val SUMMARY_EVERY_BEATS = 20
    private const val WATCHDOG_PERIOD_MS = 5_000L
    private const val WATCHDOG_STALE_MS = 20_000L
    private const val SESSION_SUMMARY_PERIOD_MS = 600_000L

    /** How long a lost network must stay lost before the outage waiting state engages. */
    private const val OUTAGE_CONFIRM_MS = 3_000L

    /** The narration history cap: the session's most recent steps. */
    private const val HISTORY_CAP = 120
}
