package app.wayout

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * First-launch language invariants: Persian in any variant
 * opens Persian, Russian opens Russian, Simplified Chinese
 * opens Chinese, Traditional Chinese and every other or
 * missing system language open English, and a manual choice
 * wins in every direction over the system language. The
 * fixed tables are complete: Chinese and Russian carry
 * exactly the Persian table's keys.
 */
class L10nLanguageTest {
    @Test
    fun firstLaunchPersianSystemOpensPersian() {
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "fa"))
    }

    @Test
    fun firstLaunchPersianVariantsOpenPersian() {
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "fa-IR"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "fa-AF"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "fa_IR"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "FA"))
    }

    @Test
    fun firstLaunchNonPersianSystemOpensEnglish() {
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "en"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "en-US"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "ar"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, null))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, ""))
    }

    @Test
    fun firstLaunchRussianAndSimplifiedChinese() {
        assertEquals(L10n.RUSSIAN, L10n.resolveLanguage(null, "ru"))
        assertEquals(L10n.RUSSIAN, L10n.resolveLanguage(null, "ru-RU"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh-Hans"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh-Hans-CN"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh-CN"))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(null, "zh-SG"))
        // Traditional Chinese is not claimed: English, honestly.
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "zh-Hant"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "zh-TW"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "zh-HK"))
    }

    @Test
    fun tablesAreComplete() {
        assertEquals(L10n.tableKeys(L10n.PERSIAN), L10n.tableKeys(L10n.CHINESE))
        assertEquals(L10n.tableKeys(L10n.PERSIAN), L10n.tableKeys(L10n.RUSSIAN))
    }

    @Test
    fun footerReadsNaturallyInEveryLanguage() {
        assertEquals("Made by love♥️", L10n.translate("Made by love♥️", L10n.ENGLISH))
        assertEquals("in IRAN", L10n.translate("in IRAN", L10n.ENGLISH))
        assertEquals("با عشق ساخته‌شده♥️", L10n.translate("Made by love♥️", L10n.PERSIAN))
        assertEquals("در ایران", L10n.translate("in IRAN", L10n.PERSIAN))
        assertEquals("用爱制作♥️", L10n.translate("Made by love♥️", L10n.CHINESE))
        assertEquals("在伊朗", L10n.translate("in IRAN", L10n.CHINESE))
        assertEquals("Сделано с любовью♥️", L10n.translate("Made by love♥️", L10n.RUSSIAN))
        assertEquals("в Иране", L10n.translate("in IRAN", L10n.RUSSIAN))
    }

    @Test
    fun dynamicSentencesReadNaturally() {
        assertEquals("12 个配置", L10n.translate("12 configs", L10n.CHINESE))
        assertEquals("1 конфиг", L10n.translate("1 configs", L10n.RUSSIAN))
        assertEquals("3 конфига", L10n.translate("3 configs", L10n.RUSSIAN))
        assertEquals("12 конфигов", L10n.translate("12 configs", L10n.RUSSIAN))
        assertEquals("21 конфиг", L10n.translate("21 configs", L10n.RUSSIAN))
    }

    @Test
    fun manualChoiceWinsBothDirections() {
        // English chosen by hand on a Persian phone stays English.
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(L10n.ENGLISH, "fa"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(L10n.ENGLISH, "fa-IR"))
        // Persian chosen by hand on an English phone stays Persian.
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(L10n.PERSIAN, "en"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(L10n.PERSIAN, null))
        assertEquals(L10n.CHINESE, L10n.resolveLanguage(L10n.CHINESE, "ru"))
        assertEquals(L10n.RUSSIAN, L10n.resolveLanguage(L10n.RUSSIAN, "zh-Hans"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage("de", "ru"))
    }
}
