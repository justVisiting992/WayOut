// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.graphics.Color
import app.wayout.proxy.ProxyLink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * IP cleanness, Bettbox's method copied (plan D7): one fetch per exit IP of
 * the Scamalytics page through the active chain, with Bettbox's desktop
 * Chrome user agent, and regex parsing of the raw HTML: the fraud score, the
 * risk level word, and the check tables walked in document order. The page's
 * own level word wins; otherwise Bettbox's buckets apply. Its home broadband
 * rule stands: a datacenter check present with no check hit at
 * all keeps a score of 0; any other 0 is rewritten to 1. The
 * card percent is the direct inversion, 100 minus the fraud
 * score. Cache is Bettbox's: per IP, cache-first, failures never
 * cached, 30-day TTL, 1024-entry FIFO.
 *
 * Contract and limits: cleanness is a third party opinion about
 * an exit IP, display data only. It never proves the exit works,
 * never gates serving by itself here, and a cached score can
 * outlive the exit that earned it by up to the TTL. The caller
 * owns the road: [resultFor] fetches through the SOCKS port it
 * is handed, so that port must be the serving chain, never a
 * direct socket and never the Aether entry alone, or the page
 * would judge a different egress than the user sees. The HTML
 * is untrusted input: size, check-count and field caps bound it,
 * and only the named info rows are lifted out. Sections: result
 * model and caps, IP-literal gate, cache-first fetch with
 * per-IP coalescing, Bettbox page parser, score colors, then
 * cache load, backup, batched save and serialization.
 */
object Cleanness {
    enum class Level { LOW, MEDIUM, HIGH, VERY_HIGH }

    data class Check(val name: String, val group: String, val hit: Boolean?)

    /**
     * Bettbox's full IpRisk model (dossier section 8): the score pipeline
     * plus the page's own info fields, all from the same single fetch. The
     * info fields are nullable; the UI hides what the page did not carry.
     */
    data class Result(
        val ip: String,
        val fraudScore: Int,
        val level: Level,
        val countryCode: String?,
        val homeBroadband: Boolean,
        val checks: List<Check>,
        val fetchedAtMs: Long,
        val hostname: String? = null,
        val asn: String? = null,
        val isp: String? = null,
        val organization: String? = null,
        val countryName: String? = null,
        val region: String? = null,
        val city: String? = null,
    ) {
        val percent: Int get() = 100 - fraudScore
    }

    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"
    private const val TTL_MS = 30L * 24 * 60 * 60 * 1000
    private const val MAX_ENTRIES = 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    private val commentReg = Regex("""<!--[\s\S]*?-->""")
    private val scoreReg = Regex("""Fraud Score:\s*(\d+)""")
    private val jsonScoreReg = Regex(""""score"\s*:\s*"(\d+)"""")
    private val jsonRiskReg = Regex(""""risk"\s*:\s*"([^"]+)"""")
    private val panelRiskReg = Regex("""class="panel_title[^"]*"[^>]*>([^<]+)<""")
    private val rowReg = Regex("""<th\s+class="title[^"]*"[^>]*>([\s\S]*?)</th>|<th>([\s\S]*?)</th>\s*<td[^>]*>([\s\S]*?)</td>""")
    private val tagReg = Regex("""<[^>]+>""")
    private val whitespaceReg = Regex("\\s+")

    private const val MAX_CACHE_FILE_BYTES = 8L * 1024 * 1024
    private const val MAX_CHECKS = 256
    private const val MAX_FIELD_CHARS = 512
    private const val MAX_HTML_CHARS = 4 * 1024 * 1024

    private var cacheFile: File? = null
    private var cache: LinkedHashMap<String, Result>? = null
    private var corruptPendingBackup = false
    private var mainKnownGood = false
    // Cache saves are batched: the cache is display-only, so a
    // store or an expiry marks it dirty and the file rewrites at
    // most once per interval (or every 16 changes), with no
    // fsync. A process death loses only recent scores, which
    // refetch; the battery cost of a full rewrite per exit goes.
    private var cacheDirty = false
    private var dirtyChanges = 0
    private var lastSaveMs = 0L
    private const val SAVE_INTERVAL_MS = 30_000L
    private const val SAVE_EVERY_CHANGES = 16
    // One fetch per IP at a time: concurrent callers for the same
    // exit coalesce instead of stampeding the scrape road. The
    // lock table is reference-counted and entries leave with
    // their last user, so it cannot grow one entry per exit IP
    // for the life of the process.
    private class FetchLock {
        var users = 0
    }
    private val fetchLocks = HashMap<String, FetchLock>()
    private val fetchLocksGuard = Any()
    // Last failure per IP, bounded: callers that were already
    // waiting when a fetch failed take that failure instead of
    // each retrying the scrape in turn. A caller arriving after
    // the failure may retry at once, force included.
    private val failureStamps = LinkedHashMap<String, Long>()
    // Audit medium: cache map and file are lock-guarded; saves are
    // atomic tmp-plus-rename so a torn JSON can never be read back.
    private val cacheLock = Any()

    /**
     * Strict IP literal check, shared with CoreManager's trace
     * proof: the value must be an IPv4 dotted quad with in-range
     * octets or an IPv6 literal. Anything else, a hostname, a path
     * fragment, a trace field smuggling separators, is refused
     * before it can reach a request path or the cache key space.
     * Named adaptation: Bettbox trusts its caller; WayOut's value
     * comes from a trace body, so it is proven here.
     */
    fun isValidIpLiteral(value: String): Boolean {
        if (value.isEmpty() || value.length > 45) return false
        if (value.contains(':')) {
            if (value.any { it !in "0123456789abcdefABCDEF:." }) return false
            if (value.contains('.')) {
                // An embedded IPv4 tail obeys the same strict
                // quad rule, leading zeros included, so no reader
                // downstream can reinterpret the address.
                val tail = value.substringAfterLast(':')
                val parts = tail.split('.')
                if (parts.size != 4 || parts.any { part ->
                        part.isEmpty() || part.length > 3 || !part.all { it.isDigit() } ||
                            (part.length > 1 && part[0] == '0') || part.toInt() > 255
                    }
                ) {
                    return false
                }
            }
            // Pure shape check, never the resolver:
            // InetAddress.getByName on a string that is not
            // a literal falls through to DNS, so a hostile
            // trace value shaped like "1:2:3" could make the
            // phone resolve a name outside the tunnel just
            // by being validated. ProxyLink's manual IPv6
            // check touches no resolver.
            return ProxyLink.isValidIpv6(value)
        }
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                (part.length == 1 || part[0] != '0') &&
                part.toInt() in 0..255
        }
    }

    /** Cache-first lookup; a fresh fetch happens only on a miss or with force. A failed fetch is never cached. */
    fun resultFor(context: Context, ip: String, socksPort: Int, force: Boolean = false): Result? {
        if (!isValidIpLiteral(ip)) {
            LivingLog.log("CLEAN", "cleanness refused, exit address is not an IP literal")
            return null
        }
        val callStartedAt = System.currentTimeMillis()
        val previous = cached(context, ip)
        if (!force && previous != null) {
            LivingLog.log(
                "CLEAN",
                "cleanness cache hit",
                mapOf("ip" to ip, "score" to previous.fraudScore.toString(), "level" to previous.level.name),
            )
            return previous
        }
        val fetchLock = synchronized(fetchLocksGuard) {
            fetchLocks.getOrPut(ip) { FetchLock() }.also { it.users++ }
        }
        try {
            synchronized(fetchLock) {
                // A caller that waited here while another fetched
                // the same IP takes that fresh result, force
                // included: the stampede collapses to one scrape.
                val fresh = cached(context, ip)
                if (fresh != null && fresh.fetchedAtMs >= callStartedAt) return fresh
                val failedAt = synchronized(fetchLocksGuard) { failureStamps[ip] }
                if (failedAt != null && failedAt >= callStartedAt) {
                    // The fetch this caller waited behind failed:
                    // share the failure, keep any cached score.
                    return previous
                }
                val fetched = fetch(ip, socksPort)
                if (fetched == null) {
                    synchronized(fetchLocksGuard) {
                        failureStamps[ip] = System.currentTimeMillis()
                        while (failureStamps.size > 256) {
                            failureStamps.remove(failureStamps.keys.first())
                        }
                    }
                    // A failed forced refresh keeps the still-fresh
                    // cached score instead of blanking the card.
                    return previous
                }
                synchronized(fetchLocksGuard) { failureStamps.remove(ip) }
                store(context, fetched)
                return fetched
            }
        } finally {
            synchronized(fetchLocksGuard) {
                if (--fetchLock.users <= 0) fetchLocks.remove(ip)
            }
        }
    }

    fun cached(context: Context, ip: String): Result? = synchronized(cacheLock) {
        val all = loadCache(context)
        val hit = all[ip] ?: return null
        val age = System.currentTimeMillis() - hit.fetchedAtMs
        if (age < 0 || age > TTL_MS) {
            all.remove(ip)
            markDirty(context)
            return@synchronized null
        }
        hit
    }

    /**
     * One page fetch, sized for a heavy HTML page through a two-hop
     * chain: an explicit 15 s connect timeout and a 30 s read timeout
     * (the single 10 s timeout this used before starved the page on a
     * slow night; a full session's fetches all died on read timeouts).
     * Exactly one retry on a timeout, connect or read; any other
     * failure, a refusal, or a parse failure is final for this fetch,
     * and a failed fetch is never cached, as before.
     */
    private fun fetch(ip: String, socksPort: Int): Result? {
        val startedAt = System.currentTimeMillis()
        var attempt = 0
        var fetched: SocksHttp.Response? = null
        while (fetched == null) {
            attempt++
            try {
                fetched = SocksHttp.get(
                    socksPort, "scamalytics.com", "/ip/$ip",
                    READ_TIMEOUT_MS, userAgent = BROWSER_UA, connectTimeoutMs = CONNECT_TIMEOUT_MS,
                )
            } catch (e: java.net.SocketTimeoutException) {
                if (attempt < 2) {
                    LivingLog.log(
                        "CLEAN",
                        "cleanness fetch timed out, retrying once",
                        mapOf("ip" to ip, "attempt" to attempt.toString(), "error" to (e.message ?: "timeout")),
                    )
                    continue
                }
                LivingLog.log("CLEAN", "cleanness fetch failed", mapOf("ip" to ip, "error" to (e.message ?: e.javaClass.simpleName)))
                return null
            } catch (e: Exception) {
                LivingLog.log("CLEAN", "cleanness fetch failed", mapOf("ip" to ip, "error" to (e.message ?: e.javaClass.simpleName)))
                return null
            }
        }
        val response = fetched
        if (response.status != 200) {
            LivingLog.log("CLEAN", "cleanness fetch refused", mapOf("ip" to ip, "status" to response.status.toString()))
            return null
        }
        val parsed = parse(ip, response.body)
        if (parsed == null) {
            LivingLog.log("CLEAN", "cleanness parse failed", mapOf("ip" to ip))
        } else {
            LivingLog.log(
                "CLEAN",
                "cleanness fetched",
                mapOf(
                    "ip" to ip,
                    "durationMs" to (System.currentTimeMillis() - startedAt).toString(),
                    "score" to parsed.fraudScore.toString(),
                    "level" to parsed.level.name,
                ),
            )
        }
        return parsed
    }

    /** Bettbox's parser, step for step. Null when the page carries no fraud score. */
    fun parse(ip: String, htmlRaw: String, nowMs: Long = System.currentTimeMillis()): Result? {
        if (htmlRaw.length > MAX_HTML_CHARS) return null
        val html = htmlRaw.replace(commentReg, "")
        val scoreText = scoreReg.find(html)?.groupValues?.get(1) ?: jsonScoreReg.find(html)?.groupValues?.get(1) ?: return null
        var score = scoreText.toIntOrNull()?.coerceIn(0, 100) ?: return null

        val riskWord = jsonRiskReg.find(html)?.groupValues?.get(1) ?: panelRiskReg.find(html)?.groupValues?.get(1)
        val wordLevel = riskWord?.let { levelOfWord(it) }

        val checks = ArrayList<Check>()
        val info = LinkedHashMap<String, String>()
        var section = ""
        for (match in rowReg.findAll(html)) {
            val header = match.groups[1]?.value
            if (header != null) {
                section = cleanText(header).lowercase()
                continue
            }
            val name = cleanText(match.groups[2]?.value ?: continue)
            val value = cleanText(match.groups[3]?.value ?: "")
            if (name.isEmpty()) continue
            val hit: Boolean? = when {
                value.equals("yes", ignoreCase = true) -> true
                value.equals("no", ignoreCase = true) -> false
                else -> null
            }
            if (checks.size >= MAX_CHECKS && section in
                setOf("datacenter", "external blacklists", "proxies", "residential proxy")
            ) {
                continue
            }
            when (section) {
                "datacenter" -> checks.add(Check(name, "datacenter", hit))
                "external blacklists" -> checks.add(Check(name, "blacklist", hit))
                "proxies" -> checks.add(Check(name, "proxy", hit))
                "residential proxy" -> if (name == "Residential Proxy") checks.add(Check(name, "datacenter", hit))
                else -> {
                    if (info.size < 64 && !info.containsKey(name) &&
                        !value.equals("n/a", ignoreCase = true)
                    ) {
                        info[name] = value
                    }
                }
            }
        }
        // Bettbox's fix-up: a Server hit implies the Datacenter check.
        if (checks.any { it.group == "proxy" && it.name == "Server" && it.hit == true }) {
            val idx = checks.indexOfFirst { it.group == "datacenter" && it.name == "Datacenter" && it.hit == null }
            if (idx >= 0) checks[idx] = checks[idx].copy(hit = true)
        }
        val homeBroadband = checks.isNotEmpty() &&
            checks.any { it.group == "datacenter" } &&
            checks.none { it.hit == true }
        if (!homeBroadband && score == 0) score = 1
        val level = wordLevel ?: when {
            score >= 90 -> Level.VERY_HIGH
            score >= 60 -> Level.HIGH
            score >= 30 -> Level.MEDIUM
            else -> Level.LOW
        }
        // Bettbox's info fields, pulled from the info map by exact row
        // name (dossier section 1.6). The ASN is prefixed with AS when the
        // page did not already carry it.
        val asnRaw = info["ASN"]?.takeIf { it.isNotEmpty() }
        return Result(
            ip = ip,
            fraudScore = score,
            level = level,
            countryCode = info["Country Code"]?.uppercase()
                ?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } },
            homeBroadband = homeBroadband,
            checks = checks,
            fetchedAtMs = nowMs,
            hostname = info["Hostname"]?.takeIf { it.isNotEmpty() },
            asn = asnRaw?.let { if (it.startsWith("AS", ignoreCase = true)) it else "AS$it" },
            isp = info["ISP Name"]?.takeIf { it.isNotEmpty() },
            organization = info["Organization Name"]?.takeIf { it.isNotEmpty() },
            countryName = info["Country Name"]?.takeIf { it.isNotEmpty() },
            region = info["State / Province"]?.takeIf { it.isNotEmpty() },
            city = info["City"]?.takeIf { it.isNotEmpty() },
        )
    }

    private fun levelOfWord(word: String): Level? {
        val w = word.lowercase()
        return when {
            w.contains("very high") -> Level.VERY_HIGH
            w.contains("high") -> Level.HIGH
            w.contains("medium") -> Level.MEDIUM
            w.contains("low") -> Level.LOW
            else -> null
        }
    }

    private fun cleanText(raw: String): String {
        var text = raw.replace(tagReg, " ")
        text = text
            .replace("&amp;", "&")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&rsquo;", "'")
        return text.replace(whitespaceReg, " ").trim().take(MAX_FIELD_CHARS)
    }

    /** The three stops of Bettbox's score gradient: Flutter's Material green, its pinned amber, Material red. */
    fun gradientColors(): IntArray = intArrayOf(
        Color.rgb(0x4C, 0xAF, 0x50),
        Color.rgb(0xC5, 0x7F, 0x0A),
        Color.rgb(0xF4, 0x43, 0x36),
    )

    /** Bettbox's score color: a continuous gradient, green to amber over 0-50, amber to red over 50-100. */
    fun scoreColor(fraudScore: Int): Int {
        val stops = gradientColors()
        val green = stops[0]
        val amber = stops[1]
        val red = stops[2]
        val score = fraudScore.coerceIn(0, 100)
        return if (score <= 50) {
            lerpColor(green, amber, score / 50f)
        } else {
            lerpColor(amber, red, (score - 50) / 50f)
        }
    }

    private fun lerpColor(from: Int, to: Int, fraction: Float): Int = Color.rgb(
        (Color.red(from) + (Color.red(to) - Color.red(from)) * fraction).toInt(),
        (Color.green(from) + (Color.green(to) - Color.green(from)) * fraction).toInt(),
        (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * fraction).toInt(),
    )

    private fun loadCache(context: Context): LinkedHashMap<String, Result> {
        cache?.let { return it }
        val file = File(context.filesDir, "clean_cache.json")
        cacheFile = file
        val backup = File(context.filesDir, "clean_cache.json.bak")
        var map = if (file.exists()) parseCacheFile(file) else null
        if (map != null) mainKnownGood = true
        if (map == null && file.exists()) {
            backupCorruptCache(
                file,
                if (file.length() > MAX_CACHE_FILE_BYTES) "oversized" else "unparseable",
            )
        }
        if (map == null && backup.exists()) {
            map = parseCacheFile(backup)
            if (map != null) {
                LivingLog.log(
                    "CLEAN", "cleanness cache recovered from backup",
                    mapOf("entries" to map.size.toString()),
                )
            }
        }
        val loaded = map ?: LinkedHashMap()
        cache = loaded
        return loaded
    }

    /** Parsed cache, or null when the file cannot be read whole. Partial loss is backed up by the caller road. */
    private fun parseCacheFile(file: File): LinkedHashMap<String, Result>? {
        if (file.length() > MAX_CACHE_FILE_BYTES) return null
        val root = runCatching {
            JSONObject(
                StoredFileGuard.readTextCapped(file, MAX_CACHE_FILE_BYTES)
                    ?: return@runCatching null,
            )
        }.getOrNull() ?: return null
        val map = LinkedHashMap<String, Result>()
        // Per-entry parse: one torn entry skips itself, it does
        // not discard every other cached score.
        var skipped = 0
        val keys = root.keys()
        while (keys.hasNext()) {
            val ip = keys.next()
            val entry = root.optJSONObject(ip)
            val parsed = entry?.let { e ->
                runCatching {
                    val checks = ArrayList<Check>()
                    val checkArray = e.optJSONArray("checks")
                    if (checkArray != null) {
                        if (checkArray.length() > MAX_CHECKS) skipped++
                        for (i in 0 until minOf(checkArray.length(), MAX_CHECKS)) {
                            val c = checkArray.optJSONObject(i)
                            if (c == null) {
                                skipped++
                                continue
                            }
                            val name = c.optString("n")
                            val group = c.optString("g")
                            if (name.length > MAX_FIELD_CHARS || group.length > 64) skipped++
                            checks.add(
                                Check(
                                    name = name.take(MAX_FIELD_CHARS),
                                    group = group.take(64),
                                    hit = when (c.optInt("h", -1)) {
                                        1 -> true
                                        0 -> false
                                        else -> null
                                    },
                                ),
                            )
                        }
                    }
                    val fetchedAt = e.getLong("at")
                    val age = System.currentTimeMillis() - fetchedAt
                    if (age < 0 || age > TTL_MS) {
                        // Expired or future-stamped entries prune
                        // at load, not only when their IP is asked
                        // for again. Expiry is not corruption.
                        null
                    } else {
                        Result(
                            ip = ip,
                            fraudScore = e.getInt("score").coerceIn(0, 100),
                            level = Level.valueOf(e.getString("level")),
                            countryCode = e.optString("country").uppercase()
                                .takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } },
                            homeBroadband = e.optBoolean("home"),
                            checks = checks,
                            fetchedAtMs = fetchedAt,
                            hostname = e.optString("hostname").take(MAX_FIELD_CHARS).ifEmpty { null },
                            asn = e.optString("asn").take(MAX_FIELD_CHARS).ifEmpty { null },
                            isp = e.optString("isp").take(MAX_FIELD_CHARS).ifEmpty { null },
                            organization = e.optString("org").take(MAX_FIELD_CHARS).ifEmpty { null },
                            countryName = e.optString("countryName").take(MAX_FIELD_CHARS).ifEmpty { null },
                            region = e.optString("region").take(MAX_FIELD_CHARS).ifEmpty { null },
                            city = e.optString("city").take(MAX_FIELD_CHARS).ifEmpty { null },
                        )
                    }
                }.getOrNull()
            }
            if (parsed == null || !isValidIpLiteral(ip)) {
                // An expired entry parses to null by design; only
                // count it as loss when it was meant to be fresh.
                val at = entry?.optLong("at", 0L) ?: 0L
                val age = System.currentTimeMillis() - at
                if (entry == null || !isValidIpLiteral(ip) || age in 0..TTL_MS) skipped++
            } else if (map.size < MAX_ENTRIES) {
                map[ip] = parsed
            } else {
                skipped++
            }
        }
        if (skipped > 0) {
            LivingLog.log(
                "CLEAN", "cleanness cache entries skipped",
                mapOf("skipped" to skipped.toString()),
            )
            if (file.name == "clean_cache.json") {
                backupCorruptCache(file, "partial, $skipped items skipped or trimmed")
            }
        }
        return map
    }

    /** SavedExits backup discipline: a fresh name, never overwriting, and persist waits for the copy. */
    private fun backupCorruptCache(file: File, reason: String) {
        var backup = File(file.parentFile, "clean_cache.json.corrupt")
        var suffix = 1
        while (backup.exists()) {
            suffix++
            backup = File(file.parentFile, "clean_cache.json.corrupt-$suffix")
        }
        val copied = StoredFileGuard.copyCapped(
            file, backup, MAX_CACHE_FILE_BYTES,
        )
        if (copied) {
            StoredFileGuard.pruneCorruptBackups(
                file.parentFile, "clean_cache.json",
            )
        }
        corruptPendingBackup = !copied
        LivingLog.log(
            "CLEAN", "cleanness cache corrupt, backed up",
            mapOf("reason" to reason, "backup" to if (copied) backup.name else "failed"),
        )
    }

    private fun store(context: Context, result: Result) = synchronized(cacheLock) {
        val all = loadCache(context)
        all.remove(result.ip)
        all[result.ip] = result
        while (all.size > MAX_ENTRIES) {
            val eldest = all.keys.firstOrNull() ?: break
            all.remove(eldest)
        }
        markDirty(context)
    }

    /** Caller holds cacheLock. Flushes when the batch is due. */
    private fun markDirty(context: Context) {
        cacheDirty = true
        dirtyChanges++
        val now = System.currentTimeMillis()
        if (dirtyChanges >= SAVE_EVERY_CHANGES || now - lastSaveMs >= SAVE_INTERVAL_MS) {
            saveCache(context)
        }
    }

    private fun saveCache(context: Context) {
        // Caller holds cacheLock.
        val all = cache ?: return
        if (!cacheDirty) return
        val file = cacheFile ?: File(context.filesDir, "clean_cache.json").also { cacheFile = it }
        if (corruptPendingBackup && file.isFile) {
            backupCorruptCache(file, "retry before persist")
            if (corruptPendingBackup) {
                LivingLog.log("CLEAN", "cleanness cache save refused, corrupt file not yet backed up")
                return
            }
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        val backup = File(file.parentFile, file.name + ".bak")
        runCatching {
            // Serialize, then prune eldest entries until the file
            // fits the same cap load enforces: the write side
            // never produces a cache the load side refuses whole.
            // Approximate size first, so pruning is one pass
            // instead of a full serialize per dropped entry.
            fun approxBytes(result: Result): Long {
                var bytes = 256L
                for (field in listOf(
                    result.hostname, result.asn, result.isp, result.organization,
                    result.countryName, result.region, result.city,
                )) {
                    bytes += (field?.length ?: 0) * 3L
                }
                for (check in result.checks) {
                    bytes += (check.name.length + check.group.length) * 3L + 24
                }
                return bytes
            }
            var approx = all.values.sumOf { approxBytes(it) }
            while (approx > MAX_CACHE_FILE_BYTES && all.size > 1) {
                val eldest = all.keys.firstOrNull() ?: break
                approx -= approxBytes(all.remove(eldest) ?: break)
            }
            var text = serializeCache(all)
            while (utf8Length(text) > MAX_CACHE_FILE_BYTES && all.size > 1) {
                val eldest = all.keys.firstOrNull() ?: break
                all.remove(eldest)
                text = serializeCache(all)
            }
            if (utf8Length(text) > MAX_CACHE_FILE_BYTES) {
                LivingLog.log("CLEAN", "cleanness cache save refused, size cap reached")
                return
            }
            tmp.writeText(text)
            // No fsync: display-only cache, rename atomicity is
            // enough and the sync cost per rewrite is not.
            if (file.isFile && mainKnownGood) {
                runCatching { backup.delete() }
                if (!file.renameTo(backup)) {
                    tmp.delete()
                    LivingLog.log("CLEAN", "cleanness cache save failed, previous cache kept")
                    return
                }
            }
            if (!tmp.renameTo(file)) {
                if (backup.isFile && !file.isFile) backup.renameTo(file)
                tmp.delete()
                LivingLog.log("CLEAN", "cleanness cache save failed, previous cache kept")
                return
            }
            cacheDirty = false
            mainKnownGood = true
            dirtyChanges = 0
            lastSaveMs = System.currentTimeMillis()
        }.onFailure {
            runCatching { tmp.delete() }
            LivingLog.log("CLEAN", "cleanness cache save failed, previous cache kept")
        }
    }

    private fun utf8Length(text: String): Long {
        var bytes = 0L
        for (ch in text) {
            bytes += when {
                ch.code < 0x80 -> 1
                ch.code < 0x800 -> 2
                ch.isSurrogate() -> 2
                else -> 3
            }
        }
        return bytes
    }

    private fun serializeCache(all: Map<String, Result>): String {
        val root = JSONObject()
        for ((ip, result) in all) {
            val entry = JSONObject()
            entry.put("score", result.fraudScore)
            entry.put("level", result.level.name)
            entry.put("country", result.countryCode ?: "")
            entry.put("home", result.homeBroadband)
            entry.put("at", result.fetchedAtMs)
            entry.put("hostname", result.hostname ?: "")
            entry.put("asn", result.asn ?: "")
            entry.put("isp", result.isp ?: "")
            entry.put("org", result.organization ?: "")
            entry.put("countryName", result.countryName ?: "")
            entry.put("region", result.region ?: "")
            entry.put("city", result.city ?: "")
            val checkArray = JSONArray()
            for (check in result.checks.take(MAX_CHECKS)) {
                val c = JSONObject()
                c.put("n", check.name.take(MAX_FIELD_CHARS))
                c.put("g", check.group.take(64))
                c.put("h", when (check.hit) {
                    true -> 1
                    false -> 0
                    null -> -1
                })
                checkArray.put(c)
            }
            entry.put("checks", checkArray)
            root.put(ip, entry)
        }
        return root.toString()
    }
}
