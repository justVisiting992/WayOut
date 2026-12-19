package app.wayout.engine

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The living log: a structured, timestamped record of what the engine did and
 * why, kept as JSON lines in a size-capped file the user can export and send.
 * Candidates appear by name and endpoint only; credentials never enter it.
 *
 * Bounds (named adaptation, no proven source carries this log): the writer
 * queue is bounded and drops with a counter instead of growing without limit
 * behind a stuck disk, every field is length-capped so one core status line
 * cannot bloat the file, and the shareable export redacts IP addresses,
 * connection destinations, candidate endpoints and hosts, UUIDs,
 * auth and private-key shapes wherever they appear, the network key
 * (Wi-Fi name or carrier) and the device model, and is produced on a
 * background thread from a snapshot the writer thread takes, never
 * by file IO on the caller's thread and never by reading the live
 * file under the writer. Credential-shaped fields and message
 * shapes are redacted before they enter the file at all. What the
 * export still holds, and the share warning says so: candidate
 * names, countries, timing, and the entry SNI and fingerprint kind.
 */
object LivingLog {
    private const val MAX_BYTES = 512 * 1024
    private const val MAX_QUEUE_LINES = 512
    private const val MAX_CATEGORY_CHARS = 64
    private const val MAX_MESSAGE_CHARS = 2_048
    private const val MAX_FIELD_KEY_CHARS = 128
    private const val MAX_FIELD_VALUE_CHARS = 2_048
    private const val MAX_EXPORT_BYTES = 1024 * 1024
    private const val MAX_EXPORT_LINE_CHARS = 8_192

    private val lock = Any()
    private var file: File? = null

    // SimpleDateFormat is not thread-safe: one per thread (audit medium).
    private val stamp = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
    }

    // One Date per thread beside its format: a log line must
    // not allocate a Date on top of the stack trace it already
    // pays for.
    private val stampDate = ThreadLocal.withInitial { Date() }

    private fun stampNow(): String =
        stamp.get()!!.format(stampDate.get()!!.apply { time = System.currentTimeMillis() })

    // Copy-on-write listener snapshot: log reads the volatile
    // list with no allocation and no lock, add and remove
    // replace it under the lock.
    @Volatile
    private var listeners: List<(String) -> Unit> = emptyList()

    private val exportSeq = AtomicLong(0)

    // Slice 3: file IO runs on one writer thread, never under the
    // listener lock and never on a core callback thread. Order is
    // the enqueue order. The queue is bounded: a producer faster
    // than the disk drops lines and counts them, and the writer
    // records the drop count in the file itself, so the loss is
    // never silent and memory never grows without bound.
    private val droppedLines = AtomicLong(0)

    // Verbose diagnostics: one sequence number per line, so a
    // gap in an export names dropped lines exactly and lines
    // from racing threads order by issue, not by timestamp ties.
    private val lineSeq = AtomicLong(0)

    /**
     * The calling frame as Class.method:line, [skip] frames above
     * the direct caller. Start and stop functions capture this at
     * entry so their log lines name the actor that asked, not
     * only themselves. Logging only, no state read.
     */
    fun callerName(skip: Int = 0): String {
        // Walk the trace in place: filtering it allocated a
        // list on every log line.
        var remaining = skip
        for (frame in Thread.currentThread().stackTrace) {
            val cls = frame.className
            if (cls.contains("LivingLog") || cls.startsWith("java.lang.Thread")) continue
            if (remaining-- > 0) continue
            return cls.substringAfterLast('.') + "." + frame.methodName + ":" + frame.lineNumber
        }
        return "unknown"
    }
    /** Privacy-safe identity: SHA-256 prefix, equality without the value. */
    fun hash8(value: String?): String {
        if (value.isNullOrEmpty()) return "none"
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .take(4).joinToString("") { "%02x".format(it) }
    }

    private val writer = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_QUEUE_LINES),
        { r -> Thread(r, "wayout-livinglog").apply { isDaemon = true } },
        { _, _ -> droppedLines.incrementAndGet() },
    )

    // Export IO runs here, not on the UI thread that asked for the
    // share sheet. The caller still waits for the file, because the
    // share intent needs it, but the reading, redacting and writing
    // happen off the main thread and are size-bounded.
    private val exporter = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(4),
        { r -> Thread(r, "wayout-log-export").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    fun init(context: Context) {
        synchronized(lock) {
            if (file != null) return
            val dir = File(context.filesDir, "logs").apply { mkdirs() }
            file = File(dir, "wayout-log.jsonl")
        }
        installCrashRecorder(context)
    }

    /** Records an uncaught exception into the log file before the process dies, so a crash explains itself in the next export. */
    private fun installCrashRecorder(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous != null && previous.javaClass.name.contains("LivingLog")) return
        val appContext = context.applicationContext
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                init(appContext)
                log(
                    "APP",
                    "crash on thread ${thread.name}",
                    mapOf(
                        "error" to (error.message ?: error.javaClass.simpleName),
                        "type" to error.javaClass.name,
                        // The stack trace, causes included: type and
                        // message alone cannot name the crashing
                        // line. The field cap in log() bounds it,
                        // top frames first, and scrubText still
                        // runs over it like every field.
                        "stack" to error.stackTraceToString(),
                    ),
                )
            } catch (ignored: Throwable) {
            }
            // Flush queued lines before delegating. An interrupt
            // here must not skip the previous handler.
            var interrupted = false
            try {
                writer.submit { }.get(2, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                interrupted = true
            } catch (ignored: Throwable) {
            }
            if (interrupted) Thread.currentThread().interrupt()
            previous?.uncaughtException(thread, error)
        }
    }

    fun addListener(listener: (String) -> Unit) {
        synchronized(lock) {
            if (listener !in listeners) listeners = listeners + listener
        }
    }

    fun removeListener(listener: (String) -> Unit) {
        synchronized(lock) { listeners = listeners - listener }
    }

    /**
     * True when a field key names a credential: password,
     * secret, token, auth, a private key, a UUID. Its value
     * never enters the file, whatever the caller passed.
     * Checked with ignore-case contains, no lowercase copy of
     * the key per field per line.
     */
    private fun isCredentialKey(key: String): Boolean =
        key.contains("password", true) || key.contains("passwd", true) ||
            key.contains("secret", true) || key.contains("token", true) ||
            key.contains("credential", true) || key.contains("privatekey", true) ||
            key.contains("private_key", true) || key.contains("private-key", true) ||
            key.contains("uuid", true) || key.contains("authorization", true) ||
            key.equals("pass", true) || key.equals("auth", true) ||
            key.equals("psk", true)

    /**
     * Redacts credential shapes inside free text, message or
     * field value, before it enters the file. Fast path: text
     * with no keyword and no UUID shape is returned untouched,
     * so an ordinary line pays a few contains checks, not the
     * whole regex set.
     */
    private fun scrubText(text: String): String {
        val suspicious = text.contains("password", true) ||
            text.contains("passwd", true) || text.contains("secret", true) ||
            text.contains("token", true) || text.contains("private", true) ||
            text.contains("auth", true) || text.contains("bearer", true) ||
            text.contains("host", true) || text.contains("networkkey", true) ||
            text.contains("uuid", true) ||
            text.contains("://") || uuidShapePresent(text)
        return if (suspicious) redact(text) else text
    }

    /** Cheap UUID shape check: 8 hex, a dash, then hex and dashes. */
    private fun uuidShapePresent(text: String): Boolean {
        var run = 0
        for (i in text.indices) {
            val c = text[i]
            if (c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F') {
                run++
            } else {
                if (c == '-' && run == 8 && i + 4 < text.length) return true
                run = 0
            }
        }
        return false
    }

    fun log(category: String, message: String, fields: Map<String, String> = emptyMap()) {
        // Verbose diagnostics: every line names its thread and
        // caller, so a transition can be traced to its actor.
        // The line is built directly, no intermediate field map:
        // this runs on core callback threads beside live
        // traffic, and every allocation here is battery.
        val line = buildString(256) {
            append("{\"t\":\"").append(stampNow()).append("\"")
            append(",\"cat\":\"").append(escape(cap(category, MAX_CATEGORY_CHARS))).append("\"")
            append(",\"msg\":\"")
                .append(escape(cap(scrubText(message), MAX_MESSAGE_CHARS))).append("\"")
            append(",\"seq\":\"").append(lineSeq.incrementAndGet()).append("\"")
            for ((key, value) in fields) {
                append(",\"").append(escape(cap(key, MAX_FIELD_KEY_CHARS))).append("\":\"")
                    .append(
                        escape(
                            cap(
                                if (isCredentialKey(key)) "[redacted]" else scrubText(value),
                                MAX_FIELD_VALUE_CHARS,
                            ),
                        ),
                    )
                    .append("\"")
            }
            append("}")
        }
        val f = synchronized(lock) { file }
        if (f != null) {
            try {
                writer.execute {
                    val dropped = droppedLines.getAndSet(0)
                    if (dropped > 0) {
                        appendLine(
                            f,
                            "{\"t\":\"" + stampNow() +
                                "\",\"cat\":\"APP\",\"msg\":\"log lines dropped, writer queue full\"" +
                                ",\"dropped\":\"" + dropped + "\"}",
                        )
                    }
                    appendLine(f, line)
                }
            } catch (e: RejectedExecutionException) {
                droppedLines.incrementAndGet()
            }
        }
        // Listeners run outside the lock: a slow listener (disk,
        // IPC) must never block core callback threads (audit medium).
        for (listener in listeners) runCatching { listener(line) }
    }

    // The writer thread's open stream, touched only on that
    // thread (append, rotate and the export snapshot all run
    // there). One open file and a flush per line replaces an
    // open, write and close per line; the flush keeps a crash
    // from losing the lines that explain it.
    private var writerStream: BufferedWriter? = null
    private var writerStreamFile: File? = null
    private var writerBytes = -1L

    private fun appendLine(f: File, line: String) {
        try {
            if (writerStream == null || writerStreamFile != f) {
                closeWriterStream()
                writerStream = BufferedWriter(
                    OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8),
                )
                writerStreamFile = f
                writerBytes = if (f.exists()) f.length() else 0L
            }
            if (writerBytes > MAX_BYTES) {
                closeWriterStream()
                rotate(f)
                writerStream = BufferedWriter(
                    OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8),
                )
                writerStreamFile = f
                writerBytes = if (f.exists()) f.length() else 0L
            }
            val stream = writerStream ?: return
            stream.write(line)
            stream.newLine()
            stream.flush()
            writerBytes += line.length + 1
        } catch (e: Throwable) {
            // A failed write closes the stream so the next line
            // reopens instead of writing into a broken handle.
            closeWriterStream()
        }
    }

    private fun closeWriterStream() {
        runCatching { writerStream?.close() }
        writerStream = null
        writerStreamFile = null
        writerBytes = -1L
    }

    /**
     * The shareable export: header plus the log with IP addresses
     * and connection destinations redacted, size-bounded, produced
     * on the export thread from a snapshot the writer thread takes
     * between lines, so the export never reads the live file under
     * an append or a rotate. The export lands in a temp file and
     * is renamed into place whole. On timeout or interrupt the
     * interrupt is restored and a separate header-only file is
     * returned: the caller never writes into the file the export
     * thread may still be producing, and every export name is
     * unique, so two exports cannot share one file.
     */
    fun exportFile(context: Context): File {
        val appContext = context.applicationContext
        val dir = File(appContext.cacheDir, "logs").apply { mkdirs() }
        // Old exports are share copies, not an archive: keep the
        // newest few, drop the rest, so repeated exports and a
        // timed-out export finishing late cannot grow the cache.
        runCatching {
            dir.listFiles()
                ?.filter { it.name.startsWith("wayout-log-") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(3)
                ?.forEach { it.delete() }
        }
        val stamp = System.currentTimeMillis().toString() + "-" + exportSeq.incrementAndGet()
        val out = File(dir, "wayout-log-$stamp.jsonl")
        var interrupted = false
        var done = false
        try {
            exporter.submit { writeExport(appContext, out) }.get(10, TimeUnit.SECONDS)
            done = out.isFile && out.length() > 0L
        } catch (e: InterruptedException) {
            interrupted = true
        } catch (ignored: Throwable) {
            // Timeout, rejection or IO failure: fall through to a
            // separate header-only file below.
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (!done) {
            val fallback = File(dir, "wayout-log-$stamp-header.jsonl")
            runCatching { fallback.writeText(exportHeader(appContext) + "\n") }
            return fallback
        }
        return out
    }

    private fun writeExport(context: Context, out: File) {
        val src = synchronized(lock) { file }
        // Snapshot on the writer thread: queued lines drain
        // first, the stream flushes, and the copy happens
        // between appends, never under one. The snapshot is
        // size-capped by the log cap itself.
        val snapshot = File(out.parentFile, out.name + ".snapshot")
        var haveSnapshot = false
        if (src != null) {
            var interrupted = false
            try {
                writer.submit {
                    runCatching { writerStream?.flush() }
                    haveSnapshot = runCatching {
                        if (src.isFile) {
                            src.inputStream().use { input ->
                                snapshot.outputStream().use { output -> input.copyTo(output) }
                            }
                            true
                        } else {
                            false
                        }
                    }.getOrDefault(false)
                }.get(5, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                interrupted = true
            } catch (ignored: Throwable) {
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        val temp = File(out.parentFile, out.name + ".tmp")
        try {
            temp.bufferedWriter().use { sink ->
                sink.write(exportHeader(context))
                sink.newLine()
                if (!haveSnapshot || !snapshot.isFile) return@use
                var written = 0L
                BufferedReader(InputStreamReader(snapshot.inputStream(), Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val raw = reader.readLine() ?: break
                        val line = redact(raw.take(MAX_EXPORT_LINE_CHARS))
                        written += line.length + 1
                        if (written > MAX_EXPORT_BYTES) {
                            sink.write(
                                "{\"t\":\"" + stampNow() +
                                    "\",\"cat\":\"APP\",\"msg\":\"log export truncated at size cap\"}",
                            )
                            sink.newLine()
                            break
                        }
                        sink.write(line)
                        sink.newLine()
                    }
                }
            }
            if (!temp.renameTo(out)) {
                temp.delete()
            }
        } finally {
            snapshot.delete()
            temp.delete()
        }
    }

    // Header truth, one compact line: exact build, cores, list
    // ground. No device model or manufacturer: they identify
    // the phone and explain nothing the Android version does not.
    private fun exportHeader(context: Context): String = buildString {
        append("{\"t\":\"").append(stampNow()).append("\"")
        append(",\"cat\":\"APP\",\"msg\":\"log export\"")
        append(",\"app\":\"WayOut ").append(app.wayout.BuildConfig.VERSION_NAME).append("\"")
        append(",\"code\":\"").append(app.wayout.BuildConfig.VERSION_CODE).append("\"")
        append(",\"build\":\"").append(app.wayout.BuildConfig.BUILD_COMMIT.take(12)).append("\"")
        append(",\"cores\":\"").append(app.wayout.BuildConfig.CORE_VERSIONS).append("\"")
        append(",\"android\":\"").append(android.os.Build.VERSION.SDK_INT).append("\"")
        val cache = File(context.filesDir, "mixed_cache.txt")
        append(",\"cacheAgeMs\":\"")
            .append(if (cache.isFile) (System.currentTimeMillis() - cache.lastModified()).coerceAtLeast(0L) else -1L)
            .append("\"")
        append(",\"cacheBytes\":\"").append(if (cache.isFile) cache.length() else -1L).append("\"")
        var seedBytes = -1L
        var seedCount = -1L
        runCatching {
            context.assets.open("mixed_seed.txt").use { input ->
                val buf = ByteArray(64 * 1024)
                seedBytes = 0L
                seedCount = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    seedBytes += n
                    for (i in 0 until n) if (buf[i] == '\n'.code.toByte()) seedCount++
                }
            }
        }
        append(",\"seedBytes\":\"").append(seedBytes).append("\"")
        append(",\"seedCount\":\"").append(seedCount).append("\"")
        append("}")
    }

    /** Keeps the newest half of the file, streamed from a bounded tail read, never the whole file in memory. */
    private fun rotate(f: File) {
        runCatching {
            val length = f.length()
            val keepFrom = length / 2
            val tail = RandomAccessFile(f, "r").use { raf ->
                raf.seek(keepFrom)
                val buffer = ByteArray((length - keepFrom).toInt().coerceAtMost(MAX_BYTES))
                var read = 0
                while (read < buffer.size) {
                    val n = raf.read(buffer, read, buffer.size - read)
                    if (n < 0) break
                    read += n
                }
                buffer.copyOf(read)
            }
            val text = tail.decodeToString()
            val cut = text.indexOf('\n')
            // Temp plus rename: a crash mid-rotate leaves the
            // old file or the trimmed one, never a torn half.
            val temp = File(f.parentFile, f.name + ".rotate")
            temp.writeText(if (cut >= 0) text.substring(cut + 1) else text)
            if (!temp.renameTo(f)) temp.delete()
        }
    }

    private fun cap(value: String, maxChars: Int): String {
        if (value.length <= maxChars) return value
        var end = maxChars
        if (end > 0 && value[end - 1].isHighSurrogate()) end--
        return value.substring(0, end) + "...[truncated]"
    }

    // Destination and address shapes the core and Aether lines carry.
    // Xray access lines name the target as tcp:host:port or
    // udp:host:port; dial errors name ip:port pairs. Both are the
    // user's browsing destinations in a shareable file, so they are
    // redacted while the outbound tag and error kind stay readable.
    private val destinationReg = Regex("""\b(tcp|udp):(\[[^\]]+]|[^\s:\"]+):(\d{1,5})\b""")
    // The network key field carries the Wi-Fi name or the carrier
    // ("wifi:<ssid>", "cell:<operator>"); the kind stays, the name
    // goes. The endpoint field carries a candidate server domain
    // and port; the whole value goes.
    private val networkKeyReg = Regex(""""network":"(wifi|cell):[^"]*"""")
    private val endpointReg = Regex(""""endpoint":"[^"]*"""")
    // Identity and destination fields by name, whatever key
    // spelling the caller used: the network key and its parts,
    // host and server names, auth and UUID values. The key
    // stays readable, the value goes.
    private val identityFieldReg = Regex(
        """(?i)"(networkkey|network|ssid|operator|host|hostname|server|endpoint|address|auth|authorization|uuid|privatekey|private_key|manufacturer|brand|model|device)"(\s*:\s*)"[^"]*""",
    )
    private val uuidReg = Regex(
        """\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""",
    )
    private val ipv4Reg = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?\b""")
    // Credential shapes Aether and core lines can carry: URL
    // userinfo, key=value and key: value secrets, bearer tokens.
    private val urlUserinfoReg = Regex("""(\b[a-zA-Z][a-zA-Z0-9+.-]*://)[^/\s:@"]+:[^/\s@"]+@""")
    private val secretAssignReg = Regex(
        """(?i)\b(password|passwd|pass|secret|token|api[-_]?key|access[-_]?key|private[-_]?key|uuid|auth|authorization|networkkey|host)(["']?\s*[:=]\s*)("[^"]*"|'[^']*'|\S+)""",
    )
    private val bearerReg = Regex("""(?i)\bBearer\s+\S+""")
    private val ipv6Reg = Regex("""\b(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}\b""")

    /**
     * Redacts IP addresses, tcp/udp destinations, candidate
     * endpoints, the network key's name and credential shapes
     * (URL userinfo, secret assignments, bearer tokens) from one
     * log line. Used by the export, by CoreManager before core
     * log tails enter the living log, and by AetherSupervisor
     * before Aether's own lines do.
     */
    fun redact(text: String): String {
        // Each shape runs only when its marker is present: a
        // plain line pays contains checks, not eight regex
        // passes. The markers are necessary conditions for
        // their shapes, so nothing a shape would catch is
        // skipped.
        var result = text
        if ("://" in result) {
            result = urlUserinfoReg.replace(result) { match ->
                match.groupValues[1] + "[redacted]@"
            }
        }
        if (result.contains("password", true) || result.contains("passwd", true) ||
            result.contains("secret", true) || result.contains("token", true) ||
            result.contains("private", true) || result.contains("auth", true) ||
            result.contains("uuid", true) || result.contains("host", true) ||
            result.contains("networkkey", true) || result.contains("pass", true) ||
            result.contains("api", true) || result.contains("access", true)
        ) {
            result = secretAssignReg.replace(result) { match ->
                // Preserve the value quoting: "pass":"quick"
                // once became "pass":[redacted] with no
                // closing quote, invalid JSON on every line
                // carrying such a field (2026-12-16 logs).
                val value = match.groupValues[3]
                match.groupValues[1] + match.groupValues[2] + when {
                    value.startsWith("\"") -> "\"[redacted]\""
                    value.startsWith("'") -> "'[redacted]'"
                    else -> "[redacted]"
                }
            }
        }
        if (result.contains("bearer", true)) {
            result = bearerReg.replace(result, "Bearer [redacted]")
        }
        if ('"' in result) {
            result = identityFieldReg.replace(result) { match ->
                "\"" + match.groupValues[1] + "\"" + match.groupValues[2] + "\"[redacted]\""
            }
            result = networkKeyReg.replace(result) { match ->
                "\"network\":\"" + match.groupValues[1] + ":[redacted]\""
            }
            result = endpointReg.replace(result, "\"endpoint\":\"[redacted]\"")
        }
        if ('-' in result) {
            result = uuidReg.replace(result, "[uuid]")
        }
        if ("tcp:" in result || "udp:" in result) {
            result = destinationReg.replace(result) { match ->
                match.groupValues[1] + ":[destination]"
            }
        }
        if ('.' in result) {
            result = ipv4Reg.replace(result, "[ip]")
        }
        if (':' in result) {
            result = ipv6Reg.replace(result) { match ->
                // Clock times and short colon pairs are not addresses:
                // a real IPv6 literal carries at least three colons or
                // a double colon.
                val value = match.value
                if (value.contains("::") || value.count { it == ':' } >= 3) "[ip]" else value
            }
        }
        // Exported lines must stay valid JSON: repair the two
        // shapes seen in real exports, an extra quote after a
        // redacted value and a torn closing brace.
        result = Regex("\"\\[redacted\\]\"\"+").replace(result, "\"[redacted]\"")
        if (result.startsWith("{") && !result.endsWith("}")) result += "}"
        return result
    }

    /** Full JSON string escaping: quote, backslash, and every control character. */
    private fun escape(s: String): String {
        // Fast path: most field values need no escaping and are
        // returned as they are, no copy.
        var clean = true
        for (c in s) {
            if (c == '"' || c == '\\' || c < ' ') {
                clean = false
                break
            }
        }
        if (clean) return s
        return buildString(s.length) {
        for (c in s) {
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c == '\b' -> append("\\b")
                c == '\u000C' -> append("\\f")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        }
    }
}
