// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.proxy.Countries
import app.wayout.proxy.CountryCoordinates
import app.wayout.proxy.CountryNames
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Country audit invariants. Codes read the same trimmed,
 * lowercase or as the UK alias on every road: flag, lookup,
 * display name, coordinates and the visible list. EU names
 * Europe for display and flags, and is never a selectable
 * country. Menu order is the standing language collation,
 * not code point order. The count stamp separates a
 * same-length, same-timestamp cache replacement by its
 * head and tail hash. AE carries its full English name,
 * the same name the ISO table carries.
 */
class CountriesAuditTest {

    private val germanyFlag = "\uD83C\uDDE9\uD83C\uDDEA"
    private val britainFlag = "\uD83C\uDDEC\uD83C\uDDE7"

    @Test
    fun flagReadsLowercasePaddedAndAliasCodes() {
        assertEquals(germanyFlag, Countries.flagOf("DE"))
        assertEquals(germanyFlag, Countries.flagOf("de"))
        assertEquals(germanyFlag, Countries.flagOf(" de "))
        assertEquals(britainFlag, Countries.flagOf("UK"))
        assertEquals(britainFlag, Countries.flagOf("uk"))
        assertEquals("", Countries.flagOf("D"))
        assertEquals("", Countries.flagOf("DEU"))
        assertEquals("", Countries.flagOf("D1"))
        assertEquals("", Countries.flagOf(""))
        assertEquals(
            germanyFlag,
            Countries.Country("de", "Germany").flag,
        )
        assertEquals("", Countries.Country("D1", "Nowhere").flag)
    }

    @Test
    fun ofTrimsFoldsCaseAndAliasesUk() {
        assertEquals("DE", Countries.of(" de ")?.code)
        assertEquals("Germany", Countries.of("de")?.englishName)
        assertEquals("GB", Countries.of("UK")?.code)
        assertEquals("GB", Countries.of(" uk ")?.code)
        assertEquals(
            "United Kingdom",
            Countries.of("uk")?.englishName,
        )
        assertNull(Countries.of("EU"))
        assertNull(Countries.of(" eu "))
        assertNull(Countries.of("ZZ"))
        assertNull(Countries.of(""))
        assertNull(Countries.of(null))
    }

    @Test
    fun aeCarriesItsFullName() {
        assertEquals(
            "United Arab Emirates",
            Countries.of("AE")?.englishName,
        )
        assertEquals(
            "United Arab Emirates",
            Countries.ALL.first { it.code == "AE" }.englishName,
        )
        assertEquals(
            CountryNames.nameOf("AE"),
            Countries.of("ae")?.englishName,
        )
    }

    @Test
    fun nameOfReadsEveryCodeShape() {
        assertEquals("Germany", Countries.nameOf("DE"))
        assertEquals("Germany", Countries.nameOf(" de "))
        assertEquals("United Kingdom", Countries.nameOf("uk"))
        assertEquals("Europe", Countries.nameOf(" eu "))
        assertEquals("ZZ", Countries.nameOf(" zz "))
        assertEquals("", Countries.nameOf("  "))
        assertEquals("Germany", CountryNames.nameOf(" de "))
        assertNull(CountryNames.nameOf("UK"))
        assertEquals(
            CountryCoordinates.pointOf("GB"),
            CountryCoordinates.pointOf(" uk "),
        )
    }

    @Test
    fun menuOrderIsLanguageCollation() {
        val sorted = Countries.sortedCountries(
            listOf(
                Countries.Country("ZW", "Zimbabwe") to 20,
                Countries.Country("US", "United States") to 20,
                Countries.Country("AX", "Åland Islands") to 20,
            ),
        )
        assertEquals(
            listOf("AX", "US", "ZW"),
            sorted.map { it.first.code },
        )
        val tied = Countries.sortedCountries(
            listOf(
                Countries.Country("BB", "Same") to 20,
                Countries.Country("AA", "Same") to 20,
            ),
        )
        assertEquals(listOf("AA", "BB"), tied.map { it.first.code })
    }

    @Test
    fun visibleReadsLowercaseAndAliasCodes() {
        val shown = Countries.visible(
            listOf(
                Countries.Country("us", "United States") to 500,
                Countries.Country("de", "Germany") to 3,
            ),
            selectedCode = " de ",
        )
        assertEquals(listOf("us", "de"), shown.map { it.first.code })
        val resurrected = Countries.visible(
            listOf(Countries.Country("US", "United States") to 500),
            selectedCode = " uk ",
        )
        assertEquals(
            listOf("GB", "US"),
            resurrected.map { it.first.code },
        )
        assertEquals(0, resurrected.first().second)
    }

    @Test
    fun stampSeparatesSameLengthSameTimeReplacement() {
        val file = File.createTempFile("wayout-countries", ".txt")
        try {
            val stamp = 1_700_000_000_000L
            val body = ByteArray(16_384) { 'a'.code.toByte() }
            file.writeBytes(body)
            assertTrue(file.setLastModified(stamp))
            val first = Countries.stampOf(file)
            assertEquals(body.size.toLong(), first.length)
            assertEquals(first, Countries.stampOf(file))

            val headChanged = body.copyOf()
            headChanged[0] = 'b'.code.toByte()
            file.writeBytes(headChanged)
            assertTrue(file.setLastModified(stamp))
            assertNotEquals(first, Countries.stampOf(file))

            val tailChanged = body.copyOf()
            tailChanged[tailChanged.lastIndex] = 'b'.code.toByte()
            file.writeBytes(tailChanged)
            assertTrue(file.setLastModified(stamp))
            assertNotEquals(first, Countries.stampOf(file))
        } finally {
            file.delete()
        }
        assertEquals(
            Countries.CountStamp(0L, 0L, ""),
            Countries.stampOf(File("wayout-no-such-cache-file.txt")),
        )
    }
}
