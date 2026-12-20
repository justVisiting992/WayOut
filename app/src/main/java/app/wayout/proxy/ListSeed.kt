// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.proxy

import android.content.Context
import java.io.ByteArrayOutputStream

/**
 * Built-in seed list (user order 2026-12-19): the entire
 * Collector mixed_iran.txt as it stood when the APK was
 * built, shipped as an asset so a fresh install or a
 * cleared app data still has exit configs to test when
 * the list download through the entry road fails. The
 * device log behind the order: no cache, entry greeted,
 * small traffic crossed, the GitHub list download failed
 * six times, and the connect died with zero configs.
 *
 * The seed is fetched at build time by
 * scripts/fetch-cores.sh, the same road the pinned cores
 * take into the tree, so every CI and release build
 * carries the list as of that build and the repo never
 * holds a stale multi-megabyte snapshot. It is
 * gitignored like the cores. A build whose seed fetch
 * fails fails loudly in that script instead of silently
 * shipping a seedless APK.
 *
 * Precedence, decided in [plan] and nowhere else: an
 * existing usable cache always wins first, fresh or stale,
 * exactly as before this seed existed. The one exception
 * is after the fact, in [staleCacheRecovery]: a stale
 * cache that served a selection round proving zero exits
 * may be recovered once in the connect path, download
 * first and seed behind it, because the refresh queued
 * after TUN up never arrives when nothing connects.
 * Usable means
 * [isUsableList]: a cache that parses to a handful of
 * configs, a torn or truncated body or an old tiny list
 * left by an earlier install, is not a usable cache and
 * never beats the fresh seed baked into a newer APK.
 * The seed is read only when no usable cache exists.
 * Even then the live
 * download is tried first, bounded shorter because a
 * fallback stands behind it, so a healthy road still
 * starts from the freshest list and an old seed can
 * never trap a connect: the seed is never written into
 * the cache file, so the next no-cache connect tries
 * the download again. A successful download is stored
 * as the cache and the seed is never consulted again.
 * When the seed does serve a connect, the same
 * background refresh the stale cache queues runs after
 * TUN up and its first success replaces the seed for
 * every later connect.
 *
 * Sections: asset and caps, the usable-list floor, source and
 * stale-recovery verdicts, the precedence [plan], then the
 * once-per-process asset read. Invariants: the seed is a
 * bootstrap for a road that cannot fetch yet, never a fresher
 * truth than a usable cache or a live download, and its age
 * is the build date, so exits in it rot like any stale list
 * and still have to prove themselves before serving. Seed
 * configs carry credentials like every config link and must
 * never be logged.
 */
object ListSeed {
    const val ASSET_NAME = "mixed_seed.txt"

    // The SocksHttp text cap, same junk guard as the cache:
    // a seed larger than a fetch could ever have produced
    // is not a list.
    private const val MAX_BYTES = 16L * 1024 * 1024

    // Download bound when a usable seed stands behind the
    // fetch: Mullvad's ping timeout, already this app's
    // dead-road bound in Engine, as the named adaptation.
    // A healthy list download through the entry takes
    // seconds; past this the road is treated as dead for
    // this connect and the seed serves instead of the
    // full 45 s fetch deadline holding a first connect
    // hostage. Without a seed there is no fallback, so
    // the fetch keeps its full deadline.
    const val FETCH_TIMEOUT_WITH_SEED_MS = 15_000
    const val FETCH_TIMEOUT_WITHOUT_SEED_MS = 45_000

    /**
     * Minimum parseable configs for a mixed list body to
     * count as a list at all. This is the same 1,000 floor
     * scripts/fetch-cores.sh already refuses to ship a seed
     * below, applied to every road the mixed list takes:
     * the on-device cache, the seed and a downloaded body.
     * The real Collector list carried 13,092 parseable configs
     * when this floor was sized on 2026-12-19, a dated
     * measurement, not a property of the list, which is
     * republished on the Collector schedule and swings run to
     * run. The floor sits under 8 percent of that measured
     * list, so ordinary Collector shrink or swing never trips
     * it, while a body
     * under it is a torn write, a truncated download or an
     * old tiny cache, none of which may pose as the list,
     * lock the seed out for the fresh-cache window, or be
     * stored over a good cache. One parseable config is a
     * config, not a list.
     *
     * Scope: the Collector mixed list only. Subscriptions,
     * Saved exits and a picked single config are the user's
     * own pools and are never gated by this floor.
     *
     * Known limit, accepted: a body truncated to a few
     * thousand configs still passes. A fraction-of-seed test
     * would catch that, but it would force a seed parse on
     * every connect to learn the reference count and would
     * reject a legitimately shrunken fresh list in favour of
     * an older seed, then re-fetch on every connect. The
     * absolute floor is the founded guard the build already
     * uses; the stale-cache refresh heals the rest.
     */
    const val MIN_USABLE_CONFIGS = 1_000

    /** True when [candidateCount] parseable configs make a usable mixed list. */
    fun isUsableList(candidateCount: Int): Boolean =
        candidateCount >= MIN_USABLE_CONFIGS

    /**
     * True when [body] itself is a usable mixed list: the
     * floor judged on the exact distinct parseable count
     * [ProxyLink.parseAll] returns, so junk lines, junk
     * blobs and verbatim duplicates never inflate a torn or
     * tiny body past the floor, and junk ahead of the real
     * list never hides it from the count. The candidate cap
     * sits far above the floor, so the verdict is exact
     * even when the count itself is capped. Callers that
     * already hold the parse (the Engine parse cache) judge
     * its size with [isUsableList] instead of parsing twice;
     * both roads count the same distinct parseable configs.
     */
    fun isUsableListBody(body: String): Boolean =
        isUsableList(ProxyLink.parseAll(body).size)

    /** Where the list serving this connect came from. */
    enum class Source { FRESH_CACHE, STALE_CACHE, DOWNLOADED, SEED, NONE }

    /** What a zero-proved selection round may do about its list. */
    enum class StaleRecovery {
        /** Keep the current list; the fault is not a stale cache. */
        NONE,

        /**
         * Recover once in the connect path: try the live
         * download first, and serve the seed only when the
         * download fails or lands unusable.
         */
        DOWNLOAD_THEN_SEED,
    }

    /**
     * The stale-cache trap and its one escape. A stale
     * cache serves the connect at once and queues its
     * refresh after TUN up; when every tested exit from it
     * proves zero, TUN never comes up, the refresh never
     * runs, and the next connect serves the same dead list
     * again. So a zero-proved round on a stale-cache list
     * recovers once, in the connect path: download first,
     * seed behind it, then selection retries on the
     * recovered list.
     *
     * Every other shape keeps the current list. A fresh
     * cache, a download or the seed proving zero is the
     * road or the entry, not list age, and replacing the
     * list cannot fix it. A sole pick (pinned or exact) is
     * the user's one chosen exit: the list behind it is
     * not what failed, and recovery must never swap the
     * pool under a sole pick. [alreadyRecovered] is the
     * caller's once-per-connect latch, set before the
     * recovery attempt starts, so a failed download and an
     * unusable seed cannot loop the connect. [zeroProved]
     * means a real round tested configs and none proved,
     * never an empty pool that tested nothing. The caller
     * passes [Source.NONE] when the selected pool does not
     * draw on the mixed list at all (Saved, subscription),
     * so list recovery never fires for a pool it cannot
     * change.
     */
    fun staleCacheRecovery(
        source: Source,
        zeroProved: Boolean,
        solePick: Boolean,
        alreadyRecovered: Boolean,
    ): StaleRecovery =
        if (source == Source.STALE_CACHE && zeroProved &&
            !solePick && !alreadyRecovered
        ) {
            StaleRecovery.DOWNLOAD_THEN_SEED
        } else {
            StaleRecovery.NONE
        }

    data class Plan(
        /** Serve the on-device cache now; no fetch in the connect path. */
        val useCache: Boolean,
        /** Queue the background list refresh after TUN up. */
        val queueRefreshAfterConnect: Boolean,
        /** Try the live download before any seed fallback. */
        val tryFetchFirst: Boolean,
        val fetchTimeoutMs: Int,
        /** The seed may serve if the download fails. */
        val seedFallback: Boolean,
    )

    fun plan(
        cacheUsable: Boolean,
        cacheAgeMs: Long,
        cacheMaxAgeMs: Long,
        seedUsable: Boolean,
    ): Plan = when {
        cacheUsable && cacheAgeMs in 0..cacheMaxAgeMs -> Plan(
            useCache = true,
            queueRefreshAfterConnect = false,
            tryFetchFirst = false,
            fetchTimeoutMs = 0,
            seedFallback = false,
        )
        cacheUsable -> Plan(
            useCache = true,
            queueRefreshAfterConnect = true,
            tryFetchFirst = false,
            fetchTimeoutMs = 0,
            seedFallback = false,
        )
        else -> Plan(
            useCache = false,
            queueRefreshAfterConnect = seedUsable,
            tryFetchFirst = true,
            fetchTimeoutMs = if (seedUsable) {
                FETCH_TIMEOUT_WITH_SEED_MS
            } else {
                FETCH_TIMEOUT_WITHOUT_SEED_MS
            },
            seedFallback = seedUsable,
        )
    }

    @Volatile
    private var cachedText: String? = null

    @Volatile
    private var readAttempted = false

    /**
     * The seed text, read once per process. Null when the
     * asset is absent (a build that never ran
     * fetch-cores.sh), unreadable, empty, or past the junk
     * cap; callers then behave exactly as before the seed
     * existed. Usability is the caller's check, with the
     * same parser the cache and the download pass and the
     * [isUsableList] floor: a seed under the floor is no
     * seed, so it neither shortens the fetch bound nor
     * serves as the fallback.
     */
    fun read(context: Context): String? {
        if (readAttempted) return cachedText
        synchronized(this) {
            if (readAttempted) return cachedText
            cachedText = runCatching {
                context.applicationContext.assets.open(ASSET_NAME).use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_BYTES) return@runCatching null
                        out.write(buffer, 0, read)
                    }
                    out.toString(Charsets.UTF_8.name()).takeIf { it.isNotEmpty() }
                }
            }.getOrNull()
            readAttempted = true
            return cachedText
        }
    }

    /**
     * Drops the cached seed text under memory pressure. The
     * text is reconstructible from the asset, so releasing it
     * loses nothing: a caller already holding the string keeps
     * its own reference, and the next [read] re-reads the asset
     * instead of serving a stale null. Synchronized with [read]
     * so a release can never interleave with a read and leave
     * readAttempted standing over a dropped text.
     */
    fun releaseCachedText() {
        synchronized(this) {
            cachedText = null
            readAttempted = false
        }
    }
}
