// SPDX-License-Identifier: AGPL-3.0-only
// One meaning per state everywhere, same as Android: disconnected,
// connecting, connected, jammed, error. The UI renders state and
// raises intents; it never reaches into engine internals (plan
// section 7, ArtCraft command/event seam). AppController owns the
// engine and writes this state; every write is followed by its
// StateChanged event with causedByUser, so the tray balloon rule
// (only on changes the user did not cause) has one honest source.
namespace WayOut.App;

public enum ConnectionState { Disconnected, Connecting, Connected, Jammed, Error }
public enum ConnectionMode { Tun, SystemProxy, SocksOnly }

// Android narration identity, copied from Engine StepKind and
// StepTone: stage chooses the icon and accent, tone chooses the
// readable tint and semibold weight. Text alone never has to
// carry either fact, and translation cannot change the stage.
public enum StepKind
{
    Entry, List, Test, Pool, Proof, Chain, Clean, Net, State, Warn,
}

public enum StepTone { Neutral, Good, Warn, Bad }

public sealed record SessionStep(
    long Id, DateTimeOffset At, StepKind Kind, StepTone Tone, string Text)
{
    // Android history cap and consecutive-duplicate rule, pure so
    // tests pin them without a controller or a window.
    public static bool Append(List<SessionStep> steps, SessionStep step)
    {
        if (steps.Count > 0 && steps[^1].Text == step.Text)
            return false;
        steps.Add(step);
        if (steps.Count > 120) steps.RemoveAt(0);
        return true;
    }

    // Existing Windows narration keys classified by the layer
    // they name, following Android's phase and explicit-step
    // mapping. Unknown narration stays a neutral state note;
    // no stage or success is invented for it.
    public static (StepKind Kind, StepTone Tone) Classify(string text) =>
        // Dynamic subscription verdicts carry name and count,
        // Android shape; the prefix is the layer and tone.
        text.StartsWith("Subscription updated:", StringComparison.Ordinal)
            ? (StepKind.List, StepTone.Good)
        : text.StartsWith("Update failed, cache kept",
                StringComparison.Ordinal)
            ? (StepKind.List, StepTone.Bad)
        : text switch
        {
            "Connecting entry" or "Entry reconnected" =>
                (StepKind.Entry, text == "Entry reconnected"
                    ? StepTone.Good : StepTone.Neutral),
            "Entry down" or "Entry down, reconnecting" or
            "Entry road not carrying data, trying another gateway" or
            "Entry road not carrying data, trying another name" or
            "Entry road not carrying data" =>
                (StepKind.Entry, StepTone.Bad),
            "Fetching list" or "List proved nothing, fetching a fresh list" =>
                (StepKind.List, StepTone.Neutral),
            "No list" or "Subscription has no configs" =>
                (StepKind.List, StepTone.Bad),
            "Updating subscription..." =>
                (StepKind.List, StepTone.Neutral),
            "Checking configs" or "Finding next exit" or
            "Finding saved exit" or "Exit unproven, watcher checking" =>
                (StepKind.Test, StepTone.Neutral),
            "No answering config" => (StepKind.Test, StepTone.Bad),
            "No answering config, staying" or
            "Saved exit not answering, staying" =>
                (StepKind.Test, StepTone.Warn),
            "Saved exits" or "Subscriptions" or "Exit country" or
            "Exit saved" or "Exit removed from saved" or
            "Exit pinned" or "Exit unpinned" or "Removed config" or
            "Removed subscription" or "Saved exit removed" or
            "Saved exit restored" or "Config picked for next connection" or
            "Saved exit picked for next connection" =>
                (StepKind.Pool, StepTone.Neutral),
            "Already on this config" or "Already on this saved exit" or
            "Exit already in this pool, staying" or
            "Pinned exit outside pool, using it" =>
                (StepKind.Pool, StepTone.Warn),
            "Exit switched" or "Exit stalled, switched" =>
                (StepKind.Proof, StepTone.Good),
            "Exit stalled, switching" =>
                (StepKind.Proof, StepTone.Warn),
            "Exit stalled, pinned" or "Traffic blocked" =>
                (StepKind.Proof, StepTone.Bad),
            "Raising tunnel" or "Kill switch" or "Share proxy" or
            "Sharing is off" or "Connection mode" =>
                (StepKind.Chain, StepTone.Neutral),
            "Tunnel failed" or "Core failed" or
            "System proxy failed, SOCKS only" =>
                (StepKind.Chain, StepTone.Bad),
            "TUN stays off; SOCKS and system proxy keep working" or
            "Connected without VPN, proxy only" =>
                (StepKind.Chain, StepTone.Warn),
            "Checking network outside tunnel" =>
                (StepKind.Net, StepTone.Neutral),
            "Network back" => (StepKind.Net, StepTone.Good),
            "Network changed, reconnecting" or
            "Network slow outside tunnel too" =>
                (StepKind.Net, StepTone.Warn),
            "Connected" => (StepKind.State, StepTone.Good),
            "Disconnected" => (StepKind.State, StepTone.Neutral),
            "Connect failed" or "Switch failed, staying" =>
                (StepKind.Warn, StepTone.Bad),
            "Settings could not be saved" or
            "A previous system proxy needs your ruling in Settings" or
            "An interrupted update needs your ruling" or
            "Previous system proxy could not be restored" or
            "Routing data unavailable, routing off" or
            "Routing data update failed" or
            "Split tunneling off while kill switch is on" or
            "Select apps for split tunneling first" or
            "Local port was busy, using another" or
            "Config not found" or "Subscription not found" or
            "Auto update could not be saved" or
            "That subscription has no link to update" or
            "Paste a config or subscription link first" or
            "Connect first, then check again." =>
                (StepKind.Warn, StepTone.Warn),
            "Previous system proxy restored" or
            "Routing data updated" or
            "Update installed; previous version kept until connected" or
            "Interrupted update rolled back" =>
                (StepKind.State, StepTone.Good),
            _ => (StepKind.State, StepTone.Neutral),
        };
}

public sealed record SavedExitView(
    string Name, string CountryCode, string ExitIp, string Raw)
{
    public override string ToString() => $"SavedExitView({Name})";
}

// One subscription row as the sheet renders it: identity, name,
// masked detail and count, plus the URL road facts the row
// actions read. IsUrlSubscription alone carries the refresh
// button and the auto-update switch; a pasted list or a single
// config shows neither. IsRefreshing is the busy road: the
// refresh button disables under it, one fetch per subscription.
public sealed record SubscriptionConfigView(
    string Name, string Detail, string Raw)
{
    public override string ToString() => $"SubscriptionConfigView({Name})";
}

public sealed record SubscriptionView(
    string Id, string Name, string Detail, int ConfigCount, bool IsSingle,
    bool IsUrlSubscription = false, bool AutoUpdate = false,
    bool IsRefreshing = false,
    IReadOnlyList<SubscriptionConfigView>? Configs = null);

public sealed class AppState
{
    public ConnectionState State { get; set; } = ConnectionState.Disconnected;
    public ConnectionMode Mode { get; set; } = ConnectionMode.Tun;
    // Saved mode is VPN but TUN failed and proxy fallback stands:
    // status must say so, never plain Connected (2026-12-23).
    public bool TunDegraded { get; set; }
    public bool KillSwitchUp { get; set; }
    public bool KillSwitchEnabled { get; set; }
    public bool RoutingEnabled { get; set; } = true;
    public bool RoutingActive { get; set; }
    public bool SplitEnabled { get; set; }
    public string PoolSelection { get; set; } = "";
    public string PoolLabel { get; set; } = "Automatic · checked first";
    public bool ServingStarred { get; set; }
    public bool ServingPinned { get; set; }
    // Android activeName: the serving config's own remark, cleaned
    // and capped for display. It is not the pool label and it is
    // never inferred from the proven exit country.
    public string ServingConfigName { get; set; } = "";
    public int SavedCount { get; set; }
    public string? ExactPickRaw { get; set; }
    public int SubscriptionCount { get; set; }
    public int SubscriptionConfigCount { get; set; }
    public bool FirstRunNoticeShown { get; set; }
    // Selected pool country, persisted. Empty means Automatic.
    public string SelectedCountryCode { get; set; } = "";
    // Proven or remark exit country of the serving config.
    public string ExitCountryCode { get; set; } = "";
    public string ExitCountryName { get; set; } = "Automatic";
    // Proven exit facts for the Android status card lines:
    // exit IP and heartbeat latency, cleanness percent/level
    // (-1 and empty until scored, never invented).
    public string ExitIp { get; set; } = "";
    public long PingMs { get; set; }
    public int CleanPercent { get; set; } = -1;
    public string CleanLevel { get; set; } = "";
    public CleannessResult? Cleanness { get; set; }
    public double DownloadBps { get; set; }
    public double UploadBps { get; set; }
    public long SessionDownBytes { get; set; }
    public long SessionUpBytes { get; set; }
    // Steps hold English keys with Android stage, tone and local
    // time; the window translates text at render so a language
    // switch re-reads the whole session in the new tongue without
    // changing what stage each step was.
    // Snapshot collections: writers replace the whole list or
    // dictionary, readers enumerate a stable snapshot. Background
    // roads mutate state while the dispatcher renders; in-place
    // mutation raced that render (collection-modified, torn rows).
    public List<SessionStep> Steps { get; set; } = new();
    public List<string> LogLines { get; set; } = new();
    // Country picker counts from the loaded list, code to count.
    public Dictionary<string, int> CountryCounts { get; set; } = new();
    public List<SavedExitView> SavedExits { get; set; } = new();
    public List<SubscriptionView> Subscriptions { get; set; } = new();
    // Bumps when a subscription row fact the store version does
    // not carry changes: a refresh starting or ending, a toggle
    // outcome. The sheet signature reads it, so a busy button or
    // a switch falling back after a failed save rerenders at
    // once instead of waiting for a store mutation.
    public int SubscriptionRowsVersion { get; set; }
    // A stale system-proxy recovery record needs the user's ruling.
    public bool ProxyRecoveryPending { get; set; }
    // LAN sharing surface: bind and auth always visible (plan 3/5).
    public bool LanOn { get; set; }
    public string LanBind { get; set; } = "127.0.0.1";
    // The bind is this computer's hotspot gateway, Android
    // hotspot-first pick: the share guide says join the
    // hotspot instead of the same Wi-Fi.
    public bool LanHotspot { get; set; }
    // Sharing is chosen but the guest inbound could not bind
    // (address busy or gone, blank auth): the session stands,
    // the QR hides, the panel names it instead of showing a
    // ready address guests cannot reach.
    public bool LanGuestFailed { get; set; }
    public bool LanAuthenticated { get; set; } = true;
    public string LanUser { get; set; } = "";
    public string LanPassword { get; set; } = "";
    // Live local inbound port. The settings port is the wish; this
    // is the port actually listening, and every surface (system
    // proxy, terminal copy, speed test, LAN panel) reads this one.
    public int SocksPort { get; set; } = 10808;

    public bool IsConnected =>
        State is ConnectionState.Connected or ConnectionState.Jammed;
    public bool IsBusy => State == ConnectionState.Connecting;
}

public sealed class AppIntents
{
    public event Action? ConnectRequested;
    public event Action? DisconnectRequested;
    public event Action? NextExitRequested;
    public event Action<ConnectionMode>? ModeRequested;
    public event Action<string>? CountryRequested;
    public event Action<string>? PoolRequested;
    public event Action? StarRequested;
    public event Action? PinRequested;
    public event Action<string>? SavedExactRequested;
    public event Action<string>? RemoveSavedRequested;
    public event Action<SavedExitView>? RestoreSavedRequested;
    public event Action<string>? SubscriptionRequested;
    public event Action<string>? SingleConfigRequested;
    public event Action<string, string>? SubscriptionConfigRequested;
    public event Action<string>? AddSubscriptionRequested;
    public event Action<string>? RemoveSubscriptionRequested;
    public event Action<string>? RefreshSubscriptionRequested;
    public event Action<string, bool>? SubscriptionAutoUpdateRequested;
    public event Action? QuitRequested;
    // Power block: while an announcement dialogue or the
    // support flow it opened stands, every connect road
    // (hero, tray, second launch, connect-on-start) is held
    // at this one gate, so no road slips past the modal the
    // eye sees. Disconnect is never blocked: leaving is
    // always allowed. The window owns the flag; volatile
    // because the tray asks from its own thread.
    private volatile bool _powerBlocked;
    public bool PowerBlocked
    {
        get => _powerBlocked;
        set => _powerBlocked = value;
    }
    public void Connect()
    {
        if (_powerBlocked) return;
        ConnectRequested?.Invoke();
    }
    public void Disconnect() => DisconnectRequested?.Invoke();
    public void NextExit() => NextExitRequested?.Invoke();
    public void SetMode(ConnectionMode mode) => ModeRequested?.Invoke(mode);
    public void SetCountry(string code) => CountryRequested?.Invoke(code);
    public void SetPool(string pool) => PoolRequested?.Invoke(pool);
    public void ToggleStar() => StarRequested?.Invoke();
    public void TogglePin() => PinRequested?.Invoke();
    public void PickSavedExact(string raw) => SavedExactRequested?.Invoke(raw);
    public void RemoveSaved(string raw) => RemoveSavedRequested?.Invoke(raw);
    public void RestoreSaved(SavedExitView entry) => RestoreSavedRequested?.Invoke(entry);
    public void SelectSubscription(string id) => SubscriptionRequested?.Invoke(id);
    public void PickSingleConfig(string id) => SingleConfigRequested?.Invoke(id);
    public void PickSubscriptionConfig(string id, string raw) =>
        SubscriptionConfigRequested?.Invoke(id, raw);
    public void AddSubscription(string input) => AddSubscriptionRequested?.Invoke(input);
    public void RemoveSubscription(string id) => RemoveSubscriptionRequested?.Invoke(id);
    public void RefreshSubscription(string id) => RefreshSubscriptionRequested?.Invoke(id);
    public void SetSubscriptionAutoUpdate(string id, bool autoUpdate) =>
        SubscriptionAutoUpdateRequested?.Invoke(id, autoUpdate);
    public void Quit() => QuitRequested?.Invoke();
}
