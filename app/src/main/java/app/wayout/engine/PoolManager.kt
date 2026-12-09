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
 * the stable-mode takeover rule (challenger + max(30 ms, incumbent) must
 * beat the incumbent, threshold 0 against a cached incumbent, 30 s minimum
 * stay). In-core selection among the awake set is the core's leastLoad
 * balancer; this class owns lifecycle and test order only.
 *
 * Fault discipline: a chain failure never demotes a config until the entry
 * has been probed, and 3 or more awake configs failing inside 15 s are
 * presumed to be the entry's fault: verdicts freeze until the entry probe
 * rules. First Light: the first verified config is reported the moment it
 * lands, while the fill continues behind the connection.
 */
class PoolManager(
    private val ranked: List<ProxyCandidate>,
    private val targetCountry: String?,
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

        /** Hiddify's Rank: failed or untested is 65535, a cached result carries +20000. */
        fun effectiveDelay(): Long = when {
            delayMs <= 0 -> FAILED_DELAY
            cached && delayMs < CACHED_PENALTY -> delayMs + CACHED_PENALTY
            else -> delayMs
        }
    }

    companion object {
        const val AWAKE_TARGET = 5
        const val ASLEEP_TARGET = 20
        const val FAILED_DELAY = 65535L
        const val CACHED_PENALTY = 20000L
        const val TAKEOVER_TOLERANCE_MS = 30L
        const val MIN_STAY_MS = 30_000L
        const val CONFIRM_RETEST_DELAY_MS = 5_000L
        const val CLUSTER_WINDOW_MS = 15_000L
        const val CLUSTER_THRESHOLD = 3
        const val ASLEEP_TTL_MS = 6L * 60 * 60 * 1000
        const val WAVE_SLACK = 8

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
    private val slots: List<Slot> = ranked.map { Slot(it) }
    private val queue: ArrayDeque<Slot> = ArrayDeque(slots)
    private var firstLight: Slot? = null
    private var active: Slot? = null
    private var lastTakeoverMs: Long = 0
    private var hy2Tested: Boolean = false

    @Volatile
    var entryFrozen: Boolean = false
        private set

    private val recentDeathTimes = ArrayDeque<Long>()

    fun slotOf(candidate: ProxyCandidate): Slot? = slots.firstOrNull { it.candidate === candidate || it.candidate.raw == candidate.raw }

    fun awakeCount(): Int = synchronized(lock) { slots.count { it.state == State.AWAKE } }

    /** Untested candidates whose name flag matches a country, in test order: the retargeting pool for a country change. */
    fun queuedCountrySlots(code: String): List<Slot> = synchronized(lock) {
        slots.filter {
            it.state == State.QUEUED &&
                app.wayout.proxy.ProxyLink.countryCodeOf(it.candidate.name).equals(code, ignoreCase = true)
        }
    }

    /** Records a pass measured outside the fill (a country retarget wave): the slot joins asleep, outside the fill quotas. */
    fun recordExternalPass(slot: Slot, delay: Long) {
        synchronized(lock) {
            slot.delayMs = delay
            slot.cached = false
            slot.consecutiveFailures = 0
            slot.verdictAtMs = System.currentTimeMillis()
            if (slot.state == State.QUEUED || slot.state == State.DEAD) slot.state = State.ASLEEP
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

    fun awakeSlots(): List<Slot> = synchronized(lock) { orderedAwakeLocked() }

    /** The awake set in serving order: the active config first, then pool order. */
    fun awakeSet(): List<ProxyCandidate> = awakeSlots().map { it.candidate }

    fun counts(): Map<String, String> = synchronized(lock) {
        mapOf(
            "awake" to slots.count { it.state == State.AWAKE }.toString(),
            "asleep" to slots.count { it.state == State.ASLEEP }.toString(),
            "queued" to slots.count { it.state == State.QUEUED }.toString(),
            "benched" to slots.count { it.state == State.BENCHED }.toString(),
            "dead" to slots.count { it.state == State.DEAD }.toString(),
        )
    }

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
            val wave = synchronized(lock) {
                if (firstLight != null) return firstLight
                takeWaveLocked()
            }
            if (wave.isEmpty()) return synchronized(lock) { firstLight }
            CoreManager.measureBatch(wave.map { it.candidate }, shouldStop = { firstLight != null || isStopped() }) { candidate, delay ->
                val slot = slotOf(candidate) ?: return@measureBatch
                onMeasured(slot, delay, isStopped)
            }
            synchronized(lock) { if (firstLight != null) return firstLight }
        }
    }

    /** Continues the fill behind the connection until 5 awake and 20 asleep are verified, then stops testing. */
    fun fillRest(isStopped: () -> Boolean) {
        while (true) {
            if (isStopped()) return
            val wave = synchronized(lock) {
                if (verifiedCountLocked() >= AWAKE_TARGET + ASLEEP_TARGET) return
                takeWaveLocked()
            }
            if (wave.isEmpty()) {
                LivingLog.log("POOL", "fill ended: candidate list exhausted", counts())
                return
            }
            CoreManager.measureBatch(wave.map { it.candidate }, shouldStop = isStopped) { candidate, delay ->
                val slot = slotOf(candidate) ?: return@measureBatch
                onMeasured(slot, delay, isStopped)
            }
        }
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

    private fun takeWaveLocked(): List<Slot> {
        val remaining = (AWAKE_TARGET + ASLEEP_TARGET) - verifiedCountLocked()
        if (remaining <= 0) return emptyList()
        val wave = ArrayList<Slot>()
        // A wave asks for a little more than the open quota, because some
        // candidates in it will fail; the batch is cancelled by the caller
        // the moment First Light lands.
        val want = minOf(queue.size, remaining + WAVE_SLACK)
        repeat(want) {
            if (queue.isEmpty()) return@repeat
            wave.add(queue.removeFirst())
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
                    slots.count { it.state == State.AWAKE } < AWAKE_TARGET -> {
                        slot.state = State.AWAKE
                        awakeChanged = true
                    }
                    slots.count { it.state == State.ASLEEP } < ASLEEP_TARGET -> {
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
        val slot = synchronized(lock) { active } ?: return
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
            val delay = CoreManager.measureOne(slot.candidate)
            if (delay > 0) {
                synchronized(lock) {
                    slot.consecutiveFailures = 0
                    slot.delayMs = delay
                    slot.cached = false
                    slot.verdictAtMs = System.currentTimeMillis()
                }
                LivingLog.log("POOL", "confirmation retest passed, config stays", mapOf("name" to slot.candidate.name, "delayMs" to delay.toString()))
                return
            }
            synchronized(lock) { slot.consecutiveFailures = 2 }
        }
        handleDeath(slot, isStopped)
    }

    private fun handleDeath(slot: Slot, isStopped: () -> Boolean) {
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
        // A chain failure never demotes a config until the entry is probed.
        if (!callbacks.probeEntry()) {
            synchronized(lock) {
                entryFrozen = true
                slot.consecutiveFailures = 0
            }
            LivingLog.log("POOL", "entry probe failed, verdicts frozen", mapOf("name" to slot.candidate.name))
            return
        }
        if (isStopped()) return
        var promoted: Slot? = null
        synchronized(lock) {
            slot.state = State.DEAD
            slot.delayMs = -1
            slot.verdictAtMs = now
            slot.recheckRound = 0
            slot.nextRecheckMs = now + RECHECK_LADDER_MS[0]
            if (active === slot) active = null
            promoted = refillOneLocked()
            if (active == null) active = promoted ?: orderedAwakeLocked().firstOrNull()
        }
        LivingLog.log(
            "POOL",
            "config declared dead, one refill ran",
            counts() + mapOf("dead" to slot.candidate.name, "promoted" to (promoted?.candidate?.name ?: "none")),
        )
        callbacks.onAwakeSetChanged()
        callbacks.onActiveChanged(synchronized(lock) { active })
    }

    /** Promotes the best asleep config into a free awake slot, or tests fresh candidates until one verifies. */
    private fun refillOneLocked(): Slot? {
        if (slots.count { it.state == State.AWAKE } >= AWAKE_TARGET) return null
        val asleep = slots.filter { it.state == State.ASLEEP }
        if (asleep.isNotEmpty()) {
            val best = asleep.minWithOrNull(poolOrder) ?: return null
            best.state = State.AWAKE
            return best
        }
        return null
    }

    /** Tests fresh candidates until one verifies into the free awake slot (fill-only pick). True when a slot was refilled. */
    fun refillByTesting(isStopped: () -> Boolean): Boolean {
        while (!isStopped()) {
            val wave = synchronized(lock) {
                if (slots.count { it.state == State.AWAKE } >= AWAKE_TARGET) return true
                takeWaveLocked().ifEmpty { return false }
            }
            var refilled = false
            CoreManager.measureBatch(wave.map { it.candidate }, shouldStop = isStopped) { candidate, delay ->
                val slot = slotOf(candidate) ?: return@measureBatch
                onMeasured(slot, delay, isStopped)
                synchronized(lock) {
                    if (slots.count { it.state == State.AWAKE } >= AWAKE_TARGET) refilled = true
                }
            }
            if (refilled) return true
        }
        return false
    }

    // ------------------------------------------------------------ rechecks

    /** One monitor tick of lifecycle upkeep: asleep expiry and due rechecks on the ladder. */
    fun runRechecks(isStopped: () -> Boolean) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            // Asleep verdicts expire after 6 h and requeue as cached history.
            for (slot in slots) {
                if (slot.state == State.ASLEEP && now - slot.verdictAtMs > ASLEEP_TTL_MS) {
                    slot.state = State.QUEUED
                    slot.cached = true
                    queue.addLast(slot)
                    LivingLog.log("POOL", "asleep verdict expired, requeued", mapOf("name" to slot.candidate.name))
                }
            }
        }
        val due = synchronized(lock) {
            slots.filter { (it.state == State.DEAD || it.state == State.BENCHED) && it.nextRecheckMs in 1..now }
        }
        for (slot in due) {
            if (isStopped()) return
            val delay = CoreManager.measureOne(slot.candidate)
            var changed = false
            synchronized(lock) {
                if (delay > 0) {
                    slot.delayMs = delay
                    slot.cached = false
                    slot.consecutiveFailures = 0
                    slot.verdictAtMs = System.currentTimeMillis()
                    slot.recheckRound = 0
                    if (slots.count { it.state == State.AWAKE } < AWAKE_TARGET) {
                        slot.state = State.AWAKE
                        changed = true
                    } else if (considerTakeoverLocked(slot)) {
                        changed = true
                    } else {
                        slot.state = State.ASLEEP
                    }
                    LivingLog.log("POOL", "recheck passed", mapOf("name" to slot.candidate.name, "delayMs" to delay.toString(), "state" to slot.state.name))
                } else {
                    slot.recheckRound = minOf(slot.recheckRound + 1, RECHECK_LADDER_MS.lastIndex)
                    slot.nextRecheckMs = System.currentTimeMillis() + RECHECK_LADDER_MS[slot.recheckRound]
                    LivingLog.log(
                        "POOL",
                        "recheck failed, ladder advanced",
                        mapOf("name" to slot.candidate.name, "round" to slot.recheckRound.toString()),
                    )
                }
            }
            if (changed) callbacks.onAwakeSetChanged()
        }
    }

    /**
     * Hiddify's stable-mode takeover: the challenger takes the slowest
     * awake slot only if challenger + max(30 ms, incumbent) beats the
     * incumbent (threshold 0 when the incumbent's result is cached), and
     * only after the 30 s minimum stay since the last takeover.
     */
    private fun considerTakeoverLocked(challenger: Slot): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastTakeoverMs < MIN_STAY_MS) return false
        val awake = slots.filter { it.state == State.AWAKE && it !== active }
        val incumbent = awake.maxByOrNull { it.effectiveDelay() } ?: return false
        val threshold = if (incumbent.cached) 0L else maxOf(TAKEOVER_TOLERANCE_MS, incumbent.effectiveDelay())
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
        incumbent.state = State.ASLEEP
        incumbent.verdictAtMs = now
        challenger.state = State.AWAKE
        lastTakeoverMs = now
        return true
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

    /** Marks a slot as the displayed active config (country retarget, promotion). */
    fun setActive(slot: Slot) {
        synchronized(lock) {
            if (slot.state == State.ASLEEP) {
                slot.state = State.AWAKE
                val overflow = slots.filter { it.state == State.AWAKE && it !== slot }
                    .maxByOrNull { it.effectiveDelay() }
                if (slots.count { it.state == State.AWAKE } > AWAKE_TARGET && overflow != null) {
                    overflow.state = State.ASLEEP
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
        synchronized(lock) { entryFrozen = false }
        LivingLog.log("POOL", "entry recovered, verdicts unfrozen")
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
        val countryA = if (targetCountry != null && a.exitCountry.equals(targetCountry, ignoreCase = true)) 0 else 1
        val countryB = if (targetCountry != null && b.exitCountry.equals(targetCountry, ignoreCase = true)) 0 else 1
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
