// SPDX-License-Identifier: AGPL-3.0-only
// Main window: exact current Android tablet landscape, surface
// for surface, collapsing to the Android portrait one column
// (hero above, right column below scrolling) when the window is
// portrait or narrow. Country flags are the bundled Flag.xaml
// vector drawings inline before the country name, the place
// Android puts its flag emoji, because Windows emoji fonts
// render flag codes as letter pairs. Header wordmark and
// share, info, settings vector
// buttons; hero physically left in every language; right column
// status pill and Next exit, status card with flag, IP, ping and
// cleanness gauge, traffic card with vertical SPEED and TOTAL
// rectangles over the live graph, exit country card, one-line
// footer with the lion-and-sun flag. Settings, Share and About
// are stretched center panels; Exit country, Session steps,
// Speed Test and IP information are bottom sheets. Scaled-dp
// surfaces carry tablet effective values (card radius 18.4,
// sheet radius 32.2, sheet cap 736, panel cap 690, sheet side
// padding 27.6, handle 73.6x4.6, settings row 55.2).
// Renders AppState only; actions raise intents the controller
// owns. Persian mirrors through FlowDirection while the body
// grid stays LeftToRight, so the hero never moves. English
// jargon stays in English script inside Persian sentences.
// Iran-road note: narration names the live layer (entry, list,
// testing, proving) because a silent spinner on a filtered road
// tells the user nothing; background work stays subordinate to
// live traffic, gauges and graphs only repaint on new samples.
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Automation.Peers;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Effects;
using System.Windows.Threading;
using WayOut.Core;
using WayOut.Engine;
using WayOut.Windows;
// No System.Windows.Shapes using on purpose: Path must stay
// System.IO.Path (CI 248 ambiguous Path, Shapes versus IO).
// Every shape type below is fully qualified.

namespace WayOut.App;

public partial class MainWindow : Window
{
    private readonly App _app;
    private bool _logPinnedToBottom = true;
    private bool _rendering;
    private CancellationTokenSource? _speedCts;
    private readonly List<double> _downHistory = new();
    private readonly List<double> _upHistory = new();
    private DateTime _lastSample = DateTime.MinValue;
    private ConnectionState _lastState = ConnectionState.Disconnected;
    private readonly DispatcherTimer _connectTimer = new()
        { Interval = TimeSpan.FromMilliseconds(100) };
    private DateTime _connectStarted;
    private double _connectPercent;
    private int _speedSizeIndex;
    private SpeedProvider _speedProvider = SpeedProvider.Apple;
    private SpeedResult? _speedResult;
    private SpeedProgress? _speedProgress;
    private string _speedNote = "";
    private string _speedExitIp = "";
    private string _speedConfigName = "";
    private double _speedDownNow;
    private double _speedUpNow;
    private readonly List<Button> _speedProviderChips = new();
    private int _cleanSignature;
    private bool _cleanStaggerPending;
    private string _logSignature = "";
    private readonly List<long> _logRenderedIds = new();
    private ReleaseInfo? _updateRelease;
    // Android manual-check status behind About, retranslated at
    // render: a message key, or the available version alone.
    private string _updateStatusKey = "";
    private string _updateStatusVersion = "";
    private bool _updateScrollResetPending = true;
    private readonly Dictionary<string, bool> _sectionOpen = new();
    private readonly Dictionary<StackPanel, int> _sectionGeneration = new();
    private string _settingsRowsLanguage = "";
    private string _geoRowsLanguage = "";
    private bool _logExportWarned;
    private readonly HashSet<Border> _modalSheets = new();
    private readonly Dictionary<Border, Grid> _sheetPanel = new();
    // Settings staging, Android shape: nothing applies until the
    // tick saves; X, scrim and Esc discard every staged value.
    private bool _settingsOpen;
    private string _stagedLanguage = L10n.English;
    private string _stagedTheme = "system";
    private Accent _stagedAccent = Accent.Default;
    private ConnectionMode _stagedMode = ConnectionMode.Tun;
    private string _stagedGeoSource = "FDeghy/Iran-v2ray-rules";
    // Manual bypass and DNS staging, same discard road as
    // every staged value: X, scrim and Esc drop them, the
    // tick alone writes them. Modes store the DnsPresets id,
    // manual is "custom" on both roads.
    private string _stagedManualBypass = "";
    private string _stagedRemoteDnsMode = "auto";
    private string _stagedRemoteDnsCustom = "";
    private string _stagedDomesticDnsMode = "system";
    private string _stagedDomesticDnsCustom = "";
    private string _dnsRowsLanguage = "";
    private bool _remoteDnsOpen;
    private bool _domesticDnsOpen;
    private int _dnsTestGeneration;
    private bool _dnsTestRunning;
    private Button? _remoteDnsHeader;
    private Button? _domesticDnsHeader;
    private StackPanel? _remoteDnsList;
    private StackPanel? _domesticDnsList;
    private TextBox? _remoteDnsBox;
    private TextBox? _domesticDnsBox;
    private TextBlock? _remoteDnsHint;
    private TextBlock? _domesticDnsHint;
    private TextBlock? _remoteDnsValidation;
    private TextBlock? _domesticDnsValidation;
    private readonly DispatcherTimer _manualBypassDebounce = new()
        { Interval = TimeSpan.FromMilliseconds(250) };
    private readonly DispatcherTimer _remoteDnsDebounce = new()
        { Interval = TimeSpan.FromMilliseconds(250) };
    private readonly DispatcherTimer _domesticDnsDebounce = new()
        { Interval = TimeSpan.FromMilliseconds(250) };
    // Split picker staged set, Android stagedPerAppSet road:
    // rows toggle this only, the settings tick saves it.
    private readonly HashSet<string> _splitSelected =
        new(StringComparer.OrdinalIgnoreCase);
    private List<SplitProcessEntry>? _splitEntries;
    private bool _splitLoading;
    private int _splitShown = 50;
    // Settings-content swap state, Android currentContent road:
    // true while the split picker subpage is the settings
    // content, false on the settings view itself. The swap
    // generation keeps a reversed fade from landing stale.
    private bool _splitPickerOpen;
    private int _settingsSwapGeneration;
    // Share QR encode generation: a late encode for a payload
    // the panel has left never paints over the current one.
    private int _shareQrGeneration;
    private bool _savedExpanded;
    // Chevron angle the next country rebuild animates from, so
    // the toggle turns the chevron over the standard motion
    // instead of swapping glyphs in one frame. Null means the
    // rebuild is not a toggle and the chevron rests.
    private double? _savedChevronFrom;
    private double? _subscriptionsChevronFrom;
    private bool _subscriptionsExpanded;
    // Country sheet armed remove (Android armedRemoveId) and the
    // exact saved pick made this session, for its check mark.
    // The persisted exact pick lives in the controller store and
    // AppState does not expose it yet, so a pick from a previous
    // session shows no check until it is picked again.
    private string? _armedRemoveSubscriptionId;
    private string? _openSubscriptionId;
    // Open card detail pages 200 configs at a time, Android
    // shape, so a list of thousands never builds thousands
    // of rows at once. The no-link chip note is the toast
    // road in sheet form: it stands at the top of the
    // subscriptions body and expires on the transient clock.
    private int _openSubscriptionShown = 200;
    private string? _subscriptionNoteTransient;
    private DateTime _subscriptionNoteUntil;
    private string? _exactPickRaw;
    private SavedExitView? _removedSaved;
    private Action? _dialogueDismissed;
    private string _dialogueLinkUrl = "";
    private string _dialogueTitle = "";
    private string _dialogueBody = "";
    private string _dialogueCloseLabel = "";
    private string _dialogueLinkLabel = "";
    private bool _dialogueMarkdown;
    private bool _dialogueAnnouncement;
    private AnnouncementAction _dialogueAction;
    // The launch flow waiting behind this dialogue: connect
    // and the update check stand behind it until the
    // announcement is dismissed or the support flow it
    // opened closes. Held across the donation modal, spent
    // exactly once.
    private Action? _announcementFlowClosed;
    private bool _supportFlowOpen;
    private readonly List<Hyperlink> _dialogueBodyLinks = new();
    // Dismiss delay: time still to wait before any dismissal
    // road may act, counted down only while the dialogue is
    // the surface on screen. Hiding, minimizing or covering
    // it freezes the wait where it stands, so the pause
    // cannot be waited out unread in the tray; reduced
    // motion changes nothing, the delay is a reading pause,
    // not an animation. The timer stops the moment the wait
    // ends, the dialogue closes, or the window does.
    private TimeSpan _dialogueDismissRemaining;
    private DateTime _dialogueCountdownLastTick;
    private bool _dialogueCountdownRunning;
    private string _dialogueDismissAppliedKey = "";
    private readonly DispatcherTimer _dialogueCountdownTimer =
        new() { Interval = TimeSpan.FromMilliseconds(250) };
    // Announcement glow: the donation card flow behind the
    // dialogue words, transforms only, running solely while
    // the announcement is on screen. Its own timer and phase,
    // so the About card road never has to know this surface
    // exists; the two never stand open together.
    private readonly TranslateTransform
        _announcementGradientTransform = new();
    private readonly TranslateTransform
        _announcementGlowATransform = new();
    private readonly TranslateTransform
        _announcementGlowBTransform = new();
    private bool _announcementGlowRunning;
    private double _announcementGlowPhase =
        DonationGlow.StartPhase;
    private double _announcementGlowPhaseAtStart =
        DonationGlow.StartPhase;
    private DateTime _announcementGlowStartedAt;
    private readonly DispatcherTimer _announcementGlowTimer =
        new() { Interval = TimeSpan.FromMilliseconds(50) };
    private readonly List<Button> _speedChips = new();
    private string _shareQrPayload = "";
    private QrCode? _shareQrCode;
    private string? _shareQrEncoding;
    // Sheet drag state, Android SheetSession adapted to pointer:
    // grab zone top 27.6, drag up expands, drag down closes past
    // threshold or on a downward flick, release settles at finger
    // velocity, modal center panels never drag.
    private Grid? _dragPanel;
    private Border? _dragSheet;
    private double _dragStartY;
    private double _dragStartHeight;
    private double _dragStartLift;
    private double _dragDefaultHeight;
    private bool _draggingSheet;
    private bool _dragFromHandle;
    private readonly List<(DateTime At, double Y)> _dragSamples = new();
    // Sheet geometry, Android SheetSession: rest height per sheet
    // (landscape stretched to the top, portrait 0.55 of the
    // window), signed lift above rest (negative is pulled toward
    // closing), dock morph over the last stretch to fullscreen.
    private readonly Dictionary<Border, double> _sheetRestHeight = new();
    private readonly Dictionary<Border, double> _sheetLift = new();
    private readonly Dictionary<Grid, int> _hideGeneration = new();
    // Keyboard road: the element focus returns to when an
    // overlay closes, remembered per panel at open.
    private readonly Dictionary<Grid, IInputElement?> _focusReturn =
        new();
    private readonly DispatcherTimer _settleTimer = new()
        { Interval = TimeSpan.FromMilliseconds(15) };
    private Border? _settleSheet;
    private double _settleFromLift;
    private double _settleToLift;
    private DateTime _settleStarted;
    private double _settleDurationMs = 450;
    private double _settleVelocity;
    private bool _settleRendering;
    private Action? _settleCompleted;
    // Transient feedback survives Render ticks until it expires,
    // Android toast length; canonical text returns after.
    private string? _geoTransient;
    private DateTime _geoTransientUntil;
    private string? _shareTransient;
    private DateTime _shareTransientUntil;
    // One enable apply at a time from the share panel; the
    // button re-renders from state when the apply settles.
    private bool _shareEnabling;
    private Button? _aboutTransientButton;
    private string? _settingsNoteTransient;
    private DateTime _settingsNoteUntil;
    private DateTime _updateOpenFailedUntil;
    private DateTime _aboutTransientUntil;
    private bool _updateChecking;
    private Border[]? _settingsChevrons;
    private readonly Dictionary<Border, DropShadowEffect> _sheetShadows = new();
    private readonly Dictionary<Border, DropShadowEffect> _panelShadows = new();
    private readonly Dictionary<Border, DropShadowEffect> _cleanShadows = new();
    private static readonly string EnglishKicker =
        string.Join("\u200a", "SEAMLESS CONNECTION".ToCharArray());
    // Rebuild guards: country rows and log text only rebuild when
    // their inputs actually change, never on a traffic tick.
    private long? _countryRowsSignature;
    private StackPanel? _savedBody;
    private StackPanel? _subscriptionsBody;
    private bool _savedCollapsing;
    private bool _subscriptionsCollapsing;
    private readonly HashSet<StackPanel> _collapsingBodies = new();
    private string? _speedGaugeAnnouncementKey;
    private string _mirroredLanguage = "";
    private string _fractionLayoutKey = "";
    // False is the XAML two-column rest shape; true after
    // ApplyMainLayout collapses a portrait or narrow window.
    private bool _oneColumn;
    // Android mainScale, copied: main-screen text only, by
    // window size class. Two-column is always 1, so the tablet
    // landscape shape cannot drift; one-column short or narrow
    // is 0.92, one-column tall is 1.05. Derived from the client
    // size, never persisted, never a transform: spacing, cards,
    // icons and touch targets keep their exact sizes, only the
    // 21 registered main text blocks move, each from its XAML
    // base so repeated crossings never compound. The footer is
    // the 22nd main text and stays owned by FitFooter, whose
    // base and fit key both carry this scale. Sheets, panels,
    // dialogues, tray and hero label never scale, Android
    // exact: their sizes are direct tokens with no ts().
    private double _mainScale = 1;
    private readonly (TextBlock Block, double Base)[] _mainText;
    private readonly double _wordmarkLineHeight;
    private string _aboutSignature = "";
    private ProvenanceInfo? _provenance;
    // Donation card glow: transforms and opacity only, slow,
    // running solely while About is the surface on screen.
    // The dialogue rebuilds on its signature alone, so traffic
    // ticks never rebuild entry cards under the reader.
    private readonly TranslateTransform _donationGradientTransform =
        new();
    private readonly TranslateTransform _donationGlowATransform =
        new();
    private readonly TranslateTransform _donationGlowBTransform =
        new();
    private bool _donationGlowRunning;
    private double _donationGlowPhase = DonationGlow.StartPhase;
    private double _donationGlowPhaseAtStart =
        DonationGlow.StartPhase;
    private DateTime _donationGlowStartedAt;
    private readonly DispatcherTimer _donationGlowTimer = new()
        { Interval = TimeSpan.FromMilliseconds(50) };
    private string _donationSignature = "";
    private readonly List<Button> _donationCopyButtons = new();
    private int _donationCopiedIndex = -1;
    private bool _donationCopyFailed;
    private DateTime _donationCopyUntil;
    private readonly DispatcherTimer _transientTimer = new();
    // Live dot and ping tween, Android pulseDot and the line 2
    // latency tween: a new heartbeat measurement pulses the dot
    // once and the number tweens to it, never snaps.
    private long _pingTarget = -1;
    private long _pingShown = -1;
    private long _pingFrom;
    private DateTime _pingTweenStart;
    private readonly DispatcherTimer _pingTimer = new()
        { Interval = TimeSpan.FromMilliseconds(33) };
    private FontFamily? _vazirFont;
    private FontFamily? _vazirMediumFont;
    private FontFamily? _vazirBoldFont;
    private FontFamily? _rajdhaniBoldFont;
    private FontFamily? _rajdhaniFont;
    private static readonly FontFamily SegoeFont = new("Segoe UI");
    // Platform sans bold road for Chinese and Russian, Android
    // usesPlatformSans: Segoe UI Semibold is the Windows bold
    // display face of the platform sans, and its CJK fallback
    // lands on the bold YaHei face. Rajdhani carries no CJK or
    // Cyrillic glyphs, so it must never serve those languages.
    private static readonly FontFamily SegoeBoldFont =
        new("Segoe UI Semibold");

    public MainWindow(App app)
    {
        _app = app;
        InitializeComponent();
        // Capture main text bases from the XAML literals before
        // any sizing or render can move them: XAML stays the
        // single source of the Android base sizes.
        _mainText = new[]
        {
            Wordmark, Kicker, StatusText, NextExitText,
            ExitText, ExitDetailText, PercentText, LevelText,
            TrafficTitle, SpeedDownSign, SpeedDownText,
            SpeedUpSign, SpeedUpText, TotalTitle,
            TotalDownSign, TotalDownText, TotalUpSign,
            TotalUpText, CountryLabelText, CountryValueText,
            CountryChevron,
        }.Select(block => (block, block.FontSize)).ToArray();
        _wordmarkLineHeight = Wordmark.LineHeight;
        PressScale.EnsureRegistered();
        // Android addPressScale surfaces only: the status and
        // traffic cards carry no press scale there, the share
        // log card does. Hover is the Windows pointer road on
        // that card, one container step up, cleared on leave
        // so the section style owns the rest fill again.
        PressScale.Register(LogExportCard);
        LogExportCard.MouseEnter += (_, _) =>
            LogExportCard.Background =
                Role("SurfaceContainerHigh");
        LogExportCard.MouseLeave += (_, _) =>
            LogExportCard.ClearValue(
                Border.BackgroundProperty);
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
        Hero.Palette = app.Palette;
        LogScroll.ScrollChanged += (_, e) =>
        {
            _logPinnedToBottom =
                e.VerticalOffset + e.ViewportHeight >= e.ExtentHeight - 110.4;
        };
        _connectTimer.Tick += (_, _) => CreepConnectGauge();
        _settleTimer.Tick += (_, _) => StepSheetSettle();
        _transientTimer.Tick += (_, _) =>
        {
            _transientTimer.Stop();
            Render();
        };
        _pingTimer.Tick += (_, _) => StepPingTween();
        // Live regions: narration and transient results announce
        // politely on change. Traffic counters never do; they
        // would speak every second over the user.
        foreach (var live in new FrameworkElement[]
                 { StatusText, ShareStatusText, GeoStatusText,
                   AddSubscriptionStatusText, SpeedText,
                   SettingsNote, LogRows })
            AutomationProperties.SetLiveSetting(
                live, AutomationLiveSetting.Polite);
        AutomationProperties.SetLiveSetting(
            LanPortError, AutomationLiveSetting.Assertive);
        // Decorative surfaces carry no name and no focus, so
        // they stay out of the automation control view; the
        // controls carrying their meaning stay named. WPF has
        // no AccessibilityView attached property (that is UWP).
        foreach (var decor in new FrameworkElement[]
                 { AmbientTop, AmbientBottom, CountryChevron,
                   FooterFlag, GaugeCanvas, StatusDot,
                   ShareQrCanvas, LanUserHint, LanPasswordHint,
                   AddSubscriptionHint, SplitSearchHint,
                   DonationGlowA, DonationGlowB,
                   DialogueGlowA, DialogueGlowB })
            MarkDecor(decor);
        AutomationProperties.SetName(
            TrafficGraph, L10n.T("Traffic graph, last 60 seconds"));
        AutomationProperties.SetName(
            RightScroll,
            L10n.T("Connection status and live speeds"));
        SizeChanged += (_, _) => OnWindowSized();
        GaugeCanvas.SizeChanged += (_, _) => DrawGauge();
        TrafficGraph.SizeChanged += (_, _) => DrawTraffic();
        SpeedGauge.SizeChanged += (_, _) => DrawSpeedGauge();
        LogScroll.SizeChanged += (_, _) => { if (_logPinnedToBottom) LogScroll.ScrollToBottom(); };
        SourceInitialized += (_, _) => ApplyTitleBarTheme();
        WireSheetDrag(CountryPanel, CountrySheet);
        WireSheetDrag(LogPanel, LogSheet);
        WireSheetDrag(SpeedPanel, SpeedSheet);
        WireSpeedPager();
        WireSheetDrag(CleannessPanel, CleannessSheet);
        WireSheetDrag(AddSubscriptionPanel, AddSubscriptionSheet);
        WireSheetDrag(UpdatePanel, UpdateSheet);
        _modalSheets.Add(AddSubscriptionSheet);
        // Donation glow road: the gradient and the two radial
        // glows carry code-owned transforms the animation
        // drives, parked at their rest pose until About opens.
        // The rounded clip keeps the glows inside the card
        // radius at every size; hide and minimize stop the
        // glow through the same update road as panel changes.
        if (DonationGradientBorder.Background
            is LinearGradientBrush donationGradient)
            donationGradient.Transform =
                _donationGradientTransform;
        DonationGlowA.RenderTransform = _donationGlowATransform;
        DonationGlowB.RenderTransform = _donationGlowBTransform;
        _donationGlowTimer.Tick += (_, _) => StepDonationGlow();
        ApplyDonationGlowPhase();
        DonationCardSurface.SizeChanged +=
            (_, _) => ClipDonationCard();
        // Announcement glow and dismiss countdown roads, the
        // donation wiring in the dialogue seat: code-owned
        // transforms parked at the rest pose, the countdown
        // ticking four times a second only while it holds.
        // Hide and minimize freeze both through the same
        // update road as panel changes; closing the window
        // stops both timers for good.
        if (DialogueGradientBorder.Background
            is LinearGradientBrush dialogueGradient)
        {
            dialogueGradient.Transform =
                _announcementGradientTransform;
            dialogueGradient.Opacity =
                Announcements.GlowWashOpacity;
        }
        DialogueGlowA.RenderTransform =
            _announcementGlowATransform;
        DialogueGlowB.RenderTransform =
            _announcementGlowBTransform;
        _announcementGlowTimer.Tick +=
            (_, _) => StepAnnouncementGlow();
        _dialogueCountdownTimer.Tick +=
            (_, _) => StepDialogueCountdown();
        ApplyAnnouncementGlowPhase();
        DialogueGlowSurface.SizeChanged +=
            (_, _) => ClipAnnouncementGlow();
        StateChanged += (_, _) =>
        {
            UpdateDonationGlow();
            UpdateAnnouncementGlow();
            SyncDialogueCountdown();
        };
        IsVisibleChanged += (_, _) =>
        {
            UpdateDonationGlow();
            UpdateAnnouncementGlow();
            SyncDialogueCountdown();
        };
        Closed += (_, _) =>
        {
            _announcementGlowTimer.Stop();
            _announcementGlowRunning = false;
            _dialogueCountdownTimer.Stop();
            _dialogueCountdownRunning = false;
        };
        // No render here: App renders once after
        // Controller.Initialize and before Show, with the
        // initialized state. Rendering in the constructor too
        // painted the whole window twice at startup, the first
        // time from pre-initialize state nobody ever saw.
    }

    public void ApplyPalette(Palette palette)
    {
        Hero.Palette = palette;
        Hero.Refresh();
        ApplyTitleBarTheme();
        // Radio marks and swatches paint from palette snapshots
        // at build time; a system theme flip beside an open
        // Settings panel must repaint them with the window.
        if (SettingsPanel.Visibility == Visibility.Visible)
        {
            BuildSettingsRows();
            BuildGeoSourceRows();
            // Theme flip repaints the DNS surfaces whole;
            // staged modes, open state and manual texts ride
            // through the rebuild from the staged fields.
            _dnsRowsLanguage = "";
            BuildDnsDropdowns();
        }
        Render();
    }

    private void ApplyTitleBarTheme()
    {
        try
        {
            var hwnd = new WindowInteropHelper(this).Handle;
            if (hwnd == IntPtr.Zero) return;
            var dark = _app.Palette.Dark ? 1 : 0;
            if (DwmSetWindowAttribute(hwnd, 20, ref dark, sizeof(int)) != 0)
                DwmSetWindowAttribute(hwnd, 19, ref dark, sizeof(int));
            // Android paints its bars the palette surface; the
            // caption strip follows on Windows 11 (attributes 35
            // caption, 36 text, COLORREF 0x00BBGGRR) and the
            // calls simply fail below it.
            var caption = ColorRef(_app.Palette.Surface);
            DwmSetWindowAttribute(hwnd, 35, ref caption, sizeof(int));
            var captionText = ColorRef(_app.Palette.OnSurface);
            DwmSetWindowAttribute(hwnd, 36, ref captionText,
                sizeof(int));
        }
        catch { /* frame stays system themed */ }
    }

    private static int ColorRef(Color color) =>
        color.R | (color.G << 8) | (color.B << 16);

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(
        IntPtr hwnd, int attribute, ref int value, int size);

    // Display face per language, Android shape: Persian wears
    // Vazirmatn Bold, English Rajdhani Bold, Chinese and
    // Russian the platform sans bold road. Same sizes and
    // weights everywhere, so no surface shifts.
    private FontFamily DisplayFont() => L10n.Language == L10n.Persian
        ? _vazirBoldFont ??= (FontFamily)FindResource("VazirBold")
        : L10n.UsesPlatformSans
            ? SegoeBoldFont
            : _rajdhaniBoldFont ??=
                (FontFamily)FindResource("RajdhaniBold");

    // Android rajdhaniSemiBold spots: Rajdhani SemiBold in
    // English, platform sans bold for Chinese and Russian,
    // Vazirmatn Medium in Persian, the exact Android face.
    private FontFamily SemiDisplayFont() =>
        L10n.Language == L10n.Persian
            ? _vazirMediumFont ??=
                (FontFamily)FindResource("VazirMedium")
            : L10n.UsesPlatformSans
                ? SegoeBoldFont
                : _rajdhaniFont ??=
                    (FontFamily)FindResource("Rajdhani");

    private FontFamily BodyFont() => L10n.Language == L10n.Persian
        ? _vazirFont ??= (FontFamily)FindResource("Vazir")
        : SegoeFont;

    private Brush Role(string name) => (Brush)FindResource(name);

    private static Color Blend(Color baseColor, Color over, double alpha) =>
        Color.FromRgb(
            (byte)Math.Round(baseColor.R * (1 - alpha) + over.R * alpha),
            (byte)Math.Round(baseColor.G * (1 - alpha) + over.G * alpha),
            (byte)Math.Round(baseColor.B * (1 - alpha) + over.B * alpha));

    // Frozen brush cache: render, traffic and step rows ask for
    // the same role at the same alpha every tick. Bounded, and a
    // clear only costs rebuilding the handful in live use.
    private static readonly Dictionary<Color, SolidColorBrush>
        AlphaBrushes = new();

    private static SolidColorBrush AlphaBrush(Color color, byte alpha)
    {
        var key = Color.FromArgb(alpha, color.R, color.G, color.B);
        if (AlphaBrushes.TryGetValue(key, out var cached))
            return cached;
        if (AlphaBrushes.Count > 256) AlphaBrushes.Clear();
        var brush = new SolidColorBrush(key);
        brush.Freeze();
        AlphaBrushes[key] = brush;
        return brush;
    }

    private static bool ReducedMotion =>
        !SystemParameters.ClientAreaAnimation;

    private static void SetText(TextBlock block, string text)
    {
        if (block.Text != text) block.Text = text;
    }

    // One bundled flag drawing at a given box, Flag.xaml key
    // Flag plus the ISO code. IR rides the exact lion-and-sun
    // drawing the footer and language row already carry. A code
    // with no drawing (junk from a config remark, never a real
    // country) gets a small code plate instead of the letter
    // pair a Windows emoji font would print for the flag code.
    // Decorative: the country name beside it carries the meaning.
    private UIElement FlagElement(string code, double width,
        double height)
    {
        var upper = code.Trim().ToUpperInvariant();
        ImageSource? source = upper == "IR"
            ? (ImageSource)FindResource("LionSunFlag")
            : upper.Length == 2
                ? TryFindResource("Flag" + upper) as ImageSource
                : null;
        UIElement element = source is not null
            ? new Image
            {
                Source = source, Width = width, Height = height,
                Stretch = Stretch.Fill,
                VerticalAlignment = VerticalAlignment.Center,
                SnapsToDevicePixels = true,
            }
            : new Border
            {
                Width = width, Height = height,
                CornerRadius = new CornerRadius(height * 0.18),
                Background = Role("SurfaceContainerHigh"),
                BorderBrush = Role("OutlineVariant"),
                BorderThickness = new Thickness(1),
                VerticalAlignment = VerticalAlignment.Center,
                Child = new TextBlock
                {
                    Text = upper, FontSize = height * 0.58,
                    FontWeight = FontWeights.Bold,
                    FontFamily = SegoeFont,
                    Foreground = Role("OnSurfaceVariant"),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                },
            };
        MarkDecor(element);
        return element;
    }

    // Decor road: no focus, no automation name. WPF peers for
    // unnamed non-focusable elements do not surface as controls.
    private static void MarkDecor(UIElement element)
    {
        element.Focusable = false;
        AutomationProperties.SetName(element, "");
    }

    // Flag drawing inline before the country name, the exact
    // place Android puts its flag emoji: prefix text, flag, then
    // the name text. The signature in Tag keeps render ticks
    // from rebuilding inlines; every writer of these blocks goes
    // through here, flag or not, so a stale signature can never
    // hide a flag after a plain-text state. Block.Text stays the
    // plain prefix plus name, so automation names built from it
    // carry no flag junk.
    // The cached flag signature, one small object per block
    // riding in Tag and mutated on change: comparing fields
    // allocates nothing on a render tick, where the joined
    // string key built several strings per block per tick.
    private sealed class FlagTextCache
    {
        public string Prefix = "";
        public string Code = "";
        public string Text = "";
        public string Language = "";
        public double FontSize;
        public int Palette;
    }

    private void SetFlagText(TextBlock block, string prefix,
        string code, string text)
    {
        if (block.Tag is FlagTextCache cache
            && cache.Prefix == prefix
            && string.Equals(cache.Code, code,
                StringComparison.OrdinalIgnoreCase)
            && cache.Text == text
            && cache.Language == L10n.Language
            && cache.FontSize.Equals(block.FontSize)
            // The junk-code plate paints from palette roles;
            // a system theme change must repaint it.
            && cache.Palette == _app.Palette.GetHashCode())
            return;
        if (block.Tag is not FlagTextCache next)
            block.Tag = next = new FlagTextCache();
        next.Prefix = prefix;
        next.Code = code;
        next.Text = text;
        next.Language = L10n.Language;
        next.FontSize = block.FontSize;
        next.Palette = _app.Palette.GetHashCode();
        block.Inlines.Clear();
        if (prefix.Length > 0) block.Inlines.Add(new Run(prefix));
        if (code.Length == 2)
        {
            var height = block.FontSize * 0.75;
            var flag = FlagElement(code, height * 1.5, height);
            if (flag is FrameworkElement element)
                element.Margin = new Thickness(0, 0, 6, 0);
            block.Inlines.Add(new InlineUIContainer(flag)
                { BaselineAlignment = BaselineAlignment.Center });
        }
        block.Inlines.Add(new Run(text));
    }

    private static void SetContent(Button button, object content)
    {
        if (!Equals(button.Content, content)) button.Content = content;
    }

    private static void SetToolTip(FrameworkElement element, string text)
    {
        if (!Equals(element.ToolTip, text)) element.ToolTip = text;
    }

    private static void SetName(DependencyObject element, string name)
    {
        if (AutomationProperties.GetName(element) != name)
            AutomationProperties.SetName(element, name);
    }

    private static void SetHelp(DependencyObject element, string help)
    {
        if (AutomationProperties.GetHelpText(element) != help)
            AutomationProperties.SetHelpText(element, help);
    }

    // Mnemonics ride Alt plus a Latin letter in every language:
    // the letter is the physical key position, so Persian,
    // Chinese and Russian layouts keep the same road, and no
    // visible underline ever deviates from the Android surface.
    // The window key road dispatches them per open overlay, so
    // a letter can mean Save in Settings and Saved in the
    // country sheet without ever conflicting on one surface.
    private static void SetAccess(FrameworkElement element,
        string accessKey, string help = "")
    {
        if (AutomationProperties.GetAccessKey(element) != accessKey)
            AutomationProperties.SetAccessKey(element, accessKey);
        // Help text is help plus the access key in parens.
        // Compare the standing text segment by segment: building
        // the combined string to compare against it allocated
        // one per element per render tick, dozens a second.
        var current = AutomationProperties.GetHelpText(element);
        var standing = help.Length == 0
            ? current == accessKey
            : current is not null
              && current.Length == help.Length + accessKey.Length + 3
              && current.StartsWith(help, StringComparison.Ordinal)
              && current[help.Length] == ' '
              && current[help.Length + 1] == '('
              && current.AsSpan(help.Length + 2, accessKey.Length)
                    .SequenceEqual(accessKey.AsSpan())
              && current[^1] == ')';
        if (!standing)
            AutomationProperties.SetHelpText(element,
                help.Length > 0
                    ? string.Concat(help, " (", accessKey, ")")
                    : accessKey);
    }

    private static string SelectedSuffix(bool selected) =>
        selected ? L10n.T(", selected") : "";

    private static string ExpandedSuffix(bool expanded) =>
        L10n.T(expanded ? ", expanded" : ", collapsed");

    // Transient feedback expires on its own clock, not on the
    // next traffic tick: an idle window must not keep a stale
    // Copied or Failed standing as if it were current.
    private void ArmTransientTimer()
    {
        var now = DateTime.UtcNow;
        var next = DateTime.MaxValue;
        foreach (var until in new[]
                 { _geoTransientUntil, _shareTransientUntil,
                   _settingsNoteUntil, _aboutTransientUntil,
                   _subscriptionNoteUntil,
                   _updateOpenFailedUntil, _donationCopyUntil })
            if (until > now && until < next &&
                until - now < TimeSpan.FromDays(1))
                next = until;
        if (next == DateTime.MaxValue)
        {
            _transientTimer.Stop();
            return;
        }
        _transientTimer.Interval =
            next - now + TimeSpan.FromMilliseconds(60);
        _transientTimer.Stop();
        _transientTimer.Start();
    }

    // Android emphasized-decelerate cubic Bezier (0.05, 0.7,
    // 0.1, 1.0), solved for x so WPF motion lands on the same
    // curve as the tablet, not a generic cubic ease-out.
    private sealed class EmphasizedDecelerate : IEasingFunction
    {
        public static readonly EmphasizedDecelerate Instance = new();
        public double Ease(double t)
        {
            if (t <= 0) return 0;
            if (t >= 1) return 1;
            double lo = 0, hi = 1, u = t;
            for (var i = 0; i < 24; i++)
            {
                u = (lo + hi) / 2;
                var x = Cubic(u, 0.05, 0.1);
                if (x < t) lo = u; else hi = u;
            }
            return Cubic(u, 0.7, 1.0);
        }
        private static double Cubic(double u, double a, double b)
        {
            var v = 1 - u;
            return 3 * v * v * u * a + 3 * v * u * u * b + u * u * u;
        }
    }

    private sealed class EmphasizedEasing : IEasingFunction
    {
        public static readonly EmphasizedEasing Instance = new();
        public double Ease(double t) => Emphasized(t);
    }

    // Gentle standard curve, cubic Bezier (0.4, 0, 0.2, 1):
    // connections expand, chevron and pager settle, and the
    // DNS dropdown and manual box unfolds. Android
    // DesignTokens.Motion.expandCurve, not the emphasized
    // sheet curve. Control points ride ConnectionsPagerMath
    // so the facts and the window share one arithmetic.
    private sealed class StandardEasing : IEasingFunction
    {
        public static readonly StandardEasing Instance = new();
        public double Ease(double t)
        {
            if (t <= 0) return 0;
            if (t >= 1) return 1;
            double lo = 0, hi = 1, u = t;
            for (var i = 0; i < 24; i++)
            {
                u = (lo + hi) / 2;
                var x = Cubic(u, ConnectionsPagerMath.StandardCurveX1,
                    ConnectionsPagerMath.StandardCurveX2);
                if (x < t) lo = u; else hi = u;
            }
            return Cubic(u, ConnectionsPagerMath.StandardCurveY1,
                ConnectionsPagerMath.StandardCurveY2);
        }
        private static double Cubic(double u, double a, double b)
        {
            var v = 1 - u;
            return 3 * v * v * u * a + 3 * v * u * u * b + u * u * u;
        }
    }

    private static double Emphasized(double t)
    {
        // Android emphasized cubic Bezier (0.2, 0, 0, 1).
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        double lo = 0, hi = 1, u = t;
        for (var i = 0; i < 24; i++)
        {
            u = (lo + hi) / 2;
            var v = 1 - u;
            var x = 3 * v * v * u * 0.2 + u * u * u;
            if (x < t) lo = u; else hi = u;
        }
        var w = 1 - u;
        return 3 * w * u * u + u * u * u;
    }

    // Client area, never window chrome: Android fractions and
    // sheet heights measure the surface sheets live in, and WPF
    // ActualWidth/Height include title bar and borders, which
    // clipped landscape sheet tops by roughly the title bar.
    private double ClientWidth =>
        RootGrid.ActualWidth > 0 ? RootGrid.ActualWidth : Width;
    private double ClientHeight =>
        RootGrid.ActualHeight > 0 ? RootGrid.ActualHeight : Height;

    private void OnWindowSized()
    {
        ApplyMainLayout();
        // Android mainGap by height class: 8, 12 or 16 between
        // every main section, never a fixed 12.
        var gap = ClientHeight >= 900 ? 16
            : ClientHeight < 480 ? 8 : 12;
        BodyGrid.Margin = new Thickness(0, gap, 0, 0);
        RightScroll.Margin = _oneColumn
            ? new Thickness(0, gap, 0, 0) : new Thickness(0);
        StatusCard.Margin = new Thickness(0, gap, 0, 0);
        TrafficCard.Margin = new Thickness(0, gap, 0, 0);
        CountryButton.Margin = new Thickness(0, gap, 0, 0);
        FooterRow.Margin = new Thickness(0, gap, 0, 0);
        foreach (var (panel, sheet) in new[]
                 { (CountryPanel, CountrySheet), (LogPanel, LogSheet),
                   (SpeedPanel, SpeedSheet),
                   (CleannessPanel, CleannessSheet),
                   (AddSubscriptionPanel, AddSubscriptionSheet),
                   (UpdatePanel, UpdateSheet) })
        {
            sheet.Width = Math.Min(736, ClientWidth);
            if (panel.Visibility != Visibility.Visible)
                continue;
            _sheetRestHeight[sheet] = SheetRestHeight(sheet);
            ApplySheetLift(sheet,
                Math.Clamp(_sheetLift.GetValueOrDefault(sheet),
                    -_sheetRestHeight[sheet], SheetMaxLift(sheet)));
        }
        foreach (var panel in new[] { SettingsSheet, ShareSheet, AboutSheet })
            panel.Width = Math.Min(690, ClientWidth * 0.9);
        LayoutFractionSheets();
        // A resize rewraps the open dialogue at its new width
        // and recaps it at the new settings height. A closed
        // dialogue only takes the width and cap here; its
        // content is measured fresh when it opens, never from
        // the stale text it last showed.
        FitDialogueHeight(
            measureContent:
                DialoguePanel.Visibility == Visibility.Visible);
        FitDonationHeight(
            measureContent:
                DonationPanel.Visibility == Visibility.Visible);
        // Ambient washes, Android ambientBackground exact:
        // radial radius 0.95 of the window width at centers
        // (0.5, -0.05) and (1.05, 1.05). RadiusX 0.95 is in
        // the XAML; RadiusY follows the aspect so the wash
        // stays circular, uncapped at every window size.
        if (ClientHeight > 0)
        {
            var radiusY = 0.95 * ClientWidth / ClientHeight;
            if (AmbientTop.Fill is RadialGradientBrush topWash)
                topWash.RadiusY = radiusY;
            if (AmbientBottom.Fill is RadialGradientBrush bottomWash)
                bottomWash.RadiusY = radiusY;
        }
        DrawTraffic();
        DrawGauge();
        DrawSpeedGauge();
        FitFooter();
    }

    // Android mainLayoutTwoColumn, copied: two columns only when
    // the window is wider than tall and at least 600 wide, the
    // official medium-width breakpoint. Square counts as
    // portrait, and width alone never promotes a portrait window
    // into the landscape shape. One column is the Android
    // portrait stack: content cap 600, side 16, hero above with
    // its key capped at the one-column 208, then the same right
    // column below. Named adaptation: Android scrolls the whole
    // stack, here the right column keeps its own scroll and
    // fill-viewport weights, so the connect key stays pinned
    // above the scroll and no right-column surface changes
    // shape. Returning to landscape restores the exact XAML
    // two-column values, so the tablet shape cannot drift.
    private void ApplyMainLayout()
    {
        if (ClientWidth <= 0 || ClientHeight <= 0) return;
        var oneColumn = ClientWidth <= ClientHeight ||
            ClientWidth < 600;
        if (oneColumn != _oneColumn)
        {
            _oneColumn = oneColumn;
            if (oneColumn)
            {
                ContentGrid.MaxWidth = 600;
                ContentGrid.Margin = new Thickness(16, 12, 16, 16);
                BodyGrid.ColumnDefinitions.Clear();
                BodyGrid.ColumnDefinitions.Add(
                    new ColumnDefinition());
                BodyGrid.RowDefinitions.Clear();
                BodyGrid.RowDefinitions.Add(new RowDefinition
                    { Height = GridLength.Auto });
                BodyGrid.RowDefinitions.Add(new RowDefinition());
                Grid.SetColumn(HeroSection, 0);
                Grid.SetRow(HeroSection, 0);
                Grid.SetColumn(RightScroll, 0);
                Grid.SetRow(RightScroll, 1);
            }
            else
            {
                ContentGrid.MaxWidth = 1040;
                ContentGrid.Margin = new Thickness(24, 12, 24, 16);
                BodyGrid.RowDefinitions.Clear();
                BodyGrid.ColumnDefinitions.Clear();
                BodyGrid.ColumnDefinitions.Add(new ColumnDefinition
                    { Width = new GridLength(42, GridUnitType.Star) });
                BodyGrid.ColumnDefinitions.Add(new ColumnDefinition
                    { Width = new GridLength(16) });
                BodyGrid.ColumnDefinitions.Add(new ColumnDefinition
                    { Width = new GridLength(58, GridUnitType.Star) });
                Grid.SetColumn(HeroSection, 0);
                Grid.SetRow(HeroSection, 0);
                HeroSection.Height = double.NaN;
                Grid.SetColumn(RightScroll, 2);
                Grid.SetRow(RightScroll, 0);
            }
        }
        if (_oneColumn)
            HeroSection.Height =
                Math.Clamp(ClientHeight * 0.34, 184, 208);
        ApplyMainScale();
    }

    // Android mainScale precedence verbatim, on client DIP,
    // the dp analogue under PerMonitorV2: two-column 1 first,
    // then narrow or short 0.92 (it wins over tall, so a
    // 359x1000 window is 0.92), then tall 1.05, else 1.
    // Boundaries strict below 360 and 640, inclusive at 900.
    internal static double MainScaleFor(double width, double height) =>
        width > height && width >= 600 ? 1
        : width < 360 || height < 640 ? 0.92
        : height >= 900 ? 1.05
        : 1;

    private void ApplyMainScale()
    {
        var scale = MainScaleFor(ClientWidth, ClientHeight);
        if (scale == _mainScale) return;
        _mainScale = scale;
        foreach (var (block, baseSize) in _mainText)
            block.FontSize = baseSize * scale;
        // Android wordmark line spacing is a 1.15 multiple of
        // the text size, so the line height rides the scale.
        Wordmark.LineHeight = _wordmarkLineHeight * scale;
        // The inline flag beside the exit and country text is
        // sized from FontSize when built; one render rebuilds
        // it at the new size instead of waiting for a tick.
        Render();
    }

    // Speed and cleanness sheets pad by window fraction on
    // Android (pctW 0.04 sides, pctH 0.02 bottom), and their
    // clean cards pad pctW 0.042 by pctH 0.017. pctW and pctH
    // are uncapped window fractions on Android: the sheet cap
    // is dp640 wide, but the padding inside it still rides the
    // whole window, so a wider tablet pads more and the card
    // content narrows, exactly the Android form. The only
    // clamps left are Android's own coercions: gauge height
    // pctH 0.30 within dp190 to dp320, start button pctH 0.062
    // within dp48 to dp64. Recomputed on resize only, never on
    // a render tick.
    private void LayoutFractionSheets()
    {
        if (ClientWidth <= 0 || ClientHeight <= 0) return;
        // Fraction geometry depends on window size and language
        // (tile gaps are logical margins). The dialogue render
        // calls this on every tick; without the guard it reset
        // the cleanness signature and rebuilt that sheet under
        // the reader on a traffic tick.
        var key = (int)ClientWidth + "x" + (int)ClientHeight
            + L10n.Language + _app.Palette.Dark
            + _app.Palette.Surface;
        if (key == _fractionLayoutKey) return;
        _fractionLayoutKey = key;
        var side = ClientWidth * 0.04;
        var bottom = ClientHeight * 0.02;
        foreach (var sheet in new[] { SpeedSheet, CleannessSheet })
            sheet.Padding = new Thickness(side, 0, side, bottom);
        var card = new Thickness(ClientWidth * 0.042,
            ClientHeight * 0.017, ClientWidth * 0.042,
            ClientHeight * 0.017);
        foreach (var border in new[] { SpeedExitCard, SpeedGaugeCard,
                     SpeedDownTile, SpeedUpTile, DelayTile, JitterTile })
        {
            border.Padding = card;
            // Clean card stroke, Android outlineVariant at 0.9
            // alpha dark and 0.8 light, elevation dp2 light only.
            border.BorderBrush = AlphaBrush(
                _app.Palette.OutlineVariant,
                _app.Palette.Dark ? (byte)230 : (byte)204);
            ApplyCleanElevation(border);
        }
        var blockTop = new Thickness(0, ClientHeight * 0.014, 0, 0);
        SpeedExitCard.Margin = blockTop;
        SpeedProviderRows.Margin = blockTop;
        SpeedSizeRows.Margin = blockTop;
        SpeedWarningText.Margin = blockTop;
        SpeedGaugeCard.Margin = blockTop;
        // The legend sits directly under the gauge on Android,
        // no top margin of its own.
        SpeedLegend.Margin = new Thickness(0);
        var buttonSide = ClientWidth * 0.06;
        SpeedButton.Margin = new Thickness(buttonSide,
            ClientHeight * 0.014, buttonSide, 0);
        SpeedButton.Height = Math.Clamp(
            ClientHeight * 0.062, 55.2, 73.6);
        // Tile gap: marginEnd on the first tile and marginStart
        // on the second, pctW 0.015 each, logical sides.
        var tileGap = ClientWidth * 0.015;
        SpeedTilesTop.Margin = blockTop;
        SpeedTilesBottom.Margin = blockTop;
        var gapEnd = new Thickness(0, 0, tileGap, 0);
        var gapStart = new Thickness(tileGap, 0, 0, 0);
        SpeedDownTile.Margin = gapEnd;
        SpeedUpTile.Margin = gapStart;
        DelayTile.Margin = gapEnd;
        JitterTile.Margin = gapStart;
        SpeedText.Margin = blockTop;
        SpeedNoteText.Margin = blockTop;
        // Exit card info rows: padding pctH 0.004 top and
        // bottom, label marginEnd pctW 0.03, uncapped.
        var rowPad = ClientHeight * 0.004;
        foreach (var label in new[] { SpeedExitLabel,
                     SpeedConfigLabel, SpeedRouteLabel,
                     SpeedServerLabel })
            label.Margin = new Thickness(0, rowPad, ClientWidth * 0.03, rowPad);
        foreach (var value in new[] { SpeedExitValue,
                     SpeedConfigValue, SpeedRouteValue,
                     SpeedServerValue })
            value.Margin = new Thickness(0, rowPad, 0, rowPad);
        SpeedGauge.Height = Math.Clamp(
            ClientHeight * 0.30, 218.5, 368);
        // Add-subscription blank road, pctH 0.14 uncapped.
        AddSubscriptionBox.Height = ClientHeight * 0.14;
        // Dialogue buttons pad pctW 0.08 uncapped on Android.
        var dialoguePad = ClientWidth * 0.08;
        DialogueCloseButton.Padding =
            new Thickness(dialoguePad, 0, dialoguePad, 0);
        DialogueLinkButton.Padding =
            new Thickness(dialoguePad, 0, dialoguePad, 0);
        DialogueButtons.Margin = new Thickness(0, 18.4, 0, 0);
        UpdateNotesCard.Margin = blockTop;
        UpdateButtons.Margin = blockTop;
        // Cleanness cards pad by window fraction at build time
        // and their signature carries the size, so a resize
        // rebuilds them through RenderCleanness alone.
        if (CleannessPanel.Visibility == Visibility.Visible)
            RenderCleanness(_app.State, DisplayFont());
    }

    public void Render()
    {
        _rendering = true;
        try
        {
            var flow = L10n.IsRtl
                ? FlowDirection.RightToLeft : FlowDirection.LeftToRight;
            // Window stays LeftToRight so title-bar controls keep
            // physical order; content and panels mirror instead.
            if (FlowDirection != FlowDirection.LeftToRight)
                FlowDirection = FlowDirection.LeftToRight;
            if (ContentGrid.FlowDirection != flow)
                ContentGrid.FlowDirection = flow;
            if (RightColumn.FlowDirection != flow)
                RightColumn.FlowDirection = flow;
            foreach (var panel in new Grid[]
                     { SettingsPanel, SharePanel, AboutPanel, CountryPanel,
                       LogPanel, SpeedPanel, CleannessPanel,
                       AddSubscriptionPanel, DialoguePanel,
                       DonationPanel, UpdatePanel })
                if (panel.FlowDirection != flow)
                    panel.FlowDirection = flow;
            var state = _app.State;
            var palette = _app.Palette;
            var display = DisplayFont();
            var body = BodyFont();
            if (!ReferenceEquals(FontFamily, body)) FontFamily = body;
            MirrorChrome();
            SetName(RightScroll,
                L10n.T("Connection status and live speeds"));
            SetName(TrafficGraph,
                L10n.T("Traffic graph, last 60 seconds"));
            var pureBlack = palette.Dark && palette.Surface == Colors.Black;
            AmbientTop.Opacity = pureBlack ? 18 / 255.0
                : palette.Dark ? 34 / 255.0 : 22 / 255.0;
            AmbientBottom.Opacity = pureBlack ? 10 / 255.0
                : palette.Dark ? 20 / 255.0 : 14 / 255.0;
            SetText(Kicker, L10n.Language == L10n.English
                ? EnglishKicker : L10n.T("SEAMLESS CONNECTION"));
            SetToolTip(ShareButton, L10n.T("Share proxy"));
            SetName(ShareButton, L10n.T("Share proxy"));
            SetAccess(ShareButton, "Alt+H", L10n.T("Share proxy"));
            SetToolTip(InfoButton, L10n.T("About"));
            SetName(InfoButton, L10n.T("About"));
            SetAccess(InfoButton, "Alt+A", L10n.T("About"));
            SetToolTip(SettingsButton, L10n.T("Settings"));
            SetName(SettingsButton, L10n.T("Settings"));
            SetAccess(SettingsButton, "Alt+S", L10n.T("Settings"));
            Hero.State = state.State;
            Hero.Palette = palette;
            Hero.Rtl = L10n.IsRtl;
            Hero.FontFamily = display;
            Hero.Label = L10n.T(state.State switch
            {
                ConnectionState.Connecting or ConnectionState.Connected
                    or ConnectionState.Jammed => "Disconnect",
                _ => "Connect",
            });
            Hero.StateLabel = L10n.T(state.State switch
            {
                ConnectionState.Connected => "Connected",
                ConnectionState.Connecting => "Connecting",
                ConnectionState.Jammed => "Traffic blocked",
                ConnectionState.Error => "Failed",
                _ => "Not connected",
            });
            Hero.Refresh();
            SetName(Hero, Hero.Label);
            SetAccess(Hero, "Alt+C", Hero.StateLabel);
            RenderStatus(state, palette, display);
            RenderTraffic(state, palette, display);
            SetText(CountryLabelText, L10n.T("EXIT COUNTRY"));
            CountryLabelText.FontFamily = display;
            var countryPool = state.PoolSelection == "SAVED" ||
                state.PoolSelection.StartsWith("SUB:",
                    StringComparison.Ordinal) ||
                state.PoolSelection.StartsWith("ONE:",
                    StringComparison.Ordinal);
            SetFlagText(CountryValueText, "",
                !countryPool && state.SelectedCountryCode.Length > 0
                    ? state.SelectedCountryCode : "",
                state.PoolSelection == "SAVED"
                    ? L10n.T("Saved exits")
                    : countryPool
                        ? state.PoolLabel
                        : state.SelectedCountryCode.Length > 0
                            ? L10n.CountryName(
                                state.SelectedCountryCode,
                                Countries.Of(state.SelectedCountryCode)
                                    ?.EnglishName
                                ?? state.SelectedCountryCode)
                            : L10n.T("Automatic · checked first"));
            SetText(CountryChevron, L10n.IsFa ? "‹" : "›");
            SetToolTip(CountryButton,
                L10n.T("Exit country. Tap to choose."));
            SetName(CountryButton, L10n.T("EXIT COUNTRY") + ": " +
                CountryValueText.Text);
            SetAccess(CountryButton, "Alt+E",
                L10n.T("Exit country. Tap to choose."));
            SetText(FooterText, L10n.T("Made with love ♥️ in Iran"));
            FitFooter();
            // Hidden panels do not rebuild on traffic ticks. Each
            // open handler renders its panel before showing it, and
            // a visible panel still follows live state and language.
            if (SettingsPanel.Visibility == Visibility.Visible)
                RenderSettingsTexts(display);
            if (SharePanel.Visibility == Visibility.Visible)
                RenderShare(state);
            if (AboutPanel.Visibility == Visibility.Visible)
                RenderAbout(display);
            RenderCountrySheet();
            RenderLog(state);
            if (SpeedPanel.Visibility == Visibility.Visible)
                RenderSpeed(state, display);
            if (CleannessPanel.Visibility == Visibility.Visible)
                RenderCleanness(state, display);
            if (DialoguePanel.Visibility == Visibility.Visible)
                RenderDialogueTexts();
            if (DonationPanel.Visibility == Visibility.Visible)
                RenderDonationDialogue();
            if (AddSubscriptionPanel.Visibility == Visibility.Visible)
                RenderAddSubscriptionTexts();
            if (UpdatePanel.Visibility == Visibility.Visible &&
                _updateRelease is not null)
                RenderUpdateDialogue(preserveScroll: true);
            ApplyCleanCardElevation();
            if (state.State == ConnectionState.Connected)
            {
                var exitChanged = _speedExitIp.Length > 0 &&
                    state.ExitIp.Length > 0 &&
                    _speedExitIp != state.ExitIp;
                var configChanged = _speedConfigName.Length > 0 &&
                    _speedConfigName != state.ServingConfigName;
                if (exitChanged || configChanged)
                {
                    _speedCts?.Cancel();
                    _speedResult = null;
                    _speedProgress = null;
                    _speedDownNow = 0;
                    _speedUpNow = 0;
                }
                if (state.ExitIp.Length > 0)
                    _speedExitIp = state.ExitIp;
                if (state.ServingConfigName.Length > 0)
                    _speedConfigName = state.ServingConfigName;
            }
            if (state.State != _lastState)
            {
                if (state.State == ConnectionState.Connecting)
                {
                    _connectStarted = DateTime.UtcNow;
                    _connectPercent = 0;
                    _connectTimer.Start();
                }
                else _connectTimer.Stop();
                if (state.State != ConnectionState.Connected)
                {
                    _downHistory.Clear();
                    _upHistory.Clear();
                    _speedExitIp = "";
                    _speedConfigName = "";
                }
                // Android speed sync: any phase but Connected,
                // Jammed included, cancels and resets the test.
                // A stale result or note must not sit there
                // looking current beside blocked traffic.
                if (state.State != ConnectionState.Connected &&
                    (_speedCts is not null || _speedResult is not null ||
                     _speedProgress is not null ||
                     _speedNote.Length > 0))
                {
                    _speedCts?.Cancel();
                    _speedResult = null;
                    _speedProgress = null;
                    _speedDownNow = 0;
                    _speedUpNow = 0;
                    _speedNote = "";
                    SpeedText.Text = "";
                }
                _lastState = state.State;
            }
            ArmTransientTimer();
        }
        finally { _rendering = false; }
    }

    // Persian mirroring: FlowDirection mirrors grid columns,
    // stack order, alignment and margins; Left stays start.
    // Only glyph flips are manual. Hero column physical left.
    private void MirrorChrome()
    {
        // Mirroring depends on language alone; re-placing every
        // margin on a traffic tick is pure layout churn.
        if (_mirroredLanguage == L10n.Language) return;
        _mirroredLanguage = L10n.Language;
        var start = HorizontalAlignment.Left;
        var end = HorizontalAlignment.Right;
        HeaderTitle.HorizontalAlignment = start;
        HeaderButtons.HorizontalAlignment = end;
        SettingsHeaderButtons.HorizontalAlignment = end;
        ShareHeaderButtons.HorizontalAlignment = end;
        AboutHeaderButtons.HorizontalAlignment = end;
        CountryChevron.HorizontalAlignment = end;
        ShareCopyButton.HorizontalAlignment = HorizontalAlignment.Center;
        var gapAfter = new Thickness(0, 0, 8, 0);
        ShareButton.Margin = gapAfter;
        InfoButton.Margin = gapAfter;
        // Live dot marginEnd 8, Android layoutDp: the gap sits
        // between dot and line 2 in both directions.
        StatusDot.Margin = gapAfter;
        SettingsCloseButton.Margin = new Thickness(0, 0, 9.2, 0);
        // Share-log texts marginStart dp8, logical.
        LogExportTexts.Margin = new Thickness(9.2, 0, 0, 0);
        UpdateVersionChip.Margin = new Thickness(18.4, 0, 0, 0);
        // Dialogue gap lives in the spacer column alone; a
        // second margin doubled it and pushed single buttons
        // off center.
        DialogueLinkButton.Margin = new Thickness(0);
        NextExitButton.Margin = new Thickness(12, 0, 0, 0);
        NextExitText.Margin = new Thickness(6, 0, 0, 0);
        LevelText.Margin = new Thickness(8, 0, 0, 0);
        GaugeCanvas.Margin = new Thickness(12, 0, 0, 0);
        // Footer flag after the sentence in reading order, gap on
        // the sentence side in both languages.
        FooterFlag.Margin = new Thickness(6, 0, 0, 0);
        // Split Apps row title at the start, staged count at
        // the end; the picker Back row text gap is logical and
        // its chevron flips in Persian, Android ic_back road.
        SplitAppsTitle.HorizontalAlignment = start;
        SplitAppsState.HorizontalAlignment = end;
        SplitBackText.Margin = new Thickness(9.2, 0, 0, 0);
        _settingsChevrons ??=
            FindTaggedBorders(SettingsSheet, "chevron").ToArray();
        foreach (var chevron in _settingsChevrons)
            chevron.HorizontalAlignment = end;
        // Android ic_share and ic_next are autoMirrored: in
        // Persian the glyphs flip horizontally, placement alone
        // is not the whole mirror.
        var glyphFlip = L10n.IsRtl
            ? new ScaleTransform(-1, 1) : Transform.Identity;
        ShareIcon.RenderTransform = glyphFlip;
        NextExitIcon.RenderTransform = glyphFlip;
        SplitBackIcon.RenderTransform = glyphFlip;
    }

    private static IEnumerable<Border> FindTaggedBorders(
        DependencyObject root, string tag)
    {
        foreach (var item in LogicalTreeHelper.GetChildren(root))
        {
            if (item is not DependencyObject child) continue;
            if (child is Border border && Equals(border.Tag, tag))
                yield return border;
            foreach (var nested in FindTaggedBorders(child, tag))
                yield return nested;
        }
    }

    private string _footerFitKey = "";
    private void FitFooter()
    {
        // Android footer: base ts(12) under mainScale, measured
        // against the row minus flag 21 and gap 6, shrunk only
        // as far as the fit needs, floor 7 absolute, never
        // 7 times the scale. The scale rides the fit key: a
        // 639 to 640 height crossing at fixed width changes
        // the base with identical width, and a width-only key
        // would strand the stale size.
        var key = FooterText.Text + "|" + (int)RightColumn.ActualWidth +
            "|" + FooterText.FontFamily.Source + "|" + _mainScale;
        if (key == _footerFitKey) return;
        _footerFitKey = key;
        var baseSize = 12 * _mainScale;
        FooterText.FontSize = baseSize;
        if (RightColumn.ActualWidth <= 0) return;
        var available = RightColumn.ActualWidth - 27;
        if (available <= 0) return;
        var typeface = new Typeface(FooterText.FontFamily,
            FontStyles.Normal, FontWeights.Normal, FontStretches.Normal);
        var text = new FormattedText(FooterText.Text,
            System.Globalization.CultureInfo.CurrentUICulture,
            FlowDirection, typeface, baseSize, Brushes.Black, 1.0);
        if (text.Width > available)
            FooterText.FontSize =
                Math.Max(7, baseSize * available / text.Width);
    }

    // Android pulseDot exact: alpha 0.25 to 1 over the 450ms
    // expand duration on emphasized-decelerate, fired when a
    // new heartbeat latency lands. Reduced motion parks the
    // dot at full alpha.
    private void PulseLiveDot()
    {
        StatusDot.BeginAnimation(OpacityProperty, null);
        if (ReducedMotion)
        {
            StatusDot.Opacity = 1;
            return;
        }
        StatusDot.Opacity = 0.25;
        StatusDot.BeginAnimation(OpacityProperty,
            new DoubleAnimation(0.25, 1,
                new Duration(TimeSpan.FromMilliseconds(450)))
            { EasingFunction = EmphasizedDecelerate.Instance });
    }

    private void StopPingTween()
    {
        _pingTimer.Stop();
        _pingTarget = -1;
        _pingShown = -1;
        StatusDot.BeginAnimation(OpacityProperty, null);
        StatusDot.Opacity = 1;
    }

    // The displayed latency: tweens from wherever it stands to
    // each new measurement over 400ms on the decelerate curve,
    // Android GlowFadeMs road. The 33ms timer only rewrites
    // line 2, never a whole render.
    private long ShownPing(AppState state)
    {
        var target = state.PingMs;
        if (target > 0 && target != _pingTarget)
        {
            PulseLiveDot();
            _pingTarget = target;
            _pingFrom = _pingShown > 0 ? _pingShown : target;
            _pingTweenStart = DateTime.UtcNow;
            if (_pingFrom == target || ReducedMotion)
            {
                _pingShown = target;
                _pingTimer.Stop();
            }
            else _pingTimer.Start();
        }
        StepPingValue();
        return _pingShown;
    }

    private void StepPingValue()
    {
        if (_pingTarget <= 0) return;
        var t = Math.Clamp(
            (DateTime.UtcNow - _pingTweenStart).TotalMilliseconds
            / 400, 0, 1);
        var eased = 1 - (1 - t) * (1 - t);
        _pingShown = (long)Math.Round(
            _pingFrom + (_pingTarget - _pingFrom) * eased);
        if (t >= 1)
        {
            _pingShown = _pingTarget;
            _pingTimer.Stop();
        }
    }

    private void StepPingTween()
    {
        var state = _app.State;
        if (state.State != ConnectionState.Connected)
        {
            StopPingTween();
            return;
        }
        StepPingValue();
        ExitDetailText.Text = state.ExitIp.Length > 0
            ? state.ExitIp + (_pingShown > 0
                ? " · " + L10n.Counter(_pingShown + " ms") : "")
            : _pingShown > 0
                ? L10n.Counter(_pingShown + " ms") : "";
    }

    private void RenderStatus(AppState state, Palette palette,
        FontFamily display)
    {
        var connected = state.State == ConnectionState.Connected;
        StatusPillRow.Visibility =
            state.State == ConnectionState.Disconnected
                ? Visibility.Collapsed : Visibility.Visible;
        var statusHeight = connected
            ? new GridLength(1.15, GridUnitType.Star) : GridLength.Auto;
        if (StatusCardRow.Height != statusHeight)
            StatusCardRow.Height = statusHeight;
        var trafficHeight = connected
            ? new GridLength(1.55, GridUnitType.Star) : GridLength.Auto;
        if (TrafficRow.Height != trafficHeight)
            TrafficRow.Height = trafficHeight;
        var slackHeight = connected
            ? new GridLength(0) : new GridLength(1, GridUnitType.Star);
        if (SlackRow.Height != slackHeight) SlackRow.Height = slackHeight;
        var latest = state.Steps.Count > 0 ? L10n.T(state.Steps[^1].Text) : "";
        SetText(StatusText, state.State switch
        {
            ConnectionState.Connected => state.TunDegraded
                ? L10n.T("Connected without VPN, proxy only")
                : latest.Length > 0
                ? latest : L10n.T("Connected"),
            ConnectionState.Connecting => latest.Length > 0
                ? latest : L10n.T("Connecting"),
            ConnectionState.Jammed => L10n.T("Traffic blocked"),
            ConnectionState.Error => latest.Length > 0
                ? latest : L10n.T("Failed"),
            _ => "",
        });
        SetToolTip(StatusPill,
            L10n.T("Status. Tap for this session's steps."));
        SetName(StatusPill, StatusText.Text.Length > 0
            ? StatusText.Text
            : L10n.T("Status. Tap for this session's steps."));
        SetAccess(StatusPill, "Alt+T",
            L10n.T("Status. Tap for this session's steps."));
        SetText(NextExitText, L10n.T(
            state.State == ConnectionState.Jammed ? "Retry" : "Next exit"));
        NextExitText.FontFamily = display;
        NextExitButton.IsEnabled = connected ||
            state.State == ConnectionState.Jammed;
        SetToolTip(NextExitButton,
            L10n.T("Next exit. Switch to another checked exit."));
        SetName(NextExitButton, NextExitText.Text);
        SetAccess(NextExitButton, "Alt+N",
            L10n.T("Next exit. Switch to another checked exit."));
        StatusGradientEnd.Color = Blend(palette.SurfaceContainer,
            palette.Tertiary, 0.07);
        ExitText.FontFamily = display;
        PercentText.FontFamily = display;
        SetToolTip(StatusCard,
            L10n.T("Connection status. Tap for full IP information."));
        var exitCode = state.ExitCountryCode;
        var exitName = exitCode.Length > 0
            ? L10n.CountryName(exitCode,
                  Countries.Of(exitCode)?.EnglishName ??
                  state.ExitCountryName)
            : "";
        if (!connected) StopPingTween();
        switch (state.State)
        {
            case ConnectionState.Connected:
                SetFlagText(ExitText, "",
                    exitName.Length > 0 ? exitCode : "",
                    exitName.Length > 0
                        ? exitName
                        : state.ExitIp.Length > 0
                            ? L10n.T("Connected · country unknown")
                            : latest.Length > 0
                                ? latest : L10n.T("Connected"));
                ExitText.Foreground = Role("OnSurface");
                // Android line 2: the dot stands while connected
                // with an exit, or while a latency stands during
                // a switch proof; it pulses on each new ping.
                var shownPing = ShownPing(state);
                StatusDot.Visibility = state.ExitIp.Length > 0 ||
                    state.PingMs > 0
                    ? Visibility.Visible : Visibility.Collapsed;
                ExitDetailText.Text = state.ExitIp.Length > 0
                    ? state.ExitIp + (shownPing > 0
                        ? " · " + L10n.Counter(shownPing + " ms") : "")
                    : shownPing > 0
                        ? L10n.Counter(shownPing + " ms") : "";
                PercentText.Text = state.CleanPercent >= 0
                    ? L10n.Counter(state.CleanPercent + "%") : "";
                PercentText.Foreground = state.CleanPercent >= 0
                    ? Role("OnSurface") : Role("OnSurfaceVariant");
                LevelText.Text = state.CleanPercent >= 0
                    ? L10n.T(state.CleanLevel switch
                        {
                            "LOW" => "Low risk",
                            "MEDIUM" => "Medium risk",
                            "HIGH" => "High risk",
                            "VERY_HIGH" => "Very high risk",
                            _ => "",
                        })
                    : L10n.T("Not scored yet");
                GaugeRow.Opacity = 1;
                break;
            case ConnectionState.Connecting:
                var connectingPool = state.PoolSelection == "SAVED" ||
                    state.PoolSelection.StartsWith("SUB:",
                        StringComparison.Ordinal) ||
                    state.PoolSelection.StartsWith("ONE:",
                        StringComparison.Ordinal);
                SetFlagText(ExitText, "",
                    !connectingPool &&
                    state.SelectedCountryCode.Length > 0
                        ? state.SelectedCountryCode : "",
                    state.PoolSelection == "SAVED"
                        ? L10n.T("Saved exits")
                        : connectingPool
                            ? state.PoolLabel
                            : state.SelectedCountryCode.Length > 0
                                ? L10n.CountryName(
                                    state.SelectedCountryCode,
                                    Countries.Of(
                                        state.SelectedCountryCode)
                                        ?.EnglishName ??
                                    state.SelectedCountryCode)
                                : L10n.T("Automatic"));
                ExitText.Foreground = Role("OnSurface");
                StatusDot.Visibility = Visibility.Collapsed;
                ExitDetailText.Text = "";
                PercentText.Text =
                    L10n.Counter(((int)_connectPercent) + "%");
                PercentText.Foreground = Role("Primary");
                LevelText.Text = "";
                GaugeRow.Opacity = 1;
                break;
            case ConnectionState.Jammed:
                SetFlagText(ExitText, "", "",
                    L10n.T("Traffic blocked"));
                ExitText.Foreground = Role("Error");
                StatusDot.Visibility = Visibility.Collapsed;
                ExitDetailText.Text = latest;
                // Blocking hold is failed, Android dimGauge: no
                // held percent or level beside blocked traffic.
                PercentText.Text = "";
                LevelText.Text = "";
                GaugeRow.Opacity = 0.45;
                break;
            case ConnectionState.Error:
                SetFlagText(ExitText, "", "",
                    latest.Length > 0 ? latest : L10n.T("Failed"));
                ExitText.Foreground = Role("Error");
                StatusDot.Visibility = Visibility.Collapsed;
                ExitDetailText.Text = "";
                PercentText.Text = "";
                LevelText.Text = "";
                GaugeRow.Opacity = 0.45;
                break;
            default:
                SetFlagText(ExitText, "", "",
                    L10n.T("Not connected"));
                ExitText.Foreground = Role("OnSurfaceVariant");
                StatusDot.Visibility = Visibility.Collapsed;
                ExitDetailText.Text = "";
                PercentText.Text = "";
                LevelText.Text = "";
                GaugeRow.Opacity = 0.45;
                break;
        }
        var showStarPin = state.State == ConnectionState.Connected &&
            state.ExitIp.Length > 0;
        StarButton.Visibility = showStarPin
            ? Visibility.Visible : Visibility.Collapsed;
        PinButton.Visibility = showStarPin
            ? Visibility.Visible : Visibility.Collapsed;
        StarButton.Opacity = state.ServingStarred ? 1 : 0.45;
        PinButton.Opacity = state.ServingPinned ? 1 : 0.45;
        StarPath.Fill = state.ServingStarred
            ? Role("Primary") : Role("OnSurfaceVariant");
        PinPath.Fill = state.ServingPinned
            ? Role("Primary") : Role("OnSurfaceVariant");
        SetToolTip(StarButton, L10n.T(state.ServingStarred
            ? "Saved exit. Tap to unsave." : "Save this exit"));
        SetToolTip(PinButton, L10n.T(state.ServingPinned
            ? "Pinned exit. Tap to unpin." : "Pin this exit"));
        SetName(StarButton, StarButton.ToolTip.ToString() ?? "");
        SetName(PinButton, PinButton.ToolTip.ToString() ?? "");
        SetAccess(StarButton, "Alt+V",
            StarButton.ToolTip.ToString() ?? "");
        SetAccess(PinButton, "Alt+P",
            PinButton.ToolTip.ToString() ?? "");
        // The card name carries the whole three lines, so an
        // ellipsized country or IP is never the only reading.
        SetName(StatusCard, string.Join(", ", new[]
            { ExitText.Text, ExitDetailText.Text,
              PercentText.Text, LevelText.Text }
            .Where(part => part.Length > 0)));
        SetAccess(StatusCard, "Alt+I",
            L10n.T("Connection status. Tap for full IP information."));
        DrawGauge();
    }

    private void OnStar(object sender, RoutedEventArgs e)
    {
        e.Handled = true;
        _app.Intents.ToggleStar();
    }

    private void OnPin(object sender, RoutedEventArgs e)
    {
        e.Handled = true;
        _app.Intents.TogglePin();
    }

    // Android connect-stage bands: ENTRY 0-29, LIST 30-44,
    // TESTING 45-84, PROVING 85-99. The gauge tweens to the
    // floor, creeps to the ceiling, never runs backward.
    private (double Floor, double Ceiling) ConnectBand()
    {
        if (_app.State.Steps.Count == 0) return (0, 29);
        return _app.State.Steps[^1].Kind switch
        {
            StepKind.Proof or StepKind.Chain => (85, 99),
            StepKind.Test or StepKind.Pool => (45, 84),
            StepKind.List => (30, 44),
            _ => (0, 29),
        };
    }

    private void CreepConnectGauge()
    {
        if (_app.State.State != ConnectionState.Connecting)
        {
            _connectTimer.Stop();
            return;
        }
        var (floor, ceiling) = ConnectBand();
        var elapsed = (DateTime.UtcNow - _connectStarted).TotalSeconds;
        var creep = floor + (ceiling - floor) *
            (1 - Math.Exp(-elapsed / 18.0));
        _connectPercent = Math.Max(_connectPercent,
            Math.Min(ceiling, Math.Max(floor, creep)));
        PercentText.Text = L10n.Counter(((int)_connectPercent) + "%");
        DrawGauge();
    }

    // Android GradientBar: red at the reading start, green at the
    // reading end. RTL flips the gradient itself, not just the
    // fill side, so a clean Persian exit ends green at the left.
    private static readonly Dictionary<(byte, bool), LinearGradientBrush>
        CleanGradients = new();
    private readonly Dictionary<Canvas,
        (System.Windows.Shapes.Rectangle Track,
         System.Windows.Shapes.Rectangle Fill,
         System.Windows.Shapes.Ellipse Marker,
         RectangleGeometry Clip)> _barShapes = new();

    private static LinearGradientBrush CleanGradient(byte alpha)
    {
        var key = (alpha, L10n.IsRtl);
        if (CleanGradients.TryGetValue(key, out var cached))
            return cached;
        var brush = new LinearGradientBrush(
            new GradientStopCollection
            {
                new(Color.FromArgb(alpha, 0xF4, 0x43, 0x36), 0),
                new(Color.FromArgb(alpha, 0xC5, 0x7F, 0x0A), 0.5),
                new(Color.FromArgb(alpha, 0x4C, 0xAF, 0x50), 1),
            }, new Point(L10n.IsRtl ? 1 : 0, 0),
            new Point(L10n.IsRtl ? 0 : 1, 0));
        brush.Freeze();
        CleanGradients[key] = brush;
        return brush;
    }

    private readonly Dictionary<Canvas, long> _barKeys = new();

    private void DrawBar(Canvas canvas, double fraction, bool clean)
    {
        var w = canvas.ActualWidth;
        var h = canvas.ActualHeight > 0 ? canvas.ActualHeight : 18.4;
        if (w <= 4) return;
        // Same reading, same size, same palette: the shapes
        // already say it. Traffic ticks must not repaint a
        // settled gauge.
        var key = HashCode.Combine(
            Math.Round(Math.Clamp(fraction, 0, 1), 4), clean,
            (int)w, (int)h, _app.Palette.GetHashCode(), L10n.IsRtl);
        if (_barKeys.TryGetValue(canvas, out var shown) &&
            shown == key && canvas.Children.Count > 0)
            return;
        _barKeys[canvas] = key;
        if (!_barShapes.TryGetValue(canvas, out var shapes))
        {
            var clip = new RectangleGeometry();
            var track = new System.Windows.Shapes.Rectangle();
            var fill = new System.Windows.Shapes.Rectangle { Clip = clip };
            var marker = new System.Windows.Shapes.Ellipse
            {
                Width = 18.4, Height = 18.4, StrokeThickness = 2.3,
            };
            canvas.Children.Add(track);
            canvas.Children.Add(fill);
            canvas.Children.Add(marker);
            shapes = (track, fill, marker, clip);
            _barShapes[canvas] = shapes;
        }
        var barH = 11.5;
        var y = (h - barH) / 2;
        foreach (var rect in new[] { shapes.Track, shapes.Fill })
        {
            rect.Width = w;
            rect.Height = barH;
            rect.RadiusX = barH / 2;
            rect.RadiusY = barH / 2;
            Canvas.SetLeft(rect, 0);
            Canvas.SetTop(rect, y);
        }
        shapes.Track.Fill = clean ? CleanGradient(56)
            : Role("SurfaceContainerHigh");
        var f = Math.Clamp(fraction, 0, 1);
        shapes.Fill.Visibility = f > 0
            ? Visibility.Visible : Visibility.Collapsed;
        shapes.Fill.Fill = clean ? CleanGradient(255) : Role("Primary");
        var fillW = w * f;
        shapes.Clip.Rect = new Rect(
            L10n.IsRtl ? w - fillW : 0, 0, fillW, barH);
        var markerX = L10n.IsRtl ? w * (1 - f) : w * f;
        // Android marker: score color fill, surface stroke.
        shapes.Marker.Fill = clean
            ? AlphaBrush(CleanColor(f), 255) : Role("Primary");
        shapes.Marker.Stroke = Role("SurfaceContainer");
        // Android connecting bar: fill and marker carry a 6dp
        // primary-colored elevation glow. Cleanness mode resets
        // both to zero, so stale effects are cleared by name.
        if (clean)
        {
            shapes.Fill.Effect = null;
            shapes.Marker.Effect = null;
        }
        else
        {
            shapes.Fill.Effect ??= new DropShadowEffect
            {
                Color = _app.Palette.Primary, Direction = 270,
                ShadowDepth = 2.3, BlurRadius = 13.8, Opacity = 0.55,
                RenderingBias = RenderingBias.Performance,
            };
            if (shapes.Fill.Effect is DropShadowEffect fillGlow)
                fillGlow.Color = _app.Palette.Primary;
            shapes.Marker.Effect = shapes.Fill.Effect;
        }
        Canvas.SetLeft(shapes.Marker,
            Math.Clamp(markerX - 9.2, 0, Math.Max(0, w - 18.4)));
        Canvas.SetTop(shapes.Marker, (h - 18.4) / 2);
    }

    private static Color CleanColor(double f)
    {
        var red = Color.FromRgb(0xF4, 0x43, 0x36);
        var amber = Color.FromRgb(0xC5, 0x7F, 0x0A);
        var green = Color.FromRgb(0x4C, 0xAF, 0x50);
        return f < 0.5
            ? Blend(red, amber, f * 2)
            : Blend(amber, green, (f - 0.5) * 2);
    }

    private void DrawGauge()
    {
        var state = _app.State;
        if (state.State == ConnectionState.Connecting)
            DrawBar(GaugeCanvas, _connectPercent / 100.0, clean: false);
        else if (state.State == ConnectionState.Connected &&
                 state.CleanPercent >= 0)
            DrawBar(GaugeCanvas, state.CleanPercent / 100.0, clean: true);
        else DrawBar(GaugeCanvas, 0, clean: true);
    }

    private static readonly RotateTransform Rotate90 = new(90);
    private static readonly RotateTransform Rotate270 = new(270);

    private DropShadowEffect? _trafficWordPrimaryGlow;
    private DropShadowEffect? _trafficWordSecondaryGlow;
    private DropShadowEffect? _trafficLinePrimaryGlow;
    private DropShadowEffect? _trafficLineSecondaryGlow;
    private DropShadowEffect? _graphPrimaryGlow;
    private DropShadowEffect? _graphSecondaryGlow;
    private DropShadowEffect? _peakGlow;

    private void ApplyTrafficGlow(Palette palette)
    {
        // Android traffic glow, exact per element: the SPEED
        // and TOTAL words carry a dp5 shadow at alpha 140 dark
        // and 65 light; each sign and its value carry dp6 at
        // alpha 150 dark and 70 light, download in primary and
        // upload in secondary. Four cached effects, recolored
        // on theme change, never allocated on a traffic tick.
        static DropShadowEffect Glow(double blur) => new()
        {
            Direction = 270, ShadowDepth = 0, BlurRadius = blur,
            RenderingBias = RenderingBias.Performance,
        };
        _trafficWordPrimaryGlow ??= Glow(5.75);
        _trafficWordSecondaryGlow ??= Glow(5.75);
        _trafficLinePrimaryGlow ??= Glow(6.9);
        _trafficLineSecondaryGlow ??= Glow(6.9);
        _trafficWordPrimaryGlow.Color = palette.Primary;
        _trafficWordSecondaryGlow.Color = palette.Secondary;
        _trafficLinePrimaryGlow.Color = palette.Primary;
        _trafficLineSecondaryGlow.Color = palette.Secondary;
        _trafficWordPrimaryGlow.Opacity =
            _trafficWordSecondaryGlow.Opacity =
                (palette.Dark ? 140 : 65) / 255.0;
        _trafficLinePrimaryGlow.Opacity =
            _trafficLineSecondaryGlow.Opacity =
                (palette.Dark ? 150 : 70) / 255.0;
        TrafficTitle.Effect = _trafficWordPrimaryGlow;
        TotalTitle.Effect = _trafficWordSecondaryGlow;
        SpeedDownSign.Effect = _trafficLinePrimaryGlow;
        SpeedDownText.Effect = _trafficLinePrimaryGlow;
        SpeedUpSign.Effect = _trafficLineSecondaryGlow;
        SpeedUpText.Effect = _trafficLineSecondaryGlow;
        TotalDownSign.Effect = _trafficLinePrimaryGlow;
        TotalDownText.Effect = _trafficLinePrimaryGlow;
        TotalUpSign.Effect = _trafficLineSecondaryGlow;
        TotalUpText.Effect = _trafficLineSecondaryGlow;
    }

    private void RenderTraffic(AppState state, Palette palette,
        FontFamily display)
    {
        TrafficCard.Visibility = state.State == ConnectionState.Connected
            ? Visibility.Visible : Visibility.Collapsed;
        SetToolTip(TrafficCard, L10n.T("Traffic. Tap for speed test."));
        SetName(TrafficCard, L10n.T("Traffic. Tap for speed test."));
        SetAccess(TrafficCard, "Alt+F",
            L10n.T("Traffic. Tap for speed test."));
        ApplyTrafficGlow(palette);
        // Android word letterSpacing 0.22em, English only;
        // the thin space is 0.2em, the closest glyph road WPF
        // has. The name stays the unspaced word.
        SetText(TrafficTitle, TrafficWord(L10n.T("SPEED")));
        SetText(TotalTitle, TrafficWord(L10n.T("TOTAL")));
        SetName(TrafficTitle, L10n.T("SPEED"));
        SetName(TotalTitle, L10n.T("TOTAL"));
        foreach (var title in new[] { TrafficTitle, TotalTitle })
        {
            title.FontFamily = display;
            title.LayoutTransform = L10n.IsFa
                ? Rotate90 : Rotate270;
        }
        var fillAlpha = palette.Dark ? (byte)36 : (byte)24;
        var strokeAlpha = palette.Dark ? (byte)90 : (byte)55;
        SpeedRect.Background = AlphaBrush(palette.Primary, fillAlpha);
        SpeedRect.BorderBrush = AlphaBrush(palette.Primary, strokeAlpha);
        TotalRect.Background = AlphaBrush(palette.Secondary, fillAlpha);
        TotalRect.BorderBrush = AlphaBrush(palette.Secondary, strokeAlpha);
        foreach (var text in new[]
                 { SpeedDownText, SpeedUpText, TotalDownText, TotalUpText })
            text.FontFamily = display;
        SetText(SpeedDownText, L10n.Counter(FormatRate(state.DownloadBps / 8.0)));
        SetText(SpeedUpText, L10n.Counter(FormatRate(state.UploadBps / 8.0)));
        SetText(TotalDownText, L10n.Counter(FormatBytes(state.SessionDownBytes)));
        SetText(TotalUpText, L10n.Counter(FormatBytes(state.SessionUpBytes)));
        if (state.State == ConnectionState.Connected &&
            DateTime.UtcNow - _lastSample >= TimeSpan.FromMilliseconds(900))
        {
            _lastSample = DateTime.UtcNow;
            _downHistory.Add(state.DownloadBps);
            _upHistory.Add(state.UploadBps);
            if (_downHistory.Count > 60) _downHistory.RemoveAt(0);
            if (_upHistory.Count > 60) _upHistory.RemoveAt(0);
            DrawTraffic();
        }
    }

    // Android TrafficFormat ported exactly: binary units,
    // bytes per second, integer KB/s at 10 and above, a value
    // rounding to 1024 of its unit climbs to the next. The
    // traffic card and graph peak read bytes, never bits, so
    // the same traffic reads the same number as the tablet.
    internal static string FormatRate(double bytesPerSecond)
    {
        var value = (long)Math.Max(0, bytesPerSecond);
        return value switch
        {
            <= 0 => "0 B/s",
            < 1_024 => $"{value} B/s",
            < 1_048_576 => value / 1024.0 < 10
                ? $"{value / 1024.0:0.0} KB/s"
                : $"{value / 1024} KB/s",
            < 1_073_741_824 => value / 1_048_576.0 >= 1023.95
                ? "1.00 GB/s"
                : $"{value / 1_048_576.0:0.0} MB/s",
            < 1_099_511_627_776 => value / 1_073_741_824.0 >= 1023.995
                ? "1.00 TB/s"
                : $"{value / 1_073_741_824.0:0.00} GB/s",
            _ => $"{value / 1_099_511_627_776.0:0.00} TB/s",
        };
    }

    internal static string FormatBytes(long bytes) => bytes switch
    {
        <= 0 => "0 B",
        < 1_024 => $"{bytes} B",
        < 1_048_576 => bytes / 1024.0 >= 1023.95
            ? "1.0 MB" : $"{bytes / 1024.0:0.0} KB",
        < 1_073_741_824 => bytes / 1_048_576.0 >= 1023.95
            ? "1.00 GB" : $"{bytes / 1_048_576.0:0.0} MB",
        < 1_099_511_627_776 => bytes / 1_073_741_824.0 >= 1023.995
            ? "1.00 TB" : $"{bytes / 1_073_741_824.0:0.00} GB",
        _ => $"{bytes / 1_099_511_627_776.0:0.00} TB",
    };

    // Speed test tiles, Android form: Mbps one decimal, Gbps
    // two, never Kbps below 1 Mbps.
    internal static string FormatSpeedTile(double bps) =>
        bps >= 1e9 ? $"{bps / 1e9:0.00} Gbps"
        : $"{Math.Max(0, bps) / 1e6:0.0} Mbps";

    // Traffic graph elements, built once and reused every
    // sample: the draw used to clear the canvas and rebuild
    // three grid lines, two areas, two curves, halo, core and
    // peak label (plus an unfrozen gradient per curve) every
    // second beside live traffic. Only the frozen geometry is
    // new per draw, because the points moved; element shape,
    // brushes and buffers stand. Z-order is the add order in
    // EnsureTrafficElements, the old rebuild order exact.
    private readonly System.Windows.Shapes.Line[] _trafficGridLines =
    {
        new() { StrokeThickness = 1 },
        new() { StrokeThickness = 1 },
        new() { StrokeThickness = 1 },
    };
    private static readonly (double Fraction, byte Alpha)[]
        TrafficGridShape = { (0.0, 110), (0.45, 45), (0.85, 45) };
    private readonly System.Windows.Shapes.Path _trafficUpArea = new();
    private readonly System.Windows.Shapes.Path _trafficDownArea = new();
    private readonly System.Windows.Shapes.Path _trafficUpCurve = new()
    {
        StrokeThickness = 2.3,
        StrokeLineJoin = PenLineJoin.Round,
        StrokeStartLineCap = PenLineCap.Round,
        StrokeEndLineCap = PenLineCap.Round,
    };
    private readonly System.Windows.Shapes.Path _trafficDownCurve = new()
    {
        StrokeThickness = 2.3,
        StrokeLineJoin = PenLineJoin.Round,
        StrokeStartLineCap = PenLineCap.Round,
        StrokeEndLineCap = PenLineCap.Round,
    };
    private readonly System.Windows.Shapes.Ellipse _trafficHalo = new()
        { Width = 16.1, Height = 16.1 };
    private readonly System.Windows.Shapes.Ellipse _trafficCore = new()
        { Width = 6.9, Height = 6.9 };
    private readonly TextBlock _trafficPeakLabel = new();
    private bool _trafficElementsAdded;
    // Smoothing, point and bezier buffers, reused by both
    // curves in turn; each curve's geometry is frozen before
    // the next curve overwrites them.
    private double[] _trafficSmoothed = new double[60];
    private readonly List<Point> _trafficPoints = new(60);
    private readonly List<(Point, Point, Point)> _trafficBeziers =
        new(59);

    // Frozen area gradients by top-stop color, the AlphaBrush
    // discipline: a gradient rebuilt per sample also stayed
    // unfrozen, so WPF could not share it across frames.
    private static readonly Dictionary<Color, LinearGradientBrush>
        TrafficGradients = new();

    private static LinearGradientBrush TrafficGradient(
        Color color, byte fillAlpha)
    {
        var top = Color.FromArgb(fillAlpha, color.R, color.G, color.B);
        if (TrafficGradients.TryGetValue(top, out var cached))
            return cached;
        if (TrafficGradients.Count > 256) TrafficGradients.Clear();
        var brush = new LinearGradientBrush(
            new GradientStopCollection
            {
                new(top, 0),
                new(Color.FromArgb(0, color.R, color.G, color.B), 1),
            }, new Point(0, 0), new Point(0, 1));
        brush.Freeze();
        TrafficGradients[top] = brush;
        return brush;
    }

    private void EnsureTrafficElements()
    {
        if (_trafficElementsAdded) return;
        _trafficElementsAdded = true;
        foreach (var line in _trafficGridLines)
            TrafficGraph.Children.Add(line);
        TrafficGraph.Children.Add(_trafficUpArea);
        TrafficGraph.Children.Add(_trafficUpCurve);
        TrafficGraph.Children.Add(_trafficDownArea);
        TrafficGraph.Children.Add(_trafficDownCurve);
        TrafficGraph.Children.Add(_trafficHalo);
        TrafficGraph.Children.Add(_trafficCore);
        TrafficGraph.Children.Add(_trafficPeakLabel);
    }

    private long _trafficKey;

    public void DrawTraffic()
    {
        var w = TrafficGraph.ActualWidth;
        var h = TrafficGraph.ActualHeight;
        if (w <= 10 || h <= 10) return;
        var downPeak = 0.0;
        foreach (var value in _downHistory)
            if (value > downPeak) downPeak = value;
        var upPeak = 0.0;
        foreach (var value in _upHistory)
            if (value > upPeak) upPeak = value;
        var hash = new HashCode();
        hash.Add((int)w); hash.Add((int)h);
        hash.Add(_app.Palette.GetHashCode());
        hash.Add(L10n.Language);
        hash.Add(_downHistory.Count);
        hash.Add(_downHistory.Count > 0 ? _downHistory[^1] : 0);
        hash.Add(_upHistory.Count);
        hash.Add(_upHistory.Count > 0 ? _upHistory[^1] : 0);
        hash.Add(_downHistory.Count > 1 ? _downHistory[0] : 0);
        hash.Add(_upHistory.Count > 1 ? _upHistory[0] : 0);
        hash.Add(downPeak);
        hash.Add(upPeak);
        var key = hash.ToHashCode();
        if (key == _trafficKey && _trafficElementsAdded)
            return;
        _trafficKey = key;
        EnsureTrafficElements();
        var palette = _app.Palette;
        for (var i = 0; i < _trafficGridLines.Length; i++)
        {
            var (fraction, alpha) = TrafficGridShape[i];
            var line = _trafficGridLines[i];
            var y = h * (1 - fraction) - 1;
            line.X1 = 0; line.X2 = w; line.Y1 = y; line.Y2 = y;
            line.Stroke = AlphaBrush(palette.OutlineVariant, alpha);
        }
        var peak = Math.Max(1, Math.Max(downPeak, upPeak));
        void Curve(IReadOnlyList<double> raw, Color color, bool head,
            System.Windows.Shapes.Path area,
            System.Windows.Shapes.Path curve)
        {
            if (raw.Count == 0)
            {
                area.Visibility = Visibility.Collapsed;
                curve.Visibility = Visibility.Collapsed;
                if (head)
                {
                    _trafficHalo.Visibility = Visibility.Collapsed;
                    _trafficCore.Visibility = Visibility.Collapsed;
                }
                return;
            }
            area.Visibility = Visibility.Visible;
            curve.Visibility = Visibility.Visible;
            if (_trafficSmoothed.Length < raw.Count)
                _trafficSmoothed = new double[raw.Count];
            var values = _trafficSmoothed;
            for (var i = 0; i < raw.Count; i++)
            {
                var prev = raw[Math.Max(0, i - 1)];
                var next = raw[Math.Min(raw.Count - 1, i + 1)];
                values[i] = (prev + 2 * raw[i] + next) / 4.0;
            }
            var points = _trafficPoints;
            points.Clear();
            if (raw.Count == 1)
            {
                // Android first sample: one flat line across the
                // whole plot, never an empty first second.
                var flatY = Math.Clamp(
                    h - h * 0.08 - h * 0.84 *
                    Math.Clamp(values[0] / peak, 0, 1), 0, h);
                points.Add(new Point(0, flatY));
                points.Add(new Point(w, flatY));
            }
            for (var i = 0; raw.Count > 1 && i < raw.Count; i++)
            {
                var x = w * i / 59.0 + w * (60 - raw.Count) / 59.0;
                var y = Math.Clamp(
                    h - h * 0.08 - h * 0.84 *
                    Math.Clamp(values[i] / peak, 0, 1), 0, h);
                points.Add(new Point(Math.Min(x, w), y));
            }
            // Android 1-2-1 smoothing plus Catmull-Rom cubic.
            var geometry = new StreamGeometry();
            var beziers = _trafficBeziers;
            beziers.Clear();
            using (var context = geometry.Open())
            {
                context.BeginFigure(points[0], false, false);
                for (var i = 0; i < points.Count - 1; i++)
                {
                    var p0 = points[Math.Max(0, i - 1)];
                    var p1 = points[i];
                    var p2 = points[i + 1];
                    var p3 = points[Math.Min(points.Count - 1, i + 2)];
                    var segment = (
                        new Point(p1.X + (p2.X - p0.X) / 6,
                            p1.Y + (p2.Y - p0.Y) / 6),
                        new Point(p2.X - (p3.X - p1.X) / 6,
                            p2.Y - (p3.Y - p1.Y) / 6),
                        p2);
                    beziers.Add(segment);
                    context.BezierTo(
                        segment.Item1, segment.Item2,
                        segment.Item3, true, false);
                }
            }
            geometry.Freeze();
            var fillAlpha = head
                ? palette.Dark ? (byte)110 : (byte)70
                : palette.Dark ? (byte)70 : (byte)45;
            var areaGeometry = new StreamGeometry();
            using (var context = areaGeometry.Open())
            {
                context.BeginFigure(
                    new Point(0, h), true, true);
                context.LineTo(points[0], true, false);
                foreach (var bezier in beziers)
                    context.BezierTo(bezier.Item1, bezier.Item2,
                        bezier.Item3, true, false);
                context.LineTo(new Point(points[^1].X, h), true, false);
            }
            areaGeometry.Freeze();
            area.Data = areaGeometry;
            area.Fill = TrafficGradient(color, fillAlpha);
            curve.Data = geometry;
            curve.Stroke = AlphaBrush(color, 255);
            // Android graph stroke glow, cached per role.
            if (head)
            {
                _graphPrimaryGlow ??= new DropShadowEffect
                {
                    Direction = 270, ShadowDepth = 0,
                    BlurRadius = 5.75, Opacity = 0.5,
                RenderingBias = RenderingBias.Performance,
                };
                if (_graphPrimaryGlow.Color != color)
                    _graphPrimaryGlow.Color = color;
                curve.Effect = _graphPrimaryGlow;
            }
            else
            {
                _graphSecondaryGlow ??= new DropShadowEffect
                {
                    Direction = 270, ShadowDepth = 0,
                    BlurRadius = 5.75, Opacity = 0.5,
                RenderingBias = RenderingBias.Performance,
                };
                if (_graphSecondaryGlow.Color != color)
                    _graphSecondaryGlow.Color = color;
                curve.Effect = _graphSecondaryGlow;
            }
            if (!head) return;
            var headPoint = new Point(w - 3.45, points[^1].Y);
            _trafficHalo.Visibility = Visibility.Visible;
            _trafficHalo.Fill = AlphaBrush(color,
                palette.Dark ? (byte)70 : (byte)45);
            Canvas.SetLeft(_trafficHalo, headPoint.X - 8.05);
            Canvas.SetTop(_trafficHalo, headPoint.Y - 8.05);
            _trafficCore.Visibility = Visibility.Visible;
            _trafficCore.Fill = AlphaBrush(color, 255);
            Canvas.SetLeft(_trafficCore, headPoint.X - 3.45);
            Canvas.SetTop(_trafficCore, headPoint.Y - 3.45);
        }
        Curve(_upHistory, palette.Secondary, head: false,
            _trafficUpArea, _trafficUpCurve);
        Curve(_downHistory, palette.Primary, head: true,
            _trafficDownArea, _trafficDownCurve);
        if (_downHistory.Count > 0 || _upHistory.Count > 0)
        {
            var label = _trafficPeakLabel;
            label.Visibility = Visibility.Visible;
            SetText(label, L10n.Counter(FormatRate(peak / 8.0)));
            label.FontSize = Math.Max(10, h * 0.14);
            label.FontFamily = DisplayFont();
            label.Foreground = Role("Tertiary");
            _peakGlow ??= new DropShadowEffect
            {
                Direction = 270, ShadowDepth = 0, BlurRadius = 6.9,
                Opacity = 0.5,
                RenderingBias = RenderingBias.Performance,
            };
            if (_peakGlow.Color != palette.Tertiary)
                _peakGlow.Color = palette.Tertiary;
            label.Effect = _peakGlow;
            label.Measure(new Size(w, h));
            Canvas.SetLeft(label, L10n.IsRtl
                ? Math.Max(0, w * 0.985 - label.DesiredSize.Width)
                : w * 0.015);
            Canvas.SetTop(label, Math.Max(0, h * 0.13 - label.DesiredSize.Height));
        }
        else
        {
            _trafficPeakLabel.Visibility = Visibility.Collapsed;
        }
    }

    // ---- settings, staged Android shape ----
    private readonly Dictionary<Button, string> _radioNameSuffix =
        new();

    // Mark colors, Android exact per group: language, theme
    // and geo marks are primary selected and variant
    // unselected; accent marks carry their own row primary in
    // both states; mode marks are primary in both states. The
    // mark has no margin of its own, only the language mark
    // sits in a dp24 wide centered box.
    private Button RadioRow(string label, bool selected,
        Action pick, UIElement? leading = null,
        Color? markColor = null, string tag = "",
        string nameSuffixKey = "", bool markAlwaysColor = false,
        double markWidth = 0)
    {
        // Android row: minimumHeight 48dp includes the 12dp
        // top and bottom padding, so the total is 55.2 here
        // and the content box is the 24dp label line, 27.6.
        // The accent swatch is 28dp, so its row alone grows
        // to 52dp, 59.8. A 55.2 content box under the same
        // padding made every row 82.8.
        var grid = new Grid { MinHeight = 27.6 };
        grid.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        grid.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        if (leading is not null)
        {
            if (leading is FrameworkElement element)
                element.Margin = new Thickness(0, 0, 9.2, 0);
            grid.Children.Add(leading);
        }
        var text = new TextBlock
        {
            Text = label, FontSize = 16, Tag = "label",
            VerticalAlignment = VerticalAlignment.Center,
            TextTrimming = TextTrimming.CharacterEllipsis,
        };
        Grid.SetColumn(text, 1);
        grid.Children.Add(text);
        var mark = new TextBlock
        {
            Text = selected ? "●" : "○", FontSize = 14,
            Tag = "mark",
            Width = markWidth > 0 ? markWidth : double.NaN,
            TextAlignment = TextAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
            Foreground = selected || markAlwaysColor
                ? markColor is { } color
                    ? AlphaBrush(color, 255) : Role("Primary")
                : Role("OnSurfaceVariant"),
        };
        Grid.SetColumn(mark, 2);
        grid.Children.Add(mark);
        var button = new Button
        {
            Content = grid,
            Tag = tag,
            Style = (Style)FindResource("RowButton"),
            Padding = new Thickness(9.2, 13.8, 9.2, 13.8),
            MinHeight = 55.2,
        };
        _radioNameSuffix[button] = nameSuffixKey;
        SetName(button, label +
            (nameSuffixKey.Length > 0 ? L10n.T(nameSuffixKey) : "") +
            SelectedSuffix(selected));
        if (leading is FrameworkElement decor)
            MarkDecor(decor);
        button.Click += (_, _) => pick();
        return button;
    }

    private void RefreshRadioMarks(StackPanel panel, string group,
        string selectedValue, Func<string, Color?>? markColor = null,
        bool markAlwaysColor = false)
    {
        foreach (var button in panel.Children.OfType<Button>())
        {
            if (button.Tag is not string tag ||
                !tag.StartsWith(group + ":", StringComparison.Ordinal))
                continue;
            var value = tag[(group.Length + 1)..];
            var selected = value == selectedValue;
            var label = FindTaggedText(button, "label")
                .FirstOrDefault()?.Text ?? "";
            var suffixKey = _radioNameSuffix.GetValueOrDefault(
                button, "");
            SetName(button, label +
                (suffixKey.Length > 0 ? L10n.T(suffixKey) : "") +
                SelectedSuffix(selected));
            foreach (var mark in FindTaggedText(button, "mark"))
            {
                mark.Text = selected ? "●" : "○";
                mark.Foreground = selected || markAlwaysColor
                    ? markColor?.Invoke(value) is { } color
                        ? AlphaBrush(color, 255) : Role("Primary")
                    : Role("OnSurfaceVariant");
            }
        }
    }

    private static IEnumerable<TextBlock> FindTaggedText(
        DependencyObject root, string tag)
    {
        foreach (var item in LogicalTreeHelper.GetChildren(root))
        {
            if (item is not DependencyObject child) continue;
            if (child is TextBlock block && Equals(block.Tag, tag))
                yield return block;
            foreach (var nested in FindTaggedText(child, tag))
                yield return nested;
        }
    }

    private static StackPanel SwatchDots(Palette p)
    {
        var row = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            VerticalAlignment = VerticalAlignment.Center,
        };
        foreach (var color in new[] { p.Surface, p.SurfaceContainer,
                     p.Primary })
        {
            row.Children.Add(new System.Windows.Shapes.Ellipse
            {
                Width = 16.1, Height = 16.1,
                Margin = new Thickness(0, 0, 4.6, 0),
                Fill = new SolidColorBrush(color),
                Stroke = new SolidColorBrush(p.OutlineVariant),
                StrokeThickness = 1,
            });
        }
        return row;
    }

    private Border AccentSwatch(Accent accent)
    {
        var mode = _stagedTheme switch
        {
            "light" => AppThemeMode.Light,
            "dark" => AppThemeMode.Dark,
            _ => AppThemeMode.System,
        };
        var p = Theme.Resolve(mode, PureBlackToggle.IsChecked == true,
            accent);
        return new Border
        {
            Width = 32.2, Height = 32.2, CornerRadius = new CornerRadius(16.1),
            VerticalAlignment = VerticalAlignment.Center,
            Background = new LinearGradientBrush(
                new GradientStopCollection
                {
                    new(p.Primary, 0), new(p.Secondary, 0.5),
                    new(p.Tertiary, 1),
                }, new Point(0, 0), new Point(1, 1)),
            BorderBrush = Role("OutlineVariant"), BorderThickness = new Thickness(1),
        };
    }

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

    private Palette StagedPalette(Accent accent)
    {
        var mode = _stagedTheme switch
        {
            "light" => AppThemeMode.Light,
            "dark" => AppThemeMode.Dark,
            _ => AppThemeMode.System,
        };
        return Theme.Resolve(mode,
            PureBlackToggle.IsChecked == true, accent);
    }

    private void BuildSettingsRows()
    {
        if (_settingsRowsLanguage == L10n.Language &&
            LanguageRows.Children.Count > 0)
        {
            RefreshRadioMarks(LanguageRows, "language", _stagedLanguage);
            RefreshRadioMarks(ThemeRows, "theme", _stagedTheme,
                _ => StagedPalette(_stagedAccent).Primary);
            RefreshRadioMarks(AccentRows, "accent",
                _stagedAccent.ToString(),
                value => Enum.TryParse<Accent>(value, out var accent)
                    ? StagedPalette(accent).Primary : null,
                markAlwaysColor: true);
            RefreshRadioMarks(ModeRows, "mode", _stagedMode.ToString(),
                markAlwaysColor: true);
            // Swatches follow staged theme and pure black without
            // rebuilding the rows under the finger.
            foreach (var button in ThemeRows.Children.OfType<Button>())
            {
                if (button.Tag is not string tag) continue;
                var mode = tag.EndsWith("light") ? AppThemeMode.Light
                    : tag.EndsWith("dark") ? AppThemeMode.Dark
                    : AppThemeMode.System;
                var palette = Theme.Resolve(mode,
                    PureBlackToggle.IsChecked == true, _stagedAccent);
                var dots = FindTaggedPanels(button, "dots")
                    .FirstOrDefault();
                if (dots is null) continue;
                var colors = new[] { palette.Surface,
                    palette.SurfaceContainer, palette.Primary };
                for (var i = 0; i < Math.Min(3, dots.Children.Count); i++)
                    if (dots.Children[i] is
                        System.Windows.Shapes.Ellipse dot)
                    {
                        dot.Fill = AlphaBrush(colors[i], 255);
                        dot.Stroke = AlphaBrush(palette.OutlineVariant, 255);
                    }
            }
            foreach (var button in AccentRows.Children.OfType<Button>())
            {
                if (button.Tag is not string tag ||
                    !Enum.TryParse<Accent>(
                        tag["accent:".Length..], out var accent))
                    continue;
                var palette = StagedPalette(accent);
                foreach (var swatch in FindTaggedBorders(button, "swatch"))
                    swatch.Background = new LinearGradientBrush(
                        new GradientStopCollection
                        {
                            new(palette.Primary, 0),
                            new(palette.Secondary, 0.5),
                            new(palette.Tertiary, 1),
                        }, new Point(0, 0), new Point(1, 1));
            }
            return;
        }
        _settingsRowsLanguage = L10n.Language;
        LanguageRows.Children.Clear();
        // Android picker order exact: Persian, English,
        // Simplified Chinese, Russian, each named in its own
        // language, L10n.Supported order.
        foreach (var lang in new[] { L10n.Persian, L10n.English,
                     L10n.Chinese, L10n.Russian })
        {
            var picked = lang;
            // Bundled flag drawings at the lion-and-sun box;
            // Persian rides the lion-and-sun itself through the
            // IR road in FlagElement.
            UIElement leading = FlagElement(lang switch
            {
                L10n.Persian => "IR",
                L10n.English => "GB",
                L10n.Chinese => "CN",
                _ => "RU",
            }, 34.5, 23);
            LanguageRows.Children.Add(RadioRow(L10n.NativeName(lang),
                _stagedLanguage == lang,
                () => { _stagedLanguage = picked; BuildSettingsRows(); },
                leading, tag: "language:" + lang, markWidth: 27.6));
        }
        ThemeRows.Children.Clear();
        foreach (var (value, label, mode) in new[]
                 { ("system", "System", AppThemeMode.System),
                   ("light", "Light", AppThemeMode.Light),
                   ("dark", "Dark", AppThemeMode.Dark) })
        {
            var picked = value;
            var palette = Theme.Resolve(mode,
                PureBlackToggle.IsChecked == true, _stagedAccent);
            var dots = SwatchDots(palette);
            dots.Tag = "dots";
            ThemeRows.Children.Add(RadioRow(L10n.T(label),
                _stagedTheme == value,
                () => { _stagedTheme = picked; BuildSettingsRows(); },
                dots, StagedPalette(_stagedAccent).Primary,
                "theme:" + value, " theme"));
        }
        AccentRows.Children.Clear();
        foreach (var accent in Enum.GetValues<Accent>())
        {
            var picked = accent;
            var swatch = AccentSwatch(accent);
            swatch.Tag = "swatch";
            AccentRows.Children.Add(RadioRow(AccentLabel(accent),
                _stagedAccent == accent,
                () => { _stagedAccent = picked; BuildSettingsRows(); },
                swatch, StagedPalette(accent).Primary,
                "accent:" + accent, " color theme",
                markAlwaysColor: true));
        }
        ModeRows.Children.Clear();
        // Named Windows adaptation: Android carries two modes
        // (VPN, and Proxy only serving the SOCKS proxy alone).
        // Windows splits the proxy road in two, Proxy only
        // also setting the system proxy and SOCKS only serving
        // SOCKS alone, so three rows stand here on purpose.
        // The function stays; only the exactness claim goes.
        foreach (var (mode, label) in new[]
                 { (ConnectionMode.Tun, "VPN"),
                   (ConnectionMode.SystemProxy, "Proxy only"),
                   (ConnectionMode.SocksOnly, "SOCKS only") })
        {
            var picked = mode;
            ModeRows.Children.Add(RadioRow(L10n.T(label),
                _stagedMode == mode,
                () => { _stagedMode = picked; BuildSettingsRows();
                        RenderSettingsTexts(DisplayFont()); },
                tag: "mode:" + mode, markAlwaysColor: true));
        }
    }

    private static IEnumerable<StackPanel> FindTaggedPanels(
        DependencyObject root, string tag)
    {
        foreach (var item in LogicalTreeHelper.GetChildren(root))
        {
            if (item is not DependencyObject child) continue;
            if (child is StackPanel panel && Equals(panel.Tag, tag))
                yield return panel;
            foreach (var nested in FindTaggedPanels(child, tag))
                yield return nested;
        }
    }

    private void BuildGeoSourceRows()
    {
        if (GeoSourceRows.Children.Count > 0 &&
            _geoRowsLanguage == L10n.Language)
        {
            RefreshRadioMarks(GeoSourceRows, "geo", _stagedGeoSource);
            return;
        }
        _geoRowsLanguage = L10n.Language;
        GeoSourceRows.Children.Clear();
        foreach (var (id, label) in new[]
                 { ("FDeghy/Iran-v2ray-rules", "Iran (FDeghy)"),
                   ("Loyalsoldier/v2ray-rules-dat", "Global (Loyalsoldier)"),
                   ("runetfreedom/russia-v2ray-rules-dat", "Russia (runetfreedom)") })
        {
            var picked = id;
            GeoSourceRows.Children.Add(RadioRow(L10n.T(label),
                _stagedGeoSource == id,
                () => { _stagedGeoSource = picked; BuildGeoSourceRows(); },
                tag: "geo:" + id));
        }
    }

    // ---- manual bypass and DNS, Android Routing and DNS ----
    // Dropdown order is a contract and rides DnsPresets, the
    // one table the engine resolves servers from, so the UI
    // order and the resolver order cannot drift: remote Auto,
    // Cloudflare, Google, Quad9, AdGuard, Verisign, Dyn,
    // Manual; domestic System, Electro, Radar Game, Shecan,
    // Yandex, AliDNS, Manual. Labels are L10n keys; DNS stays
    // DNS in every language.
    private const string ManualBypassHint =
        "example.com\n*.example.com\n" +
        "https://example.com/path\n192.168.1.10\ngeoip:ir";
    private const string ManualDnsHint =
        "https://dns.example.com/dns-query\n1.1.1.1\n" +
        "tcp://9.9.9.9";

    private static string DnsChoiceLabel(
        IReadOnlyList<DnsPresets.Preset> choices, string mode) =>
        choices.FirstOrDefault(choice => choice.Id == mode)?.Label
            ?? choices[0].Label;

    private void BuildDnsDropdowns()
    {
        if (_dnsRowsLanguage == L10n.Language &&
            _remoteDnsHeader is not null &&
            _domesticDnsHeader is not null)
        {
            // Same language: refresh marks and header values
            // only, never rebuild under the user's fingers. A
            // theme flip repaints validation colors here too.
            RefreshDnsDropdownHeads();
            return;
        }
        _dnsRowsLanguage = L10n.Language;
        BuildDnsDropdown(RemoteDnsDropdown, "dns-remote",
            DnsPresets.RemotePresets,
            () => _stagedRemoteDnsMode,
            mode => _stagedRemoteDnsMode = mode,
            () => _remoteDnsOpen,
            open => _remoteDnsOpen = open,
            "Remote DNS",
            out _remoteDnsHeader, out _remoteDnsList);
        BuildDnsDropdown(DomesticDnsDropdown, "dns-domestic",
            DnsPresets.DomesticPresets,
            () => _stagedDomesticDnsMode,
            mode => _stagedDomesticDnsMode = mode,
            () => _domesticDnsOpen,
            open => _domesticDnsOpen = open,
            "Domestic DNS",
            out _domesticDnsHeader, out _domesticDnsList);
        BuildDnsManualBox(RemoteDnsManualBox, remote: true);
        BuildDnsManualBox(DomesticDnsManualBox, remote: false);
        RefreshDnsDropdownHeads();
        SyncDnsManualBoxes(animate: false);
        RefreshDnsValidationLines();
        RefreshDnsStatusLine();
    }

    private void BuildDnsDropdown(StackPanel host, string group,
        IReadOnlyList<DnsPresets.Preset> choices,
        Func<string> current, Action<string> pick,
        Func<bool> isOpen, Action<bool> setOpen,
        string titleKey, out Button header, out StackPanel list)
    {
        host.Children.Clear();
        var value = new TextBlock
        {
            Text = L10n.T(DnsChoiceLabel(choices, current())),
            FontSize = 16, Tag = "value",
            VerticalAlignment = VerticalAlignment.Center,
            TextTrimming = TextTrimming.CharacterEllipsis,
        };
        var chevron = new Border
        {
            Tag = "chevron", Width = 36.8, Height = 36.8,
            CornerRadius = new CornerRadius(18.4),
            HorizontalAlignment = HorizontalAlignment.Right,
            VerticalAlignment = VerticalAlignment.Center,
            Background = Role("SurfaceContainerHigh"),
            RenderTransformOrigin = new Point(0.5, 0.5),
            RenderTransform = new RotateTransform(isOpen() ? 180 : 0),
            Child = new Viewbox
            {
                Width = 18.4, Height = 18.4,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
                Child = new Canvas
                {
                    Width = 24, Height = 24,
                    Children =
                    {
                        new System.Windows.Shapes.Path
                        {
                            Fill = Role("OnSurfaceVariant"),
                            Data = Geometry.Parse(
                                "M7.41,8.59L12,13.17l4.59,-4.58L18,10l-6,6 -6,-6z"),
                        },
                    },
                },
            },
        };
        MarkDecor(chevron);
        var grid = new Grid { MinHeight = 27.6 };
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        grid.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        grid.Children.Add(value);
        Grid.SetColumn(chevron, 1);
        grid.Children.Add(chevron);
        var head = new Button
        {
            Content = grid,
            Style = (Style)FindResource("RowButton"),
            Padding = new Thickness(9.2, 13.8, 9.2, 13.8),
            MinHeight = 55.2,
            Background = Role("SurfaceContainerHigh"),
        };
        var rows = new StackPanel
        {
            Visibility = isOpen()
                ? Visibility.Visible : Visibility.Collapsed,
        };
        foreach (var choice in choices)
        {
            var picked = choice.Id;
            rows.Children.Add(RadioRow(L10n.T(choice.Label),
                current() == picked,
                () =>
                {
                    pick(picked);
                    setOpen(false);
                    RefreshDnsDropdownHeads();
                    AnimateDnsList(rows, head, open: false);
                    SyncDnsManualBoxes(animate: true);
                    RefreshDnsStatusLine();
                },
                tag: group + ":" + picked));
        }
        head.Click += (_, _) =>
        {
            var open = !isOpen();
            setOpen(open);
            AnimateDnsList(rows, head, open);
            RefreshDnsDropdownHeads();
        };
        host.Children.Add(head);
        host.Children.Add(rows);
        header = head;
        list = rows;
        SetName(head, L10n.T(titleKey) + ", " +
            L10n.T(DnsChoiceLabel(choices, current())) +
            ExpandedSuffix(isOpen()));
    }

    private void AnimateDnsList(StackPanel list, Button header,
        bool open)
    {
        AnimateSubmenuBody(list, open,
            Math.Max(200, SettingsSheet.ActualWidth - 92),
            easing: StandardEasing.Instance);
        foreach (var chevron in FindTaggedBorders(header, "chevron"))
            if (chevron.RenderTransform is RotateTransform rotate)
            {
                var target = open ? 180 : 0;
                if (ReducedMotion) rotate.Angle = target;
                else rotate.BeginAnimation(
                    RotateTransform.AngleProperty,
                    new DoubleAnimation(rotate.Angle, target, Motion)
                    { EasingFunction = StandardEasing.Instance });
            }
    }

    private void RefreshDnsDropdownHeads()
    {
        if (_remoteDnsList is not null)
            RefreshRadioMarks(_remoteDnsList, "dns-remote",
                _stagedRemoteDnsMode);
        if (_domesticDnsList is not null)
            RefreshRadioMarks(_domesticDnsList, "dns-domestic",
                _stagedDomesticDnsMode);
        RefreshDnsHeader(_remoteDnsHeader, "Remote DNS",
            DnsPresets.RemotePresets, _stagedRemoteDnsMode,
            _remoteDnsOpen);
        RefreshDnsHeader(_domesticDnsHeader, "Domestic DNS",
            DnsPresets.DomesticPresets, _stagedDomesticDnsMode,
            _domesticDnsOpen);
    }

    private void RefreshDnsHeader(Button? header, string titleKey,
        IReadOnlyList<DnsPresets.Preset> choices, string mode,
        bool open)
    {
        if (header is null) return;
        var label = L10n.T(DnsChoiceLabel(choices, mode));
        foreach (var block in FindTaggedText(header, "value"))
            block.Text = label;
        SetName(header, L10n.T(titleKey) + ", " + label +
            ExpandedSuffix(open));
    }

    private void BuildDnsManualBox(StackPanel host, bool remote)
    {
        host.Children.Clear();
        host.Children.Add(new TextBlock
        {
            Text = L10n.T("Manual DNS servers"), FontSize = 16,
            Margin = new Thickness(0, 9.2, 0, 9.2),
        });
        var box = new TextBox
        {
            AcceptsReturn = true, TextWrapping = TextWrapping.NoWrap,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Auto,
            MinHeight = 92, MaxHeight = 184,
            FontFamily = new FontFamily("Consolas"), FontSize = 14,
            Padding = new Thickness(18.4, 11.5, 18.4, 11.5),
            Background = Role("SurfaceContainerHigh"),
            FlowDirection = FlowDirection.LeftToRight,
        };
        SpellCheck.SetIsEnabled(box, false);
        SetName(box, L10n.T("Manual DNS servers"));
        var hint = new TextBlock
        {
            Text = ManualDnsHint,
            FontFamily = new FontFamily("Consolas"), FontSize = 14,
            Margin = new Thickness(18.4, 11.5, 18.4, 0),
            VerticalAlignment = VerticalAlignment.Top,
            IsHitTestVisible = false,
            Foreground = Role("OnSurfaceVariant"),
            FlowDirection = FlowDirection.LeftToRight,
        };
        var grid = new Grid();
        grid.Children.Add(box);
        grid.Children.Add(hint);
        host.Children.Add(grid);
        var validation = new TextBlock
        {
            FontSize = 14, TextWrapping = TextWrapping.Wrap,
            Margin = new Thickness(0, 9.2, 0, 0),
            LineHeight = 17.5,
            Foreground = Role("OnSurfaceVariant"),
        };
        host.Children.Add(validation);
        host.Children.Add(new TextBlock
        {
            Text = L10n.T(
                "Your entries stay on this computer and are not written to the shared log."),
            FontSize = 14, TextWrapping = TextWrapping.Wrap,
            Margin = new Thickness(0, 9.2, 0, 0),
            LineHeight = 17.5,
            Foreground = Role("OnSurfaceVariant"),
        });
        box.Text = remote
            ? _stagedRemoteDnsCustom : _stagedDomesticDnsCustom;
        hint.Visibility = box.Text.Length == 0
            ? Visibility.Visible : Visibility.Collapsed;
        box.TextChanged += (_, _) =>
        {
            if (remote) _stagedRemoteDnsCustom = box.Text;
            else _stagedDomesticDnsCustom = box.Text;
            hint.Visibility = box.Text.Length == 0
                ? Visibility.Visible : Visibility.Collapsed;
            DebounceDnsValidation(remote);
        };
        if (remote)
        {
            _remoteDnsBox = box;
            _remoteDnsHint = hint;
            _remoteDnsValidation = validation;
        }
        else
        {
            _domesticDnsBox = box;
            _domesticDnsHint = hint;
            _domesticDnsValidation = validation;
        }
    }

    // A manual box stands exactly while its staged mode is
    // custom. Only the box whose visibility changed animates;
    // the other must not flash on every pick.
    private void SyncDnsManualBoxes(bool animate)
    {
        SyncDnsManualBox(RemoteDnsManualBox, _remoteDnsHeader,
            _stagedRemoteDnsMode == "custom", animate);
        SyncDnsManualBox(DomesticDnsManualBox, _domesticDnsHeader,
            _stagedDomesticDnsMode == "custom", animate);
    }

    private void SyncDnsManualBox(StackPanel box, Button? header,
        bool show, bool animate)
    {
        var shown = box.Visibility == Visibility.Visible &&
            !_collapsingBodies.Contains(box);
        if (shown == show && animate) return;
        if (!animate)
        {
            box.BeginAnimation(FrameworkElement.HeightProperty, null);
            box.BeginAnimation(OpacityProperty, null);
            box.Height = double.NaN;
            box.Opacity = 1;
            box.Visibility = show
                ? Visibility.Visible : Visibility.Collapsed;
            _collapsingBodies.Remove(box);
            return;
        }
        if (!show && Keyboard.FocusedElement is
                DependencyObject focused &&
            IsDescendantOf(focused, box))
            header?.Focus();
        AnimateSubmenuBody(box, show,
            Math.Max(200, SettingsSheet.ActualWidth - 92),
            easing: StandardEasing.Instance);
    }

    private void DebounceDnsValidation(bool remote)
    {
        var timer = remote
            ? _remoteDnsDebounce : _domesticDnsDebounce;
        timer.Stop();
        timer.Tick -= OnDnsDebounceTick;
        timer.Tick += OnDnsDebounceTick;
        timer.Tag = remote;
        timer.Start();
    }

    private void OnDnsDebounceTick(object? sender, EventArgs e)
    {
        if (sender is DispatcherTimer timer) timer.Stop();
        RefreshDnsValidationLines();
    }

    private void OnManualBypassChanged(object sender,
        TextChangedEventArgs e)
    {
        _stagedManualBypass = ManualBypassBox.Text;
        ManualBypassHintText.Visibility =
            ManualBypassBox.Text.Length == 0
                ? Visibility.Visible : Visibility.Collapsed;
        _manualBypassDebounce.Stop();
        _manualBypassDebounce.Tick -= OnManualBypassDebounceTick;
        _manualBypassDebounce.Tick += OnManualBypassDebounceTick;
        _manualBypassDebounce.Start();
        // FakeDNS state rides the domain rules typed here.
        RefreshDnsStatusLine();
    }

    private void OnManualBypassDebounceTick(object? sender,
        EventArgs e)
    {
        _manualBypassDebounce.Stop();
        RefreshDnsValidationLines();
    }

    private void OnRoutingToggleChanged(object sender,
        RoutedEventArgs e)
    {
        if (!_settingsOpen) return;
        RefreshDnsStatusLine();
    }

    // Validation composition, Android exact through L10n.T:
    // invalid lines named (first twelve, then and N more),
    // the empty text, or the valid count.
    private static (string Text, bool Error) ValidationLine(
        IReadOnlyList<ManualRouting.InvalidEntry> invalid,
        int validCount, string emptyKey, bool emptyIsError)
    {
        if (invalid.Count > 0)
        {
            var shown = string.Join(", ", invalid.Take(12)
                .Select(entry => L10n.IsFa
                    ? L10n.FaNum(entry.Line.ToString())
                    : entry.Line.ToString()));
            var rest = invalid.Count - 12;
            var text = rest > 0
                ? $"Invalid lines: {shown} and {rest} more"
                : $"Invalid lines: {shown}";
            return (L10n.T(text), true);
        }
        if (validCount == 0)
            return (L10n.T(emptyKey), emptyIsError);
        return (L10n.T(validCount == 1
            ? "1 valid entry" : $"{validCount} valid entries"),
            false);
    }

    private void RefreshDnsValidationLines()
    {
        var bypass = ManualRouting.Parse(_stagedManualBypass);
        var (bypassText, bypassError) = ValidationLine(
            bypass.Invalid, bypass.Entries,
            "No manual bypass entries", emptyIsError: false);
        ManualBypassValidation.Text = bypassText;
        ManualBypassValidation.Foreground = Role(
            bypassError ? "Error" : "OnSurfaceVariant");
        RefreshDnsManualValidation(_remoteDnsValidation,
            _stagedRemoteDnsCustom);
        RefreshDnsManualValidation(_domesticDnsValidation,
            _stagedDomesticDnsCustom);
    }

    private void RefreshDnsManualValidation(TextBlock? line,
        string custom)
    {
        if (line is null) return;
        var parsed = DnsPresets.ParseDns(custom);
        var (text, error) = ValidationLine(parsed.Invalid,
            parsed.Servers.Count,
            "Enter at least one DNS server", emptyIsError: true);
        line.Text = text;
        line.Foreground = Role(
            error ? "Error" : "OnSurfaceVariant");
    }

    private void RefreshDnsStatusLine()
    {
        var fakeDns = RoutingToggle.IsChecked == true ||
            ManualRouting.Parse(_stagedManualBypass)
                .DomainRules.Count > 0;
        DnsStatusLine.Text =
            L10n.T("Remote") + ": " +
            L10n.T(DnsChoiceLabel(DnsPresets.RemotePresets,
                _stagedRemoteDnsMode)) + " · " +
            L10n.T("Domestic") + ": " +
            L10n.T(DnsChoiceLabel(DnsPresets.DomesticPresets,
                _stagedDomesticDnsMode)) + " · " +
            L10n.T(fakeDns ? "FakeDNS on" : "FakeDNS off");
    }

    // ---- Test DNS, Android DnsTest roads ----
    // Staged values test, not saved ones. The remote leg
    // rides the serving core loopback SOCKS only while
    // connected; beside a dead tunnel it reads connect first
    // and dials nothing. The domestic leg dials direct, a
    // hostname only at its pinned literal. Transport plans
    // and dial forms are DnsTestParity; the socket half here
    // follows the plan and never resolves a name first.
    private async void OnDnsTest(object sender, RoutedEventArgs e)
    {
        if (_dnsTestRunning) return;
        _dnsTestRunning = true;
        var generation = ++_dnsTestGeneration;
        DnsTestButton.IsEnabled = false;
        DnsTestLine.Text = L10n.T("Testing DNS...");
        try
        {
            var connected = _app.State.IsConnected;
            var socksPort = _app.State.SocksPort;
            var remoteServers = DnsPresets.RemoteServers(
                _stagedRemoteDnsMode, _stagedRemoteDnsCustom)
                .Take(4).ToArray();
            var domesticServers = DnsPresets.DomesticServers(
                _stagedDomesticDnsMode, _stagedDomesticDnsCustom)
                .Take(4).ToArray();
            async Task<string?> RemoteLeg() => connected
                ? await TestDnsLegAsync(remoteServers,
                    DnsTestParity.Leg.Remote, socksPort)
                : null;
            var remoteLeg = RemoteLeg();
            var domesticLeg = TestDnsLegAsync(domesticServers,
                DnsTestParity.Leg.Domestic, socksPort);
            var remoteText = await remoteLeg;
            var domesticText = await domesticLeg;
            if (generation != _dnsTestGeneration ||
                !_settingsOpen ||
                !DnsTestButton.IsLoaded)
                return;
            DnsTestLine.Text =
                L10n.T("Remote") + ": " +
                (remoteText ?? L10n.T("connect first")) + " · " +
                L10n.T("Domestic") + ": " + domesticText;
        }
        catch
        {
            if (generation == _dnsTestGeneration && _settingsOpen)
                DnsTestLine.Text =
                    L10n.T("Remote") + ": " +
                    L10n.T("no answer") + " · " +
                    L10n.T("Domestic") + ": " +
                    L10n.T("no answer");
        }
        finally
        {
            _dnsTestRunning = false;
            DnsTestButton.IsEnabled = true;
        }
    }

    private async Task<string> TestDnsLegAsync(
        IReadOnlyList<string> servers, DnsTestParity.Leg leg,
        int socksPort)
    {
        var results = await Task.WhenAll(servers.Select(server =>
            TestDnsServerAsync(server, leg, socksPort)));
        var best = results.Where(result => result.Ok)
            .Select(result => result.LatencyMs)
            .DefaultIfEmpty(0).Min();
        if (best > 0)
            return L10n.T("works") + ", " +
                L10n.Counter(best.ToString()) + " ms";
        return results.Length > 0 &&
                results.All(result => result.Unsupported)
            ? L10n.T("cannot test this kind here")
            : L10n.T("no answer");
    }

    private async Task<DnsTestParity.Result> TestDnsServerAsync(
        string server, DnsTestParity.Leg leg, int socksPort)
    {
        var plan = DnsTestParity.PlanFor(server, leg);
        if (plan.Road == DnsTestParity.Road.Unsupported)
            return DnsTestParity.UnsupportedResult();
        if (plan.Road != DnsTestParity.Road.SystemResolver &&
            DnsTestParity.DecideDial(plan, leg).Form is
                DnsTestParity.DialForm.Unsupported or
                DnsTestParity.DialForm.RefuseUnpinnedHostname)
            return DnsTestParity.UnsupportedResult();
        var watch = Stopwatch.StartNew();
        using var timeout = new CancellationTokenSource(
            DnsTestParity.Timeout);
        try
        {
            var answers = plan.Road ==
                    DnsTestParity.Road.SystemResolver
                ? await TestSystemResolverAsync(timeout.Token)
                : await TestDnsRoadAsync(plan, leg, socksPort,
                    timeout.Token);
            return DnsTestParity.ResultFromAnswers(
                answers, watch.ElapsedMilliseconds);
        }
        catch
        {
            return new DnsTestParity.Result(false, 0, 0);
        }
    }

    // System mode tests the computer resolver itself. .NET
    // may answer from its cache where Android forbids a
    // cached lookup; named adaptation, the road still proves
    // the machine resolver answers.
    private static async Task<int> TestSystemResolverAsync(
        CancellationToken token)
    {
        var entry = await Dns.GetHostEntryAsync(
            DnsTestParity.TestName, token);
        return entry.AddressList.Length;
    }

    private async Task<int> TestDnsRoadAsync(
        DnsTestParity.Plan plan, DnsTestParity.Leg leg,
        int socksPort, CancellationToken token)
    {
        var dial = DnsTestParity.DecideDial(plan, leg);
        if (dial.Form is DnsTestParity.DialForm.Unsupported or
                DnsTestParity.DialForm.RefuseUnpinnedHostname)
            return 0;
        var id = DnsTestParity.NewQueryId();
        var query = DnsTestParity.BuildQuery(
            DnsTestParity.TestName, id);
        if (plan.Road == DnsTestParity.Road.Udp)
        {
            var reply = leg == DnsTestParity.Leg.Remote
                ? await SocksUdpQueryAsync(socksPort,
                    dial.DialHost, plan.Port, query, token)
                : await DirectUdpQueryAsync(
                    dial.DialHost, plan.Port, query, token);
            return DnsTestParity.ParseAnswers(reply, id);
        }
        // Tcp and Doh share the stream road; Doh wraps it in
        // TLS with SNI and endpoint identification on the
        // original name, then one HTTP/1.1 GET.
        using var tcp = new TcpClient();
        Stream stream;
        if (leg == DnsTestParity.Leg.Remote)
        {
            await tcp.ConnectAsync(IPAddress.Loopback,
                socksPort, token);
            stream = tcp.GetStream();
            await SocksConnectAsync(stream, plan.Host,
                plan.Port, token);
        }
        else
        {
            await tcp.ConnectAsync(
                IPAddress.Parse(dial.DialHost), plan.Port, token);
            stream = tcp.GetStream();
        }
        if (plan.Road == DnsTestParity.Road.Tcp)
        {
            await stream.WriteAsync(
                DnsTestParity.TcpFrame(query), token);
            var head = await ReadExactAsync(stream, 2, token);
            if (!DnsTestParity.TryTcpFrameLength(
                    head[0], head[1], out var length))
                return 0;
            var body = await ReadExactAsync(stream, length, token);
            return DnsTestParity.ParseAnswers(body, id);
        }
        using var tls = new SslStream(stream, leaveInnerStreamOpen: false);
        await tls.AuthenticateAsClientAsync(
            new SslClientAuthenticationOptions
            {
                TargetHost = dial.ServerName,
            }, token);
        var request =
            "GET " + DnsTestParity.DohRequestPath(plan.Path, query) +
            " HTTP/1.1\r\nHost: " + dial.ServerName +
            "\r\nAccept: application/dns-message\r\n" +
            "Connection: close\r\n\r\n";
        await tls.WriteAsync(
            System.Text.Encoding.ASCII.GetBytes(request), token);
        var response = await ReadHttpBodyAsync(tls, token);
        return DnsTestParity.ParseAnswers(response, id);
    }

    private static async Task<byte[]> ReadExactAsync(
        Stream stream, int count, CancellationToken token)
    {
        var buffer = new byte[count];
        var read = 0;
        while (read < count)
        {
            var got = await stream.ReadAsync(
                buffer.AsMemory(read), token);
            if (got == 0) throw new IOException("dns stream closed");
            read += got;
        }
        return buffer;
    }

    private static async Task<byte[]> ReadHttpBodyAsync(
        Stream stream, CancellationToken token)
    {
        using var all = new MemoryStream();
        var buffer = new byte[8192];
        int got;
        while ((got = await stream.ReadAsync(buffer, token)) > 0)
        {
            all.Write(buffer, 0, got);
            if (all.Length > 262144) break;
        }
        var raw = all.ToArray();
        var split = -1;
        for (var i = 0; i + 3 < raw.Length; i++)
            if (raw[i] == '\r' && raw[i + 1] == '\n' &&
                raw[i + 2] == '\r' && raw[i + 3] == '\n')
            {
                split = i;
                break;
            }
        if (split < 0) return Array.Empty<byte>();
        var head = System.Text.Encoding.ASCII.GetString(
            raw, 0, split);
        var body = raw[(split + 4)..];
        if (head.Contains("transfer-encoding: chunked",
                StringComparison.OrdinalIgnoreCase))
            return Dechunk(body);
        var lengthAt = head.IndexOf("content-length:",
            StringComparison.OrdinalIgnoreCase);
        if (lengthAt >= 0)
        {
            var line = head[(lengthAt + 15)..]
                .Split('\r', '\n')[0].Trim();
            if (int.TryParse(line, out var length) &&
                length >= 0 && length < body.Length)
                return body[..length];
        }
        return body;
    }

    private static byte[] Dechunk(byte[] body)
    {
        using var output = new MemoryStream();
        var at = 0;
        while (at < body.Length)
        {
            var eol = -1;
            for (var i = at; i + 1 < body.Length; i++)
                if (body[i] == '\r' && body[i + 1] == '\n')
                {
                    eol = i;
                    break;
                }
            if (eol < 0) break;
            var sizeText = System.Text.Encoding.ASCII
                .GetString(body, at, eol - at).Split(';')[0].Trim();
            if (!int.TryParse(sizeText,
                    System.Globalization.NumberStyles.HexNumber,
                    null, out var size) || size <= 0)
                break;
            at = eol + 2;
            var take = Math.Min(size, body.Length - at);
            output.Write(body, at, take);
            at += size + 2;
        }
        return output.ToArray();
    }

    private static async Task SocksGreetAsync(
        Stream stream, CancellationToken token)
    {
        await stream.WriteAsync(new byte[] { 5, 1, 0 }, token);
        var reply = await ReadExactAsync(stream, 2, token);
        if (reply[0] != 5 || reply[1] != 0)
            throw new IOException("socks greeting refused");
    }

    private static async Task<(string Host, int Port)>
        ReadSocksReplyAsync(Stream stream, CancellationToken token)
    {
        var head = await ReadExactAsync(stream, 4, token);
        if (head[0] != 5 || head[1] != 0)
            throw new IOException("socks request refused");
        string host;
        switch (head[3])
        {
            case 1:
                host = new IPAddress(
                    await ReadExactAsync(stream, 4, token))
                    .ToString();
                break;
            case 4:
                host = new IPAddress(
                    await ReadExactAsync(stream, 16, token))
                    .ToString();
                break;
            case 3:
                var nameLength = (await ReadExactAsync(
                    stream, 1, token))[0];
                host = System.Text.Encoding.ASCII.GetString(
                    await ReadExactAsync(stream, nameLength, token));
                break;
            default:
                throw new IOException("socks reply address form");
        }
        var portBytes = await ReadExactAsync(stream, 2, token);
        return (host, (portBytes[0] << 8) | portBytes[1]);
    }

    private static async Task SocksConnectAsync(Stream stream,
        string host, int port, CancellationToken token)
    {
        await SocksGreetAsync(stream, token);
        await stream.WriteAsync(
            DnsTestParity.BuildSocksConnectRequest(host, port),
            token);
        await ReadSocksReplyAsync(stream, token);
    }

    private static async Task<byte[]> SocksUdpQueryAsync(
        int socksPort, string literalHost, int port,
        byte[] query, CancellationToken token)
    {
        using var tcp = new TcpClient();
        await tcp.ConnectAsync(IPAddress.Loopback, socksPort, token);
        var stream = tcp.GetStream();
        await SocksGreetAsync(stream, token);
        // UDP ASSOCIATE, client endpoint unspecified.
        await stream.WriteAsync(
            new byte[] { 5, 3, 0, 1, 0, 0, 0, 0, 0, 0 }, token);
        var (relayHost, relayPort) =
            await ReadSocksReplyAsync(stream, token);
        var relay = IPAddress.TryParse(relayHost, out var parsed) &&
                !parsed.Equals(IPAddress.Any) &&
                !parsed.Equals(IPAddress.IPv6Any)
            ? parsed : IPAddress.Loopback;
        using var udp = new UdpClient();
        udp.Connect(relay, relayPort);
        var packet = DnsTestParity.BuildSocksUdpPacket(
            literalHost, port, query);
        await udp.SendAsync(packet, token);
        var reply = await udp.ReceiveAsync(token);
        var offset = DnsTestParity.SocksUdpPayloadOffset(
            reply.Buffer, reply.Buffer.Length);
        return offset < 0
            ? Array.Empty<byte>() : reply.Buffer[offset..];
    }

    private static async Task<byte[]> DirectUdpQueryAsync(
        string literalHost, int port, byte[] query,
        CancellationToken token)
    {
        using var udp = new UdpClient();
        udp.Connect(IPAddress.Parse(literalHost), port);
        await udp.SendAsync(query, token);
        var reply = await udp.ReceiveAsync(token);
        return reply.Buffer;
    }

    private void RenderSettingsTexts(FontFamily display)
    {
        SetName(SettingsScroll, L10n.T("Settings"));
        SetToolTip(SettingsCloseButton,
            L10n.T("Discard changes and close"));
        SetName(SettingsCloseButton,
            L10n.T("Discard changes and close"));
        SetAccess(SettingsCloseButton, "Alt+X",
            L10n.T("Discard changes and close"));
        SetToolTip(SettingsSaveButton, L10n.T("Save settings"));
        SetName(SettingsSaveButton, L10n.T("Save settings"));
        SetAccess(SettingsSaveButton, "Alt+S",
            L10n.T("Save settings"));
        SettingsTitle.Text = L10n.T("Settings");
        SettingsTitle.FontFamily = display;
        LanguageSectionTitle.Text = L10n.T("Language");
        AppearanceSectionTitle.Text = L10n.T("Appearance");
        ModeTitle.Text = L10n.T("Connection mode");
        LanSectionTitle.Text = L10n.T("Local network proxy");
        RoutingSectionTitle.Text = L10n.T("Routing and DNS");
        SplitSectionTitle.Text = L10n.T("Split tunneling");
        WindowsSectionTitle.Text = L10n.T("Windows");
        foreach (var title in new[] { LanguageSectionTitle,
                     AppearanceSectionTitle, ModeTitle, LanSectionTitle,
                     RoutingSectionTitle, SplitSectionTitle,
                     WindowsSectionTitle, LogExportButton })
            title.FontFamily = display;
        LanguageExplain.Text =
            L10n.T("Language of the app. Applies when you save.");
        AppearanceExplain.Text = L10n.T(
            "Dark is the deep navy Obsidian. Light is the pearl Daylight. Pure black turns dark into true black, cards outlined in hairline. Under them, pick a color theme: the current look stays the default, seven accents and the Windows accent recolor every element.");
        // The explanation names all three Windows modes in
        // user words, the adaptation above made visible.
        ModeExplain.Text = L10n.T(
            "VPN covers the whole computer. Proxy only also sets the system proxy. SOCKS only serves the SOCKS proxy alone. All can share the SOCKS proxy on your local network while connected, set below. Mode and sharing apply at once; the port applies on the next connection.");
        LanExplain.Text = L10n.T(
            "Other devices on this network, or on your hotspot, can use WayOut as their SOCKS proxy while connected. Tap the share button at the top for the QR. Applies at once while connected.");
        KillSwitchToggle.Content = L10n.T("Kill switch");
        KillSwitchToggle.IsEnabled = _stagedMode == ConnectionMode.Tun;
        KillSwitchToggle.Opacity = KillSwitchToggle.IsEnabled ? 1 : 0.45;
        KillSwitchText.Text = L10n.T(
            "Blocks other apps' traffic while WayOut searches or has failed, until you retry or disconnect. Split tunneling is off while this is on. Captive portal sign-in is blocked too. VPN mode only. Applies on the next connection.");
        KillSwitchText.Opacity = KillSwitchToggle.Opacity;
        // Named Windows adaptation: Android Always-on VPN is
        // an operating system switch that keeps the VPN up and
        // restarts it after reboot. Windows gives this app no
        // such switch, so the row is the honest pair below,
        // Start on login plus Connect on start, and the text
        // says exactly that instead of borrowing the Android
        // promise. It does not block traffic or restart a
        // crashed app. The function stays.
        AlwaysOnToggle.Content = L10n.T("Always-on VPN");
        AlwaysOnText.Text = L10n.T(
            "Windows starts WayOut when you sign in and connects it at once. This turns on Start on login and Connect on start together.");
        RoutingExplain.Text = L10n.T(
            "Iranian and local sites and addresses open directly, and so does BitTorrent traffic. Ads are blocked, and UDP to port 443 is blocked. The rest goes through your connection. Changes apply on the next connection or exit switch.");
        RoutingToggle.Content = L10n.T("Routing");
        BypassLanToggle.Content = L10n.T("Bypass LAN");
        BypassLanText.Text = L10n.T(
            "Local network goes direct. Applies on the next connection.");
        RoutingDataTitle.Text = L10n.T("ROUTING DATA");
        RoutingDataTitle.FontFamily = display;
        GeoUpdateButton.Content = L10n.T("Update routing data");
        GeoUpdateButton.FontFamily = display;
        SetAccess(GeoUpdateButton, "Alt+U",
            L10n.T("Update routing data"));
        GeoStatusText.Text = _geoTransient is not null &&
                DateTime.UtcNow < _geoTransientUntil
            ? _geoTransient : GeoStatusLine();
        ManualBypassTitle.Text = L10n.T("Manual bypass");
        ManualBypassTitle.FontFamily = display;
        ManualBypassFormatNote.Text = L10n.T(
            "One per line: an IP, a CIDR range, a domain or an SNI name. Prefixes: domain: full: keyword: regexp: geosite: geoip: ip: cidr: sni:. A pasted URL or host:port is read as its host, and *.example.com covers subdomains. For an international domain, use its punycode form (xn--...). Blank lines, # comments and duplicates are fine.");
        ManualBypassDirectNote.Text = L10n.T(
            "These go direct, outside the tunnel, including any private or reserved address you add. Applies on the next connection or exit switch. Guests on your local network never use this list, and programs split tunneling leaves out already go direct. The kill switch still blocks traffic while WayOut searches or has failed.");
        ManualBypassHintText.Text = ManualBypassHint;
        ManualBypassHintText.Visibility =
            ManualBypassBox.Text.Length == 0
                ? Visibility.Visible : Visibility.Collapsed;
        SetName(ManualBypassBox, L10n.T("Manual bypass"));
        ManualBypassPrivacyNote.Text = L10n.T(
            "Your entries stay on this computer and are not written to the shared log.");
        ManualDnsTitle.Text = L10n.T("Manual DNS");
        ManualDnsTitle.FontFamily = display;
        ManualDnsExplain.Text = L10n.T(
            "Remote DNS resolves names through your connection, inside the tunnel. Domestic DNS resolves direct sites on this computer's own road. Changes apply when the connection next rebuilds, and the DNS cache clears with it. In a manual list, blank lines, # comments and duplicates are fine.");
        RemoteDnsTitle.Text = L10n.T("Remote DNS");
        RemoteDnsTitle.FontFamily = display;
        DomesticDnsTitle.Text = L10n.T("Domestic DNS");
        DomesticDnsTitle.FontFamily = display;
        RadarNote.Text = L10n.T(
            "Radar Game addresses only answer on Iranian networks that route them. Electro and Shecan answer direct names inside Iran.");
        DnsTestButton.Content = L10n.T("Test DNS");
        DnsTestButton.FontFamily = display;
        SetName(DnsTestButton, L10n.T("Test DNS"));
        // Alt+D verified free against the settings access
        // map: L, A, M, N, R, T, W sections and U, S, X, C,
        // P, G, B actions stand taken, D does not.
        SetAccess(DnsTestButton, "Alt+D", L10n.T("Test DNS"));
        if (_settingsOpen) BuildDnsDropdowns();
        SplitExplain.Text = L10n.T(
            "Choose which apps use WayOut. Changes apply on the next connection.");
        SplitToggle.Content = L10n.T("Split tunneling");
        SplitBypassToggle.Content = L10n.T("Bypass mode");
        SplitAppsTitle.Text = L10n.T("Apps");
        SplitBackText.Text = L10n.T("Settings");
        SetName(SplitBackButton, L10n.T("Back to settings"));
        SetAccess(SplitBackButton, "Alt+B",
            L10n.T("Back to settings"));
        SplitAddAppButton.Content = L10n.T("Add app");
        SetName(SplitAddAppButton, L10n.T("Add app"));
        UpdateSplitAppsState();
        UpdateSplitFieldState();
        PureBlackToggle.Content = L10n.T("Pure black");
        AccentTitle.Text = Spaced(L10n.T("Color theme"));
        AccentTitle.FontFamily = display;
        LanToggle.Content = L10n.T("Share on local network");
        LanAuthToggle.Content = L10n.T("Require username and password");
        LanUserBox.ToolTip = L10n.T("Username");
        LanPasswordBox.ToolTip = L10n.T("Password");
        SetName(LanUserBox, L10n.T("Username"));
        SetName(LanPasswordBox, L10n.T("Password"));
        SetName(LanPortBox, L10n.T("Port"));
        SetName(SplitSearchBox, L10n.T("Search apps"));
        SetHelp(SplitSearchBox, L10n.T("Search apps"));
        SplitSearchHint.Text = L10n.T("Search apps");
        SplitSearchHint.Visibility = SplitSearchBox.Text.Length == 0
            ? Visibility.Visible : Visibility.Collapsed;
        LanUserHint.Text = L10n.T("Username");
        LanPasswordHint.Text = L10n.T("Password");
        UpdateLanHints();
        LanPortTitle.Text = L10n.T("Port");
        CloseToTrayToggle.Content = L10n.T("Close to tray");
        AutostartToggle.Content = L10n.T("Start on login");
        ConnectOnStartToggle.Content = L10n.T("Connect on start");
        // No update toggle or check here: About owns both,
        // Android shape. Windows keeps tray and autostart.
        TerminalEnvironmentToggle.Content =
            L10n.T("Terminal proxy for new terminals");
        TerminalCopyButton.Content = L10n.T("Copy terminal proxy");
        SetAccess(TerminalCopyButton, "Alt+C",
            L10n.T("Copy terminal proxy"));
        RestoreProxyButton.Content = L10n.T("Restore previous proxy");
        SetAccess(RestoreProxyButton, "Alt+P",
            L10n.T("Restore previous proxy"));
        RestoreProxyButton.Visibility = _app.State.ProxyRecoveryPending
            ? Visibility.Visible : Visibility.Collapsed;
        LogExportButton.Text = L10n.T("Share log");
        SetName(LogExportCard,
            L10n.T("Share log. Addresses and destinations redacted."));
        SetAccess(LogExportCard, "Alt+G",
            L10n.T("Share log. Addresses and destinations redacted."));
        RefreshSectionHeaderNames();
        if (_settingsNoteTransient is not null &&
            DateTime.UtcNow < _settingsNoteUntil)
            SettingsNote.Text = _settingsNoteTransient;
        else if (!_logExportWarned)
            SettingsNote.Text = L10n.T(
                "IPs, destinations and network name are redacted. It still holds config names, countries, timing and error text.");
        if (!_settingsOpen)
        {
            var s = _app.Settings;
            PureBlackToggle.IsChecked = s.PureBlack;
            LanToggle.IsChecked = _app.State.LanOn;
            LanAuthToggle.IsChecked = _app.State.LanAuthenticated;
            LanUserBox.Text = s.LanUser;
            LanPasswordBox.Password = s.LanPassword;
            LanPortBox.Text = s.SocksPort.ToString();
            CloseToTrayToggle.IsChecked = s.CloseToTray;
            TerminalEnvironmentToggle.IsChecked =
                s.TerminalEnvironment;
            AutostartToggle.IsChecked = s.Autostart;
            ConnectOnStartToggle.IsChecked = s.ConnectOnStart;
            KillSwitchToggle.IsChecked = s.KillSwitch;
            AlwaysOnToggle.IsChecked = s.Autostart && s.ConnectOnStart;
            RoutingToggle.IsChecked = s.RoutingEnabled;
            BypassLanToggle.IsChecked = s.BypassLan;
            SplitToggle.IsChecked = s.SplitEnabled;
            SplitBypassToggle.IsChecked = s.SplitBypass;
            SyncSplitSelected(s.SplitProcesses);
            _stagedGeoSource = s.GeoSource;
            BuildGeoSourceRows();
        }
        UpdateLanFieldState();
        UpdateSplitFieldState();
    }

    private string GeoStatusLine()
    {
        var s = _app.Settings;
        var source = L10n.T(s.GeoSource switch
        {
            "Loyalsoldier/v2ray-rules-dat" => "Global (Loyalsoldier)",
            "runetfreedom/russia-v2ray-rules-dat" => "Russia (runetfreedom)",
            _ => "Iran (FDeghy)",
        });
        if (s.GeoUpdatedAtMs <= 0)
            return L10n.T("Downloads at connect. Saved source:") + " " +
                   source + ".";
        var date = DateTimeOffset.FromUnixTimeMilliseconds(s.GeoUpdatedAtMs)
            .ToLocalTime().ToString("d MMM yyyy",
                System.Globalization.CultureInfo.GetCultureInfo(
                    L10n.Language));
        return L10n.T("Updated") + " " + L10n.Counter(date) + ". " +
               L10n.T("Saved source:") + " " + source + ".";
    }

    private async void OnGeoUpdate(object sender, RoutedEventArgs e)
    {
        if (_stagedGeoSource != _app.Settings.GeoSource)
        {
            _geoTransient = L10n.T(
                "Save settings first, then update routing data.");
            _geoTransientUntil = DateTime.UtcNow.AddSeconds(3.5);
            GeoStatusText.Text = _geoTransient;
            ArmTransientTimer();
            return;
        }
        if (_app.Controller is null) return;
        GeoUpdateButton.IsEnabled = false;
        _geoTransient = L10n.T("Updating...");
        _geoTransientUntil = DateTime.MaxValue;
        GeoStatusText.Text = _geoTransient;
        try
        {
            var ok = await _app.Controller.UpdateGeoDataAsync();
            _geoTransient = ok
                ? GeoStatusLine()
                : L10n.T("Update failed. Connect first, then try again.");
            _geoTransientUntil = DateTime.UtcNow.AddSeconds(3.5);
            GeoStatusText.Text = _geoTransient;
            ArmTransientTimer();
        }
        catch
        {
            _geoTransient =
                L10n.T("Update failed. Connect first, then try again.");
            _geoTransientUntil = DateTime.UtcNow.AddSeconds(3.5);
            GeoStatusText.Text = _geoTransient;
            ArmTransientTimer();
        }
        finally { GeoUpdateButton.IsEnabled = true; }
    }

    private void OnSettings(object sender, RoutedEventArgs e)
    {
        var s = _app.Settings;
        _stagedLanguage = L10n.Language;
        _stagedTheme = s.ThemeMode;
        _stagedAccent = Enum.TryParse<Accent>(s.Accent, true, out var a)
            ? a : Accent.Default;
        // Staged from the saved choice, not the live
        // fallback state: a session TUN fallback must not
        // present proxy as the user's setting.
        _stagedMode = s.ConnectionMode;
        _stagedGeoSource = s.GeoSource;
        _stagedManualBypass = s.ManualBypassText;
        _stagedRemoteDnsMode = s.RemoteDnsMode;
        _stagedRemoteDnsCustom = s.RemoteDnsCustom;
        _stagedDomesticDnsMode = s.DomesticDnsMode;
        _stagedDomesticDnsCustom = s.DomesticDnsCustom;
        _remoteDnsOpen = false;
        _domesticDnsOpen = false;
        _dnsTestGeneration++;
        _settingsOpen = true;
        _rendering = true;
        try
        {
            PureBlackToggle.IsChecked = s.PureBlack;
            LanToggle.IsChecked = _app.State.LanOn;
            LanAuthToggle.IsChecked = _app.State.LanAuthenticated;
            LanUserBox.Text = s.LanUser;
            LanPasswordBox.Password = s.LanPassword;
            LanPortBox.Text = s.SocksPort.ToString();
            CloseToTrayToggle.IsChecked = s.CloseToTray;
            TerminalEnvironmentToggle.IsChecked =
                s.TerminalEnvironment;
            AutostartToggle.IsChecked = s.Autostart;
            ConnectOnStartToggle.IsChecked = s.ConnectOnStart;
            KillSwitchToggle.IsChecked = s.KillSwitch;
            AlwaysOnToggle.IsChecked = s.Autostart && s.ConnectOnStart;
            RoutingToggle.IsChecked = s.RoutingEnabled;
            BypassLanToggle.IsChecked = s.BypassLan;
            SplitToggle.IsChecked = s.SplitEnabled;
            SplitBypassToggle.IsChecked = s.SplitBypass;
            SyncSplitSelected(s.SplitProcesses);
            LanPortError.Visibility = Visibility.Collapsed;
            UpdateLanFieldState();
            UpdateSplitFieldState();
            _sectionOpen.Clear();
            _logExportWarned = false;
            foreach (var body in new[] { LanguageBody, AppearanceBody,
                         ModeBody, LanBody, RoutingBody, SplitBody,
                         WindowsBody })
            {
                body.BeginAnimation(FrameworkElement.HeightProperty, null);
                body.BeginAnimation(OpacityProperty, null);
                body.Height = double.NaN;
                body.Opacity = 1;
                body.Visibility = Visibility.Collapsed;
                _collapsingBodies.Remove(body);
            }
            foreach (var chevron in FindTaggedBorders(SettingsSheet, "chevron"))
                if (chevron.RenderTransform is RotateTransform rotate)
                {
                    rotate.BeginAnimation(RotateTransform.AngleProperty, null);
                    rotate.Angle = 0;
                }
            ManualBypassBox.Text = _stagedManualBypass;
            DnsTestLine.Text = "";
            DnsTestButton.IsEnabled = !_dnsTestRunning;
            BuildSettingsRows();
            BuildGeoSourceRows();
            _dnsRowsLanguage = "";
            BuildDnsDropdowns();
            RenderSettingsTexts(DisplayFont());
            // A fresh visit opens on the settings view, never
            // stranded in last visit's picker subpage.
            SwapSettingsContent(picker: false, immediate: true);
            SettingsScroll.ScrollToTop();
        }
        finally { _rendering = false; }
        ShowPanel(SettingsPanel, SettingsSheet, sheet: false);
    }

    private void CloseSettings()
    {
        _settingsOpen = false;
        // A DNS test landing after close never paints the
        // next visit.
        _dnsTestGeneration++;
        SwapSettingsContent(picker: false, immediate: true);
        HidePanel(SettingsPanel, SettingsSheet, sheet: false);
        Render();
    }

    private void OnSettingsClose(object sender, RoutedEventArgs e) =>
        CloseSettings();

    private void OnPureBlackToggle(object sender, RoutedEventArgs e)
    {
        if (_rendering || !_settingsOpen) return;
        BuildSettingsRows();
    }

    // Save-block landing, the LanPortError pattern: the
    // transient note Render cannot overwrite, back to the
    // settings view, Routing and DNS open, field focused.
    private void BlockSettingsSave(string noteKey, TextBox? field)
    {
        _settingsNoteTransient = L10n.T(noteKey);
        _settingsNoteUntil = DateTime.UtcNow.AddSeconds(3.5);
        SwapSettingsContent(picker: false, immediate: true);
        OpenSection("RoutingBody");
        RefreshDnsValidationLines();
        ArmTransientTimer();
        Render();
        if (field is not null)
        {
            field.Focus();
            field.SelectAll();
        }
    }

    private bool BlockDnsSave(string custom, TextBox? field)
    {
        var parsed = DnsPresets.ParseDns(custom);
        if (parsed.Invalid.Count > 0)
        {
            BlockSettingsSave(
                "Fix the invalid DNS lines first.", field);
            return true;
        }
        if (parsed.Servers.Count == 0)
        {
            BlockSettingsSave(
                "Enter at least one DNS server", field);
            return true;
        }
        return false;
    }

    private void OnSettingsSave(object sender, RoutedEventArgs e)
    {
        // Manual bypass, then remote DNS, then domestic DNS
        // block the tick before the port road, Android order.
        // A manual list under a non-custom mode never blocks.
        var bypass = ManualRouting.Parse(_stagedManualBypass);
        if (bypass.Invalid.Count > 0)
        {
            BlockSettingsSave(
                "Fix the invalid manual bypass lines first.",
                ManualBypassBox);
            return;
        }
        if (_stagedRemoteDnsMode == "custom" &&
            BlockDnsSave(_stagedRemoteDnsCustom,
                _remoteDnsBox))
            return;
        if (_stagedDomesticDnsMode == "custom" &&
            BlockDnsSave(_stagedDomesticDnsCustom,
                _domesticDnsBox))
            return;
        var port = _app.Settings.SocksPort;
        // The port serves the local SOCKS road even with LAN
        // sharing off, so a bad value is never silently kept.
        // Persian and Arabic digits typed in the fa UI parse
        // as the number the user meant.
        var portText = new string(LanPortBox.Text.Trim().Select(c =>
            c is >= '\u06F0' and <= '\u06F9' ? (char)('0' + c - '\u06F0') :
            c is >= '\u0660' and <= '\u0669' ? (char)('0' + c - '\u0660') :
            c).ToArray());
        if (!int.TryParse(portText, out port) ||
            port is < 1024 or > 65535 || port is 10819 or 10822)
        {
            LanPortError.Text = L10n.T(
                "Port must be a number from 1024 to 65535, and not 10819 or 10822.");
            LanPortError.Visibility = Visibility.Visible;
            LanPortBox.BorderBrush = Role("Error");
            // Sharing off disables the port field, and a
            // disabled field cannot take focus: enable it
            // before the focus road, or the error stands with
            // nowhere for the user to fix it.
            LanPortBox.IsEnabled = true;
            LanPortBox.Opacity = 1;
            // The error and its field live in the settings
            // view: a save tapped from the picker subpage
            // lands back there, never erroring in the dark.
            SwapSettingsContent(picker: false, immediate: true);
            OpenSection("LanBody");
            LanPortBox.Focus();
            LanPortBox.SelectAll();
            return;
        }
        LanPortError.Visibility = Visibility.Collapsed;
        LanPortBox.ClearValue(Control.BorderBrushProperty);
        var s = _app.Settings;
        var oldAutostart = s.Autostart;
        var oldConnectOnStart = s.ConnectOnStart;
        var lanChanged = s.LanOn != (LanToggle.IsChecked == true) ||
            s.LanAuthenticated != (LanAuthToggle.IsChecked == true) ||
            s.LanUser != LanUserBox.Text.Trim() ||
            s.LanPassword != LanPasswordBox.Password;
        var modeChanged = _stagedMode != s.ConnectionMode;
        var newAutostart = AutostartToggle.IsChecked == true;
        var newConnectOnStart =
            ConnectOnStartToggle.IsChecked == true;
        var autostartChanged = newAutostart != oldAutostart ||
            newConnectOnStart != oldConnectOnStart;
        if (autostartChanged)
        {
            var exe = Environment.ProcessPath ??
                Path.Combine(AppContext.BaseDirectory, "WayOut.exe");
            if (!Autostart.Set(newAutostart, exe,
                    newConnectOnStart))
            {
                // Nothing staged has applied yet: language,
                // theme, mode and every other field still stand
                // as they were, and the panel stays open with
                // the failure note in the transient road Render
                // cannot overwrite.
                _settingsNoteTransient =
                    L10n.T("Settings could not be saved");
                _settingsNoteUntil =
                    DateTime.UtcNow.AddSeconds(3.5);
                SwapSettingsContent(picker: false, immediate: true);
                Render();
                return;
            }
        }
        s.ThemeMode = _stagedTheme;
        s.Accent = _stagedAccent.ToString();
        s.PureBlack = PureBlackToggle.IsChecked == true;
        s.CloseToTray = CloseToTrayToggle.IsChecked == true;
        var terminalEnvironment =
            TerminalEnvironmentToggle.IsChecked == true;
        s.Autostart = newAutostart;
        s.ConnectOnStart = newConnectOnStart;
        s.LanUser = LanUserBox.Text.Trim();
        s.LanPassword = LanPasswordBox.Password;
        s.SocksPort = port;
        s.KillSwitch = KillSwitchToggle.IsChecked == true;
        s.RoutingEnabled = RoutingToggle.IsChecked == true;
        s.BypassLan = BypassLanToggle.IsChecked == true;
        s.GeoSource = _stagedGeoSource;
        s.ManualBypassText = _stagedManualBypass;
        s.RemoteDnsMode = _stagedRemoteDnsMode;
        s.RemoteDnsCustom = _stagedRemoteDnsCustom;
        s.DomesticDnsMode = _stagedDomesticDnsMode;
        s.DomesticDnsCustom = _stagedDomesticDnsCustom;
        s.SplitEnabled = SplitToggle.IsChecked == true;
        s.SplitBypass = SplitBypassToggle.IsChecked == true;
        s.SplitProcesses = _splitSelected
            .OrderBy(name => name, StringComparer.OrdinalIgnoreCase)
            .ToList();
        s.Validate();
        SyncSplitSelected(s.SplitProcesses);
        L10n.Save(_stagedLanguage, saved => s.Language = saved);
        if (!_app.SaveSettings())
        {
            // Autostart may already stand in Task Scheduler while
            // the settings file refused: roll the task back to
            // the saved shape, keep the panel open, and say so
            // in the transient note Render cannot overwrite.
            // Theme, terminal, mode and LAN side effects have
            // not fired yet, so nothing else needs undoing.
            if (autostartChanged)
            {
                var exe = Environment.ProcessPath ??
                    Path.Combine(AppContext.BaseDirectory,
                        "WayOut.exe");
                Autostart.Set(oldAutostart, exe,
                    oldConnectOnStart);
                s.Autostart = oldAutostart;
                s.ConnectOnStart = oldConnectOnStart;
            }
            _settingsNoteTransient =
                L10n.T("Settings could not be saved");
            _settingsNoteUntil =
                DateTime.UtcNow.AddSeconds(3.5);
            SwapSettingsContent(picker: false, immediate: true);
            Render();
            return;
        }
        _app.ApplyTheme();
        if (_app.Controller is not null)
            _ = _app.Controller.SetTerminalEnvironmentAsync(
                terminalEnvironment);
        else s.TerminalEnvironment = terminalEnvironment;
        if (modeChanged) _app.Intents.SetMode(_stagedMode);
        if (lanChanged && _app.Controller is not null)
            _ = _app.Controller.SetLanAsync(
                LanToggle.IsChecked == true,
                LanAuthToggle.IsChecked == true);
        _settingsOpen = false;
        SwapSettingsContent(picker: false, immediate: true);
        HidePanel(SettingsPanel, SettingsSheet, sheet: false);
        Render();
        _app.Tray?.SetState(_app.State.State, _app.State.Mode,
            causedByUser: true, _app.Palette);
    }

    private void OnSection(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string name }) return;
        OpenSection(_sectionOpen.GetValueOrDefault(name) ? "" : name);
    }

    private static readonly Dictionary<string, string>
        SectionAccessKeys = new()
        {
            ["LanguageBody"] = "Alt+L",
            ["AppearanceBody"] = "Alt+A",
            ["ModeBody"] = "Alt+M",
            ["LanBody"] = "Alt+N",
            ["RoutingBody"] = "Alt+R",
            ["SplitBody"] = "Alt+T",
            ["WindowsBody"] = "Alt+W",
        };

    private void RefreshSectionHeaderNames()
    {
        foreach (var section in FindSectionButtons(SettingsSheet))
        {
            if (section.Tag is not string tag) continue;
            var title = tag switch
            {
                "LanguageBody" => LanguageSectionTitle.Text,
                "AppearanceBody" => AppearanceSectionTitle.Text,
                "ModeBody" => ModeTitle.Text,
                "LanBody" => LanSectionTitle.Text,
                "RoutingBody" => RoutingSectionTitle.Text,
                "SplitBody" => SplitSectionTitle.Text,
                "WindowsBody" => WindowsSectionTitle.Text,
                _ => "",
            };
            if (title.Length == 0) continue;
            var open = _sectionOpen.GetValueOrDefault(tag);
            SetName(section, title + ExpandedSuffix(open));
            if (SectionAccessKeys.TryGetValue(tag, out var access))
                SetAccess(section, access, title);
        }
    }

    private void OpenSection(string openName)
    {
        foreach (var body in new[] { LanguageBody, AppearanceBody,
                     ModeBody, LanBody, RoutingBody, SplitBody,
                     WindowsBody })
        {
            var open = body.Name == openName;
            var wasOpen = _sectionOpen.GetValueOrDefault(body.Name);
            _sectionOpen[body.Name] = open;
            if (open == wasOpen && body.Visibility ==
                (open ? Visibility.Visible : Visibility.Collapsed))
                continue;
            if (!open && Keyboard.FocusedElement is
                    DependencyObject focused &&
                IsDescendantOf(focused, body))
            {
                // Focus never rides a collapsing body into the
                // clipped dark; it lands on the section header.
                FindSectionButtons(SettingsSheet)
                    .FirstOrDefault(section =>
                        section.Tag is string tag &&
                        tag == body.Name)?.Focus();
            }
            AnimateSubmenuBody(body, open,
                Math.Max(200, SettingsSheet.ActualWidth - 92));
        }
        foreach (var section in FindSectionButtons(SettingsSheet))
        {
            var open = section.Tag is string tag &&
                _sectionOpen.GetValueOrDefault(tag);
            foreach (var chevron in FindTaggedBorders(section, "chevron"))
                if (chevron.RenderTransform is RotateTransform rotate)
                {
                    var target = open ? 180 : 0;
                    if (ReducedMotion) rotate.Angle = target;
                    else rotate.BeginAnimation(
                        RotateTransform.AngleProperty,
                        new DoubleAnimation(rotate.Angle, target, Motion)
                        { EasingFunction = EmphasizedEasing.Instance });
                }
        }
        RefreshSectionHeaderNames();
    }

    private static bool IsDescendantOf(DependencyObject node,
        DependencyObject ancestor)
    {
        for (DependencyObject? current = node; current is not null;
             current = LogicalTreeHelper.GetParent(current) ??
                 VisualTreeHelper.GetParent(current))
            if (ReferenceEquals(current, ancestor)) return true;
        return false;
    }

    // One submenu road for Settings sections and the country
    // sheet bodies: real height plus fade over the shared
    // 450 ms emphasized motion, instant under reduced motion.
    // A collapsing body leaves the tab order at once, while it
    // is still visibly shrinking.
    private void AnimateSubmenuBody(StackPanel body, bool open,
        double measureWidth, Action? completed = null,
        IEasingFunction? easing = null)
    {
        var generation = _sectionGeneration.GetValueOrDefault(body) + 1;
        _sectionGeneration[body] = generation;
        body.BeginAnimation(FrameworkElement.HeightProperty, null);
        body.BeginAnimation(OpacityProperty, null);
        if (open) _collapsingBodies.Remove(body);
        else _collapsingBodies.Add(body);
        if (ReducedMotion)
        {
            body.Height = double.NaN;
            body.Opacity = 1;
            body.Visibility = open
                ? Visibility.Visible : Visibility.Collapsed;
            _collapsingBodies.Remove(body);
            completed?.Invoke();
            return;
        }
        var current = body.Visibility == Visibility.Visible
            ? body.ActualHeight : 0;
        body.Visibility = Visibility.Visible;
        body.Height = double.NaN;
        body.Measure(new Size(measureWidth, double.PositiveInfinity));
        var target = open
            ? Math.Max(0, body.DesiredSize.Height -
                body.Margin.Top - body.Margin.Bottom) : 0;
        body.Height = current;
        // Interrupted mid-fade, opacity continues from where it
        // stands instead of snapping to an end first.
        if (current <= 0) body.Opacity = open ? 0 : 1;
        var height = new DoubleAnimation(current, target, Motion)
            { EasingFunction = easing ?? EmphasizedEasing.Instance };
        height.Completed += (_, _) =>
        {
            if (_sectionGeneration.GetValueOrDefault(body) != generation)
                return;
            body.Height = double.NaN;
            body.Opacity = 1;
            body.Visibility = open
                ? Visibility.Visible : Visibility.Collapsed;
            _collapsingBodies.Remove(body);
            completed?.Invoke();
        };
        body.BeginAnimation(FrameworkElement.HeightProperty, height);
        body.BeginAnimation(OpacityProperty,
            new DoubleAnimation(body.Opacity, open ? 1 : 0, Motion)
            { EasingFunction = easing ?? EmphasizedEasing.Instance });
    }

    private static IEnumerable<Button> FindSectionButtons(
        DependencyObject root)
    {
        foreach (var item in LogicalTreeHelper.GetChildren(root))
        {
            if (item is not DependencyObject child) continue;
            if (child is Button { Tag: string } button)
                yield return button;
            foreach (var nested in FindSectionButtons(child))
                yield return nested;
        }
    }

    private void OnSplitChanged(object sender, RoutedEventArgs e)
    {
        // Staged inside Settings; the tick saves both switches.
        UpdateSplitFieldState();
    }

    // Android split section order and state: split switch,
    // bypass switch, the note that flips with bypass, then
    // the Apps row into the picker subpage. Split off dims
    // and disables bypass and Apps, exactly the Android
    // bypassRow and appsRow road; the picker controls dim
    // with it, the Back row never does, so the way back to
    // settings is never a dead control.
    private void UpdateSplitFieldState()
    {
        var split = SplitToggle.IsChecked == true;
        var bypass = SplitBypassToggle.IsChecked == true;
        SplitNoteText.Text = L10n.T(bypass
            ? "Selected apps skip WayOut and use your network directly."
            : "Only selected apps use WayOut. Others use your network directly.");
        var dim = split ? 1 : 0.45;
        SplitBypassToggle.IsEnabled = split;
        SplitBypassToggle.Opacity = dim;
        SplitNoteText.Opacity = dim;
        SplitAppsButton.IsEnabled = split;
        SplitAppsButton.Opacity = dim;
        SplitSearchBox.IsEnabled = split;
        SplitSearchBox.Opacity = dim;
        SplitRows.IsEnabled = split;
        // Rows dim once through their disabled template;
        // dimming the rows ancestor too compounded to 0.20
        // against Android 0.45.
        SplitRows.Opacity = 1;
        SplitShowMoreButton.IsEnabled = split;
        SplitShowMoreButton.Opacity = dim;
        SplitAddAppButton.IsEnabled = split;
        SplitAddAppButton.Opacity = dim;
        if (split) EnsureSplitEntries();
    }

    private void SyncSplitSelected(IEnumerable<string> processes)
    {
        _splitSelected.Clear();
        foreach (var name in processes) _splitSelected.Add(name);
        UpdateSplitAppsState();
        if (_splitEntries is not null) BuildSplitRows();
    }

    private void UpdateSplitAppsState()
    {
        SplitAppsState.Text = L10n.T(_splitSelected.Count == 0
            ? "No apps selected"
            : $"{_splitSelected.Count} selected");
        SetName(SplitAppsButton,
            L10n.T("Apps") + ", " + SplitAppsState.Text);
    }

    // Android swapContent exact in shape: the settings panel
    // stays put, its content swaps between the settings view
    // and the app picker with one standard motion in total,
    // half fading the old content out and half the new in,
    // the scroll back at the top. The staged set, the search
    // query and every other staged value ride through both
    // ways untouched; only the header tick saves, the X and
    // Esc discard the whole panel, picker included. A swap
    // asked mid-fade reverses from where the fade stands.
    private void SwapSettingsContent(bool picker, bool immediate = false)
    {
        _splitPickerOpen = picker;
        var generation = ++_settingsSwapGeneration;
        var next = picker ? SplitPickerContent : SettingsContent;
        var current = SettingsContent.Visibility == Visibility.Visible
            ? SettingsContent : SplitPickerContent;
        void Land()
        {
            if (generation != _settingsSwapGeneration) return;
            SettingsContent.BeginAnimation(OpacityProperty, null);
            SplitPickerContent.BeginAnimation(OpacityProperty, null);
            SettingsContent.Opacity = 1;
            SplitPickerContent.Opacity = 1;
            SettingsContent.Visibility = picker
                ? Visibility.Collapsed : Visibility.Visible;
            SplitPickerContent.Visibility = picker
                ? Visibility.Visible : Visibility.Collapsed;
            SettingsScroll.ScrollToTop();
            // Focus lands on the row that owns the swap, never
            // inside a collapsed section body.
            if (_settingsOpen && picker) SplitBackButton.Focus();
            else if (_settingsOpen &&
                     SplitBody.Visibility == Visibility.Visible)
                SplitAppsButton.Focus();
        }
        if (immediate || ReducedMotion || current == next)
        {
            Land();
            return;
        }
        var half = new Duration(
            TimeSpan.FromMilliseconds(
                Motion.TimeSpan.TotalMilliseconds / 2));
        var fadeOut = new DoubleAnimation(current.Opacity, 0, half)
            { EasingFunction = EmphasizedEasing.Instance };
        fadeOut.Completed += (_, _) =>
        {
            if (generation != _settingsSwapGeneration) return;
            current.Visibility = Visibility.Collapsed;
            current.Opacity = 1;
            next.Opacity = 0;
            next.Visibility = Visibility.Visible;
            SettingsScroll.ScrollToTop();
            var fadeIn = new DoubleAnimation(0, 1, half)
                { EasingFunction = EmphasizedEasing.Instance };
            fadeIn.Completed += (_, _) => Land();
            next.BeginAnimation(OpacityProperty, fadeIn);
        };
        current.BeginAnimation(OpacityProperty, fadeOut);
    }

    private void OnSplitApps(object sender, RoutedEventArgs e)
    {
        if (_splitPickerOpen || SplitToggle.IsChecked != true)
            return;
        UpdateSplitAppsState();
        SwapSettingsContent(picker: true);
    }

    private void OnSplitBack(object sender, RoutedEventArgs e)
    {
        if (!_splitPickerOpen) return;
        // Android back row: returns keeping the staged
        // selection, it does not save it.
        UpdateSplitAppsState();
        SwapSettingsContent(picker: false);
    }

    // Loaded once per settings visit off the UI thread,
    // Android cachedApps road; the section opening is the
    // first need, never app startup.
    private void EnsureSplitEntries()
    {
        if (_splitEntries is not null || _splitLoading) return;
        _splitLoading = true;
        BuildSplitRows();
        var selected = _splitSelected.ToList();
        _ = Task.Run(() => SplitProcesses.Load(selected))
            .ContinueWith(task =>
            {
                _splitLoading = false;
                if (task.IsCompletedSuccessfully)
                {
                    _splitEntries = task.Result;
                    BuildSplitRows();
                }
            }, TaskScheduler.FromCurrentSynchronizationContext());
    }

    private void OnSplitSearchChanged(
        object sender, TextChangedEventArgs e)
    {
        SplitSearchHint.Visibility = SplitSearchBox.Text.Length == 0
            ? Visibility.Visible : Visibility.Collapsed;
        _splitShown = 50;
        BuildSplitRows();
    }

    private void OnSplitShowMore(object sender, RoutedEventArgs e)
    {
        _splitShown += 50;
        BuildSplitRows();
    }

    // Add-app browse: the founded OpenFileDialog road, exe
    // only, multi-select. A picked program joins the entry
    // list and the staged set at once, label from the file
    // name, so it is visible and checked immediately; the
    // settings tick still owns saving. Reserved names (WayOut
    // and its cores) refuse through the same validation the
    // routing builders run, and the staged set keeps the
    // 512-entry cap settings enforce.
    private void OnSplitAddApp(object sender, RoutedEventArgs e)
    {
        var dialogue = new Microsoft.Win32.OpenFileDialog
        {
            Title = L10n.T("Add app"),
            Filter = L10n.T("Programs") + " (*.exe)|*.exe",
            Multiselect = true,
            CheckFileExists = true,
            CheckPathExists = true,
            InitialDirectory = Environment.GetFolderPath(
                Environment.SpecialFolder.ProgramFiles),
        };
        if (dialogue.ShowDialog(this) != true) return;
        _splitEntries ??= new List<SplitProcessEntry>();
        foreach (var path in dialogue.FileNames.Take(64))
        {
            if (_splitSelected.Count >= 512) break;
            try
            {
                WayOut.Engine.RoutingRules
                    .ValidateSplitProcesses([path]);
            }
            catch (WayOut.Engine.RoutingRulesException)
            {
                continue;
            }
            var name = System.IO.Path.GetFileName(path);
            if (_splitEntries.All(entry =>
                    !string.Equals(entry.ExePath, path,
                        StringComparison.OrdinalIgnoreCase)))
            {
                _splitEntries.Add(new SplitProcessEntry(
                    name,
                    System.IO.Path
                        .GetFileNameWithoutExtension(path),
                    path, SplitProcesses.IsSystemPath(path)));
            }
            _splitSelected.Add(path);
        }
        UpdateSplitAppsState();
        BuildSplitRows();
    }

    // Android appRow shape: 46 icon, label over process name,
    // check at the end, whole row toggles the staged set.
    // Rows page at 50, Show more appends the next page count.
    private void BuildSplitRows()
    {
        SplitRows.Children.Clear();
        if (_splitEntries is null)
        {
            SplitRows.Children.Add(new TextBlock
            {
                Text = L10n.T("Loading apps"),
                FontSize = 14,
                Margin = new Thickness(0, 9.2, 0, 0),
            });
            SplitShowMoreButton.Visibility = Visibility.Collapsed;
            return;
        }
        var matching = SplitProcesses.Filter(
            SplitProcesses.Sort(_splitEntries, _splitSelected),
            SplitSearchBox.Text);
        if (matching.Count == 0)
        {
            SplitRows.Children.Add(new TextBlock
            {
                Text = L10n.T("No apps match"),
                FontSize = 14,
                Margin = new Thickness(0, 9.2, 0, 0),
            });
            SplitShowMoreButton.Visibility = Visibility.Collapsed;
            return;
        }
        // Same-named rows carry their path as the subtitle,
        // the only honest difference between them; a lone
        // row keeps the Android label over process name.
        var duplicateNames = matching
            .GroupBy(entry => entry.ProcessName,
                StringComparer.OrdinalIgnoreCase)
            .Where(group => group.Count() > 1)
            .Select(group => group.Key)
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        foreach (var entry in matching.Take(_splitShown))
        {
            var picked = entry.IsSelected(_splitSelected);
            var grid = new Grid();
            grid.ColumnDefinitions.Add(
                new ColumnDefinition { Width = new GridLength(46) });
            grid.ColumnDefinitions.Add(new ColumnDefinition
                { Width = new GridLength(1, GridUnitType.Star) });
            grid.ColumnDefinitions.Add(
                new ColumnDefinition { Width = GridLength.Auto });
            // Android appRow icon: dp40 at tablet scale, chip
            // radius clip, texts paddingStart dp16 logical.
            var iconSource = SplitIconOf(entry.ExePath);
            var icon = new Border
            {
                Width = 46,
                Height = 46,
                CornerRadius = new CornerRadius(9.2),
                VerticalAlignment = VerticalAlignment.Center,
                Background = iconSource is null ? null
                    : new ImageBrush(iconSource)
                    { Stretch = Stretch.Fill },
            };
            MarkDecor(icon);
            grid.Children.Add(icon);
            var texts = new StackPanel
            {
                Margin = new Thickness(18.4, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Center,
            };
            texts.Children.Add(new TextBlock
            {
                Text = entry.Label,
                FontSize = 16,
                TextTrimming = TextTrimming.CharacterEllipsis,
            });
            var subtitle = duplicateNames.Contains(
                    entry.ProcessName)
                && entry.ExePath is { Length: > 0 }
                    ? entry.ExePath
                    : entry.ProcessName;
            var sub = new TextBlock
            {
                Text = subtitle,
                FontSize = 12,
                TextTrimming = TextTrimming.CharacterEllipsis,
            };
            sub.SetResourceReference(
                TextBlock.ForegroundProperty, "OnSurfaceVariant");
            texts.Children.Add(sub);
            Grid.SetColumn(texts, 1);
            grid.Children.Add(texts);
            var check = new TextBlock
            {
                Text = picked ? "\u2713" : "",
                FontSize = 16,
                FontFamily = DisplayFont(),
                VerticalAlignment = VerticalAlignment.Center,
            };
            check.SetResourceReference(
                TextBlock.ForegroundProperty, "Primary");
            Grid.SetColumn(check, 2);
            grid.Children.Add(check);
            var row = new Button
            {
                Content = grid,
                Tag = entry.ProcessName,
                MinHeight = 55.2,
                Padding = new Thickness(9.2, 11.5, 9.2, 11.5),
                HorizontalContentAlignment =
                    HorizontalAlignment.Stretch,
            };
            if (TryFindResource("RowButton") is Style style)
                row.Style = style;
            SetName(row, entry.Label + ", " + subtitle + L10n.T(
                picked ? ", selected" : ", not selected"));
            var captured = entry;
            row.Click += (_, _) =>
            {
                // Set algebra in SplitProcesses: unpicking a
                // row picked through a legacy bare name
                // converts that pick to the other same-named
                // identities, never unpick-all in silence.
                SplitProcesses.ToggleSelected(
                    _splitSelected, captured,
                    _splitEntries ?? matching);
                UpdateSplitAppsState();
                BuildSplitRows();
                // The rebuild replaces the row: focus returns
                // to its successor, never dropped to nowhere
                // for a keyboard pick.
                foreach (var child in SplitRows.Children)
                    if (child is Button successor &&
                        Equals(successor.Tag, captured.ProcessName))
                    {
                        successor.Focus();
                        break;
                    }
            };
            SplitRows.Children.Add(row);
        }
        var remaining = matching.Count - _splitShown;
        SplitShowMoreButton.Visibility = remaining > 0
            ? Visibility.Visible : Visibility.Collapsed;
        if (remaining > 0)
        {
            SplitShowMoreButton.Content =
                L10n.T($"Show more apps ({remaining} more)");
            SetName(SplitShowMoreButton, L10n.T("Show more apps"));
        }
    }

    private static readonly Dictionary<string, ImageSource?>
        SplitIconCache = new(StringComparer.OrdinalIgnoreCase);

    private static ImageSource? SplitIconOf(string? exePath)
    {
        if (exePath is null) return null;
        if (SplitIconCache.TryGetValue(exePath, out var cached))
            return cached;
        ImageSource? source = null;
        try
        {
            using var icon = System.Drawing.Icon
                .ExtractAssociatedIcon(exePath);
            if (icon is not null)
            {
                source = System.Windows.Interop.Imaging
                    .CreateBitmapSourceFromHIcon(
                        icon.Handle, Int32Rect.Empty,
                        System.Windows.Media.Imaging
                            .BitmapSizeOptions.FromEmptyOptions());
                source.Freeze();
            }
        }
        catch (Exception ex) when (ex is
            System.ComponentModel.Win32Exception
            or System.IO.IOException
            or ArgumentException)
        {
        }
        SplitIconCache[exePath] = source;
        return source;
    }

    private void OnLanChanged(object sender, RoutedEventArgs e)
    {
        // Staged inside Settings; the tick applies it. Outside
        // Settings there is no LAN toggle surface. The credential
        // fields follow the auth toggle at once, Android
        // markLanAuthFields.
        UpdateLanFieldState();
    }

    private void OnLanHintChanged(object sender, RoutedEventArgs e) =>
        UpdateLanHints();

    private void UpdateLanHints()
    {
        LanUserHint.Visibility = LanUserBox.Text.Length == 0
            ? Visibility.Visible : Visibility.Collapsed;
        LanPasswordHint.Visibility = LanPasswordBox.Password.Length == 0
            ? Visibility.Visible : Visibility.Collapsed;
    }

    private void UpdateLanFieldState()
    {
        // Android markLanAuthFields exact: only the auth switch
        // disables the credential fields, alpha 0.45, hints dim
        // with their fields. Sharing off leaves auth,
        // credentials and port editable, so they can be set
        // before sharing turns on.
        var auth = LanAuthToggle.IsChecked == true;
        LanUserBox.IsEnabled = auth;
        LanPasswordBox.IsEnabled = auth;
        LanUserBox.Opacity = auth ? 1 : 0.45;
        LanPasswordBox.Opacity = auth ? 1 : 0.45;
        LanUserHint.Opacity = auth ? 1 : 0.45;
        LanPasswordHint.Opacity = auth ? 1 : 0.45;
    }

    private void OnLanPortChanged(object sender, TextChangedEventArgs e)
    {
        LanPortError.Visibility = Visibility.Collapsed;
        LanPortBox.ClearValue(Control.BorderBrushProperty);
    }

    // Always-on is the pair, live in both directions: checking
    // it checks Start on login and Connect on start, unchecking
    // it unchecks both, and either Windows toggle re-derives it.
    // Save then reads the two real settings only.
    private void OnAlwaysOnChanged(object sender, RoutedEventArgs e)
    {
        if (_rendering || !_settingsOpen) return;
        var on = AlwaysOnToggle.IsChecked == true;
        _rendering = true;
        try
        {
            AutostartToggle.IsChecked = on;
            ConnectOnStartToggle.IsChecked = on;
        }
        finally { _rendering = false; }
    }

    private void OnAutostartChanged(object sender, RoutedEventArgs e)
    {
        if (_rendering || !_settingsOpen) return;
        _rendering = true;
        try
        {
            AlwaysOnToggle.IsChecked =
                AutostartToggle.IsChecked == true &&
                ConnectOnStartToggle.IsChecked == true;
        }
        finally { _rendering = false; }
    }

    // ---- share panel ----
    private string ShareUri()
    {
        // Android lanShareUri exact, PattNG SocksFmt shape:
        // socks:// plus base64 of user:pass (bare colon with no
        // credentials) as userinfo, host, port, WayOut remark.
        var state = _app.State;
        var host = state.LanOn ? state.LanBind : "127.0.0.1";
        var user = state.LanUser.Trim();
        var pass = state.LanPassword.Trim();
        var pair = state.LanOn && state.LanAuthenticated &&
            user.Length > 0 && pass.Length > 0
            ? $"{user}:{pass}" : ":";
        var userInfo = Convert.ToBase64String(
            System.Text.Encoding.UTF8.GetBytes(pair)).TrimEnd('=');
        return $"socks://{Uri.EscapeDataString(userInfo)}" +
            $"@{host}:{state.SocksPort}#WayOut";
    }

    // Android share panel exact: the address stands on
    // sharing plus a real local address alone, never on
    // Connected. Phase only chooses the status line under
    // the guide, so a disconnected panel still shows the QR
    // and address with Connect first wording.
    private static bool SharingReady(AppState state) =>
        state.LanOn && !state.LanGuestFailed &&
        System.Net.IPAddress.TryParse(state.LanBind, out var bind) &&
        !System.Net.IPAddress.IsLoopback(bind) &&
        !bind.Equals(System.Net.IPAddress.Any) &&
        !bind.Equals(System.Net.IPAddress.IPv6Any);

    private void RenderShare(AppState state)
    {
        SetName(ShareScroll, L10n.T("Share proxy"));
        SetName(ShareCloseButton, L10n.T("Close"));
        SetAccess(ShareCloseButton, "Alt+X", L10n.T("Close"));
        SetName(ShareQrBorder,
            L10n.T("QR code for the local network proxy"));
        SetName(LanText, L10n.T("Share proxy"));
        SetName(ShareUriText, L10n.T("Share proxy"));
        LanTitle.Text = L10n.T("Share proxy");
        LanTitle.FontFamily = DisplayFont();
        // Sharing off, the panel is the enable option first
        // and the plain message under it, nothing else: no
        // QR, no address, no credentials until the user turns
        // sharing on. The enable road is the same SetLanAsync
        // the Settings toggle saves through, auth choice kept.
        ShareEnableButton.Visibility = state.LanOn
            ? Visibility.Collapsed : Visibility.Visible;
        ShareEnableButton.Content =
            L10n.T("Share on local network");
        ShareEnableButton.IsEnabled = !_shareEnabling;
        SetName(ShareEnableButton,
            L10n.T("Share on local network"));
        SetAccess(ShareEnableButton, "Alt+N",
            L10n.T("Share on local network"));
        ShareEnableButton.Margin =
            new Thickness(0, ClientHeight * 0.014, 0, 0);
        // Android guide card topMarginParams pctH 0.014; with
        // the enable option standing first, the message card
        // follows it at the panel gap instead.
        ShareGuideCard.Margin = state.LanOn
            ? new Thickness(0, ClientHeight * 0.014, 0, 0)
            : new Thickness(0, 9.2, 0, 0);
        ShareStatusText.FontFamily = SemiDisplayFont();
        var sharing = SharingReady(state);
        ShareGuideText.Text = !state.LanOn
            ? L10n.T("Sharing is off.\nTurn on Share on local network to let other devices use this proxy.")
            : state.LanGuestFailed
                ? L10n.T("Sharing could not start on this network.\nAnother app may be using the port, or the address is gone. Turn sharing off and on to try again.")
                : !sharing
                    ? L10n.T("No local network found.\nJoin Wi-Fi or start your hotspot, then reopen this panel.")
                    : state.LanHotspot
                        ? L10n.T("1. Join this computer's hotspot.\n2. Scan the QR with a proxy app.\n3. Connect in that app.")
                        : L10n.T("1. Join the same Wi-Fi as this computer.\n2. Scan the QR with a proxy app.\n3. Connect in that app.");
        ShareStatusText.Text = _shareTransient is not null &&
                state.LanOn &&
                DateTime.UtcNow < _shareTransientUntil
            ? _shareTransient
            : !sharing ? ""
            : L10n.T(state.State switch
            {
                ConnectionState.Connected => "Ready to scan.",
                ConnectionState.Disconnected or
                    ConnectionState.Error =>
                    "WayOut is not connected. Connect first, then scan.",
                _ =>
                    "WayOut is connecting. Wait for Connected, then scan.",
            });
        ShareStatusText.Visibility = ShareStatusText.Text.Length > 0
            ? Visibility.Visible : Visibility.Collapsed;
        ShareStatusText.Foreground =
            state.State == ConnectionState.Connected && sharing
                ? Role("Primary") : Role("OnSurfaceVariant");
        LanText.Visibility = sharing
            ? Visibility.Visible : Visibility.Collapsed;
        ShareUriText.Visibility = LanText.Visibility;
        ShareCopyButton.Visibility = LanText.Visibility;
        // Android address line exact: plain ip:port, monospace,
        // onSurface. Credentials ride the URI line below, the
        // same road Android takes.
        LanText.Text = !sharing ? ""
            : (state.LanHotspot
                ? L10n.T("Hotspot gateway ") : "") +
              $"{state.LanBind}:{state.SocksPort}";
        LanText.Foreground = Role("OnSurface");
        ShareUriText.Text = sharing ? ShareUri() : "";
        RenderShareQr(state);
        ShareCopyButton.Content = L10n.T("Copy address");
        SetAccess(ShareCopyButton, "Alt+C",
            L10n.T("Copy address"));
    }

    // Android share QR road: encoding runs off the UI thread,
    // the note under the white square says Making QR code
    // while it runs, lands gone on success, and a failure
    // says so instead of leaving a blank square. The same
    // payload reuses the cached code, repainted at the shown
    // size on resize with no second encode and no flicker.
    private void RenderShareQr(AppState state)
    {
        var payload = SharingReady(state) ? ShareUri() : "";
        ShareQrBorder.Visibility = payload.Length > 0
            ? Visibility.Visible : Visibility.Collapsed;
        // Android QR size exact: min(pctW 0.62, pctH 0.32)
        // uncapped, top margin pctH 0.018, dp8 padding inside
        // the white Chip-radius square.
        var qrSize = Math.Min(ClientWidth * 0.62,
            ClientHeight * 0.32);
        ShareQrBorder.Width = qrSize;
        ShareQrBorder.Height = qrSize;
        ShareQrBorder.Margin =
            new Thickness(0, ClientHeight * 0.018, 0, 0);
        var canvasSize = Math.Max(0, qrSize - 18.4);
        var resized = Math.Abs(ShareQrCanvas.Width - canvasSize) > 1;
        ShareQrCanvas.Width = canvasSize;
        ShareQrCanvas.Height = canvasSize;
        void ShowQrStatus(string text)
        {
            ShareQrStatusText.Text = text;
            ShareQrStatusText.Visibility = text.Length > 0
                ? Visibility.Visible : Visibility.Collapsed;
        }
        if (payload.Length == 0)
        {
            if (_shareQrPayload.Length > 0 ||
                _shareQrEncoding is not null)
                _shareQrGeneration++;
            _shareQrPayload = "";
            _shareQrCode = null;
            _shareQrEncoding = null;
            ShareQrCanvas.Children.Clear();
            ShowQrStatus("");
            return;
        }
        if (payload == _shareQrPayload && !resized)
        {
            // Status words follow the live language even while
            // the encode itself is still running.
            if (_shareQrEncoding == payload)
                ShowQrStatus(L10n.T("Making QR code"));
            else if (_shareQrCode is null)
                ShowQrStatus(L10n.T(
                    "QR code could not be made. Use the address below."));
            else ShowQrStatus("");
            return;
        }
        if (payload == _shareQrPayload &&
            _shareQrEncoding == payload)
        {
            // Resize mid-encode: the landing paint reads the
            // canvas size then standing, no second encode.
            ShowQrStatus(L10n.T("Making QR code"));
            return;
        }
        if (payload == _shareQrPayload && _shareQrCode is not null)
        {
            PaintShareQr(_shareQrCode, canvasSize);
            ShowQrStatus("");
            return;
        }
        _shareQrPayload = payload;
        _shareQrCode = null;
        _shareQrEncoding = payload;
        ShareQrCanvas.Children.Clear();
        ShowQrStatus(L10n.T("Making QR code"));
        var generation = ++_shareQrGeneration;
        _ = Task.Run(() =>
            {
                try
                {
                    return QrCodeEncoder.Encode(
                        payload, QrEccLevel.Medium);
                }
                catch { return (QrCode?)null; }
            })
            .ContinueWith(task =>
            {
                if (generation != _shareQrGeneration ||
                    payload != _shareQrPayload)
                    return;
                _shareQrEncoding = null;
                if (task.Result is { } qr)
                {
                    _shareQrCode = qr;
                    PaintShareQr(qr, ShareQrCanvas.Width);
                    ShowQrStatus("");
                }
                else
                {
                    ShareQrCanvas.Children.Clear();
                    ShowQrStatus(L10n.T(
                        "QR code could not be made. Use the address below."));
                }
            }, TaskScheduler.FromCurrentSynchronizationContext());
    }

    private void PaintShareQr(QrCode qr, double canvasSize) =>
        PaintQr(ShareQrCanvas, qr, canvasSize);

    // One QR painter for share and donation alike: four
    // module quiet zone inside the canvas, dark modules as
    // rectangles with a half pixel overlap so no hairline
    // seam can open between neighbours at any scale.
    private static void PaintQr(
        Canvas canvas, QrCode qr, double canvasSize)
    {
        canvas.Children.Clear();
        var modules = qr.Size + 8;
        var cell = canvasSize / modules;
        for (var y = 0; y < qr.Size; y++)
        for (var x = 0; x < qr.Size; x++)
        {
            if (!qr.IsDark(x, y)) continue;
            var rect = new System.Windows.Shapes.Rectangle
            {
                Width = cell + 0.5,
                Height = cell + 0.5,
                Fill = Brushes.Black,
            };
            Canvas.SetLeft(rect, (x + 4) * cell);
            Canvas.SetTop(rect, (y + 4) * cell);
            canvas.Children.Add(rect);
        }
    }

    private void OnShare(object sender, RoutedEventArgs e)
    {
        // Reopen-the-panel guide made true: re-read the
        // adapters before rendering, Android panel road.
        _app.Controller?.RefreshLanBindForPanel();
        RenderShare(_app.State);
        ShowPanel(SharePanel, ShareSheet, sheet: false);
    }

    private void OnShareClose(object sender, RoutedEventArgs e) =>
        HidePanel(SharePanel, ShareSheet, sheet: false);

    // The disabled panel's one option: turn sharing on here,
    // through the same controller road the Settings toggle
    // saves through, keeping the saved auth choice (on by
    // default). The panel re-renders from state when the
    // apply settles, success, revert and cancel alike, so a
    // failed enable returns to message plus enable, never a
    // QR for a guest road that does not stand.
    private async void OnShareEnable(object sender,
        RoutedEventArgs e)
    {
        if (_shareEnabling || _app.State.LanOn) return;
        _shareEnabling = true;
        RenderShare(_app.State);
        try
        {
            if (_app.Controller is not null)
                await _app.Controller.SetLanAsync(true,
                    _app.Settings.LanAuthenticated);
            else
            {
                _app.Settings.LanOn = true;
                _app.SaveSettings();
                _app.State.LanOn = true;
            }
        }
        finally
        {
            _shareEnabling = false;
            if (SharePanel.Visibility == Visibility.Visible)
                RenderShare(_app.State);
        }
    }

    private void OnShareCopy(object sender, RoutedEventArgs e)
    {
        if (!SharingReady(_app.State)) return;
        _shareTransient = TryCopy(ShareUri())
            ? L10n.T("Copied") + "." : L10n.T("Failed");
        _shareTransientUntil = DateTime.UtcNow.AddSeconds(3.5);
        ShareStatusText.Text = _shareTransient;
        ArmTransientTimer();
    }

    // ---- about panel ----
    // Android aboutRow exact: dp44 icon badge radius Card on
    // primaryContainer, glyph dp10 padding inside tinted
    // onPrimaryContainer, texts marginStart dp12, title Body
    // semibold display, subtitle Detail variant, optional end
    // view. External icon is the 24dp ic_open_new drawable at
    // tablet scale 27.6, tinted onSurfaceVariant.
    private Grid AboutRowContent(string iconData, string title,
        string subtitle, UIElement? end = null, bool external = false)
    {
        var grid = new Grid();
        grid.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        grid.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        var badge = new Border
        {
            Width = 50.6, Height = 50.6,
            CornerRadius = new CornerRadius(18.4),
            Background = Role("PrimaryContainer"),
            VerticalAlignment = VerticalAlignment.Center,
            Child = new Viewbox
            {
                Width = 27.6, Height = 27.6,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
                Child = new Canvas
                {
                    Width = 24, Height = 24,
                    Children =
                    {
                        new System.Windows.Shapes.Path
                        {
                            Data = Geometry.Parse(iconData),
                            Fill = Role("OnPrimaryContainer"),
                        },
                    },
                },
            },
        };
        MarkDecor(badge);
        grid.Children.Add(badge);
        var texts = new StackPanel
        {
            Margin = new Thickness(13.8, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center,
        };
        texts.Children.Add(new TextBlock
        {
            Text = title, FontSize = 16,
            FontFamily = SemiDisplayFont(),
            TextWrapping = TextWrapping.Wrap,
        });
        texts.Children.Add(new TextBlock
        {
            Text = subtitle, FontSize = 14,
            TextWrapping = TextWrapping.Wrap,
            Foreground = Role("OnSurfaceVariant"),
        });
        Grid.SetColumn(texts, 1);
        grid.Children.Add(texts);
        var endView = end ?? (external
            ? new Viewbox
            {
                Width = 27.6, Height = 27.6,
                VerticalAlignment = VerticalAlignment.Center,
                // Android ic_open_new is autoMirrored.
                RenderTransformOrigin = new Point(0.5, 0.5),
                RenderTransform = L10n.IsRtl
                    ? new ScaleTransform(-1, 1) : Transform.Identity,
                Child = new Canvas
                {
                    Width = 24, Height = 24,
                    Children =
                    {
                        new System.Windows.Shapes.Path
                        {
                            Data = Geometry.Parse(
                                "M19,19H5V5h7V3H5c-1.11,0 -2,0.9 -2,2"
                                + "v14c0,1.1 0.89,2 2,2h14c1.1,0 2,-0.9"
                                + " 2,-2v-7h-2v7zM14,3v2h3.59l-9.83,9.83"
                                + " 1.41,1.41L19,6.41V10h2V3h-7z"),
                            Fill = Role("OnSurfaceVariant"),
                        },
                    },
                },
            }
            : null);
        if (endView is not null)
        {
            if (endView is FrameworkElement decor && external)
                MarkDecor(decor);
            Grid.SetColumn(endView, 2);
            grid.Children.Add(endView);
        }
        return grid;
    }

    private const string AboutCodeIcon =
        "M9.4,16.6L4.8,12l4.6,-4.6L8,6l-6,6 6,6 1.4,-1.4z"
        + "M14.6,16.6l4.6,-4.6 -4.6,-4.6L16,6l6,6 -6,6 -1.4,-1.4z";
    private const string AboutDownloadIcon =
        "M19,9h-4V3H9v6H5l7,7 7,-7zM5,18v2h14v-2H5z";
    private const string AboutShareIcon =
        "M18,16.08c-0.76,0 -1.44,0.3 -1.96,0.77L8.91,12.7"
        + "c0.05,-0.23 0.09,-0.46 0.09,-0.7s-0.04,-0.47 -0.09,-0.7"
        + "l7.05,-4.11c0.54,0.5 1.25,0.81 2.04,0.81 1.66,0 3,-1.34"
        + " 3,-3s-1.34,-3 -3,-3 -3,1.34 -3,3c0,0.24 0.04,0.47"
        + " 0.09,0.7L8.04,9.81C7.5,9.31 6.79,9 6,9c-1.66,0 -3,1.34"
        + " -3,3s1.34,3 3,3c0.79,0 1.5,-0.31 2.04,-0.81l7.12,4.16"
        + "c-0.05,0.21 -0.08,0.43 -0.08,0.65 0,1.61 1.31,2.92"
        + " 2.92,2.92s2.92,-1.31 2.92,-2.92 -1.31,-2.92 -2.92,-2.92z";
    // Android ic_system_update and ic_autorenew carry this
    // same autorenew path in their drawables; the two names
    // keep each row on its Android icon road.
    // The donation card heart is the Android ic_favorite
    // Material path, carried in the card XAML itself.
    private const string AboutSystemUpdateIcon =
        "M12,6v3l4,-4 -4,-4v3c-4.42,0 -8,3.58 -8,8 0,1.57"
        + " 0.46,3.03 1.24,4.26L6.7,14.8c-0.45,-0.83 -0.7,-1.79"
        + " -0.7,-2.8 0,-3.31 2.69,-6 6,-6zM18.76,7.74L17.3,9.2"
        + "c0.45,0.83 0.7,1.79 0.7,2.8 0,3.31 -2.69,6 -6,6v-3"
        + "l-4,4 4,4v-3c4.42,0 8,-3.58 8,-8 0,-1.57 -0.46,-3.03"
        + " -1.24,-4.26z";
    private const string AboutUpdateIcon = AboutSystemUpdateIcon;

    private void RenderAbout(FontFamily display)
    {
        SetName(AboutScroll, L10n.T("About"));
        SetName(AboutCloseButton, L10n.T("Close"));
        SetAccess(AboutCloseButton, "Alt+X", L10n.T("Close"));
        SetAccess(AboutGitHubButton, "Alt+G", L10n.T("GitHub"));
        SetAccess(AboutReleasesButton, "Alt+R",
            L10n.T("Releases"));
        SetAccess(AboutTelegramButton, "Alt+T",
            L10n.T("Telegram channel"));
        SetAccess(AboutUpdateButton, "Alt+U",
            L10n.T("Check for updates"));
        SetAccess(AboutUpstreamButton, "Alt+O",
            L10n.T("Upstream"));
        SetAccess(AboutDonationCard, "Alt+D",
            L10n.T("Support Me"));
        // The glow gate reads live panel, window and system
        // animation state, so it runs before the signature
        // guard: a reduced-motion flip beside an open About
        // parks the gradient on this tick, not the next edit.
        UpdateDonationGlow();
        // Provenance reads the exe certificate from disk; it
        // cannot change while the window lives, so read once.
        // The signature keeps traffic ticks from rebuilding
        // rows under the reader.
        _provenance ??= Provenance.Read();
        var signature = string.Join("|", L10n.Language,
            _app.Palette.GetHashCode(),
            _updateChecking, _updateStatusKey,
            _updateStatusVersion,
            _aboutTransientButton?.Name ?? "",
            DateTime.UtcNow < _aboutTransientUntil,
            _app.Settings.AutoUpdateCheck,
            (int)ClientHeight,
            display.Source);
        if (signature == _aboutSignature) return;
        _aboutSignature = signature;
        AboutPanelTitle.Text = L10n.T("About");
        AboutPanelTitle.FontFamily = display;
        // Android version line exact: literal WayOut plus the
        // version name, Detail variant, dp2 top padding.
        AboutVersionText.Text = "WayOut " +
            UpdateCheck.CurrentVersion();
        var cardTop = new Thickness(0, ClientHeight * 0.014, 0, 0);
        AboutExplainCard.Margin = cardTop;
        AboutDonationCard.Margin = cardTop;
        AboutProjectCard.Margin = cardTop;
        AboutProvenanceCard.Margin = cardTop;
        // Section labels: Label bold display primary; the
        // explanation label pads start dp2 bottom dp8, project
        // and provenance start dp18 bottom dp4, logical sides.
        AboutTitle.Text = Spaced(L10n.T("ABOUT WAYOUT"));
        AboutTitle.FontFamily = display;
        AboutTitle.Margin = new Thickness(2.3, 0, 0, 9.2);
        AboutText.Text = L10n.T(
            "WayOut chains your configs through an Aether WARP MASQUE entry, so traffic reaches the exit config through the tunnel and never beside it. Pick a country, a saved exit, your own subscription, or let Automatic choose. The first config that answers and proves its exit serves, spares stay ready, and a stalled exit is switched without dropping the tunnel.");
        // Donation card words, constant above the glow: the
        // same title and subtitle the old hidden row carried,
        // now always visible, heart badge and chevron in the
        // About row geometry. Texts margin is logical, the
        // chevron mirrors, the gradient never moves a word.
        DonationCardTitle.Text = L10n.T("Support Me");
        DonationCardTitle.FontFamily = display;
        DonationCardSubtitle.Text = L10n.T(
            "WayOut needs your love");
        // Heart stands physically left in every language,
        // RTL included (user order 2026-12-21): the card grid
        // is pinned LeftToRight in XAML, the badge spans both
        // lines, and the two lines start beside it at
        // marginStart 16.1 physical, Android row exact. The
        // card face reads the same whichever language the app
        // wears.
        DonationCardTexts.Margin = new Thickness(16.1, 0, 0, 0);
        DonationCardTexts.FlowDirection =
            FlowDirection.LeftToRight;
        // Gradient stops, badge wash and stroke from the live
        // palette, Android DonationCardView exact: light
        // themes deepen the stops so onPrimary words clear
        // contrast at every point of the flow, badge is
        // onPrimary at 0.22 alpha, stroke onPrimary at 0.35.
        var palette = _app.Palette;
        if (DonationGradientBorder.Background
            is LinearGradientBrush donationGradient)
        {
            static (byte, byte, byte) Rgb(Color color) =>
                (color.R, color.G, color.B);
            var stops = DonationGlow.Stops(Rgb(palette.Primary),
                Rgb(palette.Secondary), Rgb(palette.Tertiary),
                Rgb(palette.OnPrimary));
            for (var i = 0; i < stops.Length &&
                 i < donationGradient.GradientStops.Count; i++)
                donationGradient.GradientStops[i].Color =
                    Color.FromRgb(stops[i].R, stops[i].G,
                        stops[i].B);
        }
        DonationHeartBadge.Background =
            AlphaBrush(palette.OnPrimary, 56);
        DonationGradientBorder.BorderBrush =
            AlphaBrush(palette.OnPrimary, 89);
        SetName(AboutDonationCard, L10n.T("Support Me")
            + ". " + L10n.T("WayOut needs your love"));
        ProjectTitle.Text = Spaced(L10n.T("PROJECT AND UPDATES"));
        ProjectTitle.FontFamily = display;
        ProjectTitle.Margin = new Thickness(20.7, 0, 0, 4.6);
        AboutGitHubButton.Content = AboutRowContent(
            AboutCodeIcon, L10n.T("GitHub"),
            L10n.T("Source code, issues and the project page"),
            external: true);
        SetName(AboutGitHubButton, L10n.T("GitHub") + ". " +
            L10n.T("Source code, issues and the project page"));
        AboutReleasesButton.Content = AboutRowContent(
            AboutDownloadIcon, L10n.T("Releases"),
            L10n.T("Download the latest builds"), external: true);
        SetName(AboutReleasesButton, L10n.T("Releases") + ". " +
            L10n.T("Download the latest builds"));
        AboutTelegramButton.Content = AboutRowContent(
            AboutShareIcon, L10n.T("Telegram channel"),
            L10n.T("Discuss the app, report issues, request features"),
            external: true);
        SetName(AboutTelegramButton, L10n.T("Telegram channel")
            + ". " + L10n.T(
                "Discuss the app, report issues, request features"));
        var updateSubtitle = _updateChecking
            ? L10n.T("Checking...")
            : _updateStatusVersion.Length > 0
                ? L10n.VersionAvailable(_updateStatusVersion)
                : _updateStatusKey.Length > 0
                    ? L10n.T(_updateStatusKey)
                    : L10n.T("Check GitHub for a newer version");
        AboutUpdateButton.Content = AboutRowContent(
            AboutSystemUpdateIcon, L10n.T("Check for updates"),
            updateSubtitle);
        SetName(AboutUpdateButton, L10n.T("Check for updates")
            + ". " + updateSubtitle);
        if (_aboutTransientButton is not null &&
            DateTime.UtcNow < _aboutTransientUntil)
            _aboutTransientButton.Content = L10n.T("Failed");
        var autoToggleHadFocus = AboutAutoUpdateRow.Children
            .OfType<FrameworkElement>()
            .Any(child => child.IsKeyboardFocusWithin);
        // The toggle is the user's wish alone: network-off
        // memory never disables it, unchecks it, or rewrites its
        // subtitle, because the next launch checks again anyway
        // (direct while disconnected, tunnel once connected).
        var autoToggle = new CheckBox
        {
            IsChecked = _app.Settings.AutoUpdateCheck,
            VerticalAlignment = VerticalAlignment.Center,
        };
        SetName(autoToggle, L10n.T("Automatic update check"));
        autoToggle.Checked += OnAboutAutoUpdate;
        autoToggle.Unchecked += OnAboutAutoUpdate;
        AboutAutoUpdateRow.Children.Clear();
        AboutAutoUpdateRow.Children.Add(AboutRowContent(
            AboutUpdateIcon, L10n.T("Automatic update check"),
            L10n.T("Check on launch for a newer version"),
            end: autoToggle));
        if (autoToggleHadFocus) autoToggle.Focus();
        ProvenanceTitle.Text = Spaced(L10n.T("PROVENANCE"));
        ProvenanceTitle.FontFamily = display;
        ProvenanceTitle.Margin = new Thickness(20.7, 0, 0, 4.6);
        var provenance = _provenance;
        AboutUpstreamButton.Content = AboutRowContent(
            AboutCodeIcon, L10n.T("Upstream"),
            provenance.Upstream + ", " + provenance.License
                + ", " + L10n.T("Source") + ": GitHub",
            external: true);
        SetName(AboutUpstreamButton, L10n.T("Upstream") + ". " +
            provenance.Upstream + ", " + provenance.License);
        AboutSigningRow.Children.Clear();
        AboutSigningRow.Children.Add(AboutRowContent(
            AboutSystemUpdateIcon, L10n.T("Signing identity"),
            L10n.T(provenance.SigningIdentity)));
        // The fingerprint stays reachable on the row tooltip
        // and name; the Android row form itself carries no
        // fingerprint line.
        if (provenance.SigningFingerprint.Length > 0)
        {
            AboutSigningRow.ToolTip =
                "SHA-256: " + provenance.SigningFingerprint;
            SetName(AboutSigningRow, L10n.T("Signing identity")
                + ". " + L10n.T(provenance.SigningIdentity)
                + ". SHA-256: " + provenance.SigningFingerprint);
        }
        AboutBuildRow.Children.Clear();
        AboutBuildRow.Children.Add(AboutRowContent(
            AboutDownloadIcon, L10n.T("Build"),
            provenance.BuildVersion));
        AboutNoteText.Text = L10n.T(
            "Update checks talk only to GitHub. While connected they ride the tunnel, never beside it.");
    }

    private void OnInfo(object sender, RoutedEventArgs e)
    {
        RenderAbout(DisplayFont());
        ShowPanel(AboutPanel, AboutSheet, sheet: false);
    }

    private void OnAboutClose(object sender, RoutedEventArgs e) =>
        HidePanel(AboutPanel, AboutSheet, sheet: false);

    private void OnAboutAutoUpdate(object sender, RoutedEventArgs e)
    {
        if (_rendering) return;
        if (sender is not CheckBox toggle) return;
        _app.Settings.AutoUpdateCheck = toggle.IsChecked == true;
        _app.SaveSettings();
    }

    private void OnAboutUpstream(object sender, RoutedEventArgs e)
    {
        _provenance ??= Provenance.Read();
        if (!ReleaseNotes.IsSafeLink(_provenance.SourceUrl) ||
            !OpenUrl(_provenance.SourceUrl))
        {
            _aboutTransientButton = AboutUpstreamButton;
            _aboutTransientUntil = DateTime.UtcNow.AddSeconds(3.5);
            AboutUpstreamButton.Content = L10n.T("Failed");
            ArmTransientTimer();
        }
    }

    private void OnAboutGitHub(object sender, RoutedEventArgs e)
    {
        if (!OpenUrl("https://github.com/justVisiting992/WayOut"))
        {
            _aboutTransientButton = AboutGitHubButton;
            _aboutTransientUntil = DateTime.UtcNow.AddSeconds(3.5);
            AboutGitHubButton.Content = L10n.T("Failed");
            ArmTransientTimer();
        }
    }

    private void OnAboutReleases(object sender, RoutedEventArgs e)
    {
        if (!OpenUrl(UpdateCheck.ReleasesPage))
        {
            _aboutTransientButton = AboutReleasesButton;
            _aboutTransientUntil = DateTime.UtcNow.AddSeconds(3.5);
            AboutReleasesButton.Content = L10n.T("Failed");
            ArmTransientTimer();
        }
    }

    private void OnAboutTelegram(object sender, RoutedEventArgs e)
    {
        if (!OpenUrl("https://t.me/WayOut_Proxy"))
        {
            _aboutTransientButton = AboutTelegramButton;
            _aboutTransientUntil = DateTime.UtcNow.AddSeconds(3.5);
            AboutTelegramButton.Content = L10n.T("Failed");
            ArmTransientTimer();
        }
    }

    // ---- donation card and dialogue ----
    // Android showDonationDialog exact at tablet scale: the
    // card tap opens the floating dialogue over About and
    // freezes the glow behind it, closing resumes the flow
    // where it froze. Entries come from Donations.ValidEntries
    // alone: a half-written entry never renders, and if none
    // stands whole the dialogue says honestly that the
    // addresses are coming soon, no dead button. A supplied
    // entry lists coin, network chip, the exact address and
    // a copy button carrying that same address, no QR codes
    // (user order 2026-12-21), and the network caution
    // stands at the very bottom, after the last entry.
    private void OnAboutDonation(object sender, RoutedEventArgs e)
    {
        RenderDonationDialogue();
        ShowPanel(DonationPanel, DonationSheet, sheet: false);
    }

    private void OnDonationClose(object sender, RoutedEventArgs e) =>
        HidePanel(DonationPanel, DonationSheet, sheet: false);

    private void RenderDonationDialogue()
    {
        var entries = Donations.ValidEntries();
        var signature = string.Join("|", L10n.Language,
            _app.Palette.GetHashCode(), (int)ClientWidth,
            (int)ClientHeight, entries.Count,
            string.Join(",", entries.Select(
                entry => entry.Coin + "/" + entry.Network +
                    "/" + entry.Address)),
            _donationCopiedIndex, _donationCopyFailed,
            DateTime.UtcNow < _donationCopyUntil,
            DisplayFont().Source);
        if (signature == _donationSignature) return;
        _donationSignature = signature;
        // A rebuild for language, palette or copy feedback
        // keeps keyboard focus on the same copy button.
        var focusedCopy = _donationCopyButtons.FindIndex(
            button => button.IsKeyboardFocused);
        DonationTitle.Text = L10n.T("Support Me");
        DonationTitle.FontFamily = DisplayFont();
        SetName(DonationScroll, DonationTitle.Text);
        SetName(DonationCloseButton, L10n.T("Close"));
        SetAccess(DonationCloseButton, "Alt+X", L10n.T("Close"));
        DonationBody.Children.Clear();
        _donationCopyButtons.Clear();
        // Android topMarginParams: pctH 0.014 above every
        // block under the intro.
        var blockTop = new Thickness(
            0, ClientHeight * 0.014, 0, 0);
        DonationBody.Children.Add(new TextBlock
        {
            Text = L10n.T(
                "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation."),
            FontSize = 16,
            LineHeight = 20,
            TextWrapping = TextWrapping.Wrap,
        });
        if (entries.Count == 0)
        {
            DonationBody.Children.Add(
                DonationEmptyCard(blockTop));
        }
        else
        {
            for (var i = 0; i < entries.Count; i++)
                DonationBody.Children.Add(
                    DonationEntryCard(entries[i], i, blockTop));
            DonationBody.Children.Add(new TextBlock
            {
                Text = L10n.T(
                    "Check the network before sending. Crypto sent on the wrong network can be lost for good."),
                FontSize = 14,
                LineHeight = 17.5,
                TextWrapping = TextWrapping.Wrap,
                Margin = blockTop,
                Foreground = Role("OnSurfaceVariant"),
            });
        }
        LayoutFractionSheets();
        FitDonationHeight();
        if (focusedCopy >= 0 &&
            focusedCopy < _donationCopyButtons.Count &&
            DonationPanel.Visibility == Visibility.Visible)
            _donationCopyButtons[focusedCopy].Focus();
    }

    // Android empty card exact: secondary container gradient,
    // radius 27.6, padding 20.7 by 23, heart 41.4 in primary,
    // coming-soon words 16 semibold centered under it.
    private Border DonationEmptyCard(Thickness margin)
    {
        var stack = new StackPanel
        {
            HorizontalAlignment = HorizontalAlignment.Center,
        };
        var heart = new Viewbox
        {
            Width = 41.4, Height = 41.4,
            HorizontalAlignment = HorizontalAlignment.Center,
            Child = new Canvas
            {
                Width = 24, Height = 24,
                Children =
                {
                    new System.Windows.Shapes.Path
                    {
                        Data = Geometry.Parse(
                            "M12,21.35l-1.45,-1.32C5.4,15.36 2,12.28 2,8.5 2,5.42"
                            + " 4.42,3 7.5,3c1.74,0 3.41,0.81 4.5,2.09C13.09,3.81"
                            + " 14.76,3 16.5,3 19.58,3 22,5.42 22,8.5c0,3.78"
                            + " -3.4,6.86 -8.55,11.54L12,21.35z"),
                        Fill = Role("Primary"),
                    },
                },
            },
        };
        MarkDecor(heart);
        stack.Children.Add(heart);
        stack.Children.Add(new TextBlock
        {
            Text = L10n.T("Donation addresses are coming soon."),
            FontSize = 16,
            FontFamily = SemiDisplayFont(),
            TextWrapping = TextWrapping.Wrap,
            TextAlignment = TextAlignment.Center,
            HorizontalAlignment = HorizontalAlignment.Center,
            Margin = new Thickness(0, 11.5, 0, 0),
            Foreground = Role("OnSecondaryContainer"),
        });
        return new Border
        {
            CornerRadius = new CornerRadius(27.6),
            Padding = new Thickness(20.7, 23, 20.7, 23),
            Margin = margin,
            BorderBrush = Role("OutlineVariant"),
            BorderThickness = new Thickness(1),
            Background = DonationCardGradient(),
            Child = stack,
        };
    }

    // Android entry and empty card background exact:
    // secondaryContainer into surfaceContainerLow, corner
    // to corner, stroke outlineVariant.
    private LinearGradientBrush DonationCardGradient() => new(
        new GradientStopCollection
        {
            new(_app.Palette.SecondaryContainer, 0),
            new(_app.Palette.SurfaceContainerLow, 1),
        }, new Point(0, 0), new Point(1, 1));

    // Android donationEntryView exact at tablet scale: coin
    // 16 bold and network chip, address 14 monospace
    // centered left-to-right, copy button primary with
    // pctW 0.08 side padding. No QR code (user order
    // 2026-12-21): address and copy button are the card.
    private Border DonationEntryCard(
        DonationEntry entry, int index, Thickness margin)
    {
        var stack = new StackPanel();
        var header = new Grid();
        header.ColumnDefinitions.Add(new ColumnDefinition());
        header.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        header.Children.Add(new TextBlock
        {
            Text = entry.Coin,
            FontSize = 16,
            FontFamily = DisplayFont(),
            TextWrapping = TextWrapping.Wrap,
            VerticalAlignment = VerticalAlignment.Center,
        });
        var network = new Border
        {
            CornerRadius = new CornerRadius(14.5),
            Padding = new Thickness(11.5, 4.6, 11.5, 4.6),
            Background = Role("PrimaryContainer"),
            VerticalAlignment = VerticalAlignment.Center,
            Child = new TextBlock
            {
                Text = entry.Network,
                FontSize = 14,
                FontFamily = SemiDisplayFont(),
                TextAlignment = TextAlignment.Center,
                Foreground = Role("OnPrimaryContainer"),
            },
        };
        Grid.SetColumn(network, 1);
        header.Children.Add(network);
        stack.Children.Add(header);
        var address = new TextBox
        {
            Text = entry.Address,
            FontSize = 14,
            TextWrapping = TextWrapping.Wrap,
            IsReadOnly = true,
            BorderThickness = new Thickness(0),
            Padding = new Thickness(0),
            Margin = new Thickness(0, 16.1, 0, 0),
            Background = Brushes.Transparent,
            TextAlignment = TextAlignment.Center,
            FlowDirection = FlowDirection.LeftToRight,
            FontFamily = new FontFamily("Consolas"),
            Foreground = Role("OnSurface"),
        };
        SetName(address, entry.Coin + " " + entry.Network);
        stack.Children.Add(address);
        var copied = index == _donationCopiedIndex &&
            DateTime.UtcNow < _donationCopyUntil;
        var copy = new Button
        {
            Content = copied
                ? L10n.T(_donationCopyFailed
                    ? "Failed" : "Address copied")
                : L10n.T("Copy address"),
            Style = (Style)FindResource("PrimaryButton"),
            FontFamily = DisplayFont(),
            HorizontalAlignment = HorizontalAlignment.Center,
            Margin = new Thickness(0, 16.1, 0, 0),
            Padding = new Thickness(
                ClientWidth * 0.08, 0, ClientWidth * 0.08, 0),
        };
        SetName(copy, L10n.T("Copy address") + ": " + entry.Coin);
        copy.Click += (_, _) =>
        {
            _donationCopiedIndex = index;
            _donationCopyFailed =
                !TryCopy(Donations.CopyText(entry));
            _donationCopyUntil =
                DateTime.UtcNow.AddSeconds(3.5);
            ArmTransientTimer();
            RenderDonationDialogue();
        };
        _donationCopyButtons.Add(copy);
        stack.Children.Add(copy);
        return new Border
        {
            CornerRadius = new CornerRadius(27.6),
            Padding = new Thickness(20.7, 18.4, 20.7, 18.4),
            Margin = margin,
            BorderBrush = Role("OutlineVariant"),
            BorderThickness = new Thickness(1),
            Background = DonationCardGradient(),
            Child = stack,
        };
    }

    // Same fitted floating height as the announcement
    // dialogue, capped at the settings menu height.
    private void FitDonationHeight(bool measureContent = true) =>
        FitFloatingPanelHeight(DonationSheet, DonationHeader,
            DonationScroll, DonationBody, null, measureContent);

    // ---- donation card glow ----
    // Android DonationCardView flow exact: one phase over a
    // 20 second loop, gradient translated by two mirrored
    // spans so the loop never jumps, two white glow spots at
    // a tenth strength drifting against each other on the
    // same phase, redraws throttled to about 20 a second.
    // Transform and opacity alone, no blur, no layout, text
    // above every layer and never animated. It runs only
    // while About is on screen in a shown, unminimized window
    // with system animation on; hiding About, opening the
    // donation dialogue, minimizing, tray-hiding or reduced
    // motion freezes it where it stands, and resuming
    // continues from the frozen phase.
    private void ClipDonationCard()
    {
        var width = DonationCardSurface.ActualWidth;
        var height = DonationCardSurface.ActualHeight;
        if (width <= 0 || height <= 0) return;
        DonationCardSurface.Clip = new RectangleGeometry(
            new Rect(0, 0, width, height), 27.6, 27.6);
        // Gradient geometry Android exact in absolute units:
        // span twice the card width, diagonal to 0.6 height,
        // mirrored at its ends. The phase transform below
        // translates it by two spans over the loop.
        if (DonationGradientBorder.Background
            is LinearGradientBrush donationGradient)
        {
            donationGradient.StartPoint = new Point(0, 0);
            donationGradient.EndPoint =
                new Point(width * 2, height * 0.6);
        }
        // Stroke width rides the card width, Android
        // width / 340 coerced 1 to 3.
        DonationGradientBorder.BorderThickness =
            new Thickness(Math.Clamp(width / 340, 1, 3));
        // Glow spots at their Android centers and radii:
        // (0.22, 0.15) radius 0.55 width, (0.82, 0.95)
        // radius 0.5 width. Drift rides the transforms.
        DonationGlowCanvas.Width = width;
        DonationGlowCanvas.Height = height;
        DonationGlowA.Width = DonationGlowA.Height = width * 1.1;
        Canvas.SetLeft(DonationGlowA, width * (0.22 - 0.55));
        Canvas.SetTop(DonationGlowA, height * 0.15 - width * 0.55);
        DonationGlowB.Width = DonationGlowB.Height = width;
        Canvas.SetLeft(DonationGlowB, width * (0.82 - 0.5));
        Canvas.SetTop(DonationGlowB, height * 0.95 - width * 0.5);
        ApplyDonationGlowPhase();
    }

    private void UpdateDonationGlow()
    {
        var animate = Donations.ShouldAnimate(
            IsVisible,
            WindowState == WindowState.Minimized,
            AboutPanel.Visibility == Visibility.Visible,
            DonationPanel.Visibility == Visibility.Visible,
            ReducedMotion);
        if (animate == _donationGlowRunning) return;
        if (animate) StartDonationGlow();
        else StopDonationGlow();
    }

    private void StartDonationGlow()
    {
        _donationGlowRunning = true;
        _donationGlowPhaseAtStart = _donationGlowPhase;
        _donationGlowStartedAt = DateTime.UtcNow;
        _donationGlowTimer.Start();
        ApplyDonationGlowPhase();
    }

    private void StepDonationGlow()
    {
        if (!_donationGlowRunning) return;
        _donationGlowPhase = (_donationGlowPhaseAtStart +
            (DateTime.UtcNow - _donationGlowStartedAt)
                .TotalSeconds / DonationGlow.FlowSeconds) % 1;
        ApplyDonationGlowPhase();
    }

    private void StopDonationGlow()
    {
        // Freeze where it stands: settle the phase first, so
        // the parked card and the next resume both continue
        // from the pose on screen.
        StepDonationGlow();
        _donationGlowRunning = false;
        _donationGlowTimer.Stop();
        ApplyDonationGlowPhase();
    }

    private void ApplyDonationGlowPhase()
    {
        // Gradient span is twice the card width and mirrors at
        // its ends; translating by two spans over the loop is
        // an exact repeat, so the flow never jumps.
        _donationGradientTransform.X = -4 * _donationGlowPhase *
            DonationCardSurface.ActualWidth;
        var drift = DonationGlow.Drift(_donationGlowPhase) *
            0.14 * DonationCardSurface.ActualWidth;
        _donationGlowATransform.X = drift;
        _donationGlowBTransform.X = -drift;
    }

    // ---- exit country sheet ----
    private void RenderCountrySheet()
    {
        if (CountryPanel.Visibility != Visibility.Visible) return;
        SetText(CountrySheetTitle, L10n.T("Exit country"));
        CountrySheetTitle.FontFamily = DisplayFont();
        SetText(CountrySubtitle, L10n.T(
            "Exits are tried in random order. The first that answers serves."));
        SetName(CountryScroll, L10n.T("Exit country"));
        // Traffic ticks must not rebuild hundreds of rows under
        // the user's finger, nor steal keyboard focus or scroll.
        if (CountryRowsSignature() == _countryRowsSignature &&
            CountryRows.Children.Count > 0)
            return;
        BuildCountryRows();
    }

    // Reference-cached signature: SyncPoolState replaces the
    // saved, subscription and country-count collections only
    // on a real change, so identical references plus equal
    // scalars prove the rows unchanged without hashing every
    // saved raw line on each traffic tick while the sheet
    // stands open. Any reference or scalar move rehashes.
    private object? _countrySigCounts;
    private object? _countrySigSaved;
    private object? _countrySigSubscriptions;
    private long _countrySigValue;
    private (string Language, bool SavedExpanded,
        bool SubscriptionsExpanded, string ArmedRemove,
        string OpenSubscription, int OpenShown,
        string Note, string ExactPick, string RemovedSaved,
        string Pool, string Country, int RowsVersion,
        bool IsBusy, int PaletteHash)? _countrySigScalars;

    private long CountryRowsSignature()
    {
        var state = _app.State;
        var scalars = (
            L10n.Language, _savedExpanded,
            _subscriptionsExpanded,
            _armedRemoveSubscriptionId ?? "",
            _openSubscriptionId ?? "",
            _openSubscriptionShown,
            _subscriptionNoteTransient is not null &&
                 DateTime.UtcNow < _subscriptionNoteUntil
            ? _subscriptionNoteTransient : "",
            _exactPickRaw ?? state.ExactPickRaw ?? "",
            _removedSaved?.Raw ?? "",
            state.PoolSelection, state.SelectedCountryCode,
            state.SubscriptionRowsVersion, state.IsBusy,
            _app.Palette.GetHashCode());
        if (_countrySigScalars == scalars &&
            ReferenceEquals(_countrySigCounts, state.CountryCounts) &&
            ReferenceEquals(_countrySigSaved, state.SavedExits) &&
            ReferenceEquals(_countrySigSubscriptions,
                state.Subscriptions))
            return _countrySigValue;
        var value = CountryRowsSignatureSlow(state);
        _countrySigScalars = scalars;
        _countrySigCounts = state.CountryCounts;
        _countrySigSaved = state.SavedExits;
        _countrySigSubscriptions = state.Subscriptions;
        _countrySigValue = value;
        return value;
    }

    // Allocation-light signature: fields fold into one hash,
    // no joined mega-string over every row on a traffic tick.
    private long CountryRowsSignatureSlow(AppState state)
    {
        var hash = new HashCode();
        hash.Add(L10n.Language);
        hash.Add(_savedExpanded);
        hash.Add(_subscriptionsExpanded);
        hash.Add(_armedRemoveSubscriptionId ?? "");
        hash.Add(_openSubscriptionId ?? "");
        hash.Add(_openSubscriptionShown);
        hash.Add(_subscriptionNoteTransient is not null &&
                 DateTime.UtcNow < _subscriptionNoteUntil
            ? _subscriptionNoteTransient : "");
        hash.Add(_exactPickRaw ?? state.ExactPickRaw ?? "");
        hash.Add(_removedSaved?.Raw ?? "");
        hash.Add(state.PoolSelection);
        hash.Add(state.SelectedCountryCode);
        hash.Add(state.SubscriptionRowsVersion);
        hash.Add(state.IsBusy);
        hash.Add(_app.Palette.GetHashCode());
        foreach (var pair in state.CountryCounts
                     .OrderBy(pair => pair.Key))
        {
            hash.Add(pair.Key);
            hash.Add(pair.Value);
        }
        foreach (var saved in state.SavedExits)
        {
            hash.Add(saved.Raw);
            hash.Add(saved.Name);
            hash.Add(saved.CountryCode);
            hash.Add(saved.ExitIp);
        }
        foreach (var entry in state.Subscriptions)
        {
            hash.Add(entry.Id);
            hash.Add(entry.Name);
            hash.Add(entry.Detail);
            hash.Add(entry.ConfigCount);
            hash.Add(entry.IsSingle);
            hash.Add(entry.IsUrlSubscription);
            hash.Add(entry.AutoUpdate);
            hash.Add(entry.IsRefreshing);
        }
        return hash.ToHashCode();
    }

    private string? _animateCountryBody;

    private Button? FindCountryButton(string tag)
    {
        Button? found = null;
        void Walk(DependencyObject node)
        {
            foreach (var item in LogicalTreeHelper.GetChildren(node))
            {
                if (found is not null) return;
                if (item is not DependencyObject child) continue;
                if (child is Button button &&
                    button.Tag is string value && value == tag)
                {
                    found = button;
                    return;
                }
                Walk(child);
            }
        }
        Walk(CountryRows);
        return found;
    }

    // The auto-update switch is a CheckBox, not a Button: focus
    // restoration after a row rebuild finds it by the same tag.
    private FrameworkElement? FindCountryElement(string tag)
    {
        FrameworkElement? found = null;
        void Walk(DependencyObject node)
        {
            foreach (var item in LogicalTreeHelper.GetChildren(node))
            {
                if (found is not null) return;
                if (item is not DependencyObject child) continue;
                if (child is FrameworkElement element &&
                    element.Tag is string value && value == tag)
                {
                    found = element;
                    return;
                }
                Walk(child);
            }
        }
        Walk(CountryRows);
        return found;
    }

    // PressScale wraps a pressed chevron button's rotate in a
    // TransformGroup beside its scale, so the rotate is found
    // inside the group, never assumed to stand alone.
    private static RotateTransform? FindRotate(Transform? transform) =>
        transform switch
        {
            RotateTransform rotate => rotate,
            TransformGroup group => group.Children
                .Select(FindRotate)
                .FirstOrDefault(found => found is not null),
            _ => null,
        };

    private static void RotateChevron(Button? chevron, double target)
    {
        if (FindRotate(chevron?.RenderTransform) is not { } rotate)
            return;
        rotate.BeginAnimation(RotateTransform.AngleProperty, null);
        if (ReducedMotion) rotate.Angle = target;
        else rotate.BeginAnimation(RotateTransform.AngleProperty,
            new DoubleAnimation(rotate.Angle, target, Motion)
            { EasingFunction = EmphasizedEasing.Instance });
    }

    // Android submenu road: expanding builds the body and
    // animates its real height plus fade; collapsing animates
    // the standing body away first, then rebuilds collapsed.
    // A second tap mid-collapse cancels back open in place.
    private void ToggleCountryBody(bool saved)
    {
        var expanded = saved ? _savedExpanded : _subscriptionsExpanded;
        var body = saved ? _savedBody : _subscriptionsBody;
        var collapsing = saved
            ? _savedCollapsing : _subscriptionsCollapsing;
        var chevronTag = saved
            ? "saved-chevron" : "subscriptions-chevron";
        var headerTag = saved
            ? "saved-header" : "subscriptions-header";
        if (!expanded)
        {
            if (saved) { _savedExpanded = true; _savedChevronFrom = 0; }
            else
            {
                _subscriptionsExpanded = true;
                _subscriptionsChevronFrom = 0;
            }
            _animateCountryBody = saved ? "saved" : "subscriptions";
            BuildCountryRows();
            return;
        }
        if (body is null)
        {
            if (saved) _savedExpanded = false;
            else _subscriptionsExpanded = false;
            BuildCountryRows();
            return;
        }
        if (collapsing)
        {
            if (saved) _savedCollapsing = false;
            else _subscriptionsCollapsing = false;
            RotateChevron(FindCountryButton(chevronTag), 180);
            AnimateSubmenuBody(body, true, CountryMeasureWidth());
            return;
        }
        if (saved) _savedCollapsing = true;
        else _subscriptionsCollapsing = true;
        RotateChevron(FindCountryButton(chevronTag), 0);
        if (Keyboard.FocusedElement is DependencyObject focused &&
            IsDescendantOf(focused, body))
            (FindCountryButton(saved ? chevronTag : headerTag)
                ?? FindCountryButton(headerTag))?.Focus();
        AnimateSubmenuBody(body, false, CountryMeasureWidth(), () =>
        {
            if (saved)
            {
                _savedExpanded = false;
                _savedCollapsing = false;
                _savedBody = null;
            }
            else
            {
                _subscriptionsExpanded = false;
                _subscriptionsCollapsing = false;
                _subscriptionsBody = null;
            }
            if (CountryPanel.Visibility == Visibility.Visible)
                BuildCountryRows();
        });
    }

    private double CountryMeasureWidth() =>
        CountryRows.ActualWidth > 200
            ? CountryRows.ActualWidth
            : Math.Max(200, CountrySheet.ActualWidth - 92);

    private void OnCountryRowsKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key is not (Key.Up or Key.Down or Key.PageUp or
                Key.PageDown or Key.Home or Key.End))
            return;
        if ((Keyboard.Modifiers & ModifierKeys.Alt) != 0) return;
        var stops = new List<IInputElement>();
        CollectFocusable(CountryRows, stops);
        stops.RemoveAll(stop => stop is ScrollViewer);
        if (stops.Count == 0) return;
        var index = stops.IndexOf(Keyboard.FocusedElement);
        var next = e.Key switch
        {
            Key.Home => 0,
            Key.End => stops.Count - 1,
            Key.PageUp => Math.Max(0, (index < 0 ? 0 : index) - 10),
            Key.PageDown => Math.Min(stops.Count - 1,
                (index < 0 ? 0 : index) + 10),
            Key.Up => Math.Max(0, (index < 0 ? 0 : index) - 1),
            _ => Math.Min(stops.Count - 1,
                (index < 0 ? -1 : index) + 1),
        };
        stops[next].Focus();
        (stops[next] as FrameworkElement)?.BringIntoView();
        e.Handled = true;
    }

    private void BuildCountryRows()
    {
        var state = _app.State;
        _countryRowsSignature = CountryRowsSignature();
        // Rebuilds never steal the keyboard: the focused row
        // tag rides across and focus returns to its twin.
        string? focusTag = null;
        if (Keyboard.FocusedElement is FrameworkElement focused &&
            IsDescendantOf(focused, CountryRows) &&
            focused.Tag is string tag)
            focusTag = tag;
        CountryRows.Children.Clear();
        _savedBody = null;
        _subscriptionsBody = null;
        void CloseSheet() =>
            HidePanel(CountryPanel, CountrySheet, sheet: true);
        StackPanel Texts(string label, string sub, bool bold = false,
            string flagCode = "", bool wrapLabel = false)
        {
            var stack = new StackPanel
                { VerticalAlignment = VerticalAlignment.Center };
            var labelBlock = new TextBlock
            {
                FontSize = 16,
                FontWeight = bold ? FontWeights.Bold : FontWeights.Normal,
                TextTrimming = TextTrimming.CharacterEllipsis,
                // Card header names wrap to a second line
                // before they ellipsize, Android maxLines 2.
                TextWrapping = wrapLabel
                    ? TextWrapping.Wrap : TextWrapping.NoWrap,
                MaxHeight = wrapLabel ? 46 : double.PositiveInfinity,
            };
            // Country headers wear the display face, Android
            // rajdhaniBold road per language, not body bold.
            if (bold) labelBlock.FontFamily = DisplayFont();
            SetFlagText(labelBlock, "", flagCode, label);
            stack.Children.Add(labelBlock);
            if (sub.Length > 0)
                stack.Children.Add(new TextBlock
                {
                    Text = sub, FontSize = 12,
                    Foreground = Role("OnSurfaceVariant"),
                    TextTrimming = TextTrimming.CharacterEllipsis,
                });
            return stack;
        }
        Button RowButton(UIElement content, Action pick,
            double indent = 0, string? name = null,
            string rowTag = "", string help = "",
            string access = "")
        {
            var button = new Button
            {
                Content = content,
                Style = (Style)FindResource("RowButton"),
                Padding = new Thickness(9.2 + indent, 13.8, 9.2, 13.8),
                MinHeight = 55.2,
                Tag = rowTag.Length > 0 ? rowTag : null,
            };
            if (name is not null) SetName(button, name);
            if (access.Length > 0) SetAccess(button, access, help);
            else if (help.Length > 0) SetHelp(button, help);
            button.Click += (_, _) => pick();
            return button;
        }
        // Selected check at the beginning of the line, user
        // order 2026-12-21: the chosen row indents forward
        // by the check slot (Android selectedCheckSlot,
        // 24dp at tablet scale) and the check stands in the
        // space that opens. Unchosen rows carry no slot at
        // all and stay flush, never a reserved invisible gap.
        TextBlock Check()
        {
            var check = new TextBlock
            {
                Text = "✓", FontSize = 16,
                FontFamily = DisplayFont(),
                Foreground = Role("Primary"),
                VerticalAlignment = VerticalAlignment.Center,
                MinWidth = 27.6,
                TextAlignment = TextAlignment.Center,
            };
            MarkDecor(check);
            return check;
        }
        // Android circle buttons exact: dp48 full-round
        // surfaceContainerHigh disc; chevron is the filled
        // ic_chevron path at glyph 23 (dp14 padding), plus is
        // a dp18 view of two dp2 round-cap strokes from 0.18
        // to 0.82, both tinted onSurfaceVariant. No margin of
        // their own; the subscriptions chevron alone carries
        // marginStart dp8 after the plus.
        Button CircleButton(bool plus, string name, Action pick,
            string rowTag = "", string access = "",
            bool focusable = true, bool marginStart = false)
        {
            UIElement content;
            if (plus)
            {
                var canvas = new Canvas
                {
                    Width = 20.7, Height = 20.7,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                };
                foreach (var data in new[]
                         { "M3.726,10.35 L16.974,10.35",
                           "M10.35,3.726 L10.35,16.974" })
                    canvas.Children.Add(
                        new System.Windows.Shapes.Path
                        {
                            Data = Geometry.Parse(data),
                            Stroke = Role("OnSurfaceVariant"),
                            StrokeThickness = 2.3,
                            StrokeStartLineCap = PenLineCap.Round,
                            StrokeEndLineCap = PenLineCap.Round,
                        });
                content = canvas;
            }
            else
            {
                content = new Viewbox
                {
                    Width = 23, Height = 23,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                    Child = new Canvas
                    {
                        Width = 24, Height = 24,
                        Children =
                        {
                            new System.Windows.Shapes.Path
                            {
                                Data = Geometry.Parse(
                                    "M7.41,8.59L12,13.17l4.59,-4.58"
                                    + "L18,10l-6,6 -6,-6z"),
                                Fill = Role("OnSurfaceVariant"),
                            },
                        },
                    },
                };
            }
            var button = new Button
            {
                Content = content,
                Style = (Style)FindResource("PanelIconButton"),
                Background = Role("SurfaceContainerHigh"),
                Width = 55.2, Height = 55.2, MinHeight = 55.2,
                Margin = !marginStart ? new Thickness(0)
                    : new Thickness(9.2, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Center,
                Tag = rowTag.Length > 0 ? rowTag : null,
                Focusable = focusable,
                IsTabStop = focusable,
            };
            MarkDecor((FrameworkElement)content);
            SetName(button, name);
            button.ToolTip = name;
            if (access.Length > 0) SetAccess(button, access, name);
            button.Click += (_, _) => pick();
            return button;
        }
        // Android header shape: the select area chooses (Saved)
        // or toggles (Subscriptions), the chevron only expands,
        // the plus rides in the header before the chevron, and
        // the check marks the selected pool. One tap on Saved
        // chooses it; expanding is the chevron's own tap.
        Grid Header(string label, string sub, bool selected,
            Action select, bool expanded, Action toggle,
            string toggleName, Action? plus = null,
            double? chevronFrom = null,
            string headerTag = "", string chevronTag = "",
            string selectName = "", string selectAccess = "",
            string chevronAccess = "", bool chevronFocusable = true)
        {
            // Header row padding dp8: the select texts carry
            // their own start inset, the circle sits dp8 from
            // the end edge.
            var grid = new Grid
            {
                MinHeight = 55.2,
                Margin = new Thickness(0, 0, 9.2, 0),
            };
            if (selected)
                grid.ColumnDefinitions.Add(new ColumnDefinition
                    { Width = GridLength.Auto });
            grid.ColumnDefinitions.Add(new ColumnDefinition());
            grid.ColumnDefinitions.Add(new ColumnDefinition
                { Width = GridLength.Auto });
            grid.ColumnDefinitions.Add(new ColumnDefinition
                { Width = GridLength.Auto });
            var column = 0;
            if (selected)
            {
                var check = Check();
                Grid.SetColumn(check, column++);
                grid.Children.Add(check);
            }
            var selectButton = RowButton(
                Texts(label, sub, bold: true), select,
                name: selectName.Length > 0 ? selectName : label,
                rowTag: headerTag, help: sub,
                access: selectAccess);
            Grid.SetColumn(selectButton, column++);
            grid.Children.Add(selectButton);
            if (plus is not null)
            {
                var add = CircleButton(plus: true,
                    L10n.T("Add subscription or config"), plus,
                    "subscriptions-plus", "Alt+Plus");
                Grid.SetColumn(add, column++);
                grid.Children.Add(add);
            }
            var chevron = CircleButton(plus: false, toggleName,
                toggle, chevronTag, chevronAccess, chevronFocusable,
                marginStart: plus is not null);
            var angle = expanded ? 180 : 0;
            var rotate = new RotateTransform(
                chevronFrom ?? angle);
            chevron.RenderTransform = rotate;
            chevron.RenderTransformOrigin = new Point(0.5, 0.5);
            if (chevronFrom is { } from && from != angle)
            {
                if (ReducedMotion) rotate.Angle = angle;
                else rotate.BeginAnimation(
                    RotateTransform.AngleProperty,
                    new DoubleAnimation(from, angle, Motion)
                    {
                        EasingFunction =
                            EmphasizedEasing.Instance,
                    });
            }
            Grid.SetColumn(chevron, column);
            grid.Children.Add(chevron);
            return grid;
        }
        // Indented entry row with optional middle actions and a
        // trailing action button (the armed remove). The row
        // pick and every action are separate taps, Android
        // shape, never one destructive row. A chosen row reads
        // check first, then texts indented by the check slot;
        // an unchosen row starts flush with its texts.
        Grid Entry(string label, string sub, bool selected,
            Action pick, string name,
            (string Glyph, bool Armed, string Name, Action Pick)? trailing = null,
            string rowTag = "", string help = "",
            string access = "", string trailingTag = "",
            double indent = 0, string flagCode = "",
            IReadOnlyList<FrameworkElement>? actions = null,
            bool bold = false)
        {
            var grid = new Grid { MinHeight = 55.2 };
            if (selected)
                grid.ColumnDefinitions.Add(new ColumnDefinition
                    { Width = GridLength.Auto });
            grid.ColumnDefinitions.Add(new ColumnDefinition());
            grid.ColumnDefinitions.Add(new ColumnDefinition
                { Width = GridLength.Auto });
            for (var i = 0; i < (actions?.Count ?? 0); i++)
                grid.ColumnDefinitions.Add(new ColumnDefinition
                    { Width = GridLength.Auto });
            var column = 0;
            if (selected)
            {
                var check = Check();
                Grid.SetColumn(check, column++);
                grid.Children.Add(check);
            }
            var rowButton = RowButton(
                Texts(label, sub, bold: bold, flagCode: flagCode),
                pick, indent: indent, name: name, rowTag: rowTag,
                help: help, access: access);
            Grid.SetColumn(rowButton, column++);
            grid.Children.Add(rowButton);
            if (actions is not null)
                foreach (var middle in actions)
                {
                    Grid.SetColumn(middle, column++);
                    grid.Children.Add(middle);
                }
            if (trailing is { } action)
            {
                var button = new Button
                {
                    Content = new TextBlock
                    {
                        Text = action.Glyph, FontSize = 16,
                        FontWeight = action.Armed
                            ? FontWeights.Bold : FontWeights.Normal,
                        Foreground = action.Armed
                            ? Role("Error") : Role("OnSurfaceVariant"),
                        HorizontalAlignment = HorizontalAlignment.Center,
                        VerticalAlignment = VerticalAlignment.Center,
                    },
                    Style = (Style)FindResource("RowButton"),
                    MinWidth = 55.2, MinHeight = 55.2,
                    Padding = new Thickness(9.2, 13.8, 9.2, 13.8),
                    Tag = trailingTag.Length > 0 ? trailingTag : null,
                };
                SetName(button, action.Name);
                button.ToolTip = action.Name;
                button.Click += (_, _) => action.Pick();
                Grid.SetColumn(button, column);
                grid.Children.Add(button);
            }
            return grid;
        }
        TextBlock EmptyNote(string text) => new()
        {
            Text = text, FontSize = 14,
            Margin = new Thickness(9.2, 12, 9.2, 12),
            Foreground = Role("OnSurfaceVariant"),
            TextWrapping = TextWrapping.Wrap,
        };
        // Android body shape: start indent 16 dp and bottom
        // 8 dp before tablet scaling, carried by the body so
        // the height animation moves the whole block as one.
        StackPanel Body()
        {
            var body = new StackPanel
            {
                Margin = new Thickness(18.4, 0, 0, 9.2),
            };
            return body;
        }

        // Android order: Saved exits, Subscriptions, Automatic,
        // then every visible country at once. There is no Show
        // more step, user order 2026-12-13, do not re-add one.
        CountryRows.Children.Add(Header(
            L10n.T("⭐ Saved exits"),
            L10n.T("Starred exits only, checked first"),
            state.PoolSelection == "SAVED",
            () =>
            {
                _exactPickRaw = null;
                _app.Intents.SetPool("SAVED");
                CloseSheet();
            },
            _savedExpanded,
            () => ToggleCountryBody(saved: true),
            L10n.T(_savedExpanded
                ? "Hide saved exits" : "Show saved exits"),
            chevronFrom: _savedChevronFrom,
            headerTag: "saved-header",
            chevronTag: "saved-chevron",
            selectName: L10n.T("⭐ Saved exits") +
                SelectedSuffix(state.PoolSelection == "SAVED"),
            selectAccess: "Alt+S",
            chevronAccess: "Alt+V"));
        _savedChevronFrom = null;
        if (_savedExpanded)
        {
            var body = Body();
            _savedBody = body;
            CountryRows.Children.Add(body);
            // Android undo shape: one centered primary row at
            // the top of the body, even when the list is now
            // empty, never a second trailing button.
            if (_removedSaved is { } removed &&
                state.SavedExits.All(
                    entry => entry.Raw != removed.Raw))
            {
                var undo = new Button
                {
                    Content = new TextBlock
                    {
                        Text = L10n.T("Removed saved exit. Undo"),
                        FontSize = 16,
                        FontWeight = FontWeights.Bold,
                        Foreground = Role("Primary"),
                        HorizontalAlignment =
                            HorizontalAlignment.Center,
                        TextAlignment = TextAlignment.Center,
                        TextWrapping = TextWrapping.Wrap,
                    },
                    Style = (Style)FindResource("RowButton"),
                    MinHeight = 55.2,
                    Padding = new Thickness(9.2, 13.8, 9.2, 13.8),
                    Tag = "saved-undo",
                };
                SetName(undo, L10n.T("Undo removing saved exit"));
                undo.Click += (_, _) =>
                {
                    _app.Intents.RestoreSaved(removed);
                    _removedSaved = null;
                    BuildCountryRows();
                };
                body.Children.Add(undo);
            }
            if (state.SavedExits.Count == 0)
                body.Children.Add(EmptyNote(L10n.T(
                    "No saved exits yet. Tap the star on a connected exit to save it.")));
            foreach (var saved in state.SavedExits)
            {
                var picked = saved;
                // Android saved label: flag, country, exit IP.
                // The config remark never stands in for them.
                // The flag is the bundled drawing beside the
                // country, never flag-emoji text.
                var label = string.Join("  ", new[]
                    {
                        saved.CountryCode.Length == 2
                            ? L10n.CountryName(saved.CountryCode,
                                Countries.Of(saved.CountryCode)
                                    ?.EnglishName ?? saved.CountryCode)
                            : "",
                        saved.ExitIp,
                    }.Where(part => part.Length > 0));
                var shown = label.Length > 0
                    ? label : L10n.T("Saved exits");
                var selected =
                    (_exactPickRaw ?? state.ExactPickRaw) == saved.Raw;
                body.Children.Add(Entry(
                    shown, "", selected,
                    () =>
                    {
                        _exactPickRaw = picked.Raw;
                        _app.Intents.PickSavedExact(picked.Raw);
                        CloseSheet();
                    },
                    shown + SelectedSuffix(selected),
                    ("✕", false,
                        L10n.T("Remove from saved exits") +
                            ": " + shown,
                        () =>
                        {
                            _removedSaved = picked;
                            if (_exactPickRaw == picked.Raw)
                                _exactPickRaw = null;
                            _app.Intents.RemoveSaved(picked.Raw);
                            // Android fallback: removing the
                            // last saved exit while Saved serves
                            // falls back to Automatic.
                            if (state.SavedExits.Count <= 1 &&
                                state.PoolSelection == "SAVED")
                                _app.Intents.SetPool("");
                            BuildCountryRows();
                        }),
                    rowTag: "saved-entry:" + saved.Raw,
                    help: L10n.T("Use this saved exit"),
                    trailingTag: "saved-remove:" + saved.Raw,
                    flagCode: label.Length > 0 &&
                        saved.CountryCode.Length == 2
                        ? saved.CountryCode : ""));
            }
        }
        var subscriptionSelected =
            state.PoolSelection.StartsWith("SUB:", StringComparison.Ordinal) ||
            state.PoolSelection.StartsWith("ONE:", StringComparison.Ordinal);
        // Header text and chevron both toggle, Android shape:
        // there is no single Subscriptions pool to select. The
        // chevron stays a mouse and touch target only, so the
        // keyboard meets one toggle stop, not two twins.
        CountryRows.Children.Add(Header(
            L10n.T("📚 Subscriptions"),
            L10n.T("Your links and single configs, checked first"),
            subscriptionSelected,
            () => ToggleCountryBody(saved: false),
            _subscriptionsExpanded,
            () => ToggleCountryBody(saved: false),
            L10n.T(_subscriptionsExpanded
                ? "Hide subscriptions" : "Show subscriptions"),
            plus: ShowAddSubscription,
            chevronFrom: _subscriptionsChevronFrom,
            headerTag: "subscriptions-header",
            chevronTag: "subscriptions-chevron",
            selectName: L10n.T("📚 Subscriptions") +
                ExpandedSuffix(_subscriptionsExpanded) +
                SelectedSuffix(subscriptionSelected),
            selectAccess: "Alt+B",
            chevronFocusable: false));
        _subscriptionsChevronFrom = null;
        if (_subscriptionsExpanded)
        {
            var body = Body();
            // No start indent for the cards: they stand flush
            // at the sheet content edge like the settings
            // cards, Android shape, and the width goes to the
            // name and the chips.
            body.Margin = new Thickness(0, 0, 0, 9.2);
            _subscriptionsBody = body;
            CountryRows.Children.Add(body);
            if (_subscriptionNoteTransient is not null &&
                DateTime.UtcNow < _subscriptionNoteUntil)
                body.Children.Add(EmptyNote(
                    _subscriptionNoteTransient));
            if (state.Subscriptions.Count == 0)
                body.Children.Add(EmptyNote(L10n.T(
                    "Nothing here yet. Tap + to add a subscription link or a single config.")));
            // One action chip in the speed sheet chip shape:
            // bold centered label on a full-round fill, the
            // 55.2 touch floor. The label wraps to at most
            // two lines instead of clipping, so a narrow
            // window and a large font grow the chip row and
            // never cut a word off.
            Button ActionChip(string label, string name,
                string rowTag, Brush background, Brush foreground,
                Action pick, double opacity = 1,
                bool enabled = true)
            {
                var chip = new Button
                {
                    Content = new TextBlock
                    {
                        Text = label, FontSize = 14,
                        FontFamily = DisplayFont(),
                        TextAlignment = TextAlignment.Center,
                        TextWrapping = TextWrapping.Wrap,
                        MaxHeight = 40,
                        VerticalAlignment =
                            VerticalAlignment.Center,
                    },
                    Style = (Style)FindResource("ChipButton"),
                    Background = background,
                    Foreground = foreground,
                    Padding = new Thickness(9.2, 6.9, 9.2, 6.9),
                    VerticalAlignment = VerticalAlignment.Stretch,
                    Opacity = opacity,
                    IsEnabled = enabled,
                    Tag = rowTag,
                };
                SetName(chip, name);
                chip.ToolTip = name;
                chip.Click += (_, _) => pick();
                return chip;
            }
            // Intelligent chip widths (user screenshot
            // 2026-12-21: equal thirds plus an On line made
            // the auto chip a giant circle). Each chip share
            // of the row is proportional to its measured
            // label in the active language and font, clamped
            // so a short Remove never starves and a long
            // Auto update never swallows the row.
            double ChipWeight(string label)
            {
                var formatted = new FormattedText(
                    label,
                    System.Globalization.CultureInfo.CurrentCulture,
                    L10n.IsRtl
                        ? FlowDirection.RightToLeft
                        : FlowDirection.LeftToRight,
                    new Typeface(DisplayFont(), FontStyles.Normal,
                        FontWeights.Bold, FontStretches.Normal),
                    14, Role("OnSurface"),
                    VisualTreeHelper.GetDpi(this).PixelsPerDip);
                return Math.Clamp(
                    formatted.Width + 18.4, 87.4, 276);
            }
            void NoLinkNote()
            {
                _subscriptionNoteTransient = L10n.T(
                    "That subscription has no link to update");
                _subscriptionNoteUntil =
                    DateTime.UtcNow.AddSeconds(3.5);
                ArmTransientTimer();
                BuildCountryRows();
            }
            foreach (var entry in state.Subscriptions)
            {
                var picked = entry;
                var pool = (entry.IsSingle ? "ONE:" : "SUB:") + entry.Id;
                var armed = _armedRemoveSubscriptionId == entry.Id;
                var selected = state.PoolSelection == pool;
                void RemoveEntry()
                {
                    // Android armed remove: first tap arms,
                    // second tap removes. No one-tap
                    // destructive chip or row.
                    if (_armedRemoveSubscriptionId != picked.Id)
                    {
                        _armedRemoveSubscriptionId = picked.Id;
                        BuildCountryRows();
                        return;
                    }
                    _armedRemoveSubscriptionId = null;
                    if (_openSubscriptionId == picked.Id)
                        _openSubscriptionId = null;
                    _app.Intents.RemoveSubscription(picked.Id);
                    // Android fallback: removing the serving
                    // subscription or config falls back to
                    // Automatic.
                    if (state.PoolSelection ==
                        (picked.IsSingle ? "ONE:" : "SUB:") +
                            picked.Id)
                        _app.Intents.SetPool("");
                    BuildCountryRows();
                }
                if (entry.IsSingle)
                {
                    // A single config keeps its plain row:
                    // name, detail, check first, remove X.
                    body.Children.Add(Entry(
                        entry.Name, entry.Detail, selected,
                        () =>
                        {
                            _exactPickRaw = null;
                            _armedRemoveSubscriptionId = null;
                            _app.Intents.PickSingleConfig(picked.Id);
                            CloseSheet();
                        },
                        entry.Name + SelectedSuffix(selected),
                        trailing: (
                            armed ? L10n.T("Remove?") : "✕",
                            armed,
                            armed
                                ? L10n.T("Remove?") + " " + entry.Name
                                : L10n.T("Remove config") +
                                    ": " + entry.Name,
                            RemoveEntry),
                        rowTag: "subscription-entry:" + entry.Id,
                        help: L10n.T("Use this config") +
                            (entry.Detail.Length > 0
                                ? ". " + entry.Detail : ""),
                        trailingTag: "subscription-remove:" + entry.Id));
                    continue;
                }
                // Each subscription and pasted list is its own
                // card in the settings sections shape (user
                // order 2026-12-21, after the old row crowded
                // check, chevron, refresh, switch and X beside
                // the name and clipped it in Persian): first
                // line the name over count and host, the check
                // at the line beginning when chosen, and the
                // open chevron; second line three chips,
                // refresh, the auto update toggle and remove.
                // The selected card border turns primary. The
                // header tap selects the whole pool, the
                // chevron expands the contained configs inside
                // the card, and tapping one contained config
                // picks exactly that config solely.
                var open = _openSubscriptionId == entry.Id;
                // Count first, so it can never be the part
                // that ellipsizes away; the host, or the
                // pasted list wording, follows.
                var detail = string.Join(" · ", new[]
                    {
                        L10n.T(entry.ConfigCount == 1
                            ? "1 config"
                            : $"{entry.ConfigCount} configs"),
                        L10n.T(entry.Detail),
                    }.Where(part => part.Length > 0));
                var cardStack = new StackPanel();
                var headerGrid = new Grid { MinHeight = 64.4 };
                if (selected)
                    headerGrid.ColumnDefinitions.Add(
                        new ColumnDefinition
                            { Width = GridLength.Auto });
                headerGrid.ColumnDefinitions.Add(
                    new ColumnDefinition());
                headerGrid.ColumnDefinitions.Add(
                    new ColumnDefinition
                        { Width = GridLength.Auto });
                var headerColumn = 0;
                if (selected)
                {
                    var check = Check();
                    check.Margin = new Thickness(9.2, 0, 0, 0);
                    Grid.SetColumn(check, headerColumn++);
                    headerGrid.Children.Add(check);
                }
                var headerButton = RowButton(
                    Texts(entry.Name, detail, bold: true,
                        wrapLabel: true),
                    () =>
                    {
                        _exactPickRaw = null;
                        _armedRemoveSubscriptionId = null;
                        _app.Intents.SelectSubscription(picked.Id);
                        CloseSheet();
                    },
                    name: entry.Name + SelectedSuffix(selected),
                    rowTag: "subscription-entry:" + entry.Id,
                    help: L10n.T("Use this subscription") +
                        ". " + detail);
                Grid.SetColumn(headerButton, headerColumn++);
                headerGrid.Children.Add(headerButton);
                var openName = L10n.T(open
                    ? "Hide configs" : "Show configs") +
                    ": " + entry.Name;
                var openButton = CircleButton(plus: false,
                    openName,
                    () =>
                    {
                        _openSubscriptionId =
                            open ? null : picked.Id;
                        _openSubscriptionShown = 200;
                        BuildCountryRows();
                    },
                    "subscription-open:" + entry.Id);
                openButton.Margin = new Thickness(0, 0, 18.4, 0);
                openButton.RenderTransform =
                    new RotateTransform(open ? 180 : 0);
                openButton.RenderTransformOrigin =
                    new Point(0.5, 0.5);
                Grid.SetColumn(openButton, headerColumn);
                headerGrid.Children.Add(openButton);
                cardStack.Children.Add(headerGrid);
                // The three chips share the card width in
                // proportion to their measured labels and
                // stretch to one height, side chips centered
                // on the wrapped middle chip midline. A
                // pasted list has no link: its refresh and
                // auto chips stay in place, dimmed, and a tap
                // says why instead of pretending either can
                // work.
                var refreshLabel = "↻ " + L10n.T("Refresh");
                var autoLabel = L10n.T("Auto update");
                var removeLabel = armed
                    ? L10n.T("Remove?")
                    : "✕ " + L10n.T("Remove");
                var chipsGrid = new Grid
                {
                    Margin = new Thickness(18.4, 0, 18.4, 18.4),
                };
                chipsGrid.ColumnDefinitions.Add(
                    new ColumnDefinition
                    {
                        Width = new GridLength(
                            ChipWeight(refreshLabel),
                            GridUnitType.Star),
                    });
                chipsGrid.ColumnDefinitions.Add(
                    new ColumnDefinition
                    {
                        Width = new GridLength(
                            ChipWeight(autoLabel),
                            GridUnitType.Star),
                    });
                chipsGrid.ColumnDefinitions.Add(
                    new ColumnDefinition
                    {
                        Width = new GridLength(
                            ChipWeight(removeLabel),
                            GridUnitType.Star),
                    });
                var busy = entry.IsRefreshing || state.IsBusy;
                var refreshChip = ActionChip(
                    refreshLabel,
                    entry.IsUrlSubscription
                        ? L10n.T(entry.IsRefreshing
                            ? "Updating subscription..."
                            : "Update subscription") +
                            ": " + entry.Name
                        : L10n.T(
                            "That subscription has no link to update"),
                    "subscription-refresh:" + entry.Id,
                    Role("SurfaceContainerHigh"),
                    Role("OnSurfaceVariant"),
                    () =>
                    {
                        if (!picked.IsUrlSubscription)
                        {
                            NoLinkNote();
                            return;
                        }
                        _app.Intents.RefreshSubscription(picked.Id);
                    },
                    opacity: busy || !entry.IsUrlSubscription
                        ? 0.45 : 1,
                    enabled: !busy);
                Grid.SetColumn(refreshChip, 0);
                chipsGrid.Children.Add(refreshChip);
                // The auto update toggle chip: the fill itself
                // is the state, filled primary while the 12
                // hour update stands, plain while it does not.
                // No On or Off word and no check sign (user
                // order 2026-12-21); the spoken name still
                // names the state.
                var autoOn =
                    entry.IsUrlSubscription && entry.AutoUpdate;
                var autoChip = ActionChip(
                    autoLabel,
                    entry.IsUrlSubscription
                        ? L10n.T("Auto update every 12 hours") +
                            ": " + entry.Name +
                            L10n.T(autoOn ? ", on" : ", off")
                        : L10n.T(
                            "That subscription has no link to update"),
                    "subscription-auto:" + entry.Id,
                    autoOn
                        ? Role("Primary")
                        : Role("SurfaceContainerHigh"),
                    autoOn
                        ? Role("OnPrimary")
                        : Role("OnSurfaceVariant"),
                    () =>
                    {
                        if (!picked.IsUrlSubscription)
                        {
                            NoLinkNote();
                            return;
                        }
                        _app.Intents.SetSubscriptionAutoUpdate(
                            picked.Id, !picked.AutoUpdate);
                    },
                    opacity: entry.IsUrlSubscription ? 1 : 0.45);
                autoChip.Margin = new Thickness(9.2, 0, 0, 0);
                Grid.SetColumn(autoChip, 1);
                chipsGrid.Children.Add(autoChip);
                var removeChip = ActionChip(
                    removeLabel,
                    armed
                        ? L10n.T("Remove?") + " " + entry.Name
                        : L10n.T("Remove subscription") +
                            ": " + entry.Name,
                    "subscription-remove:" + entry.Id,
                    armed
                        ? Role("ErrorContainer")
                        : Role("SurfaceContainerHigh"),
                    armed
                        ? Role("Error")
                        : Role("OnSurfaceVariant"),
                    RemoveEntry);
                removeChip.Margin = new Thickness(9.2, 0, 0, 0);
                Grid.SetColumn(removeChip, 2);
                chipsGrid.Children.Add(removeChip);
                cardStack.Children.Add(chipsGrid);
                if (open && entry.Configs is not null)
                {
                    var detailStack = new StackPanel
                    {
                        Margin = new Thickness(9.2, 0, 9.2, 9.2),
                    };
                    detailStack.Children.Add(EmptyNote(L10n.T(
                        entry.IsUrlSubscription
                            ? "Link kept. Auto update every 12 hours when on. Tap a config to use only that config."
                            : "Pasted list. No link to update. Tap a config to use only that config.")));
                    var wholeSelected = selected &&
                        (_exactPickRaw ?? state.ExactPickRaw) is null;
                    detailStack.Children.Add(Entry(
                        L10n.T("Use whole subscription"), "",
                        wholeSelected,
                        () =>
                        {
                            _exactPickRaw = null;
                            _armedRemoveSubscriptionId = null;
                            _app.Intents.SelectSubscription(
                                picked.Id);
                            CloseSheet();
                        },
                        L10n.T("Use whole subscription") +
                            SelectedSuffix(wholeSelected),
                        rowTag: "subscription-whole:" + entry.Id,
                        help: L10n.T("Use this subscription"),
                        bold: true));
                    if (entry.Configs.Count == 0)
                        detailStack.Children.Add(EmptyNote(
                            L10n.T(
                                "No configs in this subscription.")));
                    foreach (var config in entry.Configs
                                 .Take(_openSubscriptionShown))
                    {
                        var pickedConfig = config;
                        var configSelected =
                            state.PoolSelection == pool &&
                            (_exactPickRaw ?? state.ExactPickRaw) ==
                                config.Raw;
                        detailStack.Children.Add(Entry(
                            config.Name, config.Detail,
                            configSelected,
                            () =>
                            {
                                _exactPickRaw = pickedConfig.Raw;
                                _armedRemoveSubscriptionId = null;
                                _app.Intents.PickSubscriptionConfig(
                                    picked.Id, pickedConfig.Raw);
                                CloseSheet();
                            },
                            config.Name +
                                SelectedSuffix(configSelected),
                            rowTag: "subscription-config:" +
                                entry.Id + ":" + config.Raw,
                            help: L10n.T("Use this config") +
                                ". " + config.Detail,
                            indent: 18.4));
                    }
                    var remaining = entry.Configs.Count -
                        _openSubscriptionShown;
                    if (remaining > 0)
                    {
                        var showMore = new Button
                        {
                            Content = new TextBlock
                            {
                                Text = L10n.T("Show more configs") +
                                    $" ({remaining})",
                                FontSize = 16,
                                FontFamily = DisplayFont(),
                                Foreground = Role("Primary"),
                                HorizontalAlignment =
                                    HorizontalAlignment.Center,
                            },
                            Style = (Style)FindResource("RowButton"),
                            MinHeight = 55.2,
                            Padding = new Thickness(
                                9.2, 13.8, 9.2, 13.8),
                            Tag = "subscription-more:" + entry.Id,
                        };
                        SetName(showMore,
                            L10n.T("Show more configs"));
                        showMore.Click += (_, _) =>
                        {
                            _openSubscriptionShown += 200;
                            BuildCountryRows();
                        };
                        detailStack.Children.Add(showMore);
                    }
                    cardStack.Children.Add(detailStack);
                }
                body.Children.Add(new Border
                {
                    Style = (Style)FindResource("SectionCard"),
                    BorderBrush = selected
                        ? Role("Primary")
                        : Role("OutlineVariant"),
                    Child = cardStack,
                });
            }
        }
        var automaticSelected = state.PoolSelection.Length == 0;
        CountryRows.Children.Add(Entry(
            "🌐 " + L10n.T("Automatic"),
            L10n.T("Any country. Random order, first that answers serves."),
            automaticSelected,
            () =>
            {
                _exactPickRaw = null;
                _app.Intents.SetPool("");
                CloseSheet();
            },
            L10n.T("Automatic") + SelectedSuffix(automaticSelected),
            rowTag: "automatic",
            help: L10n.T(
                "Any country. Random order, first that answers serves."),
            access: "Alt+A"));
        // Android country road: junk and EU codes never become
        // selectable, under ten configs hides a country unless
        // it is the selected one, and rows sort by the name the
        // user reads, not the English name behind it.
        string? EnglishNameOf(string code)
        {
            if (Countries.Of(code) is { } known)
                return known.EnglishName;
            if (code.Length != 2 || code == "EU" ||
                !code.All(char.IsAsciiLetterUpper))
                return null;
            try
            {
                return new System.Globalization.RegionInfo(code)
                    .EnglishName;
            }
            catch { return null; }
        }
        var counted = state.CountryCounts
            .Select(pair => (Code: pair.Key,
                             English: EnglishNameOf(pair.Key),
                             Count: pair.Value))
            .Where(item => item.English is not null)
            .Select(item => (Country: new Countries.Country(
                                 item.Code, item.English!),
                             item.Count))
            .OrderBy(item => L10n.CountryName(
                item.Country.Code, item.Country.EnglishName),
                StringComparer.Ordinal)
            .ToList();
        var selectedCode = state.SelectedCountryCode;
        var selectedCountry = selectedCode.Length > 0 &&
                EnglishNameOf(selectedCode) is { } selectedEnglish
            ? new Countries.Country(selectedCode, selectedEnglish)
            : null;
        var visible = Countries.Visible(counted,
            selectedCountry?.Code ?? "");
        if (selectedCountry is not null &&
            visible.All(item => item.Country.Code != selectedCode))
            visible = visible
                .Append((Country: selectedCountry, Count: 0))
                .OrderBy(item => L10n.CountryName(
                    item.Country.Code, item.Country.EnglishName),
                    StringComparer.Ordinal)
                .ToList();
        foreach (var (country, count) in visible)
        {
            var code = country.Code;
            var name = L10n.CountryName(
                country.Code, country.EnglishName);
            var selected = state.PoolSelection == country.Code;
            var detail = count > 0
                ? L10n.T($"{count} configs in list")
                : "";
            CountryRows.Children.Add(Entry(
                name, detail, selected,
                () =>
                {
                    _exactPickRaw = null;
                    _app.Intents.SetPool(code);
                    CloseSheet();
                },
                name + SelectedSuffix(selected),
                rowTag: "country:" + country.Code,
                help: detail, flagCode: country.Code));
        }
        if (_animateCountryBody is { } animate)
        {
            _animateCountryBody = null;
            var body = animate == "saved"
                ? _savedBody : _subscriptionsBody;
            if (body is not null)
                AnimateSubmenuBody(body, true,
                    CountryMeasureWidth());
        }
        if (focusTag is not null &&
            CountryPanel.Visibility == Visibility.Visible)
        {
            var target = (FrameworkElement?)FindCountryButton(focusTag) ??
                FindCountryElement(focusTag) ??
                (focusTag.StartsWith("saved-entry:",
                     StringComparison.Ordinal) ||
                 focusTag.StartsWith("saved-remove:",
                     StringComparison.Ordinal)
                    ? FindCountryButton("saved-undo") ??
                      FindCountryButton("saved-chevron")
                    : focusTag.StartsWith("subscription-",
                          StringComparison.Ordinal)
                        ? FindCountryButton("subscriptions-header")
                        : null);
            target?.Focus();
        }
    }

    private void OnCountry(object sender, RoutedEventArgs e)
    {
        ShowPanel(CountryPanel, CountrySheet, sheet: true);
        RenderCountrySheet();
    }

    private void OnCountryClose(object sender, RoutedEventArgs e) =>
        HidePanel(CountryPanel, CountrySheet, sheet: true);

    // ---- add subscription or config ----
    // Windows adaptation of Android paste/scan: paste, file and
    // drag-drop text. No camera claim, no fake scanner. The
    // controller validates and fetches on a safe road.
    private StackPanel GlyphLabel(string pathData, string label,
        bool filled = false)
    {
        var row = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };
        var canvas = new Canvas { Width = 24, Height = 24 };
        canvas.Children.Add(new System.Windows.Shapes.Path
        {
            Data = Geometry.Parse(pathData),
            Stroke = filled ? Brushes.Transparent
                : Role("OnSurface"),
            Fill = filled ? Role("OnPrimary") : Brushes.Transparent,
            StrokeThickness = 1.8,
            StrokeStartLineCap = PenLineCap.Round,
            StrokeEndLineCap = PenLineCap.Round,
            StrokeLineJoin = PenLineJoin.Round,
        });
        row.Children.Add(new Viewbox
        {
            Width = 20.7, Height = 20.7, Child = canvas,
            Margin = new Thickness(0, 0, 9.2, 0),
        });
        row.Children.Add(new TextBlock
        {
            Text = label, FontSize = 16,
            FontFamily = DisplayFont(),
            VerticalAlignment = VerticalAlignment.Center,
        });
        return row;
    }

    private void SetAddStatus(string text)
    {
        AddSubscriptionStatusText.Text = text;
        AddSubscriptionStatusText.Visibility = text.Length > 0
            ? Visibility.Visible : Visibility.Collapsed;
    }

    private string _addSubscriptionRenderKey = "";

    private void RenderAddSubscriptionTexts()
    {
        // Palette rides the key: the glyph labels paint from
        // role brushes a system theme change replaces.
        var key = L10n.Language + "|" +
            _app.Palette.GetHashCode() + "|" +
            (AddSubscriptionBox.Text.Length == 0);
        if (key == _addSubscriptionRenderKey) return;
        _addSubscriptionRenderKey = key;
        AddSubscriptionTitle.Text = L10n.T("Add subscription");
        AddSubscriptionTitle.FontFamily = DisplayFont();
        AddSubscriptionExplain.Text = L10n.T(
            "Paste a subscription link or a single config link, or open it from a file.");
        AddSubscriptionHint.Text =
            L10n.T("Subscription link or config link");
        AddSubscriptionHint.Visibility =
            AddSubscriptionBox.Text.Length == 0
                ? Visibility.Visible : Visibility.Collapsed;
        AddSubscriptionBox.ToolTip =
            L10n.T("Subscription link or config link");
        SetName(AddSubscriptionBox,
            L10n.T("Subscription link or config link"));
        SetName(AddSubscriptionPasteButton, L10n.T("Paste"));
        SetAccess(AddSubscriptionPasteButton, "Alt+P",
            L10n.T("Paste"));
        SetName(AddSubscriptionFileButton, L10n.T("Open file"));
        SetAccess(AddSubscriptionFileButton, "Alt+O",
            L10n.T("Open file"));
        SetName(AddSubscriptionConfirmButton, L10n.T("Add"));
        SetAccess(AddSubscriptionConfirmButton, "Alt+A",
            L10n.T("Add"));
        AddSubscriptionPasteButton.Content = GlyphLabel(
            "M9,4 L9,2 L15,2 L15,4 M9,4 L7,4 L7,21 L17,21 L17,4 L15,4 M9,4 L15,4",
            L10n.T("Paste"));
        // Named Windows adaptation: Open file replaces camera
        // Scan, same middle slot and glyph weight.
        AddSubscriptionFileButton.Content = GlyphLabel(
            "M4,5 L10,5 L12,8 L20,8 L20,19 L4,19 Z M4,10 L20,10",
            L10n.T("Open file"));
        AddSubscriptionConfirmButton.Content = GlyphLabel(
            "M11,5 L13,5 L13,11 L19,11 L19,13 L13,13 L13,19 L11,19 L11,13 L5,13 L5,11 L11,11 Z",
            L10n.T("Add"), filled: true);
    }

    private void ShowAddSubscription()
    {
        _addSubscriptionRenderKey = "";
        RenderAddSubscriptionTexts();
        SetAddStatus("");
        foreach (var button in new[] { AddSubscriptionPasteButton,
                     AddSubscriptionFileButton,
                     AddSubscriptionConfirmButton })
            button.IsEnabled = true;
        AddSubscriptionBox.IsEnabled = true;
        AddSubscriptionConfirmButton.Opacity = 1;
        ShowPanel(AddSubscriptionPanel, AddSubscriptionSheet, sheet: true);
        AddSubscriptionBox.Focus();
    }

    private void OnAddSubscriptionClose(object sender, RoutedEventArgs e) =>
        HidePanel(AddSubscriptionPanel, AddSubscriptionSheet, sheet: true);

    private void OnAddSubscriptionTextChanged(
        object sender, TextChangedEventArgs e) =>
        AddSubscriptionHint.Visibility =
            AddSubscriptionBox.Text.Length == 0
                ? Visibility.Visible : Visibility.Collapsed;

    private void OnAddSubscriptionPaste(object sender, RoutedEventArgs e)
    {
        try
        {
            // Android paste road: blank clipboard is the empty
            // note, a real paste lands trimmed with the caret
            // at its end.
            var pasted = Clipboard.ContainsText()
                ? Clipboard.GetText().Trim() : "";
            if (pasted.Length > 0)
            {
                AddSubscriptionBox.Text = pasted;
                AddSubscriptionBox.CaretIndex = pasted.Length;
                SetAddStatus("");
            }
            else SetAddStatus(L10n.T("Clipboard is empty."));
        }
        catch { SetAddStatus(L10n.T("Failed")); }
    }

    private void OnAddSubscriptionFile(object sender, RoutedEventArgs e)
    {
        var dialogue = new Microsoft.Win32.OpenFileDialog
        {
            Title = L10n.T("Add subscription or config"),
            Filter = L10n.T("Text files") + " (*.txt)|*.txt|" +
                L10n.T("All files") + " (*.*)|*.*",
            Multiselect = false,
        };
        if (dialogue.ShowDialog(this) != true) return;
        ReadAddSubscriptionFile(dialogue.FileName);
    }

    private void ReadAddSubscriptionFile(string path)
    {
        try
        {
            var info = new FileInfo(path);
            if (info.Length > 16 * 1024 * 1024)
            {
                SetAddStatus(L10n.T("That paste is too large"));
                return;
            }
            // The file road stands in for Android Scan, whose
            // result lands trimmed with the caret at its end.
            var text = File.ReadAllText(path).Trim();
            AddSubscriptionBox.Text = text;
            AddSubscriptionBox.CaretIndex = text.Length;
            SetAddStatus("");
        }
        catch { SetAddStatus(L10n.T("Failed")); }
    }

    private void OnAddSubscriptionDragOver(object sender, DragEventArgs e)
    {
        e.Effects = e.Data.GetDataPresent(DataFormats.Text) ||
                    e.Data.GetDataPresent(DataFormats.FileDrop)
            ? DragDropEffects.Copy : DragDropEffects.None;
        e.Handled = true;
    }

    private void OnAddSubscriptionDrop(object sender, DragEventArgs e)
    {
        if (e.Data.GetData(DataFormats.Text) is string dropped)
        {
            var text = dropped.Trim();
            AddSubscriptionBox.Text = text;
            AddSubscriptionBox.CaretIndex = text.Length;
        }
        else if (e.Data.GetData(DataFormats.FileDrop) is string[] files &&
                 files.Length > 0)
            ReadAddSubscriptionFile(files[0]);
        e.Handled = true;
    }

    private async void OnAddSubscriptionConfirm(
        object sender, RoutedEventArgs e)
    {
        var input = AddSubscriptionBox.Text.Trim();
        if (input.Length == 0)
        {
            SetAddStatus(L10n.T("Paste a link or open a file first."));
            return;
        }
        foreach (var button in new[] { AddSubscriptionPasteButton,
                     AddSubscriptionFileButton,
                     AddSubscriptionConfirmButton })
            button.IsEnabled = false;
        AddSubscriptionBox.IsEnabled = false;
        AddSubscriptionConfirmButton.Opacity = 0.55;
        SetAddStatus("");
        // Android keeps the sheet and the input on failure and
        // only dismisses on success; the controller road returns
        // that verdict directly.
        var added = false;
        try
        {
            if (_app.Controller is not null)
            {
                added = await _app.Controller
                    .AddSubscriptionInputAsync(input);
            }
        }
        catch { added = false; }
        foreach (var button in new[] { AddSubscriptionPasteButton,
                     AddSubscriptionFileButton,
                     AddSubscriptionConfirmButton })
            button.IsEnabled = true;
        AddSubscriptionBox.IsEnabled = true;
        AddSubscriptionConfirmButton.Opacity = 1;
        if (!added)
        {
            SetAddStatus(L10n.T("That link could not be added."));
            if (AddSubscriptionPanel.Visibility ==
                Visibility.Visible)
                AddSubscriptionBox.Focus();
            return;
        }
        AddSubscriptionBox.Text = "";
        // Closed while the fetch ran: the add stands, but the
        // late result must not reopen, refocus or render into
        // the sheet behind, Android cancelled road.
        if (AddSubscriptionPanel.Visibility != Visibility.Visible)
            return;
        HidePanel(AddSubscriptionPanel, AddSubscriptionSheet,
            sheet: true);
        // Android: a successful add opens the subscriptions
        // body so the new entry stands in view. Cancelling
        // never expands it.
        if (!_subscriptionsExpanded &&
            CountryPanel.Visibility == Visibility.Visible)
        {
            _subscriptionsExpanded = true;
            _subscriptionsChevronFrom = 0;
            _animateCountryBody = "subscriptions";
        }
        BuildCountryRows();
        FindCountryButton("subscriptions-plus")?.Focus();
    }

    // ---- first run and announcements ----
    // One centered dialogue shape, Android welcome shape. Every
    // dismissal road (button, link, scrim, Esc) runs the same
    // callback once; modal panels do not drag. An announcement
    // may hold every road shut for its dismiss delay, Got it
    // or Not now disabled under the countdown, Support free
    // beside it on a donation action, and wears the donation
    // glow wash behind its words; plain dialogues do neither.
    // Power stands blocked behind an announcement and the
    // support flow until both close. Only an
    // announcement body is markdown; the first-run notice and
    // plain messages keep the exact plain road, so a translated
    // sentence carrying a star or an underscore can never turn
    // into styling nobody wrote.
    //
    // Height is fitted to the whole message, never fixed: the
    // sheet takes its natural content height, capped at the
    // settings menu height exactly. SettingsSheet stretches
    // with a 9.2 margin on every side, so its outer height is
    // the client height minus 18.4, and that is the cap. The
    // dialogue stays a floating panel like settings at every
    // height, centered with the same 9.2 margin, the same
    // width road and the same rounded PanelBorder, so even at
    // the cap it never goes fullscreen or docks. Past the cap
    // only the body scrolls: the title row and the button row
    // are Auto rows outside the star scroll row, so the
    // buttons stay pinned and visible however long the
    // message runs. The star row alone could not do this,
    // because a star row inside an auto height border takes
    // the whole available height and the sheet stood at full
    // height for a one line message; the explicit fitted
    // height is what makes the sheet shrink to its content.
    internal static double DialogueCapFor(double clientHeight) =>
        Math.Max(0, clientHeight - 18.4);

    internal static double DialogueHeightFor(
        double naturalHeight, double clientHeight) =>
        Math.Min(Math.Max(0, naturalHeight),
            DialogueCapFor(clientHeight));

    // Measures title, body and buttons at the sheet inner
    // width, in the current language, font and flow
    // direction, so wrapping, RTL bullet margins and button
    // labels all count at the size they will render. Called
    // on open, on resize while open, and after every dialogue
    // re-render, which is where a language or font change
    // lands. DesiredSize already carries each element margin,
    // so only the scroll viewer margins, whose content is
    // measured directly, are added by hand.
    private void FitDialogueHeight(bool measureContent = true) =>
        FitFloatingPanelHeight(DialogueSheet, DialogueTitle,
            DialogueScroll, DialogueBody, DialogueButtons,
            measureContent);

    // The one fitted floating height road, announcement and
    // donation dialogues alike: same width, same cap, same
    // measure, so the two floating panels can never drift.
    private void FitFloatingPanelHeight(
        Border sheet, FrameworkElement header,
        ScrollViewer scroll, StackPanel body,
        FrameworkElement? footer, bool measureContent)
    {
        if (ClientWidth <= 0 || ClientHeight <= 0) return;
        sheet.Width = Math.Min(690, ClientWidth * 0.9);
        sheet.MaxHeight = DialogueCapFor(ClientHeight);
        if (!measureContent) return;
        var innerWidth = Math.Max(0, sheet.Width
            - sheet.Padding.Left
            - sheet.Padding.Right
            - sheet.BorderThickness.Left
            - sheet.BorderThickness.Right);
        var measure = new Size(
            innerWidth, double.PositiveInfinity);
        header.Measure(measure);
        body.Measure(measure);
        footer?.Measure(measure);
        var natural = sheet.Padding.Top
            + sheet.Padding.Bottom
            + sheet.BorderThickness.Top
            + sheet.BorderThickness.Bottom
            + header.DesiredSize.Height
            + scroll.Margin.Top
            + scroll.Margin.Bottom
            + body.DesiredSize.Height
            + (footer?.DesiredSize.Height ?? 0);
        // Ceiling, so a fractional line height can never clip
        // the last line into a one pixel scroll. The cap is
        // applied after, so the ceiling never passes it.
        var height = DialogueHeightFor(
            Math.Ceiling(natural), ClientHeight);
        if (double.IsNaN(sheet.Height) ||
            Math.Abs(sheet.Height - height) > 0.01)
            sheet.Height = height;
    }

    public void ShowDialogue(string title, string body,
        string closeLabel, string? linkLabel = "", string? linkUrl = "",
        Action? dismissed = null, bool markdown = false,
        bool announcement = false, int dismissDelaySeconds = 0,
        AnnouncementAction action = AnnouncementAction.None)
    {
        // A new message replaces any wait the last one held;
        // its own delay, clamped to the contract cap, starts
        // when the panel stands open below.
        _dialogueCountdownTimer.Stop();
        _dialogueCountdownRunning = false;
        _dialogueTitle = title ?? "";
        _dialogueBody = body ?? "";
        _dialogueCloseLabel = closeLabel ?? "";
        _dialogueLinkLabel = linkLabel ?? "";
        _dialogueLinkUrl = linkUrl ?? "";
        _dialogueDismissed = dismissed;
        _dialogueMarkdown = markdown;
        _dialogueAnnouncement = announcement;
        _dialogueAction = action;
        _dialogueDismissRemaining = TimeSpan.FromSeconds(
            Math.Clamp(dismissDelaySeconds, 0,
                Announcements.MaxDismissDelaySeconds));
        _dialogueDismissAppliedKey = "";
        _dialogueRenderKey = "";
        RenderDialogueTexts();
        // A new message starts at its first line, never at
        // wherever the last long announcement was scrolled to.
        DialogueScroll.ScrollToTop();
        ShowPanel(DialoguePanel, DialogueSheet, sheet: false);
        ApplyDialogueDismissState();
        SyncDialogueCountdown();
        UpdateAnnouncementGlow();
        SyncPowerBlock();
    }

    // Power stands blocked while an announcement dialogue or
    // the support flow it opened is on screen, or a launch
    // flow still waits behind either. One flag into the
    // intents gate, refreshed at every transition, so hero,
    // tray, second launch and connect-on-start all meet the
    // same wall.
    private void SyncPowerBlock() =>
        _app.Intents.PowerBlocked =
            _announcementFlowClosed is not null ||
            _supportFlowOpen ||
            (_dialogueAnnouncement &&
             DialoguePanel.Visibility == Visibility.Visible);

    private string _dialogueRenderKey = "";

    private void RenderDialogueTexts()
    {
        // The glow gate reads live panel, window and system
        // animation state, so it runs before the signature
        // guard: a reduced-motion flip beside an open
        // announcement parks the flow on this tick, the
        // donation card road in this seat.
        UpdateAnnouncementGlow();
        var key = L10n.Language + "|" +
            _app.Palette.GetHashCode() + "|" + _dialogueTitle + "|" +
            _dialogueBody + "|" + _dialogueCloseLabel + "|" +
            _dialogueLinkLabel + "|" + _dialogueLinkUrl + "|" +
            _dialogueMarkdown + "|" + _dialogueAnnouncement +
            "|" + _dialogueAction;
        if (key == _dialogueRenderKey)
        {
            ApplyDialogueDismissState();
            return;
        }
        _dialogueRenderKey = key;
        DialogueTitle.Text = _dialogueTitle.Length > 0
            ? _dialogueTitle : L10n.T("Announcement");
        DialogueTitle.FontFamily = DisplayFont();
        PaintAnnouncementGlow();
        BuildDialogueBody(_dialogueBody);
        // Fresh body links stand enabled by birth; the
        // dismiss state reapplies over them below.
        _dialogueDismissAppliedKey = "";
        DialogueCloseButton.Content = _dialogueCloseLabel;
        DialogueLinkButton.Content = _dialogueLinkLabel.Length > 0
            ? _dialogueLinkLabel : L10n.T("Open link");
        var hasLink = _dialogueLinkUrl.Length > 0 ||
            _dialogueAction == AnnouncementAction.Donation;
        DialogueButtons.ColumnDefinitions[1].Width =
            new GridLength(hasLink ? 18.4 : 0);
        DialogueLinkButton.Visibility = hasLink
            ? Visibility.Visible : Visibility.Collapsed;
        DialogueCloseButton.Style = (Style)FindResource(
            hasLink ? "SecondaryButton" : "PrimaryButton");
        DialogueLinkButton.Style =
            (Style)FindResource("PrimaryButton");
        DialogueCloseButton.FontFamily = DisplayFont();
        DialogueLinkButton.FontFamily = DisplayFont();
        SetName(DialogueScroll, DialogueTitle.Text);
        SetAccess(DialogueCloseButton,
            _dialogueAction == AnnouncementAction.Donation
                ? "Alt+N" : "Alt+X",
            _dialogueCloseLabel);
        SetAccess(DialogueLinkButton,
            _dialogueAction == AnnouncementAction.Donation
                ? "Alt+S" : "Alt+O",
            DialogueLinkButton.Content?.ToString() ?? "");
        // Countdown label and disabled state land before the
        // fit, so the wider held label is what gets measured.
        ApplyDialogueDismissState();
        LayoutFractionSheets();
        // Fit after the fraction layout, so button padding and
        // the button row margin stand at their rendered values
        // when the content is measured.
        FitDialogueHeight();
    }

    private void BuildDialogueBody(string body)
    {
        DialogueBody.Children.Clear();
        _dialogueBodyLinks.Clear();
        if (_dialogueMarkdown)
        {
            var blocks = Announcements.ParseBodyMarkdown(body);
            for (var i = 0; i < blocks.Count; i++)
                DialogueBody.Children.Add(
                    NoteBlockView(blocks[i], i == 0, dialogue: true));
            if (blocks.Count > 0) return;
            // A body that parses to nothing (a rule alone, a
            // bare heading mark) still shows its literal words:
            // the dialogue is never a blank card.
            if (body.Trim().Length == 0) return;
        }
        DialogueBody.Children.Add(PlainDialogueText(body));
    }

    // The plain road, exact as the dialogue always was: one
    // 16/20 wrapped text block, bare https addresses tappable,
    // everything else literal. The first-run notice rides this
    // road, and so does the markdown fallback above.
    private TextBlock PlainDialogueText(string body)
    {
        var text = new TextBlock
        {
            FontSize = 16,
            LineHeight = 20,
            TextWrapping = TextWrapping.Wrap,
        };
        var links = Announcements.BodyLinks(body);
        var at = 0;
        foreach (var link in links)
        {
            if (link.Start > at)
                text.Inlines.Add(
                    new System.Windows.Documents.Run(body[at..link.Start]));
            var hyperlink = new System.Windows.Documents.Hyperlink(
                new System.Windows.Documents.Run(link.Url))
            {
                NavigateUri = new Uri(link.Url),
                Foreground = Role("Primary"),
            };
            var url = link.Url;
            hyperlink.Click += (_, _) =>
            {
                if (!DialogueDismissHeld) OpenUrl(url);
            };
            _dialogueBodyLinks.Add(hyperlink);
            text.Inlines.Add(hyperlink);
            at = link.End;
        }
        if (at < body.Length)
            text.Inlines.Add(
                new System.Windows.Documents.Run(body[at..]));
        return text;
    }

    // One announcement, never stacked: an open overlay
    // refuses it and the caller keeps it for later. The
    // launch road may replace the first-run dialogue still
    // fading out, welcome first, announcement second, power
    // after both. A donation action wears two buttons:
    // Support primary and free at once, opening the donation
    // dialogue, Not now secondary under the dismiss
    // countdown. flowClosed runs once the announcement is
    // dismissed or the support flow closes, whichever road
    // the user took.
    public bool ShowAnnouncement(
        Announcement announcement, AppController controller,
        Action? flowClosed = null,
        bool replaceClosingDialogue = false)
    {
        var open = OverlayStack()
            .Where(overlay =>
                overlay.Panel.Visibility == Visibility.Visible)
            .ToList();
        if (open.Count > 0 &&
            !(replaceClosingDialogue && open.Count == 1 &&
              open[0].Panel == DialoguePanel))
            return false;
        _announcementFlowClosed = flowClosed;
        var donation =
            announcement.Action == AnnouncementAction.Donation;
        ShowDialogue(
            announcement.Title(L10n.Language),
            announcement.Body(L10n.Language),
            donation ? L10n.T("Not now") : L10n.T("Got it"),
            donation ? L10n.T("Support")
                : announcement.LinkUrl.Length > 0
                    ? announcement.LinkLabel(L10n.Language) : "",
            donation ? "" : announcement.LinkUrl,
            () => controller.DismissAnnouncement(announcement.Id),
            markdown: true,
            announcement: true,
            dismissDelaySeconds: announcement.DismissDelaySeconds,
            action: announcement.Action);
        SyncPowerBlock();
        return true;
    }

    public void ShowFirstRunNotice(Action? dismissed = null)
    {
        if (_app.Settings.FirstRunNoticeShown) return;
        ShowDialogue(
            L10n.T("First connection"),
            L10n.T("The first tries can take longer. WayOut tests every way to find a way out, then downloads the config list and routing rules through the tunnel. One or two slow or failed first tries are normal."),
            L10n.T("Got it"), dismissed: dismissed);
        // Android writes the flag when the panel actually opens.
        _app.Settings.FirstRunNoticeShown = true;
        _app.Controller?.MarkWelcomeSeen();
        _app.SaveSettings();
    }

    // Every dismissal road asks this one gate: Got it or
    // Not now, the link button, body links, scrim, Esc and
    // Alt+X. While the delay holds, none of them acts, and
    // the link roads do not even open their address, so the
    // pause cannot be escaped into the browser either. A
    // donation action dialogue answers only its two buttons:
    // scrim, Esc and Alt+X never dismiss it, held or free,
    // so the choice cannot be bypassed. Support stands free
    // during the countdown; choosing it is never held.
    private bool DialogueDismissHeld =>
        !Announcements.CanDismiss(_dialogueDismissRemaining);

    private void CloseDialogue(
        bool viaDismissButton = false, bool supportFlow = false)
    {
        if (DialoguePanel.Visibility != Visibility.Visible) return;
        if (DialogueDismissHeld && !supportFlow) return;
        if (_dialogueAction == AnnouncementAction.Donation &&
            !viaDismissButton && !supportFlow)
            return;
        // Timer cleanup at close start, never after the fade:
        // the countdown and the glow both park here, and the
        // next dialogue starts from a clean wait.
        _dialogueCountdownTimer.Stop();
        _dialogueCountdownRunning = false;
        _dialogueDismissRemaining = TimeSpan.Zero;
        _dialogueAnnouncement = false;
        _dialogueAction = AnnouncementAction.None;
        StopAnnouncementGlow();
        UpdateAnnouncementGlow();
        var dismissed = _dialogueDismissed;
        _dialogueDismissed = null;
        _dialogueLinkUrl = "";
        // The launch flow waits across the support modal and
        // runs when that closes; every other road spends it
        // here, after the power gate opens, so the connect
        // it releases is never eaten by the block it waited
        // behind.
        var flowClosed = supportFlow
            ? null : _announcementFlowClosed;
        if (!supportFlow) _announcementFlowClosed = null;
        HidePanel(DialoguePanel, DialogueSheet, sheet: false);
        dismissed?.Invoke();
        SyncPowerBlock();
        flowClosed?.Invoke();
    }

    private void OnDialogueClose(object sender, RoutedEventArgs e) =>
        CloseDialogue(viaDismissButton: true);

    private void OnDialogueScrim(object sender, RoutedEventArgs e) =>
        CloseDialogue();

    private void OnDialogueLink(object sender, RoutedEventArgs e)
    {
        if (_dialogueAction == AnnouncementAction.Donation)
        {
            OpenSupportFlow();
            return;
        }
        if (DialogueDismissHeld) return;
        if (_dialogueLinkUrl.Length > 0)
            OpenUrl(_dialogueLinkUrl);
        CloseDialogue(viaDismissButton: true);
    }

    // Support: the announcement is dismissed for good, the
    // donation dialogue opens as the modal, and power stays
    // blocked until it closes and returns the user to the
    // surface. The launch flow runs at that close, in
    // HidePanel Complete.
    private void OpenSupportFlow()
    {
        if (_dialogueAction != AnnouncementAction.Donation)
            return;
        _supportFlowOpen = true;
        SyncPowerBlock();
        CloseDialogue(supportFlow: true);
        RenderDonationDialogue();
        ShowPanel(DonationPanel, DonationSheet, sheet: false);
        SyncPowerBlock();
    }

    // Got it or Not now disabled under its countdown, the
    // link button and body links disabled with it, Support
    // free throughout, all freed in the same
    // apply the moment the wait ends. The label carries the
    // seconds still to wait, Persian digits in Persian, and
    // the automation name carries the same words, so a
    // screen reader hears the held state the eye sees.
    private void ApplyDialogueDismissState()
    {
        var held = DialogueDismissHeld;
        var seconds = Announcements.DismissRemainingSeconds(
            _dialogueDismissRemaining);
        var key = held + "|" + seconds + "|" + L10n.Language +
            "|" + _dialogueCloseLabel + "|" +
            _dialogueBodyLinks.Count;
        if (key == _dialogueDismissAppliedKey) return;
        _dialogueDismissAppliedKey = key;
        DialogueCloseButton.IsEnabled = !held;
        // Support is never held by the countdown; a plain
        // link button waits with Got it.
        DialogueLinkButton.IsEnabled = !held ||
            _dialogueAction == AnnouncementAction.Donation;
        foreach (var link in _dialogueBodyLinks)
            link.IsEnabled = !held;
        var label = _dialogueCloseLabel;
        if (held)
        {
            var digits = seconds.ToString(
                System.Globalization.CultureInfo.InvariantCulture);
            if (L10n.IsFa) digits = L10n.FaNum(digits);
            label += " (" + digits + ")";
        }
        DialogueCloseButton.Content = label;
        SetAccess(DialogueCloseButton,
            _dialogueAction == AnnouncementAction.Donation
                ? "Alt+N" : "Alt+X",
            label);
    }

    // The wait counts only while the dialogue is readable:
    // open, window shown and unminimized, nothing covering
    // it. Every other state freezes the remaining time and
    // stops the timer, so no tick burns in the tray and the
    // pause cannot be waited out unseen.
    private bool DialogueReadable =>
        DialoguePanel.Visibility == Visibility.Visible &&
        IsVisible &&
        WindowState != WindowState.Minimized &&
        DonationPanel.Visibility != Visibility.Visible &&
        UpdatePanel.Visibility != Visibility.Visible;

    private void SyncDialogueCountdown()
    {
        var run = _dialogueDismissRemaining > TimeSpan.Zero &&
            DialogueReadable;
        if (run && !_dialogueCountdownRunning)
        {
            _dialogueCountdownRunning = true;
            _dialogueCountdownLastTick = DateTime.UtcNow;
            _dialogueCountdownTimer.Start();
        }
        else if (!run && _dialogueCountdownRunning)
        {
            // Settle the readable stretch up to this moment,
            // then freeze what is left.
            StepDialogueCountdown();
            _dialogueCountdownRunning = false;
            _dialogueCountdownTimer.Stop();
        }
    }

    private void StepDialogueCountdown()
    {
        if (!_dialogueCountdownRunning) return;
        var now = DateTime.UtcNow;
        var elapsed = now - _dialogueCountdownLastTick;
        _dialogueCountdownLastTick = now;
        if (elapsed > TimeSpan.Zero)
            _dialogueDismissRemaining -= elapsed;
        if (_dialogueDismissRemaining <= TimeSpan.Zero)
        {
            _dialogueDismissRemaining = TimeSpan.Zero;
            _dialogueCountdownRunning = false;
            _dialogueCountdownTimer.Stop();
        }
        ApplyDialogueDismissState();
    }

    // ---- announcement glow ----
    // The donation card flow behind the dialogue words: one
    // phase over the same 20 second loop, gradient translated
    // by two mirrored spans, two white spots drifting against
    // each other, redraws throttled to about 20 a second,
    // transform only, text above every layer and never
    // animated. It runs only while the announcement is on
    // screen in a shown, unminimized window with system
    // animation on; hiding, minimizing, covering or reduced
    // motion freezes it where it stands, reduced motion
    // leaving the wash standing still, and high contrast
    // takes the wash away whole so the system colors stand.
    private void PaintAnnouncementGlow()
    {
        var palette = _app.Palette;
        if (DialogueGradientBorder.Background
            is LinearGradientBrush dialogueGradient)
        {
            static (byte, byte, byte) Rgb(Color color) =>
                (color.R, color.G, color.B);
            var stops = DonationGlow.Stops(Rgb(palette.Primary),
                Rgb(palette.Secondary), Rgb(palette.Tertiary),
                Rgb(palette.OnPrimary));
            for (var i = 0; i < stops.Length &&
                 i < dialogueGradient.GradientStops.Count; i++)
                dialogueGradient.GradientStops[i].Color =
                    Color.FromRgb(stops[i].R, stops[i].G,
                        stops[i].B);
            dialogueGradient.Opacity =
                Announcements.GlowWashOpacity;
        }
    }

    private void ClipAnnouncementGlow()
    {
        var width = DialogueGlowSurface.ActualWidth;
        var height = DialogueGlowSurface.ActualHeight;
        if (width <= 0 || height <= 0) return;
        DialogueGlowSurface.Clip = new RectangleGeometry(
            new Rect(0, 0, width, height), 32.2, 32.2);
        if (DialogueGradientBorder.Background
            is LinearGradientBrush dialogueGradient)
        {
            dialogueGradient.StartPoint = new Point(0, 0);
            dialogueGradient.EndPoint =
                new Point(width * 2, height * 0.6);
        }
        DialogueGlowCanvas.Width = width;
        DialogueGlowCanvas.Height = height;
        DialogueGlowA.Width = DialogueGlowA.Height = width * 1.1;
        Canvas.SetLeft(DialogueGlowA, width * (0.22 - 0.55));
        Canvas.SetTop(DialogueGlowA, height * 0.15 - width * 0.55);
        DialogueGlowB.Width = DialogueGlowB.Height = width;
        Canvas.SetLeft(DialogueGlowB, width * (0.82 - 0.5));
        Canvas.SetTop(DialogueGlowB, height * 0.95 - width * 0.5);
        ApplyAnnouncementGlowPhase();
    }

    private void UpdateAnnouncementGlow()
    {
        var open = _dialogueAnnouncement &&
            DialoguePanel.Visibility == Visibility.Visible;
        DialogueGlowSurface.Visibility = open &&
            !SystemParameters.HighContrast
            ? Visibility.Visible : Visibility.Collapsed;
        var animate = Announcements.ShouldAnimateGlow(
            open, IsVisible,
            WindowState == WindowState.Minimized,
            DonationPanel.Visibility == Visibility.Visible ||
            UpdatePanel.Visibility == Visibility.Visible,
            ReducedMotion, SystemParameters.HighContrast);
        if (animate == _announcementGlowRunning) return;
        if (animate) StartAnnouncementGlow();
        else StopAnnouncementGlow();
    }

    private void StartAnnouncementGlow()
    {
        _announcementGlowRunning = true;
        _announcementGlowPhaseAtStart = _announcementGlowPhase;
        _announcementGlowStartedAt = DateTime.UtcNow;
        _announcementGlowTimer.Start();
        ApplyAnnouncementGlowPhase();
    }

    private void StepAnnouncementGlow()
    {
        if (!_announcementGlowRunning) return;
        _announcementGlowPhase = (_announcementGlowPhaseAtStart +
            (DateTime.UtcNow - _announcementGlowStartedAt)
                .TotalSeconds / DonationGlow.FlowSeconds) % 1;
        ApplyAnnouncementGlowPhase();
    }

    private void StopAnnouncementGlow()
    {
        // Freeze where it stands: settle the phase first, so
        // the parked wash and the next resume both continue
        // from the pose on screen.
        StepAnnouncementGlow();
        _announcementGlowRunning = false;
        _announcementGlowTimer.Stop();
        ApplyAnnouncementGlowPhase();
    }

    private void ApplyAnnouncementGlowPhase()
    {
        _announcementGradientTransform.X =
            -4 * _announcementGlowPhase *
            DialogueGlowSurface.ActualWidth;
        var drift = DonationGlow.Drift(_announcementGlowPhase) *
            0.14 * DialogueGlowSurface.ActualWidth;
        _announcementGlowATransform.X = drift;
        _announcementGlowBTransform.X = -drift;
    }

    // ---- session steps and log sheet ----
    // Android stage accents exact: entry primary, list and net
    // blend secondary with tertiary, test secondary, pool and
    // clean tertiary, proof blends primary with secondary,
    // chain blends primary with tertiary, state
    // onSurfaceVariant, warn toneOf the cleanness gradient
    // amber. The chip wash, ring and row stroke always carry
    // the stage accent; only the glyph takes the tone tint.
    private Color StepAccent(StepKind kind)
    {
        var palette = _app.Palette;
        return kind switch
        {
            StepKind.Entry => palette.Primary,
            StepKind.List or StepKind.Net =>
                Blend(palette.Secondary, palette.Tertiary, 0.5),
            StepKind.Test => palette.Secondary,
            StepKind.Pool or StepKind.Clean => palette.Tertiary,
            StepKind.Proof =>
                Blend(palette.Primary, palette.Secondary, 0.5),
            StepKind.Chain =>
                Blend(palette.Primary, palette.Tertiary, 0.5),
            StepKind.Warn => Tone(Color.FromRgb(0xC5, 0x7F, 0x0A)),
            _ => palette.OnSurfaceVariant,
        };
    }

    // Android stepTint: good primary, warn toneOf amber, bad
    // error, neutral the stage accent.
    private Color StepTint(SessionStep step) => step.Tone switch
    {
        StepTone.Good => _app.Palette.Primary,
        StepTone.Warn => Tone(Color.FromRgb(0xC5, 0x7F, 0x0A)),
        StepTone.Bad => _app.Palette.Error,
        _ => StepAccent(step.Kind),
    };

    // Exact Android ic_step path data, 24 viewport, stroke 1.7.
    private static string StepIconData(StepKind kind) => kind switch
    {
        StepKind.Entry =>
            "M15,3 L19,3 A2,2 0 0 1 21,5 L21,19 A2,2 0 0 1 19,21 L15,21 M10,17 L15,12 L10,7 M15,12 L3,12",
        StepKind.List =>
            "M8,6 L21,6 M8,12 L21,12 M8,18 L21,18 M3,6 L3.1,6 M3,12 L3.1,12 M3,18 L3.1,18",
        StepKind.Test =>
            "M4,16.5 A8.5,8.5 0 0 1 20,16.5 M12,15.5 L15.5,9 M12,15.5 L12.1,15.5",
        StepKind.Pool =>
            "M12,3 L21,8 L12,13 L3,8 Z M4.6,12.6 L12,17 L19.4,12.6",
        StepKind.Proof =>
            "M12,3.5 L19,6 L19,11.5 C19,16.3 16.1,19.2 12,20.5 C7.9,19.2 5,16.3 5,11.5 L5,6 Z M9,11.5 L11.2,13.7 L15.2,9.3",
        StepKind.Chain =>
            "M10,13.5 A5,5 0 0 0 17.5,14 L20.5,11 A5,5 0 0 0 13.4,3.9 L11.7,5.6 M14,10.5 A5,5 0 0 0 6.5,10 L3.5,13 A5,5 0 0 0 10.6,20.1 L12.3,18.4",
        StepKind.Clean =>
            "M12,3 L17.3,8.3 A7.5,7.5 0 1 1 6.7,8.3 Z",
        StepKind.Net =>
            "M2,12 A10,10 0 1 1 22,12 A10,10 0 1 1 2,12 M2,12 L22,12 M12,2 A15.3,15.3 0 0 1 12,22 A15.3,15.3 0 0 1 12,2",
        StepKind.Warn =>
            "M10.3,4 L2.4,17.8 A2,2 0 0 0 4.1,20.8 L19.9,20.8 A2,2 0 0 0 21.6,17.8 L13.7,4 A2,2 0 0 0 10.3,4 Z M12,9.5 L12,13.5 M12,16.9 L12.1,16.9",
        _ =>
            "M2,12 A10,10 0 1 1 22,12 A10,10 0 1 1 2,12 M12,16.5 L12,11.5 M12,7.6 L12.1,7.6",
    };

    private static readonly Dictionary<StepKind, Geometry>
        StepGeometries = new();

    private static Geometry StepGeometry(StepKind kind)
    {
        if (StepGeometries.TryGetValue(kind, out var cached))
            return cached;
        var geometry = Geometry.Parse(StepIconData(kind));
        geometry.Freeze();
        StepGeometries[kind] = geometry;
        return geometry;
    }

    private Border StepRow(SessionStep step)
    {
        var palette = _app.Palette;
        var accent = StepAccent(step.Kind);
        var chipSize = Math.Clamp(ClientWidth * 0.088, 36.8, 50.6);
        var glyphSize = Math.Clamp(ClientWidth * 0.05, 20.7, 29.9);
        var chip = new Border
        {
            Width = chipSize, Height = chipSize,
            CornerRadius = new CornerRadius(chipSize / 2),
            Background = AlphaBrush(accent, 41),
            BorderBrush = AlphaBrush(accent, 115),
            BorderThickness = new Thickness(1),
            VerticalAlignment = VerticalAlignment.Center,
            Child = new Viewbox
            {
                Width = glyphSize, Height = glyphSize,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
                Child = new Canvas
                {
                    Width = 24, Height = 24,
                    Children =
                    {
                        new System.Windows.Shapes.Path
                        {
                            Data = StepGeometry(step.Kind),
                            Stroke = AlphaBrush(StepTint(step), 255),
                            StrokeThickness = 1.7,
                            StrokeStartLineCap = PenLineCap.Round,
                            StrokeEndLineCap = PenLineCap.Round,
                            StrokeLineJoin = PenLineJoin.Round,
                            Fill = Brushes.Transparent,
                        },
                    },
                },
            },
        };
        // Android row order exact: chip, time with dp8 padding
        // both sides, then the text taking the rest. The grid
        // mirrors with the language, so the order is logical.
        var grid = new Grid();
        grid.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        grid.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        grid.Children.Add(chip);
        var time = new TextBlock
        {
            Text = step.At.ToString("HH:mm:ss",
                System.Globalization.CultureInfo.InvariantCulture),
            FontSize = 12,
            Foreground = Role("OnSurfaceVariant"),
            FlowDirection = FlowDirection.LeftToRight,
            Margin = new Thickness(9.2, 0, 9.2, 0),
            VerticalAlignment = VerticalAlignment.Center,
        };
        Grid.SetColumn(time, 1);
        grid.Children.Add(time);
        var text = new TextBlock
        {
            Text = L10n.T(step.Text), FontSize = 14,
            LineHeight = 16.8, TextWrapping = TextWrapping.Wrap,
            VerticalAlignment = VerticalAlignment.Center,
        };
        if (step.Tone is StepTone.Good or StepTone.Bad)
            text.FontFamily = SemiDisplayFont();
        Grid.SetColumn(text, 2);
        grid.Children.Add(text);
        return new Border
        {
            CornerRadius = new CornerRadius(18.4),
            Background = AlphaBrush(palette.SurfaceContainerHigh,
                palette.Dark ? (byte)140 : (byte)191),
            BorderBrush = AlphaBrush(accent, 71),
            BorderThickness = new Thickness(1),
            Padding = new Thickness(ClientWidth * 0.028,
                ClientHeight * 0.009, ClientWidth * 0.028,
                ClientHeight * 0.009),
            Margin = new Thickness(0, 0, 0, ClientHeight * 0.007),
            Child = grid,
        };
    }

    private void RenderLog(AppState state)
    {
        if (LogPanel.Visibility != Visibility.Visible) return;
        SetText(StepsTitle, L10n.T("Session steps"));
        StepsTitle.FontFamily = DisplayFont();
        SetName(LogScroll, L10n.T("Session steps"));
        var signature = L10n.Language + "|" +
            _app.Palette.GetHashCode() + "|" +
            (int)ClientWidth + "x" + (int)ClientHeight;
        var rebuild = signature != _logSignature;
        _logSignature = signature;
        LogEmptyText.Text = L10n.T("Nothing yet this session.");
        LogEmptyText.Visibility = state.Steps.Count == 0
            ? Visibility.Visible : Visibility.Collapsed;
        // Incremental by stable step id: appends add rows, the
        // 120 cap drops from the front, a cleared session
        // rebuilds. Translated text is never compared.
        if (!rebuild && _logRenderedIds.Count > 0 &&
            state.Steps.Count > 0)
        {
            var firstId = state.Steps[0].Id;
            var drop = _logRenderedIds.FindIndex(id => id >= firstId);
            if (drop < 0) rebuild = true;
            else
            {
                for (var i = 0; i < drop; i++)
                    LogRows.Children.RemoveAt(0);
                _logRenderedIds.RemoveRange(0, drop);
                var rendered = _logRenderedIds.Count;
                if (rendered > state.Steps.Count ||
                    (rendered > 0 &&
                     _logRenderedIds[^1] !=
                         state.Steps[rendered - 1].Id))
                    rebuild = true;
                else
                    for (var i = rendered; i < state.Steps.Count; i++)
                    {
                        LogRows.Children.Add(StepRow(state.Steps[i]));
                        _logRenderedIds.Add(state.Steps[i].Id);
                    }
            }
        }
        else if (!rebuild && _logRenderedIds.Count == 0 &&
                 state.Steps.Count > 0)
        {
            foreach (var step in state.Steps)
            {
                LogRows.Children.Add(StepRow(step));
                _logRenderedIds.Add(step.Id);
            }
        }
        else if (state.Steps.Count == 0 && _logRenderedIds.Count > 0)
            rebuild = true;
        if (rebuild)
        {
            var wasPinned = _logPinnedToBottom;
            LogRows.Children.Clear();
            _logRenderedIds.Clear();
            foreach (var step in state.Steps)
            {
                LogRows.Children.Add(StepRow(step));
                _logRenderedIds.Add(step.Id);
            }
            if (wasPinned)
                Dispatcher.BeginInvoke(() => LogScroll.ScrollToBottom(),
                    DispatcherPriority.Loaded);
            return;
        }
        if (_logPinnedToBottom)
            Dispatcher.BeginInvoke(() => LogScroll.ScrollToBottom(),
                DispatcherPriority.Loaded);
    }

    private void OnStatusPill(object sender, RoutedEventArgs e)
    {
        _logPinnedToBottom = true;
        ShowPanel(LogPanel, LogSheet, sheet: true);
        RenderLog(_app.State);
        Dispatcher.BeginInvoke(() => LogScroll.ScrollToBottom(),
            DispatcherPriority.Loaded);
    }

    private void OnLogClose(object sender, RoutedEventArgs e) =>
        HidePanel(LogPanel, LogSheet, sheet: true);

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
            raw = string.Join("\n", _app.State.Steps.Select(step =>
                    step.At.ToString("HH:mm:ss",
                        System.Globalization.CultureInfo
                            .InvariantCulture) + " " + step.Text)
                .Concat(_app.State.LogLines));
        }
        return string.Join("\n", raw.Split('\n')
            .Select(line => DecisiveLog.Redact(line.TrimEnd('\r'))));
    }

    private bool SettingsStagedDiffers()
    {
        var s = _app.Settings;
        // Same digit road as save: Persian digits naming the
        // standing port are not an unsaved change.
        var portText = new string(LanPortBox.Text.Trim().Select(c =>
            c is >= '\u06F0' and <= '\u06F9' ? (char)('0' + c - '\u06F0') :
            c is >= '\u0660' and <= '\u0669' ? (char)('0' + c - '\u0660') :
            c).ToArray());
        return _stagedLanguage != L10n.Language ||
            _stagedTheme != s.ThemeMode ||
            _stagedAccent.ToString() != s.Accent ||
            _stagedMode != _app.Settings.ConnectionMode ||
            _stagedGeoSource != s.GeoSource ||
            _stagedManualBypass != s.ManualBypassText ||
            _stagedRemoteDnsMode != s.RemoteDnsMode ||
            _stagedRemoteDnsCustom != s.RemoteDnsCustom ||
            _stagedDomesticDnsMode != s.DomesticDnsMode ||
            _stagedDomesticDnsCustom != s.DomesticDnsCustom ||
            PureBlackToggle.IsChecked != s.PureBlack ||
            LanToggle.IsChecked != _app.State.LanOn ||
            LanAuthToggle.IsChecked != _app.State.LanAuthenticated ||
            LanUserBox.Text.Trim() != s.LanUser ||
            LanPasswordBox.Password != s.LanPassword ||
            portText != s.SocksPort.ToString() ||
            KillSwitchToggle.IsChecked != s.KillSwitch ||
            RoutingToggle.IsChecked != s.RoutingEnabled ||
            BypassLanToggle.IsChecked != s.BypassLan ||
            SplitToggle.IsChecked != s.SplitEnabled ||
            SplitBypassToggle.IsChecked != s.SplitBypass ||
            !_splitSelected.SetEquals(s.SplitProcesses) ||
            CloseToTrayToggle.IsChecked != s.CloseToTray ||
            TerminalEnvironmentToggle.IsChecked !=
                s.TerminalEnvironment ||
            AutostartToggle.IsChecked != s.Autostart ||
            ConnectOnStartToggle.IsChecked != s.ConnectOnStart;
    }

    private void OnSettingsLogExport(object sender, MouseButtonEventArgs e) =>
        ExportSettingsLog();

    private void OnSettingsLogExportKey(object sender, KeyEventArgs e)
    {
        if (e.Key is not (Key.Enter or Key.Space)) return;
        e.Handled = true;
        ExportSettingsLog();
    }

    private void ExportSettingsLog()
    {
        if (_settingsOpen && SettingsStagedDiffers() && !_logExportWarned)
        {
            _logExportWarned = true;
            SettingsNote.Text = L10n.T(
                "Unsaved settings are not in the log. Tap again to share it anyway.");
            return;
        }
        _logExportWarned = false;
        if (SaveLog() is { } note)
        {
            _settingsNoteTransient = note;
            _settingsNoteUntil = DateTime.UtcNow.AddSeconds(3.5);
            SettingsNote.Text = note;
            ArmTransientTimer();
        }
    }

    private string? SaveLog()
    {
        var dialogue = new Microsoft.Win32.SaveFileDialog
        {
            Title = L10n.T("Share log"),
            FileName = "wayout-log.txt",
            Filter = L10n.T("Text files") + " (*.txt)|*.txt|" +
                L10n.T("All files") + " (*.*)|*.*",
        };
        if (dialogue.ShowDialog(this) != true) return null;
        try
        {
            File.WriteAllText(dialogue.FileName, LogExportText());
            return dialogue.FileName;
        }
        catch { return L10n.T("Failed"); }
    }

    // ---- speed test sheet ----
    // Android gauge tween state: each value tweens from wherever
    // it stands to the new target over 450ms on the decelerate
    // curve, restarted by every new sample, curves and center
    // number riding together. Live is its own value, so a phase
    // change tweens the center to the next phase or to zero
    // instead of jumping between the two result curves.
    private sealed class GaugeTween
    {
        public double Shown;
        public double From;
        public double Target;
        public DateTime Start = DateTime.MinValue;
    }
    private readonly GaugeTween _gaugeDown = new();
    private readonly GaugeTween _gaugeUp = new();
    private readonly GaugeTween _gaugeLive = new();
    private DateTime _gaugeEffectStart = DateTime.MinValue;
    private DateTime _speedDoneAt = DateTime.MinValue;
    private bool _gaugeLoop;

    private void RetargetGauge(GaugeTween tween, double target)
    {
        if (tween.Target == target && tween.Start != DateTime.MinValue)
            return;
        tween.From = tween.Shown;
        tween.Target = target;
        tween.Start = DateTime.UtcNow;
        if (ReducedMotion) tween.Shown = target;
    }

    private static void StepGauge(GaugeTween tween, DateTime now)
    {
        if (ReducedMotion)
        {
            tween.Shown = tween.Target;
            return;
        }
        var t = Math.Clamp(
            (now - tween.Start).TotalMilliseconds / 450, 0, 1);
        // Android DecelerateInterpolator, factor 1.
        var eased = 1 - (1 - t) * (1 - t);
        tween.Shown = tween.From +
            (tween.Target - tween.From) * eased;
        if (t >= 1) tween.Shown = tween.Target;
    }

    private void StaggerIn(Panel panel)
    {
        if (ReducedMotion) return;
        var index = 0;
        foreach (var child in panel.Children.OfType<FrameworkElement>())
        {
            // Android delay rides the child index, gone children
            // included, so a hidden card still holds its slot.
            var slot = index++;
            if (child.Visibility != Visibility.Visible) continue;
            var transform = child.RenderTransform as TranslateTransform
                ?? new TranslateTransform();
            child.RenderTransform = transform;
            child.BeginAnimation(OpacityProperty, null);
            transform.BeginAnimation(TranslateTransform.YProperty, null);
            child.Opacity = 0;
            transform.Y = ClientHeight * 0.012;
            var delay = TimeSpan.FromMilliseconds(50 * slot);
            var fade = new DoubleAnimation(0, 1, Motion)
            {
                BeginTime = delay,
                EasingFunction = EmphasizedDecelerate.Instance,
            };
            var rise = new DoubleAnimation(
                ClientHeight * 0.012, 0, Motion)
            {
                BeginTime = delay,
                EasingFunction = EmphasizedDecelerate.Instance,
            };
            child.BeginAnimation(OpacityProperty, fade);
            transform.BeginAnimation(TranslateTransform.YProperty, rise);
        }
    }

    // Provider, then the flag drawing before the server
    // country, then city, colo and sponsor: prefix, code and
    // suffix for SetFlagText, so the flag sits mid-line exactly
    // where Android puts its flag emoji.
    private (string Prefix, string Code, string Suffix)
        SpeedServerText()
    {
        var provider = SpeedTestRunner.ProviderLabel(_speedProvider);
        var p = _speedProgress;
        if (p is null) return ("", "", provider);
        var tail = new List<string>();
        if (p.ServerCountry.Length > 0)
            tail.Add(L10n.CountryName(p.ServerCountry,
                Countries.Of(p.ServerCountry)?.EnglishName
                ?? p.ServerCountry));
        if (p.ServerCity.Length > 0) tail.Add(p.ServerCity);
        if (p.ServerColo.Length > 0) tail.Add(p.ServerColo);
        if (p.ServerSponsor.Length > 0) tail.Add(p.ServerSponsor);
        return p.ServerCountry.Length > 0
            ? (provider + " · ", p.ServerCountry,
               string.Join(" · ", tail))
            : ("", "", string.Join(" · ",
                  new[] { provider }.Concat(tail)));
    }

    // Android resetResults: a provider or size change clears
    // the standing result, tiles, gauge and Test Again label,
    // so the previous run never reads as this choice's result.
    private void ResetSpeedResults()
    {
        _speedResult = null;
        _speedProgress = null;
        _speedNote = "";
        _speedDownNow = 0;
        _speedUpNow = 0;
        _speedDoneAt = DateTime.MinValue;
        foreach (var tween in new[]
                 { _gaugeDown, _gaugeUp, _gaugeLive })
        {
            tween.Shown = 0;
            tween.From = 0;
            tween.Target = 0;
            tween.Start = DateTime.MinValue;
        }
    }

    private void RenderSpeed(AppState state, FontFamily display)
    {
        SetName(SpeedScroll, L10n.T("Speed Test"));
        SetText(SpeedSheetTitle, L10n.T("Speed Test"));
        SpeedSheetTitle.FontFamily = display;
        SetText(SpeedExitLabel, L10n.T("Exit Node"));
        SetText(SpeedConfigLabel, L10n.T("Config"));
        SetText(SpeedRouteLabel, L10n.T("Route"));
        SetText(SpeedServerLabel, L10n.T("Test Server"));
        // Android exitIdentity ladder exact: proven country
        // and IP together, else the IP alone, else the config
        // name, else Current exit. A country with no proven
        // IP never stands as the exit. The Config row is that
        // same active name with full room, separate from exit
        // identity because a remark can claim the wrong country.
        var proven = state.ExitCountryCode.Length > 0 &&
            state.ExitIp.Length > 0;
        var exit = proven
            ? L10n.CountryName(state.ExitCountryCode,
                  Countries.Of(state.ExitCountryCode)?.EnglishName
                  ?? state.ExitCountryCode) +
              " · " + state.ExitIp
            : state.ExitIp.Length > 0 ? state.ExitIp
            : state.ServingConfigName.Length > 0
                ? state.ServingConfigName : L10n.T("Current exit");
        SetFlagText(SpeedExitValue, "",
            proven ? state.ExitCountryCode : "", exit);
        SetText(SpeedConfigValue,
            state.ServingConfigName.Length > 0
                ? state.ServingConfigName : L10n.T("Current exit"));
        SetText(SpeedRouteValue, L10n.T("Chained via Aether"));
        var server = SpeedServerText();
        SetFlagText(SpeedServerValue, server.Prefix, server.Code,
            server.Suffix);
        // Android info values: Body semibold display, gravity
        // END, so alignment flips with the language.
        foreach (var value in new[] { SpeedExitValue, SpeedConfigValue,
                     SpeedRouteValue, SpeedServerValue })
        {
            value.FontFamily = SemiDisplayFont();
            value.TextAlignment = TextAlignment.Right;
        }
        // Legend: dot marginEnd dp4, label paddingEnd dp16 on
        // every label including the last, logical sides.
        foreach (var dot in new[] { SpeedLegendDelayDot,
                     SpeedLegendDownDot, SpeedLegendUpDot })
            dot.Margin = new Thickness(0, 0, 4.6, 0);
        foreach (var label in new[] { SpeedLegendDelay,
                     SpeedLegendDown, SpeedLegendUp })
            label.Margin = new Thickness(0, 0, 18.4, 0);
        SetText(SpeedDownTitle, "↓ " + L10n.T("Download"));
        SetText(SpeedUpTitle, "↑ " + L10n.T("Upload"));
        SetText(DelayTitle, L10n.T("Delay"));
        SetText(JitterTitle, L10n.T("Jitter"));
        SetText(SpeedLegendDelay, L10n.T("Delay"));
        SetText(SpeedLegendDown, L10n.T("Download"));
        SetText(SpeedLegendUp, L10n.T("Upload"));
        foreach (var title in new[] { SpeedDownTitle, SpeedUpTitle,
                     DelayTitle, JitterTitle, SpeedResultDown,
                     SpeedResultUp, DelayText, JitterText })
            title.FontFamily = display;
        if (_speedProviderChips.Count == 0)
        {
            for (var i = 0; i < 3; i++)
            {
                var provider = (SpeedProvider)i;
                var chip = new Button
                {
                    Style = (Style)FindResource("ChipButton"),
                    FontFamily = display,
                };
                chip.Click += (_, _) =>
                {
                    // Android chip road: tapping the standing
                    // provider changes nothing, results included.
                    if (_speedCts is not null ||
                        _speedProvider == provider) return;
                    _speedProvider = provider;
                    ResetSpeedResults();
                    RenderSpeed(_app.State, DisplayFont());
                };
                _speedProviderChips.Add(chip);
                SpeedProviderRows.Children.Add(chip);
            }
        }
        for (var i = 0; i < _speedProviderChips.Count; i++)
        {
            var chip = _speedProviderChips[i];
            var selected = (SpeedProvider)i == _speedProvider;
            var providerLabel = SpeedTestRunner.ProviderLabel(
                (SpeedProvider)i);
            SetContent(chip, providerLabel);
            SetName(chip, providerLabel + SelectedSuffix(selected));
            SetAccess(chip, "Alt+" + (i + 1), providerLabel);
            chip.Margin = new Thickness(ClientWidth * 0.01, 0,
                ClientWidth * 0.01, 0);
            chip.Padding = new Thickness(ClientWidth * 0.04,
                ClientHeight * 0.008, ClientWidth * 0.04,
                ClientHeight * 0.008);
            chip.Background = selected
                ? Role("Primary") : Role("SurfaceContainerHigh");
            chip.Foreground = selected
                ? Role("OnPrimary") : Role("OnSurfaceVariant");
            chip.FontFamily = display;
        }
        if (_speedChips.Count == 0)
        {
            for (var i = 0; i < SpeedSize.All.Length; i++)
            {
                SpeedSizeRows.ColumnDefinitions.Add(new ColumnDefinition());
                var index = i;
                var chip = new Button
                {
                    Style = (Style)FindResource("ChipButton"),
                };
                chip.Click += (_, _) =>
                {
                    if (_speedCts is not null ||
                        _speedSizeIndex == index) return;
                    _speedSizeIndex = index;
                    ResetSpeedResults();
                    RenderSpeed(_app.State, DisplayFont());
                };
                Grid.SetColumn(chip, i);
                _speedChips.Add(chip);
                SpeedSizeRows.Children.Add(chip);
            }
        }
        for (var i = 0; i < _speedChips.Count; i++)
        {
            var chip = _speedChips[i];
            var size = SpeedSize.All[i];
            var sizeLabel = size.Name == "Light"
                ? L10n.T("Light test") : size.Name;
            SetContent(chip, sizeLabel);
            SetName(chip, sizeLabel +
                SelectedSuffix(i == _speedSizeIndex));
            SetAccess(chip, "Alt+" + (i + 4), sizeLabel);
            chip.Margin = new Thickness(ClientWidth * 0.008, 0,
                ClientWidth * 0.008, 0);
            chip.Padding = new Thickness(ClientWidth * 0.01,
                ClientHeight * 0.008, ClientWidth * 0.01,
                ClientHeight * 0.008);
            chip.Background = i == _speedSizeIndex
                ? Role("Primary") : Role("SurfaceContainerHigh");
            chip.Foreground = i == _speedSizeIndex
                ? Role("OnPrimary") : Role("OnSurfaceVariant");
            chip.FontFamily = display;
        }
        var picked = SpeedSize.All[_speedSizeIndex];
        var downMb = picked.DownBytes / (1024 * 1024);
        var upMb = picked.UpBytes / (1024 * 1024);
        SetText(SpeedWarningText, picked.Name == "Light"
            ? L10n.T("Light test uses up to 12 MB download and 6 MB upload, 18 MB in total.")
            : L10n.T(
                $"This size uses up to {downMb} MB download and {upMb} MB upload, {downMb + upMb} MB in total. It runs only when you tap Start."));
        SpeedWarningText.Foreground = picked.Name == "Light"
            ? Role("OnSurfaceVariant") : Role("Error");
        SetContent(SpeedButton, _speedCts is not null
            ? L10n.T("■  Stop")
            : _speedResult is not null
                ? L10n.T("▶  Test Again") : L10n.T("▶  Start Test"));
        var speedAction = L10n.T(_speedCts is not null
            ? "Stop speed test"
            : _speedResult is not null
                ? "Run speed test again" : "Start speed test");
        SetName(SpeedButton, speedAction);
        SetAccess(SpeedButton, "Alt+T", speedAction);
        SpeedButton.FontFamily = display;
        SpeedButton.IsEnabled = true;
        var live = _speedProgress;
        var down = live?.DownBps > 0 ? live.DownBps
            : _speedResult?.DownBps ?? 0;
        var up = live?.UpBps > 0 ? live.UpBps
            : _speedResult?.UpBps ?? 0;
        SetText(SpeedResultDown, down > 0
            ? L10n.Counter(FormatSpeedTile(down)) : "-");
        SetText(SpeedResultUp, up > 0
            ? L10n.Counter(FormatSpeedTile(up)) : "-");
        var delay = live?.LatencyMs > 0 ? live.LatencyMs
            : _speedResult?.DelayMs ?? 0;
        var jitter = live?.LatencyMs > 0 ? live.JitterMs
            : _speedResult?.JitterMs ?? 0;
        SetText(DelayText, delay > 0
            ? L10n.Counter(Math.Round(delay) + " ms") : "-");
        SetText(JitterText, delay > 0
            ? L10n.Counter(Math.Round(jitter) + " ms") : "-");
        // Android carries one note view: an error or
        // connect-first note replaces the attribution, never
        // stacks under it.
        SetText(SpeedText, _speedNote);
        SpeedText.Visibility = _speedNote.Length > 0
            ? Visibility.Visible : Visibility.Collapsed;
        SpeedNoteText.Visibility = _speedNote.Length > 0
            ? Visibility.Collapsed : Visibility.Visible;
        SetText(SpeedNoteText, L10n.T(
            "Speed test servers are provided by public third parties. Special thanks to Apple, Cloudflare and Speedtest by Ookla."));
        StyleSpeedTabs();
        DrawSpeedGauge();
    }

    private void DrawSpeedGauge()
    {
        var phase = _speedProgress?.Phase ??
            (_speedResult is not null ? SpeedPhase.Done : SpeedPhase.Idle);
        var downTarget = _speedProgress?.DownBps ??
            _speedResult?.DownBps ?? 0;
        var upTarget = _speedProgress?.UpBps ??
            _speedResult?.UpBps ?? 0;
        var liveTarget = phase is SpeedPhase.Download or
                SpeedPhase.Upload
            ? _speedProgress?.Bps ?? 0 : 0;
        RetargetGauge(_gaugeDown, downTarget);
        RetargetGauge(_gaugeUp, upTarget);
        RetargetGauge(_gaugeLive, liveTarget);
        var now = DateTime.UtcNow;
        StepGauge(_gaugeDown, now);
        StepGauge(_gaugeUp, now);
        StepGauge(_gaugeLive, now);
        // Effects clock: 1600ms linear loop that starts when a
        // phase starts running and stops with it, Android
        // effectAnimator, never a wall-clock phase that jumps
        // into the middle of the shimmer on Start.
        var effectsRunning = !ReducedMotion && phase switch
        {
            SpeedPhase.Connecting => _speedCts is not null,
            SpeedPhase.Latency or SpeedPhase.Download or
                SpeedPhase.Upload => true,
            _ => false,
        };
        if (effectsRunning)
        {
            if (_gaugeEffectStart == DateTime.MinValue)
                _gaugeEffectStart = now;
        }
        else _gaugeEffectStart = DateTime.MinValue;
        SpeedGauge.Palette = _app.Palette;
        // Center paints stay Rajdhani in every language, the
        // Android paint rule; only legend and tiles localize.
        SpeedGauge.DisplayFont =
            _rajdhaniBoldFont ??=
                (FontFamily)FindResource("RajdhaniBold");
        SpeedGauge.SemiFont =
            _rajdhaniFont ??= (FontFamily)FindResource("Rajdhani");
        SpeedGauge.Rtl = L10n.IsRtl;
        SpeedGauge.Phase = phase;
        SpeedGauge.Fraction = _speedProgress?.Fraction ?? 0;
        SpeedGauge.DownMbps = _gaugeDown.Shown / 1e6;
        SpeedGauge.UpMbps = _gaugeUp.Shown / 1e6;
        SpeedGauge.LiveMbps = _gaugeLive.Shown / 1e6;
        SpeedGauge.DelayMs = _speedProgress?.LatencyMs ??
            _speedResult?.DelayMs ?? 0;
        SpeedGauge.Running = _speedCts is not null;
        SpeedGauge.EffectPhase = _gaugeEffectStart ==
                DateTime.MinValue
            ? 0
            : (now - _gaugeEffectStart).TotalMilliseconds % 1600 /
                1600;
        SpeedGauge.DoneAt = _speedDoneAt;
        SpeedGauge.PhaseLabel = SpeedGaugeHooks.PhaseLabel(
            phase, _speedCts is not null);
        // Automation road from the hooks exact: name, value and
        // state localize through L10n.T, the live region speaks
        // politely only when ShouldAnnounce opens the bucket,
        // never on every 100 ms sample. The gauge itself takes
        // no keyboard focus; it is a reading, not a control.
        var description = SpeedGaugeHooks.Describe(
            phase, _speedCts is not null,
            _speedProgress?.Fraction ?? 0,
            SpeedGauge.DownMbps, SpeedGauge.UpMbps,
            SpeedGauge.LiveMbps, SpeedGauge.DelayMs,
            _speedProgress?.JitterMs ?? _speedResult?.JitterMs ?? 0,
            L10n.T);
        SetName(SpeedGauge, description.Name);
        SetHelp(SpeedGauge, description.EnglishValue);
        if (AutomationProperties.GetItemStatus(SpeedGauge) !=
            description.EnglishState)
            AutomationProperties.SetItemStatus(
                SpeedGauge, description.EnglishState);
        if (AutomationProperties.GetLiveSetting(SpeedGauge) !=
            AutomationLiveSetting.Polite)
            AutomationProperties.SetLiveSetting(
                SpeedGauge, AutomationLiveSetting.Polite);
        if (SpeedPanel.Visibility == Visibility.Visible &&
            SpeedGaugeHooks.ShouldAnnounce(
                _speedGaugeAnnouncementKey, description))
        {
            _speedGaugeAnnouncementKey = description.AnnouncementKey;
            UIElementAutomationPeer.FromElement(SpeedGauge)
                ?.RaiseAutomationEvent(
                    AutomationEvents.LiveRegionChanged);
        }
        SpeedGauge.InvalidateVisual();
        if (!ReducedMotion &&
            (_gaugeDown.Shown != _gaugeDown.Target ||
             _gaugeUp.Shown != _gaugeUp.Target ||
             _gaugeLive.Shown != _gaugeLive.Target ||
             effectsRunning ||
             (_speedDoneAt != DateTime.MinValue &&
              now - _speedDoneAt <
                  TimeSpan.FromMilliseconds(900))))
            EnsureGaugeLoop();
    }

    private void EnsureGaugeLoop()
    {
        if (_gaugeLoop) return;
        _gaugeLoop = true;
        CompositionTarget.Rendering += OnGaugeRendering;
    }

    private DateTime _gaugeLastDraw = DateTime.MinValue;

    private void OnGaugeRendering(object? sender, EventArgs e)
    {
        // About 30fps like the hero heartbeat: composition can
        // run at 240Hz and the gauge tween reads identical.
        var tick = DateTime.UtcNow;
        if (tick - _gaugeLastDraw < TimeSpan.FromMilliseconds(33))
            return;
        _gaugeLastDraw = tick;
        DrawSpeedGauge();
        var now = DateTime.UtcNow;
        var burstLive = !ReducedMotion &&
            _speedDoneAt != DateTime.MinValue &&
            now - _speedDoneAt < TimeSpan.FromMilliseconds(900);
        if (_speedCts is null && !burstLive &&
            _gaugeDown.Shown == _gaugeDown.Target &&
            _gaugeUp.Shown == _gaugeUp.Target &&
            _gaugeLive.Shown == _gaugeLive.Target)
        {
            CompositionTarget.Rendering -= OnGaugeRendering;
            _gaugeLoop = false;
        }
    }

    private void OnTrafficCardKey(object sender, KeyEventArgs e)
    {
        if (e.Key is not (Key.Enter or Key.Space)) return;
        e.Handled = true;
        ShowPanel(SpeedPanel, SpeedSheet, sheet: true);
        RenderSpeed(_app.State, DisplayFont());
        StaggerIn(SpeedContent);
    }

    private void OnTrafficCard(object sender, MouseButtonEventArgs e)
    {
        // Press capture can deliver the release outside the
        // card after a drag out; that is a cancelled tap, the
        // Android click road, not an open.
        var point = e.GetPosition(TrafficCard);
        if (point.X < 0 || point.Y < 0 ||
            point.X > TrafficCard.ActualWidth ||
            point.Y > TrafficCard.ActualHeight)
            return;
        ShowPanel(SpeedPanel, SpeedSheet, sheet: true);
        RenderSpeed(_app.State, DisplayFont());
        StaggerIn(SpeedContent);
    }

    private void OnSpeedClose(object sender, RoutedEventArgs e) =>
        HidePanel(SpeedPanel, SpeedSheet, sheet: true);

    // ---- connections tab, Android grouping parity ----
    // Speed plot sheet two swipeable tabs: Speed Test first,
    // Connections second. App cards group by process, chips
    // are Active, Closed, TCP, UDP with both protocols on and
    // the last enabled locked on. Totals are tap bytes only;
    // TUN groups show process rates and say so. Poll 1s only
    // while sheet and tab are foreground; destinations and
    // totals memory-only, cleared at the disconnect landing.
    private bool _connectionsTab;
    private ConnectionsFilterState _connectionsFilterState =
        ConnectionsFilterState.Default;
    private HashSet<string> _connectionsExpanded = new();
    private bool _connectionsExpansionSeeded;
    private string? _connectionsRenderKey;
    private DateTime _connectionsAnimatingUntil;
    private DispatcherTimer? _connectionsTimer;
    private WrapPanel? _connectionsChipsPanel;
    private TextBlock? _connectionsNote;
    // Swipe pager state, Android SwipePagerLayout adapted to
    // pointer: touch and mouse drag the pages together, the
    // chips stay the click road. Decision math is
    // ConnectionsPagerMath, never re-derived here.
    private readonly TranslateTransform _speedPageTransform = new();
    private readonly TranslateTransform _connectionsPageTransform =
        new();
    private const double PagerSlop = 10;
    private const double PagerMinFlingVelocity = 400;
    private bool _pagerTracking;
    private bool _pagerDragging;
    private int _pagerNeighbor = -1;
    private double _pagerStartX;
    private double _pagerStartY;
    private double _pagerRebase;
    private double _pagerDx;
    private readonly List<(DateTime At, double X)> _pagerSamples =
        new();
    private DateTime _pagerSuppressClickUntil;
    private int _pagerSettleGeneration;

    private void WireSpeedPager()
    {
        SpeedScroll.RenderTransform = _speedPageTransform;
        ConnectionsScroll.RenderTransform =
            _connectionsPageTransform;
        SpeedPager.PreviewTouchDown += (_, e) =>
        {
            var point = e.GetTouchPoint(SpeedPager).Position;
            PagerDown(point.X, point.Y);
        };
        SpeedPager.PreviewTouchMove += (_, e) =>
        {
            var point = e.GetTouchPoint(SpeedPager).Position;
            if (PagerMove(point.X, point.Y)) e.Handled = true;
        };
        SpeedPager.PreviewTouchUp += (_, e) =>
        {
            if (PagerUp(cancelled: false)) e.Handled = true;
        };
        SpeedPager.PreviewMouseLeftButtonDown += (_, e) =>
        {
            var point = e.GetPosition(SpeedPager);
            PagerDown(point.X, point.Y);
        };
        SpeedPager.PreviewMouseMove += (_, e) =>
        {
            if (e.LeftButton != MouseButtonState.Pressed) return;
            var point = e.GetPosition(SpeedPager);
            if (PagerMove(point.X, point.Y)) e.Handled = true;
        };
        SpeedPager.PreviewMouseLeftButtonUp += (_, e) =>
        {
            if (PagerUp(cancelled: false)) e.Handled = true;
        };
    }

    private int PagerCurrentPage => _connectionsTab ? 1 : 0;

    private ScrollViewer PagerPage(int page) =>
        page == 1 ? ConnectionsScroll : SpeedScroll;

    private TranslateTransform PagerTransform(int page) =>
        page == 1 ? _connectionsPageTransform : _speedPageTransform;

    private void PagerDown(double x, double y)
    {
        _pagerTracking = true;
        _pagerDragging = false;
        _pagerNeighbor = -1;
        _pagerStartX = x;
        _pagerStartY = y;
        _pagerRebase = 0;
        _pagerDx = 0;
        _pagerSamples.Clear();
        _pagerSamples.Add((DateTime.UtcNow, x));
    }

    private bool PagerMove(double x, double y)
    {
        if (!_pagerTracking) return false;
        var now = DateTime.UtcNow;
        _pagerSamples.Add((now, x));
        _pagerSamples.RemoveAll(
            sample => now - sample.At > TimeSpan.FromMilliseconds(100));
        var dx = x - _pagerStartX;
        var dy = y - _pagerStartY;
        var width = Math.Max(1, SpeedPager.ActualWidth);
        if (!_pagerDragging)
        {
            var neighbor = ConnectionsPagerMath.NeighborFor(
                PagerCurrentPage, 2, dx, L10n.IsRtl);
            if (!ConnectionsPagerMath.ShouldStartDrag(
                    dx, dy, PagerSlop, neighbor))
                return false;
            _pagerDragging = true;
            _pagerNeighbor = neighbor;
            // Rebase past the slop so the page does not jump
            // on takeover.
            _pagerRebase = Math.Sign(dx) * PagerSlop;
            _pagerSettleGeneration++;
            PagerPage(PagerCurrentPage).Visibility =
                Visibility.Visible;
            PagerPage(neighbor).Visibility = Visibility.Visible;
            SpeedPager.CaptureMouse();
        }
        _pagerDx = ConnectionsPagerMath.ClampDrag(
            dx - _pagerRebase, width);
        var forward = _pagerNeighbor > PagerCurrentPage;
        var sign = ConnectionsPagerMath.IncomingSideSign(
            forward, L10n.IsRtl);
        PagerTransform(PagerCurrentPage).X = _pagerDx;
        PagerTransform(_pagerNeighbor).X = _pagerDx + sign * width;
        return true;
    }

    private bool PagerUp(bool cancelled)
    {
        var wasDragging = _pagerDragging;
        _pagerTracking = false;
        _pagerDragging = false;
        if (!wasDragging) return false;
        SpeedPager.ReleaseMouseCapture();
        // A swipe ending on a card header must not toggle it.
        _pagerSuppressClickUntil =
            DateTime.UtcNow.AddMilliseconds(350);
        var width = Math.Max(1, SpeedPager.ActualWidth);
        var velocity = 0.0;
        if (_pagerSamples.Count > 1)
        {
            var first = _pagerSamples[0];
            var last = _pagerSamples[^1];
            var seconds = (last.At - first.At).TotalSeconds;
            if (seconds > 0.001)
                velocity = (last.X - first.X) / seconds;
        }
        var commit = ConnectionsPagerMath.ShouldCommit(
            _pagerDx, width, velocity, PagerMinFlingVelocity,
            cancelled);
        SettlePager(commit ? _pagerNeighbor : PagerCurrentPage);
        return true;
    }

    // Settle both pages to rest on the gentle standard
    // curve; reduced motion lands instantly, drag still
    // followed the finger. ShowSpeedTab is the one landing.
    private void SettlePager(int targetPage)
    {
        var current = PagerCurrentPage;
        var width = Math.Max(1, SpeedPager.ActualWidth);
        if (ReducedMotion || targetPage == current &&
                Math.Abs(PagerTransform(current).X) < 0.5)
        {
            LandSpeedTab(targetPage == 1);
            return;
        }
        var generation = ++_pagerSettleGeneration;
        var forward = targetPage > current;
        var sign = ConnectionsPagerMath.IncomingSideSign(
            forward, L10n.IsRtl);
        PagerPage(current).Visibility = Visibility.Visible;
        PagerPage(targetPage).Visibility = Visibility.Visible;
        if (targetPage != current &&
            Math.Abs(PagerTransform(targetPage).X) < 0.5 &&
            Math.Abs(PagerTransform(current).X) < 0.5)
            PagerTransform(targetPage).X = sign * width;
        var duration = new Duration(TimeSpan.FromMilliseconds(
            ConnectionsPagerMath.SettleMs));
        var leaving = new DoubleAnimation(
            PagerTransform(current).X,
            targetPage == current ? 0 : -sign * width, duration)
            { EasingFunction = StandardEasing.Instance };
        var arriving = new DoubleAnimation(
            PagerTransform(targetPage).X, 0, duration)
            { EasingFunction = StandardEasing.Instance };
        arriving.Completed += (_, _) =>
        {
            if (generation != _pagerSettleGeneration) return;
            LandSpeedTab(targetPage == 1);
        };
        PagerTransform(current).BeginAnimation(
            TranslateTransform.XProperty, leaving);
        PagerTransform(targetPage).BeginAnimation(
            TranslateTransform.XProperty, arriving);
    }

    private void OnSpeedTab(object sender, RoutedEventArgs e) =>
        ShowSpeedTab(connections: false);

    private void OnConnectionsTab(object sender, RoutedEventArgs e) =>
        ShowSpeedTab(connections: true);

    private void ShowSpeedTab(bool connections)
    {
        var target = connections ? 1 : 0;
        if (target != PagerCurrentPage && !ReducedMotion &&
            SpeedPanel.Visibility == Visibility.Visible &&
            SpeedPager.ActualWidth > 0)
        {
            SettlePager(target);
            return;
        }
        LandSpeedTab(connections);
    }

    private void LandSpeedTab(bool connections)
    {
        _pagerSettleGeneration++;
        _connectionsTab = connections;
        _speedPageTransform.BeginAnimation(
            TranslateTransform.XProperty, null);
        _connectionsPageTransform.BeginAnimation(
            TranslateTransform.XProperty, null);
        _speedPageTransform.X = 0;
        _connectionsPageTransform.X = 0;
        SpeedScroll.Visibility = connections
            ? Visibility.Collapsed : Visibility.Visible;
        ConnectionsScroll.Visibility = connections
            ? Visibility.Visible : Visibility.Collapsed;
        StyleSpeedTabs();
        if (connections)
        {
            RenderConnections();
            _connectionsTimer ??= new DispatcherTimer
            {
                Interval = TimeSpan.FromSeconds(1),
            };
            _connectionsTimer.Tick -= OnConnectionsTick;
            _connectionsTimer.Tick += OnConnectionsTick;
            _connectionsTimer.Start();
        }
        else _connectionsTimer?.Stop();
    }

    private void OnConnectionsTick(object? sender, EventArgs e)
    {
        if (SpeedPanel.Visibility != Visibility.Visible ||
            !_connectionsTab)
        {
            _connectionsTimer?.Stop();
            return;
        }
        // Never rebuild mid-expand.
        if (DateTime.UtcNow < _connectionsAnimatingUntil) return;
        RenderConnections();
    }

    private void StyleSpeedTabs()
    {
        var display = DisplayFont();
        foreach (var (button, label, selected) in new[]
                 {
                     (SpeedTabButton, "Speed Test", !_connectionsTab),
                     (ConnectionsTabButton, "Connections",
                         _connectionsTab),
                 })
        {
            SetContent(button, L10n.T(label));
            SetName(button, L10n.T(label) +
                SelectedSuffix(selected));
            button.FontFamily = display;
            button.Background = selected
                ? Role("Primary") : Role("SurfaceContainerHigh");
            button.Foreground = selected
                ? Role("OnPrimary") : Role("OnSurfaceVariant");
        }
        SetText(SpeedSheetTitle, L10n.T(_connectionsTab
            ? "Connections" : "Speed Test"));
    }

    private void RenderConnections()
    {
        StyleSpeedTabs();
        var state = _app.State;
        var exitLabel = string.Join(" · ", new[]
            {
                state.ExitCountryCode.Length > 0
                    ? L10n.CountryName(state.ExitCountryCode,
                        Countries.Of(state.ExitCountryCode)
                            ?.EnglishName ?? state.ExitCountryCode)
                    : "",
                state.ServingConfigName,
            }.Where(s => s.Length > 0));
        var result = Connections.GroupedSnapshot(
            state.SocksPort, _connectionsFilterState,
            _connectionsExpanded, _connectionsExpansionSeeded,
            exitLabel,
            $"{L10n.Language}|{_app.Palette.GetHashCode()}");
        _connectionsExpanded = new HashSet<string>(
            result.ExpandedKeys, StringComparer.Ordinal);
        _connectionsExpansionSeeded = result.ExpansionSeeded;
        EnsureConnectionsChrome();
        BuildConnectionsChips(result);
        _connectionsNote!.Text = L10n.T(
            result.Groups.Any(g => !g.TotalsComplete)
                ? "Totals count proxy traffic since connect. VPN traffic shows rates only. Connections stay in memory only."
                : "Totals count traffic since connect. Connections stay in memory only.");
        // Signature skip: chips and note restyled above, the
        // cards stand still on an idle page.
        if (result.RenderKey == _connectionsRenderKey &&
            ConnectionsContent.Children.Count > 2)
            return;
        _connectionsRenderKey = result.RenderKey;
        while (ConnectionsContent.Children.Count > 2)
            ConnectionsContent.Children.RemoveAt(2);
        if (!result.HasShownConnections)
        {
            ConnectionsContent.Children.Add(new TextBlock
            {
                Text = L10n.T(result.HasAnyConnections
                    ? "No connections match this filter"
                    : "No connections"),
                FontSize = 16,
                TextAlignment = TextAlignment.Center,
                Foreground = Role("OnSurfaceVariant"),
                Margin = new Thickness(0, 27.6, 0, 27.6),
                TextWrapping = TextWrapping.Wrap,
            });
            return;
        }
        for (var i = 0; i < result.Groups.Count; i++)
            ConnectionsContent.Children.Add(
                ConnectionGroupCard(result.Groups[i], i > 0));
        if (result.SkippedGroupCount > 0)
            ConnectionsContent.Children.Add(new TextBlock
            {
                Text = L10n.T($"+{result.SkippedGroupCount} more"),
                FontSize = 14,
                TextAlignment = TextAlignment.Center,
                Foreground = Role("OnSurfaceVariant"),
                Margin = new Thickness(0, 9.2, 0, 9.2),
            });
    }

    private void EnsureConnectionsChrome()
    {
        if (_connectionsChipsPanel is not null &&
            ConnectionsContent.Children.Count >= 2 &&
            ReferenceEquals(ConnectionsContent.Children[0],
                _connectionsChipsPanel))
            return;
        ConnectionsContent.Children.Clear();
        _connectionsRenderKey = null;
        _connectionsChipsPanel = new WrapPanel
        {
            Orientation = Orientation.Horizontal,
            HorizontalAlignment = HorizontalAlignment.Center,
        };
        _connectionsNote = new TextBlock
        {
            FontSize = 14,
            TextAlignment = TextAlignment.Center,
            Foreground = Role("OnSurfaceVariant"),
            Margin = new Thickness(0, 9.2, 0, 9.2),
            TextWrapping = TextWrapping.Wrap,
        };
        ConnectionsContent.Children.Add(_connectionsChipsPanel);
        ConnectionsContent.Children.Add(_connectionsNote);
    }

    private void BuildConnectionsChips(
        ConnectionsGroupingResult result)
    {
        var filter = _connectionsFilterState.Normalized;
        var chips = new (string Label, bool On, Action Tap)[]
        {
            ($"{L10n.T("Active")} " +
                L10n.Counter(result.ActiveChipCount.ToString()),
                filter.Tab == ConnectionsTab.Active,
                () => _connectionsFilterState =
                    _connectionsFilterState.SelectTab(
                        ConnectionsTab.Active)),
            ($"{L10n.T("Closed")} " +
                L10n.Counter(result.ClosedChipCount.ToString()),
                filter.Tab == ConnectionsTab.Closed,
                () => _connectionsFilterState =
                    _connectionsFilterState.SelectTab(
                        ConnectionsTab.Closed)),
            // TCP and UDP stay untranslated in every language.
            ("TCP", filter.TcpOn,
                () => _connectionsFilterState =
                    _connectionsFilterState.ToggleTcp()),
            ("UDP", filter.UdpOn,
                () => _connectionsFilterState =
                    _connectionsFilterState.ToggleUdp()),
        };
        _connectionsChipsPanel!.Children.Clear();
        foreach (var (label, on, tap) in chips)
        {
            var chip = new Button
            {
                Style = (Style)FindResource("ChipButton"),
                FontFamily = DisplayFont(),
                Margin = new Thickness(4.6, 0, 4.6, 0),
                Background = on
                    ? Role("Primary") : Role("SurfaceContainerHigh"),
                Foreground = on
                    ? Role("OnPrimary") : Role("OnSurfaceVariant"),
            };
            SetContent(chip, label);
            SetName(chip, label + SelectedSuffix(on));
            chip.Click += (_, _) =>
            {
                tap();
                RenderConnections();
            };
            _connectionsChipsPanel.Children.Add(chip);
        }
    }

    private Border ConnectionGroupCard(
        ConnectionAppGroup group, bool topMargin)
    {
        var stack = new StackPanel();
        var card = CleanCard(stack,
            group.Expanded ? _app.Palette.Primary : null,
            topMargin);
        var name = group.IsUnknown || group.ProcessName.Length == 0
            ? L10n.T("Unknown app") : group.ProcessName;
        var headerGrid = new Grid();
        headerGrid.RowDefinitions.Add(
            new RowDefinition { Height = GridLength.Auto });
        headerGrid.RowDefinitions.Add(
            new RowDefinition { Height = GridLength.Auto });
        headerGrid.RowDefinitions.Add(
            new RowDefinition { Height = GridLength.Auto });
        var top = new Grid();
        top.ColumnDefinitions.Add(
            new ColumnDefinition { Width = GridLength.Auto });
        top.ColumnDefinitions.Add(new ColumnDefinition());
        top.ColumnDefinitions.Add(
            new ColumnDefinition { Width = GridLength.Auto });
        top.ColumnDefinitions.Add(
            new ColumnDefinition { Width = GridLength.Auto });
        var icon = new Image
        {
            Width = 38, Height = 38,
            Margin = new Thickness(0, 0, 13.8, 0),
            Source = SplitIconOf(group.ExePath),
        };
        MarkDecor(icon);
        top.Children.Add(icon);
        var nameBlock = new TextBlock
        {
            Text = name, FontSize = 16,
            FontFamily = SemiDisplayFont(),
            Foreground = Role("OnSurface"),
            VerticalAlignment = VerticalAlignment.Center,
            TextTrimming = TextTrimming.CharacterEllipsis,
        };
        Grid.SetColumn(nameBlock, 1);
        top.Children.Add(nameBlock);
        var activeBlock = new TextBlock
        {
            Text = L10n.T("Active") + " " +
                L10n.Counter(group.ActiveCount.ToString()),
            FontSize = 14,
            Foreground = Role("OnSurfaceVariant"),
            VerticalAlignment = VerticalAlignment.Center,
            Margin = new Thickness(9.2, 0, 9.2, 0),
        };
        Grid.SetColumn(activeBlock, 2);
        top.Children.Add(activeBlock);
        var chevron = new Border
        {
            Tag = "chevron", Width = 36.8, Height = 36.8,
            CornerRadius = new CornerRadius(18.4),
            VerticalAlignment = VerticalAlignment.Center,
            Background = Role("SurfaceContainerHigh"),
            RenderTransformOrigin = new Point(0.5, 0.5),
            RenderTransform = new RotateTransform(
                group.Expanded ? 180 : 0),
            Child = new Viewbox
            {
                Width = 18.4, Height = 18.4,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
                Child = new Canvas
                {
                    Width = 24, Height = 24,
                    Children =
                    {
                        new System.Windows.Shapes.Path
                        {
                            Fill = Role("OnSurfaceVariant"),
                            Data = Geometry.Parse(
                                "M7.41,8.59L12,13.17l4.59,-4.58L18,10l-6,6 -6,-6z"),
                        },
                    },
                },
            },
        };
        MarkDecor(chevron);
        Grid.SetColumn(chevron, 3);
        top.Children.Add(chevron);
        headerGrid.Children.Add(top);
        if (!string.IsNullOrEmpty(group.ExePath))
        {
            // WPF TextTrimming has no middle mode: the path
            // ellipsizes at the end and the full text rides
            // the tooltip. Named adaptation, not middle
            // truncation pretended.
            var path = new TextBlock
            {
                Text = group.ExePath, FontSize = 12,
                Foreground = Role("OnSurfaceVariant"),
                TextTrimming = TextTrimming.CharacterEllipsis,
                FlowDirection = FlowDirection.LeftToRight,
                Margin = new Thickness(0, 4.6, 0, 0),
                ToolTip = group.ExePath,
            };
            Grid.SetRow(path, 1);
            headerGrid.Children.Add(path);
        }
        var totals = ConnectionTotalsColumns(
            group.TotalsSource == ConnectionTotalsSource.None
                ? null : group.SentBytes,
            group.TotalsSource == ConnectionTotalsSource.None
                ? null : group.ReceivedBytes,
            group.UpRate, group.DownRate,
            partial: !group.TotalsComplete &&
                group.TotalsSource != ConnectionTotalsSource.None,
            processRate: group.RateSource is
                ConnectionRateSource.ProcessIoAggregate or
                ConnectionRateSource.Mixed);
        Grid.SetRow(totals, 2);
        headerGrid.Children.Add(totals);
        var header = new Button
        {
            Content = headerGrid,
            Style = (Style)FindResource("RowButton"),
            Padding = new Thickness(0),
        };
        SetName(header, name + ExpandedSuffix(group.Expanded));
        var body = new StackPanel
        {
            Visibility = group.Expanded
                ? Visibility.Visible : Visibility.Collapsed,
        };
        if (group.Expanded) BuildConnectionRows(body, group);
        header.Click += (_, _) =>
        {
            if (DateTime.UtcNow < _pagerSuppressClickUntil)
                return;
            var open = !_connectionsExpanded.Contains(group.Key);
            if (open) _connectionsExpanded.Add(group.Key);
            else _connectionsExpanded.Remove(group.Key);
            if (open && body.Children.Count == 0)
                BuildConnectionRows(body, group);
            _connectionsAnimatingUntil =
                DateTime.UtcNow.AddMilliseconds(510);
            _connectionsRenderKey = null;
            AnimateSubmenuBody(body, open,
                Math.Max(200, SpeedSheet.ActualWidth - 92),
                easing: StandardEasing.Instance);
            if (chevron.RenderTransform is RotateTransform rotate)
            {
                var target = open ? 180 : 0;
                if (ReducedMotion) rotate.Angle = target;
                else rotate.BeginAnimation(
                    RotateTransform.AngleProperty,
                    new DoubleAnimation(rotate.Angle, target, Motion)
                    { EasingFunction = StandardEasing.Instance });
            }
            SetName(header, name + ExpandedSuffix(open));
            PaintConnectionGlow(card, open);
        };
        stack.Children.Add(header);
        stack.Children.Add(body);
        return card;
    }

    // Expanded card glow, the CleanCard wash repainted in
    // place on toggle so the glow follows the tap, not the
    // next one-second tick.
    private void PaintConnectionGlow(Border card, bool glow)
    {
        if (!glow)
        {
            card.Background = Role("SurfaceContainerHigh");
            return;
        }
        var palette = _app.Palette;
        var alpha = palette.Surface == Colors.Black ? (byte)30
            : palette.Dark ? (byte)44 : (byte)30;
        var center = Blend(palette.SurfaceContainerHigh,
            palette.Primary, alpha / 255.0);
        var brush = new RadialGradientBrush(
            new GradientStopCollection
            {
                new(center, 0),
                new(palette.SurfaceContainerHigh, 1),
            })
        { MappingMode = BrushMappingMode.Absolute };
        card.Background = brush;
        void Place()
        {
            if (card.ActualWidth <= 0) return;
            var radius = ClientWidth * 0.85;
            brush.Center = new Point(card.ActualWidth * 0.16, 0);
            brush.GradientOrigin = brush.Center;
            brush.RadiusX = radius;
            brush.RadiusY = radius;
        }
        card.SizeChanged += (_, _) => Place();
        Place();
    }

    // Two equal columns, Sent and Received. Totals never
    // ellipsize: star columns wrap by column. A null total
    // is a number nobody counted, so the column shows the
    // rate alone and never a fake zero.
    private Grid ConnectionTotalsColumns(
        long? sentTotal, long? receivedTotal,
        long upRate, long downRate,
        bool partial, bool processRate)
    {
        var grid = new Grid
        {
            Margin = new Thickness(0, 9.2, 0, 0),
        };
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        var sent = ConnectionTotalColumn("Sent", sentTotal,
            upRate, partial, processRate);
        grid.Children.Add(sent);
        var received = ConnectionTotalColumn("Received",
            receivedTotal, downRate, partial, processRate);
        Grid.SetColumn(received, 1);
        grid.Children.Add(received);
        return grid;
    }

    private StackPanel ConnectionTotalColumn(
        string labelKey, long? total, long rate,
        bool partial, bool processRate)
    {
        var column = new StackPanel
        {
            Margin = new Thickness(0, 0, 9.2, 0),
        };
        column.Children.Add(new TextBlock
        {
            Text = L10n.T(labelKey) + (processRate
                ? " · " + L10n.T("Process rate") : ""),
            FontSize = 12,
            Foreground = Role("OnSurfaceVariant"),
            TextWrapping = TextWrapping.Wrap,
        });
        var value = total is { } bytes
            ? (partial ? "≥ " : "") +
                L10n.Counter(FormatBytes(bytes)) + "\n" +
                L10n.Counter(FormatRate(rate))
            : L10n.Counter(FormatRate(rate));
        column.Children.Add(new TextBlock
        {
            Text = value, FontSize = 14,
            Foreground = Role("OnSurface"),
            TextWrapping = TextWrapping.Wrap,
        });
        return column;
    }

    private void BuildConnectionRows(
        StackPanel body, ConnectionAppGroup group)
    {
        body.Children.Clear();
        foreach (var row in group.Rows)
        {
            var rowStack = new StackPanel
            {
                Margin = new Thickness(0, 13.8, 0, 0),
                Opacity = row.Closed ? 0.6 : 1,
            };
            var top = new Grid();
            top.ColumnDefinitions.Add(new ColumnDefinition());
            top.ColumnDefinitions.Add(
                new ColumnDefinition { Width = GridLength.Auto });
            var title = new TextBlock
            {
                Text = row.Destination, FontSize = 14,
                FontFamily = SemiDisplayFont(),
                Foreground = Role("OnSurface"),
                TextTrimming = TextTrimming.CharacterEllipsis,
                FlowDirection = FlowDirection.LeftToRight,
                ToolTip = row.Destination,
            };
            top.Children.Add(title);
            var age = new TextBlock
            {
                Text = row.Closed
                    ? L10n.T("Closed")
                    : L10n.T(row.AgeText),
                FontSize = 14,
                Foreground = Role("OnSurfaceVariant"),
                Margin = new Thickness(9.2, 0, 0, 0),
            };
            Grid.SetColumn(age, 1);
            top.Children.Add(age);
            rowStack.Children.Add(top);
            if (row.ShowRemoteHost)
                rowStack.Children.Add(new TextBlock
                {
                    Text = row.RemoteHost, FontSize = 12,
                    Foreground = Role("OnSurfaceVariant"),
                    TextTrimming = TextTrimming.CharacterEllipsis,
                    FlowDirection = FlowDirection.LeftToRight,
                    ToolTip = row.RemoteHost,
                });
            rowStack.Children.Add(ConnectionTotalsColumns(
                row.UpTotal, row.DownTotal,
                row.UpRate, row.DownRate,
                partial: false,
                processRate: row.Source ==
                    ConnectionTotalsSource.ProcessIoAggregate));
            if (row.ExitLabel.Length > 0)
            {
                var chipText = new TextBlock
                {
                    FontSize = 14,
                    Foreground = Role("OnSurfaceVariant"),
                    TextTrimming = TextTrimming.CharacterEllipsis,
                };
                SetFlagText(chipText, "",
                    _app.State.ExitCountryCode, row.ExitLabel);
                rowStack.Children.Add(new Border
                {
                    CornerRadius = new CornerRadius(14),
                    Background = AlphaBrush(
                        _app.Palette.Primary, 36),
                    Padding = new Thickness(13.8, 4.6, 13.8, 4.6),
                    Margin = new Thickness(0, 9.2, 0, 0),
                    HorizontalAlignment = HorizontalAlignment.Left,
                    Child = chipText,
                });
            }
            body.Children.Add(rowStack);
        }
        if (group.HiddenRowCount > 0)
            body.Children.Add(new TextBlock
            {
                Text = L10n.T($"+{group.HiddenRowCount} more"),
                FontSize = 14,
                Foreground = Role("OnSurfaceVariant"),
                Margin = new Thickness(0, 9.2, 0, 0),
            });
    }

    private async void OnSpeedTest(object sender, RoutedEventArgs e)
    {
        if (_speedCts is not null)
        {
            _speedCts.Cancel();
            return;
        }
        if (_app.State.State != ConnectionState.Connected)
        {
            _speedNote = L10n.T(
                "Connect first. The test runs through the chained exit.");
            RenderSpeed(_app.State, DisplayFont());
            return;
        }
        var size = SpeedSize.All[Math.Clamp(
            _speedSizeIndex, 0, SpeedSize.All.Length - 1)];
        _speedCts = new CancellationTokenSource();
        _speedExitIp = _app.State.ExitIp;
        _speedConfigName = _app.State.ServingConfigName;
        _speedResult = null;
        _speedProgress = null;
        _speedNote = "";
        _speedDownNow = 0;
        _speedUpNow = 0;
        _speedDoneAt = DateTime.MinValue;
        RenderSpeed(_app.State, DisplayFont());
        EnsureGaugeLoop();
        try
        {
            var runner = new SpeedTestRunner(_app.State.SocksPort);
            var progress = new Progress<SpeedProgress>(p =>
            {
                _speedProgress = p;
                if (p.Phase == SpeedPhase.Download) _speedDownNow = p.Bps;
                if (p.Phase == SpeedPhase.Upload) _speedUpNow = p.Bps;
                if (p.Error.Length > 0) _speedNote = L10n.T(p.Error);
                RenderSpeed(_app.State, DisplayFont());
            });
            _speedResult = await runner.RunAsync(size, _speedProvider,
                progress, _speedCts.Token,
                () => _app.State.State == ConnectionState.Connected);
            _speedDoneAt = DateTime.UtcNow;
            _speedNote = "";
        }
        catch (OperationCanceledException)
        {
            _speedProgress = null;
            _speedNote = "";
        }
        catch
        {
            if (_speedNote.Length == 0)
                _speedNote = L10n.T(
                    "Speed test failed. Check the connection and try again.");
        }
        finally
        {
            _speedCts.Dispose();
            _speedCts = null;
            RenderSpeed(_app.State, DisplayFont());
            EnsureGaugeLoop();
        }
    }

    // ---- IP information sheet ----
    private string _cleanCheckNote = "";
    private bool _cleanChecking;

    // Android cleanCard exact: radius dp20, surfaceContainerHigh,
    // outlineVariant stroke at 0.9 alpha dark and 0.8 light,
    // fraction padding uncapped. Cards after the first carry
    // topMarginParams pctH 0.014; the first card carries none.
    // The glow wash is a radial gradient of radius 0.85 of the
    // window width centered at (0.16, 0) of the card, alpha 30
    // pure black, 44 dark, 30 light, over the tile color.
    private Border CleanCard(UIElement child, Color? glow = null,
        bool topMargin = false)
    {
        var palette = _app.Palette;
        var card = new Border
        {
            CornerRadius = new CornerRadius(23),
            Padding = new Thickness(ClientWidth * 0.042,
                ClientHeight * 0.017, ClientWidth * 0.042,
                ClientHeight * 0.017),
            Margin = topMargin
                ? new Thickness(0, ClientHeight * 0.014, 0, 0)
                : new Thickness(0),
            BorderBrush = AlphaBrush(palette.OutlineVariant,
                palette.Dark ? (byte)230 : (byte)204),
            BorderThickness = new Thickness(1),
            Child = child,
        };
        if (glow is { } color)
        {
            var alpha = palette.Surface == Colors.Black ? (byte)30
                : palette.Dark ? (byte)44 : (byte)30;
            // Wash over the opaque tile, blended at the center
            // stop so one brush carries both layers.
            var center = Blend(palette.SurfaceContainerHigh, color,
                alpha / 255.0);
            var brush = new RadialGradientBrush(
                new GradientStopCollection
                {
                    new(center, 0),
                    new(palette.SurfaceContainerHigh, 1),
                })
            { MappingMode = BrushMappingMode.Absolute };
            card.Background = brush;
            void PlaceGlow()
            {
                if (card.ActualWidth <= 0) return;
                var radius = ClientWidth * 0.85;
                brush.Center = new Point(card.ActualWidth * 0.16, 0);
                brush.GradientOrigin = brush.Center;
                brush.RadiusX = radius;
                brush.RadiusY = radius;
            }
            card.SizeChanged += (_, _) => PlaceGlow();
            PlaceGlow();
        }
        else card.Background = Role("SurfaceContainerHigh");
        ApplyCleanElevation(card);
        return card;
    }

    // Android cleanCard elevation: 2dp in light, zero in dark
    // and pure black. One cached effect per border, removed
    // outright when the theme says flat.
    private void ApplyCleanElevation(Border card)
    {
        if (_app.Palette.Dark)
        {
            card.Effect = null;
            return;
        }
        if (!_cleanShadows.TryGetValue(card, out var shadow))
        {
            shadow = new DropShadowEffect
            {
                Color = Colors.Black, Direction = 270,
                ShadowDepth = 1.15, BlurRadius = 6.9, Opacity = 0.18,
                RenderingBias = RenderingBias.Performance,
            };
            _cleanShadows[card] = shadow;
        }
        card.Effect = shadow;
    }

    private void ApplyCleanCardElevation()
    {
        foreach (var card in new[]
                 { SpeedExitCard, SpeedGaugeCard, SpeedDownTile,
                   SpeedUpTile, DelayTile, JitterTile })
            ApplyCleanElevation(card);
    }

    // WPF has no letter-spacing property; English labels that
    // carry Android letterSpacing ride hair spaces between
    // letters, the Eyebrow road. Other languages unspaced.
    private static string Spaced(string text) =>
        L10n.Language == L10n.English
            ? string.Join("\u200a", text.ToCharArray()) : text;

    private static string TrafficWord(string text) =>
        L10n.Language == L10n.English
            ? string.Join("\u2009", text.ToCharArray()) : text;

    private TextBlock Eyebrow(string text, Color? color = null)
    {
        var spaced = Spaced(text);
        return new TextBlock
        {
            Text = spaced, FontSize = 12,
            FontFamily = DisplayFont(),
            Foreground = color is { } c
                ? AlphaBrush(c, 255) : Role("OnSurfaceVariant"),
        };
    }

    // Android iconChip exact: circle pctW 0.098 at least dp36,
    // fill color at 0.12, stroke color at 0.35, the step-clean
    // glyph full strength at pctW 0.052 at least dp19.
    private Border IconChip(Color color)
    {
        var size = Math.Max(ClientWidth * 0.098, 41.4);
        var glyphSize = Math.Max(ClientWidth * 0.052, 21.85);
        return new Border
        {
            Width = size, Height = size,
            CornerRadius = new CornerRadius(size / 2),
            Background = AlphaBrush(color, 31),
            BorderBrush = AlphaBrush(color, 89),
            BorderThickness = new Thickness(1),
            VerticalAlignment = VerticalAlignment.Center,
            Child = new Viewbox
            {
                Width = glyphSize, Height = glyphSize,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
                Child = new Canvas
                {
                    Width = 24, Height = 24,
                    Children =
                    {
                        new System.Windows.Shapes.Path
                        {
                            Data = StepGeometry(StepKind.Clean),
                            Stroke = AlphaBrush(color, 255),
                            StrokeThickness = 1.7,
                            StrokeStartLineCap = PenLineCap.Round,
                            StrokeEndLineCap = PenLineCap.Round,
                            StrokeLineJoin = PenLineJoin.Round,
                            Fill = Brushes.Transparent,
                        },
                    },
                },
            },
        };
    }

    private Color Tone(Color color)
    {
        // Android toneOf: readable data-color text, lightness
        // clamped to at least 0.72 dark or at most 0.24 light.
        var r = color.R / 255.0;
        var g = color.G / 255.0;
        var b = color.B / 255.0;
        var max = Math.Max(r, Math.Max(g, b));
        var min = Math.Min(r, Math.Min(g, b));
        var lightness = (max + min) / 2;
        var target = _app.Palette.Dark
            ? Math.Max(lightness, 0.72) : Math.Min(lightness, 0.24);
        if (Math.Abs(target - lightness) < 0.001) return color;
        if (max == min)
        {
            var gray = (byte)Math.Round(target * 255);
            return Color.FromRgb(gray, gray, gray);
        }
        var d = max - min;
        var saturation = lightness > 0.5
            ? d / (2 - max - min) : d / (max + min);
        var hue = max == r ? 60 * (((g - b) / d) % 6)
            : max == g ? 60 * ((b - r) / d + 2)
            : 60 * ((r - g) / d + 4);
        hue = (hue + 360) % 360;
        var c = (1 - Math.Abs(2 * target - 1)) * saturation;
        var x = c * (1 - Math.Abs(hue / 60 % 2 - 1));
        var m = target - c / 2;
        var (rr, gg, bb) = hue switch
        {
            < 60 => (c, x, 0.0),
            < 120 => (x, c, 0.0),
            < 180 => (0.0, c, x),
            < 240 => (0.0, x, c),
            < 300 => (x, 0.0, c),
            _ => (c, 0.0, x),
        };
        return Color.FromRgb(
            (byte)Math.Round((rr + m) * 255),
            (byte)Math.Round((gg + m) * 255),
            (byte)Math.Round((bb + m) * 255));
    }

    private void RenderCleanness(AppState state, FontFamily display)
    {
        var connected = state.State == ConnectionState.Connected;
        CleannessSheetTitle.Text = L10n.T("IP information");
        CleannessSheetTitle.FontFamily = display;
        CleannessSheetTitle.Visibility = connected
            ? Visibility.Collapsed : Visibility.Visible;
        if (CleannessPanel.Visibility != Visibility.Visible) return;
        SetName(CleanScroll, L10n.T("IP information"));
        var result = connected && state.Cleanness is { } scored &&
            scored.Ip == state.ExitIp ? scored : null;
        var hash = new HashCode();
        hash.Add(L10n.Language);
        hash.Add(_app.Palette.GetHashCode());
        hash.Add(connected);
        hash.Add(state.ExitIp);
        hash.Add(result?.Ip ?? "");
        hash.Add(result?.FraudScore ?? -1);
        hash.Add(result?.Level ?? "");
        hash.Add(_cleanChecking);
        hash.Add(_cleanCheckNote);
        hash.Add((int)ClientWidth);
        hash.Add((int)ClientHeight);
        if (result is not null)
            foreach (var check in result.Checks)
            {
                hash.Add(check.Group);
                hash.Add(check.Name);
                hash.Add(check.Hit);
            }
        var signature = hash.ToHashCode();
        if (signature == _cleanSignature &&
            CleanContent.Children.Count > 0)
            return;
        _cleanSignature = signature;
        CleanContent.Children.Clear();
        var palette = _app.Palette;

        Border IpCard()
        {
            var grid = new Grid();
            grid.ColumnDefinitions.Add(new ColumnDefinition
                { Width = GridLength.Auto });
            grid.ColumnDefinitions.Add(new ColumnDefinition());
            grid.Children.Add(IconChip(palette.Primary));
            var texts = new StackPanel
            {
                // Android texts paddingStart pctW 0.035 uncapped.
                Margin = new Thickness(ClientWidth * 0.035, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Center,
            };
            texts.Children.Add(Eyebrow(L10n.T("IP ADDRESS")));
            var ipBox = new TextBox
            {
                Text = state.ExitIp, FontSize = 22,
                FontFamily = display, IsReadOnly = true,
                BorderThickness = new Thickness(0),
                Background = Brushes.Transparent,
                Padding = new Thickness(0, 1.15, 0, 0),
                FlowDirection = FlowDirection.LeftToRight,
            };
            SetName(ipBox, L10n.T("IP ADDRESS"));
            texts.Children.Add(ipBox);
            Grid.SetColumn(texts, 1);
            grid.Children.Add(texts);
            return CleanCard(grid);
        }

        if (!connected)
        {
            var grid = new Grid();
            grid.ColumnDefinitions.Add(new ColumnDefinition
                { Width = GridLength.Auto });
            grid.ColumnDefinitions.Add(new ColumnDefinition());
            grid.Children.Add(IconChip(palette.Primary));
            var texts = new StackPanel
            {
                Margin = new Thickness(ClientWidth * 0.035, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Center,
            };
            texts.Children.Add(new TextBlock
            {
                Text = L10n.T("Not connected"), FontSize = 16,
                FontFamily = display,
            });
            texts.Children.Add(new TextBlock
            {
                Text = L10n.T(
                    "Connect first. The exit's IP information appears here."),
                FontSize = 14, TextWrapping = TextWrapping.Wrap,
                LineHeight = 17.5, Margin = new Thickness(0, 2.3, 0, 0),
                Foreground = Role("OnSurfaceVariant"),
            });
            Grid.SetColumn(texts, 1);
            grid.Children.Add(texts);
            CleanContent.Children.Add(
                CleanCard(grid, topMargin: true));
        }
        else if (result is null)
        {
            if (state.ExitIp.Length > 0)
                CleanContent.Children.Add(IpCard());
            var stack = new StackPanel();
            stack.Children.Add(new TextBlock
            {
                Text = _cleanChecking
                    ? L10n.T(
                        "Checking this exit through the connection.")
                    : _cleanCheckNote.Length > 0
                        ? _cleanCheckNote
                        : L10n.T("This exit has not been scored yet."),
                FontSize = 16, TextWrapping = TextWrapping.Wrap,
                FontFamily = SemiDisplayFont(),
            });
            var check = new Button
            {
                Content = _cleanChecking
                    ? L10n.T("Checking...") : L10n.T("Check now"),
                Style = (Style)FindResource("PrimaryButton"),
                FontFamily = display,
                MinHeight = 59.8,
                Margin = new Thickness(0, ClientHeight * 0.016, 0, 0),
                IsEnabled = !_cleanChecking,
            };
            SetAccess(check, "Alt+C",
                L10n.T("Check now"));
            check.Click += (_, _) => _ = CheckCleannessNow();
            stack.Children.Add(check);
            CleanContent.Children.Add(
                CleanCard(stack, topMargin: true));
        }
        else
        {
            // Android order exact: IP card, score card, check
            // groups, info card, source line.
            CleanContent.Children.Add(IpCard());
            var (cr, cg, cb) = Cleanness.ScoreColor(result.FraudScore);
            var scoreColor = Color.FromRgb(cr, cg, cb);
            var scoreStack = new StackPanel();
            var head = new Grid();
            head.ColumnDefinitions.Add(new ColumnDefinition());
            head.ColumnDefinitions.Add(new ColumnDefinition
                { Width = GridLength.Auto });
            var left = new StackPanel
                { VerticalAlignment = VerticalAlignment.Center };
            left.Children.Add(Eyebrow(L10n.T("SAFETY SCORE")));
            var numberRow = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                FlowDirection = FlowDirection.LeftToRight,
            };
            var number = new TextBlock
            {
                Text = L10n.Counter(result.Percent.ToString()),
                FontSize = 56, FontFamily = display,
                Foreground = AlphaBrush(Tone(scoreColor), 255),
            };
            numberRow.Children.Add(number);
            numberRow.Children.Add(new TextBlock
            {
                Text = " / 100", FontSize = 16,
                FontFamily = SemiDisplayFont(),
                VerticalAlignment = VerticalAlignment.Bottom,
                Margin = new Thickness(0, 0, 0, 10.35),
                Foreground = Role("OnSurfaceVariant"),
            });
            left.Children.Add(numberRow);
            head.Children.Add(left);
            var level = result.Level switch
            {
                "LOW" => "Low risk",
                "MEDIUM" => "Medium risk",
                "HIGH" => "High risk",
                "VERY_HIGH" => "Very high risk",
                _ => result.Level,
            };
            var right = new StackPanel
            {
                VerticalAlignment = VerticalAlignment.Center,
                HorizontalAlignment = HorizontalAlignment.Right,
            };
            right.Children.Add(new Border
            {
                CornerRadius = new CornerRadius(17),
                Padding = new Thickness(13.8, 6.9, 13.8, 6.9),
                Background = AlphaBrush(scoreColor, 41),
                BorderBrush = AlphaBrush(scoreColor, 128),
                BorderThickness = new Thickness(1),
                HorizontalAlignment = HorizontalAlignment.Right,
                Child = new TextBlock
                {
                    Text = L10n.T(level), FontSize = 14,
                    FontFamily = display,
                    Foreground = AlphaBrush(Tone(scoreColor), 255),
                },
            });
            right.Children.Add(new TextBlock
            {
                Text = L10n.T(
                    $"Fraud score {result.FraudScore}"),
                FontSize = 12,
                Margin = new Thickness(0, 6.9, 2.3, 0),
                HorizontalAlignment = HorizontalAlignment.Right,
                Foreground = Role("OnSurfaceVariant"),
            });
            Grid.SetColumn(right, 1);
            head.Children.Add(right);
            scoreStack.Children.Add(head);
            var bar = new Canvas
            {
                Height = 18.4,
                Margin = new Thickness(0, ClientHeight * 0.015, 0, 0),
            };
            scoreStack.Children.Add(bar);
            var ends = new Grid { Margin = new Thickness(0, 9.2, 0, 0) };
            ends.ColumnDefinitions.Add(new ColumnDefinition());
            ends.ColumnDefinitions.Add(new ColumnDefinition());
            ends.Children.Add(new TextBlock
            {
                Text = L10n.T("High risk"), FontSize = 12,
                Foreground = Role("OnSurfaceVariant"),
            });
            var low = new TextBlock
            {
                Text = L10n.T("Low risk"), FontSize = 12,
                HorizontalAlignment = HorizontalAlignment.Right,
                Foreground = Role("OnSurfaceVariant"),
            };
            Grid.SetColumn(low, 1);
            ends.Children.Add(low);
            scoreStack.Children.Add(ends);
            CleanContent.Children.Add(
                CleanCard(scoreStack, scoreColor, topMargin: true));
            bar.SizeChanged += (_, _) =>
                DrawBar(bar, result.Percent / 100.0, clean: true);
            Dispatcher.BeginInvoke(() =>
            {
                DrawBar(bar, result.Percent / 100.0, clean: true);
                if (!ReducedMotion)
                    AnimateCleanScore(number, bar, result.Percent);
            }, DispatcherPriority.Loaded);

            // Check groups card, Android addCheckGroups: present
            // groups only, home case shows the premium chip
            // alone, verdict tones exact, hairlines pctH 0.015
            // at outlineVariant 0.7.
            var hitColor = result.FraudScore > 10
                ? palette.Error : Color.FromRgb(0xC5, 0x7F, 0x0A);
            var groups = new[]
            {
                ("datacenter", "Hosting or proxy"),
                ("blacklist", "Blacklist flags"),
                ("proxy", "Proxy type"),
            };
            var present = groups
                .Select(g => (g.Item1, g.Item2,
                    Rows: result.Checks
                        .Where(ch => ch.Group == g.Item1).ToList()))
                .Where(g => g.Rows.Count > 0 ||
                    (g.Item1 == "datacenter" && result.HomeBroadband))
                .ToList();
            if (present.Count > 0)
            {
                var checks = new StackPanel();
                for (var gi = 0; gi < present.Count; gi++)
                {
                    var (group, label, rows) = present[gi];
                    var homeCase = group == "datacenter" &&
                        result.HomeBroadband;
                    if (gi > 0)
                        checks.Children.Add(new Border
                        {
                            Height = 1,
                            Margin = new Thickness(0,
                                ClientHeight * 0.015, 0,
                                ClientHeight * 0.015),
                            Background = AlphaBrush(
                                palette.OutlineVariant, 179),
                        });
                    var hits = rows.Count(ch => ch.Hit == true);
                    var verdict = homeCase
                        ? L10n.T("Residential")
                        : hits > 0
                            ? L10n.T($"{hits} flagged")
                            : L10n.T("Clear");
                    var headRow = new Grid();
                    headRow.ColumnDefinitions.Add(new ColumnDefinition());
                    headRow.ColumnDefinitions.Add(new ColumnDefinition
                        { Width = GridLength.Auto });
                    headRow.Children.Add(Eyebrow(
                        L10n.Language == L10n.English
                            ? label.ToUpperInvariant()
                            : L10n.T(label)));
                    var (gr, gg, gb) = Cleanness.ScoreColor(0);
                    var verdictText = new TextBlock
                    {
                        Text = verdict, FontSize = 12,
                        FontFamily = display,
                        Foreground = homeCase
                            ? AlphaBrush(Tone(
                                Color.FromRgb(gr, gg, gb)), 255)
                            : hits > 0
                                ? AlphaBrush(Tone(hitColor), 255)
                                : Role("OnSurfaceVariant"),
                    };
                    Grid.SetColumn(verdictText, 1);
                    headRow.Children.Add(verdictText);
                    checks.Children.Add(headRow);
                    var wrap = new WrapPanel
                        { Margin = new Thickness(0, 9.2, 0, 0) };
                    if (homeCase)
                        wrap.Children.Add(CheckChip(
                            L10n.T("Premium Residential IP"),
                            Color.FromRgb(gr, gg, gb),
                            hit: true, home: true));
                    else
                        foreach (var check in rows)
                            wrap.Children.Add(CheckChip(
                                L10n.T(check.Name), hitColor,
                                check.Hit));
                    checks.Children.Add(wrap);
                }
                CleanContent.Children.Add(
                    CleanCard(checks, topMargin: true));
            }

            // Info card: eyebrow over semibold value cells,
            // country and province as two weighted columns,
            // hairlines pctH 0.013 at outlineVariant 0.7.
            var country = result.CountryName ??
                (result.CountryCode is { Length: 2 } code
                    ? L10n.CountryName(code,
                        Countries.Of(code)?.EnglishName ?? code) : null);
            var place = string.Join(" · ",
                new[] { result.Region, result.City }
                    .Where(v => !string.IsNullOrWhiteSpace(v))
                    .Distinct());
            var org = string.Join(" · ",
                new[] { result.Organization, result.Asn }
                    .Where(v => !string.IsNullOrWhiteSpace(v)));
            var isp = !string.IsNullOrWhiteSpace(result.Isp) &&
                    result.Isp != result.Organization
                ? result.Isp : null;
            StackPanel Cell(string label, string value,
                string flagCode = "")
            {
                var cell = new StackPanel();
                cell.Children.Add(Eyebrow(
                    L10n.Language == L10n.English
                        ? label.ToUpperInvariant() : L10n.T(label)));
                var valueBlock = new TextBlock
                {
                    FontSize = 14,
                    FontFamily = SemiDisplayFont(),
                    TextWrapping = TextWrapping.Wrap,
                    LineHeight = 16.8,
                    Margin = new Thickness(0, 2.3, 0, 0),
                };
                SetFlagText(valueBlock, "", flagCode, value);
                cell.Children.Add(valueBlock);
                return cell;
            }
            var blocks = new List<UIElement>();
            var flag = result.CountryCode is { Length: 2 } fc
                ? fc : "";
            if (!string.IsNullOrWhiteSpace(country) &&
                place.Length > 0)
            {
                var row = new Grid();
                row.ColumnDefinitions.Add(new ColumnDefinition());
                row.ColumnDefinitions.Add(new ColumnDefinition());
                row.Children.Add(Cell("Country", country, flag));
                var province = Cell("Province / City", place);
                province.Margin = new Thickness(ClientWidth * 0.04, 0, 0, 0);
                Grid.SetColumn(province, 1);
                row.Children.Add(province);
                blocks.Add(row);
            }
            else
            {
                if (!string.IsNullOrWhiteSpace(country))
                    blocks.Add(Cell("Country", country, flag));
                if (place.Length > 0)
                    blocks.Add(Cell("Province / City", place));
            }
            if (org.Length > 0)
                blocks.Add(Cell("Organization / ASN", org));
            if (isp is not null) blocks.Add(Cell("ISP", isp));
            if (!string.IsNullOrWhiteSpace(result.Hostname))
                blocks.Add(Cell("Hostname", result.Hostname));
            if (blocks.Count > 0)
            {
                var info = new StackPanel();
                for (var i = 0; i < blocks.Count; i++)
                {
                    if (i > 0)
                        info.Children.Add(new Border
                        {
                            Height = 1,
                            Margin = new Thickness(0,
                                ClientHeight * 0.013, 0,
                                ClientHeight * 0.013),
                            Background = AlphaBrush(
                                palette.OutlineVariant, 179),
                        });
                    info.Children.Add(blocks[i]);
                }
                CleanContent.Children.Add(
                    CleanCard(info, topMargin: true));
            }
            CleanContent.Children.Add(new TextBlock
            {
                Text = L10n.T("Source: Scamalytics"),
                FontSize = 12, Opacity = 0.8,
                HorizontalAlignment = HorizontalAlignment.Right,
                Margin = new Thickness(0, ClientHeight * 0.012,
                        ClientWidth * 0.01, 0),
                Foreground = Role("OnSurfaceVariant"),
            });
        }
        if (_cleanStaggerPending)
        {
            _cleanStaggerPending = false;
            StaggerIn(CleanContent);
        }
    }

    // Android checkChip exact: paddingRelative dp9,6,11,6,
    // sign dp14 (warn path on a hit, check path clear or home,
    // bold question unknown), label Detail with dp5 start
    // padding, bold display only on hit or home. Hit and home
    // fill color 0.16 stroke 0.5 toned text; clear and unknown
    // fill onSurface 0.05 stroke outlineVariant 0.7 variant
    // text, sign variant clear and outline unknown. Flow gaps
    // dp6 both ways ride the chip margin end and bottom.
    private Border CheckChip(string label, Color hitColor,
        bool? hit, bool home = false)
    {
        var palette = _app.Palette;
        var strong = home || hit == true;
        var signColor = strong ? Tone(hitColor)
            : hit == false ? palette.OnSurfaceVariant
            : palette.Outline;
        var grid = new Grid();
        grid.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        grid.ColumnDefinitions.Add(new ColumnDefinition
            { Width = GridLength.Auto });
        UIElement sign;
        if (hit is null && !home)
            sign = new TextBlock
            {
                Text = "?", FontSize = 14,
                FontFamily = DisplayFont(),
                Foreground = AlphaBrush(signColor, 255),
                VerticalAlignment = VerticalAlignment.Center,
            };
        else
            sign = new Viewbox
            {
                Width = 16.1, Height = 16.1,
                VerticalAlignment = VerticalAlignment.Center,
                Child = new Canvas
                {
                    Width = 24, Height = 24,
                    Children =
                    {
                        new System.Windows.Shapes.Path
                        {
                            Data = hit == true && !home
                                ? StepGeometry(StepKind.Warn)
                                : Geometry.Parse(
                                    "M5,12.5 L10,17.5 L19,6.5"),
                            Stroke = AlphaBrush(signColor, 255),
                            StrokeThickness = 1.7,
                            StrokeStartLineCap = PenLineCap.Round,
                            StrokeEndLineCap = PenLineCap.Round,
                            StrokeLineJoin = PenLineJoin.Round,
                            Fill = Brushes.Transparent,
                        },
                    },
                },
            };
        grid.Children.Add(sign);
        var text = new TextBlock
        {
            Text = label, FontSize = 14,
            Margin = new Thickness(5.75, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center,
            Foreground = strong
                ? AlphaBrush(Tone(hitColor), 255)
                : Role("OnSurfaceVariant"),
        };
        if (strong) text.FontFamily = DisplayFont();
        Grid.SetColumn(text, 1);
        grid.Children.Add(text);
        return new Border
        {
            CornerRadius = new CornerRadius(17),
            Padding = new Thickness(10.35, 6.9, 12.65, 6.9),
            Margin = new Thickness(0, 0, 6.9, 6.9),
            Background = strong
                ? AlphaBrush(hitColor, 41)
                : AlphaBrush(palette.OnSurface, 13),
            BorderBrush = strong
                ? AlphaBrush(hitColor, 128)
                : AlphaBrush(palette.OutlineVariant, 179),
            BorderThickness = new Thickness(1),
            Child = grid,
        };
    }

    private int _cleanScoreAnimation;

    private void AnimateCleanScore(TextBlock number, Canvas bar,
        int percent)
    {
        // Generation guard: a newer scored render supersedes
        // the standing animation, whose handler unsubscribes
        // on its next frame instead of stacking per-frame
        // handlers that keep rewriting the number forever.
        var generation = ++_cleanScoreAnimation;
        var started = DateTime.UtcNow.AddMilliseconds(100);
        void Tick(object? sender, EventArgs e)
        {
            if (generation != _cleanScoreAnimation)
            {
                CompositionTarget.Rendering -= Tick;
                return;
            }
            var t = (DateTime.UtcNow - started).TotalMilliseconds / 450;
            if (t < 0) return;
            var eased = EmphasizedDecelerate.Instance.Ease(
                Math.Clamp(t, 0, 1));
            number.Text = L10n.Counter(
                Math.Round(percent * eased).ToString("0"));
            DrawBar(bar, percent / 100.0 * eased, clean: true);
            if (t >= 1)
            {
                CompositionTarget.Rendering -= Tick;
                number.Text = L10n.Counter(percent.ToString());
                DrawBar(bar, percent / 100.0, clean: true);
            }
        }
        CompositionTarget.Rendering += Tick;
    }

    private async Task CheckCleannessNow()
    {
        var state = _app.State;
        if (_cleanChecking || state.ExitIp.Length == 0) return;
        var ip = state.ExitIp;
        _cleanChecking = true;
        _cleanCheckNote = "";
        _cleanSignature = 0;
        RenderCleanness(state, DisplayFont());
        try
        {
            // Android polls for the score of this exact exit and
            // stops on exit change, disconnect or timeout. The
            // fetch rides the SOCKS chain, never direct.
            for (var attempt = 0; attempt < 30; attempt++)
            {
                if (_app.State.State != ConnectionState.Connected ||
                    _app.State.ExitIp != ip)
                    return;
                var result = await Cleanness.FetchAsync(
                    ip, _app.State.SocksPort,
                    new CleannessFetchOptions { ForceRefresh = attempt == 0 });
                if (result is not null && result.Ip == ip &&
                    _app.State.ExitIp == ip)
                {
                    _app.State.Cleanness = result;
                    _app.State.CleanPercent = result.Percent;
                    _app.State.CleanLevel = result.Level;
                    return;
                }
                await Task.Delay(700);
            }
            _cleanCheckNote = L10n.T(
                "No score came back. This exit has not been scored yet.");
        }
        catch
        {
            _cleanCheckNote = L10n.T(
                "No score came back. This exit has not been scored yet.");
        }
        finally
        {
            _cleanChecking = false;
            _cleanSignature = 0;
            RenderCleanness(_app.State, DisplayFont());
            Render();
        }
    }

    private static T? FindAncestor<T>(DependencyObject node)
        where T : DependencyObject
    {
        for (var current = node; current is not null;
             current = System.Windows.Media.VisualTreeHelper
                 .GetParent(current))
            if (current is T match) return match;
        return null;
    }

    private void OnStatusCardKey(object sender, KeyEventArgs e)
    {
        if (e.Key is not (Key.Enter or Key.Space)) return;
        e.Handled = true;
        _cleanSignature = 0;
        _cleanStaggerPending = true;
        ShowPanel(CleannessPanel, CleannessSheet, sheet: true);
        RenderCleanness(_app.State, DisplayFont());
    }

    private void OnStatusCard(object sender, MouseButtonEventArgs e)
    {
        var point = e.GetPosition(StatusCard);
        if (point.X < 0 || point.Y < 0 ||
            point.X > StatusCard.ActualWidth ||
            point.Y > StatusCard.ActualHeight)
            return;
        // Star and pin buttons inside the card own their taps.
        if (e.OriginalSource is DependencyObject source &&
            FindAncestor<Button>(source) is not null)
            return;
        _cleanSignature = 0;
        _cleanStaggerPending = true;
        ShowPanel(CleannessPanel, CleannessSheet, sheet: true);
        RenderCleanness(_app.State, DisplayFont());
    }

    private void OnCleannessClose(object sender, RoutedEventArgs e) =>
        HidePanel(CleannessPanel, CleannessSheet, sheet: true);

    // ---- sheet and panel motion, 450ms emphasized decelerate ----
    private static Duration Motion => SystemParameters.ClientAreaAnimation
        ? new Duration(TimeSpan.FromMilliseconds(450))
        : new Duration(TimeSpan.FromMilliseconds(1));

    // Sheet geometry: landscape sheets open stretched to the
    // top with the same space above as below, portrait sheets
    // open at 0.55 of the window. User ruling 2026-12-23:
    // openable menus keep that default width and height, they
    // never grow or dock fullscreen on scroll or drag; wheel
    // and touch scroll the content inside instead. The modal
    // add-subscription sheet opens at half the window portrait
    // and keeps the stretch-to-top rest landscape. Modal also
    // means no scrim tap and no handle tap dismissal here.
    internal static double SheetRestHeightFor(
        bool modal, double width, double height) =>
        width > height
            ? Math.Max(110.4, height - 36.8)
            : Math.Max(110.4, height * (modal ? 0.50 : 0.55));

    private double SheetRestHeight(Border? sheet = null) =>
        SheetRestHeightFor(
            sheet is not null && _modalSheets.Contains(sheet),
            ClientWidth, ClientHeight);

    // Zero lift above rest for every sheet: scrolling and
    // upward drags move content, never the sheet geometry.
    // Negative lift still pulls a sheet toward closing.
    private static double SheetMaxLift(Border sheet) => 0;

    private Border? ScrimOf(Grid panel) =>
        panel.Children.OfType<Border>().FirstOrDefault();

    private void SetSheetScrim(Border sheet, double lift)
    {
        if (!_sheetPanel.TryGetValue(sheet, out var panel)) return;
        if (ScrimOf(panel) is not { } scrim) return;
        var rest = _sheetRestHeight.GetValueOrDefault(
            sheet, SheetRestHeight(sheet));
        var travel = Math.Max(1, rest + 18.4);
        var fraction = lift >= 0 ? 1
            : Math.Clamp(1 + lift / travel, 0, 1);
        var opacity = 0.32 * fraction;
        if (Math.Abs(scrim.Opacity - opacity) > 0.001)
            scrim.Opacity = opacity;
    }

    // Android sheet and center-panel elevation 8dp at tablet
    // scale. WPF has no ambient-plus-spot pair, so one named
    // approximation: black, depth 4.6, blur 18.4, opacity 0.28.
    // Per-border instances because sheet shadow morphs with dock
    // and a shared frozen effect cannot.
    private DropShadowEffect SheetShadow(Border sheet)
    {
        if (!_sheetShadows.TryGetValue(sheet, out var shadow))
        {
            shadow = new DropShadowEffect
            {
                Color = Colors.Black, Direction = 270,
                ShadowDepth = 4.6, BlurRadius = 18.4, Opacity = 0.28,
                RenderingBias = RenderingBias.Performance,
            };
            _sheetShadows[sheet] = shadow;
        }
        sheet.Effect = shadow;
        return shadow;
    }

    private void ApplyPanelElevation(Border border)
    {
        if (!_panelShadows.TryGetValue(border, out var shadow))
        {
            shadow = new DropShadowEffect
            {
                Color = Colors.Black, Direction = 270,
                ShadowDepth = 4.6, BlurRadius = 18.4, Opacity = 0.28,
                RenderingBias = RenderingBias.Performance,
            };
            _panelShadows[border] = shadow;
        }
        border.Effect = shadow;
    }

    private void ApplySheetLift(Border sheet, double lift)
    {
        if (ClientHeight <= 0 || ClientWidth <= 0) return;
        var rest = _sheetRestHeight.GetValueOrDefault(
            sheet, SheetRestHeight(sheet));
        _sheetRestHeight[sheet] = rest;
        var maxLift = SheetMaxLift(sheet);
        lift = Math.Clamp(lift, -rest - 18.4, maxLift);
        _sheetLift[sheet] = lift;
        var restWidth = Math.Min(736, ClientWidth);
        void SetWidth(double value)
        { if (Math.Abs(sheet.Width - value) > 0.01) sheet.Width = value; }
        void SetHeight(double value)
        { if (Math.Abs(sheet.Height - value) > 0.01) sheet.Height = value; }
        void SetMargin(Thickness value)
        { if (sheet.Margin != value) sheet.Margin = value; }
        void SetRadius(double value)
        {
            var radius = new CornerRadius(value, value, 0, 0);
            if (sheet.CornerRadius != radius) sheet.CornerRadius = radius;
        }
        if (Math.Abs(sheet.MaxWidth - Math.Max(736, ClientWidth)) > 0.01)
            sheet.MaxWidth = Math.Max(736, ClientWidth);
        if (Math.Abs(sheet.MaxHeight - ClientHeight) > 0.01)
            sheet.MaxHeight = ClientHeight;
        if (lift < 0)
        {
            var pulledShadow = SheetShadow(sheet);
            pulledShadow.Opacity = 0.28;
            pulledShadow.ShadowDepth = 4.6;
            pulledShadow.BlurRadius = 18.4;
            SetHeight(rest);
            SetWidth(restWidth);
            SetMargin(new Thickness(0, 18.4, 0, 18.4));
            SetRadius(32.2);
            if (SheetTranslate(sheet) is { } pulled &&
                Math.Abs(pulled.Y + lift) > 0.01)
                pulled.Y = -lift;
            SetSheetScrim(sheet, lift);
            return;
        }
        // No lift range, no dock: a modal sheet at rest keeps
        // its radius, margins and elevation.
        var t = maxLift > 0
            ? Math.Clamp((lift / maxLift - 0.82) / 0.18, 0, 1) : 0;
        var dock = t * t * (3 - 2 * t);
        // Height gains the reclaimed bottom margin as it docks,
        // so the top edge follows the finger 1:1 and lands at
        // the window top exactly when the margin reaches zero.
        SetHeight(rest + lift + 18.4 * dock);
        SetWidth(restWidth + (ClientWidth - restWidth) * dock);
        SetMargin(new Thickness(0, 18.4, 0, 18.4 * (1 - dock)));
        SetRadius(32.2 * (1 - dock));
        // Dock morph takes elevation to zero with radius and
        // margins over the same last stretch: fullscreen sheet
        // is the screen and casts nothing.
        var shadow = SheetShadow(sheet);
        shadow.Opacity = 0.28 * (1 - dock);
        shadow.ShadowDepth = 4.6 * (1 - dock);
        shadow.BlurRadius = 18.4 * (1 - dock);
        if (SheetTranslate(sheet) is { } translate &&
            Math.Abs(translate.Y) > 0.01)
            translate.Y = 0;
        SetSheetScrim(sheet, lift);
    }

    private void StopSheetSettle(Border sheet)
    {
        if (_settleSheet != sheet) return;
        _settleCompleted = null;
        _settleTimer.Stop();
        if (_settleRendering)
        {
            CompositionTarget.Rendering -= OnSettleRendering;
            _settleRendering = false;
        }
        _settleSheet = null;
    }

    private void OnSettleRendering(object? sender, EventArgs e) =>
        StepSheetSettle();

    private void SettleSheetTo(Border sheet, double targetLift,
        double releaseSpeed = 0, Action? completed = null)
    {
        var from = _sheetLift.GetValueOrDefault(sheet);
        if (ReducedMotion || Math.Abs(from - targetLift) < 0.5)
        {
            StopSheetSettle(sheet);
            ApplySheetLift(sheet, targetLift);
            completed?.Invoke();
            return;
        }
        var rest = _sheetRestHeight.GetValueOrDefault(
            sheet, SheetRestHeight(sheet));
        var reference = Math.Max(rest + 18.4,
            Math.Max(SheetMaxLift(sheet), 1));
        var distance = Math.Abs(targetLift - from);
        var duration = 450 * distance / reference;
        if (releaseSpeed > 650)
            duration = Math.Min(duration,
                distance / releaseSpeed * 1000);
        _settleSheet = sheet;
        _settleFromLift = from;
        _settleToLift = targetLift;
        _settleDurationMs = Math.Clamp(duration, 140, 450);
        _settleVelocity = releaseSpeed;
        _settleCompleted = completed;
        _settleStarted = DateTime.UtcNow;
        if (!_settleRendering)
        {
            CompositionTarget.Rendering += OnSettleRendering;
            _settleRendering = true;
        }
    }

    private void StepSheetSettle()
    {
        if (_settleSheet is not { } sheet)
        {
            if (_settleRendering)
            {
                CompositionTarget.Rendering -= OnSettleRendering;
                _settleRendering = false;
            }
            return;
        }
        var t = Math.Clamp(
            (DateTime.UtcNow - _settleStarted).TotalMilliseconds /
            Math.Max(1, _settleDurationMs), 0, 1);
        var eased = EmphasizedDecelerate.Instance.Ease(t);
        ApplySheetLift(sheet,
            _settleFromLift + (_settleToLift - _settleFromLift) * eased);
        if (t >= 1)
        {
            var completed = _settleCompleted;
            StopSheetSettle(sheet);
            completed?.Invoke();
        }
    }

    private (ScaleTransform Scale, TranslateTransform Translate)
        EnsureTransforms(Border border, bool sheet)
    {
        if (border.RenderTransform is TransformGroup group &&
            group.Children.OfType<ScaleTransform>().FirstOrDefault()
                is { } scale &&
            group.Children.OfType<TranslateTransform>().FirstOrDefault()
                is { } translate)
            return (scale, translate);
        scale = new ScaleTransform(1, 1);
        translate = new TranslateTransform();
        group = new TransformGroup();
        group.Children.Add(scale);
        group.Children.Add(translate);
        border.RenderTransform = group;
        border.RenderTransformOrigin = new Point(0.5, sheet ? 1 : 0.5);
        return (scale, translate);
    }

    private void ShowPanel(Grid panel, Border border, bool sheet)
    {
        _hideGeneration[panel] =
            _hideGeneration.GetValueOrDefault(panel) + 1;
        border.IsHitTestVisible = true;
        StopSheetSettle(border);
        var (scale, slide) = EnsureTransforms(border, sheet);
        // Reopening mid-exit continues from the animated values
        // where they stand, Android animatePanel from
        // shownFraction; a cold open starts from the rest pose.
        var wasVisible = panel.Visibility == Visibility.Visible;
        var fromY = wasVisible ? slide.Y : double.NaN;
        var fromScale = wasVisible ? scale.ScaleX : 0.96;
        var fromOpacity = wasVisible ? panel.Opacity : 0;
        var scrimFrom = wasVisible && ScrimOf(panel) is { } shown
            ? shown.Opacity : 0;
        if (!wasVisible)
            _focusReturn[panel] = Keyboard.FocusedElement;
        if (sheet) SheetShadow(border);
        else ApplyPanelElevation(border);
        slide.BeginAnimation(TranslateTransform.YProperty, null);
        scale.BeginAnimation(ScaleTransform.ScaleXProperty, null);
        scale.BeginAnimation(ScaleTransform.ScaleYProperty, null);
        panel.BeginAnimation(OpacityProperty, null);
        double travel;
        if (sheet)
        {
            _sheetPanel[border] = panel;
            _sheetRestHeight[border] = SheetRestHeight(border);
            ApplySheetLift(border, 0);
            travel = _sheetRestHeight[border] + 18.4;
            scale.ScaleX = 1;
            scale.ScaleY = 1;
            panel.Opacity = 1;
        }
        else travel = 9.2;
        // Bitmap cache for the motion only: the sheet subtree
        // with its blur shadow rasterizes once and the slide
        // composites the bitmap, instead of repainting shadow
        // and content every frame on the CPU. Cleared on
        // arrival so live content and text stay crisp.
        border.CacheMode = new BitmapCache();
        panel.Visibility = Visibility.Visible;
        // About opening starts the donation glow, the donation
        // dialogue opening over it parks it, one gate decides.
        // The announcement glow and the dismiss countdown
        // read the same panel change: an announcement opening
        // starts both, a panel covering it freezes both.
        UpdateDonationGlow();
        UpdateAnnouncementGlow();
        SyncDialogueCountdown();
        var startY = double.IsNaN(fromY) ? travel : fromY;
        // Android duration scales with the fraction still to
        // travel: center panels by opacity distance coerced
        // 80 to 450, sheets by slide distance over dismiss
        // travel coerced 140 to 450. A cold open runs the
        // full 450 either way.
        var durationMs = ReducedMotion ? 1
            : sheet
                ? Math.Clamp(450 * Math.Abs(startY)
                      / Math.Max(1, travel), 140, 450)
                : Math.Clamp(450 * (1 - fromOpacity), 80, 450);
        var duration = new Duration(
            TimeSpan.FromMilliseconds(durationMs));
        slide.Y = startY;
        var slideIn = new DoubleAnimation(startY, 0, duration)
            { EasingFunction = EmphasizedDecelerate.Instance };
        slideIn.Completed += (_, _) =>
        {
            if (Math.Abs(slide.Y) < 0.5) border.CacheMode = null;
        };
        slide.BeginAnimation(TranslateTransform.YProperty, slideIn);
        if (sheet)
        {
            // Sheet stays opaque; only the scrim rises with it.
            if (ScrimOf(panel) is { } scrim)
            {
                scrim.BeginAnimation(OpacityProperty, null);
                scrim.Opacity = scrimFrom;
                scrim.BeginAnimation(OpacityProperty,
                    new DoubleAnimation(scrimFrom, 0.32, duration)
                        { EasingFunction =
                            EmphasizedDecelerate.Instance });
            }
        }
        else
        {
            panel.Opacity = fromOpacity;
            panel.BeginAnimation(OpacityProperty,
                new DoubleAnimation(fromOpacity, 1, duration)
                    { EasingFunction = EmphasizedDecelerate.Instance });
            scale.ScaleX = fromScale;
            scale.ScaleY = fromScale;
            scale.BeginAnimation(ScaleTransform.ScaleXProperty,
                new DoubleAnimation(fromScale, 1, duration)
                    { EasingFunction = EmphasizedDecelerate.Instance });
            scale.BeginAnimation(ScaleTransform.ScaleYProperty,
                new DoubleAnimation(fromScale, 1, duration)
                    { EasingFunction = EmphasizedDecelerate.Instance });
        }
        // The sheet border takes focus first, so it carries the
        // sheet title as its name and the Esc road as help.
        var title = panel switch
        {
            var p when p == SettingsPanel => SettingsTitle.Text,
            var p when p == SharePanel => LanTitle.Text,
            var p when p == AboutPanel => AboutPanelTitle.Text,
            var p when p == CountryPanel => CountrySheetTitle.Text,
            var p when p == LogPanel => StepsTitle.Text,
            var p when p == SpeedPanel => SpeedSheetTitle.Text,
            var p when p == CleannessPanel =>
                CleannessSheetTitle.Text,
            var p when p == AddSubscriptionPanel =>
                AddSubscriptionTitle.Text,
            var p when p == DialoguePanel => DialogueTitle.Text,
            var p when p == DonationPanel => DonationTitle.Text,
            var p when p == UpdatePanel => UpdateTitle.Text,
            _ => "",
        };
        if (title.Length > 0) SetName(border, title);
        SetHelp(border, L10n.T("Close") + " (Esc)");
        // Focus lands on the sheet itself, no ring, so Tab
        // enters its controls and the trap in the key road
        // keeps Tab inside while it is open. A caller that
        // focuses a field right after opening still wins,
        // because this runs only when focus is outside.
        border.Focusable = true;
        border.FocusVisualStyle = null;
        Dispatcher.BeginInvoke(() =>
        {
            if (panel.Visibility == Visibility.Visible &&
                !border.IsKeyboardFocusWithin)
                border.Focus();
        }, DispatcherPriority.Loaded);
    }

    private void HidePanel(Grid panel, Border border, bool sheet,
        double releaseSpeed = 0)
    {
        if (panel == UpdatePanel) _updateScrollResetPending = true;
        if (panel == CountryPanel)
        {
            // Android dismissal clears the sheet state: a fresh
            // open starts collapsed, disarmed, no undo row.
            _savedExpanded = false;
            _subscriptionsExpanded = false;
            _savedCollapsing = false;
            _subscriptionsCollapsing = false;
            _armedRemoveSubscriptionId = null;
            _removedSaved = null;
            _savedChevronFrom = null;
            _subscriptionsChevronFrom = null;
            _animateCountryBody = null;
            if (_savedBody is not null)
                _collapsingBodies.Remove(_savedBody);
            if (_subscriptionsBody is not null)
                _collapsingBodies.Remove(_subscriptionsBody);
            _savedBody = null;
            _subscriptionsBody = null;
            _countryRowsSignature = null;
        }
        if (panel.Visibility != Visibility.Visible ||
            !border.IsHitTestVisible)
            return;
        // About leaving parks the donation glow at hide start,
        // never after the fade; the dialogue leaving lets the
        // gate resume it in Complete below. The announcement
        // dialogue leaving parks its own glow the same way.
        if (panel == AboutPanel) StopDonationGlow();
        if (panel == DialoguePanel) StopAnnouncementGlow();
        border.IsHitTestVisible = false;
        if (border.IsKeyboardFocusWithin)
        {
            // Focus returns to the opener, or the hero when the
            // opener is gone, never to a control under the
            // closing sheet by tab order accident.
            var back = _focusReturn.GetValueOrDefault(panel);
            if (back is UIElement { IsVisible: true, IsEnabled: true }
                && back is DependencyObject dep
                && !border.IsAncestorOf(dep))
                back.Focus();
            else Hero.Focus();
        }
        StopSheetSettle(border);
        var generation = _hideGeneration.GetValueOrDefault(panel) + 1;
        _hideGeneration[panel] = generation;
        var (scale, translate) = EnsureTransforms(border, sheet);
        border.CacheMode = new BitmapCache();
        void Complete()
        {
            if (_hideGeneration.GetValueOrDefault(panel) != generation)
                return;
            border.CacheMode = null;
            panel.Visibility = Visibility.Collapsed;
            panel.Opacity = 1;
            border.IsHitTestVisible = true;
            if (ScrimOf(panel) is { } scrim) scrim.Opacity = 0.32;
            translate.BeginAnimation(
                TranslateTransform.YProperty, null);
            translate.Y = 0;
            scale.ScaleX = 1;
            scale.ScaleY = 1;
            _sheetLift[border] = 0;
            UpdateDonationGlow();
            // A covering panel gone resumes the announcement
            // glow and the dismiss countdown it froze.
            UpdateAnnouncementGlow();
            SyncDialogueCountdown();
            // The support modal gone returns the user to the
            // surface: power opens and the launch flow it
            // held runs, next announcement or connect. Every
            // donation close road lands here, scrim, Esc,
            // Alt+X and the close button alike.
            if (panel == DonationPanel && _supportFlowOpen)
            {
                _supportFlowOpen = false;
                var flowClosed = _announcementFlowClosed;
                _announcementFlowClosed = null;
                SyncPowerBlock();
                flowClosed?.Invoke();
            }
            else SyncPowerBlock();
        }
        if (sheet)
        {
            // Android dismissal settles the signed lift to
            // -dismissTravel, never a plain slide: a docked
            // fullscreen sheet undocks on the way out, width,
            // radius, margins and elevation morphing back over
            // the same last stretch, then the rest sheet
            // translates below the window. The scrim follows
            // the lift through ApplySheetLift.
            panel.Opacity = 1;
            translate.BeginAnimation(
                TranslateTransform.YProperty, null);
            if (ScrimOf(panel) is { } scrim)
                scrim.BeginAnimation(OpacityProperty, null);
            var rest = _sheetRestHeight.GetValueOrDefault(
                border, SheetRestHeight(border));
            // Mid-entry the slide transform still holds part of
            // the travel; fold it into the lift so the settle
            // starts from the pose on screen.
            if (translate.Y > 0.5 &&
                _sheetLift.GetValueOrDefault(border) >= 0)
                ApplySheetLift(border, -translate.Y);
            SettleSheetTo(border, -(rest + 18.4),
                releaseSpeed, Complete);
            return;
        }
        var durationMs = ReducedMotion ? 1
            : Math.Clamp(450 * panel.Opacity, 80, 450);
        var duration = new Duration(
            TimeSpan.FromMilliseconds(durationMs));
        var slide = new DoubleAnimation(translate.Y, 9.2, duration)
            { EasingFunction = EmphasizedDecelerate.Instance };
        slide.Completed += (_, _) => Complete();
        translate.BeginAnimation(TranslateTransform.YProperty, slide);
        var fade = new DoubleAnimation(panel.Opacity, 0, duration)
            { EasingFunction = EmphasizedDecelerate.Instance };
        panel.BeginAnimation(OpacityProperty, fade);
        scale.BeginAnimation(ScaleTransform.ScaleXProperty,
            new DoubleAnimation(scale.ScaleX, 0.96, duration)
                { EasingFunction = EmphasizedDecelerate.Instance });
        scale.BeginAnimation(ScaleTransform.ScaleYProperty,
            new DoubleAnimation(scale.ScaleY, 0.96, duration)
                { EasingFunction = EmphasizedDecelerate.Instance });
    }

    private static TranslateTransform? SheetTranslate(Border sheet)
    {
        if (sheet.RenderTransform is TransformGroup group)
            return group.Children.OfType<TranslateTransform>()
                .FirstOrDefault();
        if (sheet.RenderTransform is TranslateTransform single)
            return single;
        return null;
    }

    private static ScaleTransform? SheetScale(Border sheet)
    {
        if (sheet.RenderTransform is TransformGroup group)
            return group.Children.OfType<ScaleTransform>()
                .FirstOrDefault();
        return null;
    }

    private void WireSheetDrag(Grid panel, Border sheet)
    {
        _sheetPanel[sheet] = panel;
        sheet.PreviewMouseWheel += (_, e) =>
        {
            var lift = _sheetLift.GetValueOrDefault(sheet);
            var maxLift = SheetMaxLift(sheet);
            var scroll = FindScrollViewer(
                e.OriginalSource as DependencyObject);
            if (e.Delta > 0 && lift < maxLift - 0.5)
            {
                StopSheetSettle(sheet);
                ApplySheetLift(sheet,
                    Math.Min(maxLift, lift + e.Delta / 4.0));
                e.Handled = true;
            }
            else if (e.Delta < 0 && lift > 0.5 &&
                     (scroll is null || scroll.VerticalOffset <= 0.5))
            {
                StopSheetSettle(sheet);
                ApplySheetLift(sheet,
                    Math.Max(0, lift + e.Delta / 4.0));
                e.Handled = true;
            }
        };
        // Grab zone is the handle strip alone, Android DragZoneDp
        // scaled: 27.6. The title under it is content, not drag.
        sheet.PreviewMouseLeftButtonDown += (_, e) =>
        {
            if (e.GetPosition(sheet).Y > 27.6) return;
            BeginSheetDrag(panel, sheet, e.GetPosition(this).Y,
                fromHandle: true);
            sheet.CaptureMouse();
            e.Handled = true;
        };
        sheet.PreviewMouseMove += (_, e) =>
        {
            if (!_draggingSheet || _dragSheet != sheet) return;
            MoveSheetDrag(e.GetPosition(this).Y);
            e.Handled = true;
        };
        sheet.PreviewMouseLeftButtonUp += (_, e) =>
        {
            if (!_draggingSheet || _dragSheet != sheet) return;
            sheet.ReleaseMouseCapture();
            EndSheetDrag(e.GetPosition(this).Y);
            e.Handled = true;
        };
        sheet.PreviewTouchDown += (_, e) =>
        {
            var point = e.GetTouchPoint(this).Position;
            if (e.GetTouchPoint(sheet).Position.Y <= 27.6)
            {
                BeginSheetDrag(panel, sheet, point.Y,
                    fromHandle: true);
                sheet.CaptureTouch(e.TouchDevice);
                e.Handled = true;
                return;
            }
            // Nested scroll handoff is decided on move: only a
            // downward pull while content sits at its top becomes
            // a sheet drag, established scrolling stays content.
            _dragPanel = panel;
            _dragSheet = sheet;
            _dragStartY = point.Y;
            _draggingSheet = false;
            _dragSamples.Clear();
            _dragSamples.Add((DateTime.UtcNow, point.Y));
        };
        sheet.PreviewTouchMove += (_, e) =>
        {
            if (_dragSheet != sheet) return;
            var y = e.GetTouchPoint(this).Position.Y;
            if (!_draggingSheet)
            {
                var scroll = FindScrollViewer(e.OriginalSource as DependencyObject);
                var lift = _sheetLift.GetValueOrDefault(sheet);
                var expands = y - _dragStartY < -10 &&
                    lift < SheetMaxLift(sheet) - 0.5;
                if (!expands && (scroll is null ||
                    scroll.VerticalOffset > 0.5 ||
                    y - _dragStartY <= 10))
                    return;
                BeginSheetDrag(panel, sheet, _dragStartY,
                    fromHandle: false);
                sheet.CaptureTouch(e.TouchDevice);
            }
            MoveSheetDrag(y);
            e.Handled = true;
        };
        sheet.PreviewTouchUp += (_, e) =>
        {
            if (_dragSheet != sheet) return;
            if (_draggingSheet)
            {
                sheet.ReleaseTouchCapture(e.TouchDevice);
                EndSheetDrag(e.GetTouchPoint(this).Position.Y);
                e.Handled = true;
            }
            else
            {
                _dragPanel = null;
                _dragSheet = null;
            }
        };
    }

    private static ScrollViewer? FindScrollViewer(DependencyObject? node)
    {
        // OriginalSource can be a Run or Hyperlink; the visual
        // tree walk throws on those. Logical parent first for
        // non-visuals, the PressScale road.
        while (node is not null)
        {
            if (node is ScrollViewer scroll) return scroll;
            node = node is System.Windows.Media.Visual
                    or System.Windows.Media.Media3D.Visual3D
                ? System.Windows.Media.VisualTreeHelper.GetParent(node)
                : LogicalTreeHelper.GetParent(node);
        }
        return null;
    }

    private void BeginSheetDrag(Grid panel, Border sheet, double y,
        bool fromHandle)
    {
        _dragPanel = panel;
        _dragSheet = sheet;
        _dragStartY = y;
        _dragFromHandle = fromHandle;
        _dragStartHeight = sheet.ActualHeight;
        _dragDefaultHeight = _sheetRestHeight.GetValueOrDefault(
            sheet, SheetRestHeight(sheet));
        _dragStartLift = _sheetLift.GetValueOrDefault(sheet);
        StopSheetSettle(sheet);
        sheet.BeginAnimation(HeightProperty, null);
        sheet.BeginAnimation(WidthProperty, null);
        if (SheetTranslate(sheet) is { } translate)
        {
            // Grabbing mid-enter captures the exact animated
            // offset as negative lift; no jump back to rest.
            var currentY = translate.Y;
            translate.BeginAnimation(TranslateTransform.YProperty, null);
            if (ScrimOf(panel) is { } scrim)
            {
                var opacity = scrim.Opacity;
                scrim.BeginAnimation(OpacityProperty, null);
                scrim.Opacity = opacity;
            }
            if (currentY > 0.5 && _dragStartLift >= 0)
            {
                _dragStartLift = -currentY;
                ApplySheetLift(sheet, _dragStartLift);
            }
        }
        _draggingSheet = true;
        _dragSamples.Clear();
        _dragSamples.Add((DateTime.UtcNow, y));
    }

    private void MoveSheetDrag(double y)
    {
        if (_dragSheet is null) return;
        var now = DateTime.UtcNow;
        _dragSamples.Add((now, y));
        _dragSamples.RemoveAll(sample =>
            now - sample.At > TimeSpan.FromMilliseconds(120));
        // The top edge follows the finger 1:1 in both directions:
        // up grows and docks, down undocks then pulls toward
        // closing, one signed lift through ApplySheetLift.
        ApplySheetLift(_dragSheet, _dragStartLift - (y - _dragStartY));
    }

    private void EndSheetDrag(double y)
    {
        if (_dragPanel is null || _dragSheet is null) return;
        var panel = _dragPanel;
        var sheet = _dragSheet;
        var now = DateTime.UtcNow;
        _dragSamples.RemoveAll(sample =>
            now - sample.At > TimeSpan.FromMilliseconds(100));
        _dragSamples.Add((now, y));
        var velocity = 0.0;
        if (_dragSamples.Count > 1)
        {
            var first = _dragSamples[0];
            var seconds = (now - first.At).TotalSeconds;
            if (seconds >= 0.016)
                velocity = (y - first.Y) / seconds;
        }
        var lift = _sheetLift.GetValueOrDefault(sheet);
        var offset = lift < 0 ? -lift : 0;
        var handleTap = _dragFromHandle &&
            Math.Abs(y - _dragStartY) <= 9.2 &&
            Math.Abs(velocity) <= 650;
        _draggingSheet = false;
        _dragPanel = null;
        _dragSheet = null;
        // Handle tap closes, Android dragZone click; a downward
        // flick or a pull past a quarter of the sheet exits.
        if ((handleTap && !_modalSheets.Contains(sheet)) ||
            velocity > 650 ||
            offset > _dragDefaultHeight * 0.25)
        {
            HidePanel(panel, sheet, sheet: true,
                releaseSpeed: Math.Max(0, velocity));
            return;
        }
        var maxLift = SheetMaxLift(sheet);
        var targetLift = velocity < -650 || lift > maxLift / 2
            ? maxLift : 0;
        SettleSheetTo(sheet, targetLift, Math.Abs(velocity));
    }

    // ---- hero, next exit, keys ----
    private void ToggleConnection()
    {
        if (_app.State.State is ConnectionState.Connected
            or ConnectionState.Connecting or ConnectionState.Jammed)
            _app.Intents.Disconnect();
        else _app.Intents.Connect();
    }

    private void OnHeroTap(object sender, MouseButtonEventArgs e)
    {
        // Whole centered square toggles, corners included,
        // the Android HeroKeyView square; the dip gates on
        // the same square in HeroKey.
        if (!Hero.InsideSquare(e.GetPosition(Hero))) return;
        Hero.Focus();
        ToggleConnection();
    }

    private void OnHeroKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key is Key.Enter or Key.Space)
        {
            e.Handled = true;
            Hero.SetPressedVisual(true);
            if (!e.IsRepeat) ToggleConnection();
        }
    }

    private void OnHeroKeyUp(object sender, KeyEventArgs e)
    {
        if (e.Key is Key.Enter or Key.Space)
        {
            e.Handled = true;
            Hero.SetPressedVisual(false);
        }
    }

    private void OnNextExit(object sender, RoutedEventArgs e) =>
        _app.Intents.NextExit();

    // Overlay priority for keyboard: the same order Escape
    // closes in, topmost first, and exactly the XAML z-order
    // read backwards. RootGrid declares Settings, Share,
    // About, Country, Log, Speed, Cleanness, AddSubscription,
    // Dialogue, Donation, Update, so Update stands topmost
    // and first here; Tab, PageUp, PageDown, mnemonics and
    // Escape all act on the overlay the user actually sees
    // on top, never one buried under it.
    private (Grid Panel, Border Border)[] OverlayStack() => new[]
    {
        (UpdatePanel, UpdateSheet),
        (DonationPanel, DonationSheet),
        (DialoguePanel, DialogueSheet),
        (AddSubscriptionPanel, AddSubscriptionSheet),
        (CleannessPanel, CleannessSheet),
        (SpeedPanel, SpeedSheet),
        (LogPanel, LogSheet),
        (CountryPanel, CountrySheet),
        (AboutPanel, AboutSheet),
        (SharePanel, ShareSheet),
        (SettingsPanel, SettingsSheet),
    };

    private void CollectFocusable(
        DependencyObject root, List<IInputElement> into)
    {
        foreach (var child in LogicalTreeHelper.GetChildren(root))
        {
            if (child is not DependencyObject node) continue;
            // A collapsing body is leaving: its children leave
            // the tab order with it, never focus in the clipped
            // dark. Raw decor never takes a stop either.
            if (node is StackPanel body &&
                _collapsingBodies.Contains(body))
                continue;
            if (node is FrameworkElement frame &&
                (frame.Visibility != Visibility.Visible ||
                 frame.Opacity <= 0 ||
                 (!double.IsNaN(frame.Height) && frame.Height <= 0)))
                continue;
            var focusable = node switch
            {
                UIElement { Focusable: true, IsVisible: true,
                    IsEnabled: true } element =>
                    element is not Control control ||
                    control.IsTabStop,
                ContentElement
                    { Focusable: true, IsEnabled: true } => true,
                _ => false,
            };
            if (focusable && node is IInputElement inputElement)
                into.Add(inputElement);
            CollectFocusable(node, into);
        }
    }

    private void OnSettingsKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key is not (Key.Up or Key.Down or Key.Home or Key.End))
            return;
        if ((Keyboard.Modifiers & ModifierKeys.Alt) != 0) return;
        if (Keyboard.FocusedElement is TextBox or PasswordBox)
            return;
        var stops = new List<IInputElement>();
        CollectFocusable(SettingsSheet, stops);
        stops.RemoveAll(stop => stop is ScrollViewer);
        if (stops.Count == 0) return;
        var index = stops.IndexOf(Keyboard.FocusedElement);
        var next = e.Key switch
        {
            Key.Home => 0,
            Key.End => stops.Count - 1,
            Key.Up => Math.Max(0, (index < 0 ? 0 : index) - 1),
            _ => Math.Min(stops.Count - 1,
                (index < 0 ? -1 : index) + 1),
        };
        stops[next].Focus();
        (stops[next] as FrameworkElement)?.BringIntoView();
        e.Handled = true;
    }

    private static ScrollViewer? FindFirstScrollViewer(
        DependencyObject root)
    {
        foreach (var item in LogicalTreeHelper.GetChildren(root))
        {
            if (item is not DependencyObject child) continue;
            if (child is ScrollViewer { IsVisible: true } scroller)
                return scroller;
            if (FindFirstScrollViewer(child) is { } nested)
                return nested;
        }
        return null;
    }

    private void OnWindowPreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key is Key.PageDown or Key.PageUp &&
            Keyboard.FocusedElement is not (TextBox or PasswordBox))
        {
            foreach (var (panel, border) in OverlayStack())
            {
                if (panel.Visibility != Visibility.Visible)
                    continue;
                var scroller = FindFirstScrollViewer(border);
                if (scroller is null) return;
                if (e.Key == Key.PageDown) scroller.PageDown();
                else scroller.PageUp();
                e.Handled = true;
                return;
            }
        }
        if (e.Key == Key.Tab)
        {
            // Tab cycles inside the topmost open overlay, never
            // into the main surface under the scrim.
            foreach (var (panel, border) in OverlayStack())
            {
                if (panel.Visibility != Visibility.Visible)
                    continue;
                var stops = new List<IInputElement>();
                CollectFocusable(border, stops);
                // ScrollViewers and the sheet border carry no
                // designed focus ring; PageUp/PageDown above
                // owns sheet scrolling, initial focus owns the
                // border. Neither is a Tab stop.
                stops.RemoveAll(stop =>
                    stop is ScrollViewer or Border);
                if (stops.Count == 0) return;
                var current = stops.IndexOf(
                    Keyboard.FocusedElement);
                var backwards = (Keyboard.Modifiers &
                    ModifierKeys.Shift) != 0;
                var next = current < 0
                    ? backwards ? stops[^1] : stops[0]
                    : stops[(current + (backwards ? -1 : 1) +
                        stops.Count) % stops.Count];
                next.Focus();
                e.Handled = true;
                return;
            }
            return;
        }
        // Mnemonics: Alt plus a Latin letter or digit, the
        // physical key position in every language, dispatched
        // only inside the topmost open overlay or the main
        // surface. Ctrl+Alt is AltGr text entry and is never
        // hijacked; text fields keep their Alt road too.
        var altKey = e.Key == Key.System ? e.SystemKey : e.Key;
        if ((Keyboard.Modifiers & ModifierKeys.Alt) != 0 &&
            (Keyboard.Modifiers & ModifierKeys.Control) == 0 &&
            Keyboard.FocusedElement is not (TextBox or PasswordBox) &&
            altKey is >= Key.A and <= Key.Z or
                >= Key.D0 and <= Key.D9 or Key.OemPlus or Key.Add)
        {
            var wanted = altKey switch
            {
                Key.OemPlus or Key.Add => "Alt+Plus",
                >= Key.D0 and <= Key.D9 =>
                    "Alt+" + (altKey - Key.D0),
                _ => "Alt+" + altKey,
            };
            DependencyObject scope = this;
            (Grid Panel, Border Border)? top = null;
            foreach (var overlay in OverlayStack())
                if (overlay.Panel.Visibility == Visibility.Visible)
                {
                    top = overlay;
                    scope = overlay.Border;
                    break;
                }
            FrameworkElement? match = null;
            void Walk(DependencyObject node)
            {
                foreach (var item in
                         LogicalTreeHelper.GetChildren(node))
                {
                    if (match is not null) return;
                    if (item is not DependencyObject child) continue;
                    if (child is FrameworkElement element &&
                        element.IsVisible && element.IsEnabled &&
                        AutomationProperties.GetAccessKey(element) ==
                            wanted &&
                        !(top is null && OverlayStack().Any(
                            overlay => IsDescendantOf(
                                element, overlay.Border))))
                    {
                        match = element;
                        return;
                    }
                    Walk(child);
                }
            }
            Walk(scope);
            if (match is Button button)
            {
                ((System.Windows.Automation.Provider
                    .IInvokeProvider)
                    new ButtonAutomationPeer(button)).Invoke();
                e.Handled = true;
                return;
            }
            if (match is CheckBox checkBox)
            {
                checkBox.IsChecked = checkBox.IsChecked != true;
                e.Handled = true;
                return;
            }
            if (match is not null &&
                ReferenceEquals(match, Hero))
            {
                ToggleConnection();
                e.Handled = true;
                return;
            }
            if (match is not null &&
                ReferenceEquals(match, StatusCard))
            {
                _cleanSignature = 0;
                _cleanStaggerPending = true;
                ShowPanel(CleannessPanel, CleannessSheet,
                    sheet: true);
                RenderCleanness(_app.State, DisplayFont());
                e.Handled = true;
                return;
            }
            if (match is not null &&
                ReferenceEquals(match, TrafficCard))
            {
                ShowPanel(SpeedPanel, SpeedSheet, sheet: true);
                RenderSpeed(_app.State, DisplayFont());
                StaggerIn(SpeedContent);
                e.Handled = true;
                return;
            }
            if (match is not null &&
                ReferenceEquals(match, LogExportCard))
            {
                ExportSettingsLog();
                e.Handled = true;
                return;
            }
            if (wanted == "Alt+X" && top is { } closing)
            {
                if (closing.Panel == SettingsPanel) CloseSettings();
                else if (closing.Panel == DialoguePanel)
                    CloseDialogue();
                else HidePanel(closing.Panel, closing.Border,
                    sheet: closing.Panel != SharePanel &&
                           closing.Panel != AboutPanel &&
                           closing.Panel != DonationPanel);
                e.Handled = true;
                return;
            }
            return;
        }
        if (e.Key != Key.Escape) return;
        if (Keyboard.FocusedElement is ComboBox { IsDropDownOpen: true })
            return;
        // Escape closes in OverlayStack order, topmost first:
        // Update before Dialogue, matching the z-order.
        if (UpdatePanel.Visibility == Visibility.Visible)
            HidePanel(UpdatePanel, UpdateSheet, sheet: true);
        else if (DonationPanel.Visibility == Visibility.Visible)
            HidePanel(DonationPanel, DonationSheet, sheet: false);
        else if (DialoguePanel.Visibility == Visibility.Visible)
            CloseDialogue();
        else if (AddSubscriptionPanel.Visibility == Visibility.Visible)
            HidePanel(AddSubscriptionPanel, AddSubscriptionSheet, sheet: true);
        else if (CleannessPanel.Visibility == Visibility.Visible)
            HidePanel(CleannessPanel, CleannessSheet, sheet: true);
        else if (SpeedPanel.Visibility == Visibility.Visible)
            HidePanel(SpeedPanel, SpeedSheet, sheet: true);
        else if (LogPanel.Visibility == Visibility.Visible)
            HidePanel(LogPanel, LogSheet, sheet: true);
        else if (CountryPanel.Visibility == Visibility.Visible)
            HidePanel(CountryPanel, CountrySheet, sheet: true);
        else if (AboutPanel.Visibility == Visibility.Visible)
            HidePanel(AboutPanel, AboutSheet, sheet: false);
        else if (SharePanel.Visibility == Visibility.Visible)
            HidePanel(SharePanel, ShareSheet, sheet: false);
        else if (SettingsPanel.Visibility == Visibility.Visible)
            CloseSettings();
        else return;
        e.Handled = true;
    }

    private static bool TryCopy(string text)
    {
        try { Clipboard.SetText(text); return true; }
        catch { return false; }
    }

    private static bool OpenUrl(string url)
    {
        try
        {
            Process.Start(new ProcessStartInfo(url)
                { UseShellExecute = true });
            return true;
        }
        catch { return false; }
    }

    private void OnTerminalCopy(object sender, RoutedEventArgs e) =>
        CopyTerminalProxy(Enum.TryParse<TerminalShell>(
            _app.Settings.TerminalShell, out var shell) &&
            Enum.IsDefined(shell)
                ? shell : TerminalShell.PowerShell);

    private void OnTerminalShellCopy(
        object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string name } ||
            !Enum.TryParse<TerminalShell>(name, out var shell) ||
            !Enum.IsDefined(shell))
            return;
        _app.Settings.TerminalShell = shell.ToString();
        _app.SaveSettings();
        CopyTerminalProxy(shell);
    }

    private void CopyTerminalProxy(TerminalShell shell)
    {
        _settingsNoteTransient = TryCopy(TerminalProxy.CopyText(
                shell, _app.State.SocksPort))
            ? L10n.T("Copied") + ". " + L10n.T(
                "Already-open terminals keep the old value. Open a new terminal to use the proxy.")
            : L10n.T("Failed");
        _settingsNoteUntil = DateTime.UtcNow.AddSeconds(3.5);
        SettingsNote.Text = _settingsNoteTransient;
        ArmTransientTimer();
    }

    private void OnRestoreProxy(object sender, RoutedEventArgs e)
    {
        if (_app.Controller is not null)
            _ = _app.Controller.RestoreProxyOnRulingAsync();
    }

    // ---- update ----
    public bool AnyOverlayOpen => new[]
    {
        SettingsPanel, SharePanel, AboutPanel, CountryPanel,
        LogPanel, SpeedPanel, CleannessPanel, AddSubscriptionPanel,
        DialoguePanel, DonationPanel, UpdatePanel,
    }.Any(panel => panel.Visibility == Visibility.Visible);

    // Shared completion road: a check that reached GitHub
    // clears the network-off memory, a direct-road transport
    // failure sets it, every other failure leaves it exactly as
    // it was. The memory is a record only; nothing gates on it.
    public void ApplyUpdateResult(UpdateResult result)
    {
        var settings = _app.Settings;
        var before = settings.UpdateNetworkOff;
        if (result.Verdict is UpdateVerdict.Newer
                or UpdateVerdict.Latest)
            settings.UpdateNetworkOff = false;
        else if (result.NoNetwork)
            settings.UpdateNetworkOff = true;
        if (settings.UpdateNetworkOff != before)
            _app.SaveSettings();
    }

    public void HandleAutomaticUpdate(UpdateResult result)
    {
        ApplyUpdateResult(result);
        if (result.Verdict is UpdateVerdict.Newer &&
            result.Release is { } release &&
            UpdateCheck.ShouldShowAutomatic(
                release, _app.Settings.DismissedUpdateVersion,
                overlayOpen: false))
        {
            // An open overlay defers the dialogue, never loses
            // it: the release is preserved and offered when the
            // surface frees, the announcement road's bounded
            // retry. The update dialogue itself standing open is
            // not a blocker; showing refreshes it in place.
            if (!AnyOverlayOpen ||
                UpdatePanel.Visibility == Visibility.Visible)
                ShowUpdateDialogue(release);
            else
            {
                _pendingAutomaticUpdate = release;
                _ = OfferPendingAutomaticUpdateAsync();
            }
        }
        Render();
    }

    private ReleaseInfo? _pendingAutomaticUpdate;
    private bool _pendingAutomaticUpdateOffering;

    private async Task OfferPendingAutomaticUpdateAsync()
    {
        if (_pendingAutomaticUpdateOffering) return;
        _pendingAutomaticUpdateOffering = true;
        try
        {
            for (var tries = 0; tries < 24; tries++)
            {
                await Task.Delay(TimeSpan.FromSeconds(5))
                    .ConfigureAwait(true);
                if (_pendingAutomaticUpdate is not { } release)
                    return;
                // Dismissed or switched off while waiting: the
                // preserved offer dies quietly, never resurrects
                // a version the user already answered.
                if (!_app.Settings.AutoUpdateCheck ||
                    !UpdateCheck.ShouldShowAutomatic(
                        release,
                        _app.Settings.DismissedUpdateVersion,
                        overlayOpen: false))
                {
                    _pendingAutomaticUpdate = null;
                    return;
                }
                if (!AnyOverlayOpen ||
                    UpdatePanel.Visibility == Visibility.Visible)
                {
                    _pendingAutomaticUpdate = null;
                    ShowUpdateDialogue(release);
                    return;
                }
            }
            // Bounded: an overlay held open past the window drops
            // the offer; the next launch or manual check finds it
            // again. Nothing polls forever behind the user.
            _pendingAutomaticUpdate = null;
        }
        catch { /* a deferred offer never breaks the window */ }
        finally { _pendingAutomaticUpdateOffering = false; }
    }

    private async void OnUpdate(object sender, RoutedEventArgs e)
    {
        if (_app.Controller is null || _updateChecking) return;
        _updateChecking = true;
        AboutUpdateButton.IsEnabled = false;
        Render();
        try
        {
            var result = await _app.Controller.CheckUpdateAsync();
            ApplyUpdateResult(result);
            // Manual status stays behind About, Android shape;
            // no message dialogue replaces it.
            switch (result.Verdict)
            {
                case UpdateVerdict.Newer
                    when result.Release is not null:
                    _updateStatusKey = "";
                    _updateStatusVersion =
                        UpdateCheck.NormalizeVersion(result.Release.Version);
                    ShowUpdateDialogue(result.Release);
                    break;
                case UpdateVerdict.Latest:
                    _updateStatusVersion = "";
                    _updateStatusKey = "You have the latest version";
                    break;
                default:
                    _updateStatusVersion = "";
                    _updateStatusKey = result.MessageKey;
                    break;
            }
        }
        catch
        {
            _updateStatusVersion = "";
            _updateStatusKey = "Update check failed.";
        }
        finally
        {
            _updateChecking = false;
            AboutUpdateButton.IsEnabled = true;
            Render();
        }
    }

    private void ShowMessage(string title, string body) =>
        ShowDialogue(title, body, L10n.T("Got it"));

    public void ShowUpdateDialogue(ReleaseInfo release)
    {
        var replacing = UpdatePanel.Visibility == Visibility.Visible &&
            _updateRelease is not null &&
            UpdateCheck.NormalizeVersion(_updateRelease.Version) !=
                UpdateCheck.NormalizeVersion(release.Version);
        _updateRelease = release;
        if (UpdatePanel.Visibility == Visibility.Visible)
        {
            RenderUpdateDialogue(preserveScroll: !replacing);
            if (replacing)
                Dispatcher.BeginInvoke(
                    () => UpdateNotesScroll.ScrollToTop(),
                    DispatcherPriority.Loaded);
            return;
        }
        _updateRenderedKey = "";
        _updateRenderedBody = "";
        RenderUpdateDialogue(preserveScroll: false);
        LayoutFractionSheets();
        ShowPanel(UpdatePanel, UpdateSheet, sheet: true);
        if (_updateScrollResetPending)
        {
            _updateScrollResetPending = false;
            Dispatcher.BeginInvoke(
                () => UpdateNotesScroll.ScrollToTop(),
                DispatcherPriority.Loaded);
        }
    }

    private string _updateRenderedBody = "";
    private string _updateRenderedKey = "";

    private void RenderUpdateDialogue(bool preserveScroll)
    {
        if (_updateRelease is not { } release) return;
        var version = UpdateCheck.NormalizeVersion(release.Version);
        // Exact body compare, never a hash: a collision would
        // leave stale release notes standing as current.
        var key = L10n.Language + "|" + version + "|" +
            _app.Palette.GetHashCode() + "|" +
            DisplayFont().Source + "|" + FontFamily.Source;
        SetName(UpdateNotesScroll, L10n.T("Update available"));
        SetAccess(UpdateLaterButton, "Alt+L", L10n.T("Later"));
        SetAccess(UpdateOpenButton, "Alt+O",
            L10n.T("Open release"));
        UpdateVersionChip.Margin = new Thickness(18.4, 0, 0, 0);
        UpdateTitle.Text = L10n.T("Update available");
        UpdateTitle.FontFamily = DisplayFont();
        UpdateVersionText.Text = "v" + version;
        UpdateVersionText.FontFamily = DisplayFont();
        UpdateSubtitle.Text = L10n.UpdateSubtitle(
            version, UpdateCheck.CurrentVersion());
        UpdateLaterButton.Content = L10n.T("Later");
        UpdateOpenButton.Content =
            DateTime.UtcNow < _updateOpenFailedUntil
                ? L10n.T("Failed") : L10n.T("Open release");
        UpdateLaterButton.FontFamily = DisplayFont();
        UpdateOpenButton.FontFamily = DisplayFont();
        if (key == _updateRenderedKey &&
            string.Equals(release.Body, _updateRenderedBody,
                StringComparison.Ordinal))
            return;
        _updateRenderedKey = key;
        _updateRenderedBody = release.Body;
        var offset = preserveScroll
            ? UpdateNotesScroll.VerticalOffset : 0;
        var section = ReleaseNotes.Select(
            ReleaseNotes.CapPerLanguage(release.Body), L10n.Language);
        var blocks = ReleaseNotes.Parse(section);
        UpdateNotes.Children.Clear();
        for (var i = 0; i < blocks.Count; i++)
            UpdateNotes.Children.Add(NoteBlockView(blocks[i], i == 0));
        UpdateNotesCard.Visibility = blocks.Count > 0
            ? Visibility.Visible : Visibility.Collapsed;
        if (preserveScroll && offset > 0)
            Dispatcher.BeginInvoke(
                () => UpdateNotesScroll.ScrollToVerticalOffset(offset),
                DispatcherPriority.Loaded);
    }

    private void OnUpdateClose(object sender, RoutedEventArgs e) =>
        HidePanel(UpdatePanel, UpdateSheet, sheet: true);

    // Only Later postpones this version. Scrim, Esc, drag and
    // Open release dismiss the sheet and remember nothing.
    private void OnUpdateLater(object sender, RoutedEventArgs e)
    {
        if (_updateRelease is { } release)
        {
            _app.Settings.DismissedUpdateVersion =
                UpdateCheck.NormalizeVersion(release.Version);
            _app.SaveSettings();
        }
        HidePanel(UpdatePanel, UpdateSheet, sheet: true);
    }

    private void OnUpdateOpen(object sender, RoutedEventArgs e)
    {
        var url = _updateRelease is { } release &&
            ReleaseNotes.IsSafeLink(release.HtmlUrl)
            ? release.HtmlUrl : UpdateCheck.ReleasesPage;
        if (OpenUrl(url))
            HidePanel(UpdatePanel, UpdateSheet, sheet: true);
        else
        {
            _updateOpenFailedUntil =
                DateTime.UtcNow.AddSeconds(3.5);
            UpdateOpenButton.Content = L10n.T("Failed");
            ArmTransientTimer();
        }
    }

    // One block renderer for release notes and announcements.
    // The dialogue road keeps the announcement body at the
    // dialogue's own 16/20 (a plain announcement paragraph is
    // the exact text block it always was); release notes keep
    // their 14/18.2 card size. Headings, markers, depth and
    // spacing are the same shape on both roads.
    private UIElement NoteBlockView(
        NoteBlock block, bool first, bool dialogue = false)
    {
        var heading = block.Kind == "heading";
        var text = new TextBlock
        {
            FontSize = heading
                ? block.Level <= 2 ? 22 : dialogue ? 18 : 16
                : dialogue ? 16 : 14,
            LineHeight = heading
                ? block.Level <= 2 ? 28 : dialogue ? 23 : 21
                : dialogue ? 20 : 18.2,
            TextWrapping = TextWrapping.Wrap,
            Foreground = heading ? Role("Primary") : Role("OnSurface"),
            FontFamily = heading ? DisplayFont() : FontFamily,
        };
        foreach (var segment in block.Segments)
        {
            switch (segment.Kind)
            {
                case "bold":
                    text.Inlines.Add(
                        new System.Windows.Documents.Run(segment.Text)
                        { FontWeight = FontWeights.Bold });
                    break;
                case "italic":
                    text.Inlines.Add(
                        new System.Windows.Documents.Run(segment.Text)
                        { FontStyle = FontStyles.Italic });
                    break;
                case "bolditalic":
                    text.Inlines.Add(
                        new System.Windows.Documents.Run(segment.Text)
                        {
                            FontWeight = FontWeights.Bold,
                            FontStyle = FontStyles.Italic,
                        });
                    break;
                case "code":
                    text.Inlines.Add(
                        new System.Windows.Documents.Run(segment.Text)
                        {
                            FontFamily = new FontFamily("Consolas"),
                            Background = Role("SurfaceContainerHigh"),
                        });
                    break;
                case "link":
                    var hyperlink =
                        new System.Windows.Documents.Hyperlink(
                            new System.Windows.Documents.Run(segment.Text))
                        {
                            NavigateUri = new Uri(segment.Url),
                            Foreground = Role("Primary"),
                            TextDecorations =
                                TextDecorations.Underline,
                        };
                    var url = segment.Url;
                    hyperlink.Click += (_, _) =>
                    {
                        if (!dialogue || !DialogueDismissHeld)
                            OpenUrl(url);
                    };
                    if (dialogue)
                        _dialogueBodyLinks.Add(hyperlink);
                    text.Inlines.Add(hyperlink);
                    break;
                default:
                    text.Inlines.Add(
                        new System.Windows.Documents.Run(segment.Text));
                    break;
            }
        }
        var top = first ? 0 : 11.5;
        if (block.Kind is "bullet" or "numbered")
        {
            // Android releaseNoteRow: the marker column stays
            // on the start edge and depth is marginStart on the
            // text alone, physical left in LTR and physical
            // right in RTL, between marker and text.
            var indent = block.Kind == "bullet"
                ? block.Depth * 18.4 : 0;
            text.Margin = new Thickness(indent, 0, 0, 0);
            var grid = new Grid
            {
                Margin = new Thickness(0, top, 0, 0),
            };
            grid.ColumnDefinitions.Add(new ColumnDefinition
                { Width = new GridLength(23) });
            grid.ColumnDefinitions.Add(new ColumnDefinition());
            var marker = new TextBlock
            {
                Text = block.Kind == "bullet" ? "●" : block.Number + ".",
                FontSize = block.Kind == "bullet"
                    ? dialogue ? 9 : 8
                    : dialogue ? 16 : 14,
                FontFamily = DisplayFont(),
                FontWeight = FontWeights.Bold,
                Foreground = Role("Primary"),
                TextAlignment = TextAlignment.Center,
                Margin = new Thickness(
                    0, dialogue ? 4 : 3.45, 0, 0),
            };
            grid.Children.Add(marker);
            Grid.SetColumn(text, 1);
            grid.Children.Add(text);
            return grid;
        }
        text.Margin = new Thickness(0, top, 0, 0);
        return text;
    }

    protected override void OnClosing(
        System.ComponentModel.CancelEventArgs e)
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
        e.Cancel = true;
        _app.RequestQuit();
        base.OnClosing(e);
    }
}

// Android SpeedGaugeView copied in shape and detail: 240 degree
// arc from 150 degrees, piecewise marks, 48 tick ring lit by real
// phase progress under a rotating shimmer, outer download curve,
// inner upload curve on top of it, glow under each curve, bright
// head with white core, spark trail while live, delay scanner
// with fading tail, DONE burst of alternating sparks, and the
// center reading DONE over Mbps when finished. Sizes are
// fractions of the view itself, exactly as Android. Center phase
// words stay English in Rajdhani, the Android paint rule; the
// localized words ride the legend and tiles. Reduced motion
// renders the same final curves still: no shimmer, sparks,
// scanner or burst. One FrameworkElement paints it all; pens and
// brushes are cached by color and thickness so the live loop
// allocates no shape tree per frame.
public sealed class SpeedGaugeView : FrameworkElement
{
    public Palette? Palette { get; set; }
    public FontFamily DisplayFont { get; set; } = new("Segoe UI");
    public FontFamily SemiFont { get; set; } = new("Segoe UI");
    public bool Rtl { get; set; }
    public SpeedPhase Phase { get; set; }
    public double Fraction { get; set; }
    public double DownMbps { get; set; }
    public double UpMbps { get; set; }
    public double LiveMbps { get; set; }
    public double DelayMs { get; set; }
    public bool Running { get; set; }
    public double EffectPhase { get; set; }
    public DateTime DoneAt { get; set; } = DateTime.MinValue;
    public string PhaseLabel { get; set; } = "";

    public SpeedGaugeView()
    {
        // A reading, not a control: in the automation tree with
        // name, value and state, never in the tab order.
        Focusable = false;
        AutomationProperties.SetLiveSetting(
            this, AutomationLiveSetting.Polite);
    }

    private readonly Dictionary<(Color, double, byte), Pen> _pens = new();
    private readonly Dictionary<(Color, byte), SolidColorBrush> _brushes =
        new();
    private string _textKey = "";
    private FormattedText? _centerText;
    private FormattedText? _phaseText;
    private FormattedText? _unitText;
    private string _markKey = "";
    private FormattedText[]? _markTexts;

    private static bool ReducedMotion =>
        !SystemParameters.ClientAreaAnimation;

    // Android runningPhase: Connecting counts only while the run
    // is live, the three measured phases always do, and the
    // effects clock exists only when animators are on.
    private bool EffectsRunning => !ReducedMotion && Phase switch
    {
        SpeedPhase.Connecting => Running,
        SpeedPhase.Latency or SpeedPhase.Download or
            SpeedPhase.Upload => true,
        _ => false,
    };

    // Caches stay bounded: live alpha and thickness variants
    // across themes and sizes clear at 256 instead of growing
    // for the life of the window.
    private SolidColorBrush Brush(Color color, byte alpha = 255)
    {
        var key = (color, alpha);
        if (_brushes.TryGetValue(key, out var brush)) return brush;
        if (_brushes.Count >= 256) _brushes.Clear();
        brush = new SolidColorBrush(
            Color.FromArgb(alpha, color.R, color.G, color.B));
        brush.Freeze();
        _brushes[key] = brush;
        return brush;
    }

    private Pen Pen(Color color, double thickness, byte alpha = 255)
    {
        var key = (color, Math.Round(thickness, 2), alpha);
        if (_pens.TryGetValue(key, out var pen)) return pen;
        if (_pens.Count >= 256) _pens.Clear();
        pen = new Pen(Brush(color, alpha), thickness)
        {
            StartLineCap = PenLineCap.Round,
            EndLineCap = PenLineCap.Round,
            LineJoin = PenLineJoin.Round,
        };
        pen.Freeze();
        _pens[key] = pen;
        return pen;
    }

    private static Point Polar(Point center, double radius,
        double fraction)
    {
        var angle = (150 + 240 * Math.Clamp(fraction, 0, 1)) *
            Math.PI / 180;
        return new Point(center.X + radius * Math.Cos(angle),
            center.Y + radius * Math.Sin(angle));
    }

    private static StreamGeometry Arc(Point center, double radius,
        double from, double to)
    {
        var geometry = new StreamGeometry();
        using var context = geometry.Open();
        context.BeginFigure(Polar(center, radius, from), false, false);
        context.ArcTo(Polar(center, radius, to),
            new Size(radius, radius), 0, to - from > 0.75,
            SweepDirection.Clockwise, true, false);
        geometry.Freeze();
        return geometry;
    }

    private FormattedText Text(string text, double size, Brush brush,
        bool bold = true)
    {
        var typeface = new Typeface(
            bold ? DisplayFont : SemiFont, FontStyles.Normal,
            bold ? FontWeights.Bold : FontWeights.Normal,
            FontStretches.Normal);
        return new FormattedText(text,
            System.Globalization.CultureInfo.InvariantCulture,
            FlowDirection.LeftToRight,
            typeface, size, brush, 1.0)
        { TextAlignment = TextAlignment.Center };
    }

    // One curve, Android drawCurve: soft glow under at 1.9x the
    // stroke, solid legend color over, bright head with a white
    // core and, while its phase runs, a spark trail falling
    // behind the head on the golden-ratio seed.
    private void DrawCurve(DrawingContext dc, Point center,
        double radius, double stroke, double mbps, Color color,
        bool live, double size)
    {
        var fraction = SpeedTestRunner.GaugeFraction(mbps);
        if (fraction <= 0) return;
        dc.DrawGeometry(null,
            Pen(color, stroke * 1.9, (byte)(live ? 90 : 55)),
            Arc(center, radius, 0, fraction));
        dc.DrawGeometry(null, Pen(color, stroke),
            Arc(center, radius, 0, fraction));
        var head = Polar(center, radius, fraction);
        if (live)
        {
            for (var i = 0; i < 14; i++)
            {
                var seed = (i * 0.618034 + EffectPhase) % 1;
                var back = seed * 0.16;
                var rr = radius + (seed - 0.5) * stroke * 1.6;
                var dot = Polar(center, rr, fraction * (1 - back));
                var r = size * 0.008 * (1 - seed * 0.6);
                dc.DrawEllipse(
                    Brush(color, (byte)((1 - seed) * 190)),
                    null, dot, r, r);
            }
            var pulse = 1 + 0.25 *
                Math.Sin(EffectPhase * 6.2831855);
            var halo = stroke * 0.95 * pulse;
            dc.DrawEllipse(Brush(color, 110), null, head,
                halo, halo);
        }
        dc.DrawEllipse(Brush(color), null, head,
            stroke * 0.52, stroke * 0.52);
        dc.DrawEllipse(Brushes.White, null, head,
            stroke * 0.24, stroke * 0.24);
    }

    protected override void OnRender(DrawingContext dc)
    {
        base.OnRender(dc);
        var palette = Palette;
        if (palette is null || ActualWidth <= 40 || ActualHeight <= 40)
            return;
        var size = Math.Min(ActualWidth, ActualHeight);
        var center = new Point(ActualWidth / 2, ActualHeight * 0.54);
        var radius = size * 0.38;
        var stroke = size * 0.075;
        var tickRadius = radius + stroke * 1.05;
        var innerRadius = radius - stroke * 1.45;
        var innerStroke = stroke * 0.58;
        var markRadius = innerRadius - innerStroke * 1.5;
        var now = DateTime.UtcNow;
        var running = EffectsRunning;
        var phaseColor = Phase switch
        {
            SpeedPhase.Latency or SpeedPhase.Connecting =>
                palette.Tertiary,
            SpeedPhase.Upload => palette.Secondary,
            _ => palette.Primary,
        };

        // Tick ring outside the curves: ticks light with real
        // phase progress, a shimmer wave runs over them while
        // the phase runs, DONE rests at download alpha 70.
        for (var i = 0; i < 48; i++)
        {
            var at = i / 47.0;
            var lit = running && at <= Fraction;
            var wave = running
                ? 0.5 + 0.5 * Math.Sin(
                    (at - EffectPhase) * 12.566371)
                : 0;
            Color color;
            byte alpha;
            if (lit)
            {
                color = phaseColor;
                alpha = (byte)(120 + 120 * wave);
            }
            else if (running)
            {
                color = phaseColor;
                alpha = (byte)(26 + 44 * wave);
            }
            else if (Phase == SpeedPhase.Done)
            {
                color = palette.Primary;
                alpha = 70;
            }
            else
            {
                color = palette.OnSurfaceVariant;
                alpha = 34;
            }
            dc.DrawLine(Pen(color, size * 0.008, alpha),
                Polar(center, tickRadius - size * 0.016, at),
                Polar(center, tickRadius + size * 0.016, at));
        }

        // Tracks: download outer in surfaceContainerHigh, upload
        // inner in its legend color at alpha 42.
        dc.DrawGeometry(null,
            Pen(palette.SurfaceContainerHigh, stroke),
            Arc(center, radius, 0, 1));
        dc.DrawGeometry(null,
            Pen(palette.Secondary, innerStroke, 42),
            Arc(center, innerRadius, 0, 1));

        // Delay scanner: a sweeping needle with a fading tail
        // inside the empty scale, never a filled arc, because
        // milliseconds are not Mbps.
        if (running && Phase is SpeedPhase.Latency or
                SpeedPhase.Connecting)
        {
            var sweepAt = 0.5 + 0.5 *
                Math.Sin(EffectPhase * 6.2831855);
            for (var i = 0; i < 18; i++)
            {
                var back = i / 18.0 * 0.14;
                var at = Math.Clamp(sweepAt - back, 0, 1);
                var r = size * 0.011 * (1 - i / 36.0);
                dc.DrawEllipse(
                    Brush(palette.Tertiary,
                        (byte)((1 - i / 18.0) * 200)),
                    null, Polar(center, radius, at), r, r);
            }
        }

        DrawCurve(dc, center, radius, stroke, DownMbps,
            palette.Primary,
            live: running && Phase == SpeedPhase.Download,
            size: size);
        DrawCurve(dc, center, innerRadius, innerStroke, UpMbps,
            palette.Secondary,
            live: running && Phase == SpeedPhase.Upload,
            size: size);

        // DONE burst: one ring of sparks in both legend colors
        // expanding off the curves and fading, decelerate over
        // 900ms, once on arrival.
        if (!ReducedMotion && DoneAt != DateTime.MinValue)
        {
            var t = (now - DoneAt).TotalMilliseconds / 900;
            if (t is >= 0 and < 1)
            {
                var burst = 1 - (1 - t) * (1 - t);
                for (var i = 0; i < 36; i++)
                {
                    var rr = radius +
                        stroke * (0.6 + burst * 2.2);
                    var r = size * 0.010 * (1 - burst * 0.5);
                    dc.DrawEllipse(
                        Brush(i % 2 == 0
                                ? palette.Primary
                                : palette.Secondary,
                            (byte)((1 - burst) * 220)),
                        null, Polar(center, rr, i / 35.0), r, r);
                }
            }
        }

        // Mark labels on the piecewise scale, semibold at
        // size * 0.052, baseline dropped 0.35 of the text size.
        // The nine texts cache by size, color and font; the
        // live loop repaints them, never rebuilds them.
        var labels = SpeedGaugeHooks.MarkLabels;
        var labelSize = size * 0.052;
        var markKey = (int)size + "|" +
            palette.OnSurfaceVariant.GetHashCode() + "|" +
            SemiFont.Source;
        if (markKey != _markKey || _markTexts is null)
        {
            _markKey = markKey;
            _markTexts = labels.Select(label => Text(label,
                labelSize, Brush(palette.OnSurfaceVariant),
                bold: false)).ToArray();
        }
        for (var i = 0; i < labels.Length; i++)
        {
            var point = Polar(center, markRadius, i / 8.0);
            var text = _markTexts[i];
            dc.DrawText(text, new Point(point.X - text.Width / 2,
                point.Y + labelSize * 0.35 - text.Baseline));
        }

        // Center from the hooks exact, so paint and automation
        // can never drift: DONE alone over Mbps when finished,
        // both curves carrying the two results.
        var done = Phase == SpeedPhase.Done;
        var (number, unit, _) = SpeedGaugeHooks.CenterReading(
            Phase, LiveMbps, DelayMs);
        var key = PhaseLabel + "|" + number + "|" + unit + "|" +
            (int)size + "|" + palette.GetHashCode() + "|" +
            running + "|" + DisplayFont.Source + "|" +
            SemiFont.Source;
        if (key != _textKey)
        {
            _textKey = key;
            _phaseText = Text(PhaseLabel, size * 0.058,
                Brush(running
                    ? phaseColor : palette.OnSurfaceVariant),
                bold: false);
            _centerText = Text(number,
                size * (done ? 0.115 : 0.13),
                Brush(palette.OnSurface));
            _unitText = Text(unit, size * 0.055,
                Brush(palette.OnSurfaceVariant), bold: false);
        }
        if (!done && _phaseText is not null)
            dc.DrawText(_phaseText, new Point(
                center.X - _phaseText.Width / 2,
                center.Y - size * 0.045 - _phaseText.Baseline));
        if (_centerText is not null)
            dc.DrawText(_centerText, new Point(
                center.X - _centerText.Width / 2,
                center.Y + size * (done ? 0.055 : 0.085) -
                    _centerText.Baseline));
        if (_unitText is not null)
            dc.DrawText(_unitText, new Point(
                center.X - _unitText.Width / 2,
                center.Y + size * (done ? 0.14 : 0.155) -
                    _unitText.Baseline));
    }
}
