package app.wayout.engine

import android.content.Context
import app.wayout.proxy.ProxyLink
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
 * (entries skipped or trimmed), is copied to a unique backup name
 * and logged before anything may overwrite it: a partial parse is
 * never silently overwritten by the next persist, and the backup
 * itself never overwrites an earlier backup. Every persist rotates
 * the previous file to .bak first, and a main file lost whole
 * recovers from it instead of losing every star. The write cap is
 * the load cap: a persist that would exceed it refuses and the
 * caller rolls back, so accepted stars always read back.
 */
object SavedExits {

    data class Saved(
        val raw: String,
        val name: String,
        val exitIp: String,
        val country: String,
    )

    private const val FILE_NAME = "saved_exits.json"
    private const val MAX_FILE_BYTES = 8 * 1024 * 1024
    private const val MAX_ENTRIES = 512
    private const val MAX_RAW_CHARS = 8_192
    private const val MAX_NAME_CHARS = 256

    private val lock = Any()
    private var loaded = false
    private var saved: MutableList<Saved> = ArrayList()
    private var pinnedRaw: String? = null
    private var exactPickRaw: String? = null

    /** A corrupt or partial file still waiting for its backup: persist must not replace it until the copy lands. */
    private var corruptPendingBackup = false
    private var mainKnownGood = false

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val dir = context.applicationContext.filesDir
        val file = File(dir, FILE_NAME)
        val backup = File(dir, "$FILE_NAME.bak")
        if (!file.isFile && !backup.isFile) return
        val main = if (file.isFile) parseStoredFile(file) else null
        if (main != null) {
            mainKnownGood = main.skipped == 0
            commit(main)
            if (main.skipped > 0) {
                backupCorrupt(file, "partial, ${main.skipped} items skipped or trimmed")
            }
            return
        }
        if (file.isFile) {
            backupCorrupt(
                file,
                if (file.length() > MAX_FILE_BYTES) "oversized" else "unparseable",
            )
        }
        val recovered = if (backup.isFile) parseStoredFile(backup) else null
        if (recovered != null) {
            commit(recovered)
            LivingLog.log(
                "APP", "saved exits recovered from backup",
                mapOf("entries" to saved.size.toString()),
            )
        }
    }

    private class LoadedState(
        val pinned: String?,
        val exactPick: String?,
        val saved: MutableList<Saved>,
        val skipped: Int,
    )

    private fun commit(state: LoadedState) {
        pinnedRaw = state.pinned
        exactPickRaw = state.exactPick
        saved = state.saved
    }

    private fun parseStoredFile(file: File): LoadedState? {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) return null
        return runCatching {
            val root = JSONObject(file.readText())
            var skipped = 0
            fun validRaw(value: String): String? = value.trim()
                .takeIf { it.isNotEmpty() && it.length <= MAX_RAW_CHARS && ProxyLink.parse(it) != null }
            val pinnedStored = root.optString("pinned")
            val parsedPinned = validRaw(pinnedStored)
            if (pinnedStored.isNotEmpty() && parsedPinned != pinnedStored) skipped++
            val array = root.optJSONArray("saved") ?: JSONArray()
            val parsedSaved = ArrayList<Saved>()
            val seen = HashSet<String>()
            for (i in 0 until array.length()) {
                val entry = array.optJSONObject(i)
                val rawStored = entry?.optString("raw").orEmpty()
                val raw = entry?.let { validRaw(it.optString("raw")) }
                if (entry == null || raw == null || !seen.add(raw)) {
                    skipped++
                    continue
                }
                if (raw != rawStored) skipped++
                if (parsedSaved.size >= MAX_ENTRIES) {
                    skipped++
                    continue
                }
                val name = cleanName(entry.optString("name"))
                val exitIp = entry.optString("ip").trim()
                    .takeIf { Cleanness.isValidIpLiteral(it) }.orEmpty()
                val country = entry.optString("country").trim().uppercase()
                    .takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } }.orEmpty()
                if (name != entry.optString("name") || exitIp != entry.optString("ip") ||
                    country != entry.optString("country")
                ) {
                    skipped++
                }
                parsedSaved.add(Saved(raw = raw, name = name, exitIp = exitIp, country = country))
            }
            // The exact pick is a starred pick: a pick whose star
            // is gone is dangling and clears instead of resurrecting
            // an exit the user unstarred.
            val pickStored = root.optString("exactPick")
            val parsedExactPick = validRaw(pickStored)
                ?.takeIf { pick -> parsedSaved.any { it.raw == pick } }
            if (pickStored.isNotEmpty() && parsedExactPick != pickStored) skipped++
            LoadedState(parsedPinned, parsedExactPick, parsedSaved, skipped)
        }.getOrNull()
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
        if (!copied) runCatching { backup.delete() }
        corruptPendingBackup = !copied
        LivingLog.log(
            "APP",
            "saved exits file corrupt, backed up",
            mapOf("reason" to reason, "backup" to if (copied) backup.name else "failed"),
        )
    }

    /**
     * Atomic replace with previous-good rotation to .bak. False
     * when nothing was written (size cap, backup pending, IO
     * failure); callers roll back and report instead of letting
     * memory and disk diverge silently.
     */
    private fun persist(context: Context): Boolean {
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
        val text = root.toString()
        var textBytes = 0L
        for (ch in text) {
            textBytes += when {
                ch.code < 0x80 -> 1
                ch.code < 0x800 -> 2
                ch.isSurrogate() -> 2
                else -> 3
            }
        }
        if (textBytes > MAX_FILE_BYTES) {
            LivingLog.log("APP", "saved exits persist refused, stored size cap reached")
            return false
        }
        val dir = context.applicationContext.filesDir
        val file = File(dir, FILE_NAME)
        if (corruptPendingBackup && file.isFile) {
            backupCorrupt(file, "retry before persist")
            if (corruptPendingBackup) {
                LivingLog.log("APP", "saved exits persist refused, corrupt file not yet backed up")
                return false
            }
        }
        val temp = File(dir, "$FILE_NAME.tmp")
        val backup = File(dir, "$FILE_NAME.bak")
        val done = runCatching {
            temp.writeText(text)
            java.io.RandomAccessFile(temp, "rw").use { it.fd.sync() }
            if (file.isFile && mainKnownGood) {
                runCatching { backup.delete() }
                if (!file.renameTo(backup)) {
                    temp.delete()
                    return@runCatching false
                }
            }
            if (temp.renameTo(file)) {
                true
            } else {
                if (backup.isFile && !file.isFile) backup.renameTo(file)
                false
            }
        }.getOrDefault(false)
        if (!done) {
            runCatching { temp.delete() }
            LivingLog.log("APP", "saved exits persist failed, previous file kept")
        } else {
            mainKnownGood = true
        }
        return done
    }

    private val controlOrFormat = Regex("[\\p{Cc}\\p{Cf}]")
    private val whitespaceRun = Regex("\\s+")

    /**
     * UI-safe name: bidi controls and other format characters
     * (U+202A to U+202E, U+2066 to U+2069, marks, zero-width)
     * never reach the list, where they could reorder the row
     * text around the flag and country.
     */
    private fun cleanName(name: String): String {
        val cleaned = name.replace(controlOrFormat, " ")
            .replace(whitespaceRun, " ").trim()
        return cleaned.take(MAX_NAME_CHARS).let {
            if (it.isNotEmpty() && it.last().isHighSurrogate()) it.dropLast(1) else it
        }.trimEnd()
    }

    fun all(context: Context): List<Saved> = synchronized(lock) {
        ensureLoaded(context)
        ArrayList(saved)
    }

    fun isStarred(context: Context, raw: String): Boolean = synchronized(lock) {
        ensureLoaded(context)
        val identity = raw.trim()
        saved.any { it.raw == identity }
    }

    /** Adds or removes one exit. Returns true when it is starred after the toggle. */
    fun toggleStar(context: Context, entry: Saved): Boolean = synchronized(lock) {
        ensureLoaded(context)
        // Identity is the trimmed raw everywhere: load trims, so
        // a star stored untrimmed would never match again.
        val identity = entry.raw.trim()
        if (identity.length > MAX_RAW_CHARS || ProxyLink.parse(identity) == null) {
            LivingLog.log("APP", "saved exits star refused, config link unreadable")
            return@synchronized false
        }
        val existing = saved.firstOrNull { it.raw == identity }
        if (existing != null) {
            val index = saved.indexOf(existing)
            val oldPick = exactPickRaw
            saved.removeAt(index)
            if (exactPickRaw == identity) exactPickRaw = null
            if (!persist(context)) {
                saved.add(index, existing)
                exactPickRaw = oldPick
                LivingLog.log("APP", "saved exits unstar not saved, star kept")
                return@synchronized true
            }
            false
        } else {
            if (saved.size >= MAX_ENTRIES) {
                LivingLog.log("APP", "saved exits full, star refused", mapOf("cap" to MAX_ENTRIES.toString()))
                return@synchronized false
            }
            val stored = entry.copy(
                raw = identity,
                name = cleanName(entry.name),
                exitIp = entry.exitIp.trim()
                    .takeIf { Cleanness.isValidIpLiteral(it) }.orEmpty(),
                country = entry.country.trim().uppercase()
                    .takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } }.orEmpty(),
            )
            saved.add(stored)
            if (!persist(context)) {
                saved.remove(stored)
                LivingLog.log("APP", "saved exits star not saved, storage write failed")
                return@synchronized false
            }
            true
        }
    }

    fun remove(context: Context, raw: String) {
        synchronized(lock) {
            ensureLoaded(context)
            val identity = raw.trim()
            val before = ArrayList(saved)
            val oldPick = exactPickRaw
            val removed = saved.removeAll { it.raw == identity }
            val pickCleared = exactPickRaw == identity
            if (pickCleared) exactPickRaw = null
            if ((removed || pickCleared) && !persist(context)) {
                saved = before
                exactPickRaw = oldPick
                LivingLog.log("APP", "saved exits remove not saved, entry kept")
            }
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
            val identity = raw?.trim()
            if (exactPickRaw == identity) return
            if (identity != null && saved.none { it.raw == identity }) {
                LivingLog.log("APP", "exact pick refused, exit is not starred")
                return
            }
            val old = exactPickRaw
            exactPickRaw = identity
            if (!persist(context)) {
                exactPickRaw = old
                LivingLog.log("APP", "exact pick not saved, previous pick kept")
            }
        }
    }

    fun setPinned(context: Context, raw: String?) {
        synchronized(lock) {
            ensureLoaded(context)
            val identity = raw?.trim()
            if (pinnedRaw == identity) return
            if (identity != null && (identity.length > MAX_RAW_CHARS || ProxyLink.parse(identity) == null)) {
                LivingLog.log("APP", "pin refused, config link unreadable")
                return
            }
            val old = pinnedRaw
            pinnedRaw = identity
            if (!persist(context)) {
                pinnedRaw = old
                LivingLog.log("APP", "pin not saved, previous pin kept")
            }
        }
    }
}
