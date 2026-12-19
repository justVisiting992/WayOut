package app.wayout

import app.wayout.proxy.ListSeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListSeedTest {

    private val maxAge = 12L * 60 * 60 * 1000

    @Test
    fun freshCacheWinsSeedNeverConsulted() {
        val plan = ListSeed.plan(
            cacheUsable = true, cacheAgeMs = 60_000,
            cacheMaxAgeMs = maxAge, seedUsable = true,
        )
        assertTrue(plan.useCache)
        assertFalse(plan.tryFetchFirst)
        assertFalse(plan.seedFallback)
        assertFalse(plan.queueRefreshAfterConnect)
    }

    @Test
    fun staleCacheWinsSeedNeverConsulted() {
        val plan = ListSeed.plan(
            cacheUsable = true, cacheAgeMs = maxAge + 1,
            cacheMaxAgeMs = maxAge, seedUsable = true,
        )
        assertTrue(plan.useCache)
        assertFalse(plan.tryFetchFirst)
        assertFalse(plan.seedFallback)
        assertTrue(plan.queueRefreshAfterConnect)
    }

    @Test
    fun cacheAtExactMaxAgeIsFresh() {
        val plan = ListSeed.plan(
            cacheUsable = true, cacheAgeMs = maxAge,
            cacheMaxAgeMs = maxAge, seedUsable = true,
        )
        assertTrue(plan.useCache)
        assertFalse(plan.queueRefreshAfterConnect)
    }

    @Test
    fun noCacheFetchesFirstSeedBehindIt() {
        val plan = ListSeed.plan(
            cacheUsable = false, cacheAgeMs = Long.MAX_VALUE,
            cacheMaxAgeMs = maxAge, seedUsable = true,
        )
        assertFalse(plan.useCache)
        assertTrue(plan.tryFetchFirst)
        assertTrue(plan.seedFallback)
        assertTrue(plan.queueRefreshAfterConnect)
        assertEquals(ListSeed.FETCH_TIMEOUT_WITH_SEED_MS, plan.fetchTimeoutMs)
    }

    @Test
    fun noCacheNoSeedKeepsFullFetchDeadline() {
        val plan = ListSeed.plan(
            cacheUsable = false, cacheAgeMs = Long.MAX_VALUE,
            cacheMaxAgeMs = maxAge, seedUsable = false,
        )
        assertFalse(plan.useCache)
        assertTrue(plan.tryFetchFirst)
        assertFalse(plan.seedFallback)
        assertFalse(plan.queueRefreshAfterConnect)
        assertEquals(ListSeed.FETCH_TIMEOUT_WITHOUT_SEED_MS, plan.fetchTimeoutMs)
    }

    @Test
    fun seedFetchBoundIsShorterThanNoSeedBound() {
        assertTrue(
            ListSeed.FETCH_TIMEOUT_WITH_SEED_MS <
                ListSeed.FETCH_TIMEOUT_WITHOUT_SEED_MS,
        )
    }

    @Test
    fun usableListFloorBoundaries() {
        // One parseable config is a config, not a list. The
        // floor is the same 1,000 fetch-cores.sh refuses to
        // ship a seed below; the real list carries 13,092.
        assertFalse(ListSeed.isUsableList(0))
        assertFalse(ListSeed.isUsableList(1))
        assertFalse(ListSeed.isUsableList(ListSeed.MIN_USABLE_CONFIGS - 1))
        assertTrue(ListSeed.isUsableList(ListSeed.MIN_USABLE_CONFIGS))
        assertTrue(ListSeed.isUsableList(13_092))
    }

    @Test
    fun oldTinyCacheDoesNotBeatFreshSeed() {
        // A fresh tiny cache once counted as usable, so the
        // seed was never consulted and no refresh queued for
        // the whole fresh window. Under the floor it takes
        // the no-cache road: fetch first, seed behind it.
        val plan = ListSeed.plan(
            cacheUsable = ListSeed.isUsableList(1),
            cacheAgeMs = 60_000,
            cacheMaxAgeMs = maxAge,
            seedUsable = ListSeed.isUsableList(13_092),
        )
        assertFalse(plan.useCache)
        assertTrue(plan.tryFetchFirst)
        assertTrue(plan.seedFallback)
        assertTrue(plan.queueRefreshAfterConnect)
    }

    @Test
    fun tinySeedIsNoSeed() {
        // A seed under the floor neither shortens the fetch
        // bound nor serves as the fallback.
        val plan = ListSeed.plan(
            cacheUsable = false,
            cacheAgeMs = Long.MAX_VALUE,
            cacheMaxAgeMs = maxAge,
            seedUsable = ListSeed.isUsableList(ListSeed.MIN_USABLE_CONFIGS - 1),
        )
        assertFalse(plan.seedFallback)
        assertEquals(ListSeed.FETCH_TIMEOUT_WITHOUT_SEED_MS, plan.fetchTimeoutMs)
    }
}
