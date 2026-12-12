package app.wayout.engine

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * Update checker, copied from HWA Converter's UpdateChecker.kt and
 * adapted at the seams (named adaptations):
 * - Repository is justVisiting992/WayOut, User-Agent WayOut.
 * - No coroutines in WayOut: check() is blocking, callers run it on
 *   a background thread.
 * - Network road: HWA talks direct, its app has no tunnel. WayOut
 *   is excluded from its own VPN, so a direct socket would leak
 *   beside a live tunnel. While serving runs the check rides the
 *   serving SOCKS, while only the entry runs it rides the Aether
 *   SOCKS, and direct is used only while the engine is off or
 *   failed. A live engine with no SOCKS ready refuses the check
 *   instead of leaking.
 * - Result carries the release page and the APK asset that fits
 *   this phone (HWA asset choice copied: ABI match, then
 *   universal, then first APK). Opening or downloading is the
 *   caller's road; no in-app installer yet, releases are not
 *   signed and published yet (user, 2026-12-12).
 */
data class UpdateInfo(
    val version: String,
    val notes: String,
    val releaseUrl: String,
    val apkName: String,
    val apkUrl: String,
    val sizeBytes: Long,
)

sealed interface UpdateCheckResult {
    data class Available(val info: UpdateInfo) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data class Failed(val message: String, val noNetwork: Boolean = false) :
        UpdateCheckResult
}

object UpdateChecker {
    const val REPO_URL = "https://github.com/justVisiting992/WayOut"
    const val RELEASES_URL = "$REPO_URL/releases"
    private const val LATEST_URL =
        "https://api.github.com/repos/justVisiting992/WayOut/releases/latest"

    /** Blocking. Run on a background thread. */
    fun check(currentVersion: String): UpdateCheckResult {
        return try {
            val connection = open(LATEST_URL)
                ?: return UpdateCheckResult.Failed(
                    "Connect first, then check again.",
                )
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return UpdateCheckResult.Failed("Update check failed.")
            }
            val body = connection.inputStream.bufferedReader().readText()
            val json = JSONObject(body)
            val remote = json.optString("tag_name").removePrefix("v")
            if (remote.isEmpty() || !isNewer(remote, currentVersion)) {
                return UpdateCheckResult.UpToDate
            }
            val assets = json.optJSONArray("assets")
            val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            var byAbi: JSONObject? = null
            var universal: JSONObject? = null
            var firstApk: JSONObject? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name")
                    if (!name.endsWith(".apk")) continue
                    if (firstApk == null) firstApk = asset
                    if (abi.isNotEmpty() && name.contains(abi)) byAbi = asset
                    if (name.contains("universal")) universal = asset
                }
            }
            val chosen = byAbi ?: universal ?: firstApk
            UpdateCheckResult.Available(
                UpdateInfo(
                    version = remote,
                    notes = json.optString("body")
                        .replace("\r\n", "\n").trim().take(2000),
                    releaseUrl = json.optString("html_url")
                        .ifEmpty { RELEASES_URL },
                    apkName = chosen?.optString("name").orEmpty(),
                    apkUrl = chosen?.optString("browser_download_url").orEmpty(),
                    sizeBytes = chosen?.optLong("size") ?: 0L,
                ),
            )
        } catch (e: IOException) {
            UpdateCheckResult.Failed(
                "GitHub could not be reached.", noNetwork = true,
            )
        } catch (e: Exception) {
            UpdateCheckResult.Failed("Update check failed.")
        }
    }

    /** Null when a live engine has no tunnel road ready: refuse, never leak direct. */
    private fun open(url: String): HttpURLConnection? {
        val proxy: Proxy? = when {
            CoreManager.isServingRunning() -> Proxy(
                Proxy.Type.SOCKS,
                InetSocketAddress("127.0.0.1", CoreManager.SOCKS_PORT),
            )
            AetherSupervisor.isRunning() -> Proxy(
                Proxy.Type.SOCKS,
                InetSocketAddress("127.0.0.1", AetherSupervisor.PORT),
            )
            Engine.phase == Engine.Phase.OFF ||
                Engine.phase == Engine.Phase.FAILED -> null
            else -> return null
        }
        val connection = if (proxy == null) {
            URL(url).openConnection()
        } else {
            URL(url).openConnection(proxy)
        }
        return (connection as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "WayOut")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
    }

    /** Copied from HWA: "0.2.10" is newer than "0.2.9", number by number. */
    fun isNewer(remote: String, current: String): Boolean {
        fun parts(v: String) = v.split(".")
            .map { part -> part.filter { it.isDigit() }.toIntOrNull() ?: 0 }
        val r = parts(remote)
        val c = parts(current)
        for (i in 0 until maxOf(r.size, c.size)) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }
}

/** HWA UpdatePrefs copied: switch, postponed version, network-off memory. */
object UpdatePrefs {
    private const val PREFS = "updates"
    private const val KEY_AUTO = "auto_check"
    private const val KEY_DISMISSED = "dismissed_version"
    private const val KEY_NETWORK_OFF = "network_off"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoCheck(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO, true)

    fun setAutoCheck(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO, enabled).apply()
    }

    fun dismissedVersion(context: Context): String? =
        prefs(context).getString(KEY_DISMISSED, null)

    fun setDismissedVersion(context: Context, version: String) {
        prefs(context).edit().putString(KEY_DISMISSED, version).apply()
    }

    fun networkOff(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NETWORK_OFF, false)

    fun setNetworkOff(context: Context, off: Boolean) {
        prefs(context).edit().putBoolean(KEY_NETWORK_OFF, off).apply()
    }
}
