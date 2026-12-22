// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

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
 *
 * Redaction is structural first: an export line is parsed as strict JSON,
 * redacted recursively by normalized key and by value shape, and re-encoded,
 * so quoting can never be torn by a replacement. A line that does not parse,
 * or is oversize, is replaced whole by a marker line; raw text inside a
 * string value is scrubbed with delimiter-aware shapes (assignments, auth
 * headers, proxy and subscription links, PEM blocks, addresses) that also
 * match at the very end of the string. Candidate names, SNI, fingerprint
 * kind, country and timing are not secrets and survive.
 *
 * Why it exists: Iran-road failures are decided from device logs, so
 * the log must carry decisive evidence (which layer failed: user
 * network, Cloudflare road, entry combination, exit pool) without
 * growing by megabytes, stalling live traffic, or leaking secrets
 * when shared. Callers log verdicts and counts, not raw payloads;
 * this file enforces caps, admission, redaction and export bounds
 * even when a caller hands it hostile or oversize text.
 *
 * File map: identity, salt and pseudonyms; crash recorder; key
 * classification; raw text scrub; strict JSON parse, redact and
 * re-encode; admission queue and chatter gate; line building and
 * the writer thread; rotation; bounded redacted export.
 *
 * Invariants: log() never does file IO on the caller's thread and
 * never blocks a core callback behind a slow listener or disk;
 * dropped lines are counted, never silent; the live file is never
 * read under the writer for export; export is a redacted snapshot
 * with its own byte budget and truncation marker.
 */
object LivingLog {
    private const val MAX_BYTES = 512 * 1024
    private const val MAX_QUEUE_LINES = 512
    private const val MAX_CATEGORY_CHARS = 64
    private const val MAX_MESSAGE_CHARS = 2_048
    private const val MAX_FIELD_KEY_CHARS = 64
    private const val MAX_FIELD_VALUE_CHARS = 2_048
    private const val MAX_FIELDS = 48
    private const val MAX_LINE_BYTES = 4_096
    private const val MAX_EXPORT_BYTES = 1024 * 1024
    private const val MAX_EXPORT_LINE_BYTES = 8_192

    private val lock = Any()
    @Volatile
    private var file: File? = null

    // One boot id per process, on every line and the export header, so
    // lines from before and after a restart never share a seq space
    // silently. Random, never derived from the device.
    internal val bootId: String = randomHex(8)

    // Per-install pseudonym salt, persisted beside the log in the app's
    // private files dir. Until init loads it, an ephemeral salt stands
    // in, so a pseudonym is never an unsalted hash of a guessable value
    // (an SSID, a carrier, a peer). init must run before the first
    // pseudonym that has to match later ones; every current caller
    // inits from MainActivity or Engine start, before any hashing.
    @Volatile
    private var salt: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    @Volatile
    private var saltLoaded = false
    private val saltLock = Any()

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

    private fun randomHex(bytes: Int): String {
        val raw = ByteArray(bytes)
        SecureRandom().nextBytes(raw)
        return raw.joinToString("") { "%02x".format(it) }
    }

    /**
     * Privacy-safe identity: a salted HMAC-SHA256 pseudonym, 16 hex
     * chars, equality without the value and without an unsalted hash
     * a stranger can dictionary-attack against known SSIDs, carriers
     * or peers. [domain] separates uses, so the same value hashed as
     * a network and as a combination does not correlate. The stored
     * network key itself is never touched; only the value handed in
     * is read.
     */
    fun pseudonym(value: String?, domain: String = "log"): String {
        if (value.isNullOrEmpty()) return "none"
        return pseudonymWithSalt(salt, value, domain)
    }

    internal fun pseudonymWithSalt(salt: ByteArray, value: String, domain: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        mac.update(domain.toByteArray(Charsets.UTF_8))
        mac.update(0)
        val digest = mac.doFinal(value.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** Legacy name; now the salted [pseudonym], 16 hex chars. */
    fun hash8(value: String?): String = pseudonym(value)

    /**
     * Init contract: idempotent, safe from any thread, sets the file,
     * loads the pseudonym salt before stable pseudonyms are needed,
     * starts the writer and installs the crash recorder once. Logging
     * before init still queues through the same admission road.
     */
    fun init(context: Context) {
        synchronized(lock) {
            if (file == null) {
                val dir = File(context.filesDir, "logs").apply { mkdirs() }
                file = File(dir, "wayout-log.jsonl")
            }
        }
        loadSalt(context)
        ensureWriter()
        signalWriter()
        installCrashRecorder(context)
    }

    /**
     * Loads the per-install salt from the log directory, or persists
     * the ephemeral one on first run. A corrupt salt file is replaced:
     * pseudonyms rotate once rather than hashing unsalted forever.
     * The salt is never logged and never exported.
     */
    private fun loadSalt(context: Context) {
        if (saltLoaded) return
        synchronized(saltLock) {
            if (saltLoaded) return
            runCatching {
                val dir = File(context.applicationContext.filesDir, "logs").apply { mkdirs() }
                val saltFile = File(dir, "livinglog.salt")
                val stored = if (saltFile.isFile) {
                    val hex = StoredFileGuard.readTextCapped(saltFile, 128)
                        ?.trim().orEmpty()
                    if (hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                        ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                    } else {
                        null
                    }
                } else {
                    null
                }
                if (stored != null) {
                    salt = stored
                } else {
                    val temp = File(dir, "livinglog.salt.$bootId.tmp")
                    temp.writeText(salt.joinToString("") { "%02x".format(it) })
                    if (!temp.renameTo(saltFile)) {
                        saltFile.writeText(salt.joinToString("") { "%02x".format(it) })
                        temp.delete()
                    }
                }
                saltLoaded = true
            }
        }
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
                flushBarrier(2_000)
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

    // ---- Key classification -------------------------------------------
    //
    // One classifier for JSON keys, log field names and raw assignment
    // keys, so the three roads can never drift apart. Keys are matched
    // normalized (lowercase, separators dropped: api_key, api-key and
    // apiKey are one key) and by camelCase parts (ssidName carries the
    // part ssid, networkKey carries key). Whitelisted diagnostic keys
    // win first: candidate name, SNI, fingerprint kind, country,
    // carrier and the pseudonym fields are the evidence the log exists
    // to carry, not secrets.

    private enum class KeyClass { KEEP, SECRET, IDENTITY, NETWORK }

    private val keepKeys = setOf(
        "t", "cat", "msg", "seq", "boot", "name", "candidate", "candidatename",
        "sni", "servername", "fingerprint", "fp", "country", "loc", "carrier",
        "transport", "combo", "net", "exportstate", "exportseq",
    )

    private val secretKeys = setOf(
        "password", "passwd", "passphrase", "pwd", "pass", "secret", "token",
        "accesstoken", "refreshtoken", "idtoken", "apikey", "accesskey",
        "privatekey", "publickey", "key", "psk", "pbk", "sid", "shortid",
        "credential", "credentials", "auth", "authorization", "cookie",
        "setcookie", "session", "sessionid", "uuid", "clientid", "userid",
    )

    private val identityKeys = setOf(
        "host", "hostname", "server", "endpoint", "address", "addr", "peer",
        "gateway", "target", "destination", "dest", "url", "link", "uri",
        "subscription", "subscriptionurl", "ip", "ipv4", "ipv6", "ssid",
        "ssidname", "operator", "username", "user", "login", "account",
        "manufacturer", "brand", "model", "device", "location",
        "bssid", "mac", "macaddress", "imei", "imsi", "iccid",
        "androidid", "serial", "phone", "email", "latitude",
        "longitude", "lat", "lng", "cellid", "lac", "tac",
    )

    private val secretParts = setOf(
        "password", "passwd", "passphrase", "pwd", "secret", "token",
        "credential", "credentials", "cookie", "session", "uuid", "auth",
        "authorization", "key", "pbk", "sid", "psk",
    )

    private val identityParts = setOf(
        "host", "hostname", "server", "endpoint", "address", "peer",
        "gateway", "target", "destination", "url", "link", "uri", "ip",
        "ssid", "username", "operator", "manufacturer", "brand", "model",
        "device", "subscription", "bssid", "mac", "imei", "imsi",
        "iccid", "email", "phone", "serial", "latitude", "longitude",
    )

    private fun normalizeKey(key: String): String =
        key.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }

    /** CamelCase and separator parts of a key, lowercased: ssidName -> [ssid, name]. */
    private fun keyParts(key: String): List<String> {
        val parts = ArrayList<String>(3)
        val current = StringBuilder()
        for (i in key.indices) {
            val c = key[i]
            when {
                !c.isLetterOrDigit() -> {
                    if (current.isNotEmpty()) parts.add(current.toString().lowercase(Locale.ROOT))
                    current.setLength(0)
                }
                c.isUpperCase() && current.isNotEmpty() &&
                    (key[i - 1].isLowerCase() || key[i - 1].isDigit()) -> {
                    parts.add(current.toString().lowercase(Locale.ROOT))
                    current.setLength(0)
                    current.append(c)
                }
                else -> current.append(c)
            }
        }
        if (current.isNotEmpty()) parts.add(current.toString().lowercase(Locale.ROOT))
        return parts
    }

    private fun classifyKey(key: String): KeyClass {
        val normalized = normalizeKey(key)
        if (normalized in keepKeys) return KeyClass.KEEP
        if (normalized == "network" || normalized == "networkkey") return KeyClass.NETWORK
        if (normalized in secretKeys) return KeyClass.SECRET
        if (normalized in identityKeys) return KeyClass.IDENTITY
        val parts = keyParts(key)
        // A country, SNI or fingerprint part keeps the field unless a
        // secret part rides along: serverCountry is evidence,
        // serverPassword is not.
        if (parts.any { it in secretParts }) return KeyClass.SECRET
        if (parts.any { it == "country" || it == "sni" || it == "fingerprint" }) {
            return KeyClass.KEEP
        }
        if (parts.any { it in identityParts }) return KeyClass.IDENTITY
        return KeyClass.KEEP
    }

    // Values that carry no identity even under an identity key: enums
    // the engine itself writes (peer pinned/scan, target counts,
    // peerDemoted booleans, an already-redacted exit IP). Keeping them
    // is what makes the log decisive; redacting them would blind it.
    private val enumValues = setOf(
        "none", "unknown", "present", "pinned", "scan", "remembered",
        "true", "false", "wifi", "cell", "ethernet", "other", "tcp", "udp",
        "ws", "grpc", "hysteria", "quic", "xhttp", "httpupgrade",
    )

    private val redactedIpShape = Regex("""(?:\d{1,3}\.x\.x\.x|[0-9a-fA-F]{1,4}:x)""")

    private fun isCountLikeKey(key: String): Boolean {
        val normalized = normalizeKey(key)
        return normalized.endsWith("count") || normalized.endsWith("ms") ||
            normalized.endsWith("bytes") || normalized.endsWith("seq") ||
            normalized.endsWith("gen") || normalized.endsWith("size") ||
            normalized.endsWith("total")
    }

    private fun isNumericValue(value: String): Boolean =
        value.isNotEmpty() && value.all { it in '0'..'9' || it == '-' || it == '.' }

    /**
     * The value a field may keep, or null when it must be replaced by
     * "[redacted]" whole. Shared by log(), JSON redaction and raw
     * assignments so all three judge a key the same way.
     */
    private fun keptValue(key: String, value: String): String? =
        when (classifyKey(key)) {
            KeyClass.KEEP -> value
            KeyClass.SECRET ->
                // tokenCount and friends are timing, not the token.
                if (isCountLikeKey(key) && isNumericValue(value)) value else null
            KeyClass.IDENTITY -> when {
                value.isEmpty() || value.lowercase(Locale.ROOT) in enumValues -> value
                // A short bare count survives (a target count,
                // a port); a long digit string under an
                // identity key is an IMEI, a phone or a cell
                // id and never survives, whatever the key.
                // Count-like and port keys keep their numbers
                // at any length: they are timing, not identity.
                // A dotted quad is an address even when an
                // octet is out of range.
                value.isNotEmpty() &&
                    value.all { it in '0'..'9' || it == '-' } &&
                    (value.length <= 6 || isCountLikeKey(key) ||
                        normalizeKey(key).endsWith("port")) -> value
                redactedIpShape.matches(value) -> value
                else -> null
            }
            KeyClass.NETWORK -> when {
                value.startsWith("wifi:") -> "wifi:[redacted]"
                value.startsWith("cell:") -> "cell:[redacted]"
                value.lowercase(Locale.ROOT) in enumValues -> value
                else -> null
            }
        }

    // ---- Raw text scrub ------------------------------------------------
    //
    // Delimiter-aware shapes for free text: a value ends at whitespace,
    // a quote, a comma, a bracket or the end of the string, never
    // swallowing the closing quote or brace of the JSON around it and
    // never requiring a trailing delimiter, so a secret at the very
    // end of a line is caught exactly like one in the middle.

    private val pemReg = Regex(
        """-----BEGIN [A-Z0-9 ]*-----[\s\S]*?(?:-----END [A-Z0-9 ]*-----|$)""",
    )

    // Any scheme URL keeps its scheme only. Proxy links (trojan,
    // hysteria2, ss, vless with pbk/sid, vmess base64) and subscription
    // URLs carry the credential, the host and the path in one token;
    // there is no safe part past the scheme to keep.
    private val urlReg = Regex(
        """\b([a-zA-Z][a-zA-Z0-9+.-]*)(://|:\\\\/\\\\/)[^\s"'<>\])}]+""",
    )

    private val authorizationReg = Regex(
        """(?i)\b(authorization\s*[:=]\s*)(bearer|basic)?\s*[^\s"',;|)\]}]+""",
    )

    private val cookieReg = Regex(
        """(?i)\b((?:set-)?cookie\s*[:=]\s*)[^\s"',;}\]]+(?:;\s*[^\s"',;}\]]+)*""",
    )

    private val bearerBasicReg = Regex(
        """(?i)\b(bearer|basic)\s+([A-Za-z0-9._~+/=-]{4,})""",
    )

    // An SSID in free text is multiword and runs to the next real
    // delimiter or the end of the string: "ssid: My Home Net, ch 6".
    private val ssidReg = Regex(
        """(?i)(?<![A-Za-z0-9_])(--)?(ssid[-_]?name|ssid)(?![A-Za-z0-9_])(\s*[:=]\s*|\s+is\s+|\s+)("[^"]*"|'[^']*'|[^,;|)\]}"']+)""",
    )

    private val assignKeys = listOf(
        "password", "passwd", "passphrase", "pwd", "pass", "secret",
        "access[-_]?token", "refresh[-_]?token", "id[-_]?token", "token",
        "api[-_]?key", "access[-_]?key", "private[-_]?key", "public[-_]?key",
        "apikey", "accesstoken", "refreshtoken", "privatekey", "networkkey",
        "ssidname", "username", "sessionid", "shortid", "credential",
        "credentials", "authorization", "auth", "cookie", "session",
        "uuid", "pbk", "sid", "psk", "key", "network[-_]?key", "network",
        "ssid", "operator", "hostname", "host", "server", "endpoint",
        "address", "peer", "gateway", "target", "destination", "dest",
        "subscription", "url", "link", "uri", "username", "user", "login",
        "ip", "manufacturer", "brand", "model", "device",
        "bssid", "mac[-_]?address", "mac", "imei", "imsi", "iccid",
        "android[-_]?id", "serial", "phone", "email", "latitude",
        "longitude", "cell[-_]?id",
    ).joinToString("|")

    // key=value, key: value, "key": "value with \" escaped quote",
    // --key value, and the space form (password hunter2, peer 1.2.3.4).
    // The quoted-value alternative understands backslash escapes, so an
    // escaped quote inside an identity value cannot end it early and
    // leak the tail.
    private val assignReg = Regex(
        """(?i)(?<![A-Za-z0-9_])(--)?\\?["']?($assignKeys)\\?["']?(?![A-Za-z0-9_])(\s*[:=]\s*|\s+is\s+|\s+)""" +
            """(\\?"(?:\\.|[^"\\])*\\?"|\\?'(?:\\.|[^'\\])*\\?'|\[[^\]]*](?::\d{1,5})?|[^\s"',;|)\]}>&]+)""",
    )

    private val destinationReg = Regex(
        """\b(tcp|udp):(\[[^\]]+]|[^\s:"']+):(\d{1,5})\b""",
    )

    // A scheme-less host:port in free text ("dial node.example.net:8443")
    // is a destination identity urlReg cannot see. The callback spares
    // file:line stack frames (Engine.kt:6834), whose suffix is a file
    // extension, and ports outside the real range.
    private val hostPortReg = Regex(
        """(?<![A-Za-z0-9_.-])(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+""" +
            """([A-Za-z]{2,}):(\d{1,5})(?![0-9])(?:/[^\s"'<>\])}]*)?""",
    )
    private val fileExtensions = setOf(
        "kt", "java", "json", "txt", "md", "xml", "yml", "yaml", "gradle",
        "properties", "log", "so", "apk", "zip", "html", "css", "js",
        "ts", "py", "sh", "toml", "cfg", "ini",
    )

    private val emailReg = Regex(
        """\b[^\s@:"',;|)\]}]+@[^\s@:"',;|)\]}]+\.[A-Za-z]{2,}\b""",
    )

    // A JWT: three base64url segments, the first naming the
    // header. Each segment alone can sit under the long-token
    // cap, so the dotted whole needs its own shape.
    private val jwtReg = Regex(
        """\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""",
    )

    // A MAC address in dash spelling; the colon spelling is
    // already address-shaped for ipv6Reg.
    private val macDashReg = Regex(
        """(?<![0-9A-Fa-f-])(?:[0-9A-Fa-f]{2}-){5}[0-9A-Fa-f]{2}(?![0-9A-Fa-f-])""",
    )

    // Device file paths name the user, the app data layout or
    // the files themselves; none of it is connection evidence.
    private val devicePathReg = Regex(
        """(?<![A-Za-z0-9_])/(?:data|storage|sdcard|home|Users)/[^\s"'<>\])}]+""",
    )

    // A bare hostname after a dialing verb: "lookup
    // node.example.net failed" carries the destination with
    // no port and no key for the other shapes to see. The SNI
    // field itself stays kept evidence; a destination in
    // prose does not.
    private val verbHostReg = Regex(
        """(?i)\b(dial|lookup|resolve|connect(?:ing)? to|reach)\s+""" +
            """((?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[A-Za-z]{2,})\b""",
    )

    private val uuidReg = Regex(
        """\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""",
    )

    // The same UUID without dashes: 32 hex chars standing alone.
    private val uuidNoDashReg = Regex("""(?<![0-9a-fA-F])[0-9a-fA-F]{32}(?![0-9a-fA-F])""")

    private val ipv4Reg = Regex(
        """(?<![0-9.])(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?(?![0-9.])""",
    )

    // IPv6 with an optional zone (fe80::1%wlan0, %25eth0) and optional
    // bracket port. Validated in the callback so clock times and short
    // colon pairs survive.
    private val ipv6Reg = Regex(
        """\[[0-9a-fA-F:.%]+](?::\d{1,5})?|(?<![0-9A-Za-z:])(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}(?:%(?:25)?[0-9A-Za-z_.-]+)?(?![0-9A-Za-z:])""",
    )

    // A long base64/base64url token standing alone: a WireGuard key, a
    // Reality public key, a vmess blob without its scheme. Letters and
    // digits must mix, so a long candidate name word survives.
    private val longBase64Reg = Regex(
        """(?<![A-Za-z0-9+/=_-])[A-Za-z0-9+/=_-]{40,}(?![A-Za-z0-9+/=_-])""",
    )

    private val assignFragments = listOf(
        "pass", "secret", "token", "key", "cookie", "session", "user",
        "peer", "gateway", "target", "destination", "url", "link", "ip",
        "host", "server", "endpoint", "address", "network", "operator",
        "ssid", "uuid", "auth", "pbk", "sid", "credential", "model",
        "device", "brand", "manufacturer", "subscription", "login",
        "bssid", "mac", "imei", "email", "phone", "serial",
    )

    private val proseValues = setOf(
        "failed", "expired", "invalid", "missing", "required", "changed",
        "unreachable", "down", "error", "refused", "rejected", "denied",
    )

    /** A host-shaped token: dotted, ported, addressed or pathed. */
    private fun isHostLike(value: String): Boolean =
        value.contains('.') || value.contains(':') || value.contains('@') ||
            value.contains('/') || value.any { it.isDigit() }

    private fun unquote(value: String): Pair<String, String> = when {
        value.length >= 2 && value.startsWith("\\\"") && value.endsWith("\\\"") ->
            "\\\"" to value.substring(2, value.length - 2)
        value.length >= 2 && value.startsWith("\"") && value.endsWith("\"") ->
            "\"" to value.substring(1, value.length - 1)
        value.length >= 2 && value.startsWith("\\'") && value.endsWith("\\'") ->
            "\\'" to value.substring(2, value.length - 2)
        value.length >= 2 && value.startsWith("'") && value.endsWith("'") ->
            "'" to value.substring(1, value.length - 1)
        else -> "" to value
    }

    /**
     * Redacts credential and identity shapes inside free text, message
     * or field value, before it enters the file and again on export.
     * Fast path: text with no marker at all (a candidate name, a
     * country, a fingerprint kind, a count) returns untouched. A
     * bare 32-hex dashless UUID is a marker by itself: it carries
     * no punctuation, so without this check a private subscription
     * naming a config with its own UUID would leak the credential
     * through the kept candidate name into the shared log. Users
     * in Iran share these logs for diagnosis, so the file must be
     * safe to hand over whole.
     */
    private fun scrubText(text: String): String {
        if (text.isEmpty()) return text
        val lower = text.lowercase(Locale.ROOT)
        val hasMarker = "://" in text || ":\\" in text || '@' in text ||
            '.' in text || '-' in text || ':' in text || '=' in text ||
            '{' in text || '[' in text || '%' in text || '/' in text ||
            assignFragments.any { it in lower } ||
            "bearer" in lower || "basic" in lower || "begin" in lower ||
            text.length >= 40 ||
            (text.length >= 32 && uuidNoDashReg.containsMatchIn(text))
        if (!hasMarker) return text

        var result = text
        if ("-----begin" in lower) {
            result = pemReg.replace(result, "[redacted]")
        }
        // A JSON object or array, whole or embedded in the text, is
        // redacted structurally; this is also the nested escaped JSON
        // road, because a parsed string value arrives here unescaped.
        if (('{' in result || '[' in result) && '"' in result) {
            result = scrubEmbeddedJson(result)
        }
        if ("://" in result || ":\\" in result) {
            result = urlReg.replace(result) { match ->
                match.groupValues[1] + "://[redacted]"
            }
        }
        if ("authorization" in lower) {
            result = authorizationReg.replace(result) { match ->
                val scheme = match.groupValues[2]
                match.groupValues[1] +
                    (if (scheme.isEmpty()) "" else scheme + " ") + "[redacted]"
            }
        }
        if ("cookie" in lower) {
            result = cookieReg.replace(result) { it.groupValues[1] + "[redacted]" }
        }
        if ("bearer" in lower || "basic" in lower) {
            result = bearerBasicReg.replace(result) { match ->
                val token = match.groupValues[2]
                // "bearer token expired" and "basic auth failed" are
                // prose, not credentials: a real token mixes digits or
                // punctuation, or runs long.
                val credentialShaped = token.length >= 12 ||
                    token.any { it.isDigit() } ||
                    token.any { it in "._~+/=-" }
                if (credentialShaped) match.groupValues[1] + " [redacted]" else match.value
            }
        }
        if ("ssid" in lower) {
            result = ssidReg.replace(result) { match ->
                val (quote, inner) = unquote(match.groupValues[4].trim())
                if (inner.lowercase(Locale.ROOT) in enumValues) {
                    match.value
                } else {
                    (match.groupValues[1]) + match.groupValues[2] +
                        match.groupValues[3] + quote + "[redacted]" + quote
                }
            }
        }
        if (assignFragments.any { it in lower }) {
            result = assignReg.replace(result) { match ->
                val key = match.groupValues[2]
                val separator = match.groupValues[3]
                val rawValue = match.groupValues[4]
                val (quote, inner) = unquote(rawValue)
                val kept = keptValue(key, inner)
                when {
                    // Already a placeholder from an earlier shape. The
                    // token stops at the closing bracket, so the
                    // bracketless spelling is the one seen here.
                    inner == "[redacted]" || inner == "[redacted" ||
                        inner.endsWith(":[redacted") ||
                        inner.contains("://[redacted") || inner == "[ip]" ||
                        inner == "[uuid]" || inner == "[destination]" -> match.value
                    kept != null && kept == inner -> match.value
                    kept != null ->
                        match.value.substring(0, match.value.length - rawValue.length) +
                            quote + kept + quote
                    // The bare space form only redacts identity values
                    // that are shaped like one, so "gateway moved" and
                    // "peer not credited" stay readable while
                    // "peer 203.0.113.7" and "host example.com" do not.
                    separator.none { it == ':' || it == '=' } &&
                        classifyKey(key) == KeyClass.IDENTITY &&
                        quote.isEmpty() && !isHostLike(inner) -> match.value
                    // Prose after a secret word is not the secret:
                    // "auth failed", "token expired".
                    separator.none { it == ':' || it == '=' } &&
                        quote.isEmpty() &&
                        inner.lowercase(Locale.ROOT) in proseValues -> match.value
                    else ->
                        match.value.substring(0, match.value.length - rawValue.length) +
                            quote + "[redacted]" + quote
                }
            }
        }
        if ("tcp:" in lower || "udp:" in lower) {
            result = destinationReg.replace(result) { match ->
                match.groupValues[1] + ":[destination]"
            }
        }
        if ('.' in result && ':' in result) {
            result = hostPortReg.replace(result) { match ->
                val suffix = match.groupValues[1].lowercase(Locale.ROOT)
                val port = match.groupValues[2].toIntOrNull() ?: 0
                if (suffix in fileExtensions || port !in 1..65535) {
                    match.value
                } else {
                    "[destination]"
                }
            }
        }
        if ('@' in result) {
            result = emailReg.replace(result, "[redacted]")
        }
        if ("eyJ" in result) {
            result = jwtReg.replace(result, "[redacted]")
        }
        if ('-' in result) {
            result = macDashReg.replace(result, "[redacted]")
        }
        if ('/' in result) {
            result = devicePathReg.replace(result, "[path]")
        }
        if ('.' in result) {
            result = verbHostReg.replace(result) { match ->
                val suffix = match.groupValues[2]
                    .substringAfterLast('.').lowercase(Locale.ROOT)
                if (suffix in fileExtensions) match.value
                else match.groupValues[1] + " [destination]"
            }
        }
        if ('-' in result) {
            result = uuidReg.replace(result, "[uuid]")
        }
        result = uuidNoDashReg.replace(result, "[uuid]")
        if ('.' in result) {
            result = ipv4Reg.replace(result) { match ->
                val host = match.value.substringBefore(':')
                val valid = host.split('.').all { (it.toIntOrNull() ?: 256) <= 255 }
                if (valid) "[ip]" else match.value
            }
        }
        if (':' in result) {
            result = ipv6Reg.replace(result) { match ->
                val value = match.value
                val bare = value.removePrefix("[").substringBefore(']')
                val groups = bare.substringBefore('%').split(':')
                val addressShaped = bare.contains("::") || '%' in bare ||
                    groups.count { it.isNotEmpty() } >= 4
                if (addressShaped) "[ip]" else value
            }
        }
        if (result.length >= 40) {
            result = longBase64Reg.replace(result) { match ->
                val token = match.value
                val mixed = token.any { it.isDigit() } && token.any { it.isLetter() }
                if (mixed || token.any { it in "+/=" }) "[redacted]" else token
            }
        }
        return result
    }

    // ---- Strict JSON, parsed and re-encoded ---------------------------
    //
    // The export never regex-edits a JSON line: it parses strictly,
    // redacts the tree, and re-encodes, so the output is valid JSON by
    // construction. Numbers keep their raw spelling, key order and
    // duplicates survive, strings are escaped exactly once.

    internal sealed interface JsonNode
    internal data class JsonObj(val pairs: List<Pair<String, JsonNode>>) : JsonNode
    internal data class JsonArr(val items: List<JsonNode>) : JsonNode
    internal data class JsonStr(val value: String) : JsonNode
    internal data class JsonNum(val raw: String) : JsonNode
    internal data class JsonBool(val value: Boolean) : JsonNode
    internal object JsonNull : JsonNode

    internal class JsonParser(private val text: String, start: Int = 0) {
        var pos = start
            private set

        fun parseWhole(): JsonNode? {
            skipWhitespace()
            val node = parseValue(0) ?: return null
            skipWhitespace()
            return if (pos == text.length) node else null
        }

        fun parseValue(depth: Int): JsonNode? {
            if (depth > 32 || pos >= text.length) return null
            return when (text[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()?.let { JsonStr(it) }
                't' -> parseLiteral("true")?.let { JsonBool(true) }
                'f' -> parseLiteral("false")?.let { JsonBool(false) }
                'n' -> parseLiteral("null")?.let { JsonNull }
                '-', in '0'..'9' -> parseNumber()
                else -> null
            }
        }

        private fun parseLiteral(word: String): Unit? {
            if (!text.startsWith(word, pos)) return null
            pos += word.length
            return Unit
        }

        private fun parseObject(depth: Int): JsonNode? {
            pos++ // {
            skipWhitespace()
            val pairs = ArrayList<Pair<String, JsonNode>>()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return JsonObj(pairs)
            }
            while (true) {
                skipWhitespace()
                if (pos >= text.length || text[pos] != '"') return null
                val key = parseString() ?: return null
                skipWhitespace()
                if (pos >= text.length || text[pos] != ':') return null
                pos++
                skipWhitespace()
                val value = parseValue(depth + 1) ?: return null
                pairs.add(key to value)
                skipWhitespace()
                if (pos >= text.length) return null
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonObj(pairs)
                    }
                    else -> return null
                }
            }
        }

        private fun parseArray(depth: Int): JsonNode? {
            pos++ // [
            skipWhitespace()
            val items = ArrayList<JsonNode>()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return JsonArr(items)
            }
            while (true) {
                skipWhitespace()
                val value = parseValue(depth + 1) ?: return null
                items.add(value)
                skipWhitespace()
                if (pos >= text.length) return null
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonArr(items)
                    }
                    else -> return null
                }
            }
        }

        private fun parseString(): String? {
            // Caller has checked the opening quote.
            pos++
            val out = StringBuilder()
            while (pos < text.length) {
                val c = text[pos]
                when {
                    c == '"' -> {
                        pos++
                        return out.toString()
                    }
                    c == '\\' -> {
                        if (pos + 1 >= text.length) return null
                        when (val esc = text[pos + 1]) {
                            '"', '\\', '/' -> out.append(esc)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 5 >= text.length) return null
                                val hex = text.substring(pos + 2, pos + 6)
                                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                                    return null
                                }
                                out.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                        pos += 2
                    }
                    c < ' ' -> return null
                    else -> {
                        out.append(c)
                        pos++
                    }
                }
            }
            return null
        }

        private fun parseNumber(): JsonNode? {
            val start = pos
            if (text[pos] == '-') pos++
            if (pos >= text.length) return null
            when {
                text[pos] == '0' -> pos++
                text[pos] in '1'..'9' -> while (pos < text.length && text[pos].isDigit()) pos++
                else -> return null
            }
            if (pos < text.length && text[pos] == '.') {
                pos++
                if (pos >= text.length || !text[pos].isDigit()) return null
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || !text[pos].isDigit()) return null
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            return JsonNum(text.substring(start, pos))
        }

        private fun skipWhitespace() {
            while (pos < text.length &&
                (text[pos] == ' ' || text[pos] == '\t' || text[pos] == '\n' || text[pos] == '\r')
            ) {
                pos++
            }
        }
    }

    internal fun isValidJson(text: String): Boolean =
        JsonParser(text).parseWhole() != null

    private fun encodeJson(node: JsonNode, out: StringBuilder) {
        when (node) {
            is JsonObj -> {
                out.append('{')
                node.pairs.forEachIndexed { index, (key, value) ->
                    if (index > 0) out.append(',')
                    out.append('"').append(escape(key)).append("\":")
                    encodeJson(value, out)
                }
                out.append('}')
            }
            is JsonArr -> {
                out.append('[')
                node.items.forEachIndexed { index, value ->
                    if (index > 0) out.append(',')
                    encodeJson(value, out)
                }
                out.append(']')
            }
            is JsonStr -> out.append('"').append(escape(node.value)).append('"')
            is JsonNum -> out.append(node.raw)
            is JsonBool -> out.append(if (node.value) "true" else "false")
            JsonNull -> out.append("null")
        }
    }

    private fun encodeJson(node: JsonNode): String =
        StringBuilder().also { encodeJson(node, it) }.toString()

    /**
     * Redacts a parsed tree. A secret or identity key replaces its
     * whole value, object or array included; every other string is
     * shape-scrubbed, which is where nested escaped JSON, proxy links
     * and free-text destinations inside a value are caught. Numbers,
     * booleans and nulls are timing and state, and stay.
     */
    private fun redactNode(node: JsonNode, key: String?): JsonNode {
        if (key != null && node is JsonStr) {
            val kept = keptValue(key, node.value)
            return if (kept == null) JsonStr("[redacted]") else JsonStr(scrubText(kept))
        }
        if (key != null && classifyKey(key) != KeyClass.KEEP &&
            !(isCountLikeKey(key) && node is JsonNum)
        ) {
            return JsonStr("[redacted]")
        }
        return when (node) {
            is JsonObj -> JsonObj(
                node.pairs.map { (childKey, value) ->
                    // A key can itself be an address or a token.
                    val safeKey = scrubText(childKey)
                    safeKey to redactNode(value, childKey)
                },
            )
            is JsonArr -> JsonArr(node.items.map { redactNode(it, null) })
            is JsonStr -> JsonStr(scrubText(node.value))
            else -> node
        }
    }

    /**
     * Finds JSON objects and arrays embedded in free text and redacts
     * them structurally in place. A segment with nothing to redact is
     * left byte-identical, spacing included.
     */
    private fun scrubEmbeddedJson(text: String): String {
        val trimmed = text.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            JsonParser(trimmed).parseWhole()?.let { node ->
                return encodeJson(redactNode(node, null))
            }
        }
        var result: StringBuilder? = null
        var copied = 0
        var attempts = 0
        var i = 0
        while (i < text.length && attempts < 16) {
            val c = text[i]
            if (c == '{' || c == '[') {
                attempts++
                val parser = JsonParser(text, i)
                val node = parser.parseValue(0)
                if (node != null && (node is JsonObj || node is JsonArr)) {
                    val redacted = encodeJson(redactNode(node, null))
                    if (redacted != encodeJson(node)) {
                        if (result == null) result = StringBuilder(text.length)
                        result.append(text, copied, i).append(redacted)
                        copied = parser.pos
                    }
                    i = parser.pos
                    continue
                }
            }
            i++
        }
        if (result == null) return text
        result.append(text, copied, text.length)
        return result.toString()
    }

    /**
     * Redacts one text: a JSON value structurally, anything else by
     * delimiter-aware shapes. Used by the export, by CoreManager
     * before core log tails enter the living log, and by
     * AetherSupervisor before Aether's own lines do.
     */
    fun redact(text: String): String {
        val trimmed = text.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("\"")) {
            JsonParser(trimmed).parseWhole()?.let { node ->
                return encodeJson(redactNode(node, null))
            }
        }
        return scrubText(text)
    }

    private fun markerLine(message: String, exportSeqValue: Long, extra: String = ""): String =
        "{\"t\":\"" + stampNow() + "\",\"cat\":\"APP\",\"msg\":\"" + message +
            "\",\"boot\":\"" + bootId + "\",\"exportSeq\":\"" + exportSeqValue + "\"" +
            extra + "}"

    /**
     * One export line: parsed, redacted recursively and re-encoded, or
     * replaced whole by a marker when it does not parse or is oversize.
     * Raw unparseable content never reaches the shareable file.
     */
    internal fun redactExportLine(raw: String, exportSeqValue: Long): String {
        if (utf8Bytes(raw) > MAX_EXPORT_LINE_BYTES) {
            return markerLine(
                "log line omitted, oversize", exportSeqValue,
                ",\"bytes\":\"" + utf8Bytes(raw) + "\"",
            )
        }
        val node = JsonParser(raw).parseWhole()
            ?: return markerLine("log line omitted, unparseable", exportSeqValue)
        return encodeJson(redactNode(node, null))
    }

    /** Exact UTF-8 byte count, surrogate pairs included, no allocation. */
    internal fun utf8Bytes(text: String): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.code < 0x80 -> bytes += 1
                c.code < 0x800 -> bytes += 2
                c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                    bytes += 4
                    i++
                }
                else -> bytes += 3
            }
            i++
        }
        return bytes
    }

    private fun cap(value: String, maxChars: Int): String {
        if (value.length <= maxChars) return value
        var end = maxChars
        if (end > 0 && value[end - 1].isHighSurrogate()) end--
        return value.substring(0, end) + "...[truncated]"
    }

    /** Truncates to at most [maxChars] total, truncation marker included. */
    private fun shrinkTo(value: String, maxChars: Int): String {
        if (value.length <= maxChars) return value
        val marker = "...[truncated]"
        if (maxChars <= marker.length) return value.substring(0, maxChars)
        var end = maxChars - marker.length
        if (end > 0 && value[end - 1].isHighSurrogate()) end--
        return value.substring(0, end) + marker
    }

    /** Full JSON string escaping: quote, backslash, and every control character. */
    private fun escape(s: String): String {
        // Fast path: most field values need no escaping and are
        // returned as they are, no copy.
        var clean = true
        for (i in s.indices) {
            val c = s[i]
            if (c == '"' || c == '\\' || c < ' ' ||
                (c.isHighSurrogate() && (i + 1 >= s.length || !s[i + 1].isLowSurrogate())) ||
                (c.isLowSurrogate() && (i == 0 || !s[i - 1].isHighSurrogate()))
            ) {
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
                    c < ' ' || c.isHighSurrogate() || c.isLowSurrogate() ->
                        append("\\u%04x".format(c.code))
                    else -> append(c)
                }
            }
        }
    }

    // ---- Admission: priority queue, chatter gate -----------------------
    //
    // File IO runs on one writer thread, never under the listener lock
    // and never on a core callback thread. Order is the enqueue order.
    // The queue is bounded: when it is full, an INCIDENT or ENTRY line
    // evicts the oldest lower-priority line instead of being dropped
    // behind chatter, and every loss is counted into a dropped marker
    // in the file itself, so the loss is never silent and memory never
    // grows without bound. Aether and core status chatter additionally
    // passes a dedupe window and a token bucket, so a repeating core
    // line cannot evict the incident evidence around it.

    internal class Barrier(val action: () -> Unit) {
        val latch = CountDownLatch(1)
    }

    internal class QueuedLine(val text: String, val seq: Long, val priority: Int)

    internal sealed interface QueueItem
    internal data class LineItem(val line: QueuedLine) : QueueItem
    internal data class BarrierItem(val barrier: Barrier) : QueueItem

    internal enum class OfferResult { ACCEPTED, ACCEPTED_EVICTED, DROPPED }

    internal class LogQueue(private val capacity: Int) {
        private val items = ArrayDeque<QueueItem>()
        private var lineCount = 0

        /** Caller holds the queue lock. Barriers are never evicted. */
        fun offerLine(line: QueuedLine): OfferResult {
            if (lineCount < capacity) {
                items.addLast(LineItem(line))
                lineCount++
                return OfferResult.ACCEPTED
            }
            val victim = items.firstOrNull {
                it is LineItem && it.line.priority < line.priority
            }
            if (victim == null) return OfferResult.DROPPED
            items.remove(victim)
            items.addLast(LineItem(line))
            return OfferResult.ACCEPTED_EVICTED
        }

        fun offerBarrier(barrier: Barrier) {
            items.addLast(BarrierItem(barrier))
        }

        fun peek(): QueueItem? = items.peekFirst()

        fun poll(): QueueItem? {
            val item = items.pollFirst()
            if (item is LineItem) lineCount--
            return item
        }

        fun isEmpty(): Boolean = items.isEmpty()
    }

    /**
     * Dedupe plus token bucket for Aether and core chatter only.
     * Identical chatter inside the window is suppressed, and the
     * bucket bounds the sustained rate while letting a burst through,
     * because the first lines of an entry hunt are evidence.
     */
    internal class ChatterGate(
        private val burst: Int = 90,
        private val refillPerSecond: Double = 15.0,
        private val dedupeWindowMs: Long = 1_500,
    ) {
        private var tokens = burst.toDouble()
        private var lastRefillMs = -1L
        private val recent = LinkedHashMap<String, Long>(64, 0.75f, true)

        @Synchronized
        fun admit(key: String, nowMs: Long): Boolean {
            val lastSeen = recent[key]
            if (lastSeen != null && nowMs - lastSeen < dedupeWindowMs) return false
            if (lastRefillMs < 0) lastRefillMs = nowMs
            val elapsed = (nowMs - lastRefillMs).coerceAtLeast(0)
            if (elapsed > 0) {
                tokens = minOf(burst.toDouble(), tokens + elapsed * refillPerSecond / 1_000.0)
                lastRefillMs = nowMs
            }
            if (tokens < 1.0) return false
            tokens -= 1.0
            recent[key] = nowMs
            while (recent.size > 256) {
                val eldest = recent.keys.firstOrNull() ?: break
                recent.remove(eldest)
            }
            return true
        }
    }

    private val queueLock = ReentrantLock()
    private val queueReady = queueLock.newCondition()
    private val queue = LogQueue(MAX_QUEUE_LINES)
    private val chatterGate = ChatterGate()
    @Volatile
    private var writerStarted = false

    // Dropped accounting, guarded by queueLock. The marker seq is
    // reserved at the first drop, so the marker sits in seq order
    // between the lines around the loss.
    private var droppedPending = 0L
    private var droppedMarkerSeq = 0L

    private fun noteDroppedLocked() {
        if (droppedPending == 0L) droppedMarkerSeq = lineSeq.incrementAndGet()
        droppedPending++
        queueReady.signal()
    }

    private fun isChatter(category: String, message: String): Boolean =
        message.startsWith("aether: ") || message.startsWith("core status: ")

    private fun priorityOf(category: String, message: String): Int = when {
        isChatter(category, message) -> 0
        category == "INCIDENT" || message.startsWith("crash on thread") -> 3
        category == "ENTRY" -> 2
        else -> 1
    }

    /**
     * Builds one log line inside every bound: field count, per-value
     * caps, and a total UTF-8 byte cap met by shrinking the longest
     * values first, so all fields survive in some form. A line that
     * still cannot fit becomes an oversize marker naming its size.
     * Reserved and duplicate field keys are renamed, never duplicated.
     */
    internal fun buildLine(
        category: String,
        message: String,
        fields: Map<String, String>,
        seq: Long,
        boot: String,
    ): String {
        val safeCategory = cap(scrubText(category), MAX_CATEGORY_CHARS)
        var safeMessage = cap(scrubText(message), MAX_MESSAGE_CHARS)
        val entries = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        seen.addAll(listOf("t", "cat", "msg", "seq", "boot"))
        var fieldsDropped = 0
        for ((key, value) in fields) {
            if (entries.size >= MAX_FIELDS) {
                fieldsDropped++
                continue
            }
            var safeKey = cap(key.trim(), MAX_FIELD_KEY_CHARS)
            if (safeKey.isEmpty()) safeKey = "field"
            if (safeKey in seen) {
                var suffix = 2
                while ("${safeKey}_$suffix" in seen) suffix++
                safeKey = "${safeKey}_$suffix"
            }
            seen.add(safeKey)
            val kept = keptValue(key, value)
            val safeValue = cap(
                if (kept == null) "[redacted]" else scrubText(kept),
                MAX_FIELD_VALUE_CHARS,
            )
            entries.add(safeKey to safeValue)
        }
        if (fieldsDropped > 0) {
            entries.add("fieldsDropped" to fieldsDropped.toString())
        }

        fun assemble(): String = buildString(256) {
            append("{\"t\":\"").append(stampNow()).append("\"")
            append(",\"cat\":\"").append(escape(safeCategory)).append("\"")
            append(",\"msg\":\"").append(escape(safeMessage)).append("\"")
            append(",\"seq\":\"").append(seq).append("\"")
            append(",\"boot\":\"").append(boot).append("\"")
            for ((key, value) in entries) {
                append(",\"").append(escape(key)).append("\":\"")
                    .append(escape(value)).append("\"")
            }
            append("}")
        }

        var line = assemble()
        var guard = 0
        while (utf8Bytes(line) + 1 > MAX_LINE_BYTES && guard++ < 8) {
            // Scale every long value down by the overage ratio in one
            // pass, message included, so a line of many fat fields
            // fits in a few passes and every field survives shortened
            // rather than dropped.
            val ratio = (MAX_LINE_BYTES.toDouble() / (utf8Bytes(line) + 1))
                .coerceIn(0.05, 0.9)
            var shrank = false
            if (safeMessage.length > 32) {
                safeMessage = shrinkTo(safeMessage, maxOf(32, (safeMessage.length * ratio).toInt()))
                shrank = true
            }
            for (index in entries.indices) {
                val entry = entries[index]
                if (entry.second.length > 32) {
                    entries[index] = entry.first to
                        shrinkTo(entry.second, maxOf(32, (entry.second.length * ratio).toInt()))
                    shrank = true
                }
            }
            if (!shrank) break
            line = assemble()
        }
        if (utf8Bytes(line) + 1 > MAX_LINE_BYTES) {
            return "{\"t\":\"" + stampNow() + "\",\"cat\":\"" + escape(safeCategory) +
                "\",\"msg\":\"log line omitted, oversize\",\"seq\":\"" + seq +
                "\",\"boot\":\"" + boot + "\",\"bytes\":\"" + utf8Bytes(line) + "\"}"
        }
        return line
    }

    /**
     * The one entry point. Admission first (chatter gate, priority
     * queue), then one capped JSON line, then listeners outside the
     * lock. Fields are scrubbed before they enter the file; callers
     * still must not hand in credentials, because redaction is a
     * safety net, not a licence. A refused line is counted as dropped
     * and is not announced to listeners as logged.
     */
    fun log(category: String, message: String, fields: Map<String, String> = emptyMap()) {
        // Chatter admission first, before any line is built: a
        // suppressed repeat costs a hash, not a build and a write.
        if (isChatter(category, message)) {
            val key = pseudonym(category + "\n" + message, "chatter")
            if (!chatterGate.admit(key, System.nanoTime() / 1_000_000)) {
                queueLock.withLock { noteDroppedLocked() }
                return
            }
        }
        val seq = lineSeq.incrementAndGet()
        val line = buildLine(category, message, fields, seq, bootId)
        val accepted = queueLock.withLock {
            ensureWriterLocked()
            when (queue.offerLine(QueuedLine(line, seq, priorityOf(category, message)))) {
                OfferResult.ACCEPTED -> true
                OfferResult.ACCEPTED_EVICTED -> {
                    noteDroppedLocked()
                    true
                }
                OfferResult.DROPPED -> {
                    noteDroppedLocked()
                    false
                }
            }.also { queueReady.signal() }
        }
        // Listeners run outside the lock: a slow listener (disk,
        // IPC) must never block core callback threads (audit medium).
        // A line the queue refused is not announced as logged.
        if (accepted) {
            for (listener in listeners) runCatching { listener(line) }
        }
    }

    private fun ensureWriter() {
        queueLock.withLock { ensureWriterLocked() }
    }

    private fun signalWriter() {
        queueLock.withLock { queueReady.signalAll() }
    }

    private fun ensureWriterLocked() {
        if (writerStarted) return
        writerStarted = true
        Thread({ writerLoop() }, "wayout-livinglog").apply {
            isDaemon = true
            start()
        }
    }

    /** Enqueues a barrier behind everything queued so far and waits for it. */
    private fun flushBarrier(timeoutMs: Long) {
        val barrier = Barrier { }
        queueLock.withLock {
            ensureWriterLocked()
            queue.offerBarrier(barrier)
            queueReady.signal()
        }
        barrier.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    // ------------------------------------------------------------- writer
    // One writer thread owns the file stream, rotation and export
    // snapshots. Every other thread only enqueues. That single owner
    // is what makes append, rotate and snapshot order well defined.
    private fun writerLoop() {
        while (true) {
            var lineToWrite: String? = null
            var barrier: Barrier? = null
            queueLock.withLock {
                while (true) {
                    val target = file
                    val head = queue.peek()
                    when {
                        // The dropped marker goes before the first
                        // line issued after the loss, or before any
                        // barrier (export snapshot, crash flush). It
                        // does not flush on an empty queue: sustained
                        // chatter suppression would mint a marker per
                        // drain and flood the log it protects.
                        droppedPending > 0 && target != null &&
                            (head is BarrierItem ||
                                (head is LineItem && head.line.seq > droppedMarkerSeq)) -> {
                            val dropped = droppedPending
                            val markerSeq = droppedMarkerSeq
                            droppedPending = 0
                            lineToWrite = "{\"t\":\"" + stampNow() +
                                "\",\"cat\":\"APP\",\"msg\":\"log lines dropped\"" +
                                ",\"seq\":\"" + markerSeq + "\",\"boot\":\"" + bootId +
                                "\",\"dropped\":\"" + dropped + "\"}"
                            break
                        }
                        head is LineItem && target != null -> {
                            queue.poll()
                            lineToWrite = head.line.text
                            break
                        }
                        head is BarrierItem -> {
                            queue.poll()
                            barrier = head.barrier
                            break
                        }
                        else -> queueReady.await()
                    }
                }
            }
            val target = file
            when {
                lineToWrite != null && target != null -> appendLine(target, lineToWrite)
                barrier != null -> {
                    try {
                        barrier.action()
                    } catch (ignored: Throwable) {
                    } finally {
                        barrier.latch.countDown()
                    }
                }
            }
        }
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
            val lineBytes = utf8Bytes(line) + 1L
            // Projected rotation: decide before the write, from exact
            // UTF-8 bytes, and keep the newest tail. The file never
            // crosses the cap, not even by the line that triggers it.
            if (writerBytes + lineBytes > MAX_BYTES) {
                closeWriterStream()
                rotateTail(f, minOf(MAX_BYTES / 2L, MAX_BYTES - lineBytes))
                if (f.exists() && f.length() + lineBytes > MAX_BYTES) {
                    // Rotation could not make room; the cap is hard.
                    runCatching { RandomAccessFile(f, "rw").use { it.setLength(0) } }
                }
                writerStream = BufferedWriter(
                    OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8),
                )
                writerStreamFile = f
                writerBytes = if (f.exists()) f.length() else 0L
            }
            val stream = writerStream ?: return
            stream.write(line)
            stream.write("\n")
            stream.flush()
            writerBytes += lineBytes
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
     * Keeps the newest [keepBytes] of the file, aligned to a line
     * boundary so the first kept line is whole, streamed from a
     * bounded tail read. A newline byte never occurs inside a UTF-8
     * multibyte sequence, so alignment cannot tear a character.
     * Returns the kept byte count.
     */
    internal fun rotateTail(f: File, keepBytes: Long): Long {
        return runCatching {
            val length = f.length()
            if (length <= keepBytes) return length
            val tail = RandomAccessFile(f, "r").use { raf ->
                raf.seek(length - keepBytes)
                val buffer = ByteArray(keepBytes.toInt())
                var read = 0
                while (read < buffer.size) {
                    val n = raf.read(buffer, read, buffer.size - read)
                    if (n < 0) break
                    read += n
                }
                buffer.copyOf(read)
            }
            val cut = tail.indexOf('\n'.code.toByte())
            val kept = if (cut >= 0) tail.copyOfRange(cut + 1, tail.size) else ByteArray(0)
            // Temp plus rename: a crash mid-rotate leaves the
            // old file or the trimmed one, never a torn half.
            val temp = File(f.parentFile, f.name + ".rotate")
            temp.writeBytes(kept)
            if (!temp.renameTo(f)) {
                temp.delete()
                return f.length()
            }
            kept.size.toLong()
        }.getOrDefault(if (f.exists()) f.length() else 0L)
    }

    // ---- Export ---------------------------------------------------------
    //
    // The shareable export: header plus the log parsed, redacted and
    // re-encoded line by line, size-bounded in exact UTF-8 bytes with
    // the header and every marker counted, produced on the export
    // thread from a snapshot the writer thread takes between lines, so
    // the export never reads the live file under an append or a rotate.
    // The export lands in a temp file and is renamed into place whole.
    // On timeout or interrupt the interrupt is restored and a separate
    // header-only file is returned, named and headed as header-only so
    // it can never be mistaken for a full export; the cancelled work
    // deletes its snapshot, so no unredacted copy is left behind.

    /**
     * Exact byte budget for one export. The truncation marker's bytes
     * are reserved up front, so the marker itself always fits and is
     * always counted.
     */
    internal class ExportBudget(
        private val capBytes: Long,
        private val reservedMarkerBytes: Long,
    ) {
        var usedBytes = 0L
            private set

        /** The header: counted, but never refused. */
        fun addHeader(bytes: Long) {
            usedBytes += bytes
        }

        /** A content line: admitted only if it and the marker fit. */
        fun tryAdd(bytes: Long): Boolean {
            if (usedBytes + bytes + reservedMarkerBytes > capBytes) return false
            usedBytes += bytes
            return true
        }

        /** The truncation marker: counted, admitted by the reserve. */
        fun addMarker(bytes: Long) {
            usedBytes += bytes
        }
    }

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

    /**
     * Export contract: a redacted, size-bounded share copy produced
     * off the caller's thread from a writer-thread snapshot, with a
     * header and a truncation marker when the budget cuts content.
     * Failure still returns a header-only file that says why, never
     * an unredacted or partial copy. Old exports and stale snapshots
     * are cleaned so share copies cannot accumulate.
     */
    fun exportFile(context: Context): File {
        val appContext = context.applicationContext
        loadSalt(appContext)
        val dir = File(appContext.cacheDir, "logs").apply { mkdirs() }
        // Old exports are share copies, not an archive: keep the
        // newest few, drop the rest, so repeated exports and a
        // timed-out export finishing late cannot grow the cache.
        // Stale snapshots and temps are unredacted or partial and
        // are never shareable; drop them once they are old enough
        // that no live export can own them.
        runCatching {
            val now = System.currentTimeMillis()
            dir.listFiles()?.forEach { candidate ->
                val staleWork = (candidate.name.endsWith(".snapshot") ||
                    candidate.name.endsWith(".tmp")) &&
                    now - candidate.lastModified() > 60_000
                if (staleWork) candidate.delete()
            }
            dir.listFiles()
                ?.filter { it.name.startsWith("wayout-log-") && it.name.endsWith(".jsonl") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(3)
                ?.forEach { it.delete() }
        }
        val stamp = System.currentTimeMillis().toString() + "-" + exportSeq.incrementAndGet()
        val out = File(dir, "wayout-log-$stamp.jsonl")
        val cancelled = AtomicBoolean(false)
        var interrupted = false
        var done = false
        try {
            exporter.submit { writeExport(appContext, out, cancelled) }
                .get(10, TimeUnit.SECONDS)
            done = out.isFile && out.length() > 0L
        } catch (e: InterruptedException) {
            interrupted = true
            cancelled.set(true)
        } catch (ignored: Throwable) {
            // Timeout, rejection or IO failure: fall through to a
            // separate header-only file below. The cancelled flag
            // makes the late work delete its snapshot and temp
            // instead of leaving an unredacted copy behind.
            cancelled.set(true)
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (!done) {
            val fallback = File(dir, "wayout-log-$stamp-header.jsonl")
            runCatching {
                fallback.writeText(
                    exportHeader(appContext, "header-only", "export-unavailable") + "\n",
                )
            }
            return fallback
        }
        return out
    }

    private fun writeExport(context: Context, out: File, cancelled: AtomicBoolean) {
        val src = file
        // Snapshot on the writer thread: queued lines drain
        // first, the stream flushes, and the copy happens
        // between appends, never under one. The snapshot is
        // size-capped by the log cap itself; a legacy oversize
        // file contributes only its newest tail.
        val snapshot = File(out.parentFile, out.name + ".snapshot")
        val snapshotCancelled = AtomicBoolean(false)
        var haveSnapshot = false
        if (src != null) {
            val barrier = Barrier {
                runCatching { writerStream?.flush() }
                haveSnapshot = runCatching {
                    if (snapshotCancelled.get() || cancelled.get() || !src.isFile) {
                        snapshot.delete()
                        false
                    } else {
                        copyNewestTail(src, snapshot, MAX_BYTES.toLong())
                        if (snapshotCancelled.get() || cancelled.get()) {
                            // Timed out while copying: no unredacted
                            // snapshot survives the cancellation.
                            snapshot.delete()
                            false
                        } else {
                            true
                        }
                    }
                }.getOrDefault(false)
            }
            queueLock.withLock {
                ensureWriterLocked()
                queue.offerBarrier(barrier)
                queueReady.signal()
            }
            var interrupted = false
            try {
                if (!barrier.latch.await(5, TimeUnit.SECONDS)) {
                    snapshotCancelled.set(true)
                    snapshot.delete()
                }
            } catch (e: InterruptedException) {
                interrupted = true
                snapshotCancelled.set(true)
                snapshot.delete()
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        if (cancelled.get()) {
            snapshot.delete()
            return
        }
        val temp = File(out.parentFile, out.name + ".tmp")
        try {
            val state = if (haveSnapshot && snapshot.isFile) "full" else "header-only"
            val header = exportHeader(
                context, state,
                if (state == "full") null else "snapshot-unavailable",
            )
            val truncationMarker = markerLine(
                "log export truncated at size cap", exportSeq.incrementAndGet(),
            )
            val budget = ExportBudget(
                MAX_EXPORT_BYTES.toLong(),
                utf8Bytes(truncationMarker) + 1L,
            )
            BufferedWriter(
                OutputStreamWriter(FileOutputStream(temp), Charsets.UTF_8),
            ).use { sink ->
                sink.write(header)
                sink.write("\n")
                budget.addHeader(utf8Bytes(header) + 1L)
                if (state == "full") {
                    BufferedReader(
                        InputStreamReader(snapshot.inputStream(), Charsets.UTF_8),
                    ).use { reader ->
                        while (true) {
                            val raw = reader.readLine() ?: break
                            if (raw.isEmpty()) continue
                            val line = redactExportLine(raw, exportSeq.incrementAndGet())
                            val lineBytes = utf8Bytes(line) + 1L
                            if (!budget.tryAdd(lineBytes)) {
                                sink.write(truncationMarker)
                                sink.write("\n")
                                budget.addMarker(utf8Bytes(truncationMarker) + 1L)
                                break
                            }
                            sink.write(line)
                            sink.write("\n")
                        }
                    }
                }
            }
            if (cancelled.get()) {
                temp.delete()
                return
            }
            if (!temp.renameTo(out)) {
                runCatching {
                    temp.inputStream().use { input ->
                        out.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                temp.delete()
            }
        } finally {
            snapshot.delete()
            temp.delete()
        }
    }

    /** Copies at most [maxBytes] of the newest, line-aligned tail. */
    private fun copyNewestTail(src: File, dest: File, maxBytes: Long) {
        val length = src.length()
        if (length <= maxBytes) {
            src.inputStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        RandomAccessFile(src, "r").use { raf ->
            raf.seek(length - maxBytes)
            // Align to the next line boundary, bounded scan.
            var aligned = false
            var scanned = 0L
            while (scanned < maxBytes) {
                val next = raf.read()
                if (next < 0) break
                scanned++
                if (next == '\n'.code) {
                    aligned = true
                    break
                }
            }
            dest.outputStream().use { output ->
                if (!aligned) return@use
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = raf.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                }
            }
        }
    }

    // Header truth, one compact line: exact build, cores, list
    // ground, boot id and whether this file is the full export or
    // header-only. No device model or manufacturer: they identify
    // the phone and explain nothing the Android version does not.
    private fun exportHeader(context: Context, state: String, reason: String?): String {
        val cache = File(context.filesDir, "mixed_cache.txt")
        val cacheAgeMs =
            if (cache.isFile) {
                (System.currentTimeMillis() - cache.lastModified()).coerceAtLeast(0L)
            } else {
                -1L
            }
        val cacheBytes = if (cache.isFile) cache.length() else -1L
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
        return exportHeaderLine(state, reason, cacheAgeMs, cacheBytes, seedBytes, seedCount)
    }

    internal fun exportHeaderLine(
        state: String,
        reason: String?,
        cacheAgeMs: Long,
        cacheBytes: Long,
        seedBytes: Long,
        seedCount: Long,
    ): String = buildString {
        append("{\"t\":\"").append(stampNow()).append("\"")
        append(",\"cat\":\"APP\",\"msg\":\"log export\"")
        append(",\"boot\":\"").append(bootId).append("\"")
        append(",\"exportState\":\"").append(escape(state)).append("\"")
        if (reason != null) {
            append(",\"exportReason\":\"").append(escape(reason)).append("\"")
        }
        append(",\"app\":\"WayOut ").append(escape(app.wayout.BuildConfig.VERSION_NAME)).append("\"")
        append(",\"code\":\"").append(app.wayout.BuildConfig.VERSION_CODE).append("\"")
        append(",\"build\":\"")
            .append(escape(app.wayout.BuildConfig.BUILD_COMMIT.take(12))).append("\"")
        append(",\"cores\":\"").append(escape(app.wayout.BuildConfig.CORE_VERSIONS)).append("\"")
        append(",\"android\":\"").append(android.os.Build.VERSION.SDK_INT).append("\"")
        append(",\"cacheAgeMs\":\"").append(cacheAgeMs).append("\"")
        append(",\"cacheBytes\":\"").append(cacheBytes).append("\"")
        append(",\"seedBytes\":\"").append(seedBytes).append("\"")
        append(",\"seedCount\":\"").append(seedCount).append("\"")
        append("}")
    }
}
