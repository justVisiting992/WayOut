// Tray road founded on PattN's NotifyIcon machinery, adaptation
// named in plan section 3: the icon encodes connection state first
// (disconnected, connecting, connected, jammed, error), not proxy
// mode. Right-click menu mirrors the main actions. Balloon only on
// a state change the user did not cause. Close minimizes to tray
// only if the user chose it; that choice lives in settings.
using System.Drawing;
using System.Windows.Forms;

namespace WayOut.App;

public sealed class Tray : IDisposable
{
    private readonly NotifyIcon _icon = new();
    private readonly AppIntents _intents;
    private readonly Action _open;
    private ConnectionState _state = ConnectionState.Disconnected;

    public Tray(AppIntents intents, Action open)
    {
        _intents = intents;
        _open = open;
        _icon.Visible = true;
        _icon.DoubleClick += (_, _) => _open();
        RebuildMenu();
        SetState(ConnectionState.Disconnected, causedByUser: true);
    }

    // State dot icon drawn from the palette role color, no asset
    // files to drift. Lion-and-sun mark stays the window icon.
    private static Icon StateIcon(System.Windows.Media.Color color)
    {
        using var bitmap = new Bitmap(32, 32);
        using var g = Graphics.FromImage(bitmap);
        g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
        using var brush = new SolidBrush(Color.FromArgb(color.R, color.G, color.B));
        g.FillEllipse(brush, 4, 4, 24, 24);
        return Icon.FromHandle(bitmap.GetHicon());
    }

    public void SetState(ConnectionState state, bool causedByUser, Palette? palette = null)
    {
        var changed = state != _state;
        _state = state;
        var p = palette ?? Theme.Resolve(ThemeMode.System, false, Accent.Default);
        _icon.Icon = StateIcon(state switch
        {
            ConnectionState.Connected => p.Primary,
            ConnectionState.Connecting => p.Secondary,
            ConnectionState.Jammed => p.Tertiary,
            ConnectionState.Error => p.Error,
            _ => p.Outline,
        });
        _icon.Text = "WayOut: " + L10n.T(state switch
        {
            ConnectionState.Connected => "Connected",
            ConnectionState.Connecting => "Connecting",
            ConnectionState.Jammed => "Traffic blocked",
            ConnectionState.Error => "Failed",
            _ => "Not connected",
        });
        RebuildMenu();
        if (changed && !causedByUser)
            _icon.ShowBalloonTip(4000, "WayOut", _icon.Text, ToolTipIcon.Info);
    }

    private void RebuildMenu()
    {
        var menu = new ContextMenuStrip();
        if (_state is ConnectionState.Connected or ConnectionState.Connecting)
        {
            menu.Items.Add(L10n.T("Disconnect"), null, (_, _) => _intents.Disconnect());
            menu.Items.Add(L10n.T("Next exit"), null, (_, _) => _intents.NextExit());
        }
        else menu.Items.Add(L10n.T("Connect"), null, (_, _) => _intents.Connect());
        var mode = new ToolStripMenuItem(L10n.T("Connection mode"));
        mode.DropDownItems.Add("VPN", null, (_, _) => _intents.SetMode(ConnectionMode.Tun));
        mode.DropDownItems.Add(L10n.T("Proxy only"), null,
            (_, _) => _intents.SetMode(ConnectionMode.SystemProxy));
        mode.DropDownItems.Add("SOCKS", null, (_, _) => _intents.SetMode(ConnectionMode.SocksOnly));
        menu.Items.Add(mode);
        menu.Items.Add(L10n.T("Open"), null, (_, _) => _open());
        menu.Items.Add(L10n.T("Quit"), null, (_, _) => _intents.Quit());
        _icon.ContextMenuStrip = menu;
    }

    public void Dispose() { _icon.Visible = false; _icon.Dispose(); }
}
