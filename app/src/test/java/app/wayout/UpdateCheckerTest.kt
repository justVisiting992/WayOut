// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.ReleaseNotes
import app.wayout.engine.UpdateCheckPolicy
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
 * Policy (user order, 2026-12-21): the road is serving
 * SOCKS, then entry SOCKS, then direct only while off or
 * failed, else refusal; the legacy network-off memory
 * never gates the launch check or its toggle; a failed
 * launch check arms exactly one connected retry and a
 * spent retry never re-arms; a found update waits out an
 * open overlay and a dismissed version stays quiet; and
 * every road timeout is bounded.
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

    @Test
    fun roadIsServingThenEntryThenDirectOnlyWhileOffOrFailed() {
        val road = UpdateCheckPolicy::road
        // Serving wins over entry and over a teardown phase.
        assertEquals(
            UpdateCheckPolicy.Road.SERVING_SOCKS,
            road(true, true, true),
        )
        assertEquals(
            UpdateCheckPolicy.Road.SERVING_SOCKS,
            road(true, false, false),
        )
        // Entry alone rides the Aether SOCKS, even while the
        // phase already reads off or failed in a teardown.
        assertEquals(
            UpdateCheckPolicy.Road.ENTRY_SOCKS,
            road(false, true, true),
        )
        assertEquals(
            UpdateCheckPolicy.Road.ENTRY_SOCKS,
            road(false, true, false),
        )
        // No SOCKS standing: direct only off or failed, so
        // opening the app with no connection can still show
        // the dialogue when GitHub answers direct.
        assertEquals(
            UpdateCheckPolicy.Road.DIRECT,
            road(false, false, true),
        )
        // A live phase with no SOCKS ready refuses instead
        // of leaking direct beside the tunnel.
        assertEquals(
            UpdateCheckPolicy.Road.REFUSED,
            road(false, false, false),
        )
        assertTrue(UpdateCheckPolicy.directStillAllowed(true))
        assertFalse(UpdateCheckPolicy.directStillAllowed(false))
    }

    @Test
    fun networkOffMemoryNeverGatesLaunchCheckOrToggle() {
        // The stuck true an old version wrote after one
        // filtered direct failure: the launch check still
        // starts, the toggle still shows the user switch,
        // and the toggle stays flippable.
        assertTrue(
            UpdateCheckPolicy.shouldStartAutoCheck(
                autoCheck = true, networkOff = true,
                alreadyStarted = false, checking = false,
            ),
        )
        assertTrue(UpdateCheckPolicy.autoToggleChecked(true, networkOff = true))
        assertFalse(UpdateCheckPolicy.autoToggleChecked(false, networkOff = true))
        assertTrue(UpdateCheckPolicy.autoToggleEnabled(networkOff = true))
        assertTrue(UpdateCheckPolicy.autoToggleEnabled(networkOff = false))
        // The real gates still gate: switch off, a session
        // check already started, or one already running.
        assertFalse(
            UpdateCheckPolicy.shouldStartAutoCheck(
                autoCheck = false, networkOff = false,
                alreadyStarted = false, checking = false,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldStartAutoCheck(
                autoCheck = true, networkOff = false,
                alreadyStarted = true, checking = false,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldStartAutoCheck(
                autoCheck = true, networkOff = true,
                alreadyStarted = false, checking = true,
            ),
        )
    }

    @Test
    fun failedLaunchArmsExactlyOneConnectedRetry() {
        assertTrue(
            UpdateCheckPolicy.shouldArmRetry(
                autoCheck = true, checkFailed = true,
                retryArmed = false, retrySpent = false,
            ),
        )
        // Already armed: recreation and repeat failures do
        // not arm a second retry.
        assertFalse(
            UpdateCheckPolicy.shouldArmRetry(
                autoCheck = true, checkFailed = true,
                retryArmed = true, retrySpent = false,
            ),
        )
        // Spent: a failed retry never re-arms, no loop.
        assertFalse(
            UpdateCheckPolicy.shouldArmRetry(
                autoCheck = true, checkFailed = true,
                retryArmed = false, retrySpent = true,
            ),
        )
        // Success and up to date arm nothing; switch off
        // arms nothing.
        assertFalse(
            UpdateCheckPolicy.shouldArmRetry(
                autoCheck = true, checkFailed = false,
                retryArmed = false, retrySpent = false,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldArmRetry(
                autoCheck = false, checkFailed = true,
                retryArmed = false, retrySpent = false,
            ),
        )
    }

    @Test
    fun retrySchedulesAndFiresOnlyConnectedOnTunnelRoad() {
        assertTrue(
            UpdateCheckPolicy.shouldScheduleRetry(
                autoCheck = true, retryArmed = true,
                retrySpent = false, alreadyScheduled = false,
                checking = false, connected = true,
            ),
        )
        // One timer at a time, never beside a running check,
        // never before connected, never with the switch off.
        assertFalse(
            UpdateCheckPolicy.shouldScheduleRetry(
                autoCheck = true, retryArmed = true,
                retrySpent = false, alreadyScheduled = true,
                checking = false, connected = true,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldScheduleRetry(
                autoCheck = true, retryArmed = true,
                retrySpent = false, alreadyScheduled = false,
                checking = true, connected = true,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldScheduleRetry(
                autoCheck = true, retryArmed = true,
                retrySpent = false, alreadyScheduled = false,
                checking = false, connected = false,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldScheduleRetry(
                autoCheck = false, retryArmed = true,
                retrySpent = false, alreadyScheduled = false,
                checking = false, connected = true,
            ),
        )
        assertTrue(
            UpdateCheckPolicy.shouldFireRetry(
                autoCheck = true, retryArmed = true,
                retrySpent = false, checking = false,
                connected = true, tunnelReady = true,
            ),
        )
        // No SOCKS standing yet, disconnected during the
        // stagger, a check running, switch off, or already
        // spent: the retry is not spent on a refusal.
        assertFalse(
            UpdateCheckPolicy.shouldFireRetry(
                autoCheck = true, retryArmed = true,
                retrySpent = false, checking = false,
                connected = true, tunnelReady = false,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldFireRetry(
                autoCheck = true, retryArmed = true,
                retrySpent = false, checking = false,
                connected = false, tunnelReady = true,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldFireRetry(
                autoCheck = true, retryArmed = true,
                retrySpent = false, checking = true,
                connected = true, tunnelReady = true,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldFireRetry(
                autoCheck = false, retryArmed = true,
                retrySpent = false, checking = false,
                connected = true, tunnelReady = true,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldFireRetry(
                autoCheck = true, retryArmed = true,
                retrySpent = true, checking = false,
                connected = true, tunnelReady = true,
            ),
        )
    }

    @Test
    fun foundUpdateWaitsOutOverlayAndDismissedStaysQuiet() {
        assertTrue(
            UpdateCheckPolicy.shouldShowUpdate(
                autoCheck = true, version = "0.9.19-beta",
                dismissedVersion = null,
                overlayOpen = false, dialogOpen = false,
            ),
        )
        // A different dismissed version does not silence a
        // newer one.
        assertTrue(
            UpdateCheckPolicy.shouldShowUpdate(
                autoCheck = true, version = "0.9.20-beta",
                dismissedVersion = "0.9.19-beta",
                overlayOpen = false, dialogOpen = false,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldShowUpdate(
                autoCheck = true, version = "0.9.19-beta",
                dismissedVersion = "0.9.19-beta",
                overlayOpen = false, dialogOpen = false,
            ),
        )
        // Overlay open or dialogue already up: wait pending
        // instead of stacking or losing the offer.
        assertFalse(
            UpdateCheckPolicy.shouldShowUpdate(
                autoCheck = true, version = "0.9.19-beta",
                dismissedVersion = null,
                overlayOpen = true, dialogOpen = false,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldShowUpdate(
                autoCheck = true, version = "0.9.19-beta",
                dismissedVersion = null,
                overlayOpen = false, dialogOpen = true,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldShowUpdate(
                autoCheck = false, version = "0.9.19-beta",
                dismissedVersion = null,
                overlayOpen = false, dialogOpen = false,
            ),
        )
    }

    @Test
    fun timeoutBoundsAreExactAndOrdered() {
        assertEquals(5_000, UpdateCheckPolicy.DIRECT_CONNECT_TIMEOUT_MS)
        assertEquals(8_000, UpdateCheckPolicy.DIRECT_READ_TIMEOUT_MS)
        assertEquals(10_000, UpdateCheckPolicy.DIRECT_TOTAL_TIMEOUT_MS)
        assertEquals(10_000, UpdateCheckPolicy.TUNNEL_CONNECT_TIMEOUT_MS)
        assertEquals(20_000, UpdateCheckPolicy.TUNNEL_TOTAL_TIMEOUT_MS)
        assertEquals(15_000L, UpdateCheckPolicy.RETRY_DELAY_MS)
        // Each part fits inside its total deadline, and the
        // tunnel road is the slower, longer bound.
        assertTrue(
            UpdateCheckPolicy.DIRECT_CONNECT_TIMEOUT_MS <
                UpdateCheckPolicy.DIRECT_TOTAL_TIMEOUT_MS,
        )
        assertTrue(
            UpdateCheckPolicy.DIRECT_READ_TIMEOUT_MS <
                UpdateCheckPolicy.DIRECT_TOTAL_TIMEOUT_MS,
        )
        assertTrue(
            UpdateCheckPolicy.TUNNEL_CONNECT_TIMEOUT_MS <
                UpdateCheckPolicy.TUNNEL_TOTAL_TIMEOUT_MS,
        )
        assertTrue(
            UpdateCheckPolicy.DIRECT_TOTAL_TIMEOUT_MS <
                UpdateCheckPolicy.TUNNEL_TOTAL_TIMEOUT_MS,
        )
    }
}
