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
    public bool AutoUpdateCheck { get; set; } = true;
    // Connection mode and exit country persist across launches, the
    // same one-meaning state the tray and hero render.
    public string Mode { get; set; } = nameof(ConnectionMode.Tun);
    public string ExitCountryCode { get; set; } = "";
    public string LastCarrier { get; set; } = "";
    // Entry rotation offset into the full SNI/fingerprint plan.
    // A dead-road connect advances it attempt by attempt and the
    // next connect continues where it stopped, so the plan tail
    // is reachable across connects under the whole-start ceiling.
    // A proven connect resets it to the lead attempts.
    public int EntryPlanOffset { get; set; }
    public int SocksPort { get; set; } = 10808;
    public bool LanOn { get; set; }
    public bool LanAuthenticated { get; set; } = true;
    public string LanUser { get; set; } = "";
    // Generated once when LAN sharing first turns on with auth, then
    // persisted so other devices keep working across reconnects.
    // Shown in the LAN panel; never written to the decisive log.
    public string LanPassword { get; set; } = "";
    public double WindowWidth { get; set; } = 960;
    public double WindowHeight { get; set; } = 640;
    public double? WindowLeft { get; set; }
    public double? WindowTop { get; set; }

    public ConnectionMode ConnectionMode =>
        Enum.TryParse<ConnectionMode>(Mode, ignoreCase: true, out var mode)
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
            settings = File.Exists(FilePath())
                ? JsonSerializer.Deserialize<Settings>(File.ReadAllText(FilePath()))
                    ?? new Settings()
                : new Settings();
        }
        catch { settings = new Settings(); /* torn settings fall back, never crash */ }
        settings.Validate();
        return settings;
    }

    // Pure field validation, unit-tested without a window.
    public void Validate()
    {
        if (ThemeMode is not ("system" or "light" or "dark")) ThemeMode = "system";
        if (!Enum.TryParse<Accent>(Accent, ignoreCase: true, out _)) Accent = "default";
        if (!Enum.TryParse<ConnectionMode>(Mode, ignoreCase: true, out _))
            Mode = nameof(ConnectionMode.Tun);
        ExitCountryCode = (ExitCountryCode ?? "").Trim().ToUpperInvariant();
        if (ExitCountryCode.Length != 2 ||
            !ExitCountryCode.All(c => c is >= 'A' and <= 'Z'))
            ExitCountryCode = "";
        if (LastCarrier is not ("h2" or "h3-stun")) LastCarrier = "";
        if (EntryPlanOffset is < 0 or > 10000) EntryPlanOffset = 0;
        if (SocksPort is < 1024 or > 65535) SocksPort = 10808;
        LanUser = (LanUser ?? "").Trim();
        LanPassword ??= "";
        WindowWidth = ClampFinite(WindowWidth, 760, 7680, 960);
        WindowHeight = ClampFinite(WindowHeight, 560, 4320, 640);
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
    public bool TrySave(out string error)
    {
        try
        {
            Validate();
            Directory.CreateDirectory(StateDir());
            var tmp = FilePath() + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(this,
                new JsonSerializerOptions { WriteIndented = true }));
            File.Move(tmp, FilePath(), overwrite: true);
            error = "";
            return true;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException
            or System.Security.SecurityException)
        {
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
        width = Math.Clamp(width, 760, Math.Max(760, virtualWidth));
        height = Math.Clamp(height, 560, Math.Max(560, virtualHeight));
        // Keep at least a grabbable strip of the window on screen.
        left = Math.Clamp(left, virtualLeft - width + 120,
            virtualLeft + virtualWidth - 120);
        top = Math.Clamp(top, virtualTop,
            virtualTop + virtualHeight - 80);
        return (left, top, width, height);
    }
}
