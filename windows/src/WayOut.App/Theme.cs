// SPDX-License-Identifier: AGPL-3.0-only
// Ported from Android DesignTokens.kt: Obsidian dark, Daylight light,
// AMOLED pure black, seven accents generated on the same HSL lightness
// ladder, semantic roles only, view code never reads raw hex.
// Named adaptation: the Material You accent becomes the Windows accent
// color (DWM registry value), per plan section 7. Contrast pairs were
// verified numerically on Android for the same ladder values.
// Windows High Contrast overrides every accent: the palette is
// built from the system colors the user picked, because painting
// Obsidian over a high-contrast desktop defeats the setting.
using System.Windows;
using System.Windows.Media;
using Microsoft.Win32;

namespace WayOut.App;

// Named AppThemeMode, not ThemeMode: WPF Application and Window
// carry a ThemeMode property (evaluation-only API, WPF0001), and
// inside the App class the bare name binds to that property, not
// this enum (CI 237: CS0236, CS0176, CS1503). Our palette road
// never touches the WPF property. Settings.ThemeMode stays the
// persisted string; only the enum carries the prefix.
public enum AppThemeMode { System, Light, Dark }
public enum Accent { Default, Ocean, Violet, Sunset, Forest, Rose, Arctic, Amber, WindowsAccent }

public sealed record Palette(
    Color Primary, Color OnPrimary, Color PrimaryContainer, Color OnPrimaryContainer,
    Color Secondary, Color OnSecondary, Color SecondaryContainer, Color OnSecondaryContainer,
    Color Tertiary, Color OnTertiary, Color TertiaryContainer, Color OnTertiaryContainer,
    Color Surface, Color SurfaceContainerLow, Color SurfaceContainer, Color SurfaceContainerHigh,
    Color OnSurface, Color OnSurfaceVariant, Color Outline, Color OutlineVariant,
    Color Error, Color OnError, Color ErrorContainer, Color OnErrorContainer, bool Dark)
{
    public Color Connected => Primary;
    public Color PrimaryPressed => Blend(Primary, OnPrimary, 0.12);
    public Color SecondaryPressed =>
        Blend(SecondaryContainer, OnSecondaryContainer, 0.12);
    public Color Scrim => Colors.Black;
    private static Color Blend(Color b, Color o, double a) => Color.FromRgb(
        (byte)Math.Round(b.R*(1-a)+o.R*a), (byte)Math.Round(b.G*(1-a)+o.G*a),
        (byte)Math.Round(b.B*(1-a)+o.B*a));
}

public static class Theme
{
    private static Color C(uint argb) => Color.FromArgb(
        (byte)(argb >> 24), (byte)(argb >> 16), (byte)(argb >> 8), (byte)argb);

    private static Color Blend(Color baseColor, Color over, double alpha) => Color.FromRgb(
        (byte)Math.Round(baseColor.R * (1 - alpha) + over.R * alpha),
        (byte)Math.Round(baseColor.G * (1 - alpha) + over.G * alpha),
        (byte)Math.Round(baseColor.B * (1 - alpha) + over.B * alpha));

    public static bool IsDark(AppThemeMode mode, bool systemDark) => mode switch
    {
        AppThemeMode.Light => false,
        AppThemeMode.Dark => true,
        _ => systemDark,
    };

    // Windows system theme road: AppsUseLightTheme under Personalize.
    public static bool SystemDark()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(
                @"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize");
            return key?.GetValue("AppsUseLightTheme") is int v && v == 0;
        }
        catch { return true; }
    }

    // Deterministic palettes are cached: settings rows resolve
    // every accent on each rebuild, and the ladder math plus
    // registry read per row was pure repetition. The key space
    // is bounded by the enums (mode x pureBlack x accent x
    // dark). WindowsAccent bypasses the cache because its
    // input is the live DWM value; High Contrast bypasses it
    // because system colors change under it.
    private static readonly Dictionary<
        (AppThemeMode, bool, Accent, bool), Palette> Cache = new();
    private static readonly object CacheLock = new();

    public static Palette Resolve(AppThemeMode mode, bool pureBlack, Accent accent)
    {
        if (SystemParameters.HighContrast)
            return HighContrastPalette();
        var dark = mode == AppThemeMode.System
            ? SystemDark() : IsDark(mode, false);
        if (accent == Accent.WindowsAccent)
            return WindowsAccentPalette(dark, pureBlack);
        var key = (mode, pureBlack, accent, dark);
        lock (CacheLock)
        {
            if (Cache.TryGetValue(key, out var cached)) return cached;
            var palette = accent == Accent.Default
                ? !dark ? Daylight() : pureBlack ? Amoled() : Obsidian()
                : AccentPalette(accent, dark, pureBlack);
            Cache[key] = palette;
            return palette;
        }
    }

    // System-color palette: Highlight/HighlightText is the one
    // guaranteed readable accent pair, Window/WindowText the
    // surface pair, GrayText only for hairlines. Error keeps a
    // red readable on both black and white high-contrast
    // grounds; Windows offers no system error color.
    private static Palette HighContrastPalette()
    {
        var window = SystemColors.WindowColor;
        var text = SystemColors.WindowTextColor;
        var highlight = SystemColors.HighlightColor;
        var onHighlight = SystemColors.HighlightTextColor;
        var dark = 0.2126 * window.R + 0.7152 * window.G +
            0.0722 * window.B < 128;
        return Make(
            highlight, onHighlight, highlight, onHighlight,
            highlight, onHighlight, window, text,
            highlight, onHighlight, window, text,
            window, window, window, window,
            text, text, text, SystemColors.GrayTextColor,
            dark, dark ? C(0xFFFF6B81) : C(0xFFB00020));
    }

    private static Palette Make(
        Color primary, Color onPrimary, Color primaryContainer, Color onPrimaryContainer,
        Color secondary, Color onSecondary, Color secondaryContainer, Color onSecondaryContainer,
        Color tertiary, Color onTertiary, Color tertiaryContainer, Color onTertiaryContainer,
        Color surface, Color low, Color container, Color high,
        Color onSurface, Color onVariant, Color outline, Color outlineVariant, bool dark, Color error) =>
        new(primary, onPrimary, primaryContainer, onPrimaryContainer,
            secondary, onSecondary, secondaryContainer, onSecondaryContainer,
            tertiary, onTertiary, tertiaryContainer, onTertiaryContainer,
            surface, low, container, high, onSurface, onVariant, outline, outlineVariant,
            error, dark ? C(0xFF690005) : Colors.White,
            dark ? C(0xFF93000A) : C(0xFFF9DEDC), dark ? C(0xFFFFDAD6) : C(0xFF410E0B), dark);

    // Exact Android obsidianPalette values.
    private static Palette Obsidian() => Make(
        C(0xFF10E59B), C(0xFF04140D), Blend(C(0xFF131926), C(0xFF10E59B), 0.12), C(0xFF10E59B),
        C(0xFF38BDF8), C(0xFF04121F), C(0xFF1B2436), C(0xFFF1F5F9),
        C(0xFFA78BFA), C(0xFF150A2E), Blend(C(0xFF1B2436), C(0xFFA78BFA), 0.16), C(0xFFA78BFA),
        C(0xFF0B0F17), C(0xFF0F141F), C(0xFF131926), C(0xFF1B2436),
        C(0xFFF1F5F9), C(0xFF94A3B8), C(0xFF475569), C(0xFF253247), true, C(0xFFF43F5E));

    // Exact Android daylightPalette values.
    private static Palette Daylight() => Make(
        C(0xFF059669), Colors.White, Blend(Colors.White, C(0xFF059669), 0.12), C(0xFF047857),
        C(0xFF0284C7), Colors.White, C(0xFFE9EFF6), C(0xFF0F172A),
        C(0xFF7C3AED), Colors.White, Blend(C(0xFFE9EFF6), C(0xFF7C3AED), 0.16), C(0xFF7C3AED),
        C(0xFFF3F6FA), Colors.White, Colors.White, C(0xFFE9EFF6),
        C(0xFF0F172A), C(0xFF475569), C(0xFF94A3B8), C(0xFFD5E0EC), false, C(0xFFDC2626));

    // Exact Android amoledPalette values.
    private static Palette Amoled() => Make(
        C(0xFF00FFA6), C(0xFF04140D), Blend(Colors.Black, C(0xFF00FFA6), 0.12), C(0xFF00FFA6),
        C(0xFF38BDF8), C(0xFF04121F), C(0xFF0B0F16), Colors.White,
        C(0xFFC4B5FD), C(0xFF150A2E), Blend(C(0xFF0B0F16), C(0xFFC4B5FD), 0.16), C(0xFFC4B5FD),
        Colors.Black, Colors.Black, Colors.Black, C(0xFF0B0F16),
        Colors.White, C(0xFFB4C5D8), C(0xFF52667C), C(0xFF1E2A3D), true, C(0xFFFF4D6D));

    // Android accent hue triples, copied verbatim.
    private static (double ph, double ps, double sh, double ss, double th, double ts, double nh)
        Hues(Accent a) => a switch
    {
        Accent.Ocean => (190, 90, 215, 80, 160, 75, 210),
        Accent.Violet => (265, 85, 320, 75, 210, 85, 260),
        Accent.Sunset => (18, 90, 350, 80, 42, 95, 25),
        Accent.Forest => (140, 70, 95, 60, 175, 70, 145),
        Accent.Rose => (340, 80, 285, 65, 15, 85, 335),
        Accent.Arctic => (212, 90, 185, 85, 250, 75, 215),
        Accent.Amber => (42, 95, 18, 90, 75, 65, 40),
        _ => (160, 87, 199, 89, 258, 90, 222),
    };

    private static Color Hsl(double hue, double sat, double light)
    {
        var h = ((hue % 360) + 360) % 360 / 60;
        var s = sat / 100; var l = light / 100;
        var c = (1 - Math.Abs(2 * l - 1)) * s;
        var x = c * (1 - Math.Abs(h % 2 - 1));
        var m = l - c / 2;
        var (r, g, b) = h switch
        {
            < 1 => (c, x, 0.0), < 2 => (x, c, 0.0), < 3 => (0.0, c, x),
            < 4 => (0.0, x, c), < 5 => (x, 0.0, c), _ => (c, 0.0, x),
        };
        return Color.FromRgb((byte)Math.Round((r + m) * 255),
            (byte)Math.Round((g + m) * 255), (byte)Math.Round((b + m) * 255));
    }

    // Android accentPalette lightness ladder, copied verbatim.
    private static Palette AccentPalette(Accent accent, bool dark, bool pureBlack)
    {
        var (ph, ps, sh, ss, th, ts, nh) = Hues(accent);
        return AccentPalette(new AccentHues(ph, ps, sh, ss, th, ts, nh), dark, pureBlack);
    }

    private static Palette AccentPalette(AccentHues hues, bool dark, bool pureBlack)
    {
        var (ph, ps, sh, ss, th, ts, nh) =
            (hues.Ph, hues.Ps, hues.Sh, hues.Ss, hues.Th, hues.Ts, hues.Nh);
        if (!dark)
        {
            var surface = Hsl(nh, 45, 96.5); var high = Hsl(nh, 40, 92);
            var primary = Hsl(ph, ps, 27); var secondary = Hsl(sh, ss, 28); var tertiary = Hsl(th, ts, 28);
            return Make(primary, Colors.White, Blend(Colors.White, primary, 0.12), Hsl(ph, ps, 22),
                secondary, Colors.White, Blend(high, secondary, 0.14), Hsl(sh, ss, 21),
                tertiary, Colors.White, Blend(high, tertiary, 0.14), Hsl(th, ts, 21),
                surface, Hsl(nh, 60, 99), Colors.White, high,
                Hsl(nh, 45, 10), Hsl(nh, 25, 34), Hsl(nh, 20, 58), Hsl(nh, 35, 87),
                false, C(0xFFDC2626));
        }
        var surf = pureBlack ? Colors.Black : Hsl(nh, 35, 6.5);
        var cont = pureBlack ? Colors.Black : Hsl(nh, 32, 11.5);
        var hi = Hsl(nh, 32, pureBlack ? 7 : 15);
        var p = Hsl(ph, ps, 70); var sec = Hsl(sh, ss, 68); var ter = Hsl(th, ts, 70);
        return Make(p, Hsl(ph, 70, 7), Blend(cont, p, 0.16), Hsl(ph, ps, 76),
            sec, Hsl(sh, 70, 7), Blend(hi, sec, 0.16), Hsl(sh, ss, 78),
            ter, Hsl(th, 70, 7), Blend(hi, ter, 0.16), Hsl(th, ts, 80),
            surf, pureBlack ? Colors.Black : Hsl(nh, 34, 9), cont, hi,
            pureBlack ? Colors.White : Hsl(nh, 40, 96), Hsl(nh, 22, pureBlack ? 68 : 65),
            Hsl(nh, 18, 42), Hsl(nh, 30, 20), true, pureBlack ? C(0xFFFF4D6D) : C(0xFFF43F5E));
    }

    // Named adaptation: Windows accent replaces Material You. The
    // accent hue and saturation drive the full Android accent
    // ladder, secondary and tertiary stepped like Material You
    // tonal palettes, so every role recolors and onPrimary keeps
    // contrast instead of one sprayed primary over Obsidian.
    private static Palette WindowsAccentPalette(bool dark, bool pureBlack)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\DWM");
            if (key?.GetValue("AccentColor") is int abgr)
            {
                var accent = Color.FromRgb((byte)abgr, (byte)(abgr >> 8), (byte)(abgr >> 16));
                var (hue, sat) = HueSat(accent);
                var custom = new AccentHues(hue, Math.Clamp(sat, 35, 95),
                    hue + 32, Math.Clamp(sat * 0.55, 25, 70),
                    hue + 72, Math.Clamp(sat * 0.75, 30, 85), hue);
                return AccentPalette(custom, dark, pureBlack);
            }
        }
        catch { /* fall through to default */ }
        return dark ? (pureBlack ? Amoled() : Obsidian()) : Daylight();
    }

    private readonly record struct AccentHues(
        double Ph, double Ps, double Sh, double Ss, double Th, double Ts, double Nh);

    private static (double Hue, double Sat) HueSat(Color c)
    {
        double r = c.R / 255.0, g = c.G / 255.0, b = c.B / 255.0;
        var max = Math.Max(r, Math.Max(g, b));
        var min = Math.Min(r, Math.Min(g, b));
        var d = max - min;
        var light = (max + min) / 2;
        var sat = d == 0 ? 0 : d / (1 - Math.Abs(2 * light - 1)) * 100;
        var hue = d == 0 ? 160
            : max == r ? 60 * (((g - b) / d) % 6)
            : max == g ? 60 * ((b - r) / d + 2)
            : 60 * ((r - g) / d + 4);
        return ((hue + 360) % 360, sat);
    }

    private static ResourceDictionary? _appliedTo;
    private static Palette? _appliedPalette;

    // Every surface themed from one resolution: brushes land in the
    // application resource dictionary, XAML reads roles only.
    public static void Apply(ResourceDictionary resources, Palette p)
    {
        (string Name, Color Color)[] roles =
        {
            ("Primary", p.Primary), ("OnPrimary", p.OnPrimary),
            ("PrimaryContainer", p.PrimaryContainer),
            ("OnPrimaryContainer", p.OnPrimaryContainer),
            ("Secondary", p.Secondary), ("OnSecondary", p.OnSecondary),
            ("SecondaryContainer", p.SecondaryContainer),
            ("OnSecondaryContainer", p.OnSecondaryContainer),
            ("Tertiary", p.Tertiary), ("OnTertiary", p.OnTertiary),
            ("TertiaryContainer", p.TertiaryContainer),
            ("OnTertiaryContainer", p.OnTertiaryContainer),
            ("Surface", p.Surface),
            ("SurfaceContainerLow", p.SurfaceContainerLow),
            ("SurfaceContainer", p.SurfaceContainer),
            ("SurfaceContainerHigh", p.SurfaceContainerHigh),
            ("OnSurface", p.OnSurface),
            ("OnSurfaceVariant", p.OnSurfaceVariant),
            ("Outline", p.Outline),
            ("OutlineVariant", p.OutlineVariant),
            ("PrimaryPressed", p.PrimaryPressed),
            ("SecondaryPressed", p.SecondaryPressed),
            ("Scrim", p.Scrim),
            ("Error", p.Error), ("OnError", p.OnError),
            ("ErrorContainer", p.ErrorContainer),
            ("OnErrorContainer", p.OnErrorContainer),
        };
        // Re-applying the same palette to the same dictionary
        // replaced all 56 entries and re-resolved every
        // DynamicResource in the window for no change. The key
        // presence check keeps a dictionary someone else
        // cleared on the full road.
        if (ReferenceEquals(_appliedTo, resources) &&
            p == _appliedPalette &&
            roles.All(role => resources.Contains(role.Name) &&
                resources.Contains(role.Name + "Color")))
            return;
        // Brush under the role name for Fill/Background/Foreground,
        // raw Color under name+"Color" for GradientStop.Color and
        // any other Color-typed property: binding a brush there
        // throws at load and the window never opens.
        foreach (var (name, color) in roles)
        {
            var brush = new SolidColorBrush(color);
            brush.Freeze();
            resources[name] = brush;
            resources[name + "Color"] = color;
        }
        _appliedTo = resources;
        _appliedPalette = p;
    }
}
