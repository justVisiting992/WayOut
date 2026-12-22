// SPDX-License-Identifier: AGPL-3.0-only
// Per-user state under %LOCALAPPDATA%\WayOut, resolved before any
// elevation, never under the install folder or an admin profile
// (plan section 2). Portable marker beside the exe switches state
// to .\data, ArtCraft portable discipline.
//
// Save never throws into the UI: a failed write returns false with
// the reason, the caller narrates it, and the in-memory settings
// keep working for the session. Load validates every field, so a
// hand-edited or torn settings file cannot strand the window off
// screen, point the inbound at a nonsense port, or resurrect a
// mode and country the app no longer understands.
using System.IO;
using System.Text.Json;
using WayOut.Engine;

namespace WayOut.App;

public sealed class Settings
{
    public string? Language { get; set; }
    public string ThemeMode { get; set; } = "system";
    public string Accent { get; set; } = "default";
    public bool PureBlack { get; set; }
    public bool CloseToTray { get; set; }
    public bool Autostart { get; set; }
    public bool ConnectOnStart { get; set; }
    // Terminal environment toggle: user environment variables
    // point at the live SOCKS port while connected, restored
    // exactly on disconnect. Shell is the copy-button road.
    public bool TerminalEnvironment { get; set; }
    public string TerminalShell { get; set; } = "PowerShell";
    public bool AutoUpdateCheck { get; set; } = true;
    // Later postpones exactly one version. UpdateNetworkOff is
    // a compatibility record only (user order 2026-12-21): a
    // direct-road failure sets it and a check that reaches
    // GitHub clears it, but it never gates the launch check,
    // the dialogue, or the toggle, and the stored
    // AutoUpdateCheck wish itself is never rewritten by either.
    public string DismissedUpdateVersion { get; set; } = "";
    public bool UpdateNetworkOff { get; set; }
    // Connection mode and exit country persist across launches, the
    // same one-meaning state the tray and hero render.
    public string Mode { get; set; } = nameof(ConnectionMode.Tun);
    public string ExitCountryCode { get; set; } = "";
    // Android pool encoding, one meaning everywhere: empty or a
    // two-letter country, SAVED, SUB:<id>, ONE:<id>. ExitCountryCode
    // remains the country-only mirror older state and tray read.
    public string PoolSelection { get; set; } = "";
    // Android defaults copied: routing on, bypass LAN on, kill
    // switch off (a chosen blocking posture), split off. Always-on
    // on Windows is autostart plus connect-on-start, named in UI.
    public bool KillSwitch { get; set; }
    public bool RoutingEnabled { get; set; } = true;
    public bool BypassLan { get; set; } = true;
    public string GeoSource { get; set; } = "FDeghy/Iran-v2ray-rules";
    public long GeoUpdatedAtMs { get; set; }
    // Source the standing geo files actually came from; empty
    // until an ensure or update lands, so a source change in
    // settings refetches instead of misattributing old files.
    // The per-file record below is the truth: a PrivateOnly
    // ensure downloads geosite without geoip, and the legacy
    // whole-set field may claim the source only when both
    // source-provided files really rode it.
    public string GeoAppliedSource { get; set; } = "";
    public Dictionary<string, string> GeoAppliedSources { get; set; } =
        new();
    // Generation of the bundled geo seed last extracted into
    // state; the stamp file beside the geo data is the truth
    // extraction judges by, this mirror names it for the
    // record. Zero until a seed extracts.
    public long GeoSeedGeneration { get; set; }
    public bool SplitEnabled { get; set; }
    public bool SplitBypass { get; set; }
    public List<string> SplitProcesses { get; set; } = new();
    public bool FirstRunNoticeShown { get; set; }
    public string LastCarrier { get; set; } = "";
    // Entry rotation offset into the full SNI/fingerprint plan.
    // A dead-road connect advances it attempt by attempt and the
    // next connect continues where it stopped, so the plan tail
    // is reachable across connects under the whole-start ceiling.
    // A proven connect resets it to the lead attempts.
    public int EntryPlanOffset { get; set; }
    // Hashed network keys once detected as known MCI. The
    // firewall base does not change with the adapter label, so a
    // road named MCI once keeps the prescribed leads and the
    // chrome exclusion even when a later detection cannot name
    // the operator. Keys are hashes, never raw network names.
    public List<string> KnownMciNetworks { get; set; } = new();
    public int SocksPort { get; set; } = 10808;
    // Local proxy sharing is off until the user turns it on:
    // a fresh install starts off, and a settings file written
    // before this field existed (or with it removed) loads
    // off too, because the absent field keeps this default.
    // Only an explicit saved true turns sharing on, and that
    // choice is preserved exactly. Off means no guest
    // inbound, no guest firewall road and no guest bind
    // polling beside live traffic.
    public bool LanOn { get; set; } = false;
    public bool LanAuthenticated { get; set; } = true;
    public string LanUser { get; set; } = "";
    // Generated once when LAN sharing first turns on with auth, then
    // persisted so other devices keep working across reconnects.
    // Shown in the LAN panel; never written to the decisive log.
    public string LanPassword { get; set; } = "";
    public double WindowWidth { get; set; } = 1100;
    public double WindowHeight { get; set; } = 700;
    public double? WindowLeft { get; set; }
    public double? WindowTop { get; set; }

    public ConnectionMode ConnectionMode =>
        Enum.TryParse<ConnectionMode>(Mode, ignoreCase: true, out var mode)
        && Enum.IsDefined(mode)
            ? mode : ConnectionMode.Tun;

    public static string StateDir()
    {
        var exeDir = AppContext.BaseDirectory;
        if (File.Exists(Path.Combine(exeDir, "portable.txt")))
            return Path.Combine(exeDir, "data");
        return Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "WayOut");
    }

    private static string FilePath() => Path.Combine(StateDir(), "settings.json");

    public static Settings Load()
    {
        Settings settings;
        try
        {
            var info = new FileInfo(FilePath());
            settings = info.Exists && info.Length <= 1024 * 1024
                ? JsonSerializer.Deserialize<Settings>(File.ReadAllText(FilePath()))
                    ?? new Settings()
                : new Settings();
        }
        catch { settings = new Settings(); /* torn settings fall back, never crash */ }
        try
        {
            settings.Validate();
        }
        catch
        {
            // Validate is written total, but a settings file
            // must never be a launch crash: any shape it
            // somehow cannot judge falls back whole.
            settings = new Settings();
        }
        return settings;
    }

    // Pure field validation, unit-tested without a window.
    public void Validate()
    {
        // Nulls from a hand-edited file read as absent, never
        // as a crash in a pattern or a consumer downstream.
        ThemeMode ??= "system";
        Accent ??= "default";
        Mode ??= nameof(ConnectionMode.Tun);
        TerminalShell ??= "PowerShell";
        GeoSource ??= "FDeghy/Iran-v2ray-rules";
        LastCarrier ??= "";
        if (Language is not (null or "en" or "fa" or "zh" or "ru"))
            Language = null;
        if (ThemeMode is not ("system" or "light" or "dark")) ThemeMode = "system";
        if (TerminalShell is not ("PowerShell" or "Cmd" or
                "GitBash" or "Wsl"))
            TerminalShell = "PowerShell";
        // TryParse accepts numeric spellings of undefined
        // values; IsDefined is the actual gate.
        if (!Enum.TryParse<Accent>(Accent, ignoreCase: true, out var accent)
            || !Enum.IsDefined(accent)) Accent = "default";
        if (!Enum.TryParse<ConnectionMode>(Mode, ignoreCase: true, out var mode)
            || !Enum.IsDefined(mode))
            Mode = nameof(ConnectionMode.Tun);
        ExitCountryCode = (ExitCountryCode ?? "").Trim().ToUpperInvariant();
        if (ExitCountryCode.Length != 2 ||
            !ExitCountryCode.All(c => c is >= 'A' and <= 'Z'))
            ExitCountryCode = "";
        PoolSelection = (PoolSelection ?? "").Trim();
        if (PoolSelection.Length == 2)
            PoolSelection = PoolSelection.ToUpperInvariant();
        if (PoolSelection.Length == 0 && ExitCountryCode.Length == 2)
            PoolSelection = ExitCountryCode;
        if (PoolSelection.Length == 2 &&
            PoolSelection.All(c => c is >= 'A' and <= 'Z'))
            ExitCountryCode = PoolSelection;
        else if (PoolSelection == "SAVED" ||
                 (PoolSelection.StartsWith("SUB:", StringComparison.Ordinal) &&
                  Guid.TryParse(PoolSelection[4..], out _)) ||
                 (PoolSelection.StartsWith("ONE:", StringComparison.Ordinal) &&
                  Guid.TryParse(PoolSelection[4..], out _)))
            ExitCountryCode = "";
        else if (PoolSelection.Length != 0)
        {
            PoolSelection = ExitCountryCode;
        }
        DismissedUpdateVersion =
            UpdateCheck.NormalizeVersion(DismissedUpdateVersion ?? "");
        if (DismissedUpdateVersion.Length > 64)
            DismissedUpdateVersion = DismissedUpdateVersion[..64];
        if (GeoSource is not ("FDeghy/Iran-v2ray-rules" or
            "Loyalsoldier/v2ray-rules-dat" or
            "runetfreedom/russia-v2ray-rules-dat"))
            GeoSource = "FDeghy/Iran-v2ray-rules";
        if (GeoUpdatedAtMs < 0) GeoUpdatedAtMs = 0;
        if (GeoSeedGeneration < 0) GeoSeedGeneration = 0;
        GeoAppliedSource = (GeoAppliedSource ?? "").Trim();
        if (GeoAppliedSource.Length > 128) GeoAppliedSource = "";
        GeoAppliedSources = (GeoAppliedSources ?? new())
            .Where(pair => pair.Key is "geosite.dat" or
                           "geoip.dat" or
                           "geoip-only-cn-private.dat" &&
                           !string.IsNullOrWhiteSpace(pair.Value) &&
                           pair.Value.Trim().Length <= 128)
            .ToDictionary(pair => pair.Key,
                pair => pair.Value.Trim());
        // Accept exactly what RoutingRules accepts: a bare
        // .exe name or an absolute path, reserved cores and
        // wildcards dropped at load instead of throwing at
        // connect. Dedupe on the normalized slash form, first
        // spelling kept for a readable settings file.
        var splitKept = new List<string>();
        var splitSeen = new HashSet<string>(
            StringComparer.OrdinalIgnoreCase);
        // Bound the walk itself: a file full of invalid
        // entries must not pay a validation per entry past
        // the cap the kept list enforces.
        var splitWalked = 0;
        foreach (var raw in SplitProcesses ?? new List<string>())
        {
            if (splitKept.Count >= 512 || ++splitWalked > 4096) break;
            var entry = (raw ?? "").Trim();
            try
            {
                RoutingRules.ValidateSplitProcesses(
                    new[] { entry });
            }
            catch (RoutingRulesException)
            {
                continue;
            }
            if (splitSeen.Add(entry.Replace('\\', '/')))
                splitKept.Add(entry);
        }
        SplitProcesses = splitKept;
        if (LastCarrier is not ("h2" or "h3-stun")) LastCarrier = "";
        if (EntryPlanOffset is < 0 or > 10000) EntryPlanOffset = 0;
        KnownMciNetworks = (KnownMciNetworks ?? new List<string>())
            .Take(4096)
            .Select(key => (key ?? "").Trim())
            .Where(key => key.Length is > 0 and <= 128)
            .Distinct(StringComparer.Ordinal)
            .TakeLast(32).ToList();
        if (SocksPort is < 1024 or > 65535 ||
            SocksPort is 10819 or 10822) SocksPort = 10808;
        LanUser = (LanUser ?? "").Trim();
        if (LanUser.Length > 64 ||
            LanUser.Any(char.IsControl))
            LanUser = "";
        LanPassword ??= "";
        if (LanPassword.Length > 128 ||
            LanPassword.Any(char.IsControl))
            LanPassword = "";
        // Portrait one-column floor matches MainWindow MinWidth.
        WindowWidth = ClampFinite(WindowWidth, 420, 7680, 1100);
        WindowHeight = ClampFinite(WindowHeight, 480, 4320, 700);
        WindowLeft = FiniteOrNull(WindowLeft);
        WindowTop = FiniteOrNull(WindowTop);
        if (WindowLeft is null || WindowTop is null)
        {
            WindowLeft = null;
            WindowTop = null;
        }
    }

    private static double ClampFinite(double value, double min, double max, double fallback) =>
        double.IsFinite(value) ? Math.Clamp(value, min, max) : fallback;

    private static double? FiniteOrNull(double? value) =>
        value is double v && double.IsFinite(v) ? v : null;

    /// <summary>Atomic save that reports failure instead of throwing
    /// into a click handler. False means the session keeps the new
    /// values in memory but they will not survive a restart, and the
    /// caller must say so.</summary>
    private static readonly object SaveLock = new();

    public bool TrySave(out string error)
    {
        // UI and controller threads save through one fixed temp
        // file; serialize so overlapping saves cannot collide
        // on sharing or revert each other's fields.
        lock (SaveLock)
        try
        {
            Validate();
            Directory.CreateDirectory(StateDir());
            var tmp = FilePath() + ".tmp";
            var json = JsonSerializer.Serialize(this,
                new JsonSerializerOptions { WriteIndented = true });
            // Flush to disk before the move: a power loss right
            // after Later or a network-off write must not revert
            // it, the announcement store road.
            using (var stream = new FileStream(tmp, FileMode.Create,
                       FileAccess.Write, FileShare.None))
            using (var writer = new StreamWriter(stream))
            {
                writer.Write(json);
                writer.Flush();
                stream.Flush(flushToDisk: true);
            }
            File.Move(tmp, FilePath(), overwrite: true);
            error = "";
            return true;
        }
        catch (Exception ex)
        {
            // Save never throws into the UI, whatever the
            // failure shape: path, serialization or IO.
            error = ex.Message;
            return false;
        }
    }

    public bool Save() => TrySave(out _);
}

/// <summary>Window restore validation against the virtual screen:
/// a position saved on a monitor that no longer exists, or a size
/// larger than every screen, comes back clamped and visible.</summary>
public static class WindowPlacement
{
    public static (double Left, double Top, double Width, double Height) Clamp(
        double left, double top, double width, double height,
        double virtualLeft, double virtualTop,
        double virtualWidth, double virtualHeight)
    {
        width = Math.Clamp(width, 420, Math.Max(420, virtualWidth));
        height = Math.Clamp(height, 480, Math.Max(480, virtualHeight));
        // Keep at least a grabbable strip of the window on screen.
        left = Math.Clamp(left, virtualLeft - width + 120,
            virtualLeft + virtualWidth - 120);
        top = Math.Clamp(top, virtualTop,
            virtualTop + virtualHeight - 80);
        return (left, top, width, height);
    }
}
