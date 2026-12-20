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
    private Bitmap? _bird;
    private bool _birdTried;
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

    // The designed WayOut bird (same Assets/WayOut.png the window
    // icon uses, decoded from assets/icon by scripts/decode-icon.py)
    // with a small state dot overlaid at the bottom-right corner:
    // the bird says which app, the dot color still encodes the
    // connection state from the palette role, unchanged. Loaded
    // once; if the resource ever fails to load the tray falls back
    // to the plain state dot instead of crashing.
    private Bitmap? Bird()
    {
        if (_birdTried) return _bird;
        _birdTried = true;
        try
        {
            var info = System.Windows.Application.GetResourceStream(
                new Uri("pack://application:,,,/Assets/WayOut.png"));
            if (info is null) return null;
            using var stream = info.Stream;
            using var loaded = new Bitmap(stream);
            // Copy out: a Bitmap built on a stream keeps reading
            // from it, and the stream closes here.
            _bird = new Bitmap(loaded);
        }
        catch { _bird = null; }
        return _bird;
    }

    private Icon StateIcon(System.Windows.Media.Color color)
    {
        // 48px canvas so the shell has pixels to scale from at
        // 150 and 200 percent tray sizes, not a blurry upscale.
        using var bitmap = new Bitmap(48, 48);
        using var g = Graphics.FromImage(bitmap);
        g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
        g.InterpolationMode =
            System.Drawing.Drawing2D.InterpolationMode.HighQualityBicubic;
        using var brush = new SolidBrush(Color.FromArgb(color.R, color.G, color.B));
        var bird = Bird();
        if (bird is not null)
        {
            g.DrawImage(bird, 0, 0, 48, 48);
            // State dot with a white ring so it reads on the navy
            // plate and on any taskbar color behind the corner.
            g.FillEllipse(Brushes.White, 30f, 30f, 17f, 17f);
            g.FillEllipse(brush, 32f, 32f, 13f, 13f);
        }
        else g.FillEllipse(brush, 6, 6, 36, 36);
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
        // Jammed still holds a serving exit, so Disconnect and
        // Next exit both mean something there, same as Connected.
        // While Connecting there is no exit to advance from yet:
        // Disconnect only, never a dead Next exit.
        if (_state is ConnectionState.Connected or ConnectionState.Jammed)
        {
            menu.Items.Add(L10n.T("Disconnect"), null, (_, _) => _intents.Disconnect());
            menu.Items.Add(L10n.T("Next exit"), null, (_, _) => _intents.NextExit());
        }
        else if (_state is ConnectionState.Connecting)
            menu.Items.Add(L10n.T("Disconnect"), null, (_, _) => _intents.Disconnect());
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
        _bird?.Dispose();
        _bird = null;
    }
}
