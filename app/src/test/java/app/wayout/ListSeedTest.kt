// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.proxy.ListSeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seed list invariants. Cache priority: a fresh cache wins
 * and the seed is never consulted, a stale cache still
 * serves the connect with a refresh queued after it, and
 * exactly max age is still fresh. No cache: the fetch goes
 * first with the seed behind it under a shorter deadline,
 * no seed keeps the full fetch deadline, and a tiny seed
 * is no seed. Usability: the floor boundaries hold and
 * only distinct parseable configs count toward it. Recovery:
 * an old tiny cache does not beat a fresh seed, and the
 * stale-cache recovery decision table holds per state.
 * The same floor and size cap are enforced at build time
 * by scripts/verify-apk.sh on the shipped seed asset.
 */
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

    private fun links(count: Int): String =
        (1..count).joinToString("\n") { "trojan://pass$it@example.com:443#Exit$it" }

    @Test
    fun usableBodyCountsDistinctParseableOnly() {
        // Duplicates and junk never inflate a body past the
        // floor: a thousand copies of one config, and 999
        // distinct configs padded with junk, are not lists.
        val one = "trojan://pass1@example.com:443#Exit1"
        assertFalse(
            ListSeed.isUsableListBody((1..1_000).joinToString("\n") { one }),
        )
        val junk = (1..5_000).joinToString("\n") {
            "trojan://pass@bad_host!.example:443#junk$it"
        }
        assertFalse(
            ListSeed.isUsableListBody(
                links(ListSeed.MIN_USABLE_CONFIGS - 1) + "\n" + junk +
                    "\n" + links(ListSeed.MIN_USABLE_CONFIGS - 1),
            ),
        )
        // Exactly the floor of distinct parseable configs is
        // a list, junk ahead of it notwithstanding.
        assertTrue(
            ListSeed.isUsableListBody(
                junk + "\n" + links(ListSeed.MIN_USABLE_CONFIGS),
            ),
        )
        assertFalse(ListSeed.isUsableListBody(""))
        assertFalse(ListSeed.isUsableListBody(junk))
    }

    @Test
    fun staleCacheRecoveryDecisionTable() {
        // The whole table: recovery fires in exactly one
        // shape, a stale-cache list whose round proved zero,
        // no sole pick, not yet recovered this connect.
        // Every other combination of source, zero, sole and
        // already-recovered keeps the current list.
        for (source in ListSeed.Source.entries) {
            for (zeroProved in listOf(false, true)) {
                for (solePick in listOf(false, true)) {
                    for (alreadyRecovered in listOf(false, true)) {
                        val expected =
                            if (source == ListSeed.Source.STALE_CACHE &&
                                zeroProved && !solePick && !alreadyRecovered
                            ) {
                                ListSeed.StaleRecovery.DOWNLOAD_THEN_SEED
                            } else {
                                ListSeed.StaleRecovery.NONE
                            }
                        assertEquals(
                            "source=$source zero=$zeroProved " +
                                "sole=$solePick recovered=$alreadyRecovered",
                            expected,
                            ListSeed.staleCacheRecovery(
                                source, zeroProved, solePick, alreadyRecovered,
                            ),
                        )
                    }
                }
            }
        }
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
