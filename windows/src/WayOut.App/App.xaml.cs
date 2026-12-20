using System.Windows;
using WayOut.Windows;

namespace WayOut.App;

public partial class App : Application
{
    private SingleInstance? _single;
    public Settings Settings { get; private set; } = new();
    public AppState State { get; } = new();
    public AppIntents Intents { get; } = new();
    public Tray? Tray { get; private set; }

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
        var window = new MainWindow(this);
        _single = new SingleInstance("WayOut", () => Dispatcher.Invoke(() =>
        {
            window.Show();
            window.Activate();
        }));
        if (!_single.IsFirst) { Shutdown(); return; }
        Tray = new Tray(Intents, () => Dispatcher.Invoke(() =>
        {
            window.Show();
            window.Activate();
        }));
        Intents.QuitRequested += () => Dispatcher.Invoke(() =>
        {
            Tray?.Dispose();
            Shutdown();
        });
        window.Show();
        if (e.Args.Contains(Autostart.ConnectArgument) && Settings.ConnectOnStart)
            Intents.Connect();
    }

    public void ApplyTheme()
    {
        var mode = Settings.ThemeMode switch
        {
            "light" => ThemeMode.Light,
            "dark" => ThemeMode.Dark,
            _ => ThemeMode.System,
        };
        var accent = Enum.TryParse<Accent>(Settings.Accent, ignoreCase: true, out var parsed)
            ? parsed : Accent.Default;
        Theme.Apply(Resources, Theme.Resolve(mode, Settings.PureBlack, accent));
    }

    protected override void OnExit(ExitEventArgs e)
    {
        Tray?.Dispose();
        _single?.Dispose();
        base.OnExit(e);
    }
}
