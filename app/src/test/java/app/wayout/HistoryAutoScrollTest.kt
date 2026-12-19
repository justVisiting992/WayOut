package app.wayout

import app.wayout.HistoryAutoScroll.Follow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryAutoScrollTest {

    @Test
    fun contentFittingWholeIsNearBottom() {
        assertTrue(HistoryAutoScroll.isNearBottom(0, 1000, 800, 96))
        assertTrue(HistoryAutoScroll.isNearBottom(0, 1000, 1000, 96))
    }

    @Test
    fun nearBottomBoundaryIsOneThresholdOfSlack() {
        // Content 2000, viewport 1000, threshold 96: pinned
        // from scrollY 904 up, reading history below that.
        assertTrue(HistoryAutoScroll.isNearBottom(1000, 1000, 2000, 96))
        assertTrue(HistoryAutoScroll.isNearBottom(904, 1000, 2000, 96))
        assertFalse(HistoryAutoScroll.isNearBottom(903, 1000, 2000, 96))
        assertFalse(HistoryAutoScroll.isNearBottom(0, 1000, 2000, 96))
    }

    @Test
    fun maxScrollNeverNegative() {
        assertEquals(1000, HistoryAutoScroll.maxScroll(1000, 2000))
        assertEquals(0, HistoryAutoScroll.maxScroll(1000, 800))
    }

    @Test
    fun pinnedReaderGlidesToNewestWithinOneViewport() {
        assertEquals(
            Follow.SMOOTH,
            HistoryAutoScroll.followAction(
                pinned = true, touching = false,
                distancePx = 180, viewportPx = 1000,
                animatorsEnabled = true,
            ),
        )
    }

    @Test
    fun burstBeyondOneViewportLandsDirectly() {
        // The 2026-12-19 shape: several entries land at once
        // and the newest is more than a screen below the fold.
        assertEquals(
            Follow.JUMP,
            HistoryAutoScroll.followAction(
                pinned = true, touching = false,
                distancePx = 1400, viewportPx = 1000,
                animatorsEnabled = true,
            ),
        )
    }

    @Test
    fun readerInHistoryIsNeverYanked() {
        assertEquals(
            Follow.NONE,
            HistoryAutoScroll.followAction(
                pinned = false, touching = false,
                distancePx = 180, viewportPx = 1000,
                animatorsEnabled = true,
            ),
        )
    }

    @Test
    fun fingerOnTheListOwnsThePosition() {
        assertEquals(
            Follow.NONE,
            HistoryAutoScroll.followAction(
                pinned = true, touching = true,
                distancePx = 180, viewportPx = 1000,
                animatorsEnabled = true,
            ),
        )
    }

    @Test
    fun alreadyAtNewestAndAnimatorsOff() {
        assertEquals(
            Follow.NONE,
            HistoryAutoScroll.followAction(
                pinned = true, touching = false,
                distancePx = 0, viewportPx = 1000,
                animatorsEnabled = true,
            ),
        )
        assertEquals(
            Follow.JUMP,
            HistoryAutoScroll.followAction(
                pinned = true, touching = false,
                distancePx = 180, viewportPx = 1000,
                animatorsEnabled = false,
            ),
        )
    }
}
