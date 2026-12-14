package app.wayout

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import app.wayout.engine.LivingLog

/**
 * Screen-off reliability (user report 2026-12-14): HyperOS and
 * other vendor battery managers freeze the app with the screen
 * off, the tunnel dies quietly and the LAN proxy stops serving
 * other phones. A foreground service alone does not prevent
 * CPU suspend or vendor freezing; the founded road is the
 * battery-optimization exemption plus vendor settings, never a
 * permanent wake lock for the whole session (PattNG and
 * ZedSecure hold none; Hiddify requests the exemption, sing-box
 * declares the same permission).
 *
 * Copied roads, named: the direct exemption request is
 * Hiddify's PlatformSettingsHandler
 * (ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS with the package
 * URI, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS permission in the
 * manifest); the fallback chain and the unknown-reads-exempt
 * rule are ZedSecure's AndroidPlatform
 * (ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, then app
 * details, then system settings; isIgnoringBatteryOptimizations
 * defaults true on failure so the user is never nagged on a
 * guess). The resume recheck is ZedSecure's SettingsScreen
 * LifecycleEventEffect ON_RESUME, adapted to MainActivity.
 * Vendor autostart screens have no public API to query or
 * grant, so nothing here claims they are set.
 *
 * HyperOS distinction (user device proof 2026-12-14, entry
 * still shown after setting No restrictions): Xiaomi's
 * per-app Battery saver No restrictions is PowerKeeper
 * policy, separate from the AOSP Doze whitelist that
 * isIgnoringBatteryOptimizations reads, so the standard API
 * alone stays false and the entry never hides. PowerKeeper
 * writes every No restrictions app into the hidden
 * Settings.System list MILLET_NO_RESTRICT_APP, which the
 * HyperOS freezer checks before freezing an app; reading
 * that comma-separated list needs no privilege (copied from
 * qhsailing/vigil SettingsGuard and PackageList, read
 * 2026-12-14). The entry therefore hides when either road
 * stands: AOSP exemption or Xiaomi no-restrict listing.
 * Diagnostics log both facts separately so a screen-off
 * failure still names its exact layer.
 */
object BatteryReliability {

    private const val XIAOMI_NO_RESTRICT_KEY = "MILLET_NO_RESTRICT_APP"

    private fun isXiaomiFamily(): Boolean {
        val maker = Build.MANUFACTURER.lowercase()
        val brand = Build.BRAND.lowercase()
        return listOf("xiaomi", "redmi", "poco").any {
            maker.contains(it) || brand.contains(it)
        }
    }

    /** AOSP Doze whitelist fact alone. Unknown reads exempt: never nag on a guess. */
    fun isAospExempt(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(PowerManager::class.java)
            ?: return@runCatching true
        pm.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(true)

    /**
     * Xiaomi PowerKeeper No restrictions fact alone: true when
     * WayOut is listed in MILLET_NO_RESTRICT_APP, false when
     * the list is readable and omits it or this is not a
     * Xiaomi-family phone, null when the list is absent or
     * unreadable on this ROM.
     */
    fun isXiaomiNoRestrict(context: Context): Boolean? {
        if (!isXiaomiFamily()) return false
        val raw = runCatching {
            Settings.System.getString(context.contentResolver, XIAOMI_NO_RESTRICT_KEY)
        }.getOrNull() ?: return null
        return raw.split(",").any { it.trim() == context.packageName }
    }

    /** True when either exemption road stands, so the settings entry hides. */
    fun isUnrestricted(context: Context): Boolean =
        isAospExempt(context) || isXiaomiNoRestrict(context) == true

    /**
     * Send the user to the battery screen that sets no
     * restriction, on every vendor: the direct exemption
     * dialog first (Hiddify), then the optimization list, app
     * details and system settings (ZedSecure). Each candidate
     * that throws or resolves to nothing falls through; the
     * road that opened is logged so a vendor quirk is a fact
     * in the next diagnosis, not a guess.
     */
    fun openBatterySettings(activity: Activity) {
        // On Xiaomi-family phones the screen the user knows
        // as No restrictions is PowerKeeper's per-app battery
        // saver page (community-founded component, package
        // name and label extras); it leads, and the standard
        // roads below remain the fallback when the component
        // is absent or refuses. Everywhere else the direct
        // exemption dialog leads exactly as before.
        val xiaomiRoad = if (isXiaomiFamily()) listOf(
            "xiaomi-powerkeeper" to Intent().apply {
                component = ComponentName(
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                )
                putExtra("package_name", activity.packageName)
                putExtra(
                    "package_label",
                    activity.applicationInfo.loadLabel(activity.packageManager).toString(),
                )
            },
        ) else emptyList()
        val candidates = xiaomiRoad + listOf(
            "direct-request" to Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${activity.packageName}"),
            ),
            "optimization-list" to Intent(
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            ),
            "app-details" to Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", activity.packageName, null),
            ),
            "system-settings" to Intent(Settings.ACTION_SETTINGS),
        )
        for ((road, intent) in candidates) {
            val opened = runCatching { activity.startActivity(intent) }.isSuccess
            if (opened) {
                LivingLog.log(
                    "APP", "battery settings opened",
                    mapOf("road" to road, "manufacturer" to Build.MANUFACTURER),
                )
                return
            }
        }
        LivingLog.log("APP", "battery settings: no road opened on this ROM")
    }

    /**
     * The power facts Android exposes, for the living log at
     * session start and on screen-on: which layer could pause
     * WayOut (vendor policy, background restriction, power
     * saver, Doze) is read from these, never inferred from
     * symptoms alone.
     */
    fun diagnostics(context: Context): Map<String, String> {
        val pm = context.getSystemService(PowerManager::class.java)
        val am = context.getSystemService(ActivityManager::class.java)
        val fields = linkedMapOf(
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "sdk" to Build.VERSION.SDK_INT.toString(),
            "batteryUnrestricted" to isUnrestricted(context).toString(),
            "batteryAospExempt" to isAospExempt(context).toString(),
            "batteryXiaomiNoRestrict" to
                (isXiaomiNoRestrict(context)?.toString() ?: "unknown"),
            "backgroundRestricted" to runCatching {
                am?.isBackgroundRestricted?.toString() ?: "unknown"
            }.getOrDefault("unknown"),
            "powerSave" to runCatching {
                pm?.isPowerSaveMode?.toString() ?: "unknown"
            }.getOrDefault("unknown"),
            "deviceIdle" to runCatching {
                pm?.isDeviceIdleMode?.toString() ?: "unknown"
            }.getOrDefault("unknown"),
            "standbyBucket" to runCatching {
                val usm = context.getSystemService(UsageStatsManager::class.java)
                usm?.appStandbyBucket?.toString() ?: "unknown"
            }.getOrDefault("unknown"),
        )
        return fields
    }

    /**
     * Why the previous process ended, when Android recorded it
     * (ApplicationExitInfo, API 30+): separates a vendor kill
     * or freezer exit from a crash or a user stop, so the next
     * screen-off report names its layer exactly.
     */
    fun previousExit(context: Context): Map<String, String>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val am = context.getSystemService(ActivityManager::class.java)
                ?: return@runCatching null
            val exit = am.getHistoricalProcessExitReasons(context.packageName, 0, 1)
                .firstOrNull() ?: return@runCatching null
            mapOf(
                "reason" to exitReasonName(exit.reason),
                "status" to exit.status.toString(),
                "process" to exit.processName,
                "importance" to exit.importance.toString(),
                "timestampMs" to exit.timestamp.toString(),
                "description" to (exit.description ?: ""),
            )
        }.getOrNull()
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "unknown"
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit-self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low-memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash-native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "init-failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission-change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive-resource"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user-requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user-stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency-died"
        ApplicationExitInfo.REASON_OTHER -> "other"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        else -> "reason-$reason"
    }
}
