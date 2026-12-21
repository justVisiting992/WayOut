// SPDX-License-Identifier: AGPL-3.0-only
// Android addPressScale, copied in behavior: pointer down scales
// the whole surface to 0.98 over 100ms on the emphasized curve,
// pointer up or cancel returns to 1 over 200ms on emphasized
// decelerate, dragging outside does not release it, keyboard
// activation does not scale, and disabled system animation means
// no scale at all. WPF IsPressed cannot say any of that (it
// clears on drag-out and fires for Space), so pointer events own
// it here. The hero keeps its separate instant 0.97 dip.
using System.Runtime.CompilerServices;
using System.Windows;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;

namespace WayOut.App;

internal static class PressScale
{
    private sealed class State
    {
        public bool Pressed;
        public bool Registered;
        public ScaleTransform? Scale;
    }

    private static readonly ConditionalWeakTable<FrameworkElement, State>
        States = new();
    private static bool _registered;

    public static void EnsureRegistered()
    {
        if (_registered) return;
        _registered = true;
        EventManager.RegisterClassHandler(typeof(ButtonBase),
            UIElement.PreviewMouseLeftButtonDownEvent,
            new MouseButtonEventHandler(OnDown), true);
        EventManager.RegisterClassHandler(typeof(ButtonBase),
            UIElement.PreviewMouseLeftButtonUpEvent,
            new MouseButtonEventHandler(OnUp), true);
        EventManager.RegisterClassHandler(typeof(ButtonBase),
            UIElement.PreviewTouchDownEvent,
            new EventHandler<TouchEventArgs>(OnTouchDown), true);
        EventManager.RegisterClassHandler(typeof(ButtonBase),
            UIElement.PreviewTouchUpEvent,
            new EventHandler<TouchEventArgs>(OnTouchUp), true);
    }

    // Non-button press surfaces Android scales as rows or cards.
    public static void Register(FrameworkElement element)
    {
        EnsureRegistered();
        // Idempotent: a second Register (a rebuilt surface, a
        // repeated wire-up) must not stack duplicate handlers.
        var state = States.GetOrCreateValue(element);
        if (state.Registered) return;
        state.Registered = true;
        element.PreviewMouseLeftButtonDown += OnDown;
        element.PreviewMouseLeftButtonUp += OnUp;
        element.PreviewTouchDown += OnTouchDown;
        element.PreviewTouchUp += OnTouchUp;
        element.LostMouseCapture += OnLostCapture;
        element.LostTouchCapture += OnLostTouchCapture;
        element.IsEnabledChanged += OnEnabledChanged;
    }

    private static void OnDown(object sender, MouseButtonEventArgs e)
    {
        // Scrollbar repeat buttons are template machinery, not
        // Android rows or cards; never scale them.
        if (sender is System.Windows.Controls.Primitives.RepeatButton)
            return;
        if (sender is FrameworkElement element &&
            !InsideButton(element, e.OriginalSource as DependencyObject))
        {
            // A non-button surface captures the pointer so the
            // release outside still lands here and the scale
            // returns, Android ACTION_UP outside the view.
            // Buttons capture on their own road.
            if (element is not ButtonBase) element.CaptureMouse();
            Press(element);
        }
    }

    // A card containing buttons scales only for its own surface;
    // the button inside carries its own press, Android child
    // touch consumption in WPF tunnel clothing.
    private static bool InsideButton(
        FrameworkElement element, DependencyObject? source)
    {
        if (element is ButtonBase) return false;
        for (var node = source; node is not null;
             node = ParentOf(node))
        {
            if (ReferenceEquals(node, element)) return false;
            if (node is ButtonBase) return true;
        }
        return false;
    }

    // OriginalSource can be a content element (a Run inside a
    // label); VisualTreeHelper.GetParent throws on those, so
    // the walk crosses to the logical tree for non-visuals.
    private static DependencyObject? ParentOf(DependencyObject node) =>
        node is Visual or System.Windows.Media.Media3D.Visual3D
            ? VisualTreeHelper.GetParent(node)
            : LogicalTreeHelper.GetParent(node);

    private static void OnUp(object sender, MouseButtonEventArgs e)
    {
        if (sender is FrameworkElement element) Release(element);
    }

    private static void OnTouchDown(object? sender, TouchEventArgs e)
    {
        if (sender is System.Windows.Controls.Primitives.RepeatButton)
            return;
        if (sender is FrameworkElement element &&
            !InsideButton(element, e.OriginalSource as DependencyObject))
        {
            if (element is not ButtonBase)
                element.CaptureTouch(e.TouchDevice);
            Press(element);
        }
    }

    private static void OnTouchUp(object? sender, TouchEventArgs e)
    {
        if (sender is FrameworkElement element) Release(element);
    }

    private static void OnLostCapture(object sender, MouseEventArgs e)
    {
        if (sender is FrameworkElement element) Release(element);
    }

    private static void OnLostTouchCapture(
        object? sender, TouchEventArgs e)
    {
        if (sender is FrameworkElement element) Release(element);
    }

    private static void OnEnabledChanged(
        object sender, DependencyPropertyChangedEventArgs e)
    {
        if (sender is FrameworkElement { IsEnabled: false } element)
            Release(element);
    }

    // Pressed, then removed or hidden before the release ever
    // arrives: without this the state stays Pressed and the
    // scale stays dipped, and the next press is swallowed by
    // the Pressed guard.
    private static void OnUnloaded(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement element) Release(element);
    }

    private static void OnVisibleChanged(
        object sender, DependencyPropertyChangedEventArgs e)
    {
        if (sender is FrameworkElement { IsVisible: false } element)
            Release(element);
    }

    private static void Press(FrameworkElement element)
    {
        if (!element.IsEnabled || !SystemParameters.ClientAreaAnimation)
            return;
        var state = States.GetOrCreateValue(element);
        if (state.Pressed) return;
        state.Pressed = true;
        element.IsEnabledChanged -= OnEnabledChanged;
        element.IsEnabledChanged += OnEnabledChanged;
        element.LostMouseCapture -= OnLostCapture;
        element.LostMouseCapture += OnLostCapture;
        element.LostTouchCapture -= OnLostTouchCapture;
        element.LostTouchCapture += OnLostTouchCapture;
        element.Unloaded -= OnUnloaded;
        element.Unloaded += OnUnloaded;
        element.IsVisibleChanged -= OnVisibleChanged;
        element.IsVisibleChanged += OnVisibleChanged;
        Animate(element, state, PressAnimation);
    }

    private static void Release(FrameworkElement element)
    {
        if (!States.TryGetValue(element, out var state) ||
            !state.Pressed)
            return;
        state.Pressed = false;
        if (!SystemParameters.ClientAreaAnimation)
        {
            state.Scale?.BeginAnimation(ScaleTransform.ScaleXProperty, null);
            state.Scale?.BeginAnimation(ScaleTransform.ScaleYProperty, null);
            if (state.Scale is { } scale)
            {
                scale.ScaleX = 1;
                scale.ScaleY = 1;
            }
            return;
        }
        Animate(element, state, ReleaseAnimation);
    }

    // Two timelines shared by every press surface, never
    // mutated after creation: no From value, so WPF starts
    // from the current interrupted scale, exactly the rapid
    // press/release road Android's view animator takes, and
    // BeginAnimation mints a fresh clock per call, so sharing
    // allocates nothing per tap. Not frozen: the easing
    // functions are custom IEasingFunction instances, and
    // freezing a timeline around one is not a proven road.
    private static readonly DoubleAnimation PressAnimation =
        new(0.98, new Duration(TimeSpan.FromMilliseconds(100)))
        { EasingFunction = Emphasized.Instance };
    private static readonly DoubleAnimation ReleaseAnimation =
        new(1, new Duration(TimeSpan.FromMilliseconds(200)))
        { EasingFunction = EmphasizedDecelerate.Instance };

    private static void Animate(
        FrameworkElement element, State state,
        DoubleAnimation animation)
    {
        var scale = EnsureScale(element, state);
        scale.BeginAnimation(ScaleTransform.ScaleXProperty, animation);
        scale.BeginAnimation(ScaleTransform.ScaleYProperty, animation);
    }

    private static ScaleTransform EnsureScale(
        FrameworkElement element, State state)
    {
        if (state.Scale is { IsFrozen: false } existing &&
            TransformContains(element.RenderTransform, existing))
            return existing;
        // A frozen transform (a shared static, a XAML resource)
        // throws on BeginAnimation and on group mutation; it is
        // wrapped or cloned, never animated in place.
        ScaleTransform scale;
        switch (element.RenderTransform)
        {
            case ScaleTransform { IsFrozen: false } single:
                scale = single;
                break;
            case TransformGroup { IsFrozen: false } group:
                scale = group.Children
                    .OfType<ScaleTransform>()
                    .FirstOrDefault(s => !s.IsFrozen)
                    ?? new ScaleTransform(1, 1);
                if (!group.Children.Contains(scale))
                    group.Children.Add(scale);
                break;
            case null:
            case var identity when identity == Transform.Identity:
                scale = new ScaleTransform(1, 1);
                element.RenderTransform = scale;
                break;
            case ScaleTransform frozen:
                scale = new ScaleTransform(frozen.ScaleX, frozen.ScaleY);
                element.RenderTransform = scale;
                break;
            case var other:
                scale = new ScaleTransform(1, 1);
                var wrapped = new TransformGroup();
                wrapped.Children.Add(other);
                wrapped.Children.Add(scale);
                element.RenderTransform = wrapped;
                break;
        }
        if (element.RenderTransformOrigin != new Point(0.5, 0.5))
            element.RenderTransformOrigin = new Point(0.5, 0.5);
        state.Scale = scale;
        return scale;
    }

    private static bool TransformContains(
        Transform? root, ScaleTransform wanted) => root switch
    {
        ScaleTransform single => ReferenceEquals(single, wanted),
        TransformGroup group => group.Children.Contains(wanted),
        _ => false,
    };

    // Android emphasized cubic Bezier (0.2, 0, 0, 1).
    private sealed class Emphasized : IEasingFunction
    {
        public static readonly Emphasized Instance = new();
        public double Ease(double t)
        {
            if (t <= 0) return 0;
            if (t >= 1) return 1;
            double lo = 0, hi = 1, u = t;
            for (var i = 0; i < 24; i++)
            {
                u = (lo + hi) / 2;
                var v = 1 - u;
                var x = 3 * v * v * u * 0.2 + u * u * u;
                if (x < t) lo = u; else hi = u;
            }
            var w = 1 - u;
            return 3 * w * u * u + u * u * u;
        }
    }

    // Android emphasized-decelerate cubic Bezier (0.05, 0.7, 0.1, 1).
    private sealed class EmphasizedDecelerate : IEasingFunction
    {
        public static readonly EmphasizedDecelerate Instance = new();
        public double Ease(double t)
        {
            if (t <= 0) return 0;
            if (t >= 1) return 1;
            double lo = 0, hi = 1, u = t;
            for (var i = 0; i < 24; i++)
            {
                u = (lo + hi) / 2;
                var x = Cubic(u, 0.05, 0.1);
                if (x < t) lo = u; else hi = u;
            }
            return Cubic(u, 0.7, 1.0);
        }

        private static double Cubic(double u, double a, double b)
        {
            var v = 1 - u;
            return 3 * v * v * u * a + 3 * v * u * u * b + u * u * u;
        }
    }
}
