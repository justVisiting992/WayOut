package app.wayout.engine

import android.content.Context
import app.wayout.proxy.OutboundBuilder
import app.wayout.proxy.ProxyCandidate
import go.Seq
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns the Xray core through patterniha's library, the way PattNG and
 * ZedSecure call it: Seq context first, initCoreEnv with an empty key (the
 * core generates a valid XUDP base key itself), candidate testing only
 * through the library's own batch measurement, and a serving controller
 * whose config has no direct outbound, so the chain is the only way out.
 */
object CoreManager {
    const val SOCKS_PORT = 11080
    private const val PROBE_URL = "https://cp.cloudflare.com/generate_204"

    @Volatile
    private var inited = false

    @Volatile
    private var controller: CoreController? = null

    fun init(context: Context) {
        if (inited) return
        Seq.setContext(context.applicationContext)
        Libv2ray.initCoreEnv(context.filesDir.absolutePath, "")
        inited = true
        LivingLog.log("CHAIN", "core ready", mapOf("version" to Libv2ray.checkVersionX()))
    }

    /**
     * Tests ranked candidates through the live Aether tunnel with the
     * library's batch measurement. First verified config wins (First
     * Light); the rest of the batch is cancelled through the library.
     * Returns the winner and its measured delay, or null.
     */
    fun firstWorking(candidates: List<ProxyCandidate>, limit: Int = 16): Pair<ProxyCandidate, Long>? {
        val batch = "wayout-" + System.currentTimeMillis()
        val winner = AtomicReference<Pair<ProxyCandidate, Long>?>(null)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = candidates.take(limit).map { candidate ->
                pool.submit(
                    Callable {
                        if (winner.get() != null) return@Callable null
                        val testConfig = testConfig(candidate) ?: run {
                            LivingLog.log(
                                "TEST",
                                "candidate cannot build, skipped",
                                mapOf("name" to candidate.name, "endpoint" to endpoint(candidate)),
                            )
                            return@Callable null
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
                                    "delayMs" to delay.toString(),
                                ),
                            )
                            winner.compareAndSet(null, candidate to delay)
                        } else {
                            LivingLog.log(
                                "TEST",
                                "candidate failed",
                                mapOf("name" to candidate.name, "endpoint" to endpoint(candidate)),
                            )
                        }
                        null
                    },
                )
            }
            futures.forEach { runCatching { it.get() } }
        } finally {
            runCatching { Libv2ray.cancelOutboundDelays(batch) }
            pool.shutdownNow()
        }
        return winner.get()
    }

    fun startServing(candidate: ProxyCandidate): Boolean {
        stopServing()
        val config = servingConfig(candidate) ?: return false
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
                mapOf("name" to candidate.name, "endpoint" to endpoint(candidate), "socks" to SOCKS_PORT.toString()),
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
     * The serving config: one local SOCKS inbound, the winning outbound
     * chained through Aether, and nothing else. No direct outbound exists,
     * so traffic that cannot use the chain does not leave the phone.
     * Outbound server names carry no target strategy anywhere (rule R1):
     * names are resolved inside the tunnel or at the exit server.
     */
    private fun servingConfig(candidate: ProxyCandidate): String? {
        val outbound = OutboundBuilder.buildOutbound(candidate, tag = "proxy") ?: return null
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
                                            add(kotlinx.serialization.json.JsonPrimitive("http"))
                                            add(kotlinx.serialization.json.JsonPrimitive("tls"))
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
            put(
                "outbounds",
                buildJsonArray {
                    add(outbound)
                    add(aetherOutbound())
                },
            )
            put(
                "routing",
                buildJsonObject {
                    put("domainStrategy", "AsIs")
                    put(
                        "rules",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "field")
                                    put(
                                        "inboundTag",
                                        buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("socks-in")) },
                                    )
                                    put("outboundTag", "proxy")
                                },
                            )
                        },
                    )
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
