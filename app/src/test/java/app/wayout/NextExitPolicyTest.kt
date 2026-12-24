// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.NextExitPolicy
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Next exit randomization: recent exits and their data
 * centers are deprioritized, tiers relax for tiny pools,
 * and the winner among equals is uniform random under a
 * seeded source, never list order or fastest first.
 */
class NextExitPolicyTest {

    private data class Cand(val raw: String, val dc: String)

    private fun choose(
        candidates: List<Cand>,
        recent: NextExitPolicy.RecentExits,
        current: Cand? = null,
        differentDc: Boolean = true,
        seed: Int = 42,
    ): Cand? = NextExitPolicy.choose(
        candidates = candidates,
        rawOf = { it.raw },
        dataCenterOf = { it.dc },
        currentRaw = current?.raw,
        currentDataCenter = current?.dc,
        recent = recent,
        differentDataCenter = differentDc,
        random = Random(seed),
    )

    @Test
    fun recentExitsAndTheirDataCentersAreAvoided() {
        val recent = NextExitPolicy.RecentExits()
        recent.record("a", "dc1")
        recent.record("b", "dc2")
        val pool = listOf(
            Cand("a", "dc1"), Cand("b", "dc2"),
            Cand("c", "dc1"), Cand("d", "dc3"), Cand("e", "dc4"),
        )
        repeat(50) { seed ->
            val picked = choose(pool, recent, Cand("b", "dc2"), seed = seed)
            assertTrue(picked!!.raw in setOf("d", "e"))
        }
    }

    @Test
    fun successivePressesDoNotCycleTheSameSet() {
        // Simulate presses over a country-sized pool: each
        // winner becomes current and recent, the next press
        // must leave the recent window while fresh remain.
        val pool = (1..20).map { Cand("r$it", "dc$it") }
        val recent = NextExitPolicy.RecentExits()
        var current = pool.first()
        recent.record(current.raw, current.dc)
        val seen = mutableListOf(current.raw)
        repeat(12) { press ->
            val next = choose(pool, recent, current, seed = 100 + press)!!
            assertNotEquals(current.raw, next.raw)
            assertTrue(
                "press $press repeated recent ${next.raw}",
                next.raw !in seen.takeLast(NextExitPolicy.RECENT_CAPACITY),
            )
            seen.add(next.raw)
            recent.record(next.raw, next.dc)
            current = next
        }
        // Past the 8-deep window the oldest may return;
        // inside it, never (asserted per press above).
        assertTrue(seen.distinct().size >= 12)
    }

    @Test
    fun tinyPoolRelaxesTiersInsteadOfDeadEnding() {
        val recent = NextExitPolicy.RecentExits()
        recent.record("a", "dc1")
        recent.record("b", "dc1")
        val pool = listOf(Cand("a", "dc1"), Cand("b", "dc1"))
        // Everything is recent and same data center: still
        // switches to the other one.
        assertEquals("a", choose(pool, recent, Cand("b", "dc1"))!!.raw)
        // One-candidate pool returns it.
        assertEquals(
            "a",
            choose(listOf(Cand("a", "dc1")), recent, Cand("a", "dc1"))!!.raw,
        )
        assertNull(choose(emptyList(), recent))
    }

    @Test
    fun winnerIsUniformNotFirstOrFastest() {
        val proven = listOf("fast", "mid", "slow", "slower")
        val counts = proven.associateWith { 0 }.toMutableMap()
        val random = Random(7)
        repeat(4000) {
            val winner = NextExitPolicy.chooseProven(proven, random)!!
            counts[winner] = counts.getValue(winner) + 1
        }
        // Uniform within a generous band; first/fastest
        // always winning would put 4000 on one entry.
        for ((name, count) in counts) {
            assertTrue("$name count $count", count in 800..1200)
        }
        assertNull(NextExitPolicy.chooseProven(emptyList<String>(), random))
    }

    @Test
    fun seededChoiceIsDeterministic() {
        val pool = (1..10).map { Cand("r$it", "dc$it") }
        val recent = NextExitPolicy.RecentExits()
        val first = choose(pool, recent, seed = 99)
        val second = choose(pool, recent, seed = 99)
        assertEquals(first, second)
    }

    @Test
    fun recentMemoryIsBoundedAndDeduplicates() {
        val recent = NextExitPolicy.RecentExits(capacity = 3)
        recent.record("a", "dc1")
        recent.record("b", "dc2")
        recent.record("a", "dc1")
        assertEquals(2, recent.size())
        recent.record("c", "dc3")
        recent.record("d", "dc4")
        assertEquals(3, recent.size())
        assertTrue(!recent.isRecent("b"))
        assertTrue(recent.isRecent("a"))
    }
}
