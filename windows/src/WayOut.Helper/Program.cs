// WayOut.Helper, plan section 5. Small elevated process: TUN core
// spawn, WFP kill switch, status. Named-pipe IPC, strict whitelist
// (HelperProtocol), no UI, no network, no shell, no arbitrary
// paths. The GUI never elevates; this process exists so only these
// operations ever run as admin, and a UAC decline leaves the app
// alive in SOCKS mode.
//
// Why the helper spawns Xray: creating the wintun adapter needs
// admin, and Xray creates it. PattN elevates the whole GUI so its
// Xray inherits admin; WayOut adaptation is this helper owning the
// TUN-mode Xray while Aether and the GUI stay unelevated. Exit
// traffic still chains through Aether on loopback, never direct.
//
// Caller road (M6): the GUI binds this launch with a nonce, a
// random pipe name, the per-user state root and its own SID, via
// command line on the runas road or environment when already
// admin. No binding, no start: a helper launched bare exits. The
// install root is derived from this exe's own location, never
// from the caller. The pipe ACL grants the launching user plus
// administrators, one client, first instance only. The client
// must pass the HMAC handshake within seconds of connecting or
// the pipe closes. The helper exits when the pipe closes and the
// TUN core is stopped, or on Shutdown. Kill-switch filters are
// persistent WFP objects: helper death does not fail open, the
// GUI recovery sweep removes them by provider enumeration.
//
// Ordering is a state machine (HelperOrdering): filters before
// core, core stopped before filters fall or shutdown. Core stdout
// and stderr are drained into a bounded ring so a chatty core can
// never deadlock on a full pipe, and core exit is monitored so
// Status names the death instead of reporting a stale PID.
//
// Not yet proven: nothing here has compiled or run on Windows.

using System.Diagnostics;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Principal;
using WayOut.Windows;

var launch = LaunchBinding.Parse(args);
if (launch is null)
{
    Console.Error.WriteLine(
        "WayOut.Helper: launch binding missing or refused, exiting.");
    return 2;
}
// The nonce must not ride into the core child's environment.
Environment.SetEnvironmentVariable("WAYOUT_HELPER_NONCE", null);
Environment.SetEnvironmentVariable("WAYOUT_HELPER_PIPE", null);
Environment.SetEnvironmentVariable("WAYOUT_HELPER_STATE", null);
Environment.SetEnvironmentVariable("WAYOUT_HELPER_CLIENT_SID", null);

var state = new HelperState(launch);
using var pipe = CreatePipe(launch);
using (var connectCts = new CancellationTokenSource(TimeSpan.FromSeconds(30)))
{
    try
    {
        await pipe.WaitForConnectionAsync(connectCts.Token);
    }
    catch (OperationCanceledException)
    {
        Console.Error.WriteLine(
            "WayOut.Helper: no client within 30 seconds, exiting.");
        return 3;
    }
}

var handshakeDeadline = DateTimeOffset.UtcNow + TimeSpan.FromSeconds(10);
var authenticated = false;
string? serverChallenge = null;
while (true)
{
    string? line;
    try
    {
        using var readCts = authenticated
            ? null
            : new CancellationTokenSource(
                handshakeDeadline > DateTimeOffset.UtcNow
                    ? handshakeDeadline - DateTimeOffset.UtcNow
                    : TimeSpan.Zero);
        line = await HelperProtocol.ReadBoundedLineAsync(
            pipe, readCts?.Token ?? CancellationToken.None);
    }
    catch (Exception ex) when (ex is InvalidDataException or IOException
        or OperationCanceledException)
    {
        Console.Error.WriteLine($"WayOut.Helper: pipe read ended: {ex.Message}");
        break;
    }
    if (line is null)
    {
        break;
    }
    if (!HelperProtocol.TryParse(line, launch.Roots, out var request, out var refusal))
    {
        await WriteReply(pipe, new HelperReply(false, refusal));
        continue;
    }

    if (!authenticated)
    {
        // Handshake gate: Hello earns a challenge, Authenticate
        // with the right proof opens the session, everything else
        // is refused and a wrong proof closes the pipe.
        if (request.Op == HelperOp.Hello && serverChallenge is null)
        {
            serverChallenge = HelperAuth.NewChallenge();
            await WriteReply(pipe, new HelperReply(
                true, "hello",
                Challenge: serverChallenge,
                Proof: HelperAuth.Proof(
                    launch.Nonce, "helper", request.Challenge!)));
            continue;
        }
        if (request.Op == HelperOp.Authenticate &&
            serverChallenge is not null &&
            HelperAuth.Verify(
                launch.Nonce, "client", serverChallenge, request.Proof))
        {
            authenticated = true;
            await WriteReply(pipe, new HelperReply(true, "authenticated"));
            continue;
        }
        await WriteReply(pipe, new HelperReply(
            false, "not authenticated"));
        break;
    }

    if (request.Op is HelperOp.Hello or HelperOp.Authenticate)
    {
        await WriteReply(pipe, new HelperReply(false, "already authenticated"));
        continue;
    }
    var reply = state.Handle(request);
    await WriteReply(pipe, reply);
    if (request.Op == HelperOp.Shutdown && reply.Ok)
    {
        break;
    }
}

state.StopCore();
return 0;

static async Task WriteReply(NamedPipeServerStream pipe, HelperReply reply) =>
    await HelperProtocol.WriteLineAsync(pipe, HelperProtocol.Encode(reply));

static NamedPipeServerStream CreatePipe(LaunchBinding launch)
{
    // ACL: the launching GUI user (bound at launch, so a different
    // admin account at the UAC prompt does not lock the GUI out)
    // plus administrators.
    var security = new PipeSecurity();
    if (launch.ClientSid is not null)
    {
        security.AddAccessRule(new PipeAccessRule(
            launch.ClientSid, PipeAccessRights.ReadWrite,
            AccessControlType.Allow));
    }
    var user = WindowsIdentity.GetCurrent().User;
    if (user is not null && user != launch.ClientSid)
    {
        security.AddAccessRule(new PipeAccessRule(
            user, PipeAccessRights.ReadWrite, AccessControlType.Allow));
    }
    security.AddAccessRule(new PipeAccessRule(
        new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null),
        PipeAccessRights.FullControl, AccessControlType.Allow));
    return NamedPipeServerStreamAcl.Create(
        launch.PipeName, PipeDirection.InOut, 1,
        PipeTransmissionMode.Byte,
        PipeOptions.Asynchronous | PipeOptions.FirstPipeInstance,
        0, 0, security);
}

/// <summary>Everything the GUI bound at launch, validated before
/// the pipe exists. Install root is this exe's folder; the caller
/// cannot widen it.</summary>
sealed record LaunchBinding(
    string Nonce, string PipeName, HelperPathRoots Roots,
    SecurityIdentifier? ClientSid)
{
    public static LaunchBinding? Parse(string[] args)
    {
        string? nonce = Environment.GetEnvironmentVariable("WAYOUT_HELPER_NONCE");
        string? pipe = Environment.GetEnvironmentVariable("WAYOUT_HELPER_PIPE");
        string? state = Environment.GetEnvironmentVariable("WAYOUT_HELPER_STATE");
        string? sid = Environment.GetEnvironmentVariable("WAYOUT_HELPER_CLIENT_SID");
        for (var i = 0; i + 1 < args.Length; i += 2)
        {
            switch (args[i])
            {
                case "--nonce": nonce = args[i + 1]; break;
                case "--pipe": pipe = args[i + 1]; break;
                case "--state": state = args[i + 1]; break;
                case "--client-sid": sid = args[i + 1]; break;
                default: return null;
            }
        }
        if (args.Length % 2 != 0 ||
            !HelperAuth.IsNonce(nonce) ||
            !HelperAuth.IsPipeName(pipe) ||
            state is null ||
            !HelperProtocol.TryValidateRoot(state, out var stateRoot, out _))
        {
            return null;
        }
        var installDir = Path.GetDirectoryName(
            Environment.ProcessPath ?? AppContext.BaseDirectory);
        if (installDir is null ||
            !HelperProtocol.TryValidateRoot(installDir, out var installRoot, out _))
        {
            return null;
        }
        SecurityIdentifier? clientSid = null;
        if (!string.IsNullOrEmpty(sid))
        {
            try
            {
                clientSid = new SecurityIdentifier(sid);
            }
            catch (ArgumentException)
            {
                return null;
            }
        }
        return new LaunchBinding(
            nonce!, pipe!,
            new HelperPathRoots(installRoot!, stateRoot!),
            clientSid);
    }
}

sealed class HelperState(LaunchBinding launch)
{
    private readonly object _lock = new();
    private HelperSessionState _session = HelperSessionState.Idle;
    private Process? _tunCore;
    private int? _coreExitCode;
    private IReadOnlyList<ulong> _filterIds = [];
    private readonly Queue<string> _coreOutput = new();
    private const int CoreOutputLines = 50;
    private const int CoreOutputLineChars = 512;

    public HelperReply Handle(HelperRequest request)
    {
        lock (_lock)
        {
            var (allowed, next, refusal) =
                HelperOrdering.Decide(_session, request.Op);
            if (!allowed)
            {
                return new HelperReply(false, refusal,
                    CorePid: LiveCorePid(), CoreExitCode: _coreExitCode);
            }
            try
            {
                var reply = request.Op switch
                {
                    HelperOp.Ping => new HelperReply(true, "helper ready"),
                    HelperOp.Status => Status(),
                    HelperOp.InstallKillSwitch => InstallKillSwitch(request),
                    HelperOp.RemoveKillSwitch => RemoveKillSwitch(),
                    HelperOp.SweepKillSwitch => SweepKillSwitch(),
                    HelperOp.StartTunCore => StartTunCore(request),
                    HelperOp.StopTunCore => StopTunCore(),
                    HelperOp.Shutdown => Shutdown(),
                    _ => new HelperReply(false, "operation is not on the whitelist"),
                };
                if (reply.Ok)
                {
                    _session = next;
                }
                return reply;
            }
            catch (Exception ex)
            {
                // One plain line back; the GUI narrates the layer.
                // State stays where it was: a failed transition is
                // not a transition.
                return new HelperReply(
                    false, $"{request.Op} failed: {ex.Message}",
                    CorePid: LiveCorePid(), CoreExitCode: _coreExitCode);
            }
        }
    }

    private int? LiveCorePid() =>
        _tunCore is { HasExited: false } ? _tunCore.Id : null;

    private HelperReply Status()
    {
        var last = _coreOutput.Count > 0 ? _coreOutput.Last() : "";
        return new HelperReply(
            true,
            $"state={_session} tunCore={LiveCorePid() ?? 0} " +
            $"coreExit={_coreExitCode?.ToString() ?? "-"} " +
            $"filters={_filterIds.Count} lastCore={last}",
            FilterIds: _filterIds,
            CorePid: LiveCorePid(),
            CoreExitCode: _coreExitCode);
    }

    private HelperReply InstallKillSwitch(HelperRequest request)
    {
        // The LUID is discovered here, never trusted from the
        // caller: a supplied value must match the real adapter, and
        // the discovered value is what gets installed either way.
        var discovered = TunVerificationRunner.AdapterLuid();
        if (request.TunInterfaceLuid is { } claimed &&
            claimed != discovered)
        {
            return new HelperReply(false,
                "interface LUID refused: does not match the TUN adapter");
        }
        if (!File.Exists(request.XrayPath) || !File.Exists(request.AetherPath))
        {
            return new HelperReply(false, "core path refused: file not found");
        }
        if (HasReparseComponent(request.XrayPath!) ||
            HasReparseComponent(request.AetherPath!))
        {
            return new HelperReply(false,
                "core path refused: reparse point in path");
        }
        // Blocking hold: installing over an existing set replaces it
        // only after the new set is up, so reload never fails open.
        // Old filters are removed filter-only; the provider the new
        // set references is never torn down under it.
        var spec = KillSwitchSpec.ForChain(
            request.XrayPath!, request.AetherPath!, discovered);
        var result = WfpKillSwitch.Install(spec);
        var oldIds = _filterIds;
        var kept = new List<ulong>(result.FilterIds);
        kept.AddRange(result.StaleNotRemoved);
        string? removalError = result.StaleRemovalError;
        if (oldIds.Count > 0)
        {
            try
            {
                WfpKillSwitch.RemoveFilters(oldIds);
            }
            catch (Exception ex)
            {
                kept.AddRange(oldIds);
                removalError = ex.Message;
            }
        }
        _filterIds = kept.Distinct().ToList();
        return removalError is null
            ? new HelperReply(true, "kill switch up", FilterIds: _filterIds)
            : new HelperReply(true,
                $"kill switch up, warning: old filters not all removed: {removalError}",
                FilterIds: _filterIds);
    }

    private HelperReply RemoveKillSwitch()
    {
        // Throws on any filter that stays; Handle keeps the state
        // and the IDs, so the caller can retry instead of believing
        // the block is gone.
        WfpKillSwitch.RemoveFilters(_filterIds);
        _filterIds = [];
        WfpKillSwitch.RemoveProvider();
        return new HelperReply(true, "kill switch removed");
    }

    private HelperReply SweepKillSwitch()
    {
        var found = WfpKillSwitch.SweepPersistent();
        _filterIds = [];
        return new HelperReply(true, $"kill switch swept, {found} filters removed");
    }

    private HelperReply StartTunCore(HelperRequest request)
    {
        if (!File.Exists(request.XrayPath) || !File.Exists(request.ConfigPath))
        {
            return new HelperReply(false, "TUN core path refused: file not found");
        }
        if (HasReparseComponent(request.XrayPath!) ||
            HasReparseComponent(request.ConfigPath!))
        {
            return new HelperReply(false,
                "TUN core path refused: reparse point in path");
        }
        // Spawn discipline copied from PattN: ArgumentList, no shell,
        // stdin closed. Paths were whitelist-checked already.
        var startInfo = new ProcessStartInfo
        {
            FileName = request.XrayPath,
            WorkingDirectory = launch.Roots.InstallRoot,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        startInfo.ArgumentList.Add("run");
        startInfo.ArgumentList.Add("-c");
        startInfo.ArgumentList.Add(request.ConfigPath!);
        startInfo.Environment["NO_COLOR"] = "1";
        foreach (var key in startInfo.Environment.Keys
                     .Where(k => k.StartsWith("WAYOUT_HELPER_",
                         StringComparison.Ordinal))
                     .ToList())
        {
            startInfo.Environment.Remove(key);
        }
        var core = Process.Start(startInfo)
            ?? throw new InvalidOperationException("Xray did not start");
        _tunCore = core;
        _coreExitCode = null;
        _coreOutput.Clear();
        core.EnableRaisingEvents = true;
        core.OutputDataReceived += (_, e) => NoteCoreOutput(e.Data);
        core.ErrorDataReceived += (_, e) => NoteCoreOutput(e.Data);
        core.Exited += (_, _) => NoteCoreExit(core);
        core.BeginOutputReadLine();
        core.BeginErrorReadLine();
        core.StandardInput.Close();
        // Early-death check: a bad config dies in milliseconds, and
        // the GUI should hear that now, not at verification time.
        if (core.WaitForExit(250))
        {
            _coreExitCode = core.ExitCode;
            var last = _coreOutput.Count > 0 ? _coreOutput.Last() : "";
            return new HelperReply(false,
                $"TUN core exited at once, code {_coreExitCode}: {last}",
                CoreExitCode: _coreExitCode);
        }
        return new HelperReply(true, "TUN core started", CorePid: core.Id);
    }

    private void NoteCoreOutput(string? line)
    {
        if (line is null)
        {
            return;
        }
        lock (_lock)
        {
            _coreOutput.Enqueue(line.Length > CoreOutputLineChars
                ? line[..CoreOutputLineChars]
                : line);
            while (_coreOutput.Count > CoreOutputLines)
            {
                _coreOutput.Dequeue();
            }
        }
    }

    private void NoteCoreExit(Process core)
    {
        lock (_lock)
        {
            try
            {
                _coreExitCode = core.ExitCode;
            }
            catch (InvalidOperationException)
            {
                _coreExitCode = null;
            }
            _session = HelperOrdering.OnCoreExit(_session);
        }
    }

    private HelperReply StopTunCore()
    {
        var confirmed = StopCore();
        return confirmed
            ? new HelperReply(true, "TUN core stopped",
                CoreExitCode: _coreExitCode)
            : new HelperReply(false,
                "TUN core kill not confirmed, process may still run",
                CorePid: LiveCorePid());
    }

    private HelperReply Shutdown()
    {
        // Filters stay: only clean disconnect (RemoveKillSwitch
        // first) or the GUI sweep removes them. Shutdown alone
        // never fails open.
        return new HelperReply(true, "helper shutting down");
    }

    /// <summary>Kill and confirm. Returns true only when the core
    /// is known dead; an unconfirmed kill is reported, never
    /// assumed.</summary>
    public bool StopCore()
    {
        Process? core;
        lock (_lock)
        {
            core = _tunCore;
        }
        if (core is null)
        {
            return true;
        }
        var confirmed = core.HasExited;
        if (!confirmed)
        {
            try
            {
                core.Kill(entireProcessTree: true);
                confirmed = core.WaitForExit(5000);
                if (!confirmed)
                {
                    core.Kill(entireProcessTree: true);
                    confirmed = core.WaitForExit(5000);
                }
            }
            catch (InvalidOperationException)
            {
                confirmed = core.HasExited;
            }
        }
        if (confirmed)
        {
            lock (_lock)
            {
                try
                {
                    _coreExitCode = core.ExitCode;
                }
                catch (InvalidOperationException)
                {
                }
                if (ReferenceEquals(_tunCore, core))
                {
                    _tunCore = null;
                }
                _session = HelperOrdering.OnCoreExit(_session);
            }
            core.Dispose();
        }
        return confirmed;
    }

    /// <summary>A junction or symlink inside the roots could point
    /// the elevated spawn outside them. Any reparse component in
    /// the path refuses; legitimate installs are plain folders.</summary>
    private static bool HasReparseComponent(string path)
    {
        var current = path;
        while (current is not null && current.Length > 3)
        {
            try
            {
                if ((File.GetAttributes(current) &
                     FileAttributes.ReparsePoint) != 0)
                {
                    return true;
                }
            }
            catch (Exception ex) when (ex is IOException
                or UnauthorizedAccessException)
            {
                return true;
            }
            current = Path.GetDirectoryName(current);
        }
        return false;
    }
}
