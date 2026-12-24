// SPDX-License-Identifier: GPL-3.0-only
// Modified file. Fail-closed order copied from patterniha/PattN, branch
// my-releases, v2rayN/ServiceLib/Aether/AetherCoreLoad.cs
// (BeforeStopAsync, AfterXrayAsync, WaitForPortAsync), read 2026-12-20,
// GPL-3.0, and plan sections 3, 5 and 10.
//
// Copied: a missing core aborts before touching running cores; Xray
// starts first; Aether starts only once Xray is up and the secondary
// inbound it dials out through listens, waited up to 5 seconds; Xray
// dying during that wait means Aether never starts; a core that does
// not start stops the other; stop order is Aether, then Xray.
// Adaptation, named and stricter than PattN: PattN starts Aether even
// when nothing listens on the upstream port after the wait, logging it.
// WayOut fail-closed does not: no secondary listener in 5 seconds stops
// Xray and starts nothing, because a half-chain must never serve.
// Adaptation: either core dying mid-session stops both and reports the
// layer; PattN leaves session death to its own manager. Xray swap under
// a running Aether (test config to serving config) is WayOut's, guarded
// by a generation counter so the death watcher does not kill Aether for
// a planned Xray stop. Whether Aether redials its upstream cleanly
// across that swap is device proof owed, not assumed.
//
// M6 hardening, named: the spawn contract is built shapes only. The
// caller names an EntryAttempt, never raw Aether arguments, and the
// Xray config must pass ChainConfig.ValidateBuiltShape before any
// running core is touched; the supervisor itself appends the only
// upstream, proving the secondary credentials from that config.
// Core death is watched in every state, not only Running: a death
// during start or swap is recorded against its generation and the
// start or swap fails instead of declaring Running over a corpse.
// Aether must listen on its entry port and both cores must still be
// alive before Running. The entry and secondary ports must be free
// before spawn, so a foreign listener cannot fake readiness.
// chain.json carries credentials and is deleted on stop, on failure
// and on dispose. A kill that times out keeps the pid record, so
// the orphan stays named for the next reap.

using System.Net;
using System.Net.Sockets;

namespace WayOut.Engine;

public enum ChainState
{
    Stopped,
    Starting,
    Running,
    Stopping,
    Failed,
}

/// <summary>
/// One Aether spawn's output evidence, Android SpawnState road:
/// scan start, candidate-ok count, TLS, the core's own verdicts.
/// The rotation reads this to end a refused hello in seconds
/// instead of burning its lead budget.
/// </summary>
public sealed record AetherEvidence(
    bool SawOutput, DateTimeOffset? ScanStartedAt, int CandidateCount,
    bool TlsEstablished, bool NoGatewayVerdict, int DataPlaneDrops,
    int TunnelEndedBeforeValidation, int ConnectIp400Count,
    int TunnelDeathCount, int TunnelValidatedCount, bool BindFailed,
    DateTimeOffset? SelectedDialStartedAt = null)
{
    public static readonly AetherEvidence Empty = new(
        false, null, 0, false, false, 0, 0, 0, 0, 0, false);

    // Selected-gateway dial corpse, Android
    // SELECTED_DIAL_TLS_MS parity: Aether's own
    // --validate-secs default, clock only from the h2
    // connecting-tcp line, TLS established clears it,
    // deep pass retests without the cut. Adaptation
    // named: PattNG waits unbounded; WayOut rotation
    // stops waiting out a dead dial (2026-12-24 log).
    public bool SelectedDialExpired(int pass) =>
        pass == 0 && SelectedDialStartedAt is { } started
        && !TlsEstablished
        && DateTimeOffset.UtcNow - started >= TimeSpan.FromSeconds(10);
    public bool Positive => CandidateCount > 0 || TlsEstablished
        || TunnelValidatedCount > 0;
}

public sealed class ChainStartException(string layer, string message) : Exception(message)
{
    /// <summary>The layer that failed: preflight, xray, secondary, aether, job.</summary>
    public string Layer { get; } = layer;
}

public sealed class ChainSupervisor : IDisposable
{
    private static readonly TimeSpan KillWait = TimeSpan.FromSeconds(3);
    // Readiness poll: fast first, then the old 100 ms. A core
    // that binds in tens of milliseconds is seen in tens of
    // milliseconds, not up to a full poll later, while a port
    // that never opens costs the same loopback connects as
    // before once the backoff reaches its cap.
    private static readonly TimeSpan PortPollStart = TimeSpan.FromMilliseconds(10);
    private static readonly TimeSpan PortPollMax = TimeSpan.FromMilliseconds(100);

    private readonly EngineFolders _folders;
    private readonly DecisiveLog _log;
    private readonly SemaphoreSlim _gate = new(1, 1);
    // Gate users counted under _gateSync, Dispose included:
    // Dispose serializes on the gate like Start and Swap, and
    // the gate itself is disposed only by the last user to
    // release, so a queued stop never wakes on a disposed gate
    // and a late start never touches one.
    private readonly object _gateSync = new();
    private int _gateUsers;
    private bool _gateDisposed;
    private CoreJobObject? _job;
    private CoreProcess? _xray;
    // Last Xray failure line this spawn printed, so a start
    // exception can carry the core exact rejection instead of
    // a generic died verdict selection must bisect blind.
    private volatile string? _lastXrayFailure;
    private CoreProcess? _aether;
    private long _generation;
    private int _disposed;
    private int _state = (int)ChainState.Stopped;
    private readonly object _deathLock = new();
    private (string Layer, int ExitCode, long Generation)? _pendingDeath;
    private DeathWatch? _aetherWatch;
    private DeathWatch? _xrayWatch;

    // One death watcher per core instance. A swap re-watches
    // the standing Aether under the new generation; that used
    // to stack another Task.Run on the same Exited task every
    // swap, all waking together when Aether finally died. Now
    // the re-watch only moves the generation the one watcher
    // judges by, so pending watchers are bounded by the two
    // standing cores however many swaps a session survives.
    private sealed class DeathWatch(CoreProcess core, long generation)
    {
        public CoreProcess Core { get; } = core;
        public long Generation { get; set; } = generation;
    }

    public ChainSupervisor(EngineFolders folders, DecisiveLog log)
    {
        _folders = folders;
        _log = log;
    }

    private bool TryAcquireGateUse()
    {
        lock (_gateSync)
        {
            if (Volatile.Read(ref _disposed) != 0)
            {
                return false;
            }
            _gateUsers++;
            return true;
        }
    }

    private void ReleaseGateUse()
    {
        bool disposeGate;
        lock (_gateSync)
        {
            _gateUsers--;
            disposeGate = Volatile.Read(ref _disposed) != 0 &&
                _gateUsers == 0 && !_gateDisposed;
            if (disposeGate)
            {
                _gateDisposed = true;
            }
        }
        if (disposeGate)
        {
            _gate.Dispose();
        }
    }

    public ChainState State
    {
        get => (ChainState)Volatile.Read(ref _state);
        private set => Volatile.Write(ref _state, (int)value);
    }

    /// <summary>The entry attempt the running Aether was spawned with, if any.</summary>
    public EntryAttempt? CurrentAttempt { get; private set; }

    /// <summary>
    /// Spawn generation of the standing pair. Learned-memory pending
    /// winners and ghost evidence bind to it: a winner greeted by one
    /// spawn never commits on bytes another spawn carried.
    /// </summary>
    public long Generation => Volatile.Read(ref _generation);

    private long _aetherSpawnGeneration;

    /// <summary>
    /// Aether spawn generation alone: an Xray swap under a running
    /// Aether does not move it, a fresh Aether does. This is the
    /// spawn identity learned-memory and ghost evidence bind to.
    /// </summary>
    public long AetherSpawnGeneration =>
        Volatile.Read(ref _aetherSpawnGeneration);

    private string? _gatewayEndpoint;
    private AetherEvidence _evidence = AetherEvidence.Empty;
    private AetherCarrier _evidenceCarrier;
    private readonly object _evidenceLock = new();

    /// <summary>Standing spawn's output evidence snapshot.</summary>
    public AetherEvidence Evidence
    {
        get { lock (_evidenceLock) return _evidence; }
    }
    // Identity of the standing Aether spawn for its output lines.
    // A generation number cannot name it: an Xray swap increments
    // the generation while the same Aether keeps speaking, and its
    // gateway moves must still capture.
    private object? _aetherSpawnToken;

    /// <summary>
    /// The gateway the running Aether selected, canonical endpoint
    /// captured from its own output lines (Android gateway capture),
    /// or the pinned peer before it speaks. Null when neither stands.
    /// A later move to another gateway updates it; the caller judges
    /// attribution and condemned-peer moves from the change.
    /// </summary>
    public string? CurrentGatewayEndpoint =>
        Volatile.Read(ref _gatewayEndpoint) ?? CurrentAttempt?.Peer;

    // Standing spawn ends: its token dies and the gateway
    // clears under the same lock capture writes under, so a
    // late line from the dead spawn can never resurrect a
    // stale gateway or pollute the next spawn's evidence.
    private void InvalidateAetherSpawn()
    {
        lock (_evidenceLock)
        {
            _aetherSpawnToken = null;
            Volatile.Write(ref _gatewayEndpoint, null);
        }
    }

    /// <summary>Both cores alive and the chain declared Running.</summary>
    public bool SpawnAlive =>
        State == ChainState.Running &&
        _xray is { HasExited: false } && _aether is { HasExited: false };

    /// <summary>Secondary credentials of the running chain, for same-assembly swaps only.</summary>
    internal SecondaryCredentials? CurrentCredentials { get; private set; }

    /// <summary>Raised when a core dies unplanned; both cores are already being stopped.</summary>
    public event Action<string, int>? CoreDied;

    /// <summary>
    /// Starts the pair fail-closed. Preflight first: an unverified
    /// core, an unbuilt config shape or an unbuilt entry attempt
    /// aborts without touching cores that already run, so a bad
    /// reload cannot kill a working chain. Running is declared only
    /// once the secondary listens, Aether listens on its entry, and
    /// both cores are still alive.
    /// </summary>
    public async Task StartAsync(
        string xrayConfigJson,
        EntryAttempt attempt,
        CancellationToken ct = default)
    {
        if (!TryAcquireGateUse())
        {
            throw new ObjectDisposedException(nameof(ChainSupervisor));
        }
        try
        {
            await StartCoreAsync(xrayConfigJson, attempt, ct)
                .ConfigureAwait(false);
        }
        finally
        {
            ReleaseGateUse();
        }
    }

    private async Task StartCoreAsync(
        string xrayConfigJson,
        EntryAttempt attempt,
        CancellationToken ct)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            ThrowIfDisposed();
            // Spawn contract, judged before anything running is touched.
            Preflight();
            SecondaryCredentials credentials;
            IReadOnlyList<string> builtArguments;
            try
            {
                credentials = ChainConfig.ValidateBuiltShape(xrayConfigJson);
                builtArguments = AetherArguments.Build(attempt);
                AetherArguments.RequireBuiltShape(builtArguments, attempt);
            }
            catch (Exception ex) when (ex is ChainConfigException or ArgumentException)
            {
                _log.Incident("preflight",
                    ("problem", "unbuilt-spawn-shape"), ("error", ex.Message));
                throw new ChainStartException("preflight", ex.Message);
            }
            var generation = Interlocked.Increment(ref _generation);
            lock (_deathLock) { _pendingDeath = null; }
            InvalidateAetherSpawn();
            _evidenceCarrier = attempt.Carrier;
            State = ChainState.Starting;
            try
            {
                await StopPairLockedAsync("restart").ConfigureAwait(false);
                ReapLeftovers();
                ThrowIfDisposed();
                RequirePortFree(EngineConstants.SecondaryPort, "secondary", checkUdp: true);
                RequirePortFree(EngineConstants.AetherListenPort, "aether", checkUdp: false);
                // Checked at the creation point too: a job born
                // after Dispose claimed the supervisor would
                // orphan, since Dispose tears down under the
                // same gate and must find it here to close it.
                ThrowIfDisposed();
                _job ??= CoreJobObject.Create();
                StartXrayLocked(xrayConfigJson, generation);
                await WaitSecondaryLockedAsync(generation, ct).ConfigureAwait(false);
                ThrowIfDisposed();
                ThrowIfCoreDied(generation);
                StartAetherLocked(builtArguments, credentials, generation);
                await WaitAetherLockedAsync(generation, ct).ConfigureAwait(false);
                ThrowIfDisposed();
                ThrowIfCoreDied(generation);
                if (_xray == null || _xray.HasExited || _aether == null || _aether.HasExited)
                {
                    throw new ChainStartException("aether",
                        "a core ended during start; the chain is not running");
                }
            }
            catch
            {
                State = ChainState.Failed;
                CurrentAttempt = null;
                InvalidateAetherSpawn();
                CurrentCredentials = null;
                await StopPairLockedAsync("start-failed").ConfigureAwait(false);
                DeleteChainConfig();
                throw;
            }
            // Publish under _gateSync against Dispose's claim:
            // Running never appears after dispose, however late
            // the claim lands. The losing road stops its pair
            // here; Dispose then finds nothing to orphan.
            bool published;
            lock (_gateSync)
            {
                published = Volatile.Read(ref _disposed) == 0;
                if (published)
                {
                    CurrentAttempt = attempt;
                    CurrentCredentials = credentials;
                    State = ChainState.Running;
                }
            }
            if (!published)
            {
                State = ChainState.Failed;
                CurrentAttempt = null;
                InvalidateAetherSpawn();
                CurrentCredentials = null;
                await StopPairLockedAsync("disposed").ConfigureAwait(false);
                DeleteChainConfig();
                throw new ObjectDisposedException(
                    nameof(ChainSupervisor));
            }
            _log.Info("chain", "running: xray up, secondary listening, aether listening");
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>
    /// Start from a built argument list. The list must parse back
    /// to exactly one entry attempt (see
    /// AetherArguments.TryParseBuiltShape); a caller-named upstream
    /// or any other flag refuses before anything running is touched.
    /// </summary>
    public Task StartAsync(
        string xrayConfigJson,
        IReadOnlyList<string> aetherArguments,
        CancellationToken ct = default)
    {
        if (!AetherArguments.TryParseBuiltShape(aetherArguments, out var attempt))
        {
            _log.Incident("preflight", ("problem", "unbuilt-aether-arguments"));
            throw new ChainStartException("preflight",
                "Aether arguments are not the built WayOut shape; refusing to spawn");
        }
        return StartAsync(xrayConfigJson, attempt, ct);
    }

    /// <summary>
    /// Swaps the Xray config under a running Aether, selection test
    /// config to serving config. Local SOCKS is down during the swap and
    /// nothing leaks: user apps point at the local inbound, which is
    /// gone, and Aether alone serves nobody. The swapped config must
    /// carry the same secondary credentials the running Aether proves
    /// with, or its egress would be refused. Failure stops both.
    /// </summary>
    public async Task SwapXrayAsync(string xrayConfigJson, CancellationToken ct = default)
    {
        if (!TryAcquireGateUse())
        {
            throw new ObjectDisposedException(nameof(ChainSupervisor));
        }
        try
        {
            await SwapXrayCoreAsync(xrayConfigJson, ct)
                .ConfigureAwait(false);
        }
        finally
        {
            ReleaseGateUse();
        }
    }

    private async Task SwapXrayCoreAsync(string xrayConfigJson, CancellationToken ct)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            ThrowIfDisposed();
            if (State != ChainState.Running || _aether == null || _aether.HasExited)
            {
                // Dead Aether is an entry death, never candidate
                // poison: selection bisects on the xray layer.
                throw new ChainStartException(
                    _aether is null || _aether.HasExited
                        ? "aether" : "xray",
                    "swap needs a running chain");
            }
            SecondaryCredentials credentials;
            try
            {
                credentials = ChainConfig.ValidateBuiltShape(xrayConfigJson);
            }
            catch (ChainConfigException ex)
            {
                _log.Incident("preflight",
                    ("problem", "unbuilt-spawn-shape"), ("error", ex.Message));
                throw new ChainStartException("preflight", ex.Message);
            }
            if (CurrentCredentials == null || credentials != CurrentCredentials)
            {
                throw new ChainStartException("secondary",
                    "swap config secondary credentials differ from the running Aether");
            }
            var generation = Interlocked.Increment(ref _generation);
            lock (_deathLock) { _pendingDeath = null; }
            // Watch Aether under the new generation before Xray stops,
            // so its death during the swap is recorded, never lost
            // between generations.
            WatchDeath(_aether, "aether", generation);
            try
            {
                await StopOneLockedAsync(isAether: false, "swap").ConfigureAwait(false);
                ThrowIfDisposed();
                ThrowIfCoreDied(generation);
                if (_aether.HasExited)
                {
                    throw new ChainStartException("aether", "Aether ended during the swap");
                }
                RequirePortFree(EngineConstants.SecondaryPort, "secondary", checkUdp: true);
                StartXrayLocked(xrayConfigJson, generation);
                await WaitSecondaryLockedAsync(generation, ct).ConfigureAwait(false);
                ThrowIfDisposed();
                ThrowIfCoreDied(generation);
                if (_aether.HasExited || _xray == null || _xray.HasExited)
                {
                    throw new ChainStartException("xray",
                        "a core ended during the swap; the chain is not running");
                }
                // Last checkpoint before success: a dispose
                // claimed during the swap fails it and stops
                // both, instead of reporting a swap into a
                // supervisor already being torn down.
                ThrowIfDisposed();
            }
            catch
            {
                State = ChainState.Failed;
                CurrentAttempt = null;
                InvalidateAetherSpawn();
                CurrentCredentials = null;
                await StopPairLockedAsync("swap-failed").ConfigureAwait(false);
                DeleteChainConfig();
                throw;
            }
            _log.Info("chain", "xray swapped under running aether, secondary listening");
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task StopAsync(string initiator)
    {
        if (!TryAcquireGateUse())
        {
            return;
        }
        try
        {
            await StopCoreAsync(initiator).ConfigureAwait(false);
        }
        finally
        {
            ReleaseGateUse();
        }
    }

    private async Task StopCoreAsync(string initiator,
        long? deathGeneration = null)
    {
        if (Volatile.Read(ref _disposed) != 0)
        {
            return;
        }
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (Volatile.Read(ref _disposed) != 0)
            {
                // Dispose queued behind this stop owns the
                // teardown; a stop must not overwrite its
                // verdict or run beside it.
                return;
            }
            // A death stop queued behind a failed start or swap finds
            // the pair already stopped and Failed standing; it must
            // not overwrite that verdict with Stopped.
            if (initiator.StartsWith("core-died:", StringComparison.Ordinal)
                && State != ChainState.Running)
            {
                return;
            }
            // A death stop delayed past a restart carries its
            // watched generation: the new pair is not the pair
            // that died and must not be torn down for it.
            if (deathGeneration is { } watched
                && watched != Volatile.Read(ref _generation))
            {
                return;
            }
            Interlocked.Increment(ref _generation);
            State = ChainState.Stopping;
            await StopPairLockedAsync(initiator).ConfigureAwait(false);
            DeleteChainConfig();
            CurrentAttempt = null;
            InvalidateAetherSpawn();
            CurrentCredentials = null;
            State = ChainState.Stopped;
            _log.Info("chain", $"stopped initiator={initiator}");
        }
        finally
        {
            _gate.Release();
        }
    }

    private void ThrowIfDisposed()
    {
        if (Volatile.Read(ref _disposed) != 0)
        {
            throw new ObjectDisposedException(nameof(ChainSupervisor));
        }
    }

    private void ThrowIfCoreDied(long generation)
    {
        (string Layer, int ExitCode, long Generation)? pending;
        lock (_deathLock)
        {
            pending = _pendingDeath;
        }
        if (pending is { } death && death.Generation == generation)
        {
            throw new ChainStartException(death.Layer,
                $"{death.Layer} core died during start or swap, exit code {death.ExitCode}" +
                (death.Layer == "xray" && _lastXrayFailure is { } failure
                    ? $": {failure}" : ""));
        }
    }

    private void Preflight()
    {
        if (!EngineFolders.VerifyCore(_folders.AetherFile))
        {
            _log.Incident("preflight", ("core", "aether"), ("problem", "missing-or-unverified"));
            throw new ChainStartException("preflight",
                $"Aether core missing or unverified at {_folders.AetherFile}; running cores untouched");
        }
        if (!EngineFolders.VerifyCore(_folders.XrayFile))
        {
            _log.Incident("preflight", ("core", "xray"), ("problem", "missing-or-unverified"));
            throw new ChainStartException("preflight",
                $"Xray core missing or unverified at {_folders.XrayFile}; running cores untouched");
        }
    }

    private void ReapLeftovers()
    {
        CoreLeftovers.Reap(_folders.AetherPidFile, _folders.AetherFile, _log,
            pid => _aether?.Id == pid);
        CoreLeftovers.Reap(_folders.XrayPidFile, _folders.XrayFile, _log,
            pid => _xray?.Id == pid);
    }

    // A foreign listener on a chain port must never fake readiness
    // while our core failed to bind, and must never receive chain
    // traffic. Occupied means refuse to start, fail-closed.
    private void RequirePortFree(int port, string layer, bool checkUdp)
    {
        try
        {
            var listener = new TcpListener(IPAddress.Loopback, port);
            listener.Start();
            listener.Stop();
            if (checkUdp)
            {
                using var udp = new UdpClient(new IPEndPoint(IPAddress.Loopback, port));
            }
        }
        catch (SocketException ex)
        {
            _log.Incident(layer,
                ("port", port.ToString()),
                ("problem", "port-occupied"),
                ("error", ex.SocketErrorCode.ToString()));
            throw new ChainStartException(layer,
                $"loopback port {port} is already held; refusing to start over a foreign listener");
        }
    }

    private void StartXrayLocked(string configJson, long generation)
    {
        Directory.CreateDirectory(_folders.StateDir);
        File.WriteAllText(_folders.XrayConfigFile, configJson);
        if (!OperatingSystem.IsWindows())
        {
            try
            {
                File.SetUnixFileMode(_folders.XrayConfigFile,
                    UnixFileMode.UserRead | UnixFileMode.UserWrite);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                // Deletion on stop is the credential road; mode is depth.
            }
        }
        _lastXrayFailure = null;
        try
        {
            _xray = CoreProcess.Start(
                CoreProcess.XrayStartInfo(_folders, _folders.XrayConfigFile),
                line =>
                {
                    _log.Info("xray", line);
                    if (line.Contains("Failed to start",
                            StringComparison.Ordinal))
                        _lastXrayFailure = line;
                }, _job);
        }
        catch (Exception ex)
        {
            _log.Incident("xray", ("problem", "spawn-failed"), ("error", ex.GetType().Name));
            throw new ChainStartException("xray", $"Xray did not start: {ex.Message}");
        }
        AssignJobLocked(_xray, "xray");
        CoreLeftovers.Write(_folders.XrayPidFile, _xray, _log);
        WatchDeath(_xray, "xray", generation);
        _log.Info("chain", $"xray started pid={_xray.Id}");
    }

    private void StartAetherLocked(
        IReadOnlyList<string> builtArguments,
        SecondaryCredentials credentials,
        long generation)
    {
        // The supervisor names the only upstream, proving the
        // secondary credentials; caller arguments carry none.
        var through = AetherArguments.ThroughSecondary(builtArguments, credentials);
        var spawnToken = new object();
        lock (_evidenceLock)
        {
            _aetherSpawnToken = spawnToken;
            _evidence = AetherEvidence.Empty;
            Volatile.Write(ref _gatewayEndpoint, null);
        }
        Interlocked.Increment(ref _aetherSpawnGeneration);
        try
        {
            _aether = CoreProcess.Start(
                CoreProcess.AetherStartInfo(_folders, through),
                line =>
                {
                    _log.Info("aether", line);
                    // Gateway and evidence capture, spawn-guarded
                    // atomically: check and write under the lock
                    // invalidation takes, so a replaced spawn's
                    // late line cannot pass the check, lose the
                    // race to a new spawn, and then write its
                    // stale gateway or evidence over the new one.
                    lock (_evidenceLock)
                    {
                        if (!ReferenceEquals(_aetherSpawnToken, spawnToken))
                            return;
                        if (AetherEndpoint.FromLogLine(line) is { } gateway)
                            Volatile.Write(ref _gatewayEndpoint, gateway);
                        NoteEvidenceLineLocked(line);
                    }
                }, _job);
        }
        catch (Exception ex)
        {
            _log.Incident("aether", ("problem", "spawn-failed"), ("error", ex.GetType().Name));
            throw new ChainStartException("aether", $"Aether did not start: {ex.Message}");
        }
        AssignJobLocked(_aether, "aether");
        CoreLeftovers.Write(_folders.AetherPidFile, _aether, _log);
        WatchDeath(_aether, "aether", generation);
        _log.Info("chain", $"aether started pid={_aether.Id}");
    }

    // Android reader strings, verbatim. 400 counting is h2-only
    // (masque_h2.rs); a 200 resets it, the core's own retry road.
    // Caller holds _evidenceLock and has proven the spawn.
    private void NoteEvidenceLineLocked(string line)
    {
        {
            var e = _evidence with { SawOutput = true };
            if (line.Contains("scan mode=") && e.ScanStartedAt is null)
                e = e with { ScanStartedAt = DateTimeOffset.UtcNow };
            if (line.Contains("candidate ok"))
                e = e with { CandidateCount = e.CandidateCount + 1 };
            if (line.Contains("connecting tcp to")
                && e.SelectedDialStartedAt is null)
                e = e with
                {
                    SelectedDialStartedAt = DateTimeOffset.UtcNow,
                };
            if (line.Contains("tls established"))
                e = e with
                {
                    TlsEstablished = true,
                    SelectedDialStartedAt = null,
                };
            if (line.Contains("no usable MASQUE gateway found")
                || line.Contains("scan deadline reached"))
                e = e with { NoGatewayVerdict = true };
            if (line.Contains("data-plane validation timed out"))
                e = e with { DataPlaneDrops = e.DataPlaneDrops + 1 };
            if (line.Contains("tunnel failed before validation"))
                e = e with
                {
                    TunnelEndedBeforeValidation =
                        e.TunnelEndedBeforeValidation + 1,
                };
            if (_evidenceCarrier == AetherCarrier.H2
                && line.Contains("connect-ip status: 400"))
                e = e with { ConnectIp400Count = e.ConnectIp400Count + 1 };
            if (line.Contains("connect-ip status: 200"))
                e = e with { ConnectIp400Count = 0 };
            if (line.Contains("no PING response from edge")
                || line.Contains("MASQUE tunnel ended")
                || line.Contains("h2 keepalive timeout"))
                e = e with { TunnelDeathCount = e.TunnelDeathCount + 1 };
            if (line.Contains("tunnel validated"))
                e = e with
                {
                    TunnelValidatedCount = e.TunnelValidatedCount + 1,
                };
            if (line.Contains("address already in use",
                    StringComparison.OrdinalIgnoreCase)
                || line.Contains("bind failed",
                    StringComparison.OrdinalIgnoreCase))
                e = e with { BindFailed = true };
            _evidence = e;
        }
    }

    private void AssignJobLocked(CoreProcess core, string layer)
    {
        if (_job == null || core.JobAssigned)
        {
            // No job off Windows, or the suspended road already
            // assigned this core before resume: either way there
            // is no assign-after-start left to do.
            return;
        }
        try
        {
            _job.Assign(core);
        }
        catch (Exception ex)
        {
            _log.Incident("job", ("core", layer), ("problem", "assign-failed"), ("error", ex.Message));
            throw new ChainStartException("job", $"Job Object assignment failed for {layer}: {ex.Message}");
        }
    }

    // Copied wait shape, stricter verdict: secondary must listen within
    // 5 seconds and Xray must still be up after the wait, or nothing
    // else starts and Xray is stopped by the caller.
    private async Task WaitSecondaryLockedAsync(long generation, CancellationToken ct)
    {
        var listens = await WaitForPortAsync(
            EngineConstants.SecondaryPort, EngineConstants.SecondaryListenWait, ct)
            .ConfigureAwait(false);
        ThrowIfCoreDied(generation);
        if (_xray == null || _xray.HasExited)
        {
            _log.Incident("xray", ("problem", "died-before-secondary"), ("generation", generation.ToString()));
            throw new ChainStartException("xray",
                "Xray ended before the secondary inbound listened" +
                (_lastXrayFailure is { } failure ? $": {failure}" : ""));
        }
        if (!listens)
        {
            _log.Incident("secondary",
                ("port", EngineConstants.SecondaryPort.ToString()),
                ("waitedSeconds", EngineConstants.SecondaryListenWait.TotalSeconds.ToString("0")),
                ("problem", "not-listening"));
            throw new ChainStartException("secondary",
                $"nothing listens on {EngineConstants.SecondaryPort} after 5s; Aether not started");
        }
    }

    // M6: Aether binds its entry as it starts and holds it, so a
    // listening entry plus a live process is the least Running may
    // mean. No listener, or death during the wait, fails the start.
    private async Task WaitAetherLockedAsync(long generation, CancellationToken ct)
    {
        var deadline = DateTimeOffset.UtcNow + EngineConstants.SecondaryListenWait;
        while (DateTimeOffset.UtcNow < deadline)
        {
            ThrowIfCoreDied(generation);
            if (_aether == null || _aether.HasExited)
            {
                _log.Incident("aether", ("problem", "died-before-listening"));
                throw new ChainStartException("aether",
                    "Aether ended before its entry listened");
            }
            if (await WaitForPortAsync(
                    EngineConstants.AetherListenPort,
                    TimeSpan.FromMilliseconds(250), ct).ConfigureAwait(false))
            {
                return;
            }
        }
        ThrowIfCoreDied(generation);
        _log.Incident("aether",
            ("port", EngineConstants.AetherListenPort.ToString()),
            ("problem", "entry-not-listening"));
        throw new ChainStartException("aether",
            $"nothing listens on {EngineConstants.AetherListenPort} after 5s; chain not running");
    }

    /// <summary>Copied from PattN WaitForPortAsync: bounded poll, a connection to itself is no listener.</summary>
    public static async Task<bool> WaitForPortAsync(int port, TimeSpan timeout, CancellationToken ct = default)
    {
        var deadline = DateTimeOffset.UtcNow + timeout;
        var poll = PortPollStart;
        while (DateTimeOffset.UtcNow < deadline)
        {
            ct.ThrowIfCancellationRequested();
            try
            {
                using var client = new TcpClient();
                using var attempt = CancellationTokenSource.CreateLinkedTokenSource(ct);
                attempt.CancelAfter(TimeSpan.FromMilliseconds(250));
                await client.ConnectAsync(IPAddress.Loopback, port, attempt.Token).ConfigureAwait(false);
                if (client.Client.LocalEndPoint is IPEndPoint local && local.Port == port)
                {
                    // Self-connect: the port was free and we took it. Close and keep waiting.
                }
                else
                {
                    return true;
                }
            }
            catch (Exception ex) when (ex is SocketException or OperationCanceledException)
            {
                if (ct.IsCancellationRequested)
                {
                    throw;
                }
            }
            await Task.Delay(poll, ct).ConfigureAwait(false);
            if (poll < PortPollMax)
            {
                poll = TimeSpan.FromMilliseconds(
                    Math.Min(PortPollMax.TotalMilliseconds,
                        poll.TotalMilliseconds * 2));
            }
        }
        return false;
    }

    // Death is watched in every state (M6). A planned stop or swap
    // moves the generation first, so a matching generation in
    // Starting or Running is unplanned: record it for the start or
    // swap in flight, tell subscribers in isolation, and queue the
    // stop behind whatever holds the gate.
    private void WatchDeath(CoreProcess core, string layer, long generation)
    {
        DeathWatch watch;
        lock (_deathLock)
        {
            var standing = layer == "aether" ? _aetherWatch : _xrayWatch;
            if (standing != null && ReferenceEquals(standing.Core, core))
            {
                standing.Generation = generation;
                return;
            }
            watch = new DeathWatch(core, generation);
            if (layer == "aether")
            {
                _aetherWatch = watch;
            }
            else
            {
                _xrayWatch = watch;
            }
        }
        _ = Task.Run(async () =>
        {
            int exitCode;
            try
            {
                exitCode = await core.Exited.ConfigureAwait(false);
            }
            catch (Exception)
            {
                return;
            }
            long watchedGeneration;
            lock (_deathLock)
            {
                watchedGeneration = watch.Generation;
            }
            if (watchedGeneration != Volatile.Read(ref _generation)
                || State is ChainState.Stopping or ChainState.Stopped or ChainState.Failed
                || Volatile.Read(ref _disposed) != 0)
            {
                return;
            }
            lock (_deathLock) { _pendingDeath = (layer, exitCode, watchedGeneration); }
            _log.Incident(layer,
                ("problem", "core-died"),
                ("state", State.ToString()),
                ("exitCode", exitCode.ToString()),
                ("dllNotFound", (exitCode == CoreProcess.DllNotFoundExitCode).ToString()));
            RaiseCoreDied(layer, exitCode);
            if (!TryAcquireGateUse()) return;
            try
            {
                await StopCoreAsync($"core-died:{layer}",
                    watchedGeneration).ConfigureAwait(false);
            }
            finally { ReleaseGateUse(); }
        });
    }

    // One throwing subscriber must not silence the rest or the stop.
    private void RaiseCoreDied(string layer, int exitCode)
    {
        var handlers = CoreDied;
        if (handlers == null)
        {
            return;
        }
        foreach (var handler in handlers.GetInvocationList())
        {
            try
            {
                ((Action<string, int>)handler)(layer, exitCode);
            }
            catch (Exception ex)
            {
                _log.Incident("chain",
                    ("problem", "core-died-handler-threw"),
                    ("error", ex.GetType().Name));
            }
        }
    }

    // Stop order copied: Aether first, then Xray, so egress dies before
    // the inbound that feeds it.
    private async Task StopPairLockedAsync(string initiator)
    {
        // Isolated legs: Aether failing to stop must never
        // leave Xray running beside it, and the reverse.
        try
        {
            await StopOneLockedAsync(isAether: true, initiator)
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log.Incident("chain",
                ("leg", "stop-aether"), ("error", ex.GetType().Name));
        }
        try
        {
            await StopOneLockedAsync(isAether: false, initiator)
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log.Incident("chain",
                ("leg", "stop-xray"), ("error", ex.GetType().Name));
        }
    }

    private async Task StopOneLockedAsync(bool isAether, string initiator)
    {
        var core = isAether ? _aether : _xray;
        if (core == null)
        {
            return;
        }
        if (isAether)
        {
            _aether = null;
        }
        else
        {
            _xray = null;
        }
        var gone = await core.KillAsync(KillWait).ConfigureAwait(false);
        if (gone)
        {
            CoreLeftovers.Delete(isAether ? _folders.AetherPidFile : _folders.XrayPidFile);
        }
        else
        {
            // M6: the pid record stays, naming the orphan for the
            // next start reap instead of forgetting it alive.
            _log.Incident(isAether ? "aether" : "xray",
                ("problem", "kill-timeout"),
                ("pid", core.Id.ToString()),
                ("initiator", initiator),
                ("pidRecord", "kept"));
        }
        try { core.Dispose(); }
        catch (Exception ex)
        {
            _log.Incident(isAether ? "aether" : "xray",
                ("leg", "dispose"), ("error", ex.GetType().Name));
        }
    }

    // chain.json holds the secondary credentials and every exit
    // credential. It lives only while Xray runs from it.
    private void DeleteChainConfig()
    {
        try
        {
            File.Delete(_folders.XrayConfigFile);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _log.Incident("chain",
                ("problem", "chain-config-delete-failed"), ("error", ex.GetType().Name));
        }
    }

    public void Dispose()
    {
        lock (_gateSync)
        {
            if (Volatile.Read(ref _disposed) != 0)
            {
                return;
            }
            // Claim first, under the same lock the Running
            // publish checks: no start can publish after this
            // point, and no new gate user can join.
            Volatile.Write(ref _disposed, 1);
            _gateUsers++;
        }
        // Serialize with Start, Swap and Stop on the gate: a
        // start in flight sees the claim at its next checkpoint
        // or at publish, stops its pair and releases; only then
        // does teardown read the core and job fields, so no
        // core or job created mid-start is missed or orphaned.
        _gate.Wait();
        try
        {
            Interlocked.Increment(ref _generation);
            State = ChainState.Stopped;
            // Synchronous last resort: whole-tree kill, then job
            // close kills anything assigned that survived.
            var aether = _aether;
            var xray = _xray;
            _aether = null;
            _xray = null;
            CurrentAttempt = null;
            InvalidateAetherSpawn();
            CurrentCredentials = null;
            // Isolated legs: one core refusing to die or
            // dispose must not skip the other core, the
            // credential config delete, or the job close
            // that kills whatever survived.
            var aetherGone = true;
            var xrayGone = true;
            try
            {
                aetherGone = aether?.KillAsync(KillWait)
                    .GetAwaiter().GetResult() ?? true;
            }
            catch { aetherGone = false; }
            try
            {
                xrayGone = xray?.KillAsync(KillWait)
                    .GetAwaiter().GetResult() ?? true;
            }
            catch { xrayGone = false; }
            if (aetherGone)
            {
                CoreLeftovers.Delete(_folders.AetherPidFile);
            }
            if (xrayGone)
            {
                CoreLeftovers.Delete(_folders.XrayPidFile);
            }
            try { aether?.Dispose(); } catch { /* job close below */ }
            try { xray?.Dispose(); } catch { /* job close below */ }
            DeleteChainConfig();
            try { _job?.Dispose(); } catch { /* last resort already */ }
            _job = null;
        }
        finally
        {
            _gate.Release();
            // Last user out disposes the gate; a stop still
            // queued wakes, sees disposed, and releases last.
            ReleaseGateUse();
        }
    }
}
