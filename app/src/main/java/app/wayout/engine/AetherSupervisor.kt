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
 * working list on start failure, www.chatgpt.com first.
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

    private val SNIS = listOf(
        "www.chatgpt.com",
        "chatgpt.com",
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

    private val gatewayReg = Regex("""selected MASQUE gateway ([0-9]+\.[0-9]+\.[0-9]+\.[0-9]+):\d+""")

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

    private fun startBody(context: Context): Boolean {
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
        for (sni in SNIS) {
            if (cancelRequested) {
                LivingLog.log("ENTRY", "aether start cancelled")
                return false
            }
            LivingLog.log("ENTRY", "starting aether", mapOf("sni" to sni, "port" to PORT.toString()))
            val attemptStartedAt = System.currentTimeMillis()
            val proc = spawn(context, binary, workDir, sni) ?: continue
            process = proc
            // PattNG's warm-up rule, copied as it is: the wait for the
            // listener runs in bounded rounds repeated for as long as
            // the core is running, and nothing ever kills a live core
            // for being slow. A hunt on a hostile network takes minutes
            // (the 2026-12-10 01:13 log: 40 s walking remembered
            // gateways, then a scan finding candidates one by one), and
            // a deadline that discards it only buys the same hunt again
            // from zero. The wait ends when the greeting answers, when
            // the process dies, or when a stop cancels it; rotation to
            // the next SNI happens only between such full attempts.
            if (awaitGreeting(proc, PORT)) {
                runningSni = sni
                LivingLog.log(
                    "ENTRY",
                    "aether tunnel up",
                    mapOf(
                        "sni" to sni,
                        "attemptMs" to (System.currentTimeMillis() - attemptStartedAt).toString(),
                        "totalMs" to (System.currentTimeMillis() - startStartedAt).toString(),
                        "gateway" to (lastGatewayHost ?: "unknown"),
                    ),
                )
                return true
            }
            LivingLog.log(
                "ENTRY",
                "aether did not answer greeting, rotating sni",
                mapOf(
                    "sni" to sni,
                    "attemptMs" to (System.currentTimeMillis() - attemptStartedAt).toString(),
                    "outcome" to "no greeting",
                ),
            )
            stopProcess()
        }
        LivingLog.log("ENTRY", "aether failed on every sni")
        return false
    }

    private fun spawn(context: Context, binary: File, workDir: File, sni: String): Process? {
        return try {
            val builder = ProcessBuilder(
                binary.absolutePath,
                "--protocol", "masque",
                "--h2",
                "--scan", "balanced",
                "--bind", "127.0.0.1:$PORT",
                "--masque-sni", sni,
                // PattNG's MASQUE-over-HTTP/2 profile flag: the
                // ClientHello of the MASQUE handshake (and of the WARP
                // API calls) goes out fragmented instead of whole.
                // WayOut's session is always that combination, so the
                // flag is unconditional here.
                "--fragment",
                "--quick-reconnect",
                "--log-level", "info",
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
            Thread({
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        gatewayReg.find(line)?.let { lastGatewayHost = it.groupValues[1] }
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

    /**
     * PattNG's readiness rule: hold one probe connection and wait for the
     * greeting on that same connection. A listener bound before its tunnel
     * is up accepts into its backlog and says nothing, so reconnecting in a
     * loop would only queue dead probes. There is no deadline: the wait
     * runs while the process lives and no stop has been requested, the
     * way PattNG repeats its 30 s warm-up rounds for as long as its core
     * is running.
     */
    private fun awaitGreeting(proc: Process, port: Int): Boolean {
        var socket: Socket? = null
        try {
            while (true) {
                if (cancelRequested) return false
                if (!proc.isAlive) return false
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
                        if (second == 0x00) return true
                        return false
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
                    if (!proc.isAlive) return false
                    Thread.sleep(300)
                }
            }
            return false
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

    /** Kill aether processes left behind by an earlier app process (PattNG's reapStale, reduced to our own marker). */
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
                val environ = File(entry, "environ").readText()
                if (!environ.contains("WAYOUT_AETHER_OWNER")) continue
                if (environ.contains("WAYOUT_AETHER_OWNER=$myPid")) continue
                android.os.Process.killProcess(entry.name.toInt())
                LivingLog.log("ENTRY", "reaped stale aether", mapOf("pid" to entry.name))
            } catch (e: Exception) {
                // Not ours or already gone.
            }
        }
    }
}
