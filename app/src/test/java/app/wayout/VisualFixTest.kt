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
        // The encrypted-DNS block counter and Private DNS
        // warning were removed with the block on
        // 2026-12-26, and the whole user-chosen DNS feature
        // with them: no warning line, dropdown, manual
        // field, status line or test button may return.
        assertFalse(main.contains("EncryptedDns"))
        assertFalse(main.contains("privateDnsStrict"))
        assertFalse(
            main.contains(
                "Encrypted DNS attempts blocked this session",
            ),
        )
    }

    @Test
    fun statusCardContentsVerticallyCentered() {
        val main = source("MainActivity.kt")
        val card = main.substringAfter("val statusOpticalShiftDp =")
            .substringBefore("// Traffic widget")
        // Optical balance: total vertical padding stands,
        // the group shifts up by the first-to-last row
        // internal whitespace difference. Physical top and
        // bottom, so RTL and themes cannot unbalance it.
        assertTrue(card.contains("2 * mainFit.cardPadDp - statusTopPadDp"))
        assertTrue(card.contains("gravity = Gravity.CENTER_VERTICAL"))
        // Extra card height splits equally across the
        // three rows in every standing phase: wrap height
        // plus equal weight never shrinks a natural row
        // or a touch target, and no row is ever gone, so
        // connecting, connected and failed share geometry.
        assertTrue(card.split("LinearLayout.LayoutParams.WRAP_CONTENT,\n                1f,").size == 4)
        assertTrue(card.contains("minimumHeight = mainBox()"))
        assertFalse(card.contains("line3Row.visibility"))
        // Inter-row spacing is margin between row boxes,
        // never top padding inside a row pushing its
        // glyphs below the row center.
        assertTrue(card.contains("setMargins(0, layoutDp(4), 0, 0)"))
        assertTrue(card.contains("setMargins(0, layoutDp(6), 0, 0)"))
        assertFalse(card.contains("setPadding(0, layoutDp(4), 0, 0)"))
        assertFalse(card.contains("setPadding(0, layoutDp(6), 0, 0)"))
        // Every line centers its own glyphs vertically;
        // start alignment keeps Persian at the right.
        assertTrue(card.contains("Gravity.START or Gravity.CENTER_VERTICAL"))
    }

    @Test
    fun chipTextCenteredExact() {
        val main = source("MainActivity.kt")
        // Risk pill: the column stretches it to the wider
        // fraud line, so center gravity plus equal padding
        // is what centers the words (user screenshot
        // 2026-12-25). Physical center: RTL mirrors the
        // column, never the centering.
        val pill = main.substringAfter("Cleanness.Level.VERY_HIGH")
            .substringBefore("Fraud score")
        assertTrue(pill.contains("gravity = Gravity.CENTER"))
        assertTrue(pill.contains("textAlignment = View.TEXT_ALIGNMENT_CENTER"))
        assertTrue(pill.contains(
            "setPadding(dp(DesignTokens.Space.S1 + 4), dp(6), " +
                "dp(DesignTokens.Space.S1 + 4), dp(6))",
        ))
        // Version chip and the full width connections exit
        // chip bar center the same way.
        val version = main.substringAfter("text = \"v\${info.version}\"")
            .substringBefore("content.addView(titleRow)")
        assertTrue(version.contains("gravity = Gravity.CENTER"))
        val exitChip = main.substringAfter("if (exitChip.isNotEmpty())")
            .substringBefore("body.addView(row)")
        assertTrue(exitChip.contains("gravity = Gravity.CENTER"))
        assertFalse(exitChip.contains("gravity = Gravity.START"))
        // Check chips: icon and label one centered group,
        // symmetric relative padding, mirrored in Persian.
        val check = main.substringAfter("private fun checkChip(")
            .substringBefore("private fun infoCard(")
        assertTrue(check.contains("gravity = Gravity.CENTER"))
        assertTrue(check.contains("setPaddingRelative(dp(11), dp(6), dp(11), dp(6))"))
        assertFalse(check.contains("dp(9), dp(6), dp(11)"))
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
        // No DNS test stands to void: the feature is gone.
        assertFalse(main.contains("dnsTestInvalidate"))
        assertFalse(main.contains("Test DNS"))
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

    @Test
    fun selectorLabelsLogicalStartAndFooterClearsNavigation() {
        val main = source("MainActivity.kt")
        // Every selector label rides the one helper:
        // locale text direction and view-start alignment
        // pin Persian and Latin labels to the same logical
        // start edge, radio trailing (device report
        // 2026-12-25, Latin labels beside the radio).
        val helper = main.substringAfter("private fun selectorLabel(")
            .substringBefore("private fun selectedCheckSlot(")
        assertTrue(helper.contains("textDirection = appTextDirection()"))
        // Paragraph direction follows the app language,
        // never the phone system locale: the locale
        // constant reads the system default, which the
        // app deliberately never mutates (2026-12-25).
        assertFalse(main.contains("TEXT_DIRECTION_LOCALE"))
        assertTrue(main.contains("if (L10n.isFa) View.TEXT_DIRECTION_RTL"))
        // Persian family pins: traffic LTR island, country
        // text real 62 percent, score fraction LTR, legend
        // pairs, dialog inset never erased by zero.
        assertTrue(main.contains("layoutDirection = View.LAYOUT_DIRECTION_LTR"))
        assertTrue(main.contains("weightSum = 1f"))
        assertTrue(main.contains("val pair = LinearLayout(this)"))
        assertTrue(main.contains("maxOf(bars[3], lastBarInsetsPx[3])"))
        assertTrue(helper.contains("textAlignment = View.TEXT_ALIGNMENT_VIEW_START"))
        assertTrue(helper.contains("gravity = Gravity.START"))
        // Language, theme, accent, mode and routing
        // source: five call sites beside the definition.
        // The DNS dropdown rows are gone with the feature.
        assertTrue(main.split("selectorLabel(").size == 7)
        // No bottom dam (user order 2026-12-25, remove
        // it completely): gesture insets never fold into
        // layout padding, the navigation bar is
        // transparent with no contrast scrim, neither
        // main scroller clips to padding, and the bottom
        // inset rides inside the scrolled content as end
        // padding so cards scroll behind the pill and
        // the footer rests clear of it.
        assertFalse(main.contains("mandatorySystemGestures"))
        assertFalse(main.contains("systemGestures()"))
        assertTrue(main.contains("window.navigationBarColor = Color.TRANSPARENT"))
        assertTrue(main.contains("isNavigationBarContrastEnforced = false"))
        val outer = main.substringAfter("val mainOuter: View =")
            .substringBefore("mainOuter.background")
        assertTrue(outer.contains("clipToPadding = false"))
        assertFalse(outer.contains("clipToPadding = true"))
        val right = main.substringAfter("val rightScroll = ScrollView(this).apply {")
            .substringBefore("if (L10n.isFa)")
        assertTrue(right.contains("clipChildren = false"))
        assertTrue(right.contains("clipToPadding = false"))
        assertTrue(main.contains("mainRightColumn?.setPadding(0, 0, 0, endPad)"))
        assertTrue(main.contains("root.setPadding(0, 0, 0, endPad)"))
        // Swipe up on any card always scrolls, and the
        // hero and status card stand: weighted main
        // sections stand zero height plus weight, the
        // platform road inside an exact body. Wrap
        // height plus weight broke it on device
        // (2026-12-25): traffic took most of the
        // screen, hero and status squeezed out. Scroll
        // range comes from the stack and column
        // minimum heights at their fit budgets, in
        // every tier, raised by the navigation inset.
        assertFalse(main.contains("Wrap height plus weight"))
        assertTrue(main.split("Zero height plus weight").size == 8)
        assertTrue(main.contains("root.minimumHeight = layoutDp("))
        assertTrue(main.contains("private fun applyMainMinimums(disconnected: Boolean)"))
        assertTrue(main.contains("applyMainMinimums(disconnected)"))
        assertTrue(main.contains("mainStackRoot?.minimumHeight = if (disconnected)"))
        assertFalse(main.contains("if (mainFit.scrollFallback) {"))
    }

    @Test
    fun batchDServiceRoadsStand() {
        val service = source("WayOutVpnService.kt")
        // Stale retry and repost never strand a foreground
        // zombie or flip desired power; both record startId,
        // and so does a refused always-on stop.
        assertTrue(service.contains("stale retry with no session, service stopping"))
        assertTrue(service.contains("sessionStartId = startId"))
        assertTrue(service.contains("Judge the hold before claiming desired power"))
        assertTrue(service.contains("private fun stalePowerIntent("))
        // Retry keeps the held session snapshot.
        assertTrue(service.contains("it keeps the mode and kill switch snapshot"))
        // Duplicate stats thread: claim beside generation.
        assertTrue(service.contains("claim == statsClaimSeq.get()"))
        // Notification dedupe key: language, dark, always-on.
        assertTrue(service.contains("L10n.language, darkNow.toString()"))
        assertTrue(service.contains("Engine.alwaysOnActive.toString()"))
    }

    @Test
    fun batchDUiRoadsStand() {
        val main = source("MainActivity.kt")
        val hero = source("HeroKeyView.kt")
        val flag = source("FlagWashView.kt")
        val policy = source("AdaptivePolicy.kt")
        // API 29 window from decor or configuration, clamped.
        assertTrue(main.contains("window.decorView.height"))
        assertTrue(main.contains("minOf(decor, display)"))
        // Sheet handle tap dismisses non-modal; drag clamps.
        assertTrue(main.contains("event.eventTime - event.downTime < 400L"))
        assertTrue(main.contains("-dismissTravelPx.toFloat(), maxLiftPx"))
        // Focusable clickable surfaces, background haptic gate.
        assertTrue(main.contains("isFocusable = true"))
        assertTrue(main.contains("if (!activityStarted) return"))
        // Refresh snapshot and generation guard.
        assertTrue(main.contains("val refreshSessionGen = Engine.sessionGeneration()"))
        assertTrue(main.contains("Engine.exitIp != exitIpSnapshot"))
        // Traffic stale session zeroes; raw dynamic text.
        assertTrue(main.contains("trafficSessionGen != refreshSessionGen"))
        assertTrue(main.contains("private fun setRawTextIfChanged("))
        // Cleanness gauge clears without a matching IP, and
        // the sheet poll matches the score IP itself.
        assertTrue(main.contains("Engine.exitRisk?.ip == exitIp"))
        assertTrue(main.contains("Engine.exitRisk?.ip == polledIp"))
        // Ping and dot snap on stop.
        assertTrue(main.contains("if (pingTarget > 0) pingShown = pingTarget"))
        // Traffic description localized by parts; graph fill
        // spans the data alone.
        assertTrue(main.contains("L10n.t(\"Download\")"))
        assertTrue(main.contains("if (n == 1) w - pxPerSecond else xOf(0)"))
        // Panel width inside insets; landscape top clears
        // the top inset on panel and sheet.
        assertTrue(main.contains("windowWidthPx() - 2 * sideMargin"))
        assertTrue(main.contains("maxOf(bars[1], bars[3]) + dp(8)"))
        assertTrue(main.contains("dp(8) + lastBarInsetsPx[1]"))
        // Share snapshots hash credentials; share log
        // snapshot carries language and accent, set sorted.
        assertTrue(main.contains("password.hashCode(), password.length"))
        assertTrue(main.contains("stagedLanguage, stagedRoutingEnabled"))
        assertTrue(main.contains("perAppSet.sorted()"))
        // GPS reconcile off the main thread.
        assertTrue(main.contains("private fun reconcileGpsNoSessionAsync()"))
        // Hero snaps on detach and while paused.
        assertTrue(hero.contains("snapToTargets()"))
        assertTrue(hero.contains("!animate || !motionEnabled"))
        // Announcement re-offers on overlay close.
        assertTrue(main.contains("pendingPlainAnnouncement = entry"))
        assertTrue(main.contains("Re-offer on overlay close"))
        // Flag decode coalesces and caches current only.
        assertTrue(flag.contains("clean != latestRequestedCode"))
        assertTrue(flag.contains("clean == latestRequestedCode"))
        // Autosize comment matches the floor road.
        assertTrue(policy.contains("four fifths"))
        assertTrue(policy.contains("11sp readable floor"))
        // About provenance rows carry no dead click.
        assertFalse(main.contains("\"Different signing identity\"\n                },\n            ) { }"))
    }

    @Test
    fun noDnsFeatureStandsV0919RoadRestored() {
        val main = source("MainActivity.kt")
        val core = source("engine/CoreManager.kt")
        val engine = source("engine/Engine.kt")
        val dns = source("engine/DnsConfig.kt")
        val manual = source("engine/ManualRouting.kt")
        val l10n = source("L10n.kt")
        // No dropdown, manual field, status line or test
        // button in the settings UI, and no DNS strings
        // left to label one in any language.
        for (gone in listOf(
            "Manual DNS", "Remote DNS", "Domestic DNS",
            "Test DNS", "dnsDropdown", "dnsStatusRefresh",
            "stagedManualDns", "stagedDomesticDns",
        )) {
            assertFalse(gone, main.contains(gone))
            assertFalse(gone, l10n.contains("\"$gone\""))
        }
        // No selected-DNS plumbing: no preference reads, no
        // parser or presets, no test inbound or its port.
        for (gone in listOf(
            "manualDnsMode", "domesticDnsMode", "parseDns",
            "dnsPresetServers", "domesticDnsServers",
            "DNS_TEST_PORT", "socks-dns-test", "plain-dns",
        )) {
            assertFalse(gone, core.contains(gone))
            assertFalse(gone, engine.contains(gone))
            assertFalse(gone, dns.contains(gone))
            assertFalse(gone, manual.contains(gone))
        }
        // No routeOnly on either serving inbound: a sniffed
        // name replaces the destination and the exit
        // resolves it, the v0.9.19 road.
        assertFalse(core.contains("put(\"routeOnly\""))
        // The internal inbound always sniffs fakedns beside
        // http, tls and quic; the port-53 hijack stands.
        assertTrue(core.contains("add(JsonPrimitive(\"fakedns\"))"))
        assertTrue(dns.contains("put(\"outboundTag\", \"dns-out\")"))
        assertTrue(dns.contains("put(\"port\", \"53\")"))
        // Manual bypass, Iran routing and the private TUN
        // DNS feeding the hijack stand untouched.
        assertTrue(main.contains("Manual bypass"))
        assertTrue(source("WayOutVpnService.kt").contains("addDnsServer(TUN_DNS)"))
    }
}
