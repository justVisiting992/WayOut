// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.Announcements
import app.wayout.engine.GeoAssets
import app.wayout.engine.PrefsGuard
import app.wayout.engine.SavedExits
import app.wayout.engine.Subscriptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun corruptPendingSetNeverEvictsEarlierFile() {
        // Main backup fails, then backup backup fails: both
        // stay pending. A later landed copy clears only its
        // own file, never the other file's pending copy.
        var pending = Subscriptions.corruptPendingAfter(
            emptySet(), "subscriptions.json", copied = false,
        )
        pending = Subscriptions.corruptPendingAfter(
            pending, "subscriptions.json.bak", copied = false,
        )
        assertEquals(
            setOf("subscriptions.json", "subscriptions.json.bak"),
            pending,
        )
        pending = Subscriptions.corruptPendingAfter(
            pending, "subscriptions.json.bak", copied = true,
        )
        assertEquals(setOf("subscriptions.json"), pending)
        assertEquals(
            setOf("saved_exits.json"),
            SavedExits.corruptPendingAfter(
                setOf("saved_exits.json", "saved_exits.json.bak"),
                "saved_exits.json.bak", copied = true,
            ),
        )
    }

    @Test
    fun newerVersionStoreIsNamedForPreservation() {
        assertTrue(Subscriptions.storedVersionNewer(2))
        assertTrue(SavedExits.storedVersionNewer(3.0))
        assertFalse(Subscriptions.storedVersionNewer(1))
        assertFalse(Subscriptions.storedVersionNewer("2"))
        assertFalse(Subscriptions.storedVersionNewer(null))
        // The head probe reads the writer shape, version
        // first, without parsing the whole backup.
        assertTrue(
            Subscriptions.newerVersionInHead(
                "{\"version\":2,\"entries\":[]}",
            ),
        )
        assertFalse(
            SavedExits.newerVersionInHead(
                "{\"version\": 1, \"saved\":[]}",
            ),
        )
        assertFalse(Subscriptions.newerVersionInHead("not json"))
    }

    @Test
    fun brokenAnnouncementsFetchIsRefusedWhole() {
        // Wrong shape and unparseable bodies are broken: the
        // caller keeps the standing cache.
        assertNull(Announcements.parseFetched("not json"))
        assertNull(Announcements.parseFetched("{\"other\":[]}"))
        assertNull(Announcements.parseFetched("{\"announcements\":{}}"))
        // Entries present, none parseable: broken, not empty.
        assertNull(
            Announcements.parseFetched(
                "{\"announcements\":[{\"id\":\"x\"}]}",
            ),
        )
        // A well-shaped empty list stands: every plain entry
        // retired on purpose.
        assertEquals(
            emptyList<Any>(),
            Announcements.parseFetched("{\"announcements\":[]}"),
        )
    }

    @Test
    fun announcementsCapKeepsNewestReachable() {
        val body = buildString {
            append("{\"announcements\":[")
            for (i in 1..25) {
                if (i > 1) append(",")
                append(
                    "{\"id\":\"e$i\",\"body_en\":\"body $i\"}",
                )
            }
            append("]}")
        }
        val parsed = Announcements.parseFetched(body)!!
        assertEquals(20, parsed.size)
        assertEquals("e6", parsed.first().id)
        assertEquals("e25", parsed.last().id)
    }

    @Test
    fun announcementsJsonNullIsNeverTheWordNull() {
        val parsed = Announcements.parseFetched(
            "{\"announcements\":[{" +
                "\"id\":\"a1\",\"title_en\":null," +
                "\"body_en\":null,\"body_fa\":\"matn\"," +
                "\"link_url\":null,\"expires_at\":null," +
                "\"min_version\":null}]}",
        )!!
        assertEquals(1, parsed.size)
        assertEquals("", parsed[0].titleEn)
        assertEquals("", parsed[0].bodyEn)
        assertEquals("matn", parsed[0].body("en"))
        assertEquals("", parsed[0].linkUrl)
        assertNull(parsed[0].expiresAtMs)
        assertEquals("", parsed[0].minVersion)
        // A null id is no id, never an entry named null.
        assertNull(
            Announcements.parseFetched(
                "{\"announcements\":[{\"id\":null,\"body_en\":\"x\"}]}",
            ),
        )
    }

    @Test
    fun orphanStagedGeoFilesSweepOnlyWhenOld() {
        val old = 31L * 60 * 1000
        // Eleven minutes untouched can still be the first
        // file of a live three-file update set.
        val young = 11L * 60 * 1000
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
