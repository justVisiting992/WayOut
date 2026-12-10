package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.wayout.proxy.ProxyCandidate
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The four-way fault split: a staged ladder that isolates which layer is
 * broken, each layer tested independently of the ones above it. The app's
 * own sockets travel outside the TUN (the package is disallowed from it),
 * which is what makes the lower layers honest out-of-the-loop probes.
 *
 * L0 raw network: the platform's own word. An underlying non-VPN
 * network with internet capability exists, or it does not. Dialing
 * fixed addresses lied: direct 1.1.1.1 is blocked on the networks
 * this app exists for, so L0 declared NETWORK_DOWN on a live network
 * whose entry had died (2026-12-11 log). No underlying network is
 * NETWORK_DOWN; anything else is the entry's fault to prove.
 * L1 entry: PattNG's held-connection greeting on Aether's SOCKS, then one
 * tiny fetch through Aether alone. L0 up and L1 down is ENTRY_DOWN.
 * L2 chain (per config): a SOCKS5 CONNECT through Aether to the config's
 * server and port; the connect being granted is the whole test. L1 up and
 * L2 down is CHAIN_DOWN for that config: the path to its server is broken,
 * which says nothing about the exit service behind it.
 * L3 exit (per config): the library batch measurement through the chain,
 * the only probe that confers a delay verdict, as always. L2 up and L3
 * down is EXIT_DOWN for that config.
 *
 * The ladder runs top-down and stops at the first failing layer, on
 * whatever thread called it (never the serving path). Each run writes one
 * NET line naming the verdict and its evidence, so an exported log states
 * the broken layer directly.
 */
object Diagnose {
    enum class Layer { NETWORK_DOWN, ENTRY_DOWN, CHAIN_DOWN, EXIT_DOWN, HEALTHY }

    data class Verdict(val layer: Layer, val delayMs: Long = -1)

    // Aether's own per-probe budget in the device log is 6 s; no app-level
    // timeout is shorter than the proven thresholds around it (item 8c).
    private const val L1_GREETING_MS = 10_000L
    private const val L1_FETCH_MS = 15_000
    private const val L2_TIMEOUT_MS = 8_000

    /** Set by the Engine at session start; L0 reads the platform through it. */
    @Volatile
    var context: Context? = null

    /** The full ladder. With no candidate it stops after L1: an entry-level verdict. */
    fun diagnose(candidate: ProxyCandidate?): Verdict {
        val started = System.currentTimeMillis()
        if (networkDown()) {
            return verdict(
                Layer.NETWORK_DOWN, "l0",
                "platform",
                "no underlying network with internet capability", started,
            )
        }
        if (!entryAnswers()) {
            return verdict(
                Layer.ENTRY_DOWN, "l1",
                "127.0.0.1:${AetherSupervisor.PORT}",
                "greeting or entry fetch failed", started,
            )
        }
        if (candidate == null) {
            return verdict(Layer.HEALTHY, "l1", "127.0.0.1:${AetherSupervisor.PORT}", "entry answers", started)
        }
        val endpoint = "${candidate.server}:${candidate.port}"
        if (!chainConnects(candidate)) {
            return verdict(Layer.CHAIN_DOWN, "l2", endpoint, "socks connect through the entry not granted", started)
        }
        val delay = CoreManager.measureOne(candidate, lane = "ladder")
        return if (delay > 0) {
            verdict(Layer.HEALTHY, "l3", endpoint, "library measurement answered", started, delay)
        } else {
            verdict(Layer.EXIT_DOWN, "l3", endpoint, "library measurement failed", started)
        }
    }

    /**
     * L0 alone, unlogged: true when no underlying non-VPN network
     * carries internet capability, which is the raw network being
     * gone. Without a context it answers false: an unproven network
     * verdict must never freeze the pool or quiet the app.
     */
    fun networkDown(): Boolean {
        val ctx = context ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return cm.allNetworks.none { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@none false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    /** L1 alone, unlogged: the recovery polls' entry test (greeting, then one real fetch through Aether alone). */
    fun entryAnswers(): Boolean =
        AetherSupervisor.probeGreeting(L1_GREETING_MS) &&
            CoreManager.fetchTrace(AetherSupervisor.PORT, L1_FETCH_MS) != null

    private fun verdict(layer: Layer, probe: String, endpoint: String, result: String, startedMs: Long, delayMs: Long = -1): Verdict {
        LivingLog.log(
            "NET",
            "diagnosis: ${layer.name}",
            mapOf(
                "probe" to probe,
                "endpoint" to endpoint,
                "result" to result,
                "ms" to (System.currentTimeMillis() - startedMs).toString(),
            ) + CoreManager.baselineFields(),
        )
        return Verdict(layer, delayMs)
    }

    /** One SOCKS5 CONNECT through Aether to the candidate's server; granted is pass, anything else is fail. */
    private fun chainConnects(candidate: ProxyCandidate): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", AetherSupervisor.PORT), L2_TIMEOUT_MS)
            socket.soTimeout = L2_TIMEOUT_MS
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greeting = ByteArray(2)
            if (readFully(input, greeting) < 2 || greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) {
                return false
            }
            out.write(connectRequest(candidate))
            out.flush()
            val head = ByteArray(4)
            if (readFully(input, head) < 4 || head[0] != 0x05.toByte() || head[1] != 0x00.toByte()) {
                return false
            }
            // Drain the bound address and port so the reply is fully read.
            val rest = when (val atyp = head[3].toInt()) {
                1 -> 4
                3 -> {
                    val len = input.read()
                    if (len < 0) return false
                    len
                }
                4 -> 16
                else -> return false
            }
            readFully(input, ByteArray(rest + 2))
            true
        }
    } catch (e: Exception) {
        false
    }

    private fun connectRequest(candidate: ProxyCandidate): ByteArray {
        val server = candidate.server
        val ipv4 = parseIpv4(server)
        val address = if (ipv4 != null) {
            byteArrayOf(0x01) + ipv4
        } else {
            val host = server.toByteArray(Charsets.UTF_8)
            byteArrayOf(0x03, host.size.toByte()) + host
        }
        return byteArrayOf(0x05, 0x01, 0x00) + address +
            byteArrayOf((candidate.port shr 8).toByte(), candidate.port.toByte())
    }

    private fun parseIpv4(server: String): ByteArray? {
        val parts = server.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in parts.indices) {
            val value = parts[i].toIntOrNull() ?: return null
            if (value !in 0..255 || parts[i].isEmpty()) return null
            bytes[i] = value.toByte()
        }
        return bytes
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Int {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }
}
