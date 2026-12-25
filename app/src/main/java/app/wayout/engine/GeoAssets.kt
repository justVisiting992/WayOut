// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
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
 * update downloads the whole set and applies it as one journalled
 * generation; the connect-time ensure downloads only the missing
 * or corrupt files, through the Aether entry, tunnel only, no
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
 * session instead of bricking the connect (CoreManager). Applying
 * a set is journalled before any live file moves, so a crash
 * mid-apply is recovered whole at the next geo touch, completed
 * forward when every staged file still validates and rolled back
 * otherwise, and no backup or staged file outlives that recovery.
 * Downloads run outside the geo lock, each to its own staged
 * names, so a two minute download never blocks a validity check
 * or a serving build; only recovery and the apply itself, both
 * short, hold the lock. Manual updates are single-flight with
 * coalesced callbacks.
 *
 * Sections: sources and caps, validity judgement (framing,
 * required categories, sampled inner shape), download roads
 * ([ensure] at connect, [update] from settings), then journal,
 * recovery, set apply and the direct-download road. Invariant:
 * an apply moves its staged set together under the journal,
 * and an interrupted apply is completed forward or rolled
 * back whole at the next geo touch, never left half-moved;
 * ensure may replace only the missing or corrupt subset, so
 * valid files from an earlier generation can stand beside
 * freshly fetched ones. The required categories are the routing
 * preset's own names, Iran categories included, so a source
 * whose files lack them is invalid here even when well framed.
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
     * The geo lock guards only recovery and applying a set, the
     * short moments where live files move. Downloads run
     * outside it to per-operation staged names, so the connect
     * ensure and a settings update can download beside each
     * other and only their applies serialize.
     */
    private val geoLock = Any()

    // Manual update single-flight: one download set at a time,
    // later callers coalesce onto its result instead of
    // stacking threads behind the same files.
    private val updateGate = Any()
    private var updateRunning = false
    private val updateCallbacks = ArrayList<(Boolean) -> Unit>()
    private val operationSeq = java.util.concurrent.atomic.AtomicLong(0)

    private const val JOURNAL = "geo-apply.journal"

    /**
     * Origin stamp of the standing set: bundled generation
     * extracted from the APK, or downloaded. GeoRoadPolicy
     * reads it; extraction and background refresh obey it.
     */
    private const val STAMP_FILE = "geo-generation.stamp"

    val FILE_NAMES: List<String> = listOf("geosite.dat", "geoip.dat", SMALL_FILE)

    private fun isPresent(file: File): Boolean = file.isFile && file.length() > 0L

    /** True when all three geo files exist and pass [isValid]. Routing rides only on this. */
    fun allValid(dir: File?): Boolean {
        if (dir == null) return false
        // A crashed apply is recovered before the verdict, so a
        // live name missing beside its backup is restored or
        // completed instead of reading as corrupt forever. The
        // lock is held only for that recovery, never for a
        // download, and the common case is one journal stat.
        synchronized(geoLock) { recoverLocked(dir) }
        return FILE_NAMES.all { name -> isValid(File(dir, name)) }
    }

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
     * framing alone cannot see. The framing scan also collects
     * every entry code and requires the categories the routing
     * preset actually names, so a well-framed file from a source
     * without them is invalid here instead of failing the core
     * start later. Named limit: entries past the sampled head
     * are framed and their codes read, not fully decoded; the
     * core remains the judge of their inner lists, and
     * CoreManager retries a serving build routing-off if the
     * core still refuses. No checksum or signature exists for
     * these mutable latest-release files to check against, so
     * shape plus required categories is the whole validation.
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
        // Categories the preset names, per file kind. Codes in
        // the .dat files are uppercase; compare normalized.
        val requiredCodes = when (kind) {
            Kind.GEOSITE -> setOf("PRIVATE", "CATEGORY-ADS-ALL", "CATEGORY-IR")
            Kind.GEOIP -> setOf("IR")
            Kind.SMALL -> setOf("PRIVATE")
        }
        // Only the required codes are tracked: collecting every
        // code in the file allocated a set of thousands of
        // strings per validation for a three-code question.
        val seenCodes = HashSet<String>(4)
        val head = ByteArray(128)
        val skipBuffer = ByteArray(16 * 1024)
        val entries = runCatching {
            file.inputStream().buffered().use { input ->
                var count = 0
                while (true) {
                    val tag = readVarint(input) ?: break
                    if (tag < 0) return@use -1
                    if (tag != 0x0AL) return@use -1
                    val len = readVarint(input) ?: return@use -1
                    if (len < 0 || len > MAX_FILE_BYTES) return@use -1
                    // Read the entry head for its code (field 1),
                    // then skip the rest unread. The head bound
                    // covers a 64-byte code plus its varints; an
                    // entry whose code does not fit that shape is
                    // not geo data.
                    val headSize = minOf(len, 128L).toInt()
                    var headRead = 0
                    while (headRead < headSize) {
                        val n = input.read(head, headRead, headSize - headRead)
                        if (n < 0) return@use -1
                        headRead += n
                    }
                    val code = entryCode(head, headSize)
                    if (code == null || code.length > 64 ||
                        code.any { it < '!' || it > '~' }
                    ) {
                        return@use -1
                    }
                    if (code in requiredCodes) {
                        seenCodes.add(code)
                    } else {
                        val upper = code.uppercase()
                        if (upper in requiredCodes) seenCodes.add(upper)
                    }
                    if (!skipFully(input, len - headSize, skipBuffer)) return@use -1
                    count++
                }
                count
            }
        }.getOrDefault(-1)
        val minEntries = if (kind == Kind.SMALL) 1 else 5
        if (entries < minEntries) return false
        if (!seenCodes.containsAll(requiredCodes)) {
            LivingLog.log(
                "APP", "geo file missing a category the routing preset names",
                mapOf(
                    "file" to file.name,
                    "missing" to (requiredCodes - seenCodes).joinToString(","),
                ),
            )
            return false
        }
        return headShapeMatches(file, kind)
    }

    /** The code (field 1 string) at the head of one entry, or null when the head is not that shape. */
    private fun entryCode(head: ByteArray, headSize: Int = head.size): String? {
        var pos = 0
        fun varint(): Long? {
            var value = 0L
            var shift = 0
            while (shift < 64) {
                if (pos >= headSize) return null
                val b = head[pos++].toInt() and 0xFF
                value = value or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return value
                shift += 7
            }
            return null
        }
        if (varint() != 0x0AL) return null
        val len = varint() ?: return null
        if (len <= 0 || len > 64 || pos + len > headSize) return null
        return head.copyOfRange(pos, pos + len.toInt()).decodeToString()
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
                                // field 2 string of printable length.
                                val innerTag = varint()
                                val type = if (innerTag == 0x08L) varint() else null
                                val domainTag = if (type != null && type in 0..3) varint() else null
                                val domainLen = if (domainTag == 0x12L) varint() else null
                                domainLen != null && domainLen in 1..253 &&
                                    pos + domainLen <= prefix.size
                            }
                            else -> {
                                // CIDR: field 1 bytes, 4 or 16 long,
                                // then field 2 prefix within the
                                // address length when it is present
                                // in the sampled prefix.
                                val innerTag = varint()
                                val ipLen = if (innerTag == 0x0AL) varint() else null
                                if (ipLen != 4L && ipLen != 16L) {
                                    false
                                } else if (pos + ipLen > prefix.size) {
                                    true
                                } else {
                                    pos += ipLen.toInt()
                                    val prefixTag = varint()
                                    val prefixLen = if (prefixTag == 0x10L) varint() else null
                                    prefixTag == null ||
                                        (prefixLen != null &&
                                            prefixLen in 0..(ipLen * 8))
                                }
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
    private fun skipFully(
        input: java.io.InputStream, count: Long,
        buffer: ByteArray = ByteArray(16 * 1024),
    ): Boolean {
        var remaining = count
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
     * the running Aether entry by Engine's background geo worker,
     * beside the list download and later beside the proven road;
     * serving and TUN never wait on this. Each file lands in its
     * own staged file,
     * validated, and the fetched set is applied atomically under
     * the geo lock: every download lands and validates before any
     * live file is replaced, and a failed apply rolls the previous
     * set back, so the live set is never half old and half new.
     * The downloads themselves hold no lock. Files already present
     * and valid are never touched. Synchronous: the caller runs it
     * on its worker thread. The result names the files fetched and
     * whether all three are valid at the end.
     */
    fun ensure(context: Context, onProgress: (String) -> Unit = {}): EnsureResult {
        val appContext = context.applicationContext
        val dir = appContext.filesDir
        synchronized(geoLock) { recoverLocked(dir) }
        val needed = downloadsFor(Engine.geoSource(appContext))
            .filter { (name, _) -> !isValid(File(dir, name)) }
        if (needed.isEmpty()) return EnsureResult(emptyList(), true)
        for ((name, _) in needed) {
            if (isPresent(File(dir, name))) {
                LivingLog.log("APP", "geo file corrupt, re-fetching", mapOf("file" to name))
            }
        }
        val tag = "ensure-" + operationSeq.incrementAndGet()
        val staged = LinkedHashMap<String, File>()
        var ok = true
        for ((name, url) in needed) {
            onProgress(name)
            val temp = File(dir, "$name.$tag.download")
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
            staged[name] = temp
        }
        if (!ok) {
            staged.values.forEach { it.delete() }
            return EnsureResult(emptyList(), allValid(dir))
        }
        val applied = synchronized(geoLock) {
            recoverLocked(dir)
            // A settings update may have applied a whole valid
            // set while this ensure downloaded: then nothing
            // here needs to move.
            if (needed.all { (name, _) -> isValid(File(dir, name)) }) {
                staged.values.forEach { it.delete() }
                return@synchronized emptyList<String>()
            }
            if (applySetLocked(dir, staged)) staged.keys.toList() else null
        }
        if (applied == null) {
            staged.values.forEach { it.delete() }
            return EnsureResult(emptyList(), allValid(dir))
        }
        if (applied.isNotEmpty()) stampDownloaded(dir)
        return EnsureResult(applied, allValid(dir))
    }

    /** The standing set's origin stamp, or null when none stands. */
    fun stamp(context: Context): String? =
        runCatching {
            // Capped: a stamp is one short line; a foreign
            // oversized file is no stamp, never a whole read.
            StoredFileGuard.readTextCapped(
                File(context.applicationContext.filesDir, STAMP_FILE), 256,
            )?.trim()
        }.getOrNull()

    private fun writeStamp(dir: File, value: String) {
        runCatching {
            val temp = File(dir, "$STAMP_FILE.tmp")
            temp.writeText(value + "\n")
            syncFile(temp)
            if (!temp.renameTo(File(dir, STAMP_FILE))) {
                temp.delete()
                File(dir, STAMP_FILE).writeText(value + "\n")
            }
            syncDir(dir)
        }
    }

    /** A downloaded set stands now; extraction keeps hands off it. */
    private fun stampDownloaded(dir: File) {
        writeStamp(dir, "downloaded:" + System.currentTimeMillis())
    }

    /**
     * Extracts the geo set already bundled in the APK, PattNG
     * initAssets shape with the generation stamp its Psiphon
     * list carries. The AndroidLibXrayLite AAR ships all three
     * files as assets, about 9.2 MB compressed in every APK,
     * and until now nothing extracted them: first connect
     * downloaded 30 MB through the entry for data already on
     * the phone. Zero APK growth, routing ready beside the
     * list download, background refresh then brings the
     * chosen source over the bundled set on the proven road.
     * The whole set stages, validates and applies through the
     * same journal as a download, so the live set is always
     * one generation. Synchronous on the caller's background
     * thread; true when a valid set stands afterwards.
     */
    fun extractBundled(context: Context): Boolean {
        val appContext = context.applicationContext
        val dir = appContext.filesDir
        synchronized(geoLock) { recoverLocked(dir) }
        val generation = app.wayout.BuildConfig.GEO_BUNDLED_GENERATION
        when (
            GeoRoadPolicy.stampDecision(
                standingValid = allValid(dir),
                stamp = stamp(appContext),
                bundledGeneration = generation,
            )
        ) {
            GeoRoadPolicy.StampDecision.KEEP -> return allValid(dir)
            GeoRoadPolicy.StampDecision.KEEP_STAMP_LEGACY -> {
                writeStamp(dir, "downloaded:legacy")
                LivingLog.log(
                    "APP",
                    "geo standing set predates stamp, recorded downloaded, extraction stands down",
                )
                return true
            }
            GeoRoadPolicy.StampDecision.EXTRACT -> Unit
        }
        val tag = "bundled-" + operationSeq.incrementAndGet()
        val staged = LinkedHashMap<String, File>()
        for (name in FILE_NAMES) {
            val temp = File(dir, "$name.$tag.download")
            temp.delete()
            val copied = runCatching {
                appContext.assets.open(name).use { input ->
                    temp.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                isValid(temp)
            }.getOrDefault(false)
            if (!copied) {
                LivingLog.log(
                    "APP",
                    "bundled geo extract failed or invalid, keeping what is on disk",
                    mapOf("file" to name, "generation" to generation),
                )
                temp.delete()
                staged.values.forEach { it.delete() }
                return allValid(dir)
            }
            staged[name] = temp
        }
        val applied = synchronized(geoLock) {
            recoverLocked(dir)
            // A download may have landed while extraction
            // copied: a downloaded set is never overwritten.
            val nowStamp = stamp(appContext)
            if (nowStamp?.startsWith("downloaded") == true &&
                allValid(dir)
            ) {
                staged.values.forEach { it.delete() }
                false
            } else if (applySetLocked(dir, staged)) {
                writeStamp(
                    dir,
                    "bundled:" + generation + ":" +
                        System.currentTimeMillis(),
                )
                true
            } else {
                staged.values.forEach { it.delete() }
                false
            }
        }
        if (applied) {
            LivingLog.log(
                "APP",
                "bundled geo extracted from apk assets",
                mapOf("generation" to generation),
            )
        }
        return allValid(dir)
    }

    /**
     * Downloads the three files for the saved source on a background
     * thread and reports through [onDone], which fires on that thread:
     * true when the live files were replaced and the update time saved,
     * false when anything failed and the old files were kept.
     * Single-flight: a second call while one update runs coalesces
     * onto the running update and its callback fires with the same
     * result, instead of stacking a thread and a second download
     * set behind the first.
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
    fun update(
        context: Context,
        tunnelOnly: Boolean = false,
        onDone: (Boolean) -> Unit,
    ) {
        val appContext = context.applicationContext
        synchronized(updateGate) {
            if (updateRunning) {
                updateCallbacks.add(onDone)
                LivingLog.log("APP", "routing data update already running, callback coalesced")
                return
            }
            updateRunning = true
            updateCallbacks.add(onDone)
        }
        Thread({
            var ok = false
            try {
                ok = updateDownload(appContext, tunnelOnly)
            } catch (e: Throwable) {
                LivingLog.log(
                    "APP", "routing data update error",
                    mapOf("error" to (e.message ?: e.javaClass.simpleName)),
                )
            }
            val callbacks = synchronized(updateGate) {
                updateRunning = false
                val copy = ArrayList(updateCallbacks)
                updateCallbacks.clear()
                copy
            }
            for (callback in callbacks) runCatching { callback(ok) }
        }, "wayout-geo-update").apply {
            try {
                start()
            } catch (e: Throwable) {
                LivingLog.log(
                    "APP", "routing data update could not start",
                    mapOf("error" to (e.message ?: e.javaClass.simpleName)),
                )
                val callbacks = synchronized(updateGate) {
                    updateRunning = false
                    val copy = ArrayList(updateCallbacks)
                    updateCallbacks.clear()
                    copy
                }
                for (callback in callbacks) runCatching { callback(false) }
            }
        }
    }

    /** The update download set, outside the geo lock; only the apply takes it. */
    private fun updateDownload(
        appContext: Context,
        tunnelOnly: Boolean = false,
    ): Boolean {
        val source = Engine.geoSource(appContext)
        val dir = appContext.filesDir
        synchronized(geoLock) { recoverLocked(dir) }
        val downloads = downloadsFor(source)
        val tag = "update-" + operationSeq.incrementAndGet()
        val staged = LinkedHashMap<String, File>()
        val paths = ArrayList<String>()
        var usedDirect = false
        for ((name, url) in downloads) {
            val dest = File(dir, "$name.$tag.download")
            dest.delete()
            val viaTunnel = SocksHttp.download(
                AetherSupervisor.PORT, url, dest, ENTRY_DOWNLOAD_TIMEOUT_MS,
            ) && isValid(dest)
            if (viaTunnel) {
                staged[name] = dest
                paths.add("$name:tunnel")
                continue
            }
            dest.delete()
            if (tunnelOnly || !directAllowedNow()) {
                LivingLog.log(
                    "APP",
                    "geo update tunnel download failed while connected, no direct fallback",
                    mapOf("file" to name),
                )
                staged.values.forEach { it.delete() }
                LivingLog.log("APP", "routing data update failed", mapOf("source" to source))
                return false
            }
            if (!downloadDirect(url, dest) || !isValid(dest)) {
                dest.delete()
                staged.values.forEach { it.delete() }
                LivingLog.log("APP", "routing data update failed", mapOf("source" to source))
                return false
            }
            usedDirect = true
            staged[name] = dest
            paths.add("$name:direct-off")
        }
        if (usedDirect && !directAllowedNow()) {
            // A session began while direct downloads ran: discard
            // the set rather than apply it beside the tunnel.
            staged.values.forEach { it.delete() }
            LivingLog.log(
                "APP",
                "geo update discarded, session began during direct download",
                mapOf("source" to source),
            )
            return false
        }
        val applied = synchronized(geoLock) {
            recoverLocked(dir)
            applySetLocked(dir, staged)
        }
        if (!applied) {
            staged.values.forEach { it.delete() }
            LivingLog.log("APP", "routing data update failed", mapOf("source" to source))
            return false
        }
        stampDownloaded(dir)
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

    private fun syncFile(file: File): Boolean = runCatching {
        java.io.RandomAccessFile(file, "rw").use { it.fd.sync() }
    }.isSuccess

    private fun syncDir(dir: File) {
        runCatching {
            java.io.RandomAccessFile(dir, "r").use { it.fd.sync() }
        }
    }

    /**
     * Crash recovery for an interrupted apply, run under the geo
     * lock at every geo touch. The journal names the set that was
     * being applied and the staged file for each name. When every
     * name is either already applied or still has a valid staged
     * file, the apply completes forward; otherwise the backups
     * roll the whole set back. Either way the journal, backups
     * and staged files are gone afterwards, so nothing stray
     * accumulates. A backup or staged file with no journal, left
     * by a build before the journal existed, is restored when
     * the live file is missing or invalid and deleted otherwise.
     */
    /**
     * Pure orphan verdict, unit-tested: a tagged staged
     * download (or stamp/journal temp) older than any live
     * operation can be. The first file of a live set stands
     * untouched while the rest download: three files, each
     * up to [ENTRY_DOWNLOAD_TIMEOUT_MS] through the tunnel
     * and the same again direct on the update road, is
     * twelve minutes before validation and apply, so the
     * old ten minute bound swept live staged files out from
     * under a running update. Thirty minutes is past twice
     * that worst live age; untouched past it means the
     * process that staged it died, was killed, or was
     * replaced by an update mid-download. Without this sweep those files,
     * up to a whole geo set each, accumulate in filesDir for
     * the life of the install: the operation tag restarts
     * with the process, so only the first tag's names are
     * ever reused and deleted.
     */
    internal fun isOrphanStagedFile(name: String, ageMs: Long): Boolean {
        if (ageMs < ORPHAN_STAGED_MIN_AGE_MS) return false
        if (name == "$STAMP_FILE.tmp" || name == "$JOURNAL.tmp") return true
        return FILE_NAMES.any { base ->
            name.startsWith("$base.") && name.endsWith(".download") &&
                name.length > base.length + ".download".length + 1
        }
    }

    private const val ORPHAN_STAGED_MIN_AGE_MS = 30L * 60 * 1000

    /** Deletes orphan staged files; caller holds the geo lock and no journal stands. */
    private fun sweepOrphanStagedLocked(dir: File) {
        val nowMs = System.currentTimeMillis()
        runCatching {
            dir.listFiles()?.forEach { candidate ->
                if (candidate.isFile &&
                    isOrphanStagedFile(candidate.name, nowMs - candidate.lastModified())
                ) {
                    if (candidate.delete()) {
                        LivingLog.log(
                            "APP", "geo orphan staged file swept",
                            mapOf("file" to candidate.name),
                        )
                    }
                }
            }
        }
    }

    private fun recoverLocked(dir: File) {
        val journal = File(dir, JOURNAL)
        if (!journal.isFile) {
            sweepOrphanStagedLocked(dir)
            for (name in FILE_NAMES) {
                val backup = File(dir, "$name.bak")
                if (backup.isFile) {
                    val live = File(dir, name)
                    if (!isValid(live) && isValid(backup)) {
                        live.delete()
                        backup.renameTo(live)
                        LivingLog.log(
                            "APP", "geo backup restored, no journal",
                            mapOf("file" to name),
                        )
                    } else {
                        backup.delete()
                    }
                }
                val legacyStaged = File(dir, "$name.download")
                if (legacyStaged.exists()) legacyStaged.delete()
            }
            return
        }
        val entries = runCatching {
            // Capped: the journal names three files; an
            // oversized foreign journal reads as no entries
            // and is deleted below, never held whole.
            (StoredFileGuard.readTextCapped(journal, 64 * 1024) ?: "")
                .lines().mapNotNull { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0) null else line.substring(0, tab) to line.substring(tab + 1)
            }.filter { (name, stagedName) ->
                // The journal is ours, but a torn or foreign one
                // must never name a path outside this directory.
                name in FILE_NAMES && stagedName.startsWith("$name.") &&
                    stagedName.endsWith(".download") && '/' !in stagedName
            }
        }.getOrDefault(emptyList())
        if (entries.isEmpty()) {
            journal.delete()
            return
        }
        val canComplete = entries.all { (name, stagedName) ->
            val staged = File(dir, stagedName)
            (staged.isFile && isValid(staged)) ||
                (!staged.exists() && isValid(File(dir, name)))
        }
        if (canComplete) {
            for ((name, stagedName) in entries) {
                val staged = File(dir, stagedName)
                val live = File(dir, name)
                val backup = File(dir, "$name.bak")
                if (staged.isFile) {
                    if (live.exists() && !backup.exists()) live.renameTo(backup)
                    live.delete()
                    staged.renameTo(live)
                }
                backup.delete()
            }
            LivingLog.log("APP", "geo apply recovered forward after interruption")
        } else {
            for ((name, stagedName) in entries) {
                val live = File(dir, name)
                val backup = File(dir, "$name.bak")
                File(dir, stagedName).delete()
                if (backup.isFile) {
                    live.delete()
                    backup.renameTo(live)
                } else if (!isValid(live)) {
                    // Applied with no previous file to restore:
                    // a half set is worse than a missing file,
                    // which the ensure re-fetches.
                    live.delete()
                }
            }
            LivingLog.log("APP", "geo apply rolled back after interruption")
        }
        journal.delete()
        syncDir(dir)
    }

    /**
     * Applies staged files as one set under the geo lock: every
     * staged file is validated and fsynced before any live file
     * moves, the journal naming the set is written and synced
     * next, live files are renamed to backups, staged files
     * renamed in, and any failure rolls the backups back. A
     * crash anywhere after the journal is recovered by
     * recoverLocked at the next geo touch. The live set is
     * therefore always one whole generation, never a mix, and a
     * corrupt staged file is never renamed in.
     */
    private fun applySetLocked(dir: File, staged: Map<String, File>): Boolean {
        if (staged.isEmpty()) return true
        for ((name, file) in staged) {
            if (!isValid(file)) {
                LivingLog.log("APP", "geo staged file invalid, set not applied", mapOf("file" to name))
                return false
            }
            if (!syncFile(file)) {
                LivingLog.log("APP", "geo staged file fsync failed, set not applied", mapOf("file" to name))
                return false
            }
        }
        val journal = File(dir, JOURNAL)
        val journalTemp = File(dir, "$JOURNAL.tmp")
        val journalWritten = runCatching {
            journalTemp.writeText(
                staged.entries.joinToString("\n") { (name, file) -> name + "\t" + file.name } + "\n",
            )
            syncFile(journalTemp) && journalTemp.renameTo(journal)
        }.getOrDefault(false)
        if (!journalWritten) {
            journalTemp.delete()
            LivingLog.log("APP", "geo apply journal failed, set not applied")
            return false
        }
        syncDir(dir)
        val backedUp = ArrayList<String>()
        val applied = ArrayList<String>()
        fun rollback() {
            for (name in applied) File(dir, name).delete()
            for (name in backedUp) {
                val backup = File(dir, "$name.bak")
                if (backup.exists() && !backup.renameTo(File(dir, name))) {
                    LivingLog.log(
                        "APP", "geo rollback could not restore a file",
                        mapOf("file" to name),
                    )
                }
            }
            journal.delete()
            syncDir(dir)
        }
        for (name in staged.keys) {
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
        for ((name, file) in staged) {
            if (!file.renameTo(File(dir, name))) {
                rollback()
                return false
            }
            applied.add(name)
        }
        for (name in backedUp) File(dir, "$name.bak").delete()
        journal.delete()
        syncDir(dir)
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
            // Redirects are followed by the connection; the
            // landing URL must still be HTTPS, never a downgrade
            // a redirect slipped in.
            if (connection.url.protocol != "https") return false
            val declared = connection.contentLengthLong
            if (declared > MAX_FILE_BYTES) return false
            var total = 0L
            connection.inputStream.use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val remainingMs = deadlineMs - System.currentTimeMillis()
                        if (remainingMs <= 0) return false
                        // One read may not outlive the deadline:
                        // the read timeout shrinks to what remains.
                        connection.readTimeout = remainingMs.coerceAtMost(30_000L).toInt()
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_FILE_BYTES) return false
                        output.write(buffer, 0, n)
                    }
                }
            }
            // A declared length that did not arrive whole is a
            // truncation, however clean the stream end looked.
            dest.length() > 0 && (declared < 0 || total == declared)
        } catch (e: Exception) {
            false
        } finally {
            connection?.disconnect()
        }
    }
}
