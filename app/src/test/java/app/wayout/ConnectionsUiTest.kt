// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Connections tab shape (user order 2026-12-25): tap-only
 * Speed Test / Connections tabs (swipe removed, it was
 * buggy on device; the slide animation stays), app
 * cards expanding on the M3 motion ladder, TCP and UDP chips both on
 * by default with the last enabled one locked on.
 */
class ConnectionsUiTest {

    private fun source(path: String): String {
        val candidates = listOf(
            File("src/main/$path"),
            File("app/src/main/$path"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("$path not found from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun tabsTapOnlyWithStandardTransition() {
        val main = source("java/app/wayout/MainActivity.kt")
        assertTrue(main.contains("class TabPagerLayout"))
        assertTrue(main.contains("pager.setPage(index, animate = true)"))
        // No swipe gesture: the pager class is gone whole,
        // with its intercept, drag and fling roads, so
        // vertical scroll and sheet drag stay clean.
        assertFalse(main.contains("SwipePagerLayout"))
        assertFalse(main.contains("neighborFor"))
        assertFalse(main.contains("targetPage"))
        // The section animation stays on the tab token,
        // RTL mirroring the slide direction.
        assertTrue(main.contains("val sign = if (forward != rtl) 1f else -1f"))
        assertTrue(
            main.contains(
                "to.animate().translationX(0f)",
            ),
        )
        // Height is the standing page alone: the GONE page
        // is never measured into a blank scroll, and a
        // rapid reverse tap slides back from the standing
        // translations instead of teleporting a full width.
        assertTrue(main.contains("val page = pages[currentPage]"))
        assertFalse(main.contains("Height is the tallest page"))
        assertTrue(main.contains("val toWasVisible = to.visibility == View.VISIBLE"))
        assertTrue(main.contains("if (!toWasVisible) to.translationX = sign * width"))
    }

    @Test
    fun motionTokensFollowMaterialLadderAndOsScale() {
        val tokens = source("java/app/wayout/DesignTokens.kt")
        // M3 ladder by surface size, never one speed for all.
        for (token in listOf(
            "const val ExpandMs = 300L",
            "const val CollapseMs = 250L",
            "const val SheetEnterMs = 400L",
            "const val SheetExitMs = 300L",
            "const val TabMs = 300L",
            "const val FullscreenMs = 450L",
            "const val FadeMs = 200L",
            "const val SettleMinMs = 120L",
            "const val SettleMaxMs = 300L",
        )) {
            assertTrue(token, tokens.contains(token))
        }
        assertFalse(tokens.contains("StandardMs"))
        // Emphasized expand, accelerate collapse and exit,
        // decelerate sheet entrance, standard decelerate
        // fades. The legacy gentle curve is gone whole.
        assertTrue(tokens.contains("PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f)"))
        assertTrue(tokens.contains("PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f)"))
        assertTrue(tokens.contains("PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f)"))
        assertTrue(tokens.contains("PathInterpolator(0.0f, 0.0f, 0.0f, 1.0f)"))
        assertFalse(tokens.contains("0.4f, 0.0f, 0.2f"))
        val main = source("java/app/wayout/MainActivity.kt")
        assertFalse(main.contains("expandCurve"))
        assertFalse(main.contains("StandardMs"))
        // Tab slide on its token, chevrons timed with cards.
        assertTrue(main.contains("setDuration(DesignTokens.Motion.TabMs)"))
        assertTrue(main.contains("animateSubmenuBody(body, opening)"))
        // OS scale exactly once: only the OverScroller
        // settle and exit-timed delays read it, through one
        // helper. ValueAnimator roads never multiply it.
        assertTrue(main.contains("fun osScaledMs(baseMs: Long): Long"))
        assertTrue(main.contains("ValueAnimator.getDurationScale()"))
        assertEquals(
            1,
            main.split("Settings.Global.ANIMATOR_DURATION_SCALE").size - 1,
        )
        assertTrue(main.contains("val settleMs = osScaledMs("))
        // The connections animation guard is a wall-clock
        // deadline on the same scaled road, and a sheet
        // that cannot grow never takes the fullscreen
        // settle token for landing back at rest.
        assertTrue(main.contains("animatingUntilMs = System.currentTimeMillis() +"))
        assertTrue(main.contains("val growing = maxLiftPx > 0f"))
        assertFalse(main.contains("targetLiftPx >= maxLiftPx ->"))
    }

    @Test
    fun headerTotalsNeverEllipsize() {
        val main = source("java/app/wayout/MainActivity.kt")
        // Two equal total columns in header and destination rows.
        assertTrue(main.contains("fun totalColumn("))
        assertTrue(main.contains("fun entryColumn("))
        // Only package and destination truncate, in the middle.
        assertTrue(
            main.split("TextUtils.TruncateAt.MIDDLE").size >= 3,
        )
        assertFalse(main.contains("Received\")} \${bytesText(group.receivedBytes)}"))
    }

    @Test
    fun tcpUdpChipsBothOnLastOneLocked() {
        val main = source("java/app/wayout/MainActivity.kt")
        // Both on by default; the choice survives recreation
        // through preserved state seeded true, never false.
        assertTrue(
            main.contains(
                "private var preservedConnectionsTcp: Boolean = true",
            ),
        )
        assertTrue(
            main.contains(
                "private var preservedConnectionsUdp: Boolean = true",
            ),
        )
        assertTrue(main.contains("var tcpOn = preservedConnectionsTcp"))
        assertTrue(main.contains("var udpOn = preservedConnectionsUdp"))
        assertTrue(main.contains("if (!tcpOn || udpOn) tcpOn = !tcpOn"))
        assertTrue(main.contains("if (!udpOn || tcpOn) udpOn = !udpOn"))
        assertFalse(main.contains("udpOnly"))
    }

    @Test
    fun chevronRotatesInPlaceAndExpandNeverOvershoots() {
        val main = source("java/app/wayout/MainActivity.kt")
        // Fixed square vector chevron, no padded text glyph
        // orbiting off its pivot into the Active text.
        assertFalse(main.contains("text = \"\\u25be\""))
        assertTrue(
            main.contains(
                "LinearLayout.LayoutParams(dp(32), dp(32))",
            ),
        )
        assertTrue(
            main.contains("scaleType = ImageView.ScaleType.CENTER"),
        )
        // Expand measures the exact final width, so the
        // target height is the settled height: no overshoot
        // and no WRAP_CONTENT snap back at the end.
        assertTrue(
            main.contains(
                "parentWidth, View.MeasureSpec.EXACTLY,",
            ),
        )
        assertFalse(
            main.contains(
                "parentWidth, View.MeasureSpec.AT_MOST,",
            ),
        )
        // Height values clamp inside the travelled range,
        // and the one-second re-render never rebuilds the
        // list under a running card animation.
        assertTrue(main.contains("coerceIn(0, from)"))
        assertTrue(
            main.contains(
                "if (System.currentTimeMillis() < animatingUntilMs) return",
            ),
        )
    }

    @Test
    fun tickUpdatesValuesInPlaceNeverRebuilds() {
        val main = source("java/app/wayout/MainActivity.kt")
        // Structure-only signature: volatile totals and
        // rates are not in it, so a one-second tick cannot
        // remove and re-inflate the whole list on the main
        // thread and destroy the header under the finger.
        assertTrue(main.contains("val baseStructure = listOf<Any?>("))
        assertTrue(main.contains("valueUpdaters"))
        assertTrue(main.contains("setTextIfChanged"))
        assertTrue(main.contains("tapExpandedSync = true"))
        assertFalse(main.contains("append(e.upTotal)"))
        assertFalse(main.contains("append(g.sentBytes)"))
        // Rank swaps are not structure: the signature is
        // an order-independent membership hash with field
        // separators inside each entry hash, so totals
        // moving groups past each other update in place
        // instead of rebuilding, and no sort or giant
        // concatenated string runs per tick.
        assertTrue(main.contains("entrySum += h"))
        assertTrue(main.contains("entryXor = entryXor xor (h * 31L)"))
        assertTrue(main.contains("groupXor = groupXor xor (h * 31L)"))
        assertFalse(main.contains("shown.sortedBy { it.id }"))
        assertFalse(main.contains("snapshot.groups.sortedBy { it.uid }"))
        // Chip style lands before the animation guard, so a
        // chip tapped mid-expand never reads stale.
        val styleAt = main.indexOf("styleFilters(protoCount(active), protoCount(closed))")
        val guardAt = main.indexOf(
            "if (System.currentTimeMillis() < animatingUntilMs) return",
        )
        assertTrue(styleAt in 0 until guardAt)
    }

    @Test
    fun expandRevealClipsNeverSquashesAndBarsFollowTheme() {
        val main = source("java/app/wayout/MainActivity.kt")
        // Clipped reveal: wrapper height animates, body
        // pinned at settled height, children never
        // remeasure or squash (device video 2026-12-25).
        assertTrue(main.contains("private fun submenuWrapper(body: LinearLayout): FrameLayout"))
        assertTrue(main.contains("clipChildren = true"))
        assertTrue(main.contains("body.layoutParams.height = target"))
        assertTrue(main.contains("wrapper.layoutParams.height ="))
        assertFalse(main.contains("body.layoutParams.height = from"))
        // Main-button haptic on every button in the app
        // (user order 2026-12-25), once per tap: every
        // click goes through setHapticClickListener, the
        // expand road itself is silent so a card tap and
        // its secondary closes never buzz twice, and the
        // only plain click sites left are the helper and
        // the three switch rows whose flip buzzes in the
        // checked-change road.
        assertTrue(main.contains("private fun View.playMainHaptic()"))
        assertTrue(main.contains("HapticFeedbackConstants.CONFIRM"))
        assertTrue(main.contains("HapticFeedbackConstants.LONG_PRESS"))
        assertFalse(main.contains("wrapper.performHapticFeedback("))
        assertEquals(4, main.split("setOnClickListener {").size - 1)
        // Exactly 69 haptic click sites stand after the
        // DNS feature removal took its two dropdown
        // headers and Test DNS button with it (72 before,
        // CI red da35e42f). Exact, so a button losing its
        // haptic or a new silent button fails here.
        assertEquals(69, main.split("setHapticClickListener {").size - 1)
        // Helper definition, click road, two switch roads
        // and the sheet handle tap road.
        assertEquals(5, main.split("playMainHaptic()").size - 1)
        assertTrue(main.contains("suppressHapticOnce = checkNow"))
        // Every window, fullscreen sheet and panel alike,
        // carries light bar icons exactly in light theme.
        assertTrue(main.contains("private fun applySystemBarAppearance(target: Window)"))
        assertEquals(3, main.split("applySystemBarAppearance(").size - 1 - 1)
        assertTrue(main.contains("SYSTEM_UI_FLAG_LIGHT_STATUS_BAR"))
        // Decor installs before the controller read: the
        // main window calls this before setContentView,
        // and PhoneWindow.getInsetsController dereferences
        // the decor directly, so the bare read crashed
        // every launch (device logcat 2026-12-25).
        val decorAt = main.indexOf("val decor = target.decorView")
        val controllerAt = main.indexOf("val controller = target.insetsController")
        assertTrue(decorAt in 0 until controllerAt)
    }

    @Test
    fun appLabelsFollowStandingLanguage() {
        val main = source("java/app/wayout/MainActivity.kt")
        // PackageManager labels can stay cached in the
        // previous app locale across recreation: Persian
        // app names stood in Connections after switching
        // back to English (device report 2026-12-25).
        // The label resource reads through a package
        // context pinned to the standing locale.
        val helper = main.substringAfter("private fun localizedAppLabel(")
            .substringBefore("private fun localeTextDirection(")
        assertTrue(helper.contains("L10n.localeFor(L10n.language)"))
        assertTrue(helper.contains("config.setLocale(locale)"))
        assertTrue(helper.contains("createPackageContext(info.packageName, 0)"))
        assertTrue(helper.contains(".resources.getString(info.labelRes)"))
        assertTrue(helper.contains("info.nonLocalizedLabel"))
        // Connections and the per-app picker both ride
        // the helper; no raw platform label stands.
        assertTrue(main.split("localizedAppLabel(").size == 4)
        assertFalse(main.contains("label = pm.getApplicationLabel(info)"))
        // The identity cache key carries the language, so
        // a Persian label can never serve English.
        assertTrue(main.contains(
            "val identityKey = L10n.language + \"\\u0000\" + group.packageName",
        ))
        assertTrue(main.contains("appIdentityCache.getOrPut(identityKey)"))
    }

    @Test
    fun expandedPreservedOnTapAndTickStopsHidden() {
        val main = source("java/app/wayout/MainActivity.kt")
        val page = main.substringAfter("private fun buildConnectionsPage(")
            .substringBefore("private inner class SpeedGaugeView")
        // Expanded choice preserved at the tap, not at the
        // next tick render the animation guard delays.
        val tap = page.substringAfter("header.setHapticClickListener {")
        assertTrue(tap.contains("preservedConnectionsExpanded.addAll(expandedApps)"))
        // Tick stops hidden or stopped, restarts on tab
        // select and on activity return.
        assertTrue(page.contains("if (!activityStarted || !page.isShown) return@Runnable"))
        assertTrue(page.contains("connectionsTickRestart = restart"))
        assertTrue(main.contains("connectionsTickRestart?.invoke()"))
        // Speed gauge animators stop on the hidden tab.
        val gauge = main.substringAfter("private inner class SpeedGaugeView(")
        assertTrue(gauge.contains("private var chainVisible = true"))
        assertTrue(gauge.contains("override fun onVisibilityChanged("))
        assertTrue(gauge.contains("override fun onWindowVisibilityChanged("))
    }

    @Test
    fun persianAlignmentsLogicalAndDataIsolated() {
        val main = source("java/app/wayout/MainActivity.kt")
        val page = main.substringAfter("private fun buildConnectionsPage(")
            .substringBefore("private inner class SpeedGaugeView")
        // Totals and rates share one RTL isolate and the
        // logical start anchor in both columns, first
        // paint and tick updater alike: no LTR isolate
        // stands anywhere on the page.
        assertFalse(page.contains("L10n.isolate("))
        assertTrue(page.split("TEXT_ALIGNMENT_VIEW_START").size >= 8)
        assertTrue(page.contains("gravity = Gravity.START"))
        // LTR data (package, destination, remote host)
        // keeps LTR paragraph order anchored at the
        // logical start; age and active count anchor at
        // the logical end in the locale paragraph.
        assertTrue(page.split("TEXT_DIRECTION_LTR").size == 4)
        assertTrue(page.split("TEXT_ALIGNMENT_VIEW_END").size == 3)
        assertTrue(page.contains("Gravity.END or Gravity.CENTER_VERTICAL"))
        // App names carry no isolate; exit chip is one
        // RTL unit centered in the locale paragraph.
        assertTrue(page.contains("text = identity.second"))
        assertTrue(page.contains("text = L10n.isolateRtl(exitChip)"))
        // Footer mirrors as one centered row in Persian,
        // label centered in the locale paragraph.
        val footer = main.substringAfter("val footerText =")
            .substringBefore("footer.addOnLayoutChangeListener")
        assertTrue(footer.contains("View.LAYOUT_DIRECTION_RTL"))
        assertTrue(footer.contains("TEXT_ALIGNMENT_CENTER"))
        assertTrue(footer.contains("marginStart = layoutDp(6)"))
    }
}
