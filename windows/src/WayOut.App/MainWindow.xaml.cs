// Main window: Android tablet landscape ported shape for shape.
// Header with wordmark and share, info, settings icon buttons;
// hero physically left in every language; right column status
// pill, status card, traffic card, country card and footer.
// Mode, language, appearance and update live in the settings
// sheet behind the gear, LAN sharing behind the share icon, the
// session steps and log behind the status pill tap, about
// behind the info icon, Android placement throughout. Renders
// AppState only; every action raises an intent the controller
// owns, so the window never drives cores or proxy state directly.
// Persian RTL mirrors through FlowDirection; English jargon stays in
// English script inside Persian sentences, per the Android string table.
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Shapes;
using WayOut.Core;
using WayOut.Engine;
using WayOut.Windows;

namespace WayOut.App;

public partial class MainWindow : Window
{
    private readonly App _app;
    private bool _logPinnedToBottom = true;
    private bool _rendering;
    private CancellationTokenSource? _speedCts;
    private readonly List<double> _downHistory = new();
    private readonly List<double> _upHistory = new();

    public MainWindow(App app)
    {
        _app = app;
        InitializeComponent();
        // Restore with validation: size clamped to the virtual
        // screen, position kept grabbable on a live monitor.
        var s = app.Settings;
        var (left, top, width, height) = WindowPlacement.Clamp(
            s.WindowLeft ?? 0, s.WindowTop ?? 0,
            s.WindowWidth, s.WindowHeight,
            SystemParameters.VirtualScreenLeft,
            SystemParameters.VirtualScreenTop,
            SystemParameters.VirtualScreenWidth,
            SystemParameters.VirtualScreenHeight);
        Width = width;
        Height = height;
        if (s.WindowLeft is not null && s.WindowTop is not null)
        {
            WindowStartupLocation = WindowStartupLocation.Manual;
            Left = left;
            Top = top;
        }
        Hero.FontFamily = (FontFamily)FindResource("VazirBold");
        Hero.Palette = app.Palette;
        foreach (var size in SpeedSize.All)
            SpeedSizeBox.Items.Add(size.Name == "Light"
                ? L10n.T("Light size") : size.Name);
        SpeedSizeBox.SelectedIndex = 0;
        FillAccentBox();
        LogScroll.ScrollChanged += (_, e) =>
        {
            // Autoscroll follows the newest entry; scroll-up is
            // never yanked (Android HistoryAutoScroll road).
            _logPinnedToBottom =
                e.VerticalOffset + e.ViewportHeight >= e.ExtentHeight - 4;
        };
        SourceInitialized += (_, _) => ApplyTitleBarTheme();
        Render();
    }

    public void ApplyPalette(Palette palette)
    {
        Hero.Palette = palette;
        Hero.Refresh();
        ApplyTitleBarTheme();
    }

    // Dark title bar through DWM so the frame matches the surface
    // instead of flashing stock white over a dark window. The
    // immersive dark mode attribute is 20 on current Windows, 19
    // on the early builds; guarded end to end, a refusal just
    // leaves the system frame.
    private void ApplyTitleBarTheme()
    {
        try
        {
            var hwnd = new WindowInteropHelper(this).Handle;
            if (hwnd == IntPtr.Zero) return;
            var surface = _app.Palette.Surface;
            var dark = surface.R * 0.299 + surface.G * 0.587
                + surface.B * 0.114 < 128;
            var value = dark ? 1 : 0;
            if (DwmSetWindowAttribute(hwnd, 20, ref value, sizeof(int)) != 0)
                DwmSetWindowAttribute(hwnd, 19, ref value, sizeof(int));
        }
        catch { /* frame stays system themed */ }
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(
        IntPtr hwnd, int attribute, ref int value, int size);

    public void Render()
    {
        _rendering = true;
        try
        {
            // RTL is Persian only; Chinese and Russian are LTR.
            FlowDirection = L10n.IsRtl
                ? FlowDirection.RightToLeft : FlowDirection.LeftToRight;
            // The body grid stays LeftToRight so the hero is
            // physically left in Persian too; only the right
            // column takes the language direction.
            RightColumn.FlowDirection = FlowDirection;
            var state = _app.State;
            // Letterspaced kicker, Android style. WPF has no
            // tracking, so English gets hair spaces between the
            // letters; Persian, Chinese and Russian show their
            // own words unsplit.
            Kicker.Text = L10n.Language == L10n.English
                ? string.Join("\u200a", "SEAMLESS CONNECTION".ToCharArray())
                : L10n.T("SEAMLESS CONNECTION");
            ShareButton.ToolTip = L10n.T("Share proxy");
            InfoButton.ToolTip = L10n.T("About");
            SettingsButton.ToolTip = L10n.T("Settings");
            Hero.State = state.State;
            Hero.Palette = _app.Palette;
            Hero.Label = L10n.T(state.State switch
            {
                ConnectionState.Connected => "Connected",
                ConnectionState.Connecting => "Connecting",
                ConnectionState.Jammed => "Traffic blocked",
                ConnectionState.Error => "Failed",
                _ => "Connect",
            });
            Hero.Refresh();
            System.Windows.Automation.AutomationProperties.SetName(
                Hero, Hero.Label);
            // Status pill: hidden while Off, narration while busy
            // (the newest step), plain state once settled. Tapping
            // it opens the session steps and log sheet.
            StatusPillRow.Visibility = state.State == ConnectionState.Disconnected
                ? Visibility.Collapsed : Visibility.Visible;
            StatusText.Text = state.State switch
            {
                ConnectionState.Connecting when state.Steps.Count > 0 =>
                    L10n.T(state.Steps[^1]),
                ConnectionState.Connected => L10n.T("Connected"),
                ConnectionState.Jammed => L10n.T("Traffic blocked"),
                ConnectionState.Error => L10n.T("Failed"),
                _ => Hero.Label,
            };
            StatusPill.ToolTip = L10n.T("Status. Tap for this session's steps.");
            NextExitButton.Content = L10n.T("Next exit");
            NextExitButton.IsEnabled = state.IsConnected;
            // Status card. Windows state has no exit IP, ping or
            // cleanness percent, so the detail lines carry the
            // real mode and local endpoint, never invented numbers.
            ExitText.Text = state.ExitCountryCode.Length > 0
                ? L10n.CountryName(state.ExitCountryCode, state.ExitCountryName)
                : state.SelectedCountryCode.Length > 0
                    ? L10n.CountryName(state.SelectedCountryCode,
                        Countries.Of(state.SelectedCountryCode)?.EnglishName
                        ?? state.SelectedCountryCode)
                    : L10n.T("Automatic");
            StatusDot.Fill = (Brush)FindResource(state.State switch
            {
                ConnectionState.Connected => "Primary",
                ConnectionState.Connecting => "Secondary",
                ConnectionState.Jammed => "Tertiary",
                ConnectionState.Error => "Error",
                _ => "OutlineVariant",
            });
            var modeLabel = state.Mode switch
            {
                ConnectionMode.SystemProxy => L10n.T("Proxy only"),
                ConnectionMode.SocksOnly => L10n.T("SOCKS only"),
                _ => "VPN",
            };
            ExitDetailText.Text = state.State == ConnectionState.Disconnected
                ? L10n.T("Not connected") + " · " + modeLabel
                : Hero.Label + " · " + modeLabel;
            ModeSummaryText.Text = $"SOCKS5 127.0.0.1:{state.SocksPort}";
            ModeTitle.Text = L10n.T("Connection mode");
            ModeTunButton.Content = "VPN";
            ModeProxyButton.Content = L10n.T("Proxy only");
            ModeSocksButton.Content = L10n.T("SOCKS only");
            MarkMode(ModeTunButton, state.Mode == ConnectionMode.Tun);
            MarkMode(ModeProxyButton, state.Mode == ConnectionMode.SystemProxy);
            MarkMode(ModeSocksButton, state.Mode == ConnectionMode.SocksOnly);
            KillSwitchText.Text = state.KillSwitchUp ? L10n.T("Kill switch") : "";
            TrafficCard.Visibility = state.IsConnected
                ? Visibility.Visible : Visibility.Collapsed;
            TrafficTitle.Text = L10n.T("SPEED");
            TotalTitle.Text = L10n.T("TOTAL");
            TrafficText.Text =
                $"{L10n.T("↓ Download")} {L10n.Counter(FormatBps(state.DownloadBps))}\n" +
                $"{L10n.T("↑ Upload")} {L10n.Counter(FormatBps(state.UploadBps))}";
            SessionText.Text =
                $"{L10n.T("↓ Download")} {L10n.Counter(FormatBytes(state.SessionDownBytes))}\n" +
                $"{L10n.T("↑ Upload")} {L10n.Counter(FormatBytes(state.SessionUpBytes))}";
            if (state.IsConnected)
            {
                _downHistory.Add(state.DownloadBps);
                _upHistory.Add(state.UploadBps);
                if (_downHistory.Count > 60) _downHistory.RemoveAt(0);
                if (_upHistory.Count > 60) _upHistory.RemoveAt(0);
                DrawTraffic(_downHistory, _upHistory);
            }
            SpeedButton.Content = _speedCts is not null
                ? L10n.T("Stop") : L10n.T("Speed");
            LanTitle.Text = L10n.T("Share proxy");
            ShareCloseButton.Content = L10n.T("Close");
            RenderLan();
            StepsTitle.Text = L10n.T("Session steps");
            LogText.Text = state.Steps.Count == 0 && state.LogLines.Count == 0
                ? L10n.T("Nothing yet this session.")
                : string.Join("\n",
                    state.Steps.Select(step => L10n.T(step))
                        .Concat(state.LogLines));
            if (_logPinnedToBottom) LogScroll.ScrollToBottom();
            LogCopyButton.Content = L10n.T("Copy log");
            LogSaveButton.Content = L10n.T("Save log");
            LogCloseButton.Content = L10n.T("Close");
            CountryLabelText.Text = L10n.T("EXIT COUNTRY");
            CountryValueText.Text = state.SelectedCountryCode.Length > 0
                ? L10n.CountryName(state.SelectedCountryCode,
                    Countries.Of(state.SelectedCountryCode)?.EnglishName
                    ?? state.SelectedCountryCode)
                : L10n.T("Automatic");
            CountryChevron.Text = L10n.IsFa ? "‹" : "›";
            // One line, exact in all four languages.
            FooterText.Text = L10n.T("Made with love ♥️ in Iran");
            LanguageButton.Content = L10n.T("Language") + ": " +
                L10n.NativeName(L10n.Language);
            ThemeButton.Content = L10n.T("Appearance") + ": " +
                L10n.T(_app.Settings.ThemeMode switch
                {
                    "light" => "Light",
                    "dark" => "Dark",
                    _ => "System",
                });
            UpdateButton.Content = L10n.T("Check for updates");
            LogButton.Content = L10n.T("Session steps");
            LogExportButton.Content = L10n.T("Share log");
            AboutTitle.Text = L10n.T("ABOUT WAYOUT");
            AboutText.Text = L10n.T(
                "WayOut chains your configs through an Aether WARP MASQUE entry, so traffic reaches the exit config through the tunnel and never beside it. Pick a country, a saved exit, your own subscription, or let Automatic choose. The first config that answers and proves its exit serves, spares stay ready, and a stalled exit is switched without dropping the tunnel.");
            AboutVersionText.Text = L10n.Language switch
            {
                L10n.Persian => $"نسخهٔ {UpdateCheck.CurrentVersion()}",
                L10n.Chinese => $"版本 {UpdateCheck.CurrentVersion()}",
                L10n.Russian => $"Версия {UpdateCheck.CurrentVersion()}",
                _ => $"Version {UpdateCheck.CurrentVersion()}",
            };
            AboutReleasesButton.Content = L10n.T("Releases");
            AboutTelegramButton.Content = L10n.T("Telegram channel");
            AboutCloseButton.Content = L10n.T("Close");
            RenderSettings();
        }
        finally { _rendering = false; }
    }

    private void MarkMode(Button button, bool active)
    {
        button.Background = (Brush)FindResource(
            active ? "PrimaryContainer" : "SurfaceContainerHigh");
        button.Foreground = (Brush)FindResource(
            active ? "OnPrimaryContainer" : "OnSurface");
        button.FontWeight = active ? FontWeights.Bold : FontWeights.Normal;
    }

    // LAN auth surface: bind address, auth state and the actual
    // credentials always visible. Authenticated by default;
    // unauthenticated needs the explicit toggle and carries a
    // plain warning (plan sections 3 and 5). The credentials shown
    // are the ones InboundConfig writes into the serving config.
    private void RenderLan()
    {
        var state = _app.State;
        LanToggle.Content = L10n.T("Share proxy");
        LanToggle.IsChecked = state.LanOn;
        LanAuthToggle.Content = L10n.T("Require password");
        LanAuthToggle.IsChecked = state.LanAuthenticated;
        LanText.Text = !state.LanOn
            ? $"SOCKS5 127.0.0.1:{state.SocksPort}"
            : state.LanAuthenticated
                ? $"SOCKS5 {state.LanBind}:{state.SocksPort}\n" +
                  $"{L10n.T("Username")}: {state.LanUser}   " +
                  $"{L10n.T("Password")}: {state.LanPassword}"
                : $"SOCKS5 {state.LanBind}:{state.SocksPort} · " +
                  L10n.T("No password. Anyone on the local network can connect.");
        LanText.Foreground = state.LanOn && !state.LanAuthenticated
            ? (Brush)FindResource("Error")
            : (Brush)FindResource("OnSurface");
    }

    private void RenderSettings()
    {
        var s = _app.Settings;
        SettingsTitle.Text = L10n.T("Settings");
        CloseToTrayToggle.Content = L10n.T("Close to tray");
        CloseToTrayToggle.IsChecked = s.CloseToTray;
        AutostartToggle.Content = L10n.T("Start on login");
        AutostartToggle.IsChecked = s.Autostart;
        ConnectOnStartToggle.Content = L10n.T("Connect on start");
        ConnectOnStartToggle.IsChecked = s.ConnectOnStart;
        AutoUpdateToggle.Content = L10n.T("Automatic update check");
        AutoUpdateToggle.IsChecked = s.AutoUpdateCheck;
        PureBlackToggle.Content = L10n.T("Pure black");
        PureBlackToggle.IsChecked = s.PureBlack;
        AccentTitle.Text = L10n.T("Accent");
        var accentIndex = Enum.TryParse<Accent>(s.Accent, true, out var accent)
            ? (int)accent : 0;
        if (AccentBox.SelectedIndex != accentIndex)
            AccentBox.SelectedIndex = accentIndex;
        TerminalCopyButton.Content = L10n.T("Copy terminal proxy");
        RestoreProxyButton.Content = L10n.T("Restore previous proxy");
        RestoreProxyButton.Visibility = _app.State.ProxyRecoveryPending
            ? Visibility.Visible : Visibility.Collapsed;
        SettingsCloseButton.Content = L10n.T("Close");
    }

    private static string FormatBps(double bps) => bps switch
    {
        >= 1e9 => $"{bps / 1e9:0.0} Gbps",
        >= 1e6 => $"{bps / 1e6:0.0} Mbps",
        >= 1e3 => $"{bps / 1e3:0.0} Kbps",
        _ => $"{bps:0} bps",
    };

    private static string FormatBytes(long bytes) => bytes switch
    {
        >= 1L << 30 => $"{bytes / (double)(1L << 30):0.00} GB",
        >= 1L << 20 => $"{bytes / (double)(1L << 20):0.0} MB",
        >= 1L << 10 => $"{bytes / (double)(1L << 10):0.0} KB",
        _ => $"{bytes} B",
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

    private void ToggleConnection()
    {
        if (_app.State.State is ConnectionState.Connected
            or ConnectionState.Connecting or ConnectionState.Jammed)
            _app.Intents.Disconnect();
        else _app.Intents.Connect();
    }

    private void OnHeroTap(object sender, MouseButtonEventArgs e)
    {
        Hero.Focus();
        ToggleConnection();
    }

    private void OnHeroKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key is Key.Enter or Key.Space)
        {
            e.Handled = true;
            ToggleConnection();
        }
    }

    // Esc closes the open sheet, topmost first. An open combo
    // dropdown keeps its own Esc, so the sheet under it survives.
    private void OnWindowPreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Escape) return;
        if (Keyboard.FocusedElement is ComboBox { IsDropDownOpen: true })
            return;
        foreach (var panel in new[] { LogPanel, AboutPanel, SharePanel, SettingsPanel })
        {
            if (panel.Visibility != Visibility.Visible) continue;
            panel.Visibility = Visibility.Collapsed;
            e.Handled = true;
            return;
        }
    }

    // Guarded roads out of the app: a busy clipboard or a machine
    // with no browser handler must report Failed, never crash a
    // click handler.
    private static bool TryCopy(string text)
    {
        try { Clipboard.SetText(text); return true; }
        catch { return false; }
    }

    private static bool OpenUrl(string url)
    {
        try
        {
            Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
            return true;
        }
        catch { return false; }
    }

    private void OnAboutReleases(object sender, RoutedEventArgs e)
    {
        if (!OpenUrl(UpdateCheck.ReleasesPage))
            AboutReleasesButton.Content = L10n.T("Failed");
    }

    private void OnAboutTelegram(object sender, RoutedEventArgs e)
    {
        if (!OpenUrl("https://t.me/WayOut_Proxy"))
            AboutTelegramButton.Content = L10n.T("Failed");
    }

    private void OnNextExit(object sender, RoutedEventArgs e) =>
        _app.Intents.NextExit();

    private void OnModeTun(object sender, RoutedEventArgs e) =>
        _app.Intents.SetMode(ConnectionMode.Tun);
    private void OnModeProxy(object sender, RoutedEventArgs e) =>
        _app.Intents.SetMode(ConnectionMode.SystemProxy);
    private void OnModeSocks(object sender, RoutedEventArgs e) =>
        _app.Intents.SetMode(ConnectionMode.SocksOnly);

    // Country picker: Automatic plus visible countries with counts,
    // under-10 omitted with the selected-country exception, the
    // Countries.Visible rule from the brain. Picking persists and,
    // while connected, reselects through the controller.
    private void OnCountry(object sender, RoutedEventArgs e)
    {
        var state = _app.State;
        var counted = state.CountryCounts
            .Select(pair => (Country: Countries.Of(pair.Key) ??
                             new Countries.Country(pair.Key, pair.Key),
                             Count: pair.Value))
            .OrderBy(item => item.Country.EnglishName)
            .ToList();
        var visible = Countries.Visible(counted, state.SelectedCountryCode);
        var list = new ListBox { MinWidth = 340, MinHeight = 320 };
        // Single click picks and closes, Enter picks the
        // highlighted row, Esc closes without picking. Arrow
        // keys only move the highlight, they never pick.
        Window? dialogueRef = null;
        void Pick(ListBoxItem item)
        {
            _app.Intents.SetCountry(item.Tag as string ?? "");
            dialogueRef?.Close();
        }
        ListBoxItem Row(string content, string code, bool selected)
        {
            var item = new ListBoxItem
            {
                Content = content, Tag = code, IsSelected = selected,
            };
            item.PreviewMouseLeftButtonUp += (_, _) => Pick(item);
            return item;
        }
        list.Items.Add(Row(L10n.T("Automatic"), "",
            state.SelectedCountryCode.Length == 0));
        foreach (var (country, count) in visible)
        {
            list.Items.Add(Row(
                $"{L10n.CountryName(country.Code, country.EnglishName)}" +
                $"  ({L10n.Counter(count.ToString())})",
                country.Code, country.Code == state.SelectedCountryCode));
        }
        var dialogue = new Window
        {
            Title = L10n.T("Exit country"),
            Content = list,
            Width = 400, Height = 480,
            Owner = this,
            WindowStartupLocation = WindowStartupLocation.CenterOwner,
            FlowDirection = FlowDirection,
            Background = (Brush)FindResource("Surface"),
            Foreground = (Brush)FindResource("OnSurface"),
            FontFamily = (FontFamily)FindResource("Vazir"),
        };
        dialogueRef = dialogue;
        list.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.Enter && list.SelectedItem is ListBoxItem item)
            {
                e.Handled = true;
                Pick(item);
            }
        };
        dialogue.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.Escape)
            {
                e.Handled = true;
                dialogue.Close();
            }
        };
        dialogue.Loaded += (_, _) =>
        {
            // The current pick starts in view and focused, not
            // buried wherever the alphabet left it.
            if (list.SelectedItem is ListBoxItem selected)
            {
                list.ScrollIntoView(selected);
                selected.Focus();
            }
            else list.Focus();
        };
        dialogue.ShowDialog();
    }

    private void OnLanChanged(object sender, RoutedEventArgs e)
    {
        if (_rendering || _app.Controller is null) return;
        _ = _app.Controller.SetLanAsync(
            LanToggle.IsChecked == true,
            LanAuthToggle.IsChecked == true);
    }

    // Language picker: English, Persian, Simplified Chinese and
    // Russian, each named in its own language, current one ticked.
    // Picking applies at once and the saved choice wins on every
    // later launch, in every direction.
    private void OnLanguage(object sender, RoutedEventArgs e)
    {
        var menu = new ContextMenu
        {
            PlacementTarget = LanguageButton,
            FlowDirection = FlowDirection,
        };
        foreach (var lang in L10n.Supported)
        {
            var picked = lang;
            var item = new MenuItem
            {
                Header = L10n.NativeName(lang),
                IsCheckable = true,
                IsChecked = lang == L10n.Language,
            };
            item.Click += (_, _) => ApplyLanguage(picked);
            menu.Items.Add(item);
        }
        menu.IsOpen = true;
    }

    private void ApplyLanguage(string lang)
    {
        L10n.Save(lang, saved =>
        {
            _app.Settings.Language = saved;
            _app.SaveSettings();
        });
        // Speed size labels carry the language too.
        var selected = SpeedSizeBox.SelectedIndex;
        SpeedSizeBox.Items.Clear();
        foreach (var size in SpeedSize.All)
            SpeedSizeBox.Items.Add(size.Name == "Light"
                ? L10n.T("Light size") : size.Name);
        SpeedSizeBox.SelectedIndex = Math.Max(0, selected);
        var accentSelected = AccentBox.SelectedIndex;
        _rendering = true;
        try
        {
            FillAccentBox();
            AccentBox.SelectedIndex = Math.Max(0, accentSelected);
        }
        finally { _rendering = false; }
        Render();
        _app.Tray?.SetState(_app.State.State, _app.State.Mode,
            causedByUser: true, _app.Palette);
    }

    private void OnTheme(object sender, RoutedEventArgs e)
    {
        _app.Settings.ThemeMode = _app.Settings.ThemeMode switch
        {
            "system" => "light",
            "light" => "dark",
            _ => "system",
        };
        _app.SaveSettings();
        _app.ApplyTheme();
        Render();
    }

    private void OnSettings(object sender, RoutedEventArgs e)
    {
        _rendering = true;
        try { RenderSettings(); }
        finally { _rendering = false; }
        SettingsPanel.Visibility = Visibility.Visible;
    }

    private void OnSettingsClose(object sender, RoutedEventArgs e) =>
        SettingsPanel.Visibility = Visibility.Collapsed;

    private void OnShare(object sender, RoutedEventArgs e)
    {
        _rendering = true;
        try { RenderLan(); }
        finally { _rendering = false; }
        SharePanel.Visibility = Visibility.Visible;
    }

    private void OnShareClose(object sender, RoutedEventArgs e) =>
        SharePanel.Visibility = Visibility.Collapsed;

    private void OnInfo(object sender, RoutedEventArgs e) =>
        AboutPanel.Visibility = Visibility.Visible;

    private void OnAboutClose(object sender, RoutedEventArgs e) =>
        AboutPanel.Visibility = Visibility.Collapsed;

    // Status pill tap, Android behavior: the session steps and
    // living log sheet opens, pinned to the newest line. The
    // settings sheet carries the same entry for the Off state,
    // where the pill row is hidden.
    private void OnStatusPill(object sender, RoutedEventArgs e)
    {
        SettingsPanel.Visibility = Visibility.Collapsed;
        LogNoteText.Text = L10n.T(
            "Share log. Addresses and destinations redacted.");
        LogPanel.Visibility = Visibility.Visible;
        _logPinnedToBottom = true;
        // Layout lands after the sheet shows; scroll once it has.
        Dispatcher.BeginInvoke(() => LogScroll.ScrollToBottom(),
            System.Windows.Threading.DispatcherPriority.Loaded);
    }

    private void OnLogClose(object sender, RoutedEventArgs e) =>
        LogPanel.Visibility = Visibility.Collapsed;

    // The export text is the DecisiveLog file itself, the same
    // redacted road the controller writes (StateDir/wayout.log),
    // read shared so the live writer is never blocked. Before the
    // file exists, the session steps and log lines stand in. Every
    // line passes DecisiveLog.Redact again on the way out, line by
    // line because redaction eats control characters, newlines
    // included.
    private string LogExportText()
    {
        string raw;
        try
        {
            var path = Path.Combine(Settings.StateDir(), "wayout.log");
            using var stream = new FileStream(path, FileMode.Open,
                FileAccess.Read, FileShare.ReadWrite);
            using var reader = new StreamReader(stream);
            raw = reader.ReadToEnd();
        }
        catch
        {
            raw = string.Join("\n", _app.State.Steps
                .Concat(_app.State.LogLines));
        }
        return string.Join("\n", raw.Split('\n')
            .Select(line => DecisiveLog.Redact(line.TrimEnd('\r'))));
    }

    private void OnLogCopy(object sender, RoutedEventArgs e) =>
        LogNoteText.Text = TryCopy(LogExportText())
            ? L10n.T("Copied") + "." : L10n.T("Failed");

    private void OnLogSave(object sender, RoutedEventArgs e)
    {
        if (SaveLog() is { } note) LogNoteText.Text = note;
    }

    // Android keeps Share log in Settings only; the settings
    // entry is the parity road, the sheet buttons are the extra.
    private void OnSettingsLogExport(object sender, RoutedEventArgs e)
    {
        if (SaveLog() is { } note) SettingsNote.Text = note;
    }

    private string? SaveLog()
    {
        var dialogue = new Microsoft.Win32.SaveFileDialog
        {
            Title = L10n.T("Share log"),
            FileName = "wayout-log.txt",
            Filter = "Text (*.txt)|*.txt|All files (*.*)|*.*",
        };
        if (dialogue.ShowDialog(this) != true) return null;
        try
        {
            File.WriteAllText(dialogue.FileName, LogExportText());
            return dialogue.FileName;
        }
        catch
        {
            return L10n.T("Failed");
        }
    }

    private void OnSettingChanged(object sender, RoutedEventArgs e)
    {
        if (_rendering) return;
        var s = _app.Settings;
        var autostartChanged =
            s.Autostart != (AutostartToggle.IsChecked == true) ||
            s.ConnectOnStart != (ConnectOnStartToggle.IsChecked == true);
        s.CloseToTray = CloseToTrayToggle.IsChecked == true;
        s.Autostart = AutostartToggle.IsChecked == true;
        s.ConnectOnStart = ConnectOnStartToggle.IsChecked == true;
        s.AutoUpdateCheck = AutoUpdateToggle.IsChecked == true;
        var pureBlackChanged = s.PureBlack != (PureBlackToggle.IsChecked == true);
        s.PureBlack = PureBlackToggle.IsChecked == true;
        _app.SaveSettings();
        if (autostartChanged)
        {
            var exe = Environment.ProcessPath ??
                      System.IO.Path.Combine(AppContext.BaseDirectory, "WayOut.exe");
            var ok = Autostart.Set(s.Autostart, exe, s.ConnectOnStart);
            SettingsNote.Text = ok ? "" : L10n.T("Settings could not be saved");
            if (!ok)
            {
                s.Autostart = false;
                _app.SaveSettings();
                RenderSettings();
            }
        }
        if (pureBlackChanged)
        {
            _app.ApplyTheme();
            Render();
        }
    }

    // Translated display names, Android accent names; the enum
    // name rides in Tag because that is what Settings persists.
    private static string AccentLabel(Accent accent) => L10n.T(accent switch
    {
        Accent.Ocean => "Ocean teal",
        Accent.Violet => "Violet nebula",
        Accent.Sunset => "Sunset copper",
        Accent.Forest => "Forest emerald",
        Accent.Rose => "Rose quartz",
        Accent.Arctic => "Arctic blue",
        Accent.Amber => "Amber gold",
        Accent.WindowsAccent => "Windows accent",
        _ => "Default",
    });

    private void FillAccentBox()
    {
        AccentBox.Items.Clear();
        foreach (var accent in Enum.GetValues<Accent>())
            AccentBox.Items.Add(new ComboBoxItem
            {
                Content = AccentLabel(accent),
                Tag = accent.ToString(),
            });
    }

    private void OnAccentChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_rendering || AccentBox.SelectedItem is not ComboBoxItem { Tag: string name })
            return;
        _app.Settings.Accent = name;
        _app.SaveSettings();
        _app.ApplyTheme();
        Render();
    }

    private void OnTerminalCopy(object sender, RoutedEventArgs e)
    {
        // Live port, never hardcoded. PowerShell text is the
        // Windows-native default; the note names the warning.
        SettingsNote.Text = TryCopy(TerminalProxy.CopyText(
                TerminalShell.PowerShell, _app.State.SocksPort))
            ? L10n.T("Copied") + ". " + TerminalProxy.AlreadyOpenWarning
            : L10n.T("Failed");
    }

    private void OnRestoreProxy(object sender, RoutedEventArgs e)
    {
        if (_app.Controller is not null)
            _ = _app.Controller.RestoreProxyOnRulingAsync();
    }

    private async void OnSpeedTest(object sender, RoutedEventArgs e)
    {
        if (_speedCts is not null)
        {
            _speedCts.Cancel();
            return;
        }
        if (!_app.State.IsConnected)
        {
            SpeedText.Text = L10n.T(
                "Connect first. The test runs through the chained exit.");
            return;
        }
        var size = SpeedSize.All[Math.Clamp(
            SpeedSizeBox.SelectedIndex, 0, SpeedSize.All.Length - 1)];
        _speedCts = new CancellationTokenSource();
        SpeedButton.Content = L10n.T("Stop");
        try
        {
            // Live port from state, size from the selector, and the
            // download URL asks for exactly the size being measured.
            var runner = new SpeedTestRunner(_app.State.SocksPort);
            var progress = new Progress<SpeedProgress>(p =>
                SpeedText.Text = $"{L10n.T(p.Phase.ToString())} " +
                                 $"{L10n.Counter(FormatBps(p.Bps))}");
            var (down, up) = await runner.RunAsync(size,
                $"https://speed.cloudflare.com/__down?bytes={size.DownBytes}",
                "https://speed.cloudflare.com/__up", progress, _speedCts.Token);
            SpeedText.Text = L10n.T("Download") + " " +
                L10n.Counter(FormatBps(down)) + " · " +
                L10n.T("Upload") + " " + L10n.Counter(FormatBps(up));
        }
        catch (OperationCanceledException)
        {
            SpeedText.Text = L10n.T("Stop");
        }
        catch
        {
            SpeedText.Text = L10n.T("Failed");
        }
        finally
        {
            _speedCts.Dispose();
            _speedCts = null;
            SpeedButton.Content = L10n.T("Speed");
        }
    }

    private async void OnUpdate(object sender, RoutedEventArgs e)
    {
        if (_app.Controller is null) return;
        UpdateButton.IsEnabled = false;
        UpdateButton.Content = L10n.T("Checking...");
        try
        {
            var result = await _app.Controller.CheckUpdateAsync();
            switch (result.Verdict)
            {
                case UpdateVerdict.Newer when result.Release is not null:
                    ShowUpdateDialogue(result.Release);
                    break;
                case UpdateVerdict.Latest:
                    ShowMessage(L10n.T("You have the latest version"),
                        result.CurrentVersion);
                    break;
                default:
                    ShowMessage(L10n.T("Update check failed."),
                        L10n.T("GitHub could not be reached."));
                    break;
            }
        }
        finally
        {
            UpdateButton.IsEnabled = true;
            Render();
        }
    }

    private void ShowMessage(string title, string body)
    {
        var panel = new StackPanel { Margin = new Thickness(20) };
        panel.Children.Add(new TextBlock
        {
            Text = title, FontSize = 16, TextWrapping = TextWrapping.Wrap,
            FontFamily = (FontFamily)FindResource("VazirBold"),
        });
        if (body.Length > 0)
            panel.Children.Add(new TextBlock
            {
                Text = body, TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 8, 0, 0),
            });
        var close = new Button
        {
            Content = L10n.T("Close"),
            HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(0, 16, 0, 0),
        };
        panel.Children.Add(close);
        var dialogue = new Window
        {
            Title = "WayOut",
            Content = panel,
            Width = 420, Height = 240,
            Owner = this,
            WindowStartupLocation = WindowStartupLocation.CenterOwner,
            FlowDirection = FlowDirection,
            Background = (Brush)FindResource("Surface"),
            Foreground = (Brush)FindResource("OnSurface"),
            FontFamily = (FontFamily)FindResource("Vazir"),
        };
        close.Click += (_, _) => dialogue.Close();
        dialogue.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.Escape) { e.Handled = true; dialogue.Close(); }
        };
        dialogue.ShowDialog();
    }

    // Bilingual update dialogue: only the app language section,
    // styled, bullets real, no raw markdown. Never empty: a release
    // without a notes section still shows the version, a plain line
    // and the release page button.
    public void ShowUpdateDialogue(ReleaseInfo release)
    {
        var section = ReleaseNotes.Select(release.Body, L10n.IsFa);
        var blocks = ReleaseNotes.Parse(section);
        var panel = new StackPanel { Margin = new Thickness(20) };
        panel.Children.Add(new TextBlock
        {
            Text = L10n.Language switch
            {
                L10n.Persian => $"نسخهٔ {release.Version} آمده است",
                L10n.Chinese => $"版本 {release.Version} 已发布",
                L10n.Russian => $"Доступна версия {release.Version}",
                _ => $"Version {release.Version} is available",
            },
            FontSize = 18,
            FontFamily = (FontFamily)FindResource("VazirBold"),
        });
        if (blocks.Count == 0)
        {
            panel.Children.Add(new TextBlock
            {
                Text = L10n.T("Update available"),
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 12, 0, 0),
            });
        }
        foreach (var block in blocks)
        {
            panel.Children.Add(new TextBlock
            {
                Text = block.Kind == "bullet" ? "• " + block.Text : block.Text,
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, block.Kind == "heading" ? 14 : 4, 0, 0),
                FontWeight = block.Kind == "heading"
                    ? FontWeights.Bold : FontWeights.Normal,
            });
        }
        var buttons = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(0, 16, 0, 0),
        };
        var open = new Button
        {
            Content = L10n.T("Open release page"),
            Margin = new Thickness(4, 0, 4, 0),
        };
        var close = new Button
        {
            Content = L10n.T("Close"),
            Margin = new Thickness(4, 0, 4, 0),
        };
        buttons.Children.Add(open);
        buttons.Children.Add(close);
        panel.Children.Add(buttons);
        var dialogue = new Window
        {
            Title = "WayOut",
            Content = new ScrollViewer { Content = panel },
            Width = 560, Height = 520,
            Owner = this,
            WindowStartupLocation = WindowStartupLocation.CenterOwner,
            FlowDirection = FlowDirection,
            Background = (Brush)FindResource("Surface"),
            Foreground = (Brush)FindResource("OnSurface"),
            FontFamily = (FontFamily)FindResource("Vazir"),
        };
        open.Click += (_, _) =>
        {
            var url = ReleaseNotes.IsSafeLink(release.HtmlUrl)
                ? release.HtmlUrl : UpdateCheck.ReleasesPage;
            if (!OpenUrl(url)) open.Content = L10n.T("Failed");
        };
        close.Click += (_, _) => dialogue.Close();
        dialogue.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.Escape) { e.Handled = true; dialogue.Close(); }
        };
        dialogue.ShowDialog();
    }

    protected override void OnClosing(System.ComponentModel.CancelEventArgs e)
    {
        _app.Settings.WindowWidth = Width;
        _app.Settings.WindowHeight = Height;
        if (WindowState == WindowState.Normal)
        {
            _app.Settings.WindowLeft = Left;
            _app.Settings.WindowTop = Top;
        }
        _app.SaveSettings();
        if (_app.IsQuitting)
        {
            base.OnClosing(e);
            return;
        }
        if (_app.Settings.CloseToTray)
        {
            e.Cancel = true;
            Hide();
            base.OnClosing(e);
            return;
        }
        // Plain close quits cleanly through the same road as tray
        // Quit, so cores, TUN, kill switch and system proxy are
        // torn down in order instead of dying with the process.
        e.Cancel = true;
        _app.RequestQuit();
        base.OnClosing(e);
    }
}
