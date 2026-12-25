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
        // Between anchors fields interpolate: traffic
        // spare gives first, targets stay 48dp at 700dp.
        val mid = AdaptivePolicy.fit(700f, 1f, false)
        assertTrue(mid.trafficCardDp in 140..208)
        assertTrue(mid.graphDp in 56..96)
        assertEquals(48, mid.touchDp)
        // Only compact heights shrink targets, gradually,
        // 36dp at micro split screen, 32 at sub-micro.
        assertEquals(44, AdaptivePolicy.fit(560f, 1f, false).touchDp)
        assertTrue(AdaptivePolicy.fit(480f, 1f, false).touchDp in 40..44)
        assertEquals(36, AdaptivePolicy.fit(410f, 1f, false).touchDp)
        // Every fit budgets under the window that selects
        // it, portrait, landscape and banner alike.
        for (height in 360..960 step 20) {
            val fit = AdaptivePolicy.fit(height.toFloat(), 1f, false)
            assertTrue(fit.scrollFallback || fit.portraitBudgetDp <= height)
            val bannerFit = AdaptivePolicy.fit(
                height.toFloat(), 1f, false, bannerVisible = true,
            )
            assertTrue(bannerFit.scrollFallback || bannerFit.budgetDp(false, true) <= height)
        }
        for (height in 320..860 step 20) {
            val fit = AdaptivePolicy.fit(height.toFloat(), 1f, true)
            assertTrue(fit.scrollFallback || fit.rightColumnBudgetDp <= height)
        }
        // Short portrait-fit math stands the graph down;
        // actual landscape never uses it, see below.
        assertEquals(0, AdaptivePolicy.fit(400f, 1f, true).graphDp)
        // Landscape stands natural and scrolls (user order
        // 2026-12-25): the tall anchor whole at a landscape
        // phone height, two columns or narrow single, large
        // font and split alike. Cards keep design height,
        // targets stay 48dp, graph stands, key proper.
        for (twoColumn in listOf(true, false)) {
            for (font in listOf(1f, 1.5f, 2f)) {
                val land = AdaptivePolicy.fit(
                    360f, font, twoColumn, landscapeScroll = true,
                )
                assertEquals(184, land.keyDp)
                assertEquals(208, land.trafficCardDp)
                assertEquals(96, land.graphDp)
                assertEquals(48, land.touchDp)
                assertEquals(64, land.countryDp)
                assertFalse(land.scrollFallback)
            }
        }
        // Monotonic in height: one dp taller never
        // shrinks the key, a card or a target.
        var previous = AdaptivePolicy.fit(360f, 1f, false)
        for (height in 361..960) {
            val fit = AdaptivePolicy.fit(height.toFloat(), 1f, false)
            assertTrue(fit.keyDp >= previous.keyDp)
            assertTrue(fit.trafficCardDp >= previous.trafficCardDp)
            assertTrue(fit.touchDp >= previous.touchDp)
            assertTrue(fit.countryDp >= previous.countryDp)
            previous = fit
        }
        // Monotonic in font scale: larger type never
        // grows a section, and the reserve is gradual,
        // not whole tier steps.
        var previousKey = Int.MAX_VALUE
        for (scale in listOf(1f, 1.15f, 1.3f, 1.5f, 1.75f, 2f)) {
            val key = AdaptivePolicy.fit(900f, scale, false).keyDp
            assertTrue(key <= previousKey)
            previousKey = key
        }
        assertTrue(AdaptivePolicy.fit(900f, 1.3f, false).keyDp > 160)
        // Reserved insets come out of the window before
        // the fit stands.
        assertTrue(
            AdaptivePolicy.fit(900f, 1f, false, reservedDp = 100f).keyDp < 184,
        )
        assertEquals(
            184,
            AdaptivePolicy.fit(900f, 1f, false, reservedDp = 76f).keyDp,
        )
        // The banner slot is the tier's own touch size
        // plus padding and gap, inside the budget.
        val bannerFit = AdaptivePolicy.fit(
            900f, 1f, false, bannerVisible = true,
        )
        assertEquals(
            bannerFit.portraitBudgetDp + bannerFit.touchDp + 16 +
                bannerFit.gapDp,
            bannerFit.budgetDp(false, true),
        )
        // Content budget excludes root padding the outer
        // scroll view already carries.
        assertEquals(
            bannerFit.budgetDp(false, true) -
                (2 * bannerFit.rootPadDp + 4),
            bannerFit.contentBudgetDp(false, true),
        )
        // Below sub-micro the page scrolls instead of
        // clipping; a large font in a short window too.
        val subMicro = AdaptivePolicy.fit(360f, 1f, false)
        assertEquals(32, subMicro.touchDp)
        assertFalse(subMicro.scrollFallback)
        assertTrue(AdaptivePolicy.fit(320f, 1f, false).scrollFallback)
        assertTrue(AdaptivePolicy.fit(360f, 2f, false).scrollFallback)
        assertFalse(AdaptivePolicy.fit(900f, 1f, false).scrollFallback)
    }

    @Test
    fun textFitsBeforeEllipsisInEveryLanguage() {
        // Floor is proportional with an 11sp readable minimum.
        assertEquals(11f, AdaptivePolicy.autoSizeMinSp(12f), 0.001f)
        assertEquals(10f, AdaptivePolicy.autoSizeMinSp(10f), 0f)
        assertEquals(12.8f, AdaptivePolicy.autoSizeMinSp(16f), 0.001f)
        assertEquals(6f, AdaptivePolicy.autoSizeMinSp(6f), 0f)
        // Fits already: base stands, never grows.
        assertEquals(12f, AdaptivePolicy.fitTextSp(12f, 100f, 168), 0f)
        assertEquals(12f, AdaptivePolicy.fitTextSp(12f, 0f, 168), 0f)
        assertEquals(12f, AdaptivePolicy.fitTextSp(12f, 100f, 0), 0f)
        // The slogan case: desired wider than the header
        // share shrinks proportionally, above the floor.
        val slogan = AdaptivePolicy.fitTextSp(12f, 190f, 168)
        assertEquals(AdaptivePolicy.autoSizeMinSp(12f), slogan, 0f)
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
        assertEquals(AdaptivePolicy.autoSizeMinSp(12f), scaled, 0f)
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
        assertFalse(main.contains("AdaptivePolicy.Ambient.FULL"))
        assertTrue(main.contains("AdaptivePolicy.typeFactor"))
        assertTrue(main.contains("isPowerSaveMode"))
        assertTrue(main.contains("isLowRamDevice"))
        // Portrait fit, landscape natural scroll: the fit
        // order was portrait only (user order 2026-12-25).
        // Two columns scroll the right column, narrow
        // landscape the whole stack, and the single-column
        // fill-viewport scroller hops in whenever minimum
        // content height exceeds the window, any
        // orientation, split shape or font scale.
        assertTrue(main.contains("private fun applyMainMinimums(disconnected: Boolean)"))
        assertFalse(main.contains("mainFit.scrollFallback"))
        assertTrue(main.contains("reservedDp = mainReservedDp()"))
        assertTrue(main.contains("mainFit.contentBudgetDp("))
        assertTrue(main.contains("landscapeScroll = mainLandscape"))
        assertTrue(main.contains("val rightScroll = ScrollView(this)"))
        assertEquals(
            2,
            Regex("isFillViewport = true").findAll(
                main.substringBefore("localeTextDirection(mainOuter)"),
            ).count(),
        )
        // Targets shrink only through the fit tier, traffic
        // weight no longer balloons the card on tall phones.
        assertTrue(main.contains("layoutDp(mainFit.touchDp)"))
        assertTrue(main.contains("1.7f,"))
        // Original disconnected screen: status row, banner,
        // status card and traffic card collapse while Off,
        // key takes all freed portrait weight (5.7 = hero
        // 2.6 + status 1.4 + traffic 1.7), two-column right
        // side bottom-aligns country and footer, and no
        // slack view absorbs the middle (user order
        // 2026-12-25). Standing phases keep the weights.
        assertTrue(main.contains("if (disconnected) View.GONE else View.VISIBLE"))
        assertTrue(main.contains("val wantedWeight = if (disconnected) 5.7f else 2.6f"))
        assertTrue(main.contains("if (disconnected) Gravity.BOTTOM else Gravity.TOP"))
        assertFalse(main.contains("mainSlack"))
        assertTrue(main.contains("2.6f,"))
        assertTrue(main.contains("1.4f,"))
        assertTrue(main.contains("1.15f,"))
        assertTrue(main.contains("1.3f,"))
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

    @Test
    fun persianBudgetPaysForVazirmatnLineHeights() {
        // Vazirmatn line box 1.5625em: 13sp footer 20.3dp,
        // country label plus value about 45dp before
        // padding. Persian budget terms must cover them.
        val fa = AdaptivePolicy.fit(900f, 1f, false, persian = true)
        val en = AdaptivePolicy.fit(900f, 1f, false)
        assertTrue(fa.footerDp >= 21)
        assertTrue(fa.headerFloorDp >= 60)
        assertTrue(fa.countryContentDp > en.countryContentDp)
        assertTrue(fa.statusContentDp > en.statusContentDp)
        assertTrue(fa.portraitBudgetDp > en.portraitBudgetDp)
        // Same window, Persian never budgets over it.
        for (height in 410..900 step 10) {
            val fit = AdaptivePolicy.fit(
                height.toFloat(), 1f, false, persian = true,
            )
            assertTrue(
                fit.scrollFallback || fit.portraitBudgetDp <= height,
            )
        }
    }
}
