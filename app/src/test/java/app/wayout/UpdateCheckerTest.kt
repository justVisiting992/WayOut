// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.ReleaseNotes
import app.wayout.engine.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Update checker invariants. Version order is numeric, not
 * textual (0.2.10 over 0.2.9), a stable release orders above
 * its own beta, and beta suffixes order among themselves.
 * Asset choice: ABI names in a file name are masked longest
 * first so x86_64 never also reads as x86, and the chosen
 * asset is the exact primary ABI only, never a fallback
 * ABI the phone merely also supports. The release-notes
 * cap the checker applies is per language, not per body.
 */
class UpdateCheckerTest {
    @Test
    fun newerByNumberNotByText() {
        assertTrue(UpdateChecker.isNewer("0.2.10", "0.2.9"))
        assertFalse(UpdateChecker.isNewer("0.2.9", "0.2.10"))
        assertFalse(UpdateChecker.isNewer("0.9.15-beta", "0.9.15-beta"))
        assertTrue(UpdateChecker.isNewer("v0.9.16-beta", "0.9.15-beta"))
    }

    @Test
    fun stableOrdersAboveItsBeta() {
        assertTrue(UpdateChecker.isNewer("0.9.15", "0.9.15-beta"))
        assertFalse(UpdateChecker.isNewer("0.9.15-beta", "0.9.15"))
        assertTrue(UpdateChecker.isNewer("0.9.15-beta.2", "0.9.15-beta.1"))
        assertFalse(UpdateChecker.isNewer("0.9.15-beta.1", "0.9.15-beta.2"))
    }

    @Test
    fun abiNamesAreMaskedLongestFirst() {
        assertEquals(
            listOf("arm64-v8a"),
            UpdateChecker.namedAbisOf("wayout-v0.9.15-beta-arm64-v8a.apk"),
        )
        // x86_64 must not also read as x86.
        assertEquals(
            listOf("x86_64"),
            UpdateChecker.namedAbisOf("wayout-v1.0.0-x86_64.apk"),
        )
        assertEquals(
            listOf("armeabi-v7a"),
            UpdateChecker.namedAbisOf("wayout-v1.0.0-armeabi-v7a.apk"),
        )
        assertEquals(
            emptyList<String>(),
            UpdateChecker.namedAbisOf("wayout-v1.0.0-universal.apk"),
        )
    }

    @Test
    fun assetChoiceIsExactPrimaryAbiOnly() {
        val both = listOf(
            "WayOut-v0.9.18-beta-armeabi-v7a.apk",
            "WayOut-v0.9.18-beta-arm64-v8a.apk",
        )
        // Arm64 phone: arm64 asset even when listed second.
        assertEquals(
            1,
            UpdateChecker.chooseAssetIndex(
                both, listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
            ),
        )
        // Armv7-only phone: the armv7 asset.
        assertEquals(
            0,
            UpdateChecker.chooseAssetIndex(
                both, listOf("armeabi-v7a", "armeabi"),
            ),
        )
        // Arm64 phone, arm64 asset missing: never downgraded
        // to the armv7 APK it could also run. Null leaves the
        // APK fields empty and the caller opens the release
        // page instead.
        assertEquals(
            null,
            UpdateChecker.chooseAssetIndex(
                listOf("WayOut-v0.9.18-beta-armeabi-v7a.apk"),
                listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
            ),
        )
        // x86 phone: no split is built for it, so no asset is
        // chosen and the release page is the graceful road.
        assertEquals(
            null,
            UpdateChecker.chooseAssetIndex(
                both, listOf("x86_64", "x86", "arm64-v8a", "armeabi-v7a"),
            ),
        )
        // Universal and unnamed APKs are never guessed at,
        // and a name carrying a second ABI beside the primary
        // is not the exact split asset.
        assertEquals(
            null,
            UpdateChecker.chooseAssetIndex(
                listOf(
                    "WayOut-v1.0.0-universal.apk",
                    "WayOut-v1.0.0.apk",
                    "WayOut-v1.0.0-arm64-v8a-armeabi-v7a.apk",
                ),
                listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
            ),
        )
        assertEquals(
            null,
            UpdateChecker.chooseAssetIndex(both, emptyList()),
        )
    }

    @Test
    fun notesCapIsPerLanguageNotWholeBody() {
        // The English note alone overflows the old whole-body
        // cap; the Persian note behind it must still survive
        // whole, because the checker caps per language.
        val english = "e".repeat(13000)
        val persian = "پ".repeat(500)
        val capped = ReleaseNotes.capPerLanguage(
            "## English\n\n$english\n\n## پارسی\n\n$persian",
        )
        assertEquals(persian, ReleaseNotes.select(capped, persian = true))
        assertEquals(
            ReleaseNotes.MAX_CHARS_PER_LANGUAGE,
            ReleaseNotes.select(capped, persian = false).length,
        )
    }
}
