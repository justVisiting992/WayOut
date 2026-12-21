// SPDX-License-Identifier: AGPL-3.0-only
namespace WayOut.Core;

/// <summary>
/// Port of Android GhostEntryGuard.kt, decision logic only.
/// The ghost shape: a remembered gateway, SNI and fingerprint greet
/// and validate, then no data crosses (device log 2026-12-19).
/// The verdict needs three independent legs, never greeting: a strong
/// zero-answer shape, the entry-alone witness failing on every host,
/// and the outside-tunnel witness (1.1.1.1, 8.8.8.8, 9.9.9.9 sequential)
/// answering. Entry witness alive means the pool or road collapse is
/// suspect and nothing is condemned. Outside dead means wait, never
/// condemn. Unknown or busy-gate evidence defers.
///
/// Condemnation is monotonic inside one incident and never deletes
/// learned memory. A pinned peer ghosting first condemns only that
/// peer; a scan-selected gateway ghosting, or a second pinned peer
/// ghosting under the same name, condemns the whole carrier, SNI and
/// fingerprint combination and the other carrier leads. The condemned
/// set only grows, so escape progresses peer, scan, other carrier,
/// next SNI, next fingerprint, and cannot oscillate back to a ghost.
///
/// Persistent memory is gentler: a bounded record list per carrier,
/// keyed by name and peer. A peer ghosting in two separate incidents
/// is demoted from the pinned lead, never removed from the proven
/// list, and one RX-proven success clears only the matching record.
/// One transient ghost changes nothing persistent.
///
/// No IO, no threads, no clock of its own: callers pass nowMs.
/// Handshake, greeting, validation, ping and exitloc prove nothing
/// about bulk carriage; proof is received bytes past RxProofBytes or
/// candidates proved through the chain.
/// </summary>
public static class GhostEntryGuard
{
    public const long RxProofBytes = BrainConstants.RxProofBytes;
    public const int MaxCondemnedPeerRejectionsPerStart = 3;
    public const int MaxCondemnationsPerIncident = 6;
    public const int MaxJamWaitsPerIncident = 2;
    public const int MaxMemoryIncidents = 4;
    public const int MaxMemoryRecords = 8;
    public const long MemoryDecayMs = 7L * 24L * 60L * 60L * 1000L;

    /// <summary>Exact spawn identity. Peer null means scan-selected or unknown.</summary>
    public sealed record Combination(
        string Carrier,
        string Sni,
        string Fingerprint,
        string? Peer,
        bool PinnedPeer)
    {
        public (string, string, string) NameKey => (Carrier, Sni, Fingerprint);
    }

    public sealed record Avoidance(
        IReadOnlySet<Combination> Exact,
        IReadOnlySet<(string, string)> CondemnedPeers,
        IReadOnlySet<(string, string, string)> CondemnedNames)
    {
        public bool IsEmpty =>
            Exact.Count == 0 && CondemnedPeers.Count == 0 && CondemnedNames.Count == 0;

        // Frozen, never a castable HashSet: Empty is shared process
        // wide, and one caller mutating it would poison every incident.
        public static readonly Avoidance Empty = new(
            System.Collections.Frozen.FrozenSet<Combination>.Empty,
            System.Collections.Frozen.FrozenSet<(string, string)>.Empty,
            System.Collections.Frozen.FrozenSet<(string, string, string)>.Empty);
    }

    public enum Outside { Online, OnlineSlow, Dead, Unknown }

    public enum Verdict { Ghost, EntryAlive, WaitOutside, Defer, NoVerdict }

    public enum Lead { SameCarrier, OtherCarrier }

    public enum WatcherAction { Defer, WaitOutside, RecoverEntry, SwitchExit }

    public enum GreetingPeerVerdict { Accept, RejectCondemnedPeer }

    public enum RoadClass
    {
        EntryCombinationGhost,
        ExitPoolSuspect,
        UserNetworkDead,
        UserNetworkUnknown,
        CloudflareRoadJam,
        NoVerdict,
    }

    /// <summary>The three-leg classify verdict, Android order preserved.</summary>
    public static Verdict Classify(
        bool strongZeroShape,
        int proved,
        bool? entryWitness,
        Outside? outside,
        bool cancelled = false,
        bool networkDown = false,
        bool servingLive = false)
    {
        if (cancelled || networkDown || servingLive) return Verdict.NoVerdict;
        if (proved > 0) return Verdict.EntryAlive;
        if (!strongZeroShape) return Verdict.NoVerdict;
        if (entryWitness is null) return Verdict.Defer;
        if (entryWitness.Value) return Verdict.EntryAlive;
        return outside switch
        {
            null or Outside.Unknown => Verdict.Defer,
            Outside.Dead => Verdict.WaitOutside,
            Outside.Online or Outside.OnlineSlow => Verdict.Ghost,
            _ => Verdict.Defer,
        };
    }

    public static bool ClusterShape(int distinctTested, int proved) =>
        proved == 0 && distinctTested >= DeadMemoryGuard.ClusterMinDistinct;

    /// <summary>Country rejections prove traffic, so they count as proved.</summary>
    public static int ServeProved(int added, int countryRejected) =>
        added + countryRejected;

    public static bool ServeStrongShape(int refillTested, int added, int countryRejected) =>
        ClusterShape(refillTested, ServeProved(added, countryRejected));

    // Strong shape needs at least GhostMinZeroProved distinct failed
    // candidates, whole small pool or not: fewer failures than that
    // cannot separate a ghost entry from a small dead pool, so a
    // 3-of-3 round never condemns (M6).
    public static bool WholePoolExhaustedShape(int distinctTested, int proved, int poolSize) =>
        proved == 0 && poolSize >= BrainConstants.GhostMinZeroProved &&
        distinctTested >= poolSize;

    public static bool StrongZeroShape(int distinctTested, int proved, int poolSize) =>
        proved == 0 && distinctTested >= BrainConstants.GhostMinZeroProved &&
        (ClusterShape(distinctTested, proved) ||
         WholePoolExhaustedShape(distinctTested, proved, poolSize));

    public static bool FlipAllowed(
        Verdict verdict,
        bool condemnSucceeded,
        bool alreadyCondemned = false) =>
        verdict == Verdict.Ghost && (condemnSucceeded || alreadyCondemned);

    /// <summary>Watcher action table, Android order preserved.</summary>
    public static WatcherAction DecideWatcherAction(
        bool? entryAlive,
        Verdict? verdict,
        bool condemnSucceeded = false,
        bool alreadyCondemned = false,
        bool lastVerdictWasEntry = false)
    {
        if (entryAlive is null) return WatcherAction.Defer;
        if (entryAlive.Value) return WatcherAction.SwitchExit;
        return verdict switch
        {
            Verdict.WaitOutside => WatcherAction.WaitOutside,
            Verdict.Defer or Verdict.NoVerdict or null => WatcherAction.Defer,
            Verdict.EntryAlive => WatcherAction.SwitchExit,
            Verdict.Ghost when condemnSucceeded => WatcherAction.RecoverEntry,
            Verdict.Ghost when lastVerdictWasEntry => WatcherAction.SwitchExit,
            Verdict.Ghost when alreadyCondemned => WatcherAction.RecoverEntry,
            Verdict.Ghost => WatcherAction.Defer,
            _ => WatcherAction.Defer,
        };
    }

    public static bool PeerCondemned(Avoidance avoidance, string carrier, string? peer) =>
        peer is not null && avoidance.CondemnedPeers.Contains((carrier, peer));

    public static GreetingPeerVerdict GreetingPeerVerdictFor(
        Avoidance avoidance, string carrier, string? peer) =>
        PeerCondemned(avoidance, carrier, peer)
            ? GreetingPeerVerdict.RejectCondemnedPeer
            : GreetingPeerVerdict.Accept;

    public static bool MovedToCondemnedPeer(
        Avoidance avoidance,
        string carrier,
        string? previousPeer,
        string? newPeer,
        bool rxProved) =>
        !rxProved && newPeer != previousPeer &&
        PeerCondemned(avoidance, carrier, newPeer);

    /// <summary>Evidence bound to the spawn that produced it.</summary>
    public sealed record Evidence(
        Combination Combination,
        int SessionGen,
        string? NetworkKey,
        int OwnershipEpoch,
        bool StrongZeroShape,
        int Proved)
    {
        public bool StillBound(
            Combination? currentCombination,
            int sessionGen,
            string? networkKey,
            int ownershipEpoch,
            bool sessionAlive,
            bool networkDown) =>
            sessionAlive && !networkDown &&
            currentCombination == Combination &&
            sessionGen == SessionGen &&
            networkKey == NetworkKey &&
            ownershipEpoch == OwnershipEpoch;
    }

    /// <summary>The shared incident: avoidance plus shared budgets.</summary>
    public sealed record Incident(
        Avoidance Avoidance,
        IReadOnlySet<Combination> Recorded,
        int Condemnations,
        int JamWaits)
    {
        public Incident() : this(
            Avoidance.Empty,
            System.Collections.Frozen.FrozenSet<Combination>.Empty, 0, 0)
        {
        }

        public static readonly Incident Empty = new();

        public sealed record Outcome(
            Incident Incident,
            Lead Lead,
            bool FirstRecord,
            bool AlreadyCondemned = false);

        public bool BudgetSpent => Condemnations >= MaxCondemnationsPerIncident;

        public Outcome? Condemn(Combination combo)
        {
            if (Recorded.Contains(combo))
            {
                return new Outcome(
                    this,
                    Avoidance.CondemnedNames.Contains(combo.NameKey)
                        ? Lead.OtherCarrier
                        : Lead.SameCarrier,
                    FirstRecord: false,
                    AlreadyCondemned: true);
            }
            if (BudgetSpent) return null;
            var (next, lead) = GhostEntryGuard.Condemn(Avoidance, combo);
            var recorded = new HashSet<Combination>(Recorded) { combo };
            return new Outcome(
                this with
                {
                    Avoidance = next,
                    Recorded = System.Collections.Frozen.FrozenSet.ToFrozenSet(recorded),
                    Condemnations = Condemnations + 1,
                },
                lead,
                FirstRecord: true);
        }

        /// <summary>Bulk RX proof clears the incident whole; trickle preserves it.</summary>
        public Incident AfterProof(long rxDelta) =>
            rxDelta >= RxProofBytes ? Empty : this;

        public Incident AfterOutsideWait() => this;

        public Incident? NoteJamWait() =>
            JamWaits >= MaxJamWaitsPerIncident
                ? null
                : this with { JamWaits = JamWaits + 1 };
    }

    /// <summary>
    /// Condemn one combination. First pinned peer: peer only, same
    /// carrier leads. Scan-selected, or second pinned peer under the
    /// same name: whole name condemned, other carrier leads.
    /// </summary>
    public static (Avoidance, Lead) Condemn(Avoidance avoidance, Combination combo)
    {
        var exact = new HashSet<Combination>(avoidance.Exact) { combo };
        var peers = new HashSet<(string, string)>(avoidance.CondemnedPeers);
        if (combo.Peer is not null) peers.Add((combo.Carrier, combo.Peer));
        int pinnedGhostsUnderName = exact.Count(it =>
            it.NameKey == combo.NameKey && it.PinnedPeer && it.Peer is not null);
        bool nameCondemned = !combo.PinnedPeer || pinnedGhostsUnderName >= 2;
        if (nameCondemned)
        {
            var names = new HashSet<(string, string, string)>(avoidance.CondemnedNames)
            {
                combo.NameKey,
            };
            return (FrozenAvoidance(exact, peers, names), Lead.OtherCarrier);
        }
        return (FrozenAvoidance(exact, peers, avoidance.CondemnedNames), Lead.SameCarrier);
    }

    private static Avoidance FrozenAvoidance(
        HashSet<Combination> exact,
        HashSet<(string, string)> peers,
        IReadOnlySet<(string, string, string)> names) => new(
        System.Collections.Frozen.FrozenSet.ToFrozenSet(exact),
        System.Collections.Frozen.FrozenSet.ToFrozenSet(peers),
        names is System.Collections.Frozen.FrozenSet<(string, string, string)> frozen
            ? frozen
            : System.Collections.Frozen.FrozenSet.ToFrozenSet(names));

    public static bool PlanAllowed(
        Avoidance avoidance, string carrier, string sni, string fingerprint) =>
        !avoidance.CondemnedNames.Contains((carrier, sni, fingerprint));

    public static List<string> AllowedPeers(
        Avoidance avoidance, string carrier, IReadOnlyList<string> peers) =>
        peers.Where(it => !avoidance.CondemnedPeers.Contains((carrier, it))).ToList();

    public static bool ShouldDemotePeer(int ghostIncidents) => ghostIncidents >= 2;

    public static bool IsCloudflareRoadJam(Avoidance avoidance, int condemnations) =>
        condemnations >= MaxCondemnationsPerIncident &&
        avoidance.CondemnedNames.Select(it => it.Item1).Distinct().Count() >= 2;

    public static RoadClass RoadClassFor(
        Verdict verdict, Avoidance? avoidance = null, int condemnations = 0) =>
        verdict switch
        {
            Verdict.Ghost => IsCloudflareRoadJam(avoidance ?? Avoidance.Empty, condemnations)
                ? RoadClass.CloudflareRoadJam
                : RoadClass.EntryCombinationGhost,
            Verdict.EntryAlive => RoadClass.ExitPoolSuspect,
            Verdict.WaitOutside => RoadClass.UserNetworkDead,
            Verdict.Defer => RoadClass.UserNetworkUnknown,
            _ => RoadClass.NoVerdict,
        };

    public static bool DataPlaneProved(long receivedBytes, int provedCandidates) =>
        receivedBytes >= RxProofBytes || provedCandidates > 0;

    /// <summary>
    /// Persistent ghost memory record, per carrier list, keyed by
    /// SNI, fingerprint and peer. Decays one incident per week.
    /// </summary>
    public sealed record MemoryEvidence(
        string Sni,
        string Fingerprint,
        string? Peer,
        int Incidents,
        int NameIncidents,
        long LastGhostAtMs)
    {
        public (string, string, string?) Key => (Sni, Fingerprint, Peer);

        private int Decayed(int count, long nowMs)
        {
            if (LastGhostAtMs <= 0L || nowMs <= LastGhostAtMs) return count;
            long steps = (nowMs - LastGhostAtMs) / MemoryDecayMs;
            return (int)Math.Max(count - steps, 0L);
        }

        public int EffectiveIncidents(long nowMs) => Decayed(Incidents, nowMs);

        public int EffectiveNameIncidents(long nowMs) => Decayed(NameIncidents, nowMs);

        public bool PeerDemoted(long nowMs) =>
            Peer is not null && ShouldDemotePeer(EffectiveIncidents(nowMs));

        public bool NameDemoted(long nowMs) => EffectiveNameIncidents(nowMs) >= 2;

        public List<string> LeadPeers(IReadOnlyList<string> peers, long nowMs) =>
            GhostEntryGuard.LeadPeers(new[] { this }, peers, nowMs);

        /// <summary>RX proof clears only the matching record, never others.</summary>
        public MemoryEvidence? ClearedByRx(
            string proofSni, string proofFingerprint, string? proofPeer) =>
            Sni == proofSni && Fingerprint == proofFingerprint &&
            (Peer is null || Peer == proofPeer)
                ? null
                : this;

        public static List<MemoryEvidence> RecordGhost(
            IReadOnlyList<MemoryEvidence> records, Combination combo, long nowMs)
        {
            int nameBase = records
                .Where(it => it.Sni == combo.Sni && it.Fingerprint == combo.Fingerprint)
                .Select(it => it.EffectiveNameIncidents(nowMs))
                .DefaultIfEmpty(0)
                .Max();
            int nameIncidents = Math.Min(nameBase + 1, MaxMemoryIncidents);
            var exact = records.FirstOrDefault(it =>
                it.Sni == combo.Sni && it.Fingerprint == combo.Fingerprint &&
                it.Peer == combo.Peer);
            var recorded = new MemoryEvidence(
                combo.Sni,
                combo.Fingerprint,
                combo.Peer,
                Math.Min((exact?.EffectiveIncidents(nowMs) ?? 0) + 1, MaxMemoryIncidents),
                nameIncidents,
                nowMs);
            var kept = new List<MemoryEvidence>();
            foreach (var old in records)
            {
                if (old.Key == recorded.Key) continue;
                kept.Add(old.Sni == combo.Sni && old.Fingerprint == combo.Fingerprint
                    ? old with
                    {
                        NameIncidents = Math.Max(
                            old.EffectiveNameIncidents(nowMs), nameIncidents),
                    }
                    : old);
            }
            kept.Add(recorded);
            return BoundRecords(kept, nowMs, recorded.Key);
        }

        public static MemoryEvidence RecordGhost(
            MemoryEvidence? old, Combination combo, long nowMs)
        {
            var records = old is null
                ? new List<MemoryEvidence>()
                : new List<MemoryEvidence> { old };
            return RecordGhost(records, combo, nowMs)
                .First(it => it.Key == (combo.Sni, combo.Fingerprint, combo.Peer));
        }

        public static List<MemoryEvidence> BoundRecords(
            IReadOnlyList<MemoryEvidence> records,
            long nowMs,
            (string, string, string?)? keep = null)
        {
            var deduped = records
                .GroupBy(it => it.Key)
                .Select(group => group
                    .OrderBy(it => it.LastGhostAtMs)
                    .ThenBy(it => it.Incidents)
                    .ThenBy(it => it.NameIncidents)
                    .Last())
                .ToList();
            if (deduped.Count <= MaxMemoryRecords) return deduped;
            var evict = deduped
                .Where(it => keep is null || it.Key != keep.Value)
                .OrderBy(it => it.EffectiveIncidents(nowMs) == 0 &&
                               it.EffectiveNameIncidents(nowMs) == 0 ? 0 : 1)
                .ThenBy(it => it.LastGhostAtMs)
                .ThenBy(it => it.EffectiveIncidents(nowMs))
                .Take(deduped.Count - MaxMemoryRecords)
                .Select(it => it.Key)
                .ToHashSet();
            return deduped.Where(it => !evict.Contains(it.Key)).ToList();
        }
    }

    public static MemoryEvidence? MemoryRecord(
        IReadOnlyList<MemoryEvidence> records,
        string sni,
        string fingerprint,
        string? peer) =>
        records.FirstOrDefault(it =>
            it.Sni == sni && it.Fingerprint == fingerprint && it.Peer == peer);

    public static bool NameDemoted(
        IReadOnlyList<MemoryEvidence> records,
        string sni,
        string fingerprint,
        long nowMs) =>
        records.Any(it =>
            it.Sni == sni && it.Fingerprint == fingerprint && it.NameDemoted(nowMs));

    public static bool SniDemoted(
        IReadOnlyList<MemoryEvidence> records, string sni, long nowMs) =>
        records.Any(it => it.Sni == sni && it.NameDemoted(nowMs));

    public static HashSet<string> DemotedPeers(
        IReadOnlyList<MemoryEvidence> records, long nowMs) =>
        records
            .Where(it => it.PeerDemoted(nowMs))
            .Select(it => it.Peer!)
            .ToHashSet();

    /// <summary>
    /// Demoted head peer scans first, no next peer promoted into its
    /// lead. A demoted peer behind the head leaves the pin queue.
    /// The proven list itself is never touched.
    /// </summary>
    public static List<string> LeadPeers(
        IReadOnlyList<MemoryEvidence> records,
        IReadOnlyList<string> peers,
        long nowMs)
    {
        var demoted = DemotedPeers(records, nowMs);
        if (peers.Count > 0 && demoted.Contains(peers[0])) return new List<string>();
        return peers.Where(it => !demoted.Contains(it)).ToList();
    }

    public static List<MemoryEvidence> ClearedByRx(
        IReadOnlyList<MemoryEvidence> records,
        string sni,
        string fingerprint,
        string? peer) =>
        records
            .Select(it => it.ClearedByRx(sni, fingerprint, peer))
            .Where(it => it is not null)
            .Select(it => it!)
            .ToList();
}
