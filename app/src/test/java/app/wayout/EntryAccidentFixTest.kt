// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.AetherSupervisor
import app.wayout.engine.AetherSupervisor.Carrier
import app.wayout.engine.AetherSupervisor.RouteGateScope
import app.wayout.engine.GhostEntryGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Audit accident fixes 2, 3, 7 and 8 (2026-12-31):
 * a ghost-condemned preferred MASQUE road no longer
 * leads its next same-carrier combination ahead of the
 * escape carrier, while preference still leads fresh
 * starts; a WireGuard ghost escape aims at the last
 * proven MASQUE carrier instead of hardcoded h2, with
 * h2 fallback when none proved; each carrier's quick
 * rotation walks its own learned fingerprint order;
 * and the forced-family route gate reads the pinned
 * upstream road, not every network on the device.
 */
class EntryAccidentFixTest {

    private fun source(path: String): String {
        val candidates = listOf(
            File("app/src/main/java/app/wayout/$path"),
            File("src/main/java/app/wayout/$path"),
            File("../app/src/main/java/app/wayout/$path"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("source not found: $path")
    }

    private fun lead(
        preferred: Carrier? = null,
        escape: Carrier? = null,
        condemned: Carrier? = null,
        lastMasque: Carrier? = null,
        parityEven: Boolean = true,
    ): Carrier = AetherSupervisor.masqueLeadCarrier(
        preferredCarrier = preferred,
        escapeLeadCarrier = escape,
        condemnedCarrier = condemned,
        lastMasqueCarrier = lastMasque,
        parityEven = parityEven,
    )

    // Fix 2: preferred MASQUE against ghost escape.

    @Test
    fun preferredMasqueLeadsFreshStart() {
        assertEquals(Carrier.H2, lead(preferred = Carrier.H2))
        assertEquals(
            Carrier.H3_STUN,
            lead(preferred = Carrier.H3_STUN, lastMasque = Carrier.H2),
        )
        assertTrue(
            AetherSupervisor.preferredLeadBlockFirst(
                Carrier.H2, null, null,
            ),
        )
    }

    @Test
    fun ghostEscapeOutranksCondemnedPreferredRoad() {
        // Preferred h2 ghosted, name condemned, escape
        // aimed at h3: h3 leads, and the preferred h2
        // block does not run whole ahead of it.
        assertEquals(
            Carrier.H3_STUN,
            lead(preferred = Carrier.H2, escape = Carrier.H3_STUN),
        )
        assertFalse(
            AetherSupervisor.preferredLeadBlockFirst(
                Carrier.H2, Carrier.H3_STUN, null,
            ),
        )
        assertEquals(
            Carrier.H2,
            lead(preferred = Carrier.H3_STUN, escape = Carrier.H2),
        )
        assertFalse(
            AetherSupervisor.preferredLeadBlockFirst(
                Carrier.H3_STUN, Carrier.H2, null,
            ),
        )
    }

    @Test
    fun condemnedPreferredRoadFlipsWithoutEscapeLead() {
        assertEquals(
            Carrier.H3_STUN,
            lead(preferred = Carrier.H2, condemned = Carrier.H2),
        )
        assertFalse(
            AetherSupervisor.preferredLeadBlockFirst(
                Carrier.H2, null, Carrier.H2,
            ),
        )
        // A condemned other carrier does not demote the
        // preferred road on a fresh start.
        assertEquals(
            Carrier.H2,
            lead(preferred = Carrier.H2, condemned = Carrier.H3_STUN),
        )
        assertTrue(
            AetherSupervisor.preferredLeadBlockFirst(
                Carrier.H2, null, Carrier.H3_STUN,
            ),
        )
    }

    @Test
    fun sameCarrierPeerEscapeKeepsPreferredBlock() {
        // Peer escape keeps the ghost carrier first by
        // standing rule; aimed back at the preferred
        // carrier it is progression, not condemnation of
        // the road.
        assertEquals(
            Carrier.H2,
            lead(preferred = Carrier.H2, escape = Carrier.H2),
        )
        assertTrue(
            AetherSupervisor.preferredLeadBlockFirst(
                Carrier.H2, Carrier.H2, null,
            ),
        )
    }

    @Test
    fun standingOrderUnchangedWithoutPreference() {
        assertEquals(Carrier.H3_STUN, lead(escape = Carrier.H3_STUN))
        assertEquals(Carrier.H3_STUN, lead(condemned = Carrier.H2))
        assertEquals(Carrier.H2, lead(condemned = Carrier.H3_STUN))
        assertEquals(
            Carrier.H3_STUN,
            lead(lastMasque = Carrier.H3_STUN, parityEven = true),
        )
        assertEquals(Carrier.H2, lead(parityEven = true))
        assertEquals(Carrier.H3_STUN, lead(parityEven = false))
        // Preferred WireGuard is the WireGuard lead
        // decision's road; the MASQUE fallback order
        // behind it stays evidence and parity.
        assertEquals(
            Carrier.H3_STUN,
            lead(preferred = Carrier.WG, parityEven = false),
        )
        assertFalse(
            AetherSupervisor.preferredLeadBlockFirst(
                Carrier.WG, null, null,
            ),
        )
    }

    // Fix 3: WireGuard ghost escape aim.

    private fun avoidanceOf(
        vararg combos: GhostEntryGuard.Combination,
    ): GhostEntryGuard.Avoidance {
        var avoidance = GhostEntryGuard.Avoidance.EMPTY
        for (combo in combos) {
            avoidance = GhostEntryGuard.condemn(avoidance, combo).first
        }
        return avoidance
    }

    private fun wgGhost(family: String = "v6") = GhostEntryGuard.Combination(
        carrier = Carrier.WG.type, sni = "", fingerprint = "",
        peer = null, pinnedPeer = false, family = family,
    )

    @Test
    fun wireGuardGhostEscapeAimsAtLastProvenMasque() {
        val avoidance = avoidanceOf(wgGhost())
        assertEquals(
            Carrier.H3_STUN,
            AetherSupervisor.effectiveEscapeLeadCarrier(
                Carrier.H2, avoidance, Carrier.H3_STUN,
            ),
        )
        assertEquals(
            Carrier.H2,
            AetherSupervisor.effectiveEscapeLeadCarrier(
                Carrier.H2, avoidance, Carrier.H2,
            ),
        )
        // No MASQUE road ever proved here: h2 fallback.
        assertEquals(
            Carrier.H2,
            AetherSupervisor.effectiveEscapeLeadCarrier(
                Carrier.H2, avoidance, null,
            ),
        )
    }

    @Test
    fun masqueGhostAimNeverReaimed() {
        // An h3 name ghost flips to h2 by evidence; the
        // learned MASQUE carrier must not send the escape
        // back onto the condemned h3 road.
        val h3Ghost = GhostEntryGuard.Combination(
            carrier = Carrier.H3_STUN.type, sni = "chatgpt.com",
            fingerprint = "chrome", peer = null, pinnedPeer = false,
        )
        assertEquals(
            Carrier.H2,
            AetherSupervisor.effectiveEscapeLeadCarrier(
                Carrier.H2, avoidanceOf(h3Ghost), Carrier.H3_STUN,
            ),
        )
        // WireGuard and MASQUE ghosts in one incident:
        // the standing aim may be the MASQUE ghost's own
        // flip, so it stands unguessed.
        assertEquals(
            Carrier.H2,
            AetherSupervisor.effectiveEscapeLeadCarrier(
                Carrier.H2,
                avoidanceOf(wgGhost(), h3Ghost),
                Carrier.H3_STUN,
            ),
        )
        // Aims other than the hardcoded h2 stand as sent.
        assertEquals(
            Carrier.H3_STUN,
            AetherSupervisor.effectiveEscapeLeadCarrier(
                Carrier.H3_STUN, avoidanceOf(wgGhost()), Carrier.H2,
            ),
        )
        assertEquals(
            Carrier.WG,
            AetherSupervisor.effectiveEscapeLeadCarrier(
                Carrier.WG, avoidanceOf(wgGhost()), Carrier.H3_STUN,
            ),
        )
        assertEquals(
            null,
            AetherSupervisor.effectiveEscapeLeadCarrier(
                null, avoidanceOf(wgGhost()), Carrier.H3_STUN,
            ),
        )
    }

    @Test
    fun lastProvenMasqueSurvivesWireGuardWinner() {
        // Last carrier MASQUE names itself.
        assertEquals(
            Carrier.H3_STUN,
            AetherSupervisor.lastProvenMasqueCarrier(
                Carrier.H3_STUN, 200L, 100L,
            ),
        )
        // WireGuard proved after both: the MASQUE winner
        // committed most recently still names the road.
        assertEquals(
            Carrier.H3_STUN,
            AetherSupervisor.lastProvenMasqueCarrier(
                Carrier.WG, 100L, 200L,
            ),
        )
        assertEquals(
            Carrier.H2,
            AetherSupervisor.lastProvenMasqueCarrier(
                Carrier.WG, 200L, 100L,
            ),
        )
        // One winner, old-store zero stamp included.
        assertEquals(
            Carrier.H3_STUN,
            AetherSupervisor.lastProvenMasqueCarrier(
                Carrier.WG, null, 0L,
            ),
        )
        // None proved: null, and the escape falls to h2.
        assertEquals(
            null,
            AetherSupervisor.lastProvenMasqueCarrier(
                Carrier.WG, null, null,
            ),
        )
        assertEquals(
            null,
            AetherSupervisor.lastProvenMasqueCarrier(null, null, null),
        )
    }

    // Fix 7: per-carrier quick rotation order.

    @Test
    fun quickRotationWalksEachCarriersOwnOrder() {
        val leadOrder = listOf("chrome", "firefox", "safari")
        val otherOrder = listOf("safari", "chrome", "firefox")
        assertEquals(
            listOf(
                "chrome" to "safari",
                "firefox" to "chrome",
                "safari" to "firefox",
            ),
            AetherSupervisor.quickRotationFingerprints(
                leadOrder, otherOrder,
            ),
        )
        // Identical learned orders pair identically, the
        // standing shape when memory agrees.
        assertEquals(
            leadOrder.map { it to it },
            AetherSupervisor.quickRotationFingerprints(
                leadOrder, leadOrder,
            ),
        )
    }

    // Fix 8: route gate scope.

    @Test
    fun routeGateReadsPinnedUpstreamFirst() {
        assertEquals(
            RouteGateScope.PINNED_UPSTREAM,
            AetherSupervisor.routeGateScope(
                pinnedUpstreamPresent = true,
                activeNetworkPresent = true,
                activeNetworkNonVpn = false,
            ),
        )
        assertEquals(
            RouteGateScope.PINNED_UPSTREAM,
            AetherSupervisor.routeGateScope(
                pinnedUpstreamPresent = true,
                activeNetworkPresent = false,
                activeNetworkNonVpn = false,
            ),
        )
    }

    @Test
    fun routeGateFallsToDefaultNetworkWithoutPin() {
        assertEquals(
            RouteGateScope.ACTIVE_NETWORK,
            AetherSupervisor.routeGateScope(
                pinnedUpstreamPresent = false,
                activeNetworkPresent = true,
                activeNetworkNonVpn = true,
            ),
        )
        // Active network is a VPN whose upstream nobody
        // published, or no default stands: the old
        // all-networks read, never a closed gate on
        // missing information.
        assertEquals(
            RouteGateScope.ALL_NETWORKS,
            AetherSupervisor.routeGateScope(
                pinnedUpstreamPresent = false,
                activeNetworkPresent = true,
                activeNetworkNonVpn = false,
            ),
        )
        assertEquals(
            RouteGateScope.ALL_NETWORKS,
            AetherSupervisor.routeGateScope(
                pinnedUpstreamPresent = false,
                activeNetworkPresent = false,
                activeNetworkNonVpn = false,
            ),
        )
    }

    // Source pins: the decisions above are the ones the
    // plan actually runs, not a parallel copy.

    @Test
    fun planWiringPinned() {
        val supervisor = source("engine/AetherSupervisor.kt")
        // Fix 2: lead and preferred block both judge the
        // effective escape, and the block branch requires
        // preferredBlockFirst.
        assertTrue(
            supervisor.contains(
                "preferredCarrier != null && preferredBlockFirst -> {",
            ),
        )
        assertTrue(supervisor.contains("val leadCarrier = masqueLeadCarrier("))
        // Fix 3: the escape aim is re-aimed where the
        // learned store lives, before lead and WireGuard
        // decisions read it.
        assertTrue(
            supervisor.contains(
                "val effectiveEscapeLead = effectiveEscapeLeadCarrier(",
            ),
        )
        assertTrue(
            supervisor.indexOf("val effectiveEscapeLead") <
                supervisor.indexOf("val leadCarrier = masqueLeadCarrier("),
        )
        // Fix 7: quick rotation pairs per-carrier orders
        // and the other carrier plans its own fingerprint.
        assertTrue(
            supervisor.contains(
                "quickRotationFingerprints(\n" +
                    "                fingerprintsFor(leadCarrier),\n" +
                    "                fingerprintsFor(otherCarrier),",
            ),
        )
        assertTrue(
            supervisor.contains(
                "otherCarrier, otherFingerprint, snisB[i],",
            ),
        )
        // Fix 8: the gate walks the scoped networks, the
        // pin seam stands for the service to publish, and
        // the plan log names the scope that judged it.
        assertTrue(
            supervisor.contains("var pinnedUpstreamNetwork: Network? = null"),
        )
        assertTrue(
            supervisor.contains(
                "RouteGateScope.PINNED_UPSTREAM -> listOfNotNull(pinned)",
            ),
        )
        assertTrue(
            supervisor.contains(
                "\"routeGateScope\" to routeGateScopeUsed.name.lowercase()",
            ),
        )
    }
}
