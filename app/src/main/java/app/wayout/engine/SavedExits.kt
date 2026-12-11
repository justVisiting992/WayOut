package app.wayout.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Starred exits and the pinned exit, persisted across sessions in one
 * small JSON file in filesDir. Identity is the candidate raw link:
 * the same link in a later list is the same exit. The name, exit IP
 * and country ride along for the Saved exits list only; the raw link
 * itself never reaches the UI or the log.
 */
object SavedExits {

    data class Saved(
        val raw: String,
        val name: String,
        val exitIp: String,
        val country: String,
    )

    private const val FILE_NAME = "saved_exits.json"

    private val lock = Any()
    private var loaded = false
    private var saved: MutableList<Saved> = ArrayList()
    private var pinnedRaw: String? = null

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file.isFile) return
        runCatching {
            val root = JSONObject(file.readText())
            pinnedRaw = root.optString("pinned").ifEmpty { null }
            val array = root.optJSONArray("saved") ?: JSONArray()
            for (i in 0 until array.length()) {
                val entry = array.getJSONObject(i)
                val raw = entry.optString("raw")
                if (raw.isEmpty()) continue
                saved.add(
                    Saved(
                        raw = raw,
                        name = entry.optString("name"),
                        exitIp = entry.optString("ip"),
                        country = entry.optString("country"),
                    ),
                )
            }
        }
    }

    private fun persist(context: Context) {
        val root = JSONObject()
        root.put("pinned", pinnedRaw ?: "")
        val array = JSONArray()
        for (entry in saved) {
            array.put(
                JSONObject()
                    .put("raw", entry.raw)
                    .put("name", entry.name)
                    .put("ip", entry.exitIp)
                    .put("country", entry.country),
            )
        }
        root.put("saved", array)
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        val temp = File(context.applicationContext.filesDir, "$FILE_NAME.tmp")
        runCatching {
            temp.writeText(root.toString())
            if (!temp.renameTo(file)) {
                file.writeText(root.toString())
                temp.delete()
            }
        }
    }

    fun all(context: Context): List<Saved> = synchronized(lock) {
        ensureLoaded(context)
        ArrayList(saved)
    }

    fun raws(context: Context): Set<String> = synchronized(lock) {
        ensureLoaded(context)
        saved.mapTo(HashSet()) { it.raw }
    }

    fun isStarred(context: Context, raw: String): Boolean = synchronized(lock) {
        ensureLoaded(context)
        saved.any { it.raw == raw }
    }

    /** Adds or removes one exit. Returns true when it is starred after the toggle. */
    fun toggleStar(context: Context, entry: Saved): Boolean = synchronized(lock) {
        ensureLoaded(context)
        val existing = saved.firstOrNull { it.raw == entry.raw }
        if (existing != null) {
            saved.remove(existing)
            persist(context)
            false
        } else {
            saved.add(entry)
            persist(context)
            true
        }
    }

    fun remove(context: Context, raw: String) {
        synchronized(lock) {
            ensureLoaded(context)
            if (saved.removeAll { it.raw == raw }) persist(context)
        }
    }

    fun pinned(context: Context): String? = synchronized(lock) {
        ensureLoaded(context)
        pinnedRaw
    }

    fun setPinned(context: Context, raw: String?) {
        synchronized(lock) {
            ensureLoaded(context)
            if (pinnedRaw == raw) return
            pinnedRaw = raw
            persist(context)
        }
    }
}
