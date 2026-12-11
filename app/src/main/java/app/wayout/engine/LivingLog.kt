package app.wayout.engine

import android.content.Context
import java.io.BufferedReader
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
 * connection destinations, candidate endpoints, the network key (Wi-Fi
 * name or carrier) and the device model, and is produced on a background
 * thread, never by file IO on the caller's thread. What the export still
 * holds, and the share warning says so: candidate names, countries,
 * timing, the entry SNI and fingerprint kind, and error text that can
 * name a host.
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
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
    }

    private fun stampNow(): String = stamp.get()!!.format(Date())
    private val listeners = ArrayList<(String) -> Unit>()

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
    fun callerName(skip: Int = 0): String =
        Thread.currentThread().stackTrace
            .filter { !it.className.contains("LivingLog") && !it.className.startsWith("java.lang.Thread") }
            .getOrNull(skip)
            ?.let { it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber }
            ?: "unknown"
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
        synchronized(lock) { listeners.add(listener) }
    }

    fun log(category: String, message: String, fields: Map<String, String> = emptyMap()) {
        // Verbose diagnostics: every line names its thread and
        // caller, so a transition can be traced to its actor.
        val caller = callerName(0)
        val allFields = linkedMapOf(
            "seq" to lineSeq.incrementAndGet().toString(),
            "thread" to Thread.currentThread().name,
            "caller" to caller,
        ).apply { putAll(fields) }
        val line = buildString {
            append("{\"t\":\"").append(stampNow()).append("\"")
            append(",\"cat\":\"").append(escape(cap(category, MAX_CATEGORY_CHARS))).append("\"")
            append(",\"msg\":\"").append(escape(cap(message, MAX_MESSAGE_CHARS))).append("\"")
            for ((k, v) in allFields) {
                append(",\"").append(escape(cap(k, MAX_FIELD_KEY_CHARS))).append("\":\"")
                    .append(escape(cap(v, MAX_FIELD_VALUE_CHARS))).append("\"")
            }
            append("}")
        }
        val snapshot: List<(String) -> Unit>
        val f: File?
        synchronized(lock) {
            f = file
            snapshot = ArrayList(listeners)
        }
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
        for (listener in snapshot) runCatching { listener(line) }
    }

    private fun appendLine(f: File, line: String) {
        if (f.exists() && f.length() > MAX_BYTES) rotate(f)
        runCatching { f.appendText(line + "\n") }
    }

    /**
     * The shareable export: header plus the log with IP addresses
     * and connection destinations redacted, size-bounded, produced
     * on the export thread. A drain of the writer queue happens on
     * that thread too, so the export is whole without the caller
     * doing IO. On timeout or interrupt the interrupt is restored
     * and a header-only file is returned rather than blocking the
     * share sheet forever.
     */
    fun exportFile(context: Context): File {
        val appContext = context.applicationContext
        val dir = File(appContext.cacheDir, "logs").apply { mkdirs() }
        val out = File(dir, "wayout-log-${System.currentTimeMillis()}.jsonl")
        var interrupted = false
        try {
            exporter.submit { writeExport(appContext, out) }.get(10, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            interrupted = true
        } catch (ignored: Throwable) {
            // Timeout, rejection or IO failure: fall through to the
            // header-only file below if nothing usable was written.
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (!out.isFile || out.length() == 0L) {
            runCatching { out.writeText(exportHeader() + "\n") }
        }
        return out
    }

    private fun writeExport(context: Context, out: File) {
        // Drain queued lines first so the export is whole.
        var interrupted = false
        try {
            writer.submit { }.get(5, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            interrupted = true
        } catch (ignored: Throwable) {
        }
        if (interrupted) Thread.currentThread().interrupt()
        val src = synchronized(lock) { file }
        out.bufferedWriter().use { sink ->
            sink.write(exportHeader())
            sink.newLine()
            if (src == null || !src.isFile) return
            var written = 0L
            BufferedReader(InputStreamReader(src.inputStream(), Charsets.UTF_8)).use { reader ->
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
    }

    private fun exportHeader(): String = buildString {
        append("{\"t\":\"").append(stampNow()).append("\"")
        append(",\"cat\":\"APP\",\"msg\":\"log export\"")
        append(",\"app\":\"WayOut ").append(app.wayout.BuildConfig.VERSION_NAME).append("\"")
        // No device model: it identifies the phone model in a
        // shareable file and explains nothing the Android version
        // does not.
        append(",\"android\":\"").append(android.os.Build.VERSION.SDK_INT).append("\"")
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
            f.writeText(if (cut >= 0) text.substring(cut + 1) else text)
        }
    }

    private fun cap(value: String, maxChars: Int): String =
        if (value.length <= maxChars) value else value.take(maxChars) + "...[truncated]"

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
    private val ipv4Reg = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?\b""")
    private val ipv6Reg = Regex("""\b(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}\b""")

    /**
     * Redacts IP addresses, tcp/udp destinations, candidate
     * endpoints and the network key's name from one log line.
     * Used by the export and by CoreManager before core log tails
     * enter the living log at all.
     */
    fun redact(text: String): String {
        var result = networkKeyReg.replace(text) { match ->
            "\"network\":\"" + match.groupValues[1] + ":[redacted]\""
        }
        result = endpointReg.replace(result, "\"endpoint\":\"[redacted]\"")
        result = destinationReg.replace(result) { match ->
            match.groupValues[1] + ":[destination]"
        }
        result = ipv4Reg.replace(result, "[ip]")
        result = ipv6Reg.replace(result) { match ->
            // Clock times and short colon pairs are not addresses:
            // a real IPv6 literal carries at least three colons or
            // a double colon.
            val value = match.value
            if (value.contains("::") || value.count { it == ':' } >= 3) "[ip]" else value
        }
        return result
    }

    /** Full JSON string escaping: quote, backslash, and every control character. */
    private fun escape(s: String): String = buildString(s.length) {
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
