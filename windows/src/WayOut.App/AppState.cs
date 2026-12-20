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

public sealed class AppState
{
    public ConnectionState State { get; set; } = ConnectionState.Disconnected;
    public ConnectionMode Mode { get; set; } = ConnectionMode.Tun;
    public bool KillSwitchUp { get; set; }
    // Selected pool country, persisted. Empty means Automatic.
    public string SelectedCountryCode { get; set; } = "";
    // Proven or remark exit country of the serving config.
    public string ExitCountryCode { get; set; } = "";
    public string ExitCountryName { get; set; } = "Automatic";
    public double DownloadBps { get; set; }
    public double UploadBps { get; set; }
    public long SessionDownBytes { get; set; }
    public long SessionUpBytes { get; set; }
    // Steps hold English keys; the window translates at render so a
    // language switch re-reads the whole session in the new tongue.
    public List<string> Steps { get; } = new();
    public List<string> LogLines { get; } = new();
    // Country picker counts from the loaded list, code to count.
    public Dictionary<string, int> CountryCounts { get; } = new();
    // A stale system-proxy recovery record needs the user's ruling.
    public bool ProxyRecoveryPending { get; set; }
    // LAN sharing surface: bind and auth always visible (plan 3/5).
    public bool LanOn { get; set; }
    public string LanBind { get; set; } = "127.0.0.1";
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
    public event Action? QuitRequested;
    public void Connect() => ConnectRequested?.Invoke();
    public void Disconnect() => DisconnectRequested?.Invoke();
    public void NextExit() => NextExitRequested?.Invoke();
    public void SetMode(ConnectionMode mode) => ModeRequested?.Invoke(mode);
    public void SetCountry(string code) => CountryRequested?.Invoke(code);
    public void Quit() => QuitRequested?.Invoke();
}
