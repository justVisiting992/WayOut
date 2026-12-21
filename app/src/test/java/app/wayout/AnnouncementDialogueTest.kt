// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Announcement dialogue height contract. The dialogue is a
 * floating centered panel like the settings menu, never a
 * fullscreen sheet. Its height adjusts to the content: it
 * grows to fit the whole message, caps at the settings menu
 * height for the window as it stands, and only then does
 * the title and body scroll, with the buttons pinned below
 * outside the scroll. The cap arithmetic is the settings
 * panel arithmetic itself, landscape margins and portrait
 * scroll fraction included, and the scroll cap reserves the
 * buttons at their measured height, so rotation, landscape
 * and font scale all land on the same road. Source checks,
 * like NoScrollBarsTest, because the measure road itself
 * needs a device to prove.
 */
class AnnouncementDialogueTest {

    private fun main(): String {
        val candidates = listOf(
            File("src/main/java/app/wayout/MainActivity.kt"),
            File("app/src/main/java/app/wayout/MainActivity.kt"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("MainActivity.kt not found")
        return file.readText()
    }

    @Test
    fun announcementFloatsAndCapsAtSettingsHeight() {
        val main = main()
        // Wrap shape, not the stretched fixed menu height,
        // capped at the settings height.
        assertTrue(
            main.contains(
                "CenterPanelSession(\n" +
                    "            stretchMenu = false,\n" +
                    "            capAtSettingsHeight = true,",
            ),
        )
        // The cap is the settings panel arithmetic: landscape
        // fills the space between its margins, portrait is
        // the settings chrome around the SheetMaxFraction
        // scroll, never past 94 percent less the margins.
        assertTrue(main.contains("fun settingsHeightCapPx()"))
        assertTrue(
            main.contains(
                "DesignTokens.Component.SheetMaxFraction",
            ),
        )
        assertTrue(main.contains("windowHeightPx() - margins"))
        assertTrue(main.contains("pctH(0.94f) - margins"))
        // The panel measure itself stops at the cap, so the
        // whole floating window, not just the scroll, holds
        // the settings height at most.
        assertTrue(
            main.contains(
                "val cap = if (capAtSettingsHeight) {\n" +
                    "                        settingsHeightCapPx()",
            ),
        )
    }

    @Test
    fun contentScrollsWithButtonsPinned() {
        val main = main()
        // The scroll cap reserves the panel chrome, the
        // buttons margin and the buttons measured at their
        // real height, which is what font scale changes.
        assertTrue(main.contains("session.settingsHeightCapPx() -"))
        assertTrue(main.contains("session.chromeHeightPx()"))
        assertTrue(main.contains("buttons.measuredHeight"))
        assertTrue(main.contains("buttons.measure("))
        // Content goes into the panel before the buttons, and
        // the buttons are added to the panel itself, outside
        // the scroll, so they stay pinned while it scrolls.
        val contentAt = main.indexOf("announcementContentView(")
        val buttonsAt = main.indexOf(
            "panel.addView(buttons, topMarginParams())",
        )
        assertTrue(contentAt >= 0 && buttonsAt > contentAt)
        // Scroll position survives recreation, so rotation
        // keeps the reader where they were.
        assertTrue(
            main.contains(
                "preservedScrollY[OverlayKind.ANNOUNCEMENT] = y",
            ),
        )
    }

    @Test
    fun announcementWearsTheFlowingGlow() {
        val main = main()
        // The announcement session asks for the glow; other
        // panels keep the plain surface by default.
        assertTrue(main.contains("flowingGlow = true,"))
        assertTrue(main.contains("FlowingGlowDrawable("))
        assertTrue(main.contains("FlowingGlowController(this, it)"))
        // Text on the flow wears onPrimary, title and body
        // alike, never the surface colors.
        assertTrue(main.contains("textColor = palette.onPrimary,"))
        assertTrue(main.contains("accentColor = palette.onPrimary,"))
        // Dismissal freezes the flow, and the panel's own
        // visibility roads pause it while hidden.
        assertTrue(main.contains("glowController?.stop()"))
        assertTrue(main.contains("glowController?.start()"))
        assertTrue(
            main.contains(
                "this@CenterPanelSession.glowController?.detach()",
            ),
        )
        assertTrue(
            main.contains(
                "this@CenterPanelSession.glowController?.update()",
            ),
        )
    }

    @Test
    fun dismissDelayLocksEveryExit() {
        val main = main()
        // Scrim and back leave through dismiss(), which the
        // gate refuses while the delay stands.
        assertTrue(main.contains("session.dismissGate = { dismissLocked }"))
        assertTrue(
            main.contains(
                "if (dialog.isShowing && dismissGate?.invoke() == true)",
            ),
        )
        // Got it and the link button disabled, body links
        // answering nothing, all on the same flag.
        assertTrue(main.contains("gotItButton.isEnabled = !dismissLocked"))
        assertTrue(main.contains("linkButton?.isEnabled = !dismissLocked"))
        assertTrue(main.contains("linksEnabled = { !dismissLocked }"))
        assertTrue(main.contains("if (linksEnabled()) {"))
        // The countdown shows on the button and is announced.
        assertTrue(main.contains("dismissCountdownSeconds(remainingMs)"))
        assertTrue(main.contains("announceForAccessibility("))
        assertTrue(
            main.contains("ACCESSIBILITY_LIVE_REGION_POLITE"),
        )
        // Remaining time is process-global beside the
        // preserved announcement and charges visible time
        // only, so recreation resumes it and hiding the app
        // cannot wait it out.
        assertTrue(
            main.contains(
                "preservedAnnouncementDismissRemainingMs: Long? = null",
            ),
        )
        assertTrue(main.contains("visible = activityStarted,"))
        assertTrue(main.contains("tickDismissRemaining("))
    }

    @Test
    fun supportActionBlocksPowerUntilResolved() {
        val main = main()
        // Two buttons: Support primary from the first second,
        // Not now secondary under the countdown.
        assertTrue(main.contains("L10n.t(\"Support\")"))
        assertTrue(main.contains("\"Not now\" else \"Got it\""))
        assertTrue(
            main.contains(
                "entry.action == Announcements.ACTION_DONATION",
            ),
        )
        // Support marks dismissed, closes, and opens the
        // donation dialogue with power still blocked; its
        // closing unblocks and never resurrects the entry.
        assertTrue(main.contains("preservedAnnouncementSupportChosen"))
        assertTrue(main.contains("showDonationDialog("))
        assertTrue(main.contains("fromAnnouncement = true"))
        assertTrue(main.contains("donationFromAnnouncementOpen"))
        // Pre-connect from the persisted cache, launch offer
        // after restore and first-run, update waiting behind.
        assertTrue(main.contains("offerBlockingAnnouncement(atLaunch = true)"))
        assertTrue(main.contains("refreshPendingBlockingAnnouncement()"))
        assertTrue(
            main.contains(
                "if (!active && announcementPowerBlocked())",
            ),
        )
        // The tile holds power the same way, opening the app
        // instead of starting around the announcement.
        val tile = java.io.File(
            "src/main/java/app/wayout/WayOutTileService.kt",
        ).takeIf { it.exists() } ?: java.io.File(
            "app/src/main/java/app/wayout/WayOutTileService.kt",
        )
        assertTrue(tile.readText().contains("Announcements.nextBlocking("))
    }
}
