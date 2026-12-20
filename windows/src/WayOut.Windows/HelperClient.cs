// Modified file. Elevation launch copied from patterniha/PattN
// ServiceLib/Common/ProcUtils.cs RebootAsAdmin (UseShellExecute,
// Verb runas) and Utils.IsAdministrator, read 2026-12-20, GPL-3.0.
// Adaptation, named: PattN relaunches the whole GUI elevated and a
// UAC decline still exits. WayOut launches only the small helper
// elevated; decline (ERROR_CANCELLED 1223) returns DeclinedByUser
// and the app stays alive in SOCKS plus system-proxy mode, plan
// section 5. The GUI itself never elevates.
//
// Squatter defense (M6), layered: the pipe name is random per
// launch, the server PID and image path are checked where Windows
// lets an unelevated client see them, and the HMAC handshake is
// the actual proof, since only the process we launched holds the
// nonce. A PID check that cannot read the elevated image is not a
// failure; a PID or path that reads back wrong is.

using System.ComponentModel;
using System.Diagnostics;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.Principal;

namespace WayOut.Windows;

public sealed class HelperClient : IDisposable
{
    private static readonly TimeSpan ConnectTimeout = TimeSpan.FromSeconds(15);
    private static readonly TimeSpan SendTimeout = TimeSpan.FromSeconds(30);
    private static readonly TimeSpan HandshakeTimeout = TimeSpan.FromSeconds(10);

    private readonly SemaphoreSlim _gate = new(1, 1);
    private NamedPipeClientStream? _pipe;
    private bool _authenticated;

    public static bool IsAdministrator() =>
        new WindowsPrincipal(WindowsIdentity.GetCurrent())
            .IsInRole(WindowsBuiltInRole.Administrator);

    /// <summary>Start the helper elevated and connect the pipe.
    /// Already-elevated processes (rare, user ruling) skip the verb
    /// and take the nonce through the environment instead of the
    /// command line. The state directory is bound at launch: the
    /// helper refuses config paths outside it for the whole session,
    /// whatever later requests claim.</summary>
    public async Task<ElevationOutcome> StartAsync(
        string helperExePath, string stateDir, CancellationToken ct = default)
    {
        if (!File.Exists(helperExePath) ||
            !helperExePath.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) ||
            !HelperProtocol.TryValidateRoot(stateDir, out var cleanState, out _))
        {
            return ElevationOutcome.HelperFailed;
        }
        var helperFull = Path.GetFullPath(helperExePath);
        var nonce = HelperAuth.NewNonce();
        var pipeName = HelperAuth.NewPipeName();
        var clientSid = WindowsIdentity.GetCurrent().User?.Value ?? "";
        int? launchedPid = null;
        try
        {
            if (IsAdministrator())
            {
                var startInfo = new ProcessStartInfo
                {
                    UseShellExecute = false,
                    FileName = helperFull,
                    CreateNoWindow = true,
                };
                startInfo.Environment["WAYOUT_HELPER_NONCE"] = nonce;
                startInfo.Environment["WAYOUT_HELPER_PIPE"] = pipeName;
                startInfo.Environment["WAYOUT_HELPER_STATE"] = cleanState!;
                startInfo.Environment["WAYOUT_HELPER_CLIENT_SID"] = clientSid;
                using var process = Process.Start(startInfo);
                if (process is null)
                {
                    return ElevationOutcome.HelperFailed;
                }
                launchedPid = process.Id;
            }
            else
            {
                // runas cannot carry environment, so the launch
                // binding rides the command line. Paths are quoted;
                // a quote inside a path refuses the launch outright
                // rather than risking argument splitting into the
                // elevated process.
                if (cleanState!.Contains('"') || helperFull.Contains('"'))
                {
                    return ElevationOutcome.HelperFailed;
                }
                var startInfo = new ProcessStartInfo
                {
                    UseShellExecute = true,
                    FileName = helperFull,
                    Verb = "runas",
                    Arguments =
                        $"--nonce {nonce} --pipe {pipeName} " +
                        $"--state \"{cleanState}\" --client-sid {clientSid}",
                };
                using var process = Process.Start(startInfo);
                if (process is null)
                {
                    return ElevationOutcome.HelperFailed;
                }
                try
                {
                    launchedPid = process.Id;
                }
                catch (Exception ex) when (ex is InvalidOperationException
                    or Win32Exception)
                {
                    launchedPid = null;
                }
            }
        }
        catch (Win32Exception ex)
        {
            return ElevationRoad.ClassifyLaunch(false, ex.NativeErrorCode);
        }

        try
        {
            _pipe = new NamedPipeClientStream(
                ".", pipeName, PipeDirection.InOut,
                PipeOptions.Asynchronous);
            using var connectCts = CancellationTokenSource
                .CreateLinkedTokenSource(ct);
            connectCts.CancelAfter(ConnectTimeout);
            await _pipe.ConnectAsync(connectCts.Token);
            if (!VerifyServerProcess(_pipe, helperFull, launchedPid))
            {
                Dispose();
                return ElevationOutcome.HelperFailed;
            }
            if (!await HandshakeAsync(nonce, ct))
            {
                Dispose();
                return ElevationOutcome.HelperFailed;
            }
            _authenticated = true;
            var reply = await SendAsync(new HelperRequest(HelperOp.Ping), ct);
            return reply.Ok ? ElevationOutcome.HelperReady
                : ElevationOutcome.HelperFailed;
        }
        catch (Exception ex) when (ex is IOException or TimeoutException
            or OperationCanceledException or InvalidDataException)
        {
            Dispose();
            return ElevationOutcome.HelperFailed;
        }
    }

    /// <summary>Server PID and image check, where possible. The
    /// documented contract for GetNamedPipeServerProcessId is a
    /// server-end handle, so on a client handle it is best effort:
    /// a readable mismatch refuses, an unreadable answer defers to
    /// the handshake proof.</summary>
    private static bool VerifyServerProcess(
        NamedPipeClientStream pipe, string helperFullPath, int? launchedPid)
    {
        try
        {
            if (!NativeMethods.GetNamedPipeServerProcessId(
                    pipe.SafePipeHandle, out var serverPid) || serverPid == 0)
            {
                return true;
            }
            if (launchedPid is { } expected && serverPid != (uint)expected)
            {
                return false;
            }
            using var server = Process.GetProcessById((int)serverPid);
            string? image;
            try
            {
                image = server.MainModule?.FileName;
            }
            catch (Exception ex) when (ex is Win32Exception
                or InvalidOperationException or NotSupportedException)
            {
                // Elevated image, unelevated reader: expected denial.
                return true;
            }
            return image is null || string.Equals(
                Path.GetFullPath(image), helperFullPath,
                StringComparison.OrdinalIgnoreCase);
        }
        catch (Exception ex) when (ex is ArgumentException
            or InvalidOperationException or Win32Exception)
        {
            return true;
        }
    }

    /// <summary>Mutual proof of nonce possession. The nonce itself
    /// never crosses the pipe, so a squatter learns nothing it can
    /// replay to the real helper.</summary>
    private async Task<bool> HandshakeAsync(string nonce, CancellationToken ct)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(HandshakeTimeout);
        var clientChallenge = HelperAuth.NewChallenge();
        var hello = await RoundTripAsync(
            new HelperRequest(HelperOp.Hello, Challenge: clientChallenge),
            cts.Token);
        if (hello is not { Ok: true } ||
            !HelperAuth.IsChallenge(hello.Challenge) ||
            !HelperAuth.Verify(nonce, "helper", clientChallenge, hello.Proof))
        {
            return false;
        }
        var auth = await RoundTripAsync(
            new HelperRequest(HelperOp.Authenticate,
                Proof: HelperAuth.Proof(nonce, "client", hello.Challenge!)),
            cts.Token);
        return auth is { Ok: true };
    }

    public async Task<HelperReply> SendAsync(
        HelperRequest request, CancellationToken ct = default)
    {
        if (_pipe is null || !_authenticated)
        {
            return new HelperReply(false, "helper is not connected");
        }
        if (request.Op is HelperOp.Hello or HelperOp.Authenticate)
        {
            return new HelperReply(false, "handshake already done");
        }
        await _gate.WaitAsync(ct);
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(SendTimeout);
            var reply = await RoundTripAsync(request, cts.Token);
            return reply ?? new HelperReply(false, "helper closed the pipe");
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            // A timed-out request may still execute helper-side and
            // its reply would desync the next read. The session is
            // done; the caller relaunches or sweeps, never guesses.
            Dispose();
            return new HelperReply(false, "helper reply timed out, session closed");
        }
        catch (Exception ex) when (ex is IOException or InvalidDataException)
        {
            Dispose();
            return new HelperReply(false, $"helper pipe failed: {ex.Message}");
        }
        finally
        {
            _gate.Release();
        }
    }

    private async Task<HelperReply?> RoundTripAsync(
        HelperRequest request, CancellationToken ct)
    {
        await HelperProtocol.WriteLineAsync(
            _pipe!, HelperProtocol.Encode(request), ct);
        var line = await HelperProtocol.ReadBoundedLineAsync(_pipe!, ct);
        if (line is null)
        {
            return null;
        }
        return HelperProtocol.TryParseReply(line, out var reply)
            ? reply
            : new HelperReply(false, "helper reply unreadable");
    }

    /// <summary>Clean road: Shutdown, then close. Dispose alone
    /// closes the pipe, which stops the core helper-side but leaves
    /// kill-switch filters up by design.</summary>
    public async Task ShutdownAsync(CancellationToken ct = default)
    {
        if (_pipe is not null && _authenticated)
        {
            await SendAsync(new HelperRequest(HelperOp.Shutdown), ct);
        }
        Dispose();
    }

    public void Dispose()
    {
        _authenticated = false;
        _pipe?.Dispose();
        _pipe = null;
    }

    private static class NativeMethods
    {
        [DllImport("kernel32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static extern bool GetNamedPipeServerProcessId(
            Microsoft.Win32.SafeHandles.SafePipeHandle pipe,
            out uint serverProcessId);
    }
}
