// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.GeoAssets
import app.wayout.engine.PrefsGuard
import app.wayout.engine.SavedExits
import app.wayout.engine.Subscriptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Install-latest-over-old storage verdicts: a wrong-typed
 * preference reads as its default instead of crash-looping,
 * a store root of the wrong shape or a newer version refuses
 * whole instead of parsing as empty and being overwritten,
 * and staged geo downloads a dead process left behind sweep
 * only once no live operation can own them.
 */
class UpgradeStorageTest {

    @Test
    fun wrongTypedPreferenceReadsDefaultAndDropsKey() {
        var dropped = false
        val value = PrefsGuard.readOrDefault(false, { dropped = true }) {
            throw ClassCastException("String cannot be cast to Boolean")
        }
        assertFalse(value)
        assertTrue(dropped)
    }

    @Test
    fun rightTypedPreferenceStandsUntouched() {
        var dropped = false
        val value = PrefsGuard.readOrDefault("auto", { dropped = true }) { "custom" }
        assertEquals("custom", value)
        assertFalse(dropped)
    }

    @Test
    fun subscriptionsRootShape() {
        // Standing shape, with and without the version field.
        assertTrue(Subscriptions.rootShapeAccepted(true, true, 1))
        assertTrue(Subscriptions.rootShapeAccepted(true, false, null))
        // Missing or wrong-typed entries array is not empty.
        assertFalse(Subscriptions.rootShapeAccepted(false, true, 1))
        assertFalse(Subscriptions.rootShapeAccepted(false, false, null))
        // A newer schema, or a version of the wrong type,
        // refuses whole so the file survives for its build.
        assertFalse(Subscriptions.rootShapeAccepted(true, true, 2))
        assertFalse(Subscriptions.rootShapeAccepted(true, true, "1"))
        assertFalse(Subscriptions.rootShapeAccepted(true, true, 1.5))
    }

    @Test
    fun savedExitsRootShape() {
        assertTrue(SavedExits.rootShapeAccepted(true, true, 1))
        // Every store written before versioning has no version.
        assertTrue(SavedExits.rootShapeAccepted(true, false, null))
        assertFalse(SavedExits.rootShapeAccepted(false, false, null))
        assertFalse(SavedExits.rootShapeAccepted(true, true, 2))
        assertFalse(SavedExits.rootShapeAccepted(true, true, "1"))
    }

    @Test
    fun orphanStagedGeoFilesSweepOnlyWhenOld() {
        val old = 11L * 60 * 1000
        val young = 60L * 1000
        assertTrue(GeoAssets.isOrphanStagedFile("geosite.dat.ensure-3.download", old))
        assertTrue(GeoAssets.isOrphanStagedFile("geoip.dat.update-2.download", old))
        assertTrue(GeoAssets.isOrphanStagedFile("geo-generation.stamp.tmp", old))
        // A live download or extraction is never swept.
        assertFalse(GeoAssets.isOrphanStagedFile("geosite.dat.ensure-3.download", young))
        // Live geo files and unrelated files never sweep.
        assertFalse(GeoAssets.isOrphanStagedFile("geosite.dat", old))
        assertFalse(GeoAssets.isOrphanStagedFile("mixed_cache.txt", old))
        assertFalse(GeoAssets.isOrphanStagedFile("saved_exits.json.tmp", old))
    }
}
