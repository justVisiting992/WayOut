package app.wayout

import org.junit.Assert.assertEquals
import org.junit.Test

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
    fun manualChoiceWinsBothDirections() {
        // English chosen by hand on a Persian phone stays English.
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(L10n.ENGLISH, "fa"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(L10n.ENGLISH, "fa-IR"))
        // Persian chosen by hand on an English phone stays Persian.
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(L10n.PERSIAN, "en"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(L10n.PERSIAN, null))
    }
}
