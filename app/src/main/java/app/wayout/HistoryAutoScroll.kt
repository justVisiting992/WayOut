// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

/**
 * The Session steps sheet auto-scroll decisions, pure so the
 * burst and race cases are unit-tested: the sheet stays
 * pinned to the newest entry while the reader is at or near
 * the bottom, and a reader who scrolled up into history is
 * never yanked down by a new entry landing.
 *
 * The pinned state is tracked from the reader's own scroll
 * position, never recomputed after appending: a burst of
 * entries landing between two refreshes grows the content
 * past any near-bottom threshold before the check runs, so
 * measuring after the append unpins a reader who never
 * moved (2026-12-19 screenshot: three entries in one second,
 * then four, and the sheet stopped following for good).
 */
// File map: pin judgement (isNearBottom, followAction),
// resize and coalescing of one waiting follow, release
// judgement, glide endings, rendered-window shift. Pure
// decisions only: MainActivity owns views, flags and the
// actual scroll, and feeds this object measured facts.
// Pin invariant: pinned is the reader's position before an
// append, never a measurement after it.
object HistoryAutoScroll {

    enum class Follow { NONE, SMOOTH, JUMP }

    /** The furthest the sheet can scroll for this content. */
    fun maxScroll(viewportPx: Int, contentPx: Int): Int =
        (contentPx - viewportPx).coerceAtLeast(0)

    /**
     * True when the reader sits at or near the bottom: the
     * content fits whole, or the gap below the fold is within
     * [thresholdPx]. One row of slack, so a reader who nudged
     * up a little still follows, and a reader a screen into
     * history does not.
     */
    fun isNearBottom(
        scrollY: Int,
        viewportPx: Int,
        contentPx: Int,
        thresholdPx: Int,
    ): Boolean {
        if (contentPx <= viewportPx) return true
        return scrollY + viewportPx >= contentPx - thresholdPx
    }

    /**
     * What a newly landed entry may do to the scroll position.
     * Unpinned or a finger on the list: nothing, the reader
     * owns the position. Pinned and the newest entry is within
     * one viewport: glide to it. Pinned but further (a burst,
     * the sheet just opened, the window resized): land on it
     * directly, a long smooth scroll across screens stutters
     * and reads as the list running away. Animators off always
     * lands directly, as everywhere else in the app.
     */
    fun followAction(
        pinned: Boolean,
        touching: Boolean,
        distancePx: Int,
        viewportPx: Int,
        animatorsEnabled: Boolean,
    ): Follow {
        if (!pinned || touching || distancePx <= 0) return Follow.NONE
        if (!animatorsEnabled || distancePx > viewportPx) return Follow.JUMP
        return Follow.SMOOTH
    }

    /**
     * True when the viewport changed size, in either
     * dimension. A width-only resize (a split-screen divider
     * dragged sideways, a fold opening) rewraps every row
     * and moves the bottom just as a height change does, so
     * a pinned reader is owed the same follow; judging only
     * the height left them stranded above the newest entry.
     * Moving without resizing owes nothing.
     */
    fun viewportResized(
        oldWidthPx: Int,
        oldHeightPx: Int,
        newWidthPx: Int,
        newHeightPx: Int,
    ): Boolean = oldWidthPx != newWidthPx || oldHeightPx != newHeightPx

    /**
     * One follow waiting for the layout pass that measures
     * the new rows. [instant] lands directly instead of
     * gliding; [releaseVelocityY] carries a release that
     * owed a catch up, judged by [releaseAction], or null
     * for a plain follow judged by [followAction].
     */
    data class FollowRequest(
        val instant: Boolean,
        val releaseVelocityY: Float?,
    )

    /**
     * Two follow requests coalesced into the one judgement
     * that runs after layout. Instant sticks from either
     * request. A waiting release velocity is never erased
     * by a later plain request (a new entry, a resize, a
     * glide landing short): erasing it turned the release
     * judgement into a plain follow, which snapped back to
     * the bottom and killed a fling toward history the
     * release had already decided to leave alone. A later
     * release replaces an earlier one, the reader's newest
     * ending wins.
     */
    fun coalesceFollow(
        waiting: FollowRequest?,
        incoming: FollowRequest,
    ): FollowRequest {
        if (waiting == null) return incoming
        return FollowRequest(
            instant = waiting.instant || incoming.instant,
            releaseVelocityY = incoming.releaseVelocityY
                ?: waiting.releaseVelocityY,
        )
    }

    /**
     * What releasing the list may do. Only an entry that
     * landed while the finger held the list is owed a catch
     * up: a plain nudge up within the pin threshold, released
     * with nothing new below, stays where the reader put it,
     * and a fling toward history is the reader leaving, so
     * the catch up is dropped instead of snapping back to
     * the bottom and killing the fling. [fingerVelocityY] is
     * the finger's own velocity, positive moving down the
     * screen toward history, the ScrollView.fling sign. A
     * fling toward the newest entry and a slow release both
     * catch up; a cancelled gesture passes zero velocity,
     * because the system starts no fling for it. The caller
     * clears its pending flag either way.
     */
    fun releaseAction(
        pinned: Boolean,
        followPending: Boolean,
        distancePx: Int,
        viewportPx: Int,
        animatorsEnabled: Boolean,
        fingerVelocityY: Float,
        minFlingVelocity: Float,
    ): Follow {
        if (!followPending) return Follow.NONE
        if (fingerVelocityY > minFlingVelocity) return Follow.NONE
        return followAction(
            pinned = pinned,
            touching = false,
            distancePx = distancePx,
            viewportPx = viewportPx,
            animatorsEnabled = animatorsEnabled,
        )
    }

    enum class Glide {
        /** Still travelling toward the target: pin stays frozen. */
        CONTINUE,

        /** At the bottom: the glide is done, pin is live again. */
        LANDED,

        /**
         * Reached the target but the bottom grew past it (an
         * entry landed mid-glide after the last follow check):
         * the glide is done and a fresh follow is owed, or the
         * auto-scrolling flag would stick and freeze the pin.
         */
        LANDED_SHORT,

        /**
         * Moved against the glide: someone else owns the
         * position now (wheel, keyboard, accessibility, a
         * layout jump the scroller pulled back). The glide is
         * done and this position is the reader's, so the pin
         * is recomputed from it instead of staying frozen
         * while the reader sits in history.
         */
        INTERRUPTED,

        /**
         * A jump superseded the glide while its scroller was
         * still draining toward the old target (animators
         * turned off mid-glide is the road here, since a jump
         * cannot abort a ScrollView scroller), and the drain
         * has reached that target: a fresh follow lands back
         * on the bottom for good.
         */
        SUPERSEDED_DRAINED,
    }

    /**
     * One scroll change while our own glide owns the list.
     * The glide only ever moves down toward [targetY], so
     * reaching the target short of the bottom and moving
     * back up are both endings, never positions to freeze
     * the pin on. [superseded] marks the draining scroller
     * after a jump: it only ever moves up toward the old
     * target, and moving down again is the reader.
     */
    fun glideEvent(
        scrollY: Int,
        targetY: Int,
        lastY: Int,
        distancePx: Int,
        superseded: Boolean,
    ): Glide {
        if (superseded) {
            if (scrollY > lastY) return Glide.INTERRUPTED
            if (scrollY <= targetY + 1) return Glide.SUPERSEDED_DRAINED
            return Glide.CONTINUE
        }
        if (distancePx <= 1) return Glide.LANDED
        if (scrollY >= targetY) return Glide.LANDED_SHORT
        if (scrollY < lastY) return Glide.INTERRUPTED
        return Glide.CONTINUE
    }

    /** Rows to drop from the top and the first row to append. */
    data class WindowShift(val drop: Int, val appendFrom: Int)

    /**
     * How the rendered rows become [steps] by dropping a
     * prefix and appending a suffix, or null when no prefix
     * drop lines the two up and a full rebuild is the only
     * honest road (history cleared, a fresh session). The
     * bounded history window sliding at its cap is the case
     * that matters: size stays at the cap, the oldest rows
     * leave and new ones land, and dropping plus appending
     * keeps every surviving row view in place instead of
     * rebuilding the whole list under the reader. The
     * largest overlap wins, so an append-only update drops
     * nothing. Steps carry their timestamps, so equal steps
     * are the same step, never a coincidence to line up on.
     */
    fun <T> windowShift(rendered: List<T>, steps: List<T>): WindowShift? {
        if (rendered.isEmpty()) return WindowShift(drop = 0, appendFrom = 0)
        for (drop in 0 until rendered.size) {
            val overlap = rendered.size - drop
            if (overlap > steps.size) continue
            if (rendered.subList(drop, rendered.size) ==
                steps.subList(0, overlap)
            ) {
                return WindowShift(drop = drop, appendFrom = overlap)
            }
        }
        return null
    }
}
