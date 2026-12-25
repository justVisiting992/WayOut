// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Visual apparent-bug batch wiring: each fix stands in
 * the file that owns it, so a later edit cannot quietly
 * drop one half of a pair (reserve without slot, seed
 * without signature, test without invalidation).
 */
class VisualFixTest {

    private fun source(name: String): String {
        val candidates = listOf(
            File("src/main/java/app/wayout/$name"),
            File("app/src/main/java/app/wayout/$name"),
        )
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun mainScreenGeometryStands() {
        val main = source("MainActivity.kt")
        // Banner slot reserved in the fit only while it
        // can stand; disconnected layout collapses it.
        assertTrue(main.contains("bannerVisible = !notificationsGranted() &&"))
        assertTrue(main.contains("notificationsGranted() || notifNoteDismissed ->"))
        // Fixed slots never collapse.
        assertTrue(main.contains("setVisibilityIfChanged(starView, View.INVISIBLE)"))
        assertTrue(main.contains("setVisibilityIfChanged(liveDot, View.INVISIBLE)"))
        assertFalse(main.contains("liveDot, View.GONE"))
        // Scroll fallback wraps at the content budget.
        assertTrue(main.contains("mainFit.contentBudgetDp("))
        assertTrue(main.contains("root.minimumHeight = layoutDp("))
        // Cards over the hero glow in both languages:
        // the landscape scroll wrapper carries the column.
        assertTrue(main.contains("rightScroll.bringToFront()"))
        // dp lengths round, hairlines never vanish.
        assertTrue(main.contains("coerceAtLeast(1)"))
        assertFalse(main.contains("(value * metrics.density).toInt()"))
    }

    @Test
    fun initialGentleHeartbeatStands() {
        val main = source("MainActivity.kt")
        val ring = source("PulseRingView.kt")
        val hero = source("HeroKeyView.kt")
        // Initial gentle heartbeat approved 2026-12-17:
        // 2.6 s double beat, decelerate easing, plain ring.
        assertTrue(main.contains("beatHolder(View.SCALE_X, 1.04f, 1.095f, 1.072f)"))
        assertTrue(main.contains("beatHolder(View.ALPHA, 0.30f, 0.90f, 0.62f)"))
        val pulse = main.substringAfter("private fun startPulse()")
            .substringBefore("private fun stopPulse()")
        assertTrue(pulse.contains("duration = 2600"))
        assertTrue(pulse.contains("interpolator = DecelerateInterpolator()"))
        assertFalse(pulse.contains("LinearInterpolator"))
        assertTrue(hero.contains("beat(0.11f, 0.07f, 1f)"))
        assertTrue(hero.contains("beat(0.33f, 0.09f, 0.55f)"))
        // No landscape arc field around the key, either shape.
        assertFalse(main.contains("fieldRings"))
        assertFalse(main.contains("startField"))
        assertFalse(main.contains("FieldMode"))
        assertFalse(ring.contains("segments"))
        assertTrue(ring.contains("canvas.drawCircle(cx, cy, discR + 3f * unit, ringPaint)"))
    }

    @Test
    fun sheetsDialogsAndFieldsStand() {
        val main = source("MainActivity.kt")
        // Sheet outline matches its square bottom.
        assertTrue(main.contains("outline.setPath(path)"))
        // Nested downward drag dismisses a modal sheet.
        assertTrue(main.contains("contentScrollY <= 0"))
        // Small dialogues scroll instead of clipping.
        assertTrue(main.contains("cappedDialogScroll(TextView(this).apply {"))
        // Manual field scrolls its own overflow.
        assertTrue(main.contains("requestDisallowInterceptTouchEvent("))
        // Status bar icons through the platform controller.
        assertTrue(main.contains("setSystemBarsAppearance("))
    }

    @Test
    fun interactionAndDataRacesStand() {
        val main = source("MainActivity.kt")
        // One buzz per gesture: the click road buzzes,
        // the expand road stays silent.
        assertTrue(main.contains("quickOffLanding"))
        assertTrue(main.contains("private fun View.setHapticClickListener"))
        assertFalse(main.contains("wrapper.performHapticFeedback("))
        // DNS test voided by a staged change.
        assertTrue(main.contains("dnsTestInvalidate()"))
        assertTrue(main.contains("dnsTestGen++"))
        // Connections seed once, show more is a control.
        assertTrue(main.contains("preservedConnectionsSeeded"))
        assertTrue(main.contains("groupLimit += 30"))
        assertTrue(main.contains("rowLimit += 30"))
        assertTrue(main.contains("L10n.ago(seconds)"))
    }

    @Test
    fun gaugeAndPreviewContrastStand() {
        val main = source("MainActivity.kt")
        val tokens = source("DesignTokens.kt")
        val l10n = source("L10n.kt")
        assertTrue(main.contains("L10n.percent(percent)"))
        assertTrue(main.contains("L10n.gaugeNumber(number)"))
        assertFalse(main.contains("drawText(\"DONE\""))
        assertTrue(l10n.contains("fun percent(n: Int)"))
        assertTrue(tokens.contains("fun contrastRatio("))
        assertTrue(tokens.contains("fun previewOn("))
        assertTrue(main.contains("DesignTokens.previewOn("))
        // Daylight text steps clear 4.5:1 on white.
        assertTrue(tokens.contains("0xFF047857"))
        assertTrue(tokens.contains("0xFF0369A1"))
        assertFalse(tokens.contains("0xFF059669"))
    }
}
