// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.Engine
import app.wayout.engine.GhostEntryGuard
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit accident fixes 1, 5 and the Engine half of 6
 * (2026-12-31). Fix 1: a ghost verdict binds to the
 * tunnel incarnation and the evidence age, so a
 * core-internal revalidation or an aged batch defers
 * instead of replacing the entry on the previous
 * incarnation's shape; fresh evidence on the standing
 * incarnation still condemns. Fix 5: the Hev frozen
 * counter branch sets the same signal latch Zeptun
 * sets, so it probes and logs once per ping timeout,
 * never every tick, and still signals no switch.
 * Item 6: the seed road narrates the built-in list,
 * never a cached list that does not exist.
 */
class GhostRaceFixTest {

    private fun source(name: String): String {
        val candidates = listOf(
            File("src/main/java/app/wayout/engine/$name"),
            File("app/src/main/java/app/wayout/engine/$name"),
        )
        return candidates.first { it.exists() }.readText()
    }

    private fun combo() = GhostEntryGuard.Combination(
        carrier = "h2",
        sni = "example.com",
        fingerprint = "chrome",
        peer = "203.0.113.7:443",
        pinnedPeer = true,
    )

    @Test
    fun revalidationUnbindsPreviousIncarnationEvidence() {
        // Same incarnation stands: bound.
        assertTrue(GhostEntryGuard.incarnationBound(3, 3))
        // Core reconnected and revalidated inside the
        // process: the shape predates this incarnation.
        assertFalse(GhostEntryGuard.incarnationBound(3, 4))
        assertFalse(GhostEntryGuard.incarnationBound(3, 5))
        // A count reset is a different spawn's counter,
        // never the captured incarnation either.
        assertFalse(GhostEntryGuard.incarnationBound(3, 0))
        assertFalse(GhostEntryGuard.incarnationBound(0, 1))
        assertTrue(GhostEntryGuard.incarnationBound(0, 0))
    }

    @Test
    fun evidenceAgeBoundIsExact() {
        val at = 1_000_000L
        assertTrue(GhostEntryGuard.evidenceFresh(at, at))
        assertTrue(
            GhostEntryGuard.evidenceFresh(
                at, at + GhostEntryGuard.EVIDENCE_MAX_AGE_MS,
            ),
        )
        assertFalse(
            GhostEntryGuard.evidenceFresh(
                at, at + GhostEntryGuard.EVIDENCE_MAX_AGE_MS + 1L,
            ),
        )
        // Missing stamp and future stamp never condemn.
        assertFalse(GhostEntryGuard.evidenceFresh(0L, at))
        assertFalse(GhostEntryGuard.evidenceFresh(-1L, at))
        assertFalse(GhostEntryGuard.evidenceFresh(at + 1L, at))
    }

    @Test
    fun evidenceSnapshotJudgesIncarnationAndAge() {
        val at = 1_000_000L
        val evidence = GhostEntryGuard.Evidence(
            combination = combo(),
            sessionGen = 7,
            networkKey = "net",
            ownershipEpoch = 11,
            strongZeroShape = true,
            proved = 0,
            tunnelValidations = 3,
            evidenceAtMs = at,
        )
        fun bound(validations: Int, nowMs: Long): Boolean =
            evidence.stillBound(
                currentCombination = combo(),
                sessionGen = 7,
                networkKey = "net",
                ownershipEpoch = 11,
                sessionAlive = true,
                networkDown = false,
                currentValidations = validations,
                nowMs = nowMs,
            )
        // Fresh shape, standing incarnation: bound.
        assertTrue(bound(validations = 3, nowMs = at + 2_000L))
        // Tonight's shape: revalidated, verdict two
        // seconds later on the previous incarnation.
        assertFalse(bound(validations = 4, nowMs = at + 2_000L))
        // Same incarnation, shape aged past the bound.
        assertFalse(
            bound(
                validations = 3,
                nowMs = at + GhostEntryGuard.EVIDENCE_MAX_AGE_MS + 1L,
            ),
        )
        // A clock with no stamp defers.
        val unstamped = evidence.copy(evidenceAtMs = 0L)
        assertFalse(
            unstamped.stillBound(
                currentCombination = combo(),
                sessionGen = 7,
                networkKey = "net",
                ownershipEpoch = 11,
                sessionAlive = true,
                networkDown = false,
                currentValidations = 3,
                nowMs = at,
            ),
        )
    }

    @Test
    fun freshEvidenceStillCondemns() {
        // The three legs are untouched: strong zero shape,
        // entry witness dead, outside witness answering is
        // still GHOST, and fresh bound evidence passes the
        // new gates on the way there.
        assertEquals(
            GhostEntryGuard.Verdict.GHOST,
            GhostEntryGuard.classify(
                strongZeroShape = true,
                proved = 0,
                entryWitness = false,
                outside = GhostEntryGuard.Outside.ONLINE,
            ),
        )
        assertTrue(GhostEntryGuard.incarnationBound(4, 4))
        assertTrue(GhostEntryGuard.evidenceFresh(5_000L, 7_000L))
    }

    @Test
    fun engineBindsVerdictToIncarnationAndBatchAge() {
        val engine = source("Engine.kt")
        // Capture reads the supervisor's published counts.
        val capture = engine.substringAfter("private fun captureSpawn")
            .substringBefore("private fun spawnBound")
        assertTrue(capture.contains("AetherSupervisor.tunnelDeathEvidence()"))
        assertTrue(capture.contains("tunnelValidations = validations"))
        // The binding gate judges incarnation and age, not
        // only the Engine generation.
        val binding = engine.substringAfter("private fun bindingBound")
            .substringBefore("Immutable evidence of one checked batch")
        assertTrue(binding.contains("GhostEntryGuard.incarnationBound("))
        assertTrue(binding.contains("GhostEntryGuard.evidenceFresh("))
        assertTrue(binding.contains("binding.evidenceAtMs"))
        // Batch completion stamp is read into the binding,
        // and the serve binding ages from the refill stamp.
        assertTrue(engine.contains("evidenceAtMs = completedAtMs"))
        assertTrue(engine.contains("evidenceAtMs = fill.completedAtMs"))
        // A revalidation between refill and serve is stale
        // fill, judged before the entry witness burns.
        val serve = engine.substringAfter("private fun classifyServeGhost")
            .substringBefore("Entry witness verdict with its legs")
        assertTrue(serve.contains("serveCapture.tunnelValidations !="))
        assertTrue(
            serve.indexOf("if (!bindingBound(binding))") <
                serve.indexOf("entryAliveWitnessDetail()"),
        )
        // The verdict log names age and incarnation.
        assertTrue(engine.contains("\"evidenceAgeMs\""))
        assertTrue(engine.contains("\"tunnelValidationsNow\""))
    }

    @Test
    fun watcherStaleDeferGathersFreshShape() {
        val engine = source("Engine.kt")
        val watcher = engine.substringAfter("watcher entry dead verdict")
            .substringBefore("Pin check before consuming spares")
        // Stale shape falls through to the switch road
        // instead of refunding and rejudging it forever;
        // other deferrals keep the refund and return.
        assertTrue(watcher.contains("deferReason == \"stale-evidence\""))
        assertTrue(watcher.contains("\"deferReason\" to (deferReason ?: \"none\")"))
        val stale = watcher.substringAfter("deferReason == \"stale-evidence\"")
            .substringBefore("GhostEntryGuard.WatcherAction.RECOVER_ENTRY")
        assertTrue(stale.contains("lastVerdictWasEntry = false"))
        assertTrue(stale.contains("incidentVerdicts ="))
    }

    @Test
    fun bridgeLatchRearmsOncePerPingTimeout() {
        // First verdict signals at once, both bridges.
        assertTrue(Engine.bridgeSignalDueAt(false, 0L, 1_000L))
        // One-second ticks while frozen stay latched.
        assertFalse(Engine.bridgeSignalDueAt(true, 1_000L, 2_000L))
        assertFalse(Engine.bridgeSignalDueAt(true, 1_000L, 15_999L))
        // Re-arm at Mullvad's ping timeout, 15 s.
        assertTrue(Engine.bridgeSignalDueAt(true, 1_000L, 16_000L))
        assertTrue(Engine.bridgeSignalDueAt(true, 1_000L, 60_000L))
    }

    @Test
    fun hevFrozenBranchSetsLatchAndSignalsNoSwitch() {
        val engine = source("Engine.kt")
        val hevAt = engine.indexOf(
            "hev counters frozen while totals move, ping-only judging, no switch",
        )
        assertTrue(hevAt > 0)
        // The latch sets stand in the Hev branch itself,
        // before its log line, with no switch signal.
        val hevBranch = engine.substring(maxOf(0, hevAt - 900), hevAt)
        assertTrue(hevBranch.contains("bridgeFailureSignalled = true"))
        assertTrue(hevBranch.contains("lastBridgeSignalMs = now"))
        assertTrue(hevBranch.contains("frozenBlind = true"))
        assertFalse(hevBranch.contains("bridgeFailureListener"))
        // Zeptun keeps the switch signal and narration:
        // the verdict asymmetry is unchanged.
        val zeptun = engine.substring(hevAt)
            .substringBefore("Bridge liveness, separate from the core probe")
        assertTrue(zeptun.contains("bridgeFailureListener?.invoke()"))
        assertTrue(zeptun.contains("BridgeVerdictPolicy.narration(bridgeIsHev)"))
        // Three latch sets: Hev frozen, Zeptun frozen,
        // bridge dead. The Hev one was the missing set.
        assertEquals(
            3,
            engine.split("bridgeFailureSignalled = true").size - 1,
        )
    }

    @Test
    fun seedRoadNarratesBuiltInListTruth() {
        val engine = source("Engine.kt")
        val seed = engine.substringAfter(
            "built-in seed list serves now, refresh in background",
        ).substringBefore("ListSeed.Source.SEED")
        assertTrue(
            seed.contains("Fresh list unavailable, using built-in list"),
        )
        assertFalse(seed.contains("Reading cached list"))
        // Cached narration remains only on the two cache
        // roads, fresh and stale.
        assertEquals(
            2,
            engine.split("narrate(\"Reading cached list\"").size - 1,
        )
    }
}
