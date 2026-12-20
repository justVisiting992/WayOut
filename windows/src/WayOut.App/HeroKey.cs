// Ported from Android HeroKeyView.kt ring language and motion:
// Off is a quiet hairline, Failed tints danger, Connecting orbits
// every 2.4s with the breath on the same cycle, Connected adds the
// double-beat heartbeat every 2.6s, beats near 0.29s and 0.86s,
// disc breath 1 + 0.028 * pulse, halo alpha 26 + 42 * pulse.
// Reduced motion respected: SystemParameters.ClientAreaAnimation
// off means pulse stays at rest. Composition thread rendering via
// CompositionTarget.Rendering, no allocation per frame beyond the
// draw itself. Gate: heartbeat approved by eye beside Android.
using System.Windows;
using System.Windows.Media;

namespace WayOut.App;

public sealed class HeroKey : FrameworkElement
{
    public ConnectionState State { get; set; } = ConnectionState.Disconnected;
    public Palette Palette { get; set; } = Theme.Resolve(AppThemeMode.System, false, Accent.Default);
    public string Label { get; set; } = "";
    // Embedded Vazirmatn, assigned by the window from the app
    // resource. A bare family name would fall back to a system
    // font on machines without Vazirmatn installed.
    public FontFamily FontFamily { get; set; } = new("Segoe UI");
    private double _pulse;
    private double _orbitDegrees;
    private DateTime _started = DateTime.UtcNow;
    private bool _running;

    public HeroKey()
    {
        // Keyboard road: the hero is the connect switch, so it
        // takes focus and the window toggles on Enter and Space.
        Focusable = true;
    }

    // Android heartbeat envelope, copied exactly.
    public static double Heartbeat(double f)
    {
        static double Beat(double center, double width, double height, double f)
        {
            var d = (f - center) / width;
            return height * Math.Exp(-d * d);
        }
        return Math.Max(Beat(0.11, 0.07, 1.0, f), Beat(0.33, 0.09, 0.55, f));
    }

    protected override void OnGotKeyboardFocus(
        System.Windows.Input.KeyboardFocusChangedEventArgs e)
    {
        base.OnGotKeyboardFocus(e);
        InvalidateVisual();
    }

    protected override void OnLostKeyboardFocus(
        System.Windows.Input.KeyboardFocusChangedEventArgs e)
    {
        base.OnLostKeyboardFocus(e);
        InvalidateVisual();
    }

    public void Refresh()
    {
        var animated = State is ConnectionState.Connecting or ConnectionState.Connected
            && SystemParameters.ClientAreaAnimation;
        if (animated && !_running)
        {
            _running = true;
            _started = DateTime.UtcNow;
            CompositionTarget.Rendering += OnFrame;
        }
        else if (!animated && _running)
        {
            _running = false;
            CompositionTarget.Rendering -= OnFrame;
            _pulse = 0;
        }
        InvalidateVisual();
    }

    private void OnFrame(object? sender, EventArgs e)
    {
        var connecting = State == ConnectionState.Connecting;
        var cycle = connecting ? 2.4 : 2.6;
        var f = (DateTime.UtcNow - _started).TotalSeconds % cycle / cycle;
        if (connecting)
        {
            _orbitDegrees = f * 360;
            _pulse = (1.0 - Math.Cos(f * 2.0 * Math.PI)) / 2.0;
        }
        else _pulse = Heartbeat(f);
        InvalidateVisual();
    }

    protected override void OnRender(DrawingContext dc)
    {
        // Capped so the key keeps Android proportions in a tall
        // full-height hero column instead of growing with it.
        // Whole-section hit area: a transparent fill over the
        // full element, so taps anywhere in the hero column
        // toggle, not only on the painted disc and ring.
        dc.DrawRectangle(Brushes.Transparent, null,
            new Rect(0, 0, ActualWidth, ActualHeight));
        var size = Math.Min(Math.Min(ActualWidth, ActualHeight), 440);
        if (size <= 0) return;
        var center = new Point(ActualWidth / 2, ActualHeight / 2);
        var discR = size * 0.36;
        var ringColor = State switch
        {
            ConnectionState.Connected => Palette.Primary,
            ConnectionState.Connecting => Palette.Secondary,
            ConnectionState.Jammed => Palette.Tertiary,
            ConnectionState.Error => Palette.Error,
            _ => Palette.OutlineVariant,
        };
        // Halo behind the key, Android alpha ladder.
        if (State != ConnectionState.Disconnected)
        {
            var haloAlpha = State switch
            {
                ConnectionState.Connecting => (byte)(16 + 30 * _pulse),
                ConnectionState.Connected => (byte)(26 + 42 * _pulse),
                _ => (byte)30,
            };
            var halo = Color.FromArgb(haloAlpha, ringColor.R, ringColor.G, ringColor.B);
            dc.DrawEllipse(new SolidColorBrush(halo), null, center, discR * 1.45, discR * 1.45);
        }
        var breath = State switch
        {
            ConnectionState.Connecting => 1 + 0.020 * _pulse,
            ConnectionState.Connected => 1 + 0.028 * _pulse,
            _ => 1.0,
        };
        dc.PushTransform(new ScaleTransform(breath, breath, center.X, center.Y));
        dc.DrawEllipse(new SolidColorBrush(Palette.SurfaceContainerHigh), null, center, discR, discR);
        var stroke = State == ConnectionState.Disconnected ? 1.5 : 3.0;
        dc.DrawEllipse(null, new Pen(new SolidColorBrush(ringColor), stroke),
            center, discR - stroke / 2, discR - stroke / 2);
        if (State == ConnectionState.Connecting)
        {
            // Orbit dot at the top, travelling with the breath cycle.
            var rad = (_orbitDegrees - 90) * Math.PI / 180;
            var dot = new Point(center.X + Math.Cos(rad) * discR, center.Y + Math.Sin(rad) * discR);
            dc.DrawEllipse(new SolidColorBrush(Palette.Secondary), null, dot, 5, 5);
        }
        // Power glyph: arc plus stem, unicolor vector sign.
        var glyphPen = new Pen(new SolidColorBrush(
            State == ConnectionState.Connected ? Palette.Primary : Palette.OnSurface), 4)
        { StartLineCap = PenLineCap.Round, EndLineCap = PenLineCap.Round };
        var arcR = discR * 0.42;
        var geo = new StreamGeometry();
        using (var ctx = geo.Open())
        {
            var start = new Point(center.X + Math.Sin(-2.2) * arcR, center.Y - Math.Cos(-2.2) * arcR);
            var end = new Point(center.X + Math.Sin(2.2) * arcR, center.Y - Math.Cos(2.2) * arcR);
            ctx.BeginFigure(start, false, false);
            ctx.ArcTo(end, new Size(arcR, arcR), 0, true, SweepDirection.Clockwise, true, false);
        }
        dc.DrawGeometry(null, glyphPen, geo);
        dc.DrawLine(glyphPen, new Point(center.X, center.Y - arcR * 1.25),
            new Point(center.X, center.Y - arcR * 0.25));
        dc.Pop();
        if (IsKeyboardFocused)
            dc.DrawEllipse(null,
                new Pen(new SolidColorBrush(Palette.OnSurfaceVariant), 1.5)
                    { DashStyle = DashStyles.Dash },
                center, discR + 8, discR + 8);
        if (Label.Length > 0)
        {
            var text = new FormattedText(Label, System.Globalization.CultureInfo.CurrentUICulture,
                FlowDirection, new Typeface(FontFamily, FontStyles.Normal, FontWeights.Bold, FontStretches.Normal), 22,
                new SolidColorBrush(Palette.OnSurface), VisualTreeHelper.GetDpi(this).PixelsPerDip);
            dc.DrawText(text, new Point(center.X - text.Width / 2, center.Y + discR + 14));
        }
    }
}
