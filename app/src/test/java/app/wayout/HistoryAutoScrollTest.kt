package app.wayout

import app.wayout.HistoryAutoScroll.Follow
import app.wayout.HistoryAutoScroll.Glide
import app.wayout.HistoryAutoScroll.WindowShift
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    // Release: minFlingVelocity 100 in these cases, finger
    // velocity positive toward history.

    @Test
    fun smallNudgeReleaseWithNothingPendingStaysPut() {
        // Nudged up within the pin threshold and released,
        // slow or flinging: no entry landed under the
        // finger, so nothing snaps back or kills the fling.
        for (velocity in listOf(0f, 40f, 900f, -900f)) {
            assertEquals(
                Follow.NONE,
                HistoryAutoScroll.releaseAction(
                    pinned = true, followPending = false,
                    distancePx = 180, viewportPx = 1000,
                    animatorsEnabled = true,
                    fingerVelocityY = velocity,
                    minFlingVelocity = 100f,
                ),
            )
        }
    }

    @Test
    fun pendingEntryCatchesUpOnSlowOrCancelledRelease() {
        // Zero velocity covers the cancelled gesture, which
        // the system starts no fling for.
        for (velocity in listOf(0f, 40f, 100f)) {
            assertEquals(
                Follow.SMOOTH,
                HistoryAutoScroll.releaseAction(
                    pinned = true, followPending = true,
                    distancePx = 180, viewportPx = 1000,
                    animatorsEnabled = true,
                    fingerVelocityY = velocity,
                    minFlingVelocity = 100f,
                ),
            )
        }
    }

    @Test
    fun pendingEntryDroppedOnFlingTowardHistory() {
        assertEquals(
            Follow.NONE,
            HistoryAutoScroll.releaseAction(
                pinned = true, followPending = true,
                distancePx = 180, viewportPx = 1000,
                animatorsEnabled = true,
                fingerVelocityY = 900f,
                minFlingVelocity = 100f,
            ),
        )
    }

    @Test
    fun pendingEntryFollowsFlingTowardNewest() {
        assertEquals(
            Follow.SMOOTH,
            HistoryAutoScroll.releaseAction(
                pinned = true, followPending = true,
                distancePx = 180, viewportPx = 1000,
                animatorsEnabled = true,
                fingerVelocityY = -900f,
                minFlingVelocity = 100f,
            ),
        )
    }

    @Test
    fun pendingReleaseStillRespectsPinBurstAndAnimatorsOff() {
        assertEquals(
            Follow.NONE,
            HistoryAutoScroll.releaseAction(
                pinned = false, followPending = true,
                distancePx = 180, viewportPx = 1000,
                animatorsEnabled = true,
                fingerVelocityY = 0f,
                minFlingVelocity = 100f,
            ),
        )
        assertEquals(
            Follow.JUMP,
            HistoryAutoScroll.releaseAction(
                pinned = true, followPending = true,
                distancePx = 1400, viewportPx = 1000,
                animatorsEnabled = true,
                fingerVelocityY = 0f,
                minFlingVelocity = 100f,
            ),
        )
        assertEquals(
            Follow.JUMP,
            HistoryAutoScroll.releaseAction(
                pinned = true, followPending = true,
                distancePx = 180, viewportPx = 1000,
                animatorsEnabled = false,
                fingerVelocityY = 0f,
                minFlingVelocity = 100f,
            ),
        )
    }

    // Glide endings: target 2000, last position 1500 unless
    // the case says otherwise.

    @Test
    fun glideContinuesTowardTargetAndLandsAtBottom() {
        assertEquals(
            Glide.CONTINUE,
            HistoryAutoScroll.glideEvent(
                scrollY = 1600, targetY = 2000, lastY = 1500,
                distancePx = 400, superseded = false,
            ),
        )
        assertEquals(
            Glide.LANDED,
            HistoryAutoScroll.glideEvent(
                scrollY = 2000, targetY = 2000, lastY = 1900,
                distancePx = 0, superseded = false,
            ),
        )
        // Viewport grew under the glide: bottom reached
        // before the old target is still landed.
        assertEquals(
            Glide.LANDED,
            HistoryAutoScroll.glideEvent(
                scrollY = 1700, targetY = 2000, lastY = 1600,
                distancePx = 1, superseded = false,
            ),
        )
    }

    @Test
    fun glideLandingShortOfGrownBottomEndsAndRefollows() {
        // An entry landed mid-glide: target reached, bottom
        // one row further. Sticking here froze the pin.
        assertEquals(
            Glide.LANDED_SHORT,
            HistoryAutoScroll.glideEvent(
                scrollY = 2000, targetY = 2000, lastY = 1900,
                distancePx = 180, superseded = false,
            ),
        )
    }

    @Test
    fun movingAgainstGlideHandsPositionToReader() {
        assertEquals(
            Glide.INTERRUPTED,
            HistoryAutoScroll.glideEvent(
                scrollY = 1200, targetY = 2000, lastY = 1500,
                distancePx = 800, superseded = false,
            ),
        )
    }

    @Test
    fun supersededGlideDrainsToOldTargetThenEnds() {
        // Jumped to the bottom at 2180, old target 2000: the
        // draining scroller pulls up toward it, and reaching
        // it is the ending that lands back on the bottom.
        assertEquals(
            Glide.CONTINUE,
            HistoryAutoScroll.glideEvent(
                scrollY = 2100, targetY = 2000, lastY = 2180,
                distancePx = 80, superseded = true,
            ),
        )
        assertEquals(
            Glide.SUPERSEDED_DRAINED,
            HistoryAutoScroll.glideEvent(
                scrollY = 2000, targetY = 2000, lastY = 2050,
                distancePx = 180, superseded = true,
            ),
        )
        // Moving down again during the drain is the reader.
        assertEquals(
            Glide.INTERRUPTED,
            HistoryAutoScroll.glideEvent(
                scrollY = 2150, targetY = 2000, lastY = 2100,
                distancePx = 30, superseded = true,
            ),
        )
    }

    // Window slide at the history cap.

    @Test
    fun appendOnlyDropsNothing() {
        assertEquals(
            WindowShift(drop = 0, appendFrom = 3),
            HistoryAutoScroll.windowShift(
                listOf("a", "b", "c"), listOf("a", "b", "c", "d"),
            ),
        )
        assertEquals(
            WindowShift(drop = 0, appendFrom = 0),
            HistoryAutoScroll.windowShift(emptyList(), listOf("a")),
        )
    }

    @Test
    fun capSlideDropsOldestAndAppendsNewest() {
        // Size stays at the cap: one out, one in. A burst
        // slides by the whole burst.
        assertEquals(
            WindowShift(drop = 1, appendFrom = 2),
            HistoryAutoScroll.windowShift(
                listOf("a", "b", "c"), listOf("b", "c", "d"),
            ),
        )
        assertEquals(
            WindowShift(drop = 2, appendFrom = 2),
            HistoryAutoScroll.windowShift(
                listOf("a", "b", "c", "d"), listOf("c", "d", "e", "f"),
            ),
        )
    }

    @Test
    fun unalignedListsRebuild() {
        // Cleared history, a fresh session, and a truncated
        // prefix never line up by dropping.
        assertNull(
            HistoryAutoScroll.windowShift(listOf("a", "b"), emptyList()),
        )
        assertNull(
            HistoryAutoScroll.windowShift(
                listOf("a", "b", "c"), listOf("x", "y"),
            ),
        )
        assertNull(
            HistoryAutoScroll.windowShift(
                listOf("a", "b", "c"), listOf("a", "b"),
            ),
        )
    }
}
