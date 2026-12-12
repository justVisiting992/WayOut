package app.wayout

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
    @Volatile
    private var descriptor: ParcelFileDescriptor? = null

    /**
     * The one lifecycle lock. Start claim, stop claim, destroy
     * claim, TUN publish and failure marking are each atomic
     * under it, so generation and startId are always judged
     * together: an old thread can never raise a TUN after stop,
     * mark a newer session failed, or close a newer descriptor,
     * and a stop claims exactly the session it names. Teardown
     * work itself runs outside the lock after the claim.
     * Named adaptation of PattNG's ownership identity
     * (ReloadOutcome.goesOn): a sequence plus the Android
     * startId, because the service lifecycle is the seam.
     */
    private val lifecycleLock = Any()

    /**
     * Teardown claim, held from stop claim until teardown and
     * the old engine thread both finish. PattNG holds startLock
     * through releaseAfterStoppedReload so no start begins
     * while cores stop; named adaptation: the claim is this
     * flag under lifecycleLock, not the monitor itself held
     * across Engine.shutdown, so a start intent arriving
     * during teardown is recorded as pending instead of
     * blocking the main thread behind a core stop. No new
     * session claims while it stands, so old teardown can
     * never shut down a new engine, bridge, callback or
     * listener.
     */
    private var teardownPending = false

    /** Latest start intent recorded during teardown; runs after it. */
    private var pendingStartId = 0
    private var pendingNextExit = false
    private var nextExitAfterTunGen = 0

    /** stopSelf id deferred while a pending start or old engine thread stands. */
    private var deferredStopStartId = 0
    private var teardownStopStartId = 0

    /** Engine thread of the live or last session; pending start waits for it. */
    private var engineThread: Thread? = null

    /**
     * Bridge singleton lock: Zeptun and Hev are process
     * singletons, so every bridge start, switch, stop and TUN
     * descriptor close is serialized here, generation checked
     * inside. A stale start therefore never runs on a closed
     * or reused fd, and stale cleanup under this lock cannot
     * stop a newer session bridge, which cannot start until
     * the lock and the teardown claim both clear.
     */
    private val bridgeLock = Any()

    /** The startId of the live session, for stopSelf(startId): a newer start intent outlives an older stop. */
    @Volatile
    private var sessionStartId = 0

    @Volatile
    private var destroyed = false

    // This session's engine listeners, kept by identity so a
    // teardown clears only its own, never a newer session's.
    private var ownStateListener: (() -> Unit)? = null
    private var ownReloadListener: (() -> Unit)? = null
    private var ownBridgeListener: (() -> Unit)? = null

    private fun isCurrent(gen: Int): Boolean =
        working && !destroyed && gen == serviceGen.get()

    /**
     * Marks the session failed only if [gen] still owns the
     * service, judged and marked under the lifecycle lock: an old
     * thread finishing after a stop and a fresh start cannot mark
     * the new session FAILED.
     */
    private fun markFailedIfCurrent(gen: Int, reason: String): Boolean =
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) {
                LivingLog.log("APP", "stale failure marking ignored", mapOf("reason" to reason))
                false
            } else {
                Engine.markFailed(reason)
                true
            }
        }

    @Volatile
    private var working = false

    /**
     * Service session generation (slice 3): every start takes
     * the next number, and every stop, failure handler and
     * bridge verdict carries the generation it belongs to. A
     * stop from an old session, a late prepare failure, a
     * bridge proof that outlived its TUN, can never close the
     * new session's TUN or stop its engine. PattNG's ownership
     * identity with a sequence as the named adaptation.
     */
    private val serviceGen = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var bridgeIsHev = false

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var networkPollThread: Thread? = null
    /** Captive report for a network not yet named upstream; applied when it becomes upstream. */
    @Volatile
    private var pendingCaptiveNetwork: Network? = null
    private var wakeReceiver: BroadcastReceiver? = null
    @Volatile
    private var statsThread: Thread? = null

    /** PattNG NetworkMonitor upstream: the network carrying the tunnel, kept across a loss. */
    @Volatile
    private var upstreamNetwork: Network? = null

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
            var shell = false
            var liveGen = 0
            synchronized(lifecycleLock) {
                when {
                    teardownPending -> {
                        // Stop during teardown cancels any
                        // recorded pending start; latest intent
                        // wins, and stopSelf names this intent.
                        pendingStartId = 0
                        pendingNextExit = false
                        teardownStopStartId = maxOf(teardownStopStartId, startId)
                    }
                    working -> liveGen = serviceGen.get()
                    else -> {
                        pendingStartId = 0
                        pendingNextExit = false
                        shell = true
                    }
                }
            }
            if (shell) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            } else if (liveGen != 0) {
                stopAll(liveGen, stopStartId = startId)
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_NEXT_EXIT) {
            var live = false
            var pending = false
            synchronized(lifecycleLock) {
                when {
                    working && !destroyed -> {
                        // Next start updates the session startId,
                        // so an older stopSelf cannot kill it.
                        sessionStartId = startId
                        live = true
                    }
                    pendingStartId != 0 && !destroyed -> {
                        pendingStartId = startId
                        pendingNextExit = true
                        pending = true
                    }
                    else -> Unit
                }
            }
            if (live) {
                Engine.nextExit()
                return START_STICKY
            }
            if (pending) return START_STICKY
            // Next exit after stop creates no shell service:
            // no session, no foreground, no TUN zombie.
            LivingLog.log("APP", "next exit with no live session, service stopping")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Atomic start claim: working, generation and startId
        // move together. A duplicate start updates startId. A
        // start during teardown, or while the old engine
        // thread still finishes, is recorded and runs after.
        var gen = 0
        synchronized(lifecycleLock) {
            when {
                destroyed -> Unit
                working -> sessionStartId = startId
                teardownPending || engineThread?.isAlive == true -> {
                    pendingStartId = startId
                    LivingLog.log("APP", "start recorded behind teardown")
                }
                else -> {
                    working = true
                    gen = serviceGen.incrementAndGet()
                    sessionStartId = startId
                    bridgeIsHev = false
                    Engine.bridgeIsHev = false
                    deferredStopStartId = 0
                }
            }
        }
        if (gen == 0) {
            if (destroyed) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            return START_STICKY
        }
        beginSession(gen)
        return START_STICKY
    }

    /**
     * Runs a claimed session. Every shared publish is checked
     * under the lifecycle lock, so a stop claimed during setup
     * stands this begin down without leaking listeners,
     * callbacks or an engine thread into the next session.
     */
    private fun beginSession(gen: Int) {
        if (!isCurrent(gen)) return
        createNotificationChannel()
        synchronized(notifyLock) {
            foregroundStarted = false
            lastShownKey = null
            cachedSpeeds = null
            lastStatsAtMs = 0L
            sessionDownBytes = 0L
            sessionUpBytes = 0L
            statsFailureLogged = false
        }
        val stateListener: () -> Unit = { refreshNotification(gen) }
        val reloadListener: () -> Unit = { stopAll(gen, preserveFailure = true) }
        val bridgeListener: () -> Unit = { onBridgeDead(gen) }
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return
            ownStateListener = stateListener
            ownReloadListener = reloadListener
            ownBridgeListener = bridgeListener
            Engine.stateListener = stateListener
            // PattNG ReloadOutcome.STOP_SERVICE: a handover
            // reload that leaves no core running stops the
            // service whole. Generation scoped, failure kept.
            Engine.reloadFailureListener = reloadListener
            Engine.bridgeFailureListener = bridgeListener
        }
        refreshNotification(gen)
        registerNetworkCallback(gen)
        registerWakeReceiver(gen)
        val thread = Thread({
            try {
                val prepared = Engine.prepare(this)
                if (!isCurrent(gen)) {
                    LivingLog.log("APP", "prepare finished after stop, standing down")
                    return@Thread
                }
                if (!prepared) {
                    LivingLog.log("APP", "prepare failed, service stopping")
                    stopAll(gen, preserveFailure = true)
                    return@Thread
                }
                // PattNG LauncherManager copy: VPN mode starts the VPN
                // service road, proxy only skips TUN and VPN permission,
                // entry and exit chain serve the LAN SOCKS alone.
                if (Engine.isVpnMode(this)) when (val tun = raiseTun(gen)) {
                    is TunResult.Stale -> {
                        LivingLog.log("APP", "tun raise stood down, session no longer current")
                        return@Thread
                    }
                    is TunResult.Failed -> {
                        markFailedIfCurrent(gen, tun.reason)
                        stopAll(gen, preserveFailure = true)
                        return@Thread
                    }
                    TunResult.Up -> Unit
                }
                if (!isCurrent(gen)) return@Thread
                Engine.onTunUp(this)
                startStatsThread(gen)
                val runNext = synchronized(lifecycleLock) {
                    if (nextExitAfterTunGen == gen) {
                        nextExitAfterTunGen = 0
                        true
                    } else {
                        false
                    }
                }
                if (runNext && isCurrent(gen)) Engine.nextExit()
                if (Engine.isVpnMode(this)) runBridgeProof(gen)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                if (isCurrent(gen)) {
                    LivingLog.log("APP", "engine thread interrupted, service stopping")
                    stopAll(gen, preserveFailure = true)
                }
            } catch (e: Throwable) {
                LivingLog.log(
                    "APP",
                    "engine thread error",
                    mapOf("error" to (e.message ?: e.javaClass.simpleName)),
                )
                if (markFailedIfCurrent(gen, "Engine error")) {
                    runCatching { stopAll(gen, preserveFailure = true) }
                }
            } finally {
                synchronized(lifecycleLock) {
                    if (engineThread === Thread.currentThread()) engineThread = null
                }
                runPendingStartIfReady()
            }
        }, "wayout-engine")
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return
            engineThread = thread
        }
        thread.start()
    }

    /**
     * Claims and runs the recorded pending start once teardown
     * is done and the old engine thread has finished. Called
     * by the teardown finisher and by the engine thread exit;
     * whichever is last wins, the other finds nothing pending.
     * With no pending start, a deferred stopSelf lands here.
     */
    private fun runPendingStartIfReady() {
        var gen = 0
        var stopId = 0
        synchronized(lifecycleLock) {
            if (working || teardownPending || engineThread?.isAlive == true) return
            if (destroyed) {
                pendingStartId = 0
                pendingNextExit = false
                return
            }
            if (pendingStartId != 0) {
                working = true
                gen = serviceGen.incrementAndGet()
                sessionStartId = pendingStartId
                pendingStartId = 0
                if (pendingNextExit) nextExitAfterTunGen = gen
                pendingNextExit = false
                bridgeIsHev = false
                Engine.bridgeIsHev = false
                deferredStopStartId = 0
                teardownStopStartId = 0
            } else if (deferredStopStartId > 0) {
                stopId = deferredStopStartId
                deferredStopStartId = 0
                teardownStopStartId = 0
            }
        }
        if (gen != 0) {
            LivingLog.log("APP", "pending start running after teardown")
            beginSession(gen)
        } else if (stopId > 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(stopId)
        }
    }

    /** Publishes bridge mode under the lifecycle lock, only for the owning session and descriptor. */
    private fun publishBridgeMode(gen: Int, tun: ParcelFileDescriptor, hev: Boolean): Boolean =
        synchronized(lifecycleLock) {
            if (!isCurrent(gen) || descriptor !== tun) {
                false
            } else {
                bridgeIsHev = hev
                Engine.bridgeIsHev = hev
                true
            }
        }

    /** How a TUN raise ended: up, honestly failed with a reason, or stood down as stale. */
    private sealed interface TunResult {
        data object Up : TunResult
        data class Failed(val reason: String) : TunResult
        data object Stale : TunResult
    }

    /** ZedSecure's proof: read Zeptun's counters after 6 seconds; a "carried nothing" verdict switches to Hev, one-way. */
    private fun runBridgeProof(gen: Int) {
        if (bridgeIsHev) {
            val stats = HevBridge.stats()
            LivingLog.log(
                "TUN",
                "hev bridge stats",
                mapOf("stats" to (stats?.joinToString(",") ?: "unreadable")),
            )
            return
        }
        try {
            Thread.sleep(6_000)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        // A stop during the proof window ends the session: the bridge
        // verdict belongs to the session that raised the TUN, and
        // nothing of it may act on a newer session.
        if (!isCurrent(gen) || bridgeIsHev) return
        val carrying = Engine.zeptunCarrying()
        LivingLog.log("TUN", "carrying verdict", mapOf("carrying" to carrying.toString(), "stats" to Engine.zeptunStatsLine()))
        if (carrying) return
        switchToHev(gen, "zeptun carried nothing")
    }

    /**
     * The one-way Zeptun to Hev switch on the same TUN fd and
     * port, ZedSecure's arrangement. Used by the 6 second
     * carrying proof and by the watcher's dead-bridge signal.
     * Generation and descriptor identity are checked before the
     * switch and again after Hev starts: if the session was
     * claimed by a stop meanwhile, the Hev just started for the
     * old descriptor is stopped again and nothing is marked.
     * Hev failing too fails closed: engine shutdown and service
     * stop, never a TUN pointing at no bridge.
     */
    private fun switchToHev(gen: Int, reason: String) {
        // Whole switch under bridgeLock: teardown bridge stop
        // and descriptor close take the same lock, so Hev
        // never starts on a closed fd and stale cleanup here
        // cannot stop a newer bridge.
        synchronized(bridgeLock) {
            if (!isCurrent(gen) || bridgeIsHev) return
            val tun = descriptor ?: return
            LivingLog.log(
                "TUN", "switching to hev",
                mapOf(
                    "reason" to reason, "serviceGen" to gen.toString(),
                    "callerFn" to LivingLog.callerName(1),
                ),
            )
            LivingLog.log(
                "TUN", "zeptun stop requested",
                mapOf("reason" to "bridge switch to hev: $reason", "serviceGen" to gen.toString()),
            )
            runCatching { Zeptun.nativeStop() }
            LivingLog.log(
                "TUN", "zeptun stopped",
                mapOf("reason" to "bridge switch to hev: $reason", "serviceGen" to gen.toString()),
            )
            if (!isCurrent(gen) || descriptor !== tun) return
            if (HevBridge.start(this, tun.fd, CoreManager.SOCKS_PORT, TUN_MTU, TUN_ADDRESS, TUN_IPV6, "bridge switch to hev: $reason")) {
                if (!publishBridgeMode(gen, tun, hev = true)) {
                    runCatching { HevBridge.stop("hev started for stale session at bridge switch") }
                    return
                }
                LivingLog.log("TUN", "hev bridge up", mapOf("reason" to reason))
            } else {
                LivingLog.log("TUN", "hev also failed to start, failing closed")
                if (markFailedIfCurrent(gen, "Bridge failed")) {
                    stopAll(gen, preserveFailure = true)
                }
            }
        }
    }

    /**
     * Watcher dead-bridge signal: a dead Zeptun engages the Hev
     * fallback; a dead Hev is the fallback already spent, so the
     * session fails closed. Generation-checked before and at the
     * failure marking, so an old signal cannot fail a new session.
     */
    private fun onBridgeDead(gen: Int) {
        if (!isCurrent(gen)) return
        if (bridgeIsHev) {
            LivingLog.log("TUN", "hev bridge dead, failing closed")
            if (markFailedIfCurrent(gen, "Bridge failed")) {
                stopAll(gen, preserveFailure = true)
            }
        } else {
            switchToHev(gen, "zeptun bridge dead")
        }
    }

    /**
     * Raises the TUN and its bridge for session [gen], generation
     * checked before the Builder is established, after establish,
     * and after the bridge starts. The descriptor is published
     * only under the lifecycle lock and only while [gen] still
     * owns the service, so a TUN is never raised after stop or
     * destroy, and a descriptor established for a dead session is
     * closed here instead of leaking into the next one.
     */
    private fun raiseTun(gen: Int): TunResult {
        if (!isCurrent(gen)) return TunResult.Stale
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
        if (splitTunneling == null) {
            // Fail-safe split tunneling: general mode with no
            // usable allowed app must never collapse to all apps.
            return TunResult.Failed("Split tunneling apps missing")
        }
        if (!isCurrent(gen)) return TunResult.Stale
        val tun = builder.establish()
        if (tun == null) {
            LivingLog.log("TUN", "establish returned null")
            return if (isCurrent(gen)) TunResult.Failed("Tunnel failed") else TunResult.Stale
        }
        // Publish atomically with the generation check. If a stop
        // claimed the session during establish, this descriptor
        // is ours alone to close; the new session's descriptor,
        // if any, is a different object and stays untouched.
        val published = synchronized(lifecycleLock) {
            if (isCurrent(gen) && descriptor == null) {
                descriptor = tun
                true
            } else {
                false
            }
        }
        if (!published) {
            runCatching { tun.close() }
            LivingLog.log("TUN", "tun established for a stale session, closed")
            return TunResult.Stale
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
        // Bridge start under bridgeLock, generation and
        // descriptor identity judged inside: a stop claimed
        // before this point stands the start down before any
        // native call on the fd; a stop claimed during the
        // native start waits on bridgeLock in teardown, then
        // stops this bridge and closes this descriptor, and
        // no newer bridge can start in between.
        synchronized(bridgeLock) {
            if (!isCurrent(gen) || descriptor !== tun) return TunResult.Stale
            LivingLog.log(
                "TUN", "zeptun start requested",
                mapOf(
                    "reason" to "tun raise", "serviceGen" to gen.toString(),
                    "callerFn" to LivingLog.callerName(1),
                    "mtu" to TUN_MTU.toString(),
                ),
            )
            val rc = Zeptun.nativeStart(this, tun.fd, toml)
            LivingLog.log(
                "TUN", "zeptun start returned",
                mapOf(
                    "reason" to "tun raise", "serviceGen" to gen.toString(),
                    "rc" to rc.toString(),
                ),
            )
            if (rc != 0) {
                LivingLog.log("TUN", "zeptun refused to start, falling back to hev", mapOf("rc" to rc.toString()))
                if (!isCurrent(gen) || descriptor !== tun) return TunResult.Stale
                if (HevBridge.start(this, tun.fd, CoreManager.SOCKS_PORT, TUN_MTU, TUN_ADDRESS, TUN_IPV6, "zeptun refused at tun raise, hev fallback")) {
                    if (!publishBridgeMode(gen, tun, hev = true)) {
                        runCatching { HevBridge.stop("hev started for stale session at tun raise") }
                        return TunResult.Stale
                    }
                    return TunResult.Up
                }
                LivingLog.log("TUN", "hev also refused to start")
                return if (isCurrent(gen)) TunResult.Failed("Bridge failed") else TunResult.Stale
            }
            if (!publishBridgeMode(gen, tun, hev = false)) {
                // Started for a stale session: stop it here,
                // under bridgeLock, where no newer bridge can
                // have started yet.
                LivingLog.log(
                    "TUN", "zeptun stop requested",
                    mapOf("reason" to "bridge started for a stale session", "serviceGen" to gen.toString()),
                )
                runCatching { Zeptun.nativeStop() }
                LivingLog.log("TUN", "bridge started for a stale session, stopped")
                return TunResult.Stale
            }
        }
        LivingLog.log(
            "TUN",
            "zeptun started",
            mapOf("version" to runCatching { Zeptun.nativeVersion() }.getOrDefault("?")),
        )
        return TunResult.Up
    }

    /**
     * PattNG's per-app rules (CoreVpnService.configurePerAppProxy),
     * applied once as the Builder is configured, with one named
     * fail-safe adaptation at the stale-selection seam:
     *
     * - Split tunneling off: only our own package is disallowed,
     *   PattNG's shape (the Aether subprocess shares our UID and
     *   cannot protect its own sockets).
     * - Bypass mode: the selected apps are disallowed alongside
     *   our own package. A selected package that no longer exists
     *   is skipped and counted in the log; if every selection is
     *   stale, the effective state is off and says so, which is
     *   the honest reading of bypassing nothing.
     * - General mode: only the selected apps are allowed, and our
     *   own package is removed from the set first, so it is never
     *   allowed (Android forbids mixing allowed and disallowed
     *   lists on one Builder, so exclusion by removal is how our
     *   package stays out, PattNG's own handling). Where PattNG
     *   lets an empty selection fall back to disallowing only
     *   itself, which tunnels every app, WayOut fails closed:
     *   an empty selection, a selection of only our own package,
     *   or a selection whose every app is stale returns null and
     *   no TUN is established, because zero allowed must never
     *   silently mean all allowed. The refusal is logged and
     *   narrated as the failure reason by the caller.
     *
     * Returns the effective state as applied to the Builder, as a
     * mode ("off", "bypass" or "general") and, for the two active
     * modes, the effective app count actually applied, or null
     * for the general-mode fail-safe refusal.
     */
    private fun configurePerAppProxy(builder: Builder): Pair<String, Int?>? {
        val selected = Engine.perAppSet(this)
        if (!Engine.perAppEnabled(this)) {
            runCatching { builder.addDisallowedApplication(packageName) }
            return "off" to null
        }
        if (Engine.perAppBypass(this)) {
            if (selected.isEmpty()) {
                runCatching { builder.addDisallowedApplication(packageName) }
                return "off" to null
            }
            var applied = 0
            var stale = 0
            for (pkg in selected) {
                try {
                    builder.addDisallowedApplication(pkg)
                    applied++
                } catch (e: PackageManager.NameNotFoundException) {
                    stale++
                    LivingLog.log("TUN", "split tunneling: app not found, skipped", mapOf("package" to pkg))
                }
            }
            runCatching { builder.addDisallowedApplication(packageName) }
            if (stale > 0) {
                LivingLog.log(
                    "TUN", "split tunneling bypass stale selection",
                    mapOf("stale" to stale.toString(), "applied" to applied.toString()),
                )
            }
            return if (applied == 0) "off" to null else "bypass" to applied
        }
        // General mode.
        val allowed = selected - packageName
        if (packageName in selected) {
            LivingLog.log("TUN", "split tunneling: own package removed from allowed set")
        }
        if (allowed.isEmpty()) {
            LivingLog.log(
                "TUN",
                "split tunneling general mode has no allowed apps, refusing to tunnel all apps",
                mapOf("selected" to selected.size.toString()),
            )
            return null
        }
        var applied = 0
        var stale = 0
        for (pkg in allowed) {
            try {
                builder.addAllowedApplication(pkg)
                applied++
            } catch (e: PackageManager.NameNotFoundException) {
                stale++
                LivingLog.log("TUN", "split tunneling: app not found, skipped", mapOf("package" to pkg))
            }
        }
        if (applied == 0) {
            LivingLog.log(
                "TUN",
                "split tunneling general mode selection is all stale, refusing to tunnel all apps",
                mapOf("stale" to stale.toString()),
            )
            return null
        }
        if (stale > 0) {
            LivingLog.log(
                "TUN", "split tunneling general stale selection",
                mapOf("stale" to stale.toString(), "applied" to applied.toString()),
            )
        }
        return "general" to applied
    }

    /**
     * PattNG NetworkMonitor copied: registerDefaultNetworkCallback
     * returns the VPN interface itself once the TUN is up, so the
     * underlying network is requested by capability instead,
     * INTERNET and NOT_RESTRICTED, which needs
     * CHANGE_NETWORK_STATE. The upstream network is tracked:
     * onAvailable names it underlying and, when a different
     * upstream was there before, tells the engine a handover
     * happened; onCapabilitiesChanged refreshes the underlying
     * naming; onLost of the upstream clears the naming and tells
     * the engine the device has no network, so probes and
     * selection wait quietly instead of scanning into a dead
     * network. The upstream is kept across a loss, PattNG's way,
     * so a return on a different network still reads as a
     * handover. Only a non-VPN network may be underlying:
     * pinning underlying networks to our own VPN leaves TUN up
     * and app traffic nowhere, the complete stall. A lost or
     * changed network that is not the upstream, the old network
     * going away after a make-before-break handover, changes
     * nothing.
     */
    private fun registerNetworkCallback(gen: Int) {
        synchronized(lifecycleLock) { if (!isCurrent(gen) || networkCallback != null) return }
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!isCurrent(gen)) return
                val caps = manager.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
                val previous = upstreamNetwork
                upstreamNetwork = network
                runCatching { setUnderlyingNetworks(arrayOf(network)) }
                Engine.onNetworkAvailable(changed = previous != null && previous != network)
                // Captive discernment at the seam: the
                // capability report may land before the
                // network is named upstream, or the caps
                // already carry the portal. Either way the
                // engine hears captive for this upstream
                // before its return debounce can proceed
                // into the portal.
                val captive = caps?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL,
                ) == true || pendingCaptiveNetwork == network
                if (pendingCaptiveNetwork == network) pendingCaptiveNetwork = null
                if (captive) Engine.onCaptivePortal(true)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!isCurrent(gen)) return
                if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
                val captive = networkCapabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL,
                )
                if (upstreamNetwork != null && network != upstreamNetwork) {
                    // Not upstream yet: remember a captive
                    // report for the moment this network
                    // becomes upstream, so a caps-first
                    // handover onto a portal is never read
                    // as real internet. A non-captive report
                    // for another network changes nothing.
                    if (captive) pendingCaptiveNetwork = network
                    return
                }
                upstreamNetwork = network
                runCatching { setUnderlyingNetworks(arrayOf(network)) }
                // Audit H6: captive portal reads as no real internet.
                Engine.onCaptivePortal(captive)
            }

            override fun onLost(network: Network) {
                if (!isCurrent(gen)) return
                if (network != upstreamNetwork) return
                runCatching { setUnderlyingNetworks(null) }
                Engine.onNetworkLost()
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            // Never our own VPN as the upstream (slice 3).
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val registered = runCatching { manager.requestNetwork(request, callback) }.isSuccess
        if (!registered) {
            // Registration retry with polling fallback
            // (slice 2): discernment degrades to a snapshot
            // poll on Mullvad's ping-delay cadence while
            // registration is retried on the ping timeout,
            // never to snapshot-only blindness. The failed
            // callback is not stored, so a retry can claim.
            LivingLog.log("NET", "network callback registration failed, polling discernment with retry")
            startNetworkPolling(gen)
            return
        }
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) {
                runCatching { manager.unregisterNetworkCallback(callback) }
                return
            }
            networkCallback = callback
        }
        networkPollThread?.interrupt()
        networkPollThread = null
    }

    private fun startNetworkPolling(gen: Int) {
        synchronized(lifecycleLock) {
            if (!isCurrent(gen) || networkPollThread?.isAlive == true) return
        }
        val thread = Thread({
            var polls = 0
            while (isCurrent(gen)) {
                try {
                    Thread.sleep(3_000)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!isCurrent(gen)) return@Thread
                Engine.pollNetworkSnapshot(this)
                polls++
                // Retry registration every ping timeout
                // (five polls); success stops this thread
                // from registerNetworkCallback.
                if (polls % 5 == 0) registerNetworkCallback(gen)
            }
        }, "wayout-network-poll")
        thread.isDaemon = true
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return
            networkPollThread = thread
        }
        thread.start()
    }

    /** Audit C5: screen-on / unlock wake recheck. */
    private fun registerWakeReceiver(gen: Int) {
        synchronized(lifecycleLock) { if (!isCurrent(gen) || wakeReceiver != null) return }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (isCurrent(gen)) Engine.onWake()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching { registerReceiver(receiver, filter) }
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) {
                runCatching { unregisterReceiver(receiver) }
                return
            }
            wakeReceiver = receiver
        }
    }

    private fun unregisterWakeReceiver() {
        val receiver = synchronized(lifecycleLock) {
            val captured = wakeReceiver
            wakeReceiver = null
            captured
        } ?: return
        runCatching { unregisterReceiver(receiver) }
    }

    /**
     * Notification stats thread, PattNG's 3 s notification poll
     * cadence copied (audit medium): speeds stay live without
     * depending on phase transitions.
     */
    private fun startStatsThread(gen: Int) {
        if (!isCurrent(gen)) return
        statsThread?.interrupt()
        val thread = Thread({
            var tick = 0
            while (working && gen == serviceGen.get()) {
                try {
                    Thread.sleep(1_000)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!isCurrent(gen)) break
                // One stats sample per second feeds the traffic
                // graph; the notification itself still refreshes
                // on PattNG's 3 s cadence.
                pollSpeeds()
                tick++
                if (tick % 3 == 0) refreshNotification(gen)
            }
        }, "wayout-stats")
        thread.isDaemon = true
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return
            statsThread = thread
        }
        thread.start()
    }

    private fun unregisterNetworkCallback() {
        networkPollThread?.interrupt()
        networkPollThread = null
        pendingCaptiveNetwork = null
        val callback = synchronized(lifecycleLock) {
            val captured = networkCallback
            networkCallback = null
            upstreamNetwork = null
            captured
        } ?: return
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
    /** The last tile state told to SystemUI; phase plus reason, so a new failure reason refreshes it. */
    private var lastTileKey: String? = null

    /**
     * Asks SystemUI to re-read the tile on a phase change, so the tile
     * tracks the engine without polling. Guarded: when the tile is not
     * placed this is a no-op, and any failure is swallowed, the tile
     * must never take the service down.
     */
    private fun refreshTile() {
        val key = Engine.phase.name + "|" + Engine.statusLine + "|" + Engine.exitCountry
        if (key == lastTileKey) return
        lastTileKey = key
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, WayOutTileService::class.java))
        }
    }

    private fun refreshNotification(expectedGen: Int? = null) {
        if (expectedGen != null && !isCurrent(expectedGen)) return
        refreshTile()
        if (!working) return
        synchronized(notifyLock) {
            if (!working || destroyed) return
            if (expectedGen != null && expectedGen != serviceGen.get()) return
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
    private var cachedSpeeds: Pair<String, String>? = null

    private fun pollSpeeds(): Pair<String, String> {
        // Delta correctness (slice 3): the library counters are
        // retrieve-and-reset, so every read consumes them. A
        // state-listener refresh a few milliseconds after the
        // stats poll would consume a near-empty delta and show
        // a spiked or zero rate. Reads therefore happen at
        // most once per PattNG's 3 s notification cadence;
        // between reads the cached line stands, and each rate
        // is its delta over the real span since the previous
        // successful read.
        val now = SystemClock.elapsedRealtime()
        val cached = cachedSpeeds
        if (cached != null && lastStatsAtMs > 0 && now - lastStatsAtMs < 1_000L) {
            return cached
        }
        var downBps = 0L
        var upBps = 0L
        val delta = CoreManager.servingTrafficDelta()
        if (delta == null) {
            if (!statsFailureLogged) {
                statsFailureLogged = true
                LivingLog.log("NET", "traffic stats unavailable, notification speeds show zero")
            }
            // A failed read consumes nothing and does not move
            // the span start: the next successful delta covers
            // the whole span since the last successful read.
            if (cached != null) return cached
        } else {
            val downDelta = delta.first.coerceAtLeast(0)
            val upDelta = delta.second.coerceAtLeast(0)
            sessionDownBytes += downDelta
            sessionUpBytes += upDelta
            if (lastStatsAtMs > 0) {
                val spanMs = (now - lastStatsAtMs).coerceAtLeast(1)
                downBps = downDelta * 1000 / spanMs
                upBps = upDelta * 1000 / spanMs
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
        // Raw totals beside the display strings, so the
        // watcher judges expected traffic from numbers,
        // never by parsing formatted text back.
        Engine.trafficDownTotalBytes = sessionDownBytes
        Engine.trafficUpTotalBytes = sessionUpBytes
        Engine.trafficDownBps = downBps
        Engine.trafficUpBps = upBps
        Engine.trafficSampleSeq++
        val result = speeds to totals
        cachedSpeeds = result
        return result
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

    /**
     * Claims and tears down exactly session [gen]. The claim
     * is atomic under the lifecycle lock and the teardown
     * claim stands until teardown finishes: generation
     * judged, working cleared, generation advanced,
     * descriptor, startId, stats and engine thread captured,
     * all together. A new start cannot claim meanwhile; it
     * is recorded pending and runs after. Teardown therefore
     * works only on what the claim captured and can never
     * shut down a newer engine, bridge, callback or
     * listener. Bridge stop and descriptor close run under
     * bridgeLock, the same lock bridge starts take.
     */
    private fun stopAll(gen: Int, preserveFailure: Boolean = false, stopStartId: Int = 0) {
        val claimedDescriptor: ParcelFileDescriptor?
        val claimedStartId: Int
        val claimedStats: Thread?
        val claimedEngine: Thread?
        val wasWorking: Boolean
        synchronized(lifecycleLock) {
            if (gen != serviceGen.get() || destroyed || teardownPending) {
                LivingLog.log("APP", "stale service stop ignored")
                return
            }
            wasWorking = working
            working = false
            teardownPending = true
            serviceGen.incrementAndGet()
            claimedDescriptor = descriptor
            descriptor = null
            claimedStartId = maxOf(sessionStartId, stopStartId)
            sessionStartId = 0
            claimedStats = statsThread
            statsThread = null
            claimedEngine = engineThread
            if (nextExitAfterTunGen == gen) nextExitAfterTunGen = 0
        }
        try {
            claimedStats?.interrupt()
            // Wake a prepare or bridge proof still running for
            // the claimed session; its stale checks and Engine
            // stale cleanup finish the rest, and a pending
            // start waits for that thread to exit.
            if (claimedEngine != null && claimedEngine !== Thread.currentThread()) {
                claimedEngine.interrupt()
            }
            if (wasWorking) {
                unregisterWakeReceiver()
                unregisterNetworkCallback()
                clearOwnListeners()
                Engine.shutdown(preserveFailure)
            }
            synchronized(bridgeLock) {
                if (wasWorking) {
                    LivingLog.log(
                        "TUN", "bridge stop requested",
                        mapOf(
                            "reason" to "service teardown",
                            "serviceGen" to gen.toString(),
                            "bridge" to if (bridgeIsHev) "hev" else "zeptun",
                            "callerFn" to LivingLog.callerName(1),
                        ),
                    )
                    runCatching { Zeptun.nativeStop() }
                    runCatching { HevBridge.stop("service teardown") }
                    LivingLog.log(
                        "TUN", "bridge stopped",
                        mapOf("reason" to "service teardown", "serviceGen" to gen.toString()),
                    )
                }
                runCatching { claimedDescriptor?.close() }
            }
        } finally {
            synchronized(lifecycleLock) {
                teardownPending = false
                // stopSelf is deferred while a pending start
                // or the old engine thread stands; the pending
                // runner lands it or claims the start.
                deferredStopStartId = maxOf(claimedStartId, teardownStopStartId)
                teardownStopStartId = 0
            }
            runPendingStartIfReady()
        }
    }

    /** Clears the engine listeners only where they are still this session's own. */
    private fun clearOwnListeners() {
        synchronized(lifecycleLock) {
            if (Engine.stateListener === ownStateListener) Engine.stateListener = null
            if (Engine.reloadFailureListener === ownReloadListener) Engine.reloadFailureListener = null
            if (Engine.bridgeFailureListener === ownBridgeListener) Engine.bridgeFailureListener = null
            ownStateListener = null
            ownReloadListener = null
            ownBridgeListener = null
        }
    }

    override fun onRevoke() {
        // Revoke names the live session at delivery, like a
        // stop intent, and cancels a recorded pending start.
        var liveGen = 0
        synchronized(lifecycleLock) {
            pendingStartId = 0
            pendingNextExit = false
            if (working && !teardownPending) liveGen = serviceGen.get()
            if (teardownPending) teardownStopStartId = maxOf(teardownStopStartId, sessionStartId)
        }
        if (liveGen != 0) stopAll(liveGen)
        super.onRevoke()
    }

    override fun onDestroy() {
        // Destroy claims atomically too. A destroy during
        // teardown only marks destroyed and cancels the
        // pending start; the teardown in flight owns the
        // engine and bridges. A destroy after teardown
        // cleans up only what this instance still holds.
        val claimedDescriptor: ParcelFileDescriptor?
        val claimedStats: Thread?
        val claimedEngine: Thread?
        val wasWorking: Boolean
        synchronized(lifecycleLock) {
            if (destroyed) {
                super.onDestroy()
                return
            }
            destroyed = true
            pendingStartId = 0
            pendingNextExit = false
            nextExitAfterTunGen = 0
            if (teardownPending) {
                super.onDestroy()
                return
            }
            wasWorking = working
            working = false
            teardownPending = true
            serviceGen.incrementAndGet()
            claimedDescriptor = descriptor
            descriptor = null
            sessionStartId = 0
            claimedStats = statsThread
            statsThread = null
            claimedEngine = engineThread
        }
        try {
            claimedStats?.interrupt()
            if (claimedEngine != null && claimedEngine !== Thread.currentThread()) {
                claimedEngine.interrupt()
            }
            unregisterWakeReceiver()
            unregisterNetworkCallback()
            if (wasWorking) {
                clearOwnListeners()
                Engine.shutdown(preserveFailure = Engine.phase == Engine.Phase.FAILED)
            }
            synchronized(bridgeLock) {
                if (wasWorking) {
                    LivingLog.log(
                        "TUN", "bridge stop requested",
                        mapOf(
                            "reason" to "service destroy",
                            "bridge" to if (bridgeIsHev) "hev" else "zeptun",
                            "callerFn" to LivingLog.callerName(1),
                        ),
                    )
                    runCatching { Zeptun.nativeStop() }
                    runCatching { HevBridge.stop("service destroy") }
                    LivingLog.log(
                        "TUN", "bridge stopped",
                        mapOf("reason" to "service destroy"),
                    )
                }
                runCatching { claimedDescriptor?.close() }
            }
        } finally {
            synchronized(lifecycleLock) { teardownPending = false }
        }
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
