// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
//
// Starred exits, the pinned exit and the exact starred pick for
// Windows, ported line by line from the Android SavedExits.kt
// contract (same JSON shape, same caps, same corruption discipline)
// with these named adaptations:
//
// - The store is an instance over a caller-supplied file path, not
//   an Android singleton over filesDir. One instance per path.
// - Link validation rides ConfigLinkParser.TryParse, the Windows
//   parser, so the schemes that can star are the schemes Windows
//   can serve (vless, vmess, trojan, ss, hy2, socks). Android
//   refuses socks; a star Windows cannot serve is
//   refused here exactly as an unreadable link is refused there.
// - There is no log surface in this file at all, so nothing here
//   can log a raw link. Operations report refusal by return value
//   and roll memory back, where Android logs and rolls back.
// - Mutations return bool (or the starred-after state for
//   ToggleStar, as Android) so the caller can narrate a refusal.
//
// Credential rule, copied: Raw, PinnedRaw and ExactPickRaw are
// whole config links, credentials included. They are stored and
// compared, never logged and never shown. SavedExitEntry.ToString
// and SavedExitsStore.ToString are written by hand so a value
// reaching a log line by accident still cannot print a raw link.
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using WayOut.Engine;

namespace WayOut.App;

/// <summary>One starred exit. Identity is the raw link: the same
/// link in a later list is the same exit. Name, exit IP and country
/// ride along for the Saved exits list only.</summary>
public sealed class SavedExitEntry
{
    public SavedExitEntry(string raw, string name = "", string exitIp = "", string country = "")
    {
        Raw = raw ?? "";
        Name = name ?? "";
        ExitIp = exitIp ?? "";
        Country = country ?? "";
    }

    /// <summary>Whole config link, credentials included. Never log
    /// or display this value.</summary>
    public string Raw { get; }
    public string Name { get; }
    public string ExitIp { get; }
    public string Country { get; }

    public override bool Equals(object? obj) =>
        obj is SavedExitEntry other &&
        string.Equals(Raw, other.Raw, StringComparison.Ordinal);

    public override int GetHashCode() => Raw.GetHashCode(StringComparison.Ordinal);

    // Hand-written: the raw link and the exit IP never print.
    public override string ToString() =>
        Country.Length == 2 ? $"SavedExit({Name}, {Country})" : $"SavedExit({Name})";
}

public sealed class SavedExitsStore
{
    public const int MaxEntries = 512;
    public const int MaxRawChars = 8192;
    public const int MaxNameChars = 256;
    private const long MaxFileBytes = 8L * 1024 * 1024;

    private readonly object _gate = new();
    private readonly DurableJsonFile _file;
    private bool _stateLoaded;
    private long _version;
    private List<SavedExitEntry> _entries = new();
    private string? _pinnedRaw;
    private string? _exactPickRaw;

    public SavedExitsStore(string path)
    {
        if (string.IsNullOrWhiteSpace(path))
            throw new ArgumentException("A saved exits file path is required.", nameof(path));
        FilePath = path;
        _file = new DurableJsonFile(path, MaxFileBytes);
        lock (_gate) EnsureLoadedLocked();
    }

    public string FilePath { get; }

    /// <summary>True when neither the main file nor its backup
    /// could be read. Memory stays empty and every persist refuses,
    /// so the unreadable files survive untouched; the load retries
    /// only when the files on disk change.</summary>
    public bool LoadFailed
    {
        get { lock (_gate) { EnsureLoadedLocked(); return _file.LoadFailed; } }
    }

    public IReadOnlyList<SavedExitEntry> Entries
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

    /// <summary>The pinned raw link, or null. Never log it.</summary>
    public string? PinnedRaw
    {
        get { lock (_gate) { EnsureLoadedLocked(); return _pinnedRaw; } }
    }

    /// <summary>The exact starred pick for the next connect or live
    /// switch, or null. Never log it.</summary>
    public string? ExactPickRaw
    {
        get { lock (_gate) { EnsureLoadedLocked(); return _exactPickRaw; } }
    }

    public bool IsStarred(string? raw)
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var identity = (raw ?? "").Trim();
            return identity.Length > 0 && _entries.Any(e => e.Raw == identity);
        }
    }

    /// <summary>Adds or removes one exit. Returns true when it is
    /// starred after the toggle. A refused star (unreadable link,
    /// store full, persist failure) returns false; a failed unstar
    /// returns true because the star stands, memory and disk never
    /// silently diverging.</summary>
    public bool ToggleStar(SavedExitEntry entry)
    {
        ArgumentNullException.ThrowIfNull(entry);
        lock (_gate)
        {
            EnsureLoadedLocked();
            // Identity is the trimmed raw everywhere: load trims,
            // so a star stored untrimmed would never match again.
            var identity = entry.Raw.Trim();
            // An existing star always toggles off, even a
            // grandfathered link past today's length cap: the cap
            // binds new stars, never traps a stored one.
            var existing = _entries.FirstOrDefault(e => e.Raw == identity);
            if (existing is null && ValidRaw(identity) is null)
                return false;
            if (existing is not null)
            {
                var index = _entries.IndexOf(existing);
                var oldPick = _exactPickRaw;
                _entries.RemoveAt(index);
                if (_exactPickRaw == identity) _exactPickRaw = null;
                if (!PersistLocked())
                {
                    _entries.Insert(index, existing);
                    _exactPickRaw = oldPick;
                    return true;
                }
                return false;
            }
            if (_entries.Count >= MaxEntries)
                return false;
            var stored = new SavedExitEntry(
                identity,
                NameCleaning.Clean(entry.Name, MaxNameChars),
                CleanExitIp(entry.ExitIp),
                CleanCountry(entry.Country));
            _entries.Add(stored);
            if (!PersistLocked())
            {
                _entries.Remove(stored);
                return false;
            }
            return true;
        }
    }

    public bool ToggleStar(string raw, string name = "", string exitIp = "", string country = "") =>
        ToggleStar(new SavedExitEntry(raw, name, exitIp, country));

    /// <summary>Removes a star by raw link, clearing an exact pick
    /// that pointed at it. False when nothing was removed or the
    /// removal could not be saved (the entry then stands again).</summary>
    public bool Remove(string? raw)
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var identity = (raw ?? "").Trim();
            var before = new List<SavedExitEntry>(_entries);
            var oldPick = _exactPickRaw;
            var removed = _entries.RemoveAll(e => e.Raw == identity) > 0;
            var pickCleared = _exactPickRaw == identity && identity.Length > 0;
            if (pickCleared) _exactPickRaw = null;
            if (!removed && !pickCleared)
                return false;
            if (!PersistLocked())
            {
                _entries = before;
                _exactPickRaw = oldPick;
                return false;
            }
            return true;
        }
    }

    /// <summary>Pins one exit, starred or not, or clears the pin
    /// with null. False when the link is unreadable or the change
    /// could not be saved (the previous pin then stands).</summary>
    public bool SetPin(string? raw)
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var identity = raw?.Trim();
            if (identity is not null && identity.Length == 0)
                return false;
            if (_pinnedRaw == identity)
                return true;
            if (identity is not null &&
                _entries.All(e => e.Raw != identity) &&
                ValidRaw(identity) is null)
                return false;
            var old = _pinnedRaw;
            _pinnedRaw = identity;
            if (!PersistLocked())
            {
                _pinnedRaw = old;
                return false;
            }
            return true;
        }
    }

    /// <summary>Sets the exact pick, which must be a starred exit,
    /// or clears it with null. A pick whose star is gone is refused
    /// instead of resurrecting an exit the user unstarred.</summary>
    public bool SetExactPick(string? raw)
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var identity = raw?.Trim();
            if (_exactPickRaw == identity)
                return true;
            if (identity is not null && _entries.All(e => e.Raw != identity))
                return false;
            var old = _exactPickRaw;
            _exactPickRaw = identity;
            if (!PersistLocked())
            {
                _exactPickRaw = old;
                return false;
            }
            return true;
        }
    }

    /// <summary>Returns the exact pick and clears it, persisted.
    /// The caller consumes on proven serve, not on attempt. When
    /// the clear cannot be saved the pick stands and null returns,
    /// so a pick is never served twice off a failed write.</summary>
    public string? ConsumeExactPick()
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            var pick = _exactPickRaw;
            if (pick is null)
                return null;
            _exactPickRaw = null;
            if (!PersistLocked())
            {
                _exactPickRaw = pick;
                return null;
            }
            return pick;
        }
    }

    public override string ToString()
    {
        lock (_gate)
        {
            EnsureLoadedLocked();
            return $"SavedExitsStore({_entries.Count} starred, " +
                   $"pinned={_pinnedRaw is not null}, exactPick={_exactPickRaw is not null})";
        }
    }

    // ---- load, parse, persist ------------------------------------

    private sealed class LoadedState
    {
        public string? Pinned;
        public string? ExactPick;
        public List<SavedExitEntry> Entries = new();
    }

    private void EnsureLoadedLocked()
    {
        if (_stateLoaded)
            return;
        if (_file.EnsureLoaded(ParseStoredText, out var state))
        {
            _pinnedRaw = state?.Pinned;
            _exactPickRaw = state?.ExactPick;
            _entries = state?.Entries ?? new List<SavedExitEntry>();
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
            array.Add(new JsonObject
            {
                ["raw"] = entry.Raw,
                ["name"] = entry.Name,
                ["ip"] = entry.ExitIp,
                ["country"] = entry.Country,
            });
        }
        var root = new JsonObject
        {
            ["pinned"] = _pinnedRaw ?? "",
            ["exactPick"] = _exactPickRaw ?? "",
            ["saved"] = array,
        };
        return root.ToJsonString();
    }

    // Parsed into temporary state and committed only as a whole, so
    // a torn entry can never leave half a load behind. The skipped
    // count is every item dropped or trimmed: a partial parse is
    // backed up before anything may overwrite it.
    private static (LoadedState Value, int Skipped)? ParseStoredText(string text)
    {
        using var doc = JsonDocument.Parse(text);
        var root = doc.RootElement;
        // No version written today, so standing files judge
        // AcceptLegacy; a future version or wrong shape
        // refuses whole and overwrites nothing.
        if (!UpgradeGuards.IsAccepted(UpgradeGuards.JudgeStore(
                root, currentVersion: 1,
                entriesProperty: "saved")))
            return null;
        var skipped = 0;
        // Grandfathered caps: entry count and name length bind new
        // stars, never trim stored ones. Link length stays bound by
        // the parser itself, which refuses a longer link anywhere
        // it is used, so storing one would keep a star that can
        // never serve.
        var pinnedStored = OptString(root, "pinned");
        var pinned = ValidRaw(pinnedStored);
        if (pinnedStored.Length > 0 && pinned != pinnedStored)
            skipped++;
        var entries = new List<SavedExitEntry>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        if (root.TryGetProperty("saved", out var array) &&
            array.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in array.EnumerateArray())
            {
                if (item.ValueKind != JsonValueKind.Object)
                {
                    skipped++;
                    continue;
                }
                var rawStored = OptString(item, "raw");
                var raw = ValidRaw(rawStored);
                if (raw is null || !seen.Add(raw))
                {
                    skipped++;
                    continue;
                }
                if (raw != rawStored)
                    skipped++;
                var nameStored = OptString(item, "name");
                var name = NameCleaning.Clean(nameStored, int.MaxValue);
                var ipStored = OptString(item, "ip");
                var exitIp = CleanExitIp(ipStored);
                var countryStored = OptString(item, "country");
                var country = CleanCountry(countryStored);
                if (name != nameStored || exitIp != ipStored || country != countryStored)
                    skipped++;
                entries.Add(new SavedExitEntry(raw, name, exitIp, country));
            }
        }
        // The exact pick is a starred pick: a pick whose star is
        // gone is dangling and clears instead of resurrecting an
        // exit the user unstarred.
        var pickStored = OptString(root, "exactPick");
        var pick = ValidRaw(pickStored);
        if (pick is not null && entries.All(e => e.Raw != pick))
            pick = null;
        if (pickStored.Length > 0 && pick != pickStored)
            skipped++;
        return (new LoadedState { Pinned = pinned, ExactPick = pick, Entries = entries }, skipped);
    }

    internal static string OptString(JsonElement obj, string name) =>
        obj.TryGetProperty(name, out var value) &&
        value.ValueKind == JsonValueKind.String
            ? value.GetString() ?? ""
            : "";

    internal static long OptLong(JsonElement obj, string name) =>
        obj.TryGetProperty(name, out var value) &&
        value.ValueKind == JsonValueKind.Number &&
        value.TryGetInt64(out var number)
            ? number
            : 0L;

    /// <summary>The trimmed link when Windows can serve it, else
    /// null. The one validation road for stars, pins, picks and
    /// subscription configs.</summary>
    internal static string? ValidRaw(string? value)
    {
        var trimmed = (value ?? "").Trim();
        if (trimmed.Length == 0 || trimmed.Length > MaxRawChars)
            return null;
        return ConfigLinkParser.TryParse(trimmed, requireCountryProof: false) is not null
            ? trimmed
            : null;
    }

    internal static string CleanExitIp(string? value)
    {
        var trimmed = (value ?? "").Trim();
        return IsValidIpLiteral(trimmed) ? trimmed : "";
    }

    internal static string CleanCountry(string? value)
    {
        var trimmed = (value ?? "").Trim().ToUpperInvariant();
        return trimmed.Length == 2 && trimmed.All(c => c is >= 'A' and <= 'Z')
            ? trimmed
            : "";
    }

    // Strict IP literal, ported from Android Cleanness: an IPv4
    // dotted quad with in-range octets and no leading zeros, or an
    // IPv6 literal whose embedded IPv4 tail obeys the same quad
    // rule, so no reader downstream can reinterpret the address.
    internal static bool IsValidIpLiteral(string value)
    {
        if (value.Length == 0 || value.Length > 45)
            return false;
        if (value.Contains(':'))
        {
            if (value.Any(c => !"0123456789abcdefABCDEF:.".Contains(c)))
                return false;
            if (value.Contains('.'))
            {
                var tail = value[(value.LastIndexOf(':') + 1)..];
                if (!IsStrictQuad(tail))
                    return false;
            }
            return IPAddress.TryParse(value, out var address) &&
                   address.AddressFamily == AddressFamily.InterNetworkV6;
        }
        return IsStrictQuad(value);
    }

    private static bool IsStrictQuad(string value)
    {
        var parts = value.Split('.');
        return parts.Length == 4 && parts.All(part =>
            part.Length is >= 1 and <= 3 &&
            part.All(char.IsDigit) &&
            (part.Length == 1 || part[0] != '0') &&
            int.Parse(part) <= 255);
    }
}

/// <summary>UI-safe display names, shared by saved exits and
/// subscriptions: bidi controls and other format characters
/// (U+202A to U+202E, U+2066 to U+2069, marks, zero-width) never
/// reach a list, where they could reorder the row text around the
/// flag and country. Ported from the Android cleanName roads.</summary>
internal static class NameCleaning
{
    private static readonly Regex WhitespaceRun = new(@"\s+", RegexOptions.Compiled);

    public static string Clean(string? raw, int capChars)
    {
        if (string.IsNullOrEmpty(raw))
            return "";
        var chars = raw.ToCharArray();
        for (var i = 0; i < chars.Length; i++)
        {
            var category = CharUnicodeInfo.GetUnicodeCategory(chars[i]);
            if (category is UnicodeCategory.Control or UnicodeCategory.Format)
                chars[i] = ' ';
        }
        var cleaned = WhitespaceRun.Replace(new string(chars), " ").Trim();
        if (cleaned.Length > capChars)
            cleaned = cleaned[..capChars];
        if (cleaned.Length > 0 && char.IsHighSurrogate(cleaned[^1]))
            cleaned = cleaned[..^1];
        return cleaned.TrimEnd();
    }
}

/// <summary>
/// The durable JSON file road both stores ride, ported from the
/// Android SavedExits and Subscriptions storage sections:
///
/// - Load parses the main file whole into temporary state; a
///   partial parse (items skipped or trimmed) is copied to a
///   unique .corrupt backup name, never overwriting an earlier
///   backup, before anything may replace it.
/// - A main file missing or unparseable recovers from the .bak
///   previous-good rotation instead of losing everything.
/// - When neither file can be read the load has failed: persist
///   refuses to overwrite either file, and the load retries only
///   when the files on disk change, never in a backup-copying
///   loop.
/// - Persist writes a temp file, flushes it to disk, rotates the
///   known-good main file to .bak, then moves the temp into
///   place. A corrupt main never rotates over the good backup it
///   recovered from. The write cap is the load cap, grandfathered
///   at the loaded size: a store loaded past the cap may hold or
///   shrink, never grow.
///
/// Callers hold their own lock around every call; one instance
/// per path. Nothing here logs: file contents are credentials.
/// </summary>
internal sealed class DurableJsonFile
{
    private readonly string _path;
    private readonly long _maxBytes;
    private bool _loaded;
    private bool _loadFailed;
    private string? _loadFailedSignature;
    private bool _mainKnownGood;
    private long _grandfatherBytes;
    private string? _corruptPendingFile;

    public DurableJsonFile(string path, long maxBytes)
    {
        _path = path;
        _maxBytes = maxBytes;
    }

    public bool LoadFailed => _loadFailed;

    private string BackupPath => _path + ".bak";

    private string Signature() => $"{SignatureOf(_path)}|{SignatureOf(BackupPath)}";

    private static string SignatureOf(string path)
    {
        var info = new FileInfo(path);
        return info.Exists ? $"{info.Length}:{info.LastWriteTimeUtc.Ticks}" : "missing";
    }

    /// <summary>True once a parse or a recovery has committed, or
    /// when no file exists yet (value null, empty state). False
    /// when the load failed whole and persist must refuse.</summary>
    public bool EnsureLoaded<T>(
        Func<string, (T Value, int Skipped)?> parse, out T? value) where T : class
    {
        value = null;
        if (_loaded)
            return true;
        // A failed load retries only when the files change:
        // re-parsing and re-backing-up the same corrupt bytes on
        // every read would copy them without bound.
        if (_loadFailed && Signature() == _loadFailedSignature)
            return false;
        try
        {
            var mainExists = File.Exists(_path);
            var backupExists = File.Exists(BackupPath);
            if (!mainExists && !backupExists)
            {
                MarkLoaded();
                return true;
            }
            if (mainExists)
            {
                var main = TryParseFile(_path, parse);
                if (main is not null)
                {
                    _mainKnownGood = main.Value.Skipped == 0;
                    _grandfatherBytes = new FileInfo(_path).Length;
                    value = main.Value.Value;
                    if (main.Value.Skipped > 0)
                        BackupCorrupt(_path);
                    MarkLoaded();
                    return true;
                }
                BackupCorrupt(_path);
            }
            if (backupExists)
            {
                var recovered = TryParseFile(BackupPath, parse);
                if (recovered is not null)
                {
                    _mainKnownGood = false;
                    _grandfatherBytes = new FileInfo(BackupPath).Length;
                    value = recovered.Value.Value;
                    if (recovered.Value.Skipped > 0)
                        BackupCorrupt(BackupPath);
                    MarkLoaded();
                    return true;
                }
            }
            // Neither file read: the load failed whole. Loaded
            // never stands and persist refuses, so the unreadable
            // files survive for a later build or a manual rescue
            // instead of being overwritten by the first new entry.
            _loadFailed = true;
            _loadFailedSignature = Signature();
            return false;
        }
        catch
        {
            // A throw after the commit must not un-load a state
            // that already parsed whole.
            if (_loaded)
                return true;
            value = null;
            _loadFailed = true;
            try { _loadFailedSignature = Signature(); }
            catch { _loadFailedSignature = null; }
            return false;
        }
    }

    private void MarkLoaded()
    {
        _loaded = true;
        _loadFailed = false;
        _loadFailedSignature = null;
    }

    private (T Value, int Skipped)? TryParseFile<T>(
        string path, Func<string, (T Value, int Skipped)?> parse) where T : class
    {
        try
        {
            var info = new FileInfo(path);
            if (!info.Exists || info.Length > _maxBytes)
                return null;
            return parse(File.ReadAllText(path, Encoding.UTF8));
        }
        catch
        {
            return null;
        }
    }

    // Corrupt backups are capped: at most three kept, oldest
    // pruned before a new copy, and an oversized source is
    // never copied whole. Without the cap every partial load
    // added another full copy forever.
    private const int MaxCorruptBackups = 3;

    /// <summary>Copies the file to a fresh backup name, never
    /// overwriting a kept backup. A failed copy stays pending:
    /// persist must not replace the corrupt file until it lands.
    /// An oversized source counts as backed up: it is refused
    /// whole already, and copying it is the disk-fill road.</summary>
    private void BackupCorrupt(string file)
    {
        try
        {
            if (new FileInfo(file).Length > 2 * _maxBytes)
            {
                _corruptPendingFile = null;
                return;
            }
            var dir = Path.GetDirectoryName(Path.GetFullPath(file))!;
            var baseName = Path.GetFileName(_path) + ".corrupt";
            var kept = Directory.EnumerateFiles(dir, baseName + "*")
                .Where(path =>
                {
                    var name = Path.GetFileName(path);
                    return name == baseName ||
                        name.StartsWith(baseName + "-",
                            StringComparison.Ordinal) &&
                        name[(baseName.Length + 1)..]
                            .All(char.IsAsciiDigit);
                })
                .OrderBy(path => new FileInfo(path)
                    .LastWriteTimeUtc)
                .ToList();
            while (kept.Count >= MaxCorruptBackups)
            {
                File.Delete(kept[0]);
                kept.RemoveAt(0);
            }
            var dest = Path.Combine(dir, baseName);
            var suffix = 1;
            while (File.Exists(dest))
            {
                suffix++;
                dest = Path.Combine(dir, $"{baseName}-{suffix}");
            }
            File.Copy(file, dest, overwrite: false);
            _corruptPendingFile = null;
        }
        catch
        {
            _corruptPendingFile = file;
        }
    }

    /// <summary>Atomic replace with previous-good rotation to
    /// .bak. False when nothing was written (size cap, corrupt
    /// backup pending, IO failure); callers roll back instead of
    /// letting memory and disk diverge silently.</summary>
    public bool Persist(string text)
    {
        if (!_loaded || _loadFailed)
            return false;
        var bytes = Encoding.UTF8.GetBytes(text);
        // Grandfathered size: a store loaded past the cap may
        // persist at or below its loaded size, never grow past it.
        if (bytes.LongLength > Math.Max(_maxBytes, _grandfatherBytes))
            return false;
        var temp = _path + ".tmp";
        try
        {
            var dir = Path.GetDirectoryName(Path.GetFullPath(_path));
            if (dir is not null)
                Directory.CreateDirectory(dir);
            if (_corruptPendingFile is not null)
            {
                if (!File.Exists(_corruptPendingFile))
                {
                    _corruptPendingFile = null;
                }
                else
                {
                    BackupCorrupt(_corruptPendingFile);
                    if (_corruptPendingFile is not null)
                        return false;
                }
            }
            using (var stream = new FileStream(
                       temp, FileMode.Create, FileAccess.Write, FileShare.None))
            {
                stream.Write(bytes, 0, bytes.Length);
                stream.Flush(flushToDisk: true);
            }
            var rotated = false;
            if (File.Exists(_path) && _mainKnownGood)
            {
                try { File.Delete(BackupPath); } catch { /* rotation below judges */ }
                try
                {
                    File.Move(_path, BackupPath);
                    rotated = true;
                }
                catch
                {
                    // Rotation failed: keep the old file whole
                    // rather than overwriting it with no backup.
                    try { File.Delete(temp); } catch { /* best effort */ }
                    return false;
                }
            }
            try
            {
                File.Move(temp, _path, overwrite: true);
            }
            catch
            {
                if (rotated && !File.Exists(_path) && File.Exists(BackupPath))
                {
                    try { File.Move(BackupPath, _path); } catch { /* best effort */ }
                }
                try { File.Delete(temp); } catch { /* best effort */ }
                return false;
            }
            _mainKnownGood = true;
            _grandfatherBytes = bytes.LongLength;
            return true;
        }
        catch
        {
            try { File.Delete(temp); } catch { /* best effort */ }
            return false;
        }
    }
}
