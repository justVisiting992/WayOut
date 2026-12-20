// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

/**
 * Outage cluster guard for dead-candidate memory, adapted
 * from Bettbox v1.20.5 delay history (core/delay_store.go):
 * a cluster of at least 5 distinct nodes where every sample
 * failed is discarded whole, because five nodes dying
 * together is the road, not the nodes. Named adaptation:
 * Bettbox clusters streamed samples by time gaps; WayOut
 * failures already arrive as one batch round, so the round
 * itself is the cluster and no time-gap constant is needed.
 *
 * This also makes spare fill and checked selection obey
 * the same distrust connect selection already has: a
 * zero-answer round is entry road suspicion, not a verdict
 * on every config in it. The entry witness is one small
 * request through Aether alone; it does not prove the
 * entry can carry a batch of exit chains, and handshake
 * and ping prove nothing under the upload limit.
 *
 * One proved candidate in the round (a verified spare, a
 * selected exit, or a country rejection, which still
 * proves the chain carried traffic) means the road
 * carried an exit chain, so failures beside it are real
 * and branded as before. Rounds under the cluster minimum
 * behave exactly as before. Cancelled rounds brand
 * nobody, as before.
 *
 * Place in the chain: this guard protects dead-candidate memory
 * only. It does not classify a ghost, restart an entry, or switch
 * an exit; GhostEntryGuard and Engine own those verdicts with more
 * legs. Its one question is whether failures may be remembered
 * against the configs themselves. Pure and stateless, so connect,
 * spare fill and switch batches all apply the identical rule.
 */
internal object DeadMemoryGuard {

    /** Bettbox cluster minimum: 5 distinct nodes. */
    const val CLUSTER_MIN_DISTINCT = 5

    /**
     * True when this round's failures may enter dead-candidate
     * memory. Inputs are distinct counts from one batch round;
     * [proved] includes country rejections, which proved traffic.
     * The caller still applies its own gates (genuine failure, entry
     * witness, session alive); this decides only the cluster
     * question. False brands nobody from the round, it does not
     * clear memory branded by earlier, honest rounds.
     */
    fun shouldBrandFailures(
        distinctTested: Int,
        proved: Int,
        distinctFailed: Int,
        cancelled: Boolean,
    ): Boolean {
        if (cancelled) return false
        if (proved > 0) return true
        val allFailCluster =
            distinctTested >= CLUSTER_MIN_DISTINCT &&
                distinctFailed >= CLUSTER_MIN_DISTINCT
        return !allFailCluster
    }
}
