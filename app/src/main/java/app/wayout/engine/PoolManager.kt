package app.wayout.engine

import android.content.Context
import app.wayout.proxy.ProxyCandidate
import app.wayout.proxy.ProxyProtocol

/**
 * The config pool (plan D5): 5 awake and 20 asleep verified configs, then
 * testing stops. Lifecycle rules are Hiddify's auto-mode rules, not invented
 * ones: failure is a distinct value (65535 in ranking, never 0), a cached
 * result carries a +20000 penalty, death takes 2 consecutive failures with
 * one confirmation retest after 5 s, a dead or benched config rechecks on
 * the 10 min to 6 h ladder, and a challenger takes an awake slot only by
 * the stable-mode takeover rule (challenger + max(30 ms, 0.2 x incumbent)
 * must beat the incumbent: the switch threshold from Hiddify's urltest
 * source, tolerance 30 ms and ratio 0.2; threshold 0 against a cached
 * incumbent, 30 s minimum stay). The serving core carries the one
 * active outbound directly; this class owns lifecycle and test order.
 *
 * Fault discipline: a chain failure never demotes a config until the entry
 * has been probed, and 3 or more awake configs failing inside 15 s are
 * presumed to be the entry's fault: blame freezes (probing never does)
 * until the entry probe rules. First Light: the first verified config is
 * reported the moment it lands, while the fill continues behind the
 * connection.
 *
 * Speed discipline (the adaptive probe design): there is no fixed delay
 * cap anywhere. CoreManager keeps a rolling baseline (the median of the
 * last 32 successes); a wave stops early the moment its quota is filled
 * with results at or under twice the baseline, and candidates it never
 * reached are unmeasured, returned to the queue with no penalty of any
 * kind. Death comes only from real failures (the library's -1); a slow
 * answer is a pass that feeds ranking, history and the baseline.
 */
class PoolManager(
    private val ranked: List<ProxyCandidate>,
    targetCountry: String?,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        /** The first verified config exists; serving can start on it at once. */
        fun onFirstLight(slot: Slot)

        /** The awake set changed; the serving config must be rebuilt from it. */
        fun onAwakeSetChanged()

        /** The displayed active config changed (death, promotion, country retarget). */
        fun onActiveChanged(slot: Slot?)

        /** A real payload through the entry alone: true when the entry is healthy. */
        fun probeEntry(): Boolean

        /** The four-way fault ladder (Diagnose): which layer is broken, entry-only when the candidate is null. */
        fun diagnose(candidate: ProxyCandidate?): Diagnose.Verdict

        /** The pool dropped below its 5 awake / 20 asleep target while connected: resume the top-up. */
        fun onBelowTarget()

        /**
         * A user-visible pool event, worded for the status line (wave
         * progress, the pool reaching its target, the active exit dying,
         * a takeover, a reserve coming back). The engine narrates it
         * verbatim through its one status funnel. Texts carry no config
         * names or endpoints: configs are referred to by role only.
         */
        fun onEvent(text: String, kind: StepKind, tone: StepTone)
    }

    /**
     * The selection the pool's ordering and refills aim at, null for
     * Automatic. It starts as the connect-time selection and follows
     * every later country change (Engine.setCountry), so a connected
     * retarget re-aims the pool instead of leaving it ordered by the
     * country chosen at connect time. Read under the pool lock wherever
     * ordering is decided (poolOrder's call sites all hold it).
     */
    @Volatile
    private var targetCountry: String? = targetCountry

    /** Points the pool's ordering and refills at a (new) selection, from the next ordering decision on. */
    /**
     * The pinned exit's raw link, or null. While the pinned config is
     * serving, no automatic path moves serving away from it: heartbeat
     * failure, death handling, route benching and takeover all stop at
     * the pin. Only the user moves it (Next exit, unpin, country
     * change, disconnect), and those paths clear or bypass the pin in
     * the engine before they act.
     */
    @Volatile
    private var pinnedRaw: String? = null

    fun setPinned(raw: String?) {
        pinnedRaw = raw
    }

    private fun isPinned(slot: Slot): Boolean =
        pinnedRaw != null && slot.candidate.raw == pinnedRaw

    /**
     * The starred exits' raw links, for the Saved exits selection.
     * While targetCountry is the Saved code, only these candidates
     * are eligible: waves, refill promotion, recheck promotion and
     * rotation never reach outside the starred set.
     */
    @Volatile
    private var savedRaws: Set<String> = emptySet()

    fun setSavedRaws(raws: Set<String>) {
        savedRaws = raws
    }

    private fun eligible(slot: Slot): Boolean =
        targetCountry != SAVED_CODE || slot.candidate.raw in savedRaws

    fun setTargetCountry(code: String?) {
        synchronized(lock) {
            targetCountry = code
            // A country change restarts the data center walk: the
            // used set was walked under the old scope (and, in a
            // chosen country, under keys that ignore the city).
            usedDataCenters.clear()
        }
    }

    enum class State { QUEUED, AWAKE, ASLEEP, BENCHED, DEAD }

    class Slot(val candidate: ProxyCandidate) {
        var state: State = State.QUEUED
        var delayMs: Long = -1
        var cached: Boolean = false
        var consecutiveFailures: Int = 0
        var verdictAtMs: Long = 0
        var recheckRound: Int = 0
        var nextRecheckMs: Long = 0
        var exitIp: String = ""
        var exitCountry: String = ""
        var fraudScore: Int? = null

        /**
         * This config's own recent successful delays, newest last, for
         * the degraded-beat check: a heartbeat answer far above the
         * config's own median is a degraded beat (a pass that asks for a
         * challenger sweep), never a failure.
         */
        val recentDelays = ArrayDeque<Long>()

        /**
         * Hiddify's Rank: failed or untested is 65535, a cached result
         * carries +20000. The ranked value itself is the median of the
         * slot's own recent measurements once at least
         * [DEGRADED_MIN_SAMPLES] exist (the same history and minimum
         * the degraded-beat check already trusts), so ranking and
         * takeover judge a config's typical behavior across its last
         * [HISTORY_WINDOW] tests, not the single fastest fetch that
         * admitted it. Below that minimum the latest delay stands.
         */
        fun effectiveDelay(): Long {
            if (delayMs <= 0) return FAILED_DELAY
            val base = if (recentDelays.size >= DEGRADED_MIN_SAMPLES) {
                CoreManager.medianOf(recentDelays)
            } else {
                delayMs
            }
            return if (cached && base < CACHED_PENALTY) base + CACHED_PENALTY else base
        }
    }

    companion object {
        /** The Saved exits selection code, carried where a country code rides. */
        const val SAVED_CODE = "SAVED"
        const val AWAKE_TARGET = 5
        const val ASLEEP_TARGET = 20
        const val FAILED_DELAY = 65535L
        const val CACHED_PENALTY = 20000L
        const val TAKEOVER_TOLERANCE_MS = 30L
        const val TAKEOVER_RATIO = 0.2
        const val MIN_STAY_MS = 30_000L
        const val CONFIRM_RETEST_DELAY_MS = 5_000L
        const val CLUSTER_WINDOW_MS = 15_000L
        const val CLUSTER_THRESHOLD = 3
        const val ASLEEP_TTL_MS = 6L * 60 * 60 * 1000
        const val WAVE_SLACK = 8
        const val ENTRY_RECOVERY_POLL_MS = 5_000L

        // The background fill's manners (user ruling, 2026-12-10):
        // the moment the first verified config serves, the user is
        // online, and the remaining fill toward 25 rides beside his
        // traffic. It must not disturb it: small waves and a rest
        // between them, instead of the connect burst's full-size
        // back-to-back waves. The pool still reaches 25, over
        // minutes rather than seconds.
        const val GENTLE_WAVE_MAX = 6
        const val FIRST_LIGHT_WAVE_MAX = 12
        const val GENTLE_REST_MS = 5_000L

        /** Per-config delay history kept for the degraded-beat median. */
        const val HISTORY_WINDOW = 16

        /** A degraded verdict needs at least this many of the config's own samples, so a young config is never judged against noise. */
        const val DEGRADED_MIN_SAMPLES = 5

        /** A beat slower than this multiple of the config's own median is degraded: a pass, plus one early challenger sweep. */
        const val DEGRADED_MULTIPLIER = 4L

        /** Smart sweep bounds: one sweep never measures more than this many spares plus challengers. */
        const val SWEEP_AWAKE_MAX = 2
        const val SWEEP_CHALLENGER_MAX = 2
        const val SWEEP_QUEUED_MAX = 1
        const val SWEEP_RECHECK_MAX = 2

        /**
         * Traffic yielding: before every sweep measurement the sweep
         * waits in slices while user traffic flows, up to this total
         * yield per sweep. Traffic still heavy after that ends the
         * sweep early; the next rhythm retries. No probe delays a
         * user packet, and no sweep waits forever.
         */
        const val SWEEP_YIELD_SLICE_MS = 2_000L
        const val SWEEP_YIELD_BUDGET_MS = 30_000L

        /** Hiddify's keep-top recheck ladder, by consecutive fruitless rounds. */
        val RECHECK_LADDER_MS = longArrayOf(
            10 * 60_000L,
            30 * 60_000L,
            60 * 60_000L,
            2 * 60 * 60_000L,
            4 * 60 * 60_000L,
            6 * 60 * 60_000L,
        )
    }

    private val lock = Any()
    private val slots: MutableList<Slot> = ranked.map { Slot(it) }.toMutableList()
    private val queue: ArrayDeque<Slot> = ArrayDeque(slots)
    private var firstLight: Slot? = null
    private var active: Slot? = null

    /**
     * The head of the asleep set: the config a user rotation most
     * recently rotated out. It left the serving set alive, with its
     * verified state intact, and it is the first asleep config a later
     * promotion takes. The pointer is lazy: it counts only while the
     * slot is actually ASLEEP, and any other demotion or expiry of that
     * slot clears it.
     */
    private var asleepHead: Slot? = null

    /**
     * The data centers this connection has already served from, by
     * dataCenterKey: the walk memory behind user rotations. Guarded
     * by the pool lock. It starts empty with the pool (a pool lives
     * for one connection, so a disconnect resets it), clears on a
     * country change, and clears when a rotation completes the cycle
     * and opens a new one.
     */
    private val usedDataCenters = mutableSetOf<String>()

    private var lastTakeoverMs: Long = 0
    private var hy2Tested: Boolean = false

    @Volatile
    var entryFrozen: Boolean = false
        private set

    private val recentDeathTimes = ArrayDeque<Long>()

    /**
     * When the active config last died (or its route was benched) and was
     * replaced: the failover gap's opening stamp. The engine consumes it
     * when the replacement exit is proven serving and logs the gap.
     */
    @Volatile
    var lastActiveDeathMs: Long = 0
        private set

    /** Returns the failover stamp and clears it, so each death is paired with exactly one gap line. */
    fun consumeActiveDeathStamp(): Long {
        val stamp = lastActiveDeathMs
        lastActiveDeathMs = 0
        return stamp
    }

    /** Appends one successful delay to a slot's own history (call under lock). */
    private fun recordHistoryLocked(slot: Slot, delay: Long) {
        slot.recentDelays.addLast(delay)
        while (slot.recentDelays.size > HISTORY_WINDOW) slot.recentDelays.removeFirst()
    }

    // The open entry event's evidence, for the NET open/close log pair.
    private var entryEventOpenedAtMs: Long = 0
    private var entryEventCluster: Int = 0

    // The current fill wave's results, for the post-wave cluster ruling.
    private val waveFailed = ArrayList<Slot>()
    private var wavePassed: Int = 0

    fun slotOf(candidate: ProxyCandidate): Slot? = slots.firstOrNull { it.candidate === candidate || it.candidate.raw == candidate.raw }

    /**
     * Adds candidates from a background list refetch (item 8a): new links
     * join the queue tail as untested slots; live awake, asleep and active
     * slots are never touched, so a refetch cannot disturb the serving
     * pool. It only feeds the NEXT refill. Returns how many were new.
     */
    fun addCandidates(candidates: List<ProxyCandidate>): Int {
        var added = 0
        synchronized(lock) {
            val known = slots.mapTo(HashSet()) { it.candidate.raw }
            for (candidate in candidates) {
                if (known.add(candidate.raw)) {
                    val slot = Slot(candidate)
                    slots.add(slot)
                    queue.addLast(slot)
                    added++
                }
            }
        }
        if (added > 0) {
            LivingLog.log("POOL", "candidates added by background list refetch", mapOf("added" to added.toString()))
        }
        return added
    }

    fun awakeCount(): Int = synchronized(lock) { slots.count { it.state == State.AWAKE } }

    /** Untested candidates whose name flag matches a country, in test order: the retargeting pool for a country change. */
    fun queuedCountrySlots(code: String): List<Slot> = synchronized(lock) {
        slots.filter {
            it.state == State.QUEUED &&
                app.wayout.proxy.ProxyLink.countryCodeOf(it.candidate.name).equals(code, ignoreCase = true)
        }
    }

    /**
     * Records a pass measured outside the fill (a country or Saved
     * retarget wave). The cap law holds here too: a newcomer joins
     * asleep only under cap, or by displacing the worst asleep
     * spare (ineligible first, never active or pinned) when the
     * pool is full. Net growth past 25 never happens. With no
     * displaceable spare the pass is recorded as history only,
     * parked outside the recheck ladder like a quota-full wave pass.
     */
    fun recordExternalPass(slot: Slot, delay: Long) {
        synchronized(lock) {
            slot.delayMs = delay
            slot.cached = false
            slot.consecutiveFailures = 0
            slot.verdictAtMs = System.currentTimeMillis()
            recordHistoryLocked(slot, delay)
            if (slot.state == State.QUEUED || slot.state == State.DEAD || slot.state == State.BENCHED) {
                trimToCapLocked()
                when {
                    verifiedCountLocked() < poolCapLocked() -> {
                        queue.remove(slot)
                        slot.state = State.ASLEEP
                    }
                    else -> {
                        val victim = slots.filter {
                            it.state == State.ASLEEP && it !== active && !isPinned(it) && it !== slot
                        }.sortedWith(compareBy<Slot> { if (eligible(it)) 1 else 0 }.then(poolOrder))
                            .lastOrNull()
                        if (victim != null) {
                            evictLocked(victim)
                            queue.remove(slot)
                            slot.state = State.ASLEEP
                            LivingLog.log(
                                "POOL", "pool full, external pass displaced worst asleep spare",
                                countsLocked() + mapOf(
                                    "name" to slot.candidate.name,
                                    "displaced" to victim.candidate.name,
                                ),
                            )
                        } else {
                            slot.state = State.DEAD
                            slot.nextRecheckMs = Long.MAX_VALUE
                            LivingLog.log(
                                "POOL", "pool full and nothing displaceable, external pass parked",
                                countsLocked() + mapOf("name" to slot.candidate.name),
                            )
                        }
                    }
                }
            }
        }
        LivingLog.log("POOL", "country candidate verified", mapOf("name" to slot.candidate.name, "delayMs" to delay.toString()))
    }

    /** Records a failure measured outside the fill. */
    fun recordExternalFailure(slot: Slot) {
        synchronized(lock) {
            if (slot.state == State.QUEUED) {
                slot.state = State.DEAD
                slot.nextRecheckMs = System.currentTimeMillis() + RECHECK_LADDER_MS[0]
            }
        }
    }

    fun activeSlot(): Slot? = synchronized(lock) { active }

    fun verifiedCount(): Int = synchronized(lock) { slots.count { it.state == State.AWAKE || it.state == State.ASLEEP } }

    /**
     * The pool cap, a hard law: awake plus asleep never exceeds 25,
     * under every selection. Under Saved exits newcomers are
     * additionally restricted to the starred set by eligibility, as
     * before, so the starred pool is capped by both. Every
     * admission path (fill waves, external passes, recheck
     * resurrection, sweep queued challengers) enforces this; when
     * the pool is full a newcomer enters only by displacing an
     * incumbent, never by net growth.
     */
    private fun poolCapLocked(): Int = AWAKE_TARGET + ASLEEP_TARGET

    /** Evicts a verified slot back to the queue as cached history (call under lock). */
    private fun evictLocked(slot: Slot) {
        slot.state = State.QUEUED
        slot.cached = true
        slot.consecutiveFailures = 0
        if (slot === asleepHead) asleepHead = null
        queue.remove(slot)
        queue.addLast(slot)
    }

    /**
     * Safety net for the cap law: if any path ever left the pool
     * over cap, the worst asleep spares (ineligible first, never
     * the active or pinned config) return to the queue until the
     * pool is back at cap. Call under lock.
     */
    private fun trimToCapLocked() {
        while (verifiedCountLocked() > poolCapLocked()) {
            val victim = slots.filter {
                it.state == State.ASLEEP && it !== active && !isPinned(it)
            }.sortedWith(compareBy<Slot> { if (eligible(it)) 1 else 0 }.then(poolOrder)).lastOrNull()
                ?: break
            evictLocked(victim)
            LivingLog.log(
                "POOL", "pool over cap, worst asleep spare returned to queue",
                countsLocked() + mapOf("name" to victim.candidate.name),
            )
        }
    }

    private fun countsLocked(): Map<String, String> = mapOf(
        "awake" to slots.count { it.state == State.AWAKE }.toString(),
        "asleep" to slots.count { it.state == State.ASLEEP }.toString(),
        "queued" to slots.count { it.state == State.QUEUED }.toString(),
        "benched" to slots.count { it.state == State.BENCHED }.toString(),
        "dead" to slots.count { it.state == State.DEAD }.toString(),
    )

    fun awakeSlots(): List<Slot> = synchronized(lock) { orderedAwakeLocked() }

    /** The awake set in serving order: the active config first, then pool order. */
    fun awakeSet(): List<ProxyCandidate> = awakeSlots().map { it.candidate }

    fun counts(): Map<String, String> = synchronized(lock) { countsLocked() }

    // ---------------------------------------------------------------- fill

    /**
     * Tests waves of candidates until the first one verifies, and returns
     * it. The first Hysteria2 candidate in the list is pulled into the first
     * wave, so the fill always carries a chained hy2 verdict either way
     * (plan M1 gate).
     */
    fun fillUntilFirstLight(isStopped: () -> Boolean): Slot? {
        pullHy2IntoFirstWave()
        while (true) {
            if (isStopped()) return null
            if (entryFrozen && !awaitEntryRecovery(isStopped)) return null
            val wave = synchronized(lock) {
                if (firstLight != null) return firstLight
                // Opening wave capped and drawn shuffled from the
                // ranked head window: an uncapped 33-wide wave lets
                // the same fastest config win First Light every
                // session. Twelve parallel measurements still land
                // First Light without delay, and the loop waves
                // again if none pass.
                takeWaveLocked(FIRST_LIGHT_WAVE_MAX)
            }
            if (wave.isEmpty()) return synchronized(lock) { firstLight }
            runWave(wave, isStopped, purpose = "fill-first-light", shouldStop = { firstLight != null || isStopped() })
            synchronized(lock) { if (firstLight != null) return firstLight }
        }
    }

    /**
     * The pool's permanent connected-state target, not a connect-time-only
     * fill: 5 awake and 20 asleep verified configs. topUp runs waves until
     * the pool holds the full 25, then stops; it is the connect-time fill
     * and every later resumption (death, rotation, retarget, entry-event
     * recovery all re-enter here through Engine.ensureTopUp) in one loop.
     * Waves wait out an open entry event through the fill's recovery poll
     * rather than dying under it. Under a selected country the waves hunt
     * that country first (takeWaveLocked prefers its flagged candidates);
     * under Automatic they draw the queue in its priority order.
     */
    fun topUp(isStopped: () -> Boolean) {
        if (verifiedCount() < AWAKE_TARGET + ASLEEP_TARGET) {
            LivingLog.log(
                "POOL",
                "fill resumed",
                counts() + mapOf(
                    "targetAwake" to AWAKE_TARGET.toString(),
                    "targetAsleep" to ASLEEP_TARGET.toString(),
                    "country" to (targetCountry ?: "automatic"),
                ),
            )
        }
        while (true) {
            if (isStopped()) return
            if (entryFrozen && !awaitEntryRecovery(isStopped)) return
            var poolFull = false
            val wave = synchronized(lock) {
                trimToCapLocked()
                if (verifiedCountLocked() >= poolCapLocked()) {
                    LivingLog.log("POOL", "pool full at 5 awake / 20 asleep", counts())
                    poolFull = true
                    emptyList()
                } else {
                    takeWaveLocked(GENTLE_WAVE_MAX)
                }
            }
            if (poolFull) {
                callbacks.onEvent("Pool full · ${AWAKE_TARGET + ASLEEP_TARGET} ready", StepKind.POOL, StepTone.GOOD)
                return
            }
            if (wave.isEmpty()) {
                LivingLog.log("POOL", "fill ended: candidate list exhausted", counts())
                return
            }
            runWave(
                wave, isStopped,
                purpose = "fill",
                quotaFast = (AWAKE_TARGET + ASLEEP_TARGET - verifiedCount()).coerceAtLeast(0),
            )
            // The gentle fill's rest between waves, in short slices
            // so a stop or an outage still lands promptly.
            val restUntil = System.currentTimeMillis() + GENTLE_REST_MS
            while (!isStopped() && System.currentTimeMillis() < restUntil) {
                Thread.sleep(200)
            }
        }
    }

    /**
     * One measurement wave plus its cluster ruling (plan D5): a wave that
     * produced nothing but failures, at cluster size or more, is presumed
     * to have measured a sick entry rather than dead configs. The entry is
     * probed; if it is at fault, the wave's death verdicts are rolled back
     * to queued and an entry event opens. If the entry is healthy, the
     * verdicts stand.
     *
     * The wave runs under the adaptive probe design: its hard deadline is
     * CoreManager's baseline-scaled wave deadline, and the batch cancels
     * early the moment quotaFast results at or under the fast threshold
     * (twice the baseline, captured at wave start) have landed. Before any
     * baseline exists there is no fast threshold and no early cancel: the
     * wave runs to its pre-baseline deadline and every pass counts. Slots
     * the batch never delivered a result for are unmeasured, not failed:
     * they return to the head of the queue in wave order with no counter,
     * ladder or history penalty, and a delivery that arrives after the
     * wave has closed is ignored.
     */
    private fun runWave(
        wave: List<Slot>,
        isStopped: () -> Boolean,
        purpose: String,
        quotaFast: Int = Int.MAX_VALUE,
        shouldStop: () -> Boolean = isStopped,
    ) {
        synchronized(lock) {
            waveFailed.clear()
            wavePassed = 0
        }
        val baselineAtStart = CoreManager.baselineMs()
        val fastAtStart = CoreManager.fastThresholdMs()
        val deadlineMs = CoreManager.waveDeadlineMs()
        val delivered = java.util.concurrent.ConcurrentHashMap.newKeySet<Slot>()
        val accepting = java.util.concurrent.atomic.AtomicBoolean(true)
        val fastPasses = java.util.concurrent.atomic.AtomicInteger(0)
        val startedAt = System.currentTimeMillis()
        val batchStop = {
            shouldStop() ||
                (fastAtStart != null && fastPasses.get() >= quotaFast)
        }
        CoreManager.measureBatch(
            wave.map { it.candidate },
            shouldStop = batchStop,
            deadlineMs = deadlineMs,
            deadlineFailsUnreported = false,
            lane = "wave",
        ) { candidate, delay ->
            if (!accepting.get()) return@measureBatch
            // A failure delivered after the batch's stop fired is a
            // cancel artifact, not a verdict: the native cancel makes
            // in-flight measurements return -1. It leaves the slot
            // unmeasured, and the requeue below returns it to the
            // queue untouched. A pass is always real, and always
            // counts, even in the stop's drain.
            if (delay <= 0 && batchStop()) return@measureBatch
            val slot = slotOf(candidate) ?: return@measureBatch
            delivered.add(slot)
            if (delay > 0 && fastAtStart != null && delay <= fastAtStart) fastPasses.incrementAndGet()
            onMeasured(slot, delay, isStopped)
        }
        accepting.set(false)
        val durationMs = System.currentTimeMillis() - startedAt
        // Unmeasured slots go back to the head of the queue in wave order,
        // exactly as a rollback restores failed ones, but untouched: no
        // state, counter or ladder change was ever applied to them.
        val unmeasured = wave.filter { it !in delivered }
        if (unmeasured.isNotEmpty()) {
            synchronized(lock) {
                for (slot in unmeasured.asReversed()) {
                    if (slot.state == State.QUEUED) {
                        queue.remove(slot)
                        queue.addFirst(slot)
                    }
                }
            }
        }
        val failed = synchronized(lock) { ArrayList(waveFailed) }
        val passed = synchronized(lock) { wavePassed }
        val outcome = when {
            isStopped() || shouldStop() -> "stopped"
            fastAtStart != null && fastPasses.get() >= quotaFast -> "quota"
            delivered.size >= wave.size -> "exhausted"
            durationMs >= deadlineMs -> "deadline"
            else -> "exhausted"
        }
        LivingLog.log(
            "POOL",
            "wave complete",
            mapOf(
                "purpose" to purpose,
                "sent" to wave.size.toString(),
                "measured" to delivered.size.toString(),
                "passed" to passed.toString(),
                "failed" to failed.size.toString(),
                "unmeasured" to unmeasured.size.toString(),
                "durationMs" to durationMs.toString(),
                "outcome" to outcome,
            ) + CoreManager.baselineFields(),
        )
        if (failed.size < CLUSTER_THRESHOLD || passed > 0) return
        if (!entryFrozen) {
            // The ladder decides whose fault the cluster is: the network's
            // or the entry's (rollback and freeze), or nobody's above the
            // configs (the verdicts stand).
            val verdict = callbacks.diagnose(null)
            if (verdict.layer == Diagnose.Layer.HEALTHY) {
                LivingLog.log(
                    "POOL",
                    "wave failure cluster diagnosed, entry healthy, verdicts stand",
                    mapOf("failures" to failed.size.toString()) + CoreManager.baselineFields(),
                )
                return
            }
        }
        rollbackWave(failed)
        if (!entryFrozen) openEntryEvent(failed.size)
    }

    /** Undoes a wave's death verdicts: its slots were never fairly tested, so they requeue at the head in wave order. */
    private fun rollbackWave(failed: List<Slot>) {
        synchronized(lock) {
            for (slot in failed) {
                slot.state = State.QUEUED
                slot.delayMs = -1
                slot.consecutiveFailures = 0
                slot.recheckRound = 0
                slot.nextRecheckMs = 0
            }
            for (slot in failed.asReversed()) {
                queue.remove(slot)
                queue.addFirst(slot)
            }
        }
        LivingLog.log(
            "POOL",
            "wave verdicts rolled back, the entry was at fault",
            mapOf("rolledBack" to failed.size.toString()) + CoreManager.baselineFields(),
        )
    }

    private fun pullHy2IntoFirstWave() {
        synchronized(lock) {
            if (slots.any { it.candidate.protocol == ProxyProtocol.HYSTERIA2 && it.state == State.QUEUED }) {
                val hy2 = queue.firstOrNull { it.candidate.protocol == ProxyProtocol.HYSTERIA2 } ?: return
                queue.remove(hy2)
                queue.addFirst(hy2)
                LivingLog.log(
                    "POOL",
                    "hysteria2 candidate pulled into the first wave",
                    mapOf("name" to hy2.candidate.name, "endpoint" to CoreManager.endpoint(hy2.candidate)),
                )
            }
        }
    }

    private fun takeWaveLocked(maxWave: Int = Int.MAX_VALUE): List<Slot> {
        val remaining = poolCapLocked() - verifiedCountLocked()
        if (remaining <= 0) return emptyList()
        val wave = ArrayList<Slot>()
        // A wave asks for a little more than the open quota, because some
        // candidates in it will fail; the batch is cancelled by the caller
        // the moment First Light lands.
        val want = minOf(queue.size, remaining + WAVE_SLACK, maxWave)
        // Under a selected country the wave hunts that country first:
        // its name-flagged candidates jump the queue (they still have to
        // verify, and they count as members of the country only once
        // their own chain proves the exit). Under Automatic the queue's
        // priority order stands exactly as ranked.
        val target = targetCountry
        if (target == SAVED_CODE) {
            // Saved exits: the pool is exactly the starred configs.
            // Only their queued slots are ever waved.
            val starred = queue.filter { eligible(it) }
            for (slot in starred) {
                if (wave.size >= want) break
                queue.remove(slot)
                wave.add(slot)
            }
            return wave
        }
        if (target != null) {
            val flagged = queue.filter {
                app.wayout.proxy.ProxyLink.countryCodeOf(it.candidate.name).equals(target, ignoreCase = true)
            }
            // Random among the near-equal head of the flagged queue,
            // so the pool composition varies across sessions instead
            // of always testing the same names first.
            for (slot in flagged.take(want * 3).shuffled()) {
                if (wave.size >= want) break
                queue.remove(slot)
                wave.add(slot)
            }
        }
        // Same randomization for the general queue: draw from a
        // window three times the wave size at the ranked head.
        val window = queue.take(want * 3).shuffled()
        for (slot in window) {
            if (wave.size >= want) break
            queue.remove(slot)
            wave.add(slot)
        }
        return wave
    }

    private fun onMeasured(slot: Slot, delay: Long, isStopped: () -> Boolean) {
        var becameFirstLight = false
        var awakeChanged = false
        synchronized(lock) {
            if (slot.candidate.protocol == ProxyProtocol.HYSTERIA2 && !hy2Tested) {
                hy2Tested = true
                LivingLog.log(
                    "POOL",
                    "hysteria2 chained verdict",
                    mapOf(
                        "name" to slot.candidate.name,
                        "endpoint" to CoreManager.endpoint(slot.candidate),
                        "verdict" to if (delay > 0) "verified ${delay}ms" else "failed",
                    ),
                )
            }
            if (delay > 0) {
                wavePassed++
                recordHistoryLocked(slot, delay)
                slot.delayMs = delay
                slot.cached = false
                slot.consecutiveFailures = 0
                slot.verdictAtMs = System.currentTimeMillis()
                when {
                    firstLight == null -> {
                        slot.state = State.AWAKE
                        firstLight = slot
                        active = slot
                        becameFirstLight = true
                        awakeChanged = true
                    }
                    slots.count { it.state == State.AWAKE } < AWAKE_TARGET &&
                        verifiedCountLocked() < poolCapLocked() -> {
                        slot.state = State.AWAKE
                        awakeChanged = true
                    }
                    verifiedCountLocked() < poolCapLocked() -> {
                        slot.state = State.ASLEEP
                    }
                    else -> {
                        // Quotas full: the pass is recorded as history only,
                        // parked outside the recheck ladder.
                        slot.state = State.DEAD
                        slot.nextRecheckMs = Long.MAX_VALUE
                    }
                }
                LivingLog.log(
                    "POOL",
                    "pool state",
                    counts() + mapOf("last" to slot.candidate.name, "delayMs" to delay.toString()),
                )
            } else {
                waveFailed.add(slot)
                slot.state = State.DEAD
                slot.delayMs = -1
                slot.verdictAtMs = System.currentTimeMillis()
                slot.recheckRound = 0
                slot.nextRecheckMs = slot.verdictAtMs + RECHECK_LADDER_MS[0]
            }
        }
        if (becameFirstLight && !isStopped()) {
            callbacks.onFirstLight(slot)
            callbacks.onActiveChanged(slot)
        } else if (awakeChanged && !isStopped()) {
            callbacks.onAwakeSetChanged()
        }
        if (delay > 0 && !isStopped()) {
            callbacks.onEvent(
                "Testing · ${verifiedCount()} of ${AWAKE_TARGET + ASLEEP_TARGET}",
                StepKind.TEST, StepTone.NEUTRAL,
            )
        }
    }

    // --------------------------------------------------------- entry events

    /**
     * Opens an entry event (plan D5 fault discipline): blame freezes,
     * never probing. Config probes keep running through the event; their
     * failures are charged to the event and advance no death counter and
     * no ladder step, and probing through the event is how recovery is
     * noticed. The failure that opened it is recorded as the entry's,
     * never as a config's. The NET line carries the evidence;
     * onEntryRecovered writes its closing pair.
     */
    internal fun openEntryEvent(cluster: Int) {
        if (entryFrozen) return
        entryFrozen = true
        entryEventOpenedAtMs = System.currentTimeMillis()
        entryEventCluster = cluster
        LivingLog.log(
            "NET",
            "entry event opened, verdicts frozen",
            mapOf(
                "failures" to cluster.toString(),
                "windowMs" to CLUSTER_WINDOW_MS.toString(),
                "probe" to "failed",
            ),
        )
    }

    /**
     * Waits out an open entry event during a fill: Aether owns reconnect
     * and rescan, the app only re-probes on a slow poll and resumes the
     * moment the entry answers again. False when stopped while waiting.
     */
    private fun awaitEntryRecovery(isStopped: () -> Boolean): Boolean {
        while (entryFrozen) {
            if (isStopped()) return false
            try {
                Thread.sleep(ENTRY_RECOVERY_POLL_MS)
            } catch (e: InterruptedException) {
                return false
            }
            if (isStopped()) return false
            if (callbacks.probeEntry()) {
                onEntryRecovered()
                return true
            }
        }
        return true
    }

    // ------------------------------------------------------------- health

    /**
     * The serving path failed for the active config. Runs Hiddify's death
     * path: a confirmation retest after 5 s, and only a second consecutive
     * failure is a death. Before anything is demoted, the entry is probed;
     * a sick entry freezes the verdict instead. A confirmed death runs
     * exactly one refill chain.
     */
    fun onActiveFailure(isStopped: () -> Boolean) {
        // While an entry event is open, no failure is recorded against
        // any config: the counters stay exactly where they were.
        if (entryFrozen) return
        val slot = synchronized(lock) { active } ?: return
        if (isPinned(slot)) {
            LivingLog.log("POOL", "active failure held by pin, serving stays")
            return
        }
        synchronized(lock) {
            slot.consecutiveFailures++
            LivingLog.log(
                "POOL",
                "active config failed a health check",
                mapOf("name" to slot.candidate.name, "failures" to slot.consecutiveFailures.toString()),
            )
        }
        if (synchronized(lock) { slot.consecutiveFailures } < 2) {
            // First failure: one confirmation retest after 5 s (Hiddify).
            Thread.sleep(CONFIRM_RETEST_DELAY_MS)
            if (isStopped()) return
            val delay = CoreManager.measureOne(slot.candidate, lane = "retest")
            if (isStopped()) return
            if (delay > 0) {
                synchronized(lock) {
                    slot.consecutiveFailures = 0
                    slot.delayMs = delay
                    slot.cached = false
                    slot.verdictAtMs = System.currentTimeMillis()
                    recordHistoryLocked(slot, delay)
                }
                LivingLog.log("POOL", "confirmation retest passed, config stays", mapOf("name" to slot.candidate.name, "delayMs" to delay.toString()))
                return
            }
            synchronized(lock) { slot.consecutiveFailures = 2 }
        }
        handleDeath(slot, isStopped)
    }

    // ------------------------------------------------------------ heartbeat

    /**
     * A heartbeat beat's measurement of the active config passed: the
     * failure count resets, at any delay size. Returns true when the beat
     * is degraded: the delay exceeds [DEGRADED_MULTIPLIER] times the
     * config's own median over at least [DEGRADED_MIN_SAMPLES] of its
     * recent samples. A degraded beat is a pass for every death purpose;
     * it only asks the engine for one early challenger sweep, through the
     * normal takeover rule.
     */
    fun onActiveBeatPass(slot: Slot, delay: Long): Boolean {
        var degraded = false
        var ownMedian = -1L
        synchronized(lock) {
            if (slot.recentDelays.size >= DEGRADED_MIN_SAMPLES) {
                ownMedian = CoreManager.medianOf(slot.recentDelays)
                if (ownMedian > 0 && delay > DEGRADED_MULTIPLIER * ownMedian) degraded = true
            }
            slot.consecutiveFailures = 0
            slot.delayMs = delay
            slot.cached = false
            slot.verdictAtMs = System.currentTimeMillis()
            recordHistoryLocked(slot, delay)
        }
        if (degraded) {
            LivingLog.log(
                "POOL",
                "active config degraded, early sweep triggered",
                mapOf(
                    "name" to slot.candidate.name,
                    "delayMs" to delay.toString(),
                    "ownMedianMs" to ownMedian.toString(),
                    "degradedAboveMs" to (DEGRADED_MULTIPLIER * ownMedian).toString(),
                ) + CoreManager.baselineFields(),
            )
        }
        return degraded
    }

    /**
     * A heartbeat beat's measurement of the active config failed. Probing
     * never pauses, but blame freezes with the entry: while an entry event
     * is open the failure is charged to the event and no counter moves.
     * Otherwise two consecutive failed beats run the death path at once
     * (the ladder inside handleDeath still attributes the fault first:
     * NETWORK_DOWN and ENTRY_DOWN withhold the death, CHAIN_DOWN benches
     * the route, HEALTHY cancels it, EXIT_DOWN lets it stand).
     */
    fun onActiveBeatFailure(isStopped: () -> Boolean) {
        if (entryFrozen) {
            LivingLog.log("POOL", "active beat failure charged to the open entry event, no counter advanced")
            return
        }
        val slot = synchronized(lock) { active } ?: return
        if (isPinned(slot)) {
            LivingLog.log("POOL", "heartbeat beat failure held by pin, serving stays")
            return
        }
        val failures = synchronized(lock) {
            slot.consecutiveFailures++
            LivingLog.log(
                "POOL",
                "active config failed a heartbeat beat",
                mapOf("name" to slot.candidate.name, "failures" to slot.consecutiveFailures.toString()),
            )
            slot.consecutiveFailures
        }
        if (failures >= 2) handleDeath(slot, isStopped)
    }

    /**
     * One 60 s sweep result for a non-active awake config. Passes reset
     * its failure count; failures during an entry event are charged to the
     * event; two consecutive failures outside one run the same death path
     * as the active config's.
     */
    fun onAwakeSweepResult(slot: Slot, delay: Long, isStopped: () -> Boolean) {
        if (delay > 0) {
            synchronized(lock) {
                slot.consecutiveFailures = 0
                slot.delayMs = delay
                slot.cached = false
                slot.verdictAtMs = System.currentTimeMillis()
                recordHistoryLocked(slot, delay)
            }
            return
        }
        if (entryFrozen) {
            LivingLog.log(
                "POOL",
                "awake sweep failure charged to the open entry event, no counter advanced",
                mapOf("name" to slot.candidate.name),
            )
            return
        }
        val failures = synchronized(lock) {
            slot.consecutiveFailures++
            LivingLog.log(
                "POOL",
                "awake config failed a health sweep",
                mapOf("name" to slot.candidate.name, "failures" to slot.consecutiveFailures.toString()),
            )
            slot.consecutiveFailures
        }
        if (failures >= 2) handleDeath(slot, isStopped)
    }

    private fun handleDeath(slot: Slot, isStopped: () -> Boolean) {
        if (isPinned(slot)) {
            LivingLog.log("POOL", "death held by pin, serving stays")
            return
        }
        val now = System.currentTimeMillis()
        val cluster = synchronized(lock) {
            recentDeathTimes.addLast(now)
            while (recentDeathTimes.isNotEmpty() && now - recentDeathTimes.first() > CLUSTER_WINDOW_MS) {
                recentDeathTimes.removeFirst()
            }
            recentDeathTimes.size
        }
        if (cluster >= CLUSTER_THRESHOLD) {
            LivingLog.log(
                "POOL",
                "death cluster inside 15 s, entry presumed at fault until probed",
                mapOf("deaths" to cluster.toString()),
            )
        }
        // A chain failure never demotes a config until the fault ladder
        // has named the broken layer for this config.
        val verdict = callbacks.diagnose(slot.candidate)
        when (verdict.layer) {
            Diagnose.Layer.NETWORK_DOWN, Diagnose.Layer.ENTRY_DOWN -> {
                synchronized(lock) { slot.consecutiveFailures = 0 }
                openEntryEvent(cluster)
                LivingLog.log(
                    "POOL",
                    "death verdict withheld, the broken layer is below the config",
                    mapOf("name" to slot.candidate.name, "layer" to verdict.layer.name) + CoreManager.baselineFields(),
                )
                return
            }
            Diagnose.Layer.CHAIN_DOWN -> {
                benchRoute(slot)
                return
            }
            Diagnose.Layer.HEALTHY -> {
                // The ladder's own L3 measurement just re-verified the
                // config end to end; the death is cancelled.
                synchronized(lock) {
                    slot.consecutiveFailures = 0
                    slot.delayMs = verdict.delayMs
                    slot.cached = false
                    slot.verdictAtMs = System.currentTimeMillis()
                    if (verdict.delayMs > 0) recordHistoryLocked(slot, verdict.delayMs)
                }
                LivingLog.log(
                    "POOL",
                    "diagnosis re-verified the config, death cancelled",
                    mapOf("name" to slot.candidate.name, "delayMs" to verdict.delayMs.toString()) + CoreManager.baselineFields(),
                )
                return
            }
            Diagnose.Layer.EXIT_DOWN -> {
                // The exit service itself is the broken layer: the normal
                // death below is the right verdict.
            }
        }
        if (isStopped()) return
        var promoted: Slot? = null
        var wasActive = false
        val failuresAtDeath = synchronized(lock) { slot.consecutiveFailures }
        synchronized(lock) {
            slot.state = State.DEAD
            slot.delayMs = -1
            slot.verdictAtMs = now
            slot.recheckRound = 0
            slot.nextRecheckMs = now + RECHECK_LADDER_MS[0]
            if (active === slot) {
                wasActive = true
                active = null
                // The failover gap opens here; the engine closes it when
                // the replacement exit is proven serving.
                lastActiveDeathMs = now
            }
            promoted = refillOneLocked()
            if (active == null) active = promoted ?: orderedAwakeLocked().firstOrNull()
        }
        LivingLog.log(
            "POOL",
            "config declared dead, one refill ran",
            counts() + mapOf(
                "dead" to slot.candidate.name,
                "promoted" to (promoted?.candidate?.name ?: "none"),
                "failures" to failuresAtDeath.toString(),
            ) + CoreManager.baselineFields(),
        )
        callbacks.onAwakeSetChanged()
        callbacks.onActiveChanged(synchronized(lock) { active })
        if (wasActive) callbacks.onEvent("Exit down, switching", StepKind.CHAIN, StepTone.BAD)
        // A death drops the pool below its standing target; the top-up
        // resumes on its own instead of waiting for the next connect.
        if (verifiedCount() < AWAKE_TARGET + ASLEEP_TARGET) callbacks.onBelowTarget()
    }

    /**
     * Benches a config whose route through the entry is broken (CHAIN_DOWN):
     * path-specific, not a death. The config leaves the awake set, a
     * replacement is promoted, and the route rechecks later on the ladder.
     */
    private fun benchRoute(slot: Slot) {
        if (isPinned(slot)) {
            LivingLog.log("POOL", "route bench held by pin, serving stays")
            return
        }
        var promoted: Slot? = null
        var wasActive = false
        synchronized(lock) {
            slot.state = State.BENCHED
            slot.consecutiveFailures = 0
            slot.recheckRound = 0
            slot.nextRecheckMs = System.currentTimeMillis() + RECHECK_LADDER_MS[0]
            if (active === slot) {
                wasActive = true
                active = null
                // A benched active route is a failover too: the gap opens
                // here and closes when the replacement exit is proven.
                lastActiveDeathMs = System.currentTimeMillis()
                promoted = refillOneLocked()
                if (active == null) active = promoted ?: orderedAwakeLocked().firstOrNull()
            }
        }
        LivingLog.log(
            "POOL",
            "route benched, chain down for this config",
            counts() + mapOf(
                "name" to slot.candidate.name,
                "endpoint" to CoreManager.endpoint(slot.candidate),
                "promoted" to (promoted?.candidate?.name ?: "none"),
            ),
        )
        callbacks.onAwakeSetChanged()
        if (wasActive) {
            callbacks.onActiveChanged(synchronized(lock) { active })
            callbacks.onEvent("Exit blocked, switching", StepKind.CHAIN, StepTone.BAD)
        }
        if (verifiedCount() < AWAKE_TARGET + ASLEEP_TARGET) callbacks.onBelowTarget()
    }

    /** The outcome of a user-requested rotation (Engine.nextExit). */
    sealed interface RotateOutcome {
        data class Rotated(val from: Slot, val to: Slot) : RotateOutcome
        data class TooFewAwake(val awakeCount: Int) : RotateOutcome
        data object NoActive : RotateOutcome
    }

    /**
     * A user-requested rotation (Next exit): the active config leaves the
     * serving set alive, with its verified state intact (no failure
     * counters, no death, no ladder step: the user just wants a different
     * exit), and becomes the head of the asleep set; the next active is
     * the data center walk's pick (see the walk comment inside): an
     * awake config from a data center this connection has not served
     * from yet, in pool order, with a new cycle and the different-IP
     * fallback once every data center in scope has served. The serving rebuild and the new exit's
     * proof run through the same callbacks a takeover uses:
     * onAwakeSetChanged rebuilds serving without the rotated-out config, so
     * the balancer cannot drift back to it, and onActiveChanged re-proves
     * the exit. The caller runs the top-up that restores the awake count
     * from the same selected-country candidate set. A rotation is not a
     * death: the failover gap stamp is untouched and the switch duration
     * rides on the POOL line instead. With fewer than two awake configs
     * there is nothing to rotate to: the request is a logged no-op and the
     * live exit is never disturbed. The active config is re-read under the
     * pool lock, so a rotation racing a death or a takeover resolves
     * through the same lock instead of assuming a stale active.
     */
    fun rotateActive(context: Context?): RotateOutcome {
        val startedAt = System.currentTimeMillis()
        var from: Slot? = null
        var to: Slot? = null
        var pickReason = ""
        var fromKey = ""
        var toKey = ""
        synchronized(lock) {
            val current = active
            val awake = orderedAwakeLocked()
            if (current == null || current !in awake) return RotateOutcome.NoActive
            if (awake.size < 2) {
                LivingLog.log(
                    "POOL",
                    "user next exit requested but fewer than two awake configs, no switch",
                    mapOf(
                        "awake" to awake.size.toString(),
                        "country" to (targetCountry ?: "automatic"),
                    ),
                )
                return RotateOutcome.TooFewAwake(awake.size)
            }
            from = current
            // The data center walk (user ruling, 2026-12-10): a user
            // switch goes, in pool order, to an awake config in a data
            // center this connection has not served from yet. The
            // serving data center joins the used set first, so it goes
            // to the end of the line, and the pick joins it too. Only
            // when no awake spare sits in an unused data center does
            // the walk open a new cycle: the set clears, the current
            // data center re-seeds it (staying last in line), and the
            // pick falls back to the first different exit IP, then to
            // any other awake config, exactly as a switch did before
            // the walk. Sibling configs often share one exit server,
            // and two addresses in one data center read as a switch
            // that did nothing; the walk is what keeps a string of
            // Next exit presses moving through the pool's data
            // centers instead of circling the first two.
            val currentKey = dataCenterKey(context, current)
            usedDataCenters.add(currentKey)
            // Random among the fresh data centers: pool order made
            // every Next exit string walk the same exits in the same
            // sequence, connection after connection.
            val fresh = awake.filter {
                it !== current && eligible(it) && it.exitIp.isNotEmpty() && dataCenterKey(context, it) !in usedDataCenters
            }.randomOrNull()
            to = if (fresh != null) {
                fresh
            } else {
                usedDataCenters.clear()
                usedDataCenters.add(currentKey)
                awake.filter {
                    it !== current && eligible(it) && it.exitIp.isNotEmpty() && it.exitIp != current.exitIp
                }.randomOrNull() ?: awake.filter { it !== current && eligible(it) }.randomOrNull()
                    ?: return RotateOutcome.TooFewAwake(awake.size)
            }
            pickReason = if (fresh != null) "different data center" else "cycle complete, repeat data center"
            fromKey = currentKey
            toKey = dataCenterKey(context, to!!)
            usedDataCenters.add(toKey)
            // The previous active stays awake as a spare. Demoting it
            // to asleep drained the awake set by one on every press
            // (5 to 1 in four presses, 2026-12-10 log) until Next
            // exit had nothing left to switch to, while the pool sat
            // full at 25 and never refilled. A switch changes which
            // awake config serves, never how many are awake.
            active = to
        }
        val f = from!!
        val t = to!!
        LivingLog.log(
            "POOL",
            "user next exit",
            mapOf(
                "from" to f.candidate.name,
                "to" to t.candidate.name,
                "reason" to pickReason,
                "fresh" to (pickReason == "different data center").toString(),
                "fromCenter" to fromKey,
                "toCenter" to toKey,
                "country" to (targetCountry ?: "automatic"),
                "durationMs" to (System.currentTimeMillis() - startedAt).toString(),
            ),
        )
        callbacks.onAwakeSetChanged()
        callbacks.onActiveChanged(t)
        return RotateOutcome.Rotated(f, t)
    }

    /**
     * A proven slot's data center key, from the cleanness record for
     * its exit IP in the per-IP cache the country proof and the exit
     * scoring fill. The provider (the record's organization, or its
     * ASN) is the identity. The city joins the key only in Automatic:
     * there the same provider in another city is another data center,
     * while in a chosen country only a provider change is a new data
     * center, so two exits of one provider in two cities of that
     * country share a key. Without a usable record, the exit IP's /24
     * prefix stands in: one /24 is one presumed data center.
     */
    private fun dataCenterKey(context: Context?, slot: Slot): String {
        val ip = slot.exitIp
        if (ip.isEmpty()) return ""
        val record = context?.let { Cleanness.cached(it, ip) }
        val org = record?.organization ?: record?.asn
        if (org != null) {
            return if (targetCountry == null) "$org|${record?.city.orEmpty()}" else org
        }
        return ip.substringBeforeLast('.', ip)
    }

    /** Promotes the best asleep config into a free awake slot, or tests fresh candidates until one verifies. */
    private fun refillOneLocked(): Slot? {
        if (slots.count { it.state == State.AWAKE } >= AWAKE_TARGET) return null
        val asleep = slots.filter { it.state == State.ASLEEP && eligible(it) }
        if (asleep.isNotEmpty()) {
            // The asleep set's head (a user-rotated config) is promoted
            // before the pool order is consulted; it left serving alive
            // and first in line.
            val head = asleepHead?.takeIf { it.state == State.ASLEEP }
            val best = head ?: run {
                // Random among near-equal spares (same cleanness band,
                // effective delay within the takeover threshold of the
                // best): consistently good configs still rise through
                // history, but the awake set is not the same five
                // names every session.
                val sorted = asleep.sortedWith(poolOrder)
                val top = sorted.first()
                val threshold = maxOf(
                    TAKEOVER_TOLERANCE_MS,
                    (top.effectiveDelay() * TAKEOVER_RATIO).toLong(),
                )
                sorted.filter {
                    cleanBand(it) == cleanBand(top) &&
                        it.effectiveDelay() <= top.effectiveDelay() + threshold
                }.randomOrNull() ?: top
            }
            if (best === head) asleepHead = null
            best.state = State.AWAKE
            return best
        }
        return null
    }

    /** Tests fresh candidates until one verifies into the free awake slot (fill-only pick). True when a slot was refilled. */
    fun refillByTesting(isStopped: () -> Boolean): Boolean {
        val startedAt = System.currentTimeMillis()
        LivingLog.log(
            "POOL",
            "refill by testing started",
            mapOf("awakeDeficit" to (AWAKE_TARGET - awakeCount()).coerceAtLeast(0).toString()),
        )
        fun finish(refilled: Boolean): Boolean {
            LivingLog.log(
                "POOL",
                "refill by testing finished",
                mapOf(
                    "refilled" to refilled.toString(),
                    "durationMs" to (System.currentTimeMillis() - startedAt).toString(),
                ) + counts(),
            )
            return refilled
        }
        while (!isStopped()) {
            if (entryFrozen && !awaitEntryRecovery(isStopped)) return finish(false)
            val wave = synchronized(lock) {
                if (slots.count { it.state == State.AWAKE } >= AWAKE_TARGET) return finish(true)
                takeWaveLocked().ifEmpty { return finish(false) }
            }
            runWave(
                wave, isStopped,
                purpose = "refill",
                quotaFast = (AWAKE_TARGET - awakeCount()).coerceAtLeast(1),
            )
            if (synchronized(lock) { slots.count { it.state == State.AWAKE } >= AWAKE_TARGET }) return finish(true)
        }
        return finish(false)
    }

    // ------------------------------------------------------------ rechecks

    /** What one recheck round measured, for the monitor's backoff rhythm. */
    data class RecheckOutcome(val passes: Int, val failures: Int)

    private class SlotSnapshot(
        val state: State,
        val delayMs: Long,
        val consecutiveFailures: Int,
        val verdictAtMs: Long,
        val recheckRound: Int,
        val nextRecheckMs: Long,
    )

    private fun snapshotOfLocked(slot: Slot) = SlotSnapshot(
        slot.state, slot.delayMs, slot.consecutiveFailures, slot.verdictAtMs, slot.recheckRound, slot.nextRecheckMs,
    )

    private fun restoreLocked(slot: Slot, snap: SlotSnapshot) {
        slot.state = snap.state
        slot.delayMs = snap.delayMs
        slot.consecutiveFailures = snap.consecutiveFailures
        slot.verdictAtMs = snap.verdictAtMs
        slot.recheckRound = snap.recheckRound
        slot.nextRecheckMs = snap.nextRecheckMs
    }

    /** Applies a recheck pass (shared by the plain path and the diagnosis path). True when the awake set changed. */
    private fun applyRecheckPass(slot: Slot, delay: Long): Boolean {
        var changed = false
        var promoted = false
        var tookOver = false
        synchronized(lock) {
            slot.delayMs = delay
            slot.cached = false
            slot.consecutiveFailures = 0
            slot.verdictAtMs = System.currentTimeMillis()
            recordHistoryLocked(slot, delay)
            slot.recheckRound = 0
            trimToCapLocked()
            if (!eligible(slot)) {
                // Ineligible under Saved exits: a resurrection never
                // joins the starred pool. It returns to the queue as
                // cached history, where a later selection can wave it.
                evictLocked(slot)
            } else if (verifiedCountLocked() < poolCapLocked() &&
                slots.count { it.state == State.AWAKE } < AWAKE_TARGET
            ) {
                queue.remove(slot)
                slot.state = State.AWAKE
                changed = true
                promoted = true
            } else if (verifiedCountLocked() < poolCapLocked()) {
                // Under cap but awake full: the old takeover-or-asleep
                // shape, net growth only into the open quota.
                if (considerTakeoverLocked(slot)) {
                    changed = true
                    tookOver = true
                } else {
                    queue.remove(slot)
                    slot.state = State.ASLEEP
                }
            } else if (considerTakeoverLocked(slot, evictIncumbent = true)) {
                // Pool full: resurrection only by takeover, the
                // incumbent leaves the pool, net-zero growth.
                changed = true
                tookOver = true
            } else {
                // Pool full and the challenger did not win: the pass
                // is history only, parked outside the ladder.
                slot.state = State.DEAD
                slot.nextRecheckMs = Long.MAX_VALUE
                LivingLog.log(
                    "POOL", "pool full, recheck pass parked without admission",
                    countsLocked() + mapOf("name" to slot.candidate.name),
                )
            }
            LivingLog.log("POOL", "recheck passed", mapOf("name" to slot.candidate.name, "delayMs" to delay.toString(), "state" to slot.state.name))
        }
        if (tookOver) {
            callbacks.onEvent("Faster exit active", StepKind.POOL, StepTone.GOOD)
        } else if (promoted) {
            callbacks.onEvent("A reserve exit is back", StepKind.POOL, StepTone.GOOD)
        }
        return changed
    }

    private fun applyRecheckFailure(slot: Slot) {
        synchronized(lock) {
            slot.recheckRound = minOf(slot.recheckRound + 1, RECHECK_LADDER_MS.lastIndex)
            slot.nextRecheckMs = System.currentTimeMillis() + RECHECK_LADDER_MS[slot.recheckRound]
            LivingLog.log(
                "POOL",
                "recheck failed, ladder advanced",
                mapOf("name" to slot.candidate.name, "round" to slot.recheckRound.toString()),
            )
        }
    }

    /** A recheck-round CHAIN_DOWN: the snapshot is restored (no ladder step was earned) and the route benches instead. */
    private fun benchRecheckSlot(slot: Slot, snap: SlotSnapshot) {
        synchronized(lock) {
            restoreLocked(slot, snap)
            slot.state = State.BENCHED
            slot.consecutiveFailures = 0
            slot.recheckRound = 0
            slot.nextRecheckMs = System.currentTimeMillis() + RECHECK_LADDER_MS[0]
        }
        LivingLog.log(
            "POOL",
            "route benched, chain down for this config",
            mapOf("name" to slot.candidate.name, "endpoint" to CoreManager.endpoint(slot.candidate)),
        )
    }

    /**
     * One monitor tick of lifecycle upkeep: asleep expiry and due
     * rechecks on the ladder. Entry-first discipline (plan D5): a round
     * whose failures cluster with no passes does not record its verdicts
     * until the fault ladder has named the broken layer for the failing
     * config. NETWORK_DOWN and ENTRY_DOWN roll the whole round's failures
     * back and open an entry event; CHAIN_DOWN benches that one route;
     * EXIT_DOWN lets the failures stand; a HEALTHY ladder result is a
     * pass the diagnosis itself measured.
     */
    fun runRechecks(
        isStopped: () -> Boolean,
        maxCount: Int = Int.MAX_VALUE,
        gate: () -> Boolean = { true },
    ): RecheckOutcome {
        // Rechecks run on the ladder even while an entry event is open
        // (probing never pauses); their failures are charged to the event
        // below and advance no ladder step until the event closes.
        val now = System.currentTimeMillis()
        synchronized(lock) {
            // Asleep verdicts expire after 6 h and requeue as cached history.
            for (slot in slots) {
                if (slot.state == State.ASLEEP && now - slot.verdictAtMs > ASLEEP_TTL_MS) {
                    slot.state = State.QUEUED
                    if (slot === asleepHead) asleepHead = null
                    slot.cached = true
                    queue.addLast(slot)
                    LivingLog.log("POOL", "asleep verdict expired, requeued", mapOf("name" to slot.candidate.name))
                }
            }
        }
        val due = synchronized(lock) {
            slots.filter { (it.state == State.DEAD || it.state == State.BENCHED) && it.nextRecheckMs in 1..now }
                .sortedBy { it.nextRecheckMs }
                .take(maxCount)
        }
        var passes = 0
        var failures = 0
        var entryChecked = false
        val failedThisRound = ArrayList<Slot>()
        val snapshots = HashMap<Slot, SlotSnapshot>()
        for (slot in due) {
            if (isStopped()) return RecheckOutcome(passes, failures)
            if (entryFrozen) break
            // The sweep's traffic gate: yielding here keeps recheck
            // probes off the user's packets exactly like sweep probes.
            if (!gate()) return RecheckOutcome(passes, failures)
            val snap = synchronized(lock) { snapshotOfLocked(slot) }
            snapshots[slot] = snap
            val delay = CoreManager.measureOne(slot.candidate, lane = "recheck")
            if (isStopped()) return RecheckOutcome(passes, failures)
            if (delay > 0) {
                if (applyRecheckPass(slot, delay)) callbacks.onAwakeSetChanged()
                passes++
                continue
            }
            if (entryFrozen) {
                // Blame is frozen, probing is not: the failure belongs to
                // the entry event, the slot's ladder stays where it was.
                LivingLog.log(
                    "POOL",
                    "recheck failure charged to the open entry event, ladder untouched",
                    mapOf("name" to slot.candidate.name),
                )
                failures++
                failedThisRound.add(slot)
                continue
            }
            if (!entryChecked && failures + 1 >= CLUSTER_THRESHOLD && passes == 0) {
                entryChecked = true
                val verdict = callbacks.diagnose(slot.candidate)
                when (verdict.layer) {
                    Diagnose.Layer.NETWORK_DOWN, Diagnose.Layer.ENTRY_DOWN -> {
                        synchronized(lock) {
                            for (failed in failedThisRound) {
                                snapshots[failed]?.let { restoreLocked(failed, it) }
                            }
                        }
                        openEntryEvent(failures + 1)
                        LivingLog.log(
                            "POOL",
                            "recheck round aborted, its failures were below the configs",
                            mapOf("rolledBack" to failedThisRound.size.toString()),
                        )
                        return RecheckOutcome(passes, 0)
                    }
                    Diagnose.Layer.CHAIN_DOWN -> {
                        benchRecheckSlot(slot, snap)
                        continue
                    }
                    Diagnose.Layer.HEALTHY -> {
                        if (applyRecheckPass(slot, verdict.delayMs)) callbacks.onAwakeSetChanged()
                        passes++
                        continue
                    }
                    Diagnose.Layer.EXIT_DOWN -> {
                        // The exit itself is broken: the failure is recorded normally below.
                    }
                }
            }
            applyRecheckFailure(slot)
            failures++
            failedThisRound.add(slot)
        }
        return RecheckOutcome(passes, failures)
    }

    /**
     * Hiddify's stable-mode takeover, its urltest switch rule verbatim:
     * the challenger takes the slowest awake slot only if challenger +
     * max(30 ms, 0.2 x incumbent) beats the incumbent (threshold 0 when
     * the incumbent's result is cached), and only after the 30 s
     * minimum stay since the last takeover.
     */
    private fun considerTakeoverLocked(challenger: Slot, evictIncumbent: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastTakeoverMs < MIN_STAY_MS) return false
        if (!eligible(challenger)) return false
        val awake = slots.filter { it.state == State.AWAKE && it !== active && !isPinned(it) }
        val incumbent = awake.maxByOrNull { it.effectiveDelay() } ?: return false
        val threshold = if (incumbent.cached) 0L else maxOf(
            TAKEOVER_TOLERANCE_MS,
            (incumbent.effectiveDelay() * TAKEOVER_RATIO).toLong(),
        )
        val challengerDelay = challenger.effectiveDelay()
        val wins = challengerDelay + threshold < incumbent.effectiveDelay()
        LivingLog.log(
            "SCORE",
            "takeover considered",
            mapOf(
                "challenger" to challenger.candidate.name,
                "challengerDelay" to challengerDelay.toString(),
                "incumbent" to incumbent.candidate.name,
                "incumbentDelay" to incumbent.effectiveDelay().toString(),
                "threshold" to threshold.toString(),
                "wins" to wins.toString(),
            ),
        )
        if (!wins) return false
        if (evictIncumbent) {
            // The challenger comes from outside the verified pool
            // (queued or dead) and the pool is full: the incumbent
            // leaves the pool entirely, back to the queue as cached
            // history, so the takeover is net-zero growth.
            evictLocked(incumbent)
        } else {
            incumbent.state = State.ASLEEP
            if (incumbent === asleepHead) asleepHead = null
        }
        incumbent.verdictAtMs = now
        queue.remove(challenger)
        challenger.state = State.AWAKE
        lastTakeoverMs = now
        return true
    }

    // --------------------------------------------------------- smart sweep

    /**
     * The smart probing sweep: the living queue adjustment. One bounded
     * pass that re-measures awake spares, challenges them with asleep
     * and queued candidates through the Hiddify takeover rule, and runs
     * due ladder rechecks. Every verdict feeds slot history, so
     * consistently good configs rise in pool order and consistently
     * failing ones sink to dead and the ladder. Score ranks, never
     * gates: cleanness band orders, availability decides.
     *
     * Bounds keep it faint beside live traffic: at most
     * [SWEEP_AWAKE_MAX] spares, [SWEEP_CHALLENGER_MAX] asleep
     * challengers, [SWEEP_QUEUED_MAX] queued candidates (skipped on a
     * metered network) and [SWEEP_RECHECK_MAX] ladder rechecks, all
     * sequential single measurements through the test instance. The
     * serving core is never restarted here: a takeover changes pool
     * membership and the existing awake-set callback decides, which
     * leaves the running core alone while it can serve the active
     * config. Pin and Saved eligibility hold throughout: a pinned
     * active is never an incumbent, and only eligible slots challenge.
     */
    fun runSmartSweep(
        reason: String,
        metered: Boolean,
        trafficBusy: () -> Boolean = { false },
        isStopped: () -> Boolean,
    ) {
        if (entryFrozen) {
            LivingLog.log("POOL", "smart sweep skipped, entry event open", mapOf("reason" to reason))
            return
        }
        synchronized(lock) { trimToCapLocked() }
        val startedAt = System.currentTimeMillis()
        var measured = 0
        var passed = 0
        var failed = 0
        var takeovers = 0
        var demoted = 0
        var yieldedMs = 0L
        var endedForTraffic = false

        // The traffic gate, consulted before every measurement in
        // this sweep: while user packets flow, wait in short slices
        // and re-check, bounded by the sweep's total yield budget.
        // Budget spent under still-heavy traffic ends the sweep
        // early; the 60 s rhythm retries in a quieter moment. First
        // Light and the connect path never pass through here.
        fun gate(): Boolean {
            if (endedForTraffic) return false
            while (trafficBusy()) {
                if (isStopped()) return false
                if (yieldedMs >= SWEEP_YIELD_BUDGET_MS) {
                    endedForTraffic = true
                    LivingLog.log(
                        "POOL",
                        "smart sweep ended early, user traffic still flowing",
                        mapOf(
                            "reason" to reason,
                            "yieldedMs" to yieldedMs.toString(),
                            "measured" to measured.toString(),
                        ),
                    )
                    return false
                }
                val slice = minOf(SWEEP_YIELD_SLICE_MS, SWEEP_YIELD_BUDGET_MS - yieldedMs)
                try {
                    Thread.sleep(slice)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
                yieldedMs += slice
            }
            return !isStopped()
        }

        // 1. Awake spares: fresh verdicts keep ordering honest and a
        // spare that died quietly retires through the death path.
        val spares = synchronized(lock) {
            slots.filter { it.state == State.AWAKE && it !== active && eligible(it) }
                .sortedWith(poolOrder)
                .take(SWEEP_AWAKE_MAX)
        }
        for (slot in spares) {
            if (isStopped() || entryFrozen) break
            if (!gate()) break
            val delay = CoreManager.measureOne(slot.candidate, lane = "sweep-awake")
            measured++
            if (delay > 0) passed++ else failed++
            onAwakeSweepResult(slot, delay, isStopped)
        }

        // 2. Asleep challengers: the best-ordered spares, randomized
        // among the near-equal head, challenge the slowest awake slot.
        val challengers = synchronized(lock) {
            val asleep = slots.filter { it.state == State.ASLEEP && eligible(it) }
                .sortedWith(poolOrder)
            asleep.take(SWEEP_CHALLENGER_MAX * 2).shuffled().take(SWEEP_CHALLENGER_MAX)
        }
        for (slot in challengers) {
            if (isStopped() || entryFrozen) break
            if (!gate()) break
            val delay = CoreManager.measureOne(slot.candidate, lane = "sweep-challenger")
            measured++
            if (delay > 0) {
                passed++
                var changed = false
                synchronized(lock) {
                    slot.delayMs = delay
                    slot.cached = false
                    slot.consecutiveFailures = 0
                    slot.verdictAtMs = System.currentTimeMillis()
                    recordHistoryLocked(slot, delay)
                    if (slot.state == State.ASLEEP &&
                        slots.count { it.state == State.AWAKE } < AWAKE_TARGET
                    ) {
                        slot.state = State.AWAKE
                        changed = true
                    } else if (slot.state == State.ASLEEP && considerTakeoverLocked(slot)) {
                        changed = true
                        takeovers++
                    }
                }
                if (changed) callbacks.onAwakeSetChanged()
            } else {
                failed++
                val retire = synchronized(lock) {
                    slot.consecutiveFailures++
                    slot.verdictAtMs = System.currentTimeMillis()
                    if (slot.consecutiveFailures >= 2 && slot.state == State.ASLEEP) {
                        slot.state = State.DEAD
                        slot.delayMs = -1
                        slot.recheckRound = 0
                        slot.nextRecheckMs = System.currentTimeMillis() + RECHECK_LADDER_MS[0]
                        true
                    } else {
                        false
                    }
                }
                if (retire) {
                    demoted++
                    LivingLog.log(
                        "POOL",
                        "asleep spare retired by sweep, ladder recheck scheduled",
                        mapOf("name" to slot.candidate.name),
                    )
                }
            }
        }

        // 3. Queued candidates: fresh blood for the queue, bounded,
        // and skipped on metered networks where bulk probing defers.
        if (!metered) {
            val queued = synchronized(lock) {
                val target = targetCountry
                val pool = if (target != null && target != SAVED_CODE) {
                    queue.filter {
                        app.wayout.proxy.ProxyLink.countryCodeOf(it.candidate.name)
                            .equals(target, ignoreCase = true)
                    }.ifEmpty { queue.filter { eligible(it) } }
                } else {
                    queue.filter { eligible(it) }
                }
                pool.take(SWEEP_QUEUED_MAX * 3).shuffled().take(SWEEP_QUEUED_MAX)
            }
            for (slot in queued) {
                if (isStopped() || entryFrozen) break
                // Gate before leaving the queue: a traffic-ended
                // sweep must not strand the candidate outside it.
                if (!gate()) break
                synchronized(lock) { queue.remove(slot) }
                val delay = CoreManager.measureOne(slot.candidate, lane = "sweep-queued")
                measured++
                if (delay > 0) {
                    passed++
                    var changed = false
                    synchronized(lock) {
                        slot.delayMs = delay
                        slot.cached = false
                        slot.consecutiveFailures = 0
                        slot.verdictAtMs = System.currentTimeMillis()
                        recordHistoryLocked(slot, delay)
                        trimToCapLocked()
                        when {
                            !eligible(slot) -> evictLocked(slot)
                            verifiedCountLocked() < poolCapLocked() &&
                                slots.count { it.state == State.AWAKE } < AWAKE_TARGET -> {
                                slot.state = State.AWAKE
                                changed = true
                            }
                            verifiedCountLocked() < poolCapLocked() -> {
                                if (considerTakeoverLocked(slot)) {
                                    changed = true
                                    takeovers++
                                } else {
                                    slot.state = State.ASLEEP
                                }
                            }
                            // Pool full: admission only via takeover,
                            // the incumbent leaves the pool. A losing
                            // challenger returns to the queue as
                            // cached history. Never net growth.
                            considerTakeoverLocked(slot, evictIncumbent = true) -> {
                                changed = true
                                takeovers++
                            }
                            else -> evictLocked(slot)
                        }
                    }
                    if (changed) callbacks.onAwakeSetChanged()
                } else {
                    failed++
                    recordExternalFailure(slot)
                }
            }
        }

        // 4. Ladder rechecks: dead and benched configs earn their way
        // back on the 10 min to 6 h ladder, bounded per sweep.
        var recheckPasses = 0
        var recheckFailures = 0
        if (!isStopped() && !entryFrozen && !endedForTraffic) {
            val outcome = runRechecks(isStopped, maxCount = SWEEP_RECHECK_MAX, gate = { gate() })
            recheckPasses = outcome.passes
            recheckFailures = outcome.failures
        }

        LivingLog.log(
            "POOL",
            "smart sweep complete",
            counts() + mapOf(
                "reason" to reason,
                "measured" to measured.toString(),
                "passed" to passed.toString(),
                "failed" to failed.toString(),
                "takeovers" to takeovers.toString(),
                "demoted" to demoted.toString(),
                "recheckPasses" to recheckPasses.toString(),
                "recheckFailures" to recheckFailures.toString(),
                "metered" to metered.toString(),
                "yieldedMs" to yieldedMs.toString(),
                "endedForTraffic" to endedForTraffic.toString(),
                "durationMs" to (System.currentTimeMillis() - startedAt).toString(),
            ),
        )
        if (verifiedCount() < AWAKE_TARGET + ASLEEP_TARGET) callbacks.onBelowTarget()
    }

    // ------------------------------------------------------------- country

    /**
     * Proves a slot's exit country through its own chain (plan D6): the
     * trace and the cleanness page's country must agree before the slot
     * counts as a member of that country.
     */
    fun proveCountry(context: Context, slot: Slot): Boolean {
        val proof = CoreManager.withOpenExit(slot.candidate) { port ->
            val trace = CoreManager.fetchTrace(port, 20_000) ?: return@withOpenExit null
            val clean = Cleanness.resultFor(context, trace.ip, port)
            trace to clean
        } ?: return false
        val (trace, clean) = proof
        synchronized(lock) {
            slot.exitIp = trace.ip
            slot.exitCountry = trace.country
        }
        val agree = clean?.countryCode != null && clean.countryCode.equals(trace.country, ignoreCase = true)
        LivingLog.log(
            "CLEAN",
            "country proof through candidate chain",
            mapOf(
                "name" to slot.candidate.name,
                "ip" to trace.ip,
                "traceCountry" to trace.country,
                "cleanCountry" to (clean?.countryCode ?: "none"),
                "agree" to agree.toString(),
                "warp" to trace.warp,
            ),
        )
        if (trace.warp == "on") {
            LivingLog.log("CLEAN", "warning: trace reports warp on for candidate, country not admitted", mapOf("name" to slot.candidate.name))
            return false
        }
        return agree
    }

    /** Verified slots proven to exit in the given country, in pool order. */
    fun countryMembers(code: String): List<Slot> = synchronized(lock) {
        slots.filter {
            (it.state == State.AWAKE || it.state == State.ASLEEP) && it.exitCountry.equals(code, ignoreCase = true)
        }.sortedWith(poolOrder)
    }

    /** Verified starred slots, in pool order: the Saved exits membership. */
    fun savedMembers(): List<Slot> = synchronized(lock) {
        slots.filter {
            (it.state == State.AWAKE || it.state == State.ASLEEP) && it.candidate.raw in savedRaws
        }.sortedWith(poolOrder)
    }

    /** Untested starred candidates, in test order: the Saved exits fresh load. */
    fun queuedSavedSlots(): List<Slot> = synchronized(lock) {
        slots.filter { it.state == State.QUEUED && it.candidate.raw in savedRaws }
    }

    /**
     * The Saved exits switch, switchToCountry's shape: the awake set
     * is rebuilt around the verified starred configs, non-members
     * demote to asleep, and the best member becomes active. Null when
     * no starred config is verified yet, in which case nothing moved.
     */
    fun switchToSaved(): Slot? {
        var newActive: Slot? = null
        synchronized(lock) {
            val members = slots.filter {
                (it.state == State.AWAKE || it.state == State.ASLEEP) &&
                    it.candidate.raw in savedRaws
            }.sortedWith(poolOrder)
            if (members.isEmpty()) return null
            for (slot in slots) {
                if (slot.state == State.AWAKE && slot !in members) slot.state = State.ASLEEP
            }
            for (member in members) {
                if (slots.count { it.state == State.AWAKE } >= AWAKE_TARGET) break
                member.state = State.AWAKE
            }
            newActive = members.firstOrNull { it.state == State.AWAKE } ?: members.first()
            active = newActive
        }
        val result = newActive ?: return null
        LivingLog.log(
            "POOL",
            "serving switched to saved exits",
            counts() + mapOf("name" to result.candidate.name),
        )
        callbacks.onAwakeSetChanged()
        callbacks.onActiveChanged(result)
        return result
    }

    /**
     * The pool-hit country switch: the awake set is rebuilt around the
     * configs already proven for [code]. Awake non-members demote to
     * asleep, proven asleep members promote in pool order until the awake
     * set is full or the members run out, and the best member becomes
     * active. This is the piece the connected retarget always lacked: the
     * old setActive only relabeled one member inside the same five
     * outbounds, so the balancer kept exiting through the old country. No
     * config is loaded or tested for the switch itself; the callbacks
     * rebuild serving on the new set and re-prove the exit, exactly as
     * after a takeover. Null when the pool holds nothing proven for the
     * country, in which case nothing here has moved.
     */
    fun switchToCountry(code: String): Slot? {
        var newActive: Slot? = null
        synchronized(lock) {
            val members = slots.filter {
                (it.state == State.AWAKE || it.state == State.ASLEEP) &&
                    it.exitCountry.equals(code, ignoreCase = true)
            }.sortedWith(poolOrder)
            if (members.isEmpty()) return null
            for (slot in slots) {
                if (slot.state == State.AWAKE && slot !in members) slot.state = State.ASLEEP
            }
            for (member in members) {
                if (slots.count { it.state == State.AWAKE } >= AWAKE_TARGET) break
                member.state = State.AWAKE
            }
            newActive = members.firstOrNull { it.state == State.AWAKE } ?: members.first()
            active = newActive
        }
        val result = newActive ?: return null
        LivingLog.log(
            "POOL",
            "serving switched to selected country",
            counts() + mapOf("country" to code, "name" to result.candidate.name),
        )
        callbacks.onAwakeSetChanged()
        callbacks.onActiveChanged(result)
        return result
    }

    /** Marks a slot as the displayed active config (country retarget, promotion). */
    fun setActive(slot: Slot) {
        synchronized(lock) {
            if (slot.state == State.ASLEEP) {
                slot.state = State.AWAKE
                if (slot === asleepHead) asleepHead = null
                val overflow = slots.filter { it.state == State.AWAKE && it !== slot }
                    .maxByOrNull { it.effectiveDelay() }
                if (slots.count { it.state == State.AWAKE } > AWAKE_TARGET && overflow != null) {
                    overflow.state = State.ASLEEP
                    if (overflow === asleepHead) asleepHead = null
                }
            }
            active = slot
        }
        callbacks.onActiveChanged(slot)
        callbacks.onAwakeSetChanged()
    }

    fun setFraudScore(slot: Slot, score: Int) {
        synchronized(lock) { slot.fraudScore = score }
        LivingLog.log(
            "SCORE",
            "cleanness recorded for pool ordering",
            mapOf("name" to slot.candidate.name, "fraudScore" to score.toString()),
        )
    }

    fun onEntryRecovered() {
        val frozenMs = if (entryEventOpenedAtMs > 0) System.currentTimeMillis() - entryEventOpenedAtMs else 0L
        val cluster = entryEventCluster
        synchronized(lock) { entryFrozen = false }
        entryEventOpenedAtMs = 0
        entryEventCluster = 0
        LivingLog.log(
            "NET",
            "entry event closed, verdicts resumed",
            mapOf(
                "probe" to "passed",
                "frozenMs" to frozenMs.toString(),
                "failures" to cluster.toString(),
            ),
        )
    }

    private fun verifiedCountLocked(): Int = slots.count { it.state == State.AWAKE || it.state == State.ASLEEP }

    private fun orderedAwakeLocked(): List<Slot> {
        val awake = slots.filter { it.state == State.AWAKE }.sortedWith(poolOrder)
        val current = active
        return if (current != null && awake.contains(current)) {
            listOf(current) + awake.filter { it !== current }
        } else {
            awake
        }
    }

    /**
     * Pool order: proven members of the selected country first, then
     * clean-first (Bettbox bands: a scored clean exit before an unscored
     * one, a scored dirty one last), then Hiddify's effective delay.
     */
    private val poolOrder = Comparator<Slot> { a, b ->
        val countryA = if (targetCountry == SAVED_CODE) {
            if (a.candidate.raw in savedRaws) 0 else 1
        } else if (targetCountry != null && a.exitCountry.equals(targetCountry, ignoreCase = true)) 0 else 1
        val countryB = if (targetCountry == SAVED_CODE) {
            if (b.candidate.raw in savedRaws) 0 else 1
        } else if (targetCountry != null && b.exitCountry.equals(targetCountry, ignoreCase = true)) 0 else 1
        if (countryA != countryB) return@Comparator countryA - countryB
        val bandA = cleanBand(a)
        val bandB = cleanBand(b)
        if (bandA != bandB) return@Comparator bandA - bandB
        if (bandA == 0 || bandA == 2) {
            val byScore = (a.fraudScore ?: 0) - (b.fraudScore ?: 0)
            if (byScore != 0) return@Comparator byScore
        }
        a.effectiveDelay().compareTo(b.effectiveDelay())
    }

    /** 0 = scored clean (fraud under Bettbox's medium bucket), 1 = unscored, 2 = scored dirty. */
    private fun cleanBand(slot: Slot): Int {
        val score = slot.fraudScore ?: return 1
        return if (score < 30) 0 else 2
    }

}
