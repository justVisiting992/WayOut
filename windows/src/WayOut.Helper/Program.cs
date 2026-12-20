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
// Caller road: pipe ACL grants the interactive user who launched
// us; one client at a time; the helper exits when the pipe closes
// and the TUN core is stopped, or on Shutdown. Kill-switch filters
// are persistent WFP objects: helper death does not fail open, the
// GUI recovery sweep removes them by recorded ID.
//
// Not yet proven: nothing here has compiled or run on Windows.

using System.Diagnostics;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Principal;
using WayOut.Windows;

var state = new HelperState();
using var pipe = CreatePipe();
await pipe.WaitForConnectionAsync();
using var reader = new StreamReader(pipe);
using var writer = new StreamWriter(pipe) { AutoFlush = true };

while (await reader.ReadLineAsync() is { } line)
{
    if (!HelperProtocol.TryParse(line, out var request, out var refusal))
    {
        await writer.WriteLineAsync(
            HelperProtocol.Encode(new HelperReply(false, refusal)));
        continue;
    }
    var reply = state.Handle(request);
    await writer.WriteLineAsync(HelperProtocol.Encode(reply));
    if (request.Op == HelperOp.Shutdown)
    {
        break;
    }
}

state.StopCore();
return 0;

static NamedPipeServerStream CreatePipe()
{
    // ACL: the launching user plus administrators. The GUI resolves
    // state per-user before asking, so the pipe never carries a
    // different account's paths into an admin process unexamined:
    // HelperProtocol still refuses non-absolute or shell-shaped
    // paths on every request.
    var security = new PipeSecurity();
    var user = WindowsIdentity.GetCurrent().User;
    if (user is not null)
    {
        security.AddAccessRule(new PipeAccessRule(
            user, PipeAccessRights.ReadWrite, AccessControlType.Allow));
    }
    security.AddAccessRule(new PipeAccessRule(
        new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null),
        PipeAccessRights.FullControl, AccessControlType.Allow));
    return NamedPipeServerStreamAcl.Create(
        HelperProtocol.PipeName, PipeDirection.InOut, 1,
        PipeTransmissionMode.Byte, PipeOptions.Asynchronous,
        0, 0, security);
}

sealed class HelperState
{
    private Process? _tunCore;
    private IReadOnlyList<ulong> _filterIds = [];

    public HelperReply Handle(HelperRequest request)
    {
        try
        {
            return request.Op switch
            {
                HelperOp.Ping => new HelperReply(true, "helper ready"),
                HelperOp.Status => new HelperReply(true,
                    $"tunCore={(_tunCore is { HasExited: false } ? _tunCore.Id : 0)} " +
                    $"filters={_filterIds.Count}"),
                HelperOp.InstallKillSwitch => InstallKillSwitch(request),
                HelperOp.RemoveKillSwitch => RemoveKillSwitch(),
                HelperOp.StartTunCore => StartTunCore(request),
                HelperOp.StopTunCore => StopTunCore(),
                HelperOp.Shutdown => Shutdown(),
                _ => new HelperReply(false, "operation is not on the whitelist"),
            };
        }
        catch (Exception ex)
        {
            // One plain line back; the GUI narrates the layer.
            return new HelperReply(false, $"{request.Op} failed: {ex.Message}");
        }
    }

    private HelperReply InstallKillSwitch(HelperRequest request)
    {
        // Blocking hold: installing over an existing set replaces it
        // only after the new set is up, so reload never fails open.
        var spec = KillSwitchSpec.ForChain(
            request.XrayPath!, request.AetherPath!, request.TunInterfaceLuid);
        var newIds = WfpKillSwitch.Install(spec);
        var oldIds = _filterIds;
        _filterIds = newIds;
        if (oldIds.Count > 0)
        {
            WfpKillSwitch.Remove(oldIds);
        }
        return new HelperReply(true, "kill switch up", FilterIds: _filterIds);
    }

    private HelperReply RemoveKillSwitch()
    {
        WfpKillSwitch.Remove(_filterIds);
        _filterIds = [];
        return new HelperReply(true, "kill switch removed");
    }

    private HelperReply StartTunCore(HelperRequest request)
    {
        if (_tunCore is { HasExited: false })
        {
            return new HelperReply(false, "TUN core already running",
                CorePid: _tunCore.Id);
        }
        // Spawn discipline copied from PattN: ArgumentList, no shell,
        // stdin closed. Config path was whitelist-checked already.
        var startInfo = new ProcessStartInfo
        {
            FileName = request.XrayPath,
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
        _tunCore = Process.Start(startInfo)
            ?? throw new InvalidOperationException("Xray did not start");
        _tunCore.StandardInput.Close();
        return new HelperReply(true, "TUN core started", CorePid: _tunCore.Id);
    }

    private HelperReply StopTunCore()
    {
        StopCore();
        return new HelperReply(true, "TUN core stopped");
    }

    private HelperReply Shutdown()
    {
        StopCore();
        // Filters stay: only clean disconnect (RemoveKillSwitch
        // first) or the GUI sweep removes them. Shutdown alone
        // never fails open.
        return new HelperReply(true, "helper shutting down");
    }

    public void StopCore()
    {
        if (_tunCore is { HasExited: false })
        {
            try
            {
                _tunCore.Kill(entireProcessTree: true);
                _tunCore.WaitForExit(5000);
            }
            catch (InvalidOperationException)
            {
                // Already gone; death is the goal either way.
            }
        }
        _tunCore?.Dispose();
        _tunCore = null;
    }
}
