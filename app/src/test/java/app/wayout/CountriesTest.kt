// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.proxy.Countries
import app.wayout.proxy.ListSeed
import app.wayout.proxy.ProxyCandidate
import app.wayout.proxy.ProxyProtocol
import app.wayout.proxy.Region
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Country menu invariants. Visibility: fewer than 10 configs
 * omits a country, 10 shows it, zero never shows. Selection
 * exception: the selected country stays visible below the
 * threshold, an absent selected dynamic country resurrects
 * even at zero (from its code alone when needed) without
 * duplicating a present one, a non-country selection grants
 * no exception, and EU never resurrects. Count source: a
 * tiny cache yields to seed counts, a usable cache never
 * touches the seed, and tiny counts on both sides count as
 * neither. Manual list: exactly the 47 arrow-marked
 * countries show; every other country is menu-hidden at
 * any count, Vietnam included, while a standing selected
 * country outside the set stays visible with its check.
 */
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
    fun manualListIsExactlyTheArrowMarkedCountries() {
        assertEquals(
            setOf(
                "AR", "AU", "AT", "BE", "BR", "BG", "CA", "HR",
                "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HK",
                "HU", "IN", "IE", "IL", "IT", "JP", "LV", "LT",
                "LU", "MX", "NL", "NZ", "NO", "PL", "PT", "RO",
                "RU", "RS", "SC", "SG", "SK", "KR", "ES", "SE",
                "CH", "TW", "TR", "AE", "UA", "GB", "US",
            ),
            Countries.MANUAL_CODES,
        )
        assertEquals(47, Countries.MANUAL_CODES.size)
    }

    @Test
    fun nonManualCountriesHiddenAtAnyCount() {
        val visible = Countries.visible(
            listOf(
                country("BD", 500), country("VN", 500),
                country("SG", 500), country("BR", 500),
                country("AE", 500),
            ),
            selectedCode = null,
        )
        assertEquals(listOf("SG", "BR", "AE"), visible.map { it.first.code })
    }

    @Test
    fun selectedNonManualCountryStaysVisible() {
        val visible = Countries.visible(
            listOf(country("BD", 500), country("SG", 500)),
            selectedCode = "BD",
        )
        assertEquals(listOf("BD", "SG"), visible.map { it.first.code })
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

    @Test
    fun absentSelectedDynamicCountryResurrectsAtZero() {
        // Estonia is dynamic, outside the default 23: at zero
        // configs it is absent from the counted list, and
        // filtering alone could never bring the selection
        // back into the menu.
        val visible = Countries.visible(
            listOf(country("NL", 10), country("US", 500)),
            selected = Countries.Country("EE", "Estonia"),
        )
        assertEquals(listOf("EE", "NL", "US"), visible.map { it.first.code })
        assertEquals(0, visible.first().second)
        assertEquals("Estonia", visible.first().first.englishName)
    }

    @Test
    fun absentSelectedDynamicCountryResurrectsFromCodeAlone() {
        val visible = Countries.visible(
            listOf(country("NL", 10), country("US", 500)),
            selectedCode = "EE",
        )
        assertEquals(listOf("EE", "NL", "US"), visible.map { it.first.code })
        assertEquals(0, visible.first().second)
        assertEquals("Estonia", visible.first().first.englishName)
    }

    @Test
    fun presentSelectedCountryAtZeroStaysWithoutDuplicate() {
        val visible = Countries.visible(
            listOf(country("DE", 0), country("US", 10)),
            selected = Countries.Country("DE", "Germany"),
        )
        assertEquals(listOf("DE", "US"), visible.map { it.first.code })
    }

    @Test
    fun euNeverResurrects() {
        val byObject = Countries.visible(
            listOf(country("US", 10)),
            selected = Countries.Country("EU", "Europe"),
        )
        assertEquals(listOf("US"), byObject.map { it.first.code })
        val byCode = Countries.visible(
            listOf(country("US", 10)),
            selectedCode = "EU",
        )
        assertEquals(listOf("US"), byCode.map { it.first.code })
    }

    private fun candidates(count: Int): List<ProxyCandidate> {
        val candidate = ProxyCandidate(
            raw = "trojan://pass@example.com:443#Exit",
            protocol = ProxyProtocol.TROJAN,
            server = "example.com",
            port = 443,
            name = "Exit",
            region = Region.UNKNOWN,
            serverIsIp = false,
            workersNative = false,
        )
        return List(count) { candidate }
    }

    @Test
    fun tinyCacheCountsYieldToSeed() {
        val counted = Countries.countedCandidates(
            candidates(ListSeed.MIN_USABLE_CONFIGS - 1),
        ) { candidates(13_092) }
        assertEquals(13_092, counted.size)
    }

    @Test
    fun usableCacheCountsNeverTouchSeed() {
        var seedRead = false
        val counted = Countries.countedCandidates(
            candidates(ListSeed.MIN_USABLE_CONFIGS),
        ) {
            seedRead = true
            candidates(13_092)
        }
        assertEquals(ListSeed.MIN_USABLE_CONFIGS, counted.size)
        assertEquals(false, seedRead)
    }

    @Test
    fun neitherTinyCacheNorTinySeedCounts() {
        val counted = Countries.countedCandidates(candidates(1)) {
            candidates(ListSeed.MIN_USABLE_CONFIGS - 1)
        }
        assertTrue(counted.isEmpty())
    }
}
