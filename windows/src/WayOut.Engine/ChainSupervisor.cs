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
    private bool _disposed;

    public ChainSupervisor(EngineFolders folders, DecisiveLog log)
    {
        _folders = folders;
        _log = log;
    }

    public ChainState State { get; private set; } = ChainState.Stopped;

    /// <summary>Raised when a core dies unplanned; both cores are already being stopped.</summary>
    public event Action<string, int>? CoreDied;

    /// <summary>
    /// Starts the pair fail-closed. Preflight first: a missing or
    /// unrunnable core aborts without touching cores that already run,
    /// so a bad reload cannot kill a working chain.
    /// </summary>
    public async Task StartAsync(
        string xrayConfigJson,
        IReadOnlyList<string> aetherArguments,
        CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            Preflight();
            var generation = ++_generation;
            State = ChainState.Starting;
            await StopPairLockedAsync("restart").ConfigureAwait(false);
            ReapLeftovers();
            try
            {
                _job ??= CoreJobObject.Create();
                StartXrayLocked(xrayConfigJson, generation);
                await WaitSecondaryLockedAsync(generation, ct).ConfigureAwait(false);
                StartAetherLocked(aetherArguments, generation);
            }
            catch
            {
                State = ChainState.Failed;
                await StopPairLockedAsync("start-failed").ConfigureAwait(false);
                throw;
            }
            State = ChainState.Running;
            _log.Info("chain", "running: xray up, secondary listening, aether up");
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>
    /// Swaps the Xray config under a running Aether, selection test
    /// config to serving config. Local SOCKS is down during the swap and
    /// nothing leaks: user apps point at the local inbound, which is
    /// gone, and Aether alone serves nobody. Failure stops both.
    /// </summary>
    public async Task SwapXrayAsync(string xrayConfigJson, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (State != ChainState.Running || _aether == null || _aether.HasExited)
            {
                throw new ChainStartException("xray", "swap needs a running chain");
            }
            var generation = ++_generation;
            await StopOneLockedAsync(isAether: false, "swap").ConfigureAwait(false);
            try
            {
                StartXrayLocked(xrayConfigJson, generation);
                await WaitSecondaryLockedAsync(generation, ct).ConfigureAwait(false);
                WatchDeath(_aether, "aether", generation);
            }
            catch
            {
                State = ChainState.Failed;
                await StopPairLockedAsync("swap-failed").ConfigureAwait(false);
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
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            _generation++;
            State = ChainState.Stopping;
            await StopPairLockedAsync(initiator).ConfigureAwait(false);
            State = ChainState.Stopped;
            _log.Info("chain", $"stopped initiator={initiator}");
        }
        finally
        {
            _gate.Release();
        }
    }

    private void Preflight()
    {
        if (!EngineFolders.IsRunnable(_folders.AetherFile))
        {
            _log.Incident("preflight", ("core", "aether"), ("problem", "missing-or-unrunnable"));
            throw new ChainStartException("preflight",
                $"Aether core missing or unrunnable at {_folders.AetherFile}; running cores untouched");
        }
        if (!EngineFolders.IsRunnable(_folders.XrayFile))
        {
            _log.Incident("preflight", ("core", "xray"), ("problem", "missing-or-unrunnable"));
            throw new ChainStartException("preflight",
                $"Xray core missing or unrunnable at {_folders.XrayFile}; running cores untouched");
        }
    }

    private void ReapLeftovers()
    {
        CoreLeftovers.Reap(_folders.AetherPidFile, _folders.AetherFile, _log,
            pid => _aether?.Id == pid);
        CoreLeftovers.Reap(_folders.XrayPidFile, _folders.XrayFile, _log,
            pid => _xray?.Id == pid);
    }

    private void StartXrayLocked(string configJson, long generation)
    {
        Directory.CreateDirectory(_folders.StateDir);
        File.WriteAllText(_folders.XrayConfigFile, configJson);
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

    private void StartAetherLocked(IReadOnlyList<string> arguments, long generation)
    {
        var through = AetherArguments.ThroughSecondary(arguments);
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

    private void WatchDeath(CoreProcess core, string layer, long generation)
    {
        _ = Task.Run(async () =>
        {
            var exitCode = await core.Exited.ConfigureAwait(false);
            if (generation != _generation || State != ChainState.Running)
            {
                return; // Planned stop or swap of an older generation.
            }
            _log.Incident(layer,
                ("problem", "core-died"),
                ("exitCode", exitCode.ToString()),
                ("dllNotFound", (exitCode == CoreProcess.DllNotFoundExitCode).ToString()));
            CoreDied?.Invoke(layer, exitCode);
            await StopAsync($"core-died:{layer}").ConfigureAwait(false);
        });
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
        if (!gone)
        {
            _log.Incident(isAether ? "aether" : "xray",
                ("problem", "kill-timeout"), ("initiator", initiator));
        }
        CoreLeftovers.Delete(isAether ? _folders.AetherPidFile : _folders.XrayPidFile);
        core.Dispose();
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }
        _disposed = true;
        _generation++;
        // Synchronous last resort: whole-tree kill, then job close kills
        // anything assigned that survived.
        _aether?.KillAsync(KillWait).GetAwaiter().GetResult();
        _xray?.KillAsync(KillWait).GetAwaiter().GetResult();
        _aether?.Dispose();
        _xray?.Dispose();
        _job?.Dispose();
        _gate.Dispose();
    }
}
