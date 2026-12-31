// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.DnsConfig
import app.wayout.engine.GeoAssets
import app.wayout.engine.ManualRouting
import app.wayout.engine.RoutingRules
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The routing choice is honest end to end: Iran runs PattNG's
 * white_iran preset, Russia runs white_russia, no Global row
 * stands, a saved Global id migrates to the Iran default it
 * actually ran, Russia data downloads from Loyalsoldier under
 * the cap, validation requires both countries' categories,
 * and DNS scope follows the active preset.
 */
class RoutingPresetTest {

    private fun domains(preset: RoutingRules.Preset): List<String> =
        RoutingRules.buildRules(preset).flatMap { rule ->
            rule.jsonObject["domain"]?.jsonArray
                ?.map { it.jsonPrimitive.content }.orEmpty()
        }

    private fun ips(preset: RoutingRules.Preset): List<String> =
        RoutingRules.buildRules(preset).flatMap { rule ->
            rule.jsonObject["ip"]?.jsonArray
                ?.map { it.jsonPrimitive.content }.orEmpty()
        }

    @Test
    fun iranPresetBypassesIranOnly() {
        val domains = domains(RoutingRules.Preset.IRAN)
        assertTrue(domains.contains("domain:ir"))
        assertTrue(domains.contains("geosite:category-ir"))
        assertFalse(domains.contains("geosite:category-ru"))
        assertTrue(ips(RoutingRules.Preset.IRAN).contains("geoip:ir"))
        assertFalse(ips(RoutingRules.Preset.IRAN).contains("geoip:ru"))
    }

    @Test
    fun russiaPresetBypassesRussiaOnly() {
        val domains = domains(RoutingRules.Preset.RUSSIA)
        assertTrue(domains.contains("geosite:category-ru"))
        assertFalse(domains.contains("domain:ir"))
        assertFalse(domains.contains("geosite:category-ir"))
        assertTrue(ips(RoutingRules.Preset.RUSSIA).contains("geoip:ru"))
        assertFalse(ips(RoutingRules.Preset.RUSSIA).contains("geoip:ir"))
        // Standing WayOut behavior under every choice: ads
        // block, private direct, bittorrent direct.
        assertTrue(domains.contains("geosite:category-ads-all"))
        assertTrue(domains.contains("geosite:private"))
        val protocols = RoutingRules.buildRules(RoutingRules.Preset.RUSSIA)
            .flatMap { rule ->
                rule.jsonObject["protocol"]?.jsonArray
                    ?.map { it.jsonPrimitive.content }.orEmpty()
            }
        assertTrue(protocols.contains("bittorrent"))
        // Every direct rule is internal-inbound only, so a LAN
        // guest never leaves direct under either preset.
        for (preset in RoutingRules.Preset.entries) {
            for (rule in RoutingRules.buildRules(preset)) {
                val obj = rule.jsonObject
                if (obj["outboundTag"]!!.jsonPrimitive.content == "direct") {
                    assertEquals(
                        listOf("socks"),
                        obj["inboundTag"]!!.jsonArray
                            .map { it.jsonPrimitive.content },
                    )
                }
            }
        }
    }

    @Test
    fun dnsScopeFollowsPreset() {
        assertTrue(
            RoutingRules.directDomains(RoutingRules.Preset.RUSSIA)
                .contains("geosite:category-ru"),
        )
        assertFalse(
            RoutingRules.directDomains(RoutingRules.Preset.RUSSIA)
                .contains("geosite:category-ir"),
        )
        val section = DnsConfig.buildDnsSection(
            routingActive = true,
            preset = RoutingRules.Preset.RUSSIA,
        ).toString()
        assertTrue(section.contains("geosite:category-ru"))
        assertFalse(section.contains("category-ir"))
        val off = DnsConfig.buildDnsSection(
            routingActive = false,
            preset = RoutingRules.Preset.RUSSIA,
        ).toString()
        assertFalse(off.contains("category-ru"))
    }

    @Test
    fun choicesAreIranAndRussiaOnly() {
        assertEquals(2, GeoAssets.SOURCES.size)
        assertEquals(
            listOf(RoutingRules.Preset.IRAN, RoutingRules.Preset.RUSSIA),
            GeoAssets.SOURCES.map { it.preset },
        )
        assertTrue(
            GeoAssets.SOURCES.none {
                it.displayName.contains("Global")
            },
        )
    }

    @Test
    fun savedGlobalMigratesToIranDefault() {
        assertEquals(
            GeoAssets.DEFAULT_SOURCE,
            GeoAssets.resolveSourceId("Loyalsoldier/v2ray-rules-dat"),
        )
        assertEquals(
            RoutingRules.Preset.IRAN,
            GeoAssets.presetFor("Loyalsoldier/v2ray-rules-dat"),
        )
        assertEquals(
            GeoAssets.DEFAULT_SOURCE,
            GeoAssets.resolveSourceId(null),
        )
        assertEquals(
            GeoAssets.DEFAULT_SOURCE,
            GeoAssets.resolveSourceId("corrupt/value"),
        )
    }

    @Test
    fun savedRussiaKeepsWorkingAndDownloadsLoyalsoldier() {
        val saved = "runetfreedom/russia-v2ray-rules-dat"
        assertEquals(saved, GeoAssets.resolveSourceId(saved))
        assertEquals(
            RoutingRules.Preset.RUSSIA, GeoAssets.presetFor(saved),
        )
        val urls = GeoAssets.downloadsFor(saved).map { it.second }
        assertTrue(urls[0].contains("Loyalsoldier/v2ray-rules-dat"))
        assertTrue(urls[1].contains("Loyalsoldier/v2ray-rules-dat"))
        assertTrue(urls.none { it.contains("runetfreedom") })
        val iranUrls = GeoAssets.downloadsFor(GeoAssets.DEFAULT_SOURCE)
            .map { it.second }
        assertTrue(iranUrls[0].contains("FDeghy/Iran-v2ray-rules"))
    }

    @Test
    fun validationRequiresBothCountries() {
        assertTrue(GeoAssets.REQUIRED_GEOSITE_CODES.contains("CATEGORY-IR"))
        assertTrue(GeoAssets.REQUIRED_GEOSITE_CODES.contains("CATEGORY-RU"))
        assertTrue(GeoAssets.REQUIRED_GEOSITE_CODES.contains("PRIVATE"))
        assertTrue(
            GeoAssets.REQUIRED_GEOSITE_CODES.contains("CATEGORY-ADS-ALL"),
        )
        assertEquals(setOf("IR", "RU"), GeoAssets.REQUIRED_GEOIP_CODES)
    }

    @Test
    fun manualRussiaLinesCarryNoUnknownWarning() {
        val parsed = ManualRouting.parse(
            "domain:ru\ngeosite:category-ru\ngeoip:ru",
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertTrue(
            parsed.warnings.none { it.reason == "geo-unknown" },
        )
    }
}
