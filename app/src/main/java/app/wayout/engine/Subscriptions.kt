package app.wayout.engine

import android.content.Context
import android.util.Base64
import app.wayout.proxy.ProxyCandidate
import app.wayout.proxy.ProxyLink
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.IDN
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/**
 * User subscriptions and single pasted configs: storage, import and
 * refresh. The import road is copied from PattNG AngConfigManager
 * (importBatchConfig, parseBatchSubscription, parseBatchConfig,
 * updateConfigViaSub, importUrlAsSubscription), Utils.decode and
 * isValidSubUrl, HttpUtil.getUrlContentWithUserAgent and toIdnUrl,
 * SubscriptionInfoParser.decodeTitle, and the SubscriptionItem and
 * SubscriptionCache shapes (remarks, url, lastUpdated; guid plus item).
 *
 * Named adaptations, because WayOut is not PattNG:
 * - Storage is one JSON file in filesDir (subscriptions.json), the
 *   SavedExits road, not MMKV profiles. A subscription caches its raw
 *   config links whole; a single keeps its raw link. Identity is a
 *   UUID id, never a list position (PattNG guid rule).
 * - Parsing validates with ProxyLink.parse, so only the schemes
 *   WayOut can serve (vless, vmess, trojan, ss, hy2, hysteria2) are
 *   kept. PattNG's custom JSON, WireGuard, SOCKS, MASQUE and Aether
 *   profile parsers are not copied; a body with none of the supported
 *   schemes is refused plainly.
 * - PattNG tries the base64-decoded body before the raw body. Here
 *   the raw lines go first and the decoded body only when raw lines
 *   yield nothing: a base64 blob carries no scheme colon, so the two
 *   orders agree on every body either can read, and plain text is
 *   never fed to the decoder first.
 * - PattNG reverses batch lines (its profile list prepends). Here
 *   original order stands; pool selection is random order anyway.
 * - Fetch road: PattNG updateConfigViaSub tries its local proxy
 *   port, then falls back direct. Here the tunnel roads go first
 *   (Aether entry SOCKS, then the serving SOCKS) and direct is
 *   allowed only while no tunnel is running and the engine is off
 *   or failed, the user-added subscription road; the road taken is
 *   logged every time. A refresh never goes direct.
 * - HttpUtil rides OkHttp and captures response headers. WayOut has
 *   no OkHttp and SocksHttp.get returns no headers, so the fetch
 *   here copies HttpUtil's request shape (User-Agent, Connection
 *   close, manual redirects, HTTPS to HTTP refused, embedded basic
 *   auth same-origin only, 15 s timeout) over HttpURLConnection
 *   direct and over a SOCKS5 socket through the tunnel, the SOCKS
 *   greeting, domain target, TLS SNI and hostname verification and
 *   the header and body caps copied from SocksHttp. Headers are
 *   kept because the subscription name rides in them.
 * - The User-Agent is v2rayNG/WayOut: panels serve share-link
 *   bodies to the v2rayNG agent PattNG sends, and a Clash agent
 *   would be served YAML this parser cannot read.
 *
 * Nothing here logs a raw config, a subscription URL path or query,
 * or a credential. Logs carry host, road, status and counts only.
 * [add] blocks on the network for a subscription URL; call it off
 * the main thread.
 */
object Subscriptions {

    enum class Kind { SINGLE, SUB }

    data class Entry(
        val id: String,
        val kind: Kind,
        val name: String,
        val detail: String,
        val count: Int,
    )

    /** Stored shape: PattNG SubscriptionItem fields this app keeps, plus the cached raws. */
    private data class Stored(
        val id: String,
        val kind: Kind,
        var name: String,
        var url: String?,
        var raw: String?,
        var configs: List<String>,
        var fetchedAt: Long,
        val addedAt: Long,
    )

    private const val FILE_NAME = "subscriptions.json"
    private const val MAX_FILE_BYTES = 64L * 1024 * 1024
    private const val MAX_ENTRIES = 256
    private const val MAX_TOTAL_CONFIGS = 25_000
    private const val MAX_URLS_PER_ADD = 20
    private const val MAX_CONFIGS = 5_000
    private const val MAX_BODY_BYTES = 16L * 1024 * 1024
    private const val MAX_LINE_CHARS = 8_192
    private const val MAX_NAME_CHARS = 100
    // PattNG UrlContentRequest timeout default, copied.
    private const val FETCH_TIMEOUT_MS = 15_000
    // SocksHttp redirect cap, copied. PattNG HttpUtil stops at 3
    // requests; panels chain shorteners past that, so the SocksHttp
    // cap stands here.
    private const val MAX_REDIRECTS = 5
    private const val MAX_HEADER_LINES = 200
    private const val MAX_HEADER_BYTES = 256 * 1024
    private const val MAX_LINE_BYTES = 64 * 1024
    private const val USER_AGENT = "v2rayNG/WayOut"

    private val lock = Any()
    private var loaded = false
    private var entries: MutableList<Stored> = ArrayList()
    private var corruptPendingBackup = false

    /** Bumped on every stored change; parsed candidate caches key on it. */
    private var version = 0L
    private var manualCache: Pair<Long, List<ProxyCandidate>>? = null
    private val subCache = HashMap<String, Pair<Long, List<ProxyCandidate>>>()
    private val refreshing = HashSet<String>()

    // ------------------------------------------------------------ public

    fun all(context: Context): List<Entry> = synchronized(lock) {
        ensureLoaded(context)
        entries.map { it.toEntry() }
    }

    /**
     * Add whatever the user pasted, PattNG importBatchConfig's road:
     * subscription URLs become subscriptions fetched at once, config
     * lines become one single config or one pasted subscription list,
     * a base64 blob decodes first when raw lines yield nothing.
     * Returns the user message. Throws IllegalArgumentException with
     * a concise reason when nothing usable was added.
     */
    fun add(context: Context, input: String): String {
        val text = input.trim()
        if (text.isEmpty()) throw IllegalArgumentException("Paste a config or subscription link first")
        if (text.length > MAX_BODY_BYTES) throw IllegalArgumentException("That paste is too large")
        LivingLog.init(context)

        // PattNG parseBatchSubscription: distinct lines that are
        // valid subscription URLs, each imported as a subscription.
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val urls = lines.filter { isValidSubUrl(it) }
        val rest = lines.filter { !isValidSubUrl(it) }.joinToString("\n")
        val messages = ArrayList<String>()
        var firstFailure: String? = null

        if (rest.isNotEmpty()) {
            val parsed = parseConfigs(rest)
            when {
                parsed.size == 1 -> messages.add(addSingle(context, parsed[0]))
                parsed.size > 1 -> messages.add(addPastedList(context, parsed))
                urls.isEmpty() -> throw IllegalArgumentException(
                    "No supported config found. Paste a vless, vmess, trojan, ss or hy2 link, " +
                        "a list of them, or a subscription link",
                )
                else -> LivingLog.log(
                    "SUB", "pasted text beside subscription links held no supported config",
                    mapOf("chars" to rest.length.toString()),
                )
            }
        }
        if (urls.size > MAX_URLS_PER_ADD) {
            messages.add("Only the first $MAX_URLS_PER_ADD links were added")
        }
        for (url in urls.take(MAX_URLS_PER_ADD)) {
            try {
                messages.add(addSubscriptionUrl(context, url))
            } catch (e: IllegalArgumentException) {
                if (firstFailure == null) firstFailure = e.message
            }
        }
        if (messages.isEmpty()) {
            throw IllegalArgumentException(firstFailure ?: "Nothing was added")
        }
        if (firstFailure != null) messages.add("One link failed: $firstFailure")
        return messages.joinToString("\n")
    }

    fun remove(context: Context, id: String) {
        val removed: Stored?
        synchronized(lock) {
            ensureLoaded(context)
            removed = entries.firstOrNull { it.id == id }
            if (removed != null) {
                entries.remove(removed)
                version++
                persist(context)
            }
        }
        if (removed == null) {
            LivingLog.log("SUB", "remove asked for unknown subscription id")
            return
        }
        LivingLog.log(
            "SUB", "subscription entry removed",
            mapOf(
                "kind" to removed.kind.name, "name" to removed.name,
                "count" to removed.configs.size.toString(),
                "host" to (removed.url?.let { hostOf(it) } ?: "none"),
            ),
        )
        // Selection pointing at the removed entry clears in Engine;
        // called outside the storage lock so its pool work can read
        // storage back.
        Engine.onSubscriptionRemoved(context, removed.id, removed.raw)
    }

    // ------------------------------------------------- Engine-facing

    internal fun kindOf(context: Context, id: String): Kind? = synchronized(lock) {
        ensureLoaded(context)
        entries.firstOrNull { it.id == id }?.kind
    }

    internal fun singleRaw(context: Context, id: String): String? = synchronized(lock) {
        ensureLoaded(context)
        entries.firstOrNull { it.id == id && it.kind == Kind.SINGLE }?.raw
    }

    internal fun entryName(context: Context, id: String): String? = synchronized(lock) {
        ensureLoaded(context)
        entries.firstOrNull { it.id == id }?.name
    }

    /** Every manual config: singles plus every subscription cache, deduped, parsed once per version. */
    internal fun manualCandidates(context: Context): List<ProxyCandidate> {
        val snapshot: Pair<Long, List<String>>
        synchronized(lock) {
            ensureLoaded(context)
            manualCache?.let { if (it.first == version) return it.second }
            val raws = LinkedHashSet<String>()
            for (entry in entries) {
                entry.raw?.let { raws.add(it) }
                raws.addAll(entry.configs)
            }
            snapshot = version to ArrayList(raws)
        }
        val parsed = snapshot.second.mapNotNull { ProxyLink.parse(it) }
        synchronized(lock) {
            if (version == snapshot.first) manualCache = snapshot.first to parsed
        }
        return parsed
    }

    internal fun subCandidates(context: Context, id: String): List<ProxyCandidate> {
        val snapshot: Pair<Long, List<String>>
        synchronized(lock) {
            ensureLoaded(context)
            subCache[id]?.let { if (it.first == version) return it.second }
            val configs = entries.firstOrNull { it.id == id && it.kind == Kind.SUB }
                ?.configs ?: return emptyList()
            snapshot = version to ArrayList(configs)
        }
        val parsed = snapshot.second.mapNotNull { ProxyLink.parse(it) }
        synchronized(lock) {
            if (version == snapshot.first) subCache[id] = snapshot.first to parsed
        }
        return parsed
    }

    internal fun subRawSet(context: Context, id: String): Set<String> = synchronized(lock) {
        ensureLoaded(context)
        entries.firstOrNull { it.id == id && it.kind == Kind.SUB }
            ?.configs?.toHashSet() ?: emptySet()
    }

    /** True when a URL subscription cache is older than [maxAgeMs]. Pasted lists never refresh. */
    internal fun isStale(context: Context, id: String, maxAgeMs: Long): Boolean = synchronized(lock) {
        ensureLoaded(context)
        val entry = entries.firstOrNull { it.id == id && it.kind == Kind.SUB && it.url != null }
            ?: return false
        entry.fetchedAt <= 0L || System.currentTimeMillis() - entry.fetchedAt > maxAgeMs
    }

    /**
     * Background refresh through the tunnel only, never blocking the
     * caller and never going direct. No tunnel running: the refresh
     * is deferred and logged; connect re-asks after TUN up.
     */
    internal fun refreshIfStaleAsync(context: Context, id: String, maxAgeMs: Long) {
        if (!isStale(context, id, maxAgeMs)) return
        if (!AetherSupervisor.isRunning() && !CoreManager.isServingRunning()) {
            LivingLog.log("SUB", "subscription refresh deferred, no tunnel running")
            return
        }
        val appContext = context.applicationContext
        synchronized(lock) {
            if (!refreshing.add(id)) {
                LivingLog.log("SUB", "subscription refresh already running, skipped")
                return
            }
        }
        thread(name = "wayout-sub-refresh", isDaemon = true) {
            try {
                refreshNow(appContext, id)
            } finally {
                synchronized(lock) { refreshing.remove(id) }
            }
        }
    }

    // ------------------------------------------------------------ add roads

    private fun addSingle(context: Context, raw: String): String {
        val candidate = ProxyLink.parse(raw)
            ?: throw IllegalArgumentException("That config link is not readable")
        synchronized(lock) {
            ensureLoaded(context)
            val existing = entries.firstOrNull { it.kind == Kind.SINGLE && it.raw == raw }
            if (existing != null) return "Already added: ${existing.name}"
            checkRoom()
            val name = cleanName(candidate.name) ?: defaultSingleName(candidate)
            entries.add(
                Stored(
                    id = UUID.randomUUID().toString(), kind = Kind.SINGLE, name = name,
                    url = null, raw = raw, configs = emptyList(),
                    fetchedAt = 0L, addedAt = System.currentTimeMillis(),
                ),
            )
            version++
            persist(context)
            LivingLog.log(
                "SUB", "single config added",
                mapOf("name" to name, "protocol" to candidate.protocol.name),
            )
            return "Config added: $name"
        }
    }

    private fun addPastedList(context: Context, raws: List<String>): String {
        synchronized(lock) {
            ensureLoaded(context)
            val asSet = raws.toHashSet()
            val existing = entries.firstOrNull {
                it.kind == Kind.SUB && it.url == null && it.configs.toHashSet() == asSet
            }
            if (existing != null) return "Already added: ${existing.name} (${existing.configs.size} configs)"
            checkRoom(raws.size)
            entries.add(
                Stored(
                    id = UUID.randomUUID().toString(), kind = Kind.SUB, name = "Pasted list",
                    url = null, raw = null, configs = raws,
                    fetchedAt = System.currentTimeMillis(), addedAt = System.currentTimeMillis(),
                ),
            )
            version++
            persist(context)
            LivingLog.log("SUB", "pasted subscription list added", mapOf("count" to raws.size.toString()))
            return "List added: ${raws.size} configs"
        }
    }

    private fun addSubscriptionUrl(context: Context, pastedUrl: String): String {
        // PattNG Utils.fixIllegalUrl, copied: spaces and pipes in a
        // pasted link become percent escapes before any use.
        val url = pastedUrl.replace(" ", "%20").replace("|", "%7C")
        // PattNG importUrlAsSubscription: a URL already stored is not
        // imported twice. Adaptation: here it refreshes its cache
        // instead, so pasting the link again is the manual update.
        val existingId = synchronized(lock) {
            ensureLoaded(context)
            entries.firstOrNull { it.kind == Kind.SUB && it.url == url }?.id
        }
        if (existingId != null) {
            val refreshed = runCatching { refreshNow(context, existingId, allowDirect = true) }
                .getOrDefault(false)
            val entry = synchronized(lock) { entries.firstOrNull { it.id == existingId } }
            return if (entry == null) {
                "Subscription removed while updating"
            } else if (refreshed) {
                "Subscription updated: ${entry.name} (${entry.configs.size} configs)"
            } else {
                "Already added: ${entry.name} (${entry.configs.size} configs, update failed, cache kept)"
            }
        }

        val fetched = fetchSubscription(url, allowDirect = true)
        val raws = parseConfigs(fetched.body)
        if (raws.isEmpty()) {
            LivingLog.log(
                "SUB", "subscription fetch held no supported configs",
                mapOf("host" to (hostOf(url) ?: "unknown"), "road" to fetched.road, "bytes" to fetched.body.length.toString()),
            )
            throw IllegalArgumentException("That link returned no supported configs")
        }
        val name = subscriptionName(url, fetched.headers, raws)
        synchronized(lock) {
            ensureLoaded(context)
            // Another add of the same URL may have landed while the
            // fetch ran; PattNG's duplicate check stands at store time.
            val raced = entries.firstOrNull { it.kind == Kind.SUB && it.url == url }
            if (raced != null) return "Already added: ${raced.name} (${raced.configs.size} configs)"
            checkRoom(raws.size)
            entries.add(
                Stored(
                    id = UUID.randomUUID().toString(), kind = Kind.SUB, name = name,
                    url = url, raw = null, configs = raws,
                    fetchedAt = System.currentTimeMillis(), addedAt = System.currentTimeMillis(),
                ),
            )
            version++
            persist(context)
        }
        LivingLog.log(
            "SUB", "subscription added",
            mapOf(
                "name" to name, "host" to (hostOf(url) ?: "unknown"),
                "road" to fetched.road, "count" to raws.size.toString(),
            ),
        )
        return "Subscription added: $name (${raws.size} configs)"
    }

    private fun checkRoom(incomingConfigs: Int = 0) {
        if (entries.size >= MAX_ENTRIES) {
            throw IllegalArgumentException("Too many subscriptions and configs stored")
        }
        val total = entries.sumOf { it.configs.size } + incomingConfigs
        if (total > MAX_TOTAL_CONFIGS) {
            throw IllegalArgumentException("Too many configs stored, remove a subscription first")
        }
    }

    // ------------------------------------------------------------ refresh

    /**
     * PattNG updateConfigViaSub road: fetch, parse, replace the
     * cache and stamp lastUpdated only on a body that parses; a
     * failed or empty update keeps the old cache whole. An entry
     * removed during the download is not listed again.
     */
    private fun refreshNow(context: Context, id: String, allowDirect: Boolean = false): Boolean {
        val url = synchronized(lock) {
            ensureLoaded(context)
            entries.firstOrNull { it.id == id && it.kind == Kind.SUB }?.url
        } ?: return false
        val fetched = try {
            fetchSubscription(url, allowDirect)
        } catch (e: IllegalArgumentException) {
            LivingLog.log(
                "SUB", "subscription refresh failed, cache kept",
                mapOf("host" to (hostOf(url) ?: "unknown"), "reason" to (e.message ?: "fetch failed")),
            )
            return false
        }
        val raws = parseConfigs(fetched.body)
        if (raws.isEmpty()) {
            LivingLog.log(
                "SUB", "subscription refresh held no supported configs, cache kept",
                mapOf("host" to (hostOf(url) ?: "unknown"), "road" to fetched.road),
            )
            return false
        }
        val headerName = headerSubscriptionName(fetched.headers)
        val updated = synchronized(lock) {
            val entry = entries.firstOrNull { it.id == id && it.kind == Kind.SUB && it.url == url }
                ?: return false
            entry.configs = raws
            entry.fetchedAt = System.currentTimeMillis()
            if (headerName != null) entry.name = headerName
            version++
            persist(context)
            true
        }
        if (!updated) {
            LivingLog.log("SUB", "subscription removed during its refresh, update dropped")
            return false
        }
        LivingLog.log(
            "SUB", "subscription refreshed",
            mapOf(
                "host" to (hostOf(url) ?: "unknown"), "road" to fetched.road,
                "count" to raws.size.toString(),
            ),
        )
        Engine.onSubscriptionRefreshed(context, id)
        return true
    }

    // ------------------------------------------------------------ parsing

    /**
     * PattNG parseBatchConfig plus parseConfigViaSub, adapted: raw
     * lines first, the Utils.decode body when raw yields nothing,
     * distinct lines, every kept line validated by ProxyLink.parse,
     * capped at [MAX_CONFIGS].
     */
    private fun parseConfigs(body: String): List<String> {
        val raw = parseConfigLines(body)
        if (raw.isNotEmpty()) return raw
        val decoded = decode(body)
        if (decoded.isEmpty() || decoded == body) return emptyList()
        return parseConfigLines(decoded)
    }

    private fun parseConfigLines(body: String): List<String> {
        val seen = HashSet<String>()
        val kept = ArrayList<String>()
        var truncated = false
        for (line in body.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed.length > MAX_LINE_CHARS) continue
            if (!seen.add(trimmed)) continue
            if (ProxyLink.parse(trimmed) == null) continue
            if (kept.size >= MAX_CONFIGS) {
                truncated = true
                break
            }
            kept.add(trimmed)
        }
        if (truncated) {
            LivingLog.log("SUB", "subscription configs capped", mapOf("cap" to MAX_CONFIGS.toString()))
        }
        return kept
    }

    /** PattNG Utils.decode, copied: standard base64, then URL-safe, then padding-trimmed retry. */
    private fun decode(text: String?): String {
        return tryDecodeBase64(text) ?: text?.trimEnd('=')?.let { tryDecodeBase64(it) }.orEmpty()
    }

    private fun tryDecodeBase64(text: String?): String? {
        if (text.isNullOrEmpty()) return null
        try {
            return Base64.decode(text, Base64.NO_WRAP).toString(Charsets.UTF_8)
        } catch (e: Exception) {
            // PattNG logs each failed road; here the raw-lines road
            // already failed, so one quiet line at the caller is
            // enough and the log stays bounded.
        }
        try {
            return Base64.decode(text, Base64.NO_WRAP or Base64.URL_SAFE).toString(Charsets.UTF_8)
        } catch (e: Exception) {
            // Same as above.
        }
        return null
    }

    /**
     * PattNG Utils.isValidSubUrl, adapted: HTTPS always, HTTP too.
     * PattNG refuses plain HTTP outside loopback and private ranges
     * unless the subscription allows insecure URLs; WayOut has no
     * such setting and user panels do serve HTTP links, so HTTP is
     * accepted and the road log shows it. The fragment, PattNG's
     * import name seat, is allowed and never sent.
     */
    private fun isValidSubUrl(value: String): Boolean {
        val parsed = parseUrl(value) ?: return false
        return parsed.host.isNotEmpty() && parsed.host.none { it.isWhitespace() }
    }

    private data class ParsedUrl(
        val scheme: String,
        val host: String,
        val port: Int,
        val userInfo: String?,
        val pathQuery: String,
        val noFragment: String,
    ) {
        val effectivePort: Int
            get() = if (port == -1) (if (scheme == "https") 443 else 80) else port
    }

    /**
     * java.net.URL parsing, not URI: panel hosts with underscores
     * parse here and fail URI host parsing, and the raw path and
     * query ride untouched so a signed token is never re-encoded.
     */
    private fun parseUrl(value: String): ParsedUrl? {
        val url = runCatching { URL(toIdnUrl(value)) }.getOrNull() ?: return null
        val scheme = url.protocol.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val host = url.host.orEmpty()
        if (host.isEmpty()) return null
        val pathQuery = buildString {
            append(url.path?.takeIf { it.isNotEmpty() } ?: "/")
            url.query?.let { append('?').append(it) }
        }.let { tail ->
            // OkHttp encodes the request target for PattNG; here
            // non-ASCII, space and pipe bytes percent-encode so the
            // hand-written tunnel request line stays valid. Existing
            // percent escapes ride untouched.
            buildString {
                for (ch in tail) {
                    if (ch.code > 127 || ch == ' ' || ch == '|') {
                        for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                            append('%').append(String.format("%02X", b.toInt() and 0xFF))
                        }
                    } else {
                        append(ch)
                    }
                }
            }
        }
        return ParsedUrl(
            scheme = scheme, host = host, port = url.port,
            userInfo = url.userInfo, pathQuery = pathQuery,
            noFragment = value.substringBefore('#'),
        )
    }

    // ------------------------------------------------------------ naming

    /**
     * Name order: Profile-Title header (PattNG SubscriptionInfoParser
     * decodeTitle, base64: prefix included), Content-Disposition
     * filename, the URL fragment (PattNG importUrlAsSubscription
     * remarks), the URL host, then the first config remark.
     */
    private fun subscriptionName(url: String, headers: Map<String, String>, raws: List<String>): String {
        headerSubscriptionName(headers)?.let { return it }
        val fragment = runCatching { URL(url).ref }.getOrNull()
            ?.let { percentDecode(it) }
        cleanName(fragment)?.let { return it }
        hostOf(url)?.let { return it }
        val remark = raws.firstNotNullOfOrNull { ProxyLink.parse(it)?.name?.takeIf { n -> n.isNotBlank() } }
        return cleanName(remark) ?: "Subscription"
    }

    private fun headerSubscriptionName(headers: Map<String, String>): String? {
        decodeTitle(headers["profile-title"])?.let { return it }
        return contentDispositionName(headers["content-disposition"])
    }

    /** PattNG SubscriptionInfoParser.decodeTitle, copied with Utils.decode as the decoder. */
    private fun decodeTitle(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val decoded = when {
            value.startsWith("base64:", ignoreCase = true) ->
                decode(value.substring("base64:".length).trim())
            value.contains('%') ->
                runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
            else -> value
        }
        return cleanName(decoded)
    }

    private fun contentDispositionName(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val star = Regex("""filename\*\s*=\s*[^']*'[^']*'([^;]+)""", RegexOption.IGNORE_CASE)
            .find(value)?.groupValues?.get(1)?.trim()?.trim('"')
        val plain = Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE)
            .find(value)?.groupValues?.get(1)?.trim()
        val fileName = percentDecode(star ?: plain ?: return null)
            .substringAfterLast('/').substringAfterLast('\\')
        val stem = fileName.substringBeforeLast('.', fileName)
        return cleanName(stem)
    }

    private fun cleanName(raw: String?): String? {
        val cleaned = raw?.replace(Regex("[\\p{Cc}\\p{Cf}]"), " ")
            ?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        return cleaned.take(MAX_NAME_CHARS).trim().ifEmpty { null }
    }

    private fun defaultSingleName(candidate: ProxyCandidate): String =
        "${candidate.protocol.name.lowercase(Locale.ROOT)} ${candidate.server}"

    /** PattNG AngConfigManager.generateDescription masking, copied for the single detail line. */
    private fun maskedEndpoint(candidate: ProxyCandidate): String {
        val server = candidate.server
        val addrPart = if (server.contains(":")) {
            server.split(":").take(2).joinToString(":", postfix = ":***")
        } else {
            server.split('.').dropLast(1).joinToString(".", postfix = ".***")
        }
        return "$addrPart : ${candidate.port}"
    }

    private fun hostOf(url: String): String? =
        runCatching { URL(url).host }.getOrNull()?.lowercase(Locale.ROOT)?.ifEmpty { null }

    private fun percentDecode(text: String): String =
        runCatching { URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") }.getOrDefault(text)

    private fun Stored.toEntry(): Entry {
        return when (kind) {
            Kind.SINGLE -> {
                val candidate = raw?.let { ProxyLink.parse(it) }
                Entry(
                    id = id, kind = kind, name = name,
                    detail = if (candidate != null) {
                        "${candidate.protocol.name} · ${maskedEndpoint(candidate)}"
                    } else {
                        "Config"
                    },
                    count = 1,
                )
            }
            Kind.SUB -> Entry(
                id = id, kind = kind, name = name,
                detail = url?.let { hostOf(it) } ?: "Pasted list",
                count = configs.size,
            )
        }
    }

    // ------------------------------------------------------------ storage

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file.isFile) return
        if (file.length() > MAX_FILE_BYTES) {
            backupCorrupt(file, "oversized")
            return
        }
        val result = runCatching {
            val root = JSONObject(file.readText())
            val array = root.optJSONArray("entries") ?: JSONArray()
            val parsed = ArrayList<Stored>()
            val seenIds = HashSet<String>()
            var skipped = 0
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i)
                val id = item?.optString("id").orEmpty()
                val kind = runCatching { Kind.valueOf(item?.optString("kind").orEmpty()) }.getOrNull()
                if (item == null || id.isEmpty() || kind == null || !seenIds.add(id) ||
                    parsed.size >= MAX_ENTRIES
                ) {
                    skipped++
                    continue
                }
                val configsArray = item.optJSONArray("configs") ?: JSONArray()
                val configs = ArrayList<String>()
                val seenConfigs = HashSet<String>()
                for (j in 0 until configsArray.length()) {
                    val config = configsArray.optString(j).trim()
                    if (config.isEmpty() || config.length > MAX_LINE_CHARS ||
                        !seenConfigs.add(config) || ProxyLink.parse(config) == null
                    ) {
                        continue
                    }
                    if (configs.size >= MAX_CONFIGS) break
                    configs.add(config)
                }
                val raw = item.optString("raw").trim().ifEmpty { null }
                val url = item.optString("url").trim().ifEmpty { null }
                val valid = when (kind) {
                    Kind.SINGLE -> raw != null && ProxyLink.parse(raw) != null
                    Kind.SUB -> configs.isNotEmpty()
                }
                if (!valid) {
                    skipped++
                    continue
                }
                parsed.add(
                    Stored(
                        id = id, kind = kind,
                        name = cleanName(item.optString("name")) ?: "Subscription",
                        url = url, raw = if (kind == Kind.SINGLE) raw else null,
                        configs = if (kind == Kind.SUB) configs else emptyList(),
                        fetchedAt = item.optLong("fetchedAt", 0L),
                        addedAt = item.optLong("addedAt", 0L),
                    ),
                )
            }
            parsed to skipped
        }.getOrNull()
        if (result == null) {
            backupCorrupt(file, "unparseable")
            return
        }
        entries = result.first
        if (result.second > 0) {
            // SavedExits discipline: valid entries stand, the
            // original file is backed up and the loss logged before
            // any persist may replace it.
            backupCorrupt(file, "partial, ${result.second} entries skipped")
        }
        LivingLog.log(
            "SUB", "subscriptions loaded",
            mapOf(
                "entries" to entries.size.toString(),
                "singles" to entries.count { it.kind == Kind.SINGLE }.toString(),
                "subs" to entries.count { it.kind == Kind.SUB }.toString(),
                "configs" to entries.sumOf { it.configs.size }.toString(),
            ),
        )
    }

    /** SavedExits backupCorrupt, copied: fresh backup name, never overwriting an earlier backup. */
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
            "SUB", "subscriptions file corrupt, backed up",
            mapOf("reason" to reason, "backup" to if (copied) backup.name else "failed"),
        )
    }

    private fun persist(context: Context) {
        val root = JSONObject()
        root.put("version", 1)
        val array = JSONArray()
        for (entry in entries) {
            val item = JSONObject()
                .put("id", entry.id)
                .put("kind", entry.kind.name)
                .put("name", entry.name)
                .put("url", entry.url ?: "")
                .put("raw", entry.raw ?: "")
                .put("fetchedAt", entry.fetchedAt)
                .put("addedAt", entry.addedAt)
            val configs = JSONArray()
            for (config in entry.configs) configs.put(config)
            item.put("configs", configs)
            array.put(item)
        }
        root.put("entries", array)
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (corruptPendingBackup && file.isFile) {
            backupCorrupt(file, "retry before persist")
            if (corruptPendingBackup) {
                LivingLog.log("SUB", "subscriptions persist refused, corrupt file not yet backed up")
                return
            }
        }
        val temp = File(context.applicationContext.filesDir, "$FILE_NAME.tmp")
        val done = runCatching {
            temp.writeText(root.toString())
            runCatching { java.io.RandomAccessFile(temp, "rw").use { it.fd.sync() } }
            temp.renameTo(file)
        }.getOrDefault(false)
        if (!done) {
            runCatching { temp.delete() }
            LivingLog.log("SUB", "subscriptions persist failed, previous file kept")
        }
    }

    // ------------------------------------------------------------ fetch

    private data class Fetched(val body: String, val headers: Map<String, String>, val road: String)

    /**
     * Road choice, logged: Aether entry SOCKS first (the list fetch
     * road), then the serving SOCKS, then direct only when allowed
     * and no tunnel stands. A live engine with no tunnel ready
     * refuses instead of leaking the link direct.
     */
    private fun fetchSubscription(url: String, allowDirect: Boolean): Fetched {
        val roads = ArrayList<Pair<String, Int?>>()
        if (AetherSupervisor.isRunning()) roads.add("aether" to AetherSupervisor.PORT)
        if (CoreManager.isServingRunning()) roads.add("serving" to CoreManager.SOCKS_PORT)
        if (roads.isEmpty()) {
            val live = Engine.phase != Engine.Phase.OFF && Engine.phase != Engine.Phase.FAILED
            if (!allowDirect || live) {
                throw IllegalArgumentException(
                    if (live) "Tunnel not ready, try again in a moment"
                    else "No tunnel running for the update",
                )
            }
            roads.add("direct" to null)
        }
        var lastReason = "fetch failed"
        for ((road, socksPort) in roads) {
            try {
                val fetched = fetchWithRedirects(url, socksPort, road)
                LivingLog.log(
                    "SUB", "subscription fetched",
                    mapOf(
                        "host" to (hostOf(url) ?: "unknown"), "road" to road,
                        "bytes" to fetched.body.length.toString(),
                    ),
                )
                return fetched
            } catch (e: Exception) {
                lastReason = conciseReason(e)
                LivingLog.log(
                    "SUB", "subscription fetch road failed",
                    mapOf(
                        "host" to (hostOf(url) ?: "unknown"), "road" to road,
                        "reason" to lastReason,
                    ),
                )
            }
        }
        throw IllegalArgumentException("Could not fetch subscription: $lastReason")
    }

    private fun conciseReason(e: Exception): String {
        val message = e.message?.take(120)?.trim().orEmpty()
        return when {
            message.startsWith("HTTP ") -> message
            e is java.net.SocketTimeoutException -> "timed out"
            message.contains("deadline", ignoreCase = true) -> "timed out"
            message.isNotEmpty() -> message
            else -> e.javaClass.simpleName
        }
    }

    /**
     * PattNG HttpUtil.getUrlContentWithUserAgent shape: manual
     * redirects, HTTPS to HTTP refused, embedded basic auth and
     * headers same-origin only, headers of the answering response
     * captured. The fragment never leaves the phone.
     */
    private fun fetchWithRedirects(url: String, socksPort: Int?, road: String): Fetched {
        val original = parseUrl(url) ?: throw IOException("bad subscription link")
        var current = original
        var redirects = 0
        while (true) {
            val response = fetchOnce(current, original, socksPort)
            if (response.status in REDIRECT_STATUSES) {
                val location = response.headers["location"]
                    ?: throw IOException("HTTP ${response.status}")
                redirects++
                if (redirects > MAX_REDIRECTS) throw IOException("too many redirects")
                val resolved = runCatching {
                    URI(current.noFragment).resolve(location).toString()
                }.getOrElse { location }
                val next = parseUrl(resolved) ?: throw IOException("redirect target refused")
                if (current.scheme == "https" && next.scheme != "https") {
                    throw IOException("HTTPS to HTTP redirect refused")
                }
                current = next
                continue
            }
            if (response.status !in 200..299) {
                throw IOException(if (response.status > 0) "HTTP ${response.status}" else "no response")
            }
            return Fetched(response.body, response.headers, road)
        }
    }

    private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)

    private data class RawResponse(val status: Int, val headers: Map<String, String>, val body: String)

    private fun fetchOnce(url: ParsedUrl, original: ParsedUrl, socksPort: Int?): RawResponse {
        if (url.effectivePort !in 1..65535) throw IOException("bad subscription link")
        val sameOrigin = url.scheme == original.scheme && url.host == original.host &&
            url.effectivePort == original.effectivePort
        val auth = if (sameOrigin) basicAuthHeader(url.userInfo ?: original.userInfo) else null
        return if (socksPort == null) {
            fetchDirect(url, auth)
        } else {
            fetchThroughSocks(socksPort, url.scheme == "https", url.host, url.effectivePort, url.pathQuery, auth)
        }
    }

    /** PattNG HttpUtil.applyEmbeddedBasicAuthHeader, adapted to a header value. */
    private fun basicAuthHeader(userInfo: String?): String? {
        val info = userInfo?.takeIf { it.isNotEmpty() } ?: return null
        val colon = info.indexOf(':')
        val user = percentDecode(if (colon >= 0) info.substring(0, colon) else info)
        val pass = percentDecode(if (colon >= 0) info.substring(colon + 1) else "")
        val encoded = Base64.encodeToString("$user:$pass".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $encoded"
    }

    /** PattNG HttpUtil.toIdnUrl, copied. */
    private fun toIdnUrl(str: String): String {
        return runCatching {
            val url = URL(str)
            val host = url.host
            val asciiHost = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
            if (host != asciiHost) str.replace(host, asciiHost) else str
        }.getOrDefault(str)
    }

    private fun fetchDirect(url: ParsedUrl, auth: String?): RawResponse {
        val host = if (url.host.contains(':')) "[${url.host}]" else url.host
        val target = URL(url.scheme, host, url.effectivePort, url.pathQuery)
        val connection = target.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = FETCH_TIMEOUT_MS
            connection.readTimeout = FETCH_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("Accept", "*/*")
            auth?.let { connection.setRequestProperty("Authorization", it) }
            val status = connection.responseCode
            val headers = HashMap<String, String>()
            for ((key, values) in connection.headerFields) {
                if (key != null && values.isNotEmpty()) {
                    headers[key.lowercase(Locale.ROOT)] = values[0]
                }
            }
            if (status in REDIRECT_STATUSES) return RawResponse(status, headers, "")
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { readBodyCapped(it, headers) }.orEmpty()
            return RawResponse(status, headers, body)
        } finally {
            connection.disconnect()
        }
    }

    private fun readBodyCapped(input: InputStream, headers: Map<String, String>): String {
        val decoded = if (headers["content-encoding"]?.contains("gzip", ignoreCase = true) == true) {
            GZIPInputStream(input)
        } else {
            input
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = decoded.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_BODY_BYTES) throw IOException("subscription body too large")
            out.write(buffer, 0, n)
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    // SOCKS fetch: greeting, domain CONNECT, TLS wrap, head and body
    // reading copied from SocksHttp, with headers returned and plain
    // HTTP allowed because subscription links are not always HTTPS.
    // SocksHttp.get stays the list and proof road; this road exists
    // because the subscription name rides in response headers.

    private class Deadline(timeoutMs: Int) {
        private val endNanos = System.nanoTime() + timeoutMs.coerceAtLeast(1) * 1_000_000L
        fun remainingMs(): Long = (endNanos - System.nanoTime()) / 1_000_000L
        fun arm(socket: Socket) {
            val remaining = remainingMs()
            if (remaining <= 0) throw IOException("fetch deadline exceeded")
            socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }

    private fun fetchThroughSocks(
        socksPort: Int,
        https: Boolean,
        host: String,
        port: Int,
        path: String,
        auth: String?,
    ): RawResponse {
        val deadline = Deadline(FETCH_TIMEOUT_MS)
        val socket = openSocksSocket(socksPort, https, host, port, deadline)
        try {
            val out = socket.getOutputStream()
            val defaultPort = if (https) 443 else 80
            val hostForHeader = if (host.contains(':')) "[$host]" else host
            val hostHeader = if (port == defaultPort) hostForHeader else "$hostForHeader:$port"
            val request = buildString {
                append("GET $path HTTP/1.1\r\n")
                append("Host: $hostHeader\r\n")
                append("User-Agent: $USER_AGENT\r\n")
                append("Accept: */*\r\n")
                append("Accept-Encoding: gzip\r\n")
                auth?.let { append("Authorization: $it\r\n") }
                append("Connection: close\r\n\r\n")
            }
            deadline.arm(socket)
            out.write(request.toByteArray(Charsets.UTF_8))
            out.flush()
            val input = socket.getInputStream()
            val head = readResponseHead(socket, input, deadline)
                ?: throw IOException("empty response")
            if (head.first in REDIRECT_STATUSES) return RawResponse(head.first, head.second, "")
            val bodyBytes = ByteArrayOutputStream()
            val complete = writeBody(socket, input, head.second, bodyBytes, deadline)
            if (!complete) throw IOException("response body incomplete or exceeds size cap")
            val raw = bodyBytes.toByteArray()
            val body = if (head.second["content-encoding"]?.contains("gzip", ignoreCase = true) == true) {
                readBodyCapped(raw.inputStream(), head.second)
            } else {
                raw.toString(Charsets.UTF_8)
            }
            return RawResponse(head.first, head.second, body)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun openSocksSocket(
        socksPort: Int,
        https: Boolean,
        host: String,
        port: Int,
        deadline: Deadline,
    ): Socket {
        val raw = Socket()
        try {
            val connectMs = minOf(FETCH_TIMEOUT_MS.toLong(), deadline.remainingMs())
            if (connectMs <= 0) throw IOException("fetch deadline exceeded")
            raw.connect(InetSocketAddress("127.0.0.1", socksPort), connectMs.toInt())
            deadline.arm(raw)
            val out = raw.getOutputStream()
            val input = raw.getInputStream()
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greeting = readExactly(raw, input, 2, deadline)
            if (greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) {
                throw IllegalStateException("SOCKS greeting refused")
            }
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            if (hostBytes.isEmpty() || hostBytes.size > 255 || port !in 1..65535) {
                throw IllegalStateException("SOCKS target out of range")
            }
            val request = ByteArrayOutputStream()
            request.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
            request.write(hostBytes)
            request.write(byteArrayOf((port shr 8).toByte(), port.toByte()))
            out.write(request.toByteArray())
            out.flush()
            val head = readExactly(raw, input, 4, deadline)
            if (head[1] != 0x00.toByte()) {
                throw IllegalStateException("SOCKS connect failed, code ${head[1]}")
            }
            when (head[3].toInt()) {
                0x01 -> readExactly(raw, input, 4 + 2, deadline)
                0x03 -> {
                    val len = readExactly(raw, input, 1, deadline)[0].toInt() and 0xFF
                    readExactly(raw, input, len + 2, deadline)
                }
                0x04 -> readExactly(raw, input, 16 + 2, deadline)
                else -> throw IllegalStateException("SOCKS bad address type")
            }
            if (!https) return raw
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, host, port, true) as SSLSocket
            val params: SSLParameters = ssl.sslParameters
            if (!Cleanness.isValidIpLiteral(host)) {
                params.serverNames = listOf(SNIHostName(host))
            }
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            deadline.arm(ssl)
            ssl.startHandshake()
            return ssl
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    private fun readResponseHead(
        socket: Socket,
        input: InputStream,
        deadline: Deadline,
    ): Pair<Int, Map<String, String>>? {
        val statusLine = readLine(socket, input, deadline) ?: return null
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?.takeIf { it in 100..599 } ?: return null
        val headers = HashMap<String, String>()
        var lines = 0
        var headBytes = statusLine.length
        while (true) {
            if (++lines > MAX_HEADER_LINES) return null
            val line = readLine(socket, input, deadline) ?: return null
            headBytes += line.length + 2
            if (headBytes > MAX_HEADER_BYTES) return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] =
                    line.substring(colon + 1).trim()
            }
        }
        return status to headers
    }

    private fun writeBody(
        socket: Socket,
        input: InputStream,
        headers: Map<String, String>,
        output: OutputStream,
        deadline: Deadline,
    ): Boolean {
        val encoding = headers["transfer-encoding"]?.lowercase(Locale.ROOT).orEmpty()
        if (encoding.contains("chunked")) return writeChunked(socket, input, output, deadline)
        val length = headers["content-length"]?.toLongOrNull()
        if (length != null) {
            if (length < 0 || length > MAX_BODY_BYTES) return false
            return copyExactly(socket, input, output, length, deadline)
        }
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            deadline.arm(socket)
            val n = input.read(buffer)
            if (n < 0) return true
            if (n > 0) {
                total += n
                if (total > MAX_BODY_BYTES) return false
                output.write(buffer, 0, n)
            }
        }
    }

    private fun writeChunked(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        deadline: Deadline,
    ): Boolean {
        var total = 0L
        while (true) {
            val sizeLine = readLine(socket, input, deadline) ?: return false
            val size = sizeLine.trim().substringBefore(';').toIntOrNull(16) ?: return false
            if (size < 0) return false
            if (size == 0) {
                var trailers = 0
                while (true) {
                    if (++trailers > MAX_HEADER_LINES) return false
                    val trailer = readLine(socket, input, deadline) ?: return false
                    if (trailer.isEmpty()) return true
                }
            }
            total += size
            if (total > MAX_BODY_BYTES) return false
            if (!copyExactly(socket, input, output, size.toLong(), deadline)) return false
            val end = readLine(socket, input, deadline) ?: return false
            if (end.isNotEmpty()) return false
        }
    }

    private fun copyExactly(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        count: Long,
        deadline: Deadline,
    ): Boolean {
        var remaining = count
        val buffer = ByteArray(16 * 1024)
        while (remaining > 0) {
            deadline.arm(socket)
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) return false
            if (n == 0) continue
            output.write(buffer, 0, n)
            remaining -= n
        }
        return true
    }

    private fun readLine(socket: Socket, input: InputStream, deadline: Deadline): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            deadline.arm(socket)
            val b = input.read()
            if (b < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) break
            bytes.write(b)
            if (bytes.size() > MAX_LINE_BYTES) throw IOException("header line exceeds size cap")
        }
        return bytes.toString(Charsets.UTF_8.name()).trimEnd('\r')
    }

    private fun readExactly(socket: Socket, input: InputStream, count: Int, deadline: Deadline): ByteArray {
        val buf = ByteArray(count)
        var read = 0
        while (read < count) {
            deadline.arm(socket)
            val n = input.read(buf, read, count - read)
            if (n < 0) throw IllegalStateException("stream closed early")
            read += n
        }
        return buf
    }
}
