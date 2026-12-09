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

    @Volatile
    private var cancelRequested = false

    @Volatile
    var runningSni: String? = null
        private set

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

    fun start(context: Context): Boolean {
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
            // First provisioning on a filtered network takes minutes, not
            // seconds: Aether's registration ladder falls back through API
            // hosts and edge addresses with long timeouts. PattNG gives
            // registration class work 4 minutes. Killing the process
            // mid-provisioning discards the enrolled key, so the deadline
            // is generous and rotation only happens between full attempts.
            if (awaitGreeting(proc, PORT, 240_000)) {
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
            Thread({
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        gatewayReg.find(line)?.let { lastGatewayHost = it.groupValues[1] }
                        LivingLog.log("ENTRY", "aether: $line")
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
     * loop would only queue dead probes.
     */
    private fun awaitGreeting(proc: Process, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var socket: Socket? = null
        try {
            while (System.currentTimeMillis() < deadline) {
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

    /** A user stop: cancel any start in progress, then kill the process. */
    fun stop() {
        cancelRequested = true
        stopProcess()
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
