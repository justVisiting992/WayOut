// Modified file. Elevation launch copied from patterniha/PattN
// ServiceLib/Common/ProcUtils.cs RebootAsAdmin (UseShellExecute,
// Verb runas) and Utils.IsAdministrator, read 2026-12-20, GPL-3.0.
// Adaptation, named: PattN relaunches the whole GUI elevated and a
// UAC decline still exits. WayOut launches only the small helper
// elevated; decline (ERROR_CANCELLED 1223) returns DeclinedByUser
// and the app stays alive in SOCKS plus system-proxy mode, plan
// section 5. The GUI itself never elevates.

using System.ComponentModel;
using System.Diagnostics;
using System.IO.Pipes;
using System.Security.Principal;

namespace WayOut.Windows;

public sealed class HelperClient : IDisposable
{
    private NamedPipeClientStream? _pipe;
    private StreamReader? _reader;
    private StreamWriter? _writer;

    public static bool IsAdministrator() =>
        new WindowsPrincipal(WindowsIdentity.GetCurrent())
            .IsInRole(WindowsBuiltInRole.Administrator);

    /// <summary>Start the helper elevated and connect the pipe.
    /// Already-elevated processes (rare, user ruling) skip the verb.</summary>
    public async Task<ElevationOutcome> StartAsync(
        string helperExePath, CancellationToken ct = default)
    {
        if (!IsAdministrator())
        {
            try
            {
                var startInfo = new ProcessStartInfo
                {
                    UseShellExecute = true,
                    FileName = helperExePath,
                    Verb = "runas",
                };
                if (Process.Start(startInfo) is null)
                {
                    return ElevationOutcome.HelperFailed;
                }
            }
            catch (Win32Exception ex)
            {
                return ElevationRoad.ClassifyLaunch(false, ex.NativeErrorCode);
            }
        }
        try
        {
            _pipe = new NamedPipeClientStream(
                ".", HelperProtocol.PipeName, PipeDirection.InOut,
                PipeOptions.Asynchronous);
            await _pipe.ConnectAsync(10000, ct);
            _reader = new StreamReader(_pipe);
            _writer = new StreamWriter(_pipe) { AutoFlush = true };
            var reply = await SendAsync(new HelperRequest(HelperOp.Ping), ct);
            return reply.Ok ? ElevationOutcome.HelperReady
                : ElevationOutcome.HelperFailed;
        }
        catch (Exception ex) when (ex is IOException or TimeoutException
            or OperationCanceledException)
        {
            return ElevationOutcome.HelperFailed;
        }
    }

    public async Task<HelperReply> SendAsync(
        HelperRequest request, CancellationToken ct = default)
    {
        if (_writer is null || _reader is null)
        {
            return new HelperReply(false, "helper is not connected");
        }
        await _writer.WriteLineAsync(HelperProtocol.Encode(request).AsMemory(), ct);
        var line = await _reader.ReadLineAsync(ct);
        if (line is null)
        {
            return new HelperReply(false, "helper closed the pipe");
        }
        return HelperProtocol.TryParseReply(line, out var reply)
            ? reply
            : new HelperReply(false, "helper reply unreadable");
    }

    public void Dispose()
    {
        _writer?.Dispose();
        _reader?.Dispose();
        _pipe?.Dispose();
    }
}
