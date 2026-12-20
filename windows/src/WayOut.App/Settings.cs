// Per-user state under %LOCALAPPDATA%\WayOut, resolved before any
// elevation, never under the install folder or an admin profile
// (plan section 2). Portable marker beside the exe switches state
// to .\data, ArtCraft portable discipline.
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
    public bool LanOn { get; set; }
    public bool LanAuthenticated { get; set; } = true;
    public string LanUser { get; set; } = "";
    public double WindowWidth { get; set; } = 960;
    public double WindowHeight { get; set; } = 640;
    public double? WindowLeft { get; set; }
    public double? WindowTop { get; set; }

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
        try
        {
            if (File.Exists(FilePath()))
                return JsonSerializer.Deserialize<Settings>(File.ReadAllText(FilePath()))
                    ?? new Settings();
        }
        catch { /* torn settings fall back to defaults, never crash */ }
        return new Settings();
    }

    public void Save()
    {
        Directory.CreateDirectory(StateDir());
        var tmp = FilePath() + ".tmp";
        File.WriteAllText(tmp, JsonSerializer.Serialize(this,
            new JsonSerializerOptions { WriteIndented = true }));
        File.Move(tmp, FilePath(), overwrite: true);
    }
}
