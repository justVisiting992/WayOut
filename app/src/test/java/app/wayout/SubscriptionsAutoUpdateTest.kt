// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.Subscriptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PattNG subscription auto update: each link keeps its own
 * interval, 12 hours standing, due at lastUpdated plus
 * interval, never before.
 */
class SubscriptionsAutoUpdateTest {

    private val hour = 60L * 60 * 1000
    private val cap = 12 * hour
    private val now = 1_800_000_000_000L

    @Test
    fun defaultIntervalIsTwelveHours() {
        assertEquals(720L, Subscriptions.DEFAULT_UPDATE_INTERVAL_MINUTES)
    }

    @Test
    fun dueExactlyAtTwelveHoursNotBefore() {
        assertFalse(Subscriptions.isDue(now - 12 * hour + 1, 720, cap, now))
        assertTrue(Subscriptions.isDue(now - 12 * hour, 720, cap, now))
        assertTrue(Subscriptions.isDue(now - 13 * hour, 720, cap, now))
    }

    @Test
    fun neverFetchedAndFutureStampsAreDue() {
        assertTrue(Subscriptions.isDue(0L, 720, cap, now))
        assertTrue(Subscriptions.isDue(now + hour, 720, cap, now))
    }

    @Test
    fun shorterIntervalBindsAndLongerIsCapped() {
        assertTrue(Subscriptions.isDue(now - hour, 60, cap, now))
        assertFalse(Subscriptions.isDue(now - hour + 1, 60, cap, now))
        // A stored day-long interval still meets the 12 hour cap.
        assertTrue(Subscriptions.isDue(now - 12 * hour, 1440, cap, now))
    }

    @Test
    fun intervalFloorIsPattNgFifteenMinutes() {
        assertFalse(Subscriptions.isDue(now - 14 * 60_000L, 1, cap, now))
        assertTrue(Subscriptions.isDue(now - 15 * 60_000L, 1, cap, now))
    }
}
