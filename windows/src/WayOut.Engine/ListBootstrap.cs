// WayOut original, plan section 4 list road and section 12 M1 seed
// bootstrap. Cache-first: under 12 hours serves with no download; older
// stale cache serves the connect with background refresh; no usable
// cache tries a bounded download first, then the built-in seed list
// shipped in the exe. Seed never overwrites a fresher cache and is
// never written to the cache file. Usable floor 1000 distinct parseable
// configs for cache, seed and download acceptance alike; size cap from
// brain-constants.json.
//
// Parseable is injected: the real config link parser is brain and list
// work. The default counter only recognises link schemes, which is a
// floor heuristic, named as such, not proof a line dials.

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

    /// <param name="download">Bounded download supplied by the caller; null on failure. This class enforces cap and floor on what it returns.</param>
    public ListBootstrap(
        string cacheFile,
        string seedFile,
        DecisiveLog log,
        Func<CancellationToken, Task<string?>> download,
        Func<string, bool>? isParseable = null)
    {
        _cacheFile = cacheFile;
        _seedFile = seedFile;
        _log = log;
        _download = download;
        _isParseable = isParseable ?? DefaultIsParseable;
    }

    public async Task<ListResult> LoadAsync(CancellationToken ct = default)
    {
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
                return new ListResult(ListSource.FreshCache, Array.AsReadOnly(cache.ToArray()), false, "fresh cache");
            }
            _log.Info("list", $"stale cache lines={cache.Count} ageHours={age.TotalHours:0.0}, refresh in background");
            return new ListResult(ListSource.StaleCache, Array.AsReadOnly(cache.ToArray()), true, "stale cache, background refresh");
        }

        // No usable cache: torn, missing, or under the floor. Bounded
        // download first, seed after. Neither overwrites the other road.
        string? downloaded = null;
        try
        {
            downloaded = await _download(ct).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            _log.Incident("list", ("problem", "download-failed"), ("error", ex.GetType().Name));
        }
        var downloadLines = UsableLines(downloaded);
        if (downloadLines != null)
        {
            WriteCache(downloaded!);
            _log.Info("list", $"download accepted lines={downloadLines.Count}");
            return new ListResult(ListSource.Download, Array.AsReadOnly(downloadLines.ToArray()), false, "download");
        }
        if (downloaded != null)
        {
            _log.Incident("list",
                ("problem", "download-rejected"),
                ("bytes", downloaded.Length.ToString()),
                ("floor", EngineConstants.UsableListFloor.ToString()));
        }

        var seed = ReadUsable(_seedFile);
        if (seed != null)
        {
            // Seed serves the connect and is never written to the cache
            // file, so the next launch still tries the real list first.
            _log.Info("list", $"seed bootstrap lines={seed.Count}");
            return new ListResult(ListSource.Seed, Array.AsReadOnly(seed.ToArray()), true, "seed, refresh in background");
        }

        _log.Incident("list", ("problem", "no-usable-list"), ("cache", "unusable"), ("seed", "unusable"));
        return new ListResult(ListSource.None, Array.AsReadOnly(Array.Empty<string>()), false, "no usable cache, download or seed");
    }

    /// <summary>
    /// Background refresh after a stale cache or seed served: a usable
    /// download replaces the cache; anything else leaves it untouched.
    /// </summary>
    public async Task<bool> RefreshCacheAsync(CancellationToken ct = default)
    {
        string? downloaded;
        try
        {
            downloaded = await _download(ct).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            _log.Incident("list", ("problem", "refresh-failed"), ("error", ex.GetType().Name));
            return false;
        }
        if (UsableLines(downloaded) == null)
        {
            _log.Incident("list", ("problem", "refresh-rejected"));
            return false;
        }
        WriteCache(downloaded!);
        _log.Info("list", "cache refreshed in background");
        return true;
    }

    private List<string>? ReadUsable(string file)
    {
        try
        {
            if (!File.Exists(file) || new FileInfo(file).Length > EngineConstants.ListSizeCapBytes)
            {
                return null;
            }
            return UsableLines(File.ReadAllText(file));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _log.Incident("list", ("problem", "read-failed"), ("error", ex.GetType().Name));
            return null;
        }
    }

    private List<string>? UsableLines(string? text)
    {
        if (string.IsNullOrEmpty(text)
            || System.Text.Encoding.UTF8.GetByteCount(text) > EngineConstants.ListSizeCapBytes)
        {
            return null;
        }
        var lines = text
            .Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
            .Where(_isParseable)
            .Distinct(StringComparer.Ordinal)
            .ToList();
        return lines.Count >= EngineConstants.UsableListFloor ? lines : null;
    }

    private void WriteCache(string text)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(_cacheFile))!);
            var temp = _cacheFile + ".tmp";
            File.WriteAllText(temp, text);
            File.Move(temp, _cacheFile, overwrite: true);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _log.Incident("list", ("problem", "cache-write-failed"), ("error", ex.GetType().Name));
        }
    }

    private static bool DefaultIsParseable(string line)
    {
        var schemeEnd = line.IndexOf("://", StringComparison.Ordinal);
        return schemeEnd is >= 2 and <= 16
            && line[..schemeEnd].All(c => char.IsAsciiLetterOrDigit(c) || c is '+' or '-' or '.');
    }
}
