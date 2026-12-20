// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.HistoryAutoScroll.Follow
import app.wayout.HistoryAutoScroll.FollowRequest
import app.wayout.HistoryAutoScroll.Glide
import app.wayout.HistoryAutoScroll.WindowShift
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * History autoscroll invariants. Near bottom: content
 * fitting whole is pinned, the boundary is exactly one
 * threshold of slack, and max scroll never goes negative.
 * Follow decision: a pinned reader glides within one
 * viewport and lands directly past it, a reader up in
 * history is never yanked, and a finger on the list owns
 * the position. Pending release: entries arriving while
 * touching catch up or drop by fling direction, still
 * respecting pin, burst, and animators-off. Glide: it
 * continues to its target, ends and refollows when the
 * bottom grows past it, hands over when the reader moves
 * against it, and a superseded glide drains to its old
 * target first. List shape: append-only drops nothing, a
 * cap slide drops the oldest, unaligned lists rebuild.
 * Resize and requests: width, height, or both count as a
 * resize, same size owes no follow, and a plain request
 * never erases a waiting release velocity while a release
 * request sets and replaces it.
 */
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

    // Viewport resize: either dimension owes a follow.

    @Test
    fun widthOnlyResizeCounts() {
        // A split-screen divider dragged sideways rewraps
        // every row and moves the bottom: same follow as a
        // height change, in both directions.
        assertTrue(
            HistoryAutoScroll.viewportResized(
                oldWidthPx = 1000, oldHeightPx = 800,
                newWidthPx = 600, newHeightPx = 800,
            ),
        )
        assertTrue(
            HistoryAutoScroll.viewportResized(
                oldWidthPx = 600, oldHeightPx = 800,
                newWidthPx = 1000, newHeightPx = 800,
            ),
        )
    }

    @Test
    fun heightOnlyAndBothDimensionsCount() {
        assertTrue(
            HistoryAutoScroll.viewportResized(1000, 800, 1000, 1200),
        )
        assertTrue(
            HistoryAutoScroll.viewportResized(1000, 800, 1200, 600),
        )
    }

    @Test
    fun sameSizeOwesNoFollow() {
        // Moving without resizing, and the settled layout
        // pass after a resize, change nothing.
        assertFalse(
            HistoryAutoScroll.viewportResized(1000, 800, 1000, 800),
        )
    }

    // Coalescing follow requests waiting on layout.

    @Test
    fun plainRequestNeverErasesWaitingReleaseVelocity() {
        // The release flung toward history and its judgement
        // is waiting on layout; a new entry's plain request
        // coalescing on top must keep the velocity, or the
        // follow snaps back and kills the fling.
        val merged = HistoryAutoScroll.coalesceFollow(
            waiting = FollowRequest(instant = false, releaseVelocityY = 900f),
            incoming = FollowRequest(instant = false, releaseVelocityY = null),
        )
        assertEquals(900f, merged.releaseVelocityY)
        assertFalse(merged.instant)
        // Same for an instant plain request, a resize: the
        // velocity survives and instant sticks.
        val resized = HistoryAutoScroll.coalesceFollow(
            waiting = FollowRequest(instant = false, releaseVelocityY = -900f),
            incoming = FollowRequest(instant = true, releaseVelocityY = null),
        )
        assertEquals(-900f, resized.releaseVelocityY)
        assertTrue(resized.instant)
    }

    @Test
    fun releaseRequestSetsAndReplacesVelocity() {
        // A release landing on a waiting plain request
        // brings its velocity with it.
        val merged = HistoryAutoScroll.coalesceFollow(
            waiting = FollowRequest(instant = true, releaseVelocityY = null),
            incoming = FollowRequest(instant = false, releaseVelocityY = 40f),
        )
        assertEquals(40f, merged.releaseVelocityY)
        assertTrue(merged.instant)
        // Two releases: the reader's newest ending wins.
        val replaced = HistoryAutoScroll.coalesceFollow(
            waiting = FollowRequest(instant = false, releaseVelocityY = 900f),
            incoming = FollowRequest(instant = false, releaseVelocityY = 0f),
        )
        assertEquals(0f, replaced.releaseVelocityY)
    }

    @Test
    fun plainRequestsAndNoWaitingRequest() {
        val merged = HistoryAutoScroll.coalesceFollow(
            waiting = FollowRequest(instant = false, releaseVelocityY = null),
            incoming = FollowRequest(instant = true, releaseVelocityY = null),
        )
        assertEquals(FollowRequest(instant = true, releaseVelocityY = null), merged)
        val incoming = FollowRequest(instant = false, releaseVelocityY = 900f)
        assertEquals(incoming, HistoryAutoScroll.coalesceFollow(null, incoming))
    }
}
