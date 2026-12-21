// SPDX-License-Identifier: AGPL-3.0-only
// WayOut original, plan section 4 list road and section 12 M1 seed
// bootstrap. Cache-first: under 12 hours serves with no download; older
// stale cache serves the connect with background refresh. Named Windows
// adaptation, seed-first: with no usable cache but a usable seed, the
// seed serves the connect immediately and the download runs as the
// background refresh, because a direct download on a filtered road
// otherwise blocks a fresh connect for the whole fetch deadline and
// then dies as a timeout. Only with no usable seed does the bounded
// download run in the connect path. Seed never overwrites a fresher
// cache and is never written to the cache file. Usable floor 1000
// distinct parseable configs for cache, seed and download acceptance
// alike; size cap from brain-constants.json.
//
// A download deadline is not a user cancellation: the caller bounds
// the download with a linked token, so its timeout surfaces as
// OperationCanceledException while the caller's own token is still
// live. That timeout falls through to seed (or to no list) and the
// background refresh reports false; only cancellation of the
// caller's token propagates, so Connect never narrates a filtered
// download as the user disconnecting.
//
// Parseable is injected and required: the real config link parser
// is brain and list work, and the floor counts only lines that
// parser accepts. A scheme-shaped counter let 1000 garbage vless
// lines pass the floor, block the download and parse to zero, so
// no scheme heuristic stands here anymore; a caller without the
// real parser cannot build this class.

using WayOut.Core;

namespace WayOut.Engine;

public enum ListSource
{
    FreshCache,
    StaleCache,
    Download,
    Seed,
    None,
}

public sealed record ListResult(
    ListSource Source,
    IReadOnlyList<string> Lines,
    bool RefreshInBackground,
    string Detail);

public sealed class ListBootstrap
{
    private readonly string _cacheFile;
    private readonly string _seedFile;
    private readonly DecisiveLog _log;
    private readonly Func<string, bool> _isParseable;
    private readonly Func<CancellationToken, Task<string?>> _download;
    // Parsed-list cache keyed by file, size, mtime and the exact
    // content key (PoolContentKey.ForBytes). Load, recovery,
    // refresh and the startup country counts each re-read and
    // re-parsed the whole roughly 14k list, and the injected
    // parser does real work per line, so one connect could pay
    // that parse three times for a file that never changed. The
    // caller holds ONE bootstrap for the app lifetime and passes
    // each road's download per call, so this cache actually
    // spans startup, connect and refresh instead of dying with
    // a per-road instance. Size plus mtime unchanged serves
    // without a read; either moving re-reads and hashes, and
    // identical bytes under a new mtime still serve the parsed
    // lines, while a same-length edit never does. A read failure
    // is never cached, so the transient-failure seed re-check
    // below still re-reads. Bounded: the only keys ever stored
    // are the cache and seed paths this instance was built with.
    private readonly object _cacheGate = new();
    private readonly Dictionary<string,
        (long Length, long MtimeTicks, string ContentKey,
            IReadOnlyList<string>? Lines)>
        _readCache = new(StringComparer.Ordinal);

    /// <param name="download">Bounded download supplied by the caller; null on failure, and its own deadline may throw OperationCanceledException while the caller's token is still live. This class enforces cap and floor on what it returns.</param>
    /// <param name="isParseable">The real config link parser's verdict on one line. The usable floor counts distinct lines this accepts, for cache, seed and download alike.</param>
    public ListBootstrap(
        string cacheFile,
        string seedFile,
        DecisiveLog log,
        Func<CancellationToken, Task<string?>> download,
        Func<string, bool> isParseable)
    {
        _cacheFile = cacheFile;
        _seedFile = seedFile;
        _log = log;
        _download = download;
        _isParseable = isParseable;
    }

    /// <param name="download">This road's download when it differs
    /// from the constructor road (through the tunnel, through the
    /// entry); null rides the constructor download. One shared
    /// instance with per-road downloads is what lets the parsed
    /// cache span every road.</param>
    public async Task<ListResult> LoadAsync(
        CancellationToken ct = default,
        Func<CancellationToken, Task<string?>>? download = null)
    {
        download ??= _download;
        // Seed-first returns without awaiting anything, so a user who
        // already cancelled must be stopped here, not served a list.
        ct.ThrowIfCancellationRequested();
        var cache = ReadUsable(_cacheFile);
        if (cache != null)
        {
            var age = DateTimeOffset.UtcNow - File.GetLastWriteTimeUtc(_cacheFile);
            // Parity with Core ListSeed.DecidePlan, M6: fresh is
            // 0 <= age <= max. A future-dated cache (clock moved,
            // restored file) is stale, never fresh forever, and
            // exactly max age is still fresh.
            if (age >= TimeSpan.Zero
                && age <= TimeSpan.FromHours(EngineConstants.CacheFreshHours))
            {
                _log.Info("list", $"fresh cache lines={cache.Count} ageHours={age.TotalHours:0.0}");
                return new ListResult(ListSource.FreshCache, cache, false, "fresh cache");
            }
            _log.Info("list", $"stale cache lines={cache.Count} ageHours={age.TotalHours:0.0}, refresh in background");
            return new ListResult(ListSource.StaleCache, cache, true, "stale cache, background refresh");
        }

        // No usable cache: torn, missing, or under the floor.
        // Seed-first (named adaptation in the header): a usable seed
        // serves now, the download becomes the background refresh the
        // caller fires on RefreshInBackground. Seed is never written
        // to the cache file, so the next launch still prefers cache,
        // then seed, and the refresh still tries the real list.
        var seed = ReadUsable(_seedFile);
        if (seed != null)
        {
            _log.Info("list", $"seed bootstrap lines={seed.Count} seed-first, refresh in background");
            return new ListResult(ListSource.Seed, seed, true, "seed, refresh in background");
        }

        // No usable seed either: the bounded download is the only
        // road left, so it runs in the connect path as before.
        string? downloaded = null;
        try
        {
            downloaded = await download(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            // The download's own deadline fired, not the user. Fall
            // through to the seed re-check below instead of letting
            // Connect read this as a user cancellation.
            _log.Incident("list", ("problem", "download-timeout"));
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            _log.Incident("list", ("problem", "download-failed"), ("error", ex.GetType().Name));
        }
        var downloadLines = UsableLines(downloaded);
        if (downloadLines != null)
        {
            var wrapped = Array.AsReadOnly(downloadLines.ToArray());
            WriteCache(downloaded!, wrapped);
            _log.Info("list", $"download accepted lines={downloadLines.Count}");
            return new ListResult(ListSource.Download, wrapped, false, "download");
        }
        if (downloaded != null)
        {
            _log.Incident("list",
                ("problem", "download-rejected"),
                ("bytes", downloaded.Length.ToString()),
                ("floor", EngineConstants.UsableListFloor.ToString()));
        }

        // Re-check the seed after a failed or timed-out download: it
        // was unusable above, but a transient read failure there must
        // not strand the connect when the seed is readable now. Seed
        // is never written to the cache file.
        seed = ReadUsable(_seedFile);
        if (seed != null)
        {
            _log.Info("list", $"seed bootstrap lines={seed.Count} after download failed, refresh in background");
            return new ListResult(ListSource.Seed, seed, true, "seed, refresh in background");
        }

        _log.Incident("list", ("problem", "no-usable-list"), ("cache", "unusable"), ("seed", "unusable"));
        return new ListResult(ListSource.None, Array.AsReadOnly(Array.Empty<string>()), false, "no usable cache, download or seed");
    }

    /// <summary>
    /// Background refresh after a stale cache or seed served: a usable
    /// download replaces the cache; anything else leaves it untouched.
    /// </summary>
    public async Task<bool> RefreshCacheAsync(
        CancellationToken ct = default,
        Func<CancellationToken, Task<string?>>? download = null)
    {
        var lines = await RefreshCacheLinesAsync(ct, download)
            .ConfigureAwait(false);
        return lines is not null;
    }

    /// <summary>The refresh road returning the accepted lines
    /// themselves, so the caller adopts them as the standing list
    /// at once: country counts and the next pool build read the
    /// refreshed content, never a disk re-read and never the
    /// stale pool the refresh just replaced. Null leaves the
    /// cache and the standing list untouched.</summary>
    public async Task<IReadOnlyList<string>?> RefreshCacheLinesAsync(
        CancellationToken ct = default,
        Func<CancellationToken, Task<string?>>? download = null)
    {
        download ??= _download;
        string? downloaded;
        try
        {
            downloaded = await download(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            // Deadline, not the user: the cache stays untouched and
            // the refresh simply reports null. Caller cancellation
            // still propagates out of this method.
            _log.Incident("list", ("problem", "refresh-timeout"));
            return null;
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            _log.Incident("list", ("problem", "refresh-failed"), ("error", ex.GetType().Name));
            return null;
        }
        var refreshed = UsableLines(downloaded);
        if (refreshed == null)
        {
            _log.Incident("list", ("problem", "refresh-rejected"));
            return null;
        }
        var wrapped = Array.AsReadOnly(refreshed.ToArray());
        WriteCache(downloaded!, wrapped);
        _log.Info("list", "cache refreshed in background");
        return wrapped;
    }

    /// <summary>The usable lines already on disk, cache first then
    /// seed, through the same parsed cache Load rides: the
    /// startup country counts read the list once and the connect
    /// that follows serves the identical parse. Null when neither
    /// file is usable; never downloads, never writes.</summary>
    public IReadOnlyList<string>? ReadCachedOrSeedLines() =>
        ReadUsable(_cacheFile) ?? ReadUsable(_seedFile);

    /// <summary>
    /// The stale-list trap and its one escape, parity with Core
    /// ListSeed.StaleCacheRecovery. A stale cache, or on this
    /// seed-first road a seed, that served a selection round
    /// proving zero recovers once in the connect path: the live
    /// download first, a usable download written to cache and
    /// served, and the seed behind it only when the seed is not
    /// already the list that failed. Null means keep the current
    /// list and do not retry selection on it: a fresh cache or a
    /// download proving zero is the road or the entry, a sole
    /// pick is the user's one chosen exit, an already-recovered
    /// incident never loops, and a failed download behind a dead
    /// seed has nothing new to serve. The caller owns the
    /// once-per-incident latch and sets it before calling, so a
    /// failed recovery cannot loop the connect. Zero-proved is
    /// the caller's verdict: a real round tested configs and
    /// none proved, never an empty pool.
    /// </summary>
    public async Task<ListResult?> RecoverAsync(
        ListSource current,
        bool zeroProved,
        bool solePick,
        bool alreadyRecovered,
        CancellationToken ct = default,
        Func<CancellationToken, Task<string?>>? download = null)
    {
        download ??= _download;
        ct.ThrowIfCancellationRequested();
        if (current is not (ListSource.StaleCache or ListSource.Seed)
            || !zeroProved || solePick || alreadyRecovered)
        {
            return null;
        }
        _log.Incident("list",
            ("problem", "stale-list-zero-proved"),
            ("source", current.ToString()),
            ("recovery", "download-then-seed"));
        string? downloaded;
        try
        {
            downloaded = await download(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            // The download deadline, not the user: fall through to
            // the seed leg instead of narrating a disconnect.
            _log.Incident("list", ("problem", "recovery-download-timeout"));
            downloaded = null;
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            _log.Incident("list",
                ("problem", "recovery-download-failed"),
                ("error", ex.GetType().Name));
            downloaded = null;
        }
        var downloadLines = UsableLines(downloaded);
        if (downloadLines != null)
        {
            var wrapped = Array.AsReadOnly(downloadLines.ToArray());
            WriteCache(downloaded!, wrapped);
            _log.Info("list",
                $"recovery download accepted lines={downloadLines.Count}");
            return new ListResult(
                ListSource.Download,
                wrapped,
                false, "recovery download");
        }
        if (downloaded != null)
        {
            _log.Incident("list",
                ("problem", "recovery-download-rejected"),
                ("bytes", downloaded.Length.ToString()),
                ("floor", EngineConstants.UsableListFloor.ToString()));
        }
        // Seed behind the download, unless the seed is the list
        // that just proved zero: serving it again retries the
        // identical pool and calls it recovery.
        if (current != ListSource.Seed)
        {
            var seed = ReadUsable(_seedFile);
            if (seed != null)
            {
                _log.Info("list",
                    $"recovery seed lines={seed.Count}, refresh in background");
                return new ListResult(
                    ListSource.Seed,
                    seed,
                    true, "recovery seed, refresh in background");
            }
        }
        _log.Incident("list",
            ("problem", "recovery-no-new-list"),
            ("source", current.ToString()));
        return null;
    }

    private IReadOnlyList<string>? ReadUsable(string file)
    {
        try
        {
            var info = new FileInfo(file);
            if (!info.Exists || info.Length > EngineConstants.ListSizeCapBytes)
            {
                return null;
            }
            var length = info.Length;
            var mtimeTicks = info.LastWriteTimeUtc.Ticks;
            lock (_cacheGate)
            {
                if (_readCache.TryGetValue(file, out var hit)
                    && hit.Length == length
                    && hit.MtimeTicks == mtimeTicks)
                {
                    return hit.Lines;
                }
            }
            var bytes = File.ReadAllBytes(file);
            // The file may have moved between the stat and the
            // read; the bytes in hand are the truth the key and
            // the parse both judge, and the stat stored beside
            // them is re-read so the next hit compares against
            // the file as it now stands.
            var contentKey = PoolContentKey.ForBytes(bytes);
            lock (_cacheGate)
            {
                if (_readCache.TryGetValue(file, out var hit)
                    && hit.ContentKey == contentKey)
                {
                    _readCache[file] = (bytes.Length,
                        new FileInfo(file).LastWriteTimeUtc.Ticks,
                        contentKey, hit.Lines);
                    return hit.Lines;
                }
            }
            var parsed = UsableLines(DecodeListText(bytes));
            var wrapped = parsed == null
                ? null
                : Array.AsReadOnly(parsed.ToArray());
            lock (_cacheGate)
            {
                _readCache[file] = (bytes.Length,
                    new FileInfo(file).LastWriteTimeUtc.Ticks,
                    contentKey, wrapped);
            }
            return wrapped;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _log.Incident("list", ("problem", "read-failed"), ("error", ex.GetType().Name));
            return null;
        }
    }

    // File.ReadAllText semantics over bytes already in hand for
    // the content key: BOM detection decides the encoding, so a
    // seed or cache written with a BOM parses its first line
    // exactly as the old read road parsed it.
    private static string DecodeListText(byte[] bytes)
    {
        using var stream = new MemoryStream(bytes, writable: false);
        using var reader = new StreamReader(
            stream, detectEncodingFromByteOrderMarks: true);
        return reader.ReadToEnd();
    }

    private List<string>? UsableLines(string? text)
    {
        if (string.IsNullOrEmpty(text)
            || System.Text.Encoding.UTF8.GetByteCount(text) > EngineConstants.ListSizeCapBytes)
        {
            return null;
        }
        // Distinct before the parser, not after: the floor counts
        // distinct parseable lines either way, but a duplicate
        // line should not pay the real parser a second time.
        // Subscription lists repeat lines across sources, so
        // this is the common case, not a corner.
        var lines = text
            .Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
            .Distinct(StringComparer.Ordinal)
            .Where(_isParseable)
            .ToList();
        return lines.Count >= EngineConstants.UsableListFloor ? lines : null;
    }

    private void WriteCache(string text, IReadOnlyList<string>? lines = null)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(_cacheFile))!);
            // Unique temp per write: concurrent refresh and
            // recovery writes must never move each other's
            // half-written temp over the cache.
            var temp = _cacheFile + "." +
                Environment.CurrentManagedThreadId + "." +
                Guid.NewGuid().ToString("N") + ".tmp";
            try
            {
                File.WriteAllText(temp, text);
                File.Move(temp, _cacheFile, overwrite: true);
            }
            finally
            {
                try { File.Delete(temp); } catch { }
            }
            // Prime the parse cache with the lines just judged:
            // the next load serves this file without re-parsing
            // the download it already accepted. The content key
            // is over the exact bytes WriteAllText landed (UTF-8,
            // no BOM), so a later stat move still hits by content.
            if (lines != null)
            {
                var info = new FileInfo(_cacheFile);
                var contentKey = PoolContentKey.ForBytes(
                    System.Text.Encoding.UTF8.GetBytes(text));
                lock (_cacheGate)
                {
                    _readCache[_cacheFile] =
                        (info.Length, info.LastWriteTimeUtc.Ticks,
                            contentKey, lines);
                }
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _log.Incident("list", ("problem", "cache-write-failed"), ("error", ex.GetType().Name));
        }
    }
}
