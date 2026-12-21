// SPDX-License-Identifier: AGPL-3.0-only
// WayOut original, plan section 6 (M2). The single most
// complaint-generating failure of Windows proxy clients is a dead
// system proxy left behind by a crash. Designed out first: before
// WayOut writes any proxy setting, it writes a recovery record under
// user state holding the full prior snapshot and exactly what it is
// about to apply. The record is deleted only after a verified exact
// restore. A record found at launch therefore always means one of:
// crash, force-kill, or power loss mid-session.
//
// M6 hardening: the record carries owner process name and start
// time next to the PID, because a bare PID is reused and a reused
// PID must not read as a live owner (or a dead one). A record that
// parses but fails the whitelist validation below is corrupt,
// never trusted: restore writes what the record says into the
// user's proxy, so the record is untrusted input. Classification
// compares every connection, not just the LAN server string.

using System.Text.Json;

namespace WayOut.Windows;

/// <summary>What WayOut applied, and what was there before it.
/// Owner name and start time default empty for records written
/// before they existed; validation accepts that shape, liveness
/// then falls back to name matching against this process.</summary>
public sealed record RecoveryRecord(
    int Schema,
    DateTimeOffset WrittenAt,
    int OwnerPid,
    string AppliedProxyServer,
    int AppliedPort,
    ProxySnapshot PriorProxy,
    EnvironmentSnapshot? PriorEnvironment,
    string OwnerProcessName = "",
    DateTimeOffset? OwnerStartTimeUtc = null,
    string AppliedBypass = "<local>;localhost;127.0.0.1")
{
    public const int CurrentSchema = 1;
}

public static class RecoveryRecordStore
{
    public const string FileName = "proxy-recovery.json";
    private const long MaxRecordBytes = 1024 * 1024;

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
        MaxDepth = 16,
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
        if (!RecoveryRecordValidation.IsValid(record, out var refusal))
        {
            throw new InvalidOperationException(
                $"refusing to write invalid recovery record: {refusal}");
        }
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
    /// parse, is oversized, or fails whitelist validation is
    /// returned as corrupt, never treated as absent: guessing here
    /// could strand or clobber a user proxy.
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
            if (new FileInfo(path).Length > MaxRecordBytes)
            {
                return (null, true);
            }
            var record = JsonSerializer.Deserialize<RecoveryRecord>(
                File.ReadAllText(path), JsonOptions);
            return record is not null &&
                   RecoveryRecordValidation.IsValid(record, out _)
                ? (record, false)
                : (null, true);
        }
        catch (Exception ex) when (ex is JsonException or IOException
            or UnauthorizedAccessException)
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

/// <summary>Whitelist validation for a recovery record, pure.
/// Restore writes record contents into WinINET, the registry and
/// the user environment, so every field is bounded and named
/// against the exact sets the snapshot road can produce.</summary>
public static class RecoveryRecordValidation
{
    private static readonly string[] RegistryNames =
        ["ProxyEnable", "ProxyServer", "ProxyOverride", "AutoConfigURL",
         "AutoDetect"];
    private static readonly string[] EnvironmentNames =
        ["http_proxy", "https_proxy", "all_proxy", "no_proxy"];
    // RegistryValueKind: String 1, ExpandString 2, Binary 3,
    // DWord 4, MultiString 7, QWord 11. Absent records kind 0.
    private static readonly int[] RegistryKinds = [1, 2, 3, 4, 7, 11];

    public static bool IsValid(RecoveryRecord? record, out string refusal)
    {
        refusal = "";
        if (record is null || record.Schema != RecoveryRecord.CurrentSchema)
        {
            refusal = "schema";
            return false;
        }
        if (record.OwnerPid <= 0 || record.AppliedPort is < 1 or > 65535)
        {
            refusal = "owner or port";
            return false;
        }
        // The applied server is always our loopback at the applied
        // port; anything else is not a record we wrote.
        if (!string.Equals(record.AppliedProxyServer,
                $"127.0.0.1:{record.AppliedPort}", StringComparison.Ordinal))
        {
            refusal = "applied server";
            return false;
        }
        if (!CleanText(record.AppliedBypass, 512) ||
            !CleanText(record.OwnerProcessName, 128))
        {
            refusal = "bypass or owner name";
            return false;
        }
        var now = DateTimeOffset.UtcNow;
        if (record.WrittenAt > now.AddDays(1) ||
            record.WrittenAt < now.AddYears(-2))
        {
            refusal = "written-at";
            return false;
        }
        if (record.OwnerStartTimeUtc is { } start &&
            (start > now.AddDays(1) || start < now.AddYears(-2)))
        {
            refusal = "owner start";
            return false;
        }
        var prior = record.PriorProxy;
        if (prior?.Connections is null || prior.RegistryValues is null ||
            prior.Connections.Count is < 1 or > 64)
        {
            refusal = "prior snapshot shape";
            return false;
        }
        var names = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var lanCount = 0;
        foreach (var connection in prior.Connections)
        {
            if (connection is null ||
                !names.Add(connection.ConnectionName ?? ""))
            {
                refusal = "connection names";
                return false;
            }
            if (connection.ConnectionName is null)
            {
                lanCount++;
            }
            else if (!CleanText(connection.ConnectionName, 256) ||
                     connection.ConnectionName.Length == 0)
            {
                refusal = "connection name";
                return false;
            }
            // Only the four PER_CONN flag bits exist.
            if (connection.Flags < 0 || connection.Flags > 0xF ||
                !CleanText(connection.ProxyServer, 2048) ||
                !CleanText(connection.ProxyBypass, 2048) ||
                !CleanText(connection.AutoConfigUrl, 2048))
            {
                refusal = "connection values";
                return false;
            }
        }
        if (lanCount != 1)
        {
            refusal = "exactly one LAN connection";
            return false;
        }
        if (!ValidValues(prior.RegistryValues, RegistryNames,
                requireAll: true, registry: true))
        {
            refusal = "registry values";
            return false;
        }
        if (record.PriorEnvironment is not null &&
            !ValidValues(record.PriorEnvironment.Variables,
                EnvironmentNames, requireAll: true, registry: false))
        {
            refusal = "environment values";
            return false;
        }
        return true;
    }

    private static bool ValidValues(
        IReadOnlyList<RegistryValueState>? values, string[] whitelist,
        bool requireAll, bool registry)
    {
        if (values is null || values.Count > whitelist.Length ||
            (requireAll && values.Count != whitelist.Length))
        {
            return false;
        }
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var value in values)
        {
            if (value is null ||
                !whitelist.Contains(value.Name, StringComparer.OrdinalIgnoreCase) ||
                !seen.Add(value.Name))
            {
                return false;
            }
            if (!value.Present)
            {
                if (value.Value is not null || value.Kind != 0)
                {
                    return false;
                }
                continue;
            }
            if (!CleanText(value.Value, 4096, allowNul: registry))
            {
                return false;
            }
            if (registry)
            {
                if (!RegistryKinds.Contains(value.Kind))
                {
                    return false;
                }
                if (value.Kind == 4 && !int.TryParse(value.Value, out _))
                {
                    return false;
                }
                if (value.Kind == 11 && !long.TryParse(value.Value, out _))
                {
                    return false;
                }
                if (value.Kind == 3 && value.Value is not null)
                {
                    try
                    {
                        _ = Convert.FromBase64String(value.Value);
                    }
                    catch (FormatException)
                    {
                        return false;
                    }
                }
            }
            else if (value.Kind != 0)
            {
                return false;
            }
        }
        return true;
    }

    private static bool CleanText(string? value, int max, bool allowNul = false) =>
        value is null ||
        (value.Length <= max &&
         value.All(c => !char.IsControl(c) || (allowNul && c == '\0')));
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

    /// <summary>Full compare over the connections we wrote:
    /// every recorded connection must still exist and read back
    /// as either exactly the applied shape or exactly the prior
    /// shape. All-applied is the crash-after-apply shape,
    /// all-prior is crash-before-apply or after-restore, a mix is
    /// crash mid-apply or mid-restore; all three are ours to put
    /// back. A recorded connection matching neither shape, or
    /// gone entirely, is a user or another client ruling since,
    /// and is never clobbered. A connection added since the
    /// snapshot is not ours to judge (risk 16): it neither blocks
    /// recovery nor gets restored, unless it stands in exactly
    /// our applied shape, in which case the restore road clears
    /// it with the rest.</summary>
    public static Verdict ClassifyFull(
        bool recordExists,
        bool corrupt,
        bool ownerAlive,
        IReadOnlyList<ConnectionProxyState>? current,
        RecoveryRecord? record)
    {
        if (!recordExists)
        {
            return Verdict.None;
        }
        if (corrupt || record is null)
        {
            return Verdict.Corrupt;
        }
        if (ownerAlive)
        {
            return Verdict.OwnerAlive;
        }
        if (current is null)
        {
            // Current state unreadable: touch nothing.
            return Verdict.UserChangedSince;
        }
        var prior = record.PriorProxy.Connections;
        var applied = ProxySnapshotEquality.ExpectedApplied(
            prior, record.AppliedProxyServer, record.AppliedBypass);
        foreach (var priorConnection in prior)
        {
            var connection = current.FirstOrDefault(c => string.Equals(
                c.ConnectionName, priorConnection.ConnectionName,
                StringComparison.OrdinalIgnoreCase));
            var appliedMatch = applied.First(c => string.Equals(
                c.ConnectionName, priorConnection.ConnectionName,
                StringComparison.OrdinalIgnoreCase));
            if (connection is null)
            {
                // A recorded connection gone entirely (RAS entry
                // deleted or renamed) is a ruling since; the
                // Settings road still restores what remains.
                return Verdict.UserChangedSince;
            }
            var single = new[] { connection };
            if (!ProxySnapshotEquality.ConnectionsEqual(
                    single, [priorConnection]) &&
                !ProxySnapshotEquality.ConnectionsEqual(
                    single, [appliedMatch]))
            {
                return Verdict.UserChangedSince;
            }
        }
        return Verdict.StaleOursRestore;
    }
}
