// SPDX-License-Identifier: AGPL-3.0-only
// WayOut.Helper, plan section 5. Small elevated process: TUN core
// spawn, WFP kill switch, status, and the outside witness under
// TUN plus kill switch. Named-pipe IPC, strict whitelist
// (HelperProtocol), no UI, no shell, no arbitrary paths, and no
// network road but that witness: fixed sequential targets in
// Engine Witnesses, bind discovered here, nothing caller named.
// The install permits this exe in WFP for exactly that road.
// The GUI never elevates; this process exists so only these
// operations ever run as admin, and a UAC decline leaves the app
// alive in SOCKS mode.
//
// Why the helper spawns Xray: creating the wintun adapter needs
// admin, and Xray creates it. PattN elevates the whole GUI so its
// Xray inherits admin; WayOut adaptation is this helper owning the
// TUN-mode Xray while Aether and the GUI stay unelevated. Exit
// traffic still chains through Aether on loopback, never direct.
//
// Caller road (overnight flip): the GUI binds this launch with
// a random pipe name, the per-user state root, its own PID and
// its own SID, via command line on the runas road or environment
// when already admin. None of it is secret and no nonce exists:
// the GUI created the pipe (one instance, FirstPipeInstance, ACL
// launching user plus administrators) before prompting, and this
// helper connects as the client. Before reading a single byte
// it verifies the pipe server is exactly that GUI process:
// kernel server PID equals the bound PID, image is the sibling
// WayOut.exe, token SID is the launching user. A squatter who
// recreated the name after the GUI died fails the PID leg and
// this process exits without reading. No binding, no start: a
// helper launched bare exits. The install root is derived from
// this exe's own location, never from the caller. The first
// request must arrive within seconds of connecting or the pipe
// closes. The helper exits when the pipe closes and the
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
using System.Security.Principal;
using Microsoft.Win32.SafeHandles;
using WayOut.Engine;
using WayOut.Windows;

var launch = LaunchBinding.Parse(args);
if (launch is null)
{
    Console.Error.WriteLine(
        "WayOut.Helper: launch binding missing or refused, exiting.");
    return 2;
}
// The launch binding must not ride into the core child's
// environment.
Environment.SetEnvironmentVariable("WAYOUT_HELPER_PIPE", null);
Environment.SetEnvironmentVariable("WAYOUT_HELPER_STATE", null);
Environment.SetEnvironmentVariable("WAYOUT_HELPER_CLIENT_PID", null);
Environment.SetEnvironmentVariable("WAYOUT_HELPER_CLIENT_SID", null);

var state = new HelperState(launch);
// Fast exit when the bound GUI is already gone or is not the
// sibling GUI: a late-approved helper after a cancelled prompt
// must not idle elevated or dial a squatter.
if (!GuiProcessMatches(launch.ClientPid, launch))
{
    Console.Error.WriteLine(
        "WayOut.Helper: bound GUI process not found, exiting.");
    return 4;
}
using var pipe = new NamedPipeClientStream(
    ".", launch.PipeName, PipeDirection.InOut,
    PipeOptions.Asynchronous);
using (var connectCts = new CancellationTokenSource(TimeSpan.FromSeconds(15)))
{
    try
    {
        await pipe.ConnectAsync(connectCts.Token);
    }
    catch (Exception ex) when (ex is OperationCanceledException
        or IOException or TimeoutException)
    {
        Console.Error.WriteLine(
            "WayOut.Helper: no GUI pipe within 15 seconds, exiting.");
        return 3;
    }
}

// Authoritative identity, before reading a single byte: the
// kernel server PID must be the bound GUI, sibling image and
// launching SID beside it. Buffered squatter bytes die unread.
if (!ServerIsGui(pipe, launch))
{
    Console.Error.WriteLine(
        "WayOut.Helper: pipe server is not the bound WayOut GUI, exiting.");
    return 4;
}

// Whatever ends the loop, clean close, dead pipe or an
// unexpected throw out of a handler, the TUN core stops
// and the job closes: an elevated core never outlives
// this process because a finally was skipped. The job
// closes even if StopCore itself throws, since closing
// it is the kill that cannot be argued with.
try
{
    var firstRequestDeadline = DateTimeOffset.UtcNow + TimeSpan.FromSeconds(10);
    var firstRead = true;
    // One buffered reader for the session: chunk reads, the
    // leftover past each newline kept for the next request.
    var reader = new HelperProtocol.BoundedLineReader(pipe);
    while (true)
    {
        string? line;
        try
        {
            using var readCts = firstRead
                ? new CancellationTokenSource(
                    firstRequestDeadline > DateTimeOffset.UtcNow
                        ? firstRequestDeadline - DateTimeOffset.UtcNow
                        : TimeSpan.Zero)
                : null;
            line = await reader.ReadLineAsync(
                readCts?.Token ?? CancellationToken.None);
            firstRead = false;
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
            if (!await WriteReply(pipe, new HelperReply(false, refusal)))
                break;
            continue;
        }

        var reply = await state.HandleAsync(request);
        if (!await WriteReply(pipe, reply)) break;
        if (request.Op == HelperOp.Shutdown && reply.Ok)
        {
            break;
        }
    }
}
finally
{
    try
    {
        state.StopCore();
    }
    finally
    {
        state.DisposeJob();
    }
}
return 0;

static bool ServerIsGui(
    NamedPipeClientStream pipe, LaunchBinding launch)
{
    try
    {
        if (!NativePipe.GetNamedPipeServerProcessId(
                pipe.SafePipeHandle, out var pid) || pid == 0 ||
            pid != (uint)launch.ClientPid)
            return false;
        return GuiProcessMatches(launch.ClientPid, launch);
    }
    catch
    {
        return false;
    }
}

/// <summary>The bound GUI process itself: sibling WayOut.exe
/// image under this helper's install root, token SID equal to
/// the launching user. The elevated helper can read both; any
/// unreadable leg refuses, fail closed.</summary>
static bool GuiProcessMatches(int pid, LaunchBinding launch)
{
    try
    {
        using var gui = Process.GetProcessById(pid);
        using var module = gui.MainModule;
        var image = module?.FileName;
        var expected = Path.Combine(
            launch.Roots.InstallRoot, "WayOut.exe");
        if (image is null || !string.Equals(
                Path.GetFullPath(image), Path.GetFullPath(expected),
                StringComparison.OrdinalIgnoreCase))
            return false;
        // Same-signer leg: the GUI this helper serves carries
        // this helper's exact signing identity, the mirror of
        // the GUI-side road before elevation.
        var selfPath = Environment.ProcessPath;
        if (selfPath is null ||
            !SignerTrust.SameSigner(selfPath, image))
            return false;
        using var process = NativePipe.OpenProcess(
            NativePipe.ProcessQueryLimitedInformation, false, pid);
        if (process.IsInvalid) return false;
        if (!NativePipe.OpenProcessToken(
                process, NativePipe.TokenQuery, out var token))
            return false;
        using (token)
        {
            using var identity = new WindowsIdentity(
                token.DangerousGetHandle());
            var sid = identity.User;
            return sid is not null && sid.Equals(launch.ClientSid);
        }
    }
    catch
    {
        return false;
    }
}

static async Task<bool> WriteReply(Stream pipe, HelperReply reply)
{
    try
    {
        await HelperProtocol.WriteLineAsync(
            pipe, HelperProtocol.Encode(reply));
        return true;
    }
    catch (Exception ex) when (ex is IOException
        or InvalidDataException or ObjectDisposedException)
    {
        // Dead pipe: fall through to StopCore and DisposeJob,
        // never crash top-level with filters standing.
        Console.Error.WriteLine(
            $"WayOut.Helper: pipe write ended: {ex.Message}");
        return false;
    }
}

/// <summary>Everything the GUI bound at launch, validated before
/// connecting. Install root is this exe's folder; the caller
/// cannot widen it. PID and SID are required identity legs, not
/// optional hints.</summary>
sealed record LaunchBinding(
    string PipeName, HelperPathRoots Roots,
    int ClientPid, SecurityIdentifier ClientSid)
{
    public static LaunchBinding? Parse(string[] args)
    {
        string? pipe = Environment.GetEnvironmentVariable("WAYOUT_HELPER_PIPE");
        string? state = Environment.GetEnvironmentVariable("WAYOUT_HELPER_STATE");
        string? pid = Environment.GetEnvironmentVariable("WAYOUT_HELPER_CLIENT_PID");
        string? sid = Environment.GetEnvironmentVariable("WAYOUT_HELPER_CLIENT_SID");
        for (var i = 0; i + 1 < args.Length; i += 2)
        {
            switch (args[i])
            {
                case "--pipe": pipe = args[i + 1]; break;
                case "--state": state = args[i + 1]; break;
                case "--client-pid": pid = args[i + 1]; break;
                case "--client-sid": sid = args[i + 1]; break;
                default: return null;
            }
        }
        if (args.Length % 2 != 0 ||
            !HelperIdentity.IsPipeName(pipe) ||
            state is null || string.IsNullOrEmpty(sid))
        {
            return null;
        }
        if (!HelperProtocol.TryValidateRoot(
                state, out var stateRoot, out _) ||
            !int.TryParse(pid, out var clientPid) || clientPid <= 0)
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
        SecurityIdentifier clientSid;
        try
        {
            clientSid = new SecurityIdentifier(sid);
        }
        catch (ArgumentException)
        {
            return null;
        }
        return new LaunchBinding(
            pipe!,
            new HelperPathRoots(installRoot!, stateRoot!),
            clientPid, clientSid);
    }
}

sealed class HelperState(LaunchBinding launch)
{
    private readonly object _lock = new();
    private HelperSessionState _session = HelperSessionState.Idle;
    private CoreProcess? _tunCore;
    private int? _coreExitCode;
    private IReadOnlyList<ulong> _filterIds = [];
    private readonly Queue<string> _coreOutput = new();
    private const int CoreOutputLines = 50;
    private const int CoreOutputLineChars = 512;
    // Kill-on-close job for the TUN core: helper death in any shape,
    // force-kill and power-loss-adjacent crashes included, closes
    // the last job handle and the OS kills the assigned core with
    // it. An elevated TUN core must never orphan behind a dead
    // helper holding the adapter and routes. Created lazily at the
    // first core start; the core is created suspended, assigned,
    // then resumed (CoreProcess.Start with the job), so no child
    // of it can be born outside the job, and assignment failure
    // terminates it and refuses the start.
    private CoreJobObject? _job;

    public void DisposeJob()
    {
        lock (_lock)
        {
            _job?.Dispose();
            _job = null;
        }
    }

    /// <summary>
    /// Witness ops run outside the state lock: a judgement is up
    /// to about 33 seconds of sequential connects, and core
    /// output and exit notes must not stall behind it. The pipe
    /// loop still serializes requests, so filters cannot fall
    /// mid-judgement; the only concurrent transition is core
    /// death, TunRunning to KillSwitchUp, both witness-allowed.
    /// </summary>
    public async Task<HelperReply> HandleAsync(HelperRequest request)
    {
        if (request.Op is not (HelperOp.OutsideWitness
                or HelperOp.OutsideProbe))
            return Handle(request);
        lock (_lock)
        {
            var (allowed, _, refusal) =
                HelperOrdering.Decide(_session, request.Op);
            if (!allowed)
                return new HelperReply(false, refusal,
                    CorePid: LiveCorePid(), CoreExitCode: _coreExitCode);
        }
        try
        {
            // Binds discovered here from the physical uplink,
            // targets fixed in Engine: the caller names neither.
            var binds = TunVerificationRunner.PhysicalUplinkBinds();
            if (request.Op == HelperOp.OutsideProbe)
            {
                var answered = await Witnesses.ProbeOutsideOnceAsync(binds)
                    .ConfigureAwait(false);
                return new HelperReply(true,
                    answered ? "outside answered" : "outside silent",
                    WitnessState: answered
                        ? OutsideState.Online.ToString()
                        : OutsideState.Unknown.ToString(),
                    WitnessTarget: "",
                    WitnessLatencyMs: -1,
                    WitnessAttempts: answered ? "probe=ok" : "probe=silent");
            }
            var result = await Witnesses.JudgeOutsideAsync(binds)
                .ConfigureAwait(false);
            return new HelperReply(true, "outside judged",
                WitnessState: result.State.ToString(),
                WitnessTarget: result.Target,
                WitnessLatencyMs: result.LatencyMs,
                WitnessAttempts: result.Attempts);
        }
        catch (Exception ex)
        {
            // A witness that throws judges nothing: refusal shape,
            // the client reads Unknown and defers.
            return new HelperReply(false,
                $"{request.Op} failed: {ex.Message}");
        }
    }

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
                    HelperOp.EnsureLanFirewallRule =>
                        EnsureLanFirewallRule(request),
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

    // Narrow Windows Firewall rule pair for LAN guests, COM
    // policy road in LanFirewall. The program path was pinned
    // by protocol validation to the shipped Xray; existence
    // and reparse checks mirror the kill switch install, so a
    // swapped binary never inherits the permit.
    private HelperReply EnsureLanFirewallRule(HelperRequest request)
    {
        // Program path derived here from this exe's own
        // location, never caller supplied: a different admin
        // approving UAC cannot point the rule at their own
        // profile, and no caller can aim it at another binary.
        var helperPath = Environment.ProcessPath;
        if (helperPath is null ||
            !string.Equals(Path.GetFileName(helperPath),
                "WayOut.Helper.exe", StringComparison.OrdinalIgnoreCase))
            return new HelperReply(false,
                "helper path refused: cannot derive the core road");
        var xrayPath = Path.Combine(
            Path.GetDirectoryName(helperPath)!,
            "bin", "xray", "p-xray-p.exe");
        if (!File.Exists(xrayPath))
            return new HelperReply(false,
                "core path refused: file not found");
        if (HasReparseComponent(xrayPath))
            return new HelperReply(false,
                "core path refused: reparse point in path");
        LanFirewall.EnsureRules(
            xrayPath, request.LanListenPort!.Value);
        return new HelperReply(true,
            "LAN firewall rules stand for the guest port");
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
        // This helper's own exe is the one extra app-id permit,
        // for the outside witness road only. Its path comes from
        // this process, never the caller; unknown or reparse
        // refuses the install rather than installing a set whose
        // witness would be blocked into a false dead verdict.
        var helperPath = Environment.ProcessPath;
        // Name-checked too: run under a dotnet host in development
        // this would otherwise permit dotnet.exe itself.
        if (helperPath is null || !File.Exists(helperPath) ||
            !string.Equals(Path.GetFileName(helperPath),
                "WayOut.Helper.exe", StringComparison.OrdinalIgnoreCase) ||
            HasReparseComponent(helperPath))
        {
            return new HelperReply(false,
                "helper path refused: cannot permit the witness road");
        }
        // Blocking hold: installing over an existing set replaces it
        // only after the new set is up, so reload never fails open.
        // Old filters are removed filter-only; the provider the new
        // set references is never torn down under it.
        // LAN guest road from the validated request pair, app
        // path pinned here to the shipped Xray, never caller
        // supplied beyond the already-pinned core path.
        LanListenRoad? lan = null;
        if (request.LanListenPort is { } lanPort &&
            !LanListenRoad.TryCreate(request.XrayPath!, lanPort,
                request.LanListenAddress, out lan, out var lanRefusal))
        {
            return new HelperReply(false, lanRefusal);
        }
        var spec = KillSwitchSpec.ForChain(
            request.XrayPath!, request.AetherPath!, helperPath,
            discovered, lan);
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
        WfpKillSwitch.RemoveProvider();
        _filterIds = [];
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
        // Only the pinned core name may run elevated, and only a
        // config of exactly the built shape: a planted exe or a
        // caller-shaped config in the state folder is refused.
        if (!string.Equals(
                Path.GetFileName(request.XrayPath ?? ""),
                "p-xray-p.exe", StringComparison.OrdinalIgnoreCase))
            return new HelperReply(false,
                "TUN core path refused: not the pinned core name");
        if (!File.Exists(request.XrayPath) || !File.Exists(request.ConfigPath))
        {
            return new HelperReply(false, "TUN core path refused: file not found");
        }
        if (HasReparseComponent(request.XrayPath!))
        {
            return new HelperReply(false,
                "TUN core path refused: reparse point in core path");
        }
        if (HasReparseComponent(request.ConfigPath!))
        {
            return new HelperReply(false,
                "TUN core path refused: reparse point in config path");
        }
        try
        {
            ChainConfig.ValidateBuiltShape(
                File.ReadAllText(request.ConfigPath!));
        }
        catch (Exception ex)
        {
            return new HelperReply(false,
                $"TUN config refused: {ex.Message}");
        }
        // PattN CoreManager/WindowsUtils.RemoveTunDevice copied:
        // remove stale xray_tun device before TUN start, pnputil
        // GUID is MD5 of device name, no-such-device ignored.
        RemoveStaleTunDevice();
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
        startInfo.Environment["XRAY_LOCATION_ASSET"] =
            launch.Roots.StateRoot;
        foreach (var key in startInfo.Environment.Keys
                     .Where(k => k.StartsWith("WAYOUT_HELPER_",
                         StringComparison.Ordinal))
                     .ToList())
        {
            startInfo.Environment.Remove(key);
        }
        // Created suspended, assigned to the kill-on-close job,
        // then resumed inside CoreProcess.Start: no child of the
        // TUN core can be born outside the job, and assignment
        // failure terminates it and throws, a start failure.
        _job ??= CoreJobObject.Create();
        // Null off Windows only; the helper is Windows-only, so a
        // null job here is a refusal, not a silent unguarded core.
        if (_job is null)
            return new HelperReply(false,
                "job object unavailable; refusing an unguarded TUN core");
        CoreProcess core;
        try
        {
            core = CoreProcess.Start(startInfo, NoteCoreOutput, _job);
        }
        catch (Exception ex)
        {
            return new HelperReply(false,
                $"TUN core start failed, core not running: {ex.Message}");
        }
        if (_tunCore is { HasExited: true } dead)
            dead.Dispose();
        _tunCore = core;
        _coreExitCode = null;
        _coreOutput.Clear();
        _ = core.Exited.ContinueWith(
            _ => NoteCoreExit(core), TaskScheduler.Default);
        // Early-death check: a bad config dies in milliseconds, and
        // the GUI should hear that now, not at verification time.
        if (core.WaitForExit(TimeSpan.FromMilliseconds(250)))
        {
            // Bounded drain so the last core line can land.
            try { core.Exited.Wait(TimeSpan.FromMilliseconds(250)); }
            catch (AggregateException) { /* exit code below decides */ }
            _coreExitCode = core.ExitCode;
            var last = _coreOutput.Count > 0 ? _coreOutput.Last() : "";
            return new HelperReply(false,
                $"TUN core exited at once, code {_coreExitCode}: {last}",
                CoreExitCode: _coreExitCode);
        }
        return new HelperReply(true, "TUN core started", CorePid: core.Id);
    }

    private static void RemoveStaleTunDevice()
    {
        try
        {
            var hash = System.Security.Cryptography.MD5.HashData(
                System.Text.Encoding.UTF8.GetBytes("xray_tun"));
            var guid = new Guid(hash);
            var psi = new ProcessStartInfo
            {
                FileName = "pnputil.exe",
                UseShellExecute = false,
                CreateNoWindow = true,
            };
            psi.ArgumentList.Add("/remove-device");
            psi.ArgumentList.Add($@"SWD\Wintun\{{{guid}}}");
            using var proc = Process.Start(psi);
            proc?.WaitForExit(5000);
        }
        catch { /* PattN logs and continues; core start decides */ }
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

    private void NoteCoreExit(CoreProcess core)
    {
        lock (_lock)
        {
            // A replaced core's late exit never names the standing
            // core's state.
            if (!ReferenceEquals(_tunCore, core))
                return;
            _coreExitCode = core.ExitCode;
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
        CoreProcess? core;
        lock (_lock)
        {
            core = _tunCore;
        }
        if (core is null)
        {
            return true;
        }
        // Whole-tree kill, bounded, twice: the same discipline
        // the GUI cores get. Synchronous here because the pipe
        // loop is serial and shutdown must know; the wait is on
        // the process handle, never on the output pumps.
        var confirmed = core.HasExited ||
            core.KillAsync(TimeSpan.FromSeconds(5))
                .GetAwaiter().GetResult() ||
            core.KillAsync(TimeSpan.FromSeconds(5))
                .GetAwaiter().GetResult();
        if (confirmed)
        {
            lock (_lock)
            {
                _coreExitCode = core.ExitCode;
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

static class NativePipe
{
    public const uint ProcessQueryLimitedInformation = 0x1000;
    public const uint TokenQuery = 0x0008;

    [System.Runtime.InteropServices.DllImport(
        "kernel32.dll", SetLastError = true)]
    public static extern bool GetNamedPipeServerProcessId(
        SafePipeHandle pipe, out uint serverProcessId);

    [System.Runtime.InteropServices.DllImport(
        "kernel32.dll", SetLastError = true)]
    public static extern SafeProcessHandle OpenProcess(
        uint desiredAccess, bool inheritHandle, int processId);

    [System.Runtime.InteropServices.DllImport(
        "advapi32.dll", SetLastError = true)]
    public static extern bool OpenProcessToken(
        SafeProcessHandle processHandle, uint desiredAccess,
        out SafeAccessTokenHandle tokenHandle);
}
