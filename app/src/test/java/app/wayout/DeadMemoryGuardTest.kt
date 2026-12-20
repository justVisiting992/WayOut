// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.DeadMemoryGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Outage cluster guard invariants: an all-fail round of at
 * least 5 distinct configs brands nobody dead, because that
 * shape reads as a road outage, not five dead exits. Under
 * 5, or with even one proved chain (a country rejection
 * still proves traffic crossed), failures brand as before.
 * A cancelled round brands nobody.
 */
class DeadMemoryGuardTest {

    @Test
    fun allFailRoundOfFiveBrandsNobody() {
        assertFalse(
            DeadMemoryGuard.shouldBrandFailures(
                distinctTested = 5, proved = 0,
                distinctFailed = 5, cancelled = false,
            ),
        )
        assertFalse(
            DeadMemoryGuard.shouldBrandFailures(
                distinctTested = 15, proved = 0,
                distinctFailed = 15, cancelled = false,
            ),
        )
    }

    @Test
    fun allFailRoundUnderFiveBrandsAsBefore() {
        assertTrue(
            DeadMemoryGuard.shouldBrandFailures(
                distinctTested = 4, proved = 0,
                distinctFailed = 4, cancelled = false,
            ),
        )
        assertTrue(
            DeadMemoryGuard.shouldBrandFailures(
                distinctTested = 1, proved = 0,
                distinctFailed = 1, cancelled = false,
            ),
        )
    }

    @Test
    fun oneSuccessBrandsFailuresAsBefore() {
        assertTrue(
            DeadMemoryGuard.shouldBrandFailures(
                distinctTested = 15, proved = 1,
                distinctFailed = 14, cancelled = false,
            ),
        )
        // A country rejection still proves the chain
        // carried traffic, so it counts as proved.
        assertTrue(
            DeadMemoryGuard.shouldBrandFailures(
                distinctTested = 15, proved = 3,
                distinctFailed = 12, cancelled = false,
            ),
        )
    }

    @Test
    fun cancelledRoundBrandsNobody() {
        assertFalse(
            DeadMemoryGuard.shouldBrandFailures(
                distinctTested = 15, proved = 0,
                distinctFailed = 15, cancelled = true,
            ),
        )
        assertFalse(
            DeadMemoryGuard.shouldBrandFailures(
                distinctTested = 15, proved = 1,
                distinctFailed = 14, cancelled = true,
            ),
        )
    }
}
