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
 * only the missing files, through the Aether entry, tunnel only, no
 * direct fallback at connect. Every download lands in a temp file
 * first, is fsynced, and is renamed into place only when it arrived
 * whole and passes validation, so a failed download never removes or
 * replaces a good file already there. The manual update tries the
 * tunnel first; a direct download is allowed only while the engine
 * is OFF, re-checked before each direct connection and again before
 * the set is applied, never as a leak beside a starting or live
 * session (slice 3). The main pair comes from each source repo's
 * mutable "latest" release: the name is a moving target, not a
 * pinned version, and the update log and settings line say so.
 * A present but corrupt file is re-fetched like a missing one, and
 * when it cannot be replaced the routing preset stays off for the
 * session instead of bricking the connect (CoreManager).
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

    /** Size cap for one geo file, matching the SocksHttp download cap: a larger body is not geo data. */
    private const val MAX_FILE_BYTES = 64L * 1024 * 1024

    /**
     * One geo operation at a time: the connect-time ensure and a
     * settings update share the same temp names and the same live
     * set, so they serialize instead of renaming each other's
     * half-downloaded files.
     */
    private val geoLock = Any()

    val FILE_NAMES: List<String> = listOf("geosite.dat", "geoip.dat", SMALL_FILE)

    private fun isPresent(file: File): Boolean = file.isFile && file.length() > 0L

    /** True when all three geo files exist and pass [isValid]. Routing rides only on this. */
    fun allValid(dir: File?): Boolean =
        dir != null && FILE_NAMES.all { name -> isValid(File(dir, name)) }

    /**
     * Geo data validation (slice 3). The .dat files are protobuf
     * lists (GeoSiteList, GeoIPList): a stream of field-1
     * length-delimited entries. A file is valid when its framing
     * parses exactly to the end of file, its size and entry count
     * clear the floor for its kind, and its first entries carry
     * the inner shape of its kind: a GeoIP entry's field 2 is a
     * CIDR (field 1 bytes of 4 or 16), a GeoSite entry's field 2
     * is a Domain (field 1 varint type 0 to 3, field 2 string).
     * That catches truncation, an HTML or JSON error body saved
     * as .dat, a torn write, and the wrong or swapped file
     * (geosite bytes under the geoip name and the reverse), which
     * framing alone cannot see. Named limit: entries past the
     * sampled head are framed, not decoded; the core remains the
     * judge of those, and CoreManager retries a serving build
     * routing-off if the core still refuses.
     */
    // Validation cache keyed by path, length and mtime: a
    // serving rebuild beside live traffic must not re-read
    // megabytes of geo data to re-prove the same files.
    private val validCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun isValid(file: File): Boolean {
        if (!isPresent(file)) return false
        val key = file.absolutePath + ":" + file.length() + ":" + file.lastModified()
        validCache[key]?.let { return it }
        val result = isValidUncached(file)
        if (validCache.size > 16) validCache.clear()
        validCache[key] = result
        return result
    }

    /**
     * Streaming framing check: varints and entry skips read from
     * the file in bounded buffers, never the whole file in memory.
     * A file past the download size cap is invalid on size alone.
     */
    private enum class Kind { GEOSITE, GEOIP, SMALL }

    private fun kindOf(file: File): Kind = when {
        file.name.startsWith(SMALL_FILE) -> Kind.SMALL
        file.name.startsWith("geosite") -> Kind.GEOSITE
        else -> Kind.GEOIP
    }

    private fun isValidUncached(file: File): Boolean {
        val kind = kindOf(file)
        // Size floor: the real main files are orders of magnitude
        // larger; a stub or an error page that happens to frame
        // is not geo data. The small file is genuinely small.
        val minBytes = if (kind == Kind.SMALL) 64L else 1024L
        if (file.length() < minBytes || file.length() > MAX_FILE_BYTES) return false
        val entries = runCatching {
            file.inputStream().buffered().use { input ->
                var count = 0
                while (true) {
                    val tag = readVarint(input) ?: break
                    if (tag < 0) return@use -1
                    if (tag != 0x0AL) return@use -1
                    val len = readVarint(input) ?: return@use -1
                    if (len < 0 || len > MAX_FILE_BYTES) return@use -1
                    if (!skipFully(input, len)) return@use -1
                    count++
                }
                count
            }
        }.getOrDefault(-1)
        val minEntries = if (kind == Kind.SMALL) 1 else 5
        if (entries < minEntries) return false
        return headShapeMatches(file, kind)
    }

    /**
     * The inner-shape check on the file's head: parse entries
     * from a bounded prefix until one carries a field 2, then
     * judge that field 2 by the kind. A head with no shaped
     * entry, an unprintable code, or the other kind's shape is
     * the wrong file under this name.
     */
    private fun headShapeMatches(file: File, kind: Kind): Boolean = runCatching {
        val prefix = file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            var read = 0
            while (read < buffer.size) {
                val n = input.read(buffer, read, buffer.size - read)
                if (n < 0) break
                read += n
            }
            buffer.copyOf(read)
        }
        var pos = 0
        fun varint(): Long? {
            var value = 0L
            var shift = 0
            while (shift < 64) {
                if (pos >= prefix.size) return null
                val b = prefix[pos++].toInt() and 0xFF
                value = value or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return value
                shift += 7
            }
            return null
        }
        var sampled = 0
        while (sampled < 16 && pos < prefix.size) {
            if (varint() != 0x0AL) return@runCatching false
            val entryLen = varint() ?: return@runCatching false
            val entryEnd = minOf(prefix.size.toLong(), pos + entryLen).toInt()
            var shaped: Boolean? = null
            var codeSeen = false
            while (pos < entryEnd) {
                val tag = varint() ?: break
                when (tag) {
                    0x0AL -> {
                        val len = varint() ?: return@runCatching false
                        if (len <= 0 || len > 64 || pos + len > prefix.size) {
                            return@runCatching false
                        }
                        val code = prefix.copyOfRange(pos, pos + len.toInt())
                        if (code.any { it < 0x21 || it > 0x7E }) return@runCatching false
                        codeSeen = true
                        pos += len.toInt()
                    }
                    0x12L -> {
                        val len = varint() ?: return@runCatching false
                        if (len <= 0 || pos >= prefix.size) return@runCatching false
                        shaped = when (kind) {
                            Kind.GEOSITE -> {
                                // Domain: field 1 varint type, then
                                // field 2 string.
                                val innerTag = varint()
                                val type = if (innerTag == 0x08L) varint() else null
                                type != null && type in 0..3 && varint() == 0x12L
                            }
                            else -> {
                                // CIDR: field 1 bytes, 4 or 16 long.
                                val innerTag = varint()
                                val ipLen = if (innerTag == 0x0AL) varint() else null
                                ipLen == 4L || ipLen == 16L
                            }
                        }
                        pos = entryEnd
                    }
                    else -> return@runCatching false
                }
            }
            if (!codeSeen) return@runCatching false
            if (shaped != null) return@runCatching shaped
            pos = entryEnd
            sampled++
        }
        false
    }.getOrDefault(false)

    /** One protobuf varint from [input]: the value, or null at a clean end of stream or on a torn varint. */
    private fun readVarint(input: java.io.InputStream): Long? {
        var value = 0L
        var shift = 0
        var readAny = false
        while (shift < 64) {
            val b = input.read()
            // Clean end before any byte is null; a torn varint is -1.
            if (b < 0) return if (readAny) -1L else null
            readAny = true
            value = value or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return value
            shift += 7
        }
        return -1L
    }

    /**
     * Skips exactly [count] bytes in bounded chunks. False when
     * the stream ends early. Read-and-discard, never
     * InputStream.skip: a file stream's skip seeks and happily
     * reports bytes past the end of file as skipped, which would
     * let a truncated file pass framing.
     */
    private fun skipFully(input: java.io.InputStream, count: Long): Boolean {
        var remaining = count
        val buffer = ByteArray(16 * 1024)
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) return false
            remaining -= n
        }
        return true
    }

    /**
     * The one place the three download URLs are built, shared by
     * the update and the ensure. "latest" is the source repo's
     * mutable release pointer, named as such: what it serves can
     * change between updates with no version change here, which
     * is why every staged file is validated before it is applied.
     */
    private fun downloadsFor(source: String): List<Pair<String, String>> = listOf(
        FILE_NAMES[0] to "https://github.com/$source/releases/latest/download/${FILE_NAMES[0]}",
        FILE_NAMES[1] to "https://github.com/$source/releases/latest/download/${FILE_NAMES[1]}",
        FILE_NAMES[2] to SMALL_FILE_URL,
    )

    /**
     * Makes sure the three geo files are present in filesDir, for the
     * connect flow. Missing or corrupt files are downloaded through
     * the running Aether entry (this runs after the entry is up and
     * before any serving build), each to a temp file, validated, and
     * the fetched set is applied atomically: every download lands
     * and validates before any live file is replaced, and a failed
     * apply rolls the previous set back, so the live set is never
     * half old and half new. Files already present and valid are
     * never touched. Synchronous: the caller runs it on its worker
     * thread. The result names the files fetched and whether all
     * three are valid at the end.
     */
    fun ensure(context: Context, onProgress: (String) -> Unit = {}): EnsureResult =
        synchronized(geoLock) {
            val appContext = context.applicationContext
            val dir = appContext.filesDir
            val needed = downloadsFor(Engine.geoSource(appContext))
                .filter { (name, _) -> !isValid(File(dir, name)) }
            if (needed.isEmpty()) return@synchronized EnsureResult(emptyList(), true)
            for ((name, _) in needed) {
                if (isPresent(File(dir, name))) {
                    LivingLog.log("APP", "geo file corrupt, re-fetching", mapOf("file" to name))
                }
            }
            val staged = ArrayList<String>()
            var ok = true
            for ((name, url) in needed) {
                onProgress(name)
                val temp = File(dir, "$name.download")
                temp.delete()
                val downloaded = SocksHttp.download(
                    AetherSupervisor.PORT, url, temp, ENTRY_DOWNLOAD_TIMEOUT_MS,
                ) && isValid(temp)
                if (!downloaded) {
                    LivingLog.log(
                        "APP", "geo download failed or invalid, keeping what is on disk",
                        mapOf("file" to name),
                    )
                    temp.delete()
                    ok = false
                    break
                }
                staged.add(name)
            }
            if (!ok || !applySet(dir, staged)) {
                for (name in staged) File(dir, "$name.download").delete()
                return@synchronized EnsureResult(emptyList(), allValid(dir))
            }
            EnsureResult(staged, allValid(dir))
        }

    /**
     * Downloads the three files for the saved source on a background
     * thread and reports through [onDone], which fires on that thread:
     * true when the live files were replaced and the update time saved,
     * false when anything failed and the old files were kept.
     *
     * Leak rule: while a session is connecting or connected, the
     * update rides the tunnel only. A direct download is allowed
     * only while the engine is OFF, re-checked immediately before each
     * direct connection opens, and a set fetched partly direct is
     * discarded if a session began meanwhile, so no half-direct set
     * is ever applied beside a live tunnel. Named residual: the
     * phase check and the socket open cannot be one atomic step
     * from here, so a connect landing in that instant can still see
     * one direct request already in flight; closing that window
     * needs the engine to gate connects against a running update.
     */
    fun update(context: Context, onDone: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        Thread({
            var ok = false
            try {
                ok = synchronized(geoLock) { updateLocked(appContext) }
            } catch (e: Throwable) {
                LivingLog.log(
                    "APP", "routing data update error",
                    mapOf("error" to (e.message ?: e.javaClass.simpleName)),
                )
            }
            onDone(ok)
        }, "wayout-geo-update").start()
    }

    private fun updateLocked(appContext: Context): Boolean {
        val source = Engine.geoSource(appContext)
        val dir = appContext.filesDir
        val downloads = downloadsFor(source)
        val paths = ArrayList<String>()
        var usedDirect = false
        for ((name, url) in downloads) {
            val dest = File(dir, "$name.download")
            dest.delete()
            val viaTunnel = SocksHttp.download(
                AetherSupervisor.PORT, url, dest, ENTRY_DOWNLOAD_TIMEOUT_MS,
            ) && isValid(dest)
            if (viaTunnel) {
                paths.add("$name:tunnel")
                continue
            }
            dest.delete()
            if (!directAllowedNow()) {
                LivingLog.log(
                    "APP",
                    "geo update tunnel download failed while connected, no direct fallback",
                    mapOf("file" to name),
                )
                cleanupStaged(dir, downloads)
                LivingLog.log("APP", "routing data update failed", mapOf("source" to source))
                return false
            }
            if (!downloadDirect(url, dest) || !isValid(dest)) {
                dest.delete()
                cleanupStaged(dir, downloads)
                LivingLog.log("APP", "routing data update failed", mapOf("source" to source))
                return false
            }
            usedDirect = true
            paths.add("$name:direct-off")
        }
        if (usedDirect && !directAllowedNow()) {
            // A session began while direct downloads ran: discard
            // the set rather than apply it beside the tunnel.
            cleanupStaged(dir, downloads)
            LivingLog.log(
                "APP",
                "geo update discarded, session began during direct download",
                mapOf("source" to source),
            )
            return false
        }
        val names = downloads.map { it.first }
        if (!applySet(dir, names)) {
            cleanupStaged(dir, downloads)
            LivingLog.log("APP", "routing data update failed", mapOf("source" to source))
            return false
        }
        Engine.setGeoUpdatedAt(appContext, System.currentTimeMillis())
        LivingLog.log(
            "APP", "routing data updated",
            mapOf(
                "source" to source,
                "release" to "latest (mutable)",
                "paths" to paths.joinToString(","),
            ),
        )
        return true
    }

    /**
     * Direct geo downloads exist only while the engine is OFF:
     * not connecting, not connected, not failed-and-retrying.
     * Checked before each direct connection opens and again
     * before a partly direct set is applied, so a session that
     * starts during the update discards the set instead of
     * applying it beside the tunnel.
     */
    private fun directAllowedNow(): Boolean =
        Engine.phase == Engine.Phase.OFF

    private fun cleanupStaged(dir: File, downloads: List<Pair<String, String>>) {
        for ((name, _) in downloads) File(dir, "$name.download").delete()
    }

    /**
     * Applies staged temp files as one set: every temp is validated
     * before any live file moves, live files are first renamed to
     * backups, temps renamed in, and any failure rolls the backups
     * back. The live set is therefore always one whole generation,
     * never a mix, and a corrupt staged file is never renamed in.
     */
    private fun applySet(dir: File, names: List<String>): Boolean {
        for (name in names) {
            val staged = File(dir, "$name.download")
            if (!isValid(staged)) {
                LivingLog.log("APP", "geo staged file invalid, set not applied", mapOf("file" to name))
                return false
            }
            // Fsync before the rename: a power loss after the
            // rename must not leave a live name pointing at
            // unwritten blocks.
            val synced = runCatching {
                java.io.RandomAccessFile(staged, "rw").use { it.fd.sync() }
            }.isSuccess
            if (!synced) {
                LivingLog.log("APP", "geo staged file fsync failed, set not applied", mapOf("file" to name))
                return false
            }
        }
        val backedUp = ArrayList<String>()
        val applied = ArrayList<String>()
        fun rollback() {
            for (name in applied) File(dir, name).delete()
            for (name in backedUp) {
                val backup = File(dir, "$name.bak")
                if (backup.exists()) backup.renameTo(File(dir, name))
            }
        }
        for (name in names) {
            val live = File(dir, name)
            val backup = File(dir, "$name.bak")
            backup.delete()
            if (live.exists()) {
                if (!live.renameTo(backup)) {
                    rollback()
                    return false
                }
                backedUp.add(name)
            }
        }
        for (name in names) {
            if (!File(dir, "$name.download").renameTo(File(dir, name))) {
                rollback()
                return false
            }
            applied.add(name)
        }
        for (name in backedUp) File(dir, "$name.bak").delete()
        // The renames themselves are directory entries; sync the
        // directory where the platform allows it.
        runCatching {
            java.io.RandomAccessFile(dir, "r").use { it.fd.sync() }
        }
        return true
    }

    /**
     * One file, whole, direct: HTTPS 200, streamed to [dest] under
     * the same size cap and a total deadline as the tunnel path.
     * False on any failure. The phase is re-checked by the caller
     * immediately before this opens its connection.
     */
    private fun downloadDirect(url: String, dest: File): Boolean {
        var connection: HttpsURLConnection? = null
        val deadlineMs = System.currentTimeMillis() + ENTRY_DOWNLOAD_TIMEOUT_MS
        return try {
            connection = (URL(url).openConnection() as HttpsURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            if (connection.responseCode != HttpsURLConnection.HTTP_OK) return false
            val declared = connection.contentLengthLong
            if (declared > MAX_FILE_BYTES) return false
            var total = 0L
            connection.inputStream.use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        if (System.currentTimeMillis() > deadlineMs) return false
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_FILE_BYTES) return false
                        output.write(buffer, 0, n)
                    }
                }
            }
            dest.length() > 0
        } catch (e: Exception) {
            false
        } finally {
            connection?.disconnect()
        }
    }
}
