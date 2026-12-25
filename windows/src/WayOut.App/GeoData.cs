// SPDX-License-Identifier: AGPL-3.0-only
// Geo data behind routing, ported from Android GeoAssets.kt:
// three files, PattNG sources, mutable latest release named as
// such, validation framing plus required categories plus head
// shape, staged download, journalled set apply with recovery.
// Windows adaptation: files live in user state and both Xray
// spawns set XRAY_LOCATION_ASSET there. Downloads ride serving
// SOCKS while connected; manual update may go direct only while
// engine off, rechecked before each file and before apply. A
// trimmed bundled seed beside the exe extracts into state so a
// fresh install routes before any download lands; the full set
// then replaces it through the background ensure road.
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using WayOut.Engine;

namespace WayOut.App;

public static class GeoData
{
    public static readonly string[] FileNames =
        { "geosite.dat", "geoip.dat", "geoip-only-cn-private.dat" };
    public const string SmallFileName = "geoip-only-cn-private.dat";
    // The small file always comes from this fixed road, never
    // from the chosen source, so its applied-source record
    // names the road it really rode.
    public const string SmallSource = "Loyalsoldier/geoip";
    // Applied-source marker for files standing from the bundled
    // seed: never a download source, so the background ensure
    // fetches the full set over the trimmed seed, small file
    // included, instead of reading seed validity as provenance.
    public const string BundledSeedSource = "bundled-seed";
    public const string SeedDirName = "geo-seed";
    public const string SeedManifestName = "manifest.json";
    public const string SeedStampName = "geo-seed.stamp";

    // Files a posture actually reads. Iran routing reads all
    // three; PrivateOnly (BypassLan without routing, kill
    // switch off, the RoutingOptionsLocked preset shape) reads
    // geosite plus the small file and never geoip.dat, so an
    // unrelated geoip failure cannot stick it off. Kill switch
    // on with no routing is preset Off: no geo road at all.
    public static string[] RequiredNames(
        bool routingEnabled, bool bypassLan, bool killSwitch) =>
        routingEnabled
            ? FileNames
            : bypassLan && !killSwitch
                ? new[] { FileNames[0], SmallFileName }
                : Array.Empty<string>();

    // Which required files must download: an invalid file, or
    // a source-provided file whose standing copy came from a
    // different source than the chosen one. A valid standing
    // copy from another source is not evidence for this
    // source and never earns its record without a fresh
    // download. The small file rides its fixed road, so only
    // invalidity refetches it, with one exception: a small
    // file standing from the trimmed bundled seed still owes
    // the full fixed-road copy. Files outside required are
    // never fetched, however broken they stand.
    public static List<string> FilesToFetch(
        IReadOnlyList<string> required,
        IReadOnlySet<string> validNames,
        IReadOnlyDictionary<string, string> appliedSources,
        string source) =>
        required.Where(name =>
            !validNames.Contains(name) ||
            appliedSources.GetValueOrDefault(name) ==
                BundledSeedSource ||
            (name != SmallFileName &&
             appliedSources.GetValueOrDefault(name) != source))
            .ToList();
    private const string SmallUrl =
        "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/geoip-only-cn-private.dat";
    private const long MaxBytes = 64L * 1024 * 1024;
    private const string Journal = "geo-apply.journal";
    private static readonly object Gate = new();
    private static readonly Dictionary<string, bool> ValidCache = new();
    // Last seed check fingerprint: manifest, stamp and standing
    // files unchanged means the verdict stands, so the routing
    // check can call extraction every config build without
    // re-reading or re-hashing the seed. A refused seed (hash
    // mismatch, torn manifest) is cached the same way and only
    // retries when something on disk actually changes.
    private static (string Key, long Generation, bool SeedStanding)?
        _seedCheckCache;
    private static int _seq;
    private static (string Dir, string Source, Task<bool> Run)?
        _updateInFlight;

    // Last set this process actually applied, source and time:
    // the durable record is Settings GeoAppliedSource and
    // GeoUpdatedAtMs, written by the caller on success; these
    // name the standing files without a settings read and are
    // never set by a failed or merely staged update.
    public static string? LastAppliedSource { get; private set; }
    public static DateTimeOffset? LastAppliedAtUtc { get; private set; }

    public static bool AllValid(string dir) =>
        AllValid(dir, FileNames);

    // Readiness for one posture: journal recovery first, then
    // only the named files decide.
    public static bool AllValid(
        string dir, IReadOnlyList<string> names)
    {
        lock (Gate) RecoverLocked(dir);
        return names.All(name => IsValid(Path.Combine(dir, name)));
    }

    public static bool IsValid(string path)
    {
        var info = new FileInfo(path);
        if (!info.Exists || info.Length == 0) return false;
        var key = info.FullName + ":" + info.Length + ":" +
                  info.LastWriteTimeUtc.Ticks;
        lock (Gate)
        {
            if (ValidCache.TryGetValue(key, out var hit)) return hit;
        }
        var result = IsValidUncached(info);
        lock (Gate)
        {
            if (ValidCache.Count > 16) ValidCache.Clear();
            ValidCache[key] = result;
        }
        return result;
    }

    private enum Kind { Geosite, Geoip, Small }

    private static Kind KindOf(string path) =>
        Path.GetFileName(path).StartsWith("geoip-only", StringComparison.Ordinal)
            ? Kind.Small
            : Path.GetFileName(path).StartsWith("geosite", StringComparison.Ordinal)
                ? Kind.Geosite : Kind.Geoip;

    private static bool IsValidUncached(FileInfo info)
    {
        var kind = KindOf(info.FullName);
        var minBytes = kind == Kind.Small ? 64 : 1024;
        if (info.Length < minBytes || info.Length > MaxBytes) return false;
        var required = kind switch
        {
            Kind.Geosite => new HashSet<string>
                { "PRIVATE", "CATEGORY-ADS-ALL", "CATEGORY-IR" },
            Kind.Geoip => new HashSet<string> { "IR" },
            _ => new HashSet<string> { "PRIVATE" },
        };
        var seen = new HashSet<string>();
        try
        {
            using var input = new BufferedStream(info.OpenRead());
            var count = 0;
            while (true)
            {
                var tag = ReadVarint(input);
                if (tag is null) break;
                if (tag != 0x0A) return false;
                var len = ReadVarint(input);
                if (len is null or < 0 or > MaxBytes) return false;
                var headSize = (int)Math.Min(len.Value, 128);
                var head = new byte[headSize];
                if (!ReadFully(input, head)) return false;
                var code = EntryCode(head);
                if (code is null || code.Length > 64 ||
                    code.Any(c => c < '!' || c > '~')) return false;
                var upper = code.ToUpperInvariant();
                if (required.Contains(upper)) seen.Add(upper);
                if (!SkipFully(input, len.Value - headSize)) return false;
                count++;
            }
            // The bundled seed is trimmed to the categories
            // routing reads, so the entry floor is exactly the
            // required subset: geosite three, geoip and the
            // small file one each. Framing, required codes and
            // head shape still judge every entry that stands.
            return count >= required.Count &&
                   required.IsSubsetOf(seen) &&
                   HeadShapeMatches(info, kind);
        }
        catch { return false; }
    }

    private static string? EntryCode(byte[] head)
    {
        var pos = 0;
        long? Varint()
        {
            long value = 0; var shift = 0;
            while (shift < 64)
            {
                if (pos >= head.Length) return null;
                var b = head[pos++];
                value |= (long)(b & 0x7F) << shift;
                if ((b & 0x80) == 0) return value;
                shift += 7;
            }
            return null;
        }
        if (Varint() != 0x0A) return null;
        var len = Varint();
        if (len is null or <= 0 or > 64 || pos + len > head.Length)
            return null;
        return Encoding.UTF8.GetString(head, pos, (int)len.Value);
    }

    private static bool HeadShapeMatches(FileInfo info, Kind kind)
    {
        try
        {
            using var stream = info.OpenRead();
            var prefix = new byte[256 * 1024];
            var read = 0;
            while (read < prefix.Length)
            {
                var n = stream.Read(prefix, read, prefix.Length - read);
                if (n <= 0) break;
                read += n;
            }
            var pos = 0;
            long? Varint()
            {
                long value = 0; var shift = 0;
                while (shift < 64)
                {
                    if (pos >= read) return null;
                    var b = prefix[pos++];
                    value |= (long)(b & 0x7F) << shift;
                    if ((b & 0x80) == 0) return value;
                    shift += 7;
                }
                return null;
            }
            for (var sampled = 0; sampled < 16 && pos < read; sampled++)
            {
                if (Varint() != 0x0A) return false;
                var entryLen = Varint();
                if (entryLen is null) return false;
                var entryEnd = (int)Math.Min(read, pos + entryLen.Value);
                bool? shaped = null;
                var codeSeen = false;
                while (pos < entryEnd)
                {
                    var tag = Varint();
                    if (tag == 0x0A)
                    {
                        var len = Varint();
                        if (len is null or <= 0 or > 64 ||
                            pos + len > read) return false;
                        if (prefix.Skip(pos).Take((int)len.Value)
                            .Any(b => b < 0x21 || b > 0x7E)) return false;
                        codeSeen = true;
                        pos += (int)len.Value;
                    }
                    else if (tag == 0x12)
                    {
                        var len = Varint();
                        if (len is null or <= 0 || pos >= read) return false;
                        if (kind == Kind.Geosite)
                        {
                            var inner = Varint();
                            var type = inner == 0x08 ? Varint() : null;
                            var domainTag = type is >= 0 and <= 3
                                ? Varint() : null;
                            var domainLen = domainTag == 0x12
                                ? Varint() : null;
                            shaped = domainLen is >= 1 and <= 253 &&
                                     pos + domainLen <= read;
                        }
                        else
                        {
                            var inner = Varint();
                            var ipLen = inner == 0x0A ? Varint() : null;
                            if (ipLen is not (4 or 16)) shaped = false;
                            else if (pos + ipLen > read) shaped = true;
                            else
                            {
                                pos += (int)ipLen.Value;
                                var prefixTag = Varint();
                                var prefixLen = prefixTag == 0x10
                                    ? Varint() : null;
                                shaped = prefixTag is null ||
                                    prefixLen is not null &&
                                    prefixLen >= 0 &&
                                    prefixLen <= ipLen * 8;
                            }
                        }
                        pos = entryEnd;
                    }
                    else return false;
                }
                if (!codeSeen) return false;
                if (shaped is not null) return shaped.Value;
                pos = entryEnd;
            }
            return false;
        }
        catch { return false; }
    }

    private static long? ReadVarint(Stream input)
    {
        long value = 0; var shift = 0; var any = false;
        while (shift < 64)
        {
            var b = input.ReadByte();
            if (b < 0) return any ? -1 : null;
            any = true;
            value |= (long)(b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
            shift += 7;
        }
        return -1;
    }

    private static bool ReadFully(Stream input, byte[] buffer)
    {
        var at = 0;
        while (at < buffer.Length)
        {
            var n = input.Read(buffer, at, buffer.Length - at);
            if (n <= 0) return false;
            at += n;
        }
        return true;
    }

    private static bool SkipFully(Stream input, long count)
    {
        var buffer = new byte[16 * 1024];
        var remaining = count;
        while (remaining > 0)
        {
            var n = input.Read(buffer, 0,
                (int)Math.Min(buffer.Length, remaining));
            if (n <= 0) return false;
            remaining -= n;
        }
        return true;
    }

    // One seed extraction verdict. ExtractedNames names exactly
    // the files this call applied from the seed, the only files
    // that may earn the bundled-seed applied-source marker.
    // SeedStanding says seed files stand after the call, whether
    // this call extracted them or an earlier launch did.
    public sealed record GeoSeedResult(
        bool Extracted, long Generation,
        IReadOnlyList<string> ExtractedNames, bool SeedStanding);

    private sealed record SeedManifest(
        long Generation, Dictionary<string, string> Hashes);

    // Bundled seed extraction, cheap enough for the routing
    // check: a fingerprint cache answers unchanged disks, and
    // seed bytes are hashed only when a file actually extracts.
    // The rules, per file so a mixed set keeps its best copy:
    // missing or corrupt extracts and heals; a seed file at the
    // same or a newer generation than the bundle keeps; a newer
    // bundled generation replaces seed files; a valid file with
    // no seed stamp entry is downloaded or legacy and is never
    // overwritten, and a valid file whose hash no longer
    // matches its stamp entry was downloaded over the seed and
    // is protected the same way. Extraction stages copies in
    // state, verifies manifest sha256 and validity on the
    // staged bytes, and applies through the journalled set
    // road; any refusal leaves the standing set untouched.
    public static GeoSeedResult ExtractSeedIfNeeded(
        string stateDir, string exeDir)
    {
        lock (Gate)
        {
            try
            {
                return ExtractSeedLocked(stateDir, exeDir);
            }
            catch
            {
                // Seed trouble never blocks launch or routing:
                // the standing set, valid or not, is judged by
                // the roads that already owned that verdict.
                return new GeoSeedResult(
                    false, 0, Array.Empty<string>(), false);
            }
        }
    }

    private static GeoSeedResult ExtractSeedLocked(
        string stateDir, string exeDir)
    {
        Directory.CreateDirectory(stateDir);
        RecoverLocked(stateDir);
        var seedDir = Path.Combine(exeDir, SeedDirName);
        var manifestPath = Path.Combine(seedDir, SeedManifestName);
        var stampPath = Path.Combine(stateDir, SeedStampName);
        var key = SeedCheckKey(stateDir, manifestPath, stampPath);
        if (_seedCheckCache is { } cache && cache.Key == key)
            return new GeoSeedResult(false, cache.Generation,
                Array.Empty<string>(), cache.SeedStanding);

        GeoSeedResult Finish(GeoSeedResult result)
        {
            _seedCheckCache = (
                SeedCheckKey(stateDir, manifestPath, stampPath),
                result.Generation, result.SeedStanding);
            return result;
        }

        var stamp = ReadStamp(stampPath);
        var valid = FileNames.ToDictionary(
            name => name,
            name => IsValid(Path.Combine(stateDir, name)));
        var seedStanding = stamp.Generation is not null &&
            FileNames.Any(name => valid[name] &&
                (stamp.Entries.Count == 0 ||
                 stamp.Entries.ContainsKey(name)));
        var manifest = ReadManifest(manifestPath);
        if (manifest is null)
            return Finish(new GeoSeedResult(false,
                stamp.Generation ?? 0, Array.Empty<string>(),
                seedStanding));

        var extract = new List<string>();
        foreach (var name in FileNames)
        {
            if (!valid[name])
            {
                extract.Add(name);
                continue;
            }
            if (stamp.Generation is not long stampGeneration)
                continue; // downloaded or legacy: never overwrite
            if (stamp.Entries.Count > 0 &&
                !stamp.Entries.TryGetValue(name, out _))
                continue; // downloaded beside the seed: protected
            else
            {
                var entryGeneration = stamp.Entries.TryGetValue(
                    name, out var known)
                    ? known.Generation : stampGeneration;
                if (UpgradeGuards.JudgeGeneration(
                        entryGeneration, manifest.Generation) !=
                    UpgradeGuards.GenerationVerdict.Extract)
                    continue; // same or newer seed already stands
                // A newer bundle replaces seed files only. A
                // standing hash that left its stamp entry behind
                // is a downloaded copy and keeps its road.
                if (stamp.Entries.TryGetValue(name, out var stamped) &&
                    stamped.Hash.Length > 0 &&
                    Sha256Hex(Path.Combine(stateDir, name)) !=
                        stamped.Hash)
                    continue;
                extract.Add(name);
            }
        }
        if (extract.Count == 0)
            return Finish(new GeoSeedResult(false,
                manifest.Generation, Array.Empty<string>(),
                seedStanding));

        var tag = "seed-" + Interlocked.Increment(ref _seq);
        var staged = new Dictionary<string, string>();
        foreach (var name in extract)
        {
            var dest = Path.Combine(
                stateDir, $"{name}.{tag}.download");
            try
            {
                File.Copy(Path.Combine(seedDir, name), dest);
            }
            catch
            {
                TryDelete(dest);
                Cleanup(staged);
                return Finish(new GeoSeedResult(false,
                    manifest.Generation, Array.Empty<string>(),
                    seedStanding));
            }
            if (Sha256Hex(dest) != manifest.Hashes[name] ||
                !IsValid(dest))
            {
                TryDelete(dest);
                Cleanup(staged);
                return Finish(new GeoSeedResult(false,
                    manifest.Generation, Array.Empty<string>(),
                    seedStanding));
            }
            staged[name] = dest;
        }
        RecoverLocked(stateDir);
        if (!ApplySetLocked(stateDir, staged))
        {
            Cleanup(staged);
            return Finish(new GeoSeedResult(false,
                manifest.Generation, Array.Empty<string>(),
                seedStanding));
        }

        // Stamp the extracted generation with per-file hashes:
        // the hash is what later tells a seed file from a
        // downloaded copy standing in its place. A simple
        // generation-only stamp from an older shape gains
        // entries for its kept files here, so they stay seed
        // files instead of turning protected by omission.
        var entries = new Dictionary<string, (long, string)>(
            stamp.Entries);
        if (stamp.Generation is long oldGeneration &&
            stamp.Entries.Count == 0)
            foreach (var name in FileNames)
                if (valid[name] && !extract.Contains(name))
                    entries[name] = (oldGeneration,
                        Sha256Hex(Path.Combine(stateDir, name)));
        foreach (var name in extract)
            entries[name] =
                (manifest.Generation, manifest.Hashes[name]);
        WriteStamp(stampPath,
            Math.Max(stamp.Generation ?? 0, manifest.Generation),
            entries);
        return Finish(new GeoSeedResult(true,
            manifest.Generation, extract, true));
    }

    private static string SeedCheckKey(
        string stateDir, string manifestPath, string stampPath)
    {
        static string Stamp(string path)
        {
            var info = new FileInfo(path);
            return info.Exists
                ? info.Length + ":" + info.LastWriteTimeUtc.Ticks
                : "-";
        }
        return stateDir + "|" + Stamp(manifestPath) + "|" +
               Stamp(stampPath) + "|" + string.Join("|",
                   FileNames.Select(name =>
                       Stamp(Path.Combine(stateDir, name))));
    }

    // Manifest shape: a generation plus a sha256 per file,
    // written by packaging as
    // {"generation":N,"files":{"geosite.dat":{"sha256":"..."}}}.
    // The reader also accepts a bare hash string per file, a
    // files array of name/sha256 objects, and a top-level
    // sha256 map, so packaging spelling cannot strand the
    // runtime; a manifest missing any file hash refuses whole.
    // Packaging stamps the pinned XRAY_VERSION, v26.12.20
    // shape; fold its numeric parts into one comparable
    // generation so a newer core pin replaces an older seed
    // and an older bundle never downgrades a newer stamp.
    private static bool TryParseGeneration(
        string? text, out long generation)
    {
        generation = 0;
        if (string.IsNullOrWhiteSpace(text)) return false;
        if (long.TryParse(text, out generation))
            return generation > 0;
        var parts = text.Trim().TrimStart('v', 'V')
            .Split('.', '-', '_', '+');
        if (parts.Length == 0 || parts.Length > 4) return false;
        foreach (var part in parts)
        {
            if (!long.TryParse(part, out var number) ||
                number < 0 || number > 9999) return false;
            generation = generation * 10000 + number;
        }
        return generation > 0;
    }

    private static SeedManifest? ReadManifest(string path)
    {
        try
        {
            var info = new FileInfo(path);
            if (!info.Exists || info.Length == 0 ||
                info.Length > 64 * 1024) return null;
            using var document = JsonDocument.Parse(
                File.ReadAllText(path));
            var root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return null;
            long generation = 0;
            foreach (var key in new[] { "generation", "gen", "version" })
                if (root.TryGetProperty(key, out var value) &&
                    ((value.ValueKind == JsonValueKind.Number &&
                      value.TryGetInt64(out generation)) ||
                     (value.ValueKind == JsonValueKind.String &&
                      TryParseGeneration(
                          value.GetString(), out generation))))
                    break;
            if (generation <= 0) return null;
            var hashes = new Dictionary<string, string>();
            void Take(string name, JsonElement value)
            {
                if (!FileNames.Contains(name) ||
                    hashes.ContainsKey(name)) return;
                var hash = value.ValueKind == JsonValueKind.String
                    ? value.GetString()
                    : value.ValueKind == JsonValueKind.Object &&
                      value.TryGetProperty("sha256", out var inner)
                        ? inner.GetString()
                        : value.ValueKind == JsonValueKind.Object &&
                          value.TryGetProperty("hash", out var other)
                            ? other.GetString() : null;
                hash = (hash ?? "").Trim().ToLowerInvariant();
                if (hash.Length == 64 &&
                    hash.All(c => c is >= '0' and <= '9' or
                        >= 'a' and <= 'f'))
                    hashes[name] = hash;
            }
            void TakeContainer(JsonElement container)
            {
                if (container.ValueKind == JsonValueKind.Object)
                    foreach (var property in container.EnumerateObject())
                        Take(property.Name, property.Value);
                else if (container.ValueKind == JsonValueKind.Array)
                    foreach (var item in container.EnumerateArray())
                        if (item.ValueKind == JsonValueKind.Object &&
                            (item.TryGetProperty("name", out var named) ||
                             item.TryGetProperty("file", out named)) &&
                            named.GetString() is string name)
                            Take(name, item);
            }
            foreach (var key in new[] { "files", "sha256", "hashes" })
                if (root.TryGetProperty(key, out var container))
                    TakeContainer(container);
            TakeContainer(root);
            return hashes.Count == FileNames.Length
                ? new SeedManifest(generation, hashes) : null;
        }
        catch { return null; }
    }

    private sealed record SeedStamp(
        long? Generation,
        Dictionary<string, (long Generation, string Hash)> Entries);

    // Stamp shape: the generation on the first line, then one
    // name, generation and sha256 line per seed file. A stamp
    // with only the generation line is the simple shape and
    // names the whole standing set as seed.
    private static SeedStamp ReadStamp(string path)
    {
        var entries =
            new Dictionary<string, (long, string)>();
        try
        {
            if (!File.Exists(path))
                return new SeedStamp(null, entries);
            long? generation = null;
            foreach (var line in File.ReadAllLines(path))
            {
                var parts = line.Split('\t');
                if (generation is null &&
                    long.TryParse(parts[0].Trim(), out var first) &&
                    first > 0)
                {
                    generation = first;
                    continue;
                }
                if (parts.Length == 3 &&
                    FileNames.Contains(parts[0]) &&
                    long.TryParse(parts[1], out var entryGeneration) &&
                    entryGeneration > 0)
                {
                    var hash = parts[2].Trim().ToLowerInvariant();
                    entries[parts[0]] = (entryGeneration,
                        hash.Length == 64 ? hash : "");
                }
            }
            return new SeedStamp(generation, entries);
        }
        catch { return new SeedStamp(null, entries); }
    }

    private static void WriteStamp(
        string path, long generation,
        Dictionary<string, (long Generation, string Hash)> entries)
    {
        try
        {
            var temp = path + ".tmp";
            var lines = new List<string> { generation.ToString() };
            lines.AddRange(entries
                .OrderBy(pair => pair.Key, StringComparer.Ordinal)
                .Select(pair => pair.Key + "\t" +
                    pair.Value.Generation + "\t" + pair.Value.Hash));
            File.WriteAllText(temp, string.Join("\n", lines) + "\n");
            using (var stream = new FileStream(temp, FileMode.Open,
                       FileAccess.ReadWrite, FileShare.None))
                stream.Flush(flushToDisk: true);
            File.Move(temp, path, overwrite: true);
        }
        catch
        {
            // Applied seed without its stamp reads as a valid
            // downloaded set next launch and is kept; the
            // bundled-seed marker still fetches the full set.
            TryDelete(path + ".tmp");
        }
    }

    private static string Sha256Hex(string path)
    {
        try
        {
            using var stream = File.OpenRead(path);
            return Convert.ToHexString(
                SHA256.HashData(stream)).ToLowerInvariant();
        }
        catch { return ""; }
    }

    private static (string Name, string Url)[] Downloads(string source) =>
        new[]
        {
            (FileNames[0],
                $"https://github.com/{source}/releases/latest/download/{FileNames[0]}"),
            (FileNames[1],
                $"https://github.com/{source}/releases/latest/download/{FileNames[1]}"),
            (FileNames[2], SmallUrl),
        };

    // Single-flight per dir and source: a second update call
    // for the same source while one stands joins that run
    // instead of staging a rival set over the same journal.
    // A call for a different source never joins: it would
    // record its source over files the standing run fetched
    // from another. It waits the standing run out, then runs
    // its own fresh download. The standing run's cancellation
    // token governs a joined run; a finished run never blocks
    // the next.
    public static async Task<bool> UpdateAsync(
        string dir, string source, int? socksPort,
        Func<bool> engineOff, CancellationToken ct = default)
    {
        while (true)
        {
            Task<bool> run;
            bool mine;
            lock (Gate)
            {
                if (_updateInFlight is { } flight &&
                    !flight.Run.IsCompleted)
                {
                    run = flight.Run;
                    mine = flight.Dir == dir &&
                           flight.Source == source;
                }
                else
                {
                    run = UpdateCoreAsync(
                        dir, source, socksPort, engineOff, ct);
                    _updateInFlight = (dir, source, run);
                    mine = true;
                }
            }
            if (mine) return await run.ConfigureAwait(false);
            try
            {
                await run.ConfigureAwait(false);
            }
            catch { /* the rival run's verdict is its own */ }
            ct.ThrowIfCancellationRequested();
        }
    }

    private static async Task<bool> UpdateCoreAsync(
        string dir, string source, int? socksPort,
        Func<bool> engineOff, CancellationToken ct)
    {
        Directory.CreateDirectory(dir);
        lock (Gate) RecoverLocked(dir);
        var tag = "update-" + Interlocked.Increment(ref _seq);
        var staged = new Dictionary<string, string>();
        var usedDirect = false;
        foreach (var (name, url) in Downloads(source))
        {
            if (ct.IsCancellationRequested)
            {
                Cleanup(staged);
                return false;
            }
            var dest = Path.Combine(dir, $"{name}.{tag}.download");
            var ok = false;
            if (socksPort is int port)
                ok = await DownloadAsync(url, dest, port, ct)
                    .ConfigureAwait(false) && IsValid(dest);
            if (!ok)
            {
                TryDelete(dest);
                if (!engineOff())
                {
                    Cleanup(staged);
                    return false;
                }
                usedDirect = true;
                ok = await DownloadAsync(url, dest, null, ct)
                    .ConfigureAwait(false) && IsValid(dest);
            }
            if (!ok)
            {
                TryDelete(dest);
                Cleanup(staged);
                return false;
            }
            staged[name] = dest;
        }
        if (ct.IsCancellationRequested ||
            (usedDirect && !engineOff()))
        {
            Cleanup(staged);
            return false;
        }
        bool applied;
        lock (Gate)
        {
            RecoverLocked(dir);
            applied = ApplySetLocked(dir, staged);
            if (applied)
            {
                LastAppliedSource = source;
                LastAppliedAtUtc = DateTimeOffset.UtcNow;
            }
        }
        if (!applied) Cleanup(staged);
        return applied;
    }

    // Ready names the required files standing valid;
    // AppliedNames names exactly the files this run downloaded
    // fresh and applied, the only files that may earn the
    // source record. Standing valid files from another source
    // are refetched, never reattributed.
    public sealed record GeoEnsureResult(
        bool Ready, IReadOnlyList<string> AppliedNames);

    public static async Task<GeoEnsureResult> EnsureAsync(
        string dir, string source, int socksPort,
        IReadOnlyList<string> required,
        IReadOnlyDictionary<string, string> appliedSources,
        CancellationToken ct = default)
    {
        Directory.CreateDirectory(dir);
        lock (Gate) RecoverLocked(dir);
        var valid = required
            .Where(name => IsValid(Path.Combine(dir, name)))
            .ToHashSet();
        var fetch = FilesToFetch(
            required, valid, appliedSources, source);
        if (fetch.Count == 0)
            return new GeoEnsureResult(
                AllValid(dir, required), Array.Empty<string>());
        var downloads = Downloads(source)
            .Where(item => fetch.Contains(item.Name)).ToList();
        var tag = "ensure-" + Interlocked.Increment(ref _seq);
        var staged = new Dictionary<string, string>();
        foreach (var (name, url) in downloads)
        {
            var dest = Path.Combine(dir, $"{name}.{tag}.download");
            if (!await DownloadAsync(url, dest, socksPort, ct)
                    .ConfigureAwait(false) || !IsValid(dest))
            {
                TryDelete(dest);
                Cleanup(staged);
                // Standing required files may still serve; the
                // source record earns nothing from this run.
                return new GeoEnsureResult(
                    AllValid(dir, required), Array.Empty<string>());
            }
            staged[name] = dest;
        }
        bool applied;
        lock (Gate)
        {
            RecoverLocked(dir);
            // Apply the fresh set even when standing copies are
            // valid: validity is not provenance, and skipping
            // the apply is how a source change used to record
            // itself over another source's files.
            applied = ApplySetLocked(dir, staged);
            if (applied)
            {
                LastAppliedAtUtc = DateTimeOffset.UtcNow;
                if (staged.ContainsKey(FileNames[0]) &&
                    staged.ContainsKey(FileNames[1]))
                    LastAppliedSource = source;
            }
        }
        if (!applied)
        {
            Cleanup(staged);
            return new GeoEnsureResult(
                AllValid(dir, required), Array.Empty<string>());
        }
        return new GeoEnsureResult(
            AllValid(dir, required),
            staged.Keys.ToList());
    }

    private static async Task<bool> DownloadAsync(
        string url, string dest, int? socksPort, CancellationToken ct)
    {
        try
        {
            using var deadline = CancellationTokenSource
                .CreateLinkedTokenSource(ct);
            deadline.CancelAfter(TimeSpan.FromMinutes(2));
            // Direct rides the pooled handler; the SOCKS road
            // stays per-call so a pooled connection can never
            // outlive the exit it was opened through.
            using var socksClient = socksPort is int port
                ? new HttpClient(new HttpClientHandler
                {
                    Proxy = new WebProxy(
                        $"socks5://127.0.0.1:{port}"),
                    UseProxy = true,
                }) { Timeout = Timeout.InfiniteTimeSpan }
                : null;
            var client = socksClient ?? PooledHttp.DirectRedirect;
            using var request = new HttpRequestMessage(HttpMethod.Get, url);
            request.Headers.UserAgent.ParseAdd("WayOut-Windows");
            using var response = await client.SendAsync(request,
                HttpCompletionOption.ResponseHeadersRead, deadline.Token)
                .ConfigureAwait(false);
            if (!response.IsSuccessStatusCode ||
                response.RequestMessage?.RequestUri?.Scheme != "https")
                return false;
            if (response.Content.Headers.ContentLength > MaxBytes)
                return false;
            await using var input = await response.Content
                .ReadAsStreamAsync(deadline.Token).ConfigureAwait(false);
            await using var output = new FileStream(dest, FileMode.Create,
                FileAccess.Write, FileShare.None, 64 * 1024,
                FileOptions.Asynchronous | FileOptions.WriteThrough);
            var buffer = new byte[64 * 1024];
            long total = 0;
            int read;
            while ((read = await input.ReadAsync(buffer, deadline.Token)
                       .ConfigureAwait(false)) > 0)
            {
                total += read;
                if (total > MaxBytes) return false;
                await output.WriteAsync(buffer.AsMemory(0, read),
                    deadline.Token).ConfigureAwait(false);
            }
            await output.FlushAsync(deadline.Token).ConfigureAwait(false);
            output.Flush(flushToDisk: true);
            var declared = response.Content.Headers.ContentLength;
            return total > 0 && (declared is null || total == declared);
        }
        catch { return false; }
    }

    private static void RecoverLocked(string dir)
    {
        try
        {
            var journal = Path.Combine(dir, Journal);
            if (!File.Exists(journal))
            {
                foreach (var name in FileNames)
                {
                    var backup = Path.Combine(dir, name + ".bak");
                    if (File.Exists(backup))
                    {
                        var live = Path.Combine(dir, name);
                        if (!IsValid(live) && IsValid(backup))
                        {
                            TryDelete(live);
                            File.Move(backup, live);
                        }
                        else TryDelete(backup);
                    }
                    TryDelete(Path.Combine(dir, name + ".download"));
                }
                return;
            }
            var entries = File.ReadAllLines(journal)
                .Select(line => line.Split('\t'))
                .Where(parts => parts.Length == 2 &&
                    FileNames.Contains(parts[0]) &&
                    parts[1].StartsWith(parts[0] + ".", StringComparison.Ordinal) &&
                    parts[1].EndsWith(".download", StringComparison.Ordinal) &&
                    !parts[1].Contains('/') && !parts[1].Contains('\\'))
                .Select(parts => (Name: parts[0], Staged: parts[1]))
                .ToList();
            if (entries.Count == 0)
            {
                TryDelete(journal);
                return;
            }
            var canComplete = entries.All(entry =>
            {
                var staged = Path.Combine(dir, entry.Staged);
                return File.Exists(staged) && IsValid(staged) ||
                       !File.Exists(staged) &&
                       IsValid(Path.Combine(dir, entry.Name));
            });
            foreach (var entry in entries)
            {
                var live = Path.Combine(dir, entry.Name);
                var backup = live + ".bak";
                var staged = Path.Combine(dir, entry.Staged);
                if (canComplete)
                {
                    if (File.Exists(staged))
                    {
                        if (File.Exists(live) && !File.Exists(backup))
                            File.Move(live, backup);
                        TryDelete(live);
                        File.Move(staged, live);
                    }
                    TryDelete(backup);
                }
                else
                {
                    TryDelete(staged);
                    if (File.Exists(backup))
                    {
                        TryDelete(live);
                        File.Move(backup, live);
                    }
                    else if (!IsValid(live)) TryDelete(live);
                }
            }
            TryDelete(journal);
        }
        catch { /* next geo touch retries recovery */ }
    }

    private static bool ApplySetLocked(
        string dir, Dictionary<string, string> staged)
    {
        if (staged.Count == 0) return true;
        foreach (var path in staged.Values)
            if (!IsValid(path)) return false;
        var journal = Path.Combine(dir, Journal);
        var journalTemp = journal + ".tmp";
        try
        {
            File.WriteAllText(journalTemp, string.Join("\n",
                staged.Select(pair =>
                    pair.Key + "\t" + Path.GetFileName(pair.Value))) + "\n");
            using (var stream = new FileStream(journalTemp, FileMode.Open,
                       FileAccess.ReadWrite, FileShare.None))
                stream.Flush(flushToDisk: true);
            File.Move(journalTemp, journal, overwrite: true);
        }
        catch
        {
            TryDelete(journalTemp);
            return false;
        }
        var backedUp = new List<string>();
        var applied = new List<string>();
        void Rollback()
        {
            foreach (var name in applied)
                TryDelete(Path.Combine(dir, name));
            foreach (var name in backedUp)
            {
                var backup = Path.Combine(dir, name + ".bak");
                if (File.Exists(backup))
                {
                    TryDelete(Path.Combine(dir, name));
                    try { File.Move(backup, Path.Combine(dir, name)); }
                    catch { /* recovery road owns the rest */ }
                }
            }
            TryDelete(journal);
        }
        try
        {
            foreach (var name in staged.Keys)
            {
                var live = Path.Combine(dir, name);
                var backup = live + ".bak";
                TryDelete(backup);
                if (File.Exists(live))
                {
                    File.Move(live, backup);
                    backedUp.Add(name);
                }
            }
            foreach (var (name, path) in staged)
            {
                File.Move(path, Path.Combine(dir, name));
                applied.Add(name);
            }
            foreach (var name in backedUp)
                TryDelete(Path.Combine(dir, name + ".bak"));
            TryDelete(journal);
            return true;
        }
        catch
        {
            Rollback();
            return false;
        }
    }

    private static void Cleanup(Dictionary<string, string> staged)
    {
        foreach (var path in staged.Values) TryDelete(path);
    }

    private static void TryDelete(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); }
        catch { /* staged cleanup is best effort */ }
    }
}
