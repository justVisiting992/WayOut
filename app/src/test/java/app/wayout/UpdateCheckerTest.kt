package app.wayout

import app.wayout.engine.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun assetChoiceFollowsPhoneAbiOrder() {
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
        // Arm64 phone, arm64 asset missing: armv7 still runs.
        assertEquals(
            0,
            UpdateChecker.chooseAssetIndex(
                listOf("WayOut-v0.9.18-beta-armeabi-v7a.apk"),
                listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
            ),
        )
        // No supported ABI named: universal, then unnamed.
        assertEquals(
            1,
            UpdateChecker.chooseAssetIndex(
                listOf(
                    "WayOut-v1.0.0-x86_64.apk",
                    "WayOut-v1.0.0-universal.apk",
                ),
                listOf("armeabi-v7a", "armeabi"),
            ),
        )
        assertEquals(
            null,
            UpdateChecker.chooseAssetIndex(
                listOf("WayOut-v1.0.0-x86_64.apk"),
                listOf("armeabi-v7a", "armeabi"),
            ),
        )
    }
}
