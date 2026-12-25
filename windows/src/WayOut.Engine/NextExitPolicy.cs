// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Android NextExitPolicy.kt ported whole, pure and
// seeded-testable.
//
// Audit 2026-12-25: selection already sampled and shuffled,
// yet Next exit felt constant-order. The effective set was
// tiny and speed-biased: four ready spares filled by fastest
// completion, drained one by one, then a checked batch whose
// first answering (fastest) candidate always won. The same
// fast nodes therefore recurred in a familiar cycle, in Auto
// and in a country pool alike.
//
// This policy is the founded-shape fix, no new probing:
// remember the last few served exits and prefer candidates
// that are neither a recent exit nor on a recent data
// center, relaxing tier by tier only when the pool is too
// small to honor the preference. The winner among equals is
// uniform random, never first, fastest or list order.
// Cleanness stays display-only and never enters selection;
// star, pin and exact picks bypass this policy entirely in
// the caller, as on Android.
namespace WayOut.Engine;

public static class NextExitPolicy
{
    /// <summary>Served exits remembered for deprioritization.</summary>
    public const int RecentCapacity = 8;

    public sealed record RecentExit(string Raw, string DataCenter);

    /// <summary>
    /// Bounded most-recent-first memory of served exits.
    /// Recording the same raw again moves it to the front; the
    /// oldest falls off past capacity. Not internally
    /// synchronized: the caller guards every access, as Engine
    /// does on Android.
    /// </summary>
    public sealed class RecentExits
    {
        private readonly int _capacity;
        private readonly List<RecentExit> _entries = new();

        public RecentExits(int capacity = RecentCapacity) =>
            _capacity = Math.Max(0, capacity);

        public void Record(string raw, string dataCenter)
        {
            // An empty raw names no exit; recording it would
            // deprioritize every candidate whose raw the
            // caller could not name. An empty data center is
            // unknown, stored as empty and never matched as a
            // real data center below.
            if (string.IsNullOrEmpty(raw)) return;
            _entries.RemoveAll(entry => entry.Raw == raw);
            _entries.Insert(0, new RecentExit(raw, dataCenter ?? ""));
            while (_entries.Count > _capacity)
                _entries.RemoveAt(_entries.Count - 1);
        }

        public HashSet<string> Raws() =>
            _entries.Select(entry => entry.Raw)
                .ToHashSet(StringComparer.Ordinal);

        public HashSet<string> DataCenters() =>
            _entries.Select(entry => entry.DataCenter)
                .Where(dc => dc.Length > 0)
                .ToHashSet(StringComparer.Ordinal);

        public bool IsRecent(string raw) =>
            _entries.Any(entry => entry.Raw == raw);

        public int Count => _entries.Count;

        /// <summary>Most recent first, for tests and logging of
        /// counts only; raws never leave the caller.</summary>
        public IReadOnlyList<RecentExit> Snapshot() =>
            Array.AsReadOnly(_entries.ToArray());

        public void Clear() => _entries.Clear();
    }

    /// <summary>
    /// Uniform random pick from candidates honoring, in
    /// relaxing tiers: not the current exit, not a recent
    /// exit, not on a recent data center, and a different
    /// data center than current when differentDataCenter.
    /// A tier is used only when it holds at least one
    /// candidate, so a tiny pool (saved, subscription or a
    /// small country) still switches instead of dead-ending,
    /// and a one-candidate pool returns that candidate. The
    /// random source is the caller's: production passes an
    /// unseeded Random, tests a seeded one, so a seeded run
    /// is reproducible pick for pick.
    /// </summary>
    public static T? Choose<T>(
        IReadOnlyList<T> candidates,
        Func<T, string> rawOf,
        Func<T, string> dataCenterOf,
        string? currentRaw,
        string? currentDataCenter,
        RecentExits recent,
        bool differentDataCenter,
        Random random)
    {
        ArgumentNullException.ThrowIfNull(candidates);
        ArgumentNullException.ThrowIfNull(rawOf);
        ArgumentNullException.ThrowIfNull(dataCenterOf);
        ArgumentNullException.ThrowIfNull(recent);
        ArgumentNullException.ThrowIfNull(random);
        if (candidates.Count == 0) return default;
        // One exit, one vote: a raw listed twice (a duplicated
        // subscription entry) must not double its chance, and
        // the selectors run once per candidate, not once per
        // tier. First listing of a raw stands.
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var distinct = new List<(T Candidate, string Raw, string Dc)>();
        foreach (var candidate in candidates)
        {
            var raw = rawOf(candidate) ?? "";
            if (seen.Add(raw))
                distinct.Add((candidate, raw,
                    dataCenterOf(candidate) ?? ""));
        }
        var recentRaws = recent.Raws();
        var recentDcs = recent.DataCenters();
        bool NotCurrent((T Candidate, string Raw, string Dc) c) =>
            c.Raw != currentRaw;
        bool FreshRaw((T Candidate, string Raw, string Dc) c) =>
            !recentRaws.Contains(c.Raw);
        bool FreshDc((T Candidate, string Raw, string Dc) c) =>
            c.Dc.Length == 0 || !recentDcs.Contains(c.Dc);
        // Different data center must be proven, not assumed:
        // an unknown data center on either side cannot claim
        // the preference, so those tiers relax instead.
        bool OtherDc((T Candidate, string Raw, string Dc) c) =>
            !differentDataCenter ||
            (c.Dc.Length > 0 &&
             !string.IsNullOrEmpty(currentDataCenter) &&
             c.Dc != currentDataCenter);
        Func<(T Candidate, string Raw, string Dc), bool>[] tiers =
        [
            c => NotCurrent(c) && FreshRaw(c) && FreshDc(c) && OtherDc(c),
            c => NotCurrent(c) && FreshRaw(c) && OtherDc(c),
            c => NotCurrent(c) && FreshRaw(c),
            c => NotCurrent(c) && OtherDc(c),
            NotCurrent,
            _ => true,
        ];
        foreach (var tier in tiers)
        {
            var pool = distinct.Where(tier).ToList();
            if (pool.Count > 0)
                return pool[NextIndex(random, pool.Count)].Candidate;
        }
        return default;
    }

    // Random is not thread-safe; a caller sharing one across
    // selection roads must not corrupt it into returning the
    // same index forever. The lock is uncontended in the
    // ordinary single-road case.
    private static int NextIndex(Random random, int count)
    {
        lock (random) return random.Next(count);
    }

    /// <summary>Seeded convenience: same tiers, a Random built
    /// from the seed, so fact tests pin exact picks.</summary>
    public static T? Choose<T>(
        IReadOnlyList<T> candidates,
        Func<T, string> rawOf,
        Func<T, string> dataCenterOf,
        string? currentRaw,
        string? currentDataCenter,
        RecentExits recent,
        bool differentDataCenter,
        int seed) =>
        Choose(candidates, rawOf, dataCenterOf, currentRaw,
            currentDataCenter, recent, differentDataCenter,
            new Random(seed));

    /// <summary>Uniform random winner among already-proven
    /// candidates, never the first or fastest answerer. Empty
    /// proves nothing and returns default. The caller hands
    /// distinct candidates; the rawOf overload below dedupes
    /// by exit when the proven list may repeat one.</summary>
    public static T? ChooseProven<T>(IReadOnlyList<T> proven, Random random)
    {
        ArgumentNullException.ThrowIfNull(proven);
        ArgumentNullException.ThrowIfNull(random);
        return proven.Count == 0
            ? default
            : proven[NextIndex(random, proven.Count)];
    }

    /// <summary>Proven winner deduped by raw: one exit listed
    /// twice in the proven set keeps one vote, first listing
    /// stands. Spares drawn by repeated calls must remove the
    /// winner and the serving raw between draws.</summary>
    public static T? ChooseProven<T>(
        IReadOnlyList<T> proven, Func<T, string> rawOf, Random random)
    {
        ArgumentNullException.ThrowIfNull(proven);
        ArgumentNullException.ThrowIfNull(rawOf);
        ArgumentNullException.ThrowIfNull(random);
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var distinct = proven
            .Where(c => seen.Add(rawOf(c) ?? "")).ToList();
        return distinct.Count == 0
            ? default
            : distinct[NextIndex(random, distinct.Count)];
    }

    /// <summary>Seeded proven winner, reproducible in tests.</summary>
    public static T? ChooseProven<T>(IReadOnlyList<T> proven, int seed) =>
        ChooseProven(proven, new Random(seed));
}
