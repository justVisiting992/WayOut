// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The subscription card contract (user order 2026-12-21,
 * Persian screenshot: the pasted subscription name clipped
 * almost out of view because check, chevron, refresh, switch
 * and X crowded its row). Each subscription is its own card
 * in the settings sections' shape: first line the name with
 * the open chevron, second line three chips in order,
 * refresh, the auto update toggle and remove. The name wraps
 * instead of clipping, the selected state stays clear, and
 * a pasted list keeps its refresh and auto chips dimmed with
 * the no-link reason instead of pretending either can work.
 */
class SubscriptionCardTest {

    private fun subscriptionsEntry(): String {
        val candidates = listOf(
            File("src/main/java/app/wayout/MainActivity.kt"),
            File("app/src/main/java/app/wayout/MainActivity.kt"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("MainActivity.kt not found from ${File(".").absolutePath}")
        val main = file.readText()
        val start = main.indexOf("private fun subscriptionsEntry")
        val end = main.indexOf("private fun showAddSubscriptionDialog", start)
        assertTrue(start >= 0 && end > start)
        return main.substring(start, end)
    }

    @Test
    fun cardWearsTheSettingsSectionShape() {
        val entry = subscriptionsEntry()
        // Filled surface, hairline border, large radius, and
        // the selected card's border turns primary.
        assertTrue(entry.contains("palette.surfaceContainer, DesignTokens.Radius.Card"))
        assertTrue(
            entry.contains(
                "if (selected) palette.primary else palette.outlineVariant",
            ),
        )
        assertTrue(entry.contains("minimumHeight = dp(56)"))
    }

    @Test
    fun nameOwnsItsLineAndWraps() {
        val entry = subscriptionsEntry()
        // Name over count and host, two lines before ellipsis,
        // count first so it never ellipsizes away.
        assertTrue(entry.contains("maxLines = 2"))
        val countAt = entry.indexOf("else \"\${entry.count} configs\"")
        val detailAt = entry.indexOf("L10n.t(entry.detail)")
        assertTrue(countAt >= 0 && detailAt > countAt)
    }

    @Test
    fun threeChipsInOrderOnTheSecondLine() {
        val entry = subscriptionsEntry()
        val refreshAt = entry.indexOf("label = L10n.t(\"Refresh\")")
        val autoAt = entry.indexOf("label = L10n.t(\"Auto update\")")
        val removeAt = entry.indexOf("L10n.t(if (armed) \"Remove?\" else \"Remove\")")
        assertTrue(refreshAt >= 0 && autoAt > refreshAt && removeAt > autoAt)
        // Proportional shares of the card width, measured
        // from each label, one shared height. Equal thirds
        // plus an On line made the auto chip a giant
        // circle in the 2026-12-21 screenshot.
        assertTrue(entry.contains("gravity = Gravity.FILL_VERTICAL"))
        assertTrue(entry.contains("chipWeight(refreshChip)"))
        assertTrue(entry.contains("chipWeight(autoChip)"))
        assertTrue(entry.contains("chipWeight(removeChip)"))
        assertTrue(entry.contains("chip.paint.measureText"))
        assertTrue(entry.contains("maxLines = 2"))
    }

    @Test
    fun pastedListChipsStayHonest() {
        val entry = subscriptionsEntry()
        assertTrue(
            entry.contains(
                "toast(\"That subscription has no link to update\")",
            ),
        )
        assertTrue(entry.contains("refreshChip.alpha = if (busy || !entry.hasUrl) 0.45f else 1f"))
        assertTrue(entry.contains("autoChip.alpha = if (entry.hasUrl) 1f else 0.45f"))
    }

    @Test
    fun existingRoadsSurvive() {
        val entry = subscriptionsEntry()
        // Whole pool select, sole config pick, manual refresh,
        // the stored 12 hour auto update state, armed remove.
        assertTrue(entry.contains("Engine.selectSubscription(this@MainActivity, entry.id)"))
        assertTrue(entry.contains("Engine.pickSubscriptionExact("))
        assertTrue(entry.contains("Subscriptions.refreshManual(appContext, entry.id)"))
        assertTrue(entry.contains("Subscriptions.setAutoUpdate("))
        assertTrue(entry.contains("Subscriptions.remove(this@MainActivity, entry.id)"))
    }

    @Test
    fun autoChipStateIsColorAlone() {
        val entry = subscriptionsEntry()
        // No On or Off word, no check sign on the middle
        // chip: the fill itself is the state (user order
        // 2026-12-21). The spoken description may still
        // name the state.
        assertTrue(!entry.contains("L10n.t(if (autoOn) \"On\" else \"Off\")"))
        val autoAt = entry.indexOf("val autoChip = actionChip(")
        val autoBlock = entry.substring(autoAt, autoAt + 400)
        assertTrue(autoBlock.contains("label = L10n.t(\"Auto update\")"))
        assertTrue(autoBlock.contains("iconRes = null"))
        assertTrue(!autoBlock.contains("ic_check"))
        assertTrue(entry.contains("palette.primary"))
    }
}
