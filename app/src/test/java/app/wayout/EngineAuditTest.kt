// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch A audit wiring in Engine and CoreManager: each fix
 * stands in the file that owns it, so a later edit cannot
 * quietly drop one half of a pair (distinct not-tested
 * without its budget refund, gate-busy without its batch
 * shape, dropped shape without its narration).
 */
class EngineAuditTest {

    private fun source(name: String): String {
        val candidates = listOf(
            File("src/main/java/app/wayout/engine/$name"),
            File("app/src/main/java/app/wayout/engine/$name"),
        )
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun automaticSparesFilterActualMembership() {
        val engine = source("Engine.kt")
        assertTrue(engine.contains("spare.candidate.raw in automaticRaws"))
        assertTrue(engine.contains("pruneSparesToPool(\"favorites changed\")"))
        // Automatic membership never reads as everyone.
        assertFalse(engine.contains("val selected = selectedCountryCode ?: return true"))
    }

    @Test
    fun shutdownAfterBlockingHoldTearsDown() {
        val engine = source("Engine.kt")
        assertTrue(engine.contains("!blockingHold && !blockingHoldInFlight && !tunUp"))
        assertTrue(engine.contains("shutdownInFlight || blockingHoldInFlight -> Unit"))
        assertTrue(engine.contains("clearCandidateCaches()"))
        assertTrue(engine.contains("provenCountryByRaw.clear()"))
    }

    @Test
    fun candidateMeasureNotTestedIsDistinct() {
        val core = source("CoreManager.kt")
        val measure = core.substringAfter("fun measureCandidateDelay")
            .substringBefore("fun cancelCandidateDelays")
        // Config reject, permit, worker and interrupt roads
        // return -3; only the ran-no-reply road keeps -1.
        assertTrue(measure.split("return -3L").size >= 5)
        assertTrue(measure.contains("candidate delay measure exceeded PattNG test budget, no reply"))
        val engine = source("Engine.kt")
        assertTrue(engine.contains("notTestedRefunded++"))
    }

    @Test
    fun witnessJoinerGetsLeaderOutcome() {
        val engine = source("Engine.kt")
        assertTrue(engine.contains("mine.outcome = outcome"))
        assertTrue(engine.contains("val outcome = leader.outcome!!"))
        assertFalse(engine.contains("ShitWait.RECOVERED\n            } else if (networkDown)"))
    }

    @Test
    fun countryGateBusyIsNotRejection() {
        val core = source("CoreManager.kt")
        assertTrue(core.contains("CandidateExitProof(null, gateBusy = true)"))
        assertTrue(core.contains("val closeReserveMs"))
        assertTrue(core.contains("redactedIp(proof?.ip ?: \"\")"))
        val engine = source("Engine.kt")
        assertTrue(engine.contains("proven.gateBusy -> Triple(candidate, -4L, null)"))
        assertTrue(engine.contains("if (delay == -4L) provedRaws.add(candidate.raw)"))
    }

    @Test
    fun servingDropsAreReportedAndNarrated() {
        val core = source("CoreManager.kt")
        assertTrue(core.contains("internal data class ServingStartResult"))
        assertTrue(core.contains("droppedLan = wantedBuild.lanWanted && !build.lanIncluded"))
        assertTrue(core.contains("LAN sharing refused, settings snapshot never settled"))
        val engine = source("Engine.kt")
        assertTrue(engine.contains("\"Serving without \" + dropped.joinToString"))
        assertTrue(engine.contains("local network proxy sharing actual at serving start"))
        assertTrue(engine.contains("sessionRouting = result.routingActive"))
    }

    @Test
    fun connectedRequiresNetworkUpAndPingIsBound() {
        val engine = source("Engine.kt")
        assertTrue(
            engine.split("!tunUp || networkDown || phase != Phase.PROVING").size >= 3,
        )
        assertTrue(engine.contains("pingController != CoreManager.controllerSeq()"))
        assertTrue(engine.contains("pingNetworkKey != AetherSupervisor.networkKey"))
        assertTrue(engine.contains("pingRaw != activeCandidate?.raw"))
    }

    @Test
    fun teardownStopsBeforeClearingIdentity() {
        val engine = source("Engine.kt")
        val pick = engine.substringAfter("private fun pickWithTeardown")
            .substringBefore("private fun restoreAfterTeardown")
        assertTrue(pick.contains("lastPickEvidence = BatchEvidence.empty(\"pick\")"))
        assertTrue(
            pick.indexOf("stopServingForTeardown") <
                pick.indexOf("exitIp = \"\""),
        )
    }

    @Test
    fun switchIntentSurvivesZeroAttemptsAndSpawnFailure() {
        val engine = source("Engine.kt")
        assertTrue(engine.contains("direct switch ran zero attempts, intent requeued"))
        assertTrue(engine.contains("switch thread could not start, claim cleared, intent requeued"))
        assertTrue(engine.contains("verdictSpent = pending.verdictSpent"))
        assertTrue(engine.contains("if (!lastServeGateBusy) watcherSuspicion = false"))
    }

    @Test
    fun geoClaimRetriesPendingGeneration() {
        val engine = source("Engine.kt")
        assertTrue(engine.contains("geoWorkerPendingGen.set(gen)"))
        assertTrue(engine.contains("startGeoWorker(it, pending)"))
    }

    @Test
    fun prepareHandoverRestartFailuresAreChecked() {
        val engine = source("Engine.kt")
        assertTrue(engine.contains("handover entry restart failed offline, recovery armed"))
        assertTrue(engine.contains("handover serving restart failed offline, recovery armed"))
        assertTrue(engine.contains("proof entry restart failed offline, recovery armed"))
    }

    @Test
    fun listNeverWaitsSeedCacheSelectionFirst() {
        val engine = source("Engine.kt")
        // No fetch-before-seed, no ghost loop before selection.
        assertTrue(!engine.contains("seedServedAfterEntryDeath"))
        assertTrue(!engine.contains("\"Fetching list\""))
        assertTrue(!engine.contains("\"Fetching fresh list\""))
        val load = engine.substringAfter("private fun loadList")
            .substringBefore("private fun fetchListBody")
        assertTrue(
            load.indexOf("built-in seed list serves now") <
                load.indexOf("fetchListBody(plan.fetchTimeoutMs"),
        )
        assertTrue(engine.contains("startListRefresh(context, gen)"))
        assertTrue(
            engine.contains(
                "stale list recovery on built-in seed, refresh in background",
            ),
        )
    }
}
