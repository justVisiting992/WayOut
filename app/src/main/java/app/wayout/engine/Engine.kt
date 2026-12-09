package app.wayout.engine

import android.content.Context
import app.wayout.proxy.Countries
import app.wayout.proxy.PriorityRanker
import app.wayout.proxy.ProxyCandidate
import app.wayout.proxy.ProxyLink
import dev.zeptun.Zeptun
import java.io.File
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The connect sequence, in the order the plan fixes: entry first, list
 * second, configs third. Aether needs no config, so the list is fetched
 * through its tunnel, which also serves users for whom the GitHub address
 * itself is blocked. The first verified config serves at once (First
 * Light); the pool then fills to 5 awake and 20 asleep behind the
 * connection, the exit is proven by trace fetches through the serving
 * SOCKS, and a monitor keeps the pool's lifecycle rules running: a dead
 * active config is replaced by exactly one refill, a sick entry freezes
 * verdicts instead, and a network change costs one entry probe and one
 * re-verification, never a rescan.
 */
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

    private fun setPhase(p: Phase, status: String) {
        phase = p
        statusLine = status
        LivingLog.log("APP", "phase $p", mapOf("status" to status))
    }

    fun isStopped(): Boolean = stopped

    // ------------------------------------------------------------- country

    fun loadSelection(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        selectedCountryCode = prefs.getString(KEY_COUNTRY, null)
    }

    fun setCountry(context: Context, code: String?) {
        selectedCountryCode = code
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_COUNTRY, code).apply()
        LivingLog.log("POOL", "country selection changed", mapOf("country" to (code ?: "automatic")))
        val currentPool = pool
        if (code != null && currentPool != null && phase == Phase.CONNECTED) {
            Thread({ retargetCountry(context.applicationContext, currentPool, code) }, "wayout-country").start()
        }
    }

    private fun retargetCountry(context: Context, currentPool: PoolManager, code: String) {
        // Proven members first: no new traffic if the pool already holds one.
        var members = currentPool.countryMembers(code)
        if (members.isEmpty()) {
            for (slot in currentPool.awakeSlots()) {
                if (stopped) return
                if (slot.exitCountry.isEmpty()) currentPool.proveCountry(context, slot)
            }
            members = currentPool.countryMembers(code)
        }
        if (members.isEmpty()) {
            // Test a bounded wave of name-flagged candidates, then prove them.
            val flagged = currentPool.queuedCountrySlots(code).take(16)
            if (flagged.isNotEmpty()) {
                LivingLog.log("POOL", "country retarget wave", mapOf("country" to code, "candidates" to flagged.size.toString()))
                CoreManager.measureBatch(flagged.map { it.candidate }, shouldStop = { stopped }) { candidate, delay ->
                    val slot = currentPool.slotOf(candidate) ?: return@measureBatch
                    if (delay > 0) currentPool.recordExternalPass(slot, delay) else currentPool.recordExternalFailure(slot)
                }
                for (slot in flagged) {
                    if (stopped) return
                    if (slot.state == PoolManager.State.ASLEEP && slot.exitCountry.isEmpty()) {
                        currentPool.proveCountry(context, slot)
                    }
                }
                members = currentPool.countryMembers(code)
            }
        }
        val member = members.firstOrNull()
        if (member == null) {
            LivingLog.log(
                "POOL",
                "selected country has no proven working config, priority pool fallback",
                mapOf("country" to code, "actualExit" to exitCountry),
            )
            return
        }
        LivingLog.log("POOL", "country retargeted", mapOf("country" to code, "name" to member.candidate.name))
        currentPool.setActive(member)
        refreshExitProof("country retarget")
    }

    // -------------------------------------------------------------- prepare

    /** Runs the pre-TUN stages. Returns true when the serving core is up on the First Light config. */
    fun prepare(context: Context): Boolean {
        stopped = false
        appContext = context.applicationContext
        LivingLog.init(context)
        loadSelection(context)
        setPhase(Phase.ENTRY, "Connecting entry")
        CoreManager.init(context)
        if (!AetherSupervisor.start(context)) {
            if (!stopped) setPhase(Phase.FAILED, "Entry down")
            return false
        }
        if (stopped) return false
        setPhase(Phase.LIST, "Fetching list")
        val body = fetchList(context)
        if (body == null) {
            setPhase(Phase.FAILED, "No list")
            AetherSupervisor.stop()
            return false
        }
        val candidates = ProxyLink.parseAll(body)
        LivingLog.log("LIST", "candidates parsed", mapOf("count" to candidates.size.toString()))
        if (candidates.isEmpty()) {
            setPhase(Phase.FAILED, "No configs")
            AetherSupervisor.stop()
            return false
        }
        if (stopped) return false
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
        val first = newPool.fillUntilFirstLight { stopped }
        if (first == null) {
            if (!stopped) setPhase(Phase.FAILED, "No working config")
            AetherSupervisor.stop()
            return false
        }
        activeName = first.candidate.name
        pingMs = first.delayMs
        if (!CoreManager.startServing(newPool.awakeSet())) {
            setPhase(Phase.FAILED, "Core failed")
            AetherSupervisor.stop()
            return false
        }
        setPhase(Phase.PROVING, "Proving exit")
        // Attempt 1 of the exit proof; the retries run after the TUN is up.
        CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 20_000)?.let { applyExitProof(it) }
        setPhase(Phase.CONNECTED, "Connected")
        return true
    }

    /** Called by the service once the TUN bridge is up: proof retries, the background fill, and the monitor. */
    fun onTunUp(context: Context) {
        val currentPool = pool ?: return
        Thread({
            // Exit proof retries with growing timeouts (attempts 2 and 3).
            val timeouts = longArrayOf(30_000L, 45_000L)
            var attempt = 1
            for (timeout in timeouts) {
                if (stopped || exitProven) break
                attempt++
                Thread.sleep(2_000)
                LivingLog.log("CHAIN", "exit proof retry", mapOf("attempt" to attempt.toString(), "timeoutMs" to timeout.toString()))
                CoreManager.fetchTrace(CoreManager.SOCKS_PORT, timeout.toInt())?.let { applyExitProof(it) }
            }
            if (!exitProven) LivingLog.log("CHAIN", "exit proof still unproven after retries")
        }, "wayout-proof").start()
        Thread({
            currentPool.fillRest { stopped }
            // Prove the awake set's countries through their own chains, so a
            // later country selection can be served from the pool at once.
            for (slot in currentPool.awakeSlots()) {
                if (stopped) break
                if (slot.exitCountry.isEmpty()) currentPool.proveCountry(context, slot)
            }
            val selected = selectedCountryCode
            if (selected != null && !exitCountry.equals(selected, ignoreCase = true)) {
                retargetCountry(context, currentPool, selected)
            }
        }, "wayout-fill").start()
        Thread({ monitorLoop(context) }, "wayout-monitor").start()
    }

    // -------------------------------------------------------------- monitor

    private fun monitorLoop(context: Context) {
        while (!stopped && phase == Phase.CONNECTED) {
            try {
                Thread.sleep(MONITOR_PERIOD_MS)
            } catch (e: InterruptedException) {
                return
            }
            if (stopped || phase != Phase.CONNECTED) return
            val currentPool = pool ?: return
            LivingLog.log(
                "APP",
                "heartbeat",
                currentPool.counts() + mapOf(
                    "active" to activeName,
                    "exit" to exitIp,
                    "tun" to zeptunStatsLine(),
                ),
            )
            currentPool.runRechecks { stopped }
            if (currentPool.entryFrozen) {
                if (probeEntry()) {
                    currentPool.onEntryRecovered()
                    reverifyActiveOnce(currentPool)
                }
                continue
            }
            val delay = CoreManager.measureServingDelay()
            if (delay > 0) {
                pingMs = delay
            } else {
                LivingLog.log("POOL", "serving health check failed, running the death path")
                currentPool.onActiveFailure { stopped }
                if (!stopped && currentPool.awakeCount() < PoolManager.AWAKE_TARGET) {
                    currentPool.refillByTesting { stopped }
                }
                if (!stopped) refreshExitProof("after refill")
            }
        }
    }

    /** One re-verification of the active config (network change, entry recovery): a single measurement, never a rescan. */
    private fun reverifyActiveOnce(currentPool: PoolManager) {
        val active = currentPool.activeSlot() ?: return
        val delay = CoreManager.measureOne(active.candidate)
        if (delay > 0) {
            pingMs = delay
            LivingLog.log("NET", "active config re-verified", mapOf("name" to active.candidate.name, "delayMs" to delay.toString()))
        } else {
            LivingLog.log("NET", "active config failed re-verification", mapOf("name" to active.candidate.name))
            currentPool.onActiveFailure { stopped }
        }
    }

    /**
     * The entry probe the pool's fault discipline asks for: the greeting on
     * a held connection, plus a real payload (a trace fetch) through the
     * entry alone. A dead Aether process is restarted once.
     */
    fun probeEntry(): Boolean {
        val greeting = AetherSupervisor.probeGreeting(10_000)
        val payload = greeting && CoreManager.fetchTrace(AetherSupervisor.PORT, 15_000) != null
        LivingLog.log(
            "ENTRY",
            "entry probe",
            mapOf("greeting" to greeting.toString(), "payload" to payload.toString()),
        )
        if (payload) return true
        val context = appContext ?: return false
        if (!AetherSupervisor.isRunning()) {
            LivingLog.log("ENTRY", "aether process is dead, restarting it")
            if (AetherSupervisor.start(context)) {
                return AetherSupervisor.probeGreeting(10_000) &&
                    CoreManager.fetchTrace(AetherSupervisor.PORT, 15_000) != null
            }
        }
        return false
    }

    /** Network change while connected (plan M5): entry re-probe and one re-verification of the active config. Never a rescan. */
    fun onNetworkChanged() {
        if (phase != Phase.CONNECTED || stopped) return
        val now = System.currentTimeMillis()
        if (now - lastNetworkChangeMs < NETWORK_CHANGE_GUARD_MS) return
        lastNetworkChangeMs = now
        val currentPool = pool ?: return
        LivingLog.log("NET", "network changed, short recovery path")
        Thread({
            val greeting = AetherSupervisor.probeGreeting(10_000)
            LivingLog.log("NET", "entry re-probe after network change", mapOf("greeting" to greeting.toString()))
            if (!greeting && !probeEntry()) {
                LivingLog.log("NET", "entry did not answer after network change, verdicts frozen")
                return@Thread
            }
            reverifyActiveOnce(currentPool)
        }, "wayout-netchange").start()
    }

    // ------------------------------------------------------------ exit proof

    private fun applyExitProof(proof: CoreManager.ExitProof) {
        exitProven = true
        exitIp = proof.ip
        exitCountry = proof.country
        LivingLog.log(
            "CHAIN",
            "exit proven through serving socks",
            mapOf("ip" to proof.ip, "loc" to proof.country, "warp" to proof.warp),
        )
        if (proof.warp == "on") {
            LivingLog.log("CHAIN", "warning: trace reports warp on, traffic may not be leaving through the config")
        }
        val context = appContext ?: return
        Thread({ scoreExit(context, proof) }, "wayout-clean").start()
    }

    /** Bettbox cleanness for the proven exit, plus the D6 country agreement between the trace and the cleanness page. */
    private fun scoreExit(context: Context, proof: CoreManager.ExitProof) {
        val result = Cleanness.resultFor(context, proof.ip, CoreManager.SOCKS_PORT) ?: run {
            LivingLog.log("CLEAN", "exit unscored, will retry later", mapOf("ip" to proof.ip))
            return
        }
        cleanPercent = result.percent
        cleanLevel = result.level.name
        val agree = result.countryCode != null && result.countryCode.equals(proof.country, ignoreCase = true)
        LivingLog.log(
            "CLEAN",
            "exit scored",
            mapOf(
                "ip" to proof.ip,
                "fraudScore" to result.fraudScore.toString(),
                "level" to result.level.name,
                "percent" to result.percent.toString(),
                "cleanCountry" to (result.countryCode ?: "none"),
                "traceCountry" to proof.country,
                "agree" to agree.toString(),
                "homeBroadband" to result.homeBroadband.toString(),
            ),
        )
        val currentPool = pool ?: return
        val active = currentPool.activeSlot() ?: return
        currentPool.setFraudScore(active, result.fraudScore)
        synchronized(active) {
            active.exitIp = proof.ip
            if (agree) active.exitCountry = proof.country
        }
    }

    /** Re-runs the serving trace after a pool change and refreshes the displayed exit and its score. */
    fun refreshExitProof(reason: String) {
        if (!proving.compareAndSet(false, true)) return
        Thread({
            try {
                LivingLog.log("CHAIN", "exit re-proof", mapOf("reason" to reason))
                CoreManager.fetchTrace(CoreManager.SOCKS_PORT, 20_000)?.let { applyExitProof(it) }
                    ?: LivingLog.log("CHAIN", "exit re-proof failed", mapOf("reason" to reason))
            } finally {
                proving.set(false)
            }
        }, "wayout-reproof").start()
    }

    // ------------------------------------------------------------- callbacks

    private val poolCallbacks = object : PoolManager.Callbacks {
        override fun onFirstLight(slot: PoolManager.Slot) {
            activeName = slot.candidate.name
            pingMs = slot.delayMs
            LivingLog.log("POOL", "first light", mapOf("name" to slot.candidate.name, "delayMs" to slot.delayMs.toString()))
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
            }
            if (phase == Phase.CONNECTED) refreshExitProof("active changed")
        }

        override fun probeEntry(): Boolean = this@Engine.probeEntry()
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

    private fun counter(index: Int): Long = runCatching { Zeptun.nativeCounter(index) }.getOrDefault(-1L)

    // -------------------------------------------------------------- shutdown

    fun shutdown() {
        stopped = true
        runCatching { Zeptun.nativeStop() }
        runCatching { HevBridge.stop() }
        CoreManager.stopServing()
        AetherSupervisor.stop()
        pool = null
        activeName = ""
        exitIp = ""
        exitCountry = ""
        pingMs = -1
        cleanPercent = -1
        cleanLevel = ""
        exitProven = false
        setPhase(Phase.OFF, "Off")
    }

    // ------------------------------------------------------------------ list

    private fun fetchList(context: Context): String? {
        val cache = File(context.filesDir, "mixed_cache.txt")
        // Primary route: through the MASQUE tunnel.
        try {
            val response = SocksHttp.get(
                AetherSupervisor.PORT,
                "raw.githubusercontent.com",
                "/justVisiting992/xray-Config-Collector/main/mixed_iran.txt",
                45_000,
            )
            if (response.status == 200 && response.body.contains("://")) {
                runCatching { cache.writeText(response.body) }
                LivingLog.log("LIST", "list fetched through tunnel", mapOf("bytes" to response.body.length.toString()))
                return response.body
            }
            LivingLog.log("LIST", "tunnel fetch unusable", mapOf("status" to response.status.toString()))
        } catch (e: Exception) {
            LivingLog.log("LIST", "tunnel fetch failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
        // Fallback: direct.
        try {
            val text = URL("https://raw.githubusercontent.com/justVisiting992/xray-Config-Collector/main/mixed_iran.txt").readText()
            if (text.contains("://")) {
                runCatching { cache.writeText(text) }
                LivingLog.log("LIST", "list fetched direct", mapOf("bytes" to text.length.toString()))
                return text
            }
        } catch (e: Exception) {
            LivingLog.log("LIST", "direct fetch failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
        // Last resort: the on-device cache.
        if (cache.exists()) {
            val text = runCatching { cache.readText() }.getOrDefault("")
            if (text.contains("://")) {
                LivingLog.log("LIST", "list from cache", mapOf("bytes" to text.length.toString()))
                return text
            }
        }
        LivingLog.log("LIST", "no list available from any route")
        return null
    }

    private const val PREFS = "wayout_prefs"
    private const val KEY_COUNTRY = "country"
    private const val MONITOR_PERIOD_MS = 60_000L
    private const val NETWORK_CHANGE_GUARD_MS = 10_000L
}
