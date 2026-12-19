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
}
