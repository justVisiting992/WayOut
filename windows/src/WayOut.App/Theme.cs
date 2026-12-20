// Ported from Android DesignTokens.kt: Obsidian dark, Daylight light,
// AMOLED pure black, seven accents generated on the same HSL lightness
// ladder, semantic roles only, view code never reads raw hex.
// Named adaptation: the Material You accent becomes the Windows accent
// color (DWM registry value), per plan section 7. Contrast pairs were
// verified numerically on Android for the same ladder values.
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
    Color Error, Color OnError, Color ErrorContainer, Color OnErrorContainer)
{
    public Color Connected => Primary;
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

    public static Palette Resolve(AppThemeMode mode, bool pureBlack, Accent accent)
    {
        var dark = IsDark(mode, SystemDark());
        return accent switch
        {
            Accent.Default => !dark ? Daylight() : pureBlack ? Amoled() : Obsidian(),
            Accent.WindowsAccent => WindowsAccentPalette(dark, pureBlack),
            _ => AccentPalette(accent, dark, pureBlack),
        };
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
            dark ? C(0xFF93000A) : C(0xFFF9DEDC), dark ? C(0xFFFFDAD6) : C(0xFF410E0B));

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

    // Named adaptation: Windows accent color replaces Material You.
    // DWM AccentColor is ABGR; unreadable value falls back to Default.
    private static Palette WindowsAccentPalette(bool dark, bool pureBlack)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\DWM");
            if (key?.GetValue("AccentColor") is int abgr)
            {
                var accent = Color.FromRgb((byte)abgr, (byte)(abgr >> 8), (byte)(abgr >> 16));
                var basePalette = dark ? (pureBlack ? Amoled() : Obsidian()) : Daylight();
                return basePalette with
                {
                    Primary = accent,
                    PrimaryContainer = Blend(basePalette.SurfaceContainer, accent, dark ? 0.16 : 0.12),
                    OnPrimaryContainer = accent,
                };
            }
        }
        catch { /* fall through to default */ }
        return dark ? (pureBlack ? Amoled() : Obsidian()) : Daylight();
    }

    // Every surface themed from one resolution: brushes land in the
    // application resource dictionary, XAML reads roles only.
    public static void Apply(System.Windows.ResourceDictionary resources, Palette p)
    {
        // Brush under the role name for Fill/Background/Foreground,
        // raw Color under name+"Color" for GradientStop.Color and
        // any other Color-typed property: binding a brush there
        // throws at load and the window never opens.
        void Set(string name, Color color)
        {
            resources[name] = new SolidColorBrush(color);
            resources[name + "Color"] = color;
        }
        Set("Primary", p.Primary); Set("OnPrimary", p.OnPrimary);
        Set("PrimaryContainer", p.PrimaryContainer); Set("OnPrimaryContainer", p.OnPrimaryContainer);
        Set("Secondary", p.Secondary); Set("OnSecondary", p.OnSecondary);
        Set("SecondaryContainer", p.SecondaryContainer); Set("OnSecondaryContainer", p.OnSecondaryContainer);
        Set("Tertiary", p.Tertiary); Set("OnTertiary", p.OnTertiary);
        Set("TertiaryContainer", p.TertiaryContainer); Set("OnTertiaryContainer", p.OnTertiaryContainer);
        Set("Surface", p.Surface); Set("SurfaceContainerLow", p.SurfaceContainerLow);
        Set("SurfaceContainer", p.SurfaceContainer); Set("SurfaceContainerHigh", p.SurfaceContainerHigh);
        Set("OnSurface", p.OnSurface); Set("OnSurfaceVariant", p.OnSurfaceVariant);
        Set("Outline", p.Outline); Set("OutlineVariant", p.OutlineVariant);
        Set("Error", p.Error); Set("OnError", p.OnError);
        Set("ErrorContainer", p.ErrorContainer); Set("OnErrorContainer", p.OnErrorContainer);
    }
}
