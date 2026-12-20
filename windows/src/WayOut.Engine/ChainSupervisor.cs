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

public sealed class ChainStartException(string layer, string message) : Exception(message)
{
    /// <summary>The layer that failed: preflight, xray, secondary, aether, job.</summary>
    public string Layer { get; } = layer;
}

public sealed class ChainSupervisor : IDisposable
{
    private static readonly TimeSpan KillWait = TimeSpan.FromSeconds(3);
    private static readonly TimeSpan PortPoll = TimeSpan.FromMilliseconds(100);

    private readonly EngineFolders _folders;
    private readonly DecisiveLog _log;
    private readonly SemaphoreSlim _gate = new(1, 1);
    private CoreJobObject? _job;
    private CoreProcess? _xray;
    private CoreProcess? _aether;
    private long _generation;
    private int _disposed;
    private int _state = (int)ChainState.Stopped;
    private readonly object _deathLock = new();
    private (string Layer, int ExitCode, long Generation)? _pendingDeath;

    public ChainSupervisor(EngineFolders folders, DecisiveLog log)
    {
        _folders = folders;
        _log = log;
    }

    public ChainState State
    {
        get => (ChainState)Volatile.Read(ref _state);
        private set => Volatile.Write(ref _state, (int)value);
    }

    /// <summary>The entry attempt the running Aether was spawned with, if any.</summary>
    public EntryAttempt? CurrentAttempt { get; private set; }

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
            State = ChainState.Starting;
            try
            {
                await StopPairLockedAsync("restart").ConfigureAwait(false);
                ReapLeftovers();
                ThrowIfDisposed();
                RequirePortFree(EngineConstants.SecondaryPort, "secondary", checkUdp: true);
                RequirePortFree(EngineConstants.AetherListenPort, "aether", checkUdp: false);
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
                CurrentCredentials = null;
                await StopPairLockedAsync("start-failed").ConfigureAwait(false);
                DeleteChainConfig();
                throw;
            }
            CurrentAttempt = attempt;
            CurrentCredentials = credentials;
            State = ChainState.Running;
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
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            ThrowIfDisposed();
            if (State != ChainState.Running || _aether == null || _aether.HasExited)
            {
                throw new ChainStartException("xray", "swap needs a running chain");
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
            }
            catch
            {
                State = ChainState.Failed;
                CurrentAttempt = null;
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
        if (Volatile.Read(ref _disposed) != 0)
        {
            return;
        }
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            // A death stop queued behind a failed start or swap finds
            // the pair already stopped and Failed standing; it must
            // not overwrite that verdict with Stopped.
            if (initiator.StartsWith("core-died:", StringComparison.Ordinal)
                && State != ChainState.Running)
            {
                return;
            }
            Interlocked.Increment(ref _generation);
            State = ChainState.Stopping;
            await StopPairLockedAsync(initiator).ConfigureAwait(false);
            DeleteChainConfig();
            CurrentAttempt = null;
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
                $"{death.Layer} core died during start or swap, exit code {death.ExitCode}");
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
        try
        {
            _xray = CoreProcess.Start(
                CoreProcess.XrayStartInfo(_folders, _folders.XrayConfigFile),
                line => _log.Info("xray", line));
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
        try
        {
            _aether = CoreProcess.Start(
                CoreProcess.AetherStartInfo(_folders, through),
                line => _log.Info("aether", line));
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

    private void AssignJobLocked(CoreProcess core, string layer)
    {
        if (_job == null)
        {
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
            throw new ChainStartException("xray", "Xray ended before the secondary inbound listened");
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
            await Task.Delay(PortPoll, ct).ConfigureAwait(false);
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
            if (generation != Volatile.Read(ref _generation)
                || State is ChainState.Stopping or ChainState.Stopped or ChainState.Failed
                || Volatile.Read(ref _disposed) != 0)
            {
                return;
            }
            lock (_deathLock) { _pendingDeath = (layer, exitCode, generation); }
            _log.Incident(layer,
                ("problem", "core-died"),
                ("state", State.ToString()),
                ("exitCode", exitCode.ToString()),
                ("dllNotFound", (exitCode == CoreProcess.DllNotFoundExitCode).ToString()));
            RaiseCoreDied(layer, exitCode);
            await StopAsync($"core-died:{layer}").ConfigureAwait(false);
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
        await StopOneLockedAsync(isAether: true, initiator).ConfigureAwait(false);
        await StopOneLockedAsync(isAether: false, initiator).ConfigureAwait(false);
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
        core.Dispose();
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
        if (Interlocked.Exchange(ref _disposed, 1) != 0)
        {
            return;
        }
        Interlocked.Increment(ref _generation);
        State = ChainState.Stopped;
        // Synchronous last resort: whole-tree kill, then job close
        // kills anything assigned that survived. A start or swap in
        // flight sees the disposed flag at its next checkpoint and
        // stops its pair; the gate is disposed only when free, so a
        // racing release never throws.
        var aether = _aether;
        var xray = _xray;
        _aether = null;
        _xray = null;
        CurrentAttempt = null;
        CurrentCredentials = null;
        var aetherGone = aether?.KillAsync(KillWait).GetAwaiter().GetResult() ?? true;
        var xrayGone = xray?.KillAsync(KillWait).GetAwaiter().GetResult() ?? true;
        if (aetherGone)
        {
            CoreLeftovers.Delete(_folders.AetherPidFile);
        }
        if (xrayGone)
        {
            CoreLeftovers.Delete(_folders.XrayPidFile);
        }
        aether?.Dispose();
        xray?.Dispose();
        DeleteChainConfig();
        _job?.Dispose();
        _job = null;
        if (_gate.Wait(0))
        {
            _gate.Release();
            _gate.Dispose();
        }
    }
}
