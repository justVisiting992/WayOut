package app.wayout

import app.wayout.engine.DeadMemoryGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
