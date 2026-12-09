package app.wayout

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import app.wayout.engine.AetherSupervisor
import app.wayout.engine.CoreManager
import app.wayout.engine.Engine
import app.wayout.engine.LivingLog
import dev.zeptun.Zeptun

/**
 * The VPN service. The TUN is raised only after the chain is proven, so it
 * never points at a dead SOCKS. Zeptun bridges the tunnel to the serving
 * core's SOCKS inbound; the configuration follows ZedSecure's TOML shape
 * and the Zeptun author's own Android guide. Our own package is excluded
 * from the tunnel (ZedSecure's default), because the Aether subprocess
 * shares our UID and cannot protect its own sockets.
 */
class WayOutVpnService : VpnService() {
    private var descriptor: ParcelFileDescriptor? = null

    @Volatile
    private var working = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll()
            return START_NOT_STICKY
        }
        if (working) return START_STICKY
        working = true
        startForegroundNotification()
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
                // ZedSecure's proof: read the counters after a short interval.
                Thread.sleep(6_000)
                val carrying = Engine.zeptunCarrying()
                LivingLog.log("TUN", "carrying verdict", mapOf("carrying" to carrying.toString(), "stats" to Engine.zeptunStatsLine()))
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

    private fun raiseTun(): Boolean {
        val builder = Builder()
            .setSession("WayOut")
            .setMtu(1500)
            .addAddress("172.19.0.1", 30)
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
            appendLine("mtu = 1500")
            appendLine("address = [\"172.19.0.1/30\"]")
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
            LivingLog.log("TUN", "zeptun refused to start", mapOf("rc" to rc.toString()))
            return false
        }
        LivingLog.log(
            "TUN",
            "zeptun started",
            mapOf("version" to runCatching { Zeptun.nativeVersion() }.getOrDefault("?")),
        )
        return true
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
        runCatching { Zeptun.nativeStop() }
        runCatching { descriptor?.close() }
        descriptor = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "app.wayout.START"
        const val ACTION_STOP = "app.wayout.STOP"
    }
}
