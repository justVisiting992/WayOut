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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owns the Xray core through patterniha's library, the way PattNG and
 * ZedSecure call it: Seq context first, initCoreEnv with an empty key (the
 * core generates a valid XUDP base key itself), candidate testing only
 * through the library's own batch measurement with never-reused batch IDs
 * (rule R4), and a serving controller carrying the one active outbound
 * directly, PattNG's shape: no balancer, no observatory. The
 * serving config carries PattNG's DNS mechanism (see DnsConfig):
 * a dns section with fakedns first while routing is active, a dns-out
 * outbound behind a port-53 hijack rule, and the resolver's upstream
 * queries through the active exit. Routing off omits the fakedns
 * server and its sniffing destOverride, PattNG's fakeDNS-off shape.
 * Its one direct outbound is
 * the routing preset's, present only when routing is on (see
 * servingConfig).
 */
object CoreManager {
    // Internal loopback SOCKS: TUN bridge, proofs and cleanness
    // dial it without auth, so it never carries the LAN
    // credentials. The shared LAN inbound defaults to 11080.
    const val SOCKS_PORT = 11079
    // Legacy access log name, deleted wherever found: the access
    // log is off now (see servingConfig), so no file of that name
    // may keep a previous build's destinations on disk.
    private const val ACCESS_LOG = "xray-access.log"
    private const val ERROR_LOG = "xray-error.log"
    // In-session bound for the core error log: past this size the
    // oldest lines are trimmed on the traffic poll cadence, so a
    // long session cannot grow the file without limit.
    private const val ERROR_LOG_MAX_BYTES = 256L * 1024
    private const val ERROR_LOG_KEEP_BYTES = 64L * 1024
    private const val TRACE_HOST = "www.cloudflare.com"
    private const val TRACE_PATH = "/cdn-cgi/trace"

    // PattNG AppConfig delay test URLs, verbatim.
    private const val DELAY_TEST_URL = "https://www.gstatic.com/generate_204"
    private const val DELAY_TEST_URL2 = "https://www.google.com/generate_204"

    data class ExitProof(val ip: String, val country: String, val warp: String)

    @Volatile
    private var inited = false

    /** The directory initCoreEnv points the core at (the app's filesDir), kept so serving builds can check the geo files where the core will look for them. */
    @Volatile
    private var coreEnvDir: File? = null

    @Volatile
    private var controller: CoreController? = null

    /**
     * The last config that started and stayed running, kept so a
     * failed restart can roll back to the exit that was serving
     * instead of leaving the TUN pointing at a dead SOCKS. Guarded
     * by the CoreManager monitor (startServing and stopServing are
     * synchronized).
     */
    private var lastGoodConfig: String? = null
    private var lastGoodName: String? = null

    // Verbose diagnostics: every serving controller ever created
    // takes the next sequence number, so a measure line names
    // exactly which controller generation it dialed through and
    // a restart between ping start and end is visible. The hash
    // is the object identity, never an address or endpoint.
    private val controllerSeq = AtomicInteger(0)

    @Volatile
    private var controllerId = 0

    @Volatile
    private var controllerHash = 0

    private fun controllerFields(): Map<String, String> = mapOf(
        "controllerSeq" to controllerId.toString(),
        "controllerHash" to controllerHash.toString(16),
    )

    // Core warnings tail state for the periodic check in
    // servingTrafficDelta: last tail hash logged and when the
    // file was last inspected, so unchanged warnings never
    // repeat and the check itself is throttled.
    @Volatile
    private var lastWarningTailHash = 0

    @Volatile
    private var lastWarningCheckMs = 0L

    @Volatile
    private var appContext: Context? = null

    @Synchronized
    fun init(context: Context) {
        appContext = context.applicationContext
        if (inited) return
        coreEnvDir = context.filesDir
        Seq.setContext(context.applicationContext)
        // A crash or a killed process can leave core logs behind;
        // they hold dial errors with destinations, so they do not
        // survive into the next process.
        deleteCoreLogs(context.filesDir)
        Libv2ray.initCoreEnv(context.filesDir.absolutePath, "")
        inited = true
        LivingLog.log("CHAIN", "core ready", mapOf("version" to Libv2ray.checkVersionX()))
    }

    /**
     * Starts (or restarts) the serving instance on the active config.
     * The TUN bridge targets the SOCKS port, not
     * the controller, so a restart keeps the same port. Restarts are for
     * the user's own actions (connect, next exit, retarget) and for the
     * one recovery where the running config holds no living member;
     * pool membership changes alone never restart this instance (the
     * Engine's awake-set callback holds that rule).
     */
    @Synchronized
    fun startServing(
        awake: List<ProxyCandidate>, routingEnabled: Boolean, reason: String = "unspecified",
    ): Boolean {
        val callerFn = LivingLog.callerName(1)
        LivingLog.log(
            "CHAIN", "serving start requested",
            mapOf(
                "candidate" to (awake.firstOrNull()?.name ?: "none"),
                "awakeCount" to awake.size.toString(),
                "routingEnabled" to routingEnabled.toString(),
                "reason" to reason, "callerFn" to callerFn,
                "previousControllerSeq" to controllerId.toString(),
                "previousControllerHash" to controllerHash.toString(16),
                "wasRunning" to (controller != null).toString(),
            ),
        )
        // Build first, stop after: a config that cannot build must
        // never destroy the exit already serving (audit H2/H7).
        // Routing rides only when its geo files are really on disk in
        // the core's environment directory: the core stats them while
        // building the config and fails the whole start when one is
        // missing. Enabled but incomplete data therefore builds the
        // config without the preset instead, and says so once per build.
        // The DNS mechanism rides either way (see DnsConfig), with
        // fakedns present only while routing is active.
        val routingActive = routingEnabled && GeoAssets.allValid(coreEnvDir)
        when {
            routingActive -> LivingLog.log("CHAIN", "routing active")
            routingEnabled -> LivingLog.log("CHAIN", "routing paused, geo data missing or corrupt")
            else -> LivingLog.log("CHAIN", "routing off")
        }
        val config = servingConfig(awake, routingActive) ?: run {
            LivingLog.log(
                "CHAIN", "serving config build failed",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
            return false
        }
        logConfigShape("serving", config)
        val previousConfig = lastGoodConfig
        val previousName = lastGoodName
        stopServing("serving restart: $reason")
        // Each serving run starts with clean core logs, so the tail
        // read at stop belongs to this run alone. Deleted, not
        // truncated in place: nothing of the last run remains.
        coreEnvDir?.let { dir -> deleteCoreLogs(dir) }
        if (tryStart(config, reason)) {
            lastGoodConfig = config
            lastGoodName = awake.first().name
            LivingLog.log(
                "CHAIN",
                "serving started",
                mapOf(
                    "serving" to awake.first().name,
                    "awake" to awake.joinToString(", ") { it.name },
                    "socks" to SOCKS_PORT.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ) + controllerFields(),
            )
            return true
        }
        // Slice 3: corrupt geo the framing check cannot see must
        // not brick the connect. One retry with the routing preset
        // off, named in the log; the session connects unrouted
        // instead of not at all.
        if (routingActive) {
            LivingLog.log("CHAIN", "serving retry with routing off, geo data refused by core")
            val retryConfig = servingConfig(awake, routingActive = false)
            if (retryConfig != null && tryStart(retryConfig, "routing-off retry: $reason")) {
                lastGoodConfig = retryConfig
                lastGoodName = awake.first().name
                LivingLog.log(
                    "CHAIN", "serving started routing-off after geo refusal",
                    mapOf("reason" to reason, "callerFn" to callerFn) + controllerFields(),
                )
                return true
            }
            LivingLog.log("CHAIN", "serving routing-off retry failed")
        }
        // The new exit did not start. Where this manager controls
        // the outcome, the previous exit is restored rather than
        // destroyed: the old controller had to stop first (one
        // SOCKS port, PattNG's single-controller shape), so the
        // rollback restarts its exact config. A first start with
        // nothing before it has nothing to roll back to.
        if (previousConfig != null) {
            LivingLog.log(
                "CHAIN", "serving start failed, restoring previous exit",
                mapOf("serving" to (previousName ?: "unknown")),
            )
            if (tryStart(previousConfig, "rollback to previous exit: $reason")) {
                lastGoodConfig = previousConfig
                lastGoodName = previousName
                LivingLog.log(
                    "CHAIN", "previous exit restored",
                    mapOf("reason" to reason, "callerFn" to callerFn) + controllerFields(),
                )
            } else {
                lastGoodConfig = null
                lastGoodName = null
                LivingLog.log("CHAIN", "previous exit could not be restored")
            }
        }
        return false
    }

    /**
     * One controller start attempt with port-collision retry: a
     * just-stopped core can hold the SOCKS port for a moment, so a
     * failed start retries with a fresh controller a few times
     * before it counts as refused. Every failed controller is
     * stopped before it is dropped, never leaked, and a start that
     * returns without the core running counts as failed, PattNG's
     * isRunning check after startLoop (CoreServiceManager). An
     * interrupt during the retry wait stops the retries, restores
     * the flag, and still leaves no controller half-started.
     */
    private fun tryStart(config: String, reason: String = "unspecified"): Boolean {
        var interrupted = false
        try {
            for (attempt in 1..3) {
                val ctrlSeq = controllerSeq.incrementAndGet()
                val ctrl = Libv2ray.newCoreController(object : CoreCallbackHandler {
                    override fun startup(): Long = 0
                    override fun shutdown(): Long = 0
                    override fun onEmitStatus(l: Long, s: String?): Long {
                        if (!s.isNullOrBlank()) {
                            LivingLog.log(
                                "CHAIN", "core status: " + LivingLog.redact(s.take(512)),
                                mapOf(
                                    "controllerSeq" to ctrlSeq.toString(),
                                    "statusLevel" to l.toString(),
                                ),
                            )
                        }
                        return 0
                    }
                })
                var retryable = false
                val attemptStartedAt = System.currentTimeMillis()
                try {
                    ctrl.startLoop(config, 0)
                    if (runCatching { ctrl.isRunning }.getOrDefault(false)) {
                        controller = ctrl
                        controllerId = ctrlSeq
                        controllerHash = System.identityHashCode(ctrl)
                        LivingLog.log(
                            "CHAIN", "serving controller running",
                            mapOf(
                                "attempt" to attempt.toString(),
                                "reason" to reason,
                                "startMs" to (System.currentTimeMillis() - attemptStartedAt).toString(),
                            ) + controllerFields(),
                        )
                        return true
                    }
                    retryable = true
                    LivingLog.log(
                        "CHAIN", "serving start returned but core not running",
                        mapOf(
                            "attempt" to attempt.toString(),
                            "controllerSeq" to ctrlSeq.toString(),
                            "controllerHash" to System.identityHashCode(ctrl).toString(16),
                            "reason" to reason,
                        ),
                    )
                } catch (e: Exception) {
                    val message = (e.message ?: "").lowercase()
                    retryable = "bind" in message || "address already in use" in message ||
                        "port" in message
                    LivingLog.log(
                        "CHAIN", "serving start failed",
                        mapOf(
                            "attempt" to attempt.toString(),
                            "controllerSeq" to ctrlSeq.toString(),
                            "controllerHash" to System.identityHashCode(ctrl).toString(16),
                            "retryable" to retryable.toString(),
                            "reason" to reason,
                            "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                        ),
                    )
                }
                // Failed controller cleanup: stopped, never leaked.
                runCatching { ctrl.stopLoop() }
                if (!retryable) return false
                if (attempt < 3) {
                    try {
                        Thread.sleep(300L * attempt)
                    } catch (e: InterruptedException) {
                        interrupted = true
                        return false
                    }
                }
            }
            return false
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    @Synchronized
    fun stopServing(reason: String = "unspecified") {
        val callerFn = LivingLog.callerName(1)
        val stopStartedAt = System.currentTimeMillis()
        LivingLog.log(
            "CHAIN", "serving stop requested",
            mapOf(
                "running" to (controller != null).toString(),
                "reason" to reason, "callerFn" to callerFn,
            ) + controllerFields(),
        )
        val ctrl = controller ?: run {
            lastGoodConfig = null
            lastGoodName = null
            // The warnings tail is owed on every stop, even one
            // with no controller left: a failed start can leave
            // the only explanation in the error log.
            coreEnvDir?.let { dir ->
                tailIntoLog(File(dir, ERROR_LOG), "core error tail on stop, no controller", reason)
                deleteCoreLogs(dir)
            }
            LivingLog.log(
                "CHAIN", "serving stop no-op, no controller",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
            return
        }
        controller = null
        lastGoodConfig = null
        lastGoodName = null
        runCatching { ctrl.stopLoop() }
        LivingLog.log(
            "CHAIN", "serving stopped",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "stopMs" to (System.currentTimeMillis() - stopStartedAt).toString(),
            ) + controllerFields(),
        )
        // The core's own record of this run, tailed into the living
        // log with destinations redacted, bounded to the last
        // lines so the export stays small. The files themselves
        // are then deleted: plaintext dial errors do not outlive
        // the session that made them.
        coreEnvDir?.let { dir ->
            tailIntoLog(File(dir, ERROR_LOG), "core error tail on stop", reason)
            deleteCoreLogs(dir)
        }
    }

    private fun deleteCoreLogs(dir: File) {
        runCatching { File(dir, ACCESS_LOG).delete() }
        runCatching { File(dir, ERROR_LOG).delete() }
        lastWarningTailHash = 0
        lastWarningCheckMs = 0L
    }

    /**
     * The in-session bound, run on the traffic poll cadence (the
     * one regular serving call): past the cap, the error log is
     * trimmed in place to its newest lines. The core's log writer
     * appends, so truncating under it keeps later lines landing at
     * the new end; a line caught mid-trim can be lost, which an
     * error log at warning level can afford. Named limit: the
     * fork's writer source is not in the PattNG tree to verify
     * the append flag line by line, so the tail reader also
     * strips NUL padding if the writer ever seeks instead.
     */
    private fun trimErrorLogIfNeeded() {
        val dir = coreEnvDir ?: return
        val file = File(dir, ERROR_LOG)
        runCatching {
            if (!file.isFile || file.length() <= ERROR_LOG_MAX_BYTES) return
            val len = file.length()
            val tail = file.inputStream().use { input ->
                input.skip(len - ERROR_LOG_KEEP_BYTES)
                input.readBytes()
            }
            val text = tail.decodeToString().trimStart('\u0000')
            val cut = text.indexOf('\n')
            file.writeText(if (cut >= 0) text.substring(cut + 1) else text)
        }
    }

    private fun tailIntoLog(file: File, message: String, reason: String = "unspecified") {
        val lines = runCatching {
            if (!file.isFile) return
            // Bounded tail: last 64 KiB only, never the whole file
            // under the CoreManager monitor (audit medium).
            val len = file.length()
            val skip = maxOf(0L, len - 65_536L)
            file.inputStream().use { input ->
                input.skip(skip)
                input.readBytes().decodeToString()
            }.replace("\u0000", "").lines().filter { it.isNotBlank() }.takeLast(20)
        }.getOrNull() ?: return
        if (lines.isEmpty()) return
        // Destinations and addresses are redacted before the tail
        // enters the living log at all, and each line is capped:
        // the access log is the user's browsing destinations, and
        // the export is shareable. Outbound tags and error kinds
        // stay readable, which is what the tail is for.
        val safe = lines.map { LivingLog.redact(it.take(512)) }
        LivingLog.log(
            "CHAIN", message,
            mapOf(
                "lines" to safe.joinToString("\n"),
                "lineCount" to safe.size.toString(),
                "reason" to reason,
            ) + controllerFields(),
        )
    }

    /**
     * Periodic core warnings tail, on the traffic poll cadence:
     * at most one check per 15 seconds, a bounded tail read, and
     * a line only when the redacted tail actually changed since
     * the last one logged. A warning storm therefore shows as
     * one fresh tail per interval, never a flood, and a quiet
     * core adds nothing. Logging only; the file is untouched
     * here beyond the read trimErrorLogIfNeeded already bounds.
     */
    private fun maybeLogCoreWarningsPeriodic() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastWarningCheckMs < 15_000L) return
        lastWarningCheckMs = now
        val dir = coreEnvDir ?: return
        val file = File(dir, ERROR_LOG)
        val lines = runCatching {
            if (!file.isFile || file.length() == 0L) return
            val len = file.length()
            val skip = maxOf(0L, len - 16_384L)
            file.inputStream().use { input ->
                input.skip(skip)
                input.readBytes().decodeToString()
            }.replace("\u0000", "").lines().filter { it.isNotBlank() }.takeLast(8)
        }.getOrNull() ?: return
        if (lines.isEmpty()) return
        val safe = lines.map { LivingLog.redact(it.take(512)) }
        val hash = safe.joinToString("\n").hashCode()
        if (hash == lastWarningTailHash) return
        lastWarningTailHash = hash
        LivingLog.log(
            "CHAIN", "core warnings tail periodic, changed",
            mapOf(
                "lines" to safe.joinToString("\n"),
                "lineCount" to safe.size.toString(),
                "errorLogBytes" to file.length().toString(),
            ) + controllerFields(),
        )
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
        trimErrorLogIfNeeded()
        maybeLogCoreWarningsPeriodic()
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
            if (parts[0] != "proxy") continue
            when (parts[1]) {
                "downlink" -> down += value
                "uplink" -> up += value
            }
        }
        return if (entries == 0) null else down to up
    }

    /**
     * PattNG's real delay test for the running configuration, copied
     * from CoreServiceManager.measureV2rayDelay: the serving
     * controller's native measureDelay against the primary delay
     * test URL, and on failure the fallback URL. The measurement
     * dials through the serving outbound, so a chained config is
     * measured behind the live Aether session, never beside it.
     * Returns round-trip milliseconds, or -1 when both attempts
     * fail or no serving controller runs.
     */
    // PattNG AetherDelayTester.TEST_BUDGET_MS, copied: the budget
    // every profile probe gets. Adaptation, named: PattNG bounds
    // its wait for the Aether listener by it; here it also bounds
    // the blocking native measures, which Mullvad's async ping
    // never needed. A measure that outlives the budget is
    // reported as no reply and its late result discarded.
    const val MEASURE_BUDGET_MS = 12_000L

    /**
     * Generation-scoped serving-measure guard (slice 2, item 5).
     * The slot holds the one measure generation currently
     * allowed to answer. A hung native measure keeps its worker
     * thread, but on budget expiry or caller interrupt its
     * generation is released by compare-and-set, so the next
     * ping claims a fresh generation instead of returning no
     * reply forever behind a poisoned in-flight flag. A late
     * worker clears the slot only if its own generation still
     * owns it, never a successor's.
     */
    private val measureSlot = java.util.concurrent.atomic.AtomicReference<Any?>(null)

    /**
     * Abandoned native worker caps (slice 2). Releasing the
     * caller after PattNG's 12 s test budget must not let the
     * next caller stack another native dial on a hung one
     * without bound. Each native measure holds one permit
     * until the native call itself returns, however long
     * that takes; the caller join timeout never releases it.
     * Candidate permits equal PattNG's real ping concurrency
     * (16), so a checked batch is honest at 16 and spare
     * fill at 2 inside the same cap. Serving permits are 2:
     * the live ping plus one successor after a hung ping is
     * abandoned, never a stack. A measure that cannot take a
     * permit reports no reply at once instead of spawning.
     * Named adaptation: PattNG's batch cancel is its bound;
     * a native call that ignores cancel needs this cap, and
     * its values are PattNG's own concurrency numbers.
     */
    private val candidateMeasurePermits = java.util.concurrent.Semaphore(16, true)
    private val servingMeasurePermits = java.util.concurrent.Semaphore(2, true)

    // Verbose diagnostics: one sequence number per serving
    // measure call, so start, refusal and end lines of the same
    // ping join up and a late worker names its own measure.
    private val servingMeasureSeq = AtomicInteger(0)

    fun isServingRunning(): Boolean {
        val ctrl = controller ?: return false
        return runCatching { ctrl.isRunning }.getOrDefault(false)
    }

    fun measureServingDelay(): Long {
        val probeStart = System.currentTimeMillis()
        val measureId = servingMeasureSeq.incrementAndGet()
        val ctrlAtStart = controller
        val ctrlSeqAtStart = controllerId
        val ctrlHashAtStart = controllerHash
        fun measureFields(): Map<String, String> = mapOf(
            "measureId" to measureId.toString(),
            "controllerSeq" to ctrlSeqAtStart.toString(),
            "controllerHash" to ctrlHashAtStart.toString(16),
            "controllerNowSeq" to controllerId.toString(),
            "servingPermitsFree" to servingMeasurePermits.availablePermits().toString(),
            "servingPermitsWaiting" to servingMeasurePermits.queueLength.toString(),
            "candidatePermitsFree" to candidateMeasurePermits.availablePermits().toString(),
            "candidatePermitsWaiting" to candidateMeasurePermits.queueLength.toString(),
            "elapsedMs" to (System.currentTimeMillis() - probeStart).toString(),
        )
        LivingLog.log("PROBE", "serving measure start", measureFields())
        val ctrl = ctrlAtStart ?: run {
            LivingLog.log("PROBE", "serving measure end, no controller", measureFields())
            return -1L
        }
        if (!runCatching { ctrl.isRunning }.getOrDefault(false)) {
            LivingLog.log("PROBE", "serving measure end, controller not running", measureFields())
            return -1L
        }
        if (!AetherSupervisor.isRunning()) {
            LivingLog.log("PROBE", "serving measure end, aether not running", measureFields())
            return -1L
        }
        val generation = Any()
        if (!measureSlot.compareAndSet(null, generation)) {
            LivingLog.log(
                "PROBE", "serving measure end, measure slot busy",
                measureFields() + mapOf(
                    "slotOwnerHash" to (measureSlot.get()?.let { System.identityHashCode(it) } ?: 0).toString(16),
                    "generationHash" to System.identityHashCode(generation).toString(16),
                ),
            )
            return -1L
        }
        if (!servingMeasurePermits.tryAcquire()) {
            measureSlot.compareAndSet(generation, null)
            LivingLog.log(
                "CHAIN", "serving measure refused, hung native workers at cap",
                measureFields(),
            )
            return -1L
        }
        val result = java.util.concurrent.atomic.AtomicLong(-1L)
        val worker = Thread({
            try {
                var time = -1L
                try {
                    time = ctrl.measureDelay(DELAY_TEST_URL)
                } catch (e: Exception) {
                    LivingLog.log(
                        "CHAIN", "delay measure failed",
                        mapOf(
                            "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                        ) + measureFields(),
                    )
                }
                if (time == -1L) {
                    try {
                        time = ctrl.measureDelay(DELAY_TEST_URL2)
                    } catch (e: Exception) {
                        LivingLog.log(
                            "CHAIN", "delay measure fallback failed",
                            mapOf(
                                "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                            ) + measureFields(),
                        )
                    }
                }
                result.set(time)
            } finally {
                val slotWasOurs = measureSlot.compareAndSet(generation, null)
                servingMeasurePermits.release()
                LivingLog.log(
                    "PROBE", "serving measure worker finished",
                    measureFields() + mapOf(
                        "delayMs" to result.get().toString(),
                        "slotWasOurs" to slotWasOurs.toString(),
                        "generationHash" to System.identityHashCode(generation).toString(16),
                    ),
                )
            }
        }, "wayout-measure")
        worker.isDaemon = true
        try {
            worker.start()
        } catch (e: Exception) {
            measureSlot.compareAndSet(generation, null)
            servingMeasurePermits.release()
            LivingLog.log(
                "PROBE", "serving measure end, worker start failed",
                measureFields() + mapOf(
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                ),
            )
            return -1L
        }
        try {
            worker.join(MEASURE_BUDGET_MS)
        } catch (e: InterruptedException) {
            // Watcher replacement interrupts the join: release
            // this generation, restore the interrupt so the
            // replaced watcher exits, report no reply. The
            // worker's late result is discarded by generation.
            measureSlot.compareAndSet(generation, null)
            LivingLog.log("PROBE", "serving measure end, caller interrupted", measureFields())
            Thread.currentThread().interrupt()
            return -1L
        }
        if (worker.isAlive) {
            LivingLog.log(
                "CHAIN", "delay measure exceeded PattNG test budget, no reply",
                measureFields(),
            )
            measureSlot.compareAndSet(generation, null)
            return -1L
        }
        val measured = result.get()
        LivingLog.log(
            "PROBE", "serving measure end",
            measureFields() + mapOf("delayMs" to measured.toString()),
        )
        return measured
    }

    /**
     * PattNG's real delay test for one candidate config, copied from
     * RealPingWorkerService.startRealPing chained form: the
     * speedtest configuration (CoreConfigManager
     * .getV2rayConfig4Speedtest, postProcessForSpeedtest trimming:
     * log warning, no inbounds, no routing rules, no dns, no stats,
     * no policy, primary outbound only, mux and target strategy
     * cleared by trimOutboundsForSpeedtest) measured behind the
     * live Aether session through CoreNativeManager
     * .measureOutboundDelay, which is the native batch measurement
     * against the primary delay test URL. The candidate outbound
     * dials the Aether SOCKS port, so its own server is reached
     * only through the chain, never directly. Returns round-trip
     * milliseconds, or -1 when the test fails or its batch was
     * cancelled.
     */
    fun measureCandidateDelay(candidate: ProxyCandidate, batch: String): Long {
        val probeStart = System.currentTimeMillis()
        fun candidateFields(): Map<String, String> = mapOf(
            "name" to candidate.name, "batch" to batch.take(8),
            "candidatePermitsFree" to candidateMeasurePermits.availablePermits().toString(),
            "candidatePermitsWaiting" to candidateMeasurePermits.queueLength.toString(),
            "servingPermitsFree" to servingMeasurePermits.availablePermits().toString(),
            "elapsedMs" to (System.currentTimeMillis() - probeStart).toString(),
        ) + controllerFields()
        LivingLog.log("PROBE", "candidate measure start", candidateFields())
        val config = speedtestConfig(candidate) ?: run {
            LivingLog.log("PROBE", "candidate measure end, config rejected", candidateFields())
            return -1L
        }
        // Timeout wrapper (slice 2, item 5), named adaptation:
        // PattNG's batch cancel ends a measurement, but a native
        // call that ignores cancel would wedge its caller, the
        // spare keeper above all. The native call therefore
        // runs on a daemon worker bounded by PattNG's test
        // budget; on expiry or caller interrupt the caller
        // returns no reply and the late result is discarded.
        // The batch stays the caller's to cancel: cancelling a
        // shared batch here would kill sibling measurements.
        // Queue for a permit instead of refusing: a refusal was
        // counted as a tested candidate by the batch, burning
        // the 48 budget on candidates never measured (device
        // log 2026-12-12: 32 refusals in one batch). PattNG's
        // limiter queues; the wait is bounded by its test
        // budget, after which the candidate honestly fails.
        val permitWaitStart = System.currentTimeMillis()
        val acquired = try {
            candidateMeasurePermits.tryAcquire(
                MEASURE_BUDGET_MS, java.util.concurrent.TimeUnit.MILLISECONDS,
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        LivingLog.log(
            "PROBE", "candidate measure permit acquire",
            candidateFields() + mapOf(
                "acquired" to acquired.toString(),
                "permitWaitMs" to (System.currentTimeMillis() - permitWaitStart).toString(),
            ),
        )
        if (!acquired) {
            LivingLog.log(
                "CHAIN", "candidate measure permit wait exceeded PattNG test budget",
                candidateFields(),
            )
            return -1L
        }
        val result = java.util.concurrent.atomic.AtomicLong(-1L)
        val worker = Thread({
            try {
                result.set(
                    try {
                        Libv2ray.measureOutboundDelayInBatch(batch, config, DELAY_TEST_URL)
                    } catch (e: Exception) {
                        LivingLog.log(
                            "CHAIN", "candidate delay measure failed",
                            candidateFields() + mapOf(
                                "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                            ),
                        )
                        -1L
                    },
                )
            } finally {
                candidateMeasurePermits.release()
                LivingLog.log(
                    "PROBE", "candidate measure worker finished, permit released",
                    candidateFields() + mapOf("delayMs" to result.get().toString()),
                )
            }
        }, "wayout-candidate-measure")
        worker.isDaemon = true
        try {
            worker.start()
        } catch (e: Exception) {
            candidateMeasurePermits.release()
            LivingLog.log(
                "PROBE", "candidate measure end, worker start failed",
                candidateFields() + mapOf(
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                ),
            )
            return -1L
        }
        try {
            worker.join(MEASURE_BUDGET_MS)
        } catch (e: InterruptedException) {
            LivingLog.log("PROBE", "candidate measure end, caller interrupted", candidateFields())
            Thread.currentThread().interrupt()
            return -1L
        }
        if (worker.isAlive) {
            LivingLog.log(
                "CHAIN", "candidate delay measure exceeded PattNG test budget, no reply",
                candidateFields(),
            )
            return -1L
        }
        LivingLog.log(
            "PROBE", "candidate measure end",
            candidateFields() + mapOf("delayMs" to result.get().toString()),
        )
        return result.get()
    }

    /**
     * PattNG CoreNativeManager.cancelOutboundDelays: ends the
     * measurements of a batch at once, running ones return -1 and
     * so do those that start later.
     */
    fun cancelCandidateDelays(batch: String, reason: String = "unspecified") {
        val callerFn = LivingLog.callerName(1)
        LivingLog.log(
            "CHAIN", "candidate batch cancel requested",
            mapOf(
                "batch" to batch.take(8), "reason" to reason, "callerFn" to callerFn,
                "candidatePermitsFree" to candidateMeasurePermits.availablePermits().toString(),
                "candidatePermitsWaiting" to candidateMeasurePermits.queueLength.toString(),
            ) + controllerFields(),
        )
        try {
            Libv2ray.cancelOutboundDelays(batch)
            LivingLog.log(
                "CHAIN", "candidate batch cancel done",
                mapOf("batch" to batch.take(8), "reason" to reason, "callerFn" to callerFn),
            )
        } catch (e: Exception) {
            LivingLog.log(
                "CHAIN", "cancel candidate delays failed",
                mapOf(
                    "batch" to batch.take(8), "reason" to reason, "callerFn" to callerFn,
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                ),
            )
        }
    }

    /**
     * The speedtest configuration for one candidate: PattNG's
     * postProcessForSpeedtest shape. Only the primary outbound,
     * tagged proxy (PattNG TAG_PROXY), plus the Aether outbound it
     * dials through. No target strategy anywhere; mux stays
     * explicitly disabled as OutboundBuilder emits it for serving,
     * where PattNG's trim clears it to absent. Both mean mux off.
     */
    private fun speedtestConfig(candidate: ProxyCandidate): String? {
        val built = OutboundBuilder.buildOutboundChecked(candidate, tag = "proxy", includeMux = false)
        val outbound = built.outbound ?: run {
            LivingLog.log(
                "CHAIN", "candidate rejected, outbound not built",
                mapOf("name" to candidate.name, "reason" to (built.rejectReason ?: "unknown")),
            )
            return null
        }
        // PattNG postProcessForSpeedtest shape: the full unified
        // config trimmed, inbounds and routing rules cleared,
        // dns/stats/policy absent, mux and targetStrategy removed
        // from every outbound. Outbound list and order are the
        // serving list: chain hops, direct, block, dns-out.
        val json = buildJsonObject {
            put("remarks", candidate.name)
            put("log", buildJsonObject { put("loglevel", "warning") })
            put("inbounds", buildJsonArray { })
            put(
                "outbounds",
                buildJsonArray {
                    add(outbound)
                    add(aetherOutbound(includeMux = false))
                    add(RoutingRules.directOutbound())
                    add(RoutingRules.blockOutbound())
                    add(DnsConfig.dnsOutbound())
                },
            )
            put(
                "routing",
                buildJsonObject {
                    put("domainStrategy", "AsIs")
                    put("rules", buildJsonArray { })
                },
            )
        }
        val text = json.toString()
        logConfigShape("speedtest", text)
        return text
    }

    /** A trace fetch through any local SOCKS port: the serving instance, or an OpenExit port for one candidate's chain. */
    fun fetchTrace(socksPort: Int, timeoutMs: Int): ExitProof? {
        // Trace host fallback, named adaptation: PattNG proves a
        // chain by measureDelay alone and never gates on a trace
        // host. One trace host refusing through an exit (device
        // log 2026-12-12: proof failed in 1.9 s while watcher
        // measureDelay answered 400 to 630 ms) must not strand
        // the session. Each host gets an equal share of the
        // budget, and every failure reason is logged, never
        // swallowed.
        val hosts = listOf(TRACE_HOST, "cp.cloudflare.com", "one.one.one.one")
        val perHostMs = maxOf(2_000, timeoutMs / hosts.size)
        for (host in hosts) {
            val proof = fetchTraceHost(socksPort, host, perHostMs)
            if (proof != null) return proof
        }
        return null
    }

    private fun fetchTraceHost(socksPort: Int, host: String, timeoutMs: Int): ExitProof? {
        return try {
            val response = SocksHttp.get(socksPort, host, TRACE_PATH, timeoutMs)
            if (response.status != 200) {
                LivingLog.log(
                    "CHAIN", "trace proof failed",
                    mapOf("host" to host, "status" to response.status.toString()),
                )
                return null
            }
            val fields = HashMap<String, String>()
            for (line in response.body.lines()) {
                val eq = line.indexOf('=')
                if (eq > 0) fields[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            val ip = fields["ip"] ?: return null
            // The trace body is remote text: its ip field is proven
            // a literal before it names the exit, feeds cleanness,
            // or reaches the screen. A loc that is not a country
            // code shape is dropped, not displayed.
            if (!Cleanness.isValidIpLiteral(ip)) {
                LivingLog.log("CHAIN", "trace proof refused, ip field is not an IP literal")
                return null
            }
            val loc = fields["loc"]?.takeIf { it.length == 2 && it.all { c -> c.isLetter() } } ?: ""
            ExitProof(ip = ip, country = loc, warp = fields["warp"] ?: "?")
        } catch (e: Exception) {
            LivingLog.log(
                "CHAIN", "trace proof failed",
                mapOf("host" to host, "error" to (e.message ?: e.javaClass.simpleName)),
            )
            null
        }
    }

    // PattNG exitTurns: the exit takes one core at a time, so
    // candidate country proofs take turns on this lock.
    private val exitLock = Any()

    /**
     * Country proof for one candidate before it serves:
     * PattNG CoreNativeManager.openExit copied. The config
     * carries the candidate outbound tagged exit-node
     * (AppConfig.TAG_EXIT_NODE) with the Aether outbound it
     * dials through; openExit opens a mixed inbound on
     * loopback inside the measurement instance and returns
     * its port, the trace fetch through that port proves
     * where the candidate chain exits, closeExit ends it.
     * Each successful open is followed by close, however the
     * fetch ends. Null when the exit does not open or the
     * trace does not land; the caller rejects the candidate
     * for a chosen country and continues its batch.
     */
    fun proveCandidateExit(candidate: ProxyCandidate, timeoutMs: Int): ExitProof? {
        val built = OutboundBuilder.buildOutboundChecked(candidate, tag = "exit-node", includeMux = false)
        val outbound = built.outbound ?: run {
            LivingLog.log(
                "CHAIN", "candidate country proof rejected, outbound not built",
                mapOf("name" to candidate.name, "reason" to (built.rejectReason ?: "unknown")),
            )
            return null
        }
        val json = buildJsonObject {
            put("remarks", candidate.name)
            put("log", buildJsonObject { put("loglevel", "warning") })
            put("inbounds", buildJsonArray { })
            put(
                "outbounds",
                buildJsonArray {
                    add(outbound)
                    add(aetherOutbound(includeMux = false))
                },
            )
            put(
                "routing",
                buildJsonObject {
                    put("domainStrategy", "AsIs")
                    put("rules", buildJsonArray { })
                },
            )
        }
        val config = json.toString()
        logConfigShape("candidate-proof", config)
        synchronized(exitLock) {
            val startedAt = System.currentTimeMillis()
            var opened = false
            try {
                val port = Libv2ray.openExit(config).toInt()
                opened = true
                LivingLog.log(
                    "CHAIN", "candidate exit opened for country proof",
                    mapOf(
                        "name" to candidate.name, "port" to port.toString(),
                        "timeoutMs" to timeoutMs.toString(),
                    ) + controllerFields(),
                )
                val proof = fetchTrace(port, timeoutMs)
                LivingLog.log(
                    "CHAIN", "candidate country proof finished",
                    mapOf(
                        "name" to candidate.name,
                        "loc" to (proof?.country ?: "none"),
                        "ip" to (proof?.ip ?: "none"),
                        "elapsedMs" to (System.currentTimeMillis() - startedAt).toString(),
                    ),
                )
                return proof
            } catch (e: Exception) {
                LivingLog.log(
                    "CHAIN", "candidate exit did not open for country proof",
                    mapOf(
                        "name" to candidate.name,
                        "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                        "elapsedMs" to (System.currentTimeMillis() - startedAt).toString(),
                    ),
                )
                return null
            } finally {
                if (opened) {
                    try {
                        Libv2ray.closeExit()
                    } catch (e: Exception) {
                        LivingLog.log(
                            "CHAIN", "candidate exit close failed",
                            mapOf(
                                "name" to candidate.name,
                                "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                            ),
                        )
                    }
                }
            }
        }
    }

    /**
     * Entry-alone liveness with more than one witness (slice 2,
     * item 6): the Cloudflare trace through the Aether SOCKS,
     * then PattNG's two delay test URLs through the same SOCKS
     * as plain HTTPS fetches. Entry is alive when any witness
     * answers; dead only when every witness fails, so one
     * blocked trace host cannot condemn a living entry. Each
     * witness gets [timeoutMs]; witnesses run only until the
     * first answer.
     */
    fun entryAlive(timeoutMs: Int): Boolean {
        if (fetchTrace(AetherSupervisor.PORT, timeoutMs) != null) return true
        for ((host, path) in listOf(
            "www.gstatic.com" to "/generate_204",
            "www.google.com" to "/generate_204",
        )) {
            val answered = runCatching {
                SocksHttp.get(AetherSupervisor.PORT, host, path, timeoutMs).status == 204
            }.getOrDefault(false)
            if (answered) return true
        }
        return false
    }

    /**
     * The serving config: one local SOCKS inbound, the active
     * config's single outbound named directly (PattNG serves one
     * profile, no balancer, no observatory), the
     * Aether outbound every member dials through, and the stats and
     * policy blocks that switch the core's outbound traffic counters on.
     * Those two blocks are PattNG's: its CoreConfigManager injects the
     * same pair into every config it runs, and without them the core
     * records no counters at all, so the notification speeds would read
     * zero forever. No outbound carries a target strategy anywhere
     * (rule R1).
     *
     * PattNG's DNS mechanism (DnsConfig) rides in this config: the
     * dns section, the dns-out outbound after the Aether outbound,
     * and the DNS rules at the top of the rule list (the port-53
     * hijack, the domestic resolver's direct rule when routing is
     * active, and the resolver module's upstream queries through the
     * active exit). The fakedns server and the "fakedns" sniffing
     * destOverride ride only while routing is active, PattNG's
     * fakeDNS-off shape when it is not (DnsConfig class doc).
     * Without the hijack, app
     * DNS queries would fall through to the exit outbound and out the exit
     * config as raw UDP, which an exit server may not relay at all.
     *
     * Named limit (slice 3): the SOCKS inbound is loopback
     * no-auth, PattNG's shape, so any local app that knows the
     * port can dial it directly and bypass per-app rules
     * and routing, and the Aether SOCKS beside it (10819) has
     * the same property and also bypasses the exit config,
     * leaving from the entry alone. Neither leaves the device;
     * closing them needs auth both bridges speak, which Hev's
     * config does not offer. The settings UI and the README say
     * the same beside the split and routing choices.
     *
     * With routing active, PattNG's Iran preset (RoutingRules) rides
     * behind the DNS rules and in front of the catch-all rule, and its
     * two outbounds, direct and block, join the outbounds after dns-out:
     * LAN and Iranian traffic and BitTorrent go direct, ads and
     * UDP 443 are blocked, domestic names resolve direct, and
     * the rest still takes the chain. Routing is active only
     * when the preference is on and the geo files are present (see
     * startServing); otherwise no direct or block outbound exists, so
     * traffic that cannot use the chain does not leave the phone.
     */
    private fun logConfigShape(kind: String, config: String) {
        val root = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(config) as kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: run {
            LivingLog.log("CHAIN", "config shape unparseable", mapOf("kind" to kind))
            return
        }
        fun tags(key: String): String =
            (root[key] as? kotlinx.serialization.json.JsonArray)?.joinToString(",") { el ->
                val o = el as? kotlinx.serialization.json.JsonObject
                val tag = (o?.get("tag") as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "?"
                val proto = (o?.get("protocol") as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "?"
                "$tag:$proto"
            } ?: "none"
        val rules = ((root["routing"] as? kotlinx.serialization.json.JsonObject)
            ?.get("rules") as? kotlinx.serialization.json.JsonArray)?.size ?: 0
        val dnsServers = ((root["dns"] as? kotlinx.serialization.json.JsonObject)
            ?.get("servers") as? kotlinx.serialization.json.JsonArray)?.size ?: 0
        LivingLog.log(
            "CHAIN", "config shape",
            mapOf(
                "kind" to kind,
                "topKeys" to root.keys.joinToString(","),
                "inbounds" to tags("inbounds"),
                "outbounds" to tags("outbounds"),
                "rules" to rules.toString(),
                "dnsServers" to dnsServers.toString(),
                "bytes" to config.length.toString(),
            ),
        )
    }

    private fun servingConfig(awake: List<ProxyCandidate>, routingActive: Boolean): String? {
        // One serving outbound: the active config, first in the awake
        // set's serving order. PattNG serves one profile, never a
        // balanced set. Balancing all five awake configs let the core
        // route app traffic through a slow or dead spare while the
        // screen proved the active exit (2026-12-10 log: app
        // connections out proxy-2, EXIT_DOWN on a spare, no traffic
        // while Connected). The spares stay pool-side; a failover or
        // user switch rebuilds serving onto the new active. No
        // balancer and no observatory: PattNG serves one profile
        // directly, and a single member behind leastLoad stalls all
        // app traffic the moment the observatory marks it
        // unqualified ("least load: no qualified outbound", user log
        // 2026-12-11), while the heartbeat still answers. Catch-all
        // and DNS-module rules name proxy-0 directly.
        val active = awake.firstOrNull() ?: return null
        val builtActive = OutboundBuilder.buildOutboundChecked(active, tag = "proxy")
        val activeOutbound = builtActive.outbound ?: run {
            LivingLog.log(
                "CHAIN", "serving candidate rejected, outbound not built",
                mapOf("name" to active.name, "reason" to (builtActive.rejectReason ?: "unknown")),
            )
            return null
        }
        // PattNG outbound order: chain hops prepended, template
        // direct and block always present, dns-out appended.
        val outbounds = buildJsonArray {
            add(activeOutbound)
            add(aetherOutbound())
            add(RoutingRules.directOutbound())
            add(RoutingRules.blockOutbound())
            add(DnsConfig.dnsOutbound())
        }
        val json = buildJsonObject {
            put("remarks", active.name)
            put("stats", buildJsonObject { })
            put(
                "log",
                buildJsonObject {
                    // PattNG's loglevel default, warning, and no
                    // access log at all: an access line per
                    // connection is per-connection disk IO and a
                    // plaintext record of every destination, so
                    // destinations never reach disk. The error
                    // log stays, bounded in session, tailed into
                    // the living log redacted at stop, and deleted
                    // at stop, at the next start and at init.
                    put("loglevel", "warning")
                    put("access", "none")
                    coreEnvDir?.let { dir ->
                        put("error", File(dir, ERROR_LOG).absolutePath)
                    }
                },
            )
            put(
                "policy",
                buildJsonObject {
                    put(
                        "levels",
                        buildJsonObject {
                            put("0", buildJsonObject { put("uplinkOnly", 0); put("downlinkOnly", 0) })
                            put("12", buildJsonObject { put("connIdle", 12); put("uplinkOnly", 0); put("downlinkOnly", 0) })
                        },
                    )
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
                            put("tag", "socks")
                            // Internal loopback inbound: the TUN
                            // bridge and the proofs dial it with no
                            // auth, so it stays loopback and
                            // credential free whatever the LAN
                            // sharing settings say.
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
                                            // Only with the fakedns server
                                            // present, PattNG's pairing
                                            // of the two under one flag.
                                            if (routingActive) add(JsonPrimitive("fakedns"))
                                        },
                                    )
                                    put("routeOnly", false)
                                },
                            )
                        },
                    )
                    // PattNG proxy sharing copy (configureInbounds):
                    // sharing on drops the loopback listen so the
                    // SOCKS inbound binds every interface, the port
                    // is the user's, and credentials switch auth to
                    // password with one account. Named adaptations:
                    // explicit 0.0.0.0, a second inbound beside the
                    // internal loopback one so auth never locks the
                    // bridge out, and a credentials switch gates the
                    // account (off is noauth whatever the fields hold).
                    val ctx = appContext
                    if (ctx != null && Engine.lanSharing(ctx)) {
                        val user = Engine.lanUsername(ctx).trim()
                        val pass = Engine.lanPassword(ctx).trim()
                        val auth = Engine.lanAuthEnabled(ctx) &&
                            user.isNotEmpty() && pass.isNotEmpty()
                        add(
                            buildJsonObject {
                                put("tag", "socks-lan")
                                put("listen", "0.0.0.0")
                                put("port", Engine.lanPort(ctx))
                                put("protocol", "socks")
                                put(
                                    "settings",
                                    buildJsonObject {
                                        if (auth) {
                                            put("auth", "password")
                                            put(
                                                "accounts",
                                                buildJsonArray {
                                                    add(
                                                        buildJsonObject {
                                                            put("user", user)
                                                            put("pass", pass)
                                                        },
                                                    )
                                                },
                                            )
                                        } else {
                                            put("auth", "noauth")
                                        }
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
                                                if (routingActive) add(JsonPrimitive("fakedns"))
                                            },
                                        )
                                        put("routeOnly", false)
                                    },
                                )
                            },
                        )
                    }
                },
            )
            put("outbounds", outbounds)
            put("dns", DnsConfig.buildDnsSection(routingActive))
            put(
                "routing",
                buildJsonObject {
                    put("domainStrategy", "AsIs")
                    put(
                        "rules",
                        buildJsonArray {
                            for (rule in DnsConfig.buildRules(routingActive)) add(rule)
                            if (routingActive) {
                                for (rule in RoutingRules.buildRules()) add(rule)
                            }
                        },
                    )
                },
            )
        }
        return json.toString()
    }

    private fun aetherOutbound(includeMux: Boolean = true) = buildJsonObject {
        // PattNG chain hop shape: tag proxy-<resolvedTag>-<index>,
        // socks settings flat, streamSettings network tcp, mux
        // forced off. Speedtest trimming removes mux.
        put("tag", "proxy-proxy-1")
        put("protocol", "socks")
        put(
            "settings",
            buildJsonObject {
                put("address", "127.0.0.1")
                put("port", AetherSupervisor.PORT)
            },
        )
        put("streamSettings", buildJsonObject { put("network", "tcp") })
        if (includeMux) {
            put("mux", buildJsonObject { put("enabled", false); put("concurrency", -1) })
        }
    }
}
