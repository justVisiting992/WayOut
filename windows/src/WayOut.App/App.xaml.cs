// App head: single instance, settings and language first launch, theme,
// tray, and the AppController that wires every intent to the engine.
// Purpose: one button, checked-first, honest narration, same as Android.
// Iran-road note: first launch must connect from the seed list even when
// the list download dies on a filtered road, so nothing here blocks on
// the network before the window and controller exist.
using System.IO;
using System.Windows;
using WayOut.Windows;

namespace WayOut.App;

public partial class App : Application
{
    private SingleInstance? _single;
    private MainWindow? _window;
    private bool _quitting;

    public Settings Settings { get; private set; } = new();
    public AppState State { get; } = new();
    public AppIntents Intents { get; } = new();
    public Tray? Tray { get; private set; }
    public AppController? Controller { get; private set; }
    public Palette Palette { get; private set; } =
        Theme.Resolve(AppThemeMode.System, false, Accent.Default);
    public bool IsQuitting => _quitting;

    // Second-launch connect forwarding. SingleInstance carries no
    // payload, so a second launch with the connect argument leaves
    // this request file before it signals focus; the first
    // instance reads and deletes it on focus. A stale file older
    // than a minute is ignored, never a surprise connect.
    private static string ConnectRequestFile =>
        Path.Combine(Settings.StateDir(), "connect-request.txt");

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        Settings = Settings.Load();
        L10n.Load(() => Settings.Language, lang =>
        {
            Settings.Language = lang;
            Settings.Save();
        });
        ApplyTheme();

        var wantsConnect = e.Args.Contains(Autostart.ConnectArgument);
        _window = new MainWindow(this);
        _single = new SingleInstance("WayOut", () => Dispatcher.Invoke(() =>
        {
            RestoreWindow();
            if (TakeConnectRequest()) Intents.Connect();
        }));
        if (!_single.IsFirst)
        {
            // Manual relaunch of a tray-hidden instance is a
            // launch too: Connect on start alone forwards.
            if (wantsConnect || Settings.ConnectOnStart)
                LeaveConnectRequest();
            Shutdown();
            return;
        }

        Controller = new AppController(Settings, State, Intents);
        Tray = new Tray(Intents, () => Dispatcher.Invoke(RestoreWindow));
        Controller.StateChanged += causedByUser => Dispatcher.Invoke(() =>
        {
            _window?.Render();
            Tray?.SetState(State.State, State.Mode, causedByUser, Palette);
        });
        Intents.QuitRequested += () => Dispatcher.Invoke(RequestQuit);
        Controller.Initialize();
        _window.Render();
        Tray.SetState(State.State, State.Mode, causedByUser: true, Palette);
        _window.Show();
        // Connect on start means any launch, manual included, not
        // only the autostart argument: the toggle alone must work
        // with Start on login off. The explicit argument connects
        // even with the toggle off.
        if (wantsConnect || Settings.ConnectOnStart)
            Intents.Connect();
        else if (Settings.AutoUpdateCheck)
            _ = CheckUpdateOnLaunchAsync();
    }

    private void RestoreWindow()
    {
        if (_window is null) return;
        if (_window.WindowState == WindowState.Minimized)
            _window.WindowState = WindowState.Normal;
        _window.Show();
        _window.Activate();
        // Bring to front even when another app holds focus.
        _window.Topmost = true;
        _window.Topmost = false;
        _window.Focus();
    }

    private static void LeaveConnectRequest()
    {
        try
        {
            Directory.CreateDirectory(Settings.StateDir());
            File.WriteAllText(ConnectRequestFile,
                DateTimeOffset.UtcNow.ToString("O"));
        }
        catch { /* focus signal still lands; connect is best effort */ }
    }

    private static bool TakeConnectRequest()
    {
        try
        {
            if (!File.Exists(ConnectRequestFile)) return false;
            var age = DateTime.UtcNow - File.GetLastWriteTimeUtc(ConnectRequestFile);
            File.Delete(ConnectRequestFile);
            return age < TimeSpan.FromMinutes(1);
        }
        catch { return false; }
    }

    // Quit bypasses close-to-tray, always: tear the chain down
    // cleanly (TUN, kill switch, system proxy restore, cores),
    // then shut down. The window closing handler checks IsQuitting
    // and lets the close through.
    public void RequestQuit()
    {
        if (_quitting) return;
        _quitting = true;
        _ = QuitAsync();
    }

    private async Task QuitAsync()
    {
        try
        {
            if (Controller is not null)
                await Controller.ShutdownAsync().ConfigureAwait(true);
        }
        catch { /* quitting anyway; recovery record covers a crash */ }
        Tray?.Dispose();
        Tray = null;
        Shutdown();
    }

    private async Task CheckUpdateOnLaunchAsync()
    {
        try
        {
            await Task.Delay(TimeSpan.FromSeconds(5)).ConfigureAwait(true);
            if (Controller is null || _window is null) return;
            var result = await Controller.CheckUpdateAsync().ConfigureAwait(true);
            if (result.Verdict == UpdateVerdict.Newer && result.Release is not null)
                _window.ShowUpdateDialogue(result.Release);
        }
        catch { /* a failed launch check stays silent */ }
    }

    public void ApplyTheme()
    {
        var mode = Settings.ThemeMode switch
        {
            "light" => AppThemeMode.Light,
            "dark" => AppThemeMode.Dark,
            _ => AppThemeMode.System,
        };
        var accent = Enum.TryParse<Accent>(Settings.Accent, ignoreCase: true, out var parsed)
            ? parsed : Accent.Default;
        Palette = Theme.Resolve(mode, Settings.PureBlack, accent);
        Theme.Apply(Resources, Palette);
        _window?.ApplyPalette(Palette);
        Tray?.SetState(State.State, State.Mode, causedByUser: true, Palette);
    }

    // Settings save with honest narration: false lands in the log
    // surface instead of vanishing or crashing a click handler.
    public bool SaveSettings()
    {
        if (Settings.TrySave(out var error)) return true;
        State.LogLines.Add($"settings save failed: {error}");
        _window?.Render();
        return false;
    }

    protected override void OnExit(ExitEventArgs e)
    {
        Tray?.Dispose();
        Controller?.Dispose();
        _single?.Dispose();
        base.OnExit(e);
    }
}
