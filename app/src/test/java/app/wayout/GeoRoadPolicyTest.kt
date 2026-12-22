// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.GeoRoadPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Geo serial-delay regression (armv7 log 2026-12-21): three
 * ghost entries, the fourth carried the list whole and a UK
 * exit answered, then connect sat in TESTING on a serial geo
 * ensure before TUN. The policy pins geo off the serving
 * road: fetch beside the list, retry beside a working entry,
 * bounded rounds on the proven road, routing only when
 * wanted and ready.
 */
class GeoRoadPolicyTest {

    private fun action(
        geoReady: Boolean = false,
        entryUp: Boolean = true,
        networkDown: Boolean = false,
        attempted: Boolean = false,
        spawnChanged: Boolean = false,
        selectionRunning: Boolean = false,
        provenRoad: Boolean = false,
        lastAttemptOnProvenRoad: Boolean = false,
        provenAttempts: Int = 0,
    ) = GeoRoadPolicy.nextAction(
        geoReady, entryUp, networkDown, attempted, spawnChanged,
        selectionRunning, provenRoad, lastAttemptOnProvenRoad,
        provenAttempts,
    )

    @Test
    fun routingRidesOnlyWhenWantedAndReady() {
        assertTrue(GeoRoadPolicy.routingApplies(wanted = true, geoReady = true))
        assertFalse(GeoRoadPolicy.routingApplies(wanted = true, geoReady = false))
        assertFalse(GeoRoadPolicy.routingApplies(wanted = false, geoReady = true))
        assertFalse(GeoRoadPolicy.routingApplies(wanted = false, geoReady = false))
    }

    @Test
    fun readyFilesEndTheWorker() {
        assertEquals(GeoRoadPolicy.Action.DONE, action(geoReady = true))
        assertEquals(
            GeoRoadPolicy.Action.DONE,
            action(geoReady = true, provenRoad = true, provenAttempts = 9),
        )
    }

    @Test
    fun firstFetchRidesBesideTheList() {
        assertEquals(GeoRoadPolicy.Action.FETCH, action())
    }

    @Test
    fun deadEntryOrNetworkWaits() {
        assertEquals(GeoRoadPolicy.Action.WAIT, action(entryUp = false))
        assertEquals(GeoRoadPolicy.Action.WAIT, action(networkDown = true))
        assertEquals(
            GeoRoadPolicy.Action.WAIT,
            action(attempted = true, spawnChanged = true, entryUp = false),
        )
    }

    @Test
    fun ghostDeathWaitsForAWorkingEntry() {
        // Fetch died on the ghost spawn; same spawn, no proof:
        // retrying only re-dies on the same road.
        assertEquals(GeoRoadPolicy.Action.WAIT, action(attempted = true))
        // Entry flipped to a fresh spawn during the list phase:
        // restart beside the working entry.
        assertEquals(
            GeoRoadPolicy.Action.FETCH,
            action(attempted = true, spawnChanged = true),
        )
    }

    @Test
    fun selectionMeasuresAreNotPiledOn() {
        assertEquals(
            GeoRoadPolicy.Action.WAIT,
            action(attempted = true, spawnChanged = true, selectionRunning = true),
        )
        assertEquals(
            GeoRoadPolicy.Action.WAIT,
            action(selectionRunning = true),
        )
    }

    @Test
    fun provenRoadRetriesEvenOnSameSpawn() {
        // The log shape: geo died on ghosts, fourth entry
        // proved itself by carrying list and exit. Proof is
        // the new evidence, spawn identity is not.
        assertEquals(
            GeoRoadPolicy.Action.FETCH,
            action(attempted = true, provenRoad = true),
        )
        assertEquals(
            GeoRoadPolicy.Action.FETCH,
            action(
                attempted = true, provenRoad = true,
                lastAttemptOnProvenRoad = true, provenAttempts = 1,
            ),
        )
    }

    @Test
    fun bundledExtractionStampDecisions() {
        val gen = "v26.12.20"
        // Fresh install: nothing standing, extract from APK.
        assertEquals(
            GeoRoadPolicy.StampDecision.EXTRACT,
            GeoRoadPolicy.stampDecision(false, null, gen),
        )
        // Corrupt standing set heals from the APK even when
        // it was downloaded.
        assertEquals(
            GeoRoadPolicy.StampDecision.EXTRACT,
            GeoRoadPolicy.stampDecision(false, "downloaded:123", gen),
        )
        // Same bundled generation already extracted: keep.
        assertEquals(
            GeoRoadPolicy.StampDecision.KEEP,
            GeoRoadPolicy.stampDecision(true, "bundled:$gen:123", gen),
        )
        // App update carried a newer bundled generation.
        assertEquals(
            GeoRoadPolicy.StampDecision.EXTRACT,
            GeoRoadPolicy.stampDecision(true, "bundled:v26.1.1:123", gen),
        )
        // Downloaded set is never overwritten by extraction.
        assertEquals(
            GeoRoadPolicy.StampDecision.KEEP,
            GeoRoadPolicy.stampDecision(true, "downloaded:123", gen),
        )
        // Valid set predating the stamp only ever arrived by
        // download; record it, keep hands off.
        assertEquals(
            GeoRoadPolicy.StampDecision.KEEP_STAMP_LEGACY,
            GeoRoadPolicy.stampDecision(true, null, gen),
        )
        assertEquals(
            GeoRoadPolicy.StampDecision.KEEP_STAMP_LEGACY,
            GeoRoadPolicy.stampDecision(true, "foreign", gen),
        )
    }

    @Test
    fun backgroundRefreshDueShape() {
        val now = 1_800_000_000_000L
        val week = GeoRoadPolicy.REFRESH_MAX_AGE_MS
        assertTrue(GeoRoadPolicy.refreshDue("bundled:v1:123", now))
        assertTrue(GeoRoadPolicy.refreshDue("downloaded:legacy", now))
        assertTrue(GeoRoadPolicy.refreshDue(null, now))
        assertTrue(GeoRoadPolicy.refreshDue("downloaded:" + (now - week - 1), now))
        assertFalse(GeoRoadPolicy.refreshDue("downloaded:" + (now - week + 1), now))
        assertFalse(GeoRoadPolicy.refreshDue("downloaded:" + (now + week), now))
    }

    @Test
    fun provenRoundsAreBounded() {
        assertEquals(
            GeoRoadPolicy.Action.FETCH,
            action(
                attempted = true, provenRoad = true,
                lastAttemptOnProvenRoad = true,
                provenAttempts = GeoRoadPolicy.MAX_PROVEN_ATTEMPTS - 1,
            ),
        )
        assertEquals(
            GeoRoadPolicy.Action.GIVE_UP,
            action(
                attempted = true, provenRoad = true,
                lastAttemptOnProvenRoad = true,
                provenAttempts = GeoRoadPolicy.MAX_PROVEN_ATTEMPTS,
            ),
        )
    }
}
