// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.AetherSupervisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ghost recovery spawn shape (2026-12-24 audit): normal
 * connect and plain recovery keep the session road,
 * balanced scan plus quick-reconnect; ghost escape lead
 * attempts scan verified with no-quick-reconnect; deep
 * pass and pinned peers keep balanced session shape.
 * Selected dial corpse rotates at 10 s on lead pass only,
 * never before the connecting line and never after TLS.
 */
class EntrySpawnPolicyTest {

    private val policy = AetherSupervisor.EntrySpawnPolicy

    @Test
    fun normalConnectKeepsSessionShape() {
        assertEquals("balanced", policy.scanMode(false, false, 0, false))
        assertEquals(
            "--quick-reconnect", policy.reconnectFlag(false, false),
        )
    }

    @Test
    fun escapeLeadScansVerifiedWithoutQuickReconnect() {
        assertEquals("verified", policy.scanMode(true, true, 0, false))
        assertEquals(
            "--no-quick-reconnect", policy.reconnectFlag(true, false),
        )
    }

    @Test
    fun selectionRescanWithoutEscapeStaysBalanced() {
        assertEquals("balanced", policy.scanMode(true, false, 0, false))
        assertEquals(
            "--no-quick-reconnect", policy.reconnectFlag(true, false),
        )
    }

    @Test
    fun deepPassAndPinnedPeerKeepSessionShape() {
        assertEquals("balanced", policy.scanMode(true, true, 1, false))
        assertEquals("balanced", policy.scanMode(true, true, 0, true))
        assertEquals(
            "--quick-reconnect", policy.reconnectFlag(true, true),
        )
    }

    @Test
    fun selectedDialCorpseExpiresAtTenSecondsLeadOnly() {
        assertFalse(policy.selectedDialExpired(0L, false, 60_000L, 0))
        assertFalse(policy.selectedDialExpired(1_000L, false, 10_999L, 0))
        assertTrue(policy.selectedDialExpired(1_000L, false, 11_000L, 0))
        assertFalse(policy.selectedDialExpired(1_000L, true, 60_000L, 0))
        assertFalse(policy.selectedDialExpired(1_000L, false, 60_000L, 1))
    }
}
