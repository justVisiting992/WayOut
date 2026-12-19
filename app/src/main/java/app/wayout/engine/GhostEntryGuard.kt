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
 * Persistent memory is gentler still: a peer ghosting in
 * two separate incidents is demoted from the pinned lead
 * (scan first, same name), never removed from the proven
 * list, and one RX-proven success clears the record. One
 * transient ghost changes nothing persistent.
 */
object GhostEntryGuard {

    /** Exact spawn identity. Peer null means scan-selected or unknown. */
    data class Combination(
        val carrier: String,
        val sni: String,
        val fingerprint: String,
        val peer: String?,
        val pinnedPeer: Boolean,
    ) {
        val nameKey: Triple<String, String, String>
            get() = Triple(carrier, sni, fingerprint)
    }

    data class Avoidance(
        val exact: Set<Combination> = emptySet(),
        val condemnedPeers: Set<Pair<String, String>> = emptySet(),
        val condemnedNames: Set<Triple<String, String, String>> = emptySet(),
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
     * Evidence snapshot bound before the witnesses run: the
     * exact combination, session, network ground and
     * ownership epoch the zero shape was gathered under.
     * Witnesses take seconds; if any of these moved while
     * they ran, the verdict belongs to a road that no longer
     * stands and must defer instead of condemning whatever
     * combination stands now.
     */
    data class Evidence(
        val combination: Combination,
        val sessionGen: Int,
        val networkKey: String?,
        val ownershipEpoch: Int,
        val strongZeroShape: Boolean,
        val proved: Int,
    ) {
        fun stillBound(
            currentCombination: Combination?,
            sessionGen: Int,
            networkKey: String?,
            ownershipEpoch: Int,
            sessionAlive: Boolean,
            networkDown: Boolean,
        ): Boolean = sessionAlive && !networkDown &&
            currentCombination == combination &&
            sessionGen == this.sessionGen &&
            networkKey == this.networkKey &&
            ownershipEpoch == this.ownershipEpoch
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
        )

        val budgetSpent: Boolean
            get() = condemnations >= MAX_CONDEMNATIONS_PER_INCIDENT

        /** Null when the shared incident budget is spent. */
        fun condemn(combo: Combination): Outcome? {
            if (budgetSpent) return null
            val (next, lead) = GhostEntryGuard.condemn(avoidance, combo)
            return Outcome(
                incident = copy(
                    avoidance = next,
                    recorded = recorded + combo,
                    condemnations = condemnations + 1,
                ),
                lead = lead,
                firstRecord = combo !in recorded,
            )
        }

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

    /** A planned combination may run unless its name is condemned. */
    fun planAllowed(
        avoidance: Avoidance,
        carrier: String,
        sni: String,
        fingerprint: String,
    ): Boolean = Triple(carrier, sni, fingerprint) !in avoidance.condemnedNames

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
            avoidance.condemnedNames.map { it.first }.distinct().size >= 2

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
     * Persistent ghost evidence for one carrier, bounded and
     * decaying, never deleted. [incidents] counts separate
     * incidents of the exact combination, [nameIncidents]
     * separate incidents of the same SNI and fingerprint on
     * any peer, so recurrence under a fresh peer still
     * teaches the name. Both cap at [MAX_MEMORY_INCIDENTS]
     * and decay one step per [MEMORY_DECAY_MS] without
     * recurrence, so demotion lifts with time instead of
     * insisting forever. The learned winner and proven peer
     * list stand untouched beside this record; demotion only
     * removes the memory lead: the peer scans first instead
     * of pinning, the name rotates in its natural place
     * instead of leading. An RX-proven success clears the
     * record whole, because the road just carried bulk.
     */
    data class MemoryEvidence(
        val sni: String,
        val fingerprint: String,
        val peer: String,
        val incidents: Int,
        val nameIncidents: Int,
        val lastGhostAtMs: Long,
    ) {
        private fun decayed(count: Int, nowMs: Long): Int {
            if (lastGhostAtMs <= 0L || nowMs <= lastGhostAtMs) return count
            val steps = (nowMs - lastGhostAtMs) / MEMORY_DECAY_MS
            return (count - steps).coerceAtLeast(0L).toInt()
        }

        fun effectiveIncidents(nowMs: Long): Int = decayed(incidents, nowMs)

        fun effectiveNameIncidents(nowMs: Long): Int =
            decayed(nameIncidents, nowMs)

        fun peerDemoted(nowMs: Long): Boolean =
            shouldDemotePeer(effectiveIncidents(nowMs))

        fun nameDemoted(nowMs: Long): Boolean =
            effectiveNameIncidents(nowMs) >= 2

        /** Proven peers that may still pin as the memory lead. */
        fun leadPeers(peers: List<String>, nowMs: Long): List<String> =
            if (peerDemoted(nowMs)) peers.filter { it != peer } else peers

        /** RX bulk proof clears the record; memory leads again. */
        fun clearedByRx(): MemoryEvidence? = null

        companion object {
            /** Record one separate ghost incident, bounded. */
            fun recordGhost(
                old: MemoryEvidence?,
                combo: Combination,
                nowMs: Long,
            ): MemoryEvidence {
                val peer = combo.peer ?: old?.peer ?: ""
                val sameName = old != null && old.sni == combo.sni &&
                    old.fingerprint == combo.fingerprint
                val sameExact = sameName && old.peer == peer
                return MemoryEvidence(
                    sni = combo.sni,
                    fingerprint = combo.fingerprint,
                    peer = peer,
                    incidents = when {
                        sameExact -> minOf(old.incidents + 1, MAX_MEMORY_INCIDENTS)
                        else -> 1
                    },
                    nameIncidents = when {
                        sameName -> minOf(old.nameIncidents + 1, MAX_MEMORY_INCIDENTS)
                        else -> 1
                    },
                    lastGhostAtMs = nowMs,
                )
            }
        }
    }

    const val MAX_MEMORY_INCIDENTS = 4

    /** One decay step per week without recurrence. */
    const val MEMORY_DECAY_MS = 7L * 24L * 60L * 60L * 1000L
}
