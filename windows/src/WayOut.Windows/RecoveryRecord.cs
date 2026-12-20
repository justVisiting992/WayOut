// WayOut original, plan section 6 (M2). The single most
// complaint-generating failure of Windows proxy clients is a dead
// system proxy left behind by a crash. Designed out first: before
// WayOut writes any proxy setting, it writes a recovery record under
// user state holding the full prior snapshot and exactly what it is
// about to apply. The record is deleted only after a verified exact
// restore. A record found at launch therefore always means one of:
// crash, force-kill, or power loss mid-session.

using System.Text.Json;

namespace WayOut.Windows;

/// <summary>What WayOut applied, and what was there before it.</summary>
public sealed record RecoveryRecord(
    int Schema,
    DateTimeOffset WrittenAt,
    int OwnerPid,
    string AppliedProxyServer,
    int AppliedPort,
    ProxySnapshot PriorProxy,
    EnvironmentSnapshot? PriorEnvironment)
{
    public const int CurrentSchema = 1;
}

public static class RecoveryRecordStore
{
    public const string FileName = "proxy-recovery.json";

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
    };

    public static string PathFor(string stateDir) => Path.Combine(stateDir, FileName);

    /// <summary>
    /// Atomic write: temp file in the same folder, flushed to disk,
    /// then moved over the record. A power loss mid-write leaves
    /// either the old record or the new one, never a torn half that
    /// restore would have to guess at.
    /// </summary>
    public static void Write(string stateDir, RecoveryRecord record)
    {
        Directory.CreateDirectory(stateDir);
        var path = PathFor(stateDir);
        var temp = path + ".tmp";
        var json = JsonSerializer.Serialize(record, JsonOptions);
        using (var stream = new FileStream(
                   temp, FileMode.Create, FileAccess.Write, FileShare.None))
        {
            using var writer = new StreamWriter(stream);
            writer.Write(json);
            writer.Flush();
            stream.Flush(flushToDisk: true);
        }
        File.Move(temp, path, overwrite: true);
    }

    /// <summary>
    /// Null when no record exists. A record that exists but does not
    /// parse is returned as corrupt, never treated as absent: guessing
    /// here could strand or clobber a user proxy.
    /// </summary>
    public static (RecoveryRecord? Record, bool Corrupt) Read(string stateDir)
    {
        var path = PathFor(stateDir);
        if (!File.Exists(path))
        {
            return (null, false);
        }
        try
        {
            var record = JsonSerializer.Deserialize<RecoveryRecord>(
                File.ReadAllText(path), JsonOptions);
            return record is { Schema: RecoveryRecord.CurrentSchema }
                ? (record, false)
                : (null, true);
        }
        catch (Exception ex) when (ex is JsonException or IOException)
        {
            return (null, true);
        }
    }

    public static void Delete(string stateDir)
    {
        var path = PathFor(stateDir);
        if (File.Exists(path))
        {
            File.Delete(path);
        }
    }
}

/// <summary>
/// Launch-time verdict over a found recovery record. Pure decision
/// table, no Windows API, mirrored in tests: the same shape as the
/// Android ghost and cluster guards, every leg named.
/// </summary>
public static class RecoveryDecision
{
    public enum Verdict
    {
        /// <summary>No record: clean previous exit, nothing to do.</summary>
        None,

        /// <summary>
        /// Record exists, current proxy is still exactly what WayOut
        /// applied, owner process is gone: stale WayOut proxy, restore
        /// the prior snapshot before anything else.
        /// </summary>
        StaleOursRestore,

        /// <summary>
        /// Record exists but the current proxy differs from what
        /// WayOut applied: the user or another client changed it
        /// since. Never clobber; offer restore, keep the record until
        /// the user rules.
        /// </summary>
        UserChangedSince,

        /// <summary>
        /// Record exists and the owner process is still alive: a
        /// second instance or a live session. Touch nothing.
        /// </summary>
        OwnerAlive,

        /// <summary>Record unreadable: narrate, keep it, never guess.</summary>
        Corrupt,
    }

    public static Verdict Classify(
        bool recordExists,
        bool corrupt,
        bool ownerAlive,
        string? currentProxyServer,
        string? appliedProxyServer)
    {
        if (!recordExists)
        {
            return Verdict.None;
        }
        if (corrupt)
        {
            return Verdict.Corrupt;
        }
        if (ownerAlive)
        {
            return Verdict.OwnerAlive;
        }
        return string.Equals(
                   currentProxyServer, appliedProxyServer, StringComparison.OrdinalIgnoreCase)
            ? Verdict.StaleOursRestore
            : Verdict.UserChangedSince;
    }
}
