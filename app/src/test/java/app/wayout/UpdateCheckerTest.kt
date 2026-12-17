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
}
