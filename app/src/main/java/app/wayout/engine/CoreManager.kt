// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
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
 * Data flow: Engine hands startServing the awake set whose first
 * member serves; candidate delay and country proof run in the native
 * measurement instance behind the Aether SOCKS; trace fetches prove
 * where a chain exits; traffic counters feed the watcher and the
 * notification. This file owns native lifecycle safety: bounded
 * workers for every native call, generation-scoped measure guards,
 * and permits so a hung native call can never stack dials beside
 * live traffic or burn battery behind a dead road.
 *
 * Evidence rule (Dec 2026): a delay answer is a small check. Under
 * the upload limit small checks can pass while bulk dies, and a
 * trace answer proves exit identity, not bulk carriage. Callers
 * combine these with received bytes and proved candidates; nothing
 * here alone declares a road healthy.
 *
 * File map: init and latched native failure; serving lifecycle and
 * bounded native start/stop; core logs; traffic counters; serving
 * and candidate delay measurement; trace and country proof; entry
 * witness; serving config construction.
 *
 * The serving config carries PattNG's DNS mechanism (see DnsConfig):
 * a dns section with fakedns first while routing is active, a dns-out
 * outbound behind a port-53 hijack rule, and the resolver's upstream
 * queries through the active exit. Routing off omits the fakedns
 * server and the internal inbound's sniffing destOverride,
 * PattNG's fakeDNS-off shape, unless manual bypass domains stand
 * (ManualRouting), which join the fakedns scope and bring their
 * own domestic server and direct rules in either routing state,
 * internal inbound only. The LAN inbound never carries the
 * fakedns destOverride in any state: a fake address is an
 * internal token, and a guest dialing one meets the LAN guard's
 * fakedns-pool block instead of reverting to its domain.
 * Its one direct outbound is
 * the routing preset's, present only when routing is on (see
 * servingConfig).
 */
object CoreManager {
    // Internal loopback SOCKS: TUN bridge, proofs and cleanness
    // dial it without auth, so it never carries the LAN
    // credentials. The shared LAN inbound defaults to 11080.
    const val SOCKS_PORT = 11079
    // Loopback SOCKS for the DNS test button alone: its
    // port-53 road chains to the exit (DnsConfig rules)
    // instead of meeting the hijack, so a plain preset
    // server can be proven through the tunnel. LAN sharing
    // refuses this port like the other internal ports.
    const val DNS_TEST_PORT = 11077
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

    /**
     * A native init failure, latched for this process. Seq,
     * initCoreEnv and the version read are one native bring-up:
     * when any of them throws, including a linkage Error, the
     * Go runtime may stand half-initialized, and re-entering it
     * on every retry can crash or loop on poisoned state
     * instead of failing honestly. Later init calls rethrow
     * this failure at once; only a process restart retries the
     * native road. [inited] is set only after the version read
     * proves the core answers, never before it.
     */
    @Volatile
    private var initFailure: Throwable? = null

    /** The directory initCoreEnv points the core at (the app's filesDir), kept so serving builds can check the geo files where the core will look for them. */
    @Volatile
    private var coreEnvDir: File? = null

    @Volatile
    private var controller: CoreController? = null

    /**
     * The last config that started and stayed running, kept so a
     * failed restart can roll back to the exit that was serving
     * instead of leaving the TUN pointing at a dead SOCKS. Guarded by the lifecycle lock below, and it holds
     * the LAN credentials in plaintext when sharing auth is on, because
     * the core config itself must: it lives in memory only,
     * is never logged, and is dropped on a confirmed stop.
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

    /**
     * Native init contract: once per process, proven by the version
     * read answering, never assumed. Failure latches for the process
     * and rethrows at once; only a process restart retries, because a
     * half-initialized Go runtime must not be re-entered per connect.
     */
    @Synchronized
    fun init(context: Context) {
        appContext = context.applicationContext
        // Encrypted-DNS list load rides init, before any
        // serving build reads it. Soft failure inside:
        // the hand seed stands alone.
        EncryptedDns.load(context)
        if (inited) return
        initFailure?.let { failure ->
            // Latched, see initFailure: fail fast on the same
            // honest failure instead of re-entering native
            // init. Engine's prepare catch turns this into its
            // localized failure narration, the existing road.
            LivingLog.log(
                "CHAIN", "core init refused, native init already failed in this process",
                mapOf(
                    "error" to LivingLog.redact(
                        (failure.message ?: failure.javaClass.simpleName).take(512),
                    ),
                ),
            )
            throw IllegalStateException("Core failed to initialize", failure)
        }
        var provenVersion = ""
        try {
            Seq.setContext(context.applicationContext)
            // A crash or a killed process can leave core logs behind;
            // they hold dial errors with destinations, so they do not
            // survive into the next process.
            deleteCoreLogs(context.filesDir)
            Libv2ray.initCoreEnv(context.filesDir.absolutePath, "")
            // Proven, not assumed: the version read is the core
            // answering through the same native road serving
            // will use. A blank version is no proof.
            val version = Libv2ray.checkVersionX()
            if (version.isNullOrBlank()) {
                throw IllegalStateException("Core version unreadable")
            }
            coreEnvDir = context.filesDir
            provenVersion = version
            inited = true
        } catch (e: Throwable) {
            // Throwable, not Exception: a missing or broken
            // native library throws UnsatisfiedLinkError, and
            // that must reach Engine's failure road as a failed
            // connect, never crash the thread or leave inited
            // standing over a core that never proved itself.
            initFailure = e
            inited = false
            LivingLog.log(
                "CHAIN", "core init failed",
                mapOf(
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                    "errorType" to e.javaClass.simpleName,
                ),
            )
            throw IllegalStateException("Core failed to initialize", e)
        }
        // Outside the native try: a logging failure must never
        // un-prove a core that already answered.
        LivingLog.log("CHAIN", "core ready", mapOf("version" to provenVersion))
    }

    // One lifecycle lock serializes serving starts and stops,
    // PattNG's startLock shape, instead of the object monitor:
    // init and the traffic and measure readers never queue
    // behind a native start, and the native calls themselves
    // run on bounded workers below, so even this lock is never
    // held through an unbounded native call.
    private val lifecycleLock = java.util.concurrent.locks.ReentrantLock(true)

    // Abandoned native start and stop workers (finding 2): a
    // start abandoned at its join keeps its worker named here,
    // and the next start or stop joins that worker, bounded,
    // instead of stacking a second native start beside a hung
    // one. Stop workers are named per controller for the same
    // reason: a second stop joins the first stop's worker
    // instead of calling stopLoop twice at once. Both maps are
    // guarded by workerLock and entries leave when their
    // worker finishes.
    private val workerLock = Any()
    private var abandonedStartWorker: Thread? = null
    private var abandonedStartController: CoreController? = null
    private val stopWorkers = java.util.IdentityHashMap<CoreController, Thread>()
    private var cancelWorker: Thread? = null

    /**
     * Joins an abandoned start worker, bounded by the measure
     * budget. True when no abandoned start is outstanding, so
     * a new native start may proceed; false when one is still
     * hung, in which case the caller must not stack another.
     * An interrupt during the join is restored before return.
     */
    private fun joinAbandonedStart(reason: String): Boolean {
        val worker = synchronized(workerLock) { abandonedStartWorker } ?: return true
        if (!worker.isAlive) {
            synchronized(workerLock) {
                if (abandonedStartWorker === worker) {
                    abandonedStartWorker = null
                    abandonedStartController = null
                }
            }
            return true
        }
        var interrupted = false
        try {
            worker.join(MEASURE_BUDGET_MS)
        } catch (e: InterruptedException) {
            interrupted = true
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (worker.isAlive) {
            LivingLog.log(
                "CHAIN", "abandoned serving start still hung, not stacking another",
                mapOf("reason" to reason),
            )
            return false
        }
        synchronized(workerLock) {
            if (abandonedStartWorker === worker) {
                abandonedStartWorker = null
                abandonedStartController = null
            }
        }
        return true
    }

    /** True when a TCP port on [host] is held by a listener right now. */
    private fun portOccupied(host: String, port: Int): Boolean =
        try {
            java.net.ServerSocket().use { probe ->
                probe.reuseAddress = true
                probe.bind(java.net.InetSocketAddress(host, port))
            }
            false
        } catch (e: Exception) {
            true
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
    /**
     * What one serving start really landed: the fallback shapes
     * can drop LAN sharing, the manual DNS choice, the manual
     * bypass list, its geo entries, or the routing preset, and
     * the caller narrates exactly those drops instead of the
     * settings the user asked for. Internal only.
     */
    internal data class ServingStartResult(
        val started: Boolean,
        val lanIncluded: Boolean = false,
        val routingActive: Boolean = false,
        val droppedLan: Boolean = false,
        val droppedManualDns: Boolean = false,
        val droppedManualBypass: Boolean = false,
        val droppedManualGeo: Boolean = false,
        val droppedRouting: Boolean = false,
    )

    internal fun startServing(
        awake: List<ProxyCandidate>, routingEnabled: Boolean, reason: String = "unspecified",
    ): ServingStartResult {
        lifecycleLock.lock()
        try {
            return startServingLocked(awake, routingEnabled, reason)
        } finally {
            lifecycleLock.unlock()
        }
    }

    private fun startServingLocked(
        awake: List<ProxyCandidate>, routingEnabled: Boolean, reason: String,
    ): ServingStartResult {
        val callerFn = LivingLog.callerName(1)
        // Snapshot first: the caller's list can move under us,
        // and no awake.first() below may throw on a list that
        // emptied after the config built.
        val snapshot = awake.toList()
        val activeName = snapshot.firstOrNull()?.name ?: run {
            LivingLog.log(
                "CHAIN", "serving start refused, no candidate",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
            return ServingStartResult(false)
        }
        LivingLog.log(
            "CHAIN", "serving start requested",
            mapOf(
                "candidate" to activeName,
                "awakeCount" to snapshot.size.toString(),
                "routingEnabled" to routingEnabled.toString(),
                "reason" to reason, "callerFn" to callerFn,
                "previousControllerSeq" to controllerId.toString(),
                "previousControllerHash" to controllerHash.toString(16),
                "wasRunning" to (controller != null).toString(),
            ),
        )
        if (!joinAbandonedStart("serving start: $reason")) {
            LivingLog.log(
                "CHAIN", "serving start refused, abandoned start still hung",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
            return ServingStartResult(false)
        }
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
        // A build that throws (a preference read, the manual
        // parser, the outbound builder) is a build failure,
        // never an exception escaping beside a serving core:
        // the previous exit is untouched either way.
        var firstBuild = runCatching {
            servingConfig(snapshot, routingActive, includeLan = true)
        }.getOrElse { e ->
            LivingLog.log(
                "CHAIN", "serving config build threw, previous exit untouched",
                mapOf(
                    "reason" to reason, "callerFn" to callerFn,
                    "error" to LivingLog.redact(
                        (e.message ?: e.javaClass.simpleName).take(512),
                    ),
                ),
            )
            null
        } ?: run {
            LivingLog.log(
                "CHAIN", "serving config build failed",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
            return ServingStartResult(false)
        }
        logConfigShape("serving", firstBuild.text)
        // The shape the user asked for, before any fallback
        // drops a piece of it: the started result reports the
        // difference, never the request as if it landed.
        val wantedBuild = firstBuild
        val previousConfig = lastGoodConfig
        val previousName = lastGoodName
        if (!stopServingLocked("serving restart: $reason", callerFn)) {
            // The old controller is still running and still
            // ours: starting a second one would collide on the
            // SOCKS port and lose the handle to the first.
            LivingLog.log(
                "CHAIN", "serving restart aborted, previous core did not stop",
                mapOf("reason" to reason, "callerFn" to callerFn) + controllerFields(),
            )
            return ServingStartResult(false)
        }
        // LAN port collision, detected by the port itself and
        // not by error wording: with the old core stopped, a
        // LAN port still held is another app's. Sharing gives
        // way for this session and serving continues without
        // it, said plainly in the log, never a killed session.
        if (firstBuild.lanIncluded && firstBuild.lanPort in 1..65535 &&
            portOccupied("0.0.0.0", firstBuild.lanPort)
        ) {
            LivingLog.log(
                "CHAIN",
                "LAN sharing off this session, its port is held by another app, serving continues without sharing",
                mapOf("lanPort" to firstBuild.lanPort.toString(), "reason" to reason),
            )
            runCatching {
                servingConfig(snapshot, routingActive, includeLan = false)
            }.getOrNull()?.let { noLan ->
                firstBuild = noLan
                logConfigShape("serving-no-lan-port-held", noLan.text)
            }
        }
        // Each serving run starts with clean core logs, so the tail
        // read at stop belongs to this run alone. Deleted, not
        // truncated in place: nothing of the last run remains.
        coreEnvDir?.let { dir -> deleteCoreLogs(dir) }

        // Fallback shapes, tried in order, each named in the log.
        // A bind failure with the LAN inbound present retries
        // without sharing: a LAN port another app holds must not
        // kill the session, and the internal port cannot move
        // (its dialers are fixed, see the servingConfig limit),
        // so sharing is the part that gives way. A failure with
        // manual geo entries standing retries with those entries
        // dropped and the preset kept: an unknown manual
        // category or attribute is the user's line, and it must
        // not sacrifice the whole routing preset. Only then
        // does a failure with routing active retry routing-off:
        // corrupt geo the framing check cannot see must not
        // brick the connect. The fallbacks can chain, so the
        // last shape can be routing-off without sharing.
        data class Shape(
            val routing: Boolean, val lan: Boolean, val label: String,
            val manualGeo: Boolean,
            val manualDns: Boolean = true,
            val manualBypass: Boolean = true,
        )
        val shapes = mutableListOf(
            Shape(routingActive, true, "serving", manualGeo = routingActive),
        )
        // A shape that keeps the preset always queues ahead of
        // the routing-off shape, whenever in the chain it is
        // discovered.
        var shapeIndex = 0
        fun queueShape(shape: Shape) {
            val routingOffAt = shapes.indexOfFirst { !it.routing }
            if (shape.routing && routingOffAt > shapeIndex) {
                shapes.add(routingOffAt, shape)
            } else {
                shapes.add(shape)
            }
        }
        while (shapeIndex < shapes.size) {
            val shape = shapes[shapeIndex]
            val build = if (shapeIndex == 0) {
                firstBuild
            } else {
                // A fallback build that throws is that shape
                // failing, not the whole start escaping with
                // the previous core already stopped and no
                // rollback: the loop moves to the next shape
                // and the rollback below still stands.
                runCatching {
                    servingConfig(
                        snapshot, shape.routing, includeLan = shape.lan,
                        includeManualGeo = shape.manualGeo,
                        includeManualDns = shape.manualDns,
                        includeManualBypass = shape.manualBypass,
                    )
                }.getOrElse { e ->
                    LivingLog.log(
                        "CHAIN", "serving fallback config build threw",
                        mapOf(
                            "shape" to shape.label, "reason" to reason,
                            "error" to LivingLog.redact(
                                (e.message ?: e.javaClass.simpleName).take(512),
                            ),
                        ),
                    )
                    null
                }?.also {
                    logConfigShape(shape.label, it.text)
                }
            }
            if (build == null) {
                LivingLog.log(
                    "CHAIN", "serving fallback config build failed",
                    mapOf("shape" to shape.label, "reason" to reason),
                )
                shapeIndex++
                continue
            }
            val outcome = tryStart(build.text, "${shape.label}: $reason")
            if (outcome == StartOutcome.STARTED) {
                lastGoodConfig = build.text
                lastGoodName = activeName
                LivingLog.log(
                    "CHAIN",
                    if (shapeIndex == 0) "serving started" else "serving started on fallback shape",
                    mapOf(
                        "serving" to activeName,
                        "awake" to snapshot.joinToString(", ") { it.name },
                        "socks" to SOCKS_PORT.toString(),
                        "shape" to shape.label,
                        "routing" to shape.routing.toString(),
                        "manualGeo" to shape.manualGeo.toString(),
                        "lanSharing" to build.lanIncluded.toString(),
                        "reason" to reason, "callerFn" to callerFn,
                    ) + controllerFields(),
                )
                return ServingStartResult(
                    started = true,
                    lanIncluded = build.lanIncluded,
                    routingActive = shape.routing,
                    droppedLan = wantedBuild.lanWanted && !build.lanIncluded,
                    droppedManualDns = wantedBuild.hasManualDns && !build.hasManualDns,
                    droppedManualBypass = wantedBuild.hasManualBypass &&
                        !build.hasManualBypass,
                    droppedManualGeo = wantedBuild.hasManualGeo && !build.hasManualGeo,
                    droppedRouting = routingEnabled && !shape.routing,
                )
            }
            if (outcome == StartOutcome.TIMED_OUT || outcome == StartOutcome.INTERRUPTED) {
                // No fallback shape and no rollback: both would
                // stack a second native start on the abandoned
                // or interrupted one, whose controller stops
                // itself when its native call returns.
                LivingLog.log(
                    "CHAIN", "serving start abandoned, no fallback stacked on it",
                    mapOf(
                        "shape" to shape.label, "outcome" to outcome.name.lowercase(),
                        "reason" to reason, "callerFn" to callerFn,
                    ),
                )
                return ServingStartResult(false)
            }
            LivingLog.log(
                "CHAIN", "serving shape failed",
                mapOf(
                    "shape" to shape.label, "outcome" to outcome.name.lowercase(),
                    "lanIncluded" to build.lanIncluded.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            // The no-LAN fallback is decided by port state
            // where it can be: the LAN port held while the
            // internal port is free names the collision
            // exactly, whatever the core's error wording was.
            // A bind-worded failure with the LAN inbound in
            // also retries without sharing, for the race where
            // the holder released the port between the failure
            // and this check.
            val lanPortHeld = build.lanIncluded && build.lanPort in 1..65535 &&
                portOccupied("0.0.0.0", build.lanPort) &&
                !portOccupied("127.0.0.1", SOCKS_PORT)
            // One queue door, deduped on the whole shape: the
            // same tuple under two labels is one try, and the
            // shape count stays bounded however the failures
            // combine.
            fun queueOnce(candidate: Shape) {
                if (shapes.size >= 10) return
                if (shapes.any {
                        it.routing == candidate.routing && it.lan == candidate.lan &&
                            it.manualGeo == candidate.manualGeo &&
                            it.manualDns == candidate.manualDns &&
                            it.manualBypass == candidate.manualBypass
                    }
                ) {
                    return
                }
                queueShape(candidate)
            }
            if ((outcome == StartOutcome.BIND_FAILED || lanPortHeld) && build.lanIncluded) {
                LivingLog.log(
                    "CHAIN",
                    "LAN sharing off this session, its port is held by another app, serving continues without sharing",
                    mapOf("lanPort" to build.lanPort.toString()),
                )
                queueOnce(
                    shape.copy(lan = false, label = "no-lan after bind failure"),
                )
            }
            // Config-refusal fallbacks queue only on a refusal,
            // never on a bind failure: a held port says nothing
            // about the manual list, and dropping user shapes
            // for it would lose them for the session. The
            // no-LAN shape failing as a refusal queues them
            // from there. Order is least loss first: manual
            // geo entries, then the manual DNS choice (a
            // custom server shape the core refuses must not
            // brick the connect; preset resolvers stand in),
            // then the manual bypass list whole, then the
            // routing preset. Each drop is this session only;
            // the stored list is never edited by a fallback.
            if (outcome == StartOutcome.FAILED) {
                if (shape.routing && shape.manualGeo && build.hasManualGeo) {
                    LivingLog.log(
                        "CHAIN",
                        "serving retry dropping manual geo entries, routing preset kept",
                    )
                    queueOnce(
                        shape.copy(
                            label = "manual geo dropped retry",
                            manualGeo = false,
                        ),
                    )
                }
                if (shape.manualDns && build.hasManualDns) {
                    LivingLog.log(
                        "CHAIN",
                        "serving retry with preset dns, manual dns shape refused by core",
                    )
                    queueOnce(
                        shape.copy(
                            label = "manual dns dropped retry",
                            manualDns = false,
                        ),
                    )
                }
                if (shape.manualBypass && build.hasManualBypass) {
                    LivingLog.log(
                        "CHAIN",
                        "serving retry without manual bypass list, shape refused by core",
                    )
                    queueOnce(
                        shape.copy(
                            label = "manual bypass dropped retry",
                            manualBypass = false,
                            manualGeo = false,
                        ),
                    )
                }
                if (shape.routing) {
                    LivingLog.log(
                        "CHAIN",
                        "serving retry with routing off, geo data refused by core",
                    )
                    queueOnce(
                        shape.copy(
                            routing = false,
                            label = "routing-off retry",
                            manualGeo = false,
                        ),
                    )
                }
            }
            shapeIndex++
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
            when (tryStart(previousConfig, "rollback to previous exit: $reason")) {
                StartOutcome.STARTED -> {
                    lastGoodConfig = previousConfig
                    lastGoodName = previousName
                    LivingLog.log(
                        "CHAIN", "previous exit restored",
                        mapOf("reason" to reason, "callerFn" to callerFn) +
                            controllerFields(),
                    )
                }
                StartOutcome.TIMED_OUT, StartOutcome.INTERRUPTED -> {
                    // The abandoned rollback stops itself on
                    // return; the config itself was proven
                    // good, so it stays named for a later
                    // rollback instead of being forgotten
                    // over a hung native call. A confirmed
                    // stop clears it (stopServingLocked).
                    lastGoodConfig = previousConfig
                    lastGoodName = previousName
                    LivingLog.log(
                        "CHAIN",
                        "previous exit rollback abandoned, config kept for later restore",
                    )
                }
                else -> {
                    lastGoodConfig = null
                    lastGoodName = null
                    LivingLog.log("CHAIN", "previous exit could not be restored")
                }
            }
        }
        return ServingStartResult(false)
    }

    private enum class StartOutcome { STARTED, BIND_FAILED, FAILED, TIMED_OUT, INTERRUPTED }

    /**
     * One controller start attempt with port-collision retry: a
     * just-stopped core can hold the SOCKS port for a moment, so a
     * failed start retries with a fresh controller a few times
     * before it counts as refused. Every failed controller is
     * stopped before it is dropped, never leaked, and a start that
     * returns without the core running counts as failed, PattNG's
     * isRunning check after startLoop (CoreServiceManager). An
     * interrupt during the retry wait stops the retries, restores
     * the flag, and still leaves no controller half-started. The
     * native start itself runs on a bounded worker
     * (startLoopBounded): a hung startLoop releases the lifecycle
     * lock at the budget instead of holding every later stop
     * behind it forever, and is not retried, since stacking a
     * second native start on a hung one helps nothing.
     */
    private fun tryStart(config: String, reason: String = "unspecified"): StartOutcome {
        var interrupted = false
        try {
            for (attempt in 1..3) {
                val ctrlSeq = controllerSeq.incrementAndGet()
                val ctrl = try {
                    Libv2ray.newCoreController(object : CoreCallbackHandler {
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
                } catch (e: Throwable) {
                    // Controller creation throwing (a linkage
                    // Error included) is a failed start the
                    // fallback shapes and rollback can answer,
                    // never an exception escaping past them
                    // with the previous core already stopped.
                    LivingLog.log(
                        "CHAIN", "serving controller creation failed",
                        mapOf(
                            "attempt" to attempt.toString(),
                            "controllerSeq" to ctrlSeq.toString(),
                            "reason" to reason,
                            "error" to LivingLog.redact(
                                (e.message ?: e.javaClass.simpleName).take(512),
                            ),
                        ),
                    )
                    return StartOutcome.FAILED
                }
                var retryable = false
                var bindFailed = false
                val attemptStartedAt = System.currentTimeMillis()
                val native = startLoopBounded(ctrl, config)
                if (native.interrupted) {
                    interrupted = true
                    // The interrupt may have landed after the
                    // native start finished: that controller is
                    // running and nobody owns it, so it is
                    // stopped here, bounded, before the refusal
                    // returns. A start still hung is abandoned
                    // and stops itself on return.
                    if (native.finished) {
                        stopLoopBounded(ctrl, 3_000L, "interrupted serving start cleanup")
                    }
                    return StartOutcome.INTERRUPTED
                }
                if (native.timedOut) {
                    LivingLog.log(
                        "CHAIN", "serving start timed out in native core, not retrying",
                        mapOf(
                            "attempt" to attempt.toString(),
                            "controllerSeq" to ctrlSeq.toString(),
                            "reason" to reason,
                            "budgetMs" to MEASURE_BUDGET_MS.toString(),
                        ),
                    )
                    return StartOutcome.TIMED_OUT
                }
                val error = native.error
                if (error == null) {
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
                        return StartOutcome.STARTED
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
                } else {
                    val message = (error.message ?: "").lowercase()
                    // Bind wording only, never the bare word
                    // port: a config error mentioning a port is
                    // not a collision and must not drop LAN
                    // sharing. The port-state check in the
                    // caller is the primary detector.
                    bindFailed = "address already in use" in message ||
                        "failed to bind" in message || "bind:" in message ||
                        ("listen" in message && "bind" in message)
                    retryable = bindFailed
                    LivingLog.log(
                        "CHAIN", "serving start failed",
                        mapOf(
                            "attempt" to attempt.toString(),
                            "controllerSeq" to ctrlSeq.toString(),
                            "controllerHash" to System.identityHashCode(ctrl).toString(16),
                            "retryable" to retryable.toString(),
                            "reason" to reason,
                            "error" to LivingLog.redact((error.message ?: error.javaClass.simpleName).take(512)),
                        ),
                    )
                }
                // Failed controller cleanup: stopped, bounded,
                // never leaked and never a second unbounded wait.
                stopLoopBounded(ctrl, 3_000L, "failed serving controller cleanup")
                if (!retryable) {
                    return if (bindFailed) StartOutcome.BIND_FAILED else StartOutcome.FAILED
                }
                if (attempt < 3) {
                    try {
                        Thread.sleep(300L * attempt)
                    } catch (e: InterruptedException) {
                        interrupted = true
                        return StartOutcome.INTERRUPTED
                    }
                } else {
                    // Retries exhausted on a bind message or on
                    // a core that returns not running, which is
                    // how a port collision can also present with
                    // no message at all: either way the no-LAN
                    // fallback shape is the next honest try.
                    return StartOutcome.BIND_FAILED
                }
            }
            return StartOutcome.FAILED
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private class NativeStartResult(
        val error: Exception?,
        val timedOut: Boolean,
        val interrupted: Boolean,
        val finished: Boolean = false,
    )

    /**
     * startLoop on a daemon worker, joined for PattNG's test
     * budget (MEASURE_BUDGET_MS, the same named adaptation the
     * measures use). On timeout or caller interrupt the start is
     * abandoned: the worker, when the native call finally
     * returns, stops its own controller, so a late start cannot
     * bind the SOCKS port beside a successor. Named limit: the
     * stop runs after startLoop returns, so a controller that
     * comes up in that instant can hold the port briefly; the
     * successor's bind retry and no-LAN fallback ride over it,
     * and the abandonment is logged, never silent.
     */
    private fun startLoopBounded(ctrl: CoreController, config: String): NativeStartResult {
        val stateLock = Any()
        var finished = false
        var abandoned = false
        var error: Exception? = null
        val worker = Thread({
            var failure: Exception? = null
            try {
                ctrl.startLoop(config, 0)
            } catch (e: Exception) {
                failure = e
            } catch (e: Throwable) {
                // A linkage error is a failed start, not a dead
                // worker the join reads as a timeout.
                failure = Exception(e.javaClass.simpleName + ": " + (e.message ?: ""))
            }
            val stopSelf = synchronized(stateLock) {
                error = failure
                finished = true
                abandoned
            }
            if (stopSelf) {
                LivingLog.log("CHAIN", "abandoned serving start returned, stopping its controller")
                runCatching { ctrl.stopLoop() }
            }
            synchronized(workerLock) {
                if (abandonedStartController === ctrl) {
                    abandonedStartWorker = null
                    abandonedStartController = null
                }
            }
        }, "wayout-core-start")
        worker.isDaemon = true
        try {
            worker.start()
        } catch (e: Throwable) {
            return NativeStartResult(
                Exception(e.javaClass.simpleName + ": " + (e.message ?: "")),
                timedOut = false, interrupted = false, finished = true,
            )
        }
        var interrupted = false
        try {
            worker.join(MEASURE_BUDGET_MS)
        } catch (e: InterruptedException) {
            interrupted = true
        }
        val wasFinished = synchronized(stateLock) {
            if (!finished) abandoned = true
            finished
        }
        if (!wasFinished) {
            // Named for the next start and stop to join: a hung
            // start is one worker, never a stack.
            synchronized(workerLock) {
                abandonedStartWorker = worker
                abandonedStartController = ctrl
            }
        }
        return NativeStartResult(
            error = synchronized(stateLock) { error },
            timedOut = !wasFinished && !interrupted,
            interrupted = interrupted,
            finished = wasFinished,
        )
    }

    /**
     * stopLoop on a daemon worker, joined for [timeoutMs],
     * PattNG's async stopCoreLoop with a bounded wait because a
     * restart here needs the port back. True only when the core
     * is confirmed not running afterwards. A failure, a timeout
     * and a still-running core are all logged with the reason;
     * the worker keeps stopping in the background on timeout,
     * named per controller so a later stop joins the same
     * worker instead of stacking a second native stop, and the
     * caller keeps the controller handle so a later stop can
     * retry instead of losing it.
     */
    private fun stopLoopBounded(ctrl: CoreController, timeoutMs: Long, what: String): Boolean {
        // The claim is atomic with the start (worker claim):
        // naming the worker in the map and starting it happen
        // under the same lock hold, so a concurrent stop can
        // never read a claimed-but-unstarted worker as dead
        // (isAlive is false before start) and stack a second
        // native stopLoop beside the first.
        val errorRef = java.util.concurrent.atomic.AtomicReference<Exception?>(null)
        var claimedWorker: Thread? = null
        var existingWorker: Thread? = null
        var startFailure: Throwable? = null
        synchronized(workerLock) {
            val existing = stopWorkers[ctrl]
            if (existing != null && existing.isAlive) {
                existingWorker = existing
            } else {
                val worker = Thread({
                    try {
                        ctrl.stopLoop()
                    } catch (e: Exception) {
                        errorRef.set(e)
                    } catch (e: Throwable) {
                        errorRef.set(
                            Exception(e.javaClass.simpleName + ": " + (e.message ?: "")),
                        )
                    }
                }, "wayout-core-stop")
                worker.isDaemon = true
                stopWorkers[ctrl] = worker
                try {
                    worker.start()
                    claimedWorker = worker
                } catch (e: Throwable) {
                    if (stopWorkers[ctrl] === worker) stopWorkers.remove(ctrl)
                    startFailure = e
                }
            }
        }
        startFailure?.let { e ->
            LivingLog.log(
                "CHAIN", "core stop worker could not start",
                mapOf(
                    "what" to what,
                    "error" to LivingLog.redact(
                        (e.message ?: e.javaClass.simpleName).take(512),
                    ),
                ),
            )
            return false
        }
        val worker = claimedWorker ?: existingWorker ?: return false
        var interrupted = false
        try {
            worker.join(timeoutMs)
        } catch (e: InterruptedException) {
            interrupted = true
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (worker.isAlive) {
            // Kept in stopWorkers: the next stop for this
            // controller joins this worker, never stacks.
            LivingLog.log(
                "CHAIN",
                if (claimedWorker != null) {
                    "core stop still running after its budget"
                } else {
                    "core stop already running, joined it instead of stacking"
                },
                mapOf("what" to what, "budgetMs" to timeoutMs.toString()),
            )
            return false
        }
        synchronized(workerLock) {
            if (stopWorkers[ctrl] === worker) stopWorkers.remove(ctrl)
        }
        errorRef.get()?.let {
            LivingLog.log(
                "CHAIN", "core stop failed",
                mapOf(
                    "what" to what,
                    "error" to LivingLog.redact((it.message ?: it.javaClass.simpleName).take(512)),
                ),
            )
        }
        val stillRunning = runCatching { ctrl.isRunning }.getOrDefault(true)
        if (stillRunning) {
            LivingLog.log("CHAIN", "core still running after stop", mapOf("what" to what))
        }
        return !stillRunning
    }

    /**
     * Stops the serving core. True when no core is running
     * afterwards, false when the stop failed, timed out, or the
     * core is still running: the failure is logged and the
     * controller handle is kept, so the caller can retry and a
     * restart does not collide with a core it lost track of.
     * Callers that ignore the result keep the old contract.
     */
    // ---------------------------------------------------- serving lifecycle
    // Starts and stops serialize on lifecycleLock; the native calls
    // themselves run on bounded workers, so the lock is never held
    // through an unbounded native call and a hung core cannot wedge
    // the next connect, switch or shutdown behind it.

    fun stopServing(reason: String = "unspecified"): Boolean {
        val callerFn = LivingLog.callerName(1)
        lifecycleLock.lock()
        try {
            return stopServingLocked(reason, callerFn)
        } finally {
            lifecycleLock.unlock()
        }
    }

    private fun stopServingLocked(reason: String, callerFn: String): Boolean {
        val stopStartedAt = System.currentTimeMillis()
        LivingLog.log(
            "CHAIN", "serving stop requested",
            mapOf(
                "running" to (controller != null).toString(),
                "reason" to reason, "callerFn" to callerFn,
            ) + controllerFields(),
        )
        val ctrl = controller ?: run {
            // No serving controller, but an abandoned start may
            // still come up ownerless: join it, bounded, so
            // this stop is not a no-op beside it. Its worker
            // stops its own controller on return.
            if (!joinAbandonedStart("serving stop: $reason")) {
                LivingLog.log(
                    "CHAIN", "serving stop waiting on abandoned start, still hung",
                    mapOf("reason" to reason, "callerFn" to callerFn),
                )
                return false
            }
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
            return true
        }
        val stopped = stopLoopBounded(ctrl, MEASURE_BUDGET_MS, "serving stop: $reason")
        if (!stopped) {
            // Keep controller and lastGoodConfig: the core may
            // still be serving, its error log is still being
            // written, and a later stop must be able to retry.
            LivingLog.log(
                "CHAIN", "serving stop did not confirm, controller kept for retry",
                mapOf(
                    "reason" to reason, "callerFn" to callerFn,
                    "stopMs" to (System.currentTimeMillis() - stopStartedAt).toString(),
                ) + controllerFields(),
            )
            return false
        }
        controller = null
        lastGoodConfig = null
        lastGoodName = null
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
        return true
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
    /**
     * The newest [maxBytes] of [file], read bounded: seek,
     * then read at most the bound, however fast the core is
     * appending. InputStream.skip may skip less than asked
     * and readBytes then reads to end of file, so the old
     * tail read could pull a whole grown log into memory on
     * the traffic poll beside live traffic.
     */
    private fun readLogTail(file: File, maxBytes: Long): ByteArray {
        java.io.RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val keep = minOf(len, maxBytes)
            raf.seek(len - keep)
            val buffer = ByteArray(keep.toInt())
            raf.readFully(buffer)
            return buffer
        }
    }

    private fun trimErrorLogIfNeeded() {
        val dir = coreEnvDir ?: return
        val file = File(dir, ERROR_LOG)
        runCatching {
            if (!file.isFile || file.length() <= ERROR_LOG_MAX_BYTES) return
            val lenBefore = file.length()
            val tail = readLogTail(file, ERROR_LOG_KEEP_BYTES)
            // The core appended while the tail was read:
            // rewriting now would drop those newest lines,
            // the ones a warning storm is writing. Skip this
            // round; the next poll trims from a fresh tail.
            if (file.length() != lenBefore) return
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
            readLogTail(file, 65_536L).decodeToString()
                .replace("\u0000", "").lines().filter { it.isNotBlank() }.takeLast(20)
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
            readLogTail(file, 16_384L).decodeToString()
                .replace("\u0000", "").lines().filter { it.isNotBlank() }.takeLast(8)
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
    // ------------------------------------------------------- traffic counters
    fun servingTrafficDelta(): Pair<Long, Long>? {
        trimErrorLogIfNeeded()
        maybeLogCoreWarningsPeriodic()
        val ctrl = controller ?: return null
        val raw = runCatching { ctrl.queryAllOutboundTrafficStats() }.getOrNull() ?: return null
        if (raw.isEmpty()) return 0L to 0L
        // Parsed by index, no split lists: this runs on the
        // traffic poll beside live traffic.
        var down = 0L
        var up = 0L
        var entries = 0
        var start = 0
        while (start <= raw.length) {
            val semi = raw.indexOf(';', start)
            val end = if (semi < 0) raw.length else semi
            if (end > start) {
                val firstComma = raw.indexOf(',', start)
                val secondComma = if (firstComma in start until end) {
                    raw.indexOf(',', firstComma + 1)
                } else {
                    -1
                }
                if (firstComma in start until end && secondComma in start until end &&
                    raw.indexOf(',', secondComma + 1).let { it < 0 || it >= end }
                ) {
                    val value = raw.substring(secondComma + 1, end).toLongOrNull()
                    if (value != null) {
                        entries++
                        val tag = raw.substring(start, firstComma)
                        if (tag == "proxy") {
                            when (raw.substring(firstComma + 1, secondComma)) {
                                "downlink" -> down += value
                                "uplink" -> up += value
                            }
                        }
                    }
                }
            }
            if (semi < 0) break
            start = semi + 1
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

    // ------------------------------------------------------------ measurement
    // Delay measurement is PattNG real delay behind the chain. Permits
    // cap native dials at PattNG concurrency; a caller that cannot
    // take a permit reports no reply instead of spawning another dial
    // on a bad connection. Late results are discarded by generation.
    /** Controller generation, for binding a watcher ping to the core it measured. */
    internal fun controllerSeq(): Int = controllerId

    fun isServingRunning(): Boolean {
        val ctrl = controller ?: return false
        return runCatching { ctrl.isRunning }.getOrDefault(false)
    }

    fun measureServingDelay(singleAttempt: Boolean = false): Long {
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
                // PattNG measureV2rayDelay tries the second
                // URL; the watcher ping is one Mullvad
                // heartbeat, single attempt, so a dead chain
                // is judged at one test budget and the
                // abandoned worker never stacks a second dial.
                if (time == -1L && !singleAttempt) {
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
        } catch (e: Throwable) {
            // Throwable: an Error here must not leak the slot
            // and the permit for the process.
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
     * milliseconds, -1 only when the native measure ran and no
     * reply landed (batch cancel included), and -3 when the
     * candidate was never tested: config rejected, permit wait
     * spent or interrupted, worker could not start or threw,
     * or the caller was interrupted. Callers count -3 as not
     * tested, never as a dead candidate.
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
            return -3L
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
        var permitInterrupted = false
        val acquired = try {
            candidateMeasurePermits.tryAcquire(
                MEASURE_BUDGET_MS, java.util.concurrent.TimeUnit.MILLISECONDS,
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            permitInterrupted = true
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
                "CHAIN",
                if (permitInterrupted) {
                    "candidate measure permit wait interrupted, not tested"
                } else {
                    "candidate measure permit wait exceeded PattNG test budget, not tested"
                },
                candidateFields(),
            )
            return -3L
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
                        -3L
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
        } catch (e: Throwable) {
            candidateMeasurePermits.release()
            LivingLog.log(
                "PROBE", "candidate measure end, worker start failed",
                candidateFields() + mapOf(
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                ),
            )
            return -3L
        }
        try {
            worker.join(MEASURE_BUDGET_MS)
        } catch (e: InterruptedException) {
            LivingLog.log("PROBE", "candidate measure end, caller interrupted, not tested", candidateFields())
            Thread.currentThread().interrupt()
            return -3L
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
        // The native cancel runs on a bounded worker, one at a
        // time: a hung cancel releases its caller, and a later
        // cancel joins that worker first and only then runs its
        // own, never stacking and never silently dropping its
        // batch. If the earlier cancel is still hung at the
        // join bound, this cancel is named as not run.
        val deadline = System.currentTimeMillis() + 3_000L
        var interrupted = false
        while (true) {
            val existing = synchronized(workerLock) { cancelWorker }
            if (existing != null && existing.isAlive) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    LivingLog.log(
                        "CHAIN", "candidate batch cancel not run, earlier cancel still hung",
                        mapOf("batch" to batch.take(8), "reason" to reason, "callerFn" to callerFn),
                    )
                    break
                }
                try {
                    existing.join(remaining)
                } catch (e: InterruptedException) {
                    interrupted = true
                    break
                }
                continue
            }
            val worker = Thread({
                try {
                    Libv2ray.cancelOutboundDelays(batch)
                    LivingLog.log(
                        "CHAIN", "candidate batch cancel done",
                        mapOf("batch" to batch.take(8), "reason" to reason, "callerFn" to callerFn),
                    )
                } catch (e: Throwable) {
                    LivingLog.log(
                        "CHAIN", "cancel candidate delays failed",
                        mapOf(
                            "batch" to batch.take(8), "reason" to reason, "callerFn" to callerFn,
                            "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                        ),
                    )
                }
            }, "wayout-cancel-delays")
            worker.isDaemon = true
            // Claim and start under one lock hold: a claimed
            // but unstarted worker reads isAlive false, and a
            // concurrent cancel claiming over it would run
            // two native cancels at once.
            var claimed = false
            var startFailed = false
            synchronized(workerLock) {
                val current = cancelWorker
                if (current == null || !current.isAlive) {
                    cancelWorker = worker
                    try {
                        worker.start()
                        claimed = true
                    } catch (e: Throwable) {
                        if (cancelWorker === worker) cancelWorker = null
                        startFailed = true
                    }
                }
            }
            if (startFailed) {
                LivingLog.log(
                    "CHAIN", "candidate batch cancel worker could not start",
                    mapOf("batch" to batch.take(8), "reason" to reason, "callerFn" to callerFn),
                )
                break
            }
            if (!claimed) continue
            val remaining = deadline - System.currentTimeMillis()
            if (remaining > 0) {
                try {
                    worker.join(remaining)
                } catch (e: InterruptedException) {
                    interrupted = true
                }
            }
            if (worker.isAlive) {
                LivingLog.log(
                    "CHAIN", "candidate batch cancel still running natively",
                    mapOf("batch" to batch.take(8), "reason" to reason, "callerFn" to callerFn),
                )
            }
            break
        }
        if (interrupted) Thread.currentThread().interrupt()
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
    fun fetchTrace(socksPort: Int, timeoutMs: Int): ExitProof? =
        fetchTraceLegs(socksPort, timeoutMs).first

    fun fetchTraceLegs(
        socksPort: Int, timeoutMs: Int,
    ): Pair<ExitProof?, List<WitnessLeg>> {
        // Trace host fallback, named adaptation: PattNG proves a
        // chain by measureDelay alone and never gates on a trace
        // host. One trace host refusing through an exit (device
        // log 2026-12-12: proof failed in 1.9 s while watcher
        // measureDelay answered 400 to 630 ms) must not strand
        // the session. Each host gets an equal share of the
        // budget, and every failure reason is logged, never
        // swallowed.
        // timeoutMs is the total budget across every host, not a
        // per-host allowance with a floor: three hosts at a
        // 2 second floor overran a small budget threefold, and
        // a slow first host left the others their full share
        // past the deadline the caller set. Each host gets an
        // equal share of what actually remains.
        if (timeoutMs <= 0) return null to emptyList()
        val hosts = listOf(TRACE_HOST, "cp.cloudflare.com", "one.one.one.one")
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        val legs = mutableListOf<WitnessLeg>()
        for ((index, host) in hosts.withIndex()) {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0) break
            val shareMs = (remainingMs / (hosts.size - index)).toInt().coerceAtLeast(1)
            val (proof, leg) = fetchTraceHostLeg(socksPort, host, shareMs)
            legs.add(leg)
            if (proof != null) return proof to legs
        }
        return null to legs
    }

    /** One witness leg, compact: kind:outcome:elapsedMs/shareMs. */
    data class WitnessLeg(val text: String, val answered: Boolean)

    /** Exit IP redaction, same shape as Engine: first octet or group only. */
    private fun redactedIp(ip: String): String = when {
        ip.isEmpty() -> "none"
        ip.contains('.') -> ip.substringBefore('.') + ".x.x.x"
        ip.contains(':') -> ip.substringBefore(':') + ":x"
        else -> "present"
    }

    private fun errorKind(e: Exception): String {
        val msg = (e.message ?: "").lowercase()
        return when {
            e is java.net.SocketTimeoutException || "timed out" in msg ||
                "deadline" in msg -> "timeout"
            "socks" in msg -> "socks"
            e is javax.net.ssl.SSLException || "ssl" in msg || "tls" in msg -> "tls"
            e is java.net.UnknownHostException || "unable to resolve" in msg -> "dns"
            e is java.net.ConnectException -> "connect"
            else -> e.javaClass.simpleName.lowercase().take(16)
        }
    }

    private fun fetchTraceHostLeg(
        socksPort: Int, host: String, timeoutMs: Int,
    ): Pair<ExitProof?, WitnessLeg> {
        val started = System.nanoTime()
        fun leg(outcome: String, answered: Boolean) = WitnessLeg(
            "trace:" + outcome + ":" +
                ((System.nanoTime() - started) / 1_000_000L) + "/" + timeoutMs,
            answered,
        )
        return try {
            val response = SocksHttp.get(socksPort, host, TRACE_PATH, timeoutMs)
            if (response.status != 200) {
                return null to leg("status" + response.status, false)
            }
            val fields = HashMap<String, String>()
            for (line in response.body.lines()) {
                val eq = line.indexOf('=')
                if (eq > 0) fields[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            val ip = fields["ip"] ?: return null to leg("noip", false)
            // The trace body is remote text: its ip field is proven
            // a literal before it names the exit, feeds cleanness,
            // or reaches the screen. A loc that is not a country
            // code shape is dropped, not displayed.
            if (!Cleanness.isValidIpLiteral(ip)) {
                return null to leg("badip", false)
            }
            val loc = fields["loc"]?.takeIf { it.length == 2 && it.all { c -> c.isLetter() } } ?: ""
            ExitProof(ip = ip, country = loc, warp = fields["warp"] ?: "?") to
                leg("ok", true)
        } catch (e: Exception) {
            null to leg(errorKind(e), false)
        }
    }

    // PattNG exitTurns: the exit takes one core at a time, so
    // candidate country proofs take turns. The turn is a gate,
    // not a lock held through native calls: openExit and
    // closeExit run on bounded workers, and a hung native call
    // keeps the gate closed, so later proofs fail fast instead
    // of wedging behind a lock forever or stacking a second
    // open beside the hung one. The worker that owns a phase
    // releases the gate when its native call finally returns,
    // after closing whatever it opened.
    private val exitGate = java.util.concurrent.atomic.AtomicBoolean(false)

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
     * fetch ends. [timeoutMs] is one deadline for open, trace
     * and close together, never a fresh budget per phase.
     * A previous proof still holding the exit gate is its own
     * outcome, gateBusy, never a country rejection: this
     * candidate was not judged at all.
     */
    internal data class CandidateExitProof(
        val proof: ExitProof?,
        val gateBusy: Boolean = false,
    )

    fun proveCandidateExit(candidate: ProxyCandidate, timeoutMs: Int): ExitProof? =
        proveCandidateExitDetailed(candidate, timeoutMs).proof

    internal fun proveCandidateExitDetailed(
        candidate: ProxyCandidate, timeoutMs: Int,
    ): CandidateExitProof {
        val deadlineNanos = System.nanoTime() +
            timeoutMs.coerceAtLeast(0) * 1_000_000L
        fun remainingMs(): Long =
            ((deadlineNanos - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
        // Close keeps a reserve inside the one deadline, so a
        // slow open or trace cannot spend the close's share
        // and leave the exit instance standing past the bound.
        val closeReserveMs = minOf(3_000L, timeoutMs.coerceAtLeast(0) / 6L)
        val built = OutboundBuilder.buildOutboundChecked(candidate, tag = "exit-node", includeMux = false)
        val outbound = built.outbound ?: run {
            LivingLog.log(
                "CHAIN", "candidate country proof rejected, outbound not built",
                mapOf("name" to candidate.name, "reason" to (built.rejectReason ?: "unknown")),
            )
            return CandidateExitProof(null)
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
        if (!exitGate.compareAndSet(false, true)) {
            LivingLog.log(
                "CHAIN", "candidate country proof refused, previous exit call still running",
                mapOf("name" to candidate.name),
            )
            return CandidateExitProof(null, gateBusy = true)
        }
        val startedAt = System.currentTimeMillis()
        // openExit on a bounded worker. Attempted is set before
        // the call, not after it returns: an openExit that
        // partially opens and then throws must still meet its
        // closeExit, or the exit instance and its inbound leak
        // for the process. The gate serializes our proofs, so
        // the close can only ever close our own attempt.
        val openStateLock = Any()
        var openFinished = false
        var openAbandoned = false
        var openPort = -1
        var openError: Throwable? = null
        val openWorker = Thread({
            var port = -1
            var error: Throwable? = null
            try {
                port = Libv2ray.openExit(config).toInt()
            } catch (e: Throwable) {
                error = e
            }
            val cleanup = synchronized(openStateLock) {
                openPort = port
                openError = error
                openFinished = true
                openAbandoned
            }
            if (cleanup) {
                // The caller gave up on this open: close
                // whatever it opened, then release the gate.
                LivingLog.log(
                    "CHAIN", "abandoned candidate exit open returned, closing it",
                    mapOf("name" to candidate.name),
                )
                runCatching { Libv2ray.closeExit() }
                exitGate.set(false)
            }
        }, "wayout-exit-open")
        openWorker.isDaemon = true
        try {
            openWorker.start()
        } catch (e: Throwable) {
            exitGate.set(false)
            LivingLog.log(
                "CHAIN", "candidate exit open worker could not start",
                mapOf("name" to candidate.name),
            )
            return CandidateExitProof(null)
        }
        var interrupted = false
        // Open gets what the deadline leaves after reserving
        // half for the trace and the close reserve: one bound
        // for the whole proof, phases never stack budgets.
        val openJoinMs = (remainingMs() - timeoutMs.coerceAtLeast(0) / 2L -
            closeReserveMs).coerceAtLeast(1L)
        try {
            openWorker.join(openJoinMs)
        } catch (e: InterruptedException) {
            interrupted = true
        }
        val wasFinished = synchronized(openStateLock) {
            if (!openFinished) openAbandoned = true
            openFinished
        }
        if (!wasFinished) {
            // The gate stays closed until the worker returns
            // and closes its exit; later proofs fail fast
            // above instead of wedging or stacking.
            LivingLog.log(
                "CHAIN", "candidate exit open still running natively, proof abandoned",
                mapOf(
                    "name" to candidate.name,
                    "interrupted" to interrupted.toString(),
                    "elapsedMs" to (System.currentTimeMillis() - startedAt).toString(),
                ),
            )
            if (interrupted) Thread.currentThread().interrupt()
            return CandidateExitProof(null)
        }
        val port = synchronized(openStateLock) { openPort }
        val error = synchronized(openStateLock) { openError }
        var proof: ExitProof? = null
        try {
            if (error != null) {
                LivingLog.log(
                    "CHAIN", "candidate exit did not open for country proof",
                    mapOf(
                        "name" to candidate.name,
                        "error" to LivingLog.redact((error.message ?: error.javaClass.simpleName).take(512)),
                        "elapsedMs" to (System.currentTimeMillis() - startedAt).toString(),
                    ),
                )
                return CandidateExitProof(null)
            }
            if (port !in 1..65535) {
                LivingLog.log(
                    "CHAIN", "candidate exit opened on an impossible port",
                    mapOf("name" to candidate.name, "port" to port.toString()),
                )
                return CandidateExitProof(null)
            }
            LivingLog.log(
                "CHAIN", "candidate exit opened for country proof",
                mapOf(
                    "name" to candidate.name, "port" to port.toString(),
                    "timeoutMs" to timeoutMs.toString(),
                ) + controllerFields(),
            )
            if (interrupted) {
                LivingLog.log(
                    "CHAIN", "candidate country proof interrupted after open, closing",
                    mapOf("name" to candidate.name),
                )
                return CandidateExitProof(null)
            }
            val traceMs = (remainingMs() - closeReserveMs).coerceAtLeast(0L)
            proof = if (traceMs > 0L) fetchTrace(port, traceMs.toInt()) else null
            LivingLog.log(
                "CHAIN", "candidate country proof finished",
                mapOf(
                    "name" to candidate.name,
                    "loc" to (proof?.country ?: "none"),
                    "ip" to redactedIp(proof?.ip ?: ""),
                    "elapsedMs" to (System.currentTimeMillis() - startedAt).toString(),
                ),
            )
            return CandidateExitProof(proof)
        } finally {
            // closeExit on its own bounded worker, attempted
            // however the open and fetch ended. A hung close
            // keeps the gate closed until it returns; the
            // proof already earned still returns to the caller.
            val closeWorker = Thread({
                try {
                    Libv2ray.closeExit()
                } catch (e: Throwable) {
                    LivingLog.log(
                        "CHAIN", "candidate exit close failed",
                        mapOf(
                            "name" to candidate.name,
                            "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                        ),
                    )
                } finally {
                    exitGate.set(false)
                }
            }, "wayout-exit-close")
            closeWorker.isDaemon = true
            try {
                closeWorker.start()
                var closeInterrupted = false
                val closeJoinMs = remainingMs()
                try {
                    // join(0) waits forever; a spent deadline
                    // leaves the gate with the close worker,
                    // which releases it when the native call
                    // returns, exactly as a hung close does.
                    if (closeJoinMs > 0L) closeWorker.join(closeJoinMs)
                } catch (e: InterruptedException) {
                    closeInterrupted = true
                }
                if (closeWorker.isAlive) {
                    LivingLog.log(
                        "CHAIN", "candidate exit close still running natively, gate kept",
                        mapOf("name" to candidate.name),
                    )
                }
                if (closeInterrupted || interrupted) Thread.currentThread().interrupt()
            } catch (e: Throwable) {
                exitGate.set(false)
                LivingLog.log(
                    "CHAIN", "candidate exit close worker could not start",
                    mapOf("name" to candidate.name),
                )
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
     * first answer, all inside the one total budget.
     */
    // ---------------------------------------------------------- entry witness
    // Small data through Aether alone, sequential hosts inside one
    // budget. Alive clears the entry combination and suspects the
    // pool; dead on every host is one leg of the ghost verdict, never
    // the whole verdict. It is not bulk proof either way.
    fun entryAlive(timeoutMs: Int): Boolean = entryAliveDetail(timeoutMs).first

    /** Entry witness verdict plus its compact per-host legs. */
    fun entryAliveDetail(timeoutMs: Int): Pair<Boolean, String> {
        // timeoutMs is the total across all witnesses, split
        // like fetchTrace: trace first with half, then each
        // delay URL with an equal share of what remains.
        if (timeoutMs <= 0) return false to "none"
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        fun remainingMs(): Long = (deadlineNanos - System.nanoTime()) / 1_000_000L
        val traceShare = (remainingMs() / 2).toInt().coerceAtLeast(1)
        val (proof, traceLegs) = fetchTraceLegs(AetherSupervisor.PORT, traceShare)
        val legs = traceLegs.map { it.text }.toMutableList()
        if (proof != null) return true to legs.joinToString(",")
        val witnesses = listOf(
            "gstatic" to "www.gstatic.com",
            "google" to "www.google.com",
        )
        for ((index, witness) in witnesses.withIndex()) {
            val remaining = remainingMs()
            if (remaining <= 0) break
            val shareMs = (remaining / (witnesses.size - index)).toInt().coerceAtLeast(1)
            val started = System.nanoTime()
            val outcome = try {
                val status = SocksHttp.get(
                    AetherSupervisor.PORT, witness.second, "/generate_204", shareMs,
                ).status
                if (status == 204) "ok" else "status" + status
            } catch (e: Exception) {
                errorKind(e)
            }
            legs.add(
                witness.first + ":" + outcome + ":" +
                    ((System.nanoTime() - started) / 1_000_000L) + "/" + shareMs,
            )
            if (outcome == "ok") return true to legs.joinToString(",")
        }
        return false to legs.joinToString(",")
    }

    /** Shape-only config logging: tags, counts and bytes, never contents, credentials or destinations. */
    private fun logConfigShape(kind: String, config: String) {
        // Candidate configs are built per probe in batches:
        // parsing each whole config back to log its shape was
        // pure allocation beside live traffic. Their shape is
        // fixed by construction here; the byte count is the
        // diagnostic. Serving configs keep the full shape.
        if (kind == "speedtest" || kind == "candidate-proof") {
            LivingLog.log(
                "CHAIN", "config shape",
                mapOf("kind" to kind, "bytes" to config.length.toString()),
            )
            return
        }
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

    private data class ServingBuild(
        val text: String,
        val lanIncluded: Boolean,
        val lanPort: Int = 0,
        // Manual geosite:/geoip: entries stand in this build,
        // so a core refusal can retry dropping only those
        // before the routing preset gives way.
        val hasManualGeo: Boolean = false,
        // A non-preset DNS choice stands in this build, and
        // manual bypass entries stand, so a core refusal can
        // retry dropping each before the preset gives way.
        val hasManualDns: Boolean = false,
        val hasManualBypass: Boolean = false,
        // Sharing was asked for in this build, landed or not,
        // so a refused or dropped LAN inbound is reported as
        // a drop instead of reading as sharing off by choice.
        val lanWanted: Boolean = false,
    )

    /**
     * Builds the one serving config. Contract: first awake member is
     * the single serving outbound, every chain hop dials through the
     * Aether outbound, no balancer, no observatory, no target
     * strategy, DNS and routing exactly as DnsConfig and RoutingRules
     * define for the routing state, LAN inbound only when sharing
     * settings allow it and never at the cost of the internal inbound.
     * Null refuses the build honestly instead of serving a shape the
     * core would reject or a road that leaves the phone direct.
     */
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
     * active exit). The fakedns server and the internal
     * inbound's "fakedns" sniffing destOverride ride while
     * routing is active, or while manual bypass domains stand
     * routing-off, PattNG's fakeDNS-off shape otherwise
     * (DnsConfig class doc). The LAN inbound never carries it.
     * Without the hijack, app
     * DNS queries would fall through to the exit outbound and out the exit
     * config as raw UDP, which an exit server may not relay at all.
     *
     * Named limit: the internal SOCKS inbound (11079) and the
     * Aether SOCKS beside it (10819) are loopback no-auth,
     * PattNG's shape, so any local app that knows a port can
     * dial it directly: 11079 bypasses per-app rules, 10819
     * also bypasses the exit config and leaves from the entry
     * alone. Neither leaves the device. A random per-session
     * credential on the internal inbound was considered and
     * cannot land from this file alone: its dialers outside
     * the core files all speak no-auth today, the VPN service's
     * Zeptun and Hev bridges, Engine's proofs, SpeedTest,
     * Subscriptions and UpdateChecker, and adding auth here
     * would break every one of them. Hev's config does carry
     * username and password fields (PattNG's TProxyService
     * writes them) and SocksHttp now speaks SOCKS auth, so the
     * remaining blockers are the Zeptun bridge config and the
     * no-auth dialers, which need a coordinated change outside
     * these files. Aether's bind takes no auth option in
     * PattNG's session command, and inventing a flag for it is
     * not a copy of anything, so 10819 stays no-auth until the
     * core offers one. The settings UI and the README say the
     * same beside the split and routing choices.
     *
     * With routing active, PattNG's Iran preset (RoutingRules) rides
     * behind the DNS rules and in front of the catch-all rule, and its
     * two outbounds, direct and block, join the outbounds after dns-out:
     * LAN and Iranian traffic and BitTorrent go direct, ads and
     * UDP 443 are blocked, domestic names resolve direct, and
     * the rest still takes the chain. Routing is active only
     * when the preference is on and the geo files are present (see
     * startServing); otherwise the preset is absent and the only
     * direct roads are the manual bypass entries and their
     * domestic resolver (ManualRouting), internal inbound only,
     * so nothing else leaves the phone direct.
     */
    private fun servingConfig(
        awake: List<ProxyCandidate>, routingActive: Boolean, includeLan: Boolean,
        includeManualGeo: Boolean = routingActive,
        includeManualDns: Boolean = true,
        includeManualBypass: Boolean = true,
    ): ServingBuild? {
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
        // Manual bypass and manual DNS (ManualRouting), re-read
        // from Engine at every serving build: an exit switch, a
        // reconnect and each fallback shape below all see the
        // current list, an edit beside a live session applies at
        // the next rebuild, and nothing polls beside traffic.
        // Geo entries ride only while routing is active, the
        // state where the geo files are proven present; the
        // routing-off fallback shape keeps the plain entries and
        // drops the geo ones, never the whole list, and the
        // manual-geo-dropped shape ahead of it drops the same
        // entries while the preset stands. Counts only
        // in the log, never an entry or a custom server: the
        // list is the user's own destinations. Manual direct
        // rides only while this serving core runs, the preset's
        // own road: a kill-switch TUN hold with the core stopped
        // holds manual destinations with everything else instead
        // of leaking them direct.
        val manualCtx = appContext
        // Fallback shapes drop the manual pieces by building
        // without them, never by editing the stored text: the
        // next ordinary build reads the user's list again.
        val manualParsed = if (manualCtx != null && includeManualBypass) {
            ManualRouting.parse(Engine.manualBypass(manualCtx))
        } else {
            ManualRouting.parse("")
        }
        val manualDnsMode = if (manualCtx != null && includeManualDns) {
            Engine.manualDnsMode(manualCtx)
        } else {
            "auto"
        }
        val manualDnsCustom = if (manualCtx != null && includeManualDns) {
            Engine.manualDnsCustom(manualCtx)
        } else {
            ""
        }
        val manualDnsInvalid = if (manualDnsMode == "custom") {
            ManualRouting.parseDns(manualDnsCustom, forRemote = true).invalid.size
        } else {
            0
        }
        val manualGeo = routingActive && includeManualGeo
        val manualDomains = ManualRouting.directDomainScopes(manualParsed, includeGeo = manualGeo)
        val privateManualDomains =
            ManualRouting.privateDomainScopes(manualParsed, includeGeo = manualGeo)
        val manualRules = ManualRouting.buildRules(manualParsed, includeGeo = manualGeo)
        val remoteDnsServers = ManualRouting.dnsPresetServers(manualDnsMode, manualDnsCustom)
        val domesticDnsMode = if (manualCtx != null && includeManualDns) {
            Engine.domesticDnsMode(manualCtx)
        } else {
            "system"
        }
        val domesticDnsCustom = if (manualCtx != null && includeManualDns) {
            Engine.domesticDnsCustom(manualCtx)
        } else {
            ""
        }
        val domesticDnsInvalid = if (domesticDnsMode == "custom") {
            ManualRouting.parseDns(domesticDnsCustom, forRemote = false).invalid.size
        } else {
            0
        }
        val domesticDnsServers = ManualRouting.domesticDnsServers(domesticDnsMode, domesticDnsCustom)
        if (manualParsed.entries > 0 || manualParsed.invalid.isNotEmpty() ||
            manualDnsMode != "auto" || manualDnsInvalid > 0 ||
            domesticDnsMode != "system" || domesticDnsInvalid > 0
        ) {
            LivingLog.log(
                "CHAIN", "manual bypass and dns applied to serving config",
                mapOf(
                    "entries" to manualParsed.entries.toString(),
                    "domainRules" to manualParsed.domainRules.size.toString(),
                    "ipRules" to manualParsed.ipRules.size.toString(),
                    "invalid" to manualParsed.invalid.size.toString(),
                    "geoIncluded" to manualGeo.toString(),
                    "dnsMode" to manualDnsMode,
                    "dnsServers" to remoteDnsServers.size.toString(),
                    "dnsInvalid" to manualDnsInvalid.toString(),
                    "domesticDnsMode" to domesticDnsMode,
                    "domesticDnsServers" to domesticDnsServers.size.toString(),
                    "domesticDnsInvalid" to domesticDnsInvalid.toString(),
                ),
            )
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
        var lanIncluded = false
        var lanPortUsed = 0
        var lanWanted = false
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
                                            // Manual domains bring the
                                            // fakedns server routing-off
                                            // too (DnsConfig), so the
                                            // internal inbound sniffs it
                                            // whenever either stands.
                                            if (routingActive || manualDomains.isNotEmpty()) {
                                                add(JsonPrimitive("fakedns"))
                                            }
                                        },
                                    )
                                    // Sniffed http, tls and quic
                                    // names route only: the
                                    // destination stays the IP
                                    // the selected resolver
                                    // answered, so the exit
                                    // never receives the domain
                                    // and cannot re-resolve it
                                    // with its own resolver.
                                    // Xray's dispatcher exempts
                                    // fakedns and fake IPs from
                                    // routeOnly, so scoped
                                    // direct and manual names
                                    // still revert to domains.
                                    // Latest10 Verisign leak
                                    // test, 2026-12-25: Chrome
                                    // BrowserLeaks showed
                                    // Google and Tiggee IPv6
                                    // from the Singapore exit
                                    // while Verisign stood
                                    // selected, the second
                                    // resolution routeOnly
                                    // removes.
                                    put("routeOnly", true)
                                },
                            )
                        },
                    )
                    // DNS test inbound: loopback, no auth, no
                    // sniffing, so a test query keeps its named
                    // destination and chains by the DnsConfig
                    // test rules. Same loopback exposure class
                    // as the internal inbound above; its rules
                    // carry port 53 to the exit and block the
                    // rest, so it is not a second general road.
                    add(
                        buildJsonObject {
                            put("tag", DnsConfig.DNS_TEST_TAG)
                            put("listen", "127.0.0.1")
                            put("port", DNS_TEST_PORT)
                            put("protocol", "socks")
                            put(
                                "settings",
                                buildJsonObject {
                                    put("auth", "noauth")
                                    put("udp", true)
                                },
                            )
                        },
                    )
                    // PattNG proxy sharing copy (configureInbounds):
                    // sharing on drops the loopback listen so the
                    // SOCKS inbound binds every interface, the port
                    // is the user's, and credentials switch auth to
                    // password with one account. Named adaptations:
                    // explicit 0.0.0.0 (IPv4 only, no IPv6 LAN
                    // road), a second inbound beside the internal
                    // loopback one so auth never locks the bridge
                    // out, and a credentials switch gates the
                    // account. PattNG's credential rule copied
                    // exactly: auth runs only when the switch is
                    // on and both fields are non-blank after trim,
                    // SettingsManager's empty-is-absent rule.
                    // Blank or default credentials therefore work
                    // as no-auth sharing, user ordered: the switch
                    // on with a blank field never refuses or kills
                    // sharing, it shares without authentication
                    // and the log says so plainly. Credentials are
                    // trimmed as PattNG trims them, so the guest
                    // types what the share address carries. Two
                    // fail-closed rules remain: a LAN port that
                    // collides with the internal or Aether port
                    // refuses sharing instead of killing the whole
                    // core start, and credentials outside the
                    // SOCKS shape (1 to 255 bytes each, no NUL)
                    // refuse sharing instead of failing the core
                    // build. SOCKS5 username/password auth is
                    // cleartext on the wire (RFC 1929 has no
                    // encryption): anyone on the LAN path can read
                    // it, which the log line below says every
                    // build, and the stored fields are plaintext
                    // in the app preferences, Engine's side.
                    //
                    // The five preferences are read as one
                    // snapshot generation: read, then re-read and
                    // compare, retrying a bounded few times, so a
                    // settings save landing mid-build can never
                    // mix a new port with old credentials in one
                    // inbound.
                    val ctx = appContext
                    if (includeLan && ctx != null) {
                        data class LanPrefs(
                            val sharing: Boolean, val port: Int,
                            val user: String, val pass: String, val auth: Boolean,
                        )
                        fun readLanPrefs() = LanPrefs(
                            Engine.lanSharing(ctx), Engine.lanPort(ctx),
                            Engine.lanUsername(ctx), Engine.lanPassword(ctx),
                            Engine.lanAuthEnabled(ctx),
                        )
                        var prefs = readLanPrefs()
                        var snapshotTries = 0
                        var snapshotStable = false
                        while (snapshotTries < 3) {
                            val again = readLanPrefs()
                            if (again == prefs) {
                                snapshotStable = true
                                break
                            }
                            prefs = again
                            snapshotTries++
                        }
                        if (prefs.sharing) lanWanted = true
                        if (prefs.sharing && !snapshotStable) {
                            // Settings kept moving through every
                            // re-read: no snapshot here is one
                            // generation, and a mixed inbound
                            // could pair a new port with old
                            // credentials. Sharing refuses this
                            // build; the next rebuild reads the
                            // settled settings whole.
                            LivingLog.log(
                                "CHAIN",
                                "LAN sharing refused, settings snapshot never settled",
                            )
                        } else if (prefs.sharing) {
                            val lanPort = prefs.port
                            val user = prefs.user.trim()
                            val pass = prefs.pass.trim()
                            // PattNG both-required: switch on and
                            // both fields non-blank, or no-auth.
                            val authEffective = prefs.auth && user.isNotEmpty() && pass.isNotEmpty()
                            // SOCKS5 shape (RFC 1929): 1 to 255
                            // bytes each. Control characters
                            // are refused too: a guest cannot
                            // type them and the share text
                            // cannot carry them honestly. A
                            // colon in the username breaks the
                            // user:pass share shape every
                            // parser splits on its first colon,
                            // so it refuses here instead of
                            // sharing credentials no guest can
                            // present back. Engine's
                            // lanAuthEffective holds the same
                            // shape, so posture and core agree.
                            val credentialShapeOk =
                                user.toByteArray(Charsets.UTF_8).size in 1..255 &&
                                    pass.toByteArray(Charsets.UTF_8).size in 1..255 &&
                                    user.none { it.isISOControl() } &&
                                    pass.none { it.isISOControl() } &&
                                    ':' !in user
                            when {
                                lanPort !in 1..65535 || lanPort == SOCKS_PORT ||
                                    lanPort == DNS_TEST_PORT ||
                                    lanPort == AetherSupervisor.PORT -> {
                                    LivingLog.log(
                                        "CHAIN",
                                        "LAN sharing refused, port collides with an internal port",
                                        mapOf("lanPort" to lanPort.toString()),
                                    )
                                }
                                authEffective && !credentialShapeOk -> {
                                    LivingLog.log(
                                        "CHAIN",
                                        "LAN sharing refused, credential outside the SOCKS shape",
                                    )
                                }
                                else -> {
                                    lanIncluded = true
                                    lanPortUsed = lanPort
                                    LivingLog.log(
                                        "CHAIN",
                                        when {
                                            authEffective ->
                                                "LAN sharing on, password auth, cleartext on the LAN wire"
                                            prefs.auth ->
                                                "LAN sharing on, auth switch on but a credential is blank, sharing without authentication, anyone on the LAN can use it"
                                            else ->
                                                "LAN sharing on, no authentication, anyone on the LAN can use it"
                                        },
                                        mapOf("lanPort" to lanPort.toString()),
                                    )
                                    add(
                                        buildJsonObject {
                                            put("tag", "socks-lan")
                                            put("listen", "0.0.0.0")
                                            put("port", lanPort)
                                            put("protocol", "socks")
                                            put(
                                                "settings",
                                                buildJsonObject {
                                                    if (authEffective) {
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
                                                            // No "fakedns" here,
                                                            // ever: a fake
                                                            // address is an
                                                            // internal token
                                                            // the core handed
                                                            // the phone's own
                                                            // apps, never a
                                                            // guest destination.
                                                            // Without the
                                                            // destOverride a
                                                            // guest fake
                                                            // address never
                                                            // reverts to its
                                                            // domain, so the
                                                            // LAN guard's
                                                            // fakedns-pool rule
                                                            // blocks it whole
                                                            // (RoutingRules).
                                                            // The internal
                                                            // inbound above
                                                            // keeps its own.
                                                        },
                                                    )
                                                    // Guest names route
                                                    // only too, same
                                                    // no-second-
                                                    // resolution rule
                                                    // as the internal
                                                    // inbound.
                                                    put("routeOnly", true)
                                                },
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                },
            )
            put("outbounds", outbounds)
            put(
                "dns",
                DnsConfig.buildDnsSection(
                    routingActive, manualDomains, remoteDnsServers, domesticDnsServers,
                    privateManualDomains,
                ),
            )
            put(
                "routing",
                buildJsonObject {
                    put("domainStrategy", "AsIs")
                    put(
                        "rules",
                        buildJsonArray {
                            // LAN guard first, ahead of the DNS
                            // rules and the preset, present
                            // routing-off too: guest traffic to
                            // loopback, link-local and reserved
                            // destinations, DNS included, is
                            // blocked before any rule can chain
                            // it, while private LAN destinations
                            // chain to the exit (RoutingRules).
                            for (rule in RoutingRules.lanGuardRules()) add(rule)
                            // DNS rules ahead of manual: the
                            // port-53 hijack still answers
                            // internal DNS in the core even for
                            // a manual resolver address, remote
                            // resolution rides the chain, and
                            // only manual names resolve domestic.
                            for (rule in DnsConfig.buildRules(
                                routingActive,
                                hasManualDirect = manualDomains.isNotEmpty() ||
                                    privateManualDomains.isNotEmpty(),
                            )) add(rule)
                            // Manual rules ahead of the preset:
                            // the user's explicit bypass wins
                            // over the preset's ads and UDP 443
                            // blocks for the named destination.
                            // Internal inbound only (ManualRouting),
                            // so a guest never leaves direct here.
                            for (rule in manualRules) add(rule)
                            if (routingActive) {
                                for (rule in RoutingRules.buildRules()) add(rule)
                            }
                            // Explicit catch-all last: every
                            // destination no rule above claimed
                            // chains through the exit by rule,
                            // never by the accident of outbound
                            // order. A future outbound inserted
                            // first must not silently become
                            // the default road.
                            add(RoutingRules.catchAllRule())
                        },
                    )
                },
            )
        }
        return ServingBuild(
            json.toString(), lanIncluded, lanPortUsed,
            hasManualGeo = manualGeo && ManualRouting.hasGeoEntries(manualParsed),
            hasManualDns = includeManualDns &&
                (manualDnsMode != "auto" || domesticDnsMode != "system"),
            hasManualBypass = includeManualBypass && manualParsed.entries > 0,
            lanWanted = lanWanted,
        )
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
