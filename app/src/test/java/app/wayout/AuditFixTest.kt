// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.AnnouncementPrefs
import app.wayout.engine.Announcements
import app.wayout.engine.Connections
import app.wayout.engine.GpsSpoof
import app.wayout.engine.GpsSpoofPolicy
import app.wayout.engine.NextExitPolicy
import app.wayout.engine.SavedExits
import app.wayout.engine.Subscriptions
import app.wayout.engine.UpdateChecker
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch C audit fixes, pure verdicts only: version tokens
 * and asset iteration, dismissed tails and surrogate caps,
 * GPS source and latch roads, proven-exit recency, TCP
 * half-close progress, SNI shape, endpoint masking,
 * credential leftover pruning and the previous-exit
 * process filter.
 */
class AuditFixTest {

    @Test
    fun versionTokenIsWholeTokenOnly() {
        assertTrue(
            UpdateChecker.nameContainsVersionToken(
                "wayout-v0.9.19-arm64-v8a.apk", "0.9.19",
            ),
        )
        assertFalse(
            UpdateChecker.nameContainsVersionToken(
                "wayout-v0.9.19-arm64-v8a.apk", "0.9.1",
            ),
        )
        assertFalse(
            UpdateChecker.nameContainsVersionToken(
                "wayout-v10.9.1-arm64-v8a.apk", "0.9.1",
            ),
        )
        assertTrue(UpdateChecker.isVersionTagShape("0.9.19-beta.1"))
        assertFalse(UpdateChecker.isVersionTagShape("999garbage"))
        assertFalse(UpdateChecker.isVersionTagShape(""))
        assertEquals(
            "https://github.com/justVisiting992/WayOut/releases/download/" +
                "v0.9.19/wayout.apk",
            UpdateChecker.expectedAssetUrl("v0.9.19", "wayout.apk"),
        )
    }

    @Test
    fun assetIterationSkipsBrokenFirstMatch() {
        val names = listOf(
            "wayout-0.9.19-arm64-v8a.apk",
            "wayout-0.9.19-arm64-v8a.apk",
        )
        assertEquals(
            1,
            UpdateChecker.chooseAssetIndex(
                names, listOf("arm64-v8a"), "0.9.19",
                usable = listOf(false, true),
            ),
        )
        assertNull(
            UpdateChecker.chooseAssetIndex(
                names, listOf("arm64-v8a"), "0.9.19",
                usable = listOf(false, false),
            ),
        )
    }

    @Test
    fun dismissedTailDropsMidIdFragment() {
        val ids = (1..250).map { "id-$it" }
        val stored = ids.joinToString("\n")
        val dismissed = AnnouncementPrefs.dismissedFromStored(stored)
        assertEquals(200, dismissed.size)
        assertTrue("id-250" in dismissed)
        assertFalse("id-1" in dismissed)
        // A fragment that reads as an id by itself never
        // dismisses: the tail cut starts inside a long id.
        val longId = "a".repeat(200)
        val withLong = longId + "\n" + ids.joinToString("\n")
        val read = AnnouncementPrefs.dismissedFromStored(withLong)
        assertTrue(read.none { it.all { c -> c == 'a' } })
    }

    @Test
    fun surrogateCapNeverSplitsPair() {
        val text = "ab" + "\uD83D\uDE00" + "cd"
        assertEquals("ab", Announcements.capWithoutSplittingSurrogate(text, 3))
        assertEquals(
            "ab\uD83D\uDE00",
            Announcements.capWithoutSplittingSurrogate(text, 4),
        )
    }

    @Test
    fun gpsUnknownSourceStandsDownAndNegativeZeroNormalizes() {
        assertEquals(
            GpsSpoofPolicy.Source.UNKNOWN,
            GpsSpoofPolicy.sourceOf("garbage"),
        )
        assertEquals(
            GpsSpoofPolicy.Source.FOLLOW_EXIT,
            GpsSpoofPolicy.sourceOf(null),
        )
        val decision = GpsSpoofPolicy.decide(
            GpsSpoofPolicy.Desired(
                enabled = true,
                source = GpsSpoofPolicy.Source.UNKNOWN,
                picked = null,
            ),
            GpsSpoofPolicy.Facts(
                sessionStanding = true,
                connected = true,
                blockingHold = false,
                exitCountry = "DE",
                mockRoleHeld = true,
                appliedIdentity = "follow:DE",
                appliedPoint = GpsSpoofPolicy.Point(52.52, 13.405),
            ),
        )
        assertEquals(GpsSpoofPolicy.Action.RESTORE, decision.action)
        assertEquals(
            GpsSpoofPolicy.Standing.INVALID_SOURCE, decision.standing,
        )
        val point = GpsSpoofPolicy.Point(-0.0, -0.0)
        assertEquals(0.0.toBits(), point.latitude.toBits())
        assertEquals(0.0.toBits(), point.longitude.toBits())
        assertEquals(GpsSpoofPolicy.Point(0.0, 0.0), point)
    }

    @Test
    fun gpsLatchAndRestoreBackoffAreBounded() {
        assertFalse(GpsSpoof.latchRetryDue(1_000L, 30_000L))
        assertTrue(GpsSpoof.latchRetryDue(1_000L, 61_000L))
        assertTrue(GpsSpoof.latchRetryDue(0L, 0L))
        assertEquals(30_000L, GpsSpoof.restoreRetryDelayMs(0))
        assertEquals(60_000L, GpsSpoof.restoreRetryDelayMs(1))
        assertEquals(300_000L, GpsSpoof.restoreRetryDelayMs(20))
    }

    @Test
    fun chooseProvenDedupesRawAndAvoidsRecent() {
        data class Cand(val raw: String, val delay: Long)

        val recent = NextExitPolicy.RecentExits()
        recent.record("a", "dc1")
        val proven = listOf(
            Cand("a", 1), Cand("a", 2), Cand("b", 3), Cand("c", 4),
        )
        repeat(50) { seed ->
            val winner = NextExitPolicy.chooseProven(
                proven, { it.raw }, recent, "b", Random(seed),
            )
            assertEquals("c", winner!!.raw)
        }
        // Tiny pool relaxes: only the current exit proven.
        assertEquals(
            "b",
            NextExitPolicy.chooseProven(
                listOf(Cand("b", 1)), { it.raw }, recent, "b", Random(1),
            )!!.raw,
        )
    }

    @Test
    fun halfCloseExpiresOnlyWithoutProgress() {
        // Down done at 10s, up last progressed at 20s: at
        // 49s the grace still stands, at 50s it expires.
        assertFalse(
            Connections.halfCloseExpired(
                downDone = true, upDone = false,
                downDoneAtMs = 10_000, upDoneAtMs = 0,
                lastDownProgressAtMs = 10_000,
                lastUpProgressAtMs = 20_000,
                nowMs = 49_000,
            ),
        )
        assertTrue(
            Connections.halfCloseExpired(
                downDone = true, upDone = false,
                downDoneAtMs = 10_000, upDoneAtMs = 0,
                lastDownProgressAtMs = 10_000,
                lastUpProgressAtMs = 20_000,
                nowMs = 50_000,
            ),
        )
        // Neither or both done never expires here.
        assertFalse(
            Connections.halfCloseExpired(
                false, false, 0, 0, 0, 0, 1_000_000,
            ),
        )
        assertFalse(
            Connections.halfCloseExpired(
                true, true, 0, 0, 0, 0, 1_000_000,
            ),
        )
    }

    @Test
    fun sniShapeSkipsUnderscoreAndInetAton() {
        assertEquals("panel.example.com", Subscriptions.sniHostOrNull("panel.example.com"))
        assertNull(Subscriptions.sniHostOrNull("my_panel.example.com"))
        assertNull(Subscriptions.sniHostOrNull("2130706433"))
        assertNull(Subscriptions.sniHostOrNull("0177.0.0.1"))
        assertNull(Subscriptions.sniHostOrNull("127.0.0.1"))
        assertNull(Subscriptions.sniHostOrNull("::1"))
        assertNull(Subscriptions.sniHostOrNull("-bad.example.com"))
    }

    @Test
    fun maskedEndpointKeepsOnlyFirstLabel() {
        assertEquals(
            "panel.*** : 443",
            Subscriptions.maskedEndpoint("panel.example.com", 443),
        )
        assertEquals(
            "203.*** : 8443",
            Subscriptions.maskedEndpoint("203.0.113.7", 8443),
        )
        assertEquals(
            "2001:*** : 443",
            Subscriptions.maskedEndpoint("2001:db8::1", 443),
        )
        assertEquals("*** : 443", Subscriptions.maskedEndpoint("localhost", 443))
    }

    @Test
    fun credentialLeftoversKeepNewestOnly() {
        val names = listOf(
            "subscriptions.json.newer" to 100L,
            "subscriptions.json.newer-2" to 300L,
            "subscriptions.json.newer-3" to 200L,
        )
        assertEquals(
            listOf("subscriptions.json.newer"),
            Subscriptions.leftoverNamesToPrune(names, keep = 2),
        )
        assertEquals(
            listOf("saved_exits.json.newer"),
            SavedExits.leftoverNamesToPrune(
                listOf(
                    "saved_exits.json.newer" to 1L,
                    "saved_exits.json.newer-2" to 2L,
                    "saved_exits.json.newer-3" to 3L,
                ),
                keep = 2,
            ),
        )
    }

    @Test
    fun previousExitFiltersToMainProcess() {
        assertEquals(
            1,
            BatteryReliability.mainProcessExitIndex(
                listOf("app.wayout:core", "app.wayout"),
                "app.wayout",
            ),
        )
        assertNull(
            BatteryReliability.mainProcessExitIndex(
                listOf("app.wayout:core", null),
                "app.wayout",
            ),
        )
    }
}
