package app.wayout

import app.wayout.engine.GhostEntryGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GhostEntryGuardTest {

    private fun combo(
        carrier: String = "h3-stun",
        sni: String = "www.chess.com",
        fingerprint: String = "firefox",
        peer: String? = "162.159.198.2:443",
        pinned: Boolean = true,
    ) = GhostEntryGuard.Combination(carrier, sni, fingerprint, peer, pinned)

    @Test
    fun ghostNeedsClusterEntryDeadAndOutsideAlive() {
        assertEquals(
            GhostEntryGuard.Verdict.GHOST,
            GhostEntryGuard.classify(
                strongZeroShape = GhostEntryGuard.clusterShape(8, 0),
                proved = 0,
                entryWitness = false,
                outside = GhostEntryGuard.Outside.ONLINE,
            ),
        )
        // Entry witness crossed: pool suspect, condemn nobody.
        assertEquals(
            GhostEntryGuard.Verdict.ENTRY_ALIVE,
            GhostEntryGuard.classify(true, 0, true, GhostEntryGuard.Outside.ONLINE),
        )
        // Outside dead too: wait, never condemn.
        assertEquals(
            GhostEntryGuard.Verdict.WAIT_OUTSIDE,
            GhostEntryGuard.classify(true, 0, false, GhostEntryGuard.Outside.DEAD),
        )
        // Busy gate and missing outside evidence defer.
        assertEquals(
            GhostEntryGuard.Verdict.DEFER,
            GhostEntryGuard.classify(true, 0, null, GhostEntryGuard.Outside.ONLINE),
        )
        assertEquals(
            GhostEntryGuard.Verdict.DEFER,
            GhostEntryGuard.classify(true, 0, false, null),
        )
        // Under the cluster minimum, beside live serving, or
        // with a proved chain, there is no ghost verdict.
        assertFalse(GhostEntryGuard.clusterShape(4, 0))
        assertEquals(
            GhostEntryGuard.Verdict.NO_VERDICT,
            GhostEntryGuard.classify(true, 0, false, GhostEntryGuard.Outside.ONLINE, servingLive = true),
        )
        assertEquals(
            GhostEntryGuard.Verdict.ENTRY_ALIVE,
            GhostEntryGuard.classify(true, 1, false, GhostEntryGuard.Outside.ONLINE),
        )
    }

    @Test
    fun pinnedPeerGhostEscapesPeerFirstSameCarrier() {
        val (avoidance, lead) = GhostEntryGuard.condemn(
            GhostEntryGuard.Avoidance.EMPTY, combo(),
        )
        assertEquals(GhostEntryGuard.Lead.SAME_CARRIER, lead)
        // Same name still allowed: next proven peer, then scan.
        assertTrue(
            GhostEntryGuard.planAllowed(avoidance, "h3-stun", "www.chess.com", "firefox"),
        )
        assertEquals(
            listOf("162.159.199.1:443"),
            GhostEntryGuard.allowedPeers(
                avoidance, "h3-stun",
                listOf("162.159.198.2:443", "162.159.199.1:443"),
            ),
        )
        // The condemned peer is carrier-scoped, never global.
        assertEquals(
            listOf("162.159.198.2:443"),
            GhostEntryGuard.allowedPeers(
                avoidance, "h2", listOf("162.159.198.2:443"),
            ),
        )
    }

    @Test
    fun scanGhostCondemnsNameAndFlipsCarrier() {
        val (avoidance, lead) = GhostEntryGuard.condemn(
            GhostEntryGuard.Avoidance.EMPTY,
            combo(peer = "162.159.199.2:8095", pinned = false),
        )
        assertEquals(GhostEntryGuard.Lead.OTHER_CARRIER, lead)
        assertFalse(
            GhostEntryGuard.planAllowed(avoidance, "h3-stun", "www.chess.com", "firefox"),
        )
        // Next SNI and other carrier remain open: progression.
        assertTrue(
            GhostEntryGuard.planAllowed(avoidance, "h3-stun", "grok.com", "firefox"),
        )
        assertTrue(
            GhostEntryGuard.planAllowed(avoidance, "h2", "grok.com", "firefox"),
        )
    }

    @Test
    fun secondPinnedPeerGhostCondemnsName() {
        val (first, _) = GhostEntryGuard.condemn(
            GhostEntryGuard.Avoidance.EMPTY, combo(),
        )
        val (second, lead) = GhostEntryGuard.condemn(
            first, combo(peer = "162.159.199.1:443"),
        )
        assertEquals(GhostEntryGuard.Lead.OTHER_CARRIER, lead)
        assertFalse(
            GhostEntryGuard.planAllowed(second, "h3-stun", "www.chess.com", "firefox"),
        )
    }

    @Test
    fun escapeNeverOscillatesBack() {
        // The 2026-12-19 log shape: h3 peer, h2 peer, then
        // the old code returned to h3 remembered. Here each
        // ghost grows the set, so the third start cannot
        // lead with either condemned peer.
        var avoidance = GhostEntryGuard.Avoidance.EMPTY
        avoidance = GhostEntryGuard.condemn(avoidance, combo()).first
        avoidance = GhostEntryGuard.condemn(
            avoidance,
            combo(carrier = "h2", sni = "grok.com", peer = "162.159.198.1:443"),
        ).first
        assertTrue(
            GhostEntryGuard.allowedPeers(
                avoidance, "h3-stun", listOf("162.159.198.2:443"),
            ).isEmpty(),
        )
        assertTrue(
            GhostEntryGuard.allowedPeers(
                avoidance, "h2", listOf("162.159.198.1:443"),
            ).isEmpty(),
        )
        assertEquals(2, avoidance.exact.size)
    }

    @Test
    fun persistentDemotionNeedsTwoSeparateIncidents() {
        assertFalse(GhostEntryGuard.shouldDemotePeer(0))
        assertFalse(GhostEntryGuard.shouldDemotePeer(1))
        assertTrue(GhostEntryGuard.shouldDemotePeer(2))
        assertTrue(GhostEntryGuard.shouldDemotePeer(3))
    }
}
