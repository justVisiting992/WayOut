// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import kotlin.random.Random

/**
 * Next-exit randomization policy, pure and seeded-testable.
 *
 * Audit 2026-12-25: selection already sampled and shuffled,
 * yet Next exit felt constant-order. The effective set was
 * tiny and speed-biased: four ready spares filled by fastest
 * completion, drained one by one, then a checked batch whose
 * first answering (fastest) candidate always won. The same
 * fast nodes therefore recurred in a familiar cycle, in Auto
 * and in a country pool alike.
 *
 * This policy is the founded-shape fix, no new probing:
 * remember the last few served exits and prefer candidates
 * that are neither a recent exit nor on a recent data
 * center, relaxing tier by tier only when the pool is too
 * small to honor the preference. The winner among equals is
 * uniform random, never first, fastest or list order.
 * Cleanness stays display-only and never enters selection;
 * star, pin and exact picks bypass this policy entirely in
 * Engine, as before.
 */
object NextExitPolicy {

    /** Served exits remembered for deprioritization. */
    const val RECENT_CAPACITY = 8

    data class RecentExit(val raw: String, val dataCenter: String)

    /**
     * Bounded most-recent-first memory of served exits.
     * Recording the same raw again moves it to the front;
     * the oldest falls off past [capacity]. Not internally
     * synchronized: Engine guards every access.
     */
    class RecentExits(capacity: Int = RECENT_CAPACITY) {
        private val capacity: Int = capacity.coerceAtLeast(1)
        private val entries = ArrayDeque<RecentExit>()

        fun record(raw: String, dataCenter: String) {
            entries.removeAll { it.raw == raw }
            entries.addFirst(RecentExit(raw, dataCenter))
            while (entries.size > capacity) entries.removeLast()
        }

        fun raws(): Set<String> = entries.map { it.raw }.toHashSet()

        fun dataCenters(): Set<String> =
            entries.map { it.dataCenter }
                .filter { it.isNotBlank() }.toHashSet()

        fun isRecent(raw: String): Boolean = entries.any { it.raw == raw }

        fun size(): Int = entries.size

        fun clear() = entries.clear()
    }

    /**
     * Uniform random pick from [candidates] honoring, in
     * relaxing tiers: not the current exit, not a recent
     * exit, not on a recent data center, and a different
     * data center than current when [differentDataCenter].
     * A tier is used only when it holds at least one
     * candidate, so a tiny pool (saved, subscription or a
     * small country) still switches instead of dead-ending,
     * and a one-candidate pool returns that candidate.
     */
    fun <T> choose(
        candidates: List<T>,
        rawOf: (T) -> String,
        dataCenterOf: (T) -> String,
        currentRaw: String?,
        currentDataCenter: String?,
        recent: RecentExits,
        differentDataCenter: Boolean,
        random: Random,
    ): T? {
        if (candidates.isEmpty()) return null
        // Duplicate raws are one exit, not extra weight in
        // the draw: the same fast node listed twice must
        // not win twice as often.
        val distinct = candidates.distinctBy { rawOf(it) }
        val recentRaws = recent.raws()
        val recentDcs = recent.dataCenters()
        fun notCurrent(c: T) = rawOf(c) != currentRaw
        fun freshRaw(c: T) = rawOf(c) !in recentRaws
        // A blank data center is unknown, not a place:
        // it neither matches a recent one nor counts as
        // the same center as a blank current.
        fun freshDc(c: T) = dataCenterOf(c).isBlank() ||
            dataCenterOf(c) !in recentDcs
        fun otherDc(c: T) = !differentDataCenter ||
            dataCenterOf(c).isBlank() ||
            currentDataCenter.isNullOrBlank() ||
            dataCenterOf(c) != currentDataCenter
        val tiers: List<(T) -> Boolean> = listOf(
            { c -> notCurrent(c) && freshRaw(c) && freshDc(c) && otherDc(c) },
            { c -> notCurrent(c) && freshRaw(c) && otherDc(c) },
            { c -> notCurrent(c) && freshRaw(c) },
            { c -> notCurrent(c) && otherDc(c) },
            { c -> notCurrent(c) },
            { true },
        )
        for (tier in tiers) {
            val pool = distinct.filter(tier)
            if (pool.isNotEmpty()) return pool[random.nextInt(pool.size)]
        }
        return null
    }

    /**
     * Uniform random winner among already-proven candidates,
     * with the same recency tiers as [choose]: duplicate raws
     * are one exit, the current and recent exits stand down
     * while a fresh proven candidate exists, and every tier
     * relaxes for a tiny pool. A caller that carries the
     * data center key road passes it too, and the tiers
     * then mirror [choose] whole: recent data centers
     * stand down, and a different data center than current
     * is preferred while [differentDataCenter] stands.
     * Without that road the data center reads blank,
     * unknown, and neither preference can bite.
     */
    fun <T> chooseProven(
        proven: List<T>,
        rawOf: (T) -> String,
        recent: RecentExits,
        currentRaw: String?,
        random: Random,
        dataCenterOf: ((T) -> String)? = null,
        currentDataCenter: String? = null,
        differentDataCenter: Boolean = false,
    ): T? {
        if (proven.isEmpty()) return null
        val distinct = proven.distinctBy { rawOf(it) }
        val recentRaws = recent.raws()
        val recentDcs = recent.dataCenters()
        fun dcOf(c: T): String = dataCenterOf?.invoke(c) ?: ""
        fun notCurrent(c: T) = rawOf(c) != currentRaw
        fun freshRaw(c: T) = rawOf(c) !in recentRaws
        // A blank data center is unknown, not a place:
        // it neither matches a recent one nor counts as
        // the same center as a blank current.
        fun freshDc(c: T) = dcOf(c).isBlank() || dcOf(c) !in recentDcs
        fun otherDc(c: T) = !differentDataCenter ||
            dcOf(c).isBlank() ||
            currentDataCenter.isNullOrBlank() ||
            dcOf(c) != currentDataCenter
        val tiers: List<(T) -> Boolean> = listOf(
            { c -> notCurrent(c) && freshRaw(c) && freshDc(c) && otherDc(c) },
            { c -> notCurrent(c) && freshRaw(c) && otherDc(c) },
            { c -> notCurrent(c) && freshRaw(c) },
            { c -> notCurrent(c) && otherDc(c) },
            { c -> notCurrent(c) },
            { true },
        )
        for (tier in tiers) {
            val pool = distinct.filter(tier)
            if (pool.isNotEmpty()) return pool[random.nextInt(pool.size)]
        }
        return null
    }

    /**
     * Legacy shape for callers that carry no raw road: exact
     * duplicates collapse, but recency and raw identity
     * cannot be judged from the value alone. New callers use
     * the raw-aware overload above.
     */
    fun <T> chooseProven(proven: List<T>, random: Random): T? {
        val distinct = proven.distinct()
        return if (distinct.isEmpty()) {
            null
        } else {
            distinct[random.nextInt(distinct.size)]
        }
    }
}
