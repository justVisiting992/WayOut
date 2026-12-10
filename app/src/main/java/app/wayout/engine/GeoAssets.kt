package app.wayout.engine

import android.content.Context
import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * The geo data behind the routing rules: geosite.dat and geoip.dat,
 * plus the small geoip-only-cn-private.dat the LAN IP rule resolves
 * through. PattNG's sources and download shape, copied: three GitHub
 * repos offer the pair as release downloads, the first is the default,
 * and the small file always comes from Loyalsoldier/geoip whatever
 * source is picked.
 *
 * The files land in filesDir, the directory initCoreEnv points the
 * core at, so a refreshed file is what the core reads on its next
 * start. The AAR already bundles working data, so an update only ever
 * refreshes it: every file downloads to a temp name first and the set
 * is renamed over the live files only when all three arrived whole;
 * any failure keeps the files already there.
 */
object GeoAssets {

    data class Source(val id: String, val displayName: String)

    val SOURCES: List<Source> = listOf(
        Source("FDeghy/Iran-v2ray-rules", "Iran (FDeghy)"),
        Source("Loyalsoldier/v2ray-rules-dat", "Global (Loyalsoldier)"),
        Source("runetfreedom/russia-v2ray-rules-dat", "Russia (runetfreedom)"),
    )

    const val DEFAULT_SOURCE: String = "FDeghy/Iran-v2ray-rules"

    private const val SMALL_FILE = "geoip-only-cn-private.dat"
    private const val SMALL_FILE_URL =
        "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/geoip-only-cn-private.dat"

    /**
     * Downloads the three files for the saved source on a background
     * thread and reports through [onDone], which fires on that thread:
     * true when the live files were replaced and the update time saved,
     * false when anything failed and the old files were kept.
     */
    fun update(context: Context, onDone: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        Thread({
            val source = Engine.geoSource(appContext)
            val dir = appContext.filesDir
            val downloads = listOf(
                "geosite.dat" to "https://github.com/$source/releases/latest/download/geosite.dat",
                "geoip.dat" to "https://github.com/$source/releases/latest/download/geoip.dat",
                SMALL_FILE to SMALL_FILE_URL,
            )
            var ok = true
            for ((name, url) in downloads) {
                if (!download(url, File(dir, "$name.download"))) {
                    ok = false
                    break
                }
            }
            if (ok) {
                for ((name, _) in downloads) {
                    if (!File(dir, "$name.download").renameTo(File(dir, name))) {
                        ok = false
                        break
                    }
                }
            }
            if (!ok) {
                for ((name, _) in downloads) File(dir, "$name.download").delete()
            }
            if (ok) {
                Engine.setGeoUpdatedAt(appContext, System.currentTimeMillis())
                LivingLog.log("APP", "routing data updated", mapOf("source" to source))
            } else {
                LivingLog.log("APP", "routing data update failed", mapOf("source" to source))
            }
            onDone(ok)
        }, "wayout-geo-update").start()
    }

    /** One file, whole: HTTP 200 and a non-empty body, streamed to [dest]. False on any failure. */
    private fun download(url: String, dest: File): Boolean {
        var connection: HttpsURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpsURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            if (connection.responseCode != HttpsURLConnection.HTTP_OK) return false
            connection.inputStream.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            dest.length() > 0
        } catch (e: Exception) {
            false
        } finally {
            connection?.disconnect()
        }
    }
}
