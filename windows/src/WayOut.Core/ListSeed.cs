namespace WayOut.Core;

/// <summary>
/// Port of the decision half of Android ListSeed.kt. Cache-first:
/// fresh cache serves with no download, stale usable cache serves the
/// connect with background refresh, no usable cache tries a bounded
/// download first, then the built-in seed shipped in the exe. Seed
/// never overwrites a fresher cache and is never written to the cache
/// file; the plan type carries that as a constant false so no caller
/// can invent a seed-to-cache write. Usable floor is 1000 distinct
/// parseable configs for cache, seed and download acceptance alike.
/// Reading the seed asset and parsing links stay with the caller;
/// this takes candidate counts, not bodies.
/// </summary>
public static class ListSeed
{
    public const string AssetName = "mixed_seed.txt";
    public const long MaxBytes = 16L * 1024 * 1024;
    public const int FetchTimeoutWithSeedMs = 15_000;
    public const int FetchTimeoutWithoutSeedMs = 45_000;
    public const int MinUsableConfigs = BrainConstants.ListUsableFloor;

    public static bool IsUsableList(int candidateCount) =>
        candidateCount >= MinUsableConfigs;

    public enum Source { FreshCache, StaleCache, Downloaded, Seed, None }

    public enum StaleRecovery { None, DownloadThenSeed }

    /// <summary>
    /// A stale-cache connect that proved zero may recover once by
    /// downloading, then falling back to seed. Sole picks and an
    /// already-recovered incident never do.
    /// </summary>
    public static StaleRecovery StaleCacheRecovery(
        Source source, bool zeroProved, bool solePick, bool alreadyRecovered) =>
        source == Source.StaleCache && zeroProved && !solePick && !alreadyRecovered
            ? StaleRecovery.DownloadThenSeed
            : StaleRecovery.None;

    public sealed record Plan(
        bool UseCache,
        bool QueueRefreshAfterConnect,
        bool TryFetchFirst,
        int FetchTimeoutMs,
        bool SeedFallback)
    {
        /// <summary>Seed is never written to the cache file. Ever.</summary>
        public bool SeedWrittenToCache => false;
    }

    public static Plan DecidePlan(
        bool cacheUsable, long cacheAgeMs, long cacheMaxAgeMs, bool seedUsable)
    {
        if (cacheUsable && cacheAgeMs >= 0 && cacheAgeMs <= cacheMaxAgeMs)
        {
            return new Plan(
                UseCache: true,
                QueueRefreshAfterConnect: false,
                TryFetchFirst: false,
                FetchTimeoutMs: 0,
                SeedFallback: false);
        }
        if (cacheUsable)
        {
            return new Plan(
                UseCache: true,
                QueueRefreshAfterConnect: true,
                TryFetchFirst: false,
                FetchTimeoutMs: 0,
                SeedFallback: false);
        }
        return new Plan(
            UseCache: false,
            QueueRefreshAfterConnect: seedUsable,
            TryFetchFirst: true,
            FetchTimeoutMs: seedUsable
                ? FetchTimeoutWithSeedMs
                : FetchTimeoutWithoutSeedMs,
            SeedFallback: seedUsable);
    }
}
