// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlagWashPolicyTest {

    @Test
    fun selectedCountryPreviewsItsFlag() {
        assertEquals(
            "DE",
            FlagWashPolicy.displayCode("DE", true, false, ""),
        )
        assertEquals(
            "DE",
            FlagWashPolicy.displayCode("de", true, true, "NL"),
        )
    }

    @Test
    fun poolsShowProvenExitOnlyWhileConnected() {
        assertEquals(
            "NL",
            FlagWashPolicy.displayCode(null, false, true, "NL"),
        )
        assertEquals(
            "JP",
            FlagWashPolicy.displayCode("saved", false, true, "JP"),
        )
        assertNull(FlagWashPolicy.displayCode(null, false, false, "NL"))
        assertNull(FlagWashPolicy.displayCode("saved", false, false, ""))
    }

    @Test
    fun invalidCodesNeverStand() {
        assertNull(FlagWashPolicy.normalize(null))
        assertNull(FlagWashPolicy.normalize(""))
        assertNull(FlagWashPolicy.normalize("D"))
        assertNull(FlagWashPolicy.normalize("DEU"))
        assertNull(FlagWashPolicy.normalize("D1"))
        assertEquals("DE", FlagWashPolicy.normalize(" de "))
        assertNull(FlagWashPolicy.displayCode("DEU", true, true, ""))
        assertEquals("flags/de.webp", FlagWashPolicy.assetName("DE"))
        assertNull(FlagWashPolicy.assetName("DEU"))
    }

    @Test
    fun textSideNeverSitsOnFlag() {
        for (dark in listOf(true, false)) {
            val alphas = FlagWashPolicy.flagAlphas(dark, 320)
            assertEquals(0f, alphas.first(), 0.001f)
            // At the text cap edge the flag is still faint.
            assertTrue(alphas[1] <= 0.18f)
            assertTrue(alphas.last() > alphas[1])
            val scrim = FlagWashPolicy.scrimAlphas(dark)
            assertTrue(scrim[0] >= 0.60f)
            assertTrue(scrim[1] >= 0.60f)
            assertTrue(scrim.last() < scrim[0])
        }
        assertTrue(FlagWashPolicy.TEXT_WIDTH_FRACTION <= 0.68f)
        assertTrue(FlagWashPolicy.FLAG_WIDTH_FRACTION in 0.5f..0.65f)
    }

    @Test
    fun lowDensityWeakensTheWash() {
        val high = FlagWashPolicy.flagAlphas(true, 480).last()
        val mid = FlagWashPolicy.flagAlphas(true, 280).last()
        val low = FlagWashPolicy.flagAlphas(true, 200).last()
        assertTrue(high > mid)
        assertTrue(mid > low)
        assertEquals(0.82f, high, 0.001f)
        // Light theme stands weaker than dark at every tier.
        assertTrue(
            FlagWashPolicy.flagAlphas(false, 320).last() <
                FlagWashPolicy.flagAlphas(true, 320).last(),
        )
    }

    @Test
    fun crossfadeRidesFadeTokenAndUnknownFallsBack() {
        assertEquals(
            DesignTokens.Motion.FadeMs,
            FlagWashPolicy.CROSSFADE_MS,
        )
        val candidates = listOf(
            File("src/main/java/app/wayout/FlagWashView.kt"),
            File("app/src/main/java/app/wayout/FlagWashView.kt"),
        )
        val view = candidates.first { it.exists() }.readText()
        // Cleanup on the animator end, never a timed post
        // the OS scale can outrun or strand.
        assertTrue(view.contains("onAnimationEnd"))
        assertFalse(view.contains("postDelayed"))
        // A code with no asset reports unavailable so the
        // caller restores the flag emoji.
        assertTrue(view.contains("unavailableCode = clean"))
        assertTrue(view.contains("fun isShowing(code: String?)"))
    }

    @Test
    fun washNeverSizesTheCard() {
        // Regression 2026-12-25: a plain View measured
        // AT_MOST reports the whole available size, so the
        // wash inside the wrap-content country card
        // demanded the full body height, the card took
        // half the screen, hero/status/traffic squeezed
        // out and the footer fell off. The wash must
        // measure zero and only stretch at layout; the
        // text row wraps and sizes the compact card.
        val viewCandidates = listOf(
            File("src/main/java/app/wayout/FlagWashView.kt"),
            File("app/src/main/java/app/wayout/FlagWashView.kt"),
        )
        val view = viewCandidates.first { it.exists() }.readText()
        assertTrue(view.contains("override fun onMeasure"))
        assertTrue(view.contains("resolveSize(0, widthMeasureSpec)"))
        assertTrue(view.contains("resolveSize(0, heightMeasureSpec)"))
        val mainCandidates = listOf(
            File("src/main/java/app/wayout/MainActivity.kt"),
            File("app/src/main/java/app/wayout/MainActivity.kt"),
        )
        val main = mainCandidates.first { it.exists() }.readText()
        assertTrue(main.contains("minimumHeight = layoutDp(mainFit.countryDp)"))
        // Country row wraps; no MATCH_PARENT height row or
        // spacer stands inside the country card again.
        val cardBlock = main.substringAfter("val countryCard = FrameLayout")
            .substringBefore("countryCard.setOnClickListener")
        assertTrue(cardBlock.contains("FrameLayout.LayoutParams.WRAP_CONTENT"))
        assertEquals(
            1,
            Regex("MATCH_PARENT,\\s*\\n\\s*FrameLayout\\.LayoutParams\\.MATCH_PARENT")
                .findAll(cardBlock).count(),
        )
    }

    @Test
    fun stopsAreOrderedAndCoverTheCard() {
        val positions = FlagWashPolicy.STOP_POSITIONS
        assertEquals(1f, positions.last(), 0.001f)
        for (i in 1 until positions.size) {
            assertTrue(positions[i] > positions[i - 1])
        }
        val scrim = FlagWashPolicy.SCRIM_POSITIONS
        assertEquals(0f, scrim.first(), 0.001f)
        assertEquals(1f, scrim.last(), 0.001f)
    }
}
