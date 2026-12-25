// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import kotlin.math.min

/**
 * Pure policy for the exit-country flag wash: which country
 * the card shows, where the whole flag stands inside the
 * card, how strongly it may stand across its own width,
 * and how much dark surface scrim keeps the text legible.
 *
 * The exit-country card is always dark, in every theme
 * (user order 2026-12-25): in light mode the wash, the
 * scrim and the card text all read from the dark palette,
 * so there is no light variant of this policy to drift
 * back into the washed-out light card the user rejected.
 *
 * The whole flag stands, never a crop: the bundled flags
 * are 320x229, and center-cropping that into the short,
 * wide card cut the top and bottom off and left the flag
 * practically invisible (user screenshot 2026-12-25,
 * Singapore). The flag therefore fits inside the card
 * height at its own aspect, anchored to the trailing end,
 * and melts toward the text through a gradient mask
 * across its own width. Text sits in the start 62% of
 * the card, clear of the fitted flag on phone widths,
 * under at least 60% dark scrim, so normal text keeps
 * its contrast even over a white flag (Japan, Canada).
 * Low-density panels get a weaker wash through the same
 * density tiers as the neon policy, because a soft
 * translucent gradient bands and dirties first where
 * physical pixels are scarce.
 */
object FlagWashPolicy {

    /**
     * Widest the fitted flag may stand, as a fraction of
     * the card. The card height is normally the binding
     * limit; this cap only bites on a narrow card grown
     * tall by large font, where the flag must not march
     * over the text column.
     */
    const val FLAG_WIDTH_FRACTION = 0.58f

    /** Text column cap as a fraction of the card width. */
    const val TEXT_WIDTH_FRACTION = 0.62f

    /**
     * Country-change crossfade on the shared fade token,
     * instant under reduced motion. One token for every
     * fade, never a private duration beside it.
     */
    const val CROSSFADE_MS = DesignTokens.Motion.FadeMs

    /**
     * Gradient mask stops across the flag itself, text
     * side to trailing end. The mask is local to the
     * fitted flag rect, not the whole card, so the melt
     * always spans the flag the user sees.
     */
    val STOP_POSITIONS = floatArrayOf(0f, 0.16f, 0.38f, 0.65f, 1f)

    /**
     * Vertical melt stops across the fitted flag height,
     * top to bottom. The flag normally fills the card
     * height and its top and bottom stripes would meet
     * the card edge as a hard line; on a tall narrow card
     * the width cap leaves the flag floating with hard
     * top and bottom rectangle edges. Both melt here.
     */
    val VERTICAL_STOP_POSITIONS = floatArrayOf(0f, 0.12f, 0.88f, 1f)

    /** Flag alpha at [VERTICAL_STOP_POSITIONS]. */
    val VERTICAL_ALPHAS = floatArrayOf(0.30f, 1f, 1f, 0.30f)

    /**
     * Flag alpha at [STOP_POSITIONS], scaled down on
     * low-density panels. The trailing end stands at
     * full strength on a normal panel: the flag must
     * read as a flag on the dark card, not a tint. The
     * text-side edge stands at zero and rises on an
     * eased ramp, so the flag melts into the card with
     * no hard vertical line where the fitted rect
     * begins (user report 2026-12-25: the 68% edge read
     * as a cut rectangle, not a wash). The ramp reaches
     * near-full by two thirds across, so the flag body
     * and trailing end stay clearly visible and the
     * words sit on the cleanest part of the melt.
     */
    fun flagAlphas(densityDpi: Int): FloatArray {
        val base = floatArrayOf(0f, 0.38f, 0.78f, 0.96f, 1f)
        val scale = when {
            densityDpi >= 320 -> 1f
            densityDpi >= 240 -> 0.92f
            else -> 0.82f
        }
        return FloatArray(base.size) { base[it] * scale }
    }

    /** Scrim stop positions, start edge to trailing end. */
    val SCRIM_POSITIONS = floatArrayOf(0f, 0.62f, 0.80f, 1f)

    /**
     * Dark surface scrim alpha at [SCRIM_POSITIONS]. At
     * least 60% under the whole text column, then falling
     * away fast to nothing at the trailing end so the
     * fitted flag stands unscrimmed and visible there.
     * Legibility is carried by the text-side stops alone;
     * no scrim is spent where no text stands.
     */
    fun scrimAlphas(): FloatArray =
        // 60% read fine over a dark flag and failed over a
        // white one: the variant label sat near 2:1 where
        // the fitted flag reaches under the text column.
        // 86% under the whole text column keeps the label
        // past 4.5:1 over a white flag at full strength;
        // the trailing end still stands unscrimmed.
        floatArrayOf(0.88f, 0.86f, 0.25f, 0f)

    /**
     * Where the whole flag stands inside the card, as
     * left, top, right, bottom in card pixels. Fit
     * inside, never crop: the rect keeps the bitmap
     * aspect exactly, fits the card height and the
     * [FLAG_WIDTH_FRACTION] width cap, centers
     * vertically and anchors to the trailing end, left
     * in RTL so the text start side stays clean.
     * Degenerate sizes return an empty rect at the
     * trailing corner rather than a NaN the canvas
     * would choke on.
     */
    fun flagRect(
        cardWidth: Float,
        cardHeight: Float,
        bitmapWidth: Int,
        bitmapHeight: Int,
        rtl: Boolean,
    ): FloatArray {
        if (cardWidth <= 0f || cardHeight <= 0f ||
            bitmapWidth <= 0 || bitmapHeight <= 0
        ) {
            val x = if (rtl) 0f else cardWidth.coerceAtLeast(0f)
            return floatArrayOf(x, 0f, x, 0f)
        }
        val scale = min(
            cardWidth * FLAG_WIDTH_FRACTION / bitmapWidth,
            cardHeight / bitmapHeight,
        )
        val flagWidth = bitmapWidth * scale
        val flagHeight = bitmapHeight * scale
        val left = if (rtl) 0f else cardWidth - flagWidth
        val top = (cardHeight - flagHeight) / 2f
        return floatArrayOf(left, top, left + flagWidth, top + flagHeight)
    }

    /** A displayable code is exactly two ASCII letters. */
    fun normalize(code: String?): String? {
        val clean = code?.trim()?.uppercase() ?: return null
        return if (clean.length == 2 && clean.all { it in 'A'..'Z' }) {
            clean
        } else {
            null
        }
    }

    /**
     * Which country's flag stands in the card. A specific
     * selected country previews its own flag, connected or
     * not, because that is the country the card names.
     * Automatic, saved and subscription selections name no
     * single country, so the proven exit's flag stands
     * while connected and no flag stands otherwise: a
     * guessed flag would be a lie about the exit.
     */
    fun displayCode(
        selectedCode: String?,
        selectedIsCountry: Boolean,
        connected: Boolean,
        exitCountry: String?,
    ): String? {
        if (selectedIsCountry) normalize(selectedCode)?.let { return it }
        return if (connected) normalize(exitCountry) else null
    }

    /** Bundled asset for a code, null when not displayable. */
    fun assetName(code: String?): String? =
        normalize(code)?.let { "flags/${it.lowercase()}.webp" }
}
