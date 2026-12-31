// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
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
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.TileService
import app.wayout.engine.AetherSupervisor
import app.wayout.engine.Connections
import app.wayout.engine.CoreManager
import app.wayout.engine.Engine
import app.wayout.engine.GpsSpoof
import app.wayout.engine.HevBridge
import app.wayout.engine.LivingLog
import app.wayout.engine.formatBytes
import app.wayout.engine.formatRate
import app.wayout.engine.ltrIsolate
import app.wayout.proxy.Countries
import dev.zeptun.Zeptun
import hev.htproxy.TProxyService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * The VPN service. Normally the TUN is raised only after the chain is
 * proven, so it never points at a dead SOCKS. With the kill switch on
 * (Windscribe's Auto-Connect blocking, adapted) the TUN and bridge are
 * raised before the search and held through failure instead: traffic
 * dies against the not-yet-listening serving SOCKS rather than leaking
 * direct, and the same TUN carries the chain once it proves. The
 * bridge follows ZedSecure's arrangement
 * exactly: Zeptun first; if it refuses to start, Hev takes the same TUN fd
 * at once; if Zeptun started, its counters are read after 6 seconds and
 * only a "carried nothing" verdict stops it and starts Hev on the same fd
 * and port. The switch is one-way per session. Our own package is excluded
 * from the tunnel (ZedSecure's default), because the Aether subprocess
 * shares our UID and cannot protect its own sockets.
 */
// File map, top to bottom: session fields and locks, start
// command dispatch, session begin and setup, failure hold,
// TUN raise and per-app rules, bridge proof and Zeptun to Hev
// switch, upstream network watching, wake and stats threads,
// notification, stop and teardown, companion actions.
//
// Lifecycle invariant: one generation owns one session.
// Start, stop, retry, next-exit and system always-on all
// enter through onStartCommand; notification and tile stops
// are the same ACTION_STOP the app sends, differing only in
// the logged source. Teardown claims under lifecycleLock,
// works outside it, and a start arriving mid-teardown is
// recorded pending, never run beside the old cores. The TUN
// descriptor is published and closed only by its generation.
// Background threads here serve the live tunnel (upstream
// watch, stats, notification) and stay light: on Iran's
// roads and vendor battery managers, anything heavier
// competes with the traffic it exists to carry.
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
    private var pendingSystemStart = false
    private var pendingStickyRestart = false

    /**
     * This session's snapshot, taken at setup: effective VPN
     * mode (a system always-on start forces VPN even when the
     * saved mode is Proxy only), kill switch, and whether
     * Android started us. Settings apply next connection, so
     * mid-session pref reads never move a standing session.
     * A sticky restart (null intent after the process was
     * killed) is not a system always-on start: it restores
     * the desired mode persisted at the killed session's
     * setup, so a proxy-only session restarts proxy-only
     * instead of being forced into a TUN it never asked for.
     * Always-on standing still forces VPN on every road.
     */
    @Volatile
    private var sessionVpnMode = true
    @Volatile
    private var sessionKillSwitch = false
    @Volatile
    private var sessionSystemStart = false
    @Volatile
    private var sessionStickyRestart = false

    /** Generation standing in the kill-switch blocking hold, 0 when none. */
    @Volatile
    private var blockingGen = 0

    /** Generation whose retry engine thread is claimed, 0 when none. */
    private var retryClaimGen = 0

    /** The blocking hold was entered with a dead bridge; retry restarts it on the same TUN. */
    @Volatile
    private var bridgeDeadHold = false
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
     * the lock and the teardown claim both clear. Every
     * acquisition is bounded: a native start or stop that hangs
     * inside the lock must not hang teardown, a pending start or
     * the fallback switch behind it, so a caller that cannot
     * take the lock in its bound stands down or defers the fd
     * duty to the retained-descriptor finisher instead. The
     * main thread never takes this lock.
     */
    private val bridgeLock = ReentrantLock()

    /**
     * Claim sequence, bumped on every start, pending, stop and
     * destroy claim. A deferred foreground clear captures it at
     * its decision and re-judges it under notifyLock before
     * demoting, so a clear decided for a dead session can never
     * demote the session that claimed after it, without taking
     * the lifecycle lock under the notify lock.
     */
    private val claimSeq = AtomicInteger(0)

    /**
     * Shared deferred-work pool for the service lifetime:
     * upstream promotion debounce, bridge grace verdict, next
     * exit dispatch and coalesced notification refresh. Two
     * threads, so a bridge grace verdict waiting on the bridge
     * lock cannot stall a refresh or a next exit behind it. It
     * replaces a fresh thread per event; idle, it wakes for
     * nothing. Every task re-judges its generation before it
     * acts, and onDestroy shuts it down.
     */
    private val deferred: ScheduledExecutorService =
        Executors.newScheduledThreadPool(2) { runnable ->
            Thread(runnable, "wayout-deferred").apply { isDaemon = true }
        }

    /** Pending upstream promotion, cancelled when superseded. Guarded by networkLock. */
    private var promotionFuture: ScheduledFuture<*>? = null

    /** Coalesces state-listener notification refreshes onto the deferred thread. */
    private val refreshQueued = AtomicBoolean(false)

    /** Refresh sequence: only the latest refresh may post. */
    private val refreshSeq = AtomicInteger(0)

    /** Screen state for the stats cadence; the wake receiver keeps it current. */
    @Volatile
    private var screenInteractive = true

    /** Wakes the stats thread early on screen-on and on teardown. */
    private val statsWakeLock = java.lang.Object()

    /**
     * LAN-sharing wake lock (user report 2026-12-14): the local
     * proxy serves other phones perfectly with the screen on
     * and ceases with it off, because CPU suspend stops Xray
     * forwarding. A partial wake lock is held only while a
     * session stands AND LAN sharing is on: other devices
     * depend on this phone then, screen off is the expected
     * state. Sharing off, no lock ever: a permanent lock for
     * the whole session is not the founded road (PattNG and
     * ZedSecure hold none) and would burn battery against the
     * purpose axiom. Guarded by lifecycleLock; released in
     * teardownClaimed, so stop, failure, revoke and destroy
     * all land it.
     */
    private var lanWakeLock: PowerManager.WakeLock? = null

    /** Screen-off stamps (elapsed, uptime) for the suspend arithmetic on screen-on. */
    @Volatile
    private var screenOffElapsedMs = 0L
    @Volatile
    private var screenOffUptimeMs = 0L

    /** TUN descriptors retained because a bridge stop is unproven; identity set, guarded by itself. */
    private val retainedDescriptors: MutableSet<ParcelFileDescriptor> =
        java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    /** The one Hev stop wrapper in flight, joined instead of stacked. */
    @Volatile
    private var hevStopWorker: Thread? = null

    /** The one Zeptun start worker in flight, remembered so a second never stacks. */
    @Volatile
    private var zeptunStartWorker: Thread? = null

    /** The one Hev start worker in flight, remembered so a second never stacks. */
    @Volatile
    private var hevStartWorker: Thread? = null

    /**
     * Bridge publish sequences, one per bridge. A retained
     * descriptor finisher captures both and only ever stops a
     * bridge whose sequence still matches: a newer publish of
     * that bridge means its start already required the old
     * incarnation down, so the old duty is proven and stopping
     * again would stop the new session's live bridge.
     */
    private val zeptunPublishSeq = AtomicInteger(0)
    private val hevPublishSeq = AtomicInteger(0)

    /** The startId of the live session, for stopSelf(startId): a newer start intent outlives an older stop. */
    @Volatile
    private var sessionStartId = 0

    @Volatile
    private var destroyed = false

    // This session's engine listeners, kept by identity so a
    // teardown clears only its own, never a newer session's.
    private var ownStateListener: (() -> Unit)? = null
    private var ownGpsListener: (() -> Unit)? = null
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

    /**
     * Registration claims, judged under lifecycleLock: the gen that
     * owns an in-flight registration. Registering outside the lock
     * without a claim let two callers both register and the second
     * publish leak the first callback, receiver or thread forever.
     * Only the claim owner registers; it publishes only while its
     * claim stands, otherwise it unregisters what it just made.
     * PattNG's NetworkMonitor registers under its lock; named
     * adaptation: a claim token, so the binder call itself never
     * holds the lifecycle lock against a stop on the main thread.
     */
    private var networkRegisteringGen = 0
    private var wakeRegisteringGen = 0

    @Volatile
    private var networkPollThread: Thread? = null
    private var wakeReceiver: BroadcastReceiver? = null
    @Volatile
    private var statsThread: Thread? = null

    /** Stats claim sequence: only the newest stats thread may sample. */
    private val statsClaimSeq = AtomicInteger(0)

    /**
     * Upstream selection state, all under networkLock. Candidates
     * are every non-VPN internet network the callback has seen,
     * with the capabilities last reported for it. The upstream is
     * sticky: a new network never wins by arriving last, it wins
     * only when the standing upstream is gone or unusable, or the
     * candidate is strictly better (validated and not captive
     * while the upstream is not), and even then only after
     * PattNG's 1 s handover debounce, so a flapping pair cannot
     * re-pin the underlying network back and forth. VALIDATED is
     * a preference, never a requirement: a network whose captive
     * check is filtered may never validate and must still carry
     * the entry, ZedSecure's validated watch read as a ranking.
     */
    private val networkLock = Any()
    private val networkCandidates = LinkedHashMap<Network, NetworkCapabilities?>()
    private var upstreamNetwork: Network? = null
    private var lastUpstreamNetwork: Network? = null
    private var upstreamCaptive = false
    private var promotionToken = 0

    /**
     * Bridge failure latch and grace, service side. The watcher
     * signals once per bridge, but proof and watcher can race and
     * a signal can land inside the new bridge's first seconds,
     * when its counters have not moved yet. One signal per
     * session generation and bridge mode is acted on; a signal
     * inside the 6 s proof window is deferred to the end of the
     * window and re-judged there, never dropped, because the
     * watcher's own latch will not signal twice.
     */
    private var bridgePublishedAtMs = 0L
    private var bridgeFailureLatchedGen = 0
    private var bridgeFailureLatchedHev: Boolean? = null

    /** Tile display key last told to SystemUI; guarded by tileLock. */
    private val tileLock = Any()

    // ---------------------------------------------------------- notification state

    /** Serializes notification refreshes: they arrive from setPhase on engine threads and from the heartbeat. */
    private val notifyLock = Any()

    private var foregroundStarted = false

    /** Last notification posted; ensureForeground re-posts it, PattNG's mBuilder reuse. */
    private var lastNotification: Notification? = null

    /** ZedSecure's dedupe: the last posted display key; a refresh whose key matches posts nothing. */
    private var lastShownKey: String? = null

    /**
     * Serializes every traffic read and total. pollSpeeds is
     * called by the stats thread and by notification refreshes on
     * engine threads; unserialized, two reads split one
     * retrieve-and-reset delta between them, totals lost updates,
     * rates spiked on a near-zero span, and CoreManager's error
     * log trim ran concurrently inside the delta read.
     */
    private val statsLock = Any()

    /** Elapsed-realtime of the last successful stats read; the next delta's span is measured from here. */
    private var lastStatsAtMs = 0L

    /** Elapsed-realtime of the last stats attempt, failed or not; throttles re-reads. */
    private var lastStatsAttemptMs = 0L

    private var sessionDownBytes = 0L

    private var sessionUpBytes = 0L

    private var statsFailureLogged = false

    /**
     * The session generation that owns the stats totals, judged
     * under statsLock. A stale poll whose generation is not the
     * owner consumes no delta and publishes nothing, so it can
     * never steal the next session's retrieve-and-reset counters
     * or resurrect its own totals into it.
     */
    private var statsOwnerGen = 0

    /**
     * The desired mode of the standing session, persisted at
     * setup so a sticky restart after a process kill restores
     * the mode that session actually ran, even when the saved
     * setting was changed mid-session for the next connection.
     * Committed, not applied: the kill this survives can land
     * at any moment after setup. Null when no session has
     * persisted one yet; the saved mode then decides.
     */
    private fun persistedDesiredVpnMode(): Boolean? = runCatching {
        val prefs = getSharedPreferences(SERVICE_PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_DESIRED_VPN_MODE)) {
            prefs.getBoolean(KEY_DESIRED_VPN_MODE, true)
        } else {
            null
        }
    }.getOrNull()

    private fun persistDesiredVpnMode(vpnMode: Boolean) {
        runCatching {
            getSharedPreferences(SERVICE_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_DESIRED_VPN_MODE, vpnMode)
                .commit()
        }
    }

    private fun clearPersistedDesiredVpnMode() {
        // Applied, not committed: this runs on the main thread
        // inside onStartCommand, and a clear lost to a kill
        // during teardown only leaves the stopped session's
        // mode as the sticky fallback, never a wrong TUN.
        runCatching {
            getSharedPreferences(SERVICE_PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_DESIRED_VPN_MODE)
                .apply()
        }
    }

    // ---------------------------------------------------------- start command dispatch
    // Every surface enters here: app, tile, notification,
    // system always-on, sticky restart. Foreground is ensured
    // before any branch returns, then the action claims,
    // records pending, retries the hold, or stops, atomically.
    /**
     * True when this intent's power generation already lost
     * to a newer push with the opposite desired state: the
     * standing intent is the only one that executes, so a
     * delayed start, stop or retry from an earlier push
     * never resurrects or kills against it. Intents with
     * no generation (notification, system, sticky) claim
     * fresh and are never stale.
     */
    private fun stalePowerIntent(intent: Intent?, desired: Boolean): Boolean {
        val gen = intent?.getIntExtra(EXTRA_POWER_GENERATION, 0) ?: 0
        return gen > 0 && gen < Engine.powerIntentGeneration() &&
            Engine.powerDesiredActive != desired
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // PattNG's ensureForeground, copied: every start command
        // enters or re-enters foreground before any branch can
        // return early. A duplicate start, a start recorded
        // pending behind a teardown that may outlast the
        // foreground-service deadline, a stop or next-exit sent
        // by startForegroundService, all owe startForeground
        // promptly; the pending session refreshes the same
        // notification when it finally claims. Without this the
        // pending and duplicate paths returned START_STICKY with
        // no startForeground and the system killed the app with
        // ForegroundServiceDidNotStartInTimeException.
        ensureForeground()
        // Android's always-on start carries the VpnService
        // interface action. A null or actionless intent is a
        // sticky restart after the process was killed, not a
        // system order to raise a TUN: it restores the killed
        // session's persisted desired mode at setup, so a
        // proxy-only session restarts proxy-only. Our own
        // starts always carry ACTION_START. Always-on standing
        // is judged live at setup and forces VPN either way.
        val systemStart = intent?.action == SERVICE_INTERFACE
        val stickyRestart = intent == null || intent.action == null
        if (intent?.action == ACTION_REPOST_NOTIFICATION) {
            // Windscribe's blocking notification reposts itself
            // when dismissed: the hold must stay visible with
            // its Retry and Disconnect roads. A stale repost
            // after stop must not strand the foreground shell
            // ensureForeground just posted, and a live repost
            // records its startId so a later stopSelf names
            // the newest intent, never an older one Android
            // would refuse to stop for.
            var liveGen = 0
            var guardSeq = 0
            synchronized(lifecycleLock) {
                guardSeq = claimSeq.incrementAndGet()
                if (working && !destroyed) {
                    sessionStartId = startId
                    liveGen = serviceGen.get()
                }
            }
            if (liveGen == 0) {
                stopForegroundAndClear(guardSeq)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            synchronized(notifyLock) { lastShownKey = null }
            refreshNotification(liveGen)
            return START_STICKY
        }
        if (intent?.action == ACTION_GPS_RECONCILE) {
            // Settings tick live apply: the staged contract
            // stands, and the tick reconciles GPS against the
            // standing session at once instead of waiting for
            // the next connection. With no session standing
            // this is a shell: restore any leftover, then stop
            // without leaving a foreground zombie.
            var liveGen = 0
            var guardSeq = 0
            synchronized(lifecycleLock) {
                guardSeq = claimSeq.incrementAndGet()
                if (working && !destroyed) {
                    sessionStartId = startId
                    liveGen = serviceGen.get()
                }
            }
            if (liveGen != 0) {
                reconcileGpsAsync(liveGen)
                return START_STICKY
            }
            runCatching {
                deferred.execute {
                    runCatching { GpsSpoof.reconcileNoSession(this) }
                }
            }.onFailure { runCatching { GpsSpoof.reconcileNoSession(this) } }
            stopForegroundAndClear(guardSeq)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RETRY) {
            // Judge the hold before claiming desired power: a
            // stale retry tapped after a stop must not flip
            // the standing intent back to active, and with no
            // session standing it must not strand the
            // foreground shell ensureForeground posted.
            var retryGen = 0
            var live = false
            var guardSeq = 0
            val staleRetry = stalePowerIntent(intent, desired = true)
            synchronized(lifecycleLock) {
                guardSeq = claimSeq.incrementAndGet()
                if (working && !destroyed) {
                    live = true
                    sessionStartId = startId
                    if (!staleRetry &&
                        blockingGen == serviceGen.get() &&
                        retryClaimGen == 0
                    ) {
                        retryClaimGen = serviceGen.get()
                        retryGen = serviceGen.get()
                    }
                }
            }
            if (!live) {
                LivingLog.log("APP", "stale retry with no session, service stopping")
                stopForegroundAndClear(guardSeq)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (retryGen != 0) {
                Engine.claimPowerIntent(
                    true,
                    intent.getIntExtra(EXTRA_POWER_GENERATION, 0).takeIf { it > 0 },
                )
                LivingLog.log("APP", "retry from kill switch blocking hold")
                beginSession(retryGen, retry = true)
            } else {
                LivingLog.log("APP", "retry with no blocking hold, ignored")
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            if (stalePowerIntent(intent, desired = false)) {
                // A newer push already chose active: this
                // delayed stop executes nothing. It records
                // its startId beside the live session, and
                // never cancels a pending start.
                var liveGen = 0
                var guardSeq = 0
                var shell = false
                synchronized(lifecycleLock) {
                    guardSeq = claimSeq.incrementAndGet()
                    when {
                        working && !destroyed -> {
                            sessionStartId = startId
                            liveGen = serviceGen.get()
                        }
                        teardownPending || pendingStartId != 0 -> Unit
                        else -> shell = true
                    }
                }
                LivingLog.log("APP", "stale stop ignored, newer power intent stands")
                if (shell) {
                    stopForegroundAndClear(guardSeq)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (liveGen != 0) refreshNotification(liveGen)
                return START_STICKY
            }
            // Always-on is Android's switch: a stop here would
            // only be restarted by the system, so refuse it
            // plainly and point at VPN settings instead of
            // pretending. Judged live, so turning always-on off
            // in system settings restores the stop at once.
            val alwaysOnNow = runCatching { isAlwaysOn }.getOrDefault(false)
            if (alwaysOnNow && working && !destroyed) {
                // The refused stop never stood: the standing
                // intent stays connected, newest generation.
                // Record its startId all the same: it is the
                // newest intent Android holds, and a later
                // stopSelf naming an older one would not stop
                // the service once always-on turns off.
                synchronized(lifecycleLock) {
                    claimSeq.incrementAndGet()
                    if (working && !destroyed) sessionStartId = startId
                }
                Engine.claimPowerIntent(true)
                Engine.alwaysOnActive = true
                LivingLog.log(
                    "APP",
                    "stop refused, always-on VPN is on, Android would restart WayOut",
                )
                refreshNotification(serviceGen.get())
                return START_STICKY
            }
            if (!alwaysOnNow) Engine.alwaysOnActive = false
            // The session is ending by the user's hand: no
            // sticky restart may resurrect its desired mode.
            clearPersistedDesiredVpnMode()
            Engine.claimPowerIntent(
                false,
                intent.getIntExtra(EXTRA_POWER_GENERATION, 0).takeIf { it > 0 },
            )
            var shell = false
            var liveGen = 0
            var guardSeq = 0
            synchronized(lifecycleLock) {
                guardSeq = claimSeq.incrementAndGet()
                when {
                    teardownPending -> {
                        // Stop during teardown cancels any
                        // recorded pending start; latest intent
                        // wins, and stopSelf names this intent.
                        pendingStartId = 0
                        pendingNextExit = false
                        pendingSystemStart = false
                        pendingStickyRestart = false
                        teardownStopStartId = maxOf(teardownStopStartId, startId)
                    }
                    working -> liveGen = serviceGen.get()
                    else -> {
                        pendingStartId = 0
                        pendingNextExit = false
                        pendingSystemStart = false
                        pendingStickyRestart = false
                        shell = true
                    }
                }
            }
            if (shell) {
                // A stop with no session still reconciles the
                // GPS journal: a leftover applied state is
                // restored, never left for the next connect.
                runCatching { GpsSpoof.reconcileNoSession(this) }
                stopForegroundAndClear(guardSeq)
                stopSelf(startId)
            } else if (liveGen != 0) {
                stopAll(liveGen, stopStartId = startId, initiator = intent.getStringExtra(EXTRA_STOP_SOURCE) ?: "user")
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_NEXT_EXIT) {
            var liveGen = 0
            var pending = false
            var guardSeq = 0
            synchronized(lifecycleLock) {
                guardSeq = claimSeq.incrementAndGet()
                when {
                    working && !destroyed -> {
                        // Next start updates the session startId,
                        // so an older stopSelf cannot kill it.
                        sessionStartId = startId
                        liveGen = serviceGen.get()
                    }
                    pendingStartId != 0 && !destroyed -> {
                        pendingStartId = startId
                        pendingNextExit = true
                        pending = true
                    }
                    else -> Unit
                }
            }
            if (liveGen != 0) {
                // Off the main thread: next exit takes engine
                // locks and logs, and onStartCommand must return
                // inside the foreground deadline. Generation
                // judged at execution, so a queued next exit can
                // never land in the session after a stop and a
                // fresh start.
                runCatching {
                    deferred.execute {
                        if (isCurrent(liveGen) && blockingGen != liveGen) {
                            runCatching { Engine.nextExit() }
                        } else if (blockingGen == liveGen) {
                            LivingLog.log("APP", "next exit ignored in blocking hold, retry first")
                        }
                    }
                }.onFailure {
                    if (isCurrent(liveGen) && blockingGen != liveGen) {
                        runCatching { Engine.nextExit() }
                    }
                }
                return START_STICKY
            }
            if (pending) return START_STICKY
            // Next exit after stop creates no shell service:
            // no session, no foreground, no TUN zombie.
            LivingLog.log("APP", "next exit with no live session, service stopping")
            stopForegroundAndClear(guardSeq)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (stalePowerIntent(intent, desired = true)) {
            // A newer push already chose inactive: this
            // delayed start claims no session and records
            // no pending start behind the teardown.
            var guardSeq = 0
            var shell = false
            synchronized(lifecycleLock) {
                guardSeq = claimSeq.incrementAndGet()
                shell = !working && !teardownPending &&
                    pendingStartId == 0
            }
            LivingLog.log("APP", "stale start ignored, newer power intent stands")
            if (shell) {
                stopForegroundAndClear(guardSeq)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            return START_STICKY
        }
        Engine.claimPowerIntent(
            true,
            intent?.getIntExtra(EXTRA_POWER_GENERATION, 0)?.takeIf { it > 0 },
        )
        // Atomic start claim: working, generation and startId
        // move together. A duplicate start updates startId. A
        // start during teardown, or while the old engine
        // thread still finishes, is recorded and runs after.
        var gen = 0
        var recordedPending = false
        var guardSeq = 0
        var retryGen = 0
        synchronized(lifecycleLock) {
            guardSeq = claimSeq.incrementAndGet()
            when {
                destroyed -> Unit
                working -> {
                    sessionStartId = startId
                    // A start against the blocking hold is the
                    // retry road (main power key, tile): same
                    // session, same TUN, fresh search.
                    if (blockingGen == serviceGen.get() && retryClaimGen == 0) {
                        retryClaimGen = serviceGen.get()
                        retryGen = serviceGen.get()
                    }
                }
                teardownPending || engineThread?.isAlive == true -> {
                    pendingStartId = startId
                    pendingSystemStart = pendingSystemStart || systemStart
                    pendingStickyRestart = pendingStickyRestart || stickyRestart
                    recordedPending = true
                }
                else -> {
                    working = true
                    gen = serviceGen.incrementAndGet()
                    sessionStartId = startId
                    sessionSystemStart = systemStart
                    sessionStickyRestart = stickyRestart
                    blockingGen = 0
                    retryClaimGen = 0
                    bridgeIsHev = false
                    Engine.bridgeIsHev = false
                    deferredStopStartId = 0
                }
            }
        }
        if (recordedPending) LivingLog.log("APP", "start recorded behind teardown")
        if (retryGen != 0) {
            LivingLog.log("APP", "start against blocking hold, retrying")
            beginSession(retryGen, retry = true)
            return START_STICKY
        }
        if (gen == 0) {
            if (destroyed) {
                stopForegroundAndClear(guardSeq)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            // Duplicate or pending: ensureForeground above already
            // satisfied this intent's deadline.
            return START_STICKY
        }
        beginSession(gen)
        return START_STICKY
    }

    // ---------------------------------------------------------- session begin and setup
    // Snapshot first (VPN mode, kill switch, system start),
    // then prepare, TUN and engine in the order the kill
    // switch dictates. Settings changed mid-session apply to
    // the next connection, never move a standing session.
    /**
     * Runs a claimed session. Every shared publish is checked
     * under the lifecycle lock, so a stop claimed during setup
     * stands this begin down without leaking listeners,
     * callbacks or an engine thread into the next session.
     */
    private fun beginSession(gen: Int, retry: Boolean = false) {
        // Early return here is safe only because the caller
        // already ensured foreground for this start intent and a
        // stop or destroy that made the gen stale owns teardown
        // and the deferred stopSelf. It must never strand a
        // claimed session: a claim with no stop behind it is
        // current by construction.
        if (!isCurrent(gen)) {
            LivingLog.log("APP", "begin stood down, session no longer current")
            return
        }
        try {
            beginSessionClaimed(gen, retry)
        } catch (e: Throwable) {
            // Setup failure (notification, registration, thread
            // start) fails the session closed through the normal
            // stop claim instead of crashing onStartCommand with
            // working stuck true and no engine behind it.
            LivingLog.log(
                "APP", "begin session failed, service stopping",
                mapOf("error" to (e.message ?: e.javaClass.simpleName)),
            )
            if (markFailedIfCurrent(gen, "Engine error")) {
                stopAll(gen, preserveFailure = true, initiator = "failure")
            }
        }
    }

    /**
     * Claims the engine thread and starts it; the setup itself
     * runs on that thread, before prepare, in the founded order.
     * Setup takes binder calls and locks (notification channel,
     * stats reset, network and wake registration, first refresh)
     * and beginSession arrives on the main thread from
     * onStartCommand, where waiting on any of them behind a hung
     * poll or registration was an ANR inside the foreground
     * deadline. The main thread now only claims and starts; the
     * caller already ensured foreground for this intent.
     */
    private fun beginSessionClaimed(gen: Int, retry: Boolean = false) {
        val thread = Thread({
            try {
                if (!setupSession(gen, retry)) return@Thread
                if (retry && bridgeDeadHold && !restartBridgeOnHeldTun(gen)) {
                    markFailedIfCurrent(gen, "Bridge failed")
                    failOrHold(gen, bridgeDead = true)
                    return@Thread
                }
                // Kill switch (Windscribe's beginBlocking,
                // adapted): the TUN and bridge stand before the
                // search, so other apps' traffic dies against
                // the serving SOCKS that is not listening yet
                // instead of leaking direct while WayOut
                // searches. Our own package stays disallowed,
                // so the Aether entry, list fetch and witness
                // keep their founded roads. On retry the same
                // TUN already stands and raiseTun returns Up
                // without re-establishing. Without the kill
                // switch the founded order is untouched: TUN
                // only after the chain proves.
                if (sessionVpnMode && sessionKillSwitch) {
                    when (val tun = raiseTun(gen)) {
                        is TunResult.Stale -> {
                            LivingLog.log("APP", "early tun raise stood down, session no longer current")
                            return@Thread
                        }
                        is TunResult.Failed -> {
                            // Descriptor standing means the TUN
                            // captured traffic and only the bridge
                            // failed: hold, retry restarts it.
                            // No descriptor, nothing can be held:
                            // honest failure, service stops.
                            markFailedIfCurrent(gen, tun.reason)
                            failOrHold(gen, bridgeDead = descriptor != null)
                            return@Thread
                        }
                        TunResult.Up -> LivingLog.log(
                            "APP", "kill switch tun standing before search",
                        )
                    }
                }
                val prepared = Engine.prepare(this)
                if (!isCurrent(gen)) {
                    LivingLog.log("APP", "prepare finished after stop, standing down")
                    return@Thread
                }
                if (!prepared) {
                    LivingLog.log("APP", "prepare failed")
                    failOrHold(gen)
                    return@Thread
                }
                // PattNG LauncherManager copy: VPN mode starts the VPN
                // service road, proxy only skips TUN and VPN permission,
                // entry and exit chain serve the LAN SOCKS alone.
                // Under the kill switch the TUN already stands
                // and this returns Up at once.
                if (sessionVpnMode) when (val tun = raiseTun(gen)) {
                    is TunResult.Stale -> {
                        LivingLog.log("APP", "tun raise stood down, session no longer current")
                        return@Thread
                    }
                    is TunResult.Failed -> {
                        markFailedIfCurrent(gen, tun.reason)
                        failOrHold(gen, bridgeDead = descriptor != null)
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
                if (sessionVpnMode) runBridgeProof(gen)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                if (isCurrent(gen)) {
                    LivingLog.log("APP", "engine thread interrupted")
                    failOrHold(gen)
                }
            } catch (e: Throwable) {
                LivingLog.log(
                    "APP",
                    "engine thread error",
                    mapOf("error" to (e.message ?: e.javaClass.simpleName)),
                )
                if (markFailedIfCurrent(gen, "Engine error")) {
                    runCatching { failOrHold(gen) }
                }
            } finally {
                synchronized(lifecycleLock) {
                    if (engineThread === Thread.currentThread()) engineThread = null
                    if (retry && retryClaimGen == gen) retryClaimGen = 0
                }
                runPendingStartIfReady()
            }
        }, "wayout-engine")
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return
            engineThread = thread
            // Started inside the lock: publishing first and
            // starting after let a stop claim see a not yet alive
            // thread, clear the way for a pending start, and the
            // old thread then start beside the new session.
            thread.start()
        }
    }

    /**
     * Failure road, one door for every failure caller
     * (Windscribe's Failed(blocking), adapted): with the kill
     * switch on and the TUN standing, the session enters the
     * blocking hold, cores stopped, TUN and bridge kept,
     * notification offering Retry and Disconnect, traffic held
     * until the user chooses. Every other failure keeps the
     * founded road, stopAll with the failure retained. A
     * revoked TUN can never hold: Android already tore it
     * down, and onRevoke goes straight to stopAll.
     */
    private fun failOrHold(gen: Int, bridgeDead: Boolean = false) {
        val hold = synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return
            if (sessionVpnMode && sessionKillSwitch && descriptor != null) {
                blockingGen = gen
                if (bridgeDead) bridgeDeadHold = true
                true
            } else {
                false
            }
        }
        if (!hold) {
            stopAll(gen, preserveFailure = true, initiator = "failure")
            return
        }
        Engine.enterBlockingHold()
        // The hold clears exit identity and holds traffic:
        // GPS restores the real location with it, named in
        // the Location section, never a point traffic no
        // longer proves.
        reconcileGpsAsync(gen)
        synchronized(notifyLock) { lastShownKey = null }
        refreshNotification(gen)
        refreshTile()
    }

    /**
     * Engine reload failure (handover, entry recovery, stall
     * incident spent): same door as every failure. Under the
     * kill switch the TUN already stands from the connected
     * session, so the hold keeps traffic captured; without
     * it, PattNG's STOP_SERVICE road stands unchanged.
     */
    private fun onReloadFailure(gen: Int) {
        if (!isCurrent(gen)) return
        LivingLog.log("APP", "reload failure, kill switch decides hold or stop")
        failOrHold(gen)
    }

    /**
     * Retry after a bridge-dead hold: both bridges stopped on
     * proof, Hev started on the same TUN fd (the one-way
     * fallback is already spent), latch cleared so a later
     * death can signal again. False leaves the hold standing:
     * the TUN still captures traffic even with no bridge.
     */
    private fun restartBridgeOnHeldTun(gen: Int): Boolean {
        var restarted = false
        val acquired = withBridgeLock(BRIDGE_LOCK_WAIT_MS) {
            if (!isCurrent(gen)) return@withBridgeLock
            val tun = descriptor ?: return@withBridgeLock
            val zeptunDown = stopZeptunBounded("bridge restart on held tun", gen)
            val hevDown = stopHevBounded("bridge restart on held tun")
            if (!zeptunDown || !hevDown) {
                LivingLog.log("TUN", "bridge stop unproven at restart, hold stands")
                return@withBridgeLock
            }
            if (!isCurrent(gen) || descriptor !== tun) return@withBridgeLock
            val started = startHevBounded(tun, "bridge restart on held tun")
            if (started == true && publishBridgeMode(gen, tun, hev = true)) {
                synchronized(lifecycleLock) {
                    bridgeFailureLatchedGen = 0
                    bridgeFailureLatchedHev = null
                    bridgeDeadHold = false
                }
                restarted = true
                LivingLog.log("TUN", "hev bridge restarted on held tun")
            } else {
                LivingLog.log(
                    "TUN", "hev restart failed on held tun, hold stands",
                    mapOf("startInFlight" to (started == null).toString()),
                )
            }
        }
        if (!acquired) LivingLog.log("TUN", "bridge lock busy at restart, hold stands")
        return restarted
    }

    /**
     * Session setup on the engine thread, founded order: channel,
     * display and stats reset, bridge latch reset, listeners,
     * first refresh, network callback, wake receiver, then
     * prepare in the caller. Every publish is generation judged,
     * so a stop claimed during setup stands it down without
     * leaking listeners, callbacks or a stats reset into the
     * next session. False means stood down as stale.
     */
    private fun setupSession(gen: Int, retry: Boolean = false): Boolean {
        L10n.load(this)
        createNotificationChannel()
        // Session snapshot. Always-on and lockdown are
        // Android's switches, readable only here on the
        // running service; publish them for the main screen,
        // tile and notification. A system always-on start, or
        // always-on standing, forces VPN mode for this session
        // even when the saved mode is Proxy only: Android
        // started a VPN service and lockdown would otherwise
        // block the whole phone behind a proxy-only session
        // with no TUN. A sticky restart forces nothing: it
        // restores the killed session's persisted desired
        // mode, falling back to the saved mode, so proxy-only
        // restarts proxy-only. The effective mode is persisted
        // here, before prepare, so a kill at any later point
        // restarts this same session shape.
        val alwaysOn = runCatching { isAlwaysOn }.getOrDefault(false)
        val lockdown = runCatching { isLockdownEnabled }.getOrDefault(false)
        val savedVpnMode = Engine.isVpnMode(this)
        val desiredVpnMode = if (sessionStickyRestart) {
            persistedDesiredVpnMode() ?: savedVpnMode
        } else {
            savedVpnMode
        }
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return false
            Engine.alwaysOnActive = alwaysOn
            Engine.lockdownActive = lockdown
            if (retry) {
                // A retry is the same session on the same TUN:
                // it keeps the mode and kill switch snapshot
                // the hold was entered with. Settings changed
                // during the hold apply to the next connection,
                // never reshape the held session under its TUN.
                blockingGen = 0
                Engine.clearBlockingHold()
            } else {
                sessionVpnMode = desiredVpnMode || sessionSystemStart || alwaysOn
                sessionKillSwitch = sessionVpnMode && Engine.killSwitch(this)
            }
        }
        persistDesiredVpnMode(sessionVpnMode)
        LivingLog.log(
            "APP", "session snapshot",
            mapOf(
                "vpnMode" to sessionVpnMode.toString(),
                "savedVpnMode" to savedVpnMode.toString(),
                "desiredVpnMode" to desiredVpnMode.toString(),
                "killSwitch" to sessionKillSwitch.toString(),
                "systemStart" to sessionSystemStart.toString(),
                "stickyRestart" to sessionStickyRestart.toString(),
                "alwaysOn" to alwaysOn.toString(),
                "lockdown" to lockdown.toString(),
                "retry" to retry.toString(),
            ),
        )
        screenInteractive = runCatching {
            getSystemService(PowerManager::class.java)?.isInteractive ?: true
        }.getOrDefault(true)
        synchronized(statsLock) {
            // Only the newest generation resets and owns the
            // totals; a stale setup finishing after a stop and a
            // fresh claim must not zero the new session.
            if (gen > statsOwnerGen || (retry && gen == statsOwnerGen)) {
                statsOwnerGen = gen
                cachedSpeeds = null
                lastStatsAtMs = 0L
                lastStatsAttemptMs = 0L
                sessionDownBytes = 0L
                sessionUpBytes = 0L
                statsFailureLogged = false
            }
        }
        synchronized(notifyLock) {
            // foregroundStarted and lastNotification stand: the
            // pending intent already entered foreground, and
            // clearing the flag here would leave a window where
            // the service reads as not foreground. The refresh
            // below re-posts because the display key is cleared,
            // but only while this generation still owns the
            // service, so a stale setup cannot force a re-post
            // over the new session's notification.
            if (isCurrent(gen)) lastShownKey = null
        }
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return false
            if (!retry) {
                bridgeFailureLatchedGen = 0
                bridgeFailureLatchedHev = null
                bridgePublishedAtMs = 0L
            }
        }
        // GPS journal recovery before this session can
        // apply: a leftover from a killed or crashed process
        // is restored first, never adopted. A retry keeps
        // its own session ownership and reconciles below.
        if (!retry) runCatching { GpsSpoof.recoverLeftover(this, gen) }
        val stateListener: () -> Unit = {
            refreshNotificationAsync(gen)
            // Phase is a GPS fact too: CONNECTED with the
            // country still unknown waits, proof landing
            // applies, leaving CONNECTED restores.
            reconcileGpsAsync(gen)
        }
        val gpsListener: () -> Unit = { reconcileGpsAsync(gen) }
        val reloadListener: () -> Unit = { onReloadFailure(gen) }
        val bridgeListener: () -> Unit = { onBridgeDead(gen) }
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return false
            ownStateListener = stateListener
            ownGpsListener = gpsListener
            Engine.exitIdentityListener = gpsListener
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
        reconcileGpsAsync(gen)
        registerNetworkCallback(gen)
        registerWakeReceiver(gen)
        if (isCurrent(gen)) {
            // Power facts first, before any symptom: which layer
            // could pause this session with the screen off is
            // read from these lines, never guessed later.
            LivingLog.log(
                "APP", "power state at session start",
                BatteryReliability.diagnostics(this) + mapOf(
                    "alwaysOn" to runCatching { isAlwaysOn.toString() }
                        .getOrDefault("unknown"),
                    "lockdown" to runCatching { isLockdownEnabled.toString() }
                        .getOrDefault("unknown"),
                    "lanSharing" to Engine.lanSharing(this).toString(),
                    "vpnMode" to Engine.isVpnMode(this).toString(),
                    "effectiveVpnMode" to sessionVpnMode.toString(),
                    "killSwitch" to sessionKillSwitch.toString(),
                    "systemStart" to sessionSystemStart.toString(),
                ),
            )
            BatteryReliability.previousExit(this)?.let { exit ->
                LivingLog.log("APP", "previous process exit", exit)
            }
            acquireLanWakeLock(gen)
        }
        return isCurrent(gen)
    }

    /**
     * GPS reconcile off the caller's thread, generation
     * judged at execution: exit identity fires on engine
     * threads and the settings tick arrives on the main
     * thread, neither waits on binder calls, and a queued
     * reconcile can never land in the session after a stop
     * and a fresh start. GPS failure never fails the
     * session; GpsSpoof names its own standing state.
     */
    private fun reconcileGpsAsync(gen: Int) {
        val queued = runCatching {
            deferred.execute {
                if (isCurrent(gen)) {
                    runCatching {
                        GpsSpoof.reconcile(
                            context = this,
                            sessionStanding = true,
                            connected = Engine.phase == Engine.Phase.CONNECTED,
                            blockingHold = blockingGen == gen,
                            gen = gen,
                        )
                    }
                }
            }
        }.isSuccess
        if (!queued && isCurrent(gen)) {
            runCatching {
                GpsSpoof.reconcile(
                    context = this,
                    sessionStanding = true,
                    connected = Engine.phase == Engine.Phase.CONNECTED,
                    blockingHold = blockingGen == gen,
                    gen = gen,
                )
            }
        }
    }

    /**
     * State-listener refresh, coalesced onto the deferred
     * thread: the listener fires on engine threads and can fire
     * on the main thread, and a refresh polls stats and posts a
     * notification, neither of which the firing thread should
     * wait on. Coalescing is safe because the refresh reads the
     * latest state when it runs.
     */
    private fun refreshNotificationAsync(gen: Int) {
        if (!refreshQueued.compareAndSet(false, true)) return
        val queued = runCatching {
            deferred.execute {
                refreshQueued.set(false)
                runCatching { refreshNotification(gen) }
            }
        }.isSuccess
        if (!queued) {
            refreshQueued.set(false)
            runCatching { refreshNotification(gen) }
        }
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
        var clearForeground = false
        var guardSeq = 0
        synchronized(lifecycleLock) {
            if (working || teardownPending || engineThread?.isAlive == true) return
            // The decision and its claim sequence move together:
            // a start intent claiming after this decision bumps
            // the sequence, and the deferred clear below then
            // stands down instead of demoting that session.
            guardSeq = claimSeq.get()
            if (destroyed) {
                pendingStartId = 0
                pendingNextExit = false
                pendingSystemStart = false
                pendingStickyRestart = false
                deferredStopStartId = 0
                teardownStopStartId = 0
                clearForeground = true
            } else if (pendingStartId != 0) {
                claimSeq.incrementAndGet()
                working = true
                gen = serviceGen.incrementAndGet()
                sessionStartId = pendingStartId
                pendingStartId = 0
                if (pendingNextExit) nextExitAfterTunGen = gen
                pendingNextExit = false
                sessionSystemStart = pendingSystemStart
                pendingSystemStart = false
                sessionStickyRestart = pendingStickyRestart
                pendingStickyRestart = false
                blockingGen = 0
                bridgeDeadHold = false
                retryClaimGen = 0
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
        if (clearForeground) {
            stopForegroundAndClear(guardSeq)
        } else if (gen != 0) {
            LivingLog.log("APP", "pending start running after teardown")
            ensureForeground()
            beginSession(gen)
        } else if (stopId > 0) {
            stopForegroundAndClear(guardSeq)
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
                bridgePublishedAtMs = SystemClock.elapsedRealtime()
                if (hev) hevPublishSeq.incrementAndGet() else zeptunPublishSeq.incrementAndGet()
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
            val stats = runCatching { HevBridge.stats() }.getOrNull()
            LivingLog.log(
                "TUN",
                "hev bridge stats",
                mapOf("stats" to (stats?.joinToString(",") ?: "unreadable")),
            )
            return
        }
        // Baseline first: the verdict judges deltas inside
        // the proof window, so local replies and resets
        // from before serving stood never read as carrying.
        runCatching { Engine.captureZeptunProofBaseline() }
        try {
            Thread.sleep(BRIDGE_GRACE_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        // A stop during the proof window ends the session: the bridge
        // verdict belongs to the session that raised the TUN, and
        // nothing of it may act on a newer session.
        if (!isCurrent(gen) || bridgeIsHev) return
        val carrying = runCatching { Engine.zeptunCarrying() }.getOrDefault(true)
        LivingLog.log(
            "TUN", "carrying verdict",
            mapOf(
                "carrying" to carrying.toString(),
                "stats" to runCatching { Engine.zeptunStatsLine() }.getOrDefault("unreadable"),
            ),
        )
        if (carrying) return
        switchToHev(gen, "zeptun carried nothing")
    }

    /** Takes bridgeLock inside [timeoutMs], runs [block], releases. False when the bound passed. */
    private fun withBridgeLock(timeoutMs: Long, block: () -> Unit): Boolean {
        val acquired = try {
            bridgeLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) return false
        try {
            block()
        } finally {
            bridgeLock.unlock()
        }
        return true
    }

    /**
     * ZedSecure's bounded bridge stop, copied, with the proof
     * read honestly: the native stop runs on a worker joined
     * for STOP_JOIN_MS (1.5 s), never unbounded on the caller,
     * and the join timing out is not proof the bridge is down.
     * True only when the stop worker finished. The Zeptun shim
     * owns the single-flight worker, so stops never stack and a
     * worker that outlived one bound is joined again by the
     * next stop instead of forgotten. A caller interrupt is
     * restored, never swallowed.
     */
    private fun stopZeptunBounded(reason: String, gen: Int): Boolean {
        LivingLog.log(
            "TUN", "zeptun stop requested",
            mapOf("reason" to reason, "serviceGen" to gen.toString()),
        )
        val proven = runCatching { Zeptun.stopBounded(BRIDGE_STOP_JOIN_MS) }.getOrDefault(false)
        LivingLog.log(
            "TUN",
            if (proven) "zeptun stopped" else "zeptun still stopping after the join bound, stop unproven",
            mapOf("reason" to reason, "serviceGen" to gen.toString()),
        )
        return proven
    }

    /** Guards hevStopWorker identity only. */
    private val hevStopStateLock = Any()

    /**
     * Hev's bounded stop with the same proof rule. One wrapper
     * thread owns HevBridge.stop, whose internal join can run
     * 10 s; later stops join that same wrapper instead of
     * stacking another call behind HevBridge's monitor. True
     * only when the wrapper finished and the native side itself
     * reports down: HevBridge.stop returning after its own
     * internal timeout with the native side still up is not
     * proof, and the TUN fd must stay open.
     */
    private fun stopHevBounded(reason: String): Boolean {
        val worker = try {
            synchronized(hevStopStateLock) {
            val existing = hevStopWorker
            if (existing != null && existing.isAlive) {
                existing
            } else {
                Thread({ runCatching { HevBridge.stop(reason) } }, "hev-stop-bound").also {
                    it.isDaemon = true
                    hevStopWorker = it
                    // Claim and start under the lock, and a
                    // start failure clears the claim instead
                    // of escaping as a stop that never ran.
                    try {
                        it.start()
                    } catch (e: Throwable) {
                        if (hevStopWorker === it) hevStopWorker = null
                        throw e
                    }
                }
            }
            }
        } catch (e: Throwable) {
            LivingLog.log("TUN", "hev stop worker could not start, stop unproven")
            return false
        }
        val finished = joinBounded(worker, BRIDGE_STOP_JOIN_MS)
        if (finished) {
            synchronized(hevStopStateLock) {
                if (hevStopWorker === worker) hevStopWorker = null
            }
        }
        val proven = finished && !TProxyService.isRunningSafe()
        if (!proven) {
            LivingLog.log(
                "TUN", "hev stop unproven after the join bound",
                mapOf(
                    "reason" to reason,
                    "wrapperFinished" to finished.toString(),
                    "nativeRunning" to TProxyService.isRunningSafe().toString(),
                ),
            )
        }
        return proven
    }

    /**
     * Zeptun start on a remembered worker, joined bounded. The
     * native start itself has no bound, and it runs under
     * bridgeLock, so an unbounded call could hold the lock, the
     * teardown and the pending start behind a hung native side.
     * Null means the start is still in flight: its outcome is
     * unproven, another bridge must not start on the same fd,
     * and the caller fails closed into teardown, whose stop
     * queues behind the start in the shim and whose finisher
     * keeps the fd open until that stop proves down.
     */
    /** Guards the bridge start worker claims. */
    private val bridgeStartStateLock = Any()

    private fun startZeptunBounded(tun: ParcelFileDescriptor, toml: String): Int? {
        var rc = Int.MIN_VALUE
        // Claim and start atomically: check-then-assign let
        // two callers both read no live worker and stack two
        // native starts, and a claimed unstarted worker reads
        // isAlive false to the next claim.
        val worker = try {
            synchronized(bridgeStartStateLock) {
            if (zeptunStartWorker?.isAlive == true) return null
            Thread({
                rc = Zeptun.startSafe(this, tun.fd, toml) { protocol, source, sourcePort, destination, destinationPort ->
                    Connections.onFlow(protocol, source, sourcePort, destination, destinationPort)
                }
            }, "zeptun-start").also {
                it.isDaemon = true
                zeptunStartWorker = it
                try {
                    it.start()
                } catch (e: Throwable) {
                    if (zeptunStartWorker === it) zeptunStartWorker = null
                    throw e
                }
            }
            }
        } catch (e: Throwable) {
            LivingLog.log("TUN", "zeptun start worker could not start")
            return -1
        }
        if (!joinBounded(worker, BRIDGE_START_JOIN_MS)) return null
        return rc
    }

    /**
     * Hev start with the same bound and proof rule. The bound
     * covers HevBridge's own 10 s join of a previous stop.
     * Null means still in flight and unproven, as above.
     */
    private fun startHevBounded(tun: ParcelFileDescriptor, reason: String): Boolean? {
        var started = false
        val worker = try {
            synchronized(bridgeStartStateLock) {
                if (hevStartWorker?.isAlive == true) return null
                Thread({
                    started = runCatching {
                        HevBridge.start(this, tun.fd, Connections.bridgePort(), TUN_MTU, TUN_ADDRESS, TUN_IPV6, reason)
                    }.getOrDefault(false)
                }, "hev-start").also {
                    it.isDaemon = true
                    hevStartWorker = it
                    try {
                        it.start()
                    } catch (e: Throwable) {
                        if (hevStartWorker === it) hevStartWorker = null
                        throw e
                    }
                }
            }
        } catch (e: Throwable) {
            LivingLog.log("TUN", "hev start worker could not start")
            return false
        }
        if (!joinBounded(worker, HEV_START_JOIN_MS)) return null
        return started
    }

    /**
     * Keeps a TUN descriptor open until both bridges prove
     * down, then closes it. Closing on a bounded-stop timeout
     * freed the fd number for reuse while the old bridge could
     * still read and write it, so the next TUN, socket or file
     * to take the number inherited the old bridge's traffic.
     * The finisher retries the single-flight stops with backoff
     * under bridgeLock and closes only on proof; a native stop
     * that never returns keeps its fd for the process life,
     * logged, which is the safe side of the trade. One finisher
     * per descriptor, identity judged. The finisher only stops
     * a bridge incarnation it owns, judged by publish sequence
     * inside bridgeLock: a newer session may already serve on
     * the other bridge, or on this one after the old stop
     * proved down, and retrying a stop blindly would kill its
     * live bridge.
     */
    private fun retainDescriptor(tun: ParcelFileDescriptor, gen: Int, reason: String) {
        synchronized(retainedDescriptors) {
            if (!retainedDescriptors.add(tun)) return
        }
        val capturedZeptunSeq = zeptunPublishSeq.get()
        val capturedHevSeq = hevPublishSeq.get()
        LivingLog.log(
            "TUN", "tun descriptor retained until bridge stop proves down",
            mapOf("reason" to reason, "serviceGen" to gen.toString()),
        )
        val finisher = Thread({
            var backoffMs = BRIDGE_STOP_JOIN_MS
            while (true) {
                var closed = false
                val acquired = withBridgeLock(BRIDGE_STOP_JOIN_MS) {
                    val zeptunDown = if (zeptunPublishSeq.get() != capturedZeptunSeq) {
                        true
                    } else {
                        stopZeptunBounded("retained descriptor finisher: $reason", gen)
                    }
                    val hevDown = if (hevPublishSeq.get() != capturedHevSeq) {
                        true
                    } else {
                        stopHevBounded("retained descriptor finisher: $reason")
                    }
                    if (zeptunDown && hevDown) {
                        runCatching { tun.close() }.onFailure {
                            LivingLog.log(
                                "TUN", "retained tun close failed",
                                mapOf("error" to (it.message ?: it.javaClass.simpleName)),
                            )
                        }
                        closed = true
                    }
                }
                if (acquired && closed) {
                    synchronized(retainedDescriptors) { retainedDescriptors.remove(tun) }
                    LivingLog.log(
                        "TUN", "retained tun descriptor closed on bridge stop proof",
                        mapOf("reason" to reason, "serviceGen" to gen.toString()),
                    )
                    return@Thread
                }
                try {
                    Thread.sleep(backoffMs)
                } catch (e: InterruptedException) {
                    // The finisher owns the fd duty; an interrupt
                    // must not abandon it. The flag is cleared by
                    // the throw and deliberately not restored, or
                    // every later sleep would throw at once.
                }
                backoffMs = (backoffMs * 2).coerceAtMost(RETAINED_RETRY_CAP_MS)
            }
        }, "wayout-tun-finisher")
        finisher.isDaemon = true
        finisher.start()
    }

    /** Joins to a deadline; an interrupt shortens nothing and is restored. */
    private fun joinBounded(thread: Thread, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var interrupted = false
        while (thread.isAlive) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            try {
                thread.join(remaining)
            } catch (e: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return !thread.isAlive
    }

    /**
     * The one-way Zeptun to Hev switch on the same TUN fd and
     * port, ZedSecure's arrangement. Used by the 6 second
     * carrying proof and by the watcher's dead-bridge signal.
     * Generation and descriptor identity are checked before the
     * switch and again after Hev starts: if the session was
     * claimed by a stop meanwhile, the Hev just started for the
     * old descriptor is stopped again and nothing is marked.
     * Hev starts only on Zeptun stop proof: a bounded stop that
     * timed out leaves Zeptun possibly reading the fd, and two
     * bridges on one TUN fd split the traffic between them, so
     * unproven fails closed instead. Hev failing too fails
     * closed: engine shutdown and service stop, never a TUN
     * pointing at no bridge.
     */
    private fun switchToHev(gen: Int, reason: String, attempt: Int = 0) {
        // Whole switch under bridgeLock, bounded: teardown
        // bridge stop and descriptor close take the same lock,
        // so Hev never starts on a closed fd and stale cleanup
        // here cannot stop a newer bridge. A lock that cannot
        // be taken in the bound retries a bounded number of
        // times on the deferred thread, re-judging generation
        // each time, then fails closed rather than waiting
        // unbounded or dropping the verdict.
        val acquired = withBridgeLock(BRIDGE_LOCK_WAIT_MS) {
            if (!isCurrent(gen) || bridgeIsHev) return@withBridgeLock
            val tun = descriptor ?: return@withBridgeLock
            LivingLog.log(
                "TUN", "switching to hev",
                mapOf(
                    "reason" to reason, "serviceGen" to gen.toString(),
                    "callerFn" to LivingLog.callerName(1),
                ),
            )
            if (!stopZeptunBounded("bridge switch to hev: $reason", gen)) {
                LivingLog.log("TUN", "zeptun stop unproven at bridge switch, failing closed")
                if (markFailedIfCurrent(gen, "Bridge failed")) {
                    failOrHold(gen, bridgeDead = true)
                }
                return@withBridgeLock
            }
            if (!isCurrent(gen) || descriptor !== tun) return@withBridgeLock
            val hevStarted = startHevBounded(tun, "bridge switch to hev: $reason")
            if (hevStarted == true) {
                if (!publishBridgeMode(gen, tun, hev = true)) {
                    stopHevBounded("hev started for stale session at bridge switch")
                    return@withBridgeLock
                }
                LivingLog.log("TUN", "hev bridge up", mapOf("reason" to reason))
            } else {
                LivingLog.log(
                    "TUN", "hev also failed to start, failing closed",
                    mapOf("startInFlight" to (hevStarted == null).toString()),
                )
                if (markFailedIfCurrent(gen, "Bridge failed")) {
                    failOrHold(gen, bridgeDead = true)
                }
            }
        }
        if (!acquired && isCurrent(gen) && !bridgeIsHev) {
            if (attempt < BRIDGE_SWITCH_ATTEMPTS) {
                LivingLog.log(
                    "TUN", "bridge lock busy at switch, retrying bounded",
                    mapOf("attempt" to attempt.toString(), "reason" to reason),
                )
                runCatching {
                    deferred.schedule(
                        { runCatching { switchToHev(gen, reason, attempt + 1) } },
                        BRIDGE_STOP_JOIN_MS, TimeUnit.MILLISECONDS,
                    )
                }.onFailure {
                    if (markFailedIfCurrent(gen, "Bridge failed")) {
                        failOrHold(gen, bridgeDead = true)
                    }
                }
            } else {
                LivingLog.log("TUN", "bridge lock never freed at switch, failing closed")
                if (markFailedIfCurrent(gen, "Bridge failed")) {
                    failOrHold(gen, bridgeDead = true)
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
        val hev = bridgeIsHev
        val deferMs = synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return
            if (bridgePublishedAtMs == 0L || descriptor == null) {
                // No bridge stands yet: nothing to switch or fail,
                // and the latch must not be spent on a signal that
                // arrived before the bridge it names existed.
                LivingLog.log("TUN", "bridge failure signal before bridge publish ignored")
                return
            }
            if (bridgeFailureLatchedGen == gen && bridgeFailureLatchedHev == hev) {
                LivingLog.log("TUN", "duplicate bridge failure signal ignored")
                return
            }
            bridgeFailureLatchedGen = gen
            bridgeFailureLatchedHev = hev
            val ageMs = SystemClock.elapsedRealtime() - bridgePublishedAtMs
            if (bridgePublishedAtMs > 0 && ageMs < BRIDGE_GRACE_MS) {
                BRIDGE_GRACE_MS - ageMs
            } else {
                0L
            }
        }
        if (deferMs > 0) {
            // Inside the proof window the counters may simply not
            // have moved yet. Defer and re-judge at the window's
            // end; dropping the signal would lose it, the watcher
            // latch does not signal twice for one bridge.
            LivingLog.log(
                "TUN", "bridge failure inside grace window, deferring verdict",
                mapOf("bridge" to if (hev) "hev" else "zeptun", "deferMs" to deferMs.toString()),
            )
            val scheduled = runCatching {
                deferred.schedule(
                    {
                        if (isCurrent(gen) && bridgeIsHev == hev) {
                            runCatching { actOnBridgeDead(gen, hev, rejudgeGrace = true) }
                        }
                    },
                    deferMs, TimeUnit.MILLISECONDS,
                )
            }.isSuccess
            if (!scheduled && isCurrent(gen) && bridgeIsHev == hev) {
                actOnBridgeDead(gen, hev, rejudgeGrace = true)
            }
            return
        }
        actOnBridgeDead(gen, hev, rejudgeGrace = false)
    }

    /** Clears the failure latch for exactly the bridge it names, so a recovered bridge can signal again. */
    private fun clearBridgeFailureLatch(gen: Int, hev: Boolean) {
        synchronized(lifecycleLock) {
            if (bridgeFailureLatchedGen == gen && bridgeFailureLatchedHev == hev) {
                bridgeFailureLatchedGen = 0
                bridgeFailureLatchedHev = null
            }
        }
    }

    private fun actOnBridgeDead(gen: Int, hev: Boolean, rejudgeGrace: Boolean) {
        if (!isCurrent(gen) || bridgeIsHev != hev) return
        if (hev) {
            // Re-judge at action time: a Hev that reports running
            // again was a transient read, not a dead bridge. The
            // native side's own verdict counts beside HevBridge's
            // flag, which a partial start can leave stale.
            if (runCatching { HevBridge.isRunning() }.getOrDefault(false) ||
                TProxyService.isRunningSafe()
            ) {
                LivingLog.log("TUN", "hev bridge running again, failure signal stood down")
                clearBridgeFailureLatch(gen, hev = true)
                return
            }
            LivingLog.log("TUN", "hev bridge dead, failing closed")
            if (markFailedIfCurrent(gen, "Bridge failed")) {
                failOrHold(gen, bridgeDead = true)
            }
        } else {
            if (rejudgeGrace) {
                // The signal landed inside the proof window,
                // when the counters may not have moved yet. At
                // the window's end the founded carrying check
                // is the verdict: carrying stands the signal
                // down and clears the latch, so a later real
                // death can signal again instead of meeting a
                // latch spent on a transient. Outside the
                // window the watcher's own stall verdict stands
                // and cumulative counters must not overrule it.
                val carrying = runCatching { Engine.zeptunCarrying() }.getOrDefault(true)
                if (carrying) {
                    LivingLog.log("TUN", "zeptun carrying at grace verdict, failure signal stood down")
                    clearBridgeFailureLatch(gen, hev = false)
                    return
                }
            }
            switchToHev(gen, "zeptun bridge dead")
        }
    }

    // ---------------------------------------------------------- TUN raise and bridge
    // Builder routes, DNS, per-app rules and our own package
    // exclusion land before establish; the descriptor then
    // publishes under the generation check. Zeptun first, Hev
    // on the same fd if Zeptun refuses or carries nothing:
    // one-way per session, never a bridge flap loop.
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
        // Kill switch retry and the post-prepare raise meet
        // the TUN already standing: same descriptor, same
        // bridge, no re-establish, no traffic gap.
        if (descriptor != null) {
            LivingLog.log("TUN", "tun already standing, raise is a no-op")
            return TunResult.Up
        }
        // Kill switch captures everything: Bypass LAN routes
        // would let private traffic leave direct while the
        // chain is down, so full routes stand while it is on.
        // Split-tunneling bypass apps stay the one explicit
        // exception, named in settings copy.
        val bypassLan = Engine.bypassLan(this) && !sessionKillSwitch
        if (sessionKillSwitch && Engine.bypassLan(this)) {
            LivingLog.log("TUN", "bypass lan overridden by kill switch, full routes")
        }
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
            .addDnsServer(TUN_DNS)
            // Private IPv6 DNS beside the IPv4 one, same
            // shape: a system query over IPv6 meets the
            // port-53 hijack in the core instead of
            // leaving beside the tunnel, and no known
            // provider address stands for Chrome or
            // Android to auto-upgrade.
            .addDnsServer(TUN_DNS6)
        // The advertised DNS address is private, inside the
        // TUN subnet, so bypass-LAN public routes would
        // leave it outside: its /32 always rides the TUN,
        // where the port-53 hijack answers it in the core.
        // A known provider address here (1.1.1.1 before)
        // invited Chrome and Android to auto-upgrade the
        // system resolver to that provider's encrypted DNS
        // beside the core road (leak test
        // 2026-12-25); WhiteDNS advertises 198.18.0.2 in
        // its fake-ip range for the same reason.
        builder.addRoute(TUN_DNS, 32)
        builder.addRoute(TUN_DNS6, 128)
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
            // Discovery apps (Quick Share, LocalSend) bind their
            // sockets to the Wi-Fi network for mDNS/multicast;
            // without allowBypass Android refuses that binding
            // while a VPN stands, so the phone is never
            // discoverable even though LAN routes stay outside
            // the TUN. Bettbox's allowBypass road, tied to the
            // same bypass-LAN setting: kill switch already
            // turned bypassLan off above, so no bypass is
            // allowed while it stands.
            builder.allowBypass()
        } else {
            builder.addRoute("0.0.0.0", 0)
            builder.addRoute("::", 0)
        }
        LivingLog.log("TUN", "bypass lan state", mapOf("enabled" to bypassLan.toString()))
        // Connections attribution roads (user order
        // 2026-12-24): this service is the only caller
        // getConnectionOwnerUid accepts, so it injects the
        // resolver; Zeptun's flow callback installs before
        // its start, Hev's flowCheck assigns in HevBridge.
        // Failure anywhere is Unknown rows, never a tunnel
        // failure. Nothing here logs a destination or app.
        Connections.uidResolver = { protocol, src, srcPort, dst, dstPort ->
            runCatching {
                getSystemService(ConnectivityManager::class.java)
                    ?.getConnectionOwnerUid(
                        protocol,
                        java.net.InetSocketAddress(src, srcPort),
                        java.net.InetSocketAddress(dst, dstPort),
                    ) ?: -1
            }.getOrDefault(-1)
        }
        Connections.packageResolver = { uid ->
            runCatching {
                packageManager.getPackagesForUid(uid)?.firstOrNull()
            }.getOrNull()
        }
        Connections.beginSession(bypassLan)
        val splitTunneling = configurePerAppProxy(builder)
        if (splitTunneling == null) {
            // Fail-safe split tunneling: general mode with no
            // usable allowed app must never collapse to all apps.
            return TunResult.Failed("Split tunneling apps missing")
        }
        if (!isCurrent(gen)) return TunResult.Stale
        val tun = builder.establish()
        if (tun == null) {
            LivingLog.log(
                "INCIDENT", "verdict",
                mapOf(
                    "layer" to "tun", "verdict" to "establish-null",
                    "dns" to TUN_DNS, "tun" to "false",
                ),
            )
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
        Engine.tunSplitMode = splitTunneling.first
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
            appendLine("server = \"127.0.0.1:${Connections.bridgePort()}\"")
            appendLine("udp = true")
            appendLine("udp_mode = \"udp\"")
            appendLine("pipeline = true")
            appendLine()
            appendLine("[route]")
            appendLine("auto_route = false")
        }
        // Bridge start under bridgeLock, bounded, generation
        // and descriptor identity judged inside: a stop claimed
        // before this point stands the start down before any
        // native call on the fd; a stop claimed during the
        // native start defers its bridge duty to the retained
        // finisher, which stops this bridge and closes this
        // descriptor only on stop proof, and no newer bridge
        // can start on this fd in between.
        var result: TunResult = TunResult.Stale
        var zeptunUp = false
        val acquired = withBridgeLock(BRIDGE_LOCK_WAIT_MS) {
            if (!isCurrent(gen) || descriptor !== tun) return@withBridgeLock
            LivingLog.log(
                "TUN", "zeptun start requested",
                mapOf(
                    "reason" to "tun raise", "serviceGen" to gen.toString(),
                    "callerFn" to LivingLog.callerName(1),
                    "mtu" to TUN_MTU.toString(),
                ),
            )
            // A previous Zeptun stop still running natively owns
            // the singleton: join it bounded through the shim's
            // single-flight worker, and if it will not finish,
            // skip Zeptun entirely and let Hev carry this TUN
            // instead of starting beside the stop. The old
            // descriptor stays open under its finisher until
            // that stop proves down, so this TUN's fd number
            // cannot be the one the old bridge still holds.
            val skippedForPreviousStop = Zeptun.isStopInFlight() &&
                !Zeptun.stopBounded(BRIDGE_STOP_JOIN_MS)
            // startSafe catches Throwable, UnsatisfiedLinkError
            // from a missing .so included, and reads it as a
            // refusal: ZedSecure's ZepTunCore.start contract. The
            // raw nativeStart throw used to escape raiseTun, kill
            // the engine thread, and never reach the Hev fallback.
            // The start itself is bounded on a worker; null is
            // still in flight and unproven, never a refusal Hev
            // may fall back from on the same fd.
            val rc: Int? = if (skippedForPreviousStop) {
                LivingLog.log("TUN", "previous zeptun still stopping, skipping to hev")
                -1
            } else {
                startZeptunBounded(tun, toml)
            }
            LivingLog.log(
                "TUN", "zeptun start returned",
                mapOf(
                    "reason" to "tun raise", "serviceGen" to gen.toString(),
                    "rc" to (rc?.toString() ?: "in-flight"),
                ),
            )
            if (rc == null) {
                LivingLog.log("TUN", "zeptun start still in flight after the bound, failing closed")
                result = if (isCurrent(gen)) TunResult.Failed("Bridge failed") else TunResult.Stale
                return@withBridgeLock
            }
            if (rc != 0) {
                LivingLog.log(
                    "TUN", "zeptun refused to start, falling back to hev",
                    mapOf(
                        "rc" to rc.toString(),
                        "loadError" to (Zeptun.loadError ?: ""),
                    ),
                )
                // A refusal can be a partial start. Hev takes
                // this fd only on Zeptun stop proof, except the
                // previous-stop skip, where Zeptun never started
                // on this fd at all. Unproven fails closed into
                // teardown, whose finisher keeps the fd open.
                if (!skippedForPreviousStop &&
                    !stopZeptunBounded("zeptun refused at tun raise, proving down before hev", gen)
                ) {
                    LivingLog.log("TUN", "zeptun stop unproven at tun raise, failing closed")
                    result = if (isCurrent(gen)) TunResult.Failed("Bridge failed") else TunResult.Stale
                    return@withBridgeLock
                }
                if (!isCurrent(gen) || descriptor !== tun) return@withBridgeLock
                val hevStarted = startHevBounded(
                    tun, "zeptun refused at tun raise, hev fallback",
                )
                if (hevStarted == true) {
                    if (!publishBridgeMode(gen, tun, hev = true)) {
                        stopHevBounded("hev started for stale session at tun raise")
                        return@withBridgeLock
                    }
                    result = TunResult.Up
                    return@withBridgeLock
                }
                LivingLog.log(
                    "TUN", "hev also refused to start",
                    mapOf("startInFlight" to (hevStarted == null).toString()),
                )
                result = if (isCurrent(gen)) TunResult.Failed("Bridge failed") else TunResult.Stale
                return@withBridgeLock
            }
            if (!publishBridgeMode(gen, tun, hev = false)) {
                // Started for a stale session: stop it here,
                // under bridgeLock, where no newer bridge can
                // have started yet. If the stop is unproven the
                // teardown finisher owns the descriptor duty.
                stopZeptunBounded("bridge started for a stale session", gen)
                LivingLog.log("TUN", "bridge started for a stale session, stop requested")
                return@withBridgeLock
            }
            zeptunUp = true
            result = TunResult.Up
        }
        if (!acquired) {
            LivingLog.log("TUN", "bridge lock busy at tun raise, failing closed")
            return if (isCurrent(gen)) TunResult.Failed("Bridge failed") else TunResult.Stale
        }
        if (zeptunUp) {
            LivingLog.log(
                "TUN",
                "zeptun started",
                mapOf("version" to Zeptun.versionSafe()),
            )
        }
        return result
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
    /**
     * Our own package out of the TUN, or no TUN: the Aether
     * subprocess shares our UID and cannot protect its own
     * sockets, so an exclusion that fails would loop the
     * entry road into the tunnel it carries. That failure
     * was swallowed and the TUN raised anyway; now it
     * refuses the raise like the general-mode fail-safe.
     */
    private fun excludeOwnPackage(builder: Builder): Boolean =
        try {
            builder.addDisallowedApplication(packageName)
            true
        } catch (e: Exception) {
            LivingLog.log(
                "TUN",
                "split tunneling: own package exclusion failed, refusing tun",
                mapOf("error" to e.javaClass.simpleName),
            )
            false
        }

    private fun configurePerAppProxy(builder: Builder): Pair<String, Int?>? {
        // Gaming never touches this shape (user correction
        // 2026-12-28): the saved split policy applies in
        // gaming exactly as in normal WARP-only.
        val selected = Engine.perAppSet(this)
        if (!Engine.perAppEnabled(this)) {
            return if (excludeOwnPackage(builder)) "off" to null else null
        }
        if (Engine.perAppBypass(this)) {
            if (selected.isEmpty()) {
                return if (excludeOwnPackage(builder)) "off" to null else null
            }
            var applied = 0
            var stale = 0
            for (pkg in selected) {
                if (pkg == packageName) continue
                try {
                    builder.addDisallowedApplication(pkg)
                    applied++
                } catch (e: Exception) {
                    // A stale or unexcludable selected app is
                    // skipped and counted, never an exception
                    // escaping the TUN raise.
                    stale++
                    LivingLog.log("TUN", "split tunneling: app not found, skipped", mapOf("package" to pkg))
                }
            }
            if (!excludeOwnPackage(builder)) return null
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
            } catch (e: Exception) {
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

    // ---------------------------------------------------------- upstream network watching
    // Carrier and Wi-Fi handovers on Iran's networks must move
    // the entry road without dropping the session. Callbacks,
    // polling and wake handling are generation-scoped and
    // unregistered in teardown; the tunnel outranks them.
    /**
     * PattNG NetworkMonitor copied: registerDefaultNetworkCallback
     * returns the VPN interface itself once the TUN is up, so the
     * underlying network is requested by capability instead,
     * INTERNET and NOT_RESTRICTED, which needs
     * CHANGE_NETWORK_STATE. Only a non-VPN network may be
     * underlying: pinning underlying networks to our own VPN
     * leaves TUN up and app traffic nowhere, the complete stall.
     *
     * Named adaptations at the selection seam, where PattNG's
     * requestNetwork last-wins pinning was the defect: candidates
     * are ranked (validated and not captive first, captive last,
     * VALIDATED a preference and never a requirement, since a
     * filtered captive check may never validate), the standing
     * upstream is sticky and is only displaced by a strictly
     * better candidate after PattNG's 1 s handover debounce, and
     * a capabilities report for a non-upstream network updates
     * its ranking without pinning it. Captive is judged for the
     * upstream only and reported on change, so a portal report
     * that lands before promotion is already in the candidate's
     * ranking and is reported the moment it is promoted, never
     * read as real internet. The last upstream is remembered
     * across a loss, PattNG's way, so a return on a different
     * network still reads as a handover.
     *
     * Named adaptation at the registration seam: the callback is
     * registered to observe, not requested. requestNetwork asks
     * the system to satisfy the request and can bring a radio up
     * to do it, a standing battery cost for the whole session,
     * and it reports one best network where the candidate ranking
     * above needs every matching network. registerNetworkCallback
     * with the same request observes all of them and asks for
     * nothing. Teardown unregisters it, and an in-flight
     * registration whose session was claimed unregisters itself,
     * so no callback outlives its session.
     */
    private fun registerNetworkCallback(gen: Int) {
        synchronized(lifecycleLock) {
            if (!isCurrent(gen) || networkCallback != null || networkRegisteringGen != 0) return
            networkRegisteringGen = gen
        }
        val manager = getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            synchronized(lifecycleLock) {
                if (networkRegisteringGen == gen) networkRegisteringGen = 0
            }
            LivingLog.log("NET", "no connectivity manager, polling discernment")
            startNetworkPolling(gen)
            return
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!isCurrent(gen)) return
                val caps = runCatching { manager.getNetworkCapabilities(network) }.getOrNull()
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
                synchronized(networkLock) {
                    if (!networkCandidates.containsKey(network) || caps != null) {
                        networkCandidates[network] = caps
                    }
                }
                runCatching { evaluateUpstream(gen, forcePromotion = false) }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!isCurrent(gen)) return
                if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    synchronized(networkLock) { networkCandidates.remove(network) }
                    runCatching { evaluateUpstream(gen, forcePromotion = false) }
                    return
                }
                synchronized(networkLock) { networkCandidates[network] = networkCapabilities }
                runCatching { evaluateUpstream(gen, forcePromotion = false) }
            }

            override fun onLost(network: Network) {
                if (!isCurrent(gen)) return
                synchronized(networkLock) { networkCandidates.remove(network) }
                runCatching { evaluateUpstream(gen, forcePromotion = false) }
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            // Never our own VPN as the upstream (slice 3).
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val registered = runCatching { manager.registerNetworkCallback(request, callback) }.isSuccess
        if (!registered) {
            synchronized(lifecycleLock) {
                if (networkRegisteringGen == gen) networkRegisteringGen = 0
            }
            // A registration that threw after the system took
            // the callback would leak it standing; unregister
            // is guarded, so attempt it either way.
            runCatching { manager.unregisterNetworkCallback(callback) }
            // Registration retry with polling fallback
            // (slice 2): discernment degrades to a snapshot
            // poll while registration is retried with backoff,
            // never to snapshot-only blindness and never at a
            // fixed cadence for the whole session.
            LivingLog.log("NET", "network callback registration failed, polling discernment with retry")
            startNetworkPolling(gen)
            return
        }
        var pollToStop: Thread? = null
        var selfUnregister = false
        synchronized(lifecycleLock) {
            if (!isCurrent(gen) || networkRegisteringGen != gen) {
                // A stop claimed the session while registering:
                // this callback is ours alone to unregister, it
                // was never published for teardown to find. The
                // binder call runs after the lock, never under
                // it against a stop on the main thread.
                if (networkRegisteringGen == gen) networkRegisteringGen = 0
                selfUnregister = true
            } else {
                networkRegisteringGen = 0
                networkCallback = callback
                pollToStop = networkPollThread
                networkPollThread = null
            }
        }
        if (selfUnregister) {
            runCatching { manager.unregisterNetworkCallback(callback) }
            return
        }
        // Success stops the polling fallback, unless this call
        // is the polling thread's own retry.
        if (pollToStop !== Thread.currentThread()) pollToStop?.interrupt()
    }

    /** Ranking only: validated beats unvalidated, captive is last, unknown caps sit between. */
    private fun networkScore(caps: NetworkCapabilities?): Int = when {
        caps == null -> 1
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> 0
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> 3
        else -> 2
    }

    private fun networkCaptive(caps: NetworkCapabilities?): Boolean =
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true

    /**
     * Judges the candidate table and applies at most one upstream
     * change. Decision and pinning happen under networkLock;
     * Engine calls happen outside it, in the order the engine's
     * captive seam expects: available first, then the captive
     * verdict, so a handover into or out of a portal is pending
     * before the portal state moves.
     */
    private fun evaluateUpstream(gen: Int, forcePromotion: Boolean) {
        var availableChanged: Boolean? = null
        var captiveReport: Boolean? = null
        var lost = false
        var schedulePromotion = false
        synchronized(networkLock) {
            if (!isCurrent(gen)) return
            val usable = networkCandidates.entries.filter { (_, caps) ->
                caps == null || (
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    )
            }
            val current = upstreamNetwork
            val currentEntry = usable.firstOrNull { it.key == current }
            // Best candidate; ties keep the standing upstream,
            // then the earliest seen, never the latest arrival.
            val best = usable.maxWithOrNull(
                compareBy<Map.Entry<Network, NetworkCapabilities?>> { networkScore(it.value) }
                    .thenBy { if (it.key == current) 1 else 0 },
            )
            when {
                best == null -> {
                    if (current != null) {
                        upstreamNetwork = null
                        upstreamCaptive = false
                        promotionToken++
                        runCatching { setUnderlyingNetworks(null) }
                        lost = true
                    }
                }
                current == null || currentEntry == null -> {
                    // No upstream, or the upstream vanished from
                    // the usable set: promote the best now.
                    val previous = lastUpstreamNetwork
                    upstreamNetwork = best.key
                    lastUpstreamNetwork = best.key
                    val wasCaptive = upstreamCaptive
                    upstreamCaptive = networkCaptive(best.value)
                    promotionToken++
                    runCatching { setUnderlyingNetworks(arrayOf(best.key)) }
                    availableChanged = previous != null && previous != best.key
                    if (upstreamCaptive || wasCaptive) captiveReport = upstreamCaptive
                }
                best.key == current -> {
                    val captive = networkCaptive(best.value)
                    if (captive != upstreamCaptive) {
                        upstreamCaptive = captive
                        captiveReport = captive
                    }
                }
                networkScore(best.value) > networkScore(currentEntry.value) -> {
                    if (forcePromotion || (upstreamCaptive && !networkCaptive(best.value))) {
                        val previous = current
                        upstreamNetwork = best.key
                        lastUpstreamNetwork = best.key
                        val wasCaptive = upstreamCaptive
                        upstreamCaptive = networkCaptive(best.value)
                        promotionToken++
                        runCatching { setUnderlyingNetworks(arrayOf(best.key)) }
                        availableChanged = previous != best.key
                        if (upstreamCaptive || wasCaptive) captiveReport = upstreamCaptive
                    } else {
                        schedulePromotion = true
                    }
                }
                else -> Unit // Sticky upstream: equal or worse never displaces it.
            }
        }
        // Publish the pinned upstream for Engine network
        // classification: learned memory keys off the road
        // traffic actually rides.
        synchronized(networkLock) {
            Engine.upstreamCaps = upstreamNetwork?.let { networkCandidates[it] }
            AetherSupervisor.pinnedUpstreamNetwork = upstreamNetwork
        }
        if (schedulePromotion) runCatching { scheduleUpstreamPromotion(gen) }
        if (!isCurrent(gen)) return
        // Each engine call guarded: a throw here must not kill
        // the callback thread or skip the calls after it.
        if (lost) {
            runCatching { Engine.logNetworkGround("lost") }
            runCatching { Engine.onNetworkLost() }
        }
        availableChanged?.let {
            runCatching { Engine.logNetworkGround(if (it) "changed" else "available") }
            runCatching { Engine.onNetworkAvailable(changed = it) }
        }
        captiveReport?.let {
            runCatching { Engine.logNetworkGround(if (it) "captive" else "captive-clear") }
            runCatching { Engine.onCaptivePortal(it) }
        }
    }

    /**
     * PattNG's debounced handover on the shared deferred
     * thread: a newer schedule cancels and supersedes this one,
     * token judged at execution. No thread per capabilities
     * report, which can arrive in bursts.
     */
    private fun scheduleUpstreamPromotion(gen: Int) {
        synchronized(networkLock) {
            val token = ++promotionToken
            promotionFuture?.cancel(false)
            promotionFuture = runCatching {
                deferred.schedule(
                    {
                        val stillOurs = synchronized(networkLock) { token == promotionToken }
                        if (stillOurs && isCurrent(gen)) {
                            runCatching { evaluateUpstream(gen, forcePromotion = true) }
                        }
                    },
                    UPSTREAM_PROMOTION_DEBOUNCE_MS, TimeUnit.MILLISECONDS,
                )
            }.getOrNull()
        }
    }

    /**
     * Polling fallback while callback registration keeps
     * failing. The snapshot poll starts on Mullvad's 3 s
     * cadence and slows once the fallback proves standing, and
     * registration retries back off to a cap instead of every
     * ping timeout for the whole session: a registration the
     * system refuses on permission will refuse at any cadence,
     * and a fixed 3 s binder poll plus a fixed retry was a
     * standing battery cost. The loop survives throws; only a
     * stop, an interrupt from teardown or registration success
     * ends it.
     */
    private fun startNetworkPolling(gen: Int) {
        val thread = Thread({
            var polls = 0
            var retryInPolls = NETWORK_RETRY_FIRST_POLLS
            var pollsSinceRetry = 0
            try {
                while (isCurrent(gen)) {
                    val intervalMs = if (polls < NETWORK_POLL_FAST_POLLS) {
                        NETWORK_POLL_FAST_MS
                    } else {
                        NETWORK_POLL_SLOW_MS
                    }
                    try {
                        Thread.sleep(intervalMs)
                    } catch (e: InterruptedException) {
                        return@Thread
                    }
                    if (!isCurrent(gen)) return@Thread
                    runCatching { Engine.pollNetworkSnapshot(this) }
                    polls++
                    pollsSinceRetry++
                    if (pollsSinceRetry >= retryInPolls) {
                        pollsSinceRetry = 0
                        retryInPolls = (retryInPolls * 2).coerceAtMost(NETWORK_RETRY_CAP_POLLS)
                        runCatching { registerNetworkCallback(gen) }
                        // Registration success publishes the
                        // callback and clears this thread's slot;
                        // the fallback's work is done.
                        val registered = synchronized(lifecycleLock) { networkCallback != null }
                        if (registered) return@Thread
                    }
                }
            } finally {
                synchronized(lifecycleLock) {
                    if (networkPollThread === Thread.currentThread()) networkPollThread = null
                }
            }
        }, "wayout-network-poll")
        thread.isDaemon = true
        synchronized(lifecycleLock) {
            if (!isCurrent(gen) || networkPollThread?.isAlive == true) return
            networkPollThread = thread
            // Publish and start atomically, so no second poll
            // thread can be started beside this one and none is
            // left published but unstarted for teardown to miss.
            thread.start()
        }
    }

    /**
     * Audit C5: screen-on / unlock wake recheck, and the screen
     * state the stats cadence reads. Screen-off only slows the
     * stats poll; screen-on restores it, refreshes the
     * notification at once so speeds are not stale on the
     * lockscreen, and runs the founded wake recheck. Unlock
     * runs the recheck as before.
     */
    /**
     * Take the LAN wake lock for this session when sharing is
     * on. Claimed under the lifecycle lock with the generation
     * judged inside it, so a stale setup finishing after a
     * stop can never leave a lock standing over no session.
     */
    private fun acquireLanWakeLock(gen: Int) {
        if (!Engine.lanSharing(this)) return
        synchronized(lifecycleLock) {
            if (!isCurrent(gen) || lanWakeLock?.isHeld == true) return
            val lock = runCatching {
                getSystemService(PowerManager::class.java)
                    ?.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "WayOut:lan-sharing",
                    )
                    ?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.getOrNull()
            lanWakeLock = lock
            LivingLog.log(
                "APP",
                if (lock?.isHeld == true) {
                    "LAN wake lock held, local proxy serves with screen off"
                } else {
                    "LAN wake lock unavailable on this ROM"
                },
            )
        }
    }

    /** Release the LAN wake lock; teardown is the only caller, every ending lands here. */
    private fun releaseLanWakeLock() {
        val lock = synchronized(lifecycleLock) {
            val captured = lanWakeLock
            lanWakeLock = null
            captured
        } ?: return
        runCatching { if (lock.isHeld) lock.release() }
        LivingLog.log("APP", "LAN wake lock released")
    }

    private fun registerWakeReceiver(gen: Int) {
        synchronized(lifecycleLock) {
            if (!isCurrent(gen) || wakeReceiver != null || wakeRegisteringGen != 0) return
            wakeRegisteringGen = gen
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!isCurrent(gen)) return
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenInteractive = false
                        screenOffElapsedMs = SystemClock.elapsedRealtime()
                        screenOffUptimeMs = SystemClock.uptimeMillis()
                        LivingLog.log(
                            "APP", "screen off",
                            mapOf(
                                "batteryUnrestricted" to
                                    BatteryReliability.isUnrestricted(this@WayOutVpnService)
                                        .toString(),
                                "lanWakeLockHeld" to
                                    (lanWakeLock?.isHeld == true).toString(),
                            ),
                        )
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenInteractive = true
                        // Suspend arithmetic: elapsed includes
                        // deep sleep, uptime does not. The gap is
                        // how long the CPU actually slept while
                        // the screen was off, the exact fact that
                        // separates CPU suspend from a vendor
                        // kill or a dead tunnel.
                        if (screenOffElapsedMs > 0L) {
                            val offMs =
                                SystemClock.elapsedRealtime() - screenOffElapsedMs
                            val awakeMs =
                                SystemClock.uptimeMillis() - screenOffUptimeMs
                            LivingLog.log(
                                "APP", "screen on after off period",
                                mapOf(
                                    "screenOffMs" to offMs.toString(),
                                    "cpuAwakeMs" to awakeMs.toString(),
                                    "cpuSuspendedMs" to
                                        (offMs - awakeMs).coerceAtLeast(0L).toString(),
                                    "batteryUnrestricted" to
                                        BatteryReliability.isUnrestricted(
                                            this@WayOutVpnService,
                                        ).toString(),
                                ),
                            )
                            screenOffElapsedMs = 0L
                        }
                        synchronized(statsWakeLock) { statsWakeLock.notifyAll() }
                        refreshNotificationAsync(gen)
                        runCatching { Engine.onWake() }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        screenInteractive = true
                        synchronized(statsWakeLock) { statsWakeLock.notifyAll() }
                        runCatching { Engine.onWake() }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val registered = runCatching { registerReceiver(receiver, filter) }.isSuccess
        var selfUnregister = false
        var failed = false
        synchronized(lifecycleLock) {
            if (wakeRegisteringGen == gen) wakeRegisteringGen = 0
            when {
                !registered -> failed = true
                !isCurrent(gen) -> selfUnregister = true
                else -> wakeReceiver = receiver
            }
        }
        if (failed) {
            // Never publish a receiver that did not register:
            // the slot would block every retry. A registration
            // that threw after the system took it would leak
            // standing, so attempt the guarded unregister.
            runCatching { unregisterReceiver(receiver) }
            LivingLog.log("NET", "wake receiver registration failed")
        } else if (selfUnregister) {
            // Binder call after the lock, never under it.
            runCatching { unregisterReceiver(receiver) }
        }
    }

    private fun unregisterWakeReceiver() {
        val receiver = synchronized(lifecycleLock) {
            val captured = wakeReceiver
            wakeReceiver = null
            // Clearing the claim makes an in-flight registration
            // unregister itself instead of publishing into a
            // session teardown already passed.
            wakeRegisteringGen = 0
            captured
        } ?: return
        runCatching { unregisterReceiver(receiver) }
    }

    /**
     * Notification stats thread, PattNG's 3 s notification
     * cadence copied: speeds stay live without depending on
     * phase transitions. Screen-on, one sample per second
     * feeds the traffic graph exactly as founded. Screen-off,
     * the poll slows to one sample per 5 s and the notification
     * refresh to one per 15 s: nobody reads either with the
     * screen dark, the retrieve-and-reset delta still covers
     * the whole span so session totals stay exact, and
     * pollSpeeds backfills the graph ring with the span's
     * average rate per elapsed second, so the minute of history
     * on reopen keeps its shape. Screen-on wakes the thread at
     * once and refreshes. The loop survives throws; only the
     * session ending stops it.
     */
    private fun startStatsThread(gen: Int) {
        // Claimed inside the lock below, before start: a
        // stale call that never starts must not bump the
        // sequence and kill the live thread beside it.
        var claim = 0
        val thread = Thread({
            var tick = 0
            var failureLogged = false
            try {
                // Claim judged beside generation: a retry runs
                // the same generation, so generation alone let
                // the replaced thread keep sampling beside its
                // successor after the interrupt woke it.
                while (isCurrent(gen) && claim == statsClaimSeq.get()) {
                    // Measured cadence: serving phases sample
                    // every second screen-on as founded (the
                    // graph, speeds and RX proof ride it).
                    // Entry, list, off and failed move no
                    // serving bytes, so screen-on sampling
                    // there slows to the notification's own
                    // 3 s cadence: 20 wakeups a minute instead
                    // of 60, with the notification refresh
                    // below still landing every 3 s and phase
                    // changes still arriving by state listener
                    // at once. Deltas are retrieve-and-reset,
                    // so a slower read loses no bytes; the
                    // next delta covers the whole span.
                    val servingPhase = Engine.phase == Engine.Phase.CONNECTED ||
                        Engine.phase == Engine.Phase.TESTING ||
                        Engine.phase == Engine.Phase.PROVING
                    val intervalMs = when {
                        !screenInteractive -> STATS_INTERVAL_SCREEN_OFF_MS
                        servingPhase -> STATS_INTERVAL_MS
                        else -> STATS_INTERVAL_MS * 3
                    }
                    try {
                        synchronized(statsWakeLock) { statsWakeLock.wait(intervalMs) }
                    } catch (e: InterruptedException) {
                        if (!isCurrent(gen) || claim != statsClaimSeq.get()) {
                            return@Thread
                        }
                        // A wake nudge, not a stop: keep sampling.
                    }
                    if (!isCurrent(gen) || claim != statsClaimSeq.get()) break
                    try {
                        pollSpeeds(gen, forceSample = true)
                        tick++
                        // Every third 1 s sample, or every
                        // 3 s sample in a non-serving phase:
                        // the notification refresh cadence
                        // itself does not move.
                        if (tick % 3 == 0 || !servingPhase) {
                            refreshNotification(gen)
                        }
                    } catch (e: Throwable) {
                        if (!failureLogged) {
                            failureLogged = true
                            LivingLog.log(
                                "NET", "stats tick failed, thread continues",
                                mapOf("error" to (e.message ?: e.javaClass.simpleName)),
                            )
                        }
                    }
                }
            } finally {
                synchronized(lifecycleLock) {
                    if (statsThread === Thread.currentThread()) statsThread = null
                }
            }
        }, "wayout-stats")
        thread.isDaemon = true
        synchronized(lifecycleLock) {
            if (!isCurrent(gen)) return
            claim = statsClaimSeq.incrementAndGet()
            // Claim, replace and start atomically: the old thread
            // is interrupted only once the new one owns the slot,
            // so two stats threads can never both publish.
            val previous = statsThread
            statsThread = thread
            thread.start()
            if (previous !== thread) previous?.interrupt()
        }
    }

    private fun unregisterNetworkCallback() {
        val callback: ConnectivityManager.NetworkCallback?
        val poll: Thread?
        synchronized(lifecycleLock) {
            callback = networkCallback
            networkCallback = null
            networkRegisteringGen = 0
            poll = networkPollThread
            networkPollThread = null
        }
        poll?.interrupt()
        synchronized(networkLock) {
            networkCandidates.clear()
            upstreamNetwork = null
            AetherSupervisor.pinnedUpstreamNetwork = null
            lastUpstreamNetwork = null
            upstreamCaptive = false
            promotionToken++
            promotionFuture?.cancel(false)
            promotionFuture = null
        }
        if (callback == null) return
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { manager.unregisterNetworkCallback(callback) }
    }

    // ---------------------------------------------------------- notification and tile
    // The persistent notification is the session's public face:
    // phase, exit, speeds, and truthful actions per state
    // (Stop, or Retry plus Disconnect in the blocking hold,
    // or VPN settings under always-on). Refresh dedupes by
    // display key so stats polls never spam the shade.
    /** ZedSecure's channel discipline: low importance, no badge, no vibration, no sound. */
    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(CHANNEL_ID, "WayOut", NotificationManager.IMPORTANCE_LOW).apply {
            description = L10n.t("Connection status and live speeds")
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            // Lockscreen privacy, safest road: the channel
            // asks private and every notification below is
            // VISIBILITY_PRIVATE with a generic public
            // version, so the lockscreen shows only that
            // WayOut stands and its phase word, never the
            // exit country, exit IP, speeds, totals or a
            // failure reason, and offers no action to an
            // unauthenticated hand. A channel created by an
            // earlier build keeps its stored visibility,
            // since re-creating does not rewrite it; the
            // per-notification visibility and public version
            // below are what govern the lockscreen either way.
            // Unlocked, the shade shows the full notification
            // exactly as before.
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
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
     * proven) and the sub text is the exit IP, both behind
     * unlock only: the lockscreen public version carries the
     * phase word alone. Two actions while connected, Stop and
     * Next exit; Stop alone in every other state. It is refreshed
     * from Engine's state listener and the stats thread, and,
     * following ZedSecure's posting discipline, re-posts only when
     * the display key changes: phase, title, sub text, the
     * formatted speeds, and the formatted totals (whose formatting
     * granularity is the totals bucket). The key is judged before
     * anything is built, so an unchanged refresh builds no
     * notification, no actions and no pending intents.
     */
    /** The last tile state told to SystemUI; phase plus reason, so a new failure reason refreshes it. */
    private var lastTileKey: String? = null

    /**
     * Asks SystemUI to re-read the tile on a phase change, so the tile
     * tracks the engine without polling. Dedupe is atomic under
     * tileLock: refreshes arrive from several threads, and two
     * racing past the same key would re-arm the tile's listening
     * window twice for one change. Guarded: when the tile is not
     * placed this is a no-op, and any failure is swallowed, the tile
     * must never take the service down.
     */
    private fun refreshTile() {
        val key = Engine.phase.name + "|" + Engine.statusLine + "|" + Engine.exitCountry
        synchronized(tileLock) {
            if (key == lastTileKey) return
            lastTileKey = key
        }
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, WayOutTileService::class.java))
        }
    }

    private fun phaseWord(phase: Engine.Phase): String = L10n.t(when (phase) {
        Engine.Phase.CONNECTED -> "Connected"
        Engine.Phase.FAILED -> "Failed"
        Engine.Phase.LIST -> "List"
        Engine.Phase.TESTING -> "Testing"
        Engine.Phase.PROVING -> "Proving"
        else -> "Entry"
    })

    /** startForeground with the API 34 type; caller holds notifyLock. */
    private fun startForegroundLocked(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
        lastNotification = notification
    }

    /**
     * The lockscreen face of every notification this service
     * posts: app name and phase word only. No exit country,
     * no exit IP, no speeds or totals, no failure reason, no
     * actions. The full notification stands behind unlock.
     */
    private fun publicNotification(word: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_power)
            .setContentTitle("WayOut")
            .setContentText(word)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .build()

    /**
     * PattNG's ensureForeground, copied: fulfills or refreshes
     * the foreground contract before a start command can return
     * early, re-posting the standing notification when there is
     * one and a plain phase notification when there is not.
     * Guarded whole: a foreground refusal must not crash
     * onStartCommand, the caller's stop or session path decides
     * what happens next. The generic build happens only when
     * no standing notification can be re-posted, and posting
     * invalidates any refresh still computing, so it cannot
     * land over this post with older state.
     */
    private fun ensureForeground() {
        runCatching {
            createNotificationChannel()
            synchronized(notifyLock) {
                refreshSeq.incrementAndGet()
                val standing = lastNotification
                if (standing != null && foregroundStarted) {
                    startForegroundLocked(standing)
                } else {
                    val word = phaseWord(Engine.phase)
                    val notification = Notification.Builder(this, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_stat_power)
                        .setContentTitle("WayOut")
                        .setContentText(word)
                        .setContentIntent(openAppIntent())
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setCategory(Notification.CATEGORY_SERVICE)
                        .setVisibility(Notification.VISIBILITY_PRIVATE)
                        .setPublicVersion(publicNotification(word))
                        .setShowWhen(false)
                        .addAction(
                            if (Engine.alwaysOnActive) vpnSettingsAction()
                            else stopAction(L10n.t("Stop")),
                        )
                        .build()
                    startForegroundLocked(notification)
                    // The generic post is not the display state:
                    // the next refresh must re-post even if its
                    // key matches an earlier one.
                    lastShownKey = null
                }
            }
        }.onFailure {
            LivingLog.log(
                "APP", "ensure foreground failed",
                mapOf("error" to (it.message ?: it.javaClass.simpleName)),
            )
        }
    }

    private fun refreshNotification(expectedGen: Int? = null) {
        if (expectedGen != null && !isCurrent(expectedGen)) return
        refreshTile()
        if (!working || destroyed) return
        // Only the latest refresh may post. Computing the
        // display and building happen outside notifyLock, so a
        // stats poll or a slow build never holds the lock the
        // main thread's ensureForeground waits on; the sequence
        // judged at post time keeps an older refresh from
        // landing over a newer one.
        val mySeq = refreshSeq.incrementAndGet()
        val phase = Engine.phase
        // The dedupe key carries every display input the
        // builder reads below: language (action labels and
        // country name), dark (accent color) and always-on
        // (which actions stand), in every phase. A key
        // without them kept the old language, color or Stop
        // action standing after the fact changed.
        val darkNow = (resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val displaySuffix = listOf(
            L10n.language, darkNow.toString(),
            Engine.alwaysOnActive.toString(),
        ).joinToString("|")
        val title: String
        val text: String
        val sub: String?
        val bigText: String?
        val connectedAt: Long
        val key: String
        when (phase) {
            Engine.Phase.CONNECTED -> {
                val speeds = pollSpeeds(expectedGen)
                val countryName = Engine.exitCountry.takeIf { it.isNotEmpty() }?.let { Countries.nameOf(it) }
                title = countryName ?: "WayOut"
                text = speeds.first
                sub = exitSubText(titleIsCountry = countryName != null)
                bigText = "${speeds.first}\n${speeds.second}"
                connectedAt = Engine.connectedAtMs
                key = listOf(
                    phase.name, title, sub ?: "", speeds.first, speeds.second,
                    connectedAt.toString(), displaySuffix,
                ).joinToString("|")
            }
            Engine.Phase.FAILED -> {
                title = "WayOut"
                val reason = L10n.t(Engine.statusLine.ifBlank { "Failed" })
                if (Engine.blockingHold) {
                    // Windscribe's blocking failure: say traffic
                    // is held, keep the honest reason under it.
                    text = L10n.t("Traffic blocked")
                    bigText = "$text\n$reason"
                } else {
                    text = reason
                    bigText = null
                }
                sub = null
                connectedAt = 0L
                key = listOf(
                    phase.name, text, Engine.blockingHold.toString(),
                    displaySuffix,
                ).joinToString("|")
            }
            else -> {
                // OFF only in the instant before prepare enters ENTRY;
                // it reads as the first phase, which prepare sets at once.
                title = "WayOut"
                text = phaseWord(phase)
                sub = null
                bigText = null
                connectedAt = 0L
                key = listOf(phase.name, text, displaySuffix)
                    .joinToString("|")
            }
        }
        // Dedupe before build, and only once foreground stands:
        // a matching key must never skip the startForeground a
        // start intent is owed, and an unchanged display must
        // not pay for a builder, actions or pending intents.
        synchronized(notifyLock) {
            if (key == lastShownKey && foregroundStarted) return
        }
        val palette = DesignTokens.palette(darkNow)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_power)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            // Private with a generic public version: title
            // and sub text, exit country and IP included,
            // stand behind unlock; the lockscreen shows the
            // phase word alone.
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification(phaseWord(phase)))
            // No setPriority: on every supported API (29+) the
            // channel's IMPORTANCE_LOW is the priority, and the
            // framework builder's priority field is deprecated.
            .setColor(if (phase == Engine.Phase.FAILED) palette.danger else palette.accent)
            .setContentTitle(title)
            .setContentText(text)
        // Actions tell the truth per state: blocking hold
        // offers Retry and Disconnect; always-on offers VPN
        // settings instead of a Stop Android would undo;
        // everything else keeps Stop.
        when {
            Engine.blockingHold && phase == Engine.Phase.FAILED -> {
                builder.addAction(retryAction())
                if (Engine.alwaysOnActive) builder.addAction(vpnSettingsAction())
                else builder.addAction(stopAction(L10n.t("Disconnect")))
                builder.setDeleteIntent(repostIntent())
                if (bigText != null) {
                    builder.setStyle(Notification.BigTextStyle().bigText(bigText))
                }
            }
            Engine.alwaysOnActive -> builder.addAction(vpnSettingsAction())
            else -> builder.addAction(stopAction(L10n.t("Stop")))
        }
        if (phase == Engine.Phase.CONNECTED) {
            if (bigText != null) builder.setStyle(Notification.BigTextStyle().bigText(bigText))
            if (sub != null) builder.setSubText(sub)
            builder.addAction(nextExitAction())
            if (connectedAt > 0) {
                builder.setWhen(connectedAt)
                    .setShowWhen(true)
                    .setUsesChronometer(true)
            } else {
                builder.setShowWhen(false)
            }
        } else {
            builder.setShowWhen(false)
        }
        val notification = builder.build()
        synchronized(notifyLock) {
            if (!working || destroyed) return
            if (expectedGen != null && expectedGen != serviceGen.get()) return
            if (mySeq != refreshSeq.get()) return
            if (key == lastShownKey && foregroundStarted) return
            lastShownKey = key
            if (!foregroundStarted) {
                startForegroundLocked(notification)
            } else {
                lastNotification = notification
                getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    /**
     * One stats poll: the library hands back the exit bytes
     * moved since the previous read (its counters reset as they
     * are read), so the rates are that delta over the real span
     * since the last read, and the session totals accumulate the
     * deltas. A failed or unparseable read shows zero speeds and
     * is logged once, never guessed at. Returns the speeds line
     * and the totals line.
     */
    private var cachedSpeeds: Pair<String, String>? = null

    private fun pollSpeeds(gen: Int? = null, forceSample: Boolean = false): Pair<String, String> =
        synchronized(statsLock) {
            // Ownership first: a stale poll consumes no delta
            // and publishes nothing. The counters are
            // retrieve-and-reset, so a poll from a dead session
            // reading after the next session's core started
            // would steal its bytes and resurrect its own
            // totals into it.
            if (gen != null && (gen != statsOwnerGen || !isCurrent(gen))) {
                return@synchronized cachedSpeeds ?: (ltrIsolate("↓ 0 B/s • ↑ 0 B/s") to ltrIsolate("↓ 0 B • ↑ 0 B"))
            }
            // Delta correctness (slice 3): every read consumes
            // the counters. A state-listener refresh a few
            // milliseconds after the stats poll would consume a
            // near-empty delta and show a spiked or zero rate.
            // Reads therefore happen at most once per interval;
            // between reads the cached line stands, and each
            // rate is its delta over the real span since the
            // previous successful read. The stats thread's own
            // sample forces past the refresh throttle, and the
            // refresh throttle widens screen-off so listener
            // refreshes cannot defeat the slower cadence. The
            // whole poll is under statsLock: the stats thread
            // and notification refreshes on engine threads used
            // to split one delta between two reads, lose total
            // updates, spike rates on a near-zero span, and run
            // CoreManager's error log trim concurrently inside
            // the read.
            val now = SystemClock.elapsedRealtime()
            val cached = cachedSpeeds
            val throttleMs = when {
                forceSample -> STATS_INTERVAL_MS - 100L
                screenInteractive -> STATS_INTERVAL_MS
                else -> STATS_INTERVAL_SCREEN_OFF_MS
            }
            if (cached != null && lastStatsAttemptMs > 0 && now - lastStatsAttemptMs < throttleMs) {
                return@synchronized cached
            }
            lastStatsAttemptMs = now
            var downBps = 0L
            var upBps = 0L
            var spanMs = 0L
            val delta = runCatching { CoreManager.servingTrafficDelta() }.getOrNull()
            if (delta == null) {
                if (!statsFailureLogged) {
                    statsFailureLogged = true
                    LivingLog.log("NET", "traffic stats unavailable, notification speeds show zero")
                }
                // A failed read consumes nothing and does not move
                // the span start: the next successful delta covers
                // the whole span since the last successful read. The
                // attempt time above still throttles retries, so a
                // dead stats path is not re-read on every refresh.
                if (cached != null) return@synchronized cached
            } else {
                if (delta.first < 0 || delta.second < 0) {
                    if (!statsFailureLogged) {
                        statsFailureLogged = true
                        LivingLog.log("NET", "traffic stats negative delta, read as zero")
                    }
                }
                val downDelta = delta.first.coerceAtLeast(0)
                val upDelta = delta.second.coerceAtLeast(0)
                sessionDownBytes += downDelta
                sessionUpBytes += upDelta
                if (lastStatsAtMs > 0) {
                    spanMs = (now - lastStatsAtMs).coerceAtLeast(1)
                    // Overflow-safe delta * 1000 / span.
                    downBps = downDelta / spanMs * 1_000 + downDelta % spanMs * 1_000 / spanMs
                    upBps = upDelta / spanMs * 1_000 + upDelta % spanMs * 1_000 / spanMs
                }
                // First successful read: totals take the delta, the
                // rate reads zero for one tick rather than dividing
                // bytes moved since core start by a guessed span.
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
            val result = speeds to totals
            cachedSpeeds = result
            // A poll that outlived its session publishes nothing:
            // the totals it just read belong to the dead session,
            // and writing them into Engine after shutdown reset
            // them would resurrect a stopped session's traffic.
            // Judged under statsLock beside the owner, so the
            // next session's reset cannot interleave.
            if (gen != null && (gen != statsOwnerGen || !isCurrent(gen))) return@synchronized result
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
            // RX-gated winner learning: serving downlink is
            // the received-bytes proof Asha gates on. Entry,
            // list and candidate bytes never reach this
            // counter, so a greeting alone cannot commit.
            AetherSupervisor.noteReceivedBytes(sessionDownBytes)
            Engine.trafficDownBps = downBps
            Engine.trafficUpBps = upBps
            // One ring point per elapsed second. Screen-on the
            // span is one second and this is the founded single
            // sample; screen-off the span is longer and the
            // span's average rate backfills each elapsed second,
            // so the graph's minute keeps its duration and the
            // totals above stay exact either way.
            val samples = if (spanMs > 0) {
                ((spanMs + 500L) / 1_000L).coerceIn(1L, 60L).toInt()
            } else {
                1
            }
            repeat(samples) { Engine.recordTrafficSample(downBps, upBps) }
            result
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
            .putExtra(EXTRA_STOP_SOURCE, "notification")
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
        Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_next), L10n.t("Next exit"), nextExitIntent()).build()

    /** Retry from the blocking hold: same session, same TUN, fresh search. */
    private fun retryAction(): Notification.Action {
        val intent = Intent(this, WayOutVpnService::class.java).setAction(ACTION_RETRY)
            .putExtra(EXTRA_POWER_GENERATION, Engine.powerIntentGeneration())
        val pending = PendingIntent.getService(
            this, REQ_RETRY, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_stat_power),
            L10n.t("Retry"), pending,
        ).build()
    }

    /** Dismissal of the blocking notification reposts it, Windscribe's road. */
    private fun repostIntent(): PendingIntent {
        val intent = Intent(this, WayOutVpnService::class.java)
            .setAction(ACTION_REPOST_NOTIFICATION)
        return PendingIntent.getService(
            this, REQ_REPOST, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** Always-on lives in Android VPN settings; the action goes there, never a fake Stop. */
    private fun vpnSettingsAction(): Notification.Action {
        val intent = Intent(Settings.ACTION_VPN_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(
            this, REQ_VPN_SETTINGS, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_stat_power),
            L10n.t("VPN settings"), pending,
        ).build()
    }

    // ---------------------------------------------------------- stop and teardown
    // Claim first, work second: generation moves, descriptor
    // and threads are claimed, then teardown releases wake
    // lock, listeners, callbacks, engine and bridge in guarded
    // stages. A pending start runs only after teardown and
    // the old engine thread both finish.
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
     *
     * The claim is synchronous, the work is not: ZedSecure's
     * stopEverything moves teardown off the main thread, and
     * here every caller gets the same bound, because stopAll
     * arrives from onStartCommand and onRevoke on the main
     * thread, where Engine.shutdown plus a 10 s Hev stop join
     * was an ANR. The caller returns after the claim and the
     * thread spawn; the teardown thread owns the rest, with
     * each bridge stop bounded by BRIDGE_STOP_JOIN_MS and the
     * descriptor closed only on stop proof, ZedSecure's order
     * with the proof read honestly. Every stage this service
     * owns is bounded, so a pending start waits on bounded
     * work; a watchdog names a teardown that outlives its
     * bound instead of letting the pending start wait silent.
     */
    private fun stopAll(gen: Int, preserveFailure: Boolean = false, stopStartId: Int = 0, initiator: String = "internal") {
        val claimedDescriptor: ParcelFileDescriptor?
        val claimedStartId: Int
        val claimedStats: Thread?
        val claimedEngine: Thread?
        val wasWorking: Boolean
        var stale = false
        synchronized(lifecycleLock) {
            if (gen != serviceGen.get() || destroyed || teardownPending) {
                stale = true
                wasWorking = false
                claimedDescriptor = null
                claimedStartId = 0
                claimedStats = null
                claimedEngine = null
            } else {
                claimSeq.incrementAndGet()
                wasWorking = working
                working = false
                teardownPending = true
                serviceGen.incrementAndGet()
                claimedDescriptor = descriptor
                descriptor = null
                Engine.tunSplitMode = null
                claimedStartId = maxOf(sessionStartId, stopStartId)
                sessionStartId = 0
                claimedStats = statsThread
                statsThread = null
                claimedEngine = engineThread
                if (nextExitAfterTunGen == gen) nextExitAfterTunGen = 0
                // Explicit stop releases the hold at the claim:
                // no surface may keep reading blocked over a
                // session already tearing down.
                if (blockingGen == gen) blockingGen = 0
                bridgeDeadHold = false
                retryClaimGen = 0
                Engine.blockingHold = false
            }
        }
        if (stale) {
            LivingLog.log("APP", "stale service stop ignored")
            return
        }
        // Connections clear at the claim, not on the
        // teardown thread: disconnect means the rows,
        // destinations and totals are gone at once, and
        // the session gate in Connections keeps teardown
        // traffic from refilling them while the bridge
        // and engine stop. teardownClaimed repeats the
        // clear for the destroy road, which has no claim
        // here; no new session can begin before teardown
        // finishes, so the repeat cannot clear a live one.
        runCatching { Connections.endSession() }
        val caller = Thread.currentThread()
        val teardown = Thread({
            try {
                teardownClaimed(
                    gen = gen,
                    descriptorToClose = claimedDescriptor,
                    statsToStop = claimedStats,
                    engineToWake = claimedEngine,
                    wasWorking = wasWorking,
                    preserveFailure = preserveFailure,
                    initiator = initiator,
                    reason = "service teardown",
                )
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
        }, "wayout-teardown")
        teardown.isDaemon = true
        // The engine thread that claimed its own stop is woken
        // by identity check inside teardownClaimed, never by
        // interrupting the caller here.
        if (claimedEngine === caller) {
            LivingLog.log("APP", "teardown claimed by engine thread, running off it")
        }
        // Watchdog: a pending start behind this teardown must
        // never wait silent. The stages owned here are bounded;
        // what can outlive the bound is Engine.shutdown's own
        // native stops, and forcing a start beside them would
        // break the bridge and fd rules, so the watchdog names
        // the wait in the log instead.
        runCatching {
            deferred.schedule(
                {
                    val waiting = synchronized(lifecycleLock) {
                        teardownPending && pendingStartId != 0
                    }
                    if (waiting) {
                        LivingLog.log(
                            "APP", "teardown still running past its bound, pending start waiting",
                            mapOf("serviceGen" to gen.toString()),
                        )
                    }
                },
                TEARDOWN_WATCHDOG_MS, TimeUnit.MILLISECONDS,
            )
        }
        val started = runCatching { teardown.start() }.isSuccess
        if (!started) {
            // A teardown that never starts strands the claim
            // and every pending start behind it; run it on the
            // deferred thread instead of dropping it.
            LivingLog.log("APP", "teardown thread failed to start, running on deferred thread")
            runCatching { deferred.execute { teardown.run() } }
        }
    }

    /**
     * The teardown work for one claimed session, always on a
     * teardown thread. Each stage is guarded so one failure
     * never skips the stages after it: listeners, callbacks and
     * the descriptor are released even when Engine.shutdown or
     * a bridge stop throws.
     */
    private fun teardownClaimed(
        gen: Int,
        descriptorToClose: ParcelFileDescriptor?,
        statsToStop: Thread?,
        engineToWake: Thread?,
        wasWorking: Boolean,
        preserveFailure: Boolean,
        initiator: String = "internal",
        reason: String,
    ) {
        // Real location back first: stop, failure, revoke
        // and destroy all funnel here, and GPS restore is
        // one guarded stage so nothing after it is skipped
        // and it is never skipped by anything before it.
        runCatching { GpsSpoof.restore(this, reason) }
        // Destinations, apps and totals clear on disconnect.
        runCatching { Connections.endSession() }
        releaseLanWakeLock()
        statsToStop?.interrupt()
        synchronized(statsWakeLock) { statsWakeLock.notifyAll() }
        // Wake a prepare or bridge proof still running for
        // the claimed session; its stale checks and Engine
        // stale cleanup finish the rest, and a pending
        // start waits for that thread to exit.
        if (engineToWake != null && engineToWake !== Thread.currentThread()) {
            engineToWake.interrupt()
        }
        if (wasWorking) {
            runCatching { unregisterWakeReceiver() }
            runCatching { unregisterNetworkCallback() }
            runCatching { clearOwnListeners() }
            runCatching { Engine.shutdown(preserveFailure, initiator) }.onFailure {
                LivingLog.log(
                    "APP", "engine shutdown failed during teardown",
                    mapOf("error" to (it.message ?: it.javaClass.simpleName)),
                )
            }
            // The tile tracks the phase the shutdown landed;
            // listeners are already cleared, so tell SystemUI
            // once here instead of leaving a connected tile
            // standing over a stopped session.
            runCatching { refreshTile() }
        } else {
            runCatching { unregisterWakeReceiver() }
            runCatching { unregisterNetworkCallback() }
        }
        // Bridge duty, bounded at every step: the lock wait,
        // each stop join, and the close only on proof. A lock
        // that cannot be taken, or a stop that cannot prove
        // down, hands the descriptor to the finisher, which
        // keeps the fd open and retries the single-flight
        // stops until proof, so teardown and the pending start
        // behind it are never held by a hung native side and
        // the fd number is never reused under it.
        if (wasWorking || descriptorToClose != null) {
            LivingLog.log(
                "TUN", "bridge stop requested",
                mapOf(
                    "reason" to reason,
                    "serviceGen" to gen.toString(),
                    "bridge" to if (bridgeIsHev) "hev" else "zeptun",
                    "callerFn" to LivingLog.callerName(1),
                ),
            )
            var proven = false
            val acquired = withBridgeLock(BRIDGE_STOP_JOIN_MS) {
                // Both bridges, bounded: the standing bridge is
                // one of them, and stopping the other is the
                // no-op its own guard makes it. Hev's internal
                // 10 s worker join is bounded to 1.5 s here by
                // stopHevBounded, so teardown cannot sit in it.
                val zeptunDown = stopZeptunBounded(reason, gen)
                val hevDown = stopHevBounded(reason)
                proven = zeptunDown && hevDown
                if (proven) {
                    runCatching { descriptorToClose?.close() }
                }
            }
            if (acquired && proven) {
                LivingLog.log(
                    "TUN", "bridge stopped, descriptor closed on proof",
                    mapOf("reason" to reason, "serviceGen" to gen.toString()),
                )
            } else if (descriptorToClose != null) {
                retainDescriptor(descriptorToClose, gen, reason)
            } else {
                LivingLog.log(
                    "TUN", "bridge stop unproven with no descriptor to retain",
                    mapOf("reason" to reason, "serviceGen" to gen.toString()),
                )
            }
        }
    }

    /**
     * Leaves foreground and forgets the standing notification,
     * so a later ensure posts fresh. A deferred clear carries
     * the claim sequence of its decision and stands down when
     * a newer claim has bumped it, so it can never demote the
     * session that claimed after the decision; a destroyed
     * instance has no newer session to protect and always
     * clears. Demotion runs inside notifyLock, so an
     * ensureForeground cannot interleave between the flag
     * clear and the demote and lose its post.
     */
    private fun stopForegroundAndClear(guardSeq: Int? = null) {
        synchronized(notifyLock) {
            if (guardSeq != null && !destroyed && guardSeq != claimSeq.get()) {
                LivingLog.log("APP", "deferred foreground clear stood down, newer session claimed")
                return
            }
            refreshSeq.incrementAndGet()
            foregroundStarted = false
            lastNotification = null
            lastShownKey = null
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }
    }

    /** Clears the engine listeners only where they are still this session's own. */
    private fun clearOwnListeners() {
        synchronized(lifecycleLock) {
            if (Engine.stateListener === ownStateListener) Engine.stateListener = null
            if (Engine.exitIdentityListener === ownGpsListener) {
                Engine.exitIdentityListener = null
            }
            ownGpsListener = null
            if (Engine.reloadFailureListener === ownReloadListener) Engine.reloadFailureListener = null
            if (Engine.bridgeFailureListener === ownBridgeListener) Engine.bridgeFailureListener = null
            ownStateListener = null
            ownReloadListener = null
            ownBridgeListener = null
        }
    }

    override fun onRevoke() {
        Engine.claimPowerIntent(false)
        // Revoke names the live session at delivery, like a
        // stop intent, and cancels a recorded pending start.
        var liveGen = 0
        synchronized(lifecycleLock) {
            claimSeq.incrementAndGet()
            pendingStartId = 0
            pendingNextExit = false
            pendingSystemStart = false
            pendingStickyRestart = false
            if (working && !teardownPending) liveGen = serviceGen.get()
            if (teardownPending) teardownStopStartId = maxOf(teardownStopStartId, sessionStartId)
        }
        if (liveGen != 0) stopAll(liveGen, initiator = "system")
        super.onRevoke()
    }

    override fun onDestroy() {
        // Destroy claims atomically too. A destroy during
        // teardown only marks destroyed and cancels the
        // pending start; the teardown in flight owns the
        // engine and bridges and clears foreground at its end.
        // A destroy after teardown cleans up only what this
        // instance still holds, on a teardown thread: onDestroy
        // is the main thread and the same ANR rule applies.
        val claimedDescriptor: ParcelFileDescriptor?
        val claimedStats: Thread?
        val claimedEngine: Thread?
        val claimedGen: Int
        val wasWorking: Boolean
        synchronized(lifecycleLock) {
            if (destroyed) {
                super.onDestroy()
                return
            }
            destroyed = true
            claimSeq.incrementAndGet()
            pendingStartId = 0
            pendingNextExit = false
            pendingSystemStart = false
            pendingStickyRestart = false
            nextExitAfterTunGen = 0
            if (teardownPending) {
                // Queued deferred work re-judges its generation
                // and stands down; shutdown lets it drain and
                // the thread end instead of leaking per instance.
                deferred.shutdown()
                super.onDestroy()
                return
            }
            wasWorking = working
            working = false
            teardownPending = true
            claimedGen = serviceGen.incrementAndGet()
            claimedDescriptor = descriptor
            descriptor = null
            Engine.tunSplitMode = null
            sessionStartId = 0
            claimedStats = statsThread
            statsThread = null
            claimedEngine = engineThread
        }
        val preserveFailure = Engine.phase == Engine.Phase.FAILED
        val teardown = Thread({
            try {
                teardownClaimed(
                    gen = claimedGen,
                    descriptorToClose = claimedDescriptor,
                    statsToStop = claimedStats,
                    engineToWake = claimedEngine,
                    wasWorking = wasWorking,
                    preserveFailure = preserveFailure,
                    reason = "service destroy",
                )
            } finally {
                synchronized(lifecycleLock) { teardownPending = false }
                stopForegroundAndClear()
            }
        }, "wayout-destroy-teardown")
        teardown.isDaemon = true
        val started = runCatching { teardown.start() }.isSuccess
        if (!started) {
            // Never inline on the main thread: the deferred
            // thread runs it, then shutdown lets it drain.
            LivingLog.log("APP", "destroy teardown thread failed to start, running on deferred thread")
            runCatching { deferred.execute { teardown.run() } }
        }
        deferred.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "app.wayout.START"
        const val ACTION_STOP = "app.wayout.STOP"
        const val ACTION_NEXT_EXIT = "app.wayout.NEXT_EXIT"
        const val ACTION_RETRY = "app.wayout.RETRY"
        const val ACTION_GPS_RECONCILE = "app.wayout.GPS_RECONCILE"
        const val EXTRA_POWER_GENERATION = "app.wayout.POWER_GENERATION"
        const val EXTRA_STOP_SOURCE = "app.wayout.STOP_SOURCE"
        private const val ACTION_REPOST_NOTIFICATION = "app.wayout.REPOST_NOTIFICATION"
        private const val SERVICE_PREFS = "wayout_service"
        private const val KEY_DESIRED_VPN_MODE = "desired_vpn_mode"
        private const val CHANNEL_ID = "wayout"
        private const val NOTIFICATION_ID = 1
        private const val REQ_OPEN = 0
        private const val REQ_STOP = 1
        private const val REQ_NEXT_EXIT = 2
        private const val REQ_RETRY = 3
        private const val REQ_REPOST = 4
        private const val REQ_VPN_SETTINGS = 5
        private const val TUN_MTU = 1500

        /** ZedSecure's STOP_JOIN_MS: the bound on every bridge stop join. */
        private const val BRIDGE_STOP_JOIN_MS = 1_500L

        /** ZedSecure's 6 s Zeptun proof window, reused as the bridge failure grace. */
        private const val BRIDGE_GRACE_MS = 6_000L

        /** PattNG NetworkMonitor's HANDOVER_DEBOUNCE_MS for upstream promotion. */
        private const val UPSTREAM_PROMOTION_DEBOUNCE_MS = 1_000L

        /** Bound on a Zeptun native start join; the proof window's length. */
        private const val BRIDGE_START_JOIN_MS = 6_000L

        /** Bound on a Hev start join, covering HevBridge's own 10 s previous-stop join. */
        private const val HEV_START_JOIN_MS = 12_000L

        /** Bound on taking bridgeLock at a start, switch or teardown. */
        private const val BRIDGE_LOCK_WAIT_MS = 15_000L

        /** Bounded bridge-switch retries when the lock is busy. */
        private const val BRIDGE_SWITCH_ATTEMPTS = 4

        /** Cap on the retained-descriptor finisher's retry backoff. */
        private const val RETAINED_RETRY_CAP_MS = 15_000L

        /** Teardown watchdog: names a pending start waiting past every owned bound. */
        private const val TEARDOWN_WATCHDOG_MS = 15_000L

        /** Founded stats sample interval, screen-on. */
        private const val STATS_INTERVAL_MS = 1_000L

        /** Screen-off stats interval; totals exact, graph backfilled, notification every third sample. */
        private const val STATS_INTERVAL_SCREEN_OFF_MS = 5_000L

        /** Polling fallback cadence while it is new, then standing. */
        private const val NETWORK_POLL_FAST_MS = 3_000L
        private const val NETWORK_POLL_SLOW_MS = 10_000L
        private const val NETWORK_POLL_FAST_POLLS = 20

        /** Registration retry backoff in polls, capped: about 15 s growing to about 5 min standing. */
        private const val NETWORK_RETRY_FIRST_POLLS = 5
        private const val NETWORK_RETRY_CAP_POLLS = 30
        private const val TUN_ADDRESS = "172.19.0.1"
        // Advertised system DNS, private inside the TUN
        // subnet, answered by the core port-53 hijack
        // whatever destination a query names. Never a
        // known provider address: see raiseTun.
        private const val TUN_DNS = "172.19.0.2"
        // IPv6 twin inside the TUN /126, answered by the
        // same hijack whatever destination a query names.
        private const val TUN_DNS6 = "fc00::172:19:0:2"
        // PattNG's fc00:: pattern for the TUN's IPv6 client address.
        private const val TUN_IPV6 = "fc00::172:19:0:1"

        // PattNG's AppConfig.ROUTED_IP_LIST with its carveouts
        // completed (TUN carveouts): PattNG carves only
        // RFC 1918 and multicast/reserved, so its list routes
        // loopback (127/8 inside 64/2), link-local
        // (169.254/16 inside 168/6), CGNAT (100.64/10, the
        // Tailscale and ISP-LAN space) and this-host (0/8)
        // into the TUN, where bypass-LAN was supposed to
        // leave local destinations direct. Those four join
        // the carveouts; the list below is PattNG's minus
        // exactly them, recomputed as CIDRs. 198.18.0.0/15
        // stays routed on purpose: it is the fakedns pool,
        // and a fake address must enter the TUN to be
        // restored to its name. Documentation and other
        // special blocks stay routed and chain or block by
        // rule instead of leaking direct.
        private val ROUTED_IP_LIST = listOf(
            "1.0.0.0/8", "2.0.0.0/7", "4.0.0.0/6", "8.0.0.0/7",
            "11.0.0.0/8", "12.0.0.0/6", "16.0.0.0/4", "32.0.0.0/3",
            "64.0.0.0/3", "96.0.0.0/6", "100.0.0.0/10",
            "100.128.0.0/9", "101.0.0.0/8", "102.0.0.0/7",
            "104.0.0.0/5", "112.0.0.0/5", "120.0.0.0/6",
            "124.0.0.0/7", "126.0.0.0/8", "128.0.0.0/3",
            "160.0.0.0/5", "168.0.0.0/8", "169.0.0.0/9",
            "169.128.0.0/10", "169.192.0.0/11", "169.224.0.0/12",
            "169.240.0.0/13", "169.248.0.0/14", "169.252.0.0/15",
            "169.255.0.0/16", "170.0.0.0/7", "172.0.0.0/12",
            "172.32.0.0/11", "172.64.0.0/10", "172.128.0.0/9",
            "173.0.0.0/8", "174.0.0.0/7", "176.0.0.0/4",
            "192.0.0.0/9", "192.128.0.0/11", "192.160.0.0/13",
            "192.169.0.0/16", "192.170.0.0/15", "192.172.0.0/14",
            "192.176.0.0/12", "192.192.0.0/10", "193.0.0.0/8",
            "194.0.0.0/7", "196.0.0.0/6", "200.0.0.0/5",
            "208.0.0.0/4",
        )
    }
}
