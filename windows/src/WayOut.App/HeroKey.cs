// SPDX-License-Identifier: AGPL-3.0-only
// Exact Windows port of the Android HeroKeyView: a primary disc
// capped at 240, geometry in units of size / 184, glyph and label
// in OnPrimary inside the disc, state ring language on the disc
// edge, orbiting arcs while connecting, double-beat heartbeat
// while connected, halo and state glow wash behind, burst ring
// on entering connected, press dip on mouse down. Colors cross
// fade over 250ms on the emphasized cubic-bezier(0.2, 0, 0, 1)
// curve, the glow over 400ms. Reduced motion
// (SystemParameters.ClientAreaAnimation off) means no storyboards,
// colors snap, and the connected pulse ring sits static.
// Keyboard focus draws a primary ring inside the halo edge (an
// outside ring would clip at the element bounds when the disc
// fills them); the centered square the disc is drawn in is the
// hit area, corners included, the Android HeroKeyView square,
// and the same square is the automation bounds. Automation: a
// button peer with Invoke (the same Enter road the window
// toggles on), the localized label as name, connection state as
// item status, and a polite live-region announcement on state
// change only, never on the heartbeat.
//
// Smoothness road (user report 2026-12-23, animation around the
// power button laggy): the old frame loop redrew the whole hero
// on a 50ms throttle, 20fps, so the orbit and heartbeat stepped.
// Now every layer is a retained DrawingVisual drawn once per
// size, state or label change, and independent storyboards
// animate only RenderTransform scale and rotation, visual
// opacity and brush colors, the properties the WPF compositor
// moves on the GPU at display refresh. No per-frame redraw, no
// blur effect, no layout property in any animation. The exact
// Android envelopes (heartbeat, pulse ring, burst, connecting
// breath) are sampled into keyframes once, so the motion shape
// is unchanged, only its delivery is smooth.
//
// Landscape field (user order 2026-12-23): the Windows landscape
// hero column leaves a wide field around the 240 disc, so four
// concentric arc rings at growing diameters, radial ticks and
// satellite dots fill it, two layers counter-rotating slowly
// while connecting or connected, faint and still otherwise.
// The field only exists when the element is at least 300 wide
// and 320 tall, which the portrait stack (hero height capped
// at 208) never reaches, so portrait is unchanged. Windows
// only; Android keeps its exact hero.
using System.Windows;
using System.Windows.Automation;
using System.Windows.Automation.Peers;
using System.Windows.Automation.Provider;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;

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

    // Retained layers, back to front. Each is drawn once per
    // geometry change; storyboards move transforms and opacity.
    private readonly DrawingVisual _back = new();
    private readonly DrawingVisual _fieldGroup = new();
    private readonly DrawingVisual _fieldA = new();
    private readonly DrawingVisual _fieldB = new();
    private readonly DrawingVisual _halo = new();
    private readonly DrawingVisual _pulse = new();
    private readonly DrawingVisual _burst = new();
    private readonly DrawingVisual _orbit = new();
    private readonly DrawingVisual _focus = new();
    private readonly DrawingVisual _discGroup = new();
    private readonly DrawingVisual _disc = new();
    private readonly DrawingVisual _glyph = new();
    private readonly Visual[] _children;

    // Dedicated unfrozen brushes: storyboards animate their
    // colors, so they can never be frozen or shared with the
    // cached static roads elsewhere in the window.
    private readonly GradientStop _glowStop0 = new();
    private readonly GradientStop _glowStop1 = new();
    private readonly RadialGradientBrush _glowBrush;
    private readonly SolidColorBrush _haloBrush = new();
    private readonly SolidColorBrush _pulseBrush = new();
    private readonly SolidColorBrush[] _orbitBrushes =
        { new(), new(), new() };
    private readonly SolidColorBrush _focusBrush = new();
    private readonly GradientStop _discStop0 = new();
    private readonly GradientStop _discStop1 = new();
    private readonly LinearGradientBrush _discBrush;
    private readonly SolidColorBrush _edgeBrush = new();
    private readonly SolidColorBrush _glyphBrush = new();
    private readonly SolidColorBrush _fieldRingBrush = new();
    private readonly SolidColorBrush _fieldPrimaryBrush = new();
    private readonly SolidColorBrush _fieldSecondaryBrush = new();
    private readonly SolidColorBrush _fieldOutlineBrush = new();
    private static readonly SolidColorBrush ShadowBrush =
        Frozen(new SolidColorBrush(Color.FromArgb(46, 2, 6, 17)));

    private readonly ScaleTransform _breath = new();
    private readonly ScaleTransform _press = new();
    private readonly ScaleTransform _pulseScale = new();
    private readonly ScaleTransform _burstScale = new();
    private readonly RotateTransform _orbitRotate = new();
    private readonly ScaleTransform _orbitMirror = new(1, 1);
    private readonly RotateTransform _fieldRotateA = new();
    private readonly RotateTransform _fieldRotateB = new();
    private readonly ScaleTransform _fieldMirror = new(1, 1);

    private Storyboard? _connectingBoard;
    private Storyboard? _connectedBoard;
    private Storyboard? _burstBoard;
    private Storyboard? _fieldBoard;
    private Storyboard? _activeMotion;
    private bool _fieldBegun;
    private readonly Dictionary<DependencyObject, Storyboard>
        _colorBoards = new();

    private bool _initialized;
    private bool _pressed;
    private ConnectionState _appliedState = ConnectionState.Disconnected;
    private Palette? _appliedPalette;
    private string _appliedLabel = "";
    private bool _appliedRtl;
    private string _appliedFont = "";
    private bool _appliedReduced = true;
    private HeroKeyAutomationPeer? _peer;
    private ConnectionState _announcedState = ConnectionState.Disconnected;
    private string _announcedLabel = "";
    private string _announcedStatus = "";

    private static readonly (double Length, double Alpha, double Offset)[]
        OrbitArcs = { (105, 255, 0), (62, 170, 150), (38, 110, 248) };

    private static T Frozen<T>(T freezable) where T : Freezable
    {
        freezable.Freeze();
        return freezable;
    }

    public HeroKey()
    {
        _glowBrush = new RadialGradientBrush(
            new GradientStopCollection { _glowStop0, _glowStop1 });
        _discBrush = new LinearGradientBrush(
            new GradientStopCollection { _discStop0, _discStop1 }, 90);
        _fieldGroup.Children.Add(_fieldA);
        _fieldGroup.Children.Add(_fieldB);
        _discGroup.Children.Add(_disc);
        _discGroup.Children.Add(_glyph);
        _children = new Visual[]
        {
            _back, _fieldGroup, _halo, _pulse, _burst, _orbit,
            _focus, _discGroup,
        };
        foreach (var child in _children) AddVisualChild(child);

        _discGroup.Transform = new TransformGroup
        {
            Children = { _breath, _press },
        };
        _pulse.Transform = _pulseScale;
        _burst.Transform = _burstScale;
        _orbit.Transform = new TransformGroup
        {
            Children = { _orbitRotate, _orbitMirror },
        };
        _fieldA.Transform = new TransformGroup
        {
            Children = { _fieldRotateA, _fieldMirror },
        };
        // One mirror instance cannot sit in two groups; the
        // second field layer gets its own, kept in step in
        // ApplyMirrors.
        _fieldB.Transform = new TransformGroup
        {
            Children = { _fieldRotateB, new ScaleTransform(1, 1) },
        };

        // Keyboard road: the hero is the connect switch, so it
        // takes focus and the window toggles on Enter and Space.
        // The stock dashed rectangle is replaced by the primary
        // ring the focus layer draws while keyboard focused, so
        // a Tab landing here is visible without changing the disc.
        Focusable = true;
        FocusVisualStyle = null;
        AutomationProperties.SetLiveSetting(
            this, AutomationLiveSetting.Polite);
        GotKeyboardFocus += (_, _) => DrawFocus();
        // Space held while focus leaves never delivers its key
        // up here; the press dip must not stick.
        LostKeyboardFocus += (_, _) =>
        {
            SetPressedVisual(false);
            DrawFocus();
        };
        IsEnabledChanged += (_, _) =>
        {
            if (!IsEnabled) SetPressedVisual(false);
        };
        Loaded += (_, _) => Refresh();
        Unloaded += (_, _) =>
        {
            StopMotion();
            StopField();
            foreach (var board in _colorBoards.Values)
                board.Stop(this);
            _colorBoards.Clear();
            SetPressedVisual(false);
        };
        IsVisibleChanged += (_, _) =>
        {
            if (IsVisible) Refresh();
            else
            {
                StopMotion();
                PauseField();
            }
        };
    }

    protected override int VisualChildrenCount => _children.Length;

    protected override Visual GetVisualChild(int index) =>
        _children[index];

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

    private bool ExpandedField =>
        ActualWidth >= 300 && ActualHeight >= 320;

    // Called by the window after State, Palette, Label or Rtl
    // changes, and on render ticks. Unchanged refreshes cost
    // one comparison pass; only real changes redraw a layer,
    // start a color fade or swap the motion storyboard.
    public void Refresh()
    {
        AnnounceState();
        var reduced = ReducedMotion;
        var first = !_initialized;
        var stateChanged = first || State != _appliedState;
        var paletteChanged = first || Palette != _appliedPalette;
        var labelChanged = first || Label != _appliedLabel ||
            FontFamily.Source != _appliedFont;
        var rtlChanged = first || Rtl != _appliedRtl;
        var reducedChanged = first || reduced != _appliedReduced;
        _initialized = true;
        _appliedState = State;
        _appliedPalette = Palette;
        _appliedLabel = Label;
        _appliedFont = FontFamily.Source;
        _appliedRtl = Rtl;
        _appliedReduced = reduced;

        if (rtlChanged)
        {
            ApplyMirrors();
            StopField();
        }
        if (stateChanged || labelChanged || rtlChanged)
            RedrawAll();
        if (first || reducedChanged && reduced)
            ApplyColors(animate: false);
        else if (stateChanged || paletteChanged)
            ApplyColors(animate: !reduced);
        if (stateChanged || reducedChanged || first ||
            _activeMotion is null &&
            State is ConnectionState.Connecting or
                ConnectionState.Connected && !reduced && IsVisible)
        {
            ApplyPoseAndMotion();
            if (stateChanged &&
                State == ConnectionState.Connected && !reduced &&
                IsVisible)
                StartBurst();
        }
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

    // Instant Android dip: no timed press animation on the hero.
    // Capture keeps the pressed state through drag-out until up
    // or capture loss, the platform pressed road. The dip is a
    // transform scale and the disc colors snap, as before.
    public void SetPressedVisual(bool pressed)
    {
        if (_pressed == pressed) return;
        _pressed = pressed;
        var scale = pressed ? 0.97 : 1;
        _press.ScaleX = scale;
        _press.ScaleY = scale;
        if (_initialized && IsLoaded)
            ApplyDiscColors(animate: !pressed && !ReducedMotion);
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

    protected override void OnRenderSizeChanged(SizeChangedInfo sizeInfo)
    {
        base.OnRenderSizeChanged(sizeInfo);
        RedrawAll();
        // Crossing the landscape field gate changes only the
        // field pose; motion storyboards keep running, and the
        // field rotation follows the gate.
        if (_activeMotion is null) ApplyPoseAndMotion();
        else if (ExpandedField) ResumeField();
        else PauseField();
    }

    // ------------------------------------------------ colors
    private static Color WithAlpha(Color c, double alpha) => Color.FromArgb(
        (byte)Math.Clamp(Math.Round(alpha), 0, 255), c.R, c.G, c.B);

    private static Color Lighten(Color c, double factor) => Color.FromArgb(
        c.A,
        (byte)Math.Min(255, Math.Round(c.R * factor)),
        (byte)Math.Min(255, Math.Round(c.G * factor)),
        (byte)Math.Min(255, Math.Round(c.B * factor)));

    private static Color Lerp(Color a, Color b, double t) => Color.FromArgb(
        (byte)Math.Round(a.A + (b.A - a.A) * t),
        (byte)Math.Round(a.R + (b.R - a.R) * t),
        (byte)Math.Round(a.G + (b.G - a.G) * t),
        (byte)Math.Round(a.B + (b.B - a.B) * t));

    private void ApplyDiscColors(bool animate)
    {
        var discBase = _pressed
            ? Palette.PrimaryPressed : Palette.Primary;
        AnimateColor(_discStop0, "(GradientStop.Color)",
            Lighten(discBase, 1.08), animate, glow: false,
            c => _discStop0.Color = c);
        AnimateColor(_discStop1, "(GradientStop.Color)",
            discBase, animate, glow: false,
            c => _discStop1.Color = c);
    }

    private void ApplyColors(bool animate)
    {
        var ring = RingTarget();
        var glowAlpha = Palette.Dark ? 56 : 26;
        ApplyDiscColors(animate);
        AnimateColor(_edgeBrush, "(SolidColorBrush.Color)",
            State == ConnectionState.Disconnected
                ? Palette.OutlineVariant : ring,
            animate, false, c => _edgeBrush.Color = c);
        AnimateColor(_haloBrush, "(SolidColorBrush.Color)", ring,
            animate, false, c => _haloBrush.Color = c);
        AnimateColor(_pulseBrush, "(SolidColorBrush.Color)",
            Palette.Primary, animate, false,
            c => _pulseBrush.Color = c);
        AnimateColor(_focusBrush, "(SolidColorBrush.Color)",
            Palette.Primary, animate, false,
            c => _focusBrush.Color = c);
        AnimateColor(_glyphBrush, "(SolidColorBrush.Color)",
            Palette.OnPrimary, animate, false,
            c => _glyphBrush.Color = c);
        for (var i = 0; i < OrbitArcs.Length; i++)
        {
            var brush = _orbitBrushes[i];
            AnimateColor(brush, "(SolidColorBrush.Color)",
                WithAlpha(Palette.Secondary, OrbitArcs[i].Alpha),
                animate, false, c => brush.Color = c);
        }
        // Landscape field brushes keep their alpha ladder; only
        // the hue follows state and theme.
        AnimateColor(_fieldRingBrush, "(SolidColorBrush.Color)",
            WithAlpha(ring, 120), animate, false,
            c => _fieldRingBrush.Color = c);
        AnimateColor(_fieldPrimaryBrush, "(SolidColorBrush.Color)",
            WithAlpha(Palette.Primary, 95), animate, false,
            c => _fieldPrimaryBrush.Color = c);
        AnimateColor(_fieldSecondaryBrush, "(SolidColorBrush.Color)",
            WithAlpha(Palette.Secondary, 85), animate, false,
            c => _fieldSecondaryBrush.Color = c);
        AnimateColor(_fieldOutlineBrush, "(SolidColorBrush.Color)",
            WithAlpha(Palette.OutlineVariant, 110), animate, false,
            c => _fieldOutlineBrush.Color = c);
        // The glow cross-fade is 400ms on Android's default
        // accelerate-decelerate curve, sampled exactly.
        AnimateColor(_glowStop0, "(GradientStop.Color)",
            WithAlpha(ring, glowAlpha), animate, glow: true,
            c => _glowStop0.Color = c);
        AnimateColor(_glowStop1, "(GradientStop.Color)",
            WithAlpha(ring, 0), animate, glow: true,
            c => _glowStop1.Color = c);
    }

    // One brush color fade. The base value is set to the target
    // first and the animation fills with Stop, so an interrupted
    // fade never leaves a stale color behind: the next fade
    // captures the effective color, stops the old board, and
    // starts from exactly what was on screen.
    private void AnimateColor(
        DependencyObject target, string path, Color to,
        bool animate, bool glow, Action<Color> setBase)
    {
        var from = target switch
        {
            SolidColorBrush brush => brush.Color,
            GradientStop stop => stop.Color,
            _ => to,
        };
        if (_colorBoards.TryGetValue(target, out var old))
        {
            old.Stop(this);
            _colorBoards.Remove(target);
        }
        setBase(to);
        if (!animate || from == to) return;
        var animation = new ColorAnimationUsingKeyFrames
        {
            FillBehavior = FillBehavior.Stop,
        };
        animation.KeyFrames.Add(new LinearColorKeyFrame(
            from, KeyTime.FromTimeSpan(TimeSpan.Zero)));
        if (glow)
        {
            // Android setGlow sets no interpolator on its 400ms
            // ValueAnimator, so the platform default
            // AccelerateDecelerateInterpolator runs the fade:
            // cos((x + 1) * pi) / 2 + 0.5, sampled every 20ms.
            for (var i = 1; i <= 20; i++)
            {
                var p = i / 20.0;
                var t = Math.Cos((p + 1) * Math.PI) / 2 + 0.5;
                animation.KeyFrames.Add(new LinearColorKeyFrame(
                    Lerp(from, to, t),
                    KeyTime.FromTimeSpan(
                        TimeSpan.FromMilliseconds(400 * p))));
            }
        }
        else
        {
            // Emphasized cubic-bezier(0.2, 0, 0, 1) as an exact
            // key spline, the Android 250ms color cross-fade.
            animation.KeyFrames.Add(new SplineColorKeyFrame(
                to, KeyTime.FromTimeSpan(
                    TimeSpan.FromMilliseconds(250)),
                new KeySpline(0.2, 0, 0, 1)));
        }
        var board = new Storyboard();
        Storyboard.SetTarget(animation, target);
        Storyboard.SetTargetProperty(animation, new PropertyPath(path));
        board.Children.Add(animation);
        _colorBoards[target] = board;
        board.Begin(this, true);
    }

    // ------------------------------------------------ pose and motion
    private void ApplyMirrors()
    {
        var mirror = Rtl ? -1 : 1;
        _orbitMirror.ScaleX = mirror;
        _fieldMirror.ScaleX = mirror;
        if (_fieldB.Transform is TransformGroup group &&
            group.Children[1] is ScaleTransform second)
            second.ScaleX = mirror;
    }

    // Static pose first (the values every storyboard reverts
    // to), then the independent motion storyboard for the
    // connecting orbit or connected heartbeat. Reduced motion
    // and the quiet states never start a board.
    private void ApplyPoseAndMotion()
    {
        StopMotion();
        var reduced = ReducedMotion;
        _breath.ScaleX = 1;
        _breath.ScaleY = 1;
        _orbitRotate.Angle = 0;
        _orbit.Opacity =
            State == ConnectionState.Connecting ? 1 : 0;
        _pulseScale.ScaleX = 1.04;
        _pulseScale.ScaleY = 1.04;
        _pulse.Opacity = State == ConnectionState.Connected
            ? reduced ? 0.85 : 0.30 : 0;
        _burst.Opacity = 0;
        _halo.Opacity = State switch
        {
            ConnectionState.Connecting => 16 / 255.0,
            ConnectionState.Connected => 26 / 255.0,
            ConnectionState.Jammed or ConnectionState.Error =>
                30 / 255.0,
            _ => 0,
        };
        _glyph.Opacity = State switch
        {
            ConnectionState.Connecting => 205 / 255.0,
            ConnectionState.Connected => 220 / 255.0,
            _ => 1,
        };
        _fieldGroup.Opacity = !ExpandedField ? 0 : State switch
        {
            ConnectionState.Connecting => 0.65,
            ConnectionState.Connected => 0.55,
            ConnectionState.Jammed or ConnectionState.Error => 0.4,
            _ => 0.35,
        };
        if (reduced || !IsVisible ||
            State is not (ConnectionState.Connecting or
                ConnectionState.Connected))
        {
            PauseField();
            return;
        }
        _activeMotion = State == ConnectionState.Connecting
            ? _connectingBoard ??= BuildConnectingBoard()
            : _connectedBoard ??= BuildConnectedBoard();
        _activeMotion.Begin(this, true);
        ResumeField();
    }

    private void StopMotion()
    {
        _activeMotion?.Stop(this);
        _activeMotion = null;
        _burstBoard?.Stop(this);
    }

    private void StartBurst()
    {
        _burstBoard ??= BuildBurstBoard();
        _burstBoard.Stop(this);
        _burstBoard.Begin(this, true);
    }

    // The landscape field counter-rotation runs on its own long
    // clocks, paused rather than stopped outside the motion
    // states so the rings never snap back to zero.
    private void ResumeField()
    {
        if (!ExpandedField)
        {
            PauseField();
            return;
        }
        _fieldBoard ??= BuildFieldBoard();
        if (!_fieldBegun)
        {
            _fieldBoard.Begin(this, true);
            _fieldBegun = true;
        }
        else
        {
            _fieldBoard.Resume(this);
        }
    }

    private void PauseField()
    {
        if (_fieldBegun) _fieldBoard?.Pause(this);
    }

    private void StopField()
    {
        if (_fieldBegun) _fieldBoard?.Stop(this);
        _fieldBegun = false;
        _fieldRotateA.Angle = 0;
        _fieldRotateB.Angle = 0;
    }

    // Sampled keyframes: the exact Android envelope at 400
    // steps per cycle, linear between 6.5ms samples, which the
    // compositor interpolates at display refresh. Built once
    // per board and reused for the life of the hero.
    private static DoubleAnimationUsingKeyFrames Sampled(
        double seconds, Func<double, double> value, bool repeat)
    {
        var animation = new DoubleAnimationUsingKeyFrames
        {
            Duration = TimeSpan.FromSeconds(seconds),
            FillBehavior = FillBehavior.Stop,
        };
        if (repeat) animation.RepeatBehavior = RepeatBehavior.Forever;
        const int steps = 400;
        for (var i = 0; i <= steps; i++)
        {
            var f = i / (double)steps;
            animation.KeyFrames.Add(new LinearDoubleKeyFrame(
                value(f),
                KeyTime.FromTimeSpan(
                    TimeSpan.FromSeconds(seconds * f))));
        }
        return animation;
    }

    private static void Add(
        Storyboard board, Timeline animation,
        DependencyObject target, string path)
    {
        Storyboard.SetTarget(animation, target);
        Storyboard.SetTargetProperty(animation, new PropertyPath(path));
        board.Children.Add(animation);
    }

    private Storyboard BuildConnectingBoard()
    {
        var board = new Storyboard();
        static double Pulse(double f) =>
            (1 - Math.Cos(f * 2 * Math.PI)) / 2;
        var orbit = new DoubleAnimation(0, 360,
            TimeSpan.FromSeconds(2.4))
        {
            RepeatBehavior = RepeatBehavior.Forever,
            FillBehavior = FillBehavior.Stop,
        };
        Add(board, orbit, _orbitRotate, "(RotateTransform.Angle)");
        foreach (var path in new[]
                 { "(ScaleTransform.ScaleX)", "(ScaleTransform.ScaleY)" })
            Add(board, Sampled(2.4, f => 1 + 0.020 * Pulse(f), true),
                _breath, path);
        Add(board, Sampled(2.4,
                f => (16 + 30 * Pulse(f)) / 255, true),
            _halo, "(Visual.Opacity)");
        Add(board, Sampled(2.4,
                f => (205 + 50 * Pulse(f)) / 255, true),
            _glyph, "(Visual.Opacity)");
        Add(board, Sampled(2.4, f => 0.65 + 0.25 * Pulse(f), true),
            _fieldGroup, "(Visual.Opacity)");
        return board;
    }

    private Storyboard BuildConnectedBoard()
    {
        var board = new Storyboard();
        foreach (var path in new[]
                 { "(ScaleTransform.ScaleX)", "(ScaleTransform.ScaleY)" })
        {
            Add(board, Sampled(2.6,
                    f => 1 + 0.028 * Heartbeat(f), true),
                _breath, path);
            Add(board, Sampled(2.6, f => PulseRingAt(f).Scale, true),
                _pulseScale, path);
        }
        Add(board, Sampled(2.6,
                f => (26 + 42 * Heartbeat(f)) / 255, true),
            _halo, "(Visual.Opacity)");
        Add(board, Sampled(2.6,
                f => (220 + 35 * Heartbeat(f)) / 255, true),
            _glyph, "(Visual.Opacity)");
        Add(board, Sampled(2.6, f => PulseRingAt(f).Alpha, true),
            _pulse, "(Visual.Opacity)");
        Add(board, Sampled(2.6,
                f => 0.55 + 0.35 * Heartbeat(f), true),
            _fieldGroup, "(Visual.Opacity)");
        return board;
    }

    private Storyboard BuildBurstBoard()
    {
        var board = new Storyboard();
        foreach (var path in new[]
                 { "(ScaleTransform.ScaleX)", "(ScaleTransform.ScaleY)" })
            Add(board, Sampled(0.9, t => BurstAt(t).Scale, false),
                _burstScale, path);
        Add(board, Sampled(0.9, t => BurstAt(t).Alpha, false),
            _burst, "(Visual.Opacity)");
        return board;
    }

    private Storyboard BuildFieldBoard()
    {
        var board = new Storyboard();
        // Slow counter-rotation: one turn in 48s one way, 64s
        // the other, so the ring pattern never visibly repeats
        // inside a session and never competes with the orbit.
        Add(board, new DoubleAnimation(0, 360,
                TimeSpan.FromSeconds(48))
            {
                RepeatBehavior = RepeatBehavior.Forever,
                FillBehavior = FillBehavior.Stop,
            }, _fieldRotateA, "(RotateTransform.Angle)");
        Add(board, new DoubleAnimation(0, -360,
                TimeSpan.FromSeconds(64))
            {
                RepeatBehavior = RepeatBehavior.Forever,
                FillBehavior = FillBehavior.Stop,
            }, _fieldRotateB, "(RotateTransform.Angle)");
        return board;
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
    internal static (double Scale, double Alpha) PulseRingAt(double f)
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
    internal static (double Scale, double Alpha) BurstAt(double t)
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

    // ------------------------------------------------ drawing
    // Geometry in Android units: size capped at 240, unit is
    // size / 184, halo and disc radii as HeroKeyView.
    private (double Size, double Unit, Point Center,
        double HaloR, double DiscR) Geometry()
    {
        var size = Math.Min(Math.Min(ActualWidth, ActualHeight), 240);
        var unit = size / 184;
        var center = new Point(ActualWidth / 2, ActualHeight / 2);
        var haloR = size / 2 - unit;
        return (size, unit, center, haloR, haloR - 12 * unit);
    }

    private static Pen RoundPen(Brush brush, double thickness) => new(
        brush, thickness)
    {
        StartLineCap = PenLineCap.Round,
        EndLineCap = PenLineCap.Round,
        LineJoin = PenLineJoin.Round,
    };

    // Arc segment in Android canvas angles: 0 at three o'clock,
    // positive clockwise, negative sweep travels the other way.
    private static StreamGeometry Arc(
        Point center, double radius, double startDegrees,
        double sweepDegrees)
    {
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
        return geo;
    }

    private void SetCenters(Point center)
    {
        foreach (var transform in new[]
                 {
                     _breath, _press, _pulseScale, _burstScale,
                     _orbitMirror, _fieldMirror,
                 })
        {
            transform.CenterX = center.X;
            transform.CenterY = center.Y;
        }
        _orbitRotate.CenterX = center.X;
        _orbitRotate.CenterY = center.Y;
        _fieldRotateA.CenterX = center.X;
        _fieldRotateA.CenterY = center.Y;
        _fieldRotateB.CenterX = center.X;
        _fieldRotateB.CenterY = center.Y;
        if (_fieldB.Transform is TransformGroup group &&
            group.Children[1] is ScaleTransform second)
        {
            second.CenterX = center.X;
            second.CenterY = center.Y;
        }
    }

    // Every layer redrawn once. Called on size, state, label
    // and language changes only, never per animation frame.
    private void RedrawAll()
    {
        var (size, unit, center, haloR, discR) = Geometry();
        SetCenters(center);
        using (var dc = _back.RenderOpen())
        {
            // Transparent fill over the full element so the
            // square corners hit-test; InsideSquare gates dip
            // and toggle to the centered square.
            dc.DrawRectangle(Brushes.Transparent, null,
                new Rect(0, 0, ActualWidth, ActualHeight));
            if (size > 0)
            {
                // State glow wash behind everything: diameter
                // size * 340 / 184, center lifted 0.06 * size.
                var glowR = size * 170 / 184;
                dc.DrawEllipse(_glowBrush, null,
                    new Point(center.X, center.Y - 0.06 * size),
                    glowR, glowR);
                // Flat shadow argb(46, 2, 6, 17), disc radius,
                // offset 3 units down, outside the disc scale.
                dc.DrawEllipse(ShadowBrush, null,
                    new Point(center.X, center.Y + 3 * unit),
                    discR, discR);
            }
        }
        DrawField(center, haloR);
        using (var dc = _halo.RenderOpen())
        {
            if (size > 0)
                dc.DrawEllipse(_haloBrush, null, center, haloR, haloR);
        }
        // Pulse and burst rings share the base geometry, disc
        // radius plus 3 units, stroke 3 units; their scale
        // transforms carry the Android keyframe scales, which
        // also scale the stroke exactly as the old redraw did.
        foreach (var visual in new[] { _pulse, _burst })
            using (var dc = visual.RenderOpen())
            {
                if (size > 0)
                    dc.DrawEllipse(null,
                        RoundPen(_pulseBrush, 3 * unit), center,
                        discR + 3 * unit, discR + 3 * unit);
            }
        using (var dc = _orbit.RenderOpen())
        {
            if (size > 0)
            {
                // Three arcs at discR + 6.6 units, lengths and
                // alphas 105/255, 62/170, 38/110 at offsets 0,
                // 150, 248 from the top. The rotate transform
                // carries the orbit; RTL mirrors it.
                var arcR = discR + 6.6 * unit;
                for (var i = 0; i < OrbitArcs.Length; i++)
                    dc.DrawGeometry(null,
                        RoundPen(_orbitBrushes[i], 3.2 * unit),
                        Arc(center, arcR,
                            -90 + OrbitArcs[i].Offset,
                            OrbitArcs[i].Length));
            }
        }
        DrawFocus();
        using (var dc = _disc.RenderOpen())
        {
            if (size <= 0) return;
            // Disc fill is Primary in every state,
            // PrimaryPressed while pressed, vertical gradient
            // lightened x1.08 on top.
            dc.DrawEllipse(_discBrush, null, center, discR, discR);
            // Edge ring inside the disc edge: Off hairline 1.5
            // units of OutlineVariant, Failed and Jammed 3
            // units of Error, Connected 3 units of Primary,
            // Connecting none.
            switch (State)
            {
                case ConnectionState.Disconnected:
                    dc.DrawEllipse(null,
                        RoundPen(_edgeBrush, 1.5 * unit), center,
                        discR - 0.75 * unit, discR - 0.75 * unit);
                    break;
                case ConnectionState.Connected:
                case ConnectionState.Jammed:
                case ConnectionState.Error:
                    dc.DrawEllipse(null,
                        RoundPen(_edgeBrush, 3 * unit), center,
                        discR - 1.5 * unit, discR - 1.5 * unit);
                    break;
            }
        }
        DrawGlyph();
    }

    private void DrawFocus()
    {
        var (size, unit, center, haloR, _) = Geometry();
        using var dc = _focus.RenderOpen();
        if (size > 0 && IsKeyboardFocused)
            dc.DrawEllipse(null, RoundPen(_focusBrush, 2.5 * unit),
                center, haloR - 1.25 * unit, haloR - 1.25 * unit);
    }

    private void DrawGlyph()
    {
        var (size, unit, center, _, discR) = Geometry();
        using var dc = _glyph.RenderOpen();
        if (size <= 0) return;
        // Power glyph in OnPrimary: arc radius 29 units, stroke
        // 3.5 units, center 15 units above disc center, start
        // -38 degrees sweeping 256, stem through the gap. The
        // glyph visual opacity carries the pulse alpha.
        var glyphPen = RoundPen(_glyphBrush, 3.5 * unit);
        var glyphCenter = new Point(center.X, center.Y - 15 * unit);
        dc.DrawGeometry(null, glyphPen,
            Arc(glyphCenter, 27.25 * unit, -38, 256));
        var stemR = 29 * unit - 3.5 * unit / 2;
        dc.DrawLine(glyphPen,
            new Point(center.X,
                glyphCenter.Y - stemR - 3.5 * unit * 0.4),
            new Point(center.X, glyphCenter.Y + stemR * 0.15));
        // Label 22 units bold in OnPrimary inside the disc,
        // baseline one label height under the glyph arc bottom.
        if (Label.Length > 0)
        {
            var dpi = VisualTreeHelper.GetDpi(this).PixelsPerDip;
            var text = new FormattedText(Label,
                System.Globalization.CultureInfo.CurrentUICulture,
                Rtl ? FlowDirection.RightToLeft
                    : FlowDirection.LeftToRight,
                new Typeface(FontFamily, FontStyles.Normal,
                    FontWeights.Bold, FontStretches.Normal),
                22 * unit, _glyphBrush, dpi)
            {
                // RTL FormattedText origin is not its left edge;
                // centered alignment in a fixed box keeps the
                // label centered in both languages.
                TextAlignment = TextAlignment.Center,
                MaxTextWidth = discR * 2,
            };
            var baseline = glyphCenter.Y + 29 * unit + 22 * unit;
            dc.DrawText(text, new Point(
                center.X - discR, baseline - text.Baseline));
        }
    }

    // Landscape field: four concentric rings at growing
    // diameters filling the space around the disc, broken into
    // arc segments with gaps, radial ticks on the outer ring
    // and satellite dots riding the rings. Two layers
    // counter-rotate; geometry is drawn once per size.
    private void DrawField(Point center, double haloR)
    {
        var fieldR = Math.Min(ActualWidth, ActualHeight) / 2 - 6;
        // Ring radii as fractions of the available field, kept
        // clear of the halo; on a short landscape window only
        // the outer rings fit and the rest simply do not draw.
        var radii = new[] { 0.68, 0.80, 0.91, 0.985 }
            .Select(f => fieldR * f)
            .Where(r => ExpandedField && r > haloR + 10)
            .ToArray();
        var brushes = new[]
        {
            _fieldRingBrush, _fieldPrimaryBrush,
            _fieldSecondaryBrush, _fieldOutlineBrush,
        };
        // Arc segment patterns per ring: start and sweep in
        // degrees, staggered so gaps never line up radially.
        var patterns = new[]
        {
            new[] { (0.0, 120.0), (150.0, 70.0), (250.0, 80.0) },
            new[] { (40.0, 90.0), (170.0, 130.0), (330.0, 20.0) },
            new[] { (10.0, 60.0), (110.0, 45.0), (200.0, 95.0),
                    (325.0, 25.0) },
            new[] { (70.0, 150.0), (260.0, 60.0) },
        };
        for (var layer = 0; layer < 2; layer++)
        {
            var visual = layer == 0 ? _fieldA : _fieldB;
            using var dc = visual.RenderOpen();
            for (var i = layer; i < radii.Length; i += 2)
            {
                var radius = radii[i];
                var stroke = Math.Max(1, fieldR / 90) *
                    (i == 0 ? 1.6 : 1);
                // Hairline full circle under the arcs, then the
                // brighter segments on top.
                dc.DrawEllipse(null,
                    RoundPen(_fieldOutlineBrush, 1), center,
                    radius, radius);
                foreach (var (start, sweep) in patterns[i])
                    dc.DrawGeometry(null,
                        RoundPen(brushes[i], stroke),
                        Arc(center, radius, start, sweep));
                // Satellite dots on the ring, riding the layer
                // rotation like beads on a wire.
                for (var d = 0; d < 3; d++)
                {
                    var angle = (i * 70 + d * 130) * Math.PI / 180;
                    dc.DrawEllipse(brushes[i], null,
                        new Point(
                            center.X + Math.Cos(angle) * radius,
                            center.Y + Math.Sin(angle) * radius),
                        stroke * 1.7, stroke * 1.7);
                }
            }
            // Radial ticks inside the outer ring, longer every
            // quarter turn, on the counter-rotating layer.
            if (layer == 1 && radii.Length > 0)
            {
                var outer = radii[^1];
                var tickPen = RoundPen(_fieldOutlineBrush, 1.2);
                for (var tick = 0; tick < 48; tick++)
                {
                    var angle = tick * 7.5 * Math.PI / 180;
                    var length = tick % 12 == 0 ? 14
                        : tick % 4 == 0 ? 9 : 5;
                    dc.DrawLine(tickPen,
                        new Point(
                            center.X + Math.Cos(angle) *
                                (outer - length),
                            center.Y + Math.Sin(angle) *
                                (outer - length)),
                        new Point(
                            center.X + Math.Cos(angle) * outer,
                            center.Y + Math.Sin(angle) * outer));
                }
            }
        }
    }
}
