// SPDX-License-Identifier: GPL-3.0-only
// Tray road founded on PattN's NotifyIcon machinery, adaptation
// named in plan section 3: the icon encodes connection state first
// (disconnected, connecting, connected, jammed, error), not proxy
// mode. Right-click menu mirrors the main actions. Balloon only on
// a state change the user did not cause; causedByUser comes from
// AppController.StateChanged, never guessed at render time. Close
// minimizes to tray only if the user chose it; that choice lives
// in settings, and Quit always bypasses it (App.RequestQuit).
//
// Menu text wears the app fonts, the Android bodyFont rule:
// Persian Vazirmatn and English Rajdhani SemiBold from the same
// embedded TTF resources the window uses, Chinese and Russian the
// platform menu font because Rajdhani carries no CJK or Cyrillic
// glyphs and GDI does no reliable fallback inside a private font.
// Font size is in points, so under the PerMonitorV2 manifest the
// menu measures at the DPI of the monitor it opens on; the
// Opening handler reassigns a fresh font instance when the cursor
// monitor's DPI bucket changed, which forces a remeasure instead
// of reusing pixel metrics cached on another monitor. Every item
// carries a mnemonic unique inside its own menu in all four
// languages and an AccessibleName without the mnemonic mark, so
// keyboard and screen reader roads name the same action the eye
// sees. The mode check margin is shown: hiding the image margin
// alone hid the checked mode entirely.
//
// Disposal discipline: the menu rebuilds only when its own inputs
// change (menu state category, mode, language, palette), never on
// a traffic sample or a Connected to Jammed step whose menu is
// identical. State icons are cached per state color as one
// multi-size ICO (16 to 48 px, so the shell picks exact pixels at
// 100 to 200 percent instead of scaling one bitmap), the previous
// menu and its items and submenu are disposed explicitly, and the
// cached fonts, private font collection and its pinned memory are
// released in that order on Dispose.
using System.Drawing;
using System.Drawing.Text;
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
    private readonly Dictionary<int, Icon> _iconCache = new();
    private Bitmap? _bird;
    private bool _birdTried;
    private PrivateFontCollection? _fonts;
    private readonly List<IntPtr> _fontMemory = new();
    private bool _fontsTried;
    private readonly Dictionary<string, Font> _menuFonts = new();
    private ToolStripMenuItem? _modeItem;
    private int _menuDpi;
    private (int Category, ConnectionMode Mode, string Language,
        Palette? Palette)? _menuKey;
    private string _stateText = "";
    private bool _disposed;

    public Tray(AppIntents intents, Action open)
    {
        _intents = intents;
        _open = open;
        _icon.Visible = true;
        _icon.MouseClick += (_, e) =>
        {
            if (e.Button == MouseButtons.Left) _open();
        };
        _icon.DoubleClick += (_, _) => _open();
        // The balloon is the one tray surface a keyboard or
        // screen reader user can land on; clicking it opens the
        // window, same as the icon itself.
        _icon.BalloonTipClicked += (_, _) => _open();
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
        var key = (color.R << 16) | (color.G << 8) | color.B;
        if (_iconCache.TryGetValue(key, out var cached))
            return cached;
        // Accent and Windows-accent palettes can mint new state
        // colors over a long session; the cache stays bounded by
        // evicting every icon except the one on the tray now.
        if (_iconCache.Count >= 12)
        {
            foreach (var pair in _iconCache.ToList())
            {
                if (ReferenceEquals(pair.Value, _currentIcon))
                    continue;
                _iconCache.Remove(pair.Key);
                pair.Value.Dispose();
            }
        }
        var icon = BuildIcon(color);
        _iconCache[key] = icon;
        return icon;
    }

    // One ICO carrying every tray size the shell asks for between
    // 100 and 200 percent, each frame rendered at its own size
    // (PNG-compressed inside the ICO, the Vista-and-later road)
    // instead of one 48px bitmap scaled down and blurred.
    private Icon BuildIcon(System.Windows.Media.Color color)
    {
        var sizes = new[] { 16, 20, 24, 32, 48 };
        var frames = new List<byte[]>();
        using var brush = new SolidBrush(
            Color.FromArgb(255, color.R, color.G, color.B));
        var bird = Bird();
        foreach (var size in sizes)
        {
            using var bitmap = new Bitmap(size, size);
            using (var g = Graphics.FromImage(bitmap))
            {
                g.SmoothingMode =
                    System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                g.InterpolationMode = System.Drawing.Drawing2D
                    .InterpolationMode.HighQualityBicubic;
                if (bird is not null)
                {
                    g.DrawImage(bird, 0, 0, size, size);
                    // State dot with a white ring so it reads on
                    // the navy plate and on any taskbar color
                    // behind the corner, proportions of the
                    // original 48px drawing at every size.
                    var ring = size * 17f / 48f;
                    var dot = size * 13f / 48f;
                    var at = size * 30f / 48f;
                    g.FillEllipse(Brushes.White, at, at, ring, ring);
                    g.FillEllipse(brush,
                        at + (ring - dot) / 2f,
                        at + (ring - dot) / 2f, dot, dot);
                }
                else
                {
                    var inset = size / 8f;
                    g.FillEllipse(brush, inset, inset,
                        size - 2 * inset, size - 2 * inset);
                }
            }
            using var png = new System.IO.MemoryStream();
            bitmap.Save(png, System.Drawing.Imaging.ImageFormat.Png);
            frames.Add(png.ToArray());
        }
        using var ico = new System.IO.MemoryStream();
        using (var writer = new System.IO.BinaryWriter(ico,
                   System.Text.Encoding.Default, leaveOpen: true))
        {
            writer.Write((short)0); // reserved
            writer.Write((short)1); // icon, not cursor
            writer.Write((short)sizes.Length);
            var offset = 6 + 16 * sizes.Length;
            for (var i = 0; i < sizes.Length; i++)
            {
                writer.Write((byte)sizes[i]);
                writer.Write((byte)sizes[i]);
                writer.Write((byte)0); // palette colors
                writer.Write((byte)0); // reserved
                writer.Write((short)1); // color planes
                writer.Write((short)32); // bits per pixel
                writer.Write(frames[i].Length);
                writer.Write(offset);
                offset += frames[i].Length;
            }
            foreach (var frame in frames) writer.Write(frame);
        }
        ico.Position = 0;
        return new Icon(ico);
    }

    // Embedded menu font for the app language, cached per
    // language and DPI bucket. The point size rides the system
    // menu font size, so a user who raised Windows text size
    // keeps it; Vazirmatn and Rajdhani read small at that size
    // (low x-height, condensed), so they take the app body size
    // instead, 14 DIP expressed against the 9pt menu default.
    private Font MenuFont(int dpi)
    {
        var cacheKey = L10n.Language + "|" + dpi;
        if (_menuFonts.TryGetValue(cacheKey, out var cached))
            return cached;
        using var system = SystemFonts.MenuFont;
        var baseSize = system?.Size ?? 9f;
        Font font;
        var embedded = L10n.Language switch
        {
            L10n.Persian => EmbeddedFamily("Vazirmatn"),
            L10n.English => EmbeddedFamily("Rajdhani"),
            _ => null,
        };
        if (embedded is not null)
            font = new Font(embedded, baseSize * 14f / 12f,
                FontStyle.Regular, GraphicsUnit.Point);
        else
            // Chinese, Russian, or an embedded face that failed
            // to load: the platform menu font, whose CJK and
            // Cyrillic faces read natively.
            font = new Font(system?.FontFamily.Name ?? "Segoe UI",
                baseSize, FontStyle.Regular, GraphicsUnit.Point);
        _menuFonts[cacheKey] = font;
        return font;
    }

    // One private collection holding both embedded faces. The
    // memory behind AddMemoryFont must stay allocated for the
    // collection's whole life, so the pointers are kept and freed
    // only after the collection is disposed in Dispose.
    private FontFamily? EmbeddedFamily(string namePart)
    {
        if (!_fontsTried)
        {
            _fontsTried = true;
            _fonts = new PrivateFontCollection();
            foreach (var path in new[]
                     {
                         "Assets/Vazirmatn-Regular.ttf",
                         "Assets/Rajdhani-SemiBold.ttf",
                     })
            {
                try
                {
                    var info = System.Windows.Application
                        .GetResourceStream(
                            new Uri("pack://application:,,,/" + path));
                    if (info is null) continue;
                    using var stream = info.Stream;
                    using var copy = new System.IO.MemoryStream();
                    stream.CopyTo(copy);
                    var bytes = copy.ToArray();
                    var memory = Marshal.AllocCoTaskMem(bytes.Length);
                    Marshal.Copy(bytes, 0, memory, bytes.Length);
                    _fontMemory.Add(memory);
                    _fonts.AddMemoryFont(memory, bytes.Length);
                }
                catch { /* platform font fallback in MenuFont */ }
            }
        }
        return _fonts?.Families.FirstOrDefault(family =>
            family.Name.Contains(namePart,
                StringComparison.OrdinalIgnoreCase));
    }

    // Effective DPI of the monitor under the cursor, where the
    // tray menu is about to open; system DPI when the monitor
    // road is unavailable, 96 when even that fails.
    private static int CurrentDpi()
    {
        try
        {
            var point = new NativePoint
            {
                X = Cursor.Position.X, Y = Cursor.Position.Y,
            };
            var monitor = MonitorFromPoint(point, 2);
            if (monitor != IntPtr.Zero &&
                GetDpiForMonitor(monitor, 0, out var dpiX, out _) == 0 &&
                dpiX > 0)
                return (int)dpiX;
        }
        catch { /* fall through to the system road */ }
        try
        {
            var system = GetDpiForSystem();
            if (system > 0) return (int)system;
        }
        catch { /* 96 below */ }
        return 96;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NativePoint { public int X; public int Y; }

    [DllImport("user32.dll")]
    private static extern IntPtr MonitorFromPoint(
        NativePoint point, uint flags);

    [DllImport("shcore.dll")]
    private static extern int GetDpiForMonitor(
        IntPtr monitor, int dpiType, out uint dpiX, out uint dpiY);

    [DllImport("user32.dll")]
    private static extern uint GetDpiForSystem();

    public void SetState(ConnectionState state, ConnectionMode mode,
        bool causedByUser, Palette? palette = null)
    {
        if (_disposed) return;
        var changed = state != _state;
        var languageChanged = _language != L10n.Language;
        // A null palette keeps the last known one; resolving the
        // system palette instead would repaint the tray in colors
        // the window is not wearing.
        var effective = palette ?? _palette ??
            Theme.Resolve(AppThemeMode.System, false, Accent.Default);
        var paletteChanged = !Equals(effective, _palette);
        _state = state;
        _mode = mode;
        _language = L10n.Language;
        _palette = effective;
        if (changed || paletteChanged || _currentIcon is null)
        {
            var next = StateIcon(state switch
            {
                ConnectionState.Connected => effective.Primary,
                ConnectionState.Connecting => effective.Secondary,
                ConnectionState.Jammed => effective.Error,
                ConnectionState.Error => effective.Error,
                _ => effective.Outline,
            });
            if (!ReferenceEquals(next, _currentIcon))
            {
                _currentIcon = next;
                _icon.Icon = next;
            }
        }
        if (changed || languageChanged || _stateText.Length == 0)
        {
            _stateText = L10n.T(state switch
            {
                ConnectionState.Connected => "Connected",
                ConnectionState.Connecting => "Connecting",
                ConnectionState.Jammed => "Traffic blocked",
                ConnectionState.Error => "Failed",
                _ => "Not connected",
            });
            // The Persian state rides an RTL isolate so the
            // Latin product name and colon keep their order in
            // the shell tooltip instead of flipping sides.
            _icon.Text = L10n.IsRtl
                ? "WayOut: \u2067" + _stateText + "\u2069"
                : "WayOut: " + _stateText;
        }
        // The menu's own inputs only: Connected and Jammed share
        // one menu, Error and Disconnected share another, so a
        // step between them repaints icon and tooltip alone.
        var category = state switch
        {
            ConnectionState.Connected or ConnectionState.Jammed => 2,
            ConnectionState.Connecting => 1,
            _ => 0,
        };
        var menuKey = (category, mode, _language, _palette);
        if (!Equals(menuKey, _menuKey))
        {
            _menuKey = menuKey;
            RebuildMenu();
        }
        if (changed && !causedByUser)
            _icon.ShowBalloonTip(4000, "WayOut", _stateText,
                ToolTipIcon.Info);
    }

    // Mnemonic letter per item per language, chosen inside the
    // translated label and unique within its own menu (the mode
    // submenu is its own scope). Latin VPN and SOCKS keep their
    // Latin letters in every language, as the labels do.
    private static string Mnemonic(string key, string plain)
    {
        var marker = (L10n.Language, key) switch
        {
            (L10n.Persian, "Connect") => "ا",
            (L10n.Persian, "Disconnect") => "ق",
            (L10n.Persian, "Next exit") => "خ",
            (L10n.Persian, "Connection mode") => "ح",
            (L10n.Persian, "Proxy only") => "ف",
            (L10n.Persian, "Open") => "ب",
            (L10n.Persian, "Quit") => "ر",
            (L10n.Chinese, "Connect") => "连",
            (L10n.Chinese, "Disconnect") => "断",
            (L10n.Chinese, "Next exit") => "下",
            (L10n.Chinese, "Connection mode") => "模",
            (L10n.Chinese, "Proxy only") => "仅",
            (L10n.Chinese, "Open") => "打",
            (L10n.Chinese, "Quit") => "退",
            (L10n.Russian, "Connect") => "П",
            (L10n.Russian, "Disconnect") => "О",
            (L10n.Russian, "Next exit") => "С",
            (L10n.Russian, "Connection mode") => "Р",
            (L10n.Russian, "Proxy only") => "Т",
            (L10n.Russian, "Open") => "к",
            (L10n.Russian, "Quit") => "В",
            (_, "Connect") => "C",
            (_, "Disconnect") => "D",
            (_, "Next exit") => "N",
            (_, "Connection mode") => "m",
            (_, "VPN") => "V",
            (_, "Proxy only") => "P",
            (_, "SOCKS only") => "S",
            (_, "Open") => "O",
            (_, "Quit") => "Q",
            _ => "",
        };
        var at = marker.Length > 0
            ? plain.IndexOf(marker, StringComparison.Ordinal) : -1;
        return at < 0 ? plain : plain.Insert(at, "&");
    }

    private void RebuildMenu()
    {
        var palette = _palette ??
            Theme.Resolve(AppThemeMode.System, false, Accent.Default);
        var renderer = new TrayRenderer(palette);
        _menuDpi = CurrentDpi();
        var font = MenuFont(_menuDpi);
        var menu = new ContextMenuStrip
        {
            BackColor = TrayRenderer.Of(palette.SurfaceContainer),
            ForeColor = TrayRenderer.Of(palette.OnSurface),
            Font = font,
            RightToLeft = L10n.IsRtl
                ? RightToLeft.Yes : RightToLeft.No,
            ShowImageMargin = false,
            ShowCheckMargin = true,
            Renderer = renderer,
            AccessibleName = "WayOut",
        };
        // A menu measured on one monitor and opened on another
        // keeps the first monitor's pixel metrics; reassigning a
        // fresh font instance for the new DPI bucket on Opening
        // forces the remeasure at the size the point size means
        // on this monitor.
        menu.Opening += (_, _) =>
        {
            var dpi = CurrentDpi();
            if (dpi == _menuDpi) return;
            _menuDpi = dpi;
            var next = MenuFont(dpi);
            menu.Font = next;
            if (_modeItem is not null)
                _modeItem.DropDown.Font = next;
        };
        ToolStripMenuItem Item(
            string key, Action click, bool? check = null)
        {
            var plain = L10n.T(key);
            var item = new ToolStripMenuItem(
                Mnemonic(key, plain), null, (_, _) => click())
            {
                AccessibleName = plain,
                TextAlign = L10n.IsRtl
                    ? ContentAlignment.MiddleRight
                    : ContentAlignment.MiddleLeft,
                BackColor = menu.BackColor,
                ForeColor = menu.ForeColor,
            };
            if (check is bool value)
            {
                item.Checked = value;
                item.AccessibleDescription = plain +
                    L10n.T(value ? ", selected" : ", not selected");
            }
            return item;
        }
        // Jammed still holds a serving exit, so Disconnect and
        // Next exit both mean something there, same as Connected.
        // While Connecting there is no exit to advance from yet:
        // Disconnect only, never a dead Next exit.
        if (_state is ConnectionState.Connected or ConnectionState.Jammed)
        {
            menu.Items.Add(Item("Disconnect", _intents.Disconnect));
            menu.Items.Add(Item("Next exit", _intents.NextExit));
        }
        else if (_state is ConnectionState.Connecting)
            menu.Items.Add(Item("Disconnect", _intents.Disconnect));
        else menu.Items.Add(Item("Connect", _intents.Connect));
        var mode = Item("Connection mode", () => { });
        // The submenu opens toward the reading start: left in
        // Persian, right otherwise, never off the taskbar edge
        // the menu itself was mirrored away from.
        mode.DropDownDirection = L10n.IsRtl
            ? ToolStripDropDownDirection.Left
            : ToolStripDropDownDirection.Right;
        void AddMode(string label, ConnectionMode value)
        {
            mode.DropDownItems.Add(Item(label,
                () => _intents.SetMode(value), _mode == value));
        }
        AddMode("VPN", ConnectionMode.Tun);
        AddMode("Proxy only", ConnectionMode.SystemProxy);
        AddMode("SOCKS only", ConnectionMode.SocksOnly);
        // The mode submenu is its own dropdown surface: without
        // the same renderer, colors, font and direction it falls
        // back to the stock white menu in dark themes.
        mode.DropDown.Renderer = renderer;
        mode.DropDown.BackColor =
            TrayRenderer.Of(palette.SurfaceContainer);
        mode.DropDown.ForeColor =
            TrayRenderer.Of(palette.OnSurface);
        mode.DropDown.Font = font;
        mode.DropDown.RightToLeft = menu.RightToLeft;
        if (mode.DropDown is ToolStripDropDownMenu dropDown)
        {
            dropDown.ShowImageMargin = false;
            dropDown.ShowCheckMargin = true;
        }
        _modeItem = mode;
        menu.Items.Add(mode);
        menu.Items.Add(new ToolStripSeparator
        {
            BackColor = menu.BackColor,
            ForeColor = menu.ForeColor,
        });
        menu.Items.Add(Item("Open", _open));
        menu.Items.Add(Item("Quit", _intents.Quit));
        var previous = _icon.ContextMenuStrip;
        _icon.ContextMenuStrip = menu;
        if (previous is not null) DisposeMenu(previous);
    }

    // Items and the submenu dropdown are components of their own;
    // disposing the strip alone leaves their handles to the
    // finalizer, so each is disposed explicitly, children first.
    // The shared cached font is not owned by any item (no item
    // sets its own Font) and outlives every menu.
    private static void DisposeMenu(ContextMenuStrip menu)
    {
        foreach (var item in menu.Items.Cast<ToolStripItem>().ToArray())
        {
            if (item is ToolStripMenuItem parent &&
                parent.HasDropDownItems)
            {
                foreach (var child in parent.DropDownItems
                             .Cast<ToolStripItem>().ToArray())
                    child.Dispose();
                parent.DropDown.Dispose();
            }
            item.Dispose();
        }
        menu.Dispose();
    }

    // Every menu surface from palette roles: item fill and
    // selection, check background and glyph, separator, submenu
    // arrow and the dropdown border. The professional renderer
    // alone leaves the check glyph, separator and arrow in
    // stock system colors, which read near-black on the dark
    // primary container.
    private sealed class TrayRenderer(Palette palette)
        : ToolStripProfessionalRenderer(new TrayColorTable(palette))
    {
        public static Color Of(System.Windows.Media.Color c) =>
            Color.FromArgb(c.R, c.G, c.B);

        protected override void OnRenderItemCheck(
            ToolStripItemImageRenderEventArgs e)
        {
            var rect = e.ImageRectangle;
            using var back = new SolidBrush(
                Of(palette.PrimaryContainer));
            e.Graphics.FillRectangle(back, rect);
            using var pen = new Pen(
                Of(palette.OnPrimaryContainer), 1.8f)
            {
                StartCap = System.Drawing.Drawing2D.LineCap.Round,
                EndCap = System.Drawing.Drawing2D.LineCap.Round,
                LineJoin = System.Drawing.Drawing2D.LineJoin.Round,
            };
            var x = rect.X;
            var y = rect.Y;
            var w = rect.Width;
            var h = rect.Height;
            e.Graphics.DrawLines(pen, new[]
            {
                new PointF(x + w * 0.22f, y + h * 0.52f),
                new PointF(x + w * 0.42f, y + h * 0.72f),
                new PointF(x + w * 0.78f, y + h * 0.28f),
            });
        }

        protected override void OnRenderSeparator(
            ToolStripSeparatorRenderEventArgs e)
        {
            using var pen = new Pen(Of(palette.OutlineVariant));
            var y = e.Item.Height / 2;
            e.Graphics.DrawLine(pen, 4, y,
                e.Item.Width - 4, y);
        }

        protected override void OnRenderArrow(
            ToolStripArrowRenderEventArgs e)
        {
            e.ArrowColor = Of(palette.OnSurfaceVariant);
            base.OnRenderArrow(e);
        }

        protected override void OnRenderToolStripBorder(
            ToolStripRenderEventArgs e)
        {
            using var pen = new Pen(Of(palette.OutlineVariant));
            var rect = new Rectangle(
                0, 0, e.ToolStrip.Width - 1,
                e.ToolStrip.Height - 1);
            e.Graphics.DrawRectangle(pen, rect);
        }
    }

    private sealed class TrayColorTable(Palette palette)
        : ProfessionalColorTable
    {
        private static Color Of(System.Windows.Media.Color c) =>
            Color.FromArgb(c.R, c.G, c.B);
        public override Color MenuItemSelected =>
            Of(palette.SurfaceContainerHigh);
        public override Color MenuItemSelectedGradientBegin =>
            Of(palette.SurfaceContainerHigh);
        public override Color MenuItemSelectedGradientEnd =>
            Of(palette.SurfaceContainerHigh);
        public override Color MenuItemPressedGradientBegin =>
            Of(palette.SurfaceContainerHigh);
        public override Color MenuItemPressedGradientEnd =>
            Of(palette.SurfaceContainerHigh);
        public override Color MenuItemBorder =>
            Of(palette.OutlineVariant);
        public override Color MenuBorder => Of(palette.OutlineVariant);
        public override Color ToolStripDropDownBackground =>
            Of(palette.SurfaceContainer);
        public override Color ImageMarginGradientBegin =>
            Of(palette.SurfaceContainer);
        public override Color ImageMarginGradientMiddle =>
            Of(palette.SurfaceContainer);
        public override Color ImageMarginGradientEnd =>
            Of(palette.SurfaceContainer);
        public override Color CheckBackground =>
            Of(palette.PrimaryContainer);
        public override Color CheckSelectedBackground =>
            Of(palette.PrimaryContainer);
        public override Color CheckPressedBackground =>
            Of(palette.PrimaryContainer);
        public override Color SeparatorDark =>
            Of(palette.OutlineVariant);
        public override Color SeparatorLight =>
            Of(palette.OutlineVariant);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _icon.Visible = false;
        if (_icon.ContextMenuStrip is { } menu)
        {
            _icon.ContextMenuStrip = null;
            DisposeMenu(menu);
        }
        _modeItem = null;
        _icon.Dispose();
        foreach (var icon in _iconCache.Values) icon.Dispose();
        _iconCache.Clear();
        _currentIcon = null;
        _bird?.Dispose();
        _bird = null;
        // Fonts before the collection they were built from, the
        // collection before the memory AddMemoryFont reads.
        foreach (var font in _menuFonts.Values) font.Dispose();
        _menuFonts.Clear();
        _fonts?.Dispose();
        _fonts = null;
        foreach (var memory in _fontMemory)
            Marshal.FreeCoTaskMem(memory);
        _fontMemory.Clear();
    }
}
