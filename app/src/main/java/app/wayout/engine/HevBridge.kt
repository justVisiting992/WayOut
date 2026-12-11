package app.wayout.engine

import android.content.Context
import android.os.Looper
import hev.htproxy.TProxyService
import java.io.File

/**
 * The Hev fallback bridge, ZedSecure's HevTunCore discipline: the config is
 * a YAML file written into filesDir (the JNI takes a path, not a string),
 * start is guarded so a second start never runs, and stop runs on a
 * dedicated thread joined with a timeout (1.5 s on the main thread, 10 s on
 * a worker) because the native stop is not instant. UDP stays in 'udp'
 * mode: the 'tcp' mode is a hev-server extension Xray does not speak.
 *
 * Interrupt discipline (named adaptation): a join interrupted by a
 * caller shutdown never aborts the cleanup it was waiting on. The
 * stop join keeps waiting to its deadline and restores the
 * interrupt flag at the end; a start whose wait for a previous stop
 * is interrupted refuses to start a second bridge beside the one
 * still stopping, and restores the flag so the caller still sees
 * its shutdown.
 */
object HevBridge {
    @Volatile
    private var running = false

    @Volatile
    private var stopping: Thread? = null

    fun isRunning(): Boolean = running && runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)

    @Synchronized
    fun start(
        context: Context, fd: Int, socksPort: Int, mtu: Int, ipv4: String, ipv6: String,
        reason: String = "unspecified",
    ): Boolean {
        val callerFn = LivingLog.callerName(1)
        LivingLog.log(
            "TUN", "hev start requested",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "running" to running.toString(),
                "previousStopping" to (stopping != null).toString(),
                "port" to socksPort.toString(), "mtu" to mtu.toString(),
            ),
        )
        if (running) {
            LivingLog.log("TUN", "hev start refused, already running", mapOf("reason" to reason))
            return false
        }
        stopping?.let { previous ->
            val onMain = Looper.myLooper() == Looper.getMainLooper()
            val finished = joinUntil(previous, if (onMain) 1_500L else 10_000L)
            if (!finished) {
                LivingLog.log(
                    "TUN", "previous hev still stopping, not starting a second one",
                    mapOf("reason" to reason, "callerFn" to callerFn),
                )
                return false
            }
            stopping = null
        }
        return try {
            val yaml = buildYaml(socksPort, mtu, ipv4, ipv6)
            val file = File(context.filesDir, "hev-tunnel.yaml").apply { writeText(yaml) }
            val ok = TProxyService.TProxyStartService(file.absolutePath, fd)
            running = ok
            LivingLog.log(
                "TUN", "hev start",
                mapOf(
                    "ok" to ok.toString(), "port" to socksPort.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            ok
        } catch (e: Throwable) {
            // Throwable, not Exception: a missing libhev-socks5-tunnel.so
            // surfaces as an UnsatisfiedLinkError from the shim's init.
            LivingLog.log(
                "TUN", "hev start failed",
                mapOf(
                    "error" to (e.message ?: e.javaClass.simpleName),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            false
        }
    }

    @Synchronized
    fun stop(reason: String = "unspecified") {
        val callerFn = LivingLog.callerName(1)
        LivingLog.log(
            "TUN", "hev stop requested",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "running" to running.toString(),
                "previousStopping" to (stopping != null).toString(),
            ),
        )
        if (!running) {
            // A previous stop may still be running natively; its
            // thread owns the cleanup and a later start joins it.
            LivingLog.log("TUN", "hev stop no-op, not running", mapOf("reason" to reason))
            return
        }
        running = false
        val worker = Thread(
            { runCatching { TProxyService.TProxyStopService() } },
            "hev-stop",
        )
        stopping = worker
        worker.start()
        val onMain = Looper.myLooper() == Looper.getMainLooper()
        val stopStartedAt = System.currentTimeMillis()
        if (!joinUntil(worker, if (onMain) 1_500L else 10_000L)) {
            LivingLog.log(
                "TUN", "hev still stopping after the join timeout",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
        } else {
            LivingLog.log(
                "TUN", "hev stopped",
                mapOf(
                    "reason" to reason, "callerFn" to callerFn,
                    "stopMs" to (System.currentTimeMillis() - stopStartedAt).toString(),
                ),
            )
        }
    }

    /**
     * Joins [thread] until it dies or [timeoutMs] passes, whichever
     * first. An interrupt during the wait is remembered, the wait
     * continues to the same deadline, and the interrupt flag is
     * restored before returning, so cleanup is never aborted by a
     * shutdown signal and the signal is never swallowed either.
     * True when the thread finished.
     */
    private fun joinUntil(thread: Thread, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var interrupted = false
        while (thread.isAlive) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0) break
            try {
                thread.join(remainingMs)
            } catch (e: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return !thread.isAlive
    }

    /** tx_packets, tx_bytes, rx_packets, rx_bytes, in the C API's order. */
    fun stats(): LongArray? = runCatching { TProxyService.TProxyGetStats() }.getOrNull()

    /** ZedSecure's generated YAML shape: tunnel, socks5, and the misc levers it pins. */
    private fun buildYaml(socksPort: Int, mtu: Int, ipv4: String, ipv6: String): String = buildString {
        appendLine("tunnel:")
        appendLine("  mtu: $mtu")
        appendLine("  ipv4: $ipv4")
        appendLine("  ipv6: '$ipv6'")
        appendLine("socks5:")
        appendLine("  port: $socksPort")
        appendLine("  address: 127.0.0.1")
        appendLine("  udp: 'udp'")
        appendLine("misc:")
        appendLine("  tcp-buffer-size: 131072")
        appendLine("  udp-recv-buffer-size: 262144")
        appendLine("  tcp-read-write-timeout: 300000")
        appendLine("  udp-read-write-timeout: 60000")
        appendLine("  log-level: warn")
    }
}
