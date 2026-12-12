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
 *
 * Corruption discipline: the file is parsed into temporary state and
 * committed only as a whole, so a torn entry can never leave half a
 * load behind. A file that does not parse, or parses only in part
 * (entries skipped), is copied to a unique backup name and logged
 * before anything may overwrite it: a partial parse is never
 * silently overwritten by the next persist, and the backup itself
 * never overwrites an earlier backup.
 */
object SavedExits {

    data class Saved(
        val raw: String,
        val name: String,
        val exitIp: String,
        val country: String,
    )

    private const val FILE_NAME = "saved_exits.json"
    private const val MAX_FILE_BYTES = 1024 * 1024
    private const val MAX_ENTRIES = 512

    private val lock = Any()
    private var loaded = false
    private var saved: MutableList<Saved> = ArrayList()
    private var pinnedRaw: String? = null
    private var exactPickRaw: String? = null

    /** A corrupt or partial file still waiting for its backup: persist must not replace it until the copy lands. */
    private var corruptPendingBackup = false

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file.isFile) return
        if (file.length() > MAX_FILE_BYTES) {
            backupCorrupt(file, "oversized")
            return
        }
        val parsed = runCatching {
            val root = JSONObject(file.readText())
            val parsedPinned = root.optString("pinned").ifEmpty { null }
            val parsedExactPick = root.optString("exactPick").ifEmpty { null }
            val array = root.optJSONArray("saved") ?: JSONArray()
            val parsedSaved = ArrayList<Saved>()
            val seen = HashSet<String>()
            var skipped = 0
            for (i in 0 until array.length()) {
                val entry = array.optJSONObject(i)
                val raw = entry?.optString("raw").orEmpty()
                if (entry == null || raw.isEmpty() || !seen.add(raw)) {
                    skipped++
                    continue
                }
                if (parsedSaved.size >= MAX_ENTRIES) {
                    skipped++
                    continue
                }
                parsedSaved.add(
                    Saved(
                        raw = raw,
                        name = entry.optString("name"),
                        exitIp = entry.optString("ip"),
                        country = entry.optString("country"),
                    ),
                )
            }
            arrayOf(parsedPinned, parsedExactPick, parsedSaved, skipped)
        }
        val result = parsed.getOrNull()
        if (result == null) {
            backupCorrupt(file, "unparseable")
            return
        }
        pinnedRaw = result[0] as String?
        exactPickRaw = result[1] as String?
        @Suppress("UNCHECKED_CAST")
        saved = result[2] as MutableList<Saved>
        if ((result[3] as Int) > 0) {
            // Partial parse: the valid entries stand, but the
            // original file is backed up and the loss is logged
            // before any persist may replace it.
            backupCorrupt(file, "partial, ${result[3]} entries skipped")
        }
    }

    /** Copies [file] to a fresh backup name, never overwriting an earlier backup, and logs it. */
    private fun backupCorrupt(file: File, reason: String) {
        var backup = File(file.parentFile, "$FILE_NAME.corrupt")
        var suffix = 1
        while (backup.exists()) {
            suffix++
            backup = File(file.parentFile, "$FILE_NAME.corrupt-$suffix")
        }
        val copied = runCatching { file.copyTo(backup, overwrite = false) }.isSuccess
        corruptPendingBackup = !copied
        LivingLog.log(
            "APP",
            "saved exits file corrupt, backed up",
            mapOf("reason" to reason, "backup" to if (copied) backup.name else "failed"),
        )
    }

    private fun persist(context: Context) {
        val root = JSONObject()
        root.put("pinned", pinnedRaw ?: "")
        root.put("exactPick", exactPickRaw ?: "")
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
        if (corruptPendingBackup && file.isFile) {
            backupCorrupt(file, "retry before persist")
            if (corruptPendingBackup) {
                LivingLog.log("APP", "saved exits persist refused, corrupt file not yet backed up")
                return
            }
        }
        val temp = File(context.applicationContext.filesDir, "$FILE_NAME.tmp")
        // Atomic replace: temp plus rename in the same directory.
        // A failed rename keeps the old file whole and says so;
        // writing over the live file directly could tear it.
        val done = runCatching {
            temp.writeText(root.toString())
            temp.renameTo(file)
        }.getOrDefault(false)
        if (!done) {
            runCatching { temp.delete() }
            LivingLog.log("APP", "saved exits persist failed, previous file kept")
        }
    }

    fun all(context: Context): List<Saved> = synchronized(lock) {
        ensureLoaded(context)
        ArrayList(saved)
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
            if (exactPickRaw == entry.raw) exactPickRaw = null
            persist(context)
            false
        } else {
            if (saved.size >= MAX_ENTRIES) {
                LivingLog.log("APP", "saved exits full, star refused", mapOf("cap" to MAX_ENTRIES.toString()))
                return@synchronized false
            }
            saved.add(entry)
            persist(context)
            true
        }
    }

    fun remove(context: Context, raw: String) {
        synchronized(lock) {
            ensureLoaded(context)
            val removed = saved.removeAll { it.raw == raw }
            if (exactPickRaw == raw) exactPickRaw = null
            if (removed) persist(context)
        }
    }

    fun pinned(context: Context): String? = synchronized(lock) {
        ensureLoaded(context)
        pinnedRaw
    }

    /** Exact starred pick for next connect or live switch; consumed on proven serve, not a pin. */
    fun exactPick(context: Context): String? = synchronized(lock) {
        ensureLoaded(context)
        exactPickRaw
    }

    fun setExactPick(context: Context, raw: String?) {
        synchronized(lock) {
            ensureLoaded(context)
            if (exactPickRaw == raw) return
            exactPickRaw = raw
            persist(context)
        }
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
