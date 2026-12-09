package app.wayout.engine

import android.content.Context
import app.wayout.proxy.OutboundBuilder
import app.wayout.proxy.ProxyCandidate
import go.Seq
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the Xray core through patterniha's library, the way PattNG and
 * ZedSecure call it: Seq context first, initCoreEnv with an empty key (the
 * core generates a valid XUDP base key itself), candidate testing only
 * through the library's own batch measurement with never-reused batch IDs
 * (rule R4), and a serving controller whose awake outbounds sit behind the
 * fork's own leastLoad balancer fed by the observatory (plan D5). The
 * serving config has no direct outbound and no DNS section, so the chain is
 * the only way out and names are resolved at the exit (rule R1).
 */
object CoreManager {
    const val SOCKS_PORT = 11080
    private const val PROBE_URL = "https://cp.cloudflare.com/generate_204"
    private const val TRACE_HOST = "www.cloudflare.com"
    private const val TRACE_PATH = "/cdn-cgi/trace"

    // PattNG's measurement concurrency (plan D4).
    private const val MEASURE_CONCURRENCY = 16

    data class ExitProof(val ip: String, val country: String, val warp: String)

    @Volatile
    private var inited = false

    @Volatile
    private var controller: CoreController? = null

    private val batchCounter = AtomicLong(0)

    fun init(context: Context) {
        if (inited) return
        Seq.setContext(context.applicationContext)
        Libv2ray.initCoreEnv(context.filesDir.absolutePath, "")
        inited = true
        LivingLog.log("CHAIN", "core ready", mapOf("version" to Libv2ray.checkVersionX()))
    }

    private fun newBatchId(): String =
        "wayout-" + System.currentTimeMillis() + "-" + batchCounter.incrementAndGet()

    /**
     * Measures a wave of candidates through the live Aether tunnel with the
     * library's batch call. Results stream to onResult as they land (delay
     * in ms, -1 for a failed candidate), so First Light does not wait for
     * the whole wave. When shouldStop reports the quotas are full, no new
     * measurement starts and the batch is cancelled natively (plan D4).
     */
    fun measureBatch(
        candidates: List<ProxyCandidate>,
        shouldStop: () -> Boolean = { false },
        onResult: (ProxyCandidate, Long) -> Unit,
    ) {
        if (candidates.isEmpty()) return
        val batch = newBatchId()
        val index = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(minOf(MEASURE_CONCURRENCY, candidates.size))
        try {
            val workers = (0 until minOf(MEASURE_CONCURRENCY, candidates.size)).map {
                pool.submit(
                    Callable {
                        while (true) {
                            if (shouldStop()) break
                            val next = index.getAndIncrement()
                            if (next >= candidates.size) break
                            val candidate = candidates[next]
                            onResult(candidate, measureOneInBatch(batch, candidate))
                        }
                        null
                    },
                )
            }
            workers.forEach { runCatching { it.get() } }
        } finally {
            runCatching { Libv2ray.cancelOutboundDelays(batch) }
            pool.shutdownNow()
        }
    }

    /** A single-candidate measurement under its own fresh batch ID: retests and re-verifications. */
    fun measureOne(candidate: ProxyCandidate): Long {
        val batch = newBatchId()
        return try {
            measureOneInBatch(batch, candidate)
        } finally {
            runCatching { Libv2ray.cancelOutboundDelays(batch) }
        }
    }

    private fun measureOneInBatch(batch: String, candidate: ProxyCandidate): Long {
        val testConfig = testConfig(candidate) ?: run {
            LivingLog.log(
                "TEST",
                "candidate cannot build, skipped",
                mapOf("name" to candidate.name, "endpoint" to endpoint(candidate), "batch" to batch),
            )
            return -1L
        }
        val delay = try {
            Libv2ray.measureOutboundDelayInBatch(batch, testConfig, PROBE_URL)
        } catch (e: Exception) {
            LivingLog.log(
                "TEST",
                "measurement error",
                mapOf(
                    "name" to candidate.name,
                    "endpoint" to endpoint(candidate),
                    "batch" to batch,
                    "error" to (e.message ?: e.javaClass.simpleName),
                ),
            )
            -1L
        }
        if (delay > 0) {
            LivingLog.log(
                "TEST",
                "candidate verified",
                mapOf(
                    "name" to candidate.name,
                    "endpoint" to endpoint(candidate),
                    "batch" to batch,
                    "delayMs" to delay.toString(),
                ),
            )
        } else {
            LivingLog.log(
                "TEST",
                "candidate failed",
                mapOf("name" to candidate.name, "endpoint" to endpoint(candidate), "batch" to batch),
            )
        }
        return delay
    }

    /**
     * Starts (or restarts) the serving instance with the awake set behind
     * the leastLoad balancer. The TUN bridge targets the SOCKS port, not
     * the controller, so a restart on a pool change keeps the same port.
     */
    fun startServing(awake: List<ProxyCandidate>): Boolean {
        stopServing()
        val config = servingConfig(awake) ?: return false
        val ctrl = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(l: Long, s: String?): Long {
                if (!s.isNullOrBlank()) LivingLog.log("CHAIN", "core status: $s")
                return 0
            }
        })
        return try {
            ctrl.startLoop(config, 0)
            controller = ctrl
            LivingLog.log(
                "CHAIN",
                "serving started",
                mapOf(
                    "awake" to awake.joinToString(", ") { it.name },
                    "socks" to SOCKS_PORT.toString(),
                ),
            )
            true
        } catch (e: Exception) {
            LivingLog.log("CHAIN", "serving start failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
            false
        }
    }

    fun stopServing() {
        val ctrl = controller ?: return
        controller = null
        runCatching { ctrl.stopLoop() }
        LivingLog.log("CHAIN", "serving stopped")
    }

    fun isServing(): Boolean = controller?.let { runCatching { it.isRunning } }?.getOrDefault(false) ?: false

    /** The serving instance's own delay for the probe URL, through the balancer's current pick. -1 when it does not answer. */
    fun measureServingDelay(): Long {
        val ctrl = controller ?: return -1
        return runCatching { ctrl.measureDelay(PROBE_URL) }.getOrDefault(-1L)
    }

    /** A trace fetch through any local SOCKS port: the serving instance, or an OpenExit port for one candidate's chain. */
    fun fetchTrace(socksPort: Int, timeoutMs: Int): ExitProof? {
        return try {
            val response = SocksHttp.get(socksPort, TRACE_HOST, TRACE_PATH, timeoutMs)
            if (response.status != 200) return null
            val fields = HashMap<String, String>()
            for (line in response.body.lines()) {
                val eq = line.indexOf('=')
                if (eq > 0) fields[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            val ip = fields["ip"] ?: return null
            ExitProof(ip = ip, country = fields["loc"] ?: "", warp = fields["warp"] ?: "?")
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Proves one candidate's exit through its own chain, using the library's
     * OpenExit on the shared test instance (the PattNG model): the candidate
     * outbound and its Aether closure are injected, a local port carries the
     * trace fetch, and the exit is closed again. Null when unproven.
     */
    fun proveViaOpenExit(candidate: ProxyCandidate): ExitProof? =
        withOpenExit(candidate) { port -> fetchTrace(port, 20_000) }

    /**
     * Runs block with a local SOCKS port that exits through exactly this
     * candidate's chain (OpenExit), and always closes the exit afterwards.
     * Country admission uses it to run the trace and the cleanness fetch
     * through the same chain while the port is open (plan D6).
     */
    fun <T> withOpenExit(candidate: ProxyCandidate, block: (Int) -> T?): T? {
        val config = OutboundBuilder.buildExitConfig(candidate, AetherSupervisor.PORT) ?: return null
        var opened = false
        return try {
            val port = Libv2ray.openExit(config.toString())
            opened = true
            if (port <= 0) null else block(port.toInt())
        } catch (e: Exception) {
            LivingLog.log(
                "TEST",
                "open exit failed",
                mapOf("name" to candidate.name, "error" to (e.message ?: e.javaClass.simpleName)),
            )
            null
        } finally {
            if (opened) runCatching { Libv2ray.closeExit() }
        }
    }

    fun endpoint(candidate: ProxyCandidate): String = "${candidate.server}:${candidate.port}/${candidate.protocol.name.lowercase()}"

    /** PattNG's trimmed measurement shape: log plus outbounds only, the candidate first, the Aether outbound it dials through second. */
    private fun testConfig(candidate: ProxyCandidate): String? {
        val outbound = OutboundBuilder.buildOutbound(candidate, tag = "proxy") ?: return null
        val json = buildJsonObject {
            put("log", buildJsonObject { put("loglevel", "none") })
            put(
                "outbounds",
                buildJsonArray {
                    add(outbound)
                    add(aetherOutbound())
                },
            )
        }
        return json.toString()
    }

    /**
     * The serving config: one local SOCKS inbound, the awake pool's
     * outbounds behind the fork's leastLoad balancer with the observatory
     * feeding it (plan D5, the shape of the earlier proven builder), the
     * Aether outbound every member dials through, and nothing else. No
     * direct outbound exists and there is no DNS section, so traffic that
     * cannot use the chain does not leave the phone and names resolve at
     * the exit. No outbound carries a target strategy anywhere (rule R1).
     */
    private fun servingConfig(awake: List<ProxyCandidate>): String? {
        val outbounds = buildJsonArray {
            var index = 0
            for (candidate in awake) {
                val outbound = OutboundBuilder.buildOutbound(candidate, tag = "proxy-$index") ?: continue
                add(outbound)
                index++
            }
            if (index == 0) return null
            add(aetherOutbound())
        }
        val json = buildJsonObject {
            put("log", buildJsonObject { put("loglevel", "warning") })
            put(
                "inbounds",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("tag", "socks-in")
                            put("listen", "127.0.0.1")
                            put("port", SOCKS_PORT)
                            put("protocol", "socks")
                            put(
                                "settings",
                                buildJsonObject {
                                    put("auth", "noauth")
                                    put("udp", true)
                                },
                            )
                            put(
                                "sniffing",
                                buildJsonObject {
                                    put("enabled", true)
                                    put(
                                        "destOverride",
                                        buildJsonArray {
                                            add(JsonPrimitive("http"))
                                            add(JsonPrimitive("tls"))
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
            put("outbounds", outbounds)
            put(
                "routing",
                buildJsonObject {
                    put("domainStrategy", "AsIs")
                    put(
                        "balancers",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("tag", "balance")
                                    put("selector", buildJsonArray { add(JsonPrimitive("proxy-")) })
                                    put("strategy", buildJsonObject { put("type", "leastLoad") })
                                },
                            )
                        },
                    )
                    put(
                        "rules",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "field")
                                    put(
                                        "inboundTag",
                                        buildJsonArray { add(JsonPrimitive("socks-in")) },
                                    )
                                    put("balancerTag", "balance")
                                },
                            )
                        },
                    )
                },
            )
            put(
                "observatory",
                buildJsonObject {
                    put("subjectSelector", buildJsonArray { add(JsonPrimitive("proxy-")) })
                    put("probeURL", PROBE_URL)
                    put("probeInterval", "60s")
                    put("enableConcurrency", true)
                },
            )
        }
        return json.toString()
    }

    private fun aetherOutbound() = buildJsonObject {
        put("tag", "aether")
        put("protocol", "socks")
        put(
            "settings",
            buildJsonObject {
                put("address", "127.0.0.1")
                put("port", AetherSupervisor.PORT)
            },
        )
    }
}
