// SPDX-License-Identifier: AGPL-3.0-only
// App head: single instance, settings and language first launch, theme,
// tray, and the AppController that wires every intent to the engine.
// Purpose: one button, checked-first, honest narration, same as Android.
// Iran-road note: first launch must connect from the seed list even when
// the list download dies on a filtered road, so nothing here blocks on
// the network before the window and controller exist.
using System.IO;
using System.Windows;
using Microsoft.Win32;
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

    private string _lastUnhandled = "";
    private int _renderPending;
    private int _renderCausedByUser;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        // One global road for async void handlers and dispatcher
        // work: log it, narrate it in the session steps, keep
        // the app alive. The same failure repeating every tick
        // logs once, never a flood.
        DispatcherUnhandledException += (_, args) =>
        {
            args.Handled = true;
            var message = args.Exception.GetType().Name + ": " +
                          args.Exception.Message;
            if (message == _lastUnhandled) return;
            _lastUnhandled = message;
            LogError("unhandled", args.Exception);
            State.LogLines.Add(
                WayOut.Engine.DecisiveLog.Redact("error: " + message));
            while (State.LogLines.Count > 200)
                State.LogLines.RemoveAt(0);
            try { _window?.Render(); }
            catch { /* Render threw once; never recurse here. */ }
        };
        try
        {
            StartupCore(e);
        }
        catch (Exception ex)
        {
            // Settings load is safe by design, but controller
            // construction or Initialize throwing must not be a
            // silent crash with no log line.
            LogError("startup", ex);
            MessageBox.Show(
                L10n.T("WayOut could not start.") + "\n\n" + ex.Message,
                "WayOut", MessageBoxButton.OK, MessageBoxImage.Error);
            Shutdown(1);
        }
    }

    private static void LogError(string where, Exception ex)
    {
        try
        {
            Directory.CreateDirectory(Settings.StateDir());
            File.AppendAllText(
                Path.Combine(Settings.StateDir(), "wayout.log"),
                DateTimeOffset.Now.ToString("O") + " " + where +
                " error: " + ex + "\n");
        }
        catch { /* the message box still speaks */ }
    }

    private void StartupCore(StartupEventArgs e)
    {
        Settings = Settings.Load();
        L10n.Load(() => Settings.Language, lang =>
        {
            Settings.Language = lang;
            Settings.Save();
        });
        ApplyTheme();
        // Live system theme and Windows accent: Android follows
        // the system at once, Windows must too. The event can fire
        // on a system thread, so re-resolve on the dispatcher and
        // only when the saved choices actually read the system.
        SystemEvents.UserPreferenceChanged += OnUserPreferenceChanged;

        var wantsConnect = e.Args.Contains(Autostart.ConnectArgument);
        _window = new MainWindow(this);
        _single = new SingleInstance("WayOut", () => Dispatcher.Invoke(() =>
        {
            // A focus signal landing while quitting must not
            // resurrect the window or start a connect behind
            // the teardown already running.
            if (_quitting) return;
            RestoreWindow();
            if (TakeConnectRequest()) Intents.Connect();
        }), onSecondInstance: () =>
        {
            // Runs before SingleInstance signals focus, so the
            // request file stands when the first instance reads
            // for it. Manual relaunch of a tray-hidden instance
            // is a launch too: Connect on start alone forwards.
            if (wantsConnect || Settings.ConnectOnStart)
                LeaveConnectRequest();
        });
        if (!_single.IsFirst)
        {
            Shutdown();
            return;
        }

        Controller = new AppController(Settings, State, Intents);
        // The one connected update retry: armed only by a failed
        // launch check, fired only by a later Connected. The
        // handler runs on whatever thread raised the state, so
        // it only claims the armed flag and starts the staggered
        // task; all window work returns through the dispatcher.
        Controller.StateChanged += _ => TryFireConnectedUpdateRetry();
        Tray = new Tray(Intents, () => Dispatcher.Invoke(RestoreWindow));
        Controller.StateChanged += causedByUser =>
        {
            // Coalesce: the 1s session tick must not block the
            // watcher thread on a synchronous full render, and
            // a tray-hidden or minimized window renders once
            // on restore, not every second in the dark. Tray
            // state still updates every time.
            if (causedByUser)
                Interlocked.Exchange(ref _renderCausedByUser, 1);
            if (Interlocked.Exchange(ref _renderPending, 1) == 1)
                return;
            Dispatcher.BeginInvoke(() =>
            {
                Interlocked.Exchange(ref _renderPending, 0);
                var byUser = Interlocked.Exchange(
                    ref _renderCausedByUser, 0) == 1;
                if (_window is { IsVisible: true } &&
                    _window.WindowState != WindowState.Minimized)
                    _window.Render();
                Tray?.SetState(State.State, State.Mode, byUser, Palette);
            });
        };
        Intents.QuitRequested += () => Dispatcher.Invoke(RequestQuit);
        Controller.AnnouncementAvailable += announcement =>
            Dispatcher.Invoke(() =>
                _ = ShowAnnouncementWhenFreeAsync(announcement));
        Controller.Initialize();
        _window.Render();
        Tray.SetState(State.State, State.Mode, causedByUser: true, Palette);
        _window.Show();
        // Launch order, one gate at a time: welcome, then any
        // eligible announcement from the persisted queue with
        // the bundled donation entry merged in, then
        // power and the update check. Connect on start means
        // any launch, manual included, not only the autostart
        // argument: the toggle alone must work with Start on
        // login off. The explicit argument connects even with
        // the toggle off. Neither fires while an announcement
        // or the support flow stands; the update dialogue
        // never covers either.
        void AfterLaunchGates()
        {
            if (wantsConnect || Settings.ConnectOnStart)
                Intents.Connect();
            // The launch check runs regardless of connect:
            // direct while settled disconnected, the tunnel
            // once connected, never beside a live entry.
            _ = CheckUpdateOnLaunchAsync();
        }
        if (!Settings.FirstRunNoticeShown)
        {
            // Welcome first, exactly Android: everything else
            // waits for the one first-run dialogue dismissal.
            _window.ShowFirstRunNotice(() =>
                ShowLaunchAnnouncementOr(AfterLaunchGates));
        }
        else ShowLaunchAnnouncementOr(AfterLaunchGates);
    }

    // The persisted queue, bundled donation entry merged in,
    // before power: an eligible entry,
    // gated on previous sessions' proven connections, stands
    // before connect-on-start and the update check, draining
    // one at a time newest first. No fetch here and never
    // direct; the tunnel fetch after connecting refreshes
    // the queue for the next launch. Power stays blocked in
    // the intents gate until the last announcement and any
    // support flow close. An overlay somehow standing at
    // launch refuses the announcement and the launch
    // proceeds; the entry stays undismissed for the
    // connected check, never a trapped start.
    private void ShowLaunchAnnouncementOr(Action next)
    {
        if (_window is null || Controller is null)
        {
            next();
            return;
        }
        var announcement = Controller.LaunchAnnouncement();
        if (announcement is null)
        {
            next();
            return;
        }
        if (!_window.ShowAnnouncement(
                announcement, Controller,
                flowClosed: () =>
                    ShowLaunchAnnouncementOr(next),
                replaceClosingDialogue: true))
            next();
    }

    private void OnUserPreferenceChanged(
        object sender, UserPreferenceChangedEventArgs e)
    {
        // High Contrast can flip under a fixed theme too; the
        // palette resolves it, so always reapply on preference
        // change. Cheap and rare.
        Dispatcher.BeginInvoke(ApplyTheme);
    }

    private void RestoreWindow()
    {
        if (_window is null) return;
        if (_window.WindowState == WindowState.Minimized)
            _window.WindowState = WindowState.Normal;
        _window.Show();
        _window.Render();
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

    private string _announcementShowingId = "";

    // Android road: an announcement never stacks over an open
    // overlay; it retries while one stands, then shows. The
    // event fires from background threads, so this runs on the
    // dispatcher and dedupes by id while queued or showing.
    private async Task ShowAnnouncementWhenFreeAsync(
        Announcement announcement)
    {
        if (_announcementShowingId == announcement.Id) return;
        _announcementShowingId = announcement.Id;
        try
        {
            for (var tries = 0; tries < 24; tries++)
            {
                if (_window is null || Controller is null) return;
                if (!_window.AnyOverlayOpen &&
                    State.State == ConnectionState.Connected)
                {
                    _window.ShowAnnouncement(
                        announcement, Controller);
                    return;
                }
                await Task.Delay(TimeSpan.FromSeconds(5))
                    .ConfigureAwait(true);
            }
        }
        finally
        {
            if (_announcementShowingId == announcement.Id)
                _announcementShowingId = "";
        }
    }

    // Launch check (user order 2026-12-21): opening the app with
    // no connection checks GitHub direct at once and shows the
    // dialogue if a newer version stands; connect-on-start waits
    // in the background for the road to settle, bounded, then
    // checks through the tunnel. Network-off memory never gates
    // it, and nothing here ever blocks connecting or the window:
    // every wait and check is async behind live traffic. A check
    // that fails or is refused (filtered direct road, still
    // connecting at the bound, connect pressed mid-flight) arms
    // exactly one retry for the next Connected this session.
    private async Task CheckUpdateOnLaunchAsync()
    {
        try
        {
            if (Controller is null || _window is null ||
                !UpdateCheck.LaunchCheckDue(
                    Settings.AutoUpdateCheck,
                    Settings.UpdateNetworkOff))
                return;
            // Settle wait only while a connect is actually in
            // flight; a settled disconnected app checks now.
            for (var waited = 0; waited < 120 &&
                 State.State is ConnectionState.Connecting
                     or ConnectionState.Jammed; waited++)
            {
                await Task.Delay(TimeSpan.FromSeconds(1))
                    .ConfigureAwait(true);
                if (!Settings.AutoUpdateCheck || _quitting)
                    return;
            }
            if (Controller is null || _window is null ||
                !Settings.AutoUpdateCheck)
                return;
            if (State.State is ConnectionState.Connecting
                    or ConnectionState.Jammed)
            {
                // Still connecting at the bound: refused without
                // dialing, and the connected retry is the road.
                ArmConnectedUpdateRetry(new UpdateResult(
                    UpdateVerdict.Failed, null,
                    UpdateCheck.CurrentVersion(),
                    "still connecting at launch-check bound",
                    UpdateFailure.Refused));
                return;
            }
            var result = await Controller.CheckUpdateAsync()
                .ConfigureAwait(true);
            _window.HandleAutomaticUpdate(result);
            ArmConnectedUpdateRetry(result);
        }
        catch { /* a failed launch check stays silent */ }
    }

    // One retry per session, never a loop: armed and spent are
    // claimed with interlocked exchanges because StateChanged
    // fires from engine threads while arming happens here.
    private int _updateRetryArmed;
    private int _updateRetrySpent;

    private void ArmConnectedUpdateRetry(UpdateResult launchResult)
    {
        if (!UpdateCheck.ShouldArmConnectedRetry(
                launchResult, Settings.AutoUpdateCheck,
                Volatile.Read(ref _updateRetryArmed) == 1 ||
                Volatile.Read(ref _updateRetrySpent) == 1))
            return;
        if (Interlocked.CompareExchange(
                ref _updateRetryArmed, 1, 0) != 0)
            return;
        // The Connected transition can already have passed while
        // a direct or refused launch check was finishing (connect
        // pressed mid-flight cancels it, then connects fast):
        // fire now instead of waiting for a transition that
        // already happened. A tunnel-road failure while already
        // connected waits for the next Connected, so a dead
        // GitHub road is not retried fifteen seconds later.
        if (launchResult.Failure is UpdateFailure.DirectNetwork
                or UpdateFailure.Refused)
            TryFireConnectedUpdateRetry();
    }

    private void TryFireConnectedUpdateRetry()
    {
        if (!UpdateCheck.ConnectedRetryDue(
                Volatile.Read(ref _updateRetryArmed) == 1,
                Settings.AutoUpdateCheck, State.State))
            return;
        // Exactly one claim wins, however many state changes
        // race through Connected.
        if (Interlocked.CompareExchange(
                ref _updateRetryArmed, 0, 1) != 1)
            return;
        _ = ConnectedUpdateRetryAsync();
    }

    private async Task ConnectedUpdateRetryAsync()
    {
        try
        {
            // Staggered behind the traffic that just connected:
            // the user's first seconds on the tunnel are theirs.
            await Task.Delay(TimeSpan.FromSeconds(15))
                .ConfigureAwait(false);
            if (_quitting || Controller is null || _window is null)
                return;
            if (!Settings.AutoUpdateCheck)
            {
                Interlocked.Exchange(ref _updateRetrySpent, 1);
                return;
            }
            if (State.State != ConnectionState.Connected)
            {
                // Disconnected during the stagger: the one retry
                // has not run yet, so it re-arms for the next
                // Connected instead of spending itself on a road
                // that no longer stands.
                Interlocked.Exchange(ref _updateRetryArmed, 1);
                TryFireConnectedUpdateRetry();
                return;
            }
            Interlocked.Exchange(ref _updateRetrySpent, 1);
            var result = await Controller.CheckUpdateAsync()
                .ConfigureAwait(false);
            _ = Dispatcher.BeginInvoke(() =>
            {
                _window?.HandleAutomaticUpdate(result);
            });
        }
        catch { /* a failed retry stays silent, and spent */ }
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
            && Enum.IsDefined(parsed)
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
        SystemEvents.UserPreferenceChanged -= OnUserPreferenceChanged;
        Tray?.Dispose();
        Controller?.Dispose();
        _single?.Dispose();
        base.OnExit(e);
    }
}
