// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every single config in every single pasted subscription is
 * selectable solely (user order 2026-12-21, repeated after
 * the chips APK). The tap road already existed: chevron opens
 * the card, each contained config stands as its own row, tap
 * calls Engine.pickSubscriptionExact. The silent break was
 * under it: SavedExits.setExactPick refused any pick that was
 * not starred, and the stored-file parser dropped an unstarred
 * pick on load, so a contained config pick while disconnected
 * stored nothing and the next connect rotated siblings. The
 * exact pick seat now takes any parseable link, the pin road,
 * and Engine still judges subscription membership first.
 */
class ExactPickTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        val file = candidates.firstOrNull { it.exists() }
            ?: error("$path not found from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun unstarredContainedConfigPickIsStored() {
        val saved = source(
            "src/main/java/app/wayout/engine/SavedExits.kt",
        )
        // The old starred-only refusal is gone whole.
        assertFalse(saved.contains("exact pick refused, exit is not starred"))
        assertFalse(
            saved.contains(
                "?.takeIf { pick -> parsedSaved.any { it.raw == pick } }",
            ),
        )
        // An unstarred pick refuses only when unreadable,
        // the same gate the pin takes.
        val setAt = saved.indexOf("fun setExactPick")
        assertTrue(setAt >= 0)
        val setBlock = saved.substring(setAt, setAt + 700)
        assertTrue(setBlock.contains("ProxyLink.parse(identity) == null"))
        assertTrue(setBlock.contains("exact pick refused, config link unreadable"))
        // And it reads back after a restart, star or no star.
        assertTrue(saved.contains("val parsedExactPick = validRaw(pickStored)"))
    }

    @Test
    fun containedTapRoadStandsWhole() {
        val main = source("src/main/java/app/wayout/MainActivity.kt")
        val start = main.indexOf("private fun subscriptionsEntry")
        val end = main.indexOf("private fun showAddSubscriptionDialog", start)
        assertTrue(start >= 0 && end > start)
        val entry = main.substring(start, end)
        // Open detail, every contained config its own row,
        // tap picks exactly that config, Show more pages the
        // rest in so no config hides past the first page.
        assertTrue(entry.contains("Subscriptions.configsOf(this, entry.id)"))
        assertTrue(entry.contains("configs.take(openSubscriptionShown)"))
        assertTrue(entry.contains("Engine.pickSubscriptionExact("))
        assertTrue(entry.contains("openSubscriptionShown += 200"))
        assertTrue(entry.contains("Use whole subscription"))
    }

    @Test
    fun membershipIsJudgedInEngineNotTrustedFromRow() {
        val engine = source(
            "src/main/java/app/wayout/engine/Engine.kt",
        )
        val pickAt = engine.indexOf("fun pickSubscriptionExact")
        assertTrue(pickAt >= 0)
        val pickBlock = engine.substring(pickAt, pickAt + 2600)
        assertTrue(pickBlock.contains("raw !in Subscriptions.subRawSet(context, id)"))
        assertTrue(pickBlock.contains("SavedExits.setExactPick(context, raw)"))
    }
}
