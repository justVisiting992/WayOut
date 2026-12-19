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
 * existing usable cache always wins, fresh or stale,
 * exactly as before this seed existed. The seed is read
 * only when no usable cache exists. Even then the live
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
     * existed. Parseability is the caller's check, with
     * the same parser the cache and the download pass.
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
}
