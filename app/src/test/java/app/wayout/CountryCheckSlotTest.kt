// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The country sheet check contract (user order 2026-12-21,
 * exact shape): each chosen country or entry in the
 * country selection list is indented forward so space
 * opens at the beginning of its line, and the check sign
 * stands in that space, first child of the row. Layout
 * direction mirrors the start edge: right in Persian,
 * left in the other languages. An unchosen row carries
 * no indent, its name flush at the start edge, so the
 * slot collapses with GONE instead of reserving width
 * with INVISIBLE. Selection roads are untouched.
 */
class CountryCheckSlotTest {

    private fun main(): String {
        val candidates = listOf(
            File("src/main/java/app/wayout/MainActivity.kt"),
            File("app/src/main/java/app/wayout/MainActivity.kt"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("MainActivity.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }

    /** The country sheet: helper through the history sheet. */
    private fun sheet(): String {
        val main = main()
        val start = main.indexOf("private fun selectedCheckSlot")
        val end = main.indexOf("private fun showHistorySheet", start)
        assertTrue(start >= 0 && end > start)
        return main.substring(start, end)
    }

    @Test
    fun chosenIndentsForwardUnchosenFlush() {
        val sheet = sheet()
        val helperEnd = sheet.indexOf("private fun showCountryDialog")
        assertTrue(helperEnd > 0)
        val helper = sheet.substring(0, helperEnd)
        // One shared width: 24dp floor, wrapping above it
        // so a large font scale grows the slot instead of
        // clipping the glyph.
        assertTrue(helper.contains("minWidth = dp(24)"))
        // Collapsed when unchosen: GONE hands the width
        // back so only the chosen line stands indented.
        assertTrue(
            helper.contains(
                "visibility = if (selected) View.VISIBLE else View.GONE",
            ),
        )
        assertTrue(!helper.contains("View.INVISIBLE"))
        // The glyph lives only here, centered in its slot.
        assertEquals(1, Regex("""text = "\\u2713"""").findAll(sheet).count())
        assertTrue(helper.contains("gravity = Gravity.CENTER"))
    }

    @Test
    fun everySheetRowCarriesTheCheck() {
        val sheet = sheet()
        // Eight call sites plus the helper definition:
        // Saved body row, Saved header, Subscriptions
        // header, single config row, subscription card
        // header, whole subscription row, contained config
        // row, and countryRow itself, which serves
        // Automatic and every country.
        assertEquals(
            9,
            Regex("""selectedCheckSlot\(""").findAll(sheet).count(),
        )
        // The Subscriptions header check toggles between
        // visible and gone, never invisible: unchosen, the
        // header stands flush like every other line.
        assertEquals(
            2,
            Regex("""headerCheck\.visibility""").findAll(sheet).count(),
        )
        assertTrue(!sheet.contains("View.INVISIBLE"))
    }

    @Test
    fun checkStandsAtBeginningOfLine() {
        val sheet = sheet()
        // In countryRow the check is added before the
        // weighted texts: first child, start edge, the
        // chosen line indented forward behind it.
        val rowStart = sheet.indexOf("private fun countryRow")
        assertTrue(rowStart >= 0)
        val row = sheet.substring(rowStart)
        val slotAt = row.indexOf("selectedCheckSlot(Engine.selectedCountryCode == code)")
        val textsAt = row.indexOf("row.addView(texts,")
        assertTrue(slotAt >= 0 && textsAt > slotAt)
        // The name and its count wrap inside the weighted
        // texts, never clipped by the check: no line cap
        // or ellipsis on either country line.
        val countryTexts = row.substring(0, slotAt)
        assertTrue(!countryTexts.contains("maxLines"))
        assertTrue(!countryTexts.contains("ellipsize"))
        // The subscription card header likewise: check
        // first, then the name texts, then the open
        // chevron at the trailing edge.
        val cardAt = sheet.indexOf("headerRow.addView(selectedCheckSlot(selected))")
        val cardTextsAt = sheet.indexOf("headerRow.addView(texts,", cardAt)
        assertTrue(cardAt >= 0 && cardTextsAt > cardAt)
    }

    @Test
    fun selectionRoadsSurvive() {
        val sheet = sheet()
        assertTrue(sheet.contains("Engine.setCountry(this@MainActivity, code)"))
        assertTrue(sheet.contains("Engine.setCountry(this@MainActivity, Engine.SAVED_CODE)"))
        assertTrue(sheet.contains("Engine.selectSubscription(this@MainActivity, entry.id)"))
        assertTrue(sheet.contains("Engine.pickSubscriptionExact("))
        assertTrue(sheet.contains("Engine.pickSavedExact(this@MainActivity, entry.raw)"))
        // The chosen state still reads in words for
        // accessibility on the country and card rows.
        assertTrue(sheet.contains("L10n.t(\", selected\")"))
    }
}
