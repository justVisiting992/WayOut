// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import kotlin.math.roundToInt

/**
 * Device adaptation by the founded Android and Material
 * guidelines, pure so every tier is unit tested:
 *
 * - Density buckets (developer.android.com, screen densities):
 *   the same dp design, rendered with parameters the physical
 *   pixel grid can carry. A 5-6dp neon text shadow reads as
 *   glow on a high density panel and as blur on a low density
 *   one, where fewer pixels carry glyph edge and shadow, so
 *   radius and alpha step down below 320dpi and again below
 *   240dpi. Solid text color never changes, the edge stays
 *   crisp, and high density phones keep the exact look.
 * - Ambient motion (Material motion guidance plus Android
 *   battery guidance): infinite decoration is the first thing
 *   to stand still. Battery saver or a low RAM device gets a
 *   static field and pulse; a low density or sub-60Hz panel
 *   keeps the pulse and stands the landscape field still.
 *   Functional motion (expand, tab slide, press) is untouched
 *   here and already obeys the system animator scale.
 * - Font scale (Android accessibility guidance): the user's
 *   font scale is never cancelled. The small-window type
 *   shrink stands down once the user asked for large text,
 *   and fixed text holders grow with the scale, capped so a
 *   huge scale scrolls instead of breaking the layout.
 * - Text fit (Android autosizing TextViews guidance): a
 *   fixed label in a constrained row shrinks toward a
 *   readable floor before it may ellipsize, in every
 *   language and at every font scale. The slogan clipped
 *   with an ellipsis on the user's phone because it sat at
 *   a fixed size in the header width left beside three
 *   buttons, with letter tracking on top. Ellipsis stays
 *   only as the last resort below the floor, and for
 *   dynamic data (package names, hosts, config names)
 *   where truncation is the honest shape.
 */
object AdaptivePolicy {

    /** Neon shadow radius in dp for a base radius at this density. */
    fun shadowRadiusDp(baseDp: Int, densityDpi: Int): Int = when {
        densityDpi >= 320 -> baseDp
        densityDpi >= 240 -> minOf(baseDp, 3)
        else -> minOf(baseDp, 2)
    }

    /** Neon shadow alpha for a base alpha at this density. */
    fun shadowAlpha(baseAlpha: Int, densityDpi: Int): Int = when {
        densityDpi >= 320 -> baseAlpha
        densityDpi >= 240 -> (baseAlpha * 0.67f).roundToInt()
        else -> (baseAlpha * 0.47f).roundToInt()
    }

    /**
     * Hero glow gradient stops, center, middle, edge. Three
     * stops instead of two: a two-stop translucent gradient
     * bands on low bit depth panels, the middle stop carries
     * the falloff. Low density also lowers the center alpha.
     */
    fun glowAlphas(darkMode: Boolean, densityDpi: Int): IntArray {
        val center = when {
            densityDpi >= 320 -> if (darkMode) 56 else 26
            densityDpi >= 240 -> if (darkMode) 48 else 22
            else -> if (darkMode) 40 else 18
        }
        return intArrayOf(center, center / 2, 0)
    }

    /** Glow diameter scale: less translucent spread where pixels are scarce. */
    fun glowScale(densityDpi: Int): Float = when {
        densityDpi >= 320 -> 1f
        densityDpi >= 240 -> 0.94f
        else -> 0.88f
    }

    enum class Ambient { FULL, REDUCED, STATIC }

    /**
     * Infinite decoration level. Reduced motion (system
     * animator scale) is checked by the caller through
     * ValueAnimator.areAnimatorsEnabled, the founded road;
     * this adds the device facts that road cannot see.
     */
    fun ambient(
        powerSave: Boolean,
        lowRam: Boolean,
        densityDpi: Int,
        refreshHz: Float,
    ): Ambient = when {
        powerSave || lowRam -> Ambient.STATIC
        densityDpi < 240 || (refreshHz in 1f..<60f) -> Ambient.REDUCED
        else -> Ambient.FULL
    }

    /**
     * Window type factor that never cancels large user text:
     * below a 1.3 font scale the window factor stands; at or
     * above it, a shrink factor is lifted back to 1.
     */
    fun typeFactor(windowFactor: Float, fontScale: Float): Float =
        if (fontScale >= 1.3f) maxOf(windowFactor, 1f) else windowFactor

    /**
     * Main screen fit tiers (Android window size classes:
     * compact height under 480dp, medium under 900dp).
     * Portrait fits one screen by these tiers (user order
     * 2026-12-25); landscape does not shrink to fit its
     * little vertical space, it stands at the natural tier
     * and scrolls (user order 2026-12-25, the initial
     * landscape road). Logical height budget, shrink
     * order (user order 2026-12-25): spare comes first from
     * the traffic card (its graph and rectangles carry the
     * most vertical spare), then hero, gaps and padding, and
     * only then touch targets, proportionally: 48dp wherever
     * height allows, 44 and 40 in compact tiers, 36 only in
     * the micro tier (split screen, short landscape). Below
     * micro one sub-micro tier stands (32dp targets, the
     * last shrink), and below that the page scrolls rather
     * than clipping the footer: no tier can budget under a
     * window smaller than its own minimums. Readability
     * hierarchy stands: type sizes and the location card
     * design never shrink, only spacing and spare. Large
     * font scale demotes by its size, one tier at 1.3, two
     * at 1.5, three at 1.75, because text rows grow while
     * the window does not and one tier cannot absorb a
     * double-size font. The caller reserves the system bar
     * insets and the standing notification banner height
     * out of the window before tiers are chosen: the budget
     * is the space inside the bars, never the full window
     * the bars then eat into.
     */
    data class Fit(
        val headerDp: Int,
        val keyDp: Int,
        val statusCardDp: Int,
        val trafficCardDp: Int,
        val trafficRectsDp: Int,
        val graphDp: Int,
        val countryDp: Int,
        val gapDp: Int,
        val cardPadDp: Int,
        val rootPadDp: Int,
        val touchDp: Int,
        val statusLine2Dp: Int,
        val statusLine3Dp: Int,
        /** True when even sub-micro cannot budget under the window. */
        val scrollFallback: Boolean = false,
        /**
         * Persian line boxes: Vazirmatn measures 1.5625em
         * against the Latin assumption, about a third
         * taller per line. Budget terms below grow so
         * Persian rows are paid for in the tier instead
         * of stolen from weighted sections, which clipped
         * glyphs on device (2026-12-25).
         */
        val persian: Boolean = false,
    ) {
        val headerFloorDp: Int get() = if (persian) 60 else 52
        val footerDp: Int get() = if (persian) 22 else 18
        /** Status card content: touch row, two lines, padding. */
        val statusContentDp: Int
            get() = touchDp + statusLine2Dp + 4 + statusLine3Dp + 6 +
                2 * cardPadDp + if (persian) 8 else 0

        /** Country card content: label plus value, or the chip. */
        val countryContentDp: Int
            get() = maxOf(
                countryDp,
                (if (persian) 48 else 40) + 2 * cardPadDp,
                36 + 2 * cardPadDp,
            )

        /** Banner slot: close target, vertical padding, one gap. */
        val bannerDp: Int
            get() = touchDp + 16 + gapDp

        /** Traffic card content: rectangles, graph, padding. */
        val trafficContentDp: Int
            get() = trafficRectsDp +
                (if (graphDp > 0) graphDp + 8 else 0) + 2 * cardPadDp

        /**
         * Logical portrait budget at font scale 1: root
         * padding, header (title column about 52dp), key,
         * status row, status and traffic content, country,
         * footer about 14dp and seven gaps. Weighted sections
         * absorb any height above this; nothing below it is
         * squeezed, so the tier must budget under its window.
         */
        val portraitBudgetDp: Int
            get() = 2 * rootPadDp + 4 + maxOf(headerDp, headerFloorDp) + keyDp +
                touchDp + maxOf(statusCardDp, statusContentDp) +
                maxOf(trafficCardDp, trafficContentDp) + countryContentDp +
                footerDp + 7 * gapDp

        /** The budget for the shape standing, banner slot included. */
        fun budgetDp(twoColumn: Boolean, banner: Boolean = false): Int =
            (if (twoColumn) rightColumnBudgetDp else portraitBudgetDp) +
                if (banner) bannerDp else 0

        /**
         * Budget inside the root padding: the scroll fallback
         * child height. The outer scroll view already carries
         * root padding and bar insets, so charging them again
         * in the child made the page scroll by exactly the
         * padding it had already paid.
         */
        fun contentBudgetDp(twoColumn: Boolean, banner: Boolean = false): Int =
            budgetDp(twoColumn, banner) - (2 * rootPadDp + 4)

        /** Landscape right column budget, key column aside. */
        val rightColumnBudgetDp: Int
            get() = 2 * rootPadDp + 4 + maxOf(headerDp, headerFloorDp) + gapDp +
                touchDp + maxOf(statusCardDp, statusContentDp) +
                maxOf(trafficCardDp, trafficContentDp) + countryContentDp +
                footerDp + 5 * gapDp
    }

    fun fit(
        windowHeightDp: Float,
        fontScale: Float,
        twoColumn: Boolean,
        reservedDp: Float = 0f,
        bannerVisible: Boolean = false,
        landscapeScroll: Boolean = false,
        persian: Boolean = false,
    ): Fit {
        // Anchor tiers by logical budget, not round
        // thresholds. Between anchors every field
        // interpolates with the available height, so a
        // window one dp taller never shrinks the hero or a
        // card: discrete tiers jumped the traffic minimum
        // up by more than the slack they consumed and the
        // weighted hero visibly shrank as the window grew.
        // Traffic spare goes first between anchors, targets
        // last, exactly as the anchor ladder reads. The
        // banner slot rides inside the budget at the
        // standing tier's own touch size, never as a fixed
        // reserve that over-charged compact tiers and
        // under-charged the tall one.
        val tiers = listOf(
            // Sub-micro: below micro, the last shrink,
            // targets 32dp. Below this the page scrolls
            // (scrollFallback) instead of clipping.
            Fit(36, 60, 84, 48, 40, 0, 40, 1, 3, 3, 32, 16, 20),
            // Micro: split screen and short landscape,
            // targets at the 36dp floor.
            Fit(40, 76, 92, 56, 44, 0, 44, 2, 4, 4, 36, 18, 22),
            // Ultra, targets 40dp.
            Fit(44, 88, 100, 64, 48, 0, 48, 3, 5, 5, 40, 20, 24),
            // Traffic spare first: graph and card shrink
            // before targets leave 44dp.
            Fit(48, 104, 108, 104, 52, 28, 52, 5, 7, 7, 44, 22, 26),
            // Targets full 48dp.
            Fit(52, 128, 112, 140, 60, 56, 56, 8, 10, 10, 48, 24, 28),
            // Tall phone keeps the exact current design.
            Fit(56, 184, 120, 208, 72, 96, 64, 12, 12, 12, 48, 24, 28),
        )
        // Landscape stands natural and scrolls: the tall
        // anchor whole, full targets, graph and cards at
        // design height, whatever the window height, font
        // scale or split shape. The scroller, not a shrink
        // tier, absorbs a short landscape window.
        val standing = tiers.map { it.copy(persian = persian) }
        if (landscapeScroll) return standing.last()
        val availableDp = windowHeightDp - reservedDp
        // Large font reserve grows with the scale itself,
        // not in whole tier steps: text rows grow roughly
        // 260dp of type by the holder factor, and a step
        // demotion made one font notch shrink every
        // section at once while the next notch changed
        // nothing. Effective height falls monotonically
        // as the font grows.
        val fontReserveDp = (holderScale(fontScale) - 1f) * 260f
        val effectiveDp = availableDp - fontReserveDp
        fun budget(tier: Fit): Int = tier.budgetDp(twoColumn, bannerVisible)
        if (effectiveDp < budget(standing.first())) {
            return standing.first().copy(scrollFallback = true)
        }
        val index = standing.indexOfLast { budget(it) <= effectiveDp }
        if (index >= standing.lastIndex) return standing.last()
        val low = standing[index]
        val high = standing[index + 1]
        val span = (budget(high) - budget(low)).toFloat()
        val fraction = if (span <= 0f) 0f else
            ((effectiveDp - budget(low)) / span).coerceIn(0f, 1f)
        fun lerp(a: Int, b: Int): Int =
            a + ((b - a) * fraction).toInt()
        var fitted = Fit(
            headerDp = lerp(low.headerDp, high.headerDp),
            keyDp = lerp(low.keyDp, high.keyDp),
            statusCardDp = lerp(low.statusCardDp, high.statusCardDp),
            trafficCardDp = lerp(low.trafficCardDp, high.trafficCardDp),
            trafficRectsDp = lerp(low.trafficRectsDp, high.trafficRectsDp),
            // A plot under 16dp is a sliver, not a graph:
            // it stands down until it can read.
            graphDp = lerp(low.graphDp, high.graphDp)
                .let { if (it < 16) 0 else it },
            countryDp = lerp(low.countryDp, high.countryDp),
            gapDp = lerp(low.gapDp, high.gapDp),
            cardPadDp = lerp(low.cardPadDp, high.cardPadDp),
            rootPadDp = lerp(low.rootPadDp, high.rootPadDp),
            touchDp = lerp(low.touchDp, high.touchDp),
            statusLine2Dp = lerp(low.statusLine2Dp, high.statusLine2Dp),
            statusLine3Dp = lerp(low.statusLine3Dp, high.statusLine3Dp),
            persian = persian,
        )
        // Rounding and the graph margin can push the
        // interpolated budget a few dp past the window;
        // traffic spare pays it back first, so the fit
        // never budgets over the space it was given.
        val excess = fitted.budgetDp(twoColumn, bannerVisible) -
            effectiveDp.toInt()
        if (excess > 0) {
            // Pay back in shrink order until the budget
            // truly fits: graph, traffic rectangles and
            // card, gaps, then key. Reducing only the card
            // field did nothing when traffic content, not
            // the card minimum, set the budget.
            var remaining = excess
            fun pay(current: Int, floor: Int): Int {
                val cut = minOf(remaining, (current - floor).coerceAtLeast(0))
                remaining -= cut
                return current - cut
            }
            val graph = pay(fitted.graphDp, 0)
            val rects = pay(fitted.trafficRectsDp, low.trafficRectsDp)
            val card = pay(fitted.trafficCardDp, low.trafficCardDp)
            val gap = pay(fitted.gapDp, low.gapDp)
            val key = pay(fitted.keyDp, low.keyDp)
            fitted = fitted.copy(
                graphDp = if (graph < 16) 0 else graph,
                trafficRectsDp = rects,
                trafficCardDp = card,
                gapDp = gap,
                keyDp = key,
            )
        }
        return fitted
    }

    /** Fixed text holder growth with font scale, capped at 1.6. */
    fun holderScale(fontScale: Float): Float =
        fontScale.coerceIn(1f, 1.6f)

    /**
     * Autosize floor for a base size in sp: shrink to about
     * four fifths before ellipsis may stand, never below
     * the 11sp readable floor (user order 2026-12-25, wrap
     * before tiny), and never above the base itself.
     * Proportional, so the floor rides the user's font
     * scale with the base: a large-font user gets larger
     * fitted text, not the same pixels squeezed back down.
     */
    fun autoSizeMinSp(baseSp: Float): Float =
        maxOf(11f, baseSp * 0.8f).coerceAtMost(baseSp) // readable floor: wrap before tiny (user 2026-12-25)

    /**
     * Fitted size for a measured label: proportional shrink
     * when the desired width overflows the available width,
     * floored at [autoSizeMinSp], never grown past the
     * base. Invalid measures keep the base size.
     */
    fun fitTextSp(baseSp: Float, desiredPx: Float, availablePx: Int): Float {
        if (desiredPx <= 0f || availablePx <= 0) return baseSp
        if (desiredPx <= availablePx) return baseSp
        return (baseSp * availablePx / desiredPx)
            .coerceIn(autoSizeMinSp(baseSp), baseSp)
    }
}
