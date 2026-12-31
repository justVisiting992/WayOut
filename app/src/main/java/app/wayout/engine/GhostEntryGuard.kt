// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

/**
 * Ghost-entry guard: the DPI shape where a remembered
 * gateway, SNI and fingerprint greet and validate, then no
 * data crosses (device log 2026-12-19: h3 and h2 remembered
 * peers validated, 24 distinct exits answered nothing,
 * entry-alone trace timed out on every host, outside
 * witness ONLINE, and the rescan oscillated h3, h2, h3 back
 * to the same remembered combinations).
 *
 * The verdict needs three independent legs, never greeting:
 * a strong zero-answer shape (a cluster round of at least
 * DeadMemoryGuard's 5 distinct candidates proving none, a
 * list fetch dying on the entry road, a serve proof failing
 * behind a cluster refill that proved none (country
 * rejections prove traffic and break the shape), or a sole
 * pick whose exit verdict the dead entry invalidates), the
 * entry-alone witness failing on every host, and the
 * outside-tunnel
 * witness (1.1.1.1, 8.8.8.8, 9.9.9.9 sequential) answering.
 * Entry witness alive means the entry carries small data,
 * so the pool or the road collapse is suspect and no
 * combination is condemned. Outside dead means wait, never
 * condemn. Unknown or busy-gate evidence defers.
 *
 * Condemnation is monotonic inside one incident and never
 * deletes learned memory. A pinned peer ghosting first
 * condemns only that peer: the next start leads the same
 * carrier, same SNI and fingerprint, tries the next proven
 * peer, then scans endpoint-less. A scan-selected gateway
 * ghosting, or a second pinned peer ghosting under the same
 * name, condemns the whole carrier, SNI and fingerprint
 * combination for this incident and the other carrier
 * leads. Because the condemned set only grows, the escape
 * always progresses: peer, scan, other carrier, next SNI,
 * next fingerprint. It cannot oscillate back to a ghost.
 *
 * Persistent memory is gentler still: a bounded record
 * list per carrier, keyed by name and peer, so alternating
 * ghosts cannot forget each other. A peer ghosting in two
 * separate incidents is demoted from the pinned lead
 * (scan first, same name, no next peer promoted), never
 * removed from the proven list, and one RX-proven success
 * clears only the matching record. One transient ghost
 * changes nothing persistent.
 *
 * This file is pure decision logic: no IO, no threads, no clock of
 * its own (callers pass nowMs), so every verdict table is testable
 * without a device. Engine gathers and binds the evidence,
 * AetherSupervisor owns the persistent learned store and applies
 * demotion to its plan, and this guard decides. Keeping the three
 * apart is what stops a phase-local round from condemning on stale
 * or partial evidence.
 *
 * File map: combination and avoidance shapes; the three-leg
 * classify verdict; strong zero shapes; carrier flip and watcher
 * action tables; condemned-peer greeting rejection; bound evidence
 * and the shared incident; condemnation and plan filtering; road
 * classification and jam; bulk RX proof gate; persistent memory
 * evidence, demotion and RX clearing.
 *
 * Evidence rules, Dec 2026: handshake, greeting, validation, ping
 * and exitloc figures prove nothing about bulk carriage. Small
 * checks can pass under the upload limit while bulk dies. Proof is
 * received bytes past RX_PROOF_BYTES or candidates proved through
 * the chain. Unknown outside evidence defers, outside dead waits,
 * and neither condemns memory. Memory demotes, never deletes.
 */
object GhostEntryGuard {

    /**
     * Exact spawn identity. Peer null means scan-selected or
     * unknown. [family] is the spawn's --ip road ("both",
     * "v4" or "v6"), never the gateway's own family: a
     * both-family spawn that selected an IPv6 gateway is
     * still the both combination, so a capture taken before
     * the gateway line and one taken after are the same
     * combination. WireGuard carries empty [sni] and
     * [fingerprint]: it has no ClientHello name or shape,
     * and inventing one would condemn a name that never ran.
     */
    data class Combination(
        val carrier: String,
        val sni: String,
        val fingerprint: String,
        val peer: String?,
        val pinnedPeer: Boolean,
        val family: String = "both",
    ) {
        val nameKey: NameKey
            get() = NameKey(carrier, sni, fingerprint, family)
    }

    /**
     * Condemned-name identity, family included: a ghost on
     * the both road condemns that name on both only, so the
     * forced v4 and v6 roads and WireGuard v6 then v4 stay
     * open as the escape; a ghost on a forced road condemns
     * only that family, never the other family or both.
     */
    data class NameKey(
        val carrier: String,
        val sni: String,
        val fingerprint: String,
        val family: String = "both",
    )

    data class Avoidance(
        val exact: Set<Combination> = emptySet(),
        val condemnedPeers: Set<Pair<String, String>> = emptySet(),
        val condemnedNames: Set<NameKey> = emptySet(),
    ) {
        val isEmpty: Boolean
            get() = exact.isEmpty() && condemnedPeers.isEmpty() &&
                condemnedNames.isEmpty()

        companion object {
            val EMPTY = Avoidance()
        }
    }

    enum class Outside { ONLINE, ONLINE_SLOW, DEAD, UNKNOWN }

    enum class Verdict {
        /** Entry greeted, data plane dead, outside road alive. */
        GHOST,

        /** Entry-alone witness crossed; pool or collapse suspect. */
        ENTRY_ALIVE,

        /** Outside road dead too; wait it out, condemn nobody. */
        WAIT_OUTSIDE,

        /** Evidence incomplete or gate busy; no verdict. */
        DEFER,

        /** Shape cannot condemn: proved chain, cancel, live serving. */
        NO_VERDICT,
    }

    /** Which carrier leads the escape start. */
    enum class Lead { SAME_CARRIER, OTHER_CARRIER }

    /**
     * The three-leg verdict, pure. Order matters: cancelled, network
     * down, live serving, any proved candidate, or a weak shape decide
     * before witnesses are read, so a caller can never condemn from a
     * round that already proved traffic. Entry witness null (busy
     * gate) and outside unknown defer. Only strong zero shape plus
     * entry witness dead on every host plus outside witness answering
     * is GHOST.
     */
    fun classify(
        strongZeroShape: Boolean,
        proved: Int,
        entryWitness: Boolean?,
        outside: Outside?,
        cancelled: Boolean = false,
        networkDown: Boolean = false,
        servingLive: Boolean = false,
    ): Verdict {
        if (cancelled || networkDown || servingLive) return Verdict.NO_VERDICT
        if (proved > 0) return Verdict.ENTRY_ALIVE
        if (!strongZeroShape) return Verdict.NO_VERDICT
        if (entryWitness == null) return Verdict.DEFER
        if (entryWitness) return Verdict.ENTRY_ALIVE
        return when (outside) {
            // Unknown is not evidence the outside road lives:
            // it defers, exactly like a busy gate. Only a
            // witness that actually answered confirms a ghost.
            null, Outside.UNKNOWN -> Verdict.DEFER
            Outside.DEAD -> Verdict.WAIT_OUTSIDE
            Outside.ONLINE, Outside.ONLINE_SLOW -> Verdict.GHOST
        }
    }

    /**
     * Cluster leg of the strong shape: the same minimum as
     * the outage cluster guard, so the two guards agree on
     * what a whole round dying together means.
     */
    fun clusterShape(distinctTested: Int, proved: Int): Boolean =
        proved == 0 && distinctTested >= DeadMemoryGuard.CLUSTER_MIN_DISTINCT

    /**
     * Candidates that proved the entry carried traffic in a
     * spare refill: added spares plus country rejections. A
     * country rejection answered the delay test and only
     * failed the country proof, so the chain carried data
     * and the entry is alive, never a ghost.
     */
    fun serveProved(added: Int, countryRejected: Int): Int =
        added + countryRejected

    /**
     * Strong shape after a re-serve proof failure: the refill
     * round itself must meet the cluster minimum with zero
     * proved. A proof failure alone, a refill under the
     * minimum, or no refill at all (pinned, spares full) is
     * not a ghost shape; the exit itself may have died and
     * the watcher judges from there.
     */
    fun serveStrongShape(
        refillTested: Int,
        added: Int,
        countryRejected: Int,
    ): Boolean = clusterShape(refillTested, serveProved(added, countryRejected))

    /**
     * Whole-pool exhaustion shape: every distinct candidate
     * the pool holds was tested and none proved. A small
     * pool (Saved exits, a thin country) can never reach
     * the cluster minimum, so without this leg its whole
     * pool dying together could never be a ghost shape and
     * the entry would be insisted on forever; a sole pick
     * is the pool-of-one case. [poolSize] is the distinct
     * eligible pool, [distinctTested] the distinct
     * candidates actually tested from it: testing part of
     * a larger pool is the cluster leg's job, not this
     * one's, and an empty pool proves nothing.
     */
    fun wholePoolExhaustedShape(
        distinctTested: Int,
        proved: Int,
        poolSize: Int,
    ): Boolean = proved == 0 && poolSize > 0 &&
        distinctTested >= poolSize

    /** Either strong zero shape: cluster round or whole pool. */
    fun strongZeroShape(
        distinctTested: Int,
        proved: Int,
        poolSize: Int,
    ): Boolean = clusterShape(distinctTested, proved) ||
        wholePoolExhaustedShape(distinctTested, proved, poolSize)

    /**
     * A carrier flip (forget-remembered restart, list or
     * selection rescan on the other road) is allowed only
     * on a confirmed ghost whose condemnation actually
     * landed, so the restart rides the grown avoidance
     * instead of flipping blind back to a remembered
     * ghost. Entry alive suspects the pool, outside dead
     * waits, unknown defers, no verdict decides nothing:
     * none of them flips. An already-condemned duplicate
     * counts as condemn success here, because the standing
     * avoidance already aims the escape; it records and
     * burns nothing again.
     */
    fun flipAllowed(
        verdict: Verdict,
        condemnSucceeded: Boolean,
        alreadyCondemned: Boolean = false,
    ): Boolean = verdict == Verdict.GHOST &&
        (condemnSucceeded || alreadyCondemned)

    /** What the stall watcher does with one verdict round. */
    enum class WatcherAction {
        /** Evidence incomplete or condemnation refused: judge again later, move nothing. */
        DEFER,

        /** Outside road dead: wait it out, condemn and flip nobody. */
        WAIT_OUTSIDE,

        /** Confirmed ghost, condemnation landed: restart the entry on the escape. */
        RECOVER_ENTRY,

        /** Entry carries or entry restart did not cure: the exit is suspect, switch it. */
        SWITCH_EXIT,
    }

    /**
     * The watcher decision table, pure. [entryAlive] is the
     * entry-alone witness: null is a busy probe gate and
     * defers, true means the entry carries small data so
     * the exit is suspect. Entry dead runs the three-leg
     * [verdict]: outside dead waits, unknown defers, a
     * ghost recovers the entry only when its condemnation
     * landed (a refused condemnation never flips blind),
     * entry alive switches the exit, and no verdict moves
     * nothing. A fresh condemnation always progresses the
     * escape, so it recovers the entry even after an entry
     * restart. Entry dead again after an entry restart
     * ([lastVerdictWasEntry]) with only an already-standing
     * condemnation, or a refused one, alternates to the
     * exit switch instead of restarting the same escape;
     * a fresh verdict saying wait or defer still wins,
     * because switching exits through a dead or unknown
     * outside road proves nothing.
     */
    fun watcherAction(
        entryAlive: Boolean?,
        verdict: Verdict?,
        condemnSucceeded: Boolean = false,
        alreadyCondemned: Boolean = false,
        lastVerdictWasEntry: Boolean = false,
    ): WatcherAction {
        if (entryAlive == null) return WatcherAction.DEFER
        if (entryAlive) return WatcherAction.SWITCH_EXIT
        return when (verdict) {
            Verdict.WAIT_OUTSIDE -> WatcherAction.WAIT_OUTSIDE
            Verdict.DEFER, Verdict.NO_VERDICT, null -> WatcherAction.DEFER
            Verdict.ENTRY_ALIVE -> WatcherAction.SWITCH_EXIT
            Verdict.GHOST -> when {
                condemnSucceeded -> WatcherAction.RECOVER_ENTRY
                lastVerdictWasEntry -> WatcherAction.SWITCH_EXIT
                alreadyCondemned -> WatcherAction.RECOVER_ENTRY
                else -> WatcherAction.DEFER
            }
        }
    }

    /**
     * Scan-selected condemned peer rejection. Avoidance
     * filters the pinned peer list and condemned names
     * from the plan, but an endpoint-less scan can still
     * select a peer this incident already condemned, and
     * the core can move to one on its own. Accepting that
     * greeting would stand the escape back on the ghost.
     * The greeting is rejected and the same name rescans,
     * bounded per start; the name is NOT condemned for
     * this, because the peer verdict already stands and a
     * fresh peer under the same name may carry.
     */
    enum class GreetingPeerVerdict { ACCEPT, REJECT_CONDEMNED_PEER }

    /** Rejected condemned-peer greetings one start absorbs before moving to the next plan. */
    const val MAX_CONDEMNED_PEER_REJECTIONS_PER_START = 3

    fun peerCondemned(
        avoidance: Avoidance,
        carrier: String,
        peer: String?,
    ): Boolean = peer != null && (carrier to peer) in avoidance.condemnedPeers

    fun greetingPeerVerdict(
        avoidance: Avoidance,
        carrier: String,
        peer: String?,
    ): GreetingPeerVerdict =
        if (peerCondemned(avoidance, carrier, peer)) {
            GreetingPeerVerdict.REJECT_CONDEMNED_PEER
        } else {
            GreetingPeerVerdict.ACCEPT
        }

    /**
     * The core moved (or first revealed) its gateway after
     * greeting acceptance, before bulk RX proof, onto a
     * peer this incident condemned: the same rejection as
     * at greeting, never a new name condemnation. After
     * RX proof the road carried, so a later move is the
     * watcher's to judge, not this guard's.
     */
    fun movedToCondemnedPeer(
        avoidance: Avoidance,
        carrier: String,
        previousPeer: String?,
        newPeer: String?,
        rxProved: Boolean,
    ): Boolean = !rxProved && newPeer != previousPeer &&
        peerCondemned(avoidance, carrier, newPeer)

    /**
     * How old zero-shape evidence may be when the verdict
     * lands. Every legitimate road is far inside this: a
     * batch classifies at once, a fill rides one serve
     * proof and the two witnesses, and the watcher reaches
     * its verdict inside Mullvad's establish sequence after
     * the batch that fed serving. Evidence older than this
     * describes a road from minutes ago, not the road
     * standing now, so it defers and a fresh batch judges
     * instead of condemning on memory of a shape.
     */
    const val EVIDENCE_MAX_AGE_MS = 120_000L

    /**
     * Evidence timestamp freshness, pure. A missing stamp
     * (zero or negative, the gate-busy and empty shapes)
     * is never fresh, and a stamp from the future is a
     * clock the caller cannot trust, so neither condemns.
     * The boundary itself is fresh: the bound is an age
     * limit, not a race against the exact millisecond.
     */
    fun evidenceFresh(evidenceAtMs: Long, nowMs: Long): Boolean =
        evidenceAtMs > 0L && nowMs >= evidenceAtMs &&
            nowMs - evidenceAtMs <= EVIDENCE_MAX_AGE_MS

    /**
     * Incarnation binding, pure. The core reconnects and
     * revalidates inside one process without any Engine
     * generation moving: the validation count the
     * supervisor already publishes is the incarnation
     * generation readable from Engine. Evidence gathered
     * before a revalidation belongs to the previous
     * incarnation, so any validation count move defers,
     * even on the identical combination (device log
     * 2026-12-31: revalidated, then two seconds later a
     * ghost verdict on the previous incarnation replaced
     * the entry). A tunnel death with no revalidation
     * after it is the same incarnation dying, not a new
     * one standing, so death alone never unbinds: the
     * list road condemns on exactly that death evidence.
     */
    fun incarnationBound(
        capturedValidations: Int,
        currentValidations: Int,
    ): Boolean = capturedValidations == currentValidations

    /**
     * Evidence snapshot bound before the witnesses run: the
     * exact combination, session, network ground and
     * ownership epoch the zero shape was gathered under.
     * Witnesses take seconds; if any of these moved while
     * they ran, the verdict belongs to a road that no longer
     * stands and must defer instead of condemning whatever
     * combination stands now. [tunnelValidations] is the
     * incarnation generation at capture and [evidenceAtMs]
     * when the shape completed; a revalidation or an aged
     * shape unbinds it the same way, through
     * [incarnationBound] and [evidenceFresh].
     */
    data class Evidence(
        val combination: Combination,
        val sessionGen: Int,
        val networkKey: String?,
        val ownershipEpoch: Int,
        val strongZeroShape: Boolean,
        val proved: Int,
        val tunnelValidations: Int = -1,
        val evidenceAtMs: Long = 0L,
    ) {
        fun stillBound(
            currentCombination: Combination?,
            sessionGen: Int,
            networkKey: String?,
            ownershipEpoch: Int,
            sessionAlive: Boolean,
            networkDown: Boolean,
            currentValidations: Int = tunnelValidations,
            nowMs: Long = evidenceAtMs,
        ): Boolean = sessionAlive && !networkDown &&
            currentCombination == combination &&
            sessionGen == this.sessionGen &&
            networkKey == this.networkKey &&
            ownershipEpoch == this.ownershipEpoch &&
            incarnationBound(tunnelValidations, currentValidations) &&
            // No stamp and no clock is the legacy snapshot
            // shape; a clock with no stamp, or a stamp aged
            // past the bound, defers like any stale shape.
            ((evidenceAtMs <= 0L && nowMs <= 0L) ||
                evidenceFresh(evidenceAtMs, nowMs))
    }

    /**
     * One ghost incident across every phase: list, selection,
     * watcher, teardown, recovery and handover share this
     * avoidance, this recorded set and this condemnation
     * budget, so phase-local rounds can never stack into an
     * unbounded escape. The budget is two carriers times the
     * incident verdict length (3), the bound each phase used
     * to claim for itself alone.
     *
     * Waiting out a dead outside road preserves the incident
     * whole: avoidance still blocks the remembered ghost on
     * recovery, and a combination already recorded is never
     * recorded again as a second incident. Only healthy
     * proof, a network ground change or a new session clears
     * it, through [EMPTY].
     */
    // ------------------------------------------------------------- incident
    // One incident is shared by every phase of a session. Its budget
    // and recorded set are the bound that keeps list, selection,
    // watcher, recovery and handover from stacking separate escapes
    // into an unbounded restart cycle on a jammed road.
    data class Incident(
        val avoidance: Avoidance = Avoidance.EMPTY,
        val recorded: Set<Combination> = emptySet(),
        val condemnations: Int = 0,
        val jamWaits: Int = 0,
    ) {
        data class Outcome(
            val incident: Incident,
            val lead: Lead,
            val firstRecord: Boolean,
            /**
             * The exact combination was already recorded in
             * this incident: avoidance and the condemnation
             * budget stand unchanged, nothing is recorded
             * again, and the duplicate never counts toward a
             * Cloudflare-road jam. The caller may still run
             * the escape restart the standing avoidance
             * already aims (flipAllowed counts this as
             * condemn success), but must not record a second
             * persistent ghost incident for it.
             */
            val alreadyCondemned: Boolean = false,
        )

        val budgetSpent: Boolean
            get() = condemnations >= MAX_CONDEMNATIONS_PER_INCIDENT

        /**
         * Null when the shared incident budget is spent on a
         * new combination. Condemning an exact combination
         * already recorded is idempotent, budget spent or
         * not: the same incident stands, flagged
         * [Outcome.alreadyCondemned], with the lead the
         * standing avoidance already gives it.
         */
        fun condemn(combo: Combination): Outcome? {
            if (combo in recorded) {
                return Outcome(
                    incident = this,
                    lead = if (combo.nameKey in avoidance.condemnedNames) {
                        Lead.OTHER_CARRIER
                    } else {
                        Lead.SAME_CARRIER
                    },
                    firstRecord = false,
                    alreadyCondemned = true,
                )
            }
            if (budgetSpent) return null
            val (next, lead) = GhostEntryGuard.condemn(avoidance, combo)
            return Outcome(
                incident = copy(
                    avoidance = next,
                    recorded = recorded + combo,
                    condemnations = condemnations + 1,
                ),
                lead = lead,
                firstRecord = true,
            )
        }

        /**
         * Received-bytes proof judged against the RX gate:
         * small received deltas (greeting drip, witness
         * bytes, keepalives) preserve the incident whole,
         * avoidance included, so a ghost cannot be
         * un-condemned by trickle. Only bulk received bytes
         * at or past [RX_PROOF_BYTES] clear it, because the
         * road then actually carried.
         */
        fun afterProof(rxDelta: Long): Incident =
            if (rxDelta >= RX_PROOF_BYTES) EMPTY else this

        /** Outside-dead waiting changes nothing in the incident. */
        fun afterOutsideWait(): Incident = this

        /**
         * One bounded Cloudflare-road-jam wait. Null when the
         * incident's jam waits are spent: after that the road
         * is reported jammed and the phase stops, it never
         * cycles memory or restarts without bound.
         */
        fun noteJamWait(): Incident? =
            if (jamWaits >= MAX_JAM_WAITS_PER_INCIDENT) null
            else copy(jamWaits = jamWaits + 1)

        companion object {
            val EMPTY = Incident()
        }
    }

    const val MAX_CONDEMNATIONS_PER_INCIDENT = 6
    const val MAX_JAM_WAITS_PER_INCIDENT = 2

    /**
     * Condemn one ghost combination inside the incident.
     * Returns the grown avoidance and the escape lead.
     */
    fun condemn(avoidance: Avoidance, combo: Combination): Pair<Avoidance, Lead> {
        val exact = avoidance.exact + combo
        val peers = if (combo.peer != null) {
            avoidance.condemnedPeers + (combo.carrier to combo.peer)
        } else {
            avoidance.condemnedPeers
        }
        val pinnedGhostsUnderName = exact.count {
            it.nameKey == combo.nameKey && it.pinnedPeer && it.peer != null
        }
        val nameCondemned = !combo.pinnedPeer || pinnedGhostsUnderName >= 2
        return if (nameCondemned) {
            Avoidance(
                exact = exact,
                condemnedPeers = peers,
                condemnedNames = avoidance.condemnedNames + combo.nameKey,
            ) to Lead.OTHER_CARRIER
        } else {
            Avoidance(
                exact = exact,
                condemnedPeers = peers,
                condemnedNames = avoidance.condemnedNames,
            ) to Lead.SAME_CARRIER
        }
    }

    /**
     * A planned combination may run unless its name, on
     * this family road, is condemned. Family defaults to
     * both, the pre-forced-family road, so old callers keep
     * their exact meaning.
     */
    fun planAllowed(
        avoidance: Avoidance,
        carrier: String,
        sni: String,
        fingerprint: String,
        family: String = "both",
    ): Boolean =
        NameKey(carrier, sni, fingerprint, family) !in avoidance.condemnedNames

    /** Proven peers still allowed to pin for this carrier. */
    fun allowedPeers(
        avoidance: Avoidance,
        carrier: String,
        peers: List<String>,
    ): List<String> = peers.filter { (carrier to it) !in avoidance.condemnedPeers }

    /**
     * Persistent gentle demotion: only after ghosting in two
     * separate incidents, and only the pinned lead. The peer
     * stays in the proven list; a scan may select it again
     * and an RX-proven success clears the record.
     */
    fun shouldDemotePeer(ghostIncidents: Int): Boolean = ghostIncidents >= 2

    /**
     * What the evidence actually names. The app must learn
     * when NOT to insist on memory: a ghost combination is
     * escaped, a dead user network is waited out, an unknown
     * outside road defers, an entry that crosses with zero
     * exits suspects the pool, and a bounded escape that
     * ghosted on both carriers while the outside road lives
     * is the road toward Cloudflare jammed, not the user's
     * network and not one remembered combination.
     */
    enum class RoadClass {
        ENTRY_COMBINATION_GHOST,
        EXIT_POOL_SUSPECT,
        USER_NETWORK_DEAD,
        USER_NETWORK_UNKNOWN,
        CLOUDFLARE_ROAD_JAM,
        NO_VERDICT,
    }

    /**
     * Jam is bounded evidence, never a guess: the whole
     * shared condemnation budget spent and condemned names
     * standing on both carriers, while the verdict's outside
     * witness answered. One carrier or one name ghosting is
     * still a combination to escape, not a jammed road.
     */
    fun isCloudflareRoadJam(avoidance: Avoidance, condemnations: Int): Boolean =
        condemnations >= MAX_CONDEMNATIONS_PER_INCIDENT &&
            avoidance.condemnedNames.map { it.carrier }.distinct().size >= 2

    fun roadClass(
        verdict: Verdict,
        avoidance: Avoidance = Avoidance.EMPTY,
        condemnations: Int = 0,
    ): RoadClass = when (verdict) {
        Verdict.GHOST -> if (isCloudflareRoadJam(avoidance, condemnations)) {
            RoadClass.CLOUDFLARE_ROAD_JAM
        } else {
            RoadClass.ENTRY_COMBINATION_GHOST
        }
        Verdict.ENTRY_ALIVE -> RoadClass.EXIT_POOL_SUSPECT
        Verdict.WAIT_OUTSIDE -> RoadClass.USER_NETWORK_DEAD
        Verdict.DEFER -> RoadClass.USER_NETWORK_UNKNOWN
        Verdict.NO_VERDICT -> RoadClass.NO_VERDICT
    }

    /**
     * Bulk data-plane proof. Handshake, greeting, validation
     * and Aether's exitloc road figure prove nothing: only
     * received bytes past the RX gate, or candidates that
     * actually proved through the chain, say the road
     * carries. The entry witness crossing is small data: it
     * clears the combination and suspects the pool, it is
     * not bulk proof and never relearns memory by itself.
     */
    const val RX_PROOF_BYTES = 4096L

    fun dataPlaneProved(receivedBytes: Long, provedCandidates: Int): Boolean =
        receivedBytes >= RX_PROOF_BYTES || provedCandidates > 0

    /**
     * Recovery escalation after exit-side exhaustion, pure.
     * Device log 2026-12-28: a five-config Saved pool
     * trace-failed six times, four spares failed proof and
     * restored unproven, two whole-pool rounds tested four
     * and proved none while the entry witness crossed small
     * data, core download stayed frozen and TUN trickle in
     * both directions kept reading as flowing traffic. The
     * same pool proved at once behind a fresh entry.
     *
     * Small witness data and trickle therefore protect the
     * entry only until the exit side is exhausted: a whole
     * eligible pool proving none, or repeated trace failure
     * reaching the standing incident verdict length, with
     * no bulk received core download since the incident
     * baseline, escalates to one entry restart. This is
     * not a ghost verdict and condemns no combination or
     * learned memory; the restart rides the standing plan.
     * Bulk received download at the caller's standing busy
     * threshold is real carriage and blocks escalation, so
     * one trace failure beside a flowing download never
     * restarts the entry. Already-escalated incidents do
     * not escalate again until proof or ground change
     * resets them, bounding same-dead-config rounds.
     */
    fun shouldEscalateEntryRestart(
        traceFailures: Int,
        incidentVerdictLimit: Int,
        wholePoolExhausted: Boolean,
        coreDownloadDeltaBytes: Long,
        bulkReceivedThresholdBytes: Long,
        alreadyEscalated: Boolean,
        bulkReceivedFresh: Boolean = false,
    ): Boolean {
        if (alreadyEscalated) return false
        if (bulkReceivedFresh) return false
        if (coreDownloadDeltaBytes >= bulkReceivedThresholdBytes) {
            return false
        }
        return wholePoolExhausted ||
            traceFailures >= incidentVerdictLimit
    }

    /**
     * Which ghost deferrals refund an incident verdict.
     * A busy probe gate and an unknown outside road judged
     * nothing, so they refund. Stale fill evidence judged
     * plenty: the serve proof failed, only the refill
     * binding aged out. Refunding it let every spare proof
     * failure in the 2026-12-28 log spend and refund the
     * same verdict, so the incident cap never landed and
     * the loop ran until the pool was empty. Stale
     * evidence still condemns nobody; it simply counts.
     */
    fun deferRefundsIncidentVerdict(deferReason: String?): Boolean =
        deferReason == "gate-busy" || deferReason == "outside-unknown"

    /**
     * Persistent ghost evidence for one carrier: a bounded
     * list of records, one per exact combination keyed by
     * SNI, fingerprint and peer, where a null peer is the
     * name-only record a scan ghost with no revealed
     * gateway leaves. A single record per carrier forgot
     * every earlier combination the moment another ghosted,
     * so alternating ghosts never demoted anything; the
     * list keeps them all, bounded by
     * [MAX_MEMORY_RECORDS] with the stalest evicted first.
     *
     * [incidents] counts separate incidents of the exact
     * combination, [nameIncidents] separate incidents of
     * the same SNI and fingerprint on any peer, so
     * recurrence under a fresh peer still teaches the
     * name. Both cap at [MAX_MEMORY_INCIDENTS] and decay
     * one step per [MEMORY_DECAY_MS] without recurrence,
     * so demotion lifts with time instead of insisting
     * forever. Decay is applied BEFORE a new incident
     * increments: a record that decayed to zero and ghosts
     * again starts at one, it does not resurrect its old
     * count. The learned winner and proven peer list stand
     * untouched beside these records; demotion only
     * removes the memory lead: a demoted head peer scans
     * first with no peer pinned behind it, a demoted name
     * rotates in its natural place with no peer pinned
     * under it. An RX-proven success clears only the
     * matching record, because only that road just
     * carried bulk.
     */
    // ---------------------------------------------------- persistent memory
    // Records live in AetherSupervisor's per-network, per-carrier
    // learned store; the shapes and demotion rules live here. Carrier
    // separation is structural: a ghost on h2 teaches nothing about
    // h3 memory, and the reverse. Demotion removes a lead, never a
    // proven peer, and decay plus RX proof restore standing.
    /** Persistent record identity: name, family and peer. */
    data class MemoryKey(
        val sni: String,
        val fingerprint: String,
        val peer: String?,
        val family: String = "both",
    )

    data class MemoryEvidence(
        val sni: String,
        val fingerprint: String,
        val peer: String?,
        val incidents: Int,
        val nameIncidents: Int,
        val lastGhostAtMs: Long,
        val family: String = "both",
    ) {
        /** Exact record key: name, family and peer, null peer name-only. */
        val key: MemoryKey
            get() = MemoryKey(sni, fingerprint, peer, family)

        private fun decayed(count: Int, nowMs: Long): Int {
            if (lastGhostAtMs <= 0L || nowMs <= lastGhostAtMs) return count
            val steps = (nowMs - lastGhostAtMs) / MEMORY_DECAY_MS
            return (count - steps).coerceAtLeast(0L).toInt()
        }

        fun effectiveIncidents(nowMs: Long): Int = decayed(incidents, nowMs)

        fun effectiveNameIncidents(nowMs: Long): Int =
            decayed(nameIncidents, nowMs)

        fun peerDemoted(nowMs: Long): Boolean =
            peer != null && shouldDemotePeer(effectiveIncidents(nowMs))

        fun nameDemoted(nowMs: Long): Boolean =
            effectiveNameIncidents(nowMs) >= 2

        /**
         * Proven peers that may still pin as the memory
         * lead beside this one record. A demoted head peer
         * means scan first: no peer pins at all, the next
         * proven peer is not promoted into the lead the
         * evidence just removed. A demoted peer behind the
         * head simply leaves the pin queue.
         */
        fun leadPeers(peers: List<String>, nowMs: Long): List<String> =
            leadPeers(listOf(this), peers, nowMs)

        /** RX bulk proof of this exact road clears the record. */
        fun clearedByRx(): MemoryEvidence? = null

        /**
         * This record beside an RX-proven combination:
         * cleared only when the proof matches it. A
         * name-only record is cleared by any peer proving
         * under its name; a peer record only by that peer
         * proving under its name, so an unknown or moved
         * gateway credits nobody.
         */
        fun clearedByRx(
            proofSni: String,
            proofFingerprint: String,
            proofPeer: String?,
            proofFamily: String = "both",
        ): MemoryEvidence? =
            if (sni == proofSni && fingerprint == proofFingerprint &&
                family == proofFamily &&
                (peer == null || peer == proofPeer)
            ) {
                null
            } else {
                this
            }

        companion object {
            /**
             * Record one separate ghost incident into the
             * carrier's bounded record list. The matching
             * exact record increments from its decayed
             * count; same-name records keep their own exact
             * counts and take the fresh name count, so
             * alternating peers under one name demote both
             * peers and the name. A null-peer combination
             * records name-only evidence.
             */
            fun recordGhost(
                records: List<MemoryEvidence>,
                combo: Combination,
                nowMs: Long,
            ): List<MemoryEvidence> {
                val nameBase = records
                    .filter {
                        it.sni == combo.sni && it.fingerprint == combo.fingerprint &&
                            it.family == combo.family
                    }
                    .maxOfOrNull { it.effectiveNameIncidents(nowMs) } ?: 0
                val nameIncidents = minOf(nameBase + 1, MAX_MEMORY_INCIDENTS)
                val exact = records.firstOrNull {
                    it.sni == combo.sni && it.fingerprint == combo.fingerprint &&
                        it.family == combo.family && it.peer == combo.peer
                }
                val recorded = MemoryEvidence(
                    sni = combo.sni,
                    fingerprint = combo.fingerprint,
                    peer = combo.peer,
                    family = combo.family,
                    incidents = minOf(
                        (exact?.effectiveIncidents(nowMs) ?: 0) + 1,
                        MAX_MEMORY_INCIDENTS,
                    ),
                    nameIncidents = nameIncidents,
                    lastGhostAtMs = nowMs,
                )
                val kept = records.mapNotNull { old ->
                    when {
                        old.key == recorded.key -> null
                        old.sni == combo.sni &&
                            old.fingerprint == combo.fingerprint &&
                            old.family == combo.family ->
                            old.copy(
                                nameIncidents = maxOf(
                                    old.effectiveNameIncidents(nowMs),
                                    nameIncidents,
                                ),
                            )
                        else -> old
                    }
                }
                return boundRecords(kept + recorded, nowMs, keep = recorded.key)
            }

            /**
             * One-record form kept for callers holding a
             * single record: the matching record after this
             * incident, decay applied before the increment.
             */
            fun recordGhost(
                old: MemoryEvidence?,
                combo: Combination,
                nowMs: Long,
            ): MemoryEvidence =
                recordGhost(listOfNotNull(old), combo, nowMs)
                    .first {
                        it.key == MemoryKey(
                            combo.sni, combo.fingerprint, combo.peer, combo.family,
                        )
                    }

            /**
             * Bound the list: fully decayed records evict
             * first, then the stalest, never the record
             * just written. Dedupe by exact key keeps the
             * freshest evidence, which is also how a
             * migrated old single record merges in.
             */
            fun boundRecords(
                records: List<MemoryEvidence>,
                nowMs: Long,
                keep: MemoryKey? = null,
            ): List<MemoryEvidence> {
                val deduped = records
                    .groupBy { it.key }
                    .values
                    .map { group ->
                        group.maxWithOrNull(
                            compareBy<MemoryEvidence> { it.lastGhostAtMs }
                                .thenBy { it.incidents }
                                .thenBy { it.nameIncidents },
                        )!!
                    }
                if (deduped.size <= MAX_MEMORY_RECORDS) return deduped
                val evictable = deduped
                    .filter { it.key != keep }
                    .sortedWith(
                        compareBy<MemoryEvidence> {
                            if (it.effectiveIncidents(nowMs) == 0 &&
                                it.effectiveNameIncidents(nowMs) == 0
                            ) {
                                0
                            } else {
                                1
                            }
                        }.thenBy { it.lastGhostAtMs }
                            .thenBy { it.effectiveIncidents(nowMs) },
                    )
                val evict = evictable
                    .take(deduped.size - MAX_MEMORY_RECORDS)
                    .map { it.key }
                    .toSet()
                return deduped.filter { it.key !in evict }
            }
        }
    }

    const val MAX_MEMORY_INCIDENTS = 4

    /** Ghost records kept per carrier, stalest evicted past this. */
    const val MAX_MEMORY_RECORDS = 8

    /** One decay step per week without recurrence. */
    const val MEMORY_DECAY_MS = 7L * 24L * 60L * 60L * 1000L

    /** The exact record for one combination, if it stands. */
    fun memoryRecord(
        records: List<MemoryEvidence>,
        sni: String,
        fingerprint: String,
        peer: String?,
        family: String = "both",
    ): MemoryEvidence? = records.firstOrNull {
        it.sni == sni && it.fingerprint == fingerprint &&
            it.family == family && it.peer == peer
    }

    /** Name demotion for one SNI and fingerprint on one family road, any peer. */
    fun nameDemoted(
        records: List<MemoryEvidence>,
        sni: String,
        fingerprint: String,
        nowMs: Long,
        family: String = "both",
    ): Boolean = records.any {
        it.sni == sni && it.fingerprint == fingerprint &&
            it.family == family && it.nameDemoted(nowMs)
    }

    /**
     * SNI demotion under any fingerprint. The prescribed
     * MCI name is fronted by SNI alone, so a name that
     * ghosted demoted under any fingerprint is not
     * re-fronted by prescription; it keeps its natural
     * rotation place.
     */
    fun sniDemoted(
        records: List<MemoryEvidence>,
        sni: String,
        nowMs: Long,
    ): Boolean = sni.isNotEmpty() && records.any {
        it.sni == sni && it.family == "both" && it.nameDemoted(nowMs)
    }

    /** Peers demoted from the pinned lead under any name. */
    fun demotedPeers(
        records: List<MemoryEvidence>,
        nowMs: Long,
    ): Set<String> = records
        .filter { it.peerDemoted(nowMs) }
        .mapNotNull { it.peer }
        .toSet()

    /**
     * Proven peers that may pin beside the whole record
     * list. A demoted head peer scans first: the pin list
     * is empty and the next peer is not promoted into the
     * removed lead. Demoted peers behind the head leave
     * the queue; the proven list itself is never touched.
     */
    fun leadPeers(
        records: List<MemoryEvidence>,
        peers: List<String>,
        nowMs: Long,
    ): List<String> {
        val demoted = demotedPeers(records, nowMs)
        if (peers.firstOrNull() in demoted) return emptyList()
        return peers.filter { it !in demoted }
    }

    /**
     * RX bulk proof clears only the matching record:
     * same name, and the same peer or a name-only record.
     * Every other combination's evidence stands, because
     * this proof says nothing about its road.
     */
    fun clearedByRx(
        records: List<MemoryEvidence>,
        sni: String,
        fingerprint: String,
        peer: String?,
        family: String = "both",
    ): List<MemoryEvidence> = records.mapNotNull {
        it.clearedByRx(sni, fingerprint, peer, family)
    }
}
