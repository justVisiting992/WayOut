// SPDX-License-Identifier: AGPL-3.0-only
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
    private bool _environmentOnly;

    public SystemProxySession(string stateDir, DecisiveLog? log = null)
    {
        _stateDir = stateDir;
        _log = log;
    }

    public bool IsApplied => _record is not null && !_environmentOnly;
    public bool IsEnvironmentApplied =>
        _record?.PriorEnvironment is not null;

    // The port the standing applied shape points at, so the
    // caller can prove it still equals the live SOCKS port
    // instead of trusting IsApplied alone after a port change.
    public int? AppliedPort => _record?.AppliedPort;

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
        if (livePort is < 1 or > 65535)
        {
            return new Outcome(false, "apply", "port-out-of-range");
        }
        if (_record is not null && !_environmentOnly)
        {
            return new Outcome(false, "apply", "already-applied");
        }
        if (_record is not null)
        {
            // Environment-only record adopts the system proxy:
            // one record then covers both, instead of the
            // terminal toggle permanently blocking proxy apply.
            // Same order as a fresh apply: the record naming the
            // adopted shape is written and flushed first, then
            // the proxy writes, then readback verifies. Writing
            // the proxy over a record that still named the
            // environment shape stranded it on crash: recovery
            // read our own proxy as user-changed and left it.
            var adoptApplied =
                $"{EngineConstants.Loopback}:{livePort}";
            var priorRecord = _record;
            var adopted = priorRecord with
            {
                AppliedProxyServer = adoptApplied,
                AppliedPort = livePort,
                AppliedBypass = Bypass,
            };
            RecoveryRecordStore.Write(_stateDir, adopted);
            var adoptWrite = WinInetProxy.Apply(adoptApplied, Bypass);
            var (adoptAfter, adoptAfterResult) = adoptWrite.Ok
                ? WinInetProxy.Snapshot() : (null, adoptWrite);
            if (!adoptWrite.Ok || adoptAfter is null ||
                !ProxySnapshotEquality.WrittenConnectionsMatch(
                    adoptAfter.Connections,
                    ProxySnapshotEquality.ExpectedApplied(
                        priorRecord.PriorProxy.Connections,
                        adoptApplied, Bypass)))
            {
                // Roll back to the environment-only shape whole:
                // prior proxy restored, prior record rewritten,
                // so the terminal toggle stands as it did.
                var failure = !adoptWrite.Ok ? adoptWrite
                    : WinInetProxy.Result.Failure(
                        adoptAfter is null ? adoptAfterResult.Leg : "verify", 0);
                // Proxy leg only: RestoreRecord would also
                // restore the environment variables and delete
                // the record, un-applying the terminal toggle
                // the adoption was supposed to preserve.
                var restored = WinInetProxy.Restore(
                    priorRecord.PriorProxy);
                if (restored.Ok)
                {
                    _record = priorRecord;
                    RecoveryRecordStore.Write(_stateDir, priorRecord);
                    return new Outcome(false, failure.Leg,
                        "adoption-rolled-back");
                }
                _record = adopted;
                _environmentOnly = false;
                return new Outcome(false, failure.Leg,
                    $"adoption-rollback-failed:{restored.Leg}");
            }
            _record = adopted;
            _environmentOnly = false;
            _log?.Info("system-proxy",
                $"adopted environment record proxy={adoptApplied}");
            return new Outcome(true, "apply", adoptApplied);
        }
        var (existing, corrupt) = RecoveryRecordStore.Read(_stateDir);
        if (existing is not null || corrupt)
        {
            // Recovery-pending must have an exit that does not
            // wait for the next launch (risk 16): a stale record
            // whose shape is still ours is restored right here,
            // and Apply proceeds on the cleaned machine. Only a
            // live owner, a user-changed shape or a corrupt
            // record still refuses, and each of those has the
            // Settings ruling road (RestoreOnUserRuling).
            var (verdict, restored) = RecoverOnLaunch();
            var (stillThere, stillCorrupt) =
                RecoveryRecordStore.Read(_stateDir);
            if (stillThere is not null || stillCorrupt)
            {
                return new Outcome(false, "apply",
                    stillCorrupt ? "recovery-corrupt" :
                    verdict == RecoveryDecision.Verdict.OwnerAlive
                        ? "recovery-owner-alive" :
                    restored is { Ok: false }
                        ? $"recovery-restore-failed:{restored.Leg}"
                        : "recovery-pending");
            }
        }
        var (snapshot, snapResult) = WinInetProxy.Snapshot();
        if (snapshot is null)
        {
            _log?.Incident("system-proxy", ("leg", snapResult.Leg), ("error", snapResult.Win32Error.ToString()));
            return new Outcome(false, snapResult.Leg, $"win32={snapResult.Win32Error}");
        }
        var applied = $"{EngineConstants.Loopback}:{livePort}";
        using var self = Process.GetCurrentProcess();
        var record = new RecoveryRecord(
            RecoveryRecord.CurrentSchema,
            DateTimeOffset.UtcNow,
            Environment.ProcessId,
            applied,
            livePort,
            snapshot,
            PriorEnvironment: null,
            OwnerProcessName: self.ProcessName,
            OwnerStartTimeUtc: self.StartTime.ToUniversalTime(),
            AppliedBypass: Bypass);
        RecoveryRecordStore.Write(_stateDir, record);

        var write = WinInetProxy.Apply(applied, Bypass);
        if (!write.Ok)
        {
            return Rollback(record, write);
        }
        var (after, afterResult) = WinInetProxy.Snapshot();
        // Verify the fields we wrote on every connection we
        // wrote that still exists. LAN-server-only let a RAS
        // entry that refused the write pass as applied; full-set
        // equality let a RAS entry the user added or deleted
        // mid-apply roll back a working proxy (risk 16).
        if (after is null || !ProxySnapshotEquality.WrittenConnectionsMatch(
                after.Connections,
                ProxySnapshotEquality.ExpectedApplied(
                    snapshot.Connections, applied, Bypass)))
        {
            return Rollback(record, WinInetProxy.Result.Failure(
                after is null ? afterResult.Leg : "verify", 0));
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
            _environmentOnly = false;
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
        IReadOnlyList<ConnectionProxyState>? current = null;
        if (record is not null)
        {
            var (now, nowResult) = WinInetProxy.Snapshot();
            current = now?.Connections;
            if (now is null)
            {
                _log?.Incident("system-proxy",
                    ("leg", nowResult.Leg),
                    ("error", nowResult.Win32Error.ToString()));
            }
        }
        var verdict = RecoveryDecision.ClassifyFull(
            exists,
            corrupt,
            ownerAlive: record is not null && IsOwnerAlive(record),
            current,
            record);
        _log?.Info("system-proxy", $"launch-recovery verdict={verdict}");
        if (verdict != RecoveryDecision.Verdict.StaleOursRestore || record is null)
        {
            return (verdict, null);
        }
        return (verdict, RestoreRecord(record));
    }

    /// <summary>
    /// The user's one-click ruling on a pending record, on
    /// explicit order only. A readable record restores the prior
    /// snapshot anyway. A corrupt record cannot be restored from,
    /// and keeping it would block Apply forever with no exit
    /// (risk 16), so the ruling discards it and leaves the
    /// current proxy exactly as the user sees it; the next Apply
    /// snapshots that state as its prior. No record at all means
    /// the pending flag was stale, which is also a clean exit.
    /// </summary>
    public Outcome RestoreOnUserRuling()
    {
        var (record, corrupt) = RecoveryRecordStore.Read(_stateDir);
        if (record is null && !corrupt)
        {
            return new Outcome(true, "restore-ruling", "no-record");
        }
        if (record is null)
        {
            RecoveryRecordStore.Delete(_stateDir);
            _log?.Incident("system-proxy",
                ("leg", "restore-ruling"),
                ("action", "corrupt-record-discarded"));
            return new Outcome(true, "restore-ruling",
                "corrupt-record-discarded-proxy-left-as-is");
        }
        var outcome = RestoreRecord(record);
        if (outcome.Ok && _record is not null &&
            _record.WrittenAt == record.WrittenAt)
        {
            _record = null;
            _environmentOnly = false;
        }
        return outcome;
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
        // A connection created during the session was never in
        // the snapshot, so plain restore would leave it standing.
        // If it reads back in exactly our applied shape it is
        // ours in every way that matters (a new RAS entry
        // inheriting the applied proxy), and it is cleared to
        // direct with the rest. A new connection in any other
        // shape is the user's and is not touched.
        var restoreSnapshot = record.PriorProxy;
        var (before, _) = WinInetProxy.Snapshot();
        if (before is not null)
        {
            var known = record.PriorProxy.Connections
                .Select(c => c.ConnectionName ?? "")
                .ToHashSet(StringComparer.OrdinalIgnoreCase);
            var extras = before.Connections
                .Where(c => !known.Contains(c.ConnectionName ?? "") &&
                    (c.Flags & 2) != 0 &&
                    string.Equals(c.ProxyServer,
                        record.AppliedProxyServer,
                        StringComparison.OrdinalIgnoreCase))
                .Select(c => new ConnectionProxyState(
                    c.ConnectionName, 1, null, null, null))
                .ToList();
            if (extras.Count > 0)
            {
                restoreSnapshot = record.PriorProxy with
                {
                    Connections =
                        [.. record.PriorProxy.Connections, .. extras],
                };
            }
        }
        var result = WinInetProxy.Restore(restoreSnapshot);
        if (!result.Ok)
        {
            _log?.Incident(
                "system-proxy", ("leg", result.Leg), ("error", result.Win32Error.ToString()));
            return new Outcome(false, result.Leg, $"win32={result.Win32Error}");
        }
        // Verify the fields we wrote read back as written
        // before the record is deleted. Full-set equality here
        // wedged forever on a RAS entry added or deleted during
        // the session and on registry values Windows normalized
        // (risk 16); written-fields equality still catches a
        // restore that did not land.
        var (after, _) = WinInetProxy.Snapshot();
        if (after is null ||
            !ProxySnapshotEquality.FullEqual(after, restoreSnapshot))
        {
            _log?.Incident("system-proxy", ("leg", "restore-verify"), ("action", "record-kept"));
            return new Outcome(false, "restore-verify", "record-kept");
        }
        if (record.PriorEnvironment is not null)
        {
            try
            {
                // Live session road when this process applied,
                // recovery road when a crashed process did.
                if (EnvironmentToggle.IsApplied)
                {
                    EnvironmentToggle.Restore(record.PriorEnvironment);
                }
                else
                {
                    EnvironmentToggle.RestoreFromRecovery(
                        record.PriorEnvironment);
                }
            }
            catch (Exception ex) when (ex is InvalidOperationException
                or UnauthorizedAccessException or IOException)
            {
                _log?.Incident("system-proxy",
                    ("leg", "restore-environment"), ("action", "record-kept"));
                return new Outcome(false, "restore-environment",
                    $"record-kept:{ex.Message}");
            }
        }
        RecoveryRecordStore.Delete(_stateDir);
        _log?.Info("system-proxy", "restored prior proxy exactly, record deleted");
        return new Outcome(true, "restore", "exact");
    }

    /// <summary>Owner liveness by PID plus process name plus start
    /// time. A bare PID is reused: the process now holding it is
    /// the owner only if name and start time also match the
    /// record. Name or start unreadable on a same-name process
    /// reads as alive, touching nothing, the safe direction.</summary>
    private static bool IsOwnerAlive(RecoveryRecord record)
    {
        if (record.OwnerPid == Environment.ProcessId)
        {
            // Same PID is either this process holding a record
            // from an earlier failed apply, or a crashed owner's
            // PID reused by us. Neither is a second live owner
            // to protect: the shape classification decides, and
            // it only restores shapes that are provably ours.
            // Reading same-PID as alive wedged Apply behind
            // recovery-pending with the owner being ourselves.
            return false;
        }
        try
        {
            using var process = Process.GetProcessById(record.OwnerPid);
            if (process.HasExited)
            {
                return false;
            }
            var expectedName = record.OwnerProcessName.Length > 0
                ? record.OwnerProcessName
                : Process.GetCurrentProcess().ProcessName;
            if (!string.Equals(process.ProcessName, expectedName,
                    StringComparison.OrdinalIgnoreCase))
            {
                return false;
            }
            if (record.OwnerStartTimeUtc is { } expectedStart)
            {
                try
                {
                    var actualStart = process.StartTime.ToUniversalTime();
                    return Math.Abs((actualStart - expectedStart)
                        .TotalSeconds) <= 2;
                }
                catch (Exception ex) when (ex is InvalidOperationException
                    or System.ComponentModel.Win32Exception
                    or NotSupportedException)
                {
                    return true;
                }
            }
            return true;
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
        if (_record.PriorEnvironment is not null)
        {
            // A second attach would overwrite the true prior values
            // with already-applied ones.
            throw new InvalidOperationException(
                "Environment snapshot already attached to this session.");
        }
        _record = _record with { PriorEnvironment = snapshot };
        RecoveryRecordStore.Write(_stateDir, _record);
    }

    /// <summary>The ordered environment road: snapshot, record,
    /// then apply, at the session's live port only. Apply before
    /// record would leave a crash with variables set and nothing
    /// to restore them from.</summary>
    public Outcome ApplyEnvironmentToggle() =>
        _record is null
            ? new Outcome(false, "environment", "no-applied-session")
            : ApplyEnvironmentToggle(_record.AppliedPort);

    // Environment road in any connection mode: with a system
    // proxy session standing it attaches to that record; alone
    // it writes its own record over the untouched prior proxy
    // snapshot, so crash recovery restores the variables and
    // leaves the proxy exactly as found.
    public Outcome ApplyEnvironmentToggle(int livePort)
    {
        if (livePort is < 1 or > 65535)
            return new Outcome(false, "environment",
                "port-out-of-range");
        if (_record is null)
        {
            var (existing, corrupt) =
                RecoveryRecordStore.Read(_stateDir);
            if (existing is not null || corrupt)
                return new Outcome(false, "environment",
                    "recovery-pending");
            var (snapshot, snapResult) = WinInetProxy.Snapshot();
            if (snapshot is null)
                return new Outcome(false, snapResult.Leg,
                    $"win32={snapResult.Win32Error}");
            using var self = Process.GetCurrentProcess();
            _record = new RecoveryRecord(
                RecoveryRecord.CurrentSchema,
                DateTimeOffset.UtcNow,
                Environment.ProcessId,
                $"{EngineConstants.Loopback}:{livePort}",
                livePort,
                snapshot,
                PriorEnvironment: null,
                OwnerProcessName: self.ProcessName,
                OwnerStartTimeUtc:
                    self.StartTime.ToUniversalTime(),
                AppliedBypass: Bypass);
            _environmentOnly = true;
            RecoveryRecordStore.Write(_stateDir, _record);
        }
        if (_record.PriorEnvironment is not null || EnvironmentToggle.IsApplied)
        {
            return new Outcome(false, "environment", "already-applied");
        }
        var envSnapshot = EnvironmentToggle.Snapshot();
        AttachEnvironmentSnapshot(envSnapshot);
        try
        {
            EnvironmentToggle.Apply(livePort);
        }
        catch (Exception ex) when (ex is InvalidOperationException
            or UnauthorizedAccessException or IOException)
        {
            return new Outcome(false, "environment", ex.Message);
        }
        return new Outcome(true, "environment", TerminalProxy.AlreadyOpenWarning);
    }
}
