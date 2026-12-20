using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Shapes;

namespace WayOut.App;

public partial class MainWindow : Window
{
    private readonly App _app;
    private bool _logPinnedToBottom = true;

    public MainWindow(App app)
    {
        _app = app;
        InitializeComponent();
        Width = app.Settings.WindowWidth;
        Height = app.Settings.WindowHeight;
        if (app.Settings.WindowLeft is double left && app.Settings.WindowTop is double top)
        {
            WindowStartupLocation = WindowStartupLocation.Manual;
            Left = left; Top = top;
        }
        LogScroll.ScrollChanged += (_, e) =>
        {
            // Autoscroll follows the newest entry; scroll-up is
            // never yanked (Android HistoryAutoScroll road).
            _logPinnedToBottom =
                e.VerticalOffset + e.ViewportHeight >= e.ExtentHeight - 4;
        };
        Render();
    }

    public void Render()
    {
        FlowDirection = L10n.IsFa ? FlowDirection.RightToLeft : FlowDirection.LeftToRight;
        var state = _app.State;
        Kicker.Text = L10n.T("SEAMLESS CONNECTION");
        Hero.State = state.State;
        Hero.Label = L10n.T(state.State switch
        {
            ConnectionState.Connected => "Connected",
            ConnectionState.Connecting => "Connecting",
            ConnectionState.Jammed => "Traffic blocked",
            ConnectionState.Error => "Failed",
            _ => "Connect",
        });
        Hero.Refresh();
        StatusText.Text = Hero.Label;
        ExitText.Text = L10n.T("EXIT COUNTRY") + ": " +
            (state.ExitCountryCode.Length > 0
                ? L10n.CountryName(state.ExitCountryCode, state.ExitCountryName)
                : L10n.T("Automatic"));
        NextExitButton.Content = L10n.T("Next exit");
        CountryButton.Content = L10n.T("Exit country");
        KillSwitchText.Text = state.KillSwitchUp ? L10n.T("Kill switch") : "";
        TrafficTitle.Text = L10n.T("SPEED") + " / " + L10n.T("TOTAL");
        TrafficText.Text =
            $"{L10n.T("Download")} {L10n.Counter(FormatBps(state.DownloadBps))}   " +
            $"{L10n.T("Upload")} {L10n.Counter(FormatBps(state.UploadBps))}";
        SpeedButton.Content = L10n.T("Speed");
        LanTitle.Text = L10n.T("Share proxy");
        RenderLan();
        StepsTitle.Text = L10n.T("Status. Tap for this session's steps.");
        LogText.Text = string.Join("\n", state.Steps.Concat(state.LogLines));
        if (_logPinnedToBottom) LogScroll.ScrollToBottom();
        LanguageButton.Content = L10n.T("Language") + ": " + (L10n.IsFa ? "پارسی" : "English");
        ThemeButton.Content = L10n.T("Appearance");
        UpdateButton.Content = L10n.T("Download");
        _app.Tray?.SetState(state.State, causedByUser: false);
    }

    // LAN auth surface: bind address and auth state always visible.
    // Authenticated by default; unauthenticated needs the explicit
    // toggle and carries a plain warning (plan sections 3 and 5).
    private void RenderLan()
    {
        var state = _app.State;
        LanToggle.Content = L10n.T("Share proxy");
        LanToggle.IsChecked = state.LanOn;
        LanAuthToggle.Content = "SOCKS5 " + L10n.T("Settings");
        LanAuthToggle.IsChecked = state.LanAuthenticated;
        LanText.Text = !state.LanOn
            ? $"SOCKS5 127.0.0.1:{state.SocksPort}"
            : state.LanAuthenticated
                ? $"SOCKS5 {state.LanBind}:{state.SocksPort} · auth"
                : $"SOCKS5 {state.LanBind}:{state.SocksPort} · " +
                  (L10n.IsFa
                      ? "بدون رمز، هر کسی در شبکهٔ محلی می‌تواند وصل شود."
                      : "No password. Anyone on the local network can connect.");
        LanText.Foreground = state.LanOn && !state.LanAuthenticated
            ? (Brush)FindResource("Error")
            : (Brush)FindResource("OnSurface");
    }

    private static string FormatBps(double bps) => bps switch
    {
        >= 1e9 => $"{bps / 1e9:0.0} Gbps",
        >= 1e6 => $"{bps / 1e6:0.0} Mbps",
        >= 1e3 => $"{bps / 1e3:0.0} Kbps",
        _ => $"{bps:0} bps",
    };

    public void DrawTraffic(IReadOnlyList<double> down, IReadOnlyList<double> up)
    {
        TrafficGraph.Children.Clear();
        void Curve(IReadOnlyList<double> values, string resource)
        {
            if (values.Count < 2) return;
            var max = Math.Max(values.Max(), 1);
            var points = new PointCollection();
            for (var i = 0; i < values.Count; i++)
                points.Add(new Point(
                    TrafficGraph.ActualWidth * i / (values.Count - 1),
                    TrafficGraph.ActualHeight * (1 - values[i] / max)));
            TrafficGraph.Children.Add(new Polyline
            {
                Points = points,
                Stroke = (Brush)FindResource(resource),
                StrokeThickness = 2,
            });
        }
        Curve(down, "Primary");
        Curve(up, "Secondary");
    }

    private void OnHeroTap(object sender, MouseButtonEventArgs e)
    {
        if (_app.State.State is ConnectionState.Connected or ConnectionState.Connecting)
            _app.Intents.Disconnect();
        else _app.Intents.Connect();
    }

    private void OnNextExit(object sender, RoutedEventArgs e) => _app.Intents.NextExit();
    private void OnCountry(object sender, RoutedEventArgs e) => Render();

    private void OnLanChanged(object sender, RoutedEventArgs e)
    {
        _app.State.LanOn = LanToggle.IsChecked == true;
        _app.State.LanAuthenticated = LanAuthToggle.IsChecked == true;
        _app.State.LanBind = _app.State.LanOn ? "0.0.0.0" : "127.0.0.1";
        _app.Settings.LanOn = _app.State.LanOn;
        _app.Settings.LanAuthenticated = _app.State.LanAuthenticated;
        _app.Settings.Save();
        RenderLan();
    }

    private void OnLanguage(object sender, RoutedEventArgs e)
    {
        L10n.Save(L10n.IsFa ? L10n.English : L10n.Persian, lang =>
        {
            _app.Settings.Language = lang;
            _app.Settings.Save();
        });
        Render();
    }

    private void OnTheme(object sender, RoutedEventArgs e)
    {
        _app.Settings.ThemeMode = _app.Settings.ThemeMode switch
        {
            "system" => "light",
            "light" => "dark",
            _ => "system",
        };
        _app.Settings.Save();
        _app.ApplyTheme();
        Render();
    }

    private async void OnSpeedTest(object sender, RoutedEventArgs e)
    {
        SpeedButton.IsEnabled = false;
        try
        {
            var runner = new SpeedTestRunner(_app.State.SocksPort);
            var progress = new Progress<SpeedProgress>(p =>
                SpeedText.Text = $"{p.Phase} {L10n.Counter(FormatBps(p.Bps))}");
            var (down, up) = await runner.RunAsync(SpeedSize.Light,
                "https://speed.cloudflare.com/__down?bytes=12582912",
                "https://speed.cloudflare.com/__up", progress);
            SpeedText.Text = L10n.T("Download") + " " + L10n.Counter(FormatBps(down)) +
                " · " + L10n.T("Upload") + " " + L10n.Counter(FormatBps(up));
        }
        catch
        {
            SpeedText.Text = L10n.T("Failed");
        }
        finally { SpeedButton.IsEnabled = true; }
    }

    // Bilingual update dialogue: only the app language section,
    // styled, bullets real, no raw markdown.
    public void ShowUpdateDialogue(string version, string releaseBody)
    {
        var section = ReleaseNotes.Select(releaseBody, L10n.IsFa);
        var panel = new StackPanel { Margin = new Thickness(20) };
        panel.Children.Add(new TextBlock
        {
            Text = L10n.IsFa ? $"نسخهٔ {version} آمده است" : $"Version {version} is available",
            FontSize = 18,
            FontFamily = (FontFamily)FindResource("VazirBold"),
        });
        foreach (var block in ReleaseNotes.Parse(section))
        {
            panel.Children.Add(new TextBlock
            {
                Text = block.Kind == "bullet" ? "• " + block.Text : block.Text,
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, block.Kind == "heading" ? 14 : 4, 0, 0),
                FontWeight = block.Kind == "heading" ? FontWeights.Bold : FontWeights.Normal,
            });
        }
        var dialogue = new Window
        {
            Title = "WayOut",
            Content = new ScrollViewer { Content = panel },
            Width = 560, Height = 520,
            Owner = this,
            WindowStartupLocation = WindowStartupLocation.CenterOwner,
            FlowDirection = FlowDirection,
            Background = (Brush)FindResource("Surface"),
        };
        dialogue.ShowDialog();
    }

    private void OnUpdate(object sender, RoutedEventArgs e) =>
        ShowUpdateDialogue("", "");

    protected override void OnClosing(System.ComponentModel.CancelEventArgs e)
    {
        _app.Settings.WindowWidth = Width;
        _app.Settings.WindowHeight = Height;
        _app.Settings.WindowLeft = Left;
        _app.Settings.WindowTop = Top;
        _app.Settings.Save();
        if (_app.Settings.CloseToTray)
        {
            e.Cancel = true;
            Hide();
        }
        base.OnClosing(e);
    }
}
