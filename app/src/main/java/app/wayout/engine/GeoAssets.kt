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
 * The files must be real files in filesDir, the directory initCoreEnv
 * points the core at. The library does not extract its bundled copies
 * there, and the core's geodata loader stats the files before reading,
 * so routing cannot start until these files exist on disk. A settings
 * update replaces the set directly; the connect-time ensure downloads
 * only the missing files, through the Aether entry. Every download
 * lands in a temp file first and is renamed into place only when it
 * arrived whole, so a failed download never removes or replaces a
 * good file already there. The manual update tries the tunnel
 * first and falls back to a direct download per file.
 */
object GeoAssets {

    data class Source(val id: String, val displayName: String)

    data class EnsureResult(val fetched: List<String>, val allPresent: Boolean)

    val SOURCES: List<Source> = listOf(
        Source("FDeghy/Iran-v2ray-rules", "Iran (FDeghy)"),
        Source("Loyalsoldier/v2ray-rules-dat", "Global (Loyalsoldier)"),
        Source("runetfreedom/russia-v2ray-rules-dat", "Russia (runetfreedom)"),
    )

    const val DEFAULT_SOURCE: String = "FDeghy/Iran-v2ray-rules"

    private const val SMALL_FILE = "geoip-only-cn-private.dat"
    private const val SMALL_FILE_URL =
        "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/geoip-only-cn-private.dat"
    private const val ENTRY_DOWNLOAD_TIMEOUT_MS = 120_000

    val FILE_NAMES: List<String> = listOf("geosite.dat", "geoip.dat", SMALL_FILE)

    /** True when all three geo files exist in [dir] and are non-empty. */
    fun allPresent(dir: File?): Boolean =
        dir != null && FILE_NAMES.all { name -> isPresent(File(dir, name)) }

    private fun isPresent(file: File): Boolean = file.isFile && file.length() > 0L

    /** The one place the three download URLs are built, shared by the update and the ensure. */
    private fun downloadsFor(source: String): List<Pair<String, String>> = listOf(
        FILE_NAMES[0] to "https://github.com/$source/releases/latest/download/${FILE_NAMES[0]}",
        FILE_NAMES[1] to "https://github.com/$source/releases/latest/download/${FILE_NAMES[1]}",
        FILE_NAMES[2] to SMALL_FILE_URL,
    )

    /**
     * Makes sure the three geo files are present in filesDir, for the
     * connect flow. Missing or empty files are downloaded through the
     * running Aether entry (this runs after the entry is up and before
     * any serving build), each to a temp file that is renamed into
     * place only when complete. Files already present and non-empty
     * are never touched. Synchronous: the caller runs it on its worker
     * thread. The result names the files fetched and whether all three
     * are present at the end.
     */
    fun ensure(context: Context): EnsureResult {
        val appContext = context.applicationContext
        val dir = appContext.filesDir
        val fetched = ArrayList<String>()
        for ((name, url) in downloadsFor(Engine.geoSource(appContext))) {
            val target = File(dir, name)
            if (isPresent(target)) continue
            val temp = File(dir, "$name.download")
            temp.delete()
            val downloaded = SocksHttp.download(AetherSupervisor.PORT, url, temp, ENTRY_DOWNLOAD_TIMEOUT_MS) &&
                isPresent(temp)
            if (!downloaded) {
                temp.delete()
                continue
            }
            // The target here is missing or empty, never a good file:
            // clearing an empty placeholder lets the rename land.
            if (target.exists() && !target.delete()) {
                temp.delete()
                continue
            }
            if (temp.renameTo(target)) {
                fetched.add(name)
            } else {
                temp.delete()
            }
        }
        return EnsureResult(fetched, allPresent(dir))
    }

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
            val downloads = downloadsFor(source)
            var ok = true
            val paths = ArrayList<String>()
            for ((name, url) in downloads) {
                // Tunnel first, direct behind it (user ruling,
                // 2026-12-11): the manual update tries the Aether
                // entry the connect-time ensure uses, and only a
                // failed tunnel download falls back to direct.
                val dest = File(dir, "$name.download")
                dest.delete()
                val viaTunnel = SocksHttp.download(
                    AetherSupervisor.PORT, url, dest, ENTRY_DOWNLOAD_TIMEOUT_MS,
                ) && isPresent(dest)
                if (viaTunnel) {
                    paths.add("$name:tunnel")
                    continue
                }
                dest.delete()
                if (!downloadDirect(url, dest)) {
                    ok = false
                    break
                }
                paths.add("$name:direct")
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
                LivingLog.log(
                    "APP", "routing data updated",
                    mapOf("source" to source, "paths" to paths.joinToString(",")),
                )
            } else {
                LivingLog.log("APP", "routing data update failed", mapOf("source" to source))
            }
            onDone(ok)
        }, "wayout-geo-update").start()
    }

    /** One file, whole: HTTP 200 and a non-empty body, streamed to [dest]. False on any failure. */
    private fun downloadDirect(url: String, dest: File): Boolean {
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
