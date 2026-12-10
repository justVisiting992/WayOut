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
 */
object HevBridge {
    @Volatile
    private var running = false

    @Volatile
    private var stopping: Thread? = null

    fun isRunning(): Boolean = running && runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)

    fun start(context: Context, fd: Int, socksPort: Int, mtu: Int, ipv4: String, ipv6: String): Boolean {
        if (running) return false
        stopping?.let { previous ->
            val onMain = Looper.myLooper() == Looper.getMainLooper()
            previous.join(if (onMain) 1_500L else 10_000L)
            if (previous.isAlive) {
                LivingLog.log("TUN", "previous hev still stopping, not starting a second one")
                return false
            }
            stopping = null
        }
        return try {
            val yaml = buildYaml(socksPort, mtu, ipv4, ipv6)
            val file = File(context.filesDir, "hev-tunnel.yaml").apply { writeText(yaml) }
            val ok = TProxyService.TProxyStartService(file.absolutePath, fd)
            running = ok
            LivingLog.log("TUN", "hev start", mapOf("ok" to ok.toString(), "port" to socksPort.toString()))
            ok
        } catch (e: Throwable) {
            // Throwable, not Exception: a missing libhev-socks5-tunnel.so
            // surfaces as an UnsatisfiedLinkError from the shim's init.
            LivingLog.log("TUN", "hev start failed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
            false
        }
    }

    fun stop() {
        if (!running) return
        running = false
        val worker = Thread(
            { runCatching { TProxyService.TProxyStopService() } },
            "hev-stop",
        )
        stopping = worker
        worker.start()
        val onMain = Looper.myLooper() == Looper.getMainLooper()
        worker.join(if (onMain) 1_500L else 10_000L)
        if (worker.isAlive) LivingLog.log("TUN", "hev still stopping after the join timeout")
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
