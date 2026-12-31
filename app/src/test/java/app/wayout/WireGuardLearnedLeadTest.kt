// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.AetherSupervisor
import app.wayout.engine.AetherSupervisor.Carrier
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Learned WireGuard road (Arman's order 2026-12-31): a
 * WireGuard road that committed under the same 4096
 * received-bytes gate leads the next automatic start on
 * the same network, never overrides an explicit preferred
 * MASQUE protocol, an escape lead, a condemned restart or
 * a gaming candidate tournament, and falls through to the
 * MASQUE order on failure with memory intact. The store
 * shape already carried the wg winner and last carrier;
 * old stores without a wg object load unchanged.
 */
class WireGuardLearnedLeadTest {

    private fun source(path: String): String {
        val candidates = listOf(
            File("app/src/main/java/app/wayout/$path"),
            File("src/main/java/app/wayout/$path"),
            File("../app/src/main/java/app/wayout/$path"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("source not found: $path")
    }

    private fun decision(
        preferred: Carrier? = null,
        escape: Carrier? = null,
        forget: Boolean = false,
        candidateOnly: Carrier? = null,
        last: Carrier? = Carrier.WG,
        winner: Boolean = true,
        demotedBoth: Boolean = false,
    ): Boolean = AetherSupervisor.wireGuardLeadDecision(
        preferredCarrier = preferred,
        escapeLeadCarrier = escape,
        forgetRememberedGateway = forget,
        candidateOnlyCarrier = candidateOnly,
        lastCarrier = last,
        hasWireGuardWinner = winner,
        wireGuardDemotedBothFamilies = demotedBoth,
    )

    @Test
    fun learnedWireGuardLeadsAutomatic() {
        assertTrue(decision())
    }

    @Test
    fun explicitPreferredMasqueStillLeads() {
        assertFalse(decision(preferred = Carrier.H2))
        assertFalse(decision(preferred = Carrier.H3_STUN))
    }

    @Test
    fun explicitPreferredWireGuardLeadsWithoutMemory() {
        assertTrue(
            decision(
                preferred = Carrier.WG, last = Carrier.H2,
                winner = false,
            ),
        )
    }

    @Test
    fun escapeAndCondemnedRestartOutrankLearnedLead() {
        assertFalse(decision(escape = Carrier.H2))
        assertFalse(decision(escape = Carrier.H3_STUN))
        assertFalse(decision(forget = true))
    }

    @Test
    fun gamingCandidateTournamentUnchanged() {
        assertFalse(decision(candidateOnly = Carrier.WG))
        assertFalse(decision(candidateOnly = Carrier.H2))
    }

    @Test
    fun noWinnerOrMasqueLastCarrierDoesNotLead() {
        assertFalse(decision(winner = false))
        assertFalse(decision(last = Carrier.H2))
        assertFalse(decision(last = Carrier.H3_STUN))
        assertFalse(decision(last = null))
    }

    @Test
    fun ghostDemotedBothFamiliesDoesNotInsist() {
        assertFalse(decision(demotedBoth = true))
    }

    @Test
    fun commitGateAndStoreShapePinned() {
        val supervisor = source("engine/AetherSupervisor.kt")
        // Same RX gate for every carrier, WireGuard included:
        // greeting holds the winner pending, commit needs
        // 4096 received bytes, save stamps the carrier.
        assertTrue(supervisor.contains("if (delta < RX_GATE_BYTES) return"))
        assertTrue(supervisor.contains("pendingWinner = PendingWinner("))
        assertTrue(supervisor.contains("entry.put(\"carrier\", carrier.type)"))
        assertTrue(supervisor.contains("preserved.put(\"wg\", winnerObj)"))
        // Migration: a store without a wg object reads as no
        // WireGuard winner, never a crash or a data clear.
        assertTrue(
            supervisor.contains(
                "val wg = parseWgWinner(entry.optJSONObject(\"wg\"))",
            ),
        )
        // Network separation: winners live under the network
        // key, one entry per network.
        assertTrue(supervisor.contains("root.put(key, entry)"))
        assertTrue(
            supervisor.contains(
                "val entry = root.optJSONObject(key) ?: return null",
            ),
        )
    }

    @Test
    fun fallthroughOrderPinned() {
        val supervisor = source("engine/AetherSupervisor.kt")
        // WireGuard lead branch: capped WireGuard first, then
        // the MASQUE lead and quick rotation, forced family,
        // deduplicated WireGuard, deep MASQUE. Failure falls
        // through, no loop, memory never deleted by a start.
        val branch = supervisor.substringAfter("wireGuardLeads -> {")
        assertTrue(
            branch.indexOf("addWireGuard(WG_PREFERRED_BUDGET_MS)") <
                branch.indexOf("addMasqueLeadQuick()"),
        )
        assertTrue(
            branch.indexOf("addMasqueLeadQuick()") <
                branch.indexOf("addDeepMasque()"),
        )
        assertTrue(
            supervisor.contains(
                "\"learnedWireGuardLead\" to learnedWireGuardLead.toString()",
            ),
        )
        // QUIC v2 opener rides the same batch: h3 auto, no
        // quic-v2-only spawn, no --no-quic-v2 anywhere.
        assertTrue(
            supervisor.contains("addAll(listOf(\"--opener\", \"auto\"))"),
        )
        assertFalse(supervisor.contains("\"--opener\", \"stun\""))
        assertFalse(supervisor.contains("--no-quic-v2"))
        assertTrue(supervisor.contains("\"opener-auto,\""))
    }
}
