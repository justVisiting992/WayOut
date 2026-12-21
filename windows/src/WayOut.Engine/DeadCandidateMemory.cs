// SPDX-License-Identifier: AGPL-3.0-only
// Dead-candidate memory, ported from Android Engine: a config that
// just failed a real delay test is not retested by refill or the
// next switch for one memory interval (SPARE_REPROBE_MS, five
// minutes, expiry lazy at read). Failures enter only once the entry
// is proven alive, by a success in the same round or by the entry
// witnesses after it, and only when DeadMemoryGuard allows: a round
// testing at least 5 distinct configs, proving zero, all failing,
// brands nobody, witness or not, because that shape is the road
// collapsing, not five dead exits. A country rejection proves
// traffic crossed and counts as proved. Cancelled rounds brand
// nobody. Memory clears when the ground changes: session, network,
// entry recovery. In-memory only, like Android; nothing here is
// persisted, so a restart forgives every candidate.
using WayOut.Core;

namespace WayOut.Engine;

public sealed class DeadCandidateMemory
{
    /// <summary>Android SPARE_REPROBE_MS, copied unchanged.</summary>
    public const long MemoryMs = 300_000;

    private readonly Dictionary<string, long> _deadAtMs = new();
    private readonly object _gate = new();

    public int Count
    {
        get { lock (_gate) return _deadAtMs.Count; }
    }

    public bool IsRemembered(string raw, long nowMs)
    {
        lock (_gate)
        {
            if (!_deadAtMs.TryGetValue(raw, out var at)) return false;
            if (nowMs - at > MemoryMs)
            {
                _deadAtMs.Remove(raw);
                return false;
            }
            return true;
        }
    }

    public void Remember(string raw, long nowMs)
    {
        lock (_gate)
        {
            PruneLocked(nowMs);
            _deadAtMs[raw] = nowMs;
        }
    }

    // Bounded resident set: expired entries prune on write and
    // the oldest fall past the cap, so a large-pool session
    // cannot retain thousands of raw configs forever.
    private const int MaxEntries = 4096;

    private void PruneLocked(long nowMs)
    {
        if (_deadAtMs.Count < MaxEntries) return;
        foreach (var key in _deadAtMs
                     .Where(pair => nowMs - pair.Value > MemoryMs)
                     .Select(pair => pair.Key).ToList())
            _deadAtMs.Remove(key);
        while (_deadAtMs.Count >= MaxEntries)
        {
            var oldest = _deadAtMs.MinBy(pair => pair.Value).Key;
            _deadAtMs.Remove(oldest);
        }
    }

    /// <summary>A config that answered is not dead, whatever an older round said.</summary>
    public void Forget(string raw)
    {
        lock (_gate) _deadAtMs.Remove(raw);
    }

    public void Clear()
    {
        lock (_gate) _deadAtMs.Clear();
    }

    /// <summary>
    /// One finished round's branding verdict, Android flushDead and
    /// flushDeadWithWitness folded into the caller supplying the
    /// entry proof it already holds. entryProven is a success in the
    /// round or the entry witness answering after it; without it
    /// nobody is branded, however the round failed. Returns how many
    /// distinct failures entered memory, and whether the cluster
    /// guard blocked an all-fail round, for the decisive log line.
    /// </summary>
    public (int Branded, bool ClusterGuardBlocked) BrandRound(
        IReadOnlyCollection<string> failedRaws,
        int distinctTested,
        int proved,
        bool cancelled,
        bool entryProven,
        long nowMs)
    {
        var distinctFailed = failedRaws.Distinct().ToList();
        var guardAllows = DeadMemoryGuard.ShouldBrandFailures(
            distinctTested, proved, distinctFailed.Count, cancelled);
        if (!guardAllows)
            return (0, distinctFailed.Count > 0 && !cancelled);
        if (!entryProven || cancelled) return (0, false);
        lock (_gate)
        {
            PruneLocked(nowMs);
            foreach (var raw in distinctFailed)
                _deadAtMs[raw] = nowMs;
        }
        return (distinctFailed.Count, false);
    }
}
