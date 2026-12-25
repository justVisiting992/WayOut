// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import app.wayout.proxy.CountryCoordinates
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * GPS spoofing, Android half: the founded mock location
 * contract and nothing else. Windscribe's Android app is
 * the studied reference for the mechanism (framework test
 * providers named gps and network, one fixed point pushed
 * every 2 seconds while connected and enabled, removal as
 * the restore, Developer options setup with a resume
 * recheck); the code here is a clean reimplementation from
 * the public Android contract, with named adaptations
 * where the reference is defective or WayOut's shape
 * differs:
 *
 * - The mock role is read from the android:mock_location
 *   app-op, never probed by constructing providers, so
 *   checking changes no location state on the phone.
 * - Registration removes only its own provider names once,
 *   then adds both, so gps and network both actually stand
 *   and network consumers see the same point.
 * - Coordinates come from the proven exit country through
 *   CountryCoordinates, or a point the user picked. Never
 *   the selected pool, never a config name, never a
 *   default point; no point means a named stand down.
 * - Reconcile is live: toggle saved at the settings tick,
 *   exit identity change, switch gap, blocking hold and
 *   teardown all re-judge, and a changed point moves.
 * - Failures are named standing states, never a swallowed
 *   loop behind an on toggle. The VPN session never fails
 *   because GPS failed.
 * - A restore journal is committed before the first
 *   provider is added and reconciled on teardown, shell
 *   stop, next session setup and app open with no session,
 *   so a kill or crash cannot leave a spoofed location
 *   standing unnamed. The journal holds no coordinates.
 * - ProviderProperties on API 31 and up, the legacy
 *   overload on API 29 to 30 (the app floor), and no
 *   setTestProviderStatus anywhere: deprecated since
 *   API 29, it would be dead weight on every phone here.
 *
 * Privacy: coordinates are never logged, rounded or not.
 * Log lines carry mode, source, country code and failure
 * kind only. No runtime location permission is asked and
 * the real position is never read; the one manifest line,
 * ACCESS_MOCK_LOCATION, only lists WayOut in the Developer
 * options picker. Every pushed fix is marked mock by the
 * framework and stays that way; apps that check are not
 * deceived and the settings text says so.
 *
 * Battery: the push loop exists only while spoofing is
 * applied inside a standing session, one small binder call
 * pair every 2 seconds on a daemon thread, no wake lock of
 * its own. It rides the session that already stands.
 */
object GpsSpoof {

    /** What is true on the phone right now, for the settings standing line. */
    @Volatile
    var standing: GpsSpoofPolicy.Standing = GpsSpoofPolicy.Standing.OFF
        private set

    /** Proven country the applied point follows, empty for picked or not applied. */
    @Volatile
    var appliedCountry: String = ""
        private set

    /** Whether the applied point is the user's picked point. */
    @Volatile
    var appliedPicked: Boolean = false
        private set

    private val lock = Any()
    private var appliedIdentity: String? = null
    private var appliedPoint: GpsSpoofPolicy.Point? = null
    private var ownerGen: Int = 0
    // Highest session generation ever reconciled. Unlike
    // ownerGen it never resets on restore, so a queued
    // reconcile from a dead session cannot apply after the
    // restore cleared ownership and a newer session began.
    private var highestGenSeen: Int = 0
    private var pushFuture: ScheduledFuture<*>? = null
    private var pushGeneration: Int = 0
    private var failedIdentity: String? = null
    private var failedStanding: GpsSpoofPolicy.Standing? = null
    // The decision standing the failure latched under, so a
    // location on or off flip, which changes the decision
    // standing, retries once instead of staying latched.
    private var failedDecisionStanding: GpsSpoofPolicy.Standing? = null
    // The point the failure latched on: a picked point
    // change keeps the picked identity, and must retry.
    private var failedPoint: GpsSpoofPolicy.Point? = null
    // When the failure latched, elapsed realtime: the latch
    // is timed, not permanent, so a transient provider
    // failure retries on its own instead of waiting for an
    // identity change that may never come.
    private var failedAtMs: Long = 0L
    private var restoreOwed: Boolean = false
    private var restoreRetryFuture: ScheduledFuture<*>? = null
    private var restoreRetryAttempts: Int = 0
    // When the keep-last gap began, elapsed realtime, 0 when
    // no gap stands. The policy bound reads it through Facts.
    private var gapSinceMs: Long = 0L
    private var keepLastFuture: ScheduledFuture<*>? = null
    // The last session reconcile, for the location mode
    // receiver and the keep-last expiry to re-judge with.
    // Cleared on restore and the no-session road, so a dead
    // session is never re-judged as standing.
    private var lastSessionContext: Context? = null
    private var lastSessionConnected: Boolean = false
    private var lastSessionHold: Boolean = false
    private var lastSessionGen: Int = 0
    private var locationReceiverRegistered: Boolean = false

    private val pusher: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "wayout-gps-push").apply { isDaemon = true }
        }

    // ---------------------------------------------------------- role checks

    /**
     * The authorization itself: the system sets the
     * android:mock_location app-op for the one package the
     * user picks in Developer options. Read only, no side
     * effect on location state.
     */
    fun isMockApp(context: Context): Boolean = runCatching {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        ops.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_MOCK_LOCATION,
            Process.myUid(),
            context.packageName,
        ) == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /**
     * The Developer options hint. The app-op is the ground
     * truth (being the mock app proves dev mode whatever
     * the flag says on a vendor ROM); the flag only decides
     * which Settings screen the setup button opens.
     */
    fun devOptionsEnabled(context: Context): Boolean =
        isMockApp(context) || runCatching {
            Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0,
            ) != 0
        }.getOrDefault(false)

    // ---------------------------------------------------------- reconcile

    /**
     * One reconcile, serialized. The service calls this on
     * session setup, every exit identity change, the
     * blocking hold, retry and the settings tick command;
     * settings calls the no-session road when no session
     * stands. Desired state is read fresh from Engine each
     * time, so the tick's live apply needs no snapshot
     * exception beyond this call.
     */
    /**
     * Effective whole-phone shape, as far as this file can
     * judge it. Saved mode alone is not the session: an
     * always-on or lockdown start forces VPN mode even
     * when the saved mode is proxy only, and those facts
     * are published by the service. A saved-mode or
     * per-app change staged mid-session still cannot be
     * distinguished here from the standing session shape;
     * that seam needs the service to pass its effective
     * mode, and no guess is made for it.
     */
    private fun proxyOrSplit(context: Context): Boolean =
        !(Engine.isVpnMode(context) || Engine.alwaysOnActive ||
            Engine.lockdownActive) || Engine.perAppEnabled(context)

    fun reconcile(
        context: Context,
        sessionStanding: Boolean,
        connected: Boolean,
        blockingHold: Boolean,
        gen: Int,
    ) {
        registerLocationReceiver(context)
        synchronized(lock) {
            // Generation guard inside the lock: a queued
            // reconcile from a dead session never touches a
            // newer session's providers, even after restore
            // reset the owner.
            if (gen != 0 && highestGenSeen > gen) return
            if (gen > highestGenSeen) highestGenSeen = gen
            if (sessionStanding) {
                lastSessionContext = context.applicationContext
                lastSessionConnected = connected
                lastSessionHold = blockingHold
                lastSessionGen = gen
            }
            val desired = Engine.gpsDesired(context)
            val exitCountry = Engine.exitCountry
            val gapExpired = gapSinceMs != 0L &&
                SystemClock.elapsedRealtime() - gapSinceMs >= KEEP_LAST_BOUND_MS
            val decision = GpsSpoofPolicy.decide(
                desired,
                GpsSpoofPolicy.Facts(
                    sessionStanding = sessionStanding,
                    connected = connected,
                    blockingHold = blockingHold,
                    exitCountry = exitCountry,
                    mockRoleHeld = isMockApp(context),
                    appliedIdentity = appliedIdentity,
                    appliedPoint = appliedPoint,
                    locationEnabled = locationEnabled(context),
                    proxyOrSplit = proxyOrSplit(context),
                    keepLastExpired = gapExpired,
                ),
            )
            trackGapLocked(
                context, desired, decision, connected, blockingHold,
                exitCountry,
            )
            when (decision.action) {
                GpsSpoofPolicy.Action.KEEP -> {
                    standing = decision.standing
                    ownerGen = gen
                    clearFailureLatchLocked()
                    // The point stands proven: its journal is
                    // its own, no restore is owed over it.
                    restoreOwed = false
                    // KEEP liveness: a dead push loop restarts
                    // instead of a standing claim with no fixes.
                    val point = decision.point
                    if (decision.standing ==
                        GpsSpoofPolicy.Standing.LOCATION_OFF
                    ) {
                        // Providers stand, fixes cannot flow:
                        // pushing into location-off every two
                        // seconds is battery for nothing. The
                        // mode receiver re-judges on location
                        // returning and the loop restarts.
                        stopPushLoop()
                    } else if (point != null &&
                        (pushFuture == null || pushFuture!!.isDone)
                    ) {
                        startPushLoop(context, point)
                    }
                }
                GpsSpoofPolicy.Action.APPLY -> {
                    // Failure latch: the same identity failing
                    // under the same decision standing does not
                    // churn providers on every identity noise
                    // tick. A changed identity, a location flip,
                    // and every stand-down road (toggle off,
                    // role loss, proxy or split, restore, none)
                    // clear it, so re-enabling always retries.
                    if (failedIdentity == decision.identity &&
                        failedStanding != null &&
                        failedDecisionStanding == decision.standing &&
                        failedPoint == decision.point &&
                        !latchRetryDue(
                            failedAtMs, SystemClock.elapsedRealtime(),
                        )
                    ) {
                        standing = failedStanding!!
                    } else {
                        applyLocked(context, decision, gen)
                    }
                }
                GpsSpoofPolicy.Action.RESTORE -> {
                    clearFailureLatchLocked()
                    val restored = restoreLocked(context)
                    standing = if (restored) {
                        decision.standing
                    } else {
                        GpsSpoofPolicy.Standing.PROVIDER_FAILED
                    }
                }
                GpsSpoofPolicy.Action.NONE -> {
                    clearFailureLatchLocked()
                    // A restore still owed outranks the quiet
                    // standing: providers may still stand.
                    standing = if (restoreOwed) {
                        GpsSpoofPolicy.Standing.PROVIDER_FAILED
                    } else {
                        decision.standing
                    }
                }
            }
        }
    }

    /** No session stands: spoofing cannot stand either. */
    fun reconcileNoSession(context: Context) {
        registerLocationReceiver(context)
        synchronized(lock) {
            // A no-session call queued before a session
            // began must not restore that session's applied
            // point. A standing last-session record is the
            // proof a session owns this state; teardown
            // restore clears it before the legitimate
            // no-session road runs.
            if (lastSessionContext != null &&
                Engine.phase != Engine.Phase.OFF
            ) {
                // Re-judge that session with fresh facts
                // instead: a settings tick whose service
                // road failed still lands its mode change,
                // and a stale no-session call cannot restore
                // a point the standing session still proves.
                rejudgeStandingSession(context)
                return
            }
            clearLastSessionLocked()
            clearFailureLatchLocked()
            val desired = Engine.gpsDesired(context)
            val decision = GpsSpoofPolicy.decide(
                desired,
                GpsSpoofPolicy.Facts(
                    sessionStanding = false,
                    connected = false,
                    blockingHold = false,
                    exitCountry = "",
                    mockRoleHeld = isMockApp(context),
                    appliedIdentity = appliedIdentity,
                    appliedPoint = appliedPoint,
                    locationEnabled = locationEnabled(context),
                    proxyOrSplit = proxyOrSplit(context),
                ),
            )
            if (decision.action == GpsSpoofPolicy.Action.RESTORE) {
                val restored = restoreLocked(context)
                standing = if (restored) {
                    decision.standing
                } else {
                    GpsSpoofPolicy.Standing.PROVIDER_FAILED
                }
            } else {
                // No session, role held: remove our own
                // provider names unconditionally, journal or
                // not, so a leftover the journal missed
                // cannot stand unnamed.
                if (isMockApp(context) && appliedIdentity == null) {
                    val manager = locationManager(context)
                    val removed = manager != null && removeProviders(manager)
                    if (!removed) {
                        // A failed unconditional removal is a
                        // restore owed, not a quiet pass: the
                        // retry road owns it and the standing
                        // line names it below.
                        restoreOwed = true
                        restoreRetryAttempts = 0
                        scheduleRestoreRetry(context)
                    }
                }
                // A leftover journal with nothing applied in
                // this process is the crash road.
                recoverLeftoverLocked(context, liveGen = 0)
                if (restoreOwed) {
                    standing = GpsSpoofPolicy.Standing.PROVIDER_FAILED
                } else if (standing == GpsSpoofPolicy.Standing.APPLIED) {
                    standing = decision.standing
                } else if (decision.standing != GpsSpoofPolicy.Standing.OFF ||
                    !desired.enabled
                ) {
                    standing = decision.standing
                }
            }
        }
    }

    /**
     * Restore unconditionally: teardown, shell stop, destroy.
     * Idempotent; each provider removal is guarded so one
     * failure never skips the other.
     */
    fun restore(context: Context, reason: String) {
        synchronized(lock) {
            clearLastSessionLocked()
            clearFailureLatchLocked()
            if (appliedIdentity == null && !journalStanding(context) && !restoreOwed) {
                standing = if (Engine.gpsDesired(context).enabled) {
                    GpsSpoofPolicy.Standing.WAITING_CONNECTION
                } else {
                    GpsSpoofPolicy.Standing.OFF
                }
                return
            }
            val restored = restoreLocked(context)
            LivingLog.log(
                "APP", "gps spoofing restore",
                mapOf("reason" to reason, "restored" to restored.toString()),
            )
            standing = when {
                !restored -> GpsSpoofPolicy.Standing.PROVIDER_FAILED
                Engine.gpsDesired(context).enabled ->
                    GpsSpoofPolicy.Standing.WAITING_CONNECTION
                else -> GpsSpoofPolicy.Standing.OFF
            }
        }
    }

    /**
     * Journal recovery at app open and session setup: a
     * journal standing with no live owner in this process
     * is a kill or crash leftover. Restore it; never adopt
     * a dead process's providers as this session's own.
     */
    fun recoverLeftover(context: Context, liveGen: Int) {
        synchronized(lock) { recoverLeftoverLocked(context, liveGen) }
    }

    private fun recoverLeftoverLocked(context: Context, liveGen: Int) {
        val journal = if (journalStanding(context)) {
            GpsSpoofPolicy.Journal.APPLIED
        } else {
            GpsSpoofPolicy.Journal.NONE
        }
        val owned = appliedIdentity != null && ownerGen == liveGen && liveGen != 0
        if (!GpsSpoofPolicy.recoveryNeeded(journal, owned)) return
        val journalBoot = runCatching {
            context.getSharedPreferences(SERVICE_PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_JOURNAL_BOOT, -1)
        }.getOrDefault(-1)
        val boot = bootCount(context)
        if (journalBoot >= 0 && boot >= 0 && journalBoot != boot) {
            // Test providers do not survive a reboot: the
            // journal alone is stale, clear it as restored.
            if (clearJournal(context)) {
                restoreOwed = false
                standing = if (Engine.gpsDesired(context).enabled) {
                    GpsSpoofPolicy.Standing.WAITING_CONNECTION
                } else {
                    GpsSpoofPolicy.Standing.OFF
                }
                return
            }
        }
        LivingLog.log("APP", "gps spoofing journal leftover, restoring real location")
        val restored = restoreLocked(context)
        if (restored) clearFailureLatchLocked()
        standing = when {
            !restored -> GpsSpoofPolicy.Standing.PROVIDER_FAILED
            Engine.gpsDesired(context).enabled ->
                GpsSpoofPolicy.Standing.WAITING_CONNECTION
            else -> GpsSpoofPolicy.Standing.OFF
        }
    }

    private fun clearFailureLatchLocked() {
        failedIdentity = null
        failedStanding = null
        failedDecisionStanding = null
        failedPoint = null
        failedAtMs = 0L
    }

    private fun latchFailureLocked() {
        failedAtMs = SystemClock.elapsedRealtime()
    }

    /** Pure latch verdict, unit-tested: retry once the latch has stood its bound. */
    internal fun latchRetryDue(failedAtMs: Long, nowMs: Long): Boolean =
        failedAtMs == 0L || nowMs - failedAtMs >= FAILURE_LATCH_RETRY_MS

    /**
     * Pure restore backoff, unit-tested: doubling from the
     * base retry, bounded at the cap, so a restore owed for
     * hours wakes the phone minutes apart, never every
     * thirty seconds forever and never unboundedly late.
     */
    internal fun restoreRetryDelayMs(attempt: Int): Long {
        var delay = RESTORE_RETRY_MS
        repeat(attempt.coerceIn(0, 10)) {
            delay = (delay * 2).coerceAtMost(RESTORE_RETRY_MAX_MS)
        }
        return delay
    }

    private fun clearLastSessionLocked() {
        lastSessionContext = null
        lastSessionConnected = false
        lastSessionHold = false
        lastSessionGen = 0
    }

    /**
     * Keep-last gap clock: starts at the first gap keep,
     * never pushed out by later ticks, and arms one expiry
     * re-judge so the bound lands even when no identity
     * tick arrives to notice it. Any proven keep, apply or
     * stand-down ends the gap.
     */
    private fun trackGapLocked(
        context: Context,
        desired: GpsSpoofPolicy.Desired,
        decision: GpsSpoofPolicy.Decision,
        connected: Boolean,
        blockingHold: Boolean,
        exitCountry: String,
    ) {
        val exitUnproven = desired.source ==
            GpsSpoofPolicy.Source.FOLLOW_EXIT &&
            CountryCoordinates.pointOf(
                exitCountry.trim().uppercase(),
            ) == null
        val gapKeep = decision.action == GpsSpoofPolicy.Action.KEEP &&
            (blockingHold || !connected || exitUnproven)
        if (!gapKeep) {
            gapSinceMs = 0L
            keepLastFuture?.cancel(false)
            keepLastFuture = null
            return
        }
        if (gapSinceMs == 0L) {
            gapSinceMs = SystemClock.elapsedRealtime()
        }
        if (keepLastFuture == null || keepLastFuture!!.isDone) {
            val remaining = (gapSinceMs + KEEP_LAST_BOUND_MS -
                SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            val appContext = context.applicationContext
            keepLastFuture = pusher.schedule(
                {
                    synchronized(lock) { keepLastFuture = null }
                    rejudgeStandingSession(appContext)
                },
                remaining, TimeUnit.MILLISECONDS,
            )
        }
    }

    /**
     * Location mode receiver: location off and on re-judge
     * at once instead of waiting for an identity tick that
     * may never come, so the standing line never claims
     * applied with fixes stopped, nor location-off after
     * the user turned location back on. One receiver for
     * the process, registered on first reconcile; the
     * broadcasts are system broadcasts, which a
     * not-exported receiver still receives.
     */
    /**
     * Re-judge from the standing session record with facts
     * read now, never the connected and hold snapshot from
     * when the timer or receiver was armed: a disconnect in
     * between must not be re-judged as still connected.
     * Phase OFF means no session stands whatever the
     * record says, so the no-session road owns it.
     */
    private fun rejudgeStandingSession(appContext: Context) {
        val snapshot = synchronized(lock) {
            lastSessionContext?.let { it to lastSessionGen }
        }
        if (snapshot == null || Engine.phase == Engine.Phase.OFF) {
            reconcileNoSession(appContext)
            return
        }
        reconcile(
            snapshot.first,
            sessionStanding = true,
            connected = Engine.phase == Engine.Phase.CONNECTED,
            blockingHold = Engine.blockingHold,
            gen = snapshot.second,
        )
    }

    private fun registerLocationReceiver(context: Context) {
        synchronized(lock) {
            if (locationReceiverRegistered) return
            locationReceiverRegistered = true
        }
        val appContext = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                rejudgeStandingSession(appContext)
            }
        }
        val filter = IntentFilter().apply {
            addAction(LocationManager.MODE_CHANGED_ACTION)
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(
                    receiver, filter, Context.RECEIVER_NOT_EXPORTED,
                )
            } else {
                appContext.registerReceiver(receiver, filter)
            }
        }.onFailure {
            synchronized(lock) { locationReceiverRegistered = false }
        }
    }

    // ---------------------------------------------------------- apply and restore

    private fun applyLocked(
        context: Context,
        decision: GpsSpoofPolicy.Decision,
        gen: Int,
    ) {
        val point = decision.point ?: return
        val identity = decision.identity ?: return
        // Journal first, committed: a kill between here and
        // the first provider add still leaves a named
        // leftover the next open restores.
        if (!writeJournal(context, identity, decision.country)) {
            standing = GpsSpoofPolicy.Standing.PROVIDER_FAILED
            failedIdentity = identity
            failedStanding = standing
            failedDecisionStanding = decision.standing
            failedPoint = decision.point
            latchFailureLocked()
            LivingLog.log("APP", "gps spoofing failed, journal not committed")
            return
        }
        val manager = locationManager(context)
        if (manager == null) {
            // The journal stands committed with nothing
            // applied by this call: a restore is owed and
            // retried, never left for the next open alone.
            standing = GpsSpoofPolicy.Standing.PROVIDER_FAILED
            failedIdentity = identity
            failedStanding = standing
            failedDecisionStanding = decision.standing
            failedPoint = decision.point
            latchFailureLocked()
            restoreOwed = true
            restoreRetryAttempts = 0
            scheduleRestoreRetry(context)
            LivingLog.log("APP", "gps spoofing failed, no location manager")
            return
        }
        try {
            // Replace in place, never remove-first: removing
            // both before adding either flashes the real
            // location on every point change. A name that
            // refuses re-add is removed and re-added alone.
            for (name in PROVIDERS) {
                try {
                    addProvider(manager, name)
                } catch (e: IllegalArgumentException) {
                    runCatching { manager.removeTestProvider(name) }
                    addProvider(manager, name)
                }
                manager.setTestProviderEnabled(name, true)
            }
            push(manager, point)
        } catch (e: SecurityException) {
            // The role was revoked or never landed between
            // the app-op read and the add. Clean up what may
            // stand, name the state, never fail the session.
            val cleaned = cleanupAfterFailureLocked(
                context, manager, identity,
                GpsSpoofPolicy.Standing.ROLE_REVOKED, decision.standing,
                decision.point,
            )
            LivingLog.log(
                "APP", "gps spoofing refused, mock role not held",
                mapOf("cleaned" to cleaned.toString()),
            )
            return
        } catch (e: Exception) {
            // A partial apply, one provider standing and the
            // other refused, is a restore owed when cleanup
            // cannot hand both names back: journal kept,
            // retry armed, standing named failed.
            val cleaned = cleanupAfterFailureLocked(
                context, manager, identity,
                GpsSpoofPolicy.Standing.PROVIDER_FAILED, decision.standing,
                decision.point,
            )
            LivingLog.log(
                "APP", "gps spoofing provider failed",
                mapOf(
                    "error" to e.javaClass.simpleName,
                    "cleaned" to cleaned.toString(),
                ),
            )
            return
        }
        appliedIdentity = identity
        appliedPoint = point
        appliedCountry = decision.country
        appliedPicked = identity == "picked"
        ownerGen = gen
        standing = decision.standing
        clearFailureLatchLocked()
        restoreOwed = false
        restoreRetryFuture?.cancel(false)
        restoreRetryFuture = null
        restoreRetryAttempts = 0
        if (decision.standing == GpsSpoofPolicy.Standing.LOCATION_OFF) {
            stopPushLoop()
        } else {
            startPushLoop(context, point)
        }
        // Source only: the exit country is location data
        // beside a spoofed point and stays out of the log.
        LivingLog.log(
            "APP", "gps spoofing applied",
            mapOf("source" to if (appliedPicked) "picked" else "follow"),
        )
    }

    /**
     * One failure cleanup for apply and push roads: hand
     * both names back, clear the journal only when they
     * went, latch the failure under its decision standing,
     * and when cleanup itself failed mark the restore owed
     * and arm its retry instead of orphaning a provider.
     * Returns whether cleanup completed.
     */
    private fun cleanupAfterFailureLocked(
        context: Context,
        manager: LocationManager,
        identity: String?,
        failureStanding: GpsSpoofPolicy.Standing,
        decisionStanding: GpsSpoofPolicy.Standing,
        point: GpsSpoofPolicy.Point? = null,
    ): Boolean {
        val cleaned = removeProviders(manager)
        if (cleaned) clearJournal(context)
        clearApplied()
        standing = failureStanding
        failedIdentity = identity
        failedStanding = failureStanding
        failedDecisionStanding = decisionStanding
        failedPoint = point
        latchFailureLocked()
        restoreOwed = !cleaned
        if (restoreOwed) {
            restoreRetryAttempts = 0
            scheduleRestoreRetry(context)
        } else {
            restoreRetryFuture?.cancel(false)
            restoreRetryFuture = null
            restoreRetryAttempts = 0
        }
        return cleaned
    }

    /** True when both providers are gone and the journal is cleared. */
    private fun restoreLocked(
        context: Context,
        fromRetry: Boolean = false,
    ): Boolean {
        if (!fromRetry) restoreRetryAttempts = 0
        stopPushLoop()
        val manager = locationManager(context)
        // A null manager proves nothing: not success.
        val removed = manager != null && removeProviders(manager)
        clearApplied()
        val done = removed && clearJournal(context)
        restoreOwed = !done
        if (done) {
            restoreRetryFuture?.cancel(false)
            restoreRetryFuture = null
            restoreRetryAttempts = 0
        } else {
            LivingLog.log("APP", "gps spoofing restore incomplete, journal kept, retry owed")
            scheduleRestoreRetry(context)
        }
        return done
    }

    /**
     * Restore owed is first-class: retry until the journal
     * clears, coalesced to one timer. With the mock role
     * gone removal refuses by contract and only re-granting
     * the role changes that, so role-gone retries are
     * bounded instead of waking the phone forever; the
     * journal and the owed flag stand, and the next
     * explicit restore, reconcile stand-down or app open
     * re-arms a fresh bounded round. With the role held a
     * failure is transient by shape and retries stand.
     */
    private fun scheduleRestoreRetry(context: Context) {
        if (restoreRetryFuture != null && !restoreRetryFuture!!.isDone) return
        if (!isMockApp(context) &&
            restoreRetryAttempts >= MAX_ROLE_GONE_RESTORE_RETRIES
        ) {
            LivingLog.log(
                "APP",
                "gps spoofing restore retry bounded, mock role gone, journal kept",
            )
            return
        }
        // Every attempt counts toward the backoff, role held
        // or not: the delay doubles to its bound instead of
        // a fixed thirty second wake for the whole outage.
        val delayMs = restoreRetryDelayMs(restoreRetryAttempts)
        restoreRetryAttempts++
        val appContext = context.applicationContext
        restoreRetryFuture = pusher.schedule(
            {
                synchronized(lock) {
                    restoreRetryFuture = null
                    if (restoreOwed) {
                        val restored = restoreLocked(
                            appContext, fromRetry = true,
                        )
                        if (restored) clearFailureLatchLocked()
                        standing = when {
                            restored &&
                                Engine.gpsDesired(appContext).enabled ->
                                GpsSpoofPolicy.Standing.WAITING_CONNECTION
                            restored -> GpsSpoofPolicy.Standing.OFF
                            else -> GpsSpoofPolicy.Standing.PROVIDER_FAILED
                        }
                    }
                }
            },
            delayMs, TimeUnit.MILLISECONDS,
        )
    }

    private fun locationEnabled(context: Context): Boolean = runCatching {
        locationManager(context)?.isLocationEnabled ?: true
    }.getOrDefault(true)

    private fun clearApplied() {
        gapSinceMs = 0L
        keepLastFuture?.cancel(false)
        keepLastFuture = null
        appliedIdentity = null
        appliedPoint = null
        appliedCountry = ""
        appliedPicked = false
        ownerGen = 0
    }

    private fun removeProviders(manager: LocationManager): Boolean {
        var allGone = true
        for (name in PROVIDERS) {
            // A provider that never stood throws here; that
            // is already the restored state, not a failure.
            // Only a SecurityException with the role gone is
            // ambiguous, and the journal then stays for the
            // next open instead of claiming a restore.
            try {
                manager.removeTestProvider(name)
            } catch (e: SecurityException) {
                allGone = false
            } catch (e: Exception) {
                // IllegalArgumentException: no such test
                // provider. Gone is gone.
            }
        }
        return allGone
    }

    private fun addProvider(manager: LocationManager, name: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val properties = ProviderProperties.Builder()
                .setHasNetworkRequirement(false)
                .setHasSatelliteRequirement(false)
                .setHasCellRequirement(false)
                .setHasMonetaryCost(false)
                .setHasAltitudeSupport(true)
                .setHasSpeedSupport(true)
                .setHasBearingSupport(true)
                .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                .setAccuracy(ProviderProperties.ACCURACY_FINE)
                .build()
            manager.addTestProvider(name, properties)
        } else {
            @Suppress("DEPRECATION")
            manager.addTestProvider(
                name,
                false, false, false, false,
                true, true, true,
                Criteria.POWER_LOW, Criteria.ACCURACY_FINE,
            )
        }
    }

    // ---------------------------------------------------------- push loop

    private fun startPushLoop(context: Context, point: GpsSpoofPolicy.Point) {
        stopPushLoop()
        val generation = ++pushGeneration
        val appContext = context.applicationContext
        pushFuture = pusher.scheduleWithFixedDelay(
            {
                synchronized(lock) {
                    if (generation != pushGeneration) return@synchronized
                    if (appliedPoint != point) return@synchronized
                    val manager = locationManager(appContext) ?: return@synchronized
                    try {
                        push(manager, point)
                    } catch (e: SecurityException) {
                        // Role revoked mid session: stop, try
                        // to hand the names back, name it.
                        // Never a silent failing loop. A cleanup
                        // that fails is a restore owed, retried
                        // on the bounded road.
                        stopPushLoop()
                        val cleaned = cleanupAfterFailureLocked(
                            appContext, manager, appliedIdentity,
                            GpsSpoofPolicy.Standing.ROLE_REVOKED,
                            GpsSpoofPolicy.Standing.APPLIED,
                            appliedPoint,
                        )
                        LivingLog.log(
                            "APP", "gps spoofing role revoked while applied",
                            mapOf("cleaned" to cleaned.toString()),
                        )
                    } catch (e: Exception) {
                        stopPushLoop()
                        val cleaned = cleanupAfterFailureLocked(
                            appContext, manager, appliedIdentity,
                            GpsSpoofPolicy.Standing.PROVIDER_FAILED,
                            GpsSpoofPolicy.Standing.APPLIED,
                            appliedPoint,
                        )
                        LivingLog.log(
                            "APP", "gps spoofing push failed",
                            mapOf(
                                "error" to e.javaClass.simpleName,
                                "cleaned" to cleaned.toString(),
                            ),
                        )
                    }
                }
            },
            PUSH_INTERVAL_MS, PUSH_INTERVAL_MS, TimeUnit.MILLISECONDS,
        )
    }

    private fun stopPushLoop() {
        pushGeneration++
        pushFuture?.cancel(false)
        pushFuture = null
    }

    /**
     * One complete location object per provider. Accuracy
     * is deliberately modest: the point is a capital or a
     * user pick, not a measured fix, and the settings text
     * does not claim more. Speed and bearing stand at zero:
     * the phone is not moving. No jitter, the founded
     * fixed point.
     */
    private fun push(manager: LocationManager, point: GpsSpoofPolicy.Point) {
        // One shared timestamp pair for both providers, so
        // gps and network never disagree about when.
        val wallMs = System.currentTimeMillis()
        val elapsedNs = SystemClock.elapsedRealtimeNanos()
        for (name in PROVIDERS) {
            val location = Location(name).apply {
                latitude = point.latitude
                longitude = point.longitude
                altitude = 0.0
                speed = 0f
                bearing = 0f
                accuracy = ACCURACY_METERS
                time = wallMs
                elapsedRealtimeNanos = elapsedNs
                verticalAccuracyMeters = ACCURACY_METERS
                speedAccuracyMetersPerSecond = 0.1f
                bearingAccuracyDegrees = 1f
            }
            manager.setTestProviderLocation(name, location)
        }
    }

    private fun locationManager(context: Context): LocationManager? =
        runCatching {
            context.getSystemService(LocationManager::class.java)
        }.getOrNull()

    // ---------------------------------------------------------- journal

    private fun journalStanding(context: Context): Boolean = runCatching {
        // Presence is the journal, not the boolean's value: a
        // wrong-typed or false-valued leftover key still names
        // providers a dead process may have left standing, and
        // reading it as no journal would orphan them unnamed.
        // Only clearJournal removing the key ends the journal.
        context.getSharedPreferences(SERVICE_PREFS, Context.MODE_PRIVATE)
            .contains(KEY_JOURNAL_APPLIED)
    }.getOrDefault(false)

    private fun writeJournal(context: Context, identity: String, country: String): Boolean {
        // Committed, not applied, the persistDesiredVpnMode
        // precedent: the kill this survives can land at any
        // moment after the first provider add. Identity and
        // country only, never coordinates.
        return runCatching {
            context.getSharedPreferences(SERVICE_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_JOURNAL_APPLIED, true)
                .putString(KEY_JOURNAL_IDENTITY, identity)
                .putString(KEY_JOURNAL_COUNTRY, country)
                .putString(KEY_JOURNAL_PROVIDERS, PROVIDERS.joinToString(","))
                .putInt(KEY_JOURNAL_BOOT, bootCount(context))
                .commit()
        }.getOrDefault(false)
    }

    private fun bootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    private fun clearJournal(context: Context): Boolean = runCatching {
        context.getSharedPreferences(SERVICE_PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_JOURNAL_APPLIED)
            .remove(KEY_JOURNAL_IDENTITY)
            .remove(KEY_JOURNAL_COUNTRY)
            .remove(KEY_JOURNAL_PROVIDERS)
            .remove(KEY_JOURNAL_BOOT)
            .commit()
    }.getOrDefault(false)

    private val PROVIDERS = listOf(
        LocationManager.GPS_PROVIDER,
        LocationManager.NETWORK_PROVIDER,
    )

    private const val PUSH_INTERVAL_MS = 2_000L
    private const val ACCURACY_METERS = 50f
    private const val SERVICE_PREFS = "wayout_service"
    private const val KEY_JOURNAL_APPLIED = "gps_journal_applied"
    private const val KEY_JOURNAL_IDENTITY = "gps_journal_identity"
    private const val KEY_JOURNAL_COUNTRY = "gps_journal_country"
    private const val KEY_JOURNAL_PROVIDERS = "gps_journal_providers"
    private const val KEY_JOURNAL_BOOT = "gps_journal_boot"
    private const val RESTORE_RETRY_MS = 30_000L
    private const val RESTORE_RETRY_MAX_MS = 5L * 60 * 1000
    private const val FAILURE_LATCH_RETRY_MS = 60_000L
    private const val MAX_ROLE_GONE_RESTORE_RETRIES = 5
    // Keep-last bridge bound: switch and recovery gaps are
    // seconds; a minute unproven is a terminal state.
    private const val KEEP_LAST_BOUND_MS = 60_000L
}
