// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.safeBoolean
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
 * grant, so nothing here claims they are set. The vendor
 * component table is copied from judemanutd/AutoStarter
 * AutoStartPermissionHelper.kt (read 2026-12-16), adapted:
 * manufacturer and brand both classify (realme rides the
 * ColorOS road, iQOO the vivo road), every candidate is
 * tried in order and falls through on failure. Road order
 * is BatteryRoadPolicy: the standard AOSP dialog leads,
 * because it flips the fact the banner reads; vendor
 * autostart and sleeping-app screens are a separate,
 * unreadable protection and stay fallbacks. Vendor-first
 * made users approve a vendor switch while the banner
 * stayed (user report 2026-12-20), and Samsung's copied
 * vendor BatteryActivity can open an empty screen before
 * the working standard dialog. Xiaomi alone leads with
 * its vendor page on the first visit, because that page
 * sets the readable MILLET_NO_RESTRICT_APP fact; if the
 * banner still stands after it, the next tap alternates
 * to the standard dialog instead of looping one screen.
 * The Xiaomi per-app battery page is qhsailing/vigil
 * HyperOsSettings.openBatterySettings (read 2026-12-16):
 * com.miui.securitycenter PowerDetailActivity with
 * package_name, package_label and uid extras, the page
 * HyperOS 2 exposes as Battery, then the app-manager
 * details page, then the standard roads.
 *
 * Older Android: the AOSP exemption API exists since
 * API 23, so detection itself is old-Android safe. The
 * diagnostics facts that arrived later are guarded by
 * their exact API levels (background restriction and
 * standby bucket API 28, previous-exit API 30) and read
 * unknown below them instead of touching a missing
 * method. The app floor itself stays minSdk 29: the
 * bundled Aether, AndroidLibXrayLite and Zeptun native
 * libraries carry Android API 29 in their ELF notes, and
 * VpnService.Builder.setMetered plus isAlwaysOn and
 * isLockdownEnabled are API 29, so an Android 8 claim
 * would be false until the cores are rebuilt for API 26
 * and proven on such a device.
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

    // ---------------------------------------------------------- vendor classification and exemption facts
    // Read-only facts first: AOSP Doze whitelist and Xiaomi
    // PowerKeeper No restrictions are separate switches, and
    // either one standing hides the settings entry. Unknown
    // reads exempt, so the user is never nagged on a guess.
    private fun vendorFamily(): String {
        val maker = Build.MANUFACTURER.lowercase()
        val brand = Build.BRAND.lowercase()
        fun anyOf(vararg names: String): Boolean =
            names.any { maker.contains(it) || brand.contains(it) }
        return when {
            anyOf("xiaomi", "redmi", "poco") -> "xiaomi"
            anyOf("huawei") -> "huawei"
            anyOf("honor") -> "honor"
            anyOf("oppo", "realme") -> "oppo"
            anyOf("vivo", "iqoo") -> "vivo"
            anyOf("samsung") -> "samsung"
            anyOf("oneplus") -> "oneplus"
            anyOf("asus") -> "asus"
            anyOf("nokia", "hmd") -> "nokia"
            anyOf("letv", "leeco") -> "letv"
            else -> "other"
        }
    }

    private fun isXiaomiFamily(): Boolean = vendorFamily() == "xiaomi"

    /**
     * AOSP Doze whitelist fact alone. Named skip: unknown
     * reads exempt, never nag on a guess, as ordered. The
     * diagnostics line carries the same fact so a screen-off
     * failure still names its layer.
     */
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
        // Bounded scan, no split of an unbounded system
        // list into a string array on every banner check.
        if (raw.length > 65_536) return null
        return raw.split(",").any { it.trim() == context.packageName }
    }

    /** True when either exemption road stands, so the settings entry hides. */
    fun isUnrestricted(context: Context): Boolean =
        !BatteryRoadPolicy.bannerVisible(
            isAospExempt(context),
            isXiaomiNoRestrict(context),
        )

    // ---------------------------------------------------------- settings roads
    // Standard AOSP exemption first (BatteryRoadPolicy),
    // vendor screens as fallbacks, Xiaomi first visit the
    // one vendor-led exception. Opening a screen proves
    // nothing about the switch inside it; the entry hides
    // only when a fact above reads unrestricted.
    /**
     * Send the user to the battery screen that sets no
     * restriction, on every vendor: the direct exemption
     * dialog first (Hiddify), then the optimization list,
     * app details and system settings (ZedSecure), with
     * the AutoStarter vendor table as fallback. Xiaomi's
     * first visit leads with its PowerKeeper page (vigil)
     * because that switch is readable back. Each candidate
     * that throws, resolves to nothing, or names a
     * non-exported vendor activity falls through; the road
     * that opened is logged so a vendor quirk is a fact in
     * the next diagnosis, not a guess.
     */
    fun openBatterySettings(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val family = vendorFamily()
        val prefs = activity.getSharedPreferences("wayout_prefs", Context.MODE_PRIVATE)
        val vendorRoadOpenedKey = "battery_vendor_road_opened_$family"
        val vendorRoadOpened = prefs.safeBoolean(vendorRoadOpenedKey, false)
        val vendorRoads = vendorCandidates(activity, family)
        val standardRoads = listOf(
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
        // BatteryRoadPolicy owns the order and its reasons:
        // standard dialog first, Samsung never vendor-led,
        // Xiaomi vendor-led only until that page has opened
        // once without the banner clearing.
        val candidates = when (
            BatteryRoadPolicy.roadOrder(family, vendorRoadOpened)
        ) {
            BatteryRoadPolicy.RoadOrder.VENDOR_FIRST ->
                vendorRoads + standardRoads
            BatteryRoadPolicy.RoadOrder.STANDARD_FIRST ->
                standardRoads + vendorRoads
        }
        for ((road, intent) in candidates) {
            // Explicit vendor components are undocumented and
            // move between ROMs: a missing or non-exported
            // activity is skipped before launch, not opened
            // into a dead end. Standard implicit roads keep
            // the founded try-and-fall-through shape.
            if (road.startsWith("vendor-") && !vendorRoadResolves(activity, intent)) {
                continue
            }
            val opened = runCatching { activity.startActivity(intent) }.isSuccess
            if (opened) {
                val stateCommitted = when {
                    family == "xiaomi" -> {
                        // Alternate Xiaomi taps while the banner
                        // stands: vendor page, standard dialog,
                        // vendor page. Either approval that the
                        // facts can read hides the banner first.
                        prefs.edit()
                            .putBoolean(
                                vendorRoadOpenedKey,
                                road.startsWith("vendor-"),
                            )
                            .commit()
                    }
                    road.startsWith("vendor-") ->
                        prefs.edit()
                            .putBoolean(vendorRoadOpenedKey, true)
                            .commit()
                    else -> true
                }
                if (!stateCommitted) {
                    // The alternation state did not land on
                    // disk: the next tap may repeat this road
                    // after a process death. Named, not silent.
                    LivingLog.log(
                        "APP",
                        "battery settings road state commit failed",
                        mapOf("road" to road, "family" to family),
                    )
                }
                LivingLog.log(
                    "APP", "battery settings opened",
                    mapOf(
                        "road" to road,
                        "family" to family,
                    ),
                )
                return
            }
        }
        LivingLog.log("APP", "battery settings: no road opened on this ROM")
    }

    private fun vendorRoadResolves(activity: Activity, intent: Intent): Boolean =
        runCatching {
            val info = activity.packageManager.resolveActivity(intent, 0)
            info?.activityInfo?.exported == true
        }.getOrDefault(false)

    private fun componentIntent(
        road: String,
        packageName: String,
        className: String,
    ): Pair<String, Intent> = road to Intent().apply {
        component = ComponentName(packageName, className)
        addCategory(Intent.CATEGORY_DEFAULT)
    }

    // ---------------------------------------------------------- vendor component table
    // Copied candidate intents per family, tried in order,
    // each falling through on failure. OEM battery managers
    // (HyperOS above all) freeze screen-off sessions the
    // foreground service alone cannot protect.
    private fun vendorCandidates(
        activity: Activity,
        family: String,
    ): List<Pair<String, Intent>> = when (family) {
        "xiaomi" -> listOf(
            "vendor-xiaomi-power-detail" to Intent().apply {
                component = ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.powercenter.legacypowerrank.PowerDetailActivity",
                )
                putExtra("package_name", activity.packageName)
                putExtra(
                    "package_label",
                    activity.applicationInfo.loadLabel(activity.packageManager).toString(),
                )
                putExtra("uid", activity.applicationInfo.uid)
            },
            "vendor-xiaomi-app-details" to Intent(
                "miui.intent.action.APP_MANAGER_APPLICATION_DETAIL",
            ).apply {
                component = ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.appmanager.ApplicationsDetailsActivity",
                )
                putExtra("package_name", activity.packageName)
                putExtra(
                    "miui.intent.extra.USER_ID",
                    android.os.Process.myUid() / 100000,
                )
            },
            componentIntent(
                "vendor-xiaomi-autostart",
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            ),
        )
        "huawei" -> listOf(
            componentIntent(
                "vendor-huawei-startup",
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
            componentIntent(
                "vendor-huawei-protect",
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.optimize.process.ProtectActivity",
            ),
        )
        "honor" -> listOf(
            componentIntent(
                "vendor-honor-protect",
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.optimize.process.ProtectActivity",
            ),
            componentIntent(
                "vendor-honor-startup",
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
        )
        "oppo" -> listOf(
            componentIntent(
                "vendor-oppo-startup",
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            ),
            componentIntent(
                "vendor-oppo-safe-startup",
                "com.oppo.safe",
                "com.oppo.safe.permission.startup.StartupAppListActivity",
            ),
            componentIntent(
                "vendor-oppo-startup-app",
                "com.coloros.safecenter",
                "com.coloros.safecenter.startupapp.StartupAppListActivity",
            ),
        )
        "vivo" -> listOf(
            componentIntent(
                "vendor-vivo-whitelist",
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
            ),
            componentIntent(
                "vendor-vivo-bg-startup",
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            ),
            componentIntent(
                "vendor-vivo-bg-startup-manager",
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            ),
        )
        "samsung" -> listOf(
            componentIntent(
                "vendor-samsung-battery",
                "com.samsung.android.lool",
                "com.samsung.android.sm.ui.battery.BatteryActivity",
            ),
            componentIntent(
                "vendor-samsung-checkable-apps",
                "com.samsung.android.lool",
                "com.samsung.android.sm.battery.ui.usage.CheckableAppListActivity",
            ),
            componentIntent(
                "vendor-samsung-battery-ui",
                "com.samsung.android.lool",
                "com.samsung.android.sm.battery.ui.BatteryActivity",
            ),
        )
        "oneplus" -> listOf(
            componentIntent(
                "vendor-oneplus-chain-launch",
                "com.oneplus.security",
                "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
            ),
            "vendor-oneplus-background-optimize" to Intent(
                "com.android.settings.action.BACKGROUND_OPTIMIZE",
            ).addCategory(Intent.CATEGORY_DEFAULT),
            // Newer OnePlus runs ColorOS, so its road follows.
            componentIntent(
                "vendor-oneplus-coloros-startup",
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            ),
        )
        "asus" -> listOf(
            componentIntent(
                "vendor-asus-power-saver",
                "com.asus.mobilemanager",
                "com.asus.mobilemanager.powersaver.PowerSaverSettings",
            ),
            componentIntent(
                "vendor-asus-autostart",
                "com.asus.mobilemanager",
                "com.asus.mobilemanager.autostart.AutoStartActivity",
            ),
        )
        "nokia" -> listOf(
            componentIntent(
                "vendor-nokia-power-saver",
                "com.evenwell.powersaving.g3",
                "com.evenwell.powersaving.g3.exception.PowerSaverExceptionActivity",
            ),
        )
        "letv" -> listOf(
            componentIntent(
                "vendor-letv-autoboot",
                "com.letv.android.letvsafe",
                "com.letv.android.letvsafe.AutobootManageActivity",
            ),
        )
        else -> emptyList()
    }

    // ---------------------------------------------------------- diagnostics
    // Power facts and previous-exit reason for the living log:
    // a screen-off death must name its layer (vendor freezer,
    // Doze, crash, user stop) from evidence, not symptoms.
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
        // Vendor family and SDK name the layer; the exact
        // manufacturer and model are device identity the
        // exported log does not need.
        val fields = linkedMapOf(
            "sdk" to Build.VERSION.SDK_INT.toString(),
            "batteryUnrestricted" to isUnrestricted(context).toString(),
            "batteryAospExempt" to isAospExempt(context).toString(),
            "batteryXiaomiNoRestrict" to
                (isXiaomiNoRestrict(context)?.toString() ?: "unknown"),
            "backgroundRestricted" to if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            ) {
                runCatching {
                    am?.isBackgroundRestricted?.toString() ?: "unknown"
                }.getOrDefault("unknown")
            } else {
                "unknown"
            },
            "powerSave" to runCatching {
                pm?.isPowerSaveMode?.toString() ?: "unknown"
            }.getOrDefault("unknown"),
            "deviceIdle" to runCatching {
                pm?.isDeviceIdleMode?.toString() ?: "unknown"
            }.getOrDefault("unknown"),
            "standbyBucket" to if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            ) {
                runCatching {
                    val usm = context.getSystemService(UsageStatsManager::class.java)
                    usm?.appStandbyBucket?.toString() ?: "unknown"
                }.getOrDefault("unknown")
            } else {
                "unknown"
            },
            "batteryVendorFamily" to vendorFamily(),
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
            // Process filter: the history holds every
            // process of the package, and a secondary
            // process exit is not the main process death
            // this diagnosis names. Fetch a bounded window
            // and take the newest main-process record.
            val exits = am.getHistoricalProcessExitReasons(
                context.packageName, 0, 10,
            )
            val exitIndex = mainProcessExitIndex(
                exits.map { it.processName }, context.packageName,
            ) ?: return@runCatching null
            val exit = exits[exitIndex]
            // Reason, status and importance name the layer.
            // Process name, free-text description and the
            // exact timestamp stay out of the exported log.
            mapOf(
                "reason" to exitReasonName(exit.reason),
                "status" to exit.status.toString(),
                "importance" to exit.importance.toString(),
            )
        }.getOrNull()
    }

    /**
     * Pure process-filter verdict, unit-tested: index of
     * the newest record whose process is the main process
     * (the package name itself), or null when the window
     * holds only secondary processes.
     */
    internal fun mainProcessExitIndex(
        processNames: List<String?>,
        packageName: String,
    ): Int? = processNames.indexOfFirst { it == packageName }
        .takeIf { it >= 0 }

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
