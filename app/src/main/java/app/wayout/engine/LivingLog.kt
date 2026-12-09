package app.wayout.engine

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The living log: a structured, timestamped record of what the engine did and
 * why, kept as JSON lines in a size-capped file the user can export and send.
 * Candidates appear by name and endpoint only; credentials never enter it.
 */
object LivingLog {
    private const val MAX_BYTES = 512 * 1024
    private val lock = Any()
    private var file: File? = null
    private val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
    private val listeners = ArrayList<(String) -> Unit>()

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
            previous?.uncaughtException(thread, error)
        }
    }

    fun addListener(listener: (String) -> Unit) {
        synchronized(lock) { listeners.add(listener) }
    }

    fun removeListener(listener: (String) -> Unit) {
        synchronized(lock) { listeners.remove(listener) }
    }

    fun log(category: String, message: String, fields: Map<String, String> = emptyMap()) {
        val line = buildString {
            append("{\"t\":\"").append(stamp.format(Date())).append("\"")
            append(",\"cat\":\"").append(category).append("\"")
            append(",\"msg\":\"").append(escape(message)).append("\"")
            for ((k, v) in fields) {
                append(",\"").append(escape(k)).append("\":\"").append(escape(v)).append("\"")
            }
            append("}")
        }
        synchronized(lock) {
            val f = file
            if (f != null) {
                if (f.exists() && f.length() > MAX_BYTES) rotate(f)
                runCatching { f.appendText(line + "\n") }
            }
            for (listener in listeners) runCatching { listener(line) }
        }
    }

    fun exportFile(context: Context): File {
        val src = synchronized(lock) { file }
        val out = File(context.cacheDir, "wayout-log-${System.currentTimeMillis()}.jsonl")
        val header = buildString {
            append("{\"t\":\"").append(stamp.format(Date())).append("\"")
            append(",\"cat\":\"APP\",\"msg\":\"log export\"")
            append(",\"app\":\"WayOut ").append(app.wayout.BuildConfig.VERSION_NAME).append("\"")
            append(",\"device\":\"").append(escape(android.os.Build.MODEL ?: "")).append("\"")
            append(",\"android\":\"").append(android.os.Build.VERSION.SDK_INT).append("\"")
            append("}\n")
        }
        out.writeText(header)
        if (src != null && src.exists()) out.appendText(src.readText())
        return out
    }

    private fun rotate(f: File) {
        val text = runCatching { f.readText() }.getOrDefault("")
        val half = text.substring(text.length / 2)
        val cut = half.indexOf('\n')
        runCatching { f.writeText(if (cut >= 0) half.substring(cut + 1) else half) }
    }

    private fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")
}
