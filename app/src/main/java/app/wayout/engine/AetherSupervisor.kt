package app.wayout.engine

import android.content.Context
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Supervises the Aether core as a subprocess, following PattNG's practice:
 * the binary from the app native library directory, identity files in a
 * private working directory named through environment variables, explicit
 * arguments, readiness judged by a SOCKS greeting answer on one held
 * connection, and no app-level reconnect loop (Aether owns reconnect,
 * cooldown and reprovisioning). The MASQUE SNI is rotated through the
 * working list on start failure, chatgpt.com first (the author's
 * standing instruction in his channel posts 223 and 249).
 *
 * Every start and stop is serialized on one fair lock, PattNG's
 * single-thread lifecycle executor reduced to our single process: a
 * start asked for while another is running queues behind it instead of
 * spawning a rival. The 2026-12-10 01:02 log showed why: the health
 * check's dead-process restart and the user's connect ran two start
 * loops at once, each killing the other's process about every half
 * second, twelve starts in three seconds, entry declared down on a
 * network where Aether only needed to be left alone.
 */
object AetherSupervisor {
    const val PORT = 10819

    /**
     * One (SNI, fingerprint) attempt's budget before the rotation moves
     * on. Healthy networks in the session logs established in 7 to 50 s;
     * 120 s leaves a slow hunt more than twice the worst of those, while
     * a refused shape is not left hunting for the five minutes the
     * 2026-12-10 01:36 log showed. The data-plane drop evidence below
     * usually ends a refused attempt long before the budget does.
     */
    private const val ATTEMPT_BUDGET_MS = 120_000L

    /**
     * The pinned-endpoint attempt's budget. PattNG's session command
     * names the profile endpoint with --peer and the core connects
     * straight to it, no scan: that is its 2 to 3 second reconnect.
     * WayOut keeps the endpoint the same way, per network, from the
     * core's own selected-gateway line, exactly as PattNG's scanner
     * saves it into the profile. The one seam adaptation: PattNG's
     * user rescans by hand when the endpoint dies, WayOut has no hand
     * in the loop, so a pinned attempt that has not greeted inside
     * this budget is killed and respawned endpoint-less, the scan
     * PattNG's scanner runs, and the gateway it selects becomes the
     * remembered endpoint. A live endpoint greets in seconds; 20 s
     * leaves validation its full room and still bounds a corpse.
     */
    private const val PINNED_BUDGET_MS = 20_000L

    /** Data-plane drop reports in one attempt that end it early for the rotation. */
    private const val DROP_ROTATE_THRESHOLD = 2

    private val SNIS = listOf(
        "chatgpt.com",
        "www.chatgpt.com",
        "chat.openai.com",
        "ws.chatgpt.com",
        "android.chat.openai.com",
        "chess.com",
    )

    @Volatile
    private var process: Process? = null

    /**
     * The one lifecycle lock serializing every start and stop (see the
     * class doc). Fair, so queued callers run in arrival order, the way
     * PattNG's single-thread lifecycle executor queues its tasks.
     */
    private val lifecycleLock = java.util.concurrent.locks.ReentrantLock(true)

    @Volatile
    private var cancelRequested = false

    @Volatile
    var runningSni: String? = null
        private set

    /**
     * The ENTRY stage callback: invoked with a short human status text
     * whenever Aether's own output moves to a new stage (provisioning,
     * registration, gateway hunt, tunnel setup). The engine installs it
     * and surfaces the text as the status line during ENTRY, so a long
     * entry narrates what Aether is doing instead of sitting on one
     * frozen word. Unrecognized lines never fire it: the last stage
     * text stands until a later stage replaces it.
     */
    @Volatile
    var stageListener: ((String) -> Unit)? = null

    @Volatile
    private var lastStage: String? = null

    /**
     * Maps one Aether 2.4.0 output line to its stage text, or null when
     * the line carries no stage change. The patterns are the lines
     * Aether actually prints (checked against exported session logs):
     * the account ladder's registration and key-enrollment lines, the
     * identity-ready lines, the gateway hunt and selection lines, and
     * the connect-ip / data-plane validation lines. Enrollment is
     * checked before registration, and the full "connect-ip request
     * sent" phrase is used so the hunt banner (which mentions
     * connect-ip in passing) cannot match it.
     */
    private fun stageOf(line: String): String? = when {
        line.contains("no masque identity found; provisioning") -> "Provisioning WARP identity"
        line.contains("enrolling MASQUE key") || line.contains("key enrollment") -> "Enrolling MASQUE key"
        line.contains("registration") -> "Registering with Cloudflare"
        line.contains("enabling warp") -> "Enabling WARP"
        line.contains("identity ready") ||
            line.contains("loaded existing masque identity") ||
            line.contains("provisioned and saved new masque identity") -> "Identity ready"
        line.contains("hunting for a working MASQUE gateway") ||
            line.contains("rescanning") ||
            line.contains("scanning fresh") -> "Hunting for a working gateway"
        line.contains("connect-ip request sent") -> "Opening the tunnel"
        line.contains("validating data-plane") -> "Validating tunnel"
        line.contains("selected MASQUE gateway") ||
            line.contains("using cloudflare edge") ||
            line.contains("connecting tcp to") ||
            line.contains("cached gateway") ||
            line.contains("retrying last known-good gateway") ||
            line.contains("verifying cached gateway") -> "Connecting to gateway"
        else -> null
    }

    /**
     * The MASQUE gateway Aether last selected, captured from its own
     * output line. The Diagnose ladder's raw-network layer uses it as a
     * direct-connect target: an address Aether itself uses, learned from
     * Aether, never hardcoded here.
     */
    @Volatile
    var lastGatewayHost: String? = null
        private set

    // Both lines name the serving gateway: a fresh scan selects it,
    // a remembered-gateway reuse only says which edge it is using.
    // Capturing the first alone left the endpoint unknown on every
    // cached connect, so nothing was ever saved to pin.
    private val gatewayReg = Regex("""(?:selected MASQUE gateway|using cloudflare edge) ([0-9]+\.[0-9]+\.[0-9]+\.[0-9]+:\d+)""")

    /** The full endpoint (host:port) of the gateway last selected, PattNG's scanner capture. */
    @Volatile
    var lastGatewayEndpoint: String? = null
        private set

    fun isRunning(): Boolean = process?.isAlive == true

    /**
     * A full start: any current process is stopped and Aether is
     * launched fresh. Serialized on the lifecycle lock; a caller that
     * arrives while another start or stop holds it queues behind that
     * work instead of racing it.
     */
    fun start(context: Context): Boolean {
        lifecycleLock.lock()
        try {
            return startBody(context)
        } finally {
            lifecycleLock.unlock()
        }
    }

    /**
     * Start only when no process is alive: the health check's and the
     * outage resume's restart path. A live process is left exactly as
     * it is, because restarting it would throw away its gateway hunt
     * and make it walk its remembered gateways again from the top.
     */
    fun ensureStarted(context: Context): Boolean {
        lifecycleLock.lock()
        try {
            if (isRunning()) return true
            return startBody(context)
        } finally {
            lifecycleLock.unlock()
        }
    }

    /**
     * Mid-session entry recovery: the process lives but its tunnel
     * died and its internal reconnect is grinding through failed
     * rescans (2026-12-11 log: 105 seconds of it). PattNG's user
     * rescans by hand here; WayOut has no hand, so the supervisor
     * respawns fresh: no pinned endpoint, the dead one is not named
     * again, and the SNI rotation starts after the one that just
     * died. The learned fingerprint still leads.
     */
    fun recover(context: Context): Boolean {
        lifecycleLock.lock()
        try {
            LivingLog.log("ENTRY", "entry recovery respawn", mapOf("deadSni" to (runningSni ?: "unknown")))
            return startBody(context, recovery = true)
        } finally {
            lifecycleLock.unlock()
        }
    }

    private fun startBody(context: Context, recovery: Boolean = false): Boolean {
        val startStartedAt = System.currentTimeMillis()
        stopProcess()
        cancelRequested = false
        reapStale(context)
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaether.so")
        if (!binary.exists()) {
            LivingLog.log("ENTRY", "aether binary missing", mapOf("path" to binary.absolutePath))
            return false
        }
        val workDir = File(context.filesDir, "aether").apply { mkdirs() }
        // The attempt space is (SNI, fingerprint): a network can refuse
        // either one. The fingerprint rotation is the part PattNG leaves
        // to its user (a per-profile pick, chrome by default) and the
        // user's standing order for WayOut is that the system rotates
        // and learns instead: the winner on this network, read from the
        // learned store, goes first, and a validated tunnel writes the
        // winner back. An attempt ends early only on evidence: the
        // process died, the core itself reported its data plane being
        // dropped twice (the IR-MCI signature: control answers, traffic
        // does not), or the attempt budget ran out. Nothing here
        // declares the entry failed until every combination has had
        // its attempt.
        val learned = networkKey?.let { learnedFor(workDir, it) }
        val fingerprints = AetherFingerprint.ROTATION.toMutableList()
        learned?.first?.let { winner ->
            fingerprints.remove(winner)
            fingerprints.add(0, winner)
        }
        val snis = SNIS.toMutableList()
        learned?.second?.let { winner ->
            if (snis.remove(winner)) snis.add(0, winner)
        }
        if (recovery) {
            // The SNI that just died goes to the back of the line.
            runningSni?.let { dead ->
                if (snis.remove(dead)) snis.add(dead)
            }
        }
        // PattNG's profile endpoint: the gateway this network last
        // served through, named with --peer on the first attempt so
        // the core connects straight to it with no scan. Only the
        // first attempt pins; a pin that does not greet inside its
        // budget falls through to the endpoint-less scan below, and
        // the gateway that scan selects is saved in its place.
        var pinnedGateway = if (recovery) null else learned?.third
        for (sni in snis) {
            for (fingerprint in fingerprints) {
              // A pinned attempt that fails retries this same winning
              // combination endpoint-less before any rotation: the
              // endpoint died, not the fingerprint or the SNI.
              var pinRetry = pinnedGateway != null
              while (true) {
                if (cancelRequested) {
                    LivingLog.log("ENTRY", "aether start cancelled")
                    return false
                }
                val peer = pinnedGateway
                pinnedGateway = null
                LivingLog.log(
                    "ENTRY",
                    "starting aether",
                    mapOf(
                        "sni" to sni,
                        "fingerprint" to fingerprint.type,
                        "port" to PORT.toString(),
                        "peer" to (peer ?: "scan"),
                    ),
                )
                val attemptStartedAt = System.currentTimeMillis()
                val proc = spawn(context, binary, workDir, sni, fingerprint, peer) ?: break
                process = proc
                val end = awaitGreeting(proc, PORT, if (peer != null) PINNED_BUDGET_MS else ATTEMPT_BUDGET_MS)
                if (end == AttemptEnd.GREETING) {
                    runningSni = sni
                    runningFingerprint = fingerprint
                    networkKey?.let { saveLearned(workDir, it, fingerprint, sni, lastGatewayEndpoint ?: peer) }
                    LivingLog.log(
                        "ENTRY",
                        "aether tunnel up",
                        mapOf(
                            "sni" to sni,
                            "fingerprint" to fingerprint.type,
                            "attemptMs" to (System.currentTimeMillis() - attemptStartedAt).toString(),
                            "totalMs" to (System.currentTimeMillis() - startStartedAt).toString(),
                            "gateway" to (lastGatewayHost ?: "unknown"),
                        ),
                    )
                    return true
                }
                LivingLog.log(
                    "ENTRY",
                    "aether attempt ended, rotating",
                    mapOf(
                        "sni" to sni,
                        "fingerprint" to fingerprint.type,
                        "attemptMs" to (System.currentTimeMillis() - attemptStartedAt).toString(),
                        "outcome" to end.name.lowercase(),
                    ),
                )
                stopProcess()
                if (end == AttemptEnd.CANCELLED) {
                    LivingLog.log("ENTRY", "aether start cancelled")
                    return false
                }
                if (peer != null && pinRetry) {
                    pinRetry = false
                    LivingLog.log("ENTRY", "pinned gateway did not greet, rescanning endpoint-less", mapOf("peer" to peer))
                    continue
                }
                runCatching { stageListener?.invoke("Trying a different fingerprint") }
                break
              }
            }
        }
        LivingLog.log("ENTRY", "aether failed on every sni and fingerprint")
        return false
    }

    /** How one greeting wait ended; every value but GREETING rotates to the next attempt. */
    private enum class AttemptEnd { GREETING, DIED, CANCELLED, BUDGET, DROPPED }

    // ------------------------------------------------------------ per-network learning

    /**
     * The current network's key, set by the engine before a start (a
     * cellular operator name, a Wi-Fi name, or a bare transport word
     * when nothing finer is readable). The learned store is keyed by
     * it, so each network keeps the fingerprint and SNI that passed
     * on it, and only there.
     */
    @Volatile
    var networkKey: String? = null

    /** The fingerprint the running tunnel was established with. */
    @Volatile
    var runningFingerprint: AetherFingerprint? = null
        private set

    private fun learnedFile(workDir: File) = File(workDir, "aether-networks.json")

    /** The learned (fingerprint, SNI, gateway endpoint) for [key], or null when this network has no winner yet. */
    private fun learnedFor(workDir: File, key: String): Triple<AetherFingerprint, String?, String?>? {
        val file = learnedFile(workDir)
        if (!file.exists()) return null
        return runCatching {
            val root = org.json.JSONObject(file.readText())
            val entry = root.optJSONObject(key) ?: return null
            val fingerprint = AetherFingerprint.fromString(entry.optString("fingerprint")) ?: return null
            Triple(
                fingerprint,
                entry.optString("sni").takeIf { it.isNotEmpty() },
                entry.optString("gateway").takeIf { it.isNotEmpty() },
            )
        }.getOrNull()
    }

    /** Records [fingerprint], [sni] and the serving [gateway] endpoint as the winners on the network named [key]. */
    private fun saveLearned(workDir: File, key: String, fingerprint: AetherFingerprint, sni: String, gateway: String?) {
        runCatching {
            val file = learnedFile(workDir)
            val root = if (file.exists()) org.json.JSONObject(file.readText()) else org.json.JSONObject()
            val entry = org.json.JSONObject()
                .put("fingerprint", fingerprint.type)
                .put("sni", sni)
                .put("learnedAtMs", System.currentTimeMillis())
            if (!gateway.isNullOrEmpty()) entry.put("gateway", gateway)
            root.put(key, entry)
            file.writeText(root.toString())
            LivingLog.log(
                "ENTRY",
                "learned network winner",
                mapOf("network" to key, "fingerprint" to fingerprint.type, "sni" to sni, "gateway" to (gateway ?: "unknown")),
            )
        }
    }

    private fun spawn(context: Context, binary: File, workDir: File, sni: String, fingerprint: AetherFingerprint, peer: String? = null): Process? {
        return try {
            val builder = ProcessBuilder(
                buildList {
                    add(binary.absolutePath)
                    // The command is PattNG's own session command for
                    // this profile shape, in its buildArguments order:
                    // bind, protocol, scan, ip, masque-sni, h2, the
                    // fingerprint arguments, quick-reconnect, log level.
                    // Two parts of it are load-bearing and were missing
                    // or wrong here until 2026-12-10:
                    //
                    // --ip both: PattNG always passes the profile's IP
                    // version; without it the core scans IPv4 only. On
                    // IR-MCI the IPv4 road to Cloudflare is filtered:
                    // the 09:28 log walks eight remembered gateways at
                    // 5 s each, none answers, then scans ip=ipv4 for
                    // 80 s and finds nothing, while PattNG on the same
                    // network, passing both, connects at once over the
                    // family that answers.
                    //
                    // No --fragment: the user's working PattNG profile
                    // leaves fragmentation off, so its command sends
                    // the ClientHello whole. WayOut passed the flag
                    // unconditionally from build abe304d5 on a judgment
                    // call; that call is reversed, the profile rules.
                    addAll(
                        listOf(
                            "--bind", "127.0.0.1:$PORT",
                            "--protocol", "masque",
                            "--scan", "balanced",
                            "--ip", "both",
                            "--masque-sni", sni,
                            "--h2",
                        ),
                    )
                    // The attempt's ClientHello shape: PattNG's
                    // fingerprint arguments, in its MASQUE section,
                    // shaping the MASQUE handshakes and the WARP API
                    // calls alike.
                    addAll(fingerprint.arguments)
                    // PattNG's endpoint, in its buildArguments place:
                    // after the fingerprint arguments, before
                    // quick-reconnect. Named, the core skips the scan
                    // and connects straight to the remembered gateway.
                    if (peer != null) addAll(listOf("--peer", peer))
                    addAll(listOf("--quick-reconnect", "--log-level", "info"))
                },
            )
            builder.directory(workDir)
            builder.redirectErrorStream(true)
            val env = builder.environment()
            env["AETHER_CONFIG"] = File(workDir, "aether.toml").absolutePath
            env["AETHER_MASQUE_CONFIG"] = File(workDir, "aether-masque.toml").absolutePath
            env["AETHER_WG_CONFIG"] = File(workDir, "aether-wg.toml").absolutePath
            env["HOME"] = workDir.absolutePath
            env["TMPDIR"] = context.cacheDir.absolutePath
            env["WAYOUT_AETHER_OWNER"] = android.os.Process.myPid().toString()
            val proc = builder.start()
            lastStage = null
            attemptDataPlaneDrops = 0
            Thread({
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        gatewayReg.find(line)?.let {
                            lastGatewayEndpoint = it.groupValues[1]
                            lastGatewayHost = it.groupValues[1].substringBefore(':')
                        }
                        // The core's own verdict that this ClientHello's
                        // traffic is being dropped while its control
                        // plane answers: the rotation's early evidence.
                        if (line.contains("data-plane validation timed out")) attemptDataPlaneDrops++
                        LivingLog.log("ENTRY", "aether: $line")
                        val stage = stageOf(line)
                        if (stage != null && stage != lastStage) {
                            lastStage = stage
                            runCatching { stageListener?.invoke(stage) }
                        }
                    }
                }
            }, "aether-output").apply { isDaemon = true }.start()
            proc
        } catch (e: Exception) {
            LivingLog.log("ENTRY", "aether spawn failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
            null
        }
    }

    /** Data-plane drop reports the running attempt has printed; the output reader counts them. */
    @Volatile
    private var attemptDataPlaneDrops = 0

    /**
     * PattNG's readiness rule: hold one probe connection and wait for the
     * greeting on that same connection. A listener bound before its tunnel
     * is up accepts into its backlog and says nothing, so reconnecting in a
     * loop would only queue dead probes.
     *
     * The wait itself has no failure deadline, the way PattNG repeats its
     * 30 s warm-up rounds for as long as its core runs. It ends early only
     * for the rotation: when the core has twice reported this hello's data
     * plane being dropped (DROPPED), or when the attempt budget runs out
     * (BUDGET), the caller rotates to the next fingerprint instead of
     * letting one refused shape hunt forever, which is what a network
     * that filters by ClientHello otherwise gets (the 2026-12-10 01:36
     * log: five minutes inside one process, every gateway dropping the
     * same hello's traffic). The budget is a rotation trigger, never a
     * failure verdict: the start fails only when every SNI and
     * fingerprint combination has had its attempt.
     */
    private fun awaitGreeting(proc: Process, port: Int, budgetMs: Long = ATTEMPT_BUDGET_MS): AttemptEnd {
        val attemptStartedAt = System.currentTimeMillis()
        var socket: Socket? = null
        try {
            while (true) {
                if (cancelRequested) return AttemptEnd.CANCELLED
                if (!proc.isAlive) return AttemptEnd.DIED
                if (attemptDataPlaneDrops >= DROP_ROTATE_THRESHOLD) return AttemptEnd.DROPPED
                if (System.currentTimeMillis() - attemptStartedAt > budgetMs) return AttemptEnd.BUDGET
                if (socket == null) {
                    socket = Socket()
                    try {
                        socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                        socket.soTimeout = 3_000
                        socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                        socket.getOutputStream().flush()
                    } catch (e: Exception) {
                        runCatching { socket.close() }
                        socket = null
                        Thread.sleep(500)
                        continue
                    }
                }
                try {
                    val first = socket.getInputStream().read()
                    if (first == 0x05) {
                        val second = socket.getInputStream().read()
                        if (second == 0x00) return AttemptEnd.GREETING
                        return AttemptEnd.DIED
                    }
                    if (first < 0) {
                        runCatching { socket.close() }
                        socket = null
                    }
                } catch (e: java.net.SocketTimeoutException) {
                    // The listener is holding the probe until the tunnel is up. Keep waiting on it.
                } catch (e: Exception) {
                    // The listener went away under the probe (the core exited
                    // or reset the connection). Drop the probe and let the
                    // loop notice the dead process; never throw out of here.
                    runCatching { socket?.close() }
                    socket = null
                    if (!proc.isAlive) return AttemptEnd.DIED
                    Thread.sleep(300)
                }
            }
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * A short entry probe on the already-running process, PattNG's rule
     * again: one held connection, and the greeting answer on that same
     * connection is the verdict. Used by health checks and network-change
     * handling; never a reconnect loop.
     */
    fun probeGreeting(timeoutMs: Long = 10_000): Boolean {
        val proc = process ?: return false
        if (!proc.isAlive) return false
        var socket: Socket? = null
        return try {
            val deadline = System.currentTimeMillis() + timeoutMs
            val held = Socket()
            socket = held
            held.connect(InetSocketAddress("127.0.0.1", PORT), 2_000)
            held.soTimeout = 3_000
            held.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
            held.getOutputStream().flush()
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) return false
                try {
                    val first = held.getInputStream().read()
                    if (first == 0x05) {
                        return held.getInputStream().read() == 0x00
                    }
                    if (first < 0) return false
                } catch (e: java.net.SocketTimeoutException) {
                    // Held by the listener until the tunnel answers; keep waiting on it.
                }
            }
            false
        } catch (e: Exception) {
            false
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * A user stop: cancel any start in progress, then kill the process.
     * The cancel flag is set before the lock is taken, so a start
     * holding the lock aborts its greeting wait within one read cycle
     * and frees the lock; the kill itself is serialized behind it.
     */
    fun stop() {
        cancelRequested = true
        lifecycleLock.lock()
        try {
            stopProcess()
        } finally {
            lifecycleLock.unlock()
        }
    }

    /** Kill the process without touching the cancel flag, for start() cleanup and SNI rotation. */
    private fun stopProcess() {
        val proc = process ?: return
        process = null
        runningSni = null
        runningFingerprint = null
        try {
            proc.destroy()
            if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(2, TimeUnit.SECONDS)
            }
        } catch (e: Exception) {
            runCatching { proc.destroyForcibly() }
        }
        LivingLog.log("ENTRY", "aether stopped")
    }

    /**
     * Kill aether processes left behind by an earlier app process
     * (PattNG's reapStale, widened after the 2026-12-10 01:36 log).
     * This runs at the top of a start, right after the tracked process
     * was stopped, so no living process can be ours: any process whose
     * command line is this app's own aether binary is an orphan of an
     * earlier run, whatever marker it carries. One such orphan held
     * the listener port that night and the first fresh spawn died on
     * "Address already in use" in 79 ms. The binary path lives under
     * this app's private native library directory, so no other app's
     * process can match it.
     */
    private fun reapStale(context: Context) {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaether.so").absolutePath
        val myPid = android.os.Process.myPid().toString()
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return
        for (entry in entries) {
            if (!entry.name.all { it.isDigit() } || entry.name == myPid) continue
            try {
                val cmdline = File(entry, "cmdline").readText()
                if (!cmdline.contains(binary)) continue
                android.os.Process.killProcess(entry.name.toInt())
                LivingLog.log("ENTRY", "reaped stale aether", mapOf("pid" to entry.name))
            } catch (e: Exception) {
                // Not ours or already gone.
            }
        }
    }
}
