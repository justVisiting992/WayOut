// SPDX-License-Identifier: GPL-3.0-only
// Modified file. Elevation launch copied from patterniha/PattN
// ServiceLib/Common/ProcUtils.cs RebootAsAdmin (UseShellExecute,
// Verb runas) and Utils.IsAdministrator, read 2026-12-20, GPL-3.0.
// Adaptation, named: PattN relaunches the whole GUI elevated and a
// UAC decline still exits. WayOut launches only the small helper
// elevated; decline (ERROR_CANCELLED 1223) returns DeclinedByUser
// and the app stays alive in SOCKS plus system-proxy mode, plan
// section 5. The GUI itself never elevates.
//
// Squatter defense (overnight flip): there is no secret to
// steal. The GUI creates the pipe itself, one instance with
// FirstPipeInstance under a random per-launch name, before any
// UAC prompt, and the elevated helper connects as the client.
// Identity is kernel-attested process equality both ways: the
// GUI accepts only the launched helper PID (fail closed when
// that PID cannot be read), the helper accepts only the GUI PID
// bound at launch, sibling image and launching SID beside it.
// A same-user racer who grabs the connection slot first is
// disconnected and the accept loop waits again; buffered bytes
// from a rejected peer are never read. An image check that
// cannot read the elevated helper is unknown, not a failure; a
// PID or image that reads back wrong refuses.
//
// Session discipline (risk 11): one start at a time behind a gate,
// and a start that finds a live authenticated session returns
// ready instead of prompting UAC again or orphaning the first
// helper, proven by the held process still running and a Ping
// round trip, never by the Verified flag alone. A fresh session
// publishes Verified only after its Ping answers. Every pipe is a session object; a request cancelled or
// timed out after its bytes may have crossed, a dead pipe, or an
// unreadable reply poisons exactly that session and closes it,
// never the fresh session a later start installed. A send queued
// behind another send re-checks its session after the gate, so an
// operation meant for the old helper can never land on the new
// one. The next start is always a fresh launch and fresh pipe:
// a desynced pipe is never reused or drained and trusted.

using System.ComponentModel;
using System.Diagnostics;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using WayOut.Engine;

namespace WayOut.Windows;

public sealed class HelperClient : IDisposable
{
    // PattN has no helper, so no failure leg can hide there.
    // WayOut adaptation: every helper refusal names its leg here
    // for the file log, never one generic HelperFailed.
    public string LastFailureLeg { get; private set; } = "none";
    private ElevationOutcome Fail(string leg)
    { LastFailureLeg = leg; return ElevationOutcome.HelperFailed; }

    private static readonly TimeSpan ConnectTimeout = TimeSpan.FromSeconds(15);
    private static readonly TimeSpan SendTimeout = TimeSpan.FromSeconds(30);
    // Witness worst case, sequential by design: two rounds of
    // four 3s connects, Mullvad's 3s ping delay between them, and
    // the domestic split at up to two family connects, about 33s
    // plus resolution. The probe is one round, at most 12s.
    private static readonly TimeSpan WitnessTimeout = TimeSpan.FromSeconds(45);
    private static readonly TimeSpan ProbeTimeout = TimeSpan.FromSeconds(20);
    private static readonly TimeSpan AcceptTimeout = TimeSpan.FromSeconds(15);
    // A rejected racer must not spin the accept loop: each reject
    // waits this long, and the accept deadline alone bounds the
    // total, so a racer flood cannot burn the UAC wait out early
    // the way a small reject cap could.
    private static readonly TimeSpan AcceptRejectDelay =
        TimeSpan.FromMilliseconds(50);
    // Ensure-ready Ping may queue behind a standing witness, so
    // it gets the witness worst case plus a ping round trip
    // before a healthy but busy helper is judged dead.
    private static readonly TimeSpan EnsureReadyTimeout =
        WitnessTimeout + SendTimeout;

    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly SemaphoreSlim _startGate = new(1, 1);
    private readonly object _sync = new();
    private Session? _session;
    // The session a start is still launching, not yet published.
    // Dispose must poison it too, or a start racing dispose could
    // publish a helper nobody owns.
    private Session? _inFlight;
    // Semaphore users, counted under _sync: Dispose marks the
    // client dead at once but the semaphores themselves are
    // disposed only when the last user releases its lease, so no
    // holder or waiter ever touches a disposed gate.
    private int _semUsers;
    private bool _semDisposed;
    // A UAC prompt the caller cancelled out of is still standing
    // on screen. This tracks its Process.Start so no second
    // prompt can be raised beside it; cleared when it answers.
    private Task<Process?>? _launchInFlight;
    private volatile bool _disposed;

    /// <summary>One launched helper and its pipe. Poisoned is
    /// one-way: once set, the pipe is closed and no road reuses
    /// this object.</summary>
    private sealed class Session(NamedPipeServerStream pipe)
    {
        public NamedPipeServerStream Pipe { get; } = pipe;
        // One buffered reader for the session's whole life:
        // bytes past a reply newline stay buffered for the
        // next reply, never re-read or lost.
        public HelperProtocol.BoundedLineReader Reader { get; } =
            new(pipe);
        public bool Verified;
        public bool Poisoned;
        // Atomic poison claim, set under _sync: exactly one
        // caller disposes the pipe and process handle, however
        // many roads fail into Poison at once.
        public bool PoisonClaimed;
        // Launched helper handle, owned by the session once the
        // launch returns it: PID and start time are the identity
        // the accept loop verifies, and poison disposes it.
        public Process? HelperProcess;
        public DateTime? HelperStart;
        // Launch identity: ensure-ready only answers for the
        // same helper exe and state root it was launched with.
        public string HelperPath = "";
        public string StateDir = "";
    }

    private Session? CurrentSession()
    {
        lock (_sync)
        {
            return _session;
        }
    }

    // The launched helper handle is the death witness: exited,
    // missing or unreadable all read dead, and ensure-ready
    // relaunches instead of trusting the pipe alone.
    private static bool HelperExited(Session session)
    {
        var process = session.HelperProcess;
        if (process is null)
        {
            return true;
        }
        try
        {
            return process.HasExited;
        }
        catch (Exception ex) when (ex is InvalidOperationException
            or Win32Exception or ObjectDisposedException)
        {
            return true;
        }
    }

    /// <summary>Close exactly this session. A late failure from an
    /// old session must not dispose the fresh pipe a restart
    /// installed while the old request was still unwinding.</summary>
    private void Poison(Session? session)
    {
        if (session is null)
        {
            return;
        }
        Process? process;
        lock (_sync)
        {
            if (session.PoisonClaimed)
            {
                return;
            }
            session.PoisonClaimed = true;
            session.Poisoned = true;
            session.Verified = false;
            if (ReferenceEquals(_session, session))
            {
                _session = null;
            }
            if (ReferenceEquals(_inFlight, session))
            {
                _inFlight = null;
            }
            process = session.HelperProcess;
            session.HelperProcess = null;
        }
        session.Pipe.Dispose();
        process?.Dispose();
    }

    // Lease on the two semaphores. False once disposed: the
    // caller answers its dead-client reply without touching a
    // gate that may already be disposed.
    private bool TryAcquireUse()
    {
        lock (_sync)
        {
            if (_disposed)
            {
                return false;
            }
            _semUsers++;
            return true;
        }
    }

    private void ReleaseUse()
    {
        bool disposeSems;
        lock (_sync)
        {
            _semUsers--;
            disposeSems = _disposed && _semUsers == 0 && !_semDisposed;
            if (disposeSems)
            {
                _semDisposed = true;
            }
        }
        if (disposeSems)
        {
            _gate.Dispose();
            _startGate.Dispose();
        }
    }

    /// <summary>
    /// Pipe standing and identity verified. The session death poll
    /// reads this beside a Status round trip: a helper that died
    /// closes the pipe, the poll reply fails, and this falls false,
    /// so TUN death is named in seconds instead of at the next user
    /// action. A timed-out or failed SendAsync disposes the session
    /// and lands here too.
    /// </summary>
    public bool IsConnected
    {
        get
        {
            lock (_sync)
            {
                return _session is { Verified: true, Poisoned: false };
            }
        }
    }

    public static bool IsAdministrator()
    {
        using var identity = WindowsIdentity.GetCurrent();
        return new WindowsPrincipal(identity)
            .IsInRole(WindowsBuiltInRole.Administrator);
    }

    /// <summary>Start the helper elevated and accept its pipe
    /// connection. Already-elevated processes (rare, user ruling)
    /// skip the verb and take the launch binding through the
    /// environment instead of the command line. The state
    /// directory is bound at launch: the helper refuses config
    /// paths outside it for the whole session, whatever later
    /// requests claim.</summary>
    public async Task<ElevationOutcome> StartAsync(
        string helperExePath, string stateDir, CancellationToken ct = default)
    {
        if (!File.Exists(helperExePath)) return Fail("helper-missing");
        if (!helperExePath.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
            return Fail("helper-not-exe");
        if (!HelperProtocol.TryValidateRoot(stateDir, out var cleanState, out _) ||
            cleanState is null)
            return Fail("state-root-refused");
        if (!HelperTrustRoad(helperExePath, out var trustLeg))
            return Fail(trustLeg);
        if (!TryAcquireUse())
        {
            return Fail("helper-disposed");
        }
        try
        {
            // One launch at a time. A second caller waits here instead
            // of racing a second UAC prompt and orphaning whichever
            // helper lost the session assignment; when it wakes, the
            // live session answers ready below. Cancellation while
            // queued launches nothing.
            await _startGate.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                return await StartLockedAsync(helperExePath, cleanState, ct)
                    .ConfigureAwait(false);
            }
            finally
            {
                _startGate.Release();
            }
        }
        finally
        {
            ReleaseUse();
        }
    }

    // Trust road before any prompt: the helper is the exact
    // sibling WayOut.Helper.exe beside this GUI, no reparse
    // component in its path, and it carries this GUI's exact
    // signing identity (SignerTrust). A swapped helper in a
    // user-writable folder refuses here, never at UAC.
    private static bool HelperTrustRoad(string helperExePath, out string leg)
    {
        leg = "trust-road";
        var guiPath = Environment.ProcessPath;
        if (guiPath is null ||
            !string.Equals(Path.GetFileName(guiPath), "WayOut.exe",
                StringComparison.OrdinalIgnoreCase))
        { leg = "gui-name-not-wayout"; return false; }
        var expected = Path.Combine(
            Path.GetDirectoryName(Path.GetFullPath(guiPath))!,
            "WayOut.Helper.exe");
        if (!string.Equals(Path.GetFullPath(helperExePath), expected,
                StringComparison.OrdinalIgnoreCase))
        { leg = "helper-not-sibling"; return false; }
        var current = expected;
        while (current is not null && current.Length > 3 &&
               string.Equals(current, expected, StringComparison.OrdinalIgnoreCase))
        {
            try
            {
                if ((File.GetAttributes(current) &
                     FileAttributes.ReparsePoint) != 0)
                { leg = "helper-reparse"; return false; }
            }
            catch (Exception ex) when (ex is IOException
                or UnauthorizedAccessException)
            {
                leg = "helper-attributes-unreadable"; return false;
            }
            current = Path.GetDirectoryName(current);
        }
        if (!SignerTrust.SameSigner(guiPath, expected))
        { leg = "signer-mismatch"; return false; }
        leg = "none"; return true;
    }

    /// <summary>Process.Start with the runas verb blocks until
    /// the UAC prompt answers, so it runs on a pool thread and
    /// the caller can cancel out of the wait. Cancellation does
    /// not dismiss the prompt: the launch stays tracked, a
    /// second start refuses instead of stacking a second prompt,
    /// and if the user then approves, the helper finds no pipe
    /// client and exits on its own wait. The abandoned handle is
    /// disposed when the prompt finally answers.</summary>
    private async Task<(Process? Process, bool Cancelled)> LaunchAsync(
        ProcessStartInfo startInfo, CancellationToken ct)
    {
        if (ct.IsCancellationRequested)
        {
            return (null, true);
        }
        Task<Process?> launch;
        lock (_sync)
        {
            if (_launchInFlight is { IsCompleted: false })
            {
                return (null, false);
            }
            launch = Task.Run(() => Process.Start(startInfo));
            _launchInFlight = launch;
        }
        var abandoned = 0;
        _ = launch.ContinueWith(
            done =>
            {
                lock (_sync)
                {
                    if (ReferenceEquals(_launchInFlight, launch))
                    {
                        _launchInFlight = null;
                    }
                }
                if (done.IsCompletedSuccessfully &&
                    Volatile.Read(ref abandoned) == 1)
                {
                    // Nobody else owns the handle on the
                    // cancelled road. On the taken road the
                    // caller disposes it.
                    done.Result?.Dispose();
                }
            },
            TaskScheduler.Default);
        try
        {
            return (await launch.WaitAsync(ct).ConfigureAwait(false), false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            Volatile.Write(ref abandoned, 1);
            if (launch.IsCompletedSuccessfully)
            {
                launch.Result?.Dispose();
            }
            return (null, true);
        }
    }

    private async Task<ElevationOutcome> StartLockedAsync(
        string helperExePath, string cleanState, CancellationToken ct)
    {
        var helperFull = Path.GetFullPath(helperExePath);
        var standing = CurrentSession();
        if (standing is { Verified: true, Poisoned: false } &&
            string.Equals(standing.HelperPath, helperFull,
                StringComparison.OrdinalIgnoreCase) &&
            string.Equals(standing.StateDir, cleanState,
                StringComparison.OrdinalIgnoreCase))
        {
            // Ensure-ready, not relaunch, but proven, not assumed:
            // the held process must still run and a Ping must
            // round trip. A helper that died behind a standing
            // Verified flag (pipe not yet noticed) is poisoned
            // and relaunched below instead of answering ready
            // over a corpse.
            if (!HelperExited(standing))
            {
                HelperReply ping;
                try
                {
                    // Ping is read-only: cancel drains the late
                    // reply instead of poisoning a healthy helper
                    // and stranding its filters.
                    ping = await SendAsync(
                        new HelperRequest(HelperOp.Ping), ct,
                        EnsureReadyTimeout, drainOnCancel: true)
                        .ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                    when (ct.IsCancellationRequested)
                {
                    return Fail("helper-start-line-432");
                }
                if (ping.Ok && !_disposed &&
                    ReferenceEquals(CurrentSession(), standing) &&
                    !standing.Poisoned)
                {
                    // The standing session keeps its kill-switch
                    // and core state, and the user is not prompted
                    // again for a helper already up.
                    return ElevationOutcome.HelperReady;
                }
            }
            Poison(standing);
            if (_disposed)
            {
                return Fail("helper-start-line-447");
            }
        }
        else
        {
            Poison(standing);
        }
        SecurityIdentifier? clientSid;
        using (var identity = WindowsIdentity.GetCurrent())
        {
            clientSid = identity.User;
        }
        if (clientSid is null)
        {
            // The SID leg is part of the identity the helper
            // verifies; without it there is no launch.
            return Fail("helper-start-line-463");
        }
        var pipeName = HelperIdentity.NewPipeName();
        // The pipe exists before the UAC prompt: a name collision
        // or ACL failure costs no prompt, and no squatter can
        // pre-create the one instance the helper will dial.
        NamedPipeServerStream pipe;
        try
        {
            pipe = CreatePipe(pipeName, clientSid);
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException)
        {
            return Fail("helper-start-line-477");
        }
        var session = new Session(pipe)
        {
            HelperPath = helperFull,
            StateDir = cleanState,
        };
        lock (_sync)
        {
            // Tracked before launch so a racing Dispose poisons
            // this session instead of missing it entirely.
            _inFlight = session;
        }
        if (_disposed)
        {
            Poison(session);
            return Fail("helper-start-line-493");
        }
        try
        {
            Process? process;
            if (IsAdministrator())
            {
                var startInfo = new ProcessStartInfo
                {
                    UseShellExecute = false,
                    FileName = helperFull,
                    CreateNoWindow = true,
                };
                startInfo.Environment["WAYOUT_HELPER_PIPE"] = pipeName;
                startInfo.Environment["WAYOUT_HELPER_STATE"] = cleanState;
                startInfo.Environment["WAYOUT_HELPER_CLIENT_PID"] =
                    Environment.ProcessId.ToString();
                startInfo.Environment["WAYOUT_HELPER_CLIENT_SID"] =
                    clientSid.Value;
                (process, _) = await LaunchAsync(startInfo, ct)
                    .ConfigureAwait(false);
            }
            else
            {
                // runas cannot carry environment, so the launch
                // binding rides the command line. None of it is
                // secret: pipe name, GUI PID, GUI SID and state
                // path are public facts, and identity is proven
                // by kernel process equality, not possession.
                // Paths are quoted; a quote inside a path refuses
                // the launch outright rather than risking argument
                // splitting into the elevated process.
                if (cleanState.Contains('"') || helperFull.Contains('"'))
                {
                    Poison(session);
                    return Fail("helper-start-line-528");
                }
                var startInfo = new ProcessStartInfo
                {
                    UseShellExecute = true,
                    FileName = helperFull,
                    Verb = "runas",
                    Arguments =
                        $"--pipe {pipeName} " +
                        $"--state \"{cleanState}\" " +
                        $"--client-pid {Environment.ProcessId} " +
                        $"--client-sid {clientSid.Value}",
                };
                (process, _) = await LaunchAsync(startInfo, ct)
                    .ConfigureAwait(false);
            }
            if (process is null)
            {
                Poison(session);
                return Fail("helper-start-line-547");
            }
            // The session owns the handle from here; every failure
            // road below poisons the session and disposes it. The
            // assignment is under _sync against Poison's claim: a
            // Dispose that poisoned the in-flight session while
            // the UAC prompt stood leaves this handle ours to
            // dispose, never a leak beside a claimed session.
            bool claimed;
            lock (_sync)
            {
                claimed = session.PoisonClaimed;
                if (!claimed)
                {
                    session.HelperProcess = process;
                }
            }
            if (claimed)
            {
                process.Dispose();
                return Fail("helper-start-line-567");
            }
            int launchedPid;
            try
            {
                launchedPid = process.Id;
            }
            catch (Exception ex) when (ex is InvalidOperationException
                or Win32Exception)
            {
                // PID equality is the whole GUI-side proof; an
                // unreadable launched PID fails closed, never
                // degrades to image-only trust.
                Poison(session);
                return Fail("helper-start-line-581");
            }
            try
            {
                session.HelperStart = process.StartTime;
            }
            catch (Exception ex) when (ex is InvalidOperationException
                or Win32Exception or NotSupportedException)
            {
                session.HelperStart = null;
            }

            // Accept loop: a same-user racer can grab the single
            // slot during the UAC wait. Wrong PID disconnects and
            // waits again, bounded by the accept deadline alone,
            // with a small delay per reject so a reconnecting
            // racer cannot spin the loop or exhaust a reject cap
            // before the real helper lands; its connect queues
            // in the kernel meanwhile. Nothing is read from a
            // rejected peer.
            using var acceptCts = CancellationTokenSource
                .CreateLinkedTokenSource(ct);
            acceptCts.CancelAfter(AcceptTimeout);
            while (true)
            {
                await pipe.WaitForConnectionAsync(acceptCts.Token)
                    .ConfigureAwait(false);
                if (VerifyClientProcess(
                        pipe, helperFull, launchedPid,
                        session.HelperStart))
                    break;
                try
                {
                    pipe.Disconnect();
                }
                catch (Exception ex) when (ex is IOException
                    or InvalidOperationException
                    or ObjectDisposedException)
                {
                    Poison(session);
                    return Fail("helper-start-line-621");
                }
                await Task.Delay(AcceptRejectDelay, acceptCts.Token)
                    .ConfigureAwait(false);
            }
            // Ping before publish: Verified and the standing
            // session appear only once the helper answers, so no
            // concurrent send or IsConnected reader can act on a
            // session that has not proven itself yet. The pipe
            // is still private to this start, so the round trip
            // needs no send gate.
            HelperReply? reply;
            using (var pingCts = CancellationTokenSource
                       .CreateLinkedTokenSource(ct))
            {
                pingCts.CancelAfter(SendTimeout);
                reply = await RoundTripAsync(
                    session,
                    HelperProtocol.Encode(
                        new HelperRequest(HelperOp.Ping)),
                    pingCts.Token).ConfigureAwait(false);
            }
            if (reply is not { Ok: true })
            {
                Poison(session);
                return Fail("helper-start-line-646");
            }
            lock (_sync)
            {
                if (_disposed || session.PoisonClaimed)
                {
                    // Dispose won the race while Ping flew; its
                    // poison claim already closed the pipe.
                    return Fail("helper-start-line-654");
                }
                session.Verified = true;
                _session = session;
                if (ReferenceEquals(_inFlight, session))
                {
                    _inFlight = null;
                }
            }
            return ElevationOutcome.HelperReady;
        }
        catch (Win32Exception ex)
        {
            Poison(session);
            return ElevationRoad.ClassifyLaunch(false, ex.NativeErrorCode);
        }
        catch (Exception ex) when (ex is IOException or TimeoutException
            or OperationCanceledException or InvalidDataException
            or ObjectDisposedException or UnauthorizedAccessException)
        {
            // A launched helper whose pipe closes here sees EOF
            // and exits; one still waiting to connect exits on
            // its own connect timeout. Either way this session is
            // poisoned and never reused.
            Poison(session);
            return Fail("helper-start-line-679");
        }
    }

    /// <summary>The GUI-owned pipe: one instance, first-instance
    /// only, ACL for the launching user plus administrators (the
    /// helper may run as a different admin account from the UAC
    /// prompt). The ACL is admission, not identity; PID equality
    /// is the proof.</summary>
    private static NamedPipeServerStream CreatePipe(
        string pipeName, SecurityIdentifier clientSid)
    {
        var security = new PipeSecurity();
        security.AddAccessRule(new PipeAccessRule(
            clientSid, PipeAccessRights.ReadWrite,
            AccessControlType.Allow));
        security.AddAccessRule(new PipeAccessRule(
            new SecurityIdentifier(
                WellKnownSidType.BuiltinAdministratorsSid, null),
            PipeAccessRights.FullControl, AccessControlType.Allow));
        return NamedPipeServerStreamAcl.Create(
            pipeName, PipeDirection.InOut, 1,
            PipeTransmissionMode.Byte,
            PipeOptions.Asynchronous | PipeOptions.FirstPipeInstance,
            0, 0, security);
    }

    /// <summary>Client identity, fail closed. The kernel names
    /// the connecting process; it must be the exact helper this
    /// launch started. Image and start time corroborate where an
    /// unelevated reader can see them; unreadable is unknown, a
    /// readable mismatch refuses. Nothing has been read from the
    /// pipe yet, so a rejected racer's bytes die with the
    /// disconnect.</summary>
    private static bool VerifyClientProcess(
        NamedPipeServerStream pipe, string helperFullPath,
        int launchedPid, DateTime? launchedStart)
    {
        uint clientPid;
        try
        {
            if (!NativeMethods.GetNamedPipeClientProcessId(
                    pipe.SafePipeHandle, out clientPid) ||
                clientPid == 0)
                return false;
        }
        catch (Exception ex) when (ex is InvalidOperationException
            or ObjectDisposedException)
        {
            return false;
        }
        string? image = null;
        DateTime? start = null;
        try
        {
            using var client = Process.GetProcessById((int)clientPid);
            try
            {
                using var module = client.MainModule;
                image = module?.FileName;
                if (image is not null)
                    image = Path.GetFullPath(image);
            }
            catch (Exception ex) when (ex is Win32Exception
                or InvalidOperationException or NotSupportedException)
            {
                // Elevated image, unelevated reader: expected.
                image = null;
            }
            try
            {
                start = client.StartTime;
            }
            catch (Exception ex) when (ex is Win32Exception
                or InvalidOperationException or NotSupportedException)
            {
                start = null;
            }
        }
        catch (Exception ex) when (ex is ArgumentException
            or InvalidOperationException or Win32Exception)
        {
            // Departed racer: PID leg alone still decides, and a
            // departed real helper fails the Ping after accept.
            image = null;
            start = null;
        }
        return HelperIdentity.Matches(
            launchedPid, clientPid, image, helperFullPath,
            launchedStart, start);
    }

    /// <summary>
    /// Outside witness judged helper-side, the TUN plus kill
    /// switch road: our own WFP filters block a GUI socket, and
    /// the helper exe is the one extra app-id permit. Targets and
    /// bind are fixed helper-side; the request carries nothing.
    /// Any refusal, timeout or unreadable reply reads Unknown,
    /// which defers and condemns nothing, never dead.
    /// </summary>
    public async Task<OutsideWitnessResult> JudgeOutsideAsync(
        CancellationToken ct = default)
    {
        var reply = await SendAsync(
            new HelperRequest(HelperOp.OutsideWitness), ct, WitnessTimeout,
            drainOnCancel: true)
            .ConfigureAwait(false);
        return WitnessResult(reply, "helper-witness-refused");
    }

    /// <summary>One sequential recovery round helper-side, OR
    /// logic. False means nobody answered or the road refused;
    /// the caller keeps waiting either way.</summary>
    public async Task<bool> ProbeOutsideOnceAsync(
        CancellationToken ct = default)
    {
        var reply = await SendAsync(
            new HelperRequest(HelperOp.OutsideProbe), ct, ProbeTimeout,
            drainOnCancel: true)
            .ConfigureAwait(false);
        return WitnessResult(reply, "helper-probe-refused").State
            is OutsideState.Online or OutsideState.OnlineSlow;
    }

    /// <summary>Pure reply validation, tests pin it: a helper
    /// reply that does not carry a well-formed witness verdict
    /// reads Unknown with the refusal named, never a guessed
    /// state. Attempts and target are log facts, length and
    /// charset bounded before they reach any log.</summary>
    internal static OutsideWitnessResult WitnessResult(
        HelperReply reply, string refusalAttempts)
    {
        if (!reply.Ok ||
            !Enum.TryParse<OutsideState>(reply.WitnessState, out var state) ||
            reply.WitnessState != state.ToString() ||
            reply.WitnessLatencyMs is not { } latency ||
            latency < -1 || latency > 60_000 ||
            reply.WitnessTarget is not { } target || target.Length > 64 ||
            !target.All(c => char.IsAsciiLetterOrDigit(c) || c is '.' or ':' or '-') ||
            reply.WitnessAttempts is not { } attempts ||
            attempts.Length > 512 ||
            !attempts.All(c => char.IsAsciiLetterOrDigit(c) ||
                c is '.' or ':' or '-' or '=' or ',' or ';'))
            return new OutsideWitnessResult(
                OutsideState.Unknown, "", -1, refusalAttempts);
        return new OutsideWitnessResult(state, target, latency, attempts);
    }

    public Task<HelperReply> SendAsync(
        HelperRequest request, CancellationToken ct = default) =>
        // Teardown ops outwait a cancelled-witness drain: the
        // drain holds the gate for the witness remainder, and a
        // stop that times out in queue behind it strands the
        // very filters the drain exists to protect.
        SendAsync(request, ct, request.Op is HelperOp.StopTunCore
            or HelperOp.RemoveKillSwitch or HelperOp.SweepKillSwitch
            or HelperOp.Shutdown
            ? WitnessTimeout + SendTimeout
            : SendTimeout);

    private async Task<HelperReply> SendAsync(
        HelperRequest request, CancellationToken ct, TimeSpan timeout,
        bool drainOnCancel = false)
    {
        if (!TryAcquireUse())
        {
            return new HelperReply(false, "helper is not connected");
        }
        // Set when the cancelled-witness drain inherits this
        // lease along with the gate; the drain releases both.
        var leaseTransferred = new bool[1];
        try
        {
            return await SendCoreAsync(
                request, ct, timeout, drainOnCancel, leaseTransferred)
                .ConfigureAwait(false);
        }
        finally
        {
            if (!leaseTransferred[0])
            {
                ReleaseUse();
            }
        }
    }

    private async Task<HelperReply> SendCoreAsync(
        HelperRequest request, CancellationToken ct, TimeSpan timeout,
        bool drainOnCancel, bool[] leaseTransferred)
    {
        var session = CurrentSession();
        if (session is null || !session.Verified || session.Poisoned)
        {
            return new HelperReply(false, "helper is not connected");
        }
        // Encode before the gate and before any byte crosses: an
        // over-long request is a caller bug, not a desync, and
        // must not poison a healthy session.
        var line = HelperProtocol.Encode(request);
        // One deadline covers the queue and the round trip: a
        // long witness must not stall Status, stop or teardown
        // behind the gate with no bound. Cancellation while
        // queued writes nothing, so the pipe stays in sync and
        // the session stands; only a crossed write poisons.
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeout);
        // The one deadline, named so a cancelled witness drain
        // inherits only what remains of it, never a fresh span.
        var deadlineMs = Environment.TickCount64 +
            (long)timeout.TotalMilliseconds;
        try
        {
            await _gate.WaitAsync(cts.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            if (ct.IsCancellationRequested)
                throw;
            return new HelperReply(
                false, "helper busy, request timed out in queue");
        }
        var gateHeldByDrain = false;
        try
        {
            if (session.Poisoned ||
                !ReferenceEquals(CurrentSession(), session))
            {
                // The session this operation was meant for ended
                // while it queued. Sending it to a fresh helper
                // would run a stale intent (a stop, a removal) on
                // a session that never saw the start.
                return new HelperReply(
                    false, "helper session ended before the request ran");
            }
            var reply = await RoundTripAsync(session, line, cts.Token)
                .ConfigureAwait(false);
            if (reply is null)
            {
                Poison(session);
                return new HelperReply(false, "helper closed the pipe");
            }
            if (reply.Message == UnreadableReply)
            {
                // Framing survived (one bounded line) but the
                // peer is not speaking the protocol; trust is
                // gone either way.
                Poison(session);
            }
            return reply;
        }
        catch (OperationCanceledException)
        {
            if (drainOnCancel && ct.IsCancellationRequested)
            {
                // Read-only witness: the caller leaves now, a
                // background drain reads the one late reply
                // holding the gate, and the pipe stays in sync
                // for teardown instead of poisoning the session
                // and stranding kill-switch filters behind a
                // fresh UAC prompt. Drain failure or timeout
                // poisons exactly as before.
                gateHeldByDrain = true;
                leaseTransferred[0] = true;
                var remainingMs = deadlineMs - Environment.TickCount64;
                _ = DrainLateReplyAsync(session,
                    TimeSpan.FromMilliseconds(Math.Max(0, remainingMs)));
                throw;
            }
            // Cancelled or timed out after the write may have
            // crossed: the request may still execute helper-side
            // and its late reply would desync the next read.
            // Poison this session and close the pipe; the caller
            // relaunches fresh or sweeps, never guesses, and the
            // desynced pipe is never drained and reused.
            Poison(session);
            if (ct.IsCancellationRequested)
                throw;
            return new HelperReply(false, "helper reply timed out, session closed");
        }
        catch (Exception ex) when (ex is IOException or InvalidDataException
            or ObjectDisposedException)
        {
            Poison(session);
            return new HelperReply(false, $"helper pipe failed: {ex.Message}");
        }
        finally
        {
            if (!gateHeldByDrain) _gate.Release();
        }
    }

    private async Task DrainLateReplyAsync(
        Session session, TimeSpan timeout)
    {
        try
        {
            using var cts = new CancellationTokenSource(timeout);
            var line = await session.Reader.ReadLineAsync(
                cts.Token).ConfigureAwait(false);
            if (line is null
                || !HelperProtocol.TryParseReply(line, out _))
                Poison(session);
        }
        catch (Exception ex) when (ex is OperationCanceledException
            or IOException or InvalidDataException
            or ObjectDisposedException)
        {
            Poison(session);
        }
        finally
        {
            _gate.Release();
            ReleaseUse();
        }
    }

    private const string UnreadableReply = "helper reply unreadable";

    private static async Task<HelperReply?> RoundTripAsync(
        Session session, string line, CancellationToken ct)
    {
        await HelperProtocol.WriteLineAsync(session.Pipe, line, ct);
        var replyLine = await session.Reader.ReadLineAsync(ct);
        if (replyLine is null)
        {
            return null;
        }
        return HelperProtocol.TryParseReply(replyLine, out var reply)
            ? reply
            : new HelperReply(false, UnreadableReply);
    }

    /// <summary>Clean road: Shutdown, then close. Dispose alone
    /// closes the pipe, which stops the core helper-side but leaves
    /// kill-switch filters up by design.</summary>
    public async Task ShutdownAsync(CancellationToken ct = default)
    {
        var session = CurrentSession();
        try
        {
            if (session is { Verified: true, Poisoned: false })
            {
                await SendAsync(new HelperRequest(HelperOp.Shutdown), ct);
            }
        }
        finally
        {
            // Only the session we shut down: a fresh session a
            // concurrent start installed is not ours to close.
            Poison(session);
        }
    }

    public void Dispose()
    {
        Session? standing;
        Session? inFlight;
        bool disposeSems;
        lock (_sync)
        {
            if (_disposed)
            {
                return;
            }
            _disposed = true;
            standing = _session;
            inFlight = _inFlight;
            // Gates go only when no lease stands; a start, send
            // or drain still holding one releases last and
            // disposes them there, never under its own feet.
            disposeSems = _semUsers == 0 && !_semDisposed;
            if (disposeSems)
            {
                _semDisposed = true;
            }
        }
        Poison(standing);
        Poison(inFlight);
        if (disposeSems)
        {
            _gate.Dispose();
            _startGate.Dispose();
        }
    }

    private static class NativeMethods
    {
        [DllImport("kernel32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static extern bool GetNamedPipeClientProcessId(
            Microsoft.Win32.SafeHandles.SafePipeHandle pipe,
            out uint clientProcessId);
    }
}
