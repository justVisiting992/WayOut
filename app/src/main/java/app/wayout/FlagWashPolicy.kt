// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

/**
 * Pure policy for the exit-country flag wash: which country
 * the card shows, how strongly the flag may stand at each
 * point across the card, and how much surface scrim keeps
 * the text legible over the worst flag pixel behind it.
 *
 * The wash is a gradient, never a rectangle: the flag
 * anchors to the trailing end of the card and melts into
 * the surface toward the text, like the reference photo.
 * Text sits in the start 68% of the card, where the flag
 * alpha is at most 18% and the scrim at least 60%, so
 * normal text keeps its contrast even over a white flag
 * (Japan, Canada) in either theme. Low-density panels get
 * a weaker wash through the same density tiers as the neon
 * policy, because a soft translucent gradient bands and
 * dirties first where physical pixels are scarce.
 */
object FlagWashPolicy {

    /** Flag width as a fraction of the card, trailing end. */
    const val FLAG_WIDTH_FRACTION = 0.58f

    /** Text column cap as a fraction of the card width. */
    const val TEXT_WIDTH_FRACTION = 0.68f

    /**
     * Country-change crossfade on the shared fade token,
     * instant under reduced motion. One token for every
     * fade, never a private duration beside it.
     */
    const val CROSSFADE_MS = DesignTokens.Motion.FadeMs

    /** Gradient stop positions, start edge to trailing end. */
    val STOP_POSITIONS = floatArrayOf(0.38f, 0.55f, 0.78f, 1f)

    /**
     * Flag alpha at [STOP_POSITIONS] for the theme, scaled
     * down on low-density panels. Zero at the text side is
     * the legibility floor: the label never sits on flag.
     */
    fun flagAlphas(darkMode: Boolean, densityDpi: Int): FloatArray {
        val base = if (darkMode) {
            floatArrayOf(0f, 0.18f, 0.55f, 0.82f)
        } else {
            floatArrayOf(0f, 0.12f, 0.38f, 0.62f)
        }
        val scale = when {
            densityDpi >= 320 -> 1f
            densityDpi >= 240 -> 0.85f
            else -> 0.7f
        }
        return FloatArray(base.size) { base[it] * scale }
    }

    /** Scrim stop positions, start edge to trailing end. */
    val SCRIM_POSITIONS = floatArrayOf(0f, 0.38f, 0.68f, 1f)

    /**
     * Surface-color scrim alpha at [SCRIM_POSITIONS]. At
     * least 60% under the whole text column, fading toward
     * the flag end so the flag still reads as a flag.
     */
    fun scrimAlphas(darkMode: Boolean): FloatArray =
        if (darkMode) {
            floatArrayOf(0.62f, 0.60f, 0.35f, 0.12f)
        } else {
            floatArrayOf(0.68f, 0.65f, 0.42f, 0.18f)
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
