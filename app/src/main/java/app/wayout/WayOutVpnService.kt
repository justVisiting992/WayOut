package app.wayout

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import app.wayout.engine.CoreManager
import app.wayout.engine.Engine
import app.wayout.engine.HevBridge
import app.wayout.engine.LivingLog
import dev.zeptun.Zeptun

/**
 * The VPN service. The TUN is raised only after the chain is proven, so it
 * never points at a dead SOCKS. The bridge follows ZedSecure's arrangement
 * exactly: Zeptun first; if it refuses to start, Hev takes the same TUN fd
 * at once; if Zeptun started, its counters are read after 6 seconds and
 * only a "carried nothing" verdict stops it and starts Hev on the same fd
 * and port. The switch is one-way per session. Our own package is excluded
 * from the tunnel (ZedSecure's default), because the Aether subprocess
 * shares our UID and cannot protect its own sockets.
 */
class WayOutVpnService : VpnService() {
    private var descriptor: ParcelFileDescriptor? = null

    @Volatile
    private var working = false

    @Volatile
    private var bridgeIsHev = false

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll()
            return START_NOT_STICKY
        }
        if (working) return START_STICKY
        working = true
        startForegroundNotification()
        registerNetworkCallback()
        Thread({
            try {
                val prepared = Engine.prepare(this)
                if (!prepared) {
                    LivingLog.log("APP", "prepare failed, service stopping")
                    stopAll()
                    return@Thread
                }
                if (!raiseTun()) {
                    Engine.shutdown()
                    stopAll()
                    return@Thread
                }
                Engine.onTunUp(this)
                runBridgeProof()
            } catch (e: Throwable) {
                // Nothing on this thread may kill the process.
                LivingLog.log(
                    "APP",
                    "engine thread error",
                    mapOf("error" to (e.message ?: e.javaClass.simpleName)),
                )
                runCatching { stopAll() }
            }
        }, "wayout-engine").start()
        return START_STICKY
    }

    /** ZedSecure's proof: read Zeptun's counters after 6 seconds; a "carried nothing" verdict switches to Hev, one-way. */
    private fun runBridgeProof() {
        if (bridgeIsHev) {
            val stats = HevBridge.stats()
            LivingLog.log(
                "TUN",
                "hev bridge stats",
                mapOf("stats" to (stats?.joinToString(",") ?: "unreadable")),
            )
            return
        }
        Thread.sleep(6_000)
        // A stop during the proof window ends the session: the bridge
        // verdict belongs to the session that raised the TUN, and nothing
        // of it may act after shutdown (item 4).
        if (!working) return
        val carrying = Engine.zeptunCarrying()
        LivingLog.log("TUN", "carrying verdict", mapOf("carrying" to carrying.toString(), "stats" to Engine.zeptunStatsLine()))
        if (carrying) return
        val tun = descriptor ?: return
        LivingLog.log("TUN", "zeptun carried nothing, switching to hev")
        runCatching { Zeptun.nativeStop() }
        if (HevBridge.start(this, tun.fd, CoreManager.SOCKS_PORT, TUN_MTU, TUN_ADDRESS)) {
            bridgeIsHev = true
            LivingLog.log("TUN", "hev bridge up after zeptun carried nothing")
        } else {
            LivingLog.log("TUN", "hev also failed to start, failing closed")
            Engine.shutdown()
            stopAll()
        }
    }

    private fun raiseTun(): Boolean {
        val builder = Builder()
            .setSession("WayOut")
            .setMtu(TUN_MTU)
            .addAddress(TUN_ADDRESS, 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")
        runCatching { builder.addDisallowedApplication(packageName) }
        descriptor = builder.establish()
        val tun = descriptor
        if (tun == null) {
            LivingLog.log("TUN", "establish returned null")
            return false
        }
        val toml = buildString {
            appendLine("preset = \"mobile\"")
            appendLine("log_level = \"warn\"")
            appendLine()
            appendLine("[tun]")
            appendLine("fd = ${tun.fd}")
            appendLine("mtu = $TUN_MTU")
            appendLine("address = [\"$TUN_ADDRESS/30\"]")
            appendLine()
            appendLine("[stack]")
            appendLine("tcp_idle_timeout_ms = 300000")
            appendLine("udp_idle_timeout_ms = 60000")
            appendLine()
            appendLine("[handler]")
            appendLine("kind = \"socks5\"")
            appendLine()
            appendLine("[handler.socks5]")
            appendLine("server = \"127.0.0.1:${CoreManager.SOCKS_PORT}\"")
            appendLine("udp = true")
            appendLine("udp_mode = \"udp\"")
            appendLine("pipeline = false")
            appendLine()
            appendLine("[route]")
            appendLine("auto_route = false")
        }
        val rc = Zeptun.nativeStart(this, tun.fd, toml)
        if (rc != 0) {
            LivingLog.log("TUN", "zeptun refused to start, falling back to hev", mapOf("rc" to rc.toString()))
            if (HevBridge.start(this, tun.fd, CoreManager.SOCKS_PORT, TUN_MTU, TUN_ADDRESS)) {
                bridgeIsHev = true
                return true
            }
            LivingLog.log("TUN", "hev also refused to start")
            return false
        }
        LivingLog.log(
            "TUN",
            "zeptun started",
            mapOf("version" to runCatching { Zeptun.nativeVersion() }.getOrDefault("?")),
        )
        return true
    }

    /** While connected, a default-network change takes the short recovery path in the engine (plan M5). */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Engine.onNetworkChanged()
            }

            override fun onLost(network: Network) {
                Engine.onNetworkChanged()
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback) }
        networkCallback = callback
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { manager.unregisterNetworkCallback(callback) }
    }

    private fun startForegroundNotification() {
        val channelId = "wayout"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(channelId, "WayOut", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("WayOut")
            .setContentText("Connecting")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
    }

    private fun stopAll() {
        working = false
        Engine.shutdown()
        runCatching { descriptor?.close() }
        descriptor = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        stopAll()
        super.onRevoke()
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        runCatching { Zeptun.nativeStop() }
        runCatching { HevBridge.stop() }
        runCatching { descriptor?.close() }
        descriptor = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "app.wayout.START"
        const val ACTION_STOP = "app.wayout.STOP"
        private const val TUN_MTU = 1500
        private const val TUN_ADDRESS = "172.19.0.1"
    }
}
