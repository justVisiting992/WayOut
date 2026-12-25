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
        // The fitted flag on a phone card (360x64, bundled
        // 320x229 artwork) starts past the text cap, and
        // the dark scrim stands at least 60% under the
        // whole text column, so the label and value never
        // sit on the strong part of any flag.
        val rect = FlagWashPolicy.flagRect(360f, 64f, 320, 229, false)
        assertTrue(
            rect[0] >= 360f * FlagWashPolicy.TEXT_WIDTH_FRACTION,
        )
        val scrim = FlagWashPolicy.scrimAlphas()
        // Over a white flag the label needs this much
        // scrim to clear 4.5:1; 60% read near 2:1.
        assertTrue(scrim[0] >= 0.85f)
        assertTrue(scrim[1] >= 0.85f)
        // The trailing end stands unscrimmed: the flag
        // must be visible, not tinted away, while the
        // text-side scrim above keeps words legible.
        assertEquals(0f, scrim.last(), 0.001f)
        assertTrue(FlagWashPolicy.TEXT_WIDTH_FRACTION <= 0.62f)
        assertTrue(FlagWashPolicy.FLAG_WIDTH_FRACTION in 0.5f..0.65f)
        // The mask melts from zero at the text-side edge,
        // no hard line where the fitted rect begins, and
        // stands full at the trailing end.
        val alphas = FlagWashPolicy.flagAlphas(320)
        assertEquals(0f, alphas.first(), 0.001f)
        assertEquals(1f, alphas.last(), 0.001f)
        assertTrue(alphas[alphas.size - 2] >= 0.9f)
        for (i in 1 until alphas.size) {
            assertTrue(alphas[i] > alphas[i - 1])
            assertTrue(
                FlagWashPolicy.STOP_POSITIONS[i] >
                    FlagWashPolicy.STOP_POSITIONS[i - 1],
            )
        }
        // Top and bottom edges melt too, body full.
        assertTrue(FlagWashPolicy.VERTICAL_ALPHAS.first() < 0.5f)
        assertTrue(FlagWashPolicy.VERTICAL_ALPHAS.last() < 0.5f)
        assertEquals(
            1f, FlagWashPolicy.VERTICAL_ALPHAS[1], 0.001f,
        )
    }

    @Test
    fun wholeFlagFitsNeverCropped() {
        // Regression 2026-12-25: center crop cut the top
        // and bottom off the 320x229 flag in the short
        // wide card. The fitted rect keeps the bitmap
        // aspect exactly and stands inside the card.
        for (rtl in listOf(false, true)) {
            val rect = FlagWashPolicy.flagRect(
                360f, 64f, 320, 229, rtl,
            )
            val width = rect[2] - rect[0]
            val height = rect[3] - rect[1]
            assertEquals(320f / 229f, width / height, 0.001f)
            assertTrue(height <= 64f)
            assertTrue(rect[1] >= 0f && rect[3] <= 64f)
            assertTrue(rect[0] >= 0f && rect[2] <= 360f)
            // Anchored to the trailing end: right in LTR,
            // left in RTL, text side clean either way.
            if (rtl) {
                assertEquals(0f, rect[0], 0.001f)
            } else {
                assertEquals(360f, rect[2], 0.001f)
            }
        }
        // Narrow card grown tall by large font: the width
        // cap binds, the flag still fits whole and never
        // marches over the text column.
        val tall = FlagWashPolicy.flagRect(300f, 200f, 320, 229, false)
        assertTrue(
            tall[2] - tall[0] <=
                300f * FlagWashPolicy.FLAG_WIDTH_FRACTION + 0.001f,
        )
        assertEquals(
            320f / 229f,
            (tall[2] - tall[0]) / (tall[3] - tall[1]),
            0.001f,
        )
        // Degenerate sizes stand empty, never NaN.
        val empty = FlagWashPolicy.flagRect(0f, 64f, 320, 229, false)
        assertTrue(empty.all { it == 0f })
    }

    @Test
    fun countryCardAlwaysDark() {
        // User order 2026-12-25: the sole exit-country
        // card stays dark in light mode, reading from the
        // dark counterpart palette; no light surface,
        // text or wash color stands in the card block.
        val mainCandidates = listOf(
            File("src/main/java/app/wayout/MainActivity.kt"),
            File("app/src/main/java/app/wayout/MainActivity.kt"),
        )
        val main = mainCandidates.first { it.exists() }.readText()
        val cardBlock = main.substringAfter("val countryPalette")
            .substringBefore("countryCard.setHapticClickListener")
        assertTrue(cardBlock.contains("DesignTokens.ThemeMode.DARK"))
        assertTrue(cardBlock.contains("countryPalette.surfaceContainer"))
        assertTrue(cardBlock.contains("setTextColor(countryPalette.onSurface)"))
        assertTrue(
            cardBlock.contains(
                "setTextColor(countryPalette.onSurfaceVariant)",
            ),
        )
        assertFalse(cardBlock.contains("setTextColor(palette."))
        assertFalse(cardBlock.contains("this, palette.surface"))
        assertFalse(cardBlock.contains("outlinedCard()"))
        // The wash view takes no theme flag to pass wrong.
        val viewCandidates = listOf(
            File("src/main/java/app/wayout/FlagWashView.kt"),
            File("app/src/main/java/app/wayout/FlagWashView.kt"),
        )
        val view = viewCandidates.first { it.exists() }.readText()
        assertFalse(view.contains("darkMode"))
        assertTrue(view.contains("drawBitmap(bitmap, null, dest"))
        // Chevron exact vertical center: fixed square chip
        // centered in the centered row, vector centered in
        // the chip, never a baseline-riding text glyph.
        assertTrue(cardBlock.contains("Gravity.END or Gravity.CENTER_VERTICAL"))
        assertTrue(cardBlock.contains("layoutDp(36)"))
        assertTrue(cardBlock.contains("Gravity.CENTER,"))
        assertFalse(cardBlock.contains("\"›\""))
        assertFalse(cardBlock.contains("\"‹\""))
    }

    @Test
    fun lowDensityWeakensTheWash() {
        val high = FlagWashPolicy.flagAlphas(480).last()
        val mid = FlagWashPolicy.flagAlphas(280).last()
        val low = FlagWashPolicy.flagAlphas(200).last()
        assertTrue(high > mid)
        assertTrue(mid > low)
        assertEquals(1f, high, 0.001f)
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
            .substringBefore("countryCard.setHapticClickListener")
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
        assertEquals(0f, positions.first(), 0.001f)
        assertEquals(1f, positions.last(), 0.001f)
        for (i in 1 until positions.size) {
            assertTrue(positions[i] > positions[i - 1])
        }
        val scrim = FlagWashPolicy.SCRIM_POSITIONS
        assertEquals(0f, scrim.first(), 0.001f)
        assertEquals(1f, scrim.last(), 0.001f)
    }
}
