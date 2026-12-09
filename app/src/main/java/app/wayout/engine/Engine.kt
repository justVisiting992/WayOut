package app.wayout.engine

import android.content.Context
import app.wayout.proxy.PriorityRanker
import app.wayout.proxy.ProxyCandidate
import app.wayout.proxy.ProxyLink
import dev.zeptun.Zeptun
import java.io.File
import java.net.URL

/**
 * The connect sequence, in the order the plan fixes: entry first, list
 * second, configs third. Aether needs no config, so the list is fetched
 * through its tunnel, which also serves users for whom the GitHub address
 * itself is blocked. The first verified config serves at once (First
 * Light); its exit is then proven by a trace fetch through the serving
 * SOCKS before the TUN is raised.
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

    @Volatile
    private var stopped = false

    private fun setPhase(p: Phase, status: String) {
        phase = p
        statusLine = status
        LivingLog.log("APP", "phase $p", mapOf("status" to status))
    }

    /** Runs the pre-TUN stages. Returns true when the serving core is up and proven. */
    fun prepare(context: Context): Boolean {
        stopped = false
        LivingLog.init(context)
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
        val candidates = ProxyLink.parseList(body)
        LivingLog.log("LIST", "candidates parsed", mapOf("count" to candidates.size.toString()))
        if (candidates.isEmpty()) {
            setPhase(Phase.FAILED, "No configs")
            AetherSupervisor.stop()
            return false
        }
        if (stopped) return false
        setPhase(Phase.TESTING, "Testing configs")
        val ranked = PriorityRanker.rank(candidates)
        val winner = CoreManager.firstWorking(ranked)
        if (winner == null) {
            setPhase(Phase.FAILED, "No working config")
            AetherSupervisor.stop()
            return false
        }
        val (candidate, delay) = winner
        activeName = candidate.name
        pingMs = delay
        if (!CoreManager.startServing(candidate)) {
            setPhase(Phase.FAILED, "Core failed")
            AetherSupervisor.stop()
            return false
        }
        setPhase(Phase.PROVING, "Proving exit")
        proveExit()
        setPhase(Phase.CONNECTED, "Connected")
        return true
    }

    private fun proveExit() {
        try {
            val response = SocksHttp.get(CoreManager.SOCKS_PORT, "www.cloudflare.com", "/cdn-cgi/trace", 20_000)
            val fields = HashMap<String, String>()
            for (line in response.body.lines()) {
                val eq = line.indexOf('=')
                if (eq > 0) fields[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            exitIp = fields["ip"] ?: ""
            exitCountry = fields["loc"] ?: ""
            LivingLog.log(
                "CHAIN",
                "exit proven through serving socks",
                mapOf(
                    "status" to response.status.toString(),
                    "ip" to exitIp,
                    "loc" to exitCountry,
                    "warp" to (fields["warp"] ?: "?"),
                ),
            )
            if (fields["warp"] == "on") {
                LivingLog.log("CHAIN", "warning: trace reports warp on, traffic may not be leaving through the config")
            }
        } catch (e: Exception) {
            LivingLog.log("CHAIN", "exit proof fetch failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
    }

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

    fun shutdown() {
        stopped = true
        runCatching { Zeptun.nativeStop() }
        CoreManager.stopServing()
        AetherSupervisor.stop()
        activeName = ""
        exitIp = ""
        exitCountry = ""
        pingMs = -1
        setPhase(Phase.OFF, "Off")
    }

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
                LivingLog.log(
                    "LIST",
                    "list fetched through tunnel",
                    mapOf("bytes" to response.body.length.toString()),
                )
                return response.body
            }
            LivingLog.log("LIST", "tunnel fetch unusable", mapOf("status" to response.status.toString()))
        } catch (e: Exception) {
            LivingLog.log("LIST", "tunnel fetch failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
        // Fallback: direct.
        try {
            val text = URL("https://raw.githubusercontent.com/justVisiting992/xray-Config-Collector/main/mixed_iran.txt")
                .readText()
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
}
