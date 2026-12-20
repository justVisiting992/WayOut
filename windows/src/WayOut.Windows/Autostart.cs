// Founded road copied from PattN AutoStartupHandler (schtasks.exe
// with an XML task definition, ArgumentList, no shell), with the
// plan section 3/6 adaptations named: ONE autostart road, per-user
// Task Scheduler with a 30 second logon delay, LeastPrivilege so
// the GUI never elevates, no duplicate Run-key entry (PattN writes
// the Run key when not admin and a task when admin, two roads),
// connect-on-start is a separate argument from start-on-login.
using System.Diagnostics;
using System.Security;

namespace WayOut.Windows;

public static class Autostart
{
    public const string TaskName = "WayOut";
    public const string ConnectArgument = "--connect-on-start";

    // Pure XML builder, unit-testable without schtasks.
    public static string BuildTaskXml(string exePath, bool connectOnStart)
    {
        var args = connectOnStart ? ConnectArgument : "";
        var dir = Path.GetDirectoryName(exePath) ?? "";
        return $"""
            <?xml version="1.0" encoding="UTF-16"?>
            <Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
              <RegistrationInfo><Description>WayOut</Description></RegistrationInfo>
              <Triggers>
                <LogonTrigger><Enabled>true</Enabled><Delay>PT30S</Delay></LogonTrigger>
              </Triggers>
              <Principals>
                <Principal id="Author"><LogonType>InteractiveToken</LogonType>
                <RunLevel>LeastPrivilege</RunLevel></Principal>
              </Principals>
              <Settings>
                <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
                <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
                <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
                <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
              </Settings>
              <Actions Context="Author">
                <Exec><Command>{SecurityElement.Escape(exePath)}</Command>
                <Arguments>{args}</Arguments>
                <WorkingDirectory>{SecurityElement.Escape(dir)}</WorkingDirectory></Exec>
              </Actions>
            </Task>
            """;
    }

    /// <summary>System32 schtasks by full path, never PATH lookup:
    /// a schtasks.exe planted beside the app or earlier on PATH
    /// must not be what runs.</summary>
    internal static string SchtasksPath(string systemDirectory) =>
        Path.Combine(systemDirectory, "schtasks.exe");

    private static string SchtasksExe()
    {
        var system = Environment.GetFolderPath(
            Environment.SpecialFolder.System);
        return SchtasksPath(string.IsNullOrEmpty(system)
            ? @"C:\Windows\System32"
            : system);
    }

    public static bool Set(bool enabled, string exePath, bool connectOnStart) =>
        SetWith(enabled, exePath, connectOnStart,
            args => RunSchtasks(args));

    /// <summary>Create-then-delete ordering, pure over the runner:
    /// enabling creates with /F over any existing task, so a failed
    /// create leaves the old working task standing. The old road
    /// deleted first and a failed create left no autostart at all.
    /// Disabling deletes, and an already-absent task is success.</summary>
    internal static bool SetWith(
        bool enabled, string exePath, bool connectOnStart,
        Func<string[], bool> runSchtasks)
    {
        if (!enabled)
        {
            return runSchtasks(["/Delete", "/TN", TaskName, "/F"]) ||
                !runSchtasks(["/Query", "/TN", TaskName]);
        }
        if (!Path.IsPathFullyQualified(exePath) ||
            !exePath.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) ||
            exePath.StartsWith(@"\\", StringComparison.Ordinal))
        {
            return false;
        }
        var xmlPath = Path.Combine(Path.GetTempPath(), $"wayout-task-{Guid.NewGuid():N}.xml");
        try
        {
            File.WriteAllText(xmlPath, BuildTaskXml(exePath, connectOnStart),
                System.Text.Encoding.Unicode);
            return runSchtasks(
                ["/Create", "/TN", TaskName, "/XML", xmlPath, "/F"]);
        }
        finally { try { File.Delete(xmlPath); } catch { /* temp litter only */ } }
    }

    // PattN CreateSchtasksStartInfo shape, copied, with a bounded
    // wait: schtasks hanging must not hang the settings toggle.
    private static bool RunSchtasks(string[] arguments)
    {
        var psi = new ProcessStartInfo
        {
            FileName = SchtasksExe(),
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        foreach (var argument in arguments) psi.ArgumentList.Add(argument);
        using var process = Process.Start(psi);
        if (process is null) return false;
        var stdout = process.StandardOutput.ReadToEndAsync();
        var stderr = process.StandardError.ReadToEndAsync();
        if (!process.WaitForExit(15000))
        {
            try
            {
                process.Kill(entireProcessTree: true);
                process.WaitForExit(5000);
            }
            catch (InvalidOperationException)
            {
                // Already gone; the timeout verdict stands.
            }
            return false;
        }
        // Drain to completion so no pipe writer is left blocked.
        Task.WaitAll([stdout, stderr], 5000);
        return process.ExitCode == 0;
    }
}

// Single instance always (plan section 6): a named mutex, the
// second launch signals the first to focus its window and exits.
public sealed class SingleInstance : IDisposable
{
    private readonly Mutex _mutex;
    private readonly EventWaitHandle _focusSignal;
    private Thread? _thread;
    private volatile bool _stopping;
    public bool IsFirst { get; }

    public SingleInstance(string name, Action onFocusRequested)
    {
        _mutex = new Mutex(true, $@"Local\{name}", out var created);
        IsFirst = created;
        _focusSignal = new EventWaitHandle(false, EventResetMode.AutoReset,
            $@"Local\{name}-focus");
        if (IsFirst)
        {
            _thread = new Thread(() =>
            {
                while (!_stopping && _focusSignal.WaitOne())
                {
                    if (!_stopping)
                    {
                        onFocusRequested();
                    }
                }
            }) { IsBackground = true };
            _thread.Start();
        }
        else _focusSignal.Set();
    }

    public void Dispose()
    {
        // Wake the focus thread and give it a bounded moment to
        // leave before the handles go; disposing under a blocked
        // WaitOne is the crash shape this avoids.
        _stopping = true;
        try { _focusSignal.Set(); } catch (ObjectDisposedException) { }
        _thread?.Join(2000);
        _focusSignal.Dispose();
        if (IsFirst)
        {
            try { _mutex.ReleaseMutex(); }
            catch (ApplicationException) { /* not owned on this thread */ }
        }
        _mutex.Dispose();
    }
}
