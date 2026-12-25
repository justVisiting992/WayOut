// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * The maintained encrypted-DNS bypass list and the blocked
 * attempt counters (research verdict 2026-12-25, after the
 * leak test kept showing Google and Cloudflare beside the
 * selected resolver).
 *
 * Founded shape, read exact: HaGeZi's Encrypted DNS Bypass
 * list (github.com/hagezi/dns-blocklists, GPL-3.0) is the
 * maintained list the bypass literature points at, and its
 * own header carries the recipe WayOut already stands:
 * redirect standard DNS to an internal server, block all
 * DoT and DoQ on 853 outbound. The domain half rides as
 * wildcard/onlydomains (3,582 entries, 64,495 bytes at the
 * bundled snapshot) and the address half as ips/doh.txt
 * (1,444 IPv4 entries, 20,107 bytes; HaGeZi publishes no
 * IPv6 address list, so the hand seed in DnsConfig keeps
 * the known IPv6 anycast addresses). Both files ride
 * verbatim in assets with their header, version and date,
 * and the GPL-3.0 text in licenses/. GPL-3.0 data inside
 * an AGPL-3.0 app is the combination both licenses name.
 *
 * Update shape: the bundled snapshot is the floor, and
 * a downloaded pair older than the bundle never stands
 * over it after an app update. A refreshed pair lands in
 * filesDir/encrypted-dns/ only whole, only from the
 * pinned raw.githubusercontent.com paths through the
 * Aether entry SOCKS, the geo download road: never
 * direct, and never through the serving SOCKS, where a
 * manual bypass entry naming the host would carry the
 * refresh direct and a preset rule could refuse it.
 * Engine starts the refresh once per session on the
 * proven road, staggered. Both halves must parse inside
 * sane bounds, the header entry count must match the
 * distinct domain count, and the header version,
 * compared numerically, must be newer than the standing
 * one. The pair lands with a manifest naming version,
 * counts and hashes, fsynced, manifest renamed last as
 * the commit marker: a crash mid-apply leaves a pair
 * whose manifest does not match, and load ignores it
 * whole for the bundle. It applies at the next serving
 * rebuild, exactly like geo. A failed or stale refresh
 * keeps the standing list; nothing here can empty the
 * block. Refresh is due when the standing list is the
 * bundled snapshot, a week old, or stamped in the
 * future, which no honest clock produces.
 *
 * Counters: the Connections tap sees every internal
 * destination before Xray's block rule answers it, so it
 * counts attempts here by shape only: port 853 any
 * destination, and a listed domain or address on any
 * port but 53, which the hijack answers instead.
 * No destination, domain or app is stored or logged; the
 * counts clear with the session and the first attempt of
 * each kind leaves one lean log line so an exported log
 * can name the bypass instead of guessing at it.
 *
 * Named limits: an unknown or custom DoH endpoint on 443
 * with an unlisted address and hidden SNI still bypasses,
 * and app-embedded DoH on shared infrastructure (Meta)
 * cannot be blocked without breaking the app. The list
 * narrows that gap to the unlisted; it does not close it.
 */
object EncryptedDns {

    /** One parsed list pair. Domains are bare, no prefix. */
    data class Lists(
        val version: String,
        val domains: List<String>,
        val ips: List<String>,
    )

    enum class Attempt { NONE, DOT_853, DOH_LISTED }

    private const val DOMAINS_ASSET = "encrypted-dns-domains.txt"
    private const val IPS_ASSET = "encrypted-dns-ips.txt"
    private const val REFRESH_DIR = "encrypted-dns"
    private const val MANIFEST = "manifest.txt"
    private const val HOST = "raw.githubusercontent.com"
    private const val DOMAINS_PATH =
        "/hagezi/dns-blocklists/main/wildcard/doh-onlydomains.txt"
    private const val IPS_PATH = "/hagezi/dns-blocklists/main/ips/doh.txt"

    // Sane bounds for a refreshed pair: the bundled counts
    // are 3,582 and 1,444, so a body far outside them is
    // not this list, whatever it claims.
    internal const val MIN_DOMAINS = 1_000
    internal const val MAX_DOMAINS = 20_000
    internal const val MIN_IPS = 500
    internal const val MAX_IPS = 10_000
    // Body caps before parsing: the bundled bodies are
    // tens of kilobytes, so a body past these is not this
    // list and never reaches the line walk.
    private const val MAX_DOMAINS_CHARS = 2_000_000
    private const val MAX_IPS_CHARS = 1_000_000
    private const val REFRESH_AGE_MS = 7L * 24 * 60 * 60 * 1000
    // A downloaded stamp further than this ahead of the
    // clock is a future stamp, treated as due, never as
    // a week of freshness still to run.
    private const val FUTURE_SKEW_MS = 60_000L

    @Volatile
    private var standing: Lists? = null

    @Volatile
    private var standingDownloadedAtMs: Long = 0L

    private val blocked853 = AtomicLong(0)
    private val blockedDoh = AtomicLong(0)

    /** Standing list version, or "seed" before load. */
    fun version(): String = standing?.version ?: "seed"

    fun domainCount(): Int = standing?.domains?.size ?: 0

    fun ipCount(): Int = standing?.ips?.size ?: 0

    /** Bare domains for DnsConfig's domain: rules. */
    fun domains(): List<String> = standing?.domains ?: emptyList()

    /** Addresses for DnsConfig's ip rules. */
    fun ips(): List<String> = standing?.ips ?: emptyList()


    // Hand seed, standing before the list loads and
    // covering what the list misses: browser Secure DNS
    // and opportunistic Private DNS defaults, every
    // preset provider's encrypted face, and the known
    // IPv6 anycast addresses HaGeZi's IPv4-only address
    // list cannot carry (ECH hides the inner SNI, so the
    // address rule is the only road to those).
    internal val SEED_DOMAINS = listOf(
        "dns.google", "cloudflare-dns.com",
        "mozilla.cloudflare-dns.com", "one.one.one.one",
        "dns.quad9.net", "dns.adguard-dns.com",
        "dns.nextdns.io", "doh.opendns.com",
        "dns.umbrella.com", "doh.cleanbrowsing.org",
        "dns.controld.com", "doh.mullvad.net",
        "dns.alidns.com", "common.dot.dns.yandex.net",
        "doh.pub", "dns.sse.cisco.com",
        "dns.sb", "dns.cloudflare.com",
        "cloudflare-ech.com",
    )
    internal val SEED_IPS = listOf(
        "8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844",
        "1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001",
        "162.159.61.8", "172.64.41.8", "104.16.248.249", "104.16.249.249",
        "2606:4700::6810:f8f9", "2606:4700::6810:f9f9",
        "2a06:98c1:52::8", "2803:f800:53::8",
        "9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9",
        "94.140.14.14", "94.140.15.15", "94.140.14.15", "94.140.15.16",
        "208.67.222.222", "208.67.220.220", "2620:119:35::35", "2620:119:53::53",
        "45.90.28.0", "45.90.30.0", "185.228.168.9", "185.228.168.10",
        "76.76.2.0", "76.76.10.0", "194.242.2.2",
        "223.5.5.5", "223.6.6.6", "2400:3200::1", "2400:3200:baba::1",
        "77.88.8.8", "77.88.8.1", "1.12.12.12", "120.53.53.53",
        "45.11.45.11", "185.222.222.222", "2a09::", "2a11::",
    )

    /** Xray domain: rules, seed and list union. */
    fun ruleDomains(): List<String> =
        (SEED_DOMAINS + domains()).distinct()
            .take(MAX_DOMAINS + SEED_DOMAINS.size)
            .map { "domain:$it" }

    /** Xray ip rules, seed and list union. */
    fun ruleIps(): List<String> = (SEED_IPS + ips()).distinct()
        .take(MAX_IPS + SEED_IPS.size)

    /**
     * Load once at core init: the newer of a validated
     * downloaded pair and the bundled snapshot stands, so
     * an app update carrying a fresher bundle is never
     * shadowed by an older download, and any failure
     * leaves the hand seed standing alone. A downloaded
     * pair whose manifest does not match its files is a
     * torn apply and is ignored whole. Never throws into
     * the connect road.
     */
    @Synchronized
    fun load(context: Context) {
        if (standing != null) return
        val appCtx = context.applicationContext
        var downloadedAtMs = 0L
        val downloaded = runCatching {
            val dir = File(appCtx.filesDir, REFRESH_DIR)
            val domainsFile = File(dir, DOMAINS_ASSET)
            val ipsFile = File(dir, IPS_ASSET)
            if (!domainsFile.isFile || !ipsFile.isFile) {
                null
            } else {
                val domainsText = domainsFile.readText()
                val ipsText = ipsFile.readText()
                val parsed = parse(domainsText, ipsText)
                val manifestFile = File(dir, MANIFEST)
                val manifestOk = if (manifestFile.isFile) {
                    parsed != null && manifestMatches(
                        manifestFile.readText(), parsed,
                        domainsText, ipsText,
                    )
                } else {
                    // A pair landed before manifests existed:
                    // it parses whole or not at all, and the
                    // version comparison below still keeps
                    // an older pair under a fresher bundle.
                    true
                }
                if (parsed == null || !manifestOk) {
                    LivingLog.log(
                        "APP",
                        "encrypted dns downloaded pair refused, bundle stands",
                        mapOf(
                            "reason" to if (parsed == null) {
                                parseReason(domainsText, ipsText)
                            } else {
                                "manifest"
                            },
                        ),
                    )
                    null
                } else {
                    downloadedAtMs = listOf(
                        domainsFile.lastModified(),
                        ipsFile.lastModified(),
                        if (manifestFile.isFile) {
                            manifestFile.lastModified()
                        } else {
                            Long.MAX_VALUE
                        },
                    ).min()
                    parsed
                }
            }
        }.getOrNull()
        val bundled = runCatching {
            parse(
                appCtx.assets.open(DOMAINS_ASSET)
                    .bufferedReader().readText(),
                appCtx.assets.open(IPS_ASSET)
                    .bufferedReader().readText(),
            )
        }.getOrNull()
        val downloadedWins = downloaded != null &&
            (bundled == null ||
                compareVersions(downloaded.version, bundled.version) > 0)
        standing = if (downloadedWins) downloaded else bundled ?: downloaded
        standingDownloadedAtMs = if (downloadedWins) {
            val now = System.currentTimeMillis()
            if (downloadedAtMs > now + FUTURE_SKEW_MS) 0L else downloadedAtMs
        } else {
            0L
        }
        LivingLog.log(
            "APP", "encrypted dns list standing",
            mapOf(
                "version" to version(),
                "domains" to domainCount().toString(),
                "ips" to ipCount().toString(),
                "source" to if (downloadedWins) "downloaded" else "bundled",
            ),
        )
    }

    /**
     * Numeric version comparison: dotted components as
     * numbers, missing components zero, so 2026.9 stands
     * under 2026.10 where a string compare would invert
     * them. A component that is not a number makes the
     * whole version the oldest, never the newest.
     */
    internal fun compareVersions(a: String, b: String): Int {
        fun parts(version: String): List<Long>? {
            val split = version.trim().split('.')
            if (split.isEmpty() || split.size > 8) return null
            return split.map { it.toLongOrNull() ?: return null }
        }
        val left = parts(a)
        val right = parts(b)
        if (left == null || right == null) {
            return when {
                left == null && right == null -> 0
                left == null -> -1
                else -> 1
            }
        }
        for (i in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrElse(i) { 0L }
            val r = right.getOrElse(i) { 0L }
            if (l != r) return if (l < r) -1 else 1
        }
        return 0
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun manifestText(
        lists: Lists, domainsText: String, ipsText: String,
    ): String = listOf(
        "version=" + lists.version,
        "domains=" + lists.domains.size,
        "ips=" + lists.ips.size,
        "domainsSha256=" + sha256(domainsText),
        "ipsSha256=" + sha256(ipsText),
    ).joinToString("\n") + "\n"

    private fun manifestMatches(
        manifest: String, lists: Lists,
        domainsText: String, ipsText: String,
    ): Boolean = manifest == manifestText(lists, domainsText, ipsText)

    /** One parse outcome: the pair, or the reason it refused. */
    internal data class ParseOutcome(val lists: Lists?, val reason: String)

    /**
     * Parse one pair in HaGeZi's published shape. Refuses
     * whole on any doubt, with a stable reason code:
     * missing or non-numeric version header, a header
     * entry count that does not match the distinct domain
     * count, distinct counts outside bounds, a malformed
     * domain or address, an oversized body. Bounds and
     * the header count read distinct entries, so duplicate
     * padding can neither meet the floor with a handful
     * of real entries nor push a valid list past the cap.
     * A partial list never stands.
     */
    internal fun parseWithReason(
        domainsText: String, ipsText: String,
    ): ParseOutcome {
        if (domainsText.length > MAX_DOMAINS_CHARS ||
            ipsText.length > MAX_IPS_CHARS
        ) {
            return ParseOutcome(null, "size")
        }
        var version: String? = null
        var headerCount: Int? = null
        val domains = LinkedHashSet<String>()
        var rawDomains = 0
        for (raw in domainsText.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                when {
                    line.startsWith("# Version:") ->
                        version = line.removePrefix("# Version:").trim()
                    line.startsWith("# Number of entries:") ->
                        headerCount = line
                            .removePrefix("# Number of entries:")
                            .trim().toIntOrNull()
                }
                continue
            }
            val domain = line.lowercase()
            if (!isDomain(domain)) return ParseOutcome(null, "domain")
            rawDomains++
            if (rawDomains > MAX_DOMAINS * 2) {
                return ParseOutcome(null, "bounds")
            }
            domains.add(domain)
            if (domains.size > MAX_DOMAINS) {
                return ParseOutcome(null, "bounds")
            }
        }
        val standingVersion = version
            ?: return ParseOutcome(null, "version")
        if (standingVersion.isEmpty() ||
            compareVersions(standingVersion, "0") <= 0 ||
            standingVersion.any { !it.isDigit() && it != '.' }
        ) {
            return ParseOutcome(null, "version")
        }
        if (domains.size < MIN_DOMAINS) {
            return ParseOutcome(null, "bounds")
        }
        if (headerCount == null || headerCount != domains.size) {
            return ParseOutcome(null, "header-count")
        }
        val ips = LinkedHashSet<String>()
        var rawIps = 0
        for (raw in ipsText.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (!isIpv4(line)) return ParseOutcome(null, "ip")
            rawIps++
            if (rawIps > MAX_IPS * 2) return ParseOutcome(null, "bounds")
            ips.add(line)
            if (ips.size > MAX_IPS) return ParseOutcome(null, "bounds")
        }
        if (ips.size < MIN_IPS) return ParseOutcome(null, "bounds")
        return ParseOutcome(
            Lists(standingVersion, domains.toList(), ips.toList()),
            "ok",
        )
    }

    internal fun parse(domainsText: String, ipsText: String): Lists? =
        parseWithReason(domainsText, ipsText).lists

    private fun parseReason(domainsText: String, ipsText: String): String =
        parseWithReason(domainsText, ipsText).reason

    private fun isDomain(value: String): Boolean {
        if (value.length !in 4..253 || !value.contains('.')) return false
        if (value.startsWith(".") || value.startsWith("-") ||
            value.endsWith(".") || value.endsWith("-") ||
            value.contains("..")
        ) {
            return false
        }
        return value.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }
    }

    private fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 &&
                part.all { it.isDigit() } &&
                (part.length == 1 || part[0] != '0') &&
                part.toInt() in 0..255
        }
    }

    /**
     * Refresh due: bundled snapshot standing, a week old,
     * or a stamp in the future past clock skew, which is
     * due at once instead of fresh for a week that has
     * not happened.
     */
    internal fun refreshDue(nowMs: Long): Boolean =
        standingDownloadedAtMs == 0L ||
            standingDownloadedAtMs > nowMs + FUTURE_SKEW_MS ||
            nowMs - standingDownloadedAtMs >= REFRESH_AGE_MS

    private fun writeFsynced(file: File, text: String) {
        FileOutputStream(file).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.channel.force(true)
        }
    }

    private fun fsyncDir(dir: File) {
        // Best effort: some filesystems refuse a directory
        // channel, and the manifest check on load is the
        // guard that stands either way.
        runCatching {
            FileOutputStream(dir).use { it.channel.force(true) }
        }
    }

    /**
     * One refresh round through the Aether entry road,
     * the geo download shape, never the serving SOCKS
     * where a manual bypass could carry it direct.
     * Blocking; Engine calls it on its own staggered
     * thread once per session. Applies at the next
     * serving rebuild: both halves and the manifest land
     * fsynced in temp files, rename whole, manifest last
     * as the commit marker, and the standing lists swap
     * only after the pair is on disk, so a rebuild or a
     * crash mid-refresh reads one generation or the
     * other, never a torn pair.
     */
    fun refresh(context: Context): Boolean {
        if (!refreshDue(System.currentTimeMillis())) return false
        val domainsResponse = runCatching {
            SocksHttp.get(
                AetherSupervisor.PORT, HOST, DOMAINS_PATH, 30_000,
                userAgent = "WayOut", connectTimeoutMs = 10_000,
            )
        }.getOrNull() ?: return false
        val ipsResponse = runCatching {
            SocksHttp.get(
                AetherSupervisor.PORT, HOST, IPS_PATH, 30_000,
                userAgent = "WayOut", connectTimeoutMs = 10_000,
            )
        }.getOrNull() ?: return false
        if (domainsResponse.status != 200 || ipsResponse.status != 200) {
            LivingLog.log(
                "APP", "encrypted dns refresh refused",
                mapOf(
                    "reason" to "status",
                    "domainsStatus" to domainsResponse.status.toString(),
                    "ipsStatus" to ipsResponse.status.toString(),
                ),
            )
            return false
        }
        val outcome = parseWithReason(domainsResponse.body, ipsResponse.body)
        val parsed = outcome.lists
        if (parsed == null) {
            LivingLog.log(
                "APP", "encrypted dns refresh refused",
                mapOf("reason" to outcome.reason),
            )
            return false
        }
        val current = standing
        if (current != null &&
            compareVersions(parsed.version, current.version) <= 0
        ) {
            // Not newer: stamp the check so a fresh bundle
            // is not re-fetched every session.
            standingDownloadedAtMs = System.currentTimeMillis()
            return false
        }
        val dir = File(context.applicationContext.filesDir, REFRESH_DIR)
        val landed = runCatching {
            dir.mkdirs()
            val domainsTemp = File(dir, "$DOMAINS_ASSET.download")
            val ipsTemp = File(dir, "$IPS_ASSET.download")
            val manifestTemp = File(dir, "$MANIFEST.download")
            writeFsynced(domainsTemp, domainsResponse.body)
            writeFsynced(ipsTemp, ipsResponse.body)
            writeFsynced(
                manifestTemp,
                manifestText(parsed, domainsResponse.body, ipsResponse.body),
            )
            check(domainsTemp.renameTo(File(dir, DOMAINS_ASSET)))
            check(ipsTemp.renameTo(File(dir, IPS_ASSET)))
            // The manifest rename is the commit: before it,
            // load sees a manifest that does not match the
            // pair and ignores the pair whole.
            check(manifestTemp.renameTo(File(dir, MANIFEST)))
            fsyncDir(dir)
            true
        }.getOrDefault(false)
        if (!landed) return false
        synchronized(this) {
            standing = parsed
            standingDownloadedAtMs = System.currentTimeMillis()
            cachedSets = null
        }
        LivingLog.log(
            "APP",
            "encrypted dns list refreshed, applies on next serving rebuild",
            mapOf(
                "version" to parsed.version,
                "domains" to parsed.domains.size.toString(),
                "ips" to parsed.ips.size.toString(),
            ),
        )
        return true
    }

    /**
     * Canonical address spelling for the counter: IPv6
     * expanded, uppercase and IPv4-mapped forms read as
     * the one address the block rule matches, so the
     * count and the block name the same attempt however
     * the tap spelled it. A hostname returns null here
     * and takes the suffix road in [classify].
     */
    internal fun canonicalIp(host: String): String? {
        val bare = host.trim().removeSurrounding("[", "]").lowercase()
        if (isIpv4(bare)) return bare
        if (':' !in bare) return null
        // Reuse the manual parser's strict IPv6 reading by
        // way of its destination parse: a bare address is
        // its own destination host, normalized there only
        // for shape, so the groups are read here directly.
        var body = bare
        var tail: List<Int> = emptyList()
        if ('.' in body) {
            val lastColon = body.lastIndexOf(':')
            if (lastColon < 0) return null
            val v4 = body.substring(lastColon + 1)
            if (!isIpv4(v4)) return null
            val parts = v4.split('.').map { it.toInt() }
            tail = listOf(
                (parts[0] shl 8) or parts[1],
                (parts[2] shl 8) or parts[3],
            )
            body = body.substring(0, lastColon)
            if (body.endsWith(":")) body += ":"
        }
        val halves = body.split("::")
        if (halves.size > 2) return null
        fun side(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val groups = ArrayList<Int>()
            for (piece in part.split(':')) {
                if (piece.isEmpty() || piece.length > 4 ||
                    !piece.all { it.isDigit() || it in 'a'..'f' }
                ) {
                    return null
                }
                groups.add(piece.toInt(16))
            }
            return groups
        }
        val head = side(halves[0]) ?: return null
        val groups: List<Int> = if (halves.size == 2) {
            val rest = side(halves[1]) ?: return null
            val zeros = 8 - head.size - rest.size - tail.size
            if (zeros < 1) return null
            head + List(zeros) { 0 } + rest + tail
        } else {
            if (head.size + tail.size != 8) return null
            head + tail
        }
        // IPv4-mapped reads as the embedded IPv4 address,
        // the same unwrapping Xray routing does.
        if (groups.subList(0, 5).all { it == 0 } && groups[5] == 0xFFFF) {
            return listOf(
                groups[6] shr 8, groups[6] and 0xFF,
                groups[7] shr 8, groups[7] and 0xFF,
            ).joinToString(".")
        }
        var bestStart = -1
        var bestLength = 0
        var i = 0
        while (i < 8) {
            if (groups[i] == 0) {
                var j = i
                while (j < 8 && groups[j] == 0) j++
                if (j - i > bestLength) {
                    bestStart = i
                    bestLength = j - i
                }
                i = j
            } else {
                i++
            }
        }
        if (bestLength < 2) bestStart = -1
        val out = StringBuilder()
        i = 0
        while (i < 8) {
            if (i == bestStart) {
                if (out.isEmpty() || out.last() != ':') out.append(':')
                out.append(':')
                i += bestLength
                if (i >= 8) break
                continue
            }
            if (out.isNotEmpty() && out.last() != ':') out.append(':')
            out.append(groups[i].toString(16))
            i++
        }
        return if (out.isEmpty()) "::" else out.toString()
    }

    /**
     * Classify one internal destination by shape. Host is
     * a domain or an IP literal exactly as the tap read
     * it; suffix match mirrors Xray's domain: rule and
     * the address match reads the canonical spelling, so
     * the count and the block name the same attempts.
     * Port 853 is its own kind on any destination; a
     * listed endpoint counts on every other port but 53,
     * which the hijack answers with the selected
     * resolver instead of blocking.
     */
    internal fun classify(host: String, port: Int): Attempt {
        if (port == 853) return Attempt.DOT_853
        if (port == 53) return Attempt.NONE
        val (domainSet, ipSet) = sets()
        canonicalIp(host)?.let { address ->
            return if (address in ipSet) {
                Attempt.DOH_LISTED
            } else {
                Attempt.NONE
            }
        }
        val lower = host.trim().lowercase().removeSuffix(".")
        if (lower.isEmpty() || lower.endsWith(".")) return Attempt.NONE
        // Suffix walk: the host itself, then each parent.
        // Bounded by label count, set lookup per label.
        var candidate = lower
        while (true) {
            if (candidate in domainSet) return Attempt.DOH_LISTED
            val dot = candidate.indexOf('.')
            if (dot < 0) return Attempt.NONE
            candidate = candidate.substring(dot + 1)
            if (candidate.isEmpty()) return Attempt.NONE
        }
    }

    // Domain and address sets cached against the standing
    // list object itself, not its version string: a pair
    // with the same version and different content can
    // never serve a stale set, and the tap's per
    // connection classify is two set lookups, never a
    // list scan.
    @Volatile
    private var cachedSets: Triple<Lists?, Set<String>, Set<String>>? = null

    private fun sets(): Pair<Set<String>, Set<String>> {
        val lists = standing
        val cached = cachedSets
        if (cached != null && cached.first === lists) {
            return cached.second to cached.third
        }
        val domainSet = (SEED_DOMAINS + (lists?.domains ?: emptyList()))
            .toHashSet()
        val ipSet = (SEED_IPS + (lists?.ips ?: emptyList()))
            .mapNotNull { canonicalIp(it) }
            .toHashSet()
        cachedSets = Triple(lists, domainSet, ipSet)
        return domainSet to ipSet
    }

    /**
     * Count one attempt from the tap. First of each kind
     * per session leaves one log line, counts only.
     */
    fun noteAttempt(host: String, port: Int) {
        when (classify(host, port)) {
            Attempt.NONE -> Unit
            Attempt.DOT_853 -> {
                if (blocked853.incrementAndGet() == 1L) {
                    LivingLog.log(
                        "APP",
                        "encrypted dns attempt blocked, port 853",
                    )
                }
            }
            Attempt.DOH_LISTED -> {
                if (blockedDoh.incrementAndGet() == 1L) {
                    LivingLog.log(
                        "APP",
                        "encrypted dns attempt blocked, known doh endpoint",
                    )
                }
            }
        }
    }

    /** Session counts: port 853 attempts, known endpoint attempts. */
    fun counts(): Pair<Long, Long> = blocked853.get() to blockedDoh.get()

    /** Disconnect clears the counts with the session. */
    fun clearCounts() {
        val (dot, doh) = counts()
        if (dot > 0 || doh > 0) {
            LivingLog.log(
                "APP", "encrypted dns attempts blocked this session",
                mapOf(
                    "port853" to dot.toString(),
                    "dohListed" to doh.toString(),
                ),
            )
        }
        blocked853.set(0)
        blockedDoh.set(0)
    }

    /**
     * Android Private DNS in strict hostname mode on the
     * network traffic actually rides: system lookups ride
     * DoT to that host through the TUN, the 853 block
     * breaks them instead of falling back, and the user
     * must hear that from the DNS status line, not
     * discover it as dead pages. A strict hostname on a
     * network standing by, a second SIM or a WiFi the
     * phone is not using, breaks nothing and does not
     * warn. Automatic mode names no host and falls back
     * cleanly, so it never warns; a configured strict
     * hostname warns whether or not it is active this
     * moment, because inactive strict is the broken
     * state itself. The hostname is the user's setting
     * and is neither shown nor logged here.
     */
    // allNetworks is deprecated but is the only road to
    // the underlying networks beside the VPN itself on
    // the Android 10 floor.
    @Suppress("DEPRECATION")
    fun privateDnsStrict(context: Context): Boolean = runCatching {
        val manager = context.applicationContext
            .getSystemService(ConnectivityManager::class.java)
            ?: return false
        fun caps(network: Network): NetworkCapabilities? =
            manager.getNetworkCapabilities(network)
        fun isVpn(network: Network): Boolean =
            caps(network)?.hasTransport(
                NetworkCapabilities.TRANSPORT_VPN,
            ) == true
        val active = manager.activeNetwork
        val relevant: List<Network> = when {
            active != null && !isVpn(active) -> listOf(active)
            // No public road names the VPN underlying
            // networks on the Android 10 floor, so the
            // ranked best underlying network stands.
            active != null -> bestUnderlying(manager)
            else -> bestUnderlying(manager)
        }
        relevant.any { network ->
            val link = manager.getLinkProperties(network)
            !link?.privateDnsServerName.isNullOrEmpty()
        }
    }.getOrDefault(false)

    /**
     * The non-VPN internet network traffic most plausibly
     * rides when no active or underlying network names
     * it: validated first, WiFi and Ethernet over
     * cellular, the ranking Engine's network key already
     * stands. One network, never every network.
     */
    @Suppress("DEPRECATION")
    private fun bestUnderlying(
        manager: ConnectivityManager,
    ): List<Network> {
        val candidates = manager.allNetworks.filter { network ->
            val caps = manager.getNetworkCapabilities(network)
            caps != null &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET,
                )
        }
        val best = candidates.maxWithOrNull(
            compareBy<Network> { network ->
                val caps = manager.getNetworkCapabilities(network)
                when {
                    caps?.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL,
                    ) == true -> 0
                    caps?.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                    ) == true -> 3
                    else -> 2
                }
            }.thenBy { network ->
                val caps = manager.getNetworkCapabilities(network)
                when {
                    caps?.hasTransport(
                        NetworkCapabilities.TRANSPORT_WIFI,
                    ) == true -> 3
                    caps?.hasTransport(
                        NetworkCapabilities.TRANSPORT_ETHERNET,
                    ) == true -> 3
                    caps?.hasTransport(
                        NetworkCapabilities.TRANSPORT_CELLULAR,
                    ) == true -> 1
                    else -> 0
                }
            },
        )
        return listOfNotNull(best)
    }

    /** Test seam: install a parsed pair without assets. */
    internal fun installForTest(lists: Lists?) {
        synchronized(this) {
            standing = lists
            standingDownloadedAtMs = 0L
            cachedSets = null
        }
        blocked853.set(0)
        blockedDoh.set(0)
    }
}
