// SPDX-License-Identifier: AGPL-3.0-only
// Exact Windows port of the Android HeroKeyView: a primary disc
// capped at 240, geometry in units of size / 184, glyph and label
// in OnPrimary inside the disc, state ring language on the disc
// edge, orbiting arcs while connecting, double-beat heartbeat
// while connected, halo and state glow wash behind, burst ring
// on entering connected, press dip on mouse down. Colors cross
// fade over 250ms on the emphasized cubic-bezier(0.2, 0, 0, 1)
// curve, the glow over 400ms. Reduced motion
// (SystemParameters.ClientAreaAnimation off) means no frame loop,
// colors snap, and the connected pulse ring sits static.
// Keyboard focus draws a primary ring inside the halo edge (an
// outside ring would clip at the element bounds when the disc
// fills them); the centered square the disc is drawn in is the
// hit area, corners included, the Android HeroKeyView square,
// and the same square is the automation bounds. Automation: a
// button peer with Invoke (the same Enter road the window
// toggles on), the
// localized label as name, connection state as item status, and
// a polite live-region announcement on state change only, never
// on the heartbeat.
using System.Windows;
using System.Windows.Automation;
using System.Windows.Automation.Peers;
using System.Windows.Automation.Provider;
using System.Windows.Input;
using System.Windows.Media;

namespace WayOut.App;

public sealed class HeroKey : FrameworkElement
{
    public ConnectionState State { get; set; } = ConnectionState.Disconnected;
    public Palette Palette { get; set; } = Theme.Resolve(AppThemeMode.System, false, Accent.Default);
    public string Label { get; set; } = "";
    // Localized connection-state wording for automation item
    // status, assigned by the window beside Label. Empty falls
    // back to the enum name, never to silence.
    public string StateLabel { get; set; } = "";
    // Embedded Vazirmatn, assigned by the window from the app
    // resource (Rajdhani for non-Persian display). The default
    // is the same embedded pack road, not a bare family name:
    // a bare name falls back to a system font on machines
    // without Vazirmatn installed if assignment is ever missed.
    public FontFamily FontFamily { get; set; } =
        new("pack://application:,,,/Assets/Vazirmatn-Bold.ttf#Vazirmatn");
    // Mirrors the connecting orbit direction, Android RTL road.
    public bool Rtl { get; set; }

    private readonly record struct DisplayColors(
        Color Primary, Color OnPrimary, Color PrimaryPressed,
        Color Secondary, Color Error, Color OutlineVariant, Color Ring);

    private DisplayColors _colorFrom;
    private DisplayColors _colorTo;
    private Color _glowFrom;
    private Color _glowTo;
    private DateTime _colorStart = DateTime.UtcNow;
    private DateTime _glowStart = DateTime.UtcNow;
    private DateTime _cycleStart = DateTime.UtcNow;
    private DateTime? _burstStart;
    private ConnectionState _prevState = ConnectionState.Disconnected;
    private bool _initialized;
    private bool _running;
    private DateTime _lastFrame = DateTime.MinValue;
    private bool _pressed;
    private readonly Dictionary<Color, SolidColorBrush> _brushCache = new();
    private readonly Dictionary<(Color, double), Pen> _penCache = new();
    private readonly Dictionary<(double, double, double, double, double),
        StreamGeometry> _arcCache = new();
    private readonly Dictionary<(Color, Color), LinearGradientBrush>
        _discCache = new();
    private readonly Dictionary<(Color, byte), RadialGradientBrush>
        _glowCache = new();
    private readonly ScaleTransform _groupTransform = new();
    private readonly RotateTransform _orbitRotate = new();
    private readonly ScaleTransform _orbitMirror = new(-1, 1);
    private HeroKeyAutomationPeer? _peer;
    private ConnectionState _announcedState = ConnectionState.Disconnected;
    private string _announcedLabel = "";
    private string _announcedStatus = "";
    private string _textKey = "";
    private FormattedText? _labelText;
    private static readonly (double Length, double Alpha, double Offset)[]
        OrbitArcs = { (105, 255, 0), (62, 170, 150), (38, 110, 248) };

    public HeroKey()
    {
        // Keyboard road: the hero is the connect switch, so it
        // takes focus and the window toggles on Enter and Space.
        // The stock dashed rectangle is replaced by the primary
        // ring OnRender draws while keyboard focused, so a Tab
        // landing here is visible without changing the disc.
        Focusable = true;
        FocusVisualStyle = null;
        AutomationProperties.SetLiveSetting(
            this, AutomationLiveSetting.Polite);
        GotKeyboardFocus += (_, _) => InvalidateVisual();
        // Space held while focus leaves never delivers its key
        // up here; the press dip must not stick.
        LostKeyboardFocus += (_, _) =>
        {
            SetPressedVisual(false);
            InvalidateVisual();
        };
        IsEnabledChanged += (_, _) =>
        {
            if (!IsEnabled) SetPressedVisual(false);
        };
        _colorFrom = _colorTo = TargetColors();
        _glowFrom = _glowTo = _colorTo.Ring;
        Loaded += (_, _) => Refresh();
        Unloaded += (_, _) =>
        {
            StopLoop();
            SetPressedVisual(false);
            // Bounded caches are still dead weight once the hero
            // leaves the tree; rebuilding the handful in live
            // use on reload is cheaper than holding them.
            _brushCache.Clear();
            _penCache.Clear();
            _arcCache.Clear();
            _discCache.Clear();
            _glowCache.Clear();
            _labelText = null;
            _textKey = "";
        };
        IsVisibleChanged += (_, _) =>
        {
            if (IsVisible) Refresh();
            else StopLoop();
        };
    }

    // Android heartbeat envelope, copied exactly: double beat,
    // centers 0.11 and 0.33 of the 2.6s cycle, widths 0.07 and
    // 0.09, heights 1 and 0.55.
    public static double Heartbeat(double f)
    {
        static double Beat(double center, double width, double height, double f)
        {
            var d = (f - center) / width;
            return height * Math.Exp(-d * d);
        }
        return Math.Max(Beat(0.11, 0.07, 1.0, f), Beat(0.33, 0.09, 0.55, f));
    }

    private static bool ReducedMotion => !SystemParameters.ClientAreaAnimation;

    private Color RingTarget() => State switch
    {
        ConnectionState.Connected => Palette.Primary,
        ConnectionState.Connecting => Palette.Secondary,
        ConnectionState.Jammed => Palette.Error,
        ConnectionState.Error => Palette.Error,
        _ => Palette.OutlineVariant,
    };

    private DisplayColors TargetColors() => new(
        Palette.Primary, Palette.OnPrimary, Palette.PrimaryPressed,
        Palette.Secondary, Palette.Error, Palette.OutlineVariant,
        RingTarget());

    // Called by the window after State, Palette, Label or Rtl
    // changes. Starts the color cross-fades, the burst on
    // entering connected, and the frame loop when motion is on.
    public void Refresh()
    {
        var now = DateTime.UtcNow;
        var target = TargetColors();
        if (!_initialized || ReducedMotion)
        {
            _colorFrom = _colorTo = target;
            _glowFrom = _glowTo = target.Ring;
            _colorStart = _glowStart = now;
            _initialized = true;
        }
        else
        {
            if (target != _colorTo)
            {
                _colorFrom = CurrentColors(now);
                _colorTo = target;
                _colorStart = now;
            }
            if (target.Ring != _glowTo)
            {
                _glowFrom = CurrentGlow(now);
                _glowTo = target.Ring;
                _glowStart = now;
            }
        }
        if (State != _prevState)
        {
            if (State is ConnectionState.Connecting or ConnectionState.Connected)
                _cycleStart = now;
            _burstStart = State == ConnectionState.Connected && !ReducedMotion
                ? now : null;
            _prevState = State;
        }
        UpdateLoop(now);
        AnnounceState();
        InvalidateVisual();
    }

    private string StatusText => StateLabel.Length > 0
        ? StateLabel : State.ToString();

    // Refresh runs on every render tick; announcements fire
    // only when state, status wording or label actually
    // changed, and only once a peer exists (a screen reader
    // asked). Before that the tracked values just sync.
    private void AnnounceState()
    {
        var status = StatusText;
        if (_peer is not null)
        {
            if (Label != _announcedLabel)
                _peer.RaisePropertyChangedEvent(
                    AutomationElementIdentifiers.NameProperty,
                    _announcedLabel, Label);
            if (status != _announcedStatus)
                _peer.RaisePropertyChangedEvent(
                    AutomationElementIdentifiers.ItemStatusProperty,
                    _announcedStatus, status);
            if (State != _announcedState)
                _peer.RaiseAutomationEvent(
                    AutomationEvents.LiveRegionChanged);
        }
        _announcedState = State;
        _announcedLabel = Label;
        _announcedStatus = status;
    }

    protected override AutomationPeer OnCreateAutomationPeer()
    {
        _peer = new HeroKeyAutomationPeer(this);
        return _peer;
    }

    private sealed class HeroKeyAutomationPeer(HeroKey owner)
        : FrameworkElementAutomationPeer(owner), IInvokeProvider
    {
        private HeroKey Hero => (HeroKey)Owner;

        protected override AutomationControlType
            GetAutomationControlTypeCore() =>
            AutomationControlType.Button;

        protected override string GetClassNameCore() => "HeroKey";

        protected override string GetNameCore()
        {
            var name = AutomationProperties.GetName(Owner);
            if (name.Length > 0) return name;
            return Hero.Label.Length > 0
                ? Hero.Label : base.GetNameCore();
        }

        protected override string GetItemStatusCore() =>
            Hero.StatusText;

        protected override string GetHelpTextCore() =>
            Hero.StatusText;

        protected override bool IsKeyboardFocusableCore() => true;

        // The centered square is the tap target (the window
        // ignores taps outside it), so it is the automation
        // bounds too, not the whole layout cell.
        protected override Rect GetBoundingRectangleCore()
        {
            try
            {
                var size = Math.Min(
                    Math.Min(Hero.ActualWidth, Hero.ActualHeight),
                    240);
                if (size <= 0) return base.GetBoundingRectangleCore();
                var topLeft = Hero.PointToScreen(new Point(
                    (Hero.ActualWidth - size) / 2,
                    (Hero.ActualHeight - size) / 2));
                return new Rect(topLeft, new Size(size, size));
            }
            catch
            {
                return base.GetBoundingRectangleCore();
            }
        }

        public override object? GetPattern(PatternInterface pattern) =>
            pattern == PatternInterface.Invoke
                ? this : base.GetPattern(pattern);

        // Invoke takes the exact keyboard road the window
        // already toggles on, so automation, Enter and Space
        // can never drift apart. A synthetic mouse up would
        // read the physical pointer position and miss the disc.
        public void Invoke()
        {
            if (!Hero.IsEnabled) return;
            Hero.Focus();
            var source = PresentationSource.FromVisual(Hero);
            if (source is null) return;
            Hero.RaiseEvent(new KeyEventArgs(
                Keyboard.PrimaryDevice, source,
                Environment.TickCount, Key.Enter)
            { RoutedEvent = Keyboard.KeyDownEvent });
            Hero.RaiseEvent(new KeyEventArgs(
                Keyboard.PrimaryDevice, source,
                Environment.TickCount, Key.Enter)
            { RoutedEvent = Keyboard.KeyUpEvent });
        }
    }

    private bool BurstActive(DateTime now) =>
        _burstStart is { } start && (now - start).TotalSeconds < 0.9;

    private bool NeedsLoop(DateTime now) =>
        !ReducedMotion && IsVisible &&
        (State is ConnectionState.Connecting or ConnectionState.Connected
            || BurstActive(now)
            || (now - _colorStart).TotalMilliseconds < 250
            || (now - _glowStart).TotalMilliseconds < 400);

    private void UpdateLoop(DateTime now)
    {
        if (NeedsLoop(now) && !_running)
        {
            _running = true;
            CompositionTarget.Rendering += OnFrame;
        }
        else if (!NeedsLoop(now))
        {
            StopLoop();
        }
    }

    private void StopLoop()
    {
        if (!_running) return;
        _running = false;
        CompositionTarget.Rendering -= OnFrame;
    }

    private void OnFrame(object? sender, EventArgs e)
    {
        var now = DateTime.UtcNow;
        // The 2.6s heartbeat and orbit read the same at
        // 20fps; full redraws every display frame burned CPU
        // for the whole connected session, user report
        // 2026-12-23. 50ms keeps the pulse smooth.
        if ((now - _lastFrame).TotalMilliseconds < 50)
        {
            if (!NeedsLoop(now))
            {
                // Reduced motion switched on mid-pulse, or the
                // fade ended inside the throttle window: one
                // final paint parks the static pose instead of
                // freezing the last animated frame.
                InvalidateVisual();
                StopLoop();
            }
            return;
        }
        _lastFrame = now;
        InvalidateVisual();
        if (!NeedsLoop(now)) StopLoop();
    }

    // Instant Android dip: no timed press animation on the hero.
    // Capture keeps the pressed state through drag-out until up
    // or capture loss, the platform pressed road.
    public void SetPressedVisual(bool pressed)
    {
        if (_pressed == pressed) return;
        _pressed = pressed;
        InvalidateVisual();
    }

    // Android HeroKeyView is one square view and the whole
    // square takes the tap, corners included; the window
    // toggles on the same square. The dip follows that exact
    // square, never the wider layout cell around it.
    public bool InsideSquare(Point point)
    {
        var size = Math.Min(
            Math.Min(ActualWidth, ActualHeight), 240);
        return size > 0 &&
            Math.Abs(point.X - ActualWidth / 2) <= size / 2 &&
            Math.Abs(point.Y - ActualHeight / 2) <= size / 2;
    }

    protected override void OnMouseLeftButtonDown(
        System.Windows.Input.MouseButtonEventArgs e)
    {
        base.OnMouseLeftButtonDown(e);
        if (!InsideSquare(e.GetPosition(this))) return;
        CaptureMouse();
        SetPressedVisual(true);
    }

    protected override void OnMouseLeftButtonUp(
        System.Windows.Input.MouseButtonEventArgs e)
    {
        base.OnMouseLeftButtonUp(e);
        SetPressedVisual(false);
        if (IsMouseCaptured) ReleaseMouseCapture();
    }

    protected override void OnLostMouseCapture(
        System.Windows.Input.MouseEventArgs e)
    {
        base.OnLostMouseCapture(e);
        SetPressedVisual(false);
    }

    // Emphasized easing cubic-bezier(0.2, 0, 0, 1): solve the
    // bezier x for the parameter, then read y.
    private static double Emphasized(double x)
    {
        x = Math.Clamp(x, 0, 1);
        double lo = 0, hi = 1, t = x;
        for (var i = 0; i < 24; i++)
        {
            t = (lo + hi) / 2;
            var bx = 0.6 * t * (1 - t) * (1 - t) + t * t * t;
            if (bx < x) lo = t;
            else hi = t;
        }
        return 3 * (1 - t) * t * t + t * t * t;
    }

    private static Color Lerp(Color a, Color b, double t) => Color.FromArgb(
        (byte)Math.Round(a.A + (b.A - a.A) * t),
        (byte)Math.Round(a.R + (b.R - a.R) * t),
        (byte)Math.Round(a.G + (b.G - a.G) * t),
        (byte)Math.Round(a.B + (b.B - a.B) * t));

    private DisplayColors CurrentColors(DateTime now)
    {
        if (ReducedMotion) return _colorTo;
        var p = (now - _colorStart).TotalMilliseconds / 250;
        if (p >= 1) return _colorTo;
        var t = Emphasized(p);
        return new DisplayColors(
            Lerp(_colorFrom.Primary, _colorTo.Primary, t),
            Lerp(_colorFrom.OnPrimary, _colorTo.OnPrimary, t),
            Lerp(_colorFrom.PrimaryPressed, _colorTo.PrimaryPressed, t),
            Lerp(_colorFrom.Secondary, _colorTo.Secondary, t),
            Lerp(_colorFrom.Error, _colorTo.Error, t),
            Lerp(_colorFrom.OutlineVariant, _colorTo.OutlineVariant, t),
            Lerp(_colorFrom.Ring, _colorTo.Ring, t));
    }

    private Color CurrentGlow(DateTime now)
    {
        if (ReducedMotion) return _glowTo;
        var p = (now - _glowStart).TotalMilliseconds / 400;
        if (p >= 1) return _glowTo;
        // Android setGlow sets no interpolator on its 400ms
        // ValueAnimator, so the platform default
        // AccelerateDecelerateInterpolator runs the cross-fade:
        // cos((x + 1) * pi) / 2 + 0.5, never the emphasized
        // curve the 250ms color fade uses.
        var t = Math.Cos((Math.Clamp(p, 0, 1) + 1) * Math.PI) / 2 + 0.5;
        return Lerp(_glowFrom, _glowTo, t);
    }

    private static Color WithAlpha(Color c, double alpha) => Color.FromArgb(
        (byte)Math.Clamp(Math.Round(alpha), 0, 255), c.R, c.G, c.B);

    // Animated alphas step by 4 (under 2 percent, invisible):
    // unquantized, every pulse frame minted a new brush or pen
    // cache entry and the clear-all bound rebuilt the static
    // entries with it every few seconds of heartbeat.
    private static Color AnimatedAlpha(Color c, double alpha) =>
        WithAlpha(c, Math.Round(alpha / 4) * 4);

    private static Color Lighten(Color c, double factor) => Color.FromArgb(
        c.A,
        (byte)Math.Min(255, Math.Round(c.R * factor)),
        (byte)Math.Min(255, Math.Round(c.G * factor)),
        (byte)Math.Min(255, Math.Round(c.B * factor)));

    private SolidColorBrush Brush(Color c)
    {
        if (_brushCache.TryGetValue(c, out var cached)) return cached;
        if (_brushCache.Count > 256) _brushCache.Clear();
        var brush = new SolidColorBrush(c);
        brush.Freeze();
        _brushCache[c] = brush;
        return brush;
    }

    private Pen RoundPen(Color c, double thickness)
    {
        var key = (c, Math.Round(thickness, 3));
        if (_penCache.TryGetValue(key, out var cached)) return cached;
        if (_penCache.Count > 256) _penCache.Clear();
        var pen = new Pen(Brush(c), thickness)
        {
            StartLineCap = PenLineCap.Round,
            EndLineCap = PenLineCap.Round,
            LineJoin = PenLineJoin.Round,
        };
        pen.Freeze();
        _penCache[key] = pen;
        return pen;
    }

    // Arc segment in Android canvas angles: 0 at three o'clock,
    // positive clockwise, negative sweep travels the other way.
    private StreamGeometry Arc(
        Point center, double radius, double startDegrees,
        double sweepDegrees, bool cache = true)
    {
        var key = (Math.Round(center.X, 2), Math.Round(center.Y, 2),
            Math.Round(radius, 2), Math.Round(startDegrees, 2),
            Math.Round(sweepDegrees, 2));
        if (cache && _arcCache.TryGetValue(key, out var cached))
            return cached;
        if (cache && _arcCache.Count > 512) _arcCache.Clear();
        Point At(double degrees)
        {
            var rad = degrees * Math.PI / 180;
            return new Point(
                center.X + Math.Cos(rad) * radius,
                center.Y + Math.Sin(rad) * radius);
        }
        var geo = new StreamGeometry();
        using (var ctx = geo.Open())
        {
            ctx.BeginFigure(At(startDegrees), false, false);
            ctx.ArcTo(At(startDegrees + sweepDegrees),
                new Size(radius, radius), 0,
                Math.Abs(sweepDegrees) > 180,
                sweepDegrees >= 0
                    ? SweepDirection.Clockwise
                    : SweepDirection.Counterclockwise,
                true, false);
        }
        geo.Freeze();
        // Orbit arcs change angle every frame; caching them only
        // evicts the static glyph geometry.
        if (cache) _arcCache[key] = geo;
        return geo;
    }

    // Android DecelerateInterpolator, factor 1, the curve the
    // pulse ring and burst ObjectAnimators run on: the animator
    // transforms the elapsed fraction first, then the keyframes
    // interpolate linearly between their values.
    private static double Decelerate(double t) =>
        1 - (1 - t) * (1 - t);

    // Pulse ring keyframes over the 2.6s cycle, Android
    // startPulse beatHolder exact: rest 1.04 scale and 0.30
    // alpha, first beat 1.095 and 0.90 at 0.11, the dip at 0.23
    // a quarter of the way back, second beat 1.072 and 0.62 at
    // 0.33, rest from 0.58 to the cycle end. The hero disc
    // keeps its own Gaussian heartbeat; the ring is a separate
    // animator on Android and must not ride the disc envelope.
    private static (double Scale, double Alpha) PulseRingAt(double f)
    {
        var t = Decelerate(Math.Clamp(f, 0, 1));
        static double Between(double t, double t0, double t1,
            double a, double b) =>
            a + (b - a) * ((t - t0) / (t1 - t0));
        return t switch
        {
            <= 0.11 => (Between(t, 0, 0.11, 1.04, 1.095),
                        Between(t, 0, 0.11, 0.30, 0.90)),
            <= 0.23 => (Between(t, 0.11, 0.23, 1.095, 1.05375),
                        Between(t, 0.11, 0.23, 0.90, 0.45)),
            <= 0.33 => (Between(t, 0.23, 0.33, 1.05375, 1.072),
                        Between(t, 0.23, 0.33, 0.45, 0.62)),
            <= 0.58 => (Between(t, 0.33, 0.58, 1.072, 1.04),
                        Between(t, 0.33, 0.58, 0.62, 0.30)),
            _ => (1.04, 0.30),
        };
    }

    // Burst keyframes over 900ms: scale and alpha at 0, 0.18,
    // 0.34 and 1 of the decelerated run, linear between keys.
    private static (double Scale, double Alpha) BurstAt(double t)
    {
        t = Decelerate(Math.Clamp(t, 0, 1));
        static double Between(double t, double t0, double t1, double a, double b) =>
            a + (b - a) * ((t - t0) / (t1 - t0));
        return t switch
        {
            <= 0.18 => (Between(t, 0, 0.18, 1, 1.18),
                        Between(t, 0, 0.18, 0.9, 0.62)),
            <= 0.34 => (Between(t, 0.18, 0.34, 1.18, 1.23),
                        Between(t, 0.18, 0.34, 0.62, 0.78)),
            _ => (Between(t, 0.34, 1, 1.23, 1.42),
                  Between(t, 0.34, 1, 0.78, 0)),
        };
    }

    protected override void OnRender(DrawingContext dc)
    {
        // Transparent fill over the full element so the square
        // corners hit-test; InsideSquare gates dip and toggle
        // to the centered square, not only the painted disc.
        dc.DrawRectangle(Brushes.Transparent, null,
            new Rect(0, 0, ActualWidth, ActualHeight));
        var size = Math.Min(Math.Min(ActualWidth, ActualHeight), 240);
        if (size <= 0) return;
        var unit = size / 184;
        var center = new Point(ActualWidth / 2, ActualHeight / 2);
        var haloR = size / 2 - unit;
        var discR = haloR - 12 * unit;

        var now = DateTime.UtcNow;
        var reduced = ReducedMotion;
        var colors = CurrentColors(now);
        var cycle = State == ConnectionState.Connecting ? 2.4 : 2.6;
        var elapsed = Math.Max(0, (now - _cycleStart).TotalSeconds);
        var f = elapsed % cycle / cycle;
        var pulse = reduced ? 0 : State switch
        {
            ConnectionState.Connecting => (1 - Math.Cos(f * 2 * Math.PI)) / 2,
            ConnectionState.Connected => Heartbeat(f),
            _ => 0,
        };
        var orbit = reduced ? 0 : f * 360;

        // State glow wash behind everything: diameter
        // size * 340 / 184, center lifted 0.06 * size, radial
        // alpha 56 dark or 26 light fading to transparent.
        var glow = CurrentGlow(now);
        var glowAlpha = Palette.Dark ? 56 : 26;
        var glowKey = (glow, (byte)glowAlpha);
        if (!_glowCache.TryGetValue(glowKey, out var glowBrush))
        {
            if (_glowCache.Count > 128) _glowCache.Clear();
            glowBrush = new RadialGradientBrush(
                WithAlpha(glow, glowAlpha), WithAlpha(glow, 0));
            glowBrush.Freeze();
            _glowCache[glowKey] = glowBrush;
        }
        var glowR = size * 170 / 184;
        dc.DrawEllipse(glowBrush, null,
            new Point(center.X, center.Y - 0.06 * size), glowR, glowR);

        // Flat shadow argb(46, 2, 6, 17), disc radius, offset
        // 3 units down, outside the disc scale group.
        dc.DrawEllipse(Brush(Color.FromArgb(46, 2, 6, 17)), null,
            new Point(center.X, center.Y + 3 * unit), discR, discR);

        // Halo at haloR in the ring color, Android alpha ladder.
        if (State != ConnectionState.Disconnected)
        {
            var haloAlpha = State switch
            {
                ConnectionState.Connecting => 16 + 30 * pulse,
                ConnectionState.Connected => 26 + 42 * pulse,
                _ => 30,
            };
            dc.DrawEllipse(Brush(AnimatedAlpha(colors.Ring, haloAlpha)),
                null, center, haloR, haloR);
        }

        // Connected pulse ring breathing with the heartbeat;
        // reduced motion parks it at scale 1.04, alpha 0.85.
        if (State == ConnectionState.Connected)
        {
            var (ringScale, ringAlpha) = PulseRingAt(f);
            var scale = reduced ? 1.04 : ringScale;
            var alpha = reduced ? 0.85 : ringAlpha;
            var ringR = (discR + 3 * unit) * scale;
            dc.DrawEllipse(null,
                RoundPen(AnimatedAlpha(colors.Primary, alpha * 255),
                    Math.Round(3 * unit * scale, 2)),
                center, ringR, ringR);
        }

        // Burst ring on entering connected.
        if (!reduced && State == ConnectionState.Connected
            && _burstStart is { } burstStart)
        {
            var t = (now - burstStart).TotalSeconds / 0.9;
            if (t is >= 0 and < 1)
            {
                var (scale, alpha) = BurstAt(t);
                var burstR = (discR + 3 * unit) * scale;
                dc.DrawEllipse(null,
                    RoundPen(AnimatedAlpha(colors.Primary, alpha * 255),
                        Math.Round(3 * unit * scale, 2)),
                    center, burstR, burstR);
            }
        }

        // Connecting: no edge ring, three arcs orbiting every
        // 2.4s at discR + 6.6 units, lengths and alphas
        // 105/255, 62/170, 38/110 at offsets 0, 150, 248.
        // RTL mirrors the travel direction.
        if (State == ConnectionState.Connecting)
        {
            var arcR = discR + 6.6 * unit;
            // One cached arc per length at the -90 rest pose,
            // rotated into place: minting three StreamGeometry
            // per frame was the loop's steady allocation. RTL
            // mirrors the rotated arc about the vertical axis,
            // which lands exactly on the old mirrored angles.
            if (Rtl)
            {
                _orbitMirror.CenterX = center.X;
                _orbitMirror.CenterY = center.Y;
                dc.PushTransform(_orbitMirror);
            }
            foreach (var (length, alpha, offset) in OrbitArcs)
            {
                var pen = RoundPen(
                    WithAlpha(colors.Secondary, alpha), 3.2 * unit);
                _orbitRotate.Angle = orbit + offset;
                _orbitRotate.CenterX = center.X;
                _orbitRotate.CenterY = center.Y;
                dc.PushTransform(_orbitRotate);
                dc.DrawGeometry(null, pen,
                    Arc(center, arcR, -90, length));
                dc.Pop();
            }
            if (Rtl) dc.Pop();
        }

        if (IsKeyboardFocused)
            dc.DrawEllipse(null,
                RoundPen(colors.Primary, 2.5 * unit),
                center, haloR - 1.25 * unit, haloR - 1.25 * unit);

        // Breath and press dip scale the disc group together.
        var breath = State switch
        {
            ConnectionState.Connecting => 1 + 0.020 * pulse,
            ConnectionState.Connected => 1 + 0.028 * pulse,
            _ => 1.0,
        };
        var groupScale = breath * (_pressed ? 0.97 : 1);
        _groupTransform.ScaleX = groupScale;
        _groupTransform.ScaleY = groupScale;
        _groupTransform.CenterX = center.X;
        _groupTransform.CenterY = center.Y;
        dc.PushTransform(_groupTransform);

        // Disc fill is Primary in every state, PrimaryPressed
        // while pressed, vertical gradient lightened x1.08 on
        // top. During a color cross-fade Android paints flat.
        var discBase = _pressed ? colors.PrimaryPressed : colors.Primary;
        var transitioning = !reduced &&
            (now - _colorStart).TotalMilliseconds < 250;
        if (transitioning && !_pressed)
            dc.DrawEllipse(Brush(discBase), null, center, discR, discR);
        else
        {
            var top = Lighten(discBase, 1.08);
            var discKey = (top, discBase);
            if (!_discCache.TryGetValue(discKey, out var discBrush))
            {
                if (_discCache.Count > 128) _discCache.Clear();
                discBrush = new LinearGradientBrush(top, discBase, 90);
                discBrush.Freeze();
                _discCache[discKey] = discBrush;
            }
            dc.DrawEllipse(discBrush, null, center, discR, discR);
        }

        // Edge ring inside the disc edge: Off hairline 1.5 units
        // of OutlineVariant, Failed and Jammed 3 units of Error,
        // Connected 3 units of Primary, Connecting none. The
        // ring color itself cross-fades with the palette road.
        switch (State)
        {
            case ConnectionState.Disconnected:
                dc.DrawEllipse(null,
                    RoundPen(colors.OutlineVariant, 1.5 * unit),
                    center, discR - 0.75 * unit, discR - 0.75 * unit);
                break;
            case ConnectionState.Connected:
            case ConnectionState.Jammed:
            case ConnectionState.Error:
                dc.DrawEllipse(null, RoundPen(colors.Ring, 3 * unit),
                    center, discR - 1.5 * unit, discR - 1.5 * unit);
                break;
        }

        // Power glyph in OnPrimary: arc radius 29 units, stroke
        // 3.5 units, center 15 units above disc center, start
        // -38 degrees sweeping 256, stem through the gap.
        var glyphAlpha = State switch
        {
            ConnectionState.Connecting => 205 + 50 * pulse,
            ConnectionState.Connected => 220 + 35 * pulse,
            _ => 255,
        };
        var glyphPen = RoundPen(
            AnimatedAlpha(colors.OnPrimary, glyphAlpha), 3.5 * unit);
        var glyphCenter = new Point(center.X, center.Y - 15 * unit);
        dc.DrawGeometry(null, glyphPen,
            Arc(glyphCenter, 27.25 * unit, -38, 256));
        var stemR = 29 * unit - 3.5 * unit / 2;
        dc.DrawLine(glyphPen,
            new Point(center.X, glyphCenter.Y - stemR - 3.5 * unit * 0.4),
            new Point(center.X, glyphCenter.Y + stemR * 0.15));

        // Label 22 units bold in OnPrimary inside the disc,
        // baseline one label height under the glyph arc bottom.
        if (Label.Length > 0)
        {
            var dpi = VisualTreeHelper.GetDpi(this).PixelsPerDip;
            // Opaque text plus PushOpacity for the pulse alpha:
            // the alpha in the cache key rebuilt the
            // FormattedText on every heartbeat frame. The RGB
            // stays in the key, so a palette cross-fade still
            // repaints the exact lerped color.
            var labelColor = WithAlpha(colors.OnPrimary, 255);
            var culture = System.Globalization.CultureInfo
                .CurrentUICulture;
            var key = Label + "|" + FontFamily.Source + "|" +
                Math.Round(22 * unit, 2) + "|" + Rtl + "|" + dpi +
                "|" + labelColor + "|" + culture.Name;
            if (key != _textKey || _labelText is null)
            {
                _textKey = key;
                _labelText = new FormattedText(Label, culture,
                    Rtl ? FlowDirection.RightToLeft
                        : FlowDirection.LeftToRight,
                    new Typeface(FontFamily, FontStyles.Normal,
                        FontWeights.Bold, FontStretches.Normal),
                    22 * unit, Brush(labelColor), dpi)
                {
                    // RTL FormattedText origin is not its left
                    // edge; centered alignment in a fixed box
                    // keeps the label centered in both languages.
                    TextAlignment = TextAlignment.Center,
                    MaxTextWidth = discR * 2,
                };
            }
            var baseline = glyphCenter.Y + 29 * unit + 22 * unit;
            dc.PushOpacity(Math.Clamp(glyphAlpha, 0, 255) / 255);
            dc.DrawText(_labelText, new Point(
                center.X - discR,
                baseline - _labelText.Baseline));
            dc.Pop();
        }

        dc.Pop();
    }
}
