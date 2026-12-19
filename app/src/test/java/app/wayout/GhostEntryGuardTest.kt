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
    fun unknownOutsideDefersNeverGhosts() {
        // Item 1: an outside witness that could not judge is
        // not evidence the outside road lives.
        assertEquals(
            GhostEntryGuard.Verdict.DEFER,
            GhostEntryGuard.classify(true, 0, false, GhostEntryGuard.Outside.UNKNOWN),
        )
        // A slow answer is still an answer.
        assertEquals(
            GhostEntryGuard.Verdict.GHOST,
            GhostEntryGuard.classify(true, 0, false, GhostEntryGuard.Outside.ONLINE_SLOW),
        )
    }

    @Test
    fun serveShapeNeedsClusterAndCountryRejectionsProveTraffic() {
        // Item 2: recovery/handover serve proof failure alone,
        // a refill under the cluster minimum, or no refill
        // (pinned, spares full) is never a ghost shape.
        assertFalse(GhostEntryGuard.serveStrongShape(0, 0, 0))
        assertFalse(GhostEntryGuard.serveStrongShape(4, 0, 0))
        assertTrue(GhostEntryGuard.serveStrongShape(5, 0, 0))
        assertTrue(GhostEntryGuard.serveStrongShape(8, 0, 0))
        // A country rejection answered the delay test: the
        // entry carried traffic, so the shape breaks and the
        // verdict is entry alive, beside added spares alike.
        assertEquals(1, GhostEntryGuard.serveProved(0, 1))
        assertFalse(GhostEntryGuard.serveStrongShape(8, 0, 1))
        assertFalse(GhostEntryGuard.serveStrongShape(8, 1, 0))
        assertEquals(
            GhostEntryGuard.Verdict.ENTRY_ALIVE,
            GhostEntryGuard.classify(
                GhostEntryGuard.serveStrongShape(8, 0, 1),
                GhostEntryGuard.serveProved(0, 1),
                entryWitness = false,
                outside = GhostEntryGuard.Outside.ONLINE,
            ),
        )
    }

    @Test
    fun evidenceMustStillStandAfterWitnesses() {
        // Item 5: combination, session, network and epoch are
        // bound before the witnesses; any move defers.
        val evidence = GhostEntryGuard.Evidence(
            combination = combo(),
            sessionGen = 7,
            networkKey = "net-a",
            ownershipEpoch = 3,
            strongZeroShape = true,
            proved = 0,
        )
        fun bound(
            current: GhostEntryGuard.Combination? = combo(),
            gen: Int = 7,
            key: String? = "net-a",
            epoch: Int = 3,
            alive: Boolean = true,
            down: Boolean = false,
        ) = evidence.stillBound(current, gen, key, epoch, alive, down)
        assertTrue(bound())
        assertFalse(bound(current = combo(peer = "162.159.199.1:443")))
        assertFalse(bound(current = combo(carrier = "h2", sni = "grok.com")))
        assertFalse(bound(current = null))
        assertFalse(bound(gen = 8))
        assertFalse(bound(key = "net-b"))
        assertFalse(bound(key = null))
        assertFalse(bound(epoch = 4))
        assertFalse(bound(alive = false))
        assertFalse(bound(down = true))
    }

    @Test
    fun outsideWaitPreservesAvoidanceAndRecorded() {
        // Item 6: waiting out a dead outside road erases
        // nothing, so recovery cannot retry the remembered
        // ghost or record it as a second incident.
        val first = GhostEntryGuard.Incident.EMPTY.condemn(combo())!!
        assertTrue(first.firstRecord)
        val afterWait = first.incident.afterOutsideWait()
        assertEquals(first.incident, afterWait)
        assertFalse(
            GhostEntryGuard.allowedPeers(
                afterWait.avoidance, "h3-stun", listOf("162.159.198.2:443"),
            ).isNotEmpty(),
        )
        val again = afterWait.condemn(combo())!!
        assertFalse(again.firstRecord)
        // Avoidance only grows across the wait.
        assertTrue(again.incident.avoidance.exact.containsAll(first.incident.avoidance.exact))
    }

    @Test
    fun condemnationBudgetIsSharedAcrossPhases() {
        // Item 7: list, selection, recovery and handover draw
        // one incident budget; phase rounds cannot stack past
        // the total, and an outside wait does not refill it.
        var incident = GhostEntryGuard.Incident.EMPTY
        val phases = listOf("list", "selection", "recovery", "handover", "watcher", "teardown")
        for ((index, _) in phases.withIndex()) {
            val outcome = incident.condemn(
                combo(peer = "162.159.198.${index + 2}:443", pinned = index % 2 == 0),
            )
            assertTrue(outcome != null)
            incident = outcome!!.incident
            if (index == 2) incident = incident.afterOutsideWait()
        }
        assertEquals(
            GhostEntryGuard.MAX_CONDEMNATIONS_PER_INCIDENT, incident.condemnations,
        )
        assertTrue(incident.budgetSpent)
        assertEquals(null, incident.condemn(combo(peer = "162.159.199.9:443")))
        assertEquals(
            null,
            incident.afterOutsideWait().condemn(combo(peer = "162.159.199.9:443")),
        )
    }

    @Test
    fun replayRememberedGhostCondemnsExactAndRecurrenceDemotes() {
        // (a) Remembered h3/chatgpt/firefox greeted and its
        // exitloc answered, then 8 distinct exits proved none,
        // the entry witness timed out on every host and the
        // outside road lived. Handshake and exitloc are not
        // data-plane proof; the exact peer is condemned and
        // the next start cannot pin it again.
        val remembered = combo(
            sni = "chatgpt.com", peer = "162.159.198.2:443", pinned = true,
        )
        assertFalse(GhostEntryGuard.dataPlaneProved(receivedBytes = 0, provedCandidates = 0))
        assertFalse(GhostEntryGuard.dataPlaneProved(receivedBytes = 512, provedCandidates = 0))
        val verdict = GhostEntryGuard.classify(
            strongZeroShape = GhostEntryGuard.clusterShape(8, 0),
            proved = 0,
            entryWitness = false,
            outside = GhostEntryGuard.Outside.ONLINE,
        )
        assertEquals(GhostEntryGuard.Verdict.GHOST, verdict)
        val incident = GhostEntryGuard.Incident.EMPTY.condemn(remembered)!!.incident
        assertEquals(
            GhostEntryGuard.RoadClass.ENTRY_COMBINATION_GHOST,
            GhostEntryGuard.roadClass(verdict, incident.avoidance, incident.condemnations),
        )
        assertTrue(
            GhostEntryGuard.allowedPeers(
                incident.avoidance, "h3-stun",
                listOf("162.159.198.2:443", "162.159.199.1:443"),
            ) == listOf("162.159.199.1:443"),
        )
        // Recurrence in a second separate incident demotes
        // the pinned lead and the name; the record and the
        // proven list are kept, scan goes first.
        val now = 1_000_000_000L
        val first = GhostEntryGuard.MemoryEvidence.recordGhost(null, remembered, now)
        assertFalse(first.peerDemoted(now))
        val second = GhostEntryGuard.MemoryEvidence.recordGhost(
            first, remembered, now + 60_000L,
        )
        assertTrue(second.peerDemoted(now + 60_000L))
        assertTrue(second.nameDemoted(now + 60_000L))
        val proven = listOf("162.159.198.2:443", "162.159.199.1:443")
        assertEquals(
            listOf("162.159.199.1:443"), second.leadPeers(proven, now + 60_000L),
        )
        assertEquals(2, proven.size)
        assertEquals("162.159.198.2:443", second.peer)
    }

    @Test
    fun replayOutsideDeadOrUnknownWaitsOrDefersNoRecord() {
        // (b) Dead outside road waits, unknown defers; neither
        // condemns nor records persistent evidence.
        val dead = GhostEntryGuard.classify(
            true, 0, false, GhostEntryGuard.Outside.DEAD,
        )
        assertEquals(GhostEntryGuard.Verdict.WAIT_OUTSIDE, dead)
        assertEquals(
            GhostEntryGuard.RoadClass.USER_NETWORK_DEAD,
            GhostEntryGuard.roadClass(dead),
        )
        val unknown = GhostEntryGuard.classify(
            true, 0, false, GhostEntryGuard.Outside.UNKNOWN,
        )
        assertEquals(GhostEntryGuard.Verdict.DEFER, unknown)
        assertEquals(
            GhostEntryGuard.RoadClass.USER_NETWORK_UNKNOWN,
            GhostEntryGuard.roadClass(unknown),
        )
        val incident = GhostEntryGuard.Incident.EMPTY
        assertTrue(incident.recorded.isEmpty())
        assertTrue(incident.avoidance.isEmpty)
        assertEquals(0, incident.condemnations)
    }

    @Test
    fun replayEntryCrossesExitsZeroPoolSuspect() {
        // (c) Entry witness crosses but exits prove none: the
        // pool is suspect, no combination is condemned.
        val verdict = GhostEntryGuard.classify(
            strongZeroShape = GhostEntryGuard.clusterShape(8, 0),
            proved = 0,
            entryWitness = true,
            outside = GhostEntryGuard.Outside.ONLINE,
        )
        assertEquals(GhostEntryGuard.Verdict.ENTRY_ALIVE, verdict)
        assertEquals(
            GhostEntryGuard.RoadClass.EXIT_POOL_SUSPECT,
            GhostEntryGuard.roadClass(verdict),
        )
    }

    @Test
    fun replayAllCarriersGhostOutsideAliveIsCloudflareJam() {
        // (d) The bounded escape ghosts on both carriers and
        // several names while the outside road lives: the
        // road toward Cloudflare is jammed. Jam waits are
        // bounded and avoidance never shrinks, so memory is
        // not cycled and restarts are not endless.
        var incident = GhostEntryGuard.Incident.EMPTY
        val ghosts = listOf(
            combo(carrier = "h3-stun", sni = "chatgpt.com", pinned = false),
            combo(carrier = "h2", sni = "grok.com", pinned = false),
            combo(carrier = "h3-stun", sni = "www.chess.com", pinned = false),
            combo(carrier = "h2", sni = "chatgpt.com", pinned = false),
            combo(
                carrier = "h3-stun", sni = "grok.com",
                fingerprint = "chrome", pinned = false,
            ),
            combo(
                carrier = "h2", sni = "www.chess.com",
                fingerprint = "chrome", pinned = false,
            ),
        )
        for (ghost in ghosts) {
            incident = incident.condemn(ghost)!!.incident
        }
        assertTrue(
            GhostEntryGuard.isCloudflareRoadJam(
                incident.avoidance, incident.condemnations,
            ),
        )
        assertEquals(
            GhostEntryGuard.RoadClass.CLOUDFLARE_ROAD_JAM,
            GhostEntryGuard.roadClass(
                GhostEntryGuard.Verdict.GHOST,
                incident.avoidance, incident.condemnations,
            ),
        )
        // One carrier alone is a combination, not a jam.
        assertFalse(
            GhostEntryGuard.isCloudflareRoadJam(
                GhostEntryGuard.condemn(
                    GhostEntryGuard.Avoidance.EMPTY, ghosts[0],
                ).first,
                GhostEntryGuard.MAX_CONDEMNATIONS_PER_INCIDENT,
            ),
        )
        val wait1 = incident.noteJamWait()!!
        val wait2 = wait1.noteJamWait()!!
        assertEquals(null, wait2.noteJamWait())
        assertEquals(incident.avoidance, wait2.avoidance)
        assertEquals(null, wait2.condemn(combo()))
    }

    @Test
    fun replayRxSuccessClearsAndDecayRestoresLead() {
        // (e) RX bulk proof clears the record and memory
        // leads again; without recurrence, evidence decays
        // one step per week and demotion lifts, record kept.
        val now = 2_000_000_000L
        val remembered = combo(sni = "chatgpt.com")
        var evidence = GhostEntryGuard.MemoryEvidence.recordGhost(null, remembered, now)
        evidence = GhostEntryGuard.MemoryEvidence.recordGhost(evidence, remembered, now)
        assertTrue(evidence.peerDemoted(now))
        assertTrue(GhostEntryGuard.dataPlaneProved(4096, 0))
        assertEquals(null, evidence.clearedByRx())
        val week = GhostEntryGuard.MEMORY_DECAY_MS
        assertFalse(evidence.peerDemoted(now + week + 1))
        assertEquals(1, evidence.effectiveIncidents(now + week + 1))
        assertEquals(0, evidence.effectiveIncidents(now + 2 * week + 1))
        assertEquals("162.159.198.2:443", evidence.peer)
        // Recurrence of the name on a fresh peer teaches the
        // name even though the exact peer is new, and counts
        // stay bounded under repeated incidents.
        var nameEvidence = GhostEntryGuard.MemoryEvidence.recordGhost(
            null, remembered, now,
        )
        nameEvidence = GhostEntryGuard.MemoryEvidence.recordGhost(
            nameEvidence, combo(sni = "chatgpt.com", peer = "162.159.199.1:443"), now,
        )
        assertEquals(1, nameEvidence.incidents)
        assertEquals(2, nameEvidence.nameIncidents)
        assertFalse(nameEvidence.peerDemoted(now))
        assertTrue(nameEvidence.nameDemoted(now))
        repeat(6) {
            nameEvidence = GhostEntryGuard.MemoryEvidence.recordGhost(
                nameEvidence, combo(sni = "chatgpt.com", peer = "162.159.199.1:443"), now,
            )
        }
        assertEquals(GhostEntryGuard.MAX_MEMORY_INCIDENTS, nameEvidence.incidents)
        assertEquals(GhostEntryGuard.MAX_MEMORY_INCIDENTS, nameEvidence.nameIncidents)
    }

    @Test
    fun persistentDemotionNeedsTwoSeparateIncidents() {
        assertFalse(GhostEntryGuard.shouldDemotePeer(0))
        assertFalse(GhostEntryGuard.shouldDemotePeer(1))
        assertTrue(GhostEntryGuard.shouldDemotePeer(2))
        assertTrue(GhostEntryGuard.shouldDemotePeer(3))
    }
}
