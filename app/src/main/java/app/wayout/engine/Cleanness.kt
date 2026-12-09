package app.wayout.engine

import android.content.Context
import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * IP cleanness, Bettbox's method copied (plan D7): one fetch per exit IP of
 * the Scamalytics page through the active chain, with Bettbox's desktop
 * Chrome user agent, and regex parsing of the raw HTML: the fraud score, the
 * risk level word, and the check tables walked in document order. The page's
 * own level word wins; otherwise Bettbox's buckets apply. Its home broadband
 * rule stands: checks present with zero hits keeps a score of 0; any other 0
 * is rewritten to 1. The card percent is the direct inversion, 100 minus the
 * fraud score. Cache is Bettbox's: per IP, cache-first, failures never
 * cached, 30-day TTL, 1024-entry FIFO.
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

    private var cacheFile: File? = null
    private var cache: LinkedHashMap<String, Result>? = null

    private val fetchCounter = java.util.concurrent.atomic.AtomicLong(0)

    /** Real network fetches performed (cache hits never count). The engine's session summary diffs this across a session. */
    val fetchCount: Long get() = fetchCounter.get()

    /** Cache-first lookup; a fresh fetch happens only on a miss or with force. A failed fetch is never cached. */
    fun resultFor(context: Context, ip: String, socksPort: Int, force: Boolean = false): Result? {
        if (!force) {
            cached(context, ip)?.let {
                LivingLog.log(
                    "CLEAN",
                    "cleanness cache hit",
                    mapOf("ip" to ip, "score" to it.fraudScore.toString(), "level" to it.level.name),
                )
                return it
            }
        }
        val fetched = fetch(ip, socksPort) ?: return null
        store(context, fetched)
        return fetched
    }

    fun cached(context: Context, ip: String): Result? {
        val all = loadCache(context)
        val hit = all[ip] ?: return null
        if (System.currentTimeMillis() - hit.fetchedAtMs > TTL_MS) {
            all.remove(ip)
            saveCache(context)
            return null
        }
        return hit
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
                fetchCounter.incrementAndGet()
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
            when (section) {
                "datacenter" -> checks.add(Check(name, "datacenter", hit))
                "external blacklists" -> checks.add(Check(name, "blacklist", hit))
                "proxies" -> checks.add(Check(name, "proxy", hit))
                "residential proxy" -> if (name == "Residential Proxy") checks.add(Check(name, "datacenter", hit))
                else -> {
                    if (!info.containsKey(name) && !value.equals("n/a", ignoreCase = true)) info[name] = value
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
            countryCode = info["Country Code"]?.uppercase(),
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
        return text.replace(Regex("\\s+"), " ").trim()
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
        val map = LinkedHashMap<String, Result>()
        if (file.exists()) {
            runCatching {
                val root = JSONObject(file.readText())
                val keys = root.keys()
                while (keys.hasNext()) {
                    val ip = keys.next()
                    val entry = root.getJSONObject(ip)
                    val checks = ArrayList<Check>()
                    val checkArray = entry.optJSONArray("checks")
                    if (checkArray != null) {
                        for (i in 0 until checkArray.length()) {
                            val c = checkArray.getJSONObject(i)
                            checks.add(
                                Check(
                                    name = c.getString("n"),
                                    group = c.getString("g"),
                                    hit = when (c.optInt("h", -1)) {
                                        1 -> true
                                        0 -> false
                                        else -> null
                                    },
                                ),
                            )
                        }
                    }
                    map[ip] = Result(
                        ip = ip,
                        fraudScore = entry.getInt("score"),
                        level = Level.valueOf(entry.getString("level")),
                        countryCode = entry.optString("country").ifEmpty { null },
                        homeBroadband = entry.optBoolean("home"),
                        checks = checks,
                        fetchedAtMs = entry.getLong("at"),
                        hostname = entry.optString("hostname").ifEmpty { null },
                        asn = entry.optString("asn").ifEmpty { null },
                        isp = entry.optString("isp").ifEmpty { null },
                        organization = entry.optString("org").ifEmpty { null },
                        countryName = entry.optString("countryName").ifEmpty { null },
                        region = entry.optString("region").ifEmpty { null },
                        city = entry.optString("city").ifEmpty { null },
                    )
                }
            }
        }
        cache = map
        return map
    }

    private fun store(context: Context, result: Result) {
        val all = loadCache(context)
        all.remove(result.ip)
        all[result.ip] = result
        while (all.size > MAX_ENTRIES) {
            val eldest = all.keys.firstOrNull() ?: break
            all.remove(eldest)
        }
        saveCache(context)
    }

    private fun saveCache(context: Context) {
        val all = cache ?: return
        val file = cacheFile ?: File(context.filesDir, "clean_cache.json").also { cacheFile = it }
        runCatching {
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
                for (check in result.checks) {
                    val c = JSONObject()
                    c.put("n", check.name)
                    c.put("g", check.group)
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
            file.writeText(root.toString())
        }
    }
}
