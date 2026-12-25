// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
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
 * Update shape: the bundled snapshot is the floor. A
 * refreshed pair lands in filesDir/encrypted-dns/ only
 * whole, only from the pinned raw.githubusercontent.com
 * paths through the tunnel SOCKS (never direct, never
 * beside live traffic: Engine starts the refresh once per
 * session on the proven road, staggered), only when both
 * halves parse inside sane bounds and the domain header
 * version is newer than the standing one, and it applies
 * at the next serving rebuild, exactly like geo. A failed
 * or stale refresh keeps the standing list; nothing here
 * can empty the block. Refresh is due when the standing
 * list is the bundled snapshot or a week old.
 *
 * Counters: the Connections tap sees every internal
 * destination before Xray's block rule answers it, so it
 * counts attempts here by shape only: port 853 any
 * destination, port 443 to a listed domain or address.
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

    enum class Attempt { NONE, DOT_853, DOH_443 }

    private const val DOMAINS_ASSET = "encrypted-dns-domains.txt"
    private const val IPS_ASSET = "encrypted-dns-ips.txt"
    private const val REFRESH_DIR = "encrypted-dns"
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
    private const val REFRESH_AGE_MS = 7L * 24 * 60 * 60 * 1000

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
        (SEED_DOMAINS + domains()).distinct().map { "domain:$it" }

    /** Xray ip rules, seed and list union. */
    fun ruleIps(): List<String> = (SEED_IPS + ips()).distinct()

    /**
     * Load once at core init: a validated refreshed pair
     * in filesDir wins over the bundled snapshot, the
     * snapshot wins over nothing, and any failure leaves
     * the DnsConfig hand seed standing alone. Never
     * throws into the connect road.
     */
    @Synchronized
    fun load(context: Context) {
        if (standing != null) return
        val appCtx = context.applicationContext
        val refreshed = runCatching {
            val dir = File(appCtx.filesDir, REFRESH_DIR)
            val domainsFile = File(dir, DOMAINS_ASSET)
            val ipsFile = File(dir, IPS_ASSET)
            if (!domainsFile.isFile || !ipsFile.isFile) {
                null
            } else {
                parse(
                    domainsFile.readText(),
                    ipsFile.readText(),
                )?.also {
                    standingDownloadedAtMs =
                        minOf(domainsFile.lastModified(), ipsFile.lastModified())
                }
            }
        }.getOrNull()
        val bundled = if (refreshed == null) {
            runCatching {
                parse(
                    appCtx.assets.open(DOMAINS_ASSET)
                        .bufferedReader().readText(),
                    appCtx.assets.open(IPS_ASSET)
                        .bufferedReader().readText(),
                )
            }.getOrNull()
        } else {
            null
        }
        standing = refreshed ?: bundled
        LivingLog.log(
            "APP", "encrypted dns list standing",
            mapOf(
                "version" to version(),
                "domains" to domainCount().toString(),
                "ips" to ipCount().toString(),
                "source" to if (refreshed != null) "downloaded" else "bundled",
            ),
        )
    }

    /**
     * Parse one pair in HaGeZi's published shape. Returns
     * null whole on any doubt: missing version header,
     * counts outside bounds, a malformed domain or
     * address. A partial list never stands.
     */
    internal fun parse(domainsText: String, ipsText: String): Lists? {
        var version: String? = null
        val domains = ArrayList<String>()
        for (raw in domainsText.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("# Version:")) {
                    version = line.removePrefix("# Version:").trim()
                }
                continue
            }
            val domain = line.lowercase()
            if (!isDomain(domain)) return null
            domains.add(domain)
            if (domains.size > MAX_DOMAINS) return null
        }
        if (version.isNullOrEmpty() || domains.size < MIN_DOMAINS) {
            return null
        }
        val ips = ArrayList<String>()
        for (raw in ipsText.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (!isIpv4(line)) return null
            ips.add(line)
            if (ips.size > MAX_IPS) return null
        }
        if (ips.size < MIN_IPS) return null
        return Lists(
            version,
            domains.distinct(),
            ips.distinct(),
        )
    }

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

    /** Refresh due: bundled snapshot, or a week old. */
    internal fun refreshDue(nowMs: Long): Boolean =
        standingDownloadedAtMs == 0L ||
            nowMs - standingDownloadedAtMs >= REFRESH_AGE_MS

    /**
     * One refresh round through the tunnel. Blocking;
     * Engine calls it on its own staggered thread once
     * per session. Applies at the next serving rebuild:
     * the standing lists swap only after both halves land
     * on disk whole, so a rebuild mid-refresh reads one
     * generation or the other, never a torn pair.
     */
    fun refresh(context: Context): Boolean {
        if (!refreshDue(System.currentTimeMillis())) return false
        val domainsResponse = runCatching {
            SocksHttp.get(
                CoreManager.SOCKS_PORT, HOST, DOMAINS_PATH, 30_000,
                userAgent = "WayOut", connectTimeoutMs = 10_000,
            )
        }.getOrNull() ?: return false
        val ipsResponse = runCatching {
            SocksHttp.get(
                CoreManager.SOCKS_PORT, HOST, IPS_PATH, 30_000,
                userAgent = "WayOut", connectTimeoutMs = 10_000,
            )
        }.getOrNull() ?: return false
        if (domainsResponse.status != 200 || ipsResponse.status != 200) {
            return false
        }
        val parsed = parse(domainsResponse.body, ipsResponse.body)
            ?: return false
        val current = standing
        if (current != null && parsed.version <= current.version) {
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
            domainsTemp.writeText(domainsResponse.body)
            ipsTemp.writeText(ipsResponse.body)
            val domainsFile = File(dir, DOMAINS_ASSET)
            val ipsFile = File(dir, IPS_ASSET)
            // Rename is the apply: each file swaps whole.
            // A crash between the two renames leaves a
            // mixed pair whose header version and counts
            // still parse and still block; the next
            // refresh heals it.
            check(domainsTemp.renameTo(domainsFile))
            check(ipsTemp.renameTo(ipsFile))
            true
        }.getOrDefault(false)
        if (!landed) return false
        synchronized(this) {
            standing = parsed
            standingDownloadedAtMs = System.currentTimeMillis()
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
     * Classify one internal destination by shape. Host is
     * a domain or an IP literal exactly as the tap read
     * it; suffix match mirrors Xray's domain: rule, so
     * the count and the block name the same attempts.
     */
    internal fun classify(host: String, port: Int): Attempt {
        if (port == 853) return Attempt.DOT_853
        if (port != 443) return Attempt.NONE
        val lower = host.lowercase().trimEnd('.')
        if (lower in SEED_IPS || lower in ips()) {
            return Attempt.DOH_443
        }
        // Suffix walk: the host itself, then each parent.
        // Bounded by label count, set lookup per label.
        val domainSet = domainSet()
        var candidate = lower
        while (true) {
            if (candidate in domainSet) return Attempt.DOH_443
            val dot = candidate.indexOf('.')
            if (dot < 0) return Attempt.NONE
            candidate = candidate.substring(dot + 1)
            if (!candidate.contains('.')) {
                return if (candidate in domainSet) {
                    Attempt.DOH_443
                } else {
                    Attempt.NONE
                }
            }
        }
    }

    @Volatile
    private var cachedDomainSet: Pair<String, Set<String>>? = null

    private fun domainSet(): Set<String> {
        val lists = standing ?: return SEED_DOMAINS.toHashSet()
        val cached = cachedDomainSet
        if (cached != null && cached.first == lists.version) {
            return cached.second
        }
        val built = (SEED_DOMAINS + lists.domains).toHashSet()
        cachedDomainSet = lists.version to built
        return built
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
            Attempt.DOH_443 -> {
                if (blockedDoh.incrementAndGet() == 1L) {
                    LivingLog.log(
                        "APP",
                        "encrypted dns attempt blocked, known doh endpoint",
                    )
                }
            }
        }
    }

    /** Session counts: port 853 attempts, known DoH attempts. */
    fun counts(): Pair<Long, Long> = blocked853.get() to blockedDoh.get()

    /** Disconnect clears the counts with the session. */
    fun clearCounts() {
        val (dot, doh) = counts()
        if (dot > 0 || doh > 0) {
            LivingLog.log(
                "APP", "encrypted dns attempts blocked this session",
                mapOf(
                    "port853" to dot.toString(),
                    "doh443" to doh.toString(),
                ),
            )
        }
        blocked853.set(0)
        blockedDoh.set(0)
    }

    /**
     * Android Private DNS in strict hostname mode on an
     * underlying network: system lookups ride DoT to that
     * host through the TUN, the 853 block breaks them
     * instead of falling back, and the user must hear
     * that from the DNS status line, not discover it as
     * dead pages. Automatic mode names no host and falls
     * back cleanly, so it never warns. The hostname
     * itself is the user's setting and is neither shown
     * nor logged here.
     */
    // allNetworks is deprecated but is the only road to
    // the underlying networks beside the VPN itself.
    @Suppress("DEPRECATION")
    fun privateDnsStrict(context: Context): Boolean = runCatching {
        val manager = context.applicationContext
            .getSystemService(ConnectivityManager::class.java)
            ?: return false
        manager.allNetworks.any { network ->
            val capabilities = manager.getNetworkCapabilities(network)
            val isVpn = capabilities?.hasTransport(
                NetworkCapabilities.TRANSPORT_VPN,
            ) == true
            if (isVpn) {
                false
            } else {
                val link = manager.getLinkProperties(network)
                link != null && link.isPrivateDnsActive &&
                    !link.privateDnsServerName.isNullOrEmpty()
            }
        }
    }.getOrDefault(false)

    /** Test seam: install a parsed pair without assets. */
    internal fun installForTest(lists: Lists?) {
        synchronized(this) {
            standing = lists
            standingDownloadedAtMs = 0L
            cachedDomainSet = null
        }
        blocked853.set(0)
        blockedDoh.set(0)
    }
}
