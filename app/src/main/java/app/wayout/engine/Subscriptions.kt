// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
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
import java.net.InetAddress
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
 * - Body reading rides ProxyLink.parseAll, the pool's own road:
 *   plain lines, a whole wrapped base64 body, and plain lines
 *   beside one base64 blob line all parse the same way here as
 *   in the Collector list. The PattNG Utils.decode copy below
 *   serves only the Profile-Title header, never the body.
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
 *   auth same-origin only, 15 s timeout) over a hand socket
 *   direct and over a SOCKS5 socket through the tunnel, the SOCKS
 *   greeting, domain target, TLS SNI and hostname verification and
 *   the header and body caps copied from SocksHttp. Headers are
 *   kept because the subscription name rides in them.
 * - An HTTP subscription link the user adds by URL rides the
 *   direct road while the engine is off (user order) and a tunnel
 *   road while connected; it never goes direct beside a live
 *   engine. Redirects into private addresses and, on the direct
 *   road, hostnames resolving into private addresses are refused
 *   under the hood, and the engine phase is re-asked before every
 *   direct hop so a connect starting mid-fetch stops the fetch
 *   instead of leaking beside it.
 * - The User-Agent is v2rayNG/WayOut: panels serve share-link
 *   bodies to the v2rayNG agent PattNG sends, and a Clash agent
 *   would be served YAML this parser cannot read.
 *
 * Nothing here logs a raw config, a subscription URL path or query,
 * or a credential. Logs carry host, road, status and counts only.
 * That rule binds callers too: Stored, ParsedUrl, Fetched and
 * RawResponse carry urls, user info, bodies and raw configs, and
 * their generated toString would print them, so none of those
 * values may reach a log line whole.
 *
 * Subscriptions are untrusted input end to end. The panel, its
 * redirects, headers, name and body can all lie or change: caps
 * bound every road, names are cleaned before display, a public
 * link may not redirect or resolve into the phone's own network,
 * and every kept config still has to parse here and build in
 * OutboundBuilder before it can serve, chained through Aether
 * like every other exit, never dialed direct. An HTTP link, or
 * the direct add road while the engine is off, exposes the
 * subscription token and the returned configs to the network
 * path in Iran; that is the ordered user road for adding, the
 * tunnel roads always go first, and a refresh never goes
 * direct. A stale cache keeps serving its pool when a refresh
 * fails, so a dead panel never empties a working subscription.
 * [add] blocks on the network for a subscription URL; call it off
 * the main thread. Sections: public add and remove, Engine-facing
 * candidate roads, add roads, refresh, parsing and naming,
 * storage with recovery, then the fetch roads (road choice,
 * redirects, private-host refusal, direct and SOCKS sockets,
 * body framing).
 */
object Subscriptions {

    enum class Kind { SINGLE, SUB }

    data class Entry(
        val id: String,
        val kind: Kind,
        val name: String,
        val detail: String,
        val count: Int,
        // PattNG SubscriptionItem seats: a URL subscription keeps
        // its link, its auto-update switch and its interval; a
        // pasted list and a single config have no link to update.
        val hasUrl: Boolean = false,
        val autoUpdate: Boolean = false,
        val updateIntervalMinutes: Long = DEFAULT_UPDATE_INTERVAL_MINUTES,
        val fetchedAt: Long = 0L,
        val refreshing: Boolean = false,
    )

    /**
     * One contained config as a detail row, PattNG's server row
     * in its subscription group (remarks over type and masked
     * endpoint, tap selects exactly that server). [raw] is the
     * identity the exact pick stores; it is never displayed and
     * never logged, and this is a plain class so no generated
     * toString can print it.
     */
    class ConfigEntry(
        val raw: String,
        val name: String,
        val detail: String,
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
        var autoUpdate: Boolean = true,
        var updateIntervalMinutes: Long = DEFAULT_UPDATE_INTERVAL_MINUTES,
    ) {
        /** Parsed single detail, computed once: all() runs on menu open. */
        var detailCache: String? = null
    }

    private const val FILE_NAME = "subscriptions.json"
    private const val MAX_FILE_BYTES = 64L * 1024 * 1024
    // Hard load bound for a grandfathered store: a file past
    // the write cap still loads whole up to here and persists
    // at or below its loaded size. Past the hard bound the
    // load refuses by name instead of holding an unbounded
    // credential file in memory.
    private const val HARD_MAX_FILE_BYTES = 128L * 1024 * 1024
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
    // PattNG SubscriptionItem.updateInterval seat with WayOut's
    // standing 12 hour cadence, the internal list's own age.
    const val DEFAULT_UPDATE_INTERVAL_MINUTES = 720L
    // PattNG AppConfig.SUBSCRIPTION_MIN_INTERVAL_MINUTES, copied.
    private const val MIN_UPDATE_INTERVAL_MINUTES = 15L

    private val lock = Any()
    private var loaded = false
    private var entries: MutableList<Stored> = ArrayList()
    // Every corrupt file still waiting for its backup copy,
    // by name: a set, never one slot, so a second failed
    // backup cannot evict the first file's pending copy.
    private val corruptPendingFiles = LinkedHashSet<String>()
    // Stored files a newer build wrote, by name, still to be
    // preserved aside before an older persist may overwrite
    // or rotate over them.
    private val newerVersionFiles = LinkedHashSet<String>()
    // Neither file could be read: persist refuses until a load
    // succeeds, and the load retries only when the files change.
    private var loadFailed = false
    private var loadFailedSignature: String? = null
    // Size of the file this state loaded from, when past the
    // write cap: persist may hold or shrink it, never grow it.
    private var grandfatherBytes = 0L
    // True only when the main file on disk is known-good, so
    // persist rotates it to .bak; a corrupt main never rotates
    // over the good backup it recovered from.
    private var mainKnownGood = false

    /** Bumped on every stored change; parsed candidate caches key on it. */
    private var version = 0L
    private var manualCache: Pair<Long, List<ProxyCandidate>>? = null
    // Bounded: parsed lists of removed or superseded subscriptions
    // must not pile up for the life of the process.
    private val subCache = LinkedHashMap<String, Pair<Long, List<ProxyCandidate>>>()
    private val controlOrFormat = Regex("[\\p{Cc}\\p{Cf}]")
    private val whitespaceRun = Regex("\\s+")
    private val filenameStar = Regex("""filename\*\s*=\s*[^']*'[^']*'([^;]+)""", RegexOption.IGNORE_CASE)
    private val filenamePlain = Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE)

    /** Every mutation invalidates the parsed caches; drop them instead of retaining removed raws. */
    private fun bumpVersion() {
        version++
        manualCache = null
        subCache.clear()
    }
    private val refreshing = HashSet<String>()
    // One auto-update sweep thread at a time; it lives while a
    // tunnel runs so a session past 12 hours still updates.
    private var autoSweepRunning = false

    // ------------------------------------------------------------ public

    fun all(context: Context): List<Entry> = synchronized(lock) {
        ensureLoaded(context)
        entries.map { it.toEntry().copy(refreshing = it.id in refreshing) }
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
            try {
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
            } catch (e: IllegalArgumentException) {
                // A full store or a bad pasted list must not block
                // the subscription links pasted beside it.
                if (urls.isEmpty()) throw e
                if (firstFailure == null) firstFailure = e.message
            }
        }
        for (url in urls.take(MAX_URLS_PER_ADD)) {
            try {
                messages.add(addSubscriptionUrl(context, url))
            } catch (e: IllegalArgumentException) {
                if (firstFailure == null) firstFailure = e.message
            }
        }
        // The cap notice is not a success: counting it as
        // one returned a success message when every link
        // tried had failed.
        if (messages.isEmpty()) {
            throw IllegalArgumentException(firstFailure ?: "Nothing was added")
        }
        if (urls.size > MAX_URLS_PER_ADD) {
            messages.add("Only the first $MAX_URLS_PER_ADD links were added")
        }
        if (firstFailure != null) messages.add("One link failed: $firstFailure")
        return messages.joinToString("\n")
    }

    fun remove(context: Context, id: String) {
        var removed: Stored? = null
        synchronized(lock) {
            ensureLoaded(context)
            val found = entries.firstOrNull { it.id == id }
            if (found != null) {
                val index = entries.indexOf(found)
                entries.removeAt(index)
                bumpVersion()
                if (persist(context)) {
                    removed = found
                } else {
                    // Persist failure is reported and the entry
                    // stands again: memory and disk never diverge
                    // silently.
                    entries.add(index, found)
                    bumpVersion()
                    LivingLog.log("SUB", "subscription remove not saved, entry kept")
                }
            }
        }
        if (removed == null) {
            LivingLog.log("SUB", "remove asked for unknown subscription id")
            return
        }
        val gone = removed ?: return
        LivingLog.log(
            "SUB", "subscription entry removed",
            mapOf(
                "kind" to gone.kind.name,
                "count" to gone.configs.size.toString(),
            ),
        )
        // Selection pointing at the removed entry clears in Engine;
        // called outside the storage lock so its pool work can read
        // storage back.
        Engine.onSubscriptionRemoved(context, gone.id, gone.raw)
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
            if (version == snapshot.first) {
                subCache[id] = snapshot.first to parsed
                while (subCache.size > 8) subCache.remove(subCache.keys.first())
            }
        }
        return parsed
    }

    /**
     * Every config a subscription or pasted list contains, in
     * stored order, for its openable detail rows. A single
     * config entry and an unknown id hold no detail list.
     * Parsing rides the same cached candidates the pool serves
     * from, so a row shown here is a config the pool can check.
     */
    fun configsOf(context: Context, id: String): List<ConfigEntry> =
        configRowsOf(subCandidates(context, id))

    /** Detail rows from raws, pure for tests: distinct, parseable only, name cleaned, endpoint masked. */
    internal fun configRows(raws: List<String>): List<ConfigEntry> =
        configRowsOf(raws.mapNotNull { ProxyLink.parse(it) })

    private fun configRowsOf(candidates: List<ProxyCandidate>): List<ConfigEntry> {
        val seen = HashSet<String>()
        val rows = ArrayList<ConfigEntry>()
        for (candidate in candidates) {
            if (!seen.add(candidate.raw)) continue
            rows.add(
                ConfigEntry(
                    raw = candidate.raw,
                    name = cleanName(candidate.name) ?: defaultSingleName(candidate),
                    detail = "${candidate.protocol.name} · ${maskedEndpoint(candidate)}",
                ),
            )
        }
        return rows
    }

    internal fun subRawSet(context: Context, id: String): Set<String> = synchronized(lock) {
        ensureLoaded(context)
        entries.firstOrNull { it.id == id && it.kind == Kind.SUB }
            ?.configs?.toHashSet() ?: emptySet()
    }

    /**
     * True when a URL subscription with auto update on is due:
     * PattNG SubscriptionUpdater's lastUpdated plus interval
     * arithmetic, per subscription. Pasted lists never refresh,
     * and a subscription whose auto update is off is never due.
     * [maxAgeMs] caps the interval so the standing 12 hour
     * cadence binds even a longer stored interval.
     */
    internal fun isStale(context: Context, id: String, maxAgeMs: Long): Boolean = synchronized(lock) {
        ensureLoaded(context)
        val entry = entries.firstOrNull {
            it.id == id && it.kind == Kind.SUB && it.url != null && it.autoUpdate
        } ?: return false
        isDue(entry, maxAgeMs, System.currentTimeMillis())
    }

    private fun isDue(entry: Stored, maxAgeMs: Long, now: Long): Boolean =
        isDue(entry.fetchedAt, entry.updateIntervalMinutes, maxAgeMs, now)

    /** PattNG lastUpdated plus interval due arithmetic, pure for tests. */
    internal fun isDue(
        fetchedAt: Long,
        updateIntervalMinutes: Long,
        maxAgeMs: Long,
        now: Long,
    ): Boolean {
        // Clamp before multiplying: a stored interval near
        // Long.MAX_VALUE overflowed the product negative
        // and read as due on every sweep. A non-positive
        // cap from a caller falls back to the standing
        // cadence instead of meaning due always.
        val capMs = if (maxAgeMs > 0L) {
            maxAgeMs
        } else {
            DEFAULT_UPDATE_INTERVAL_MINUTES * 60_000L
        }
        val intervalMinutes = updateIntervalMinutes
            .coerceIn(MIN_UPDATE_INTERVAL_MINUTES, 30L * 24 * 60)
        val intervalMs = minOf(capMs, intervalMinutes * 60_000L)
        return fetchedAt <= 0L || fetchedAt > now ||
            now - fetchedAt >= intervalMs
    }

    /** Ids of every URL subscription due for auto update now, PattNG sync's filter. */
    internal fun dueAutoUpdateIds(context: Context, maxAgeMs: Long): List<String> =
        synchronized(lock) {
            ensureLoaded(context)
            val now = System.currentTimeMillis()
            entries.filter {
                it.kind == Kind.SUB && it.url != null && it.autoUpdate &&
                    isDue(it, maxAgeMs, now)
            }.map { it.id }
        }

    /**
     * PattNG SubEdit auto-update switch, stored on the entry as
     * stored now so a refresh landing meanwhile keeps its cache
     * and stamp. False when the entry is gone or not a URL
     * subscription, or the write failed and the old value stands.
     */
    fun setAutoUpdate(context: Context, id: String, enabled: Boolean): Boolean =
        synchronized(lock) {
            ensureLoaded(context)
            val entry = entries.firstOrNull {
                it.id == id && it.kind == Kind.SUB && it.url != null
            } ?: return false
            if (entry.autoUpdate == enabled) return true
            val old = entry.autoUpdate
            entry.autoUpdate = enabled
            bumpVersion()
            if (!persist(context)) {
                entry.autoUpdate = old
                bumpVersion()
                LivingLog.log("SUB", "auto update switch not saved, old value kept")
                return false
            }
            LivingLog.log(
                "SUB", "subscription auto update switched",
                mapOf("on" to enabled.toString()),
            )
            true
        }

    /**
     * PattNG per-row refresh button: update this subscription
     * now, whatever its auto-update switch and age say. The
     * tunnel roads go first; direct is allowed only as the
     * explicit user road while no tunnel runs, the same road
     * re-pasting the link takes. Blocks on the network; call
     * off the main thread. Returns the user message.
     */
    fun refreshManual(context: Context, id: String): String {
        val entry = synchronized(lock) {
            ensureLoaded(context)
            entries.firstOrNull { it.id == id && it.kind == Kind.SUB && it.url != null }
                ?.let { it.name to it.configs.size }
        } ?: throw IllegalArgumentException("That subscription has no link to update")
        val alreadyRunning = synchronized(lock) { id in refreshing }
        val refreshed = !alreadyRunning && runCatching {
            refreshNow(context, id, allowDirect = true)
        }.getOrDefault(false)
        val after = synchronized(lock) {
            entries.firstOrNull { it.id == id }?.let { it.name to it.configs.size }
        }
        return when {
            after == null -> "Subscription removed while updating"
            // A refresh already standing is not a failure
            // and not this call's success either.
            alreadyRunning ->
                "Subscription update already running: ${after.first} (${after.second} configs)"
            refreshed -> "Subscription updated: ${after.first} (${after.second} configs)"
            else -> "Update failed, cache kept: ${entry.first} (${entry.second} configs)"
        }
    }

    /**
     * Auto update every due URL subscription, PattNG
     * SubscriptionUpdater.sync plus its worker, adapted: no
     * WorkManager and never direct beside Iran filtering, so
     * the sweep rides the tunnel roads after connect and on
     * selection, staggered so panels are not hit at once and
     * live traffic keeps the road. Cached configs serve
     * meanwhile; a failure keeps the old cache and stays due.
     */
    internal fun refreshDueAsync(context: Context, maxAgeMs: Long) {
        val due = dueAutoUpdateIds(context, maxAgeMs)
        if (!AetherSupervisor.isRunning() && !CoreManager.isServingRunning()) {
            if (due.isEmpty()) return
            LivingLog.log(
                "SUB", "subscription auto update deferred, no tunnel running",
                mapOf("due" to due.size.toString()),
            )
            return
        }
        synchronized(lock) {
            if (autoSweepRunning) return
            autoSweepRunning = true
        }
        val appContext = context.applicationContext
        val sweep = runCatching {
            thread(name = "wayout-sub-auto-update", isDaemon = true) {
            try {
                while (AetherSupervisor.isRunning() ||
                    CoreManager.isServingRunning()
                ) {
                    val dueNow = dueAutoUpdateIds(appContext, maxAgeMs)
                    for ((index, id) in dueNow.withIndex()) {
                        if (index > 0) Thread.sleep(5_000)
                        // Re-ask due per entry: a manual refresh
                        // or a switch off landing meanwhile is
                        // honored.
                        if (isStale(appContext, id, maxAgeMs)) {
                            refreshNow(appContext, id)
                        }
                    }
                    // Light clock: wake half-hourly while the
                    // tunnel stands, so crossing 12 hours in a
                    // long session updates without a reconnect.
                    Thread.sleep(30L * 60 * 1000)
                }
            } catch (e: InterruptedException) {
                // Process going away; cache stands.
            } finally {
                synchronized(lock) { autoSweepRunning = false }
            }
            }
        }
        if (sweep.isFailure) {
            // A sweep thread that never started must not
            // latch the running flag for the process life.
            synchronized(lock) { autoSweepRunning = false }
            LivingLog.log("SUB", "subscription auto update could not start")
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
            checkRoom(incomingBytes = raw.length.toLong() * 3 + 256)
            val name = cleanName(candidate.name) ?: defaultSingleName(candidate)
            val stored = Stored(
                id = UUID.randomUUID().toString(), kind = Kind.SINGLE, name = name,
                url = null, raw = raw, configs = emptyList(),
                fetchedAt = 0L, addedAt = System.currentTimeMillis(),
            )
            entries.add(stored)
            bumpVersion()
            if (!persist(context)) {
                entries.remove(stored)
                bumpVersion()
                throw IllegalArgumentException("Config could not be saved, storage write failed")
            }
            LivingLog.log(
                "SUB", "single config added",
                mapOf("protocol" to candidate.protocol.name),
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
            checkRoom(raws.size, raws.sumOf { it.length.toLong() } * 3 + 256)
            val stored = Stored(
                id = UUID.randomUUID().toString(), kind = Kind.SUB, name = "Pasted list",
                url = null, raw = null, configs = raws,
                fetchedAt = System.currentTimeMillis(), addedAt = System.currentTimeMillis(),
            )
            entries.add(stored)
            bumpVersion()
            if (!persist(context)) {
                entries.remove(stored)
                bumpVersion()
                throw IllegalArgumentException("List could not be saved, storage write failed")
            }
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
            val alreadyRunning = synchronized(lock) { existingId in refreshing }
            val refreshed = !alreadyRunning && runCatching {
                refreshNow(context, existingId, allowDirect = true)
            }.getOrDefault(false)
            val entry = synchronized(lock) { entries.firstOrNull { it.id == existingId } }
            return if (entry == null) {
                "Subscription removed while updating"
            } else if (alreadyRunning) {
                "Subscription update already running: ${entry.name} (${entry.configs.size} configs)"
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
                mapOf("road" to fetched.road, "bytes" to fetched.body.length.toString()),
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
            checkRoom(raws.size, raws.sumOf { it.length.toLong() } * 3 + url.length * 3L + 256)
            val stored = Stored(
                id = UUID.randomUUID().toString(), kind = Kind.SUB, name = name,
                url = url, raw = null, configs = raws,
                fetchedAt = System.currentTimeMillis(), addedAt = System.currentTimeMillis(),
            )
            entries.add(stored)
            bumpVersion()
            if (!persist(context)) {
                entries.remove(stored)
                bumpVersion()
                throw IllegalArgumentException("Subscription could not be saved, storage write failed")
            }
        }
        LivingLog.log(
            "SUB", "subscription added",
            mapOf(
                "road" to fetched.road, "count" to raws.size.toString(),
            ),
        )
        return "Subscription added: $name (${raws.size} configs)"
    }

    private fun checkRoom(incomingConfigs: Int = 0, incomingBytes: Long = 0) {
        if (entries.size >= MAX_ENTRIES) {
            throw IllegalArgumentException("Too many subscriptions and configs stored")
        }
        val total = entries.sumOf { it.configs.size } + incomingConfigs
        if (total > MAX_TOTAL_CONFIGS) {
            throw IllegalArgumentException("Too many configs stored, remove a subscription first")
        }
        // The byte cap load enforces is enforced here too, with
        // headroom for JSON escaping: a store the write side
        // accepts must always be a store the load side reads
        // back whole, never an oversized file lost at restart.
        var bytes = incomingBytes
        for (entry in entries) {
            bytes += 256 + (entry.name.length + (entry.url?.length ?: 0) +
                (entry.raw?.length ?: 0)) * 3L
            for (config in entry.configs) bytes += config.length * 3L + 4
        }
        if (bytes > MAX_FILE_BYTES) {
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
        // One refresh per subscription at a time, manual and
        // background alike: two overlapping fetches could land
        // out of order and the older body would win.
        synchronized(lock) {
            if (!refreshing.add(id)) {
                LivingLog.log("SUB", "subscription refresh already running, skipped")
                return false
            }
        }
        try {
            return refreshClaimed(context, id, allowDirect)
        } finally {
            synchronized(lock) { refreshing.remove(id) }
        }
    }

    private fun refreshClaimed(context: Context, id: String, allowDirect: Boolean): Boolean {
        val url = synchronized(lock) {
            ensureLoaded(context)
            entries.firstOrNull { it.id == id && it.kind == Kind.SUB }?.url
        } ?: return false
        val fetched = try {
            fetchSubscription(url, allowDirect)
        } catch (e: IllegalArgumentException) {
            LivingLog.log(
                "SUB", "subscription refresh failed, cache kept",
                mapOf("reason" to (e.message ?: "fetch failed")),
            )
            return false
        }
        val raws = parseConfigs(fetched.body)
        if (raws.isEmpty()) {
            LivingLog.log(
                "SUB", "subscription refresh held no supported configs, cache kept",
                mapOf("road" to fetched.road),
            )
            return false
        }
        val headerName = headerSubscriptionName(fetched.headers)
        val updated = synchronized(lock) {
            val entry = entries.firstOrNull { it.id == id && it.kind == Kind.SUB && it.url == url }
                ?: return false
            val others = entries.sumOf { it.configs.size } - entry.configs.size
            // Grandfathered total: a refresh may hold or shrink
            // a store loaded past today's cap, never grow it.
            val totalCap = maxOf(MAX_TOTAL_CONFIGS, others + entry.configs.size)
            if (others + raws.size > totalCap) {
                LivingLog.log(
                    "SUB", "subscription refresh refused, stored config cap reached",
                    mapOf("cap" to MAX_TOTAL_CONFIGS.toString()),
                )
                return false
            }
            var bytes = raws.sumOf { it.length.toLong() } * 3 + 256
            for (other in entries) {
                if (other === entry) continue
                bytes += 256 + (other.name.length + (other.url?.length ?: 0) +
                    (other.raw?.length ?: 0)) * 3L
                for (config in other.configs) bytes += config.length * 3L + 4
            }
            if (bytes > maxOf(MAX_FILE_BYTES, grandfatherBytes)) {
                LivingLog.log("SUB", "subscription refresh refused, stored size cap reached")
                return false
            }
            val oldConfigs = entry.configs
            val oldFetchedAt = entry.fetchedAt
            val oldName = entry.name
            entry.configs = raws
            entry.fetchedAt = System.currentTimeMillis()
            if (headerName != null) entry.name = headerName
            bumpVersion()
            if (!persist(context)) {
                entry.configs = oldConfigs
                entry.fetchedAt = oldFetchedAt
                entry.name = oldName
                bumpVersion()
                LivingLog.log("SUB", "subscription refresh not saved, cache kept")
                return false
            }
            true
        }
        if (!updated) {
            LivingLog.log("SUB", "subscription removed during its refresh, update dropped")
            return false
        }
        LivingLog.log(
            "SUB", "subscription refreshed",
            mapOf(
                "road" to fetched.road,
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
        // ProxyLink.parseAll carries the line discipline: plain
        // lines, a whole wrapped base64 body, and plain lines
        // beside one base64 blob line all read the same way the
        // pool reads a list. A Clash YAML body holds no share
        // links and yields nothing, refused plainly by callers.
        val parsed = ProxyLink.parseAll(body)
        if (parsed.size > MAX_CONFIGS) {
            LivingLog.log("SUB", "subscription configs capped", mapOf("cap" to MAX_CONFIGS.toString()))
        }
        return parsed.take(MAX_CONFIGS).map { it.raw }
    }

    /** PattNG Utils.decode, copied: standard base64, then URL-safe, then padding-trimmed retry. */
    private fun decode(text: String?): String {
        return tryDecodeBase64(text) ?: text?.trimEnd('=')?.let { tryDecodeBase64(it) }.orEmpty()
    }

    private fun tryDecodeBase64(text: String?): String? {
        if (text.isNullOrEmpty()) return null
        val compact = text.filter { !it.isWhitespace() }
        if (compact.isEmpty()) return null
        try {
            return Base64.decode(compact, Base64.NO_WRAP).toString(Charsets.UTF_8)
        } catch (e: Exception) {
            // PattNG logs each failed road; here the raw-lines road
            // already failed, so one quiet line at the caller is
            // enough and the log stays bounded.
        }
        try {
            return Base64.decode(compact, Base64.NO_WRAP or Base64.URL_SAFE).toString(Charsets.UTF_8)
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
        val host = url.host.orEmpty().lowercase(Locale.ROOT)
        if (host.isEmpty() || host.any { it.isWhitespace() || it.code < 32 }) return null
        if (url.port != -1 && url.port !in 1..65535) return null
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
                    // Controls and request-line delimiters encode
                    // too: a pasted or redirected path must never
                    // split the hand-written tunnel request.
                    if (ch.code > 127 || ch.code <= 32 || ch.code == 127 ||
                        ch in "|<>\\^`{\"}"
                    ) {
                        for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                            append('%').append(String.format("%02X", b.toInt() and 0xFF))
                        }
                    } else {
                        append(ch)
                    }
                }
            }
        }
        val hostForUrl = if (host.contains(':')) "[$host]" else host
        val noFragment = buildString {
            append(scheme).append("://")
            url.userInfo?.let { append(it).append('@') }
            append(hostForUrl)
            if (url.port != -1) append(':').append(url.port)
            append(pathQuery)
        }
        return ParsedUrl(
            scheme = scheme, host = host, port = url.port,
            userInfo = url.userInfo, pathQuery = pathQuery,
            noFragment = noFragment,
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
        val star = filenameStar.find(value)?.groupValues?.get(1)?.trim()?.trim('"')
        val plain = filenamePlain.find(value)?.groupValues?.get(1)?.trim()
        val fileName = percentDecode(star ?: plain ?: return null)
            .substringAfterLast('/').substringAfterLast('\\')
        val stem = fileName.substringBeforeLast('.', fileName)
        return cleanName(stem)
    }

    private fun cleanName(raw: String?, capChars: Int = MAX_NAME_CHARS): String? {
        val cleaned = raw?.replace(controlOrFormat, " ")
            ?.replace(whitespaceRun, " ")?.trim().orEmpty()
        return cleaned.take(capChars).trim().ifEmpty { null }
    }

    private fun defaultSingleName(candidate: ProxyCandidate): String =
        // The default name carries the masked endpoint, never
        // the whole server: a nameless config must not print
        // its endpoint in the list the mask exists to guard.
        "${candidate.protocol.name.lowercase(Locale.ROOT)} " +
            maskedEndpoint(candidate)

    /**
     * Endpoint masking for the single detail line, stronger
     * than PattNG's generateDescription shape: only the first
     * label or group stands, the rest is masked whole. The
     * old drop-last-label road printed nearly the whole
     * hostname and three of four IPv4 octets.
     */
    internal fun maskedEndpoint(server: String, port: Int): String {
        val addrPart = when {
            server.isEmpty() -> "***"
            server.contains(":") ->
                server.substringBefore(":").ifEmpty { "***" } + ":***"
            server.contains('.') ->
                server.substringBefore('.').ifEmpty { "***" } + ".***"
            else -> "***"
        }
        return "$addrPart : $port"
    }

    private fun maskedEndpoint(candidate: ProxyCandidate): String =
        maskedEndpoint(candidate.server, candidate.port)

    private fun hostOf(url: String): String? =
        runCatching { URL(url).host }.getOrNull()?.lowercase(Locale.ROOT)?.ifEmpty { null }

    private fun percentDecode(text: String): String =
        runCatching { URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") }.getOrDefault(text)

    private fun Stored.toEntry(): Entry {
        return when (kind) {
            Kind.SINGLE -> {
                val detail = detailCache ?: run {
                    val candidate = raw?.let { ProxyLink.parse(it) }
                    val computed = if (candidate != null) {
                        "${candidate.protocol.name} · ${maskedEndpoint(candidate)}"
                    } else {
                        "Config"
                    }
                    detailCache = computed
                    computed
                }
                Entry(
                    id = id, kind = kind, name = name, detail = detail, count = 1,
                    fetchedAt = fetchedAt,
                )
            }
            Kind.SUB -> Entry(
                id = id, kind = kind, name = name,
                detail = url?.let { hostOf(it) } ?: "Pasted list",
                count = configs.size,
                hasUrl = url != null,
                autoUpdate = url != null && autoUpdate,
                updateIntervalMinutes = updateIntervalMinutes,
                fetchedAt = fetchedAt,
            )
        }
    }

    // ------------------------------------------------------------ storage

    /**
     * Load with recovery: the main file first, the previous-good
     * backup (.bak, rotated at every persist) when the main file
     * is missing, oversized or unparseable whole. A partial main
     * file keeps its valid entries and is backed up before any
     * persist may replace it; every dropped or trimmed item
     * counts as loss, so nothing is silently overwritten.
     */
    private fun fileSignature(file: File, backup: File): String =
        listOf(file, backup).joinToString("|") {
            if (it.isFile) "${it.length()}:${it.lastModified()}" else "missing"
        }

    /** Bounded head read naming a newer-version backup a good main leaves unread. */
    private fun probeBackupVersion(backup: File) {
        if (!backup.isFile) return
        val head = runCatching {
            backup.inputStream().use { input ->
                val buffer = ByteArray(4096)
                val read = input.read(buffer)
                if (read <= 0) "" else String(buffer, 0, read, Charsets.UTF_8)
            }
        }.getOrDefault("")
        if (newerVersionInHead(head)) newerVersionFiles.add(backup.name)
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        val dir = runCatching { context.applicationContext.filesDir }.getOrNull()
        if (dir == null) {
            loadFailed = true
            LivingLog.log("SUB", "subscriptions load failed, files directory unreadable")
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
                pruneCredentialLeftovers(dir)
                loaded = true
                loadFailed = false
                loadFailedSignature = null
                return
            }
            val main = if (file.isFile) parseStoredFile(file) else null
            if (main != null) {
                mainKnownGood = main.second == 0
                grandfatherBytes = file.length()
                entries = main.first
                pruneCredentialLeftovers(dir)
                probeBackupVersion(backup)
                if (main.second > 0) {
                    backupCorrupt(file, "partial, ${main.second} items skipped or trimmed")
                }
            } else {
                if (file.isFile) {
                    backupCorrupt(file, "unparseable")
                }
                val recovered = if (backup.isFile) parseStoredFile(backup) else null
                if (recovered == null) {
                    // Neither file read: the load failed whole.
                    // Loaded never stands, memory stays empty and
                    // persist refuses, so the unreadable files
                    // survive instead of being overwritten by
                    // the first new subscription.
                    loadFailed = true
                    loadFailedSignature = fileSignature(file, backup)
                    LivingLog.log(
                        "SUB", "subscriptions load failed, stored file kept untouched",
                        mapOf(
                            "mainBytes" to if (file.isFile) file.length().toString() else "missing",
                            "backupBytes" to if (backup.isFile) backup.length().toString() else "missing",
                        ),
                    )
                    return
                }
                mainKnownGood = false
                grandfatherBytes = backup.length()
                entries = recovered.first
                pruneCredentialLeftovers(dir)
                if (recovered.second > 0) {
                    backupCorrupt(
                        backup,
                        "partial backup, ${recovered.second} items skipped or trimmed",
                    )
                }
                if (entries.isNotEmpty()) {
                    LivingLog.log(
                        "SUB", "subscriptions recovered from backup",
                        mapOf("entries" to entries.size.toString()),
                    )
                }
            }
            // Loaded stands only now, after a parse or a
            // recovery actually committed.
            loaded = true
            loadFailed = false
            loadFailedSignature = null
            LivingLog.log(
                "SUB", "subscriptions loaded",
                mapOf(
                    "entries" to entries.size.toString(),
                    "singles" to entries.count { it.kind == Kind.SINGLE }.toString(),
                    "subs" to entries.count { it.kind == Kind.SUB }.toString(),
                    "configs" to entries.sumOf { it.configs.size }.toString(),
                ),
            )
        } catch (e: Throwable) {
            // A throw after the commit (the log line) must not
            // un-load a state that already parsed whole.
            if (loaded) return
            loadFailed = true
            loadFailedSignature = runCatching { fileSignature(file, backup) }.getOrNull()
            LivingLog.log(
                "SUB", "subscriptions load failed, stored file kept untouched",
                mapOf("error" to e.javaClass.simpleName),
            )
        }
    }

    /**
     * Pure root-shape verdict, unit-tested: the entries array
     * must stand, and a stored version, when present, must be
     * a number this build reads (1). Absent version is the
     * pre-versioning shape and still reads.
     */
    internal fun rootShapeAccepted(
        entriesArrayPresent: Boolean,
        versionPresent: Boolean,
        version: Any?,
    ): Boolean {
        if (!entriesArrayPresent) return false
        if (!versionPresent) return true
        val number = version as? Number ?: return false
        return number.toDouble() in 0.0..1.0 &&
            number.toDouble() == number.toInt().toDouble()
    }

    /**
     * Pure pending-set verdict, unit-tested: a landed backup
     * copy clears only its own file, a failed one adds its
     * file beside every earlier pending file. One slot here
     * let a second failure silently drop the first file,
     * and persist then overwrote it unbacked.
     */
    internal fun corruptPendingAfter(
        pending: Collection<String>,
        fileName: String,
        copied: Boolean,
    ): Set<String> =
        if (copied) (pending - fileName).toSet() else (pending + fileName).toSet()

    /** Pure newer-version verdict, unit-tested: a numeric version past 1 is a newer build's store. */
    internal fun storedVersionNewer(version: Any?): Boolean =
        (version as? Number)?.toDouble()?.let { it > 1.0 } == true

    /**
     * Pure head probe, unit-tested: our writer puts version
     * first in the root object, so a bounded head read names
     * a newer backup without parsing the whole store on
     * every load. The exact parse verdict covers any file
     * actually read whole; this covers the backup a good
     * main file leaves unread.
     */
    internal fun newerVersionInHead(head: String): Boolean =
        Regex(""""version"\s*:\s*(\d+)""").find(head)
            ?.groupValues?.get(1)?.toLongOrNull()?.let { it > 1L } == true

    /** JSON text or empty: a JSON null, number or boolean is never the word null standing as a value. */
    private fun optText(item: JSONObject?, key: String): String =
        (item?.opt(key) as? String).orEmpty()

    /**
     * Preserve every newer-version stored file aside before
     * persist may overwrite the main or rotate over the
     * backup. False when a copy failed: persist then
     * refuses, and the newer store survives whole for its
     * build instead of being silently downgraded away.
     */
    private fun preserveNewerVersionFiles(dir: File): Boolean {
        for (name in ArrayList(newerVersionFiles)) {
            val source = File(dir, name)
            if (!source.isFile) {
                newerVersionFiles.remove(name)
                continue
            }
            // A newer store past the hard bound would preserve
            // truncated: refuse instead of downgrading it.
            if (source.length() > HARD_MAX_FILE_BYTES) return false
            var preserved = File(dir, "$FILE_NAME.newer")
            var suffix = 1
            while (preserved.exists()) {
                suffix++
                preserved = File(dir, "$FILE_NAME.newer-$suffix")
            }
            if (!StoredFileGuard.copyCapped(source, preserved, HARD_MAX_FILE_BYTES)) {
                LivingLog.log(
                    "SUB",
                    "subscriptions persist refused, newer-version store not preserved",
                    mapOf("file" to name),
                )
                return false
            }
            newerVersionFiles.remove(name)
            LivingLog.log(
                "SUB",
                "subscriptions newer-version store preserved aside",
                mapOf("file" to name, "preserved" to preserved.name),
            )
        }
        return true
    }

    /** Entries plus loss count, or null when the file cannot be read whole. */
    private fun parseStoredFile(file: File): Pair<MutableList<Stored>, Int>? {
        if (!file.isFile) return null
        if (file.length() > HARD_MAX_FILE_BYTES) {
            LivingLog.log(
                "SUB",
                "subscriptions load refused, stored file past hard bound",
                mapOf(
                    "file" to file.name,
                    "bytes" to file.length().toString(),
                    "hardBound" to HARD_MAX_FILE_BYTES.toString(),
                ),
            )
            return null
        }
        return runCatching {
            val root = JSONObject(
                StoredFileGuard.readTextCapped(file, HARD_MAX_FILE_BYTES)
                    ?: return@runCatching null,
            )
            // Root shape is the migration contract: every build
            // that wrote this file wrote a version and an
            // entries array. A root without that array, or a
            // version newer than this build reads, is not an
            // empty store; parsing it as one would mark it
            // known-good and the next persist would overwrite
            // every subscription and rotate the empty file
            // over the good backup. Refuse whole instead, so
            // the caller backs it up and recovers the backup,
            // or keeps both files untouched when neither reads.
            if (storedVersionNewer(root.opt("version"))) {
                newerVersionFiles.add(file.name)
            }
            if (!rootShapeAccepted(
                    root.optJSONArray("entries") != null,
                    root.has("version"),
                    root.opt("version"),
                )
            ) {
                return@runCatching null
            }
            val array = root.optJSONArray("entries") ?: JSONArray()
            val parsed = ArrayList<Stored>()
            val seenIds = HashSet<String>()
            var skipped = 0
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i)
                val id = optText(item, "id")
                val kind = runCatching { Kind.valueOf(optText(item, "kind")) }.getOrNull()
                // Grandfathered caps: entry count, configs per
                // subscription, total configs and name length
                // bind new adds, never trim stored history.
                // Line length stays bound by ProxyLink.parse
                // itself; the file byte cap bounds the read.
                // Id cap: identity is a UUID this app minted;
                // an unbounded stored id is corruption, not
                // history to grandfather into every lookup.
                if (item == null || id.isEmpty() || id.length > 128 ||
                    kind == null || !seenIds.add(id)
                ) {
                    skipped++
                    continue
                }
                // Type corruption counts as loss wherever it
                // stands, even when the entry itself survives:
                // a field of the wrong JSON type silently
                // defaulting hid the damage from the partial
                // backup road.
                fun wrongType(key: String, ok: (Any) -> Boolean) {
                    val value = item.opt(key)
                    if (value != null && value != JSONObject.NULL && !ok(value)) {
                        skipped++
                    }
                }
                wrongType("configs") { it is JSONArray }
                wrongType("raw") { it is String }
                wrongType("url") { it is String }
                wrongType("name") { it is String }
                wrongType("fetchedAt") { it is Number }
                wrongType("addedAt") { it is Number }
                wrongType("autoUpdate") { it is Boolean }
                wrongType("updateIntervalMinutes") { it is Number }
                val configsArray = item.optJSONArray("configs") ?: JSONArray()
                val configs = ArrayList<String>()
                val seenConfigs = HashSet<String>()
                for (j in 0 until configsArray.length()) {
                    val rawElement = configsArray.opt(j)
                    if (rawElement !is String) {
                        // A non-string config element is type
                        // corruption and counts, even though
                        // it reads as empty text.
                        skipped++
                        continue
                    }
                    val storedConfig = rawElement
                    val config = storedConfig.trim()
                    if (config != storedConfig) skipped++
                    if (config.isEmpty() || config.length > MAX_LINE_CHARS ||
                        !seenConfigs.add(config) || ProxyLink.parse(config) == null
                    ) {
                        if (storedConfig.isNotEmpty()) skipped++
                        continue
                    }
                    configs.add(config)
                }
                val rawStored = optText(item, "raw")
                val urlStored = optText(item, "url")
                val raw = rawStored.trim().ifEmpty { null }
                val url = urlStored.trim().ifEmpty { null }
                if (rawStored.trim() != rawStored || urlStored.trim() != urlStored) skipped++
                val valid = when (kind) {
                    Kind.SINGLE -> raw != null && raw.length <= MAX_LINE_CHARS &&
                        ProxyLink.parse(raw) != null
                    Kind.SUB -> configs.isNotEmpty() &&
                        (url == null || parseUrl(url) != null)
                }
                if (!valid) {
                    skipped++
                    continue
                }
                val storedName = optText(item, "name")
                // Name hard cap: grandfathering covers names
                // past the display cap, not an unbounded
                // stored string held and rendered whole.
                val name = cleanName(storedName, capChars = 1024)
                    ?: "Subscription"
                if (name != storedName) skipped++
                val fetchedStored = item.optLong("fetchedAt", 0L)
                val fetchedAt = fetchedStored.coerceIn(0L, System.currentTimeMillis())
                if (fetchedAt != fetchedStored) skipped++
                parsed.add(
                    Stored(
                        id = id, kind = kind, name = name,
                        url = url, raw = if (kind == Kind.SINGLE) raw else null,
                        configs = if (kind == Kind.SUB) configs else emptyList(),
                        fetchedAt = fetchedAt,
                        addedAt = item.optLong("addedAt", 0L),
                        // Entries stored before the PattNG seats
                        // existed migrate to auto update on at
                        // the standing 12 hour cadence.
                        autoUpdate = if (item.has("autoUpdate")) {
                            item.optBoolean("autoUpdate", true)
                        } else {
                            true
                        },
                        updateIntervalMinutes = item
                            .optLong(
                                "updateIntervalMinutes",
                                DEFAULT_UPDATE_INTERVAL_MINUTES,
                            )
                            .coerceIn(
                                MIN_UPDATE_INTERVAL_MINUTES,
                                30L * 24 * 60,
                            ),
                    ),
                )
            }
            parsed to skipped
        }.getOrNull()
    }

    /** SavedExits backupCorrupt, copied: fresh backup name, never overwriting an earlier backup. */
    private fun backupCorrupt(file: File, reason: String) {
        var backup = File(file.parentFile, "$FILE_NAME.corrupt")
        var suffix = 1
        while (backup.exists()) {
            suffix++
            backup = File(file.parentFile, "$FILE_NAME.corrupt-$suffix")
        }
        // An oversized corrupt file is renamed aside whole,
        // never copied at the load cap: a truncated copy
        // clearing the pending flag let the next persist
        // overwrite the original with only its head kept.
        // Rename preserves every byte at no extra disk cost.
        val copied = if (file.length() > HARD_MAX_FILE_BYTES) {
            runCatching {
                val moved = file.renameTo(backup)
                // Rename keeps the old mtime; without this
                // the prune below could read the preserved
                // file as the oldest backup and delete it.
                if (moved) backup.setLastModified(System.currentTimeMillis())
                moved
            }.getOrDefault(false)
        } else {
            StoredFileGuard.copyCapped(file, backup, HARD_MAX_FILE_BYTES)
        }
        if (copied) {
            StoredFileGuard.pruneCorruptBackups(file.parentFile, FILE_NAME)
        }
        val pending = corruptPendingAfter(
            corruptPendingFiles, file.name, copied,
        )
        corruptPendingFiles.clear()
        corruptPendingFiles.addAll(pending)
        LivingLog.log(
            "SUB", "subscriptions file corrupt, backed up",
            mapOf("reason" to reason, "backup" to if (copied) backup.name else "failed"),
        )
    }

    /**
     * Pure leftover verdict, unit-tested: names past the
     * newest [keep], oldest first, for credential-bearing
     * preserved files that must not accumulate unbounded.
     */
    internal fun leftoverNamesToPrune(
        namesWithModified: List<Pair<String, Long>>,
        keep: Int,
    ): List<String> = namesWithModified
        .sortedByDescending { it.second }
        .drop(keep.coerceAtLeast(0))
        .map { it.first }

    /**
     * Credential leftovers bound: a crash-left .tmp and
     * preserved newer-version stores hold subscription URLs
     * and whole config links. The tmp of a settled load is
     * deleted, newer stores keep only the newest two.
     * Called only after a load settled, never while both
     * stores are unreadable and a leftover may be the only
     * rescue copy.
     */
    private fun pruneCredentialLeftovers(dir: File) {
        runCatching {
            File(dir, "$FILE_NAME.tmp").delete()
            val newer = dir.listFiles()?.filter {
                it.isFile && it.name.startsWith("$FILE_NAME.newer")
            }.orEmpty()
            val doomed = leftoverNamesToPrune(
                newer.map { it.name to it.lastModified() }, keep = 2,
            ).toSet()
            for (file in newer) {
                if (file.name in doomed && file.delete()) {
                    LivingLog.log(
                        "SUB", "subscriptions newer leftover pruned",
                        mapOf("file" to file.name),
                    )
                }
            }
        }
    }

    /**
     * Atomic replace with previous-good rotation: the old file
     * becomes .bak before the new one lands, so a torn or lost
     * main file recovers instead of losing every subscription.
     * False when nothing was written; callers roll back and
     * report, memory and disk never diverge silently.
     */
    private fun persist(context: Context): Boolean {
        if (!loaded || loadFailed) {
            // A failed load holds no truth to write: refusing
            // keeps the unreadable stored file whole instead
            // of overwriting it with empty or partial memory.
            LivingLog.log("SUB", "subscriptions persist refused, load did not succeed")
            return false
        }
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
                .put("autoUpdate", entry.autoUpdate)
                .put("updateIntervalMinutes", entry.updateIntervalMinutes)
            val configs = JSONArray()
            for (config in entry.configs) configs.put(config)
            item.put("configs", configs)
            array.put(item)
        }
        root.put("entries", array)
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
        // The write cap is the load cap: never write a file
        // the next load would refuse whole. A grandfathered
        // store may persist at or below its loaded size,
        // never grow past it.
        if (textBytes > maxOf(MAX_FILE_BYTES, grandfatherBytes)) {
            LivingLog.log("SUB", "subscriptions persist refused, stored size cap reached")
            return false
        }
        val dir = context.applicationContext.filesDir
        val file = File(dir, FILE_NAME)
        // Every pending corrupt file gets its retry; any
        // one still unbacked refuses the persist whole.
        for (name in ArrayList(corruptPendingFiles)) {
            val pending = File(dir, name)
            if (!pending.isFile) {
                corruptPendingFiles.remove(name)
            } else {
                backupCorrupt(pending, "retry before persist")
            }
        }
        if (corruptPendingFiles.isNotEmpty()) {
            LivingLog.log("SUB", "subscriptions persist refused, corrupt file not yet backed up")
            return false
        }
        if (!preserveNewerVersionFiles(dir)) return false
        val temp = File(dir, "$FILE_NAME.tmp")
        val backup = File(dir, "$FILE_NAME.bak")
        val done = runCatching {
            temp.writeText(text)
            java.io.RandomAccessFile(temp, "rw").use { it.fd.sync() }
            if (file.isFile && mainKnownGood) {
                runCatching { backup.delete() }
                if (!file.renameTo(backup)) {
                    // Rotation failed: keep the old file whole
                    // rather than overwriting it with no backup.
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
            LivingLog.log("SUB", "subscriptions persist failed, previous file kept")
        } else {
            mainKnownGood = true
            grandfatherBytes = textBytes
            // The rename itself must survive a crash, not
            // only the temp file's bytes.
            runCatching {
                java.io.RandomAccessFile(dir, "r").use { it.fd.sync() }
            }
        }
        return done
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
        // A private or local host the user pasted is their
        // own panel: it must never ride the tunnel, where
        // the same address names the exit network's private
        // space instead, an SSRF road into a network the
        // user never named. Private hosts take the direct
        // road only, under its engine-off rule, or refuse.
        val privateHost = parseUrl(url)?.host?.let { isPrivateHost(it) } == true
        if (!privateHost && AetherSupervisor.isRunning()) {
            roads.add("aether" to AetherSupervisor.PORT)
        }
        if (!privateHost && CoreManager.isServingRunning()) {
            roads.add("serving" to CoreManager.SOCKS_PORT)
        }
        if (roads.isEmpty()) {
            val live = Engine.phase != Engine.Phase.OFF && Engine.phase != Engine.Phase.FAILED
            if (!allowDirect || live) {
                throw IllegalArgumentException(
                    if (live) "Tunnel not ready, try again in a moment"
                    else "No tunnel running for the update",
                )
            }
            // HTTP and HTTPS alike: the user added this link by
            // URL and the engine is off, so the direct road is
            // the ordered road. Beside a live engine it never
            // stands; the tunnel roads above own that case.
            roads.add("direct" to null)
        }
        var lastReason = "fetch failed"
        for ((road, socksPort) in roads) {
            try {
                // PattNG's 15 s timeout bounds the whole road,
                // redirects included, not each hop: a redirect
                // chain cannot stretch one fetch to minutes.
                val deadlineMs = System.currentTimeMillis() + FETCH_TIMEOUT_MS
                val fetched = fetchWithRedirects(url, socksPort, road, deadlineMs)
                LivingLog.log(
                    "SUB", "subscription fetched",
                    mapOf(
                        "road" to road,
                        "bytes" to fetched.body.length.toString(),
                    ),
                )
                return fetched
            } catch (e: Exception) {
                lastReason = conciseReason(e)
                LivingLog.log(
                    "SUB", "subscription fetch road failed",
                    mapOf(
                        "road" to road,
                        "reason" to lastReason,
                    ),
                )
            }
        }
        throw IllegalArgumentException("Could not fetch subscription: $lastReason")
    }

    private fun conciseReason(e: Exception): String {
        val message = e.message?.take(120)?.trim().orEmpty()
        // Only reasons this file itself minted, in exact
        // shape, reach the log or the user message. Any
        // other exception text can carry the host, a path
        // segment or a token with no URL marker in it.
        val known = setOf(
            "bad subscription link", "too many redirects",
            "redirect target refused",
            "HTTPS to HTTP redirect refused",
            "redirect to a private address refused",
            "no response", "host did not resolve",
            "host resolves to a private address, refused",
            "engine started, direct fetch stopped",
            "tunnel started, direct fetch stopped",
            "subscription body too large",
            "response body incomplete or exceeds size cap",
            "header line exceeds size cap",
            "SOCKS greeting refused", "SOCKS target out of range",
            "SOCKS bad address type", "stream closed early",
            "empty response", "fetch failed",
        )
        return when {
            message.matches(Regex("HTTP [0-9]{3}")) -> message
            e is java.net.SocketTimeoutException -> "timed out"
            message.contains("deadline", ignoreCase = true) -> "timed out"
            message in known -> message
            message.startsWith("SOCKS connect failed, code ") ->
                "SOCKS connect failed"
            else -> "fetch failed"
        }
    }

    /**
     * PattNG HttpUtil.getUrlContentWithUserAgent shape: manual
     * redirects, HTTPS to HTTP refused, embedded basic auth and
     * headers same-origin only, headers of the answering response
     * captured. The fragment never leaves the phone.
     */
    private fun fetchWithRedirects(
        url: String,
        socksPort: Int?,
        road: String,
        deadlineMs: Long,
    ): Fetched {
        val original = parseUrl(url) ?: throw IOException("bad subscription link")
        var current = original
        var redirects = 0
        while (true) {
            val response = fetchOnce(current, original, socksPort, deadlineMs)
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
                // A public link may not redirect the fetch into
                // the phone's own network, and a private panel
                // may not redirect it to a different private
                // host either: a private target stands only
                // when it is the exact host the user pasted.
                // Named residual on the tunnel roads: the core
                // resolves a public name at the exit, so its
                // answer cannot be screened or pinned here the
                // way the direct road screens it; literal
                // private targets are refused above, a public
                // name answering private at the exit is the
                // residual this road cannot close.
                if (isPrivateHost(next.host) && next.host != original.host) {
                    throw IOException("redirect to a private address refused")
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

    /**
     * Loopback, private, link-local and local-name hosts, every
     * literal form a resolver or the core might reinterpret:
     * inet_aton forms (2130706433, 0x7f000001, 0177.0.0.1,
     * 127.1, 127.0.1), expanded IPv6, hex IPv4-mapped
     * (::ffff:7f00:1), NAT64 (64:ff9b::7f00:1) and 6to4
     * embeddings of a private IPv4. A redirect may not smuggle
     * the fetch into the phone's own network under any spelling.
     */
    private fun isPrivateHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT).removeSuffix(".")
            .removeSurrounding("[", "]")
        // A single-label name is a LAN name by shape: private
        // for redirect purposes, allowed when the user pasted it.
        if (!h.contains('.') && !h.contains(':') && parseInetAton(h) == null) return true
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") ||
            h.endsWith(".internal") || h.endsWith(".home.arpa") ||
            h.endsWith(".lan") || h.endsWith(".intranet") || h.endsWith(".corp")
        ) {
            return true
        }
        if (h.contains(':')) {
            val groups = parseIpv6Groups(h) ?: return true
            return isPrivateIpv6Groups(groups)
        }
        val v4 = parseInetAton(h)
        if (v4 != null) return isPrivateIpv4(v4)
        // A bare numeric or hex label that did not parse as an
        // address is refused as private: some resolver down the
        // road may still read it as one.
        if (h.all { it.isDigit() || it == '.' } ||
            (h.startsWith("0x") && h.drop(2).all { it in "0123456789abcdef" })
        ) {
            return true
        }
        return false
    }

    private fun isPrivateIpv4(v: Long): Boolean {
        val a = (v shr 24) and 0xFF
        val b = (v shr 16) and 0xFF
        return a == 0L || a == 10L || a == 127L || a >= 224L ||
            (a == 172L && b in 16L..31L) || (a == 192L && b == 168L) ||
            (a == 169L && b == 254L) || (a == 100L && b in 64L..127L) ||
            (a == 192L && b == 0L) || (a == 198L && b in 18L..19L) ||
            (a == 198L && b == 51L && ((v shr 8) and 0xFF) == 100L) ||
            (a == 203L && b == 0L && ((v shr 8) and 0xFF) == 113L)
    }

    /** inet_aton grammar: 1 to 4 parts, each decimal, octal or hex, the last part spanning the rest. */
    private fun parseInetAton(host: String): Long? {
        if (host.isEmpty()) return null
        val parts = host.split('.')
        if (parts.size > 4) return null
        val values = LongArray(parts.size)
        for ((i, part) in parts.withIndex()) {
            if (part.isEmpty()) return null
            val value = when {
                part.startsWith("0x") -> part.drop(2).takeIf { it.isNotEmpty() }
                    ?.toLongOrNull(16)
                part.length > 1 && part[0] == '0' -> part.toLongOrNull(8)
                else -> part.takeIf { p -> p.all { it.isDigit() } }?.toLongOrNull()
            } ?: return null
            if (value < 0) return null
            values[i] = value
        }
        // Every part but the last is one byte; the last spans
        // the remaining bytes.
        for (i in 0 until values.size - 1) if (values[i] > 0xFF) return null
        val lastBits = (4 - (values.size - 1)) * 8
        if (values.last() >= (1L shl lastBits)) return null
        var result = values.last()
        for (i in 0 until values.size - 1) {
            result = result or (values[i] shl (24 - i * 8))
        }
        return result
    }

    /** Eight 16-bit groups, :: expansion and an embedded inet_aton tail included. */
    private fun parseIpv6Groups(host: String): IntArray? {
        var text = host
        var tailGroups: IntArray? = null
        if (text.contains('.')) {
            val cut = text.lastIndexOf(':')
            if (cut < 0) return null
            val v4 = parseInetAton(text.substring(cut + 1)) ?: return null
            tailGroups = intArrayOf(
                ((v4 shr 16) and 0xFFFF).toInt(), (v4 and 0xFFFF).toInt(),
            )
            text = text.substring(0, cut)
            if (text.endsWith(":")) text += ":"
        }
        val doubleAt = text.indexOf("::")
        fun side(part: String): IntArray? {
            if (part.isEmpty()) return IntArray(0)
            val pieces = part.split(':')
            val out = IntArray(pieces.size)
            for ((i, piece) in pieces.withIndex()) {
                if (piece.isEmpty() || piece.length > 4) return null
                out[i] = piece.toIntOrNull(16) ?: return null
            }
            return out
        }
        val tail = tailGroups ?: IntArray(0)
        if (doubleAt < 0) {
            val groups = side(text) ?: return null
            if (groups.size + tail.size != 8) return null
            return groups + tail
        }
        if (text.indexOf("::", doubleAt + 2) >= 0) return null
        val left = side(text.substring(0, doubleAt)) ?: return null
        val right = side(text.substring(doubleAt + 2)) ?: return null
        val missing = 8 - left.size - right.size - tail.size
        if (missing < 1) return null
        return left + IntArray(missing) + right + tail
    }

    private fun isPrivateIpv6Groups(g: IntArray): Boolean {
        if (g.all { it == 0 }) return true
        if (g[7] == 1 && g.take(7).all { it == 0 }) return true
        if (g[0] in 0xFE80..0xFEBF || g[0] in 0xFC00..0xFDFF || g[0] in 0xFF00..0xFFFF) {
            return true
        }
        if (g[0] == 0x2001 && g[1] == 0x0DB8) return true
        // IPv4-mapped and IPv4-compatible embeddings.
        if (g.take(5).all { it == 0 } && (g[5] == 0xFFFF || g[5] == 0)) {
            return isPrivateIpv4((g[6].toLong() shl 16) or g[7].toLong())
        }
        // NAT64 well-known and local-use prefixes embed the IPv4.
        if ((g[0] == 0x0064 && g[1] == 0xFF9B && g[2] == 0 && g[3] == 0 &&
                g[4] == 0 && g[5] == 0) ||
            (g[0] == 0x0064 && g[1] == 0xFF9B && g[2] == 0x0001)
        ) {
            return isPrivateIpv4((g[6].toLong() shl 16) or g[7].toLong())
        }
        // 6to4 embeds the IPv4 in groups 1 and 2.
        if (g[0] == 0x2002) {
            return isPrivateIpv4((g[1].toLong() shl 16) or g[2].toLong())
        }
        return false
    }

    private fun fetchOnce(
        url: ParsedUrl,
        original: ParsedUrl,
        socksPort: Int?,
        deadlineMs: Long,
    ): RawResponse {
        if (url.effectivePort !in 1..65535) throw IOException("bad subscription link")
        val sameOrigin = url.scheme == original.scheme && url.host == original.host &&
            url.effectivePort == original.effectivePort
        val auth = if (sameOrigin) basicAuthHeader(url.userInfo ?: original.userInfo) else null
        return if (socksPort == null) {
            fetchDirect(url, auth, deadlineMs)
        } else {
            fetchThroughSocks(
                socksPort, url.scheme == "https", url.host, url.effectivePort,
                url.pathQuery, auth, deadlineMs,
            )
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

    /**
     * PattNG HttpUtil.toIdnUrl, with one named adaptation: the
     * host is replaced in the authority only, never wherever the
     * same text happens to sit in a password or path.
     */
    private fun toIdnUrl(str: String): String {
        return runCatching {
            val url = URL(str)
            val host = url.host
            val asciiHost = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
            if (host == asciiHost) return str
            val authorityStart = str.indexOf("://").let { if (it >= 0) it + 3 else 0 }
            val at = str.indexOf('@', authorityStart)
            val hostStart = if (at >= 0) at + 1 else authorityStart
            if (str.startsWith(host, hostStart)) {
                str.substring(0, hostStart) + asciiHost + str.substring(hostStart + host.length)
            } else {
                str
            }
        }.getOrDefault(str)
    }

    /**
     * Pure SNI verdict, unit-tested: the host as an SNI name,
     * or null when no SNI may be sent. IP literals and every
     * inet_aton spelling (2130706433, 0177.0.0.1) are not DNS
     * names, and an underscore panel host, which URL parsing
     * accepts here, is refused by SNIHostName construction:
     * sending it crashed the fetch instead of fetching
     * without SNI. Hostname verification still names the
     * original host through the endpoint algorithm.
     */
    internal fun sniHostOrNull(host: String): String? {
        val h = host.lowercase(Locale.ROOT).removeSuffix(".")
        if (h.isEmpty() || h.length > 253 || h.contains(':') ||
            h.contains('_') || parseInetAton(h) != null ||
            Cleanness.isValidIpLiteral(h)
        ) {
            return null
        }
        val labels = h.split('.')
        val valid = labels.all { label ->
            label.length in 1..63 &&
                label.first().isLetterOrDigit() &&
                label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
        return if (valid) h else null
    }

    /** The direct road stands only while the engine is off or failed and no tunnel runs. */
    private fun checkDirectRoad() {
        if (Engine.phase != Engine.Phase.OFF && Engine.phase != Engine.Phase.FAILED) {
            throw IOException("engine started, direct fetch stopped")
        }
        if (AetherSupervisor.isRunning() || CoreManager.isServingRunning()) {
            throw IOException("tunnel started, direct fetch stopped")
        }
    }

    /**
     * Direct fetch over a hand socket, not HttpURLConnection, so
     * the address actually dialed is the address that was
     * checked: the host resolves once, every answer is screened
     * for private ranges (DNS rebinding: a public name may not
     * answer with the phone's own network), and the connection
     * pins that answer while TLS SNI and hostname verification
     * still name the original host. A private literal or local
     * name the user pasted themselves stands, as PattNG allows
     * LAN panels; a public name resolving private does not.
     * The engine phase is re-asked before resolving, before
     * connecting, before writing the request and while the body
     * reads, so a connect starting mid-fetch stops this road
     * instead of leaking beside the live engine.
     */
    private fun fetchDirect(url: ParsedUrl, auth: String?, deadlineMs: Long): RawResponse {
        checkDirectRoad()
        val remaining = (deadlineMs - System.currentTimeMillis()).toInt()
        if (remaining <= 0) throw IOException("fetch deadline exceeded")
        val deadline = Deadline(remaining)
        val host = url.host
        val literalPrivate = isPrivateHost(host)
        val addresses: List<InetAddress> = when {
            host.contains(':') -> {
                val groups = parseIpv6Groups(host) ?: throw IOException("bad subscription link")
                val bytes = ByteArray(16)
                for (i in 0 until 8) {
                    bytes[i * 2] = (groups[i] shr 8).toByte()
                    bytes[i * 2 + 1] = groups[i].toByte()
                }
                listOf(InetAddress.getByAddress(bytes))
            }
            parseInetAton(host) != null -> {
                val v = parseInetAton(host)!!
                listOf(
                    InetAddress.getByAddress(
                        byteArrayOf(
                            (v shr 24).toByte(), (v shr 16).toByte(),
                            (v shr 8).toByte(), v.toByte(),
                        ),
                    ),
                )
            }
            else -> {
                val resolved = runCatching { InetAddress.getAllByName(host).toList() }
                    .getOrElse { throw IOException("host did not resolve") }
                if (resolved.isEmpty()) throw IOException("host did not resolve")
                if (!literalPrivate && resolved.any { isPrivateAddress(it) }) {
                    LivingLog.log(
                        "SUB", "direct fetch refused, host resolves to a private address",
                        emptyMap(),
                    )
                    throw IOException("host resolves to a private address, refused")
                }
                resolved
            }
        }
        checkDirectRoad()
        var lastFailure: Exception? = null
        for (address in addresses.take(4)) {
            checkDirectRoad()
            val raw = Socket()
            try {
                val connectMs = deadline.remainingMs()
                if (connectMs <= 0) throw IOException("fetch deadline exceeded")
                raw.connect(InetSocketAddress(address, url.effectivePort), connectMs.toInt())
                val socket = if (url.scheme == "https") {
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(raw, host, url.effectivePort, true) as SSLSocket
                    val params: SSLParameters = ssl.sslParameters
                    sniHostOrNull(host)?.let {
                        params.serverNames = listOf(SNIHostName(it))
                    }
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    ssl.sslParameters = params
                    deadline.arm(ssl)
                    ssl.startHandshake()
                    ssl
                } else {
                    raw
                }
                return fetchOverSocket(
                    socket, url.scheme == "https", host, url.effectivePort,
                    url.pathQuery, auth, deadline, direct = true,
                )
            } catch (e: Exception) {
                runCatching { raw.close() }
                if (e.message?.contains("direct fetch stopped") == true) throw e
                lastFailure = e
            }
        }
        throw lastFailure ?: IOException("fetch failed")
    }

    private fun isPrivateAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress ||
            address.isAnyLocalAddress
        ) {
            return true
        }
        val bytes = address.address
        return if (bytes.size == 4) {
            var v = 0L
            for (b in bytes) v = (v shl 8) or (b.toLong() and 0xFF)
            isPrivateIpv4(v)
        } else if (bytes.size == 16) {
            val groups = IntArray(8) { i ->
                ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
            }
            isPrivateIpv6Groups(groups)
        } else {
            true
        }
    }

    private fun readBodyCapped(
        input: InputStream,
        headers: Map<String, String>,
        deadlineMs: Long = Long.MAX_VALUE,
        direct: Boolean = false,
    ): String {
        val decoded = if (headers["content-encoding"]?.contains("gzip", ignoreCase = true) == true) {
            GZIPInputStream(input)
        } else {
            input
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            if (System.currentTimeMillis() > deadlineMs) throw IOException("fetch deadline exceeded")
            if (direct) checkDirectRoad()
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
        deadlineMs: Long,
    ): RawResponse {
        val remaining = (deadlineMs - System.currentTimeMillis()).toInt()
        if (remaining <= 0) throw IOException("fetch deadline exceeded")
        val deadline = Deadline(remaining)
        val socket = openSocksSocket(socksPort, https, host, port, deadline)
        return fetchOverSocket(socket, https, host, port, path, auth, deadline, direct = false)
    }

    private fun fetchOverSocket(
        socket: Socket,
        https: Boolean,
        host: String,
        port: Int,
        path: String,
        auth: String?,
        deadline: Deadline,
        direct: Boolean,
    ): RawResponse {
        try {
            if (direct) checkDirectRoad()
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
            if (head.first !in 200..299 || head.first == 204 || head.first == 205) {
                return RawResponse(head.first, head.second, "")
            }
            if (direct) checkDirectRoad()
            val bodyBytes = ByteArrayOutputStream()
            val complete = writeBody(
                socket, input, head.second, bodyBytes, deadline,
                direct = direct,
            )
            if (!complete) throw IOException("response body incomplete or exceeds size cap")
            val raw = bodyBytes.toByteArray()
            val body = if (head.second["content-encoding"]?.contains("gzip", ignoreCase = true) == true) {
                readBodyCapped(raw.inputStream(), head.second, direct = direct)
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
            sniHostOrNull(host)?.let {
                params.serverNames = listOf(SNIHostName(it))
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
        // Interim 1xx heads (100 Continue, 103 Early Hints) carry
        // no body and are not the answer: skip to the real head.
        var interim = 0
        while (true) {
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
                val name = line.substring(0, colon).trim()
                    .lowercase(Locale.ROOT)
                val value = line.substring(colon + 1).trim()
                // Duplicate framing or routing headers with
                // different values are a disagreement, never
                // a body or redirect to guess at.
                if (name in setOf(
                        "content-length", "transfer-encoding",
                        "content-encoding", "location",
                    ) && headers[name] != null && headers[name] != value
                ) {
                    return null
                }
                headers[name] = value
            }
        }
        if (status in 100..199) {
            if (status == 101 || ++interim > 4) return null
            continue
        }
        return status to headers
        }
    }

    private fun writeBody(
        socket: Socket,
        input: InputStream,
        headers: Map<String, String>,
        output: OutputStream,
        deadline: Deadline,
        direct: Boolean = false,
    ): Boolean {
        // Transfer codings as a token list: identity alone
        // frames by length or close, chunked must stand
        // last, any other coding is refused whole instead
        // of misread by substring.
        val transferEncoding = headers["transfer-encoding"]
            ?.split(',')?.map {
                it.trim().lowercase(Locale.ROOT).substringBefore(';').trim()
            }?.filter { it.isNotEmpty() }.orEmpty()
        if (transferEncoding.isNotEmpty()) {
            val chunkedLast = transferEncoding.last() == "chunked" &&
                transferEncoding.dropLast(1).all { it == "identity" }
            when {
                chunkedLast ->
                    return writeChunked(
                        socket, input, output, deadline, direct = direct,
                    )
                transferEncoding.all { it == "identity" } -> Unit
                else -> return false
            }
        }
        val length = headers["content-length"]?.toLongOrNull()
        if (length != null) {
            if (length < 0 || length > MAX_BODY_BYTES) return false
            return copyExactly(
                socket, input, output, length, deadline, direct = direct,
            )
        }
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            // Direct road re-asked per chunk: a connect
            // starting mid-body stops the fetch here, not
            // only at the head and after the body.
            if (direct) checkDirectRoad()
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
        direct: Boolean = false,
    ): Boolean {
        var total = 0L
        while (true) {
            if (direct) checkDirectRoad()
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
            if (!copyExactly(
                    socket, input, output, size.toLong(), deadline,
                    direct = direct,
                )
            ) {
                return false
            }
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
        direct: Boolean = false,
    ): Boolean {
        var remaining = count
        val buffer = ByteArray(16 * 1024)
        while (remaining > 0) {
            if (direct) checkDirectRoad()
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
