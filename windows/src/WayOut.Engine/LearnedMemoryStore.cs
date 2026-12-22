// SPDX-License-Identifier: AGPL-3.0-only
// Learned entry memory store, ported from Android
// AetherSupervisor's per-network learning (aether-networks.json,
// same file shape): carrier-separated h2/h3 winners, fingerprint,
// SNI, up to four proven peers newest first, last RX-proven carrier,
// and bounded decaying ghost records per carrier. The top level of
// one network entry remains the h2 winner exactly as Android writes
// it; the h3 winner lives in its own "h3" object with its own proven
// peers, because a TCP-proven gateway is never pinned into a UDP
// spawn. Failure never deletes memory: a ghost records demotion
// evidence beside the winner, an RX-proven save clears only the
// matching ghost record, and pruning happens only past 32 remembered
// networks, oldest first. A corrupt or oversized store is backed up
// to aether-networks.json.corrupt and reset, never read whole and
// never allowed to fail every future save. Writes are temp file plus
// rename, so a kill mid-save cannot tear the store.
//
// The commit gate is not here: LearnedMemory.PendingWinnerGate in
// Core decides when 4096 received bytes have proved a greeted
// winner, and only then may the caller SaveWinner. Greeting alone
// learns nothing. The network key is a hash; the raw network name
// never enters the store or the log.
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using WayOut.Core;

namespace WayOut.Engine;

public sealed record LearnedWinner(
    string Fingerprint,
    string? Sni,
    IReadOnlyList<string> Peers,
    long LearnedAtMs);

public sealed record LearnedNetwork(
    LearnedWinner? H2,
    LearnedWinner? H3,
    string? LastCarrier,
    IReadOnlyList<GhostEntryGuard.MemoryEvidence> GhostsH2,
    IReadOnlyList<GhostEntryGuard.MemoryEvidence> GhostsH3)
{
    public LearnedWinner? WinnerFor(string carrierType) =>
        carrierType == "h2" ? H2 : H3;

    public IReadOnlyList<GhostEntryGuard.MemoryEvidence> GhostsFor(
        string carrierType) =>
        carrierType == "h2" ? GhostsH2 : GhostsH3;
}

public sealed class LearnedMemoryStore
{
    private const long MaxStoreBytes = 256 * 1024;
    private readonly string _path;
    private readonly DecisiveLog? _log;
    private readonly object _gate = new();

    public LearnedMemoryStore(string path, DecisiveLog? log = null)
    {
        _path = path;
        _log = log;
    }

    /// <summary>Android hashedNetworkName: SHA-256 prefix, equality without the name.</summary>
    public static string HashNetworkName(string name) =>
        Convert.ToHexString(
            SHA256.HashData(Encoding.UTF8.GetBytes(name)))[..16]
            .ToLowerInvariant();

    /// <summary>The learned network for key, or null when it has none yet.</summary>
    public LearnedNetwork? Load(string key)
    {
        lock (_gate)
        {
            var root = ReadRoot(resetCorrupt: true);
            if (root?[key] is not JsonObject entry) return null;
            var h2 = ParseWinner(entry);
            var h3 = ParseWinner(entry["h3"] as JsonObject);
            var ghostsH2 = ParseGhostRecords(entry);
            var ghostsH3 = ParseGhostRecords(entry["h3"] as JsonObject);
            // A ghost-only entry reads back whole: a network whose
            // first evidence is a ghost has no winner yet, and
            // dropping the entry would forget the demotion.
            if (h2 is null && h3 is null &&
                ghostsH2.Count == 0 && ghostsH3.Count == 0)
                return null;
            var carrier = Str(entry["carrier"]);
            return new LearnedNetwork(
                h2, h3,
                carrier is "h2" or "h3-stun" ? carrier : null,
                ghostsH2, ghostsH3);
        }
    }

    /// <summary>
    /// Records an RX-proven winner. The newly proven gateway takes
    /// the head of this carrier's peer list, older proven peers keep
    /// their order behind it, bounded; a commit with no captured
    /// gateway preserves the standing list. Only the matching ghost
    /// record clears. The other carrier stands untouched.
    /// </summary>
    public void SaveWinner(
        string key, string carrierType, string fingerprint, string sni,
        string? gateway, long nowMs)
    {
        if (!BrainConstants.SniOrder.Contains(sni) ||
            !BrainConstants.Fingerprints.Contains(fingerprint) ||
            carrierType is not ("h2" or "h3-stun"))
            return;
        lock (_gate)
        {
            var root = ReadRoot(resetCorrupt: true) ?? new JsonObject();
            var old = root[key] as JsonObject;
            var oldCarrier = carrierType == "h2"
                ? old
                : old?["h3"] as JsonObject;
            var peers = new List<string>();
            if (AetherEndpoint.Canonical(gateway) is { } proven)
                peers.Add(proven);
            foreach (var peer in ParsePeers(oldCarrier))
                if (!peers.Contains(peer)) peers.Add(peer);
            var bounded = peers.Take(BrainConstants.MaxProvenPeers).ToList();
            var standingGhosts = GhostEntryGuard.ClearedByRx(
                ParseGhostRecords(oldCarrier), sni, fingerprint,
                AetherEndpoint.Canonical(gateway));
            var winner = new JsonObject
            {
                ["fingerprint"] = fingerprint,
                ["sni"] = sni,
                ["learnedAtMs"] = nowMs,
                ["peers"] = new JsonArray(
                    bounded.Select(p => (JsonNode)JsonValue.Create(p)).ToArray()),
            };
            if (standingGhosts.Count > 0)
                winner["ghosts"] = GhostRecordsJson(standingGhosts);
            if (bounded.Count > 0) winner["gateway"] = bounded[0];
            JsonObject entry;
            if (carrierType == "h2")
            {
                if (old?["h3"] is JsonNode h3)
                    winner["h3"] = h3.DeepClone();
                entry = winner;
            }
            else
            {
                entry = old?.DeepClone() as JsonObject ?? new JsonObject();
                entry["h3"] = winner;
            }
            entry["carrier"] = carrierType;
            entry["learnedAtMs"] = nowMs;
            root[key] = entry;
            Prune(root, keepKey: key);
            WriteRoot(root);
            _log?.Info("entry",
                $"learned network winner fingerprint={fingerprint} sni={sni} " +
                $"carrier={carrierType} gatewayLearned={bounded.Count > 0} " +
                $"provenPeers={bounded.Count}");
        }
    }

    /// <summary>
    /// Records one confirmed ghost incident as bounded decaying
    /// evidence. Never deletes the winner or the peer; one transient
    /// ghost changes nothing persistent beyond the record itself.
    /// Caller records once per incident per combination, and only on
    /// a three-leg ghost verdict: dead or unknown outside roads
    /// record nothing.
    /// </summary>
    public GhostEntryGuard.MemoryEvidence? RecordGhost(
        string key, GhostEntryGuard.Combination combo, long nowMs)
    {
        if (!BrainConstants.SniOrder.Contains(combo.Sni) ||
            !BrainConstants.Fingerprints.Contains(combo.Fingerprint) ||
            combo.Carrier is not ("h2" or "h3-stun"))
            return null;
        lock (_gate)
        {
            var root = ReadRoot(resetCorrupt: true) ?? new JsonObject();
            var entry = root[key] as JsonObject ?? new JsonObject();
            JsonObject carrierObj;
            if (combo.Carrier == "h2")
            {
                carrierObj = entry;
            }
            else
            {
                carrierObj = entry["h3"] as JsonObject ?? new JsonObject();
                entry["h3"] = carrierObj;
            }
            // A scan ghost with no revealed gateway records name-only
            // evidence; an uncanonical peer teaches the name the same
            // way, never a peer the store could not pin again.
            var peer = AetherEndpoint.Canonical(combo.Peer);
            var records = GhostEntryGuard.MemoryEvidence.RecordGhost(
                ParseGhostRecords(carrierObj),
                combo with { Peer = peer }, nowMs);
            carrierObj["ghosts"] = GhostRecordsJson(records);
            carrierObj.Remove("ghost");
            if (entry["learnedAtMs"] is null)
                entry["learnedAtMs"] = nowMs;
            root[key] = entry;
            Prune(root, keepKey: key);
            WriteRoot(root);
            var evidence = GhostEntryGuard.MemoryRecord(
                records, combo.Sni, combo.Fingerprint, peer);
            _log?.Info("entry",
                $"ghost combination recorded carrier={combo.Carrier} " +
                $"sni={combo.Sni} fingerprint={combo.Fingerprint} " +
                $"peer={(peer is null ? "name-only" : "known")} " +
                $"incidents={evidence?.Incidents} " +
                $"nameIncidents={evidence?.NameIncidents}");
            return evidence;
        }
    }

    private void Prune(JsonObject root, string keepKey)
    {
        while (root.Count > BrainConstants.MaxRememberedNetworks)
        {
            string? oldestKey = null;
            var oldestAt = long.MaxValue;
            foreach (var (candidate, node) in root)
            {
                if (candidate == keepKey) continue;
                var at = Long((node as JsonObject)?["learnedAtMs"]) ?? 0L;
                if (at < oldestAt)
                {
                    oldestAt = at;
                    oldestKey = candidate;
                }
            }
            if (oldestKey is null) break;
            root.Remove(oldestKey);
        }
    }

    private JsonObject? ReadRoot(bool resetCorrupt)
    {
        try
        {
            if (!File.Exists(_path)) return null;
            if (new FileInfo(_path).Length > MaxStoreBytes)
            {
                if (resetCorrupt) BackupAndReset("oversized");
                return null;
            }
            return JsonNode.Parse(File.ReadAllText(_path)) as JsonObject;
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException or System.Text.Json.JsonException)
        {
            if (resetCorrupt) BackupAndReset("corrupt");
            return null;
        }
    }

    private void BackupAndReset(string why)
    {
        try
        {
            // One corrupt copy, capped: an oversized store is
            // deleted without copying it whole, or the backup
            // itself becomes the disk fill.
            if (new FileInfo(_path).Length <= 2 * MaxStoreBytes)
                File.Copy(_path, _path + ".corrupt", overwrite: true);
            File.Delete(_path);
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException)
        {
            // The reset is depth; a store that cannot move still
            // reads as empty and the next save replaces it whole.
        }
        _log?.Info("entry",
            $"learned network store {why}, backed up and reset");
    }

    private void WriteRoot(JsonObject root)
    {
        try
        {
            Directory.CreateDirectory(
                Path.GetDirectoryName(Path.GetFullPath(_path))!);
            var temp = _path + "." +
                Environment.CurrentManagedThreadId + ".tmp";
            File.WriteAllText(temp, root.ToJsonString());
            File.Move(temp, _path, overwrite: true);
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException)
        {
            _log?.Info("entry",
                $"learned network save failed, previous store kept: {ex.GetType().Name}");
        }
    }

    private static LearnedWinner? ParseWinner(JsonObject? obj)
    {
        if (obj is null) return null;
        var fingerprint = Str(obj["fingerprint"]);
        if (fingerprint is null ||
            !BrainConstants.Fingerprints.Contains(fingerprint))
            return null;
        var sni = Str(obj["sni"]);
        return new LearnedWinner(
            fingerprint,
            sni is not null && BrainConstants.SniOrder.Contains(sni)
                ? sni : null,
            ParsePeers(obj),
            Long(obj["learnedAtMs"]) ?? 0L);
    }

    private static List<string> ParsePeers(JsonObject? obj)
    {
        var peers = new List<string>();
        if (obj?["peers"] is JsonArray array)
        {
            foreach (var node in array)
            {
                var peer = AetherEndpoint.Canonical(
                    Str(node));
                if (peer is not null && !peers.Contains(peer))
                    peers.Add(peer);
                if (peers.Count >= BrainConstants.MaxProvenPeers) break;
            }
        }
        // A pre-list store's single gateway migrates to the head.
        var gateway = AetherEndpoint.Canonical(
            Str(obj?["gateway"]));
        if (gateway is not null && !peers.Contains(gateway))
            peers.Insert(0, gateway);
        return peers.Take(BrainConstants.MaxProvenPeers).ToList();
    }

    private static List<GhostEntryGuard.MemoryEvidence> ParseGhostRecords(
        JsonObject? obj)
    {
        var records = new List<GhostEntryGuard.MemoryEvidence>();
        if (obj is null) return records;
        if (obj["ghosts"] is JsonArray array)
            foreach (var node in array)
                if (ParseGhost(node as JsonObject) is { } record)
                    records.Add(record);
        // Migration: the pre-list single record joins under its key.
        if (ParseGhost(obj["ghost"] as JsonObject) is { } legacy)
            records.Add(legacy);
        return GhostEntryGuard.MemoryEvidence.BoundRecords(
            records, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    }

    private static GhostEntryGuard.MemoryEvidence? ParseGhost(
        JsonObject? ghost)
    {
        if (ghost is null) return null;
        var sni = Str(ghost["sni"]);
        var fingerprint = Str(ghost["fingerprint"]);
        if (sni is null || !BrainConstants.SniOrder.Contains(sni) ||
            fingerprint is null ||
            !BrainConstants.Fingerprints.Contains(fingerprint))
            return null;
        string? peer = null;
        if (ghost["peer"] is JsonNode peerNode &&
            Str(peerNode) is { } peerText)
        {
            peer = AetherEndpoint.Canonical(peerText);
            if (peer is null) return null;
        }
        var incidents = Math.Clamp(
            Int(ghost["incidents"]) ?? 0,
            0, GhostEntryGuard.MaxMemoryIncidents);
        return new GhostEntryGuard.MemoryEvidence(
            sni, fingerprint, peer, incidents,
            Math.Clamp(
                Int(ghost["nameIncidents"]) ?? incidents,
                0, GhostEntryGuard.MaxMemoryIncidents),
            Math.Max(Long(ghost["lastGhostAtMs"]) ?? 0L, 0L));
    }

    private static JsonArray GhostRecordsJson(
        IReadOnlyList<GhostEntryGuard.MemoryEvidence> records)
    {
        var array = new JsonArray();
        foreach (var record in records)
        {
            var obj = new JsonObject
            {
                ["sni"] = record.Sni,
                ["fingerprint"] = record.Fingerprint,
                ["incidents"] = record.Incidents,
                ["nameIncidents"] = record.NameIncidents,
                ["lastGhostAtMs"] = record.LastGhostAtMs,
            };
            if (record.Peer is not null) obj["peer"] = record.Peer;
            array.Add(obj);
        }
        return array;
    }
    // Hand-edited wrong types read as absent, never throw: the
    // store is a hint, a bad field loses only itself.
    private static string? Str(JsonNode? node) =>
        node is JsonValue value && value.TryGetValue<string>(out var s)
            ? s : null;

    private static long? Long(JsonNode? node) =>
        node is JsonValue value && value.TryGetValue<long>(out var n)
            ? n : null;

    private static int? Int(JsonNode? node) =>
        node is JsonValue value && value.TryGetValue<int>(out var n)
            ? n : null;
}
