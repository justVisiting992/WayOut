package app.wayout

/**
 * The Session steps sheet auto-scroll decision, pure so the
 * burst case is unit-tested: the sheet stays pinned to the
 * newest entry while the reader is at or near the bottom,
 * and a reader who scrolled up into history is never yanked
 * down by a new entry landing.
 *
 * The pinned state is tracked from the reader's own scroll
 * position, never recomputed after appending: a burst of
 * entries landing between two refreshes grows the content
 * past any near-bottom threshold before the check runs, so
 * measuring after the append unpins a reader who never
 * moved (2026-12-19 screenshot: three entries in one second,
 * then four, and the sheet stopped following for good).
 */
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
}
