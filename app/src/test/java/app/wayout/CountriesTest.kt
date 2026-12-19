package app.wayout

import app.wayout.proxy.Countries
import org.junit.Assert.assertEquals
import org.junit.Test

class CountriesTest {

    private fun country(code: String, count: Int) =
        Countries.Country(code, code) to count

    @Test
    fun nineConfigsOmittedTenShown() {
        val visible = Countries.visible(
            listOf(country("DE", 9), country("NL", 10), country("US", 500)),
            selectedCode = null,
        )
        assertEquals(listOf("NL", "US"), visible.map { it.first.code })
    }

    @Test
    fun zeroConfigsOmitted() {
        val visible = Countries.visible(
            listOf(country("DE", 0), country("NL", 10)),
            selectedCode = null,
        )
        assertEquals(listOf("NL"), visible.map { it.first.code })
    }

    @Test
    fun selectedCountryStaysVisibleBelowThreshold() {
        val visible = Countries.visible(
            listOf(country("DE", 3), country("NL", 9), country("US", 10)),
            selectedCode = "DE",
        )
        assertEquals(listOf("DE", "US"), visible.map { it.first.code })
    }

    @Test
    fun nonCountrySelectionGrantsNoException() {
        val visible = Countries.visible(
            listOf(country("DE", 3), country("US", 10)),
            selectedCode = "SAVED",
        )
        assertEquals(listOf("US"), visible.map { it.first.code })
    }
}
