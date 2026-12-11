package app.wayout

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.service.quicksettings.TileService
import app.wayout.engine.CoreManager
import app.wayout.engine.Engine
import app.wayout.engine.HevBridge
import app.wayout.engine.LivingLog
import app.wayout.engine.formatBytes
import app.wayout.engine.formatRate
import app.wayout.engine.ltrIsolate
import app.wayout.proxy.Countries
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

    // ---------------------------------------------------------- notification

    /** Serializes notification refreshes: they arrive from setPhase on engine threads and from the heartbeat. */
    private val notifyLock = Any()

    private var foregroundStarted = false

    /** ZedSecure's dedupe: the last posted display key; a refresh whose key matches posts nothing. */
    private var lastShownKey: String? = null

    /** Elapsed-realtime of the last stats read; the next delta's span is measured from here. */
    private var lastStatsAtMs = 0L

    private var sessionDownBytes = 0L

    private var sessionUpBytes = 0L

    private var statsFailureLogged = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_NEXT_EXIT) {
            // The notification's Next exit: Engine guards the phase and
            // the rotation's single flight; a press that cannot switch
            // changes nothing and disturbs nothing.
            Engine.nextExit()
            return START_STICKY
        }
        if (working) return START_STICKY
        working = true
        bridgeIsHev = false
        createNotificationChannel()
        synchronized(notifyLock) {
            foregroundStarted = false
            lastShownKey = null
            lastStatsAtMs = 0L
            sessionDownBytes = 0L
            sessionUpBytes = 0L
            statsFailureLogged = false
        }
        Engine.stateListener = { refreshNotification() }
        refreshNotification()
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
        if (HevBridge.start(this, tun.fd, CoreManager.SOCKS_PORT, TUN_MTU, TUN_ADDRESS, TUN_IPV6)) {
            bridgeIsHev = true
            LivingLog.log("TUN", "hev bridge up after zeptun carried nothing")
        } else {
            LivingLog.log("TUN", "hev also failed to start, failing closed")
            Engine.shutdown()
            stopAll()
        }
    }

    private fun raiseTun(): Boolean {
        val bypassLan = Engine.bypassLan(this)
        val builder = Builder()
            .setSession("WayOut")
            .setMetered(false)
            .setMtu(TUN_MTU)
            .addAddress(TUN_ADDRESS, 30)
            // IPv6 captured too, PattNG's Builder shape: address /126.
            // Without it, apps on a working-IPv6 network (MCI) leave
            // beside the tunnel from the phone's own Iranian IPv6
            // address, and region checks see Iran. Aether is our own
            // package, disallowed from the VPN, so its MASQUE entry
            // keeps the direct IPv6 road untouched.
            .addAddress(TUN_IPV6, 126)
            .addDnsServer("1.1.1.1")
        if (bypassLan) {
            // PattNG's bypass-LAN routes verbatim: public IPv4 space
            // only, so private and local addresses never enter the
            // tunnel, and 2000::/3 for IPv6, the global unicast
            // space, leaving link-local and unique-local outside.
            for (cidr in ROUTED_IP_LIST) {
                val parts = cidr.split('/')
                builder.addRoute(parts[0], parts[1].toInt())
            }
            builder.addRoute("2000::", 3)
        } else {
            builder.addRoute("0.0.0.0", 0)
            builder.addRoute("::", 0)
        }
        LivingLog.log("TUN", "bypass lan state", mapOf("enabled" to bypassLan.toString()))
        val splitTunneling = configurePerAppProxy(builder)
        descriptor = builder.establish()
        val tun = descriptor
        if (tun == null) {
            LivingLog.log("TUN", "establish returned null")
            return false
        }
        LivingLog.log(
            "TUN",
            "split tunneling state",
            buildMap {
                put("mode", splitTunneling.first)
                splitTunneling.second?.let { put("apps", it.toString()) }
            },
        )
        val toml = buildString {
            appendLine("preset = \"mobile\"")
            appendLine("log_level = \"warn\"")
            appendLine()
            appendLine("[tun]")
            appendLine("fd = ${tun.fd}")
            appendLine("mtu = $TUN_MTU")
            appendLine("address = [\"$TUN_ADDRESS/30\", \"$TUN_IPV6/126\"]")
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
            appendLine("pipeline = true")
            appendLine()
            appendLine("[route]")
            appendLine("auto_route = false")
        }
        val rc = Zeptun.nativeStart(this, tun.fd, toml)
        if (rc != 0) {
            LivingLog.log("TUN", "zeptun refused to start, falling back to hev", mapOf("rc" to rc.toString()))
            if (HevBridge.start(this, tun.fd, CoreManager.SOCKS_PORT, TUN_MTU, TUN_ADDRESS, TUN_IPV6)) {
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

    /**
     * PattNG's per-app rules, applied once as the Builder is configured
     * (its configurePerAppProxy). Split tunneling off, or on with an
     * empty selection: only our own package is disallowed, exactly as
     * before (the Aether subprocess shares our UID and cannot protect
     * its own sockets). Bypass mode: the selected apps are disallowed
     * alongside our own package, so they use the phone's network.
     * General mode: only the selected apps are allowed, and our own
     * package is removed from the set first, so it is never allowed.
     * A selected package that no longer exists is skipped with a log
     * line, never a crash. The preferences are saved in Settings and
     * take effect on the next connection.
     *
     * Returns the effective state as applied to the Builder, as a mode
     * ("off", "bypass" or "general") and, for the two active modes, the
     * selected app count, so the caller can log it at TUN establish.
     * The states that collapse to only our own package disallowed (off,
     * an empty selection, or a selection holding nothing but our own
     * package) all report "off", because that is what the Builder got.
     */
    private fun configurePerAppProxy(builder: Builder): Pair<String, Int?> {
        val selected = Engine.perAppSet(this)
        if (!Engine.perAppEnabled(this) || selected.isEmpty()) {
            runCatching { builder.addDisallowedApplication(packageName) }
            return "off" to null
        }
        if (Engine.perAppBypass(this)) {
            for (pkg in selected) {
                try {
                    builder.addDisallowedApplication(pkg)
                } catch (e: PackageManager.NameNotFoundException) {
                    LivingLog.log("TUN", "split tunneling: app not found, skipped", mapOf("package" to pkg))
                }
            }
            runCatching { builder.addDisallowedApplication(packageName) }
            return "bypass" to selected.size
        }
        val allowed = selected - packageName
        if (allowed.isEmpty()) {
            runCatching { builder.addDisallowedApplication(packageName) }
            return "off" to null
        }
        for (pkg in allowed) {
            try {
                builder.addAllowedApplication(pkg)
            } catch (e: PackageManager.NameNotFoundException) {
                LivingLog.log("TUN", "split tunneling: app not found, skipped", mapOf("package" to pkg))
            }
        }
        return "general" to allowed.size
    }

    /** While connected, a default-network change takes the short recovery path in the engine (plan M5). */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // PattNG warns registerDefaultNetworkCallback returns
                // the VPN interface itself once the TUN is up. Pinning
                // underlying networks to our own VPN leaves TUN up,
                // exit proven through SOCKS, and app traffic nowhere:
                // the complete stall. Only a non-VPN network may be
                // underlying.
                val caps = manager.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
                runCatching { setUnderlyingNetworks(arrayOf(network)) }
                Engine.onNetworkChanged()
            }

            override fun onLost(network: Network) {
                val caps = manager.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
                runCatching { setUnderlyingNetworks(null) }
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

    /** ZedSecure's channel discipline: low importance, no badge, no vibration, no sound. */
    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(CHANNEL_ID, "WayOut", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Connection status and live speeds"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * The state-driven foreground notification, modeled on ZedSecure's
     * VpnNotifications: while connecting it names the phase; once
     * connected it carries the live speeds line ("↓ <down> • ↑ <up>"),
     * the session totals in the expanded text, and the connected
     * duration as a running chronometer. The user never sees the serving
     * config's identity here (or anywhere in the app): the exit config
     * is internal plumbing behind the MASQUE entry, so the connected
     * title is the proven exit's country name ("WayOut" until an exit is
     * proven) and the sub text is the exit IP. Two actions while
     * connected, Stop and Next exit; Stop alone in every other state.
     * It is refreshed from Engine's state listener (phase transitions
     * and heartbeat beats, no thread of its own) and, following
     * ZedSecure's posting discipline, re-posts only when the display key
     * changes: phase, title, sub text, the formatted speeds, and the
     * formatted totals (whose formatting granularity is the totals
     * bucket).
     */
    /** The last phase the Quick Settings tile was told about; the tile refreshes on phase changes only. */
    private var lastTilePhase: Engine.Phase? = null

    /**
     * Asks SystemUI to re-read the tile on a phase change, so the tile
     * tracks the engine without polling. Guarded: when the tile is not
     * placed this is a no-op, and any failure is swallowed, the tile
     * must never take the service down.
     */
    private fun refreshTile() {
        val phase = Engine.phase
        if (phase == lastTilePhase) return
        lastTilePhase = phase
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, WayOutTileService::class.java))
        }
    }

    private fun refreshNotification() {
        refreshTile()
        if (!working) return
        synchronized(notifyLock) {
            if (!working) return
            val phase = Engine.phase
            val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val palette = DesignTokens.palette(dark)
            val builder = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_power)
                .setContentIntent(openAppIntent())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                // No setPriority: on every supported API (29+) the
                // channel's IMPORTANCE_LOW is the priority, and the
                // framework builder's priority field is deprecated.
                .setColor(palette.accent)
            val key: String
            when (phase) {
                Engine.Phase.CONNECTED -> {
                    val speeds = pollSpeeds()
                    val countryName = Engine.exitCountry.takeIf { it.isNotEmpty() }?.let { Countries.nameOf(it) }
                    val title = countryName ?: "WayOut"
                    val sub = exitSubText(titleIsCountry = countryName != null)
                    builder.setContentTitle(title)
                        .setContentText(speeds.first)
                        .setStyle(Notification.BigTextStyle().bigText("${speeds.first}\n${speeds.second}"))
                        .addAction(stopAction("Stop"))
                        .addAction(nextExitAction())
                    if (sub != null) builder.setSubText(sub)
                    val connectedAt = Engine.connectedAtMs
                    if (connectedAt > 0) {
                        builder.setWhen(connectedAt)
                            .setShowWhen(true)
                            .setUsesChronometer(true)
                    } else {
                        builder.setShowWhen(false)
                    }
                    key = listOf(phase.name, title, sub ?: "", speeds.first, speeds.second).joinToString("|")
                }
                Engine.Phase.FAILED -> {
                    val text = Engine.statusLine.ifBlank { "Failed" }
                    builder.setContentTitle("WayOut")
                        .setContentText(text)
                        .setColor(palette.danger)
                        .setShowWhen(false)
                        .addAction(stopAction("Stop"))
                    key = listOf(phase.name, text).joinToString("|")
                }
                else -> {
                    // OFF only in the instant before prepare enters ENTRY;
                    // it reads as the first phase, which prepare sets at once.
                    val word = when (phase) {
                        Engine.Phase.LIST -> "List"
                        Engine.Phase.TESTING -> "Testing"
                        Engine.Phase.PROVING -> "Proving"
                        else -> "Entry"
                    }
                    builder.setContentTitle("WayOut")
                        .setContentText(word)
                        .setShowWhen(false)
                        .addAction(stopAction("Stop"))
                    key = listOf(phase.name, word).joinToString("|")
                }
            }
            if (key == lastShownKey) return
            lastShownKey = key
            val notification = builder.build()
            if (!foregroundStarted) {
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                foregroundStarted = true
            } else {
                getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    /**
     * One stats poll, on the heartbeat's cadence: the library hands back
     * the exit bytes moved since the previous read (its counters reset
     * as they are read), so the rates are that delta over the real span
     * since the last read, and the session totals accumulate the deltas.
     * A failed or unparseable read shows zero speeds and is logged once,
     * never guessed at. Returns the speeds line and the totals line.
     */
    private fun pollSpeeds(): Pair<String, String> {
        var downBps = 0L
        var upBps = 0L
        val now = SystemClock.elapsedRealtime()
        val delta = CoreManager.servingTrafficDelta()
        if (delta == null) {
            if (!statsFailureLogged) {
                statsFailureLogged = true
                LivingLog.log("NET", "traffic stats unavailable, notification speeds show zero")
            }
        } else {
            sessionDownBytes += delta.first
            sessionUpBytes += delta.second
            if (lastStatsAtMs > 0) {
                val spanMs = (now - lastStatsAtMs).coerceAtLeast(1)
                downBps = delta.first * 1000 / spanMs
                upBps = delta.second * 1000 / spanMs
            }
            lastStatsAtMs = now
        }
        val (dl, dlUnit) = formatRate(downBps)
        val (ul, ulUnit) = formatRate(upBps)
        val downRate = "↓ $dl $dlUnit"
        val upRate = "↑ $ul $ulUnit"
        val downTotal = "↓ ${formatBytes(sessionDownBytes)}"
        val upTotal = "↑ ${formatBytes(sessionUpBytes)}"
        val speeds = ltrIsolate("$downRate • $upRate")
        val totals = ltrIsolate("$downTotal • $upTotal")
        // The main screen's traffic widgets show exactly these
        // numbers: publish the formatted components for it to read.
        Engine.trafficDownRate = ltrIsolate(downRate)
        Engine.trafficUpRate = ltrIsolate(upRate)
        Engine.trafficDownTotal = ltrIsolate(downTotal)
        Engine.trafficUpTotal = ltrIsolate(upTotal)
        return speeds to totals
    }

    /**
     * The proven exit as the sub text. When the title already carries the
     * country, the sub text is the exit IP alone ("47.253.226.114"); when
     * the title is "WayOut", it is country and IP together
     * ("United States · 47.253.226.114"). Blank until the exit is proven.
     */
    private fun exitSubText(titleIsCountry: Boolean): String? {
        val ip = Engine.exitIp
        if (ip.isEmpty()) return null
        if (titleIsCountry) return ip
        val country = Engine.exitCountry
        return if (country.isEmpty()) ip else "${Countries.nameOf(country)} · $ip"
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            this, REQ_OPEN, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** The same stop the app itself sends: ACTION_STOP into onStartCommand, which runs stopAll. */
    private fun stopIntent(): PendingIntent {
        val intent = Intent(this, WayOutVpnService::class.java).setAction(ACTION_STOP)
        return PendingIntent.getService(
            this, REQ_STOP, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun stopAction(label: String): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_power), label, stopIntent()).build()

    /** The rotation command: ACTION_NEXT_EXIT into onStartCommand, which runs Engine.nextExit. */
    private fun nextExitIntent(): PendingIntent {
        val intent = Intent(this, WayOutVpnService::class.java).setAction(ACTION_NEXT_EXIT)
        return PendingIntent.getService(
            this, REQ_NEXT_EXIT, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun nextExitAction(): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_next), "Next exit", nextExitIntent()).build()

    private fun stopAll() {
        working = false
        Engine.stateListener = null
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
        Engine.stateListener = null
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
        const val ACTION_NEXT_EXIT = "app.wayout.NEXT_EXIT"
        private const val CHANNEL_ID = "wayout"
        private const val NOTIFICATION_ID = 1
        private const val REQ_OPEN = 0
        private const val REQ_STOP = 1
        private const val REQ_NEXT_EXIT = 2
        private const val TUN_MTU = 1500
        private const val TUN_ADDRESS = "172.19.0.1"
        // PattNG's fc00:: pattern for the TUN's IPv6 client address.
        private const val TUN_IPV6 = "fc00::172:19:0:1"

        // PattNG's AppConfig.ROUTED_IP_LIST verbatim: the public
        // IPv4 space with every private and reserved block carved
        // out, routed into the TUN when bypass LAN is on.
        private val ROUTED_IP_LIST = listOf(
            "0.0.0.0/5", "8.0.0.0/7", "11.0.0.0/8", "12.0.0.0/6",
            "16.0.0.0/4", "32.0.0.0/3", "64.0.0.0/2", "128.0.0.0/3",
            "160.0.0.0/5", "168.0.0.0/6", "172.0.0.0/12", "172.32.0.0/11",
            "172.64.0.0/10", "172.128.0.0/9", "173.0.0.0/8", "174.0.0.0/7",
            "176.0.0.0/4", "192.0.0.0/9", "192.128.0.0/11", "192.160.0.0/13",
            "192.169.0.0/16", "192.170.0.0/15", "192.172.0.0/14",
            "192.176.0.0/12", "192.192.0.0/10", "193.0.0.0/8",
            "194.0.0.0/7", "196.0.0.0/6", "200.0.0.0/5", "208.0.0.0/4",
            "240.0.0.0/4",
        )
    }
}
