// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.app.AppOpsManager
import android.content.Context
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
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
    private var pushFuture: ScheduledFuture<*>? = null
    private var pushGeneration: Int = 0
    private var failedIdentity: String? = null
    private var failedStanding: GpsSpoofPolicy.Standing? = null
    private var restoreOwed: Boolean = false
    private var restoreRetryFuture: ScheduledFuture<*>? = null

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
    fun reconcile(
        context: Context,
        sessionStanding: Boolean,
        connected: Boolean,
        blockingHold: Boolean,
        gen: Int,
    ) {
        synchronized(lock) {
            // Owner generation guard inside the lock: a
            // queued reconcile from a dead session never
            // touches a newer session's providers.
            if (gen != 0 && ownerGen > gen) return
            val desired = Engine.gpsDesired(context)
            val decision = GpsSpoofPolicy.decide(
                desired,
                GpsSpoofPolicy.Facts(
                    sessionStanding = sessionStanding,
                    connected = connected,
                    blockingHold = blockingHold,
                    exitCountry = Engine.exitCountry,
                    mockRoleHeld = isMockApp(context),
                    appliedIdentity = appliedIdentity,
                    appliedPoint = appliedPoint,
                    locationEnabled = locationEnabled(context),
                    proxyOrSplit = !Engine.isVpnMode(context) ||
                        Engine.perAppEnabled(context),
                ),
            )
            when (decision.action) {
                GpsSpoofPolicy.Action.KEEP -> {
                    standing = decision.standing
                    ownerGen = gen
                    failedIdentity = null
                    failedStanding = null
                    // KEEP liveness: a dead push loop restarts
                    // instead of a standing claim with no fixes.
                    val point = decision.point
                    if (point != null &&
                        (pushFuture == null || pushFuture!!.isDone)
                    ) {
                        startPushLoop(context, point)
                    }
                }
                GpsSpoofPolicy.Action.APPLY -> {
                    // Failure latch: the same identity failing
                    // the same way does not churn providers on
                    // every identity noise tick. A changed
                    // identity, role or toggle clears it.
                    if (failedIdentity == decision.identity &&
                        failedStanding != null
                    ) {
                        standing = failedStanding!!
                    } else {
                        applyLocked(context, decision, gen)
                    }
                }
                GpsSpoofPolicy.Action.RESTORE -> {
                    val restored = restoreLocked(context)
                    standing = if (restored) {
                        decision.standing
                    } else {
                        GpsSpoofPolicy.Standing.PROVIDER_FAILED
                    }
                }
                GpsSpoofPolicy.Action.NONE -> standing = decision.standing
            }
        }
    }

    /** No session stands: spoofing cannot stand either. */
    fun reconcileNoSession(context: Context) {
        synchronized(lock) {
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
                    proxyOrSplit = !Engine.isVpnMode(context) ||
                        Engine.perAppEnabled(context),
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
                    locationManager(context)?.let { removeProviders(it) }
                }
                // A leftover journal with nothing applied in
                // this process is the crash road.
                recoverLeftoverLocked(context, liveGen = 0)
                if (standing == GpsSpoofPolicy.Standing.APPLIED) {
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
        standing = when {
            !restored -> GpsSpoofPolicy.Standing.PROVIDER_FAILED
            Engine.gpsDesired(context).enabled ->
                GpsSpoofPolicy.Standing.WAITING_CONNECTION
            else -> GpsSpoofPolicy.Standing.OFF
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
            LivingLog.log("APP", "gps spoofing failed, journal not committed")
            return
        }
        val manager = locationManager(context)
        if (manager == null) {
            standing = GpsSpoofPolicy.Standing.PROVIDER_FAILED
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
            val cleaned = removeProviders(manager)
            if (cleaned) clearJournal(context)
            clearApplied()
            standing = GpsSpoofPolicy.Standing.ROLE_REVOKED
            failedIdentity = identity
            failedStanding = standing
            LivingLog.log(
                "APP", "gps spoofing refused, mock role not held",
                mapOf("cleaned" to cleaned.toString()),
            )
            return
        } catch (e: Exception) {
            val cleaned = removeProviders(manager)
            if (cleaned) clearJournal(context)
            clearApplied()
            standing = GpsSpoofPolicy.Standing.PROVIDER_FAILED
            failedIdentity = identity
            failedStanding = standing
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
        failedIdentity = null
        failedStanding = null
        restoreOwed = false
        startPushLoop(context, point)
        LivingLog.log(
            "APP", "gps spoofing applied",
            mapOf(
                "source" to if (appliedPicked) "picked" else "follow",
                "country" to decision.country,
            ),
        )
    }

    /** True when both providers are gone and the journal is cleared. */
    private fun restoreLocked(context: Context): Boolean {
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
        } else {
            LivingLog.log("APP", "gps spoofing restore incomplete, journal kept, retry owed")
            scheduleRestoreRetry(context)
        }
        return done
    }

    /** Restore owed is first-class: retry until the journal clears, coalesced to one timer. */
    private fun scheduleRestoreRetry(context: Context) {
        if (restoreRetryFuture != null && !restoreRetryFuture!!.isDone) return
        val appContext = context.applicationContext
        restoreRetryFuture = pusher.schedule(
            {
                synchronized(lock) {
                    restoreRetryFuture = null
                    if (restoreOwed && appliedIdentity == null) {
                        val restored = restoreLocked(appContext)
                        if (restored) {
                            standing = if (Engine.gpsDesired(appContext).enabled) {
                                GpsSpoofPolicy.Standing.WAITING_CONNECTION
                            } else {
                                GpsSpoofPolicy.Standing.OFF
                            }
                        }
                    }
                }
            },
            RESTORE_RETRY_MS, TimeUnit.MILLISECONDS,
        )
    }

    private fun locationEnabled(context: Context): Boolean = runCatching {
        locationManager(context)?.isLocationEnabled ?: true
    }.getOrDefault(true)

    private fun clearApplied() {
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
                        // Never a silent failing loop.
                        stopPushLoop()
                        val cleaned = removeProviders(manager)
                        if (cleaned) clearJournal(appContext)
                        clearApplied()
                        standing = GpsSpoofPolicy.Standing.ROLE_REVOKED
                        LivingLog.log(
                            "APP", "gps spoofing role revoked while applied",
                            mapOf("cleaned" to cleaned.toString()),
                        )
                    } catch (e: Exception) {
                        stopPushLoop()
                        val cleaned = removeProviders(manager)
                        if (cleaned) clearJournal(appContext)
                        clearApplied()
                        standing = GpsSpoofPolicy.Standing.PROVIDER_FAILED
                        LivingLog.log(
                            "APP", "gps spoofing push failed",
                            mapOf("error" to e.javaClass.simpleName),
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
}
