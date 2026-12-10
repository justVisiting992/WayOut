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
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the Xray core through patterniha's library, the way PattNG and
 * ZedSecure call it: Seq context first, initCoreEnv with an empty key (the
 * core generates a valid XUDP base key itself), candidate testing only
 * through the library's own batch measurement with never-reused batch IDs
 * (rule R4), and a serving controller whose awake outbounds sit behind the
 * fork's own leastLoad balancer fed by the observatory (plan D5). The
 * serving config carries PattNG's DNS mechanism whole (see DnsConfig):
 * a dns section with fakedns first, a dns-out outbound behind a port-53
 * hijack rule, and the resolver's upstream queries through the balancer,
 * always, independent of the routing toggle. Its one direct outbound is
 * the routing preset's, present only when routing is on (see
 * servingConfig).
 */
object CoreManager {
    const val SOCKS_PORT = 11080
    private const val ACCESS_LOG = "xray-access.log"
    private const val ERROR_LOG = "xray-error.log"
    private const val PROBE_URL = "https://cp.cloudflare.com/generate_204"
    private const val TRACE_HOST = "www.cloudflare.com"
    private const val TRACE_PATH = "/cdn-cgi/trace"

    // PattNG's measurement concurrency (plan D4).
    private const val MEASURE_CONCURRENCY = 16

    /**
     * The adaptive baseline (user-approved probe design): speed is judged
     * against the network the app is actually on, never against a fixed
     * millisecond cap. The baseline is the median of the last
     * [BASELINE_WINDOW] successful measurement delays across all pool
     * probing; the fast threshold is twice the baseline and is used ONLY
     * for wave early-exit decisions and ranking preference, never as a
     * failure. A returned delay of any size is a liveness pass; only a -1
     * from the library is a failure. Before the first baseline exists
     * there is no fast threshold and waves run to the pre-baseline
     * deadline; the baseline seeds itself from the first wave's successes.
     */
    private const val BASELINE_WINDOW = 32
    private const val FAST_MULTIPLIER = 2L
    private const val WAVE_DEADLINE_MULTIPLIER = 6L
    private const val WAVE_DEADLINE_MIN_MS = 4_000L
    private const val WAVE_DEADLINE_MAX_MS = 20_000L
    private const val PRE_BASELINE_WAVE_DEADLINE_MS = 20_000L

    /**
     * The app-side wait bound for one measurement: PattNG's chained-test
     * budget (AetherDelayTester TEST_BUDGET_MS, 12 s for the whole test).
     * The native measurement's own ceilings are a 6 s TLS handshake and a
     * 12 s HTTP client timeout per attempt, 2 attempts, minimum wins
     * (dossier section 2.4); past the budget the app cancels the batch
     * natively instead of waiting on a hanging outbound.
     */
    private const val MEASURE_ONE_DEADLINE_MS = 12_000L

    /** How long a second caller waits on an in-flight measurement of the same outbound: the budget plus the native cancel grace (a cancelled batch's stalled measurements return within 3 s, dossier section 2.2). */
    private const val SHARED_WAIT_MS = 15_000L

    /**
     * The default app-side wait bound for a batch that is not a wave (the
     * awake sweep), PattNG's way: a deadline plus cancelOutboundDelays for
     * that batch ID. Derivation: the largest batch is 33 candidates at
     * concurrency 16, so 3 rounds; a round is bounded by the 12 s
     * per-measurement budget; 3 rounds plus slack is 45 s. One hanging
     * outbound never holds a batch hostage past it. Waves pass their own
     * adaptive deadline instead (see waveDeadlineMs).
     */
    private const val BATCH_DEADLINE_MS = 45_000L

    /** Grace for cancelled workers to report after a batch deadline, per the native cancel semantics above. */
    private const val BATCH_CANCEL_GRACE_MS = 3_000L

    data class ExitProof(val ip: String, val country: String, val warp: String)

    @Volatile
    private var inited = false

    /** The directory initCoreEnv points the core at (the app's filesDir), kept so serving builds can check the geo files where the core will look for them. */
    @Volatile
    private var coreEnvDir: File? = null

    @Volatile
    private var controller: CoreController? = null

    /** The candidates the running serving config holds, set at startLoop. */
    @Volatile
    private var servingMembers: List<ProxyCandidate> = emptyList()

    /** The members of the currently running serving config, empty when stopped. */
    fun servingMembers(): List<ProxyCandidate> = servingMembers

    private val batchCounter = AtomicLong(0)

    /**
     * Per-outbound single-flight (item 10c): probing across DIFFERENT
     * outbounds is parallel by design (native batch, PattNG concurrency
     * 16), but the same outbound is never measured twice at once. Whoever
     * arrives second, a heartbeat beat while a wave holds the outbound or
     * a wave while a beat does, reads the in-flight measurement's result
     * instead of launching a duplicate.
     */
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<Long>>()

    // The rolling baseline window (see the constants above): every
    // successful measurement in the app feeds it, at the single point in
    // measureOneInBatch. Guarded by baselineLock; the median is computed
    // on demand over at most BASELINE_WINDOW samples.
    private val baselineLock = Any()
    private val baselineSamples = ArrayDeque<Long>()
    private var lastLoggedBaselineMs: Long = -1

    // Probe counters for the session summary (item 11): every native
    // measurement is counted once, at the point it actually runs, under
    // the lane of whoever launched it (a shared waiter never double
    // counts, because only the owner reaches measureOneInBatch).
    private val probeTotal = AtomicLong(0)
    private val probeLanes = ConcurrentHashMap<String, AtomicLong>()

    /** The current baseline: the median of the last [BASELINE_WINDOW] successful delays, or null before the first success. */
    fun baselineMs(): Long? = synchronized(baselineLock) {
        if (baselineSamples.isEmpty()) null else medianOf(baselineSamples)
    }

    /** Twice the baseline, or null before any baseline exists. A preference threshold only, never a failure line. */
    fun fastThresholdMs(): Long? = baselineMs()?.let { it * FAST_MULTIPLIER }

    /** A wave's hard deadline: 6x the baseline clamped to [4 s, 20 s]; 20 s before any baseline exists. */
    fun waveDeadlineMs(): Long {
        val baseline = baselineMs() ?: return PRE_BASELINE_WAVE_DEADLINE_MS
        return (baseline * WAVE_DEADLINE_MULTIPLIER).coerceIn(WAVE_DEADLINE_MIN_MS, WAVE_DEADLINE_MAX_MS)
    }

    /** baselineMs and fastThresholdMs as log fields, "none" while no baseline exists. */
    fun baselineFields(): Map<String, String> = mapOf(
        "baselineMs" to (baselineMs()?.toString() ?: "none"),
        "fastMs" to (fastThresholdMs()?.toString() ?: "none"),
    )

    /** The median of a set of delays (the mean of the two middle values on an even count). -1 on empty. */
    fun medianOf(values: Collection<Long>): Long {
        if (values.isEmpty()) return -1
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    /**
     * Feeds one successful delay into the baseline window. A baseline
     * change is logged only when the median moves by more than 10 percent
     * (change-only discipline); the seeding of the very first baseline is
     * logged once.
     */
    private fun recordBaselineSample(delay: Long) {
        var seedLog: Long? = null
        var moveLog: Pair<Long, Long>? = null
        synchronized(baselineLock) {
            baselineSamples.addLast(delay)
            while (baselineSamples.size > BASELINE_WINDOW) baselineSamples.removeFirst()
            val median = medianOf(baselineSamples)
            val last = lastLoggedBaselineMs
            when {
                last <= 0 -> {
                    lastLoggedBaselineMs = median
                    seedLog = median
                }
                kotlin.math.abs(median - last) * 10 > last -> {
                    moveLog = last to median
                    lastLoggedBaselineMs = median
                }
            }
        }
        seedLog?.let {
            LivingLog.log("TEST", "baseline seeded", mapOf("baselineMs" to it.toString(), "fastMs" to (it * FAST_MULTIPLIER).toString()))
        }
        moveLog?.let { (from, to) ->
            LivingLog.log(
                "TEST",
                "baseline moved",
                mapOf("fromMs" to from.toString(), "baselineMs" to to.toString(), "fastMs" to (to * FAST_MULTIPLIER).toString()),
            )
        }
    }

    private fun noteProbe(lane: String) {
        probeTotal.incrementAndGet()
        probeLanes.getOrPut(lane) { AtomicLong(0) }.incrementAndGet()
    }

    /** A snapshot of the probe counters: total plus one count per lane. Real in-memory counters, reset per session. */
    fun probeStats(): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        out["total"] = probeTotal.get()
        for ((lane, count) in probeLanes) out[lane] = count.get()
        return out
    }

    fun resetProbeStats() {
        probeTotal.set(0)
        probeLanes.clear()
    }

    /** Runs single measurements off the caller's thread so the app-side deadline can bound the wait; daemon threads, a cancelled native call frees its thread within the cancel grace. */
    private val measureExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "wayout-measure").apply { isDaemon = true }
    }

    fun init(context: Context) {
        if (inited) return
        coreEnvDir = context.filesDir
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
     * The wait is bounded the way PattNG bounds a batch: a deadline, then
     * cancelOutboundDelays for this batch ID (never reused, rule R4).
     * What a deadline does to still-unreported candidates is the caller's
     * choice: deadlineFailsUnreported true delivers them as failures (the
     * awake sweep's health checks, where an answer was owed); false leaves
     * them unmeasured (waves: a candidate the app stopped waiting for has
     * no verdict, and its owner returns it to the queue untouched). A
     * shouldStop stop is always the second kind: unmeasured candidates
     * stay unmeasured, not failed. Candidates already in flight when a
     * stop lands deliver whatever the library returns for them, including
     * the -1 a natively cancelled measurement returns, exactly as in
     * PattNG.
     */
    fun measureBatch(
        candidates: List<ProxyCandidate>,
        shouldStop: () -> Boolean = { false },
        deadlineMs: Long = BATCH_DEADLINE_MS,
        deadlineFailsUnreported: Boolean = true,
        lane: String = "wave",
        onResult: (ProxyCandidate, Long) -> Unit,
    ) {
        if (candidates.isEmpty()) return
        val batch = newBatchId()
        val reported = ConcurrentHashMap.newKeySet<String>()
        val deliver: (ProxyCandidate, Long) -> Unit = { candidate, delay ->
            if (reported.add(candidate.raw)) onResult(candidate, delay)
        }
        val deadline = System.currentTimeMillis() + deadlineMs
        val index = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(minOf(MEASURE_CONCURRENCY, candidates.size))
        try {
            val workers = (0 until minOf(MEASURE_CONCURRENCY, candidates.size)).map {
                pool.submit(
                    Callable {
                        while (true) {
                            if (shouldStop()) break
                            if (System.currentTimeMillis() >= deadline) break
                            val next = index.getAndIncrement()
                            if (next >= candidates.size) break
                            val candidate = candidates[next]
                            deliver(candidate, measureShared(batch, candidate, lane))
                        }
                        null
                    },
                )
            }
            // Wait for the workers, polling the stop request: a stop
            // cuts the wait short and cancels the batch natively at
            // once (the same PattNG cancel shape the deadline path
            // below uses), instead of draining every in-flight
            // measurement first. First Light depends on this: the
            // first verified config must serve immediately, not after
            // the rest of its wave finishes measuring.
            var stopCut = false
            while (workers.any { !it.isDone }) {
                if (shouldStop()) {
                    stopCut = true
                    break
                }
                if (System.currentTimeMillis() >= deadline) break
                Thread.sleep(25)
            }
            if (stopCut) {
                runCatching { Libv2ray.cancelOutboundDelays(batch) }
                workers.forEach { runCatching { it.get(BATCH_CANCEL_GRACE_MS, TimeUnit.MILLISECONDS) } }
            }
            val deadlineHit = !stopCut && System.currentTimeMillis() >= deadline && !shouldStop()
            if (deadlineHit) {
                // PattNG's cancel shape: job cancel on our side, and a
                // native cancelOutboundDelays for this batch, because a
                // measurement blocked inside JNI cannot hear the first.
                runCatching { Libv2ray.cancelOutboundDelays(batch) }
                workers.forEach { runCatching { it.get(BATCH_CANCEL_GRACE_MS, TimeUnit.MILLISECONDS) } }
                val unreported = candidates.filter { it.raw !in reported }
                if (unreported.isNotEmpty()) {
                    if (deadlineFailsUnreported) {
                        LivingLog.log(
                            "TEST",
                            "batch deadline reached, unreported candidates counted as failed",
                            mapOf("batch" to batch, "unreported" to unreported.size.toString()),
                        )
                        unreported.forEach { deliver(it, -1L) }
                    } else {
                        LivingLog.log(
                            "TEST",
                            "batch deadline reached, unreported candidates left unmeasured",
                            mapOf("batch" to batch, "unreported" to unreported.size.toString()),
                        )
                    }
                }
            }
        } finally {
            runCatching { Libv2ray.cancelOutboundDelays(batch) }
            pool.shutdownNow()
        }
    }

    /**
     * A single-candidate measurement under its own fresh batch ID:
     * heartbeat beats, retests, rechecks, re-verifications, the Diagnose
     * ladder's L3. The wait is bounded at MEASURE_ONE_DEADLINE_MS on a
     * worker thread; past it the batch is cancelled natively and the
     * measurement counts as failed.
     */
    fun measureOne(candidate: ProxyCandidate, lane: String = "single"): Long {
        val batch = newBatchId()
        return try {
            val future = measureExecutor.submit(Callable { measureShared(batch, candidate, lane) })
            try {
                future.get(MEASURE_ONE_DEADLINE_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                LivingLog.log(
                    "TEST",
                    "measurement deadline reached, batch cancelled",
                    mapOf("name" to candidate.name, "endpoint" to endpoint(candidate), "batch" to batch),
                )
                -1L
            } catch (e: Exception) {
                -1L
            }
        } finally {
            runCatching { Libv2ray.cancelOutboundDelays(batch) }
        }
    }

    /**
     * The per-outbound single-flight: the first caller measures (under its
     * own batch ID), concurrent callers for the same outbound wait for and
     * return that measurement's result. Different outbounds never wait on
     * each other.
     */
    private fun measureShared(batch: String, candidate: ProxyCandidate, lane: String): Long {
        val mine = CompletableFuture<Long>()
        val existing = inFlight.putIfAbsent(candidate.raw, mine)
        if (existing != null) {
            return try {
                existing.get(SHARED_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                -1L
            }
        }
        return try {
            val delay = measureOneInBatch(batch, candidate, lane)
            mine.complete(delay)
            delay
        } catch (e: Exception) {
            mine.complete(-1L)
            -1L
        } finally {
            inFlight.remove(candidate.raw, mine)
        }
    }

    private fun measureOneInBatch(batch: String, candidate: ProxyCandidate, lane: String): Long {
        val testConfig = testConfig(candidate) ?: run {
            LivingLog.log(
                "TEST",
                "candidate cannot build, skipped",
                mapOf("name" to candidate.name, "endpoint" to endpoint(candidate), "batch" to batch),
            )
            return -1L
        }
        noteProbe(lane)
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
        // The single verdict point for every measurement in the app
        // (waves, beats, sweeps, rechecks, retests, the ladder's L3): a
        // returned delay of ANY size is a liveness pass. It feeds the
        // rolling baseline, the caller's per-config history and ranking;
        // it is never compared against a fixed cap. Only the library's
        // -1 is a failure.
        if (delay > 0) {
            recordBaselineSample(delay)
            LivingLog.log(
                "TEST",
                "candidate verified",
                mapOf(
                    "name" to candidate.name,
                    "endpoint" to endpoint(candidate),
                    "batch" to batch,
                    "delayMs" to delay.toString(),
                ) + baselineFields(),
            )
        } else {
            LivingLog.log(
                "TEST",
                "candidate failed",
                mapOf("name" to candidate.name, "endpoint" to endpoint(candidate), "batch" to batch) + baselineFields(),
            )
        }
        return delay
    }

    /**
     * Starts (or restarts) the serving instance with the awake set behind
     * the leastLoad balancer. The TUN bridge targets the SOCKS port, not
     * the controller, so a restart keeps the same port. Restarts are for
     * the user's own actions (connect, next exit, retarget) and for the
     * one recovery where the running config holds no living member;
     * pool membership changes alone never restart this instance (the
     * Engine's awake-set callback holds that rule).
     */
    fun startServing(awake: List<ProxyCandidate>, routingEnabled: Boolean): Boolean {
        stopServing()
        // Routing rides only when its geo files are really on disk in
        // the core's environment directory: the core stats them while
        // building the config and fails the whole start when one is
        // missing. Enabled but incomplete data therefore builds the
        // config without the preset instead, and says so once per build.
        // The DNS mechanism rides either way (see DnsConfig).
        val routingActive = routingEnabled && GeoAssets.allPresent(coreEnvDir)
        when {
            routingActive -> LivingLog.log("CHAIN", "routing active")
            routingEnabled -> LivingLog.log("CHAIN", "routing paused, geo data missing")
            else -> LivingLog.log("CHAIN", "routing off")
        }
        val config = servingConfig(awake, routingActive) ?: return false
        val ctrl = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(l: Long, s: String?): Long {
                if (!s.isNullOrBlank()) LivingLog.log("CHAIN", "core status: $s")
                return 0
            }
        })
        // Each serving run starts with clean core logs, so the tails
        // read at stop belong to this run alone.
        coreEnvDir?.let { dir ->
            runCatching { File(dir, ACCESS_LOG).writeText("") }
            runCatching { File(dir, ERROR_LOG).writeText("") }
        }
        return try {
            ctrl.startLoop(config, 0)
            controller = ctrl
            servingMembers = listOf(awake.first())
            LivingLog.log(
                "CHAIN",
                "serving started",
                mapOf(
                    "serving" to awake.first().name,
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
        servingMembers = emptyList()
        runCatching { ctrl.stopLoop() }
        LivingLog.log("CHAIN", "serving stopped")
        // The core's own record of this run, tailed into the living
        // log: access lines name each connection's destination and
        // outbound, error lines carry the dial failures. Bounded to
        // the last lines so the export stays small.
        coreEnvDir?.let { dir ->
            tailIntoLog(File(dir, ACCESS_LOG), "core access tail")
            tailIntoLog(File(dir, ERROR_LOG), "core error tail")
        }
    }

    private fun tailIntoLog(file: File, message: String) {
        val lines = runCatching {
            if (!file.isFile) return
            file.readLines().filter { it.isNotBlank() }.takeLast(30)
        }.getOrNull() ?: return
        if (lines.isEmpty()) return
        LivingLog.log("CHAIN", message, mapOf("lines" to lines.joinToString("\n")))
    }

    fun isServing(): Boolean = controller?.let { runCatching { it.isRunning } }?.getOrDefault(false) ?: false

    /** The serving instance's own delay for the probe URL, through the balancer's current pick. -1 when it does not answer. */
    fun measureServingDelay(): Long {
        val ctrl = controller ?: return -1
        return runCatching { ctrl.measureDelay(PROBE_URL) }.getOrDefault(-1L)
    }

    /**
     * The serving instance's exit traffic since the previous call, as
     * (downlinkBytes, uplinkBytes): ZedSecure's readTrafficDelta against
     * the same library. The stats query's contract, from the library's
     * Go source, is retrieve-and-reset: each counter is zeroed as it is
     * read (counter.Set(0)), so the returned string
     * ("tag,direction,value;...") carries the bytes moved since the
     * last read, never cumulative totals, and an empty string means
     * nothing moved. Because a read consumes the counters, this must
     * stay the only consumer. Only the exit members (proxy-*) are
     * summed; the "aether" leg is the entry tunnel, not the exit.
     * Null when there is no serving controller, the query throws, or a
     * non-empty answer holds no parseable entry: the caller shows zero
     * speeds rather than inventing numbers.
     */
    fun servingTrafficDelta(): Pair<Long, Long>? {
        val ctrl = controller ?: return null
        val raw = runCatching { ctrl.queryAllOutboundTrafficStats() }.getOrNull() ?: return null
        if (raw.isEmpty()) return 0L to 0L
        var down = 0L
        var up = 0L
        var entries = 0
        for (entry in raw.split(';')) {
            if (entry.isEmpty()) continue
            val parts = entry.split(',')
            if (parts.size != 3) continue
            val value = parts[2].toLongOrNull() ?: continue
            entries++
            if (!parts[0].startsWith("proxy-")) continue
            when (parts[1]) {
                "downlink" -> down += value
                "uplink" -> up += value
            }
        }
        return if (entries == 0) null else down to up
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
     * Aether outbound every member dials through, and the stats and
     * policy blocks that switch the core's outbound traffic counters on.
     * Those two blocks are PattNG's: its CoreConfigManager injects the
     * same pair into every config it runs, and without them the core
     * records no counters at all, so the notification speeds would read
     * zero forever. No outbound carries a target strategy anywhere
     * (rule R1).
     *
     * PattNG's DNS mechanism (DnsConfig) always rides in this config,
     * independent of the routing toggle: the dns section with fakedns
     * first, the dns-out outbound after the Aether outbound, the DNS
     * rules at the top of the rule list (the port-53 hijack, the
     * domestic resolver's direct rule when routing is active, and the
     * resolver module's upstream queries through the balancer), and
     * "fakedns" in the inbound's sniffing destOverride. Without it, app
     * DNS queries would fall through to the balancer and out the exit
     * config as raw UDP, which an exit server may not relay at all.
     *
     * With routing active, PattNG's Iran preset (RoutingRules) rides
     * behind the DNS rules and in front of the catch-all rule, and its
     * two outbounds, direct and block, join the outbounds after dns-out:
     * LAN and Iranian traffic goes direct, ads and UDP 443 are blocked,
     * and everything else still takes the chain. Routing is active only
     * when the preference is on and the geo files are present (see
     * startServing); otherwise no direct or block outbound exists, so
     * traffic that cannot use the chain does not leave the phone.
     */
    private fun servingConfig(awake: List<ProxyCandidate>, routingActive: Boolean): String? {
        // One serving outbound: the active config, first in the awake
        // set's serving order. PattNG serves one profile, never a
        // balanced set. Balancing all five awake configs let the core
        // route app traffic through a slow or dead spare while the
        // screen proved the active exit (2026-12-10 log: app
        // connections out proxy-2, EXIT_DOWN on a spare, no traffic
        // while Connected). The spares stay pool-side; a failover or
        // user switch rebuilds serving onto the new active. The
        // balancer and observatory blocks below stay, with this one
        // member, so DNS and catch-all rules keep their shape.
        val active = awake.firstOrNull() ?: return null
        val outbounds = buildJsonArray {
            add(OutboundBuilder.buildOutbound(active, tag = "proxy-0") ?: return null)
            add(aetherOutbound())
            add(DnsConfig.dnsOutbound())
            if (routingActive) {
                add(RoutingRules.directOutbound())
                add(RoutingRules.blockOutbound())
            }
        }
        val json = buildJsonObject {
            put(
                "log",
                buildJsonObject {
                    // The core's own access and error logs, the standard
                    // Xray log config, written into the core environment
                    // directory and tailed into the living log when
                    // serving stops: every app connection the core
                    // accepted or rejected, with the outbound it took
                    // and the dial error when it failed. Without this
                    // the living log can prove the exit and still say
                    // nothing about app traffic. Info level, PattNG's
                    // loglevel setting at the value that records dials.
                    put("loglevel", "info")
                    coreEnvDir?.let { dir ->
                        put("access", File(dir, ACCESS_LOG).absolutePath)
                        put("error", File(dir, ERROR_LOG).absolutePath)
                    }
                },
            )
            put("stats", buildJsonObject { })
            put(
                "policy",
                buildJsonObject {
                    put(
                        "system",
                        buildJsonObject {
                            put("statsOutboundUplink", true)
                            put("statsOutboundDownlink", true)
                        },
                    )
                },
            )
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
                                            add(JsonPrimitive("quic"))
                                            add(JsonPrimitive("fakedns"))
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
            put("outbounds", outbounds)
            put("dns", DnsConfig.buildDnsSection(routingActive))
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
                            for (rule in DnsConfig.buildRules(routingActive)) add(rule)
                            if (routingActive) {
                                for (rule in RoutingRules.buildRules()) add(rule)
                            }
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
