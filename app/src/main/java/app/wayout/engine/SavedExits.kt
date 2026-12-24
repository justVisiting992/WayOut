// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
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
 *
 * Loaded stands only after a parse or a recovery actually
 * committed. When neither main nor backup can be read, the load
 * has failed: memory stays empty, persist refuses to overwrite
 * either file, and the load retries only when the files on disk
 * change, never in a backup-copying loop. Caps bind new stars,
 * not history: an existing file past a cap (more entries, a
 * longer name, a larger file) loads whole and persists
 * back at its grandfathered size, while growth past the caps
 * still refuses, so an older build's stars are never trimmed
 * away by a newer build's limits. Link length is the one cap
 * that cannot grandfather here: ProxyLink.parse refuses a
 * longer link at every use, so storing one would keep a star
 * that can never serve.
 *
 * Credential rule: [Saved.raw], the pinned raw and the exact
 * pick raw are whole config links, credentials included. They
 * are stored and compared, never logged, never shown, and never
 * interpolated into a message; the data class toString would
 * print the raw, so a Saved value itself must never reach a
 * log line either. Sections: load and recovery, stored-file
 * parsing, corrupt backup, atomic persist, name cleaning, then
 * the star, pin and exact-pick operations. Every mutating
 * operation rolls memory back when persist refuses, so memory
 * and disk never silently diverge.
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
    private var corruptPendingFile: File? = null
    private var mainKnownGood = false

    /** Neither file could be read: persist refuses until a load succeeds. */
    private var loadFailed = false
    private var loadFailedSignature: String? = null

    /** Size of the file this state loaded from, when past the write cap: persist may hold or shrink it, never grow it. */
    private var grandfatherBytes = 0L

    private fun fileSignature(file: File, backup: File): String =
        listOf(file, backup).joinToString("|") {
            if (it.isFile) "${it.length()}:${it.lastModified()}" else "missing"
        }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        val dir = runCatching { context.applicationContext.filesDir }.getOrNull()
        if (dir == null) {
            loadFailed = true
            LivingLog.log("APP", "saved exits load failed, files directory unreadable")
            return
        }
        val file = File(dir, FILE_NAME)
        val backup = File(dir, "$FILE_NAME.bak")
        // A failed load retries only when the files change:
        // re-parsing and re-backing-up the same corrupt bytes
        // on every read would copy them without bound.
        if (loadFailed && fileSignature(file, backup) == loadFailedSignature) return
        try {
            if (!file.isFile && !backup.isFile) {
                loaded = true
                loadFailed = false
                loadFailedSignature = null
                return
            }
            val main = if (file.isFile) parseStoredFile(file) else null
            if (main != null) {
                mainKnownGood = main.skipped == 0
                grandfatherBytes = file.length()
                commit(main)
                if (main.skipped > 0) {
                    backupCorrupt(file, "partial, ${main.skipped} items skipped or trimmed")
                }
                loaded = true
                loadFailed = false
                loadFailedSignature = null
                return
            }
            if (file.isFile) {
                backupCorrupt(file, "unparseable")
            }
            val recovered = if (backup.isFile) parseStoredFile(backup) else null
            if (recovered != null) {
                mainKnownGood = false
                grandfatherBytes = backup.length()
                commit(recovered)
                if (recovered.skipped > 0) {
                    backupCorrupt(
                        backup,
                        "partial backup, ${recovered.skipped} items skipped or trimmed",
                    )
                }
                LivingLog.log(
                    "APP", "saved exits recovered from backup",
                    mapOf("entries" to saved.size.toString()),
                )
                loaded = true
                loadFailed = false
                loadFailedSignature = null
                return
            }
            // Neither file read: the load failed whole. Loaded
            // never stands, memory stays empty and persist
            // refuses, so the unreadable files survive for a
            // later build or a manual rescue instead of being
            // overwritten by the first new star.
            loadFailed = true
            loadFailedSignature = fileSignature(file, backup)
            LivingLog.log(
                "APP", "saved exits load failed, stored file kept untouched",
                mapOf(
                    "mainBytes" to if (file.isFile) file.length().toString() else "missing",
                    "backupBytes" to if (backup.isFile) backup.length().toString() else "missing",
                ),
            )
        } catch (e: Throwable) {
            // A throw after the commit (the log line) must not
            // un-load a state that already parsed whole.
            if (loaded) return
            loadFailed = true
            loadFailedSignature = runCatching { fileSignature(file, backup) }.getOrNull()
            LivingLog.log(
                "APP", "saved exits load failed, stored file kept untouched",
                mapOf("error" to (e.message ?: e.javaClass.simpleName)),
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

    /**
     * Pure root-shape verdict, unit-tested: the saved array
     * must stand, and a stored version, when present, must be
     * a number this build reads (1). Absent version is every
     * store written before versioning and still reads.
     */
    internal fun rootShapeAccepted(
        savedArrayPresent: Boolean,
        versionPresent: Boolean,
        version: Any?,
    ): Boolean {
        if (!savedArrayPresent) return false
        if (!versionPresent) return true
        val number = version as? Number ?: return false
        return number.toDouble() in 0.0..1.0 &&
            number.toDouble() == number.toInt().toDouble()
    }

    private fun parseStoredFile(file: File): LoadedState? {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) return null
        return runCatching {
            val root = JSONObject(
                StoredFileGuard.readTextCapped(file, MAX_FILE_BYTES.toLong())
                    ?: return@runCatching null,
            )
            var skipped = 0
            // Grandfathered caps: entry count and name length
            // bind new stars, never trim stored ones. Link
            // length stays bound by ProxyLink.parse itself,
            // which refuses a longer link anywhere it is used.
            fun validRaw(value: String): String? = value.trim()
                .takeIf { it.isNotEmpty() && it.length <= MAX_RAW_CHARS && ProxyLink.parse(it) != null }
            val pinnedStored = root.optString("pinned")
            val parsedPinned = validRaw(pinnedStored)
            if (pinnedStored.isNotEmpty() && parsedPinned != pinnedStored) skipped++
            // Root shape is the migration contract, the
            // Subscriptions rule: every build that wrote this
            // file wrote a saved array. A root without it, or
            // a version newer than this build reads, is not an
            // empty store; parsing it as one would mark it
            // known-good and the next persist would overwrite
            // every star and rotate the empty file over the
            // good backup. Refuse whole instead, so the caller
            // backs it up and recovers the backup, or keeps
            // both files untouched when neither reads.
            if (!rootShapeAccepted(
                    root.optJSONArray("saved") != null,
                    root.has("version"),
                    root.opt("version"),
                )
            ) {
                return@runCatching null
            }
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
                val name = cleanName(entry.optString("name"), capChars = Int.MAX_VALUE)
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
            // The exact pick is one sole config order: a starred
            // exit, a single pasted config, or one config inside
            // a pasted subscription. It is not a star, so a pick
            // with no star stands as long as its link parses,
            // exactly like the pin above. Membership in its
            // subscription is judged again at pick and refresh
            // time in Engine, never by the star list here.
            val pickStored = root.optString("exactPick")
            val parsedExactPick = validRaw(pickStored)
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
        // Capped copy, bounded count: an oversized corrupt
        // file backs up its head at the load cap, and only
        // the newest few corrupt backups survive.
        val copied = StoredFileGuard.copyCapped(
            file, backup, MAX_FILE_BYTES.toLong(),
        )
        if (copied) {
            StoredFileGuard.pruneCorruptBackups(file.parentFile, FILE_NAME)
        }
        corruptPendingBackup = !copied
        corruptPendingFile = if (copied) null else file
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
        if (!loaded || loadFailed) {
            // A failed load holds no truth to write: refusing
            // keeps the unreadable stored file whole instead
            // of overwriting it with empty or partial memory.
            LivingLog.log("APP", "saved exits persist refused, load did not succeed")
            return false
        }
        val root = JSONObject()
        root.put("version", 1)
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
        // Grandfathered size: a store loaded past the cap may
        // persist at or below its loaded size (removals and
        // same-size edits land), never grow past it.
        if (textBytes > maxOf(MAX_FILE_BYTES.toLong(), grandfatherBytes)) {
            LivingLog.log("APP", "saved exits persist refused, stored size cap reached")
            return false
        }
        val dir = context.applicationContext.filesDir
        val file = File(dir, FILE_NAME)
        if (corruptPendingBackup) {
            val pending = corruptPendingFile?.takeIf { it.isFile }
            if (pending == null) {
                corruptPendingBackup = false
                corruptPendingFile = null
            } else {
                backupCorrupt(pending, "retry before persist")
                if (corruptPendingBackup) {
                    LivingLog.log("APP", "saved exits persist refused, corrupt file not yet backed up")
                    return false
                }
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
            grandfatherBytes = textBytes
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
    private fun cleanName(name: String, capChars: Int = MAX_NAME_CHARS): String {
        val cleaned = name.replace(controlOrFormat, " ")
            .replace(whitespaceRun, " ").trim()
        return cleaned.take(capChars).let {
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
        // An existing star always toggles off, even a
        // grandfathered link past today's length cap: the cap
        // binds new stars, never traps a stored one.
        val existing = saved.firstOrNull { it.raw == identity }
        if (existing == null &&
            (identity.length > MAX_RAW_CHARS || ProxyLink.parse(identity) == null)
        ) {
            LivingLog.log("APP", "saved exits star refused, config link unreadable")
            return@synchronized false
        }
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

    /**
     * Exact sole pick for next connect or live switch; consumed
     * on proven serve, not a pin. The pick may be a starred
     * exit, a single pasted config, or any one config inside
     * any pasted subscription (user order 2026-12-21: every
     * single config in every single subscription selectable
     * solely). It is stored here only because this file is the
     * one small persisted seat beside the pin; being unstarred
     * is never a refusal, the same road setPinned takes.
     * Engine judges subscription membership before it calls
     * this, so an unreadable link is the only refusal left.
     */
    fun exactPick(context: Context): String? = synchronized(lock) {
        ensureLoaded(context)
        exactPickRaw
    }

    fun setExactPick(context: Context, raw: String?) {
        synchronized(lock) {
            ensureLoaded(context)
            val identity = raw?.trim()
            if (exactPickRaw == identity) return
            if (identity != null && saved.none { it.raw == identity } &&
                (identity.length > MAX_RAW_CHARS || ProxyLink.parse(identity) == null)
            ) {
                LivingLog.log("APP", "exact pick refused, config link unreadable")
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
            if (identity != null && saved.none { it.raw == identity } &&
                (identity.length > MAX_RAW_CHARS || ProxyLink.parse(identity) == null)
            ) {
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
