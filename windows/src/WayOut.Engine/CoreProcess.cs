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

using System.ComponentModel;
using System.Diagnostics;
using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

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

    private readonly Process _process;
    private readonly Action<string> _onLine;
    private readonly Task _stdout;
    private readonly Task _stderr;

    private CoreProcess(Process process, Action<string> onLine)
    {
        _process = process;
        _onLine = onLine;
        StartedAt = StartTimeOf(process);
        _stdout = Task.Run(() => PumpAsync(process.StandardOutput));
        _stderr = Task.Run(() => PumpAsync(process.StandardError));
        Exited = WaitForExitAsync();
    }

    public int Id => _process.Id;
    public DateTime StartedAt { get; }
    public bool HasExited => _process.HasExited;
    public Task<int> Exited { get; }

    /// <summary>The process itself, for the Job Object assignment.</summary>
    internal Process Process => _process;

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
    public static CoreProcess Start(ProcessStartInfo startInfo, Action<string> onLine)
    {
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
        return new CoreProcess(process, onLine);
    }

    public async Task<bool> KillAsync(TimeSpan wait)
    {
        try
        {
            _process.Kill(entireProcessTree: true);
        }
        catch (Exception ex) when (ex is InvalidOperationException or Win32Exception or NotSupportedException or AggregateException)
        {
            // Exited already, or gone while its tree was walked.
        }
        try
        {
            await _process.WaitForExitAsync().WaitAsync(wait).ConfigureAwait(false);
            return true;
        }
        catch (TimeoutException)
        {
            return false;
        }
        catch (InvalidOperationException)
        {
            return true;
        }
    }

    public void Dispose() => _process.Dispose();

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
        await _process.WaitForExitAsync().ConfigureAwait(false);
        int exitCode;
        try
        {
            exitCode = _process.ExitCode;
        }
        catch (InvalidOperationException)
        {
            exitCode = -1;
        }
        await Task.WhenAny(Task.WhenAll(_stdout, _stderr), Task.Delay(OutputDrainWait)).ConfigureAwait(false);
        return exitCode;
    }

    private async Task PumpAsync(StreamReader reader)
    {
        try
        {
            while (await reader.ReadLineAsync().ConfigureAwait(false) is { } line)
            {
                try
                {
                    _onLine(StripAnsi(line));
                }
                catch (Exception)
                {
                    // A line that cannot be handled must not stop the pump.
                }
            }
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException or InvalidOperationException)
        {
            // The pipe closed with the process.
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

    /// <summary>Kills the leftover the pid file names when it still runs and matches; removes the file either way.</summary>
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
        if (entry is { } found && isLive?.Invoke(found.Pid) != true)
        {
            try
            {
                using var process = Process.GetProcessById(found.Pid);
                var started = process.StartTime.ToUniversalTime().Ticks;
                var path = process.MainModule?.FileName;
                var sameStart = Math.Abs(started - found.StartTicks) < TimeSpan.TicksPerSecond;
                var comparison = OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
                if (sameStart && path != null
                    && string.Equals(Path.GetFullPath(path), Path.GetFullPath(coreFile), comparison))
                {
                    log.Info("engine", $"killing leftover core pid={found.Pid}");
                    process.Kill(entireProcessTree: true);
                    process.WaitForExit(2000);
                }
            }
            catch (Exception ex) when (ex is ArgumentException or InvalidOperationException or Win32Exception or NotSupportedException)
            {
                // No such process any more, or none this user may read.
            }
        }
        Delete(pidFile);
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
