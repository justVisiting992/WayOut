// Tray road founded on PattN's NotifyIcon machinery, adaptation
// named in plan section 3: the icon encodes connection state first
// (disconnected, connecting, connected, jammed, error), not proxy
// mode. Right-click menu mirrors the main actions. Balloon only on
// a state change the user did not cause; causedByUser comes from
// AppController.StateChanged, never guessed at render time. Close
// minimizes to tray only if the user chose it; that choice lives
// in settings, and Quit always bypasses it (App.RequestQuit).
//
// Disposal discipline: every rebuild disposes the previous menu
// and destroys the previous icon handle. SetState is called on
// every controller notification, including traffic samples, so an
// unchanged state, language and palette rebuild nothing.
using System.Drawing;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace WayOut.App;

public sealed class Tray : IDisposable
{
    private readonly NotifyIcon _icon = new();
    private readonly AppIntents _intents;
    private readonly Action _open;
    private ConnectionState _state = ConnectionState.Disconnected;
    private ConnectionMode _mode = ConnectionMode.Tun;
    private string _language = "";
    private Palette? _palette;
    private Icon? _currentIcon;
    private bool _disposed;

    public Tray(AppIntents intents, Action open)
    {
        _intents = intents;
        _open = open;
        _icon.Visible = true;
        _icon.DoubleClick += (_, _) => _open();
        RebuildMenu();
        SetState(ConnectionState.Disconnected, ConnectionMode.Tun,
            causedByUser: true);
    }

    // State dot icon drawn from the palette role color, no asset
    // files to drift. The window and exe carry the WayOut mark.
    private static Icon StateIcon(System.Windows.Media.Color color)
    {
        using var bitmap = new Bitmap(32, 32);
        using var g = Graphics.FromImage(bitmap);
        g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
        using var brush = new SolidBrush(Color.FromArgb(color.R, color.G, color.B));
        g.FillEllipse(brush, 4, 4, 24, 24);
        // FromHandle does not own the handle; clone into an owned
        // icon, then destroy the raw handle at once.
        var handle = bitmap.GetHicon();
        try
        {
            using var borrowed = Icon.FromHandle(handle);
            return (Icon)borrowed.Clone();
        }
        finally { DestroyIcon(handle); }
    }

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool DestroyIcon(IntPtr handle);

    public void SetState(ConnectionState state, ConnectionMode mode,
        bool causedByUser, Palette? palette = null)
    {
        if (_disposed) return;
        var changed = state != _state;
        var rebuild = changed || mode != _mode ||
                      _language != L10n.Language ||
                      !Equals(palette, _palette);
        _state = state;
        _mode = mode;
        _language = L10n.Language;
        _palette = palette;
        if (rebuild)
        {
            var p = palette ?? Theme.Resolve(AppThemeMode.System, false, Accent.Default);
            var next = StateIcon(state switch
            {
                ConnectionState.Connected => p.Primary,
                ConnectionState.Connecting => p.Secondary,
                ConnectionState.Jammed => p.Tertiary,
                ConnectionState.Error => p.Error,
                _ => p.Outline,
            });
            var previous = _currentIcon;
            _currentIcon = next;
            _icon.Icon = next;
            previous?.Dispose();
            _icon.Text = "WayOut: " + L10n.T(state switch
            {
                ConnectionState.Connected => "Connected",
                ConnectionState.Connecting => "Connecting",
                ConnectionState.Jammed => "Traffic blocked",
                ConnectionState.Error => "Failed",
                _ => "Not connected",
            });
            RebuildMenu();
        }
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
        void AddMode(string label, ConnectionMode value)
        {
            var item = new ToolStripMenuItem(label, null,
                (_, _) => _intents.SetMode(value))
            {
                Checked = _mode == value,
            };
            mode.DropDownItems.Add(item);
        }
        AddMode("VPN", ConnectionMode.Tun);
        AddMode(L10n.T("Proxy only"), ConnectionMode.SystemProxy);
        AddMode(L10n.T("SOCKS only"), ConnectionMode.SocksOnly);
        menu.Items.Add(mode);
        menu.Items.Add(L10n.T("Open"), null, (_, _) => _open());
        menu.Items.Add(L10n.T("Quit"), null, (_, _) => _intents.Quit());
        var previous = _icon.ContextMenuStrip;
        _icon.ContextMenuStrip = menu;
        previous?.Dispose();
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _icon.Visible = false;
        _icon.ContextMenuStrip?.Dispose();
        _icon.ContextMenuStrip = null;
        _icon.Dispose();
        _currentIcon?.Dispose();
        _currentIcon = null;
    }
}
