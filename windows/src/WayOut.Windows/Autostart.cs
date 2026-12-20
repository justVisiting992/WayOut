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

    public static bool Set(bool enabled, string exePath, bool connectOnStart)
    {
        RunSchtasks("/Delete", "/TN", TaskName, "/F");
        if (!enabled) return true;
        var xmlPath = Path.Combine(Path.GetTempPath(), $"wayout-task-{Guid.NewGuid():N}.xml");
        try
        {
            File.WriteAllText(xmlPath, BuildTaskXml(exePath, connectOnStart),
                System.Text.Encoding.Unicode);
            return RunSchtasks("/Create", "/TN", TaskName, "/XML", xmlPath, "/F");
        }
        finally { try { File.Delete(xmlPath); } catch { /* temp litter only */ } }
    }

    // PattN CreateSchtasksStartInfo shape, copied.
    private static bool RunSchtasks(params string[] arguments)
    {
        var psi = new ProcessStartInfo
        {
            FileName = "schtasks.exe",
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        foreach (var argument in arguments) psi.ArgumentList.Add(argument);
        using var process = Process.Start(psi);
        if (process is null) return false;
        process.StandardOutput.ReadToEndAsync();
        process.StandardError.ReadToEndAsync();
        process.WaitForExit();
        return process.ExitCode == 0;
    }
}

// Single instance always (plan section 6): a named mutex, the
// second launch signals the first to focus its window and exits.
public sealed class SingleInstance : IDisposable
{
    private readonly Mutex _mutex;
    private readonly EventWaitHandle _focusSignal;
    public bool IsFirst { get; }

    public SingleInstance(string name, Action onFocusRequested)
    {
        _mutex = new Mutex(true, $@"Local\{name}", out var created);
        IsFirst = created;
        _focusSignal = new EventWaitHandle(false, EventResetMode.AutoReset,
            $@"Local\{name}-focus");
        if (IsFirst)
        {
            var thread = new Thread(() =>
            {
                while (_focusSignal.WaitOne()) onFocusRequested();
            }) { IsBackground = true };
            thread.Start();
        }
        else _focusSignal.Set();
    }

    public void Dispose() { _focusSignal.Dispose(); _mutex.Dispose(); }
}
