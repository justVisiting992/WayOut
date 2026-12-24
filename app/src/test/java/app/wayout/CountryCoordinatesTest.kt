// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.proxy.CountryCoordinates
import app.wayout.proxy.CountryNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coordinate coverage judged against CountryNames: every
 * code with a capital carries a point inside valid ranges,
 * the codes with no capital and EU read back null by
 * design, and nothing outside the name table sneaks in.
 */
class CountryCoordinatesTest {

    private val noPoint = setOf("AQ", "BV", "EU", "HM", "TF", "UM")

    @Test
    fun coverageMatchesCountryNames() {
        val named = CountryNames.codes()
        for (code in named) {
            if (code in noPoint) {
                assertNull(code, CountryCoordinates.pointOf(code))
            } else {
                assertTrue(code, CountryCoordinates.pointOf(code) != null)
            }
        }
        assertEquals(named - noPoint, CountryCoordinates.codes())
    }

    @Test
    fun pointsAreInRangeAndLookupIsCaseInsensitive() {
        for (code in CountryCoordinates.codes()) {
            val point = CountryCoordinates.pointOf(code.lowercase())!!
            assertTrue(code, point.latitude in -90.0..90.0)
            assertTrue(code, point.longitude in -180.0..180.0)
        }
        assertNull(CountryCoordinates.pointOf("ZZ"))
        assertNull(CountryCoordinates.pointOf(""))
        assertEquals(
            CountryCoordinates.pointOf("DE"),
            CountryCoordinates.pointOf(" de "),
        )
    }
}
