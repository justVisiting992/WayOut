// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * No visible scroll bars anywhere (user order 2026-12-20,
 * screenshot: a big bar down the left of the main screen on
 * open). The main page no longer scrolls at all (user order
 * 2026-12-25, fit tiers); only the sub-micro scroll fallback
 * scroller stands there, beside SheetScrollView behind every
 * sheet (country, log history, saved, subscriptions).
 * Settings and center panels already disabled theirs.
 * The contract is two
 * layers: the theme styles every scroller it can reach to
 * draw no bars, and every creation site pins it in code.
 * Scrolling, touch and autoscroll are untouched.
 */
class NoScrollBarsTest {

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
    fun themeStylesEveryScrollerToDrawNoBars() {
        // values-fa redefines the whole theme, so both files
        // must carry the contract or Persian gets bars back.
        for (path in listOf("res/values/themes.xml", "res/values-fa/themes.xml")) {
            val themes = source(path)
            assertTrue(path, themes.contains("android:scrollViewStyle"))
            assertTrue(path, themes.contains("android:horizontalScrollViewStyle"))
            assertTrue(path, themes.contains("android:listViewStyle"))
            assertEquals(
                path,
                3,
                Regex("""<item name="android:scrollbars">none</item>""")
                    .findAll(themes).count(),
            )
        }
    }

    @Test
    fun everyScrollViewSitePinsBarsOff() {
        val main = source("java/app/wayout/MainActivity.kt")
        // Six sites: main sub-micro scroll fallback,
        // SheetScrollView init (every sheet), settings
        // scroll, center panel scroll, first-run and
        // always-on dialogue scroll, announcement body
        // scroll. Every site pins both bars. A new
        // ScrollView site must raise this count with its
        // own pin, or the theme alone carries it.
        assertEquals(
            6,
            Regex("isVerticalScrollBarEnabled = false").findAll(main).count(),
        )
        assertEquals(
            6,
            Regex("isHorizontalScrollBarEnabled = false").findAll(main).count(),
        )
        // No site turns a bar back on.
        assertEquals(
            0,
            Regex("ScrollBarEnabled = true").findAll(main).count(),
        )
    }
}
