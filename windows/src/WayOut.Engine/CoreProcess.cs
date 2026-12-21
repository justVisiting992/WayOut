// SPDX-License-Identifier: GPL-3.0-only
// Modified file. Spawn discipline copied from patterniha/PattN, branch
// my-releases, v2rayN/ServiceLib/Aether/AetherProcess.cs plus
// AetherPaths.cs, AetherLogLine.cs (StripAnsi) and AetherBinaries.cs
// (IsRunnable), read line by line 2026-12-20, GPL-3.0, for WayOut
// (AGPL-3.0 whole, see plan section 2).
//
// Copied: ArgumentList one word at a time, no shell, stdin a pipe closed
// at once, stdout and stderr pumped line by line as UTF-8 with ANSI
// colour codes stripped, NO_COLOR=1, inherited AETHER_ and RUST_LOG
// environment scrubbed so the core runs as its arguments say, explicit
// identity paths under user state, whole-tree kill with a bounded wait,
// exit code read before the output drain wait, pid file with start time
// and leftover reaping guarded against PID reuse.
// Adaptations, named: namespace and names WayOut; folders are WayOut
// state and bin layout; no Psiphon or Tor helpers (WayOut runs MASQUE
// only, plan section 3 reject list), so no Psiphon env or datastore;
// the same capture discipline also spawns Xray, which PattN spawns
// elsewhere; Logging.SaveLog replaced by the decisive log callback.
// Job Object road, named adaptation beyond PattN: when a job is
// supplied on Windows the core is created suspended with
// CreateProcessW, assigned to the job, and only then resumed, so
// no child it spawns can be born outside the job. Process.Start
// cannot create suspended, so this road hand-rolls the pipes,
// the handle-inheritance list (the three std handles only), the
// environment block and command-line quoting; assignment or
// resume failure terminates the suspended core and fails the
// start, never a silent fallback to the racy road. The plain
// Process.Start road remains for no-job and off-Windows spawns.

using System.ComponentModel;
using System.Diagnostics;
using System.Globalization;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using Microsoft.Win32.SafeHandles;

namespace WayOut.Engine;

/// <summary>
/// Where cores and state live. State is per-user, resolved before any
/// elevation (plan section 2): identity under user state, never under
/// the install folder and never under bin, which an updater empties.
/// </summary>
/// <param name="StateDir">User state root, for example %LOCALAPPDATA%\WayOut.</param>
/// <param name="BinDir">Folder holding the pinned cores, bin/aether and bin/xray layout below it.</param>
public sealed record EngineFolders(string StateDir, string BinDir)
{
    /// <summary>Working folder of the Aether core, with the WARP keys in use. Name copied from PattN AetherPaths.</summary>
    public string AetherWorkDir => Path.Combine(StateDir, "aether");

    public string AetherFile => Path.Combine(BinDir, "aether", ExeName("aether"));
    public string XrayFile => Path.Combine(BinDir, "xray", ExeName("p-xray-p"));

    public string AetherPidFile => Path.Combine(AetherWorkDir, "aether.pid");
    public string XrayPidFile => Path.Combine(StateDir, "xray.pid");
    public string XrayConfigFile => Path.Combine(StateDir, "chain.json");
    public string LogFile => Path.Combine(StateDir, "wayout.log");

    private static string ExeName(string name) => OperatingSystem.IsWindows() ? name + ".exe" : name;

    /// <summary>
    /// M6 preflight verification, stricter than existence: the file
    /// must be runnable, non-trivially sized, and carry the executable
    /// magic of its platform (MZ plus PE signature and an x64 or arm64
    /// machine word on Windows, ELF off it). A truncated download, a
    /// text error page saved as the core, or a wrong-architecture
    /// binary fails preflight before anything running is touched.
    /// The pins.env hashes cover the release archives, not the
    /// extracted executables, so no hash is invented here.
    /// </summary>
    // Verified-once cache keyed by path, size and mtime: every
    // start and every poison retry re-ran preflight, and while
    // the check reads only headers, on a filtered road retries
    // are the common case and the answer cannot change while
    // size and mtime stand. Only a pass is cached; a failure is
    // rechecked next time, so a core still being written by an
    // updater never traps the app on a stale refusal. A file
    // replaced with identical size and mtime is trusted as the
    // verified one; that is the named limit of this key, and
    // the release hash road (RunningCoreCopy) is untouched.
    private static readonly object VerifyGate = new();
    private static readonly Dictionary<string, (long Length, long MtimeTicks)>
        VerifiedCores = new(StringComparer.Ordinal);

    public static bool VerifyCore(string file)
    {
        long length;
        long mtimeTicks;
        try
        {
            var info = new FileInfo(file);
            if (!info.Exists)
            {
                return false;
            }
            length = info.Length;
            mtimeTicks = info.LastWriteTimeUtc.Ticks;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return false;
        }
        lock (VerifyGate)
        {
            if (VerifiedCores.TryGetValue(file, out var hit)
                && hit.Length == length && hit.MtimeTicks == mtimeTicks)
            {
                return true;
            }
        }
        if (!VerifyCoreFresh(file))
        {
            return false;
        }
        lock (VerifyGate)
        {
            if (VerifiedCores.Count >= 16)
            {
                VerifiedCores.Clear();
            }
            VerifiedCores[file] = (length, mtimeTicks);
        }
        return true;
    }

    private static bool VerifyCoreFresh(string file)
    {
        if (!IsRunnable(file))
        {
            return false;
        }
        try
        {
            using var stream = File.OpenRead(file);
            if (stream.Length < 4096)
            {
                return false;
            }
            Span<byte> head = stackalloc byte[64];
            var read = stream.Read(head);
            if (read < 64)
            {
                return false;
            }
            if (OperatingSystem.IsWindows())
            {
                if (head[0] != (byte)'M' || head[1] != (byte)'Z')
                {
                    return false;
                }
                var peOffset = BitConverter.ToInt32(head.Slice(0x3C, 4));
                if (peOffset < 64 || peOffset > stream.Length - 24)
                {
                    return false;
                }
                stream.Seek(peOffset, SeekOrigin.Begin);
                Span<byte> pe = stackalloc byte[24];
                if (stream.Read(pe) < 24
                    || pe[0] != (byte)'P' || pe[1] != (byte)'E' || pe[2] != 0 || pe[3] != 0)
                {
                    return false;
                }
                var machine = BitConverter.ToUInt16(pe.Slice(4, 2));
                // IMAGE_FILE_MACHINE_AMD64 or IMAGE_FILE_MACHINE_ARM64.
                return machine is 0x8664 or 0xAA64;
            }
            return head[0] == 0x7F && head[1] == (byte)'E'
                && head[2] == (byte)'L' && head[3] == (byte)'F';
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return false;
        }
    }

    /// <summary>Copied from PattN AetherBinaries.IsRunnable: exists, and off Windows an execute bit.</summary>
    public static bool IsRunnable(string file)
    {
        try
        {
            if (!File.Exists(file))
            {
                return false;
            }
            if (OperatingSystem.IsWindows())
            {
                return true;
            }
            const UnixFileMode execute = UnixFileMode.UserExecute | UnixFileMode.GroupExecute | UnixFileMode.OtherExecute;
            return (File.GetUnixFileMode(file) & execute) != 0;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return false;
        }
    }
}

/// <summary>One running core as the supervisor watches and ends it.</summary>
public interface ICoreProcess : IDisposable
{
    int Id { get; }
    DateTime StartedAt { get; }
    bool HasExited { get; }

    /// <summary>Exit code, once exited and its last lines have been read or the drain wait passed.</summary>
    Task<int> Exited { get; }

    /// <summary>Kills the whole tree; true when gone within the wait. Copied discipline: a helper the core started must not survive holding its listener.</summary>
    Task<bool> KillAsync(TimeSpan wait);
}

public sealed partial class CoreProcess : ICoreProcess
{
    /// <summary>Copied from PattN: STATUS_DLL_NOT_FOUND, a core that cannot load prints nothing and exits with this.</summary>
    public const int DllNotFoundExitCode = unchecked((int)0xC0000135);

    private static readonly TimeSpan OutputDrainWait = TimeSpan.FromSeconds(1);

    private readonly Process? _process;
    private readonly SafeProcessHandle? _processHandle;
    private readonly StreamReader? _stdoutReader;
    private readonly StreamReader? _stderrReader;
    private readonly int _pid;
    private int _disposed;
    private int _knownExited;
    private int? _cachedExitCode;
    private readonly Action<string> _onLine;
    private readonly Task _stdout;
    private readonly Task _stderr;

    private CoreProcess(Process process, Action<string> onLine)
    {
        _process = process;
        _pid = process.Id;
        _onLine = onLine;
        StartedAt = StartTimeOf(process);
        // Readers held on this road too, exactly as the
        // suspended road holds its pipe readers, so Dispose
        // closes both roads' streams instead of trusting
        // Process.Dispose to do it.
        _stdoutReader = process.StandardOutput;
        _stderrReader = process.StandardError;
        _stdout = Task.Run(() => PumpAsync(_stdoutReader));
        _stderr = Task.Run(() => PumpAsync(_stderrReader));
        Exited = WaitForExitAsync();
    }

    // Suspended road: raw process handle owned here, readers over
    // the pipe parent ends. The job assignment already happened
    // before resume; JobAssigned says so to the supervisor.
    private CoreProcess(
        int pid, IntPtr processHandle,
        StreamReader stdout, StreamReader stderr,
        Action<string> onLine, DateTime startedAt)
    {
        _pid = pid;
        _processHandle = new SafeProcessHandle(processHandle, ownsHandle: true);
        _stdoutReader = stdout;
        _stderrReader = stderr;
        _onLine = onLine;
        StartedAt = startedAt;
        JobAssigned = true;
        _stdout = Task.Run(() => PumpAsync(stdout));
        _stderr = Task.Run(() => PumpAsync(stderr));
        Exited = WaitForExitAsync();
    }

    public int Id => _pid;
    public DateTime StartedAt { get; }
    public bool HasExited
    {
        get
        {
            if (Volatile.Read(ref _knownExited) != 0)
        {
            // The core is gone, its children may not be: a child
            // in the live job can hold the listener or adapter.
            try { _process?.Kill(entireProcessTree: true); }
            catch { /* already gone is the goal */ }
            return true;
        }
            if (_process is not null)
            {
                try
                {
                    var exited = _process.HasExited;
                    if (exited) Volatile.Write(ref _knownExited, 1);
                    return exited;
                }
                catch (Exception ex) when (ex is InvalidOperationException or ObjectDisposedException)
                {
                    // Disposed is not proof the core exited.
                    return Volatile.Read(ref _knownExited) != 0;
                }
            }
            if (_processHandle is null || _processHandle.IsClosed)
                return false;
            // Exact, unlike an exit-code read: 259 is both
            // STILL_ACTIVE and a code a core could really exit with.
            bool exitedNow;
            try
            {
                exitedNow = WithProcessHandle(handle =>
                    WaitForSingleObject(handle, 0) == WaitObject0);
            }
            catch (ObjectDisposedException) { return false; }
            if (exitedNow) Volatile.Write(ref _knownExited, 1);
            return exitedNow;
        }
    }
    public Task<int> Exited { get; }

    /// <summary>True when the suspended road assigned this core
    /// to its job before resume; the supervisor must not assign
    /// it a second time.</summary>
    internal bool JobAssigned { get; private set; }

    /// <summary>Exit code once exited, null while running.</summary>
    public int? ExitCode
    {
        get
        {
            if (_cachedExitCode is { } cached) return cached;
            if (!HasExited) return null;
            if (_process is not null)
            {
                try
                {
                    _cachedExitCode = _process.ExitCode;
                    return _cachedExitCode;
                }
                catch (InvalidOperationException) { return null; }
            }
            if (_processHandle is null || _processHandle.IsClosed)
                return null;
            try
            {
                _cachedExitCode = WithProcessHandle(handle =>
                    GetExitCodeProcess(handle, out var code)
                        ? unchecked((int)code) : (int?)null);
            }
            catch (ObjectDisposedException) { return null; }
            return _cachedExitCode;
        }
    }

    /// <summary>Bounded synchronous exit wait, the helper's
    /// early-death check. True only when known dead. Polling
    /// HasExited is the verdict, not Process.WaitForExit: that
    /// wait also answers to the redirected output streams, so
    /// a grandchild holding the stdout pipe open could stretch
    /// or falsify a bounded wait over a core already dead.
    /// The poll is capped by the deadline on both roads.</summary>
    public bool WaitForExit(TimeSpan wait)
    {
        var deadlineMs = Environment.TickCount64 +
            (long)Math.Max(0, wait.TotalMilliseconds);
        while (true)
        {
            if (HasExited)
            {
                return true;
            }
            var remainingMs = deadlineMs - Environment.TickCount64;
            if (remainingMs <= 0)
            {
                return HasExited;
            }
            Thread.Sleep((int)Math.Min(10, remainingMs));
        }
    }

    // SafeHandle reference counting keeps the raw handle valid
    // for the whole native call even if Dispose races it; the
    // handle closes only after the last waiter releases it.
    private T WithProcessHandle<T>(Func<IntPtr, T> action)
    {
        var handle = _processHandle!;
        var added = false;
        try
        {
            handle.DangerousAddRef(ref added);
            return action(handle.DangerousGetHandle());
        }
        finally
        {
            if (added) handle.DangerousRelease();
        }
    }

    internal IntPtr ProcessHandleForJob =>
        _process?.Handle ??
        (_processHandle is { IsClosed: false } handle
            ? handle.DangerousGetHandle() : IntPtr.Zero);

    public const string RustLogEnv = "RUST_LOG";

    /// <summary>
    /// How the Aether core is started, copied from PattN
    /// AetherProcess.StartInfo: working folder under user state where its
    /// relative defaults resolve, identity files named explicitly under
    /// user state, inherited AETHER_ and RUST_LOG scrubbed, NO_COLOR=1.
    /// The saved WARP identity is precious; nothing here ever clears it.
    /// </summary>
    public static ProcessStartInfo AetherStartInfo(EngineFolders folders, IReadOnlyList<string> arguments)
    {
        Directory.CreateDirectory(folders.AetherWorkDir);
        var info = BaseStartInfo(folders.AetherFile, folders.AetherWorkDir, arguments);
        var environment = info.Environment;
        foreach (var inherited in environment.Keys.Where(IsCoreSetting).ToList())
        {
            environment.Remove(inherited);
        }
        environment["AETHER_CONFIG"] = Path.Combine(folders.AetherWorkDir, "aether.toml");
        environment["AETHER_MASQUE_CONFIG"] = Path.Combine(folders.AetherWorkDir, "aether-masque.toml");
        environment["AETHER_WG_CONFIG"] = Path.Combine(folders.AetherWorkDir, "aether-wg.toml");
        environment["NO_COLOR"] = "1";
        return info;
    }

    /// <summary>
    /// Xray under the same capture discipline. Adaptation: PattN spawns
    /// Xray through its own ProcessService; WayOut gives both cores one
    /// discipline so logs and kills behave identically.
    /// </summary>
    public static ProcessStartInfo XrayStartInfo(EngineFolders folders, string configFile)
    {
        Directory.CreateDirectory(folders.StateDir);
        var info = BaseStartInfo(folders.XrayFile, folders.StateDir, ["run", "-config", configFile]);
        info.Environment["NO_COLOR"] = "1";
        info.Environment["XRAY_LOCATION_ASSET"] = folders.StateDir;
        return info;
    }

    private static ProcessStartInfo BaseStartInfo(string file, string workDir, IReadOnlyList<string> arguments)
    {
        var info = new ProcessStartInfo
        {
            FileName = file,
            WorkingDirectory = workDir,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = new UTF8Encoding(false),
            StandardErrorEncoding = new UTF8Encoding(false),
        };
        foreach (var argument in arguments)
        {
            info.ArgumentList.Add(argument);
        }
        return info;
    }

    /// <summary>Starts the core; each output line goes to onLine without colour codes, from a pool thread.</summary>
    public static CoreProcess Start(ProcessStartInfo startInfo, Action<string> onLine) =>
        Start(startInfo, onLine, job: null);

    /// <summary>
    /// Starts the core inside the job when one is supplied: on
    /// Windows created suspended, assigned, then resumed, so no
    /// child of the core can be born outside the job. Assignment
    /// or resume failure terminates the suspended core and throws:
    /// failure is a start failure, never a core running unguarded
    /// and never a silent fallback to assign-after-start.
    /// </summary>
    public static CoreProcess Start(
        ProcessStartInfo startInfo, Action<string> onLine,
        CoreJobObject? job)
    {
        if (job is not null && OperatingSystem.IsWindows())
            return StartSuspended(startInfo, onLine, job);
        var process = new Process { StartInfo = startInfo };
        try
        {
            process.Start();
        }
        catch
        {
            process.Dispose();
            throw;
        }
        try
        {
            // The core asks for its settings only on a terminal; a closed pipe has nobody to ask.
            process.StandardInput.Close();
        }
        catch (IOException)
        {
            // It may be gone already.
        }
        var core = new CoreProcess(process, onLine);
        if (job is not null)
        {
            // Off Windows a job instance should not exist (Create
            // returns null there); if one is handed in anyway the
            // same rule holds: assign, or the core does not run.
            try
            {
                job.Assign(process);
                core.JobAssigned = true;
            }
            catch
            {
                core.KillAsync(TimeSpan.FromSeconds(5))
                    .GetAwaiter().GetResult();
                core.Dispose();
                throw;
            }
        }
        return core;
    }

    public async Task<bool> KillAsync(TimeSpan wait)
    {
        if (Volatile.Read(ref _knownExited) != 0) return true;
        // Held process handle, reference counted for the whole
        // kill on the Process road: if the tree kill fails, the
        // fallback terminates through this handle, whose
        // identity is the spawn itself, never a pid that may
        // have been reused. The reference also keeps the number
        // from closing and recycling under a racing Dispose.
        SafeProcessHandle? heldHandle = null;
        var heldRef = false;
        if (_process is not null &&
            Volatile.Read(ref _disposed) == 0)
        {
            try
            {
                heldHandle = _process.SafeHandle;
                heldHandle.DangerousAddRef(ref heldRef);
            }
            catch (Exception ex) when (ex is InvalidOperationException
                or ObjectDisposedException)
            {
                heldHandle = null;
                heldRef = false;
            }
        }
        try
        {
            var treeKilled = false;
            try
            {
                if (_process is not null &&
                    Volatile.Read(ref _disposed) == 0)
                {
                    _process.Kill(entireProcessTree: true);
                    treeKilled = true;
                }
                else if (!HasExited)
                {
                    // Tree kill by pid, the same walk the
                    // Process road takes. PID reuse guard: a
                    // stranger now holding this pid is never
                    // tree-killed; start time is the identity
                    // recorded at spawn.
                    try
                    {
                        using var byPid = Process.GetProcessById(_pid);
                        if (SameStart(byPid))
                        {
                            byPid.Kill(entireProcessTree: true);
                            treeKilled = true;
                        }
                    }
                    catch (Exception ex) when (ex is ArgumentException
                        or InvalidOperationException or Win32Exception
                        or NotSupportedException)
                    {
                        // Fall through to the held-handle road.
                    }
                }
            }
            catch (Exception ex) when (ex is InvalidOperationException
                or Win32Exception or NotSupportedException
                or AggregateException or ObjectDisposedException)
            {
                // Tree kill failed or partly failed: the core
                // may still run, so the fallback below decides,
                // never the exception shape.
            }
            if (!treeKilled && !HasExited)
            {
                // Fallback: terminate the held handle directly.
                // Children may survive this road, but the core
                // itself, holding its listener and adapter, dies
                // by identity, not by pid lookup.
                try
                {
                    if (OperatingSystem.IsWindows() &&
                        heldHandle is not null && heldRef)
                    {
                        TerminateProcess(
                            heldHandle.DangerousGetHandle(), 1);
                    }
                    else if (_processHandle is { IsClosed: false })
                    {
                        WithProcessHandle(handle =>
                            TerminateProcess(handle, 1));
                    }
                    else if (!OperatingSystem.IsWindows() &&
                        _process is not null &&
                        Volatile.Read(ref _disposed) == 0)
                    {
                        _process.Kill(entireProcessTree: false);
                    }
                }
                catch (Exception ex) when (ex is InvalidOperationException
                    or Win32Exception or NotSupportedException
                    or ObjectDisposedException)
                {
                    // Exited meanwhile, or gone while killing.
                }
            }
            if (_processHandle is { IsClosed: false })
            {
                bool waited;
                try
                {
                    waited = await Task.Run(() =>
                        WithProcessHandle(handle => WaitForSingleObject(
                            handle,
                            (uint)Math.Min(
                                Math.Max(0, wait.TotalMilliseconds),
                                int.MaxValue))
                            == WaitObject0)).ConfigureAwait(false);
                }
                catch (ObjectDisposedException) { waited = false; }
                if (waited) Volatile.Write(ref _knownExited, 1);
                return waited;
            }
            if (_process is not null &&
                Volatile.Read(ref _disposed) == 0)
            {
                // Polling verdict, bounded by the wait: a
                // WaitForExitAsync verdict can answer to the
                // output streams a grandchild still holds, and
                // would call a dead core unconfirmed.
                return await PollHasExitedAsync(wait)
                    .ConfigureAwait(false);
            }
            // Disposed before kill: the pid road above already
            // fired; poll the pid table for the bounded wait.
            return await PollPidExitedAsync(wait)
                .ConfigureAwait(false);
        }
        finally
        {
            if (heldRef)
            {
                heldHandle!.DangerousRelease();
            }
        }
    }

    private async Task<bool> PollHasExitedAsync(TimeSpan wait)
    {
        var deadlineMs = Environment.TickCount64 +
            (long)Math.Max(0, wait.TotalMilliseconds);
        while (true)
        {
            if (HasExited)
            {
                return true;
            }
            var remainingMs = deadlineMs - Environment.TickCount64;
            if (remainingMs <= 0)
            {
                return HasExited;
            }
            await Task.Delay((int)Math.Min(25, remainingMs))
                .ConfigureAwait(false);
        }
    }

    /// <summary>Idempotent and race-safe against KillAsync and
    /// the exit watcher. Closing the process handle never kills
    /// the core; the job handle owns that. Dispose alone never
    /// claims the core exited.</summary>
    public void Dispose()
    {
        if (Interlocked.Exchange(ref _disposed, 1) == 0)
        {
            // Readers first, both roads, each guarded so one
            // failing stream cannot strand the rest: a pump
            // blocked on a disposed reader wakes into its
            // closed-pipe road.
            DisposeQuietly(_stdoutReader);
            DisposeQuietly(_stderrReader);
            DisposeQuietly(_process);
            DisposeQuietly(_processHandle);
        }
    }

    private static void DisposeQuietly(IDisposable? value)
    {
        try
        {
            value?.Dispose();
        }
        catch (Exception)
        {
            // Teardown continues: the remaining handles matter
            // more than one stream's complaint.
        }
    }

    /// <summary>Copied from PattN: a variable the core reads settings or its log filter from.</summary>
    public static bool IsCoreSetting(string name)
    {
        var comparison = OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
        return name.StartsWith("AETHER_", comparison) || string.Equals(name, RustLogEnv, comparison);
    }

    /// <summary>Copied from PattN AetherLogLine.StripAnsi.</summary>
    public static string StripAnsi(string line) => AnsiColorRegex().Replace(line, string.Empty);

    [GeneratedRegex("\\x1b\\[[0-9;]*m", RegexOptions.CultureInvariant)]
    private static partial Regex AnsiColorRegex();

    private async Task<int> WaitForExitAsync()
    {
        int exitCode;
        if (_process is not null)
        {
            try
            {
                await _process.WaitForExitAsync().ConfigureAwait(false);
                Volatile.Write(ref _knownExited, 1);
                try { exitCode = _process.ExitCode; }
                catch (InvalidOperationException) { exitCode = -1; }
            }
            catch (ObjectDisposedException)
            {
                await PollPidExitedAsync(Timeout.InfiniteTimeSpan)
                    .ConfigureAwait(false);
                exitCode = -1;
            }
            _cachedExitCode = exitCode;
        }
        else if (_processHandle is not null)
        {
            try
            {
                await Task.Run(() => WithProcessHandle(handle =>
                    WaitForSingleObject(handle, Infinite)))
                    .ConfigureAwait(false);
                Volatile.Write(ref _knownExited, 1);
                exitCode = WithProcessHandle(handle =>
                    GetExitCodeProcess(handle, out var code)
                        ? unchecked((int)code) : -1);
            }
            catch (ObjectDisposedException)
            {
                // Handle closed under the waiter: poll the pid
                // table instead of claiming an exit never seen.
                await PollPidExitedAsync(Timeout.InfiniteTimeSpan)
                    .ConfigureAwait(false);
                exitCode = -1;
            }
            _cachedExitCode = exitCode;
        }
        else exitCode = -1;
        await Task.WhenAny(Task.WhenAll(_stdout, _stderr), Task.Delay(OutputDrainWait)).ConfigureAwait(false);
        return exitCode;
    }

    private async Task<bool> PollPidExitedAsync(TimeSpan wait)
    {
        var deadlineMs = wait == Timeout.InfiniteTimeSpan
            ? long.MaxValue
            : Environment.TickCount64 +
                (long)Math.Max(0, wait.TotalMilliseconds);
        while (true)
        {
            try
            {
                using var byPid = Process.GetProcessById(_pid);
                if (byPid.HasExited || !SameStart(byPid))
                {
                    Volatile.Write(ref _knownExited, 1);
                    return true;
                }
            }
            catch (Exception ex) when (ex is ArgumentException
                or InvalidOperationException or Win32Exception
                or NotSupportedException)
            {
                Volatile.Write(ref _knownExited, 1);
                return true;
            }
            var remainingMs = deadlineMs - Environment.TickCount64;
            if (remainingMs <= 0) return HasExited;
            await Task.Delay((int)Math.Min(25, remainingMs))
                .ConfigureAwait(false);
        }
    }

    // One core line is bounded. ReadLineAsync accumulated
    // without limit, so a core spewing one endless line (a
    // stuck debug print, a binary dump on a broken road) grew
    // memory until the log cap truncation far downstream, and
    // the pump never delivered anything. Now the first
    // MaxCoreLineChars are kept, the rest of that line is
    // drained and dropped, and a marker says so; the next line
    // pumps normally. 8192 chars is far past any real Aether
    // or Xray line, gateway capture included.
    private const int MaxCoreLineChars = 8192;

    private async Task PumpAsync(StreamReader reader)
    {
        var chunk = new char[4096];
        var line = new System.Text.StringBuilder();
        var overflow = false;
        var skipLf = false;

        void Emit()
        {
            var text = overflow
                ? line.ToString() + " <core line truncated>"
                : line.ToString();
            line.Clear();
            overflow = false;
            try
            {
                _onLine(StripAnsi(text));
            }
            catch (Exception)
            {
                // A line that cannot be handled must not stop the pump.
            }
        }

        try
        {
            int read;
            while ((read = await reader.ReadAsync(chunk.AsMemory())
                       .ConfigureAwait(false)) > 0)
            {
                for (var i = 0; i < read; i++)
                {
                    var c = chunk[i];
                    if (skipLf)
                    {
                        skipLf = false;
                        if (c == '\n')
                        {
                            continue;
                        }
                    }
                    if (c == '\r' || c == '\n')
                    {
                        // ReadLine's terminators, kept: CR, LF and
                        // CRLF each end exactly one line.
                        Emit();
                        skipLf = c == '\r';
                    }
                    else if (line.Length < MaxCoreLineChars)
                    {
                        line.Append(c);
                    }
                    else
                    {
                        overflow = true;
                    }
                }
            }
            // Final partial line with no terminator, as ReadLine
            // delivered it; a stream ending on a terminator
            // delivers nothing extra.
            if (line.Length > 0 || overflow)
            {
                Emit();
            }
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException or InvalidOperationException)
        {
            // The pipe closed with the process.
        }
    }

    private bool SameStart(Process process)
    {
        try
        {
            return Math.Abs((process.StartTime.ToUniversalTime()
                - StartedAt).Ticks) < TimeSpan.TicksPerSecond;
        }
        catch (Exception ex) when (ex is InvalidOperationException
            or Win32Exception or NotSupportedException)
        {
            return false;
        }
    }

    private static DateTime StartTimeOf(Process process)
    {
        try
        {
            return process.StartTime.ToUniversalTime();
        }
        catch (Exception ex) when (ex is InvalidOperationException or Win32Exception or NotSupportedException)
        {
            return DateTime.UtcNow;
        }
    }

    // ---- create-suspended, assign, resume ---------------------
    // Founded Win32 shape: CREATE_SUSPENDED holds the core before
    // its first instruction, AssignProcessToJobObject puts it in
    // the kill-on-close job, ResumeThread lets it run. Children
    // it spawns are born in the job. Every failure after creation
    // terminates the suspended core; nothing runs unassigned.

    private const uint CreateSuspended = 0x00000004;
    private const uint CreateNoWindow = 0x08000000;
    private const uint CreateUnicodeEnvironment = 0x00000400;
    private const uint ExtendedStartupInfoPresent = 0x00080000;
    private const uint StartFUseStdHandles = 0x00000100;
    private const uint HandleFlagInherit = 0x00000001;
    private const uint WaitObject0 = 0;
    private const uint Infinite = 0xFFFFFFFF;
    private static readonly IntPtr ProcThreadAttributeHandleList =
        new(0x00020002);

    private static CoreProcess StartSuspended(
        ProcessStartInfo startInfo, Action<string> onLine,
        CoreJobObject job)
    {
        // A relative core path would make CreateProcess search,
        // and an elevated helper must never search for its core.
        // Cores are absolute by construction (EngineFolders, the
        // helper whitelist); anything else refuses by name.
        if (!Path.IsPathFullyQualified(startInfo.FileName))
            throw new InvalidOperationException(
                $"core path is not absolute, refusing suspended spawn: {startInfo.FileName}");
        var security = new SecurityAttributes
        {
            Length = Marshal.SizeOf<SecurityAttributes>(),
            InheritHandle = true,
        };
        IntPtr stdinRead = IntPtr.Zero, stdinWrite = IntPtr.Zero;
        IntPtr stdoutRead = IntPtr.Zero, stdoutWrite = IntPtr.Zero;
        IntPtr stderrRead = IntPtr.Zero, stderrWrite = IntPtr.Zero;
        IntPtr attributeList = IntPtr.Zero;
        IntPtr handleList = IntPtr.Zero;
        IntPtr environment = IntPtr.Zero;
        var attributeListReady = false;
        try
        {
            if (!CreatePipe(out stdinRead, out stdinWrite, ref security, 0) ||
                !CreatePipe(out stdoutRead, out stdoutWrite, ref security, 0) ||
                !CreatePipe(out stderrRead, out stderrWrite, ref security, 0))
                throw new Win32Exception(Marshal.GetLastWin32Error(),
                    "CreatePipe for core std handles failed");
            // Parent ends never inherit; the child ends inherit
            // through the explicit handle list below, and nothing
            // else does: no pipe, job or socket handle leaks into
            // the core by accident.
            foreach (var parentEnd in new[] { stdinWrite, stdoutRead, stderrRead })
                if (!SetHandleInformation(parentEnd, HandleFlagInherit, 0))
                    throw new Win32Exception(Marshal.GetLastWin32Error(),
                        "SetHandleInformation for core pipe failed");

            var listSize = IntPtr.Zero;
            InitializeProcThreadAttributeList(
                IntPtr.Zero, 1, 0, ref listSize);
            var sizingError = Marshal.GetLastWin32Error();
            // The sizing call is expected to fail with
            // ERROR_INSUFFICIENT_BUFFER (122) and report the size.
            if (listSize == IntPtr.Zero || sizingError != 122)
                throw new Win32Exception(sizingError,
                    "InitializeProcThreadAttributeList sizing failed");
            attributeList = Marshal.AllocHGlobal(listSize);
            if (!InitializeProcThreadAttributeList(
                    attributeList, 1, 0, ref listSize))
                throw new Win32Exception(Marshal.GetLastWin32Error(),
                    "InitializeProcThreadAttributeList failed");
            attributeListReady = true;
            handleList = Marshal.AllocHGlobal(3 * IntPtr.Size);
            Marshal.WriteIntPtr(handleList, 0, stdinRead);
            Marshal.WriteIntPtr(handleList, IntPtr.Size, stdoutWrite);
            Marshal.WriteIntPtr(handleList, 2 * IntPtr.Size, stderrWrite);
            if (!UpdateProcThreadAttribute(
                    attributeList, 0, ProcThreadAttributeHandleList,
                    handleList, new IntPtr(3 * IntPtr.Size),
                    IntPtr.Zero, IntPtr.Zero))
                throw new Win32Exception(Marshal.GetLastWin32Error(),
                    "UpdateProcThreadAttribute handle list failed");

            var startup = new StartupInfoEx
            {
                StartupInfo = new StartupInfo
                {
                    Size = Marshal.SizeOf<StartupInfoEx>(),
                    Flags = StartFUseStdHandles,
                    StdInput = stdinRead,
                    StdOutput = stdoutWrite,
                    StdError = stderrWrite,
                },
                AttributeList = attributeList,
            };
            var commandText = BuildCommandLine(
                startInfo.FileName, startInfo.ArgumentList);
            // CreateProcess may write into the buffer; give it room.
            var commandLine = new StringBuilder(
                commandText, commandText.Length + 16);
            environment = EnvironmentBlock(startInfo.Environment);
            var created = CreateProcessW(
                startInfo.FileName, commandLine, IntPtr.Zero, IntPtr.Zero,
                inheritHandles: true,
                CreateSuspended | CreateNoWindow |
                    CreateUnicodeEnvironment | ExtendedStartupInfoPresent,
                environment,
                string.IsNullOrEmpty(startInfo.WorkingDirectory)
                    ? null
                    : startInfo.WorkingDirectory,
                ref startup, out var processInfo);
            var createError = Marshal.GetLastWin32Error();
            // Child ends belong to the child now, or to nobody.
            ClosePipeEnd(ref stdinRead);
            ClosePipeEnd(ref stdoutWrite);
            ClosePipeEnd(ref stderrWrite);
            // Closed stdin pipe, the PattN road: nobody to ask.
            ClosePipeEnd(ref stdinWrite);
            if (!created)
                throw new Win32Exception(createError,
                    $"CreateProcess suspended failed for {startInfo.FileName}");
            StreamReader? stdout = null;
            StreamReader? stderr = null;
            try
            {
                var startedAt = CreationTimeOf(processInfo.Process);
                job.AssignHandle(processInfo.Process,
                    checked((int)processInfo.ProcessId));
                if (ResumeThread(processInfo.Thread) == uint.MaxValue)
                    throw new Win32Exception(Marshal.GetLastWin32Error(),
                        "ResumeThread for assigned core failed");
                stdout = PipeReader(ref stdoutRead);
                stderr = PipeReader(ref stderrRead);
                return new CoreProcess(
                    checked((int)processInfo.ProcessId),
                    processInfo.Process,
                    stdout, stderr, onLine, startedAt);
            }
            catch
            {
                // Assigned or not, resumed or not: a core that did
                // not complete assign-then-resume never runs, and
                // a reader already built never leaks its pipe.
                stdout?.Dispose();
                stderr?.Dispose();
                TerminateProcess(processInfo.Process, 1);
                WaitForSingleObject(processInfo.Process, 5000);
                CloseHandle(processInfo.Process);
                throw;
            }
            finally
            {
                CloseHandle(processInfo.Thread);
            }
        }
        finally
        {
            ClosePipeEnd(ref stdinRead);
            ClosePipeEnd(ref stdinWrite);
            ClosePipeEnd(ref stdoutRead);
            ClosePipeEnd(ref stdoutWrite);
            ClosePipeEnd(ref stderrRead);
            ClosePipeEnd(ref stderrWrite);
            if (attributeListReady)
                DeleteProcThreadAttributeList(attributeList);
            if (attributeList != IntPtr.Zero)
                Marshal.FreeHGlobal(attributeList);
            if (handleList != IntPtr.Zero)
                Marshal.FreeHGlobal(handleList);
            if (environment != IntPtr.Zero)
                Marshal.FreeHGlobal(environment);
        }
    }

    private static void ClosePipeEnd(ref IntPtr handle)
    {
        if (handle != IntPtr.Zero)
        {
            CloseHandle(handle);
            handle = IntPtr.Zero;
        }
    }

    private static StreamReader PipeReader(ref IntPtr handle)
    {
        var owned = handle;
        handle = IntPtr.Zero; // ownership moves, success or failure
        FileStream? stream = null;
        try
        {
            stream = new FileStream(
                new SafeFileHandle(owned, ownsHandle: true),
                FileAccess.Read, bufferSize: 4096, isAsync: false);
            return new StreamReader(
                stream, new UTF8Encoding(false),
                detectEncodingFromByteOrderMarks: false);
        }
        catch
        {
            if (stream is not null) stream.Dispose();
            else CloseHandle(owned);
            throw;
        }
    }

    private static DateTime CreationTimeOf(IntPtr processHandle)
    {
        try
        {
            if (GetProcessTimes(processHandle, out var creation,
                    out _, out _, out _) && creation > 0)
                return DateTime.FromFileTimeUtc(creation);
        }
        catch (ArgumentOutOfRangeException)
        {
            // Fall through to now; the pid-file start check only
            // needs the second it started in.
        }
        return DateTime.UtcNow;
    }

    /// <summary>
    /// Command line for CreateProcess: the exe path first, then
    /// each argument quoted by the CommandLineToArgvW rules, so
    /// the core parses back exactly the ArgumentList it was given.
    /// Pure, tests pin the vectors.
    /// </summary>
    internal static string BuildCommandLine(
        string fileName, IEnumerable<string> arguments) =>
        // argv0 always quoted: the exe path is the one token a
        // space in an install folder must never split, and the
        // quoted form parses back identically everywhere.
        string.Join(" ", new[] { QuoteAlways(fileName) }
            .Concat(arguments.Select(QuoteArgument)));

    private static string QuoteAlways(string argument)
    {
        // Same CommandLineToArgvW escaping as QuoteArgument, but
        // the quotes stand even when nothing forces them. A path
        // already carrying its quotes passes through untouched.
        if (argument.Length >= 2 && argument[0] == '"' &&
            argument[^1] == '"')
            return argument;
        var quoted = new StringBuilder(argument.Length + 2);
        quoted.Append('"');
        var backslashes = 0;
        foreach (var c in argument)
        {
            if (c == '\\')
            {
                backslashes++;
                continue;
            }
            quoted.Append('\\', c == '"' ? backslashes * 2 + 1
                : backslashes);
            quoted.Append(c);
            backslashes = 0;
        }
        quoted.Append('\\', backslashes * 2);
        quoted.Append('"');
        return quoted.ToString();
    }

    internal static string QuoteArgument(string argument)
    {
        if (argument.Length > 0 &&
            argument.IndexOfAny([' ', '\t', '\n', '\v', '"']) < 0)
            return argument;
        var quoted = new StringBuilder(argument.Length + 2);
        quoted.Append('"');
        var backslashes = 0;
        foreach (var c in argument)
        {
            if (c == '\\')
            {
                backslashes++;
                continue;
            }
            if (c == '"')
            {
                // Backslashes before a quote double, the quote
                // itself escapes.
                quoted.Append('\\', backslashes * 2 + 1);
                quoted.Append('"');
            }
            else
            {
                quoted.Append('\\', backslashes);
                quoted.Append(c);
            }
            backslashes = 0;
        }
        // Trailing backslashes double so they cannot escape the
        // closing quote.
        quoted.Append('\\', backslashes * 2);
        quoted.Append('"');
        return quoted.ToString();
    }

    /// <summary>
    /// Unicode environment block, sorted as CreateProcess
    /// expects, double-null terminated. Null values drop the
    /// variable; a key with an embedded equals sign drops too,
    /// except the per-drive =X: shape Windows itself keeps.
    /// Pure text shape, tests pin it.
    /// </summary>
    internal static string BuildEnvironmentBlockText(
        IEnumerable<KeyValuePair<string, string?>> environment)
    {
        var block = new StringBuilder();
        foreach (var entry in environment
                     .Where(e => e.Value is not null &&
                         e.Key.Length > 0 &&
                         (!e.Key.Contains('=') ||
                          // Per-drive current-directory vars are
                          // the one legal equals key: =C: exactly.
                          (e.Key.Length == 3 && e.Key[0] == '=' &&
                           char.IsAsciiLetter(e.Key[1]) &&
                           e.Key[2] == ':')))
                     .OrderBy(e => e.Key, StringComparer.OrdinalIgnoreCase))
        {
            block.Append(entry.Key).Append('=').Append(entry.Value)
                .Append('\0');
        }
        if (block.Length == 0) block.Append('\0');
        block.Append('\0');
        return block.ToString();
    }

    private static IntPtr EnvironmentBlock(
        IEnumerable<KeyValuePair<string, string?>> environment)
    {
        var bytes = Encoding.Unicode.GetBytes(
            BuildEnvironmentBlockText(environment));
        var block = Marshal.AllocHGlobal(bytes.Length);
        Marshal.Copy(bytes, 0, block, bytes.Length);
        return block;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SecurityAttributes
    {
        public int Length;
        public IntPtr SecurityDescriptor;
        [MarshalAs(UnmanagedType.Bool)]
        public bool InheritHandle;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct StartupInfo
    {
        public int Size;
        public IntPtr Reserved;
        public IntPtr Desktop;
        public IntPtr Title;
        public uint X;
        public uint Y;
        public uint XSize;
        public uint YSize;
        public uint XCountChars;
        public uint YCountChars;
        public uint FillAttribute;
        public uint Flags;
        public ushort ShowWindow;
        public ushort Reserved2Size;
        public IntPtr Reserved2;
        public IntPtr StdInput;
        public IntPtr StdOutput;
        public IntPtr StdError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct StartupInfoEx
    {
        public StartupInfo StartupInfo;
        public IntPtr AttributeList;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ProcessInformation
    {
        public IntPtr Process;
        public IntPtr Thread;
        public uint ProcessId;
        public uint ThreadId;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CreatePipe(
        out IntPtr readPipe, out IntPtr writePipe,
        ref SecurityAttributes pipeAttributes, uint size);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetHandleInformation(
        IntPtr handle, uint mask, uint flags);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool InitializeProcThreadAttributeList(
        IntPtr attributeList, uint attributeCount, uint flags,
        ref IntPtr size);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool UpdateProcThreadAttribute(
        IntPtr attributeList, uint flags, IntPtr attribute,
        IntPtr value, IntPtr size, IntPtr previousValue,
        IntPtr returnSize);

    [DllImport("kernel32.dll")]
    private static extern void DeleteProcThreadAttributeList(
        IntPtr attributeList);

    [DllImport("kernel32.dll", SetLastError = true,
        CharSet = CharSet.Unicode)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CreateProcessW(
        string? applicationName, StringBuilder commandLine,
        IntPtr processAttributes, IntPtr threadAttributes,
        [MarshalAs(UnmanagedType.Bool)] bool inheritHandles,
        uint creationFlags, IntPtr environment,
        string? currentDirectory, ref StartupInfoEx startupInfo,
        out ProcessInformation processInformation);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint ResumeThread(IntPtr thread);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool TerminateProcess(
        IntPtr process, uint exitCode);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint WaitForSingleObject(
        IntPtr handle, uint milliseconds);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetExitCodeProcess(
        IntPtr process, out uint exitCode);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetProcessTimes(
        IntPtr process, out long creationTime, out long exitTime,
        out long kernelTime, out long userTime);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CloseHandle(IntPtr handle);
}

/// <summary>
/// Leftover cores from a previous crash, plan section 10 orphan sweep.
/// Shape copied from PattN AetherLeftovers, simplified for Windows: pid
/// file holds pid and start ticks; a living process is killed only when
/// its program path and start time both match, so a reused pid belonging
/// to another program is never killed.
/// </summary>
public static class CoreLeftovers
{
    public static string Format(int pid, DateTime startedAt) =>
        string.Create(CultureInfo.InvariantCulture, $"{pid} {startedAt.ToUniversalTime().Ticks}");

    public static (int Pid, long StartTicks)? Parse(string? text)
    {
        var words = (text ?? string.Empty).Split(' ', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        if (words.Length != 2
            || !int.TryParse(words[0], NumberStyles.None, CultureInfo.InvariantCulture, out var pid)
            || pid <= 0
            || !long.TryParse(words[1], NumberStyles.None, CultureInfo.InvariantCulture, out var ticks))
        {
            return null;
        }
        return (pid, ticks);
    }

    public static void Write(string pidFile, ICoreProcess process, DecisiveLog log)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(pidFile)!);
            File.WriteAllText(pidFile, Format(process.Id, process.StartedAt));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            log.Info("engine", $"pid file could not be written: {ex.GetType().Name}");
        }
    }

    public static void Delete(string pidFile)
    {
        try
        {
            File.Delete(pidFile);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
        }
    }

    /// <summary>
    /// Kills the leftover the pid file names when it still runs and
    /// matches. The record is deleted only once the process is gone
    /// or proven not ours. M6: a kill that times out, or a live
    /// process this user cannot inspect, keeps its record so the
    /// next start reaps again instead of orphaning a core holding
    /// its listener with nobody remembering it.
    /// </summary>
    public static void Reap(string pidFile, string coreFile, DecisiveLog log, Func<int, bool>? isLive = null)
    {
        string text;
        try
        {
            if (!File.Exists(pidFile))
            {
                return;
            }
            text = File.ReadAllText(pidFile);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return;
        }
        var entry = Parse(text);
        if (entry is not { } found)
        {
            Delete(pidFile);
            return;
        }
        if (isLive?.Invoke(found.Pid) == true)
        {
            return; // Our own running core; its record stays.
        }
        try
        {
            using var process = Process.GetProcessById(found.Pid);
            if (process.HasExited)
            {
                Delete(pidFile);
                return;
            }
            var started = process.StartTime.ToUniversalTime().Ticks;
            using var module = process.MainModule;
            var path = module?.FileName;
            var sameStart = Math.Abs(started - found.StartTicks) < TimeSpan.TicksPerSecond;
            var comparison = OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
            if (!sameStart || path == null
                || !string.Equals(Path.GetFullPath(path), Path.GetFullPath(coreFile), comparison))
            {
                // Proven not ours: a reused pid belonging to another
                // program is never killed and its stale record goes.
                Delete(pidFile);
                return;
            }
            log.Info("engine", $"killing leftover core pid={found.Pid}");
            process.Kill(entireProcessTree: true);
            if (process.WaitForExit(2000))
            {
                Delete(pidFile);
            }
            else
            {
                log.Incident("engine",
                    ("problem", "leftover-kill-timeout"),
                    ("pid", found.Pid.ToString(CultureInfo.InvariantCulture)));
                // Record kept: the orphan is still named for next start.
            }
        }
        catch (ArgumentException)
        {
            Delete(pidFile); // No such process any more.
        }
        catch (Exception ex) when (ex is InvalidOperationException or Win32Exception or NotSupportedException)
        {
            // A live process this user may not inspect could still be
            // our core. Keep the record; start-time and path checks
            // guard the next reap against pid reuse.
            log.Incident("engine",
                ("problem", "leftover-unverifiable"),
                ("pid", found.Pid.ToString(CultureInfo.InvariantCulture)),
                ("error", ex.GetType().Name));
        }
    }
}

/// <summary>
/// p-xray-p discipline, plan section 3: the running Xray is a
/// byte-identical copy of the pinned core, SHA-256 checked against
/// pins.env, update refused while the copy is in use, and cannot-equal
/// means do not run. The caller supplies the pinned hash; this class
/// never trusts a file because of its name.
/// </summary>
public static class RunningCoreCopy
{
    public static bool Ensure(string pinnedFile, string runningFile, string expectedSha256, DecisiveLog log)
    {
        if (HashMatches(runningFile, expectedSha256))
        {
            return true;
        }
        if (!HashMatches(pinnedFile, expectedSha256))
        {
            log.Incident("preflight", ("core", "xray"), ("problem", "pinned-hash-mismatch"));
            return false;
        }
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(runningFile))!);
            var temp = runningFile + ".tmp";
            File.Copy(pinnedFile, temp, overwrite: true);
            if (!HashMatches(temp, expectedSha256))
            {
                File.Delete(temp);
                log.Incident("preflight", ("core", "xray"), ("problem", "copy-hash-mismatch"));
                return false;
            }
            // A running copy is locked on Windows; the move then fails
            // and the update is refused rather than forced.
            File.Move(temp, runningFile, overwrite: true);
            return HashMatches(runningFile, expectedSha256);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            log.Incident("preflight",
                ("core", "xray"), ("problem", "copy-refused"), ("error", ex.GetType().Name));
            return false;
        }
    }

    private static bool HashMatches(string file, string expectedSha256)
    {
        try
        {
            if (!File.Exists(file))
            {
                return false;
            }
            using var stream = File.OpenRead(file);
            var hash = System.Security.Cryptography.SHA256.HashData(stream);
            return string.Equals(
                Convert.ToHexString(hash), expectedSha256, StringComparison.OrdinalIgnoreCase);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return false;
        }
    }
}
