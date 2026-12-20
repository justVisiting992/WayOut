// One meaning per state everywhere, same as Android: disconnected,
// connecting, connected, jammed, error. The UI renders state and
// raises intents; it never reaches into engine internals (plan
// section 7, ArtCraft command/event seam).
namespace WayOut.App;

public enum ConnectionState { Disconnected, Connecting, Connected, Jammed, Error }
public enum ConnectionMode { Tun, SystemProxy, SocksOnly }

public sealed class AppState
{
    public ConnectionState State { get; set; } = ConnectionState.Disconnected;
    public ConnectionMode Mode { get; set; } = ConnectionMode.Tun;
    public bool KillSwitchUp { get; set; }
    public string ExitCountryCode { get; set; } = "";
    public string ExitCountryName { get; set; } = "Automatic";
    public double DownloadBps { get; set; }
    public double UploadBps { get; set; }
    public long SessionDownBytes { get; set; }
    public long SessionUpBytes { get; set; }
    public List<string> Steps { get; } = new();
    public List<string> LogLines { get; } = new();
    // LAN sharing surface: bind and auth always visible (plan 3/5).
    public bool LanOn { get; set; }
    public string LanBind { get; set; } = "127.0.0.1";
    public bool LanAuthenticated { get; set; } = true;
    public int SocksPort { get; set; } = 10808;
}

public sealed class AppIntents
{
    public event Action? ConnectRequested;
    public event Action? DisconnectRequested;
    public event Action? NextExitRequested;
    public event Action<ConnectionMode>? ModeRequested;
    public event Action? QuitRequested;
    public void Connect() => ConnectRequested?.Invoke();
    public void Disconnect() => DisconnectRequested?.Invoke();
    public void NextExit() => NextExitRequested?.Invoke();
    public void SetMode(ConnectionMode mode) => ModeRequested?.Invoke(mode);
    public void Quit() => QuitRequested?.Invoke();
}
