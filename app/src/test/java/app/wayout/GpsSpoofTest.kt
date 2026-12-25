// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.GpsSpoofPolicy
import app.wayout.proxy.CountryCoordinates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * GPS spoofing policy: the reconcile table across every
 * lifecycle road (off, no session, blocking hold, not yet
 * connected, unknown exit, no point, no mock role, exit
 * switch, picked change), the coordinate parser refusing
 * by field, and the restore journal transitions including
 * kill between commit and apply.
 */
class GpsSpoofTest {

    private val follow = GpsSpoofPolicy.Desired(
        enabled = true,
        source = GpsSpoofPolicy.Source.FOLLOW_EXIT,
        picked = null,
    )
    private val pickedPoint = GpsSpoofPolicy.Point(52.52, 13.405)
    private val picked = GpsSpoofPolicy.Desired(
        enabled = true,
        source = GpsSpoofPolicy.Source.PICKED,
        picked = pickedPoint,
    )

    private fun facts(
        session: Boolean = true,
        connected: Boolean = true,
        hold: Boolean = false,
        country: String = "DE",
        role: Boolean = true,
        appliedIdentity: String? = null,
        appliedPoint: GpsSpoofPolicy.Point? = null,
        locationEnabled: Boolean = true,
        keepLastExpired: Boolean = false,
    ) = GpsSpoofPolicy.Facts(
        sessionStanding = session,
        connected = connected,
        blockingHold = hold,
        exitCountry = country,
        mockRoleHeld = role,
        appliedIdentity = appliedIdentity,
        appliedPoint = appliedPoint,
        locationEnabled = locationEnabled,
        keepLastExpired = keepLastExpired,
    )

    @Test
    fun offStandsDownAndRestoresWhenApplied() {
        val off = follow.copy(enabled = false)
        assertEquals(
            GpsSpoofPolicy.Action.NONE,
            GpsSpoofPolicy.decide(off, facts()).action,
        )
        val applied = GpsSpoofPolicy.decide(
            off,
            facts(appliedIdentity = "follow:DE", appliedPoint = CountryCoordinates.pointOf("DE")),
        )
        assertEquals(GpsSpoofPolicy.Action.RESTORE, applied.action)
        assertEquals(GpsSpoofPolicy.Standing.OFF, applied.standing)
    }

    @Test
    fun noSessionHoldAndUnconnectedWaitAndRestore() {
        for (f in listOf(
            facts(session = false),
            facts(hold = true),
            facts(connected = false),
        )) {
            val d = GpsSpoofPolicy.decide(follow, f)
            assertEquals(GpsSpoofPolicy.Standing.WAITING_CONNECTION, d.standing)
            assertEquals(GpsSpoofPolicy.Action.NONE, d.action)
        }
        val held = GpsSpoofPolicy.decide(
            follow,
            facts(
                hold = true, country = "",
                appliedIdentity = "follow:DE",
                appliedPoint = CountryCoordinates.pointOf("DE"),
            ),
        )
        // Keep last proven point through the hold gap.
        assertEquals(GpsSpoofPolicy.Action.KEEP, held.action)
    }

    @Test
    fun unknownExitKeepsLastProvenPointThroughGap() {
        val d = GpsSpoofPolicy.decide(
            follow,
            facts(
                country = "",
                appliedIdentity = "follow:DE",
                appliedPoint = CountryCoordinates.pointOf("DE"),
            ),
        )
        assertEquals(GpsSpoofPolicy.Standing.APPLIED, d.standing)
        assertEquals(GpsSpoofPolicy.Action.KEEP, d.action)
        assertEquals("DE", d.country)
    }

    @Test
    fun keepLastGapIsBoundedAndStandsDownByName() {
        val de = CountryCoordinates.pointOf("DE")
        // Connected with the exit still unknown past the
        // bound: terminal, restore and name the wait.
        val unknown = GpsSpoofPolicy.decide(
            follow,
            facts(
                country = "", appliedIdentity = "follow:DE",
                appliedPoint = de, keepLastExpired = true,
            ),
        )
        assertEquals(GpsSpoofPolicy.Action.RESTORE, unknown.action)
        assertEquals(GpsSpoofPolicy.Standing.WAITING_EXIT, unknown.standing)
        // Connected settled on a no-point country past the
        // bound: restore and name the country state.
        val noPoint = GpsSpoofPolicy.decide(
            follow,
            facts(
                country = "AQ", appliedIdentity = "follow:DE",
                appliedPoint = de, keepLastExpired = true,
            ),
        )
        assertEquals(GpsSpoofPolicy.Action.RESTORE, noPoint.action)
        assertEquals(
            GpsSpoofPolicy.Standing.NO_POINT_FOR_COUNTRY,
            noPoint.standing,
        )
        // A hold gap past the bound stands down the same way.
        val held = GpsSpoofPolicy.decide(
            follow,
            facts(
                hold = true, country = "",
                appliedIdentity = "follow:DE", appliedPoint = de,
                keepLastExpired = true,
            ),
        )
        assertEquals(GpsSpoofPolicy.Action.RESTORE, held.action)
        assertEquals(
            GpsSpoofPolicy.Standing.WAITING_CONNECTION,
            held.standing,
        )
        // Inside the bound the same gaps still keep.
        val gap = GpsSpoofPolicy.decide(
            follow,
            facts(
                country = "AQ", appliedIdentity = "follow:DE",
                appliedPoint = de,
            ),
        )
        assertEquals(GpsSpoofPolicy.Action.KEEP, gap.action)
    }

    @Test
    fun gapKeepNamesLocationOffAndPickedHasNoCountry() {
        val off = GpsSpoofPolicy.decide(
            follow,
            facts(
                country = "", appliedIdentity = "follow:DE",
                appliedPoint = CountryCoordinates.pointOf("DE"),
                locationEnabled = false,
            ),
        )
        assertEquals(GpsSpoofPolicy.Action.KEEP, off.action)
        assertEquals(GpsSpoofPolicy.Standing.LOCATION_OFF, off.standing)
        val keptPicked = GpsSpoofPolicy.decide(
            picked,
            facts(
                hold = true, country = "",
                appliedIdentity = "picked", appliedPoint = pickedPoint,
            ),
        )
        assertEquals(GpsSpoofPolicy.Action.KEEP, keptPicked.action)
        assertEquals("", keptPicked.country)
    }

    @Test
    fun countryWithoutPointStandsDownByName() {
        val d = GpsSpoofPolicy.decide(follow, facts(country = "AQ"))
        assertEquals(GpsSpoofPolicy.Standing.NO_POINT_FOR_COUNTRY, d.standing)
        assertNull(d.point)
    }

    @Test
    fun notMockAppNeverApplies() {
        val d = GpsSpoofPolicy.decide(follow, facts(role = false))
        assertEquals(GpsSpoofPolicy.Standing.NOT_MOCK_APP, d.standing)
        assertEquals(GpsSpoofPolicy.Action.NONE, d.action)
        val revoked = GpsSpoofPolicy.decide(
            follow,
            facts(
                role = false,
                appliedIdentity = "follow:DE",
                appliedPoint = CountryCoordinates.pointOf("DE"),
            ),
        )
        assertEquals(GpsSpoofPolicy.Action.RESTORE, revoked.action)
    }

    @Test
    fun followExitAppliesCapitalAndKeepsWhenUnchanged() {
        val d = GpsSpoofPolicy.decide(follow, facts(country = "de"))
        assertEquals(GpsSpoofPolicy.Action.APPLY, d.action)
        assertEquals("follow:DE", d.identity)
        assertEquals(CountryCoordinates.pointOf("DE"), d.point)
        val keep = GpsSpoofPolicy.decide(
            follow,
            facts(appliedIdentity = d.identity, appliedPoint = d.point),
        )
        assertEquals(GpsSpoofPolicy.Action.KEEP, keep.action)
    }

    @Test
    fun exitSwitchMovesThePoint() {
        val d = GpsSpoofPolicy.decide(
            follow,
            facts(
                country = "FR",
                appliedIdentity = "follow:DE",
                appliedPoint = CountryCoordinates.pointOf("DE"),
            ),
        )
        assertEquals(GpsSpoofPolicy.Action.APPLY, d.action)
        assertEquals("follow:FR", d.identity)
        assertEquals(CountryCoordinates.pointOf("FR"), d.point)
    }

    @Test
    fun pickedAppliesAndPickedChangeReapplies() {
        val d = GpsSpoofPolicy.decide(picked, facts(country = ""))
        assertEquals(GpsSpoofPolicy.Action.APPLY, d.action)
        assertEquals(pickedPoint, d.point)
        val moved = picked.copy(picked = GpsSpoofPolicy.Point(48.8566, 2.3522))
        val again = GpsSpoofPolicy.decide(
            moved,
            facts(appliedIdentity = "picked", appliedPoint = pickedPoint),
        )
        assertEquals(GpsSpoofPolicy.Action.APPLY, again.action)
        assertEquals(moved.picked, again.point)
    }

    @Test
    fun invalidPickedStandsDownByName() {
        val d = GpsSpoofPolicy.decide(picked.copy(picked = null), facts())
        assertEquals(GpsSpoofPolicy.Standing.INVALID_PICKED, d.standing)
    }

    @Test
    fun parserAcceptsPlainDecimalsOnly() {
        assertEquals(52.52, GpsSpoofPolicy.parseLatitude(" 52.52 ")!!, 0.0)
        assertEquals(-0.1278, GpsSpoofPolicy.parseLongitude("-0.1278")!!, 0.0)
        assertEquals(0.0, GpsSpoofPolicy.parseLatitude("-0")!!, 0.0)
        assertEquals(90.0, GpsSpoofPolicy.parseLatitude("90")!!, 0.0)
        assertEquals(-180.0, GpsSpoofPolicy.parseLongitude("-180")!!, 0.0)
        for (bad in listOf("", "abc", "52,52", "5.2e1", "+52.5", "52.5N", ".5", "52.")) {
            assertNull("latitude $bad", GpsSpoofPolicy.parseLatitude(bad))
        }
        assertNull(GpsSpoofPolicy.parseLatitude("90.0001"))
        assertNull(GpsSpoofPolicy.parseLongitude("-180.1"))
        assertNull(GpsSpoofPolicy.parseLatitude("NaN"))
        assertNull(GpsSpoofPolicy.parseLatitude("Infinity"))
    }

    @Test
    fun invalidFieldNamesTheBadField() {
        assertEquals("latitude", GpsSpoofPolicy.invalidField("x", "13.4"))
        assertEquals("longitude", GpsSpoofPolicy.invalidField("52.5", "999"))
        assertNull(GpsSpoofPolicy.invalidField("52.5", "13.4"))
        assertNull(GpsSpoofPolicy.parsePoint("52.5", "x"))
    }

    @Test
    fun storedSourceReadsBackSafe() {
        assertEquals(
            GpsSpoofPolicy.Source.PICKED,
            GpsSpoofPolicy.sourceOf("picked"),
        )
        assertEquals(
            GpsSpoofPolicy.Source.FOLLOW_EXIT,
            GpsSpoofPolicy.sourceOf("follow"),
        )
        // Garbage is corruption or a newer build's value:
        // it reads back UNKNOWN, never a guessed
        // follow-exit, and the reconcile stands down by
        // name instead of claiming a point nobody chose.
        assertEquals(
            GpsSpoofPolicy.Source.UNKNOWN,
            GpsSpoofPolicy.sourceOf("garbage"),
        )
        assertEquals(
            GpsSpoofPolicy.Standing.INVALID_SOURCE,
            GpsSpoofPolicy.decide(
                follow.copy(source = GpsSpoofPolicy.sourceOf("garbage")),
                facts(),
            ).standing,
        )
        assertEquals(
            GpsSpoofPolicy.Source.FOLLOW_EXIT,
            GpsSpoofPolicy.sourceOf(null),
        )
    }

    @Test
    fun proxySplitAndLocationOffAreNamed() {
        val proxy = GpsSpoofPolicy.decide(
            follow,
            GpsSpoofPolicy.Facts(true, true, false, "DE", true, null, null,
                proxyOrSplit = true),
        )
        assertEquals(GpsSpoofPolicy.Standing.STAND_DOWN_PROXY_SPLIT, proxy.standing)
        val off = GpsSpoofPolicy.decide(
            follow,
            GpsSpoofPolicy.Facts(true, true, false, "DE", true, null, null,
                locationEnabled = false),
        )
        assertEquals(GpsSpoofPolicy.Standing.LOCATION_OFF, off.standing)
    }

    @Test
    fun journalTransitionsAndRecovery() {
        // Commit before apply, clear only after restore.
        assertEquals(
            GpsSpoofPolicy.Journal.APPLIED,
            GpsSpoofPolicy.journalAfterApplyStart(),
        )
        assertEquals(
            GpsSpoofPolicy.Journal.NONE,
            GpsSpoofPolicy.journalAfterRestoreComplete(),
        )
        assertEquals(
            GpsSpoofPolicy.Journal.APPLIED,
            GpsSpoofPolicy.journalAfterRestoreFailed(),
        )
        // Kill between commit and apply, or while applied:
        // journal stands, no live owner, recovery restores.
        assertTrue(
            GpsSpoofPolicy.recoveryNeeded(
                GpsSpoofPolicy.Journal.APPLIED, ownedByLiveSession = false,
            ),
        )
        // The standing session owns its own journal.
        assertFalse(
            GpsSpoofPolicy.recoveryNeeded(
                GpsSpoofPolicy.Journal.APPLIED, ownedByLiveSession = true,
            ),
        )
        assertFalse(
            GpsSpoofPolicy.recoveryNeeded(
                GpsSpoofPolicy.Journal.NONE, ownedByLiveSession = false,
            ),
        )
    }

    @Test
    fun developerOptionsButtonAsksSettingsToHighlightMockLocation() {
        val candidates = listOf(
            File("src/main/java/app/wayout/MainActivity.kt"),
            File("app/src/main/java/app/wayout/MainActivity.kt"),
        )
        val main = candidates.first { it.exists() }.readText()
        // AOSP Settings highlight road: the preference key
        // rides both as a top-level extra and inside the
        // fragment arguments bundle. Vendor Settings that
        // ignore the internal extras open Developer options
        // plain, so the fallback order must stand.
        assertTrue(main.contains("\":settings:fragment_args_key\""))
        assertTrue(main.contains("\":settings:show_fragment_args\""))
        assertTrue(main.contains("\"mock_location_app\""))
        assertTrue(
            main.contains(
                "Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS",
            ),
        )
        assertTrue(
            main.contains("Settings.ACTION_DEVICE_INFO_SETTINGS"),
        )
    }
}
