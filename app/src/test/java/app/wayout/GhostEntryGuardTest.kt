// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.GhostEntryGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ghost entry guard invariants, the largest family here.
 * Verdict: a ghost needs all three legs together, a strong
 * zero cluster, the entry witness failing, and the outside
 * witness alive; unknown or dead outside defers or waits and
 * never condemns, and evidence must still stand after the
 * witnesses run. Escape: a pinned peer ghost escapes the
 * peer first on the same carrier, a scan ghost condemns the
 * name and flips carrier, and escape never oscillates back
 * to a condemned combination. Budget and memory: the
 * condemnation budget is shared across phases, duplicate
 * condemnation is idempotent and burns no budget, records
 * are bounded with the stalest evicted, demotion needs two
 * separate incidents, decay restores the lead, and an RX
 * proof clears only its matching record. Replay: a
 * remembered ghost condemns exactly, recurrence demotes,
 * dead or unknown outside waits with no record, an entry
 * that crosses blames the exit pool, and every carrier
 * ghosting with the outside alive reads as a Cloudflare
 * jam. Guards around selection: a condemned peer or name is
 * rejected at scan, core move, and flip, the watcher action
 * table holds per state, and a whole exhausted pool still
 * needs the strong shape before any verdict.
 */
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
        // Duplicate condemnation is idempotent: flagged,
        // avoidance and budget stand exactly as they were,
        // so the wait cannot burn a second condemnation
        // on the same exact combination.
        assertTrue(again.alreadyCondemned)
        assertEquals(afterWait, again.incident)
        assertEquals(1, again.incident.condemnations)
        assertEquals(first.lead, again.lead)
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
        // Demoted head peer scans first: no peer pins, the
        // next proven peer is not promoted into the lead.
        assertEquals(
            emptyList<String>(), second.leadPeers(proven, now + 60_000L),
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

    @Test
    fun duplicateCondemnIdempotentNeverBurnsBudgetOrJams() {
        // Both carriers condemned by name, one budget step
        // left: re-condemning an exact combination already
        // recorded changes nothing and cannot complete the
        // jam shape.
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
        )
        for (ghost in ghosts) incident = incident.condemn(ghost)!!.incident
        assertEquals(5, incident.condemnations)
        val duplicate = incident.condemn(ghosts[0])!!
        assertTrue(duplicate.alreadyCondemned)
        assertFalse(duplicate.firstRecord)
        assertEquals(incident, duplicate.incident)
        assertEquals(GhostEntryGuard.Lead.OTHER_CARRIER, duplicate.lead)
        assertFalse(
            GhostEntryGuard.isCloudflareRoadJam(
                duplicate.incident.avoidance, duplicate.incident.condemnations,
            ),
        )
        // A fresh combination still spends the last step,
        // and after that a duplicate still answers
        // idempotently instead of reading as budget spent,
        // while a new combination is refused.
        val spent = incident.condemn(
            combo(
                carrier = "h2", sni = "www.chess.com",
                fingerprint = "chrome", pinned = false,
            ),
        )!!.incident
        assertTrue(spent.budgetSpent)
        val lateDuplicate = spent.condemn(ghosts[1])!!
        assertTrue(lateDuplicate.alreadyCondemned)
        assertEquals(spent, lateDuplicate.incident)
        assertEquals(null, spent.condemn(combo(sni = "chess.com", pinned = false)))
        // First condemnation is never flagged duplicate.
        assertFalse(
            GhostEntryGuard.Incident.EMPTY.condemn(combo())!!.alreadyCondemned,
        )
    }

    @Test
    fun alternatingGhostsDemoteBothRecordsRetained() {
        // A B A B across two names: the single-record store
        // forgot each earlier ghost, so neither demoted.
        // The bounded list keeps both and both demote.
        val now = 3_000_000_000L
        val a = combo(sni = "chatgpt.com", peer = "162.159.198.2:443")
        val b = combo(
            carrier = "h3-stun", sni = "grok.com",
            fingerprint = "chrome", peer = "162.159.199.1:443",
        )
        var records = emptyList<GhostEntryGuard.MemoryEvidence>()
        for (ghost in listOf(a, b, a, b)) {
            records = GhostEntryGuard.MemoryEvidence.recordGhost(records, ghost, now)
        }
        assertEquals(2, records.size)
        val recordA = GhostEntryGuard.memoryRecord(
            records, a.sni, a.fingerprint, a.peer,
        )!!
        val recordB = GhostEntryGuard.memoryRecord(
            records, b.sni, b.fingerprint, b.peer,
        )!!
        assertEquals(2, recordA.incidents)
        assertEquals(2, recordB.incidents)
        assertTrue(recordA.peerDemoted(now))
        assertTrue(recordB.peerDemoted(now))
        assertTrue(GhostEntryGuard.nameDemoted(records, a.sni, a.fingerprint, now))
        assertTrue(GhostEntryGuard.nameDemoted(records, b.sni, b.fingerprint, now))
        assertEquals(
            setOf("162.159.198.2:443", "162.159.199.1:443"),
            GhostEntryGuard.demotedPeers(records, now),
        )
    }

    @Test
    fun sameNamePeersAndNullPeerNameOnlyRetained() {
        // Same name, two peers, then a scan ghost with no
        // revealed peer: three keyed records stand, the
        // name teaches from every incident, and only the
        // twice-ghosted peer demotes.
        val now = 3_100_000_000L
        val peerA = combo(sni = "chatgpt.com", peer = "162.159.198.2:443")
        val peerB = combo(sni = "chatgpt.com", peer = "162.159.199.1:443")
        val nameOnly = combo(sni = "chatgpt.com", peer = null, pinned = false)
        var records = emptyList<GhostEntryGuard.MemoryEvidence>()
        for (ghost in listOf(peerA, peerB, nameOnly, peerA)) {
            records = GhostEntryGuard.MemoryEvidence.recordGhost(records, ghost, now)
        }
        assertEquals(3, records.size)
        val recordA = GhostEntryGuard.memoryRecord(
            records, "chatgpt.com", "firefox", "162.159.198.2:443",
        )!!
        val recordB = GhostEntryGuard.memoryRecord(
            records, "chatgpt.com", "firefox", "162.159.199.1:443",
        )!!
        val recordNameOnly = GhostEntryGuard.memoryRecord(
            records, "chatgpt.com", "firefox", null,
        )!!
        assertEquals(2, recordA.incidents)
        assertEquals(1, recordB.incidents)
        assertEquals(1, recordNameOnly.incidents)
        assertEquals(4, recordA.nameIncidents)
        assertTrue(recordA.peerDemoted(now))
        assertFalse(recordB.peerDemoted(now))
        assertFalse(recordNameOnly.peerDemoted(now))
        assertTrue(GhostEntryGuard.nameDemoted(records, "chatgpt.com", "firefox", now))
        assertTrue(GhostEntryGuard.sniDemoted(records, "chatgpt.com", now))
        assertFalse(GhostEntryGuard.sniDemoted(records, "grok.com", now))
    }

    @Test
    fun decayAppliesBeforeIncrement() {
        // A demoted record left alone past its decay ghosts
        // again: it restarts from the decayed count, never
        // resurrects the old demotion in one incident.
        val now = 3_200_000_000L
        val week = GhostEntryGuard.MEMORY_DECAY_MS
        val ghost = combo(sni = "chatgpt.com")
        var records = GhostEntryGuard.MemoryEvidence.recordGhost(
            emptyList(), ghost, now,
        )
        records = GhostEntryGuard.MemoryEvidence.recordGhost(records, ghost, now)
        assertTrue(records.single().peerDemoted(now))
        // One week: effective 1, recurrence makes 2 again.
        val afterWeek = GhostEntryGuard.MemoryEvidence.recordGhost(
            records, ghost, now + week + 1,
        )
        assertEquals(2, afterWeek.single().incidents)
        assertEquals(2, afterWeek.single().nameIncidents)
        // Two weeks: effective 0, recurrence is a first
        // incident again and demotes nobody.
        val afterTwoWeeks = GhostEntryGuard.MemoryEvidence.recordGhost(
            records, ghost, now + 2 * week + 1,
        )
        assertEquals(1, afterTwoWeeks.single().incidents)
        assertEquals(1, afterTwoWeeks.single().nameIncidents)
        assertFalse(afterTwoWeeks.single().peerDemoted(now + 2 * week + 1))
        assertFalse(afterTwoWeeks.single().nameDemoted(now + 2 * week + 1))
    }

    @Test
    fun memoryRecordsBoundedStalestEvicted() {
        val now = 3_300_000_000L
        var records = emptyList<GhostEntryGuard.MemoryEvidence>()
        val snis = listOf(
            "chatgpt.com", "grok.com", "www.chess.com", "www.chatgpt.com",
            "chat.openai.com", "ws.chatgpt.com", "android.chat.openai.com",
            "chess.com",
        )
        for ((index, sni) in snis.withIndex()) {
            records = GhostEntryGuard.MemoryEvidence.recordGhost(
                records,
                combo(sni = sni, peer = "162.159.198.${index + 2}:443"),
                now + index,
            )
        }
        assertEquals(GhostEntryGuard.MAX_MEMORY_RECORDS, records.size)
        records = GhostEntryGuard.MemoryEvidence.recordGhost(
            records,
            combo(sni = "chatgpt.com", fingerprint = "chrome", peer = "162.159.199.9:443"),
            now + 100,
        )
        assertEquals(GhostEntryGuard.MAX_MEMORY_RECORDS, records.size)
        // The stalest record evicted, the freshest kept.
        assertEquals(
            null,
            GhostEntryGuard.memoryRecord(
                records, "chatgpt.com", "firefox", "162.159.198.2:443",
            ),
        )
        assertTrue(
            GhostEntryGuard.memoryRecord(
                records, "chatgpt.com", "chrome", "162.159.199.9:443",
            ) != null,
        )
    }

    @Test
    fun demotedHeadPeerScansFirstNoPinningNext() {
        val now = 3_400_000_000L
        val head = combo(sni = "chatgpt.com", peer = "162.159.198.2:443")
        var records = GhostEntryGuard.MemoryEvidence.recordGhost(
            emptyList(), head, now,
        )
        records = GhostEntryGuard.MemoryEvidence.recordGhost(records, head, now)
        val proven = listOf("162.159.198.2:443", "162.159.199.1:443")
        // Head demoted: scan first, next peer not promoted.
        assertEquals(
            emptyList<String>(),
            GhostEntryGuard.leadPeers(records, proven, now),
        )
        // Demoted behind the head: only it leaves the queue.
        assertEquals(
            listOf("162.159.199.1:443"),
            GhostEntryGuard.leadPeers(records, proven.reversed(), now),
        )
        // One incident demotes nobody; the lead stands.
        val once = GhostEntryGuard.MemoryEvidence.recordGhost(
            emptyList(), head, now,
        )
        assertEquals(proven, GhostEntryGuard.leadPeers(once, proven, now))
    }

    @Test
    fun rxProofClearsMatchingRecordOnly() {
        val now = 3_500_000_000L
        val a = combo(sni = "chatgpt.com", peer = "162.159.198.2:443")
        val b = combo(sni = "grok.com", peer = "162.159.199.1:443")
        val nameOnly = combo(sni = "www.chess.com", peer = null, pinned = false)
        var records = emptyList<GhostEntryGuard.MemoryEvidence>()
        for (ghost in listOf(a, b, nameOnly)) {
            records = GhostEntryGuard.MemoryEvidence.recordGhost(records, ghost, now)
        }
        // Proof under another name clears nothing of a or b.
        var standing = GhostEntryGuard.clearedByRx(
            records, "chess.com", "firefox", "162.159.198.2:443",
        )
        assertEquals(3, standing.size)
        // Proof by a different peer under a's name does not
        // clear a's peer record.
        standing = GhostEntryGuard.clearedByRx(
            records, "chatgpt.com", "firefox", "162.159.199.1:443",
        )
        assertEquals(3, standing.size)
        // Unknown gateway credits no peer record.
        standing = GhostEntryGuard.clearedByRx(
            records, "chatgpt.com", "firefox", null,
        )
        assertEquals(3, standing.size)
        // Exact proof clears only a; b and the name-only
        // record stand.
        standing = GhostEntryGuard.clearedByRx(
            records, "chatgpt.com", "firefox", "162.159.198.2:443",
        )
        assertEquals(2, standing.size)
        assertEquals(
            null,
            GhostEntryGuard.memoryRecord(
                standing, "chatgpt.com", "firefox", "162.159.198.2:443",
            ),
        )
        // Any peer proving under the name-only record's
        // name clears it, and only it.
        standing = GhostEntryGuard.clearedByRx(
            standing, "www.chess.com", "firefox", "162.159.200.1:443",
        )
        assertEquals(1, standing.size)
        assertEquals("grok.com", standing.single().sni)
    }

    @Test
    fun scanSelectedCondemnedPeerRejectedNameNotCondemned() {
        // Peer escape condemned the pinned peer only. A scan
        // under the same name selecting that peer again is
        // rejected at greeting; a fresh peer accepts, the
        // other carrier is untouched, and the name itself
        // was never condemned by the rejection.
        val (avoidance, _) = GhostEntryGuard.condemn(
            GhostEntryGuard.Avoidance.EMPTY, combo(),
        )
        assertEquals(
            GhostEntryGuard.GreetingPeerVerdict.REJECT_CONDEMNED_PEER,
            GhostEntryGuard.greetingPeerVerdict(
                avoidance, "h3-stun", "162.159.198.2:443",
            ),
        )
        assertEquals(
            GhostEntryGuard.GreetingPeerVerdict.ACCEPT,
            GhostEntryGuard.greetingPeerVerdict(
                avoidance, "h3-stun", "162.159.199.1:443",
            ),
        )
        assertEquals(
            GhostEntryGuard.GreetingPeerVerdict.ACCEPT,
            GhostEntryGuard.greetingPeerVerdict(avoidance, "h2", "162.159.198.2:443"),
        )
        assertEquals(
            GhostEntryGuard.GreetingPeerVerdict.ACCEPT,
            GhostEntryGuard.greetingPeerVerdict(avoidance, "h3-stun", null),
        )
        assertTrue(
            GhostEntryGuard.planAllowed(avoidance, "h3-stun", "www.chess.com", "firefox"),
        )
        assertTrue(GhostEntryGuard.MAX_CONDEMNED_PEER_REJECTIONS_PER_START in 1..6)
    }

    @Test
    fun coreMoveToCondemnedPeerPreProofRejected() {
        val (avoidance, _) = GhostEntryGuard.condemn(
            GhostEntryGuard.Avoidance.EMPTY, combo(),
        )
        // Move onto the condemned peer before RX proof.
        assertTrue(
            GhostEntryGuard.movedToCondemnedPeer(
                avoidance, "h3-stun",
                "162.159.199.1:443", "162.159.198.2:443",
                rxProved = false,
            ),
        )
        // First reveal after greeting is the same rejection.
        assertTrue(
            GhostEntryGuard.movedToCondemnedPeer(
                avoidance, "h3-stun", null, "162.159.198.2:443",
                rxProved = false,
            ),
        )
        // No move, a fresh peer, another carrier, or bulk
        // proof already landed: no rejection.
        assertFalse(
            GhostEntryGuard.movedToCondemnedPeer(
                avoidance, "h3-stun",
                "162.159.198.2:443", "162.159.198.2:443",
                rxProved = false,
            ),
        )
        assertFalse(
            GhostEntryGuard.movedToCondemnedPeer(
                avoidance, "h3-stun",
                "162.159.199.1:443", "162.159.200.1:443",
                rxProved = false,
            ),
        )
        assertFalse(
            GhostEntryGuard.movedToCondemnedPeer(
                avoidance, "h2",
                "162.159.199.1:443", "162.159.198.2:443",
                rxProved = false,
            ),
        )
        assertFalse(
            GhostEntryGuard.movedToCondemnedPeer(
                avoidance, "h3-stun",
                "162.159.199.1:443", "162.159.198.2:443",
                rxProved = true,
            ),
        )
    }

    @Test
    fun flipAllowedOnlyGhostCondemnLanded() {
        assertTrue(
            GhostEntryGuard.flipAllowed(GhostEntryGuard.Verdict.GHOST, true),
        )
        assertTrue(
            GhostEntryGuard.flipAllowed(
                GhostEntryGuard.Verdict.GHOST, false, alreadyCondemned = true,
            ),
        )
        assertFalse(
            GhostEntryGuard.flipAllowed(GhostEntryGuard.Verdict.GHOST, false),
        )
        for (verdict in listOf(
            GhostEntryGuard.Verdict.ENTRY_ALIVE,
            GhostEntryGuard.Verdict.WAIT_OUTSIDE,
            GhostEntryGuard.Verdict.DEFER,
            GhostEntryGuard.Verdict.NO_VERDICT,
        )) {
            assertFalse(GhostEntryGuard.flipAllowed(verdict, true))
            assertFalse(
                GhostEntryGuard.flipAllowed(verdict, false, alreadyCondemned = true),
            )
        }
    }

    @Test
    fun watcherActionTable() {
        val ghost = GhostEntryGuard.Verdict.GHOST
        // Busy gate defers; entry alive suspects the exit.
        assertEquals(
            GhostEntryGuard.WatcherAction.DEFER,
            GhostEntryGuard.watcherAction(null, ghost, condemnSucceeded = true),
        )
        assertEquals(
            GhostEntryGuard.WatcherAction.SWITCH_EXIT,
            GhostEntryGuard.watcherAction(true, null),
        )
        assertEquals(
            GhostEntryGuard.WatcherAction.SWITCH_EXIT,
            GhostEntryGuard.watcherAction(
                false, GhostEntryGuard.Verdict.ENTRY_ALIVE,
            ),
        )
        // Outside dead waits, unknown and no verdict defer,
        // even after an entry restart.
        assertEquals(
            GhostEntryGuard.WatcherAction.WAIT_OUTSIDE,
            GhostEntryGuard.watcherAction(
                false, GhostEntryGuard.Verdict.WAIT_OUTSIDE,
                lastVerdictWasEntry = true,
            ),
        )
        assertEquals(
            GhostEntryGuard.WatcherAction.DEFER,
            GhostEntryGuard.watcherAction(
                false, GhostEntryGuard.Verdict.DEFER,
                lastVerdictWasEntry = true,
            ),
        )
        assertEquals(
            GhostEntryGuard.WatcherAction.DEFER,
            GhostEntryGuard.watcherAction(
                false, GhostEntryGuard.Verdict.NO_VERDICT,
            ),
        )
        assertEquals(
            GhostEntryGuard.WatcherAction.DEFER,
            GhostEntryGuard.watcherAction(false, null),
        )
        // Ghost with condemnation landed recovers the
        // entry, fresh condemnation even after a restart.
        assertEquals(
            GhostEntryGuard.WatcherAction.RECOVER_ENTRY,
            GhostEntryGuard.watcherAction(false, ghost, condemnSucceeded = true),
        )
        assertEquals(
            GhostEntryGuard.WatcherAction.RECOVER_ENTRY,
            GhostEntryGuard.watcherAction(
                false, ghost, condemnSucceeded = true,
                lastVerdictWasEntry = true,
            ),
        )
        // Already-standing condemnation recovers once, then
        // alternates to the exit instead of looping.
        assertEquals(
            GhostEntryGuard.WatcherAction.RECOVER_ENTRY,
            GhostEntryGuard.watcherAction(false, ghost, alreadyCondemned = true),
        )
        assertEquals(
            GhostEntryGuard.WatcherAction.SWITCH_EXIT,
            GhostEntryGuard.watcherAction(
                false, ghost, alreadyCondemned = true,
                lastVerdictWasEntry = true,
            ),
        )
        // Refused condemnation never flips blind: defer,
        // or alternate after an entry restart.
        assertEquals(
            GhostEntryGuard.WatcherAction.DEFER,
            GhostEntryGuard.watcherAction(false, ghost),
        )
        assertEquals(
            GhostEntryGuard.WatcherAction.SWITCH_EXIT,
            GhostEntryGuard.watcherAction(
                false, ghost, lastVerdictWasEntry = true,
            ),
        )
    }

    @Test
    fun incidentAfterProofSmallPreservesBulkClears() {
        val incident = GhostEntryGuard.Incident.EMPTY.condemn(combo())!!.incident
        // Trickle, witness bytes and just under the gate
        // preserve avoidance, recorded set and budget.
        for (delta in listOf(-1L, 0L, 512L, GhostEntryGuard.RX_PROOF_BYTES - 1)) {
            assertEquals(incident, incident.afterProof(delta))
        }
        // Bulk received bytes at the gate clear it whole.
        assertEquals(
            GhostEntryGuard.Incident.EMPTY,
            incident.afterProof(GhostEntryGuard.RX_PROOF_BYTES),
        )
        assertEquals(
            GhostEntryGuard.Incident.EMPTY,
            incident.afterProof(GhostEntryGuard.RX_PROOF_BYTES * 4),
        )
    }

    @Test
    fun wholePoolExhaustedStrongShape() {
        // Small pool fully tested, none proved: strong even
        // under the cluster minimum, sole pick included.
        assertTrue(GhostEntryGuard.wholePoolExhaustedShape(3, 0, 3))
        assertTrue(GhostEntryGuard.wholePoolExhaustedShape(1, 0, 1))
        assertTrue(GhostEntryGuard.strongZeroShape(3, 0, 3))
        // Part of a larger pool under the minimum: not
        // strong. At the cluster minimum it is, exhausted
        // or not.
        assertFalse(GhostEntryGuard.wholePoolExhaustedShape(3, 0, 40))
        assertFalse(GhostEntryGuard.strongZeroShape(3, 0, 40))
        assertFalse(GhostEntryGuard.strongZeroShape(4, 0, 40))
        assertTrue(GhostEntryGuard.strongZeroShape(5, 0, 40))
        // Proved traffic, an empty pool, or nothing tested
        // is never a ghost shape.
        assertFalse(GhostEntryGuard.wholePoolExhaustedShape(3, 1, 3))
        assertFalse(GhostEntryGuard.strongZeroShape(0, 0, 0))
        assertFalse(GhostEntryGuard.wholePoolExhaustedShape(0, 0, 3))
        // The shape feeds the same three-leg verdict.
        assertEquals(
            GhostEntryGuard.Verdict.GHOST,
            GhostEntryGuard.classify(
                strongZeroShape = GhostEntryGuard.strongZeroShape(3, 0, 3),
                proved = 0,
                entryWitness = false,
                outside = GhostEntryGuard.Outside.ONLINE,
            ),
        )
    }
}
