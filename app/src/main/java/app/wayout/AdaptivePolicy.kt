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
     * compact height under 480dp, medium under 900dp). The
     * main page never scrolls. Logical height budget, shrink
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
    ) {
        /** Status card content: touch row, two lines, padding. */
        val statusContentDp: Int
            get() = touchDp + statusLine2Dp + 4 + statusLine3Dp + 6 +
                2 * cardPadDp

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
            get() = 2 * rootPadDp + 4 + maxOf(headerDp, 52) + keyDp +
                touchDp + maxOf(statusCardDp, statusContentDp) +
                maxOf(trafficCardDp, trafficContentDp) + countryDp +
                14 + 7 * gapDp

        /** The budget for the shape standing. */
        fun budgetDp(twoColumn: Boolean): Int =
            if (twoColumn) rightColumnBudgetDp else portraitBudgetDp

        /** Landscape right column budget, key column aside. */
        val rightColumnBudgetDp: Int
            get() = 2 * rootPadDp + 4 + maxOf(headerDp, 52) + gapDp +
                touchDp + maxOf(statusCardDp, statusContentDp) +
                maxOf(trafficCardDp, trafficContentDp) + countryDp +
                14 + 5 * gapDp
    }

    fun fit(
        windowHeightDp: Float,
        fontScale: Float,
        twoColumn: Boolean,
        reservedDp: Float = 0f,
    ): Fit {
        // Tiers by logical budget, not round thresholds: the
        // highest tier whose measured sections fit the space
        // inside the bars and the banner stands, so no tier
        // overflows at its floor. Traffic spare goes first
        // between tiers, targets last.
        val tiers = listOf(
            // Sub-micro: below micro, the last shrink. Budget
            // about 347dp portrait, targets 32dp. Below this
            // the page scrolls (scrollFallback) instead of
            // clipping.
            Fit(36, 60, 84, 48, 40, 0, 40, 1, 3, 3, 32, 16, 20),
            // Micro: split screen and short landscape, budget
            // about 398dp portrait, targets at the 36dp floor.
            Fit(40, 76, 92, 56, 44, 0, 44, 2, 4, 4, 36, 18, 22),
            // Ultra budget about 445dp, targets 40dp.
            Fit(44, 88, 100, 64, 48, 0, 48, 3, 5, 5, 40, 20, 24),
            // Traffic spare first: graph 44 to 28 and card
            // 124 to 104 before targets leave 44dp.
            Fit(48, 104, 108, 104, 52, 28, 52, 5, 7, 7, 44, 22, 26),
            // Card 168 to 140, graph 72 to 56; targets full 48.
            Fit(52, 128, 112, 140, 60, 56, 56, 8, 10, 10, 48, 24, 28),
            // Tall phone keeps the exact current design.
            Fit(56, 184, 120, 208, 72, 96, 64, 12, 12, 12, 48, 24, 28),
        )
        val availableDp = windowHeightDp - reservedDp
        val index = tiers.indexOfLast { tier ->
            tier.budgetDp(twoColumn) <= availableDp
        }
        // Font demotion by size, not one tier for every large
        // scale: text rows grow with the scale, so a 2.0 font
        // needs three tiers of spare, not one.
        val demotion = when {
            fontScale >= 1.75f -> 3
            fontScale >= 1.5f -> 2
            fontScale >= 1.3f -> 1
            else -> 0
        }
        val wanted = index - demotion
        val tier = tiers[wanted.coerceAtLeast(0)]
        // Scroll only when no tier can stand: the window is
        // under sub-micro, or the font demotion runs past
        // the smallest tier and the grown text rows still
        // overflow it.
        return tier.copy(
            scrollFallback = wanted < 0 ||
                tier.budgetDp(twoColumn) > availableDp,
        )
    }

    /** Fixed text holder growth with font scale, capped at 1.6. */
    fun holderScale(fontScale: Float): Float =
        fontScale.coerceIn(1f, 1.6f)

    /**
     * Autosize floor for a base size in sp: shrink to about
     * three fifths before ellipsis may stand, never below
     * the 7sp readable floor the footer already uses, and
     * never above the base itself. Proportional, so the
     * floor rides the user's font scale with the base: a
     * large-font user gets larger fitted text, not the same
     * pixels squeezed back down.
     */
    fun autoSizeMinSp(baseSp: Float): Float =
        maxOf(7f, baseSp * 0.6f).coerceAtMost(baseSp)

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
