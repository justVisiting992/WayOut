// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.Subscriptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Openable subscription detail: every contained config stands
 * as its own row in stored order, distinct, name cleaned and
 * endpoint masked, so each one is selectable solely and no
 * raw link or full endpoint reaches the screen.
 */
class SubscriptionsDetailTest {

    private val first =
        "vless://123e4567-e89b-12d3-a456-426614174000@example.com:443#First%20One"
    private val second =
        "trojan://secret@203.0.113.7:8443#Second"

    @Test
    fun everyContainedConfigIsARowInStoredOrder() {
        val rows = Subscriptions.configRows(listOf(first, second))
        assertEquals(2, rows.size)
        assertEquals(first, rows[0].raw)
        assertEquals("First One", rows[0].name)
        assertEquals(second, rows[1].raw)
        assertEquals("Second", rows[1].name)
    }

    @Test
    fun duplicatesAndJunkDropOut() {
        val rows = Subscriptions.configRows(
            listOf(first, first, "not a config", second),
        )
        assertEquals(listOf(first, second), rows.map { it.raw })
    }

    @Test
    fun detailMasksEndpointAndNeverCarriesRaw() {
        val rows = Subscriptions.configRows(listOf(first, second))
        assertEquals("VLESS · example.*** : 443", rows[0].detail)
        // Stronger mask: only the first label or octet
        // stands, the rest of the endpoint is masked whole.
        assertEquals("TROJAN · 203.*** : 8443", rows[1].detail)
        for (row in rows) {
            assertFalse(row.detail.contains("secret"))
            assertFalse(row.name.contains("://"))
        }
    }

    @Test
    fun everyConfigInALargeSubscriptionKeepsItsOwnRowAndName() {
        // Past one detail page of 200: every config stands
        // as its own selectable row in stored order with its
        // own name, so Show more reaches all of them and no
        // tail config is silently unselectable.
        val raws = (1..450).map { n ->
            "vless://123e4567-e89b-12d3-a456-426614174000" +
                "@host$n.example.com:443#Config%20$n"
        }
        val rows = Subscriptions.configRows(raws)
        assertEquals(450, rows.size)
        assertEquals(raws, rows.map { it.raw })
        assertEquals("Config 1", rows.first().name)
        assertEquals("Config 450", rows.last().name)
    }

    @Test
    fun unnamedConfigGetsProtocolAndServerName() {
        val raw = "vless://123e4567-e89b-12d3-a456-426614174000@example.com:443"
        val rows = Subscriptions.configRows(listOf(raw))
        assertEquals(1, rows.size)
        // The default name carries the masked endpoint,
        // never the whole server.
        assertEquals("vless example.*** : 443", rows[0].name)
    }
}
