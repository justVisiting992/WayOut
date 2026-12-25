// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Adaptive tiers: density neon, ambient motion, font scale. */
class AdaptivePolicyTest {

    @Test
    fun neonStepsDownByDensityBucket() {
        // High density keeps the exact current look.
        assertEquals(6, AdaptivePolicy.shadowRadiusDp(6, 420))
        assertEquals(150, AdaptivePolicy.shadowAlpha(150, 320))
        // Medium density: radius capped, alpha eased.
        assertEquals(3, AdaptivePolicy.shadowRadiusDp(6, 280))
        assertEquals(3, AdaptivePolicy.shadowRadiusDp(5, 240))
        assertEquals(101, AdaptivePolicy.shadowAlpha(150, 280))
        // Low density: crisp edge, faint halo.
        assertEquals(2, AdaptivePolicy.shadowRadiusDp(6, 200))
        assertEquals(71, AdaptivePolicy.shadowAlpha(150, 160))
        // A base already small never grows.
        assertEquals(2, AdaptivePolicy.shadowRadiusDp(2, 420))
    }

    @Test
    fun glowIsThreeStopAndEasesOnLowDensity() {
        assertArrayEquals(intArrayOf(56, 28, 0), AdaptivePolicy.glowAlphas(true, 420))
        assertArrayEquals(intArrayOf(26, 13, 0), AdaptivePolicy.glowAlphas(false, 420))
        assertArrayEquals(intArrayOf(40, 20, 0), AdaptivePolicy.glowAlphas(true, 200))
        assertEquals(1f, AdaptivePolicy.glowScale(420), 0f)
        assertEquals(0.88f, AdaptivePolicy.glowScale(200), 0f)
    }

    @Test
    fun ambientStandsStillForBatteryAndLowRam() {
        assertEquals(
            AdaptivePolicy.Ambient.STATIC,
            AdaptivePolicy.ambient(true, false, 420, 120f),
        )
        assertEquals(
            AdaptivePolicy.Ambient.STATIC,
            AdaptivePolicy.ambient(false, true, 420, 120f),
        )
        assertEquals(
            AdaptivePolicy.Ambient.REDUCED,
            AdaptivePolicy.ambient(false, false, 200, 120f),
        )
        assertEquals(
            AdaptivePolicy.Ambient.REDUCED,
            AdaptivePolicy.ambient(false, false, 420, 50f),
        )
        // Unknown refresh (0) never demotes on its own.
        assertEquals(
            AdaptivePolicy.Ambient.FULL,
            AdaptivePolicy.ambient(false, false, 420, 0f),
        )
        assertEquals(
            AdaptivePolicy.Ambient.FULL,
            AdaptivePolicy.ambient(false, false, 420, 60f),
        )
    }

    @Test
    fun largeFontScaleIsNeverCancelled() {
        assertEquals(0.92f, AdaptivePolicy.typeFactor(0.92f, 1f), 0f)
        assertEquals(1f, AdaptivePolicy.typeFactor(0.92f, 1.3f), 0f)
        assertEquals(1.05f, AdaptivePolicy.typeFactor(1.05f, 2f), 0f)
        assertEquals(1f, AdaptivePolicy.holderScale(0.85f), 0f)
        assertEquals(1.3f, AdaptivePolicy.holderScale(1.3f), 0f)
        assertEquals(1.6f, AdaptivePolicy.holderScale(2f), 0f)
    }

    @Test
    fun fitTiersKeepMainOnOneScreen() {
        // Tall phone keeps the exact current design, full
        // 48dp targets.
        assertEquals(184, AdaptivePolicy.fit(900f, 1f, false).keyDp)
        assertEquals(208, AdaptivePolicy.fit(900f, 1f, false).trafficCardDp)
        assertEquals(48, AdaptivePolicy.fit(900f, 1f, false).touchDp)
        // Traffic spare goes first: at 700dp the card and
        // graph already shrank while targets stay 48dp.
        val mid = AdaptivePolicy.fit(700f, 1f, false)
        assertEquals(140, mid.trafficCardDp)
        assertEquals(56, mid.graphDp)
        assertEquals(48, mid.touchDp)
        // Only compact tiers shrink targets, proportionally,
        // 36dp floor in micro split screen.
        assertEquals(44, AdaptivePolicy.fit(560f, 1f, false).touchDp)
        assertEquals(40, AdaptivePolicy.fit(480f, 1f, false).touchDp)
        assertEquals(36, AdaptivePolicy.fit(410f, 1f, false).touchDp)
        // Every tier budgets under the window that selects
        // it, portrait and landscape right column alike, so
        // nothing overflows at a tier floor and no scroll
        // returns. Banner squeezes weighted hero and traffic.
        for (height in listOf(410f, 480f, 500f, 560f, 700f, 900f)) {
            val fit = AdaptivePolicy.fit(height, 1f, false)
            assertTrue(fit.portraitBudgetDp <= height)
        }
        for (height in listOf(360f, 400f, 480f, 800f)) {
            val fit = AdaptivePolicy.fit(height, 1f, true)
            assertTrue(fit.rightColumnBudgetDp <= height)
        }
        // Short landscape stands the graph down, counters and
        // every card still stand.
        assertEquals(0, AdaptivePolicy.fit(400f, 1f, true).graphDp)
        // Large font demotes by its size: one tier at 1.3,
        // two at 1.5, three at 1.75 and beyond.
        assertEquals(
            AdaptivePolicy.fit(700f, 1f, false).keyDp,
            AdaptivePolicy.fit(900f, 1.3f, false).keyDp,
        )
        assertEquals(104, AdaptivePolicy.fit(900f, 1.5f, false).keyDp)
        assertEquals(88, AdaptivePolicy.fit(900f, 1.75f, false).keyDp)
        assertEquals(88, AdaptivePolicy.fit(900f, 2f, false).keyDp)
        // Reserved insets and banner come out of the window
        // before tiers stand: 900 minus 100 reserved cannot
        // carry the 820 tall budget, so the mid tier stands.
        assertEquals(
            128,
            AdaptivePolicy.fit(900f, 1f, false, reservedDp = 100f).keyDp,
        )
        assertEquals(
            184,
            AdaptivePolicy.fit(900f, 1f, false, reservedDp = 80f).keyDp,
        )
        // Below micro the sub-micro tier stands, and below
        // that the page scrolls instead of clipping.
        val subMicro = AdaptivePolicy.fit(360f, 1f, false)
        assertEquals(32, subMicro.touchDp)
        assertFalse(subMicro.scrollFallback)
        assertTrue(AdaptivePolicy.fit(320f, 1f, false).scrollFallback)
        // A large font whose demotion runs past sub-micro
        // scrolls too: grown text rows overflow it.
        assertTrue(AdaptivePolicy.fit(360f, 2f, false).scrollFallback)
        assertFalse(AdaptivePolicy.fit(900f, 1f, false).scrollFallback)
    }

    @Test
    fun textFitsBeforeEllipsisInEveryLanguage() {
        // Floor is proportional with a 7sp readable minimum.
        assertEquals(7.2f, AdaptivePolicy.autoSizeMinSp(12f), 0.001f)
        assertEquals(7f, AdaptivePolicy.autoSizeMinSp(10f), 0f)
        assertEquals(9.6f, AdaptivePolicy.autoSizeMinSp(16f), 0.001f)
        assertEquals(6f, AdaptivePolicy.autoSizeMinSp(6f), 0f)
        // Fits already: base stands, never grows.
        assertEquals(12f, AdaptivePolicy.fitTextSp(12f, 100f, 168), 0f)
        assertEquals(12f, AdaptivePolicy.fitTextSp(12f, 0f, 168), 0f)
        assertEquals(12f, AdaptivePolicy.fitTextSp(12f, 100f, 0), 0f)
        // The slogan case: desired wider than the header
        // share shrinks proportionally, above the floor.
        val slogan = AdaptivePolicy.fitTextSp(12f, 190f, 168)
        assertEquals(12f * 168f / 190f, slogan, 0.001f)
        assertTrue(slogan > AdaptivePolicy.autoSizeMinSp(12f))
        // Extreme overflow stops at the floor, ellipsis
        // only below it.
        assertEquals(
            AdaptivePolicy.autoSizeMinSp(12f),
            AdaptivePolicy.fitTextSp(12f, 900f, 168), 0f,
        )
        // Large font scale: desired grows with the scale,
        // fitted sp shrinks in proportion, so fitted pixels
        // stay the same and the floor rides the scale.
        val scaled = AdaptivePolicy.fitTextSp(12f, 190f * 1.3f, 168)
        assertEquals(slogan / 1.3f, scaled, 0.001f)
    }

    @Test
    fun mainWiresEveryTier() {
        val candidates = listOf(
            File("src/main/java/app/wayout/MainActivity.kt"),
            File("app/src/main/java/app/wayout/MainActivity.kt"),
        )
        val main = candidates.first { it.exists() }.readText()
        assertTrue(main.contains("neonShadow(5, wordColor, 140, 65)"))
        assertTrue(main.contains("floatArrayOf(0f, 0.55f, 1f)"))
        assertFalse(main.contains("setGradientPositions"))
        assertTrue(main.contains("AdaptivePolicy.Ambient.STATIC"))
        assertTrue(main.contains("AdaptivePolicy.Ambient.FULL"))
        assertTrue(main.contains("AdaptivePolicy.typeFactor"))
        assertTrue(main.contains("isPowerSaveMode"))
        assertTrue(main.contains("isLowRamDevice"))
        // Scroll only below sub-micro, at the tier budget.
        assertTrue(main.contains("mainFit.scrollFallback"))
        assertTrue(main.contains("reservedDp = mainReservedDp()"))
        assertTrue(main.contains("mainFit.budgetDp(mainTwoColumn)"))
        assertFalse(main.contains("rightScroll"))
        // Targets shrink only through the fit tier, traffic
        // weight no longer balloons the card on tall phones.
        assertTrue(main.contains("layoutDp(mainFit.touchDp)"))
        assertTrue(main.contains("MATCH_PARENT, 0, 1.7f"))
        assertFalse(main.contains("never shrunk to fit"))
        // Text fit: slogan and every constrained fixed
        // label autosize before ellipsis, footer rides the
        // same policy, hero label fits its disc chord.
        assertTrue(main.contains("setAutoSizeTextTypeUniformWithConfiguration"))
        assertTrue(main.contains("fitText(ts(DesignTokens.Type.Label))"))
        assertTrue(main.contains("AdaptivePolicy.fitTextSp(base, desired, available)"))
        assertTrue(main.contains("fitText(ts(DesignTokens.Type.Detail))"))
        assertTrue(main.contains("fitText(DesignTokens.Type.Body)"))
        val heroCandidates = listOf(
            File("src/main/java/app/wayout/HeroKeyView.kt"),
            File("app/src/main/java/app/wayout/HeroKeyView.kt"),
        )
        val hero = heroCandidates.first { it.exists() }.readText()
        assertTrue(hero.contains("measureText(labelText)"))
    }
}
