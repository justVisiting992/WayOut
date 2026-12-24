// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Connections tab shape (user order 2026-12-25): swipeable
 * Speed Test / Connections tabs, app cards expanding on the
 * shared gentle standard motion, TCP and UDP chips both on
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
    fun tabsSwipeWithStandardTransition() {
        val main = source("java/app/wayout/MainActivity.kt")
        assertTrue(main.contains("class SwipePagerLayout"))
        assertTrue(main.contains("pager.setPage(index, animate = true)"))
        // RTL mirrors the swipe direction.
        assertTrue(main.contains("val advance = if (rtl) dx > 0 else dx < 0"))
        // Vertical drags stay with the sheet scroll: intercept
        // only on a clearly horizontal move.
        assertTrue(
            main.contains(
                "kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f",
            ),
        )
    }

    @Test
    fun expandCurveIsGentleStandardEverywhere() {
        val tokens = source("java/app/wayout/DesignTokens.kt")
        assertTrue(tokens.contains("PathInterpolator(0.4f, 0.0f, 0.2f, 1.0f)"))
        assertTrue(tokens.contains("fun expandCurve()"))
        val main = source("java/app/wayout/MainActivity.kt")
        // Submenu body open and close plus Connections cards.
        assertTrue(
            main.split("DesignTokens.Motion.expandCurve()").size >= 7,
        )
        assertTrue(main.contains("animateSubmenuBody(body, opening)"))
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
}
