// SPDX-License-Identifier: GPL-3.0-only
// Terminal proxy, plan sections 3 and 6 (M2).
//
// Copied from PattN StatusBarViewModel.CopyProxyCmdToClipboard (read
// 2026-12-20): clipboard text with http, https and all proxy lines in
// both cases for cmd, plus PowerShell $env: lines, generated from the
// live local port. PattN is clipboard only.
//
// Adaptations, named:
// 1. Per-shell copy text instead of one combined block: cmd,
//    PowerShell, Git Bash, and a WSL note, each exactly what that
//    shell accepts, no harmless-but-wrong lines.
// 2. no_proxy line added, covering localhost and LAN, per plan.
// 3. Optional user-environment toggle with snapshot and exact
//    restore, riding the same recovery record as the system proxy,
//    with the plain warning that already-open terminals keep the
//    old value until reopened.

using System.Runtime.InteropServices;
using System.Runtime.Versioning;
using WayOut.Engine;

namespace WayOut.Windows;

public enum TerminalShell
{
    Cmd,
    PowerShell,
    GitBash,
    Wsl,
}

public static class TerminalProxy
{
    // Plan section 3: no_proxy covering localhost and LAN.
    public const string NoProxy =
        "localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16";

    public const string AlreadyOpenWarning =
        "Already-open terminals keep the old value. Open a new terminal to use the proxy.";

    /// <summary>
    /// Copy text for one shell, from the live listen port, never a
    /// hardcoded one. http and https ride the mixed inbound as http,
    /// all_proxy as socks5, PattN's exact scheme split.
    /// </summary>
    public static string CopyText(TerminalShell shell, int livePort)
    {
        var http = $"http://{EngineConstants.Loopback}:{livePort}";
        var socks = $"socks5://{EngineConstants.Loopback}:{livePort}";
        return shell switch
        {
            TerminalShell.Cmd => string.Join("\r\n",
                $"set http_proxy={http}",
                $"set https_proxy={http}",
                $"set all_proxy={socks}",
                $"set no_proxy={NoProxy}"),
            TerminalShell.PowerShell => string.Join("\r\n",
                $"$env:http_proxy=\"{http}\"",
                $"$env:https_proxy=\"{http}\"",
                $"$env:all_proxy=\"{socks}\"",
                $"$env:no_proxy=\"{NoProxy}\""),
            // Git Bash and WSL take the export road. WSL reaches the
            // Windows loopback only in mirrored networking mode; the
            // note says so plainly instead of promising.
            TerminalShell.GitBash => string.Join("\n",
                $"export http_proxy={http}",
                $"export https_proxy={http}",
                $"export all_proxy={socks}",
                $"export no_proxy={NoProxy}"),
            TerminalShell.Wsl => string.Join("\n",
                "# WSL reaches 127.0.0.1 on Windows only with mirrored networking.",
                "# Without it, replace 127.0.0.1 with the Windows host address.",
                $"export http_proxy={http}",
                $"export https_proxy={http}",
                $"export all_proxy={socks}",
                $"export no_proxy={NoProxy}"),
            _ => throw new ArgumentOutOfRangeException(nameof(shell)),
        };
    }
}

/// <summary>
/// Optional toggle: write the proxy variables into the user
/// environment so new terminals pick them up. Snapshot first, exact
/// restore after, presence preserved. Windows variable names are
/// case-insensitive, so the lowercase set is the whole set; PattN's
/// uppercase duplicates are clipboard-only and not written here.
/// </summary>
/// <summary>Ordering gate for the environment toggle, pure: apply
/// once, restore once, and a recovery restore in a fresh process is
/// its own explicit road. Without it, a second Apply overwrites
/// the snapshot road with already-applied values and Restore then
/// faithfully restores the WayOut proxy forever.</summary>
public sealed class EnvironmentToggleGate
{
    private readonly object _lock = new();
    private bool _applied;

    public bool IsApplied
    {
        get { lock (_lock) { return _applied; } }
    }

    public bool TryBeginApply()
    {
        lock (_lock)
        {
            if (_applied)
            {
                return false;
            }
            _applied = true;
            return true;
        }
    }

    public bool TryBeginRestore(bool recovery)
    {
        lock (_lock)
        {
            if (!_applied && !recovery)
            {
                return false;
            }
            _applied = false;
            return true;
        }
    }

    /// <summary>An apply that failed mid-write may have written
    /// some variables; the gate stays applied so Restore is the
    /// road out, not a fresh Apply over the partial state.</summary>
    public void NoteApplyFailed()
    {
    }

    /// <summary>A restore that failed mid-write re-arms the gate:
    /// retrying Restore is the road out, never a wedged
    /// not-applied state with variables half restored.</summary>
    public void NoteRestoreFailed()
    {
        lock (_lock) { _applied = true; }
    }
}

[SupportedOSPlatform("windows")]
public static class EnvironmentToggle
{
    public static readonly string[] VariableNames =
        ["http_proxy", "https_proxy", "all_proxy", "no_proxy"];

    private static readonly EnvironmentToggleGate Gate = new();

    public static bool IsApplied => Gate.IsApplied;

    public static EnvironmentSnapshot Snapshot() =>
        new(VariableNames
            .Select(name =>
            {
                var value = Environment.GetEnvironmentVariable(
                    name, EnvironmentVariableTarget.User);
                return new RegistryValueState(name, value is not null, value, 0);
            })
            .ToList());

    /// <summary>Apply only from the not-applied state, and only
    /// after the caller has snapshotted and recorded the prior
    /// values (SystemProxySession.ApplyEnvironmentToggle owns that
    /// order). Direct callers get the same refusal.</summary>
    public static void Apply(int livePort)
    {
        if (livePort is < 1 or > 65535)
        {
            throw new ArgumentOutOfRangeException(nameof(livePort));
        }
        if (!Gate.TryBeginApply())
        {
            throw new InvalidOperationException(
                "environment proxy already applied; restore before applying again");
        }
        try
        {
            var http = $"http://{EngineConstants.Loopback}:{livePort}";
            var socks = $"socks5://{EngineConstants.Loopback}:{livePort}";
            Set("http_proxy", http);
            Set("https_proxy", http);
            Set("all_proxy", socks);
            Set("no_proxy", TerminalProxy.NoProxy);
            BroadcastSettingChange();
        }
        catch
        {
            Gate.NoteApplyFailed();
            throw;
        }
    }

    public static void Restore(EnvironmentSnapshot snapshot) =>
        RestoreCore(snapshot, recovery: false);

    /// <summary>Launch-recovery road: this process never applied,
    /// the crashed one did. Explicit so a stray Restore call in a
    /// live session cannot wipe variables it does not own.</summary>
    public static void RestoreFromRecovery(EnvironmentSnapshot snapshot) =>
        RestoreCore(snapshot, recovery: true);

    private static void RestoreCore(EnvironmentSnapshot snapshot, bool recovery)
    {
        // Whitelist first: a snapshot naming anything outside the
        // four variables is refused whole, never partially written
        // into the user environment.
        var names = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var variable in snapshot.Variables)
        {
            if (!VariableNames.Contains(
                    variable.Name, StringComparer.OrdinalIgnoreCase) ||
                !names.Add(variable.Name) ||
                (variable.Value?.Any(char.IsControl) ?? false))
            {
                throw new InvalidOperationException(
                    $"environment snapshot refused at {variable.Name}");
            }
        }
        if (!Gate.TryBeginRestore(recovery))
        {
            throw new InvalidOperationException(
                "environment proxy is not applied in this process");
        }
        try
        {
            foreach (var variable in snapshot.Variables)
            {
                Set(variable.Name,
                    variable.Present ? variable.Value : null);
            }
            BroadcastSettingChange();
        }
        catch
        {
            Gate.NoteRestoreFailed();
            throw;
        }
    }

    private static void Set(string name, string? value) =>
        Environment.SetEnvironmentVariable(name, value, EnvironmentVariableTarget.User);

    // New processes read the user environment at start; the broadcast
    // tells Explorer and already-running shells that listen. Shells
    // that do not listen keep the old value, which the warning names.
    private static void BroadcastSettingChange()
    {
        const int HWND_BROADCAST = 0xffff;
        const int WM_SETTINGCHANGE = 0x001A;
        const int SMTO_ABORTIFHUNG = 0x0002;
        _ = NativeMethods.SendMessageTimeout(
            new nint(HWND_BROADCAST),
            WM_SETTINGCHANGE,
            nint.Zero,
            "Environment",
            SMTO_ABORTIFHUNG,
            1000,
            out _);
    }

    private static class NativeMethods
    {
        [DllImport("user32.dll", CharSet = CharSet.Auto, SetLastError = true)]
        public static extern nint SendMessageTimeout(
            nint hWnd,
            int msg,
            nint wParam,
            string lParam,
            int flags,
            int timeoutMs,
            out nint result);
    }
}
