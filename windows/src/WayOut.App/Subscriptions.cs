// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
//
// User subscriptions and single pasted configs for Windows:
// storage, import parsing, naming and refresh, ported from the
// Android Subscriptions.kt contract (which itself copies PattNG
// AngConfigManager's import roads, Utils.decode and isValidSubUrl,
// SubscriptionInfoParser.decodeTitle and the masked endpoint
// description) with these named adaptations:
//
// - The store is an instance over a caller-supplied file path and
//   rides the same DurableJsonFile road as SavedExits: same JSON
//   shape as Android (version, entries with id, kind, name, url,
//   raw, fetchedAt, addedAt, configs), same caps, same corruption
//   discipline, identity a UUID id, never a list position. The
//   PattNG subscription fields ride beside them: autoUpdate,
//   updateIntervalMinutes and lastUpdated (the fetchedAt stamp
//   under its PattNG name, written with it, read when fetchedAt
//   is absent). A URL subscription defaults autoUpdate true at
//   a 720 minute cadence, old entries without the fields migrate
//   to exactly that, and pasted lists and singles never auto
//   update. The cadence is internal, no picker: stored values
//   only clamp, to a 15 minute floor.
// - Parsing validates with ConfigLinkParser.TryParse, so only the
//   schemes Windows can serve (vless, vmess, trojan, ss, hy2,
//   socks) are kept. Android refuses socks; a body with
//   none of the supported schemes is refused plainly.
// - The fetch road is an abstraction the caller supplies. This
//   file never opens a socket: the caller passes an
//   ISubscriptionFetcher and names the road, Tunnel by default.
//   DirectWhenEngineOff exists only as an explicit caller ruling
//   for the user-added subscription road while the engine is off;
//   nothing here falls back to it, and a refresh defaults to the
//   tunnel. The fetcher owns the Android fetch discipline on its
//   road (manual redirects, HTTPS to HTTP refused, private-host
//   refusal, header and body caps, the v2rayNG/WayOut user agent
//   panels answer with share links). A stale cache keeps serving
//   its pool when a refresh fails, so a dead panel never empties
//   a working subscription.
// - There is no log surface in this file at all. Nothing here logs
//   a raw config, a subscription URL path or query, or a
//   credential; refusals report by return value and memory rolls
//   back. Entry and fetch-result ToString values are hand-written
//   so a value reaching a log line by accident prints only a
//   name, a host and counts.
//
// Subscriptions are untrusted input end to end: caps bound every
// road, names are cleaned before display, and every kept config
// still has to parse here before it can serve, chained through
// Aether like every other exit, never dialed direct.
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using WayOut.Engine;

namespace WayOut.App;

/// <summary>The road a subscription fetch rides. Tunnel is the
/// default and the only road a refresh takes unless the caller
/// rules otherwise; DirectWhenEngineOff is the user-added
/// subscription road while no tunnel runs, and the caller who
/// names it owns proving the engine is off, before and during
/// the fetch, so nothing leaks direct beside a live tunnel.</summary>
public enum SubscriptionRoad
{
    Tunnel,
    DirectWhenEngineOff,
}

/// <summary>One fetched subscription body plus its response
/// headers (the name rides in them). The body and any header
/// value may carry credentials: never log this value whole.</summary>
public sealed record SubscriptionFetchResult(
    string Body, IReadOnlyDictionary<string, string> Headers)
{
    public override string ToString() =>
        $"SubscriptionFetchResult({Body?.Length ?? 0} chars, {Headers?.Count ?? 0} headers)";
}

/// <summary>The caller-supplied fetch road. Implementations ride
/// the tunnel SOCKS for SubscriptionRoad.Tunnel and must refuse,
/// not fall back direct, when no tunnel stands.</summary>
public interface ISubscriptionFetcher
{
    Task<SubscriptionFetchResult?> FetchAsync(
        string url, SubscriptionRoad road, CancellationToken cancellationToken);
}

/// <summary>One stored subscription or manual config entry.
/// Url carries the subscription token and Configs are whole raw
/// links: stored and compared, never logged, never shown. Use
/// SubscriptionsStore.MaskedDetail for the display line.</summary>
public sealed class SubscriptionEntry
{
    internal SubscriptionEntry(
        string id, string name, string? url, IReadOnlyList<string> configs,
        DateTimeOffset? updatedUtc, DateTimeOffset? addedUtc, bool isSingle,
        bool autoUpdate = false,
        int updateIntervalMinutes =
            SubscriptionsStore.DefaultUpdateIntervalMinutes)
    {
        Id = id;
        Name = name;
        Url = url;
        Configs = configs;
        UpdatedUtc = updatedUtc;
        AddedUtc = addedUtc;
        IsSingle = isSingle;
        // Auto update is a URL subscription road only: a manual
        // entry can never carry it, whatever storage claimed.
        AutoUpdate = url is not null && autoUpdate;
        UpdateIntervalMinutes =
            SubscriptionsStore.ClampUpdateInterval(updateIntervalMinutes);
    }

    public string Id { get; }
    public string Name { get; }
    /// <summary>Subscription URL with its token, or null for a
    /// manual entry. Never log it; the host alone may show.</summary>
    public string? Url { get; }
    /// <summary>Whole raw config links, credentials included.
    /// Never log or display them.</summary>
    public IReadOnlyList<string> Configs { get; }
    /// <summary>When the cache last fetched or was pasted; null
    /// for a single config, which never refreshes.</summary>
    public DateTimeOffset? UpdatedUtc { get; }
    public DateTimeOffset? AddedUtc { get; }
    /// <summary>One pasted config, as opposed to a pasted list or
    /// a URL subscription.</summary>
    public bool IsSingle { get; }
    /// <summary>Pasted by the user (single or list), not fetched
    /// from a URL. Manual entries never refresh.</summary>
    public bool IsManual => Url is null;
    /// <summary>Fetched from a stored subscription link: the
    /// only entries that refresh, by hand or on cadence.</summary>
    public bool IsUrlSubscription => Url is not null;
    /// <summary>PattNG autoUpdate: refresh on cadence after a
    /// connect, through the tunnel only. Defaults true for a URL
    /// subscription, always false for a manual entry.</summary>
    public bool AutoUpdate { get; }
    /// <summary>PattNG updateInterval in minutes, stored as
    /// updateIntervalMinutes: 720 by default, never under 15.</summary>
    public int UpdateIntervalMinutes { get; }
    /// <summary>PattNG lastUpdated: the same stamp UpdatedUtc
    /// carries, under the name the cadence reads.</summary>
    public DateTimeOffset? LastUpdatedUtc => UpdatedUtc;

    // Hand-written: name, host and count only, never the URL path
    // or query, never a raw config.
    public override string ToString()
    {
        var host = Url is null ? null : SubscriptionsStore.HostOf(Url);
        return host is null
            ? $"SubscriptionEntry({Name}, {Configs.Count} configs)"
            : $"SubscriptionEntry({Name}, {host}, {Configs.Count} configs)";
    }
}

public sealed class SubscriptionsStore
{
    public const int MaxEntries = 256;
    public const int MaxTotalConfigs = 25000;
    public const int MaxConfigsPerSubscription = 5000;
    public const int MaxNameChars = 100;
    /// <summary>The internal auto-update cadence: 12 hours.
    /// No picker stands over it; the toggle is the user road.</summary>
    public const int DefaultUpdateIntervalMinutes = 720;
    /// <summary>PattNG floor for a stored cadence.</summary>
    public const int MinUpdateIntervalMinutes = 15;
    // A corrupt cadence past a year is a claim, not a cadence.
    private const int MaxUpdateIntervalMinutes = 365 * 24 * 60;

    internal static int ClampUpdateInterval(int minutes) =>
        Math.Clamp(minutes, MinUpdateIntervalMinutes,
            MaxUpdateIntervalMinutes);
    private const long MaxFileBytes = 64L * 1024 * 1024;
    private const int MaxBodyChars = 16 * 1024 * 1024;
    private const int MaxUrlChars = 8192;

    private readonly object _gate = new();
    private readonly DurableJsonFile _file;
    private readonly HashSet<string> _refreshing = new(StringComparer.Ordinal);
    private bool _stateLoaded;
    private long _version;
    private List<SubscriptionEntry> _entries = new();

    public SubscriptionsStore(string path)
    {
        if (string.IsNullOrWhiteSpace(path))
            throw new ArgumentException("A subscriptions file path is required.", nameof(path));
        FilePath = path;
        _file = new DurableJsonFile(path, MaxFileBytes);
        lock (_gate) EnsureLoadedLocked();
    }

    public string FilePath { get; }

    /// <summary>True when neither the main file nor its backup
    /// could be read; persist refuses and the files stay untouched
    /// until they change on disk.</summary>
    public bool LoadFailed
    {
        get { lock (_gate) { EnsureLoadedLocked(); return _file.LoadFailed; } }
    }

    public IReadOnlyList<SubscriptionEntry> Entries
    {
        get { lock (_gate) { EnsureLoadedLocked(); return _entries.ToArray(); } }
    }

    /// <summary>Monotonic content version: bumps when the stored
    /// state loads and on every persisted mutation, never on a
    /// refused or rolled-back one. Lets a per-tick reader notice
    /// a change without copying Entries to compare.</summary>
    public long Version
    {
        get { lock (_gate) { EnsureLoadedLocked(); return _version; } }
    }

    /// <summary>Every stored config, singles plus every
    /// subscription cache, deduped verbatim, original order
    /// standing. Raw links: never log them.</summary>
    public IReadOnlyList<string> AllConfigs()
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            var all = new List<string>();
            foreach (var entry in _entries)
            foreach (var config in entry.Configs)
                if (seen.Add(config))
                    all.Add(config);
            return all;
        }
    }

    // ---- add roads ------------------------------------------------

    /// <summary>Adds whatever config text the user pasted: one
    /// supported link becomes a single config, several become one
    /// pasted list, a base64 blob decodes first when raw lines
    /// yield nothing. An identical manual entry already stored
    /// returns as-is. Null when nothing usable was added, the
    /// store is full, or the add could not be saved.</summary>
    public SubscriptionEntry? AddManual(string? input)
    {
        var text = (input ?? "").Trim();
        if (text.Length == 0 || text.Length > MaxBodyChars)
            return null;
        var raws = ParseBody(text);
        if (raws.Count == 0)
            return null;
        lock (_gate)
        {
            EnsureLoadedLocked();
            if (raws.Count == 1)
            {
                var raw = raws[0];
                var existing = _entries.FirstOrDefault(
                    e => e.IsSingle && e.Configs.Count == 1 && e.Configs[0] == raw);
                if (existing is not null)
                    return existing;
                if (!CheckRoomLocked(0, raw.Length * 3L + 256))
                    return null;
                var name = CleanName(ConfigLinkParser.RemarkOf(raw))
                           ?? DefaultSingleName(raw);
                var stored = new SubscriptionEntry(
                    Guid.NewGuid().ToString(), name, null,
                    new[] { raw }, null, DateTimeOffset.UtcNow, isSingle: true,
                    autoUpdate: false);
                return AddLocked(stored);
            }
            var asSet = new HashSet<string>(raws, StringComparer.Ordinal);
            var existingList = _entries.FirstOrDefault(
                e => e.IsManual && !e.IsSingle &&
                     e.Configs.Count == asSet.Count &&
                     e.Configs.All(asSet.Contains));
            if (existingList is not null)
                return existingList;
            if (!CheckRoomLocked(raws.Count, raws.Sum(r => (long)r.Length) * 3 + 256))
                return null;
            var now = DateTimeOffset.UtcNow;
            var list = new SubscriptionEntry(
                Guid.NewGuid().ToString(), "Pasted list", null,
                raws, now, now, isSingle: false, autoUpdate: false);
            return AddLocked(list);
        }
    }

    /// <summary>Stores a subscription whose configs the caller
    /// already fetched. A URL already stored returns its entry
    /// unchanged; refreshing it is ReplaceCache or RefreshAsync.
    /// Null when the URL is not a subscription link, no config
    /// validates, the store is full, or the add could not save.</summary>
    public SubscriptionEntry? AddSubscription(
        string? url, IEnumerable<string>? configs, string? name = null)
    {
        var normalized = NormalizeSubscriptionUrl(url);
        if (normalized is null)
            return null;
        var raws = ValidateConfigs(configs);
        if (raws.Count == 0)
            return null;
        lock (_gate)
        {
            EnsureLoadedLocked();
            var existing = _entries.FirstOrDefault(e => e.Url == normalized);
            if (existing is not null)
                return existing;
            if (!CheckRoomLocked(
                    raws.Count,
                    raws.Sum(r => (long)r.Length) * 3 + normalized.Length * 3L + 256))
                return null;
            var now = DateTimeOffset.UtcNow;
            var stored = new SubscriptionEntry(
                Guid.NewGuid().ToString(),
                SubscriptionName(normalized, name, raws),
                normalized, raws, now, now, isSingle: false,
                autoUpdate: true,
                updateIntervalMinutes: DefaultUpdateIntervalMinutes);
            return AddLocked(stored);
        }
    }

    /// <summary>Fetches and stores a subscription over the road
    /// the caller names, Tunnel by default. A URL already stored
    /// refreshes its cache instead, so pasting the link again is
    /// the manual update; a failed refresh returns the entry with
    /// its cache kept. With no fetcher supplied nothing is
    /// fetched and nothing goes direct: the safe default refuses.
    /// Null when the fetch fails, holds no supported configs, or
    /// the store refuses the add.</summary>
    public async Task<SubscriptionEntry?> AddSubscriptionAsync(
        string? url, ISubscriptionFetcher? fetcher,
        SubscriptionRoad road = SubscriptionRoad.Tunnel,
        CancellationToken cancellationToken = default)
    {
        var normalized = NormalizeSubscriptionUrl(url);
        if (normalized is null || fetcher is null)
            return null;
        string? existingId;
        lock (_gate)
        {
            EnsureLoadedLocked();
            existingId = _entries.FirstOrDefault(e => e.Url == normalized)?.Id;
        }
        if (existingId is not null)
        {
            await RefreshAsync(existingId, fetcher, road, cancellationToken)
                .ConfigureAwait(false);
            lock (_gate)
            {
                EnsureLoadedLocked();
                return _entries.FirstOrDefault(e => e.Id == existingId);
            }
        }
        var fetched = await FetchQuietlyAsync(fetcher, normalized, road, cancellationToken)
            .ConfigureAwait(false);
        if (fetched is null)
            return null;
        var raws = ParseBody(fetched.Body ?? "");
        if (raws.Count == 0)
            return null;
        var name = ExtractTitle(fetched.Headers);
        return AddSubscription(normalized, raws, name);
    }

    /// <summary>Removes one entry by id. False when the id is
    /// unknown or the removal could not be saved (the entry then
    /// stands again).</summary>
    public bool Remove(string? id)
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var index = _entries.FindIndex(e => e.Id == id);
            if (index < 0)
                return false;
            var found = _entries[index];
            _entries.RemoveAt(index);
            if (!PersistLocked())
            {
                _entries.Insert(index, found);
                return false;
            }
            return true;
        }
    }

    /// <summary>Replaces a subscription cache with a freshly
    /// fetched body, stamping UpdatedUtc, and adopts the cleaned
    /// name when one is supplied. An empty or unreadable body
    /// keeps the old cache whole; a single config has no cache to
    /// replace. False when refused or unsaved, cache kept.</summary>
    public bool ReplaceCache(string? id, IEnumerable<string>? configs, string? name = null)
    {
        var raws = ValidateConfigs(configs);
        if (raws.Count == 0)
            return false;
        lock (_gate)
        {
            EnsureLoadedLocked();
            return ReplaceCacheLocked(id, raws, name, expectedUrl: null);
        }
    }

    /// <summary>True when a URL subscription cache is older than
    /// the given age. Pasted lists and singles never refresh.</summary>
    public bool IsStale(string? id, TimeSpan maxAge)
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var entry = _entries.FirstOrDefault(e => e.Id == id && e.Url is not null);
            if (entry is null)
                return false;
            var now = DateTimeOffset.UtcNow;
            return entry.UpdatedUtc is null ||
                   entry.UpdatedUtc > now ||
                   now - entry.UpdatedUtc.Value > maxAge;
        }
    }

    /// <summary>Persists the auto-update toggle for one URL
    /// subscription. The same value again is a no-op success with
    /// no persist and no version bump; a manual entry, an unknown
    /// id or a failed save refuse and the stored value stands.</summary>
    public bool SetAutoUpdate(string? id, bool autoUpdate)
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var index = _entries.FindIndex(
                e => e.Id == id && e.Url is not null);
            if (index < 0)
                return false;
            var entry = _entries[index];
            if (entry.AutoUpdate == autoUpdate)
                return true;
            _entries[index] = new SubscriptionEntry(
                entry.Id, entry.Name, entry.Url, entry.Configs,
                entry.UpdatedUtc, entry.AddedUtc, entry.IsSingle,
                autoUpdate, entry.UpdateIntervalMinutes);
            if (!PersistLocked())
            {
                _entries[index] = entry;
                return false;
            }
            return true;
        }
    }

    /// <summary>True when one URL subscription is due an auto
    /// update at the given moment: autoUpdate on and the last
    /// fetch at least its cadence old. No stamp, or a stamp from
    /// the future (a clock that moved back), is due now, so the
    /// next fetch restamps honestly. Manual entries and toggled
    /// off subscriptions are never due.</summary>
    public bool IsAutoUpdateDue(string? id, DateTimeOffset? now = null)
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var entry = _entries.FirstOrDefault(e => e.Id == id);
            return entry is not null &&
                   IsDueLocked(entry, now ?? DateTimeOffset.UtcNow);
        }
    }

    /// <summary>Every due auto-update subscription id, stored
    /// order standing: all of them, never only the selected
    /// pool. The caller staggers the fetches and rechecks each
    /// id before its turn, so a toggle flipped or a manual
    /// refresh landed during the stagger is honored.</summary>
    public IReadOnlyList<string> DueAutoUpdateIds(
        DateTimeOffset? now = null)
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var at = now ?? DateTimeOffset.UtcNow;
            return _entries
                .Where(entry => IsDueLocked(entry, at))
                .Select(entry => entry.Id)
                .ToArray();
        }
    }

    private static bool IsDueLocked(
        SubscriptionEntry entry, DateTimeOffset now) =>
        entry.Url is not null && entry.AutoUpdate &&
        (entry.UpdatedUtc is null ||
         entry.UpdatedUtc.Value > now ||
         now - entry.UpdatedUtc.Value >=
             TimeSpan.FromMinutes(entry.UpdateIntervalMinutes));

    /// <summary>Refreshes one subscription over the road the
    /// caller names, Tunnel by default, never direct by fallback.
    /// Fetch, parse, replace the cache and stamp UpdatedUtc only
    /// on a body that parses; a failed or empty update keeps the
    /// old cache whole, and an entry removed during the download
    /// is not listed again. One refresh per subscription at a
    /// time, so an older body can never land after a newer one.</summary>
    public async Task<bool> RefreshAsync(
        string? id, ISubscriptionFetcher? fetcher,
        SubscriptionRoad road = SubscriptionRoad.Tunnel,
        CancellationToken cancellationToken = default)
    {
        if (id is null || fetcher is null)
            return false;
        string? url;
        lock (_gate)
        {
            EnsureLoadedLocked();
            url = _entries.FirstOrDefault(e => e.Id == id)?.Url;
            if (url is null || !_refreshing.Add(id))
                return false;
        }
        try
        {
            var fetched = await FetchQuietlyAsync(fetcher, url, road, cancellationToken)
                .ConfigureAwait(false);
            if (fetched is null)
                return false;
            var raws = ParseBody(fetched.Body ?? "");
            if (raws.Count == 0)
                return false;
            var name = ExtractTitle(fetched.Headers);
            lock (_gate)
            {
                EnsureLoadedLocked();
                return ReplaceCacheLocked(id, raws, name, expectedUrl: url);
            }
        }
        finally
        {
            lock (_gate) _refreshing.Remove(id);
        }
    }

    private static async Task<SubscriptionFetchResult?> FetchQuietlyAsync(
        ISubscriptionFetcher fetcher, string url, SubscriptionRoad road,
        CancellationToken cancellationToken)
    {
        try
        {
            return await fetcher.FetchAsync(url, road, cancellationToken)
                .ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            // The exception text can carry the whole link, token
            // and all; it never reaches a log or a user message.
            return null;
        }
    }

    private SubscriptionEntry? AddLocked(SubscriptionEntry stored)
    {
        _entries.Add(stored);
        if (!PersistLocked())
        {
            _entries.Remove(stored);
            return null;
        }
        return stored;
    }

    private bool ReplaceCacheLocked(
        string? id, IReadOnlyList<string> raws, string? name, string? expectedUrl)
    {
        var index = _entries.FindIndex(e =>
            e.Id == id && !e.IsSingle &&
            (expectedUrl is null || e.Url == expectedUrl));
        if (index < 0)
            return false;
        var entry = _entries[index];
        var others = TotalStoredConfigsLocked() - entry.Configs.Count;
        // Grandfathered total: a refresh may hold or shrink a
        // store loaded past today's cap, never grow it.
        var totalCap = Math.Max(MaxTotalConfigs, others + entry.Configs.Count);
        if (others + raws.Count > totalCap)
            return false;
        var replaced = new SubscriptionEntry(
            entry.Id,
            CleanName(name) ?? entry.Name,
            entry.Url, raws, DateTimeOffset.UtcNow, entry.AddedUtc,
            isSingle: false,
            // A refresh restamps lastUpdated and adopts the name;
            // the user's toggle and the cadence stand untouched.
            autoUpdate: entry.AutoUpdate,
            updateIntervalMinutes: entry.UpdateIntervalMinutes);
        _entries[index] = replaced;
        if (!PersistLocked())
        {
            _entries[index] = entry;
            return false;
        }
        return true;
    }

    // Singles keep their raw outside the configs count, as on
    // Android: the total cap binds subscription caches.
    private int TotalStoredConfigsLocked() =>
        _entries.Where(e => !e.IsSingle).Sum(e => e.Configs.Count);

    private bool CheckRoomLocked(int incomingConfigs, long incomingBytes)
    {
        if (_entries.Count >= MaxEntries)
            return false;
        if (TotalStoredConfigsLocked() + incomingConfigs > MaxTotalConfigs)
            return false;
        // The byte cap load enforces is enforced here too, with
        // headroom for JSON escaping: a store the write side
        // accepts must always read back whole, never an oversized
        // file lost at restart.
        var bytes = incomingBytes;
        foreach (var entry in _entries)
        {
            var rawLength = entry.IsSingle && entry.Configs.Count > 0
                ? entry.Configs[0].Length
                : 0;
            bytes += 256 + (entry.Name.Length + (entry.Url?.Length ?? 0) + rawLength) * 3L;
            if (!entry.IsSingle)
                foreach (var config in entry.Configs)
                    bytes += config.Length * 3L + 4;
        }
        return bytes <= MaxFileBytes;
    }

    public override string ToString()
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            return $"SubscriptionsStore({_entries.Count} entries, " +
                   $"{TotalStoredConfigsLocked()} cached configs)";
        }
    }

    // ---- parsing ---------------------------------------------------

    /// <summary>Every distinct supported config link in a body,
    /// original order standing: plain lines, a whole wrapped
    /// base64 body, and plain lines beside one base64 blob line
    /// all read the same way. Comment lines and junk never stop
    /// the scan; verbatim repeats collapse; the result caps at
    /// MaxConfigsPerSubscription. A Clash YAML body holds no
    /// share links and yields nothing, refused plainly by
    /// callers.</summary>
    public static IReadOnlyList<string> ParseBody(string? body)
    {
        var text = body ?? "";
        if (text.Length > MaxBodyChars)
            return Array.Empty<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var parsed = new List<string>();
        CollectLines(text, depth: 0, seen, parsed);
        if (parsed.Count == 0 && text.Length <= 32 * 1024 * 1024)
        {
            // A wrapped base64 body: no single line decodes to a
            // config, the whole body does.
            var decoded = TryDecodeBase64Text(text.Trim());
            if (decoded is not null && decoded.Contains("://", StringComparison.Ordinal))
                CollectLines(decoded, depth: 1, seen, parsed);
        }
        return parsed;
    }

    private static void CollectLines(
        string body, int depth, HashSet<string> seen, List<string> parsed)
    {
        foreach (var line in body.Split('\n'))
        {
            if (parsed.Count >= MaxConfigsPerSubscription)
                return;
            var trimmed = line.Trim();
            if (trimmed.Length == 0 || trimmed.StartsWith('#'))
                continue;
            if (trimmed.Length > SavedExitsStore.MaxRawChars)
                continue;
            if (trimmed.Contains("://", StringComparison.Ordinal))
            {
                // Parse first, store only success: a verbatim
                // repeat skips the parse, a junk line is never
                // stored and never stops the scan.
                if (seen.Contains(trimmed))
                    continue;
                if (SavedExitsStore.ValidRaw(trimmed) is null)
                    continue;
                seen.Add(trimmed);
                parsed.Add(trimmed);
                continue;
            }
            // Mixed bodies exist: plain lines beside one base64
            // blob line. A blob that decodes to config lines
            // expands one level; anything else stays junk.
            if (depth == 0 && trimmed.Length >= 20)
            {
                var decoded = TryDecodeBase64Text(trimmed);
                if (decoded is not null &&
                    decoded.Contains("://", StringComparison.Ordinal))
                    CollectLines(decoded, depth + 1, seen, parsed);
            }
        }
    }

    private static List<string> ValidateConfigs(IEnumerable<string>? configs)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var valid = new List<string>();
        if (configs is null)
            return valid;
        foreach (var config in configs)
        {
            if (valid.Count >= MaxConfigsPerSubscription)
                break;
            var raw = SavedExitsStore.ValidRaw(config);
            if (raw is not null && seen.Add(raw))
                valid.Add(raw);
        }
        return valid;
    }

    /// <summary>PattNG Utils.decode, copied in shape: standard
    /// base64, then URL-safe, then a padding-trimmed retry, strict
    /// UTF-8 so junk bytes never read as a body.</summary>
    private static string? TryDecodeBase64Text(string? text)
    {
        if (string.IsNullOrEmpty(text))
            return null;
        return DecodeBase64Once(text) ??
               DecodeBase64Once(text.TrimEnd('='));
    }

    private static string? DecodeBase64Once(string text)
    {
        var compact = new string(text.Where(c => !char.IsWhiteSpace(c)).ToArray());
        if (compact.Length == 0)
            return null;
        foreach (var candidate in new[]
                 {
                     compact,
                     compact.Replace('-', '+').Replace('_', '/'),
                 })
        {
            try
            {
                var padded = candidate.PadRight(
                    (candidate.Length + 3) / 4 * 4, '=');
                var bytes = Convert.FromBase64String(padded);
                return new UTF8Encoding(false, throwOnInvalidBytes: true)
                    .GetString(bytes);
            }
            catch
            {
                // Try the next alphabet; junk stays junk.
            }
        }
        return null;
    }

    /// <summary>PattNG Utils.isValidSubUrl, adapted as on Android:
    /// HTTPS always, HTTP too, because user panels do serve HTTP
    /// links; the road choice, not this check, keeps a fetch from
    /// leaking beside a live tunnel. The fragment, PattNG's
    /// import name seat, is allowed and never sent.</summary>
    public static bool IsValidSubscriptionUrl(string? value) =>
        NormalizeSubscriptionUrl(value) is not null;

    private static string? NormalizeSubscriptionUrl(string? value)
    {
        var trimmed = (value ?? "").Trim();
        if (trimmed.Length == 0 || trimmed.Length > MaxUrlChars)
            return null;
        // PattNG Utils.fixIllegalUrl, copied: spaces and pipes in
        // a pasted link become percent escapes before any use.
        var fixedUrl = trimmed.Replace(" ", "%20").Replace("|", "%7C");
        if (!Uri.TryCreate(fixedUrl, UriKind.Absolute, out var uri))
            return null;
        if (uri.Scheme is not ("http" or "https"))
            return null;
        var host = uri.Host;
        if (host.Length == 0 || host.Any(char.IsWhiteSpace))
            return null;
        if (uri.Port is < 1 or > 65535)
            return null;
        return fixedUrl;
    }

    internal static string? HostOf(string url) =>
        Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.Host.Length > 0
            ? uri.Host.ToLowerInvariant()
            : null;

    // ---- naming ------------------------------------------------------

    private static readonly Regex FilenameStar = new(
        @"filename\*\s*=\s*[^']*'[^']*'([^;]+)",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);
    private static readonly Regex FilenamePlain = new(
        @"filename\s*=\s*""?([^"";]+)""?",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    /// <summary>The subscription name a response carries:
    /// Profile-Title first (PattNG SubscriptionInfoParser
    /// decodeTitle, base64: prefix included), then the
    /// Content-Disposition filename stem. Cleaned and capped for
    /// display; null when the headers name nothing usable.</summary>
    public static string? ExtractTitle(IReadOnlyDictionary<string, string>? headers)
    {
        if (headers is null)
            return null;
        return DecodeTitle(HeaderValue(headers, "profile-title"))
               ?? ContentDispositionName(HeaderValue(headers, "content-disposition"));
    }

    private static string? HeaderValue(
        IReadOnlyDictionary<string, string> headers, string name)
    {
        foreach (var pair in headers)
            if (string.Equals(pair.Key, name, StringComparison.OrdinalIgnoreCase))
                return pair.Value;
        return null;
    }

    private static string? DecodeTitle(string? raw)
    {
        var value = (raw ?? "").Trim();
        if (value.Length == 0)
            return null;
        string decoded;
        if (value.StartsWith("base64:", StringComparison.OrdinalIgnoreCase))
            decoded = TryDecodeBase64Text(value["base64:".Length..].Trim()) ?? "";
        else if (value.Contains('%'))
            decoded = PercentDecode(value.Replace("+", " "));
        else
            decoded = value;
        return CleanName(decoded);
    }

    private static string? ContentDispositionName(string? raw)
    {
        var value = (raw ?? "").Trim();
        if (value.Length == 0)
            return null;
        var star = FilenameStar.Match(value);
        var plain = FilenamePlain.Match(value);
        var fileName = star.Success
            ? star.Groups[1].Value.Trim().Trim('"')
            : plain.Success
                ? plain.Groups[1].Value.Trim()
                : null;
        if (fileName is null)
            return null;
        fileName = PercentDecode(fileName);
        var slash = Math.Max(fileName.LastIndexOf('/'), fileName.LastIndexOf('\\'));
        if (slash >= 0)
            fileName = fileName[(slash + 1)..];
        var dot = fileName.LastIndexOf('.');
        var stem = dot > 0 ? fileName[..dot] : fileName;
        return CleanName(stem);
    }

    // Name order: the supplied or header name, the URL fragment
    // (PattNG importUrlAsSubscription remarks), the URL host, then
    // the first config remark.
    private static string SubscriptionName(
        string url, string? suppliedName, IReadOnlyList<string> raws)
    {
        var supplied = CleanName(suppliedName);
        if (supplied is not null)
            return supplied;
        if (Uri.TryCreate(url, UriKind.Absolute, out var uri) &&
            uri.Fragment.Length > 1)
        {
            var fragment = CleanName(PercentDecode(uri.Fragment[1..]));
            if (fragment is not null)
                return fragment;
        }
        var host = HostOf(url);
        if (host is not null)
            return host;
        foreach (var raw in raws)
        {
            var remark = CleanName(ConfigLinkParser.RemarkOf(raw));
            if (remark is not null)
                return remark;
        }
        return "Subscription";
    }

    private static string? CleanName(string? raw)
    {
        var cleaned = NameCleaning.Clean(raw, MaxNameChars);
        return cleaned.Length == 0 ? null : cleaned;
    }

    private static string DefaultSingleName(string raw)
    {
        var endpoint = EndpointOf(raw);
        return endpoint is null
            ? "Config"
            : $"{endpoint.Value.Protocol} {endpoint.Value.Host}";
    }

    private static string PercentDecode(string text)
    {
        try { return Uri.UnescapeDataString(text); }
        catch { return text; }
    }

    // ---- masked detail ------------------------------------------------

    /// <summary>The display detail line for an entry, PattNG
    /// generateDescription masking copied: a single config shows
    /// its protocol and masked endpoint, a URL subscription its
    /// host alone, a pasted list says so. No credential, no URL
    /// path or query, no full endpoint ever shows.</summary>
    public static string MaskedDetail(SubscriptionEntry entry)
    {
        ArgumentNullException.ThrowIfNull(entry);
        if (entry.IsSingle && entry.Configs.Count == 1)
            return MaskedDetail(entry.Configs[0]);
        if (entry.Url is not null)
            return HostOf(entry.Url) ?? "Subscription";
        return "Pasted list";
    }

    /// <summary>The masked detail line for one raw config link:
    /// protocol and masked endpoint, never the credential.</summary>
    public static string MaskedDetail(string? rawLink)
    {
        var endpoint = EndpointOf((rawLink ?? "").Trim());
        if (endpoint is null)
            return "Config";
        var (protocol, host, port) = endpoint.Value;
        string masked;
        if (host.Contains(':'))
        {
            var groups = host.Split(':');
            masked = string.Join(":", groups.Take(2)) + ":***";
        }
        else
        {
            var labels = host.Split('.');
            masked = string.Join(".", labels.Take(labels.Length - 1)) + ".***";
        }
        return $"{protocol.ToUpperInvariant()} · {masked} : {port}";
    }

    // Protocol, host and port read off a link that already
    // validated, for naming and masking only. Null when the shape
    // does not read; callers fall back to a plain word.
    private static (string Protocol, string Host, int Port)? EndpointOf(string raw)
    {
        try
        {
            var schemeEnd = raw.IndexOf("://", StringComparison.Ordinal);
            if (schemeEnd <= 0)
                return null;
            var protocol = raw[..schemeEnd].ToLowerInvariant();
            if (protocol == "vmess")
            {
                var payload = raw[(schemeEnd + 3)..].Split('#')[0].Trim();
                var json = TryDecodeBase64Text(payload);
                if (json is null)
                    return null;
                using var doc = JsonDocument.Parse(json);
                var root = doc.RootElement;
                var host = SavedExitsStore.OptString(root, "add");
                var portText = root.TryGetProperty("port", out var portValue)
                    ? portValue.ValueKind == JsonValueKind.String
                        ? portValue.GetString() ?? ""
                        : portValue.ToString()
                    : "";
                return host.Length > 0 && int.TryParse(portText, out var vmessPort)
                    ? (protocol, host, vmessPort)
                    : null;
            }
            if (protocol == "ss")
            {
                var body = raw[(schemeEnd + 3)..].Split('#')[0].Split('?')[0];
                var at = body.LastIndexOf('@');
                string endpoint;
                if (at >= 0)
                {
                    endpoint = body[(at + 1)..];
                }
                else
                {
                    var decoded = TryDecodeBase64Text(body) ?? "";
                    var innerAt = decoded.LastIndexOf('@');
                    endpoint = innerAt >= 0 ? decoded[(innerAt + 1)..] : "";
                }
                return SplitEndpoint(endpoint) is { } split
                    ? (protocol, split.Host, split.Port)
                    : null;
            }
            if (!Uri.TryCreate(raw, UriKind.Absolute, out var uri) ||
                uri.Host.Length == 0 || uri.Port < 1)
                return null;
            return (protocol, uri.Host, uri.Port);
        }
        catch
        {
            return null;
        }
    }

    private static (string Host, int Port)? SplitEndpoint(string endpoint)
    {
        endpoint = endpoint.Trim().TrimEnd('/');
        if (endpoint.StartsWith('['))
        {
            var close = endpoint.IndexOf(']');
            if (close < 0)
                return null;
            return endpoint.Length > close + 2 && endpoint[close + 1] == ':' &&
                   int.TryParse(endpoint[(close + 2)..], out var bracketPort)
                ? (endpoint[1..close], bracketPort)
                : null;
        }
        var colon = endpoint.LastIndexOf(':');
        if (colon < 0)
            return null;
        return int.TryParse(endpoint[(colon + 1)..], out var port)
            ? (endpoint[..colon], port)
            : null;
    }

    // ---- storage ------------------------------------------------------

    private void EnsureLoadedLocked()
    {
        if (_stateLoaded)
            return;
        if (_file.EnsureLoaded(ParseStoredText, out var entries))
        {
            _entries = entries ?? new List<SubscriptionEntry>();
            _stateLoaded = true;
            _version++;
        }
    }

    private bool PersistLocked()
    {
        if (!_file.Persist(SerializeLocked())) return false;
        _version++;
        return true;
    }

    private string SerializeLocked()
    {
        var array = new JsonArray();
        foreach (var entry in _entries)
        {
            var configs = new JsonArray();
            if (!entry.IsSingle)
                foreach (var config in entry.Configs)
                    configs.Add(config);
            array.Add(new JsonObject
            {
                ["id"] = entry.Id,
                ["kind"] = entry.IsSingle ? "SINGLE" : "SUB",
                ["name"] = entry.Name,
                ["url"] = entry.Url ?? "",
                ["raw"] = entry.IsSingle && entry.Configs.Count > 0
                    ? entry.Configs[0]
                    : "",
                ["fetchedAt"] = entry.UpdatedUtc?.ToUnixTimeMilliseconds() ?? 0L,
                ["lastUpdated"] = entry.UpdatedUtc?.ToUnixTimeMilliseconds() ?? 0L,
                ["autoUpdate"] = entry.AutoUpdate,
                ["updateIntervalMinutes"] = entry.UpdateIntervalMinutes,
                ["addedAt"] = entry.AddedUtc?.ToUnixTimeMilliseconds() ?? 0L,
                ["configs"] = configs,
            });
        }
        var root = new JsonObject
        {
            ["version"] = 1,
            ["entries"] = array,
        };
        return root.ToJsonString();
    }

    // Entries plus loss count, or null when the file cannot be
    // read whole. Grandfathered caps: entry count, configs per
    // subscription, total configs and name length bind new adds,
    // never trim stored history; line length stays bound by the
    // parser itself and the file byte cap bounds the read.
    private static (List<SubscriptionEntry> Value, int Skipped)? ParseStoredText(string text)
    {
        using var doc = JsonDocument.Parse(text);
        var root = doc.RootElement;
        // Version 2 or a cut entries array refuses whole:
        // the file survives untouched and persist refuses,
        // never an empty store the next save makes permanent.
        if (!UpgradeGuards.IsAccepted(UpgradeGuards.JudgeStore(
                root, currentVersion: 1,
                entriesProperty: "entries")))
            return null;
        var entries = new List<SubscriptionEntry>();
        var seenIds = new HashSet<string>(StringComparer.Ordinal);
        var skipped = 0;
        if (!root.TryGetProperty("entries", out var array) ||
            array.ValueKind != JsonValueKind.Array)
            return (entries, skipped);
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        foreach (var item in array.EnumerateArray())
        {
            if (item.ValueKind != JsonValueKind.Object)
            {
                skipped++;
                continue;
            }
            var id = SavedExitsStore.OptString(item, "id");
            var kind = SavedExitsStore.OptString(item, "kind");
            if (id.Length == 0 || kind is not ("SINGLE" or "SUB") || !seenIds.Add(id))
            {
                skipped++;
                continue;
            }
            var configs = new List<string>();
            var seenConfigs = new HashSet<string>(StringComparer.Ordinal);
            if (item.TryGetProperty("configs", out var configsArray) &&
                configsArray.ValueKind == JsonValueKind.Array)
            {
                foreach (var configValue in configsArray.EnumerateArray())
                {
                    var storedConfig = configValue.ValueKind == JsonValueKind.String
                        ? configValue.GetString() ?? ""
                        : "";
                    var config = SavedExitsStore.ValidRaw(storedConfig);
                    if (config is not null && config != storedConfig)
                        skipped++;
                    if (config is null || !seenConfigs.Add(config))
                    {
                        if (storedConfig.Length > 0)
                            skipped++;
                        continue;
                    }
                    configs.Add(config);
                }
            }
            var rawStored = SavedExitsStore.OptString(item, "raw");
            var urlStored = SavedExitsStore.OptString(item, "url");
            var raw = rawStored.Trim();
            var url = urlStored.Trim();
            if (raw != rawStored || url != urlStored)
                skipped++;
            var isSingle = kind == "SINGLE";
            var valid = isSingle
                ? SavedExitsStore.ValidRaw(raw) is not null
                : configs.Count > 0 &&
                  (url.Length == 0 || IsValidSubscriptionUrl(url));
            if (!valid)
            {
                skipped++;
                continue;
            }
            var nameStored = SavedExitsStore.OptString(item, "name");
            var name = NameCleaning.Clean(nameStored, int.MaxValue);
            if (name.Length == 0)
                name = "Subscription";
            if (name != nameStored)
                skipped++;
            var fetchedStored = SavedExitsStore.OptLong(item, "fetchedAt");
            if (fetchedStored == 0)
                // PattNG lastUpdated is the same stamp: an entry
                // carrying only that name still knows its age.
                fetchedStored = SavedExitsStore.OptLong(item, "lastUpdated");
            var fetchedAt = Math.Clamp(fetchedStored, 0L, nowMs);
            if (fetchedAt != fetchedStored)
                skipped++;
            var addedStored = SavedExitsStore.OptLong(item, "addedAt");
            var addedAt = Math.Clamp(addedStored, 0L, nowMs);
            if (addedAt != addedStored)
                skipped++;
            // Migration: an old entry carries none of the PattNG
            // fields and defaults autoUpdate true at 720 for a
            // URL subscription, no auto for a manual entry. A
            // present field is honored and clamped, never counted
            // as corruption: normalizing a new field must not
            // raise a .corrupt backup over a healthy old file.
            var isUrl = !isSingle && url.Length > 0;
            var autoUpdate = isUrl &&
                (!item.TryGetProperty("autoUpdate", out var autoValue) ||
                 autoValue.ValueKind != JsonValueKind.False);
            var intervalStored =
                SavedExitsStore.OptLong(item, "updateIntervalMinutes");
            if (intervalStored == 0)
                intervalStored =
                    SavedExitsStore.OptLong(item, "updateInterval");
            var interval = intervalStored == 0
                ? DefaultUpdateIntervalMinutes
                : ClampUpdateInterval((int)Math.Clamp(
                    intervalStored, 0L, MaxUpdateIntervalMinutes));
            entries.Add(new SubscriptionEntry(
                id, name,
                isUrl ? url : null,
                isSingle ? new[] { raw } : configs.ToArray(),
                fetchedAt > 0
                    ? DateTimeOffset.FromUnixTimeMilliseconds(fetchedAt)
                    : null,
                addedAt > 0
                    ? DateTimeOffset.FromUnixTimeMilliseconds(addedAt)
                    : null,
                isSingle, autoUpdate, interval));
        }
        return (entries, skipped);
    }
}
