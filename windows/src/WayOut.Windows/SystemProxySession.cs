// WayOut original, plan sections 3 and 6 (M2). One session object
// owns the system proxy from apply to exact restore. Order is the
// whole design:
//
// 1. Snapshot prior WinINET and RAS state.
// 2. Write the recovery record to disk, flushed.
// 3. Only then write the WayOut proxy.
// 4. Read back and verify; a mismatch rolls back to the snapshot.
// 5. Restore writes the snapshot verbatim, verifies, and only then
//    deletes the record.
//
// A crash anywhere after step 2 leaves the record, and next launch
// restores the prior proxy exactly before anything else. A crash
// before step 2 changed nothing on the machine.

using System.Diagnostics;
using System.Runtime.Versioning;
using WayOut.Engine;

namespace WayOut.Windows;

[SupportedOSPlatform("windows")]
public sealed class SystemProxySession
{
    // PattN local-address bypass token, kept first and verbatim.
    // Loopback literals follow so tools that ignore the token still
    // bypass the proxy for local addresses.
    public const string Bypass = "<local>;localhost;127.0.0.1";

    private readonly string _stateDir;
    private readonly DecisiveLog? _log;
    private RecoveryRecord? _record;

    public SystemProxySession(string stateDir, DecisiveLog? log = null)
    {
        _stateDir = stateDir;
        _log = log;
    }

    public bool IsApplied => _record is not null;

    public sealed record Outcome(bool Ok, string Leg, string Detail);

    /// <summary>
    /// Apply the system proxy for the live mixed-inbound port. The
    /// port is always the caller's live listen port, never hardcoded
    /// (plan section 6). Refuses while a recovery record from an
    /// earlier session exists: that record is restored or ruled on
    /// first, so two snapshots can never stack.
    /// </summary>
    public Outcome Apply(int livePort)
    {
        if (_record is not null)
        {
            return new Outcome(false, "apply", "already-applied");
        }
        var (existing, corrupt) = RecoveryRecordStore.Read(_stateDir);
        if (existing is not null || corrupt)
        {
            return new Outcome(false, "apply", corrupt ? "recovery-corrupt" : "recovery-pending");
        }
        var (snapshot, snapResult) = WinInetProxy.Snapshot();
        if (snapshot is null)
        {
            _log?.Incident("system-proxy", ("leg", snapResult.Leg), ("error", snapResult.Win32Error.ToString()));
            return new Outcome(false, snapResult.Leg, $"win32={snapResult.Win32Error}");
        }
        var applied = $"{EngineConstants.Loopback}:{livePort}";
        var record = new RecoveryRecord(
            RecoveryRecord.CurrentSchema,
            DateTimeOffset.Now,
            Environment.ProcessId,
            applied,
            livePort,
            snapshot,
            PriorEnvironment: null);
        RecoveryRecordStore.Write(_stateDir, record);

        var write = WinInetProxy.Apply(applied, Bypass);
        if (!write.Ok)
        {
            return Rollback(record, write);
        }
        var (after, _) = WinInetProxy.Snapshot();
        var lan = after?.Connections.FirstOrDefault(c => c.ConnectionName is null);
        if (lan is null ||
            !string.Equals(lan.ProxyServer, applied, StringComparison.OrdinalIgnoreCase))
        {
            return Rollback(record, WinInetProxy.Result.Failure("verify", 0));
        }
        _record = record;
        _log?.Info("system-proxy", $"applied proxy={applied} connections={snapshot.Connections.Count}");
        return new Outcome(true, "apply", applied);
    }

    /// <summary>
    /// Clean disconnect road: restore the snapshot verbatim, verify
    /// the LAN entry reads back as it was, delete the record last.
    /// </summary>
    public Outcome Restore()
    {
        if (_record is null)
        {
            return new Outcome(true, "restore", "not-applied");
        }
        var outcome = RestoreRecord(_record);
        if (outcome.Ok)
        {
            _record = null;
        }
        return outcome;
    }

    /// <summary>
    /// Launch road, called before anything else touches the proxy.
    /// Classifies a found record and acts only on the stale-ours
    /// verdict; user-changed and corrupt records are reported for a
    /// one-click ruling, never clobbered or guessed at.
    /// </summary>
    public (RecoveryDecision.Verdict Verdict, Outcome? Restored) RecoverOnLaunch()
    {
        var (record, corrupt) = RecoveryRecordStore.Read(_stateDir);
        var exists = record is not null || corrupt;
        string? current = null;
        if (record is not null)
        {
            var (now, _) = WinInetProxy.Snapshot();
            current = now?.Connections
                .FirstOrDefault(c => c.ConnectionName is null)?.ProxyServer;
        }
        var verdict = RecoveryDecision.Classify(
            exists,
            corrupt,
            ownerAlive: record is not null && IsOwnerAlive(record.OwnerPid),
            currentProxyServer: current,
            appliedProxyServer: record?.AppliedProxyServer);
        _log?.Info("system-proxy", $"launch-recovery verdict={verdict}");
        if (verdict != RecoveryDecision.Verdict.StaleOursRestore || record is null)
        {
            return (verdict, null);
        }
        return (verdict, RestoreRecord(record));
    }

    /// <summary>
    /// The user's one-click ruling on a user-changed record: restore
    /// the prior snapshot anyway, on explicit order only.
    /// </summary>
    public Outcome RestoreOnUserRuling()
    {
        var (record, corrupt) = RecoveryRecordStore.Read(_stateDir);
        if (record is null)
        {
            return new Outcome(false, "restore-ruling", corrupt ? "corrupt" : "no-record");
        }
        return RestoreRecord(record);
    }

    private Outcome Rollback(RecoveryRecord record, WinInetProxy.Result failure)
    {
        _log?.Incident(
            "system-proxy",
            ("leg", failure.Leg),
            ("error", failure.Win32Error.ToString()),
            ("action", "rollback"));
        var restored = RestoreRecord(record);
        return new Outcome(
            false,
            failure.Leg,
            restored.Ok ? "rolled-back" : $"rollback-failed:{restored.Leg}");
    }

    private Outcome RestoreRecord(RecoveryRecord record)
    {
        var result = WinInetProxy.Restore(record.PriorProxy);
        if (!result.Ok)
        {
            _log?.Incident(
                "system-proxy", ("leg", result.Leg), ("error", result.Win32Error.ToString()));
            return new Outcome(false, result.Leg, $"win32={result.Win32Error}");
        }
        // Verify the LAN entry reads back exactly as snapshotted
        // before the record is deleted. Flags and server string are
        // the legs a user feels; both must match.
        var (after, _) = WinInetProxy.Snapshot();
        var lanAfter = after?.Connections.FirstOrDefault(c => c.ConnectionName is null);
        var lanPrior = record.PriorProxy.Connections
            .FirstOrDefault(c => c.ConnectionName is null);
        if (lanAfter is null || lanPrior is null ||
            lanAfter.Flags != lanPrior.Flags ||
            !string.Equals(lanAfter.ProxyServer, lanPrior.ProxyServer, StringComparison.Ordinal))
        {
            _log?.Incident("system-proxy", ("leg", "restore-verify"), ("action", "record-kept"));
            return new Outcome(false, "restore-verify", "record-kept");
        }
        if (record.PriorEnvironment is not null)
        {
            EnvironmentToggle.Restore(record.PriorEnvironment);
        }
        RecoveryRecordStore.Delete(_stateDir);
        _log?.Info("system-proxy", "restored prior proxy exactly, record deleted");
        return new Outcome(true, "restore", "exact");
    }

    private static bool IsOwnerAlive(int pid)
    {
        if (pid == Environment.ProcessId)
        {
            return true;
        }
        try
        {
            using var process = Process.GetProcessById(pid);
            return !process.HasExited;
        }
        catch (ArgumentException)
        {
            return false;
        }
    }

    /// <summary>
    /// Attach the environment snapshot to the live record so one
    /// recovery record covers system proxy and terminal toggle
    /// together, restored in one road.
    /// </summary>
    public void AttachEnvironmentSnapshot(EnvironmentSnapshot snapshot)
    {
        if (_record is null)
        {
            throw new InvalidOperationException(
                "Environment toggle needs an applied system proxy session record.");
        }
        _record = _record with { PriorEnvironment = snapshot };
        RecoveryRecordStore.Write(_stateDir, _record);
    }
}
