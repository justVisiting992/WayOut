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

    /**
     * The notification's own traffic numbers, published by the VPN
     * service's stats poll, the sole consumer of the core's traffic
     * counters (they reset as they are read, so no second reader may
     * exist): the formatted down and up rates and the session's down
     * and up totals. The main screen's speed and total widgets render
     * these exact components, two lines each, so the two surfaces can
     * never disagree. Blank until the first poll of a session.
     */
    @Volatile
    var trafficDownRate: String = ""

    @Volatile
    var trafficUpRate: String = ""

    @Volatile
    var trafficDownTotal: String = ""

    @Volatile
    var trafficUpTotal: String = ""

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
        if (narration?.startsWith("Testing") == true) {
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

    /** The Saved exits selection code, carried where a country code rides. */
    const val SAVED_CODE: String = PoolManager.SAVED_CODE

    /** True while the serving config is starred. */
    fun activeStarred(context: Context): Boolean {
        val raw = pool?.activeSlot()?.candidate?.raw ?: return false
        return SavedExits.isStarred(context, raw)
    }

    /** True while the serving config is the pinned exit. */
    fun activePinned(context: Context): Boolean {
        val raw = pool?.activeSlot()?.candidate?.raw ?: return false
        return SavedExits.pinned(context) == raw
    }

    private fun pinnedServing(context: Context): Boolean = activePinned(context)

    /**
     * Stars or unstars the serving config. Only meaningful connected
     * with a proven exit; returns the starred state after the toggle,
     * or null when there is nothing to star.
     */
    fun toggleStarActive(context: Context): Boolean? {
        if (phase != Phase.CONNECTED || exitIp.isEmpty()) return null
        val slot = pool?.activeSlot() ?: return null
        val starred = SavedExits.toggleStar(
            context,
            SavedExits.Saved(slot.candidate.raw, slot.candidate.name, exitIp, exitCountry),
        )
        pool?.setSavedRaws(SavedExits.raws(context))
        LivingLog.log(
            "POOL",
            if (starred) "exit starred" else "exit unstarred",
            mapOf("country" to exitCountry, "ip" to exitIp),
        )
        narrate(if (starred) "Exit saved" else "Exit removed from saved", StepKind.POOL)
        return starred
    }

    /**
     * Pins or unpins the serving config. While pinned, no automatic
     * path moves serving away from it. Returns the pinned state
     * after the toggle, or null when there is nothing to pin.
     */
    fun togglePinActive(context: Context): Boolean? {
        if (phase != Phase.CONNECTED || exitIp.isEmpty()) return null
        val slot = pool?.activeSlot() ?: return null
        val raw = slot.candidate.raw
        val nowPinned = SavedExits.pinned(context) != raw
        SavedExits.setPinned(context, if (nowPinned) raw else null)
        pool?.setPinned(if (nowPinned) raw else null)
        LivingLog.log(
            "POOL",
            if (nowPinned) "exit pinned" else "exit unpinned",
            mapOf("country" to exitCountry, "ip" to exitIp),
        )
        narrate(if (nowPinned) "Exit pinned" else "Exit unpinned", StepKind.POOL)
        return nowPinned
    }

    /** Clears the pin because the user is moving serving themselves. */
    private fun clearPin(context: Context, reason: String) {
        if (SavedExits.pinned(context) == null) return
        SavedExits.setPinned(context, null)
        pool?.setPinned(null)
        LivingLog.log("POOL", "pin cleared", mapOf("reason" to reason))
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
        // A selection change is the user moving serving: it clears
        // any pin before the retarget acts.
        clearPin(context, "selection change")
        val currentPool = pool
        // The pool's targeting follows the selection at once, connected or
        // not: ordering and refills aim at the new selection from here on,
        // including while a retarget is still proving its switch.
        currentPool?.setSavedRaws(SavedExits.raws(context))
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

    // ------------------------------------------------------------- routing

    /**
     * The routing preference (PattNG's Iran preset, on by default): read
     * at every serving config build, so a change lands on the next build
     * (the next connect, user switch or retarget rebuild).
     */
    fun routingEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ROUTING_ENABLED, true)

    fun setRoutingEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ROUTING_ENABLED, enabled).apply()
        LivingLog.log("APP", if (enabled) "routing turned on" else "routing turned off")
    }

    /**
     * Bypass LAN (PattNG's routingRulesetsBypassLan, on by default by
     * user ruling): the TUN routes only public address space, so
     * local network traffic never enters the tunnel. Read when the
     * VPN Builder is configured; changes land on the next connection.
     */
    fun bypassLan(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BYPASS_LAN, true)

    /** The saved theme mode id (DesignTokens.ThemeMode); system is the default. */
    fun appThemeId(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_APP_THEME, "system") ?: "system"

    /** Pure black dark: true-black canvas and cards, hairline borders. */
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

    /** The saved geo data source (a GeoAssets source id); the Iran source is the default. */
    fun geoSource(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GEO_SOURCE, GeoAssets.DEFAULT_SOURCE) ?: GeoAssets.DEFAULT_SOURCE

    fun setGeoSource(context: Context, source: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_GEO_SOURCE, source).apply()
        LivingLog.log("APP", "routing data source changed", mapOf("source" to source))
    }

    /** When the geo data was last refreshed by a download; 0 while the bundled data is in use. */
    fun geoUpdatedAt(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_GEO_UPDATED_AT, 0L)

    fun setGeoUpdatedAt(context: Context, atMs: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_GEO_UPDATED_AT, atMs).apply()
    }

    // ------------------------------------------------------- split tunneling

    /**
     * Split tunneling (PattNG's per-app system, off by default): read
     * when the VPN Builder is configured, so changes land on the next
     * connection.
     */
    fun perAppEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PER_APP_ENABLED, false)

    fun setPerAppEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PER_APP_ENABLED, enabled).apply()
        LivingLog.log("APP", if (enabled) "split tunneling turned on" else "split tunneling turned off")
    }

    /** The selected package names; empty until the user picks apps. The returned set is the store's own: copy it before changing it. */
    fun perAppSet(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_PER_APP_SET, emptySet()) ?: emptySet()

    fun setPerAppSet(context: Context, packages: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_PER_APP_SET, packages).apply()
        LivingLog.log("APP", "split tunneling selection changed", mapOf("apps" to packages.size.toString()))
    }

    /** Bypass mode: true means the selected apps skip the tunnel; false means only the selected apps use it. */
    fun perAppBypass(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PER_APP_BYPASS, false)

    fun setPerAppBypass(context: Context, bypass: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PER_APP_BYPASS, bypass).apply()
        LivingLog.log("APP", if (bypass) "split tunneling bypass mode on" else "split tunneling bypass mode off")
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
            narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
            return
        }
        val gen = sessionGen.get()
        userSwitchAtMs = System.currentTimeMillis()
        LivingLog.log(
            "POOL",
            "country retarget started",
            mapOf("from" to exitCountry.ifEmpty { "unproven" }, "to" to code, "actualExit" to exitCountry),
        )
        if (code == SAVED_CODE) {
            retargetSaved(context, currentPool, gen)
            return
        }
        narrate("Seeking $code exit", StepKind.POOL)
        // Branch 1: the pool already holds a proven exit for the country.
        var members = currentPool.countryMembers(code)
        if (members.isNotEmpty()) {
            LivingLog.log(
                "POOL",
                "country retarget: pool hit",
                mapOf("country" to code, "found" to members.size.toString()),
            )
            if (currentPool.switchToCountry(code) != null) {
                narrate("Country switched", StepKind.POOL, StepTone.GOOD)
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
                narrate("Testing ${Countries.nameOf(code)}", StepKind.TEST)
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
                narrate("Country switched", StepKind.POOL, StepTone.GOOD)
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
        narrate("No $code exit found", StepKind.POOL, StepTone.WARN)
        if (sessionAlive(gen)) ensureTopUp()
    }

    /**
     * The Saved exits retarget: the pool becomes exactly the starred
     * configs. A verified starred config switches serving at once;
     * otherwise the queued starred candidates are tested through the
     * entry and the first pass switches. No starred config working
     * keeps the old exit serving, honestly narrated, and the pool
     * targeting stays on Saved so refills only ever draw starred
     * candidates.
     */
    private fun retargetSaved(context: Context, currentPool: PoolManager, gen: Int) {
        narrate("Seeking saved exit", StepKind.POOL)
        currentPool.setSavedRaws(SavedExits.raws(context))
        if (currentPool.savedMembers().isNotEmpty()) {
            LivingLog.log(
                "POOL", "saved retarget: pool hit",
                mapOf("found" to currentPool.savedMembers().size.toString()),
            )
            if (currentPool.switchToSaved() != null) {
                narrate("Saved exit active", StepKind.POOL, StepTone.GOOD)
                if (sessionAlive(gen)) ensureTopUp()
                return
            }
        }
        val queued = currentPool.queuedSavedSlots().take(16)
        if (queued.isNotEmpty()) {
            LivingLog.log(
                "POOL", "saved retarget wave",
                mapOf("candidates" to queued.size.toString()),
            )
            narrate("Testing saved exits", StepKind.TEST)
            val fastPasses = java.util.concurrent.atomic.AtomicInteger(0)
            CoreManager.measureBatch(
                queued.map { it.candidate },
                shouldStop = { !sessionAlive(gen) || networkWaiting || fastPasses.get() >= 1 },
                deadlineMs = CoreManager.waveDeadlineMs(),
                deadlineFailsUnreported = false,
                lane = "wave",
            ) { candidate, delay ->
                val slot = currentPool.slotOf(candidate) ?: return@measureBatch
                if (delay > 0) {
                    fastPasses.incrementAndGet()
                    currentPool.recordExternalPass(slot, delay)
                } else {
                    currentPool.recordExternalFailure(slot)
                }
            }
            if (!sessionAlive(gen)) return
            if (currentPool.switchToSaved() != null) {
                narrate("Saved exit active", StepKind.POOL, StepTone.GOOD)
                if (sessionAlive(gen)) ensureTopUp()
                return
            }
        }
        LivingLog.log(
            "POOL",
            "saved retarget: no starred exit working, keeping the current exit",
            mapOf("actualExit" to exitCountry),
        )
        narrate("No saved exit working", StepKind.POOL, StepTone.WARN)
        if (sessionAlive(gen)) ensureTopUp()
    }

    // ------------------------------------------------- pool top-up, next exit

    private val topUpInFlight = AtomicBoolean(false)

    private val smartSweepInFlight = AtomicBoolean(false)

    @Volatile
    private var lastSweepStartedAtMs = 0L

    @Volatile
    private var lastIdleProbeAtMs = 0L

    /**
     * The smart probing sweep trigger: single-flight, off the heartbeat
     * thread, paused in the outage waiting state. Degraded beats and
     * the 10 minute Hiddify rhythm both land here; a sweep already
     * running absorbs the trigger instead of stacking measurements
     * beside live traffic.
     */
    private fun triggerSmartSweep(reason: String) {
        if (networkWaiting || phase != Phase.CONNECTED || stopped) return
        // Degraded triggers are rate-limited to the same 10 minute
        // cadence: at most one degraded sweep per interval.
        if (reason == "degraded-beat" &&
            System.currentTimeMillis() - lastSweepStartedAtMs < SWEEP_MIN_INTERVAL_MS
        ) {
            LivingLog.log(
                "POOL", "smart sweep not started, degraded rate limit",
                mapOf("reason" to reason),
            )
            return
        }
        // A sweep starts only in a quiet moment: its measurements
        // share the one Aether tunnel with user traffic, so a busy
        // trigger is dropped whole and the next rhythm retries.
        if (userTrafficBusy()) {
            LivingLog.log(
                "POOL", "smart sweep not started, user traffic flowing",
                mapOf("reason" to reason),
            )
            return
        }
        val currentPool = pool ?: return
        if (!smartSweepInFlight.compareAndSet(false, true)) {
            LivingLog.log("POOL", "smart sweep trigger absorbed, sweep already running", mapOf("reason" to reason))
            return
        }
        lastSweepStartedAtMs = System.currentTimeMillis()
        val gen = sessionGen.get()
        // Low priority, always: user packets and the heartbeat outrank
        // every sweep measurement, in the scheduler as in the design.
        Thread({
            try {
                if (sessionAlive(gen)) {
                    currentPool.runSmartSweep(
                        reason,
                        isMetered(),
                        trafficBusy = { userTrafficBusy() },
                    ) {
                        !sessionAlive(gen) || networkWaiting
                    }
                }
            } catch (e: Exception) {
                LivingLog.log("POOL", "smart sweep error", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
            } finally {
                smartSweepInFlight.set(false)
            }
        }, "wayout-smart-sweep").apply {
            priority = Thread.NORM_PRIORITY - 2
            start()
        }
    }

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
                    "Testing · ${currentPool.verifiedCount()} of " +
                        "${PoolManager.AWAKE_TARGET + PoolManager.ASLEEP_TARGET}",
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
     * When the user last asked for a switch (next exit or country
     * retarget). The awake-set callback rebuilds the serving core for
     * a switch inside this window, and only then: automatic pool
     * changes never rebuild it.
     */
    @Volatile
    private var userSwitchAtMs = 0L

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
                // Next exit is the user moving serving: it unpins.
                appContext?.let { clearPin(it, "next exit") }
                narrate("Switching exit", StepKind.CHAIN)
                userSwitchAtMs = System.currentTimeMillis()
                val outcome = currentPool.rotateActive(appContext)
                if (outcome !is PoolManager.RotateOutcome.Rotated) {
                    endNarration("Switching exit")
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
        narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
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
                    noteNetworkKey(context)
                    AetherSupervisor.ensureStarted(context)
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
                        narrate("Network back", StepKind.NET, StepTone.GOOD)
                        reverifyActiveOnce(currentPool, gen)
                        ensureTopUp()
                    } else {
                        if (!currentPool.entryFrozen) currentPool.openEntryEvent(0)
                        narrate("Entry issue, exits safe", StepKind.WARN)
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
        Diagnose.context = context.applicationContext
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
        noteNetworkKey(context)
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
        // The geo data ensure, on this same worker thread, so it has
        // finished or failed before any serving build can happen: the
        // routing rules name files the core stats in filesDir while
        // building its config, and the library never extracts its
        // bundled copies there. The downloads ride the Aether entry
        // that is already up. Routing off skips the ensure entirely;
        // CoreManager still checks the files at every serving build
        // and pauses routing when any are missing.
        if (routingEnabled(context)) {
            val geo = GeoAssets.ensure(context)
            when {
                !geo.allPresent -> LivingLog.log(
                    "APP",
                    "geo data ensure failed",
                    mapOf("fetched" to geo.fetched.joinToString(", ")),
                )
                geo.fetched.isNotEmpty() -> LivingLog.log(
                    "APP",
                    "geo data fetched",
                    mapOf("fetched" to geo.fetched.joinToString(", ")),
                )
                else -> LivingLog.log("APP", "geo data ready")
            }
            if (!sessionAlive(gen)) return AttemptOutcome.FAILED
        }
        setPhase(Phase.TESTING, "Testing configs")
        val rankedAll = PriorityRanker.rank(candidates)
        val selected = selectedCountryCode
        val ordered = when {
            selected == SAVED_CODE -> {
                // Saved exits: the pool is exactly the starred
                // configs present in the list, nothing else.
                val starred = SavedExits.raws(context)
                val only = rankedAll.filter { it.raw in starred }
                LivingLog.log(
                    "POOL",
                    "saved exits pool applied",
                    mapOf("starred" to starred.size.toString(), "inList" to only.size.toString()),
                )
                only
            }
            selected != null -> {
                val (flagged, rest) = rankedAll.partition {
                    ProxyLink.countryCodeOf(it.name).equals(selected, ignoreCase = true)
                }
                LivingLog.log(
                    "POOL",
                    "country prefilter applied",
                    mapOf("country" to selected, "flagged" to flagged.size.toString()),
                )
                flagged + rest
            }
            else -> rankedAll
        }
        // A pinned exit still in the eligible set leads the pool, so
        // the pin survives disconnect and reconnect.
        val pinnedRaw = SavedExits.pinned(context)
        val poolOrder = if (pinnedRaw != null && ordered.any { it.raw == pinnedRaw }) {
            ordered.sortedByDescending { it.raw == pinnedRaw }
        } else {
            ordered
        }
        val newPool = PoolManager(poolOrder, selected, poolCallbacks)
        newPool.setSavedRaws(SavedExits.raws(context))
        newPool.setPinned(pinnedRaw)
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
        if (!CoreManager.startServing(newPool.awakeSet(), routingEnabled(context))) {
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
                if (proofAttempt == 1) "Proving exit" else "Proving exit again",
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
                        "Testing · ${currentPool.verifiedCount()} of " +
                            "${PoolManager.AWAKE_TARGET + PoolManager.ASLEEP_TARGET}",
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
            if (selected == SAVED_CODE && sessionAlive(gen)) {
                val activeRaw = currentPool.activeSlot()?.candidate?.raw
                if (activeRaw == null || activeRaw !in SavedExits.raws(context)) {
                    retargetCountry(context, currentPool, selected)
                }
            } else if (selected != null && sessionAlive(gen) && !exitCountry.equals(selected, ignoreCase = true)) {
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
     * Every 6th beat (60 s) carries the full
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
        heartbeatFailures = 0
        entryWasDown = false
        lastTrafficPps = 0
        prevBeatCounterTotal = -1
        prevBeatCounterAtMs = 0
        lastCounterCheckTotal = -1
        lastCounterCheckAtMs = 0
        val thread = Thread({ heartbeatLoop(context, gen) }, "wayout-heartbeat")
        heartbeatThread = thread
        thread.start()
    }

    private fun heartbeatLoop(context: Context, gen: Int) {
        var beat = 0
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
                    beatOnce(context, gen)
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
                // Hiddify cadence: its urlTestInterval defaults to
                // 10 minutes, and WayOut probes share the one Aether
                // tunnel, so the sweep rhythm is at least as rare.
                if (beat % SWEEP_EVERY_BEATS == 0) {
                    triggerSmartSweep("periodic-10m")
                }
                if (System.currentTimeMillis() - lastSessionSummaryMs >= SESSION_SUMMARY_PERIOD_MS) {
                    lastSessionSummaryMs = System.currentTimeMillis()
                    logSessionSummary("periodic")
                }
                // The rest of the period passes in short ticks that
                // only refresh the listeners (the notification's speed
                // poll and the panel): the probe itself stays faint,
                // the displays stay live.
                var remaining = HEARTBEAT_PERIOD_MS - (System.currentTimeMillis() - beatStart)
                while (remaining > 0 && sessionAlive(gen) && phase == Phase.CONNECTED && !networkWaiting) {
                    val slice = minOf(LISTENER_TICK_MS, remaining)
                    try {
                        Thread.sleep(slice)
                    } catch (e: InterruptedException) {
                        return
                    }
                    remaining -= slice
                    fireStateListener()
                }
            }
        } finally {
            heartbeatRunning.set(false)
        }
    }

    // The last beat's TUN counter total, read by the summary's rate math.
    @Volatile
    private var lastBeatCounterTotal = -1L

    // User traffic rate from the beat-to-beat TUN counter delta, the
    // smart sweep's yield signal: probing never competes with packets
    // the user is actually moving. -1 total (Hev bridge, counters
    // unreadable) leaves the rate at zero and the sweep unyielded,
    // because there is no honest signal to yield on there. The
    // serving stats query is never touched for this: it resets on
    // read and belongs to the notification alone.
    @Volatile
    private var lastTrafficPps = 0L
    private var prevBeatCounterTotal = -1L
    private var prevBeatCounterAtMs = 0L

    // The fresh-counter baseline for userTrafficBusy: the last TUN
    // total it read and when, so each gate check measures the flow
    // since the previous check instead of trusting the 10 s beat
    // average, which reacts a full beat late.
    @Volatile
    private var lastCounterCheckTotal = -1L
    @Volatile
    private var lastCounterCheckAtMs = 0L

    /**
     * True while user traffic is actively flowing through the TUN.
     * Reads the counters fresh on every call and rates the delta
     * since the previous check; the beat average is only the
     * fallback when counters are unreadable (the Hev bridge).
     */
    private fun userTrafficBusy(): Boolean {
        val total = tunPacketTotal()
        if (total < 0) return lastTrafficPps > TRAFFIC_BUSY_PPS
        val nowMs = System.currentTimeMillis()
        val prevTotal = lastCounterCheckTotal
        val prevAtMs = lastCounterCheckAtMs
        lastCounterCheckTotal = total
        lastCounterCheckAtMs = nowMs
        if (prevTotal < 0 || total < prevTotal || nowMs <= prevAtMs) {
            return lastTrafficPps > TRAFFIC_BUSY_PPS
        }
        val pps = (total - prevTotal) * 1000 / (nowMs - prevAtMs)
        return pps > TRAFFIC_BUSY_PPS
    }

    /** Consecutive failed chain probes; the second earns one diagnosis run. */
    @Volatile
    private var heartbeatFailures = 0
    private var healthyVerdictStreak = 0

    /** An entry-down verdict is open: the next passing beat re-proves the exit once. */
    @Volatile
    private var entryWasDown = false

    /**
     * The heartbeat, corrected to its intended shape (the user's
     * ruling, 2026-12-10): once a config is chosen and serving, this is
     * all that runs. One small fetch through the whole serving chain
     * every [HEARTBEAT_PERIOD_MS]: it answers whether the connection
     * is up, and nothing else happens on a pass. A single failure is
     * only counted. The second failure in a row earns one run of the
     * diagnosis ladder, which names the part of the chain at fault
     * (network, entry, chain, exit), and each verdict has exactly one
     * bounded consequence, none of which stops or restarts the serving
     * core:
     *
     * - network down: the outage waiting state owns it (the platform
     *   watcher confirms and resumes); the heartbeat just narrates it.
     * - entry down: nothing structural. Aether reconnects on its own,
     *   PattNG's way; when the chain answers again, the exit is
     *   re-proved once.
     * - chain or exit down: the pool's own failure path retires the
     *   active config in its bookkeeping (with its confirmation
     *   retest); the pool rotates to a spare and serving rebuilds
     *   onto it, and the re-proof that follows the
     *   pool's rotation reports the exit actually serving.
     *
     * The beat also feeds the smart probing system: every pass lands
     * in the active config's delay history, a degraded beat triggers
     * one bounded challenger sweep, and the 10 minute cadence runs
     * the periodic sweep (awake spares, asleep and queued challengers,
     * ladder rechecks). Sweeps adjust pool membership through the
     * Hiddify takeover rule and never restart the serving core while
     * it can serve the active config.
     */
    private fun beatOnce(context: Context, gen: Int) {
        val currentPool = pool ?: return
        // The TUN counter total still feeds the summary's packet rate.
        // No stall verdict is taken from it: at idle the counters
        // legitimately rest, and the chain probe below is the traffic
        // proof that matters.
        lastBeatCounterTotal = tunPacketTotal()
        val counterNowMs = System.currentTimeMillis()
        // Traffic is proof: TUN counters advancing since the last
        // beat mean user packets are crossing the whole chain right
        // now. That proves the chain better than any probe fetch,
        // and the probe would only compete with those packets
        // inside the one Aether tunnel.
        val trafficFlowed = lastBeatCounterTotal >= 0 && prevBeatCounterTotal >= 0 &&
            lastBeatCounterTotal > prevBeatCounterTotal
        if (lastBeatCounterTotal >= 0 && prevBeatCounterTotal >= 0 &&
            lastBeatCounterTotal >= prevBeatCounterTotal && counterNowMs > prevBeatCounterAtMs
        ) {
            lastTrafficPps = (lastBeatCounterTotal - prevBeatCounterTotal) * 1000 /
                (counterNowMs - prevBeatCounterAtMs)
        } else if (lastBeatCounterTotal < 0) {
            lastTrafficPps = 0
        }
        prevBeatCounterTotal = lastBeatCounterTotal
        prevBeatCounterAtMs = counterNowMs
        if (lastBeatCounterTotal >= 0) {
            lastCounterCheckTotal = lastBeatCounterTotal
            lastCounterCheckAtMs = counterNowMs
        }
        // A dead Aether process cannot reconnect itself: it is
        // restarted once, off this thread. The one piece of the old
        // beat's entry watch that stays.
        if (!AetherSupervisor.isRunning()) {
            if (entryRestartInFlight.compareAndSet(false, true)) {
                Thread({
                    try {
                        if (sessionAlive(gen)) probeEntry()
                    } finally {
                        entryRestartInFlight.set(false)
                    }
                }, "wayout-entry-restart").start()
            }
            return
        }
        if (trafficFlowed) {
            // The beat passes on the traffic itself: no probe fetch,
            // the last known delay stays on screen, and no synthetic
            // delay enters the history or the summary window.
            // Cleanness scoring also defers to an idle beat.
            heartbeatFailures = 0
            healthyVerdictStreak = 0
            if (entryWasDown) {
                entryWasDown = false
                refreshExitProof("entry recovered")
            }
            return
        }
        // Idle probe sub-sampled to Hiddify rarity: at most one
        // probe fetch per minute while idle. The 10 s beat tick
        // still runs for counters and diagnosis timing.
        val probeNowMs = System.currentTimeMillis()
        if (probeNowMs - lastIdleProbeAtMs < IDLE_PROBE_MIN_INTERVAL_MS) return
        lastIdleProbeAtMs = probeNowMs
        val delay = CoreManager.measureServingDelay()
        if (delay > 0) {
            heartbeatFailures = 0
            healthyVerdictStreak = 0
            pingMs = delay
            synchronized(beatStatsLock) { beatDelayWindow.add(delay) }
            // Every pass feeds the active config's own delay history.
            // A degraded beat (far above its own median) is a pass
            // that asks for one bounded challenger sweep through the
            // normal takeover rule; serving is never disturbed by it.
            val active = currentPool.activeSlot()
            if (active != null && currentPool.onActiveBeatPass(active, delay)) {
                synchronized(beatStatsLock) { degradedBeatsInWindow++ }
                triggerSmartSweep("degraded-beat")
            }
            if (entryWasDown) {
                entryWasDown = false
                refreshExitProof("entry recovered")
            }
            if (exitProven && scoredForIp != exitIp) scorePendingClean()
            return
        }
        heartbeatFailures++
        if (heartbeatFailures < 2) return
        heartbeatFailures = 0
        val verdict = Diagnose.diagnose(currentPool.activeSlot()?.candidate)
        LivingLog.log(
            "NET",
            "heartbeat diagnosis: ${verdict.layer}",
            mapOf("delayMs" to verdict.delayMs.toString()),
        )
        when (verdict.layer) {
            Diagnose.Layer.NETWORK_DOWN -> narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
            Diagnose.Layer.ENTRY_DOWN -> {
                entryWasDown = true
                // PattNG exactly: the session core stays up and
                // Aether reconnects itself to the pinned endpoint
                // with the same recipe. No respawn, no rotation.
                narrate("Entry issue, exits safe", StepKind.WARN)
            }
            Diagnose.Layer.CHAIN_DOWN, Diagnose.Layer.EXIT_DOWN -> {
                if (pinnedServing(context)) {
                    // The pin holds serving through a flagged-down
                    // verdict. Entry recovery above still runs, and
                    // the next passing beat re-proves as usual.
                    LivingLog.log(
                        "NET",
                        "heartbeat verdict held by pin, serving stays",
                        mapOf("layer" to verdict.layer.name),
                    )
                    narrate("Pinned exit kept", StepKind.WARN)
                } else {
                    currentPool.onActiveFailure { !sessionAlive(gen) || networkWaiting }
                }
            }
            Diagnose.Layer.HEALTHY -> {
                // Serving probe failed twice, test instance healthy:
                // the serving instance itself is dead while the config
                // lives (user log 2026-12-11, 20 minute stall cleared
                // only by a user rebuild). First time may be a bad
                // moment; second time rebuild serving on same active.
                healthyVerdictStreak++
                if (healthyVerdictStreak >= 2) {
                    healthyVerdictStreak = 0
                    LivingLog.log("CHAIN", "serving dead but config healthy, rebuilding serving")
                    narrate("Reconnecting exit", StepKind.WARN)
                    CoreManager.startServing(
                        currentPool.awakeSet(),
                        appContext?.let { routingEnabled(it) } ?: true,
                    )
                }
            }
        }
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
            noteNetworkKey(context)
            if (AetherSupervisor.ensureStarted(context)) {
                return Diagnose.entryAnswers()
            }
        }
        return false
    }

    /**
     * Names the current network for the supervisor's learned store: the
     * cellular operator (IR-MCI, Irancell) on mobile data, the Wi-Fi
     * name when the system lets us read it, else the bare transport.
     * The supervisor keeps one winning fingerprint and SNI per name,
     * which is the per-network learning the entry rotation runs on.
     */
    private fun noteNetworkKey(context: Context) {
        AetherSupervisor.networkKey = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            // The underlying network, never the VPN itself: while the
            // tunnel is up the active network is WayOut's own VPN,
            // which carries neither cellular nor Wi-Fi transport and
            // keyed every learned winner under "other".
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

    /**
     * Network change while connected: PattNG's handover rule, the Aether
     * half of its in-place reload. Its NetworkMonitor claims a handover
     * about a second after the default network changes and the reload
     * restarts the Aether core fresh on the new network, because the old
     * tunnel's connection belongs to the network that is gone. WayOut's
     * earlier path only re-probed and waited for the old process to
     * notice and rescan in place, which the 2026-12-10 01:01 log showed
     * taking minutes. A greeting that still answers proves the entry
     * survived the change, and then nothing is touched beyond one
     * re-verification of the active config.
     */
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
                val greeting = AetherSupervisor.probeGreeting(3_000)
                LivingLog.log("NET", "entry re-probe after network change", mapOf("greeting" to greeting.toString()))
                if (!sessionAlive(gen)) return@Thread
                if (greeting) {
                    reverifyActiveOnce(currentPool, gen)
                    return@Thread
                }
                val context = appContext ?: return@Thread
                LivingLog.log("NET", "network changed, restarting entry on the new network")
                noteNetworkKey(context)
                if (AetherSupervisor.start(context) && sessionAlive(gen)) {
                    currentPool.onEntryRecovered()
                    reverifyActiveOnce(currentPool, gen)
                    ensureTopUp()
                } else {
                    if (!sessionAlive(gen)) return@Thread
                    LivingLog.log("NET", "entry restart after network change failed, verdicts frozen")
                    if (!currentPool.entryFrozen) currentPool.openEntryEvent(0)
                    narrate("Entry issue, exits safe", StepKind.WARN)
                }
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
        // A landed proof also closes a user switch whose new exit is
        // the same IP as the old one: sibling configs in the list share
        // exit servers, so no "New exit active" caption fires, and
        // without this the line sat on "Switching exit"
        // forever while the tunnel worked (device log 2026-12-10
        // 00:17:38, Vision 03 to Vision 08, both exiting
        // 47.253.226.114). endNarration only fires while that caption
        // is still the current one, so this is a no-op everywhere else.
        endNarration("Switching exit")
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
        // first 10 minute sweep) instead of joining the post-connect burst,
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
     * pending. Called by the heartbeat sweep and by proofs landing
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
        // No metered gate on the serving exit's score: one fetch per
        // exit IP, cached 30 days, and the user ruled the score must
        // work automatically. The metered deferral left it pending
        // forever on cellular, so only Check now ever scored.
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
            narrate("Checking cleanness", StepKind.CLEAN)
            val result = Cleanness.resultFor(context, ip, CoreManager.SOCKS_PORT, force = true)
            if (result == null) {
                LivingLog.log("CLEAN", "on-demand check failed, exit stays unscored", mapOf("ip" to ip))
                endNarration("Checking cleanness")
                return@Thread
            }
            if (sessionAlive(gen) && ip == exitIp) applyCleanResult(result, ip, exitCountry)
        }, "wayout-clean-now").start()
    }

    /** Bettbox cleanness for the proven exit, plus the D6 country agreement between the trace and the cleanness page. */
    private fun scoreExit(context: Context, proof: CoreManager.ExitProof) {
        narrate("Checking cleanness", StepKind.CLEAN)
        val result = Cleanness.resultFor(context, proof.ip, CoreManager.SOCKS_PORT) ?: run {
            LivingLog.log("CLEAN", "exit unscored, will retry later", mapOf("ip" to proof.ip))
            if (proof.ip == exitIp) pendingCleanProof = proof
            endNarration("Checking cleanness")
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
                            "Exit down, switching",
                            "Exit blocked, switching",
                            "Switching exit",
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
            // PattNG's rule, and the fix for the restart churn: the
            // serving core is never restarted because the pool's
            // membership changed on its own. The running config
            // carries the active outbound directly, so spare churn
            // around it changes nothing on the wire. A rebuild
            // happens only when the
            // user asked for a switch (next exit, country retarget:
            // PattNG restarts for a profile switch too, and the switch
            // is the user's own act), or when the config cannot serve
            // the pool's active config at all, which means the traffic
            // it would interrupt is already broken.
            val now = System.currentTimeMillis()
            val userAsked = now - userSwitchAtMs < USER_SWITCH_WINDOW_MS
            if (userAsked) userSwitchAtMs = 0L
            val members = CoreManager.servingMembers()
            val active = currentPool.activeSlot()?.candidate
            val activeServed = active != null && members.any { it.name == active.name }
            val aliveNames = currentPool.awakeSet().map { it.name }.toMutableSet()
            active?.let { aliveNames.add(it.name) }
            val anyAlive = members.any { it.name in aliveNames }
            if (!userAsked && activeServed && anyAlive) {
                LivingLog.log(
                    "CHAIN",
                    "awake set changed, serving core left running",
                    mapOf("awake" to currentPool.awakeSet().joinToString(", ") { it.name }),
                )
                return
            }
            LivingLog.log(
                "CHAIN",
                if (userAsked) "serving rebuilt for a user switch" else "serving config cannot serve the active config, rebuilding",
                mapOf("awake" to currentPool.awakeSet().joinToString(", ") { it.name }),
            )
            CoreManager.startServing(
                currentPool.awakeSet(),
                appContext?.let { routingEnabled(it) } ?: true,
            )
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
                Diagnose.Layer.NETWORK_DOWN -> narrate("Network down, waiting", StepKind.NET, StepTone.WARN)
                Diagnose.Layer.ENTRY_DOWN -> narrate("Entry issue, exits safe", StepKind.WARN)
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

    /**
     * Zeptun's own counters and ZedSecure's carrying verdict, read at the
     * proof moment the plan fixes. The indices are Zeptun v1.1.3's
     * ZeptunStats field order after version and workers, which is what
     * nativeCounter indexes (its JNI bridge and Android wiki): 0
     * rx_packets, 2 tx_packets, 12 tcp_active, 13 tcp_opened, 14
     * tcp_closed, 15 tcp_reset, 16 tcp_retransmits, 17
     * tcp_connect_failed, 19 udp_active, 20 udp_opened, 28
     * upstream_rx_bytes, 29 upstream_tx_bytes. ZedSecure reads 15 and 19
     * for opened and failed; in the v1.1.3 layout WayOut bundles those
     * slots are tcp_reset and udp_active, so its indices are not copied.
     */
    fun zeptunCarrying(): Boolean {
        val rx = counter(0)
        val tx = counter(2)
        val opened = counter(13)
        val failed = counter(17)
        logZeptunCounters()
        if (rx <= 0) return true
        if (tx > 0) return true
        return opened > 0 && failed < opened
    }

    /** One living-log line with the bridge counters that say whether app traffic really crossed. */
    fun logZeptunCounters() {
        LivingLog.log(
            "TUN",
            "zeptun counters",
            mapOf(
                "rx" to counter(0).toString(),
                "tx" to counter(2).toString(),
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
        "rx=${counter(0)} tx=${counter(2)} tcp=${counter(13)} failed=${counter(17)}"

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
        // The bridge's final counters, while they are still this
        // session's own: whether app TCP really opened and crossed.
        if (counter(0) >= 0) logZeptunCounters()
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

    /**
     * The list body from the network: through the MASQUE tunnel only.
     * No direct fallback: if the tunnel is not working the app is not
     * working, and a non-chained fetch must never happen (user ruling,
     * 2026-12-11). A failed tunnel fetch returns null and the
     * cache-first caller serves the cached list. No cache logic here.
     */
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
        LivingLog.log("LIST", "tunnel fetch failed, no direct fallback, cache serves")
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
    private const val KEY_ROUTING_ENABLED = "routing_enabled"
    private const val KEY_BYPASS_LAN = "bypass_lan"
    private const val KEY_APP_THEME = "app_theme"
    private const val KEY_PURE_BLACK = "pure_black"
    private const val KEY_GEO_SOURCE = "geo_source"
    private const val KEY_GEO_UPDATED_AT = "geo_updated_at"
    private const val KEY_PER_APP_ENABLED = "per_app_enabled"
    private const val KEY_PER_APP_SET = "per_app_set"
    private const val KEY_PER_APP_BYPASS = "per_app_bypass"
    private const val TUNNEL_SETTLE_MS = 60_000L
    private const val NETWORK_CHANGE_GUARD_MS = 10_000L
    private const val ESTABLISHMENT_GUARD_MS = 10_000L
    private const val LIST_STALE_MS = 24L * 60 * 60 * 1000
    private const val HEARTBEAT_PERIOD_MS = 10_000L

    /**
     * TUN packets per second above which user traffic counts as
     * actively flowing and the smart sweep yields or does not
     * start. Deliberately low: any meaningful flow outranks every
     * probe, because sweep measurements share the one Aether
     * MASQUE tunnel with user traffic.
     */
    private const val TRAFFIC_BUSY_PPS = 10L
    private const val LISTENER_TICK_MS = 2_000L
    private const val SUMMARY_EVERY_BEATS = 6

    /** Hiddify urlTestInterval default: 10 minutes, 60 beats. */
    private const val SWEEP_EVERY_BEATS = 60
    private const val SWEEP_MIN_INTERVAL_MS = 600_000L
    private const val IDLE_PROBE_MIN_INTERVAL_MS = 60_000L
    private const val WATCHDOG_PERIOD_MS = 5_000L
    private const val WATCHDOG_STALE_MS = 45_000L
    private const val SESSION_SUMMARY_PERIOD_MS = 600_000L
    private const val USER_SWITCH_WINDOW_MS = 30_000L

    /** How long a lost network must stay lost before the outage waiting state engages. */
    private const val OUTAGE_CONFIRM_MS = 3_000L

    /** The narration history cap: the session's most recent steps. */
    private const val HISTORY_CAP = 120
}
