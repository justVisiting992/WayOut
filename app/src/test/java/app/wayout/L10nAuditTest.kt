// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Localization audit invariants. Table parity: Persian,
 * Chinese and Russian carry exactly the same keys, with no
 * blank key or value, so a new string cannot ship in one
 * language and stand English in another. Resolution: a
 * saved choice wins in any case, separator, region or ISO
 * 639-3 form, the Chinese script subtag decides before
 * region, and a blank saved value falls through to the
 * system. Dynamic sentences: a Russian count longer than
 * an Int still pluralizes by its last two digits instead
 * of crashing, and the long port explanations match whole
 * or not at all, so extra content or a missing port leaves
 * the complete English standing. Numbers: ages reach whole
 * days and a negative age is just now, a Persian percent
 * keeps its sign in front, and Persian prose counts take
 * Persian digits.
 */
class L10nAuditTest {

    @Test
    fun tablesCarryExactlyTheSameKeys() {
        val fa = L10n.table(L10n.PERSIAN)
        val zh = L10n.table(L10n.CHINESE)
        val ru = L10n.table(L10n.RUSSIAN)
        assertTrue(fa.isNotEmpty())
        assertEquals(fa.keys, zh.keys)
        assertEquals(fa.keys, ru.keys)
        assertEquals(fa.keys, L10n.tableKeys(L10n.PERSIAN))
        for (table in listOf(fa, zh, ru)) {
            for ((key, value) in table) {
                assertTrue("blank key", key.isNotEmpty())
                assertTrue("blank value for $key", value.isNotBlank())
            }
        }
    }

    @Test
    fun savedChoiceWinsInEveryTagShape() {
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage("fa", "ru-RU"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage("FA", "en-US"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(" fa_IR ", "en-US"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage("fas", "en-US"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage("per", "en-US"))
        assertEquals(L10n.RUSSIAN, L10n.resolveLanguage("RUS", "fa-IR"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage("zho", "fa-IR"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage("chi", "fa-IR"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage("eng", "fa-IR"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage("de", "fa-IR"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage("zh-Hant", "fa-IR"))
    }

    @Test
    fun systemTagDecidesWhenNothingSaved() {
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "fa-IR"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage("", "FA"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage("  ", "fas"))
        assertEquals(L10n.RUSSIAN, L10n.resolveLanguage(null, "ru_RU"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "de-DE"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, null))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, ""))
    }

    @Test
    fun chineseScriptDecidesBeforeRegion() {
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh-Hans"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh-Hans-TW"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "ZH-hans-hk"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "zh-Hant"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "zh-Hant-CN"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "zh-TW"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "zh-HK"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "zh-MO"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh-CN"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh-SG"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh"))
    }

    @Test
    fun localeForReadsTheSameTagShapes() {
        assertEquals("fa", L10n.localeFor("FA").language)
        assertEquals("zh", L10n.localeFor("zho").language)
        assertEquals("ru", L10n.localeFor("rus").language)
        assertEquals("en", L10n.localeFor("de").language)
    }

    @Test
    fun russianHugeCountsPluralizeByTail() {
        val huge = "999999999999999999"
        assertTrue(
            L10n.translate("${huge}21 configs", L10n.RUSSIAN)
                .endsWith("конфиг"),
        )
        assertTrue(
            L10n.translate("${huge}22 configs", L10n.RUSSIAN)
                .endsWith("конфига"),
        )
        assertTrue(
            L10n.translate("${huge}11 configs", L10n.RUSSIAN)
                .endsWith("конфигов"),
        )
        assertTrue(
            L10n.translate("${huge}21 valid entries", L10n.RUSSIAN)
                .endsWith("верная запись"),
        )
        assertTrue(
            L10n.translate("${huge}22 selected", L10n.RUSSIAN)
                .endsWith("приложения"),
        )
        assertTrue(
            L10n.translate("${huge}25 flagged", L10n.RUSSIAN)
                .endsWith("отметок"),
        )
        assertTrue(
            L10n.translate(
                "Only the first ${huge}21 links were added",
                L10n.RUSSIAN,
            ).endsWith("ссылка"),
        )
    }

    private val routingText =
        "Iranian and local sites and addresses open directly, and so does " +
            "BitTorrent traffic. Ads are blocked, and UDP to port 443 is blocked. " +
            "Names for the direct sites are resolved by this phone's own DNS, " +
            "directly; other names are resolved through your connection. The " +
            "rest goes through your connection. Changes apply on the next " +
            "connection or exit switch. Limit: WayOut listens on two local " +
            "SOCKS ports on this phone, 10808 for the full " +
            "connection and 10809 for the entry alone, both " +
            "with no password. Another app that knows a port can dial it " +
            "directly and skip routing, and the entry port also skips your " +
            "exit config."

    @Test
    fun longPatternMatchesWholeWithPorts() {
        val fa = L10n.translate(routingText, L10n.PERSIAN)
        assertTrue(fa.contains("10808"))
        assertTrue(fa.contains("10809"))
        assertTrue(!fa.contains("Iranian and local"))
        val zh = L10n.translate(routingText, L10n.CHINESE)
        assertTrue(zh.contains("10808"))
        assertTrue(!zh.contains("Iranian and local"))
    }

    @Test
    fun longPatternExtraContentStandsEnglish() {
        val extra = "$routingText One more sentence the table never saw."
        assertEquals(extra, L10n.translate(extra, L10n.CHINESE))
        assertEquals(extra, L10n.translate(extra, L10n.RUSSIAN))
        val fa = L10n.translate(extra, L10n.PERSIAN)
        assertTrue(fa.contains("One more sentence"))
        assertTrue(fa.contains("Iranian and local"))
    }

    @Test
    fun longPatternMissingPortsStandsEnglish() {
        val noPorts = routingText.replace("10808 ", "").replace("10809 ", "")
        assertEquals(noPorts, L10n.translate(noPorts, L10n.CHINESE))
        assertEquals(noPorts, L10n.translate(noPorts, L10n.RUSSIAN))
    }

    @Test
    fun persianPatternNamesCountriesInPersian() {
        val text = L10n.translate("Exit is in DE, not FR", L10n.PERSIAN)
        assertTrue(text.contains("آلمان"))
        assertTrue(text.contains("فرانسه"))
        assertEquals(
            L10n.countryNameIn("GB", L10n.PERSIAN),
            L10n.countryNameIn(" uk ", L10n.PERSIAN),
        )
    }

    @Test
    fun agoReachesDaysAndClampsNegative() {
        assertEquals("Just now", L10n.ago(-3600, L10n.ENGLISH))
        assertEquals("Just now", L10n.ago(4, L10n.ENGLISH))
        assertEquals("5s", L10n.ago(5, L10n.ENGLISH))
        assertEquals("1m", L10n.ago(60, L10n.ENGLISH))
        assertEquals("1h", L10n.ago(3600, L10n.ENGLISH))
        assertEquals("23h", L10n.ago(86_399, L10n.ENGLISH))
        assertEquals("1d", L10n.ago(86_400, L10n.ENGLISH))
        assertEquals("3d", L10n.ago(259_200, L10n.ENGLISH))
        assertTrue(L10n.ago(259_200, L10n.PERSIAN).contains("۳"))
        assertTrue(L10n.ago(259_200, L10n.PERSIAN).contains("روز"))
        assertTrue(L10n.ago(259_200, L10n.CHINESE).contains("天"))
        assertTrue(L10n.ago(259_200, L10n.RUSSIAN).contains("д"))
    }

    @Test
    fun percentAndCounterKeepTheirSign() {
        assertEquals("-5%", L10n.percent(-5, L10n.ENGLISH))
        assertEquals("\u066a\u06f5", L10n.percent(5, L10n.PERSIAN))
        assertEquals("-\u066a\u06f5", L10n.percent(-5, L10n.PERSIAN))
        assertEquals(
            "\u2066-\u06f1\u066b\u06f5 MB\u2069",
            L10n.counter("-1.5 MB", L10n.PERSIAN),
        )
        assertEquals(
            "\u2066-\u06f1\u066b\u06f5 MB\u2069",
            L10n.counter("\u22121.5 MB", L10n.PERSIAN),
        )
        assertEquals(
            "\u2066\u06f1\u066c\u06f2\u06f3\u06f4\u2069",
            L10n.counter("1,234", L10n.PERSIAN),
        )
        assertEquals("-\u06f5", L10n.count(-5, L10n.PERSIAN))
    }

    @Test
    fun persianProseCountsTakePersianDigits() {
        val more = L10n.translate("Show more apps (12 more)", L10n.PERSIAN)
        assertTrue(more.contains("۱۲"))
        assertTrue(!more.contains("12"))
        val added = L10n.translate(
            "Subscription added: Example (12 configs)",
            L10n.PERSIAN,
        )
        assertTrue(added.contains("۱۲"))
        assertTrue(!added.contains("12"))
    }
}
