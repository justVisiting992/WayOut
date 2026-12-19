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
 * with a zero-add spare refill, or a sole pick whose exit
 * verdict the dead entry invalidates), the entry-alone
 * witness failing on every host, and the outside-tunnel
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
            null -> Verdict.DEFER
            Outside.DEAD -> Verdict.WAIT_OUTSIDE
            Outside.ONLINE, Outside.ONLINE_SLOW, Outside.UNKNOWN -> Verdict.GHOST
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
}
