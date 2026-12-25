// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import kotlin.math.roundToInt

/**
 * The design system in code, rebuilt on Material 3 (final interface
 * batch, item 4). Three layers, and view code reads only the outer two.
 *
 * Layer 1, primitives: the seed tonal tables below, hand-computed from
 * the app's green seed (#22C55E, CIELCh hue 143.8) in CIELAB, so a
 * "tone" here is a true CIE L* value and tone-pair contrast follows
 * the L* math exactly. Chroma per palette family follows M3's
 * proportions: primary carries the seed chroma (gamut-clamped per
 * tone), secondary about 45% of it, neutral 6, neutral-variant 12.
 * The error roles are M3's baseline error palette (they are not
 * wallpaper-derived on stock Android either).
 *
 * Layer 2, semantic roles: the M3 color roles. Which palette
 * fills them is themedPalette's call: the default accent is
 * the Asha-class Obsidian or Daylight theme, named accents
 * derive from their hue, and only the Material You accent
 * resolves the platform dynamic color below. The seed scheme
 * palette(dark) serves the notification, which has no accent.
 * Dynamic resolution, when selected, works two ways.

 * On API 31+ they come from the platform dynamic color palettes
 * (android.R.color.system_accent1/2 and system_neutral1/2), which is
 * Material You: the phone's own wallpaper tones. The resource suffix
 * encodes the tone: 0=100, 10=99, 50=95, 100=90, 200=80, 300=70,
 * 400=60, 500=50, 600=40, 700=30, 800=20, 900=10, 1000=0. M3's exact
 * surface tones (98/96/94/92 light, 6/12/17 dark) have no resource at
 * every step, so containers take the nearest resource tone: light
 * surface 99, containerLow 95, container 95, containerHigh 90; dark
 * surface 10, containerLow 10, container 20, containerHigh 20 (tone 20
 * stands in for 12/17 so dark cards still separate from the tone-10
 * background). Below API 31, or if a system color fails to resolve,
 * the seed tables give the same scheme from the app's own seed.
 *
 * Contrast: every text pair passes 4.5:1 in light and dark under BOTH
 * resolutions, verified numerically. Fallback (exact hex): the worst
 * pair is primary on surfaceContainer, 5.51 light / 9.66 dark; all
 * on* pairs are 6.41 or better. Dynamic (tone math, exact because
 * relative luminance is a function of L* alone): the worst pair is
 * primary on surfaceContainer, 5.70 light / 7.72 dark.
 *
 * Layer 3, component specs: M3 shape scale (cards large 16dp, sheet
 * tops extra-large 28dp, buttons full round, chips small 8dp), the M3
 * type scale, state-layer opacities, and M3 motion (emphasized
 * easings and sheet durations).
 */
// File map: primitives (seed tones), semantic Palette roles,
// Asha-class themes and ThemeMode, accent themes, dynamic
// color, component specs (space, radius, type, motion).
// Invariant: view code reads Palette roles and specs only,
// never raw hex, so light, dark, pure black, accents and
// Material You recolor every surface from one resolution.
object DesignTokens {

    // ---------------------------------------------------------- primitives

    /** Seed tonal tables: CIE L* tone -> color, from the green seed. */
    private object Seed {
        // Primary family (seed chroma, gamut-clamped).
        val P10: Int = Color.rgb(0x00, 0x22, 0x00)
        val P20: Int = Color.rgb(0x00, 0x3A, 0x12)
        val P30: Int = Color.rgb(0x00, 0x53, 0x20)
        val P40: Int = Color.rgb(0x00, 0x6E, 0x2D)
        val P80: Int = Color.rgb(0x4B, 0xE1, 0x77)
        val P90: Int = Color.rgb(0x6D, 0xFE, 0x92)
        val P100: Int = Color.rgb(0xFE, 0xFF, 0xFE)
        // Secondary family (about 45% of the seed chroma).
        val S10: Int = Color.rgb(0x00, 0x22, 0x00)
        val S30: Int = Color.rgb(0x1B, 0x51, 0x29)
        val S90: Int = Color.rgb(0xB7, 0xF0, 0xBF)
        // Neutral family (chroma 6).
        val N6: Int = Color.rgb(0x0D, 0x15, 0x0E)
        val N10: Int = Color.rgb(0x16, 0x1D, 0x17)
        val N12: Int = Color.rgb(0x1A, 0x21, 0x1B)
        val N17: Int = Color.rgb(0x24, 0x2C, 0x25)
        val N90: Int = Color.rgb(0xDB, 0xE5, 0xDC)
        val N92: Int = Color.rgb(0xE1, 0xEB, 0xE2)
        val N94: Int = Color.rgb(0xE7, 0xF0, 0xE7)
        val N96: Int = Color.rgb(0xEC, 0xF6, 0xED)
        val N98: Int = Color.rgb(0xF2, 0xFC, 0xF3)
        // Neutral-variant family (chroma 12).
        val NV30: Int = Color.rgb(0x3B, 0x4B, 0x3D)
        val NV50: Int = Color.rgb(0x6A, 0x7B, 0x6C)
        val NV60: Int = Color.rgb(0x83, 0x95, 0x85)
        val NV80: Int = Color.rgb(0xB8, 0xCB, 0xBA)
    }

    /** M3 baseline error palette, shared by both resolutions. */
    private object M3Error {
        val Light: Int = Color.rgb(0xBA, 0x1A, 0x1A)
        val OnLight: Int = Color.rgb(0xFF, 0xFF, 0xFF)
        val LightContainer: Int = Color.rgb(0xF9, 0xDE, 0xDC)
        val OnLightContainer: Int = Color.rgb(0x41, 0x0E, 0x0B)
        val Dark: Int = Color.rgb(0xFF, 0xB4, 0xAB)
        val OnDark: Int = Color.rgb(0x69, 0x00, 0x05)
        val DarkContainer: Int = Color.rgb(0x93, 0x00, 0x0A)
        val OnDarkContainer: Int = Color.rgb(0xFF, 0xDA, 0xD6)
    }

    val ScrimColor: Int = Color.BLACK

    /** M3 scrim opacity over content. */
    const val ScrimAlpha: Float = 0.32f

    /** An M3 state layer: [on] blended over [base] at [alpha] (pressed = 12%). */
    fun stateLayer(base: Int, on: Int, alpha: Float): Int = Color.rgb(
        (Color.red(base) * (1f - alpha) + Color.red(on) * alpha).roundToInt(),
        (Color.green(base) * (1f - alpha) + Color.green(on) * alpha).roundToInt(),
        (Color.blue(base) * (1f - alpha) + Color.blue(on) * alpha).roundToInt(),
    )

    object StateLayer {
        const val Hover: Float = 0.08f
        const val Pressed: Float = 0.12f
    }

    // ------------------------------------------------------- semantic roles

    class Palette(
        val primary: Int,
        val onPrimary: Int,
        /** Primary with the onPrimary state layer at pressed opacity, for pressed fills. */
        val primaryPressed: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val secondary: Int,
        val onSecondary: Int,
        val secondaryContainer: Int,
        val onSecondaryContainer: Int,
        val tertiary: Int,
        val onTertiary: Int,
        val tertiaryContainer: Int,
        val onTertiaryContainer: Int,
        val surface: Int,
        val surfaceContainerLow: Int,
        val surfaceContainer: Int,
        val surfaceContainerHigh: Int,
        val onSurface: Int,
        val onSurfaceVariant: Int,
        val outline: Int,
        val outlineVariant: Int,
        val error: Int,
        val onError: Int,
        val errorContainer: Int,
        val onErrorContainer: Int,
        val scrim: Int,
        /**
         * The connected state's color for the pulse ring, the burst,
         * the glow and the live dot: the theme's own primary, so a
         * chosen accent recolors the connected state with everything
         * else (user order 2026-12-14, after the amber theme kept a
         * green glow). Secondary and tertiary carry upload, the
         * connecting state, peak and delay, so the app reads as a
         * harmony of three hues, never unicolor.
         */
        val connectedColor: Int,
    ) {
        /** The accent gradient: primary into secondary into tertiary. */
        val gradientColors: IntArray get() = intArrayOf(primary, secondary, tertiary)

        // Aliases kept for surfaces styled before the M3 rebuild; the
        // VPN service's notification reads only these two.
        val accent: Int get() = primary
        val danger: Int get() = error
    }

    private fun paletteOf(
        primary: Int, onPrimary: Int, primaryContainer: Int, onPrimaryContainer: Int,
        secondaryContainer: Int, onSecondaryContainer: Int,
        surface: Int, surfaceContainerLow: Int, surfaceContainer: Int, surfaceContainerHigh: Int,
        onSurface: Int, onSurfaceVariant: Int, outline: Int, outlineVariant: Int,
        dark: Boolean,
        error: Int? = null,
        secondary: Int? = null,
        onSecondary: Int? = null,
        tertiary: Int? = null,
        onTertiary: Int? = null,
        tertiaryContainer: Int? = null,
        onTertiaryContainer: Int? = null,
    ): Palette = Palette(
        primary = primary,
        onPrimary = onPrimary,
        primaryPressed = stateLayer(primary, onPrimary, StateLayer.Pressed),
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondary = secondary ?: primary,
        onSecondary = onSecondary ?: onPrimary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        tertiary = tertiary ?: (secondary ?: primary),
        onTertiary = onTertiary ?: (onSecondary ?: onPrimary),
        tertiaryContainer = tertiaryContainer
            ?: stateLayer(surfaceContainerHigh, tertiary ?: (secondary ?: primary), 0.16f),
        onTertiaryContainer = onTertiaryContainer ?: (tertiary ?: (secondary ?: primary)),
        surface = surface,
        surfaceContainerLow = surfaceContainerLow,
        surfaceContainer = surfaceContainer,
        surfaceContainerHigh = surfaceContainerHigh,
        onSurface = onSurface,
        onSurfaceVariant = onSurfaceVariant,
        outline = outline,
        outlineVariant = outlineVariant,
        error = error ?: if (dark) M3Error.Dark else M3Error.Light,
        // The on-color follows the actual error fill: the
        // custom rose errors kept the M3 dark on-color and
        // read at 3.6:1 on their own fill. readableOn picks
        // the side of the fill that clears the text floor.
        onError = readableOn(
            error ?: if (dark) M3Error.Dark else M3Error.Light,
        ),
        errorContainer = if (dark) M3Error.DarkContainer else M3Error.LightContainer,
        onErrorContainer = if (dark) M3Error.OnDarkContainer else M3Error.OnLightContainer,
        scrim = ScrimColor,
        connectedColor = primary,
    )

    /** The seed scheme (API < 31, or dynamic resolution failed). M3 tone assignments. */
    fun palette(dark: Boolean): Palette = if (dark) {
        paletteOf(
            primary = Seed.P80, onPrimary = Seed.P20,
            primaryContainer = Seed.P30, onPrimaryContainer = Seed.P90,
            secondaryContainer = Seed.S30, onSecondaryContainer = Seed.S90,
            surface = Seed.N6, surfaceContainerLow = Seed.N10,
            surfaceContainer = Seed.N12, surfaceContainerHigh = Seed.N17,
            onSurface = Seed.N90, onSurfaceVariant = Seed.NV80,
            outline = Seed.NV60, outlineVariant = Seed.NV30,
            dark = true,
        )
    } else {
        paletteOf(
            primary = Seed.P40, onPrimary = Seed.P100,
            primaryContainer = Seed.P90, onPrimaryContainer = Seed.P10,
            secondaryContainer = Seed.S90, onSecondaryContainer = Seed.S10,
            surface = Seed.N98, surfaceContainerLow = Seed.N96,
            surfaceContainer = Seed.N94, surfaceContainerHigh = Seed.N92,
            onSurface = Seed.N10, onSurfaceVariant = Seed.NV30,
            outline = Seed.NV50, outlineVariant = Seed.NV80,
            dark = false,
        )
    }


    // ------------------------------------------------ Asha-class themes
    // Adapted from Asha Scanner's token system (ui/theme/Color.kt in
    // ashanews9776-eng/asha_scanner): deep navy canvas, one saturated
    // emerald accent used scarcely, hairline borders, four text grays.
    // Three themes ship: Obsidian dark, Daylight light, AMOLED true
    // black. System follows the phone between Obsidian and Daylight.

    enum class ThemeMode(val id: String, val displayName: String) {
        SYSTEM("system", "System"),
        LIGHT("light", "Light"),
        DARK("dark", "Dark"),
    }

    fun themeModeById(id: String?): ThemeMode =
        ThemeMode.entries.firstOrNull { it.id == id } ?: ThemeMode.SYSTEM

    /** True when [mode] resolves dark under the phone's current mode. */
    fun themeIsDark(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> systemDark
    }

    /**
     * Swatch triple for a mode row: that mode's canvas, card and
     * primary under the staged accent, so System, Light and Dark
     * preview the set theme's colors, never the default emerald.
     */
    fun themeSwatch(
        mode: ThemeMode,
        pureBlack: Boolean,
        systemDark: Boolean,
        accent: Accent = Accent.DEFAULT,
        context: Context? = null,
    ): Triple<Int, Int, Int> {
        val p = themedPalette(mode, pureBlack, systemDark, accent, context)
        return Triple(p.surface, p.surfaceContainer, p.primary)
    }

    fun themedPalette(
        mode: ThemeMode,
        pureBlack: Boolean,
        systemDark: Boolean,
        accent: Accent = Accent.DEFAULT,
        context: Context? = null,
    ): Palette {
        val dark = themeIsDark(mode, systemDark)
        return when (accent) {
            Accent.DEFAULT -> if (!dark) daylightPalette()
                else if (pureBlack) amoledPalette() else obsidianPalette()
            Accent.MATERIAL_YOU -> {
                val base = if (context != null) palette(context, dark) else palette(dark)
                if (dark && pureBlack) base.onTrueBlack() else base
            }
            else -> accentPalette(accent, dark, pureBlack)
        }
    }

    /** Same roles, true black canvas and cards (Pure black over Material You). */
    private fun Palette.onTrueBlack(): Palette = Palette(
        primary, onPrimary, primaryPressed, primaryContainer, onPrimaryContainer,
        secondary, onSecondary, secondaryContainer, onSecondaryContainer,
        tertiary, onTertiary, tertiaryContainer, onTertiaryContainer,
        Color.BLACK, Color.BLACK, Color.BLACK, surfaceContainerHigh,
        onSurface, onSurfaceVariant, outline, outlineVariant,
        error, onError, errorContainer, onErrorContainer, scrim, connectedColor,
    )

    private fun obsidianPalette(): Palette = paletteOf(
        primary = 0xFF10E59B.toInt(), onPrimary = 0xFF04140D.toInt(),
        primaryContainer = stateLayer(0xFF131926.toInt(), 0xFF10E59B.toInt(), 0.12f),
        onPrimaryContainer = 0xFF10E59B.toInt(),
        secondaryContainer = 0xFF1B2436.toInt(), onSecondaryContainer = 0xFFF1F5F9.toInt(),
        surface = 0xFF0B0F17.toInt(), surfaceContainerLow = 0xFF0F141F.toInt(),
        surfaceContainer = 0xFF131926.toInt(), surfaceContainerHigh = 0xFF1B2436.toInt(),
        onSurface = 0xFFF1F5F9.toInt(), onSurfaceVariant = 0xFF94A3B8.toInt(),
        outline = 0xFF475569.toInt(), outlineVariant = 0xFF253247.toInt(),
        dark = true, error = 0xFFF43F5E.toInt(),
        secondary = 0xFF38BDF8.toInt(), onSecondary = 0xFF04121F.toInt(),
        tertiary = 0xFFA78BFA.toInt(), onTertiary = 0xFF150A2E.toInt(),
    )

    private fun daylightPalette(): Palette = paletteOf(
        // Primary and secondary double as small text on
        // white cards, so they stand at the darker step
        // that clears 4.5:1 there (5.5 and 5.9), not the
        // brighter fill-only step that read at 3.8/4.1.
        primary = 0xFF047857.toInt(), onPrimary = 0xFFFFFFFF.toInt(),
        primaryContainer = stateLayer(0xFFFFFFFF.toInt(), 0xFF047857.toInt(), 0.12f),
        onPrimaryContainer = 0xFF047857.toInt(),
        secondaryContainer = 0xFFE9EFF6.toInt(), onSecondaryContainer = 0xFF0F172A.toInt(),
        surface = 0xFFF3F6FA.toInt(), surfaceContainerLow = 0xFFFFFFFF.toInt(),
        surfaceContainer = 0xFFFFFFFF.toInt(), surfaceContainerHigh = 0xFFE9EFF6.toInt(),
        onSurface = 0xFF0F172A.toInt(), onSurfaceVariant = 0xFF475569.toInt(),
        outline = 0xFF94A3B8.toInt(), outlineVariant = 0xFFD5E0EC.toInt(),
        dark = false, error = 0xFFDC2626.toInt(),
        secondary = 0xFF0369A1.toInt(), onSecondary = 0xFFFFFFFF.toInt(),
        tertiary = 0xFF7C3AED.toInt(), onTertiary = 0xFFFFFFFF.toInt(),
    )

    private fun amoledPalette(): Palette = paletteOf(
        // True black canvas and cards; the hairline border alone
        // separates a card from the void. Only raised chips lift
        // off black, barely.
        primary = 0xFF00FFA6.toInt(), onPrimary = 0xFF04140D.toInt(),
        primaryContainer = stateLayer(0xFF000000.toInt(), 0xFF00FFA6.toInt(), 0.12f),
        onPrimaryContainer = 0xFF00FFA6.toInt(),
        secondaryContainer = 0xFF0B0F16.toInt(), onSecondaryContainer = 0xFFFFFFFF.toInt(),
        surface = 0xFF000000.toInt(), surfaceContainerLow = 0xFF000000.toInt(),
        surfaceContainer = 0xFF000000.toInt(), surfaceContainerHigh = 0xFF0B0F16.toInt(),
        onSurface = 0xFFFFFFFF.toInt(), onSurfaceVariant = 0xFFB4C5D8.toInt(),
        outline = 0xFF52667C.toInt(), outlineVariant = 0xFF1E2A3D.toInt(),
        dark = true, error = 0xFFFF4D6D.toInt(),
        secondary = 0xFF38BDF8.toInt(), onSecondary = 0xFF04121F.toInt(),
        tertiary = 0xFFC4B5FD.toInt(), onTertiary = 0xFF150A2E.toInt(),
    )


    // ---------------------------------------------------- accent themes
    // User order 2026-12-14: the current theme stays the default;
    // seven accents plus Material You sit under Light, Dark, System
    // and Pure black. Every accent is a full palette, never one
    // color sprayed everywhere: primary, secondary and tertiary
    // hues a real step apart, surfaces tinted toward the accent's
    // neutral hue, containers washed with their own role color, and
    // the gradient runs primary into secondary into tertiary.
    // Palettes are generated in HSL at the lightness ladder below,
    // tuned so every text pair clears 4.5:1 in light, dark and pure
    // black (verified numerically for all seven accents: worst pair
    // 4.65 or better). Every element rides the three hues: primary
    // connected and download, secondary upload and connecting,
    // tertiary peak and delay. Only semantic data colors stay
    // fixed: the cleanness green-amber-red scale, warning amber
    // and the error roles.

    enum class Accent(
        val id: String,
        val displayName: String,
        internal val primaryHue: Float,
        internal val primarySat: Float,
        internal val secondaryHue: Float,
        internal val secondarySat: Float,
        internal val tertiaryHue: Float,
        internal val tertiarySat: Float,
        internal val neutralHue: Float,
    ) {
        DEFAULT("default", "Default", 160f, 87f, 199f, 89f, 258f, 90f, 222f),
        OCEAN("ocean", "Ocean teal", 190f, 90f, 215f, 80f, 160f, 75f, 210f),
        VIOLET("violet", "Violet nebula", 265f, 85f, 320f, 75f, 210f, 85f, 260f),
        SUNSET("sunset", "Sunset copper", 18f, 90f, 350f, 80f, 42f, 95f, 25f),
        FOREST("forest", "Forest emerald", 140f, 70f, 95f, 60f, 175f, 70f, 145f),
        ROSE("rose", "Rose quartz", 340f, 80f, 285f, 65f, 15f, 85f, 335f),
        ARCTIC("arctic", "Arctic blue", 212f, 90f, 185f, 85f, 250f, 75f, 215f),
        AMBER("amber", "Amber gold", 42f, 95f, 18f, 90f, 75f, 65f, 40f),
        MATERIAL_YOU("material_you", "Material You", 160f, 87f, 199f, 89f, 258f, 90f, 222f),
    }

    fun accentById(id: String?): Accent =
        Accent.entries.firstOrNull { it.id == id } ?: Accent.DEFAULT

    /** HSL to color: hue degrees, saturation and lightness percent. */
    private fun hsl(hue: Float, sat: Float, light: Float): Int {
        val h = ((hue % 360f) + 360f) % 360f / 60f
        val s = sat / 100f
        val l = light / 100f
        val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
        val x = c * (1f - kotlin.math.abs(h % 2f - 1f))
        val m = l - c / 2f
        val (r, g, b) = when {
            h < 1f -> Triple(c, x, 0f)
            h < 2f -> Triple(x, c, 0f)
            h < 3f -> Triple(0f, c, x)
            h < 4f -> Triple(0f, x, c)
            h < 5f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return Color.rgb(
            ((r + m) * 255f).roundToInt(),
            ((g + m) * 255f).roundToInt(),
            ((b + m) * 255f).roundToInt(),
        )
    }

    private fun accentPalette(accent: Accent, dark: Boolean, pureBlack: Boolean): Palette {
        val nh = accent.neutralHue
        return if (!dark) {
            val surface = hsl(nh, 45f, 96.5f)
            val container = Color.WHITE
            val high = hsl(nh, 40f, 92f)
            val primary = hsl(accent.primaryHue, accent.primarySat, 27f)
            val secondary = hsl(accent.secondaryHue, accent.secondarySat, 28f)
            val tertiary = hsl(accent.tertiaryHue, accent.tertiarySat, 28f)
            paletteOf(
                primary = primary, onPrimary = Color.WHITE,
                primaryContainer = stateLayer(container, primary, 0.12f),
                onPrimaryContainer = hsl(accent.primaryHue, accent.primarySat, 22f),
                secondary = secondary, onSecondary = Color.WHITE,
                secondaryContainer = stateLayer(high, secondary, 0.14f),
                onSecondaryContainer = hsl(accent.secondaryHue, accent.secondarySat, 21f),
                tertiary = tertiary, onTertiary = Color.WHITE,
                tertiaryContainer = stateLayer(high, tertiary, 0.14f),
                onTertiaryContainer = hsl(accent.tertiaryHue, accent.tertiarySat, 21f),
                surface = surface, surfaceContainerLow = hsl(nh, 60f, 99f),
                surfaceContainer = container, surfaceContainerHigh = high,
                onSurface = hsl(nh, 45f, 10f), onSurfaceVariant = hsl(nh, 25f, 34f),
                outline = hsl(nh, 20f, 58f), outlineVariant = hsl(nh, 35f, 87f),
                dark = false, error = 0xFFDC2626.toInt(),
            )
        } else {
            val surface = if (pureBlack) Color.BLACK else hsl(nh, 35f, 6.5f)
            val container = if (pureBlack) Color.BLACK else hsl(nh, 32f, 11.5f)
            val high = hsl(nh, 32f, if (pureBlack) 7f else 15f)
            val primary = hsl(accent.primaryHue, accent.primarySat, 70f)
            val secondary = hsl(accent.secondaryHue, accent.secondarySat, 68f)
            val tertiary = hsl(accent.tertiaryHue, accent.tertiarySat, 70f)
            paletteOf(
                primary = primary, onPrimary = hsl(accent.primaryHue, 70f, 7f),
                primaryContainer = stateLayer(container, primary, 0.16f),
                onPrimaryContainer = hsl(accent.primaryHue, accent.primarySat, 76f),
                secondary = secondary, onSecondary = hsl(accent.secondaryHue, 70f, 7f),
                secondaryContainer = stateLayer(high, secondary, 0.16f),
                onSecondaryContainer = hsl(accent.secondaryHue, accent.secondarySat, 78f),
                tertiary = tertiary, onTertiary = hsl(accent.tertiaryHue, 70f, 7f),
                tertiaryContainer = stateLayer(high, tertiary, 0.16f),
                onTertiaryContainer = hsl(accent.tertiaryHue, accent.tertiarySat, 80f),
                surface = surface,
                surfaceContainerLow = if (pureBlack) Color.BLACK else hsl(nh, 34f, 9f),
                surfaceContainer = container, surfaceContainerHigh = high,
                onSurface = if (pureBlack) Color.WHITE else hsl(nh, 40f, 96f),
                onSurfaceVariant = hsl(nh, 22f, if (pureBlack) 68f else 65f),
                outline = hsl(nh, 18f, 42f), outlineVariant = hsl(nh, 30f, 20f),
                dark = true, error = if (pureBlack) 0xFFFF4D6D.toInt() else 0xFFF43F5E.toInt(),
            )
        }
    }

    /** Gradient swatch triple for an accent row: primary, secondary, tertiary. */
    fun accentSwatch(
        accent: Accent,
        dark: Boolean,
        pureBlack: Boolean,
        context: Context? = null,
    ): Triple<Int, Int, Int> {
        val p = when (accent) {
            Accent.DEFAULT -> if (!dark) daylightPalette()
                else if (pureBlack) amoledPalette() else obsidianPalette()
            Accent.MATERIAL_YOU -> if (context != null) palette(context, dark) else palette(dark)
            else -> accentPalette(accent, dark, pureBlack)
        }
        return Triple(p.primary, p.secondary, p.tertiary)
    }

    /**
     * Material You: on API 31+ the roles resolve from the platform
     * dynamic color palettes (the suffix is the tone, see the header);
     * anything older or unresolved falls back to the seed scheme.
     */
    fun palette(context: Context, dark: Boolean): Palette {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dynamic = runCatching { dynamicPalette(context, dark) }.getOrNull()
            if (dynamic != null) return dynamic
        }
        return palette(dark)
    }

    private fun dynamicPalette(context: Context, dark: Boolean): Palette {
        fun c(resId: Int): Int = context.getColor(resId)
        return if (dark) {
            paletteOf(
                primary = c(android.R.color.system_accent1_200), // tone 80
                onPrimary = c(android.R.color.system_accent1_800), // tone 20
                primaryContainer = c(android.R.color.system_accent1_700), // tone 30
                onPrimaryContainer = c(android.R.color.system_accent1_100), // tone 90
                secondary = c(android.R.color.system_accent2_200), // tone 80
                onSecondary = c(android.R.color.system_accent2_800), // tone 20
                secondaryContainer = c(android.R.color.system_accent2_700), // tone 30
                onSecondaryContainer = c(android.R.color.system_accent2_100), // tone 90
                tertiary = c(android.R.color.system_accent3_200), // tone 80
                onTertiary = c(android.R.color.system_accent3_800), // tone 20
                tertiaryContainer = c(android.R.color.system_accent3_700), // tone 30
                onTertiaryContainer = c(android.R.color.system_accent3_100), // tone 90
                surface = c(android.R.color.system_neutral1_900), // tone 10 (spec 6)
                surfaceContainerLow = c(android.R.color.system_neutral1_900), // tone 10
                surfaceContainer = c(android.R.color.system_neutral1_800), // tone 20 (spec 12)
                surfaceContainerHigh = c(android.R.color.system_neutral1_800), // tone 20 (spec 17)
                onSurface = c(android.R.color.system_neutral1_100), // tone 90
                onSurfaceVariant = c(android.R.color.system_neutral2_200), // tone 80
                outline = c(android.R.color.system_neutral2_400), // tone 60
                outlineVariant = c(android.R.color.system_neutral2_700), // tone 30
                dark = true,
            )
        } else {
            paletteOf(
                primary = c(android.R.color.system_accent1_600), // tone 40
                onPrimary = c(android.R.color.system_accent1_0), // tone 100
                primaryContainer = c(android.R.color.system_accent1_100), // tone 90
                onPrimaryContainer = c(android.R.color.system_accent1_900), // tone 10
                secondary = c(android.R.color.system_accent2_600), // tone 40
                onSecondary = c(android.R.color.system_accent2_0), // tone 100
                secondaryContainer = c(android.R.color.system_accent2_100), // tone 90
                onSecondaryContainer = c(android.R.color.system_accent2_900), // tone 10
                tertiary = c(android.R.color.system_accent3_600), // tone 40
                onTertiary = c(android.R.color.system_accent3_0), // tone 100
                tertiaryContainer = c(android.R.color.system_accent3_100), // tone 90
                onTertiaryContainer = c(android.R.color.system_accent3_900), // tone 10
                surface = c(android.R.color.system_neutral1_10), // tone 99 (spec 98)
                surfaceContainerLow = c(android.R.color.system_neutral1_50), // tone 95 (spec 96)
                surfaceContainer = c(android.R.color.system_neutral1_50), // tone 95 (spec 94)
                surfaceContainerHigh = c(android.R.color.system_neutral1_100), // tone 90 (spec 92)
                onSurface = c(android.R.color.system_neutral1_900), // tone 10
                onSurfaceVariant = c(android.R.color.system_neutral2_700), // tone 30
                outline = c(android.R.color.system_neutral2_500), // tone 50
                outlineVariant = c(android.R.color.system_neutral2_200), // tone 80
                dark = false,
            )
        }
    }

    // ----------------------------------------------------- component specs

    /** The 8dp spacing scale: padding, gaps and insets use only these. */
    object Space {
        const val S1 = 8
        const val S2 = 16
        const val S3 = 24
        const val S4 = 32
    }

    /** M3 shape scale: cards large, sheet tops extra-large, buttons full round, chips small. */
    object Radius {
        const val Card = 16
        const val SheetTop = 28
        const val Chip = 8
        const val Full = 999
    }

    /** M3 type scale (platform sans). Nothing below 12sp. */
    object Type {
        const val Wordmark = 32f // headlineLarge
        const val WordmarkSpacing = 0f
        const val KeyLabel = 22f // titleLarge
        const val SheetTitle = 22f // titleLarge
        const val Status = 16f // bodyLarge
        const val Body = 16f // bodyLarge
        const val Detail = 15f // bodyMedium raised, card text readable (user 2026-12-25)
        const val Label = 13f // labelMedium raised
        const val Small = 13f // labelMedium raised
    }

    object Component {
        const val MinTouchDp = 48
        const val CardPaddingDp = 16
        const val SheetPaddingDp = 24
        const val TransitionMs = 250L
        // Hero key: a circular key, its state ring and the ambient glow.
        const val KeyDiameterDp = 160
        const val KeyHaloDp = 12
        const val KeyRingStrokeDp = 3
        const val GlowSizeDp = 340
        const val GlowFadeMs = 200L
        // M3 filled cards are tonal: no elevation shadow.
        const val CardElevationDp = 0
        // The Bettbox-style gradient bar (status rectangle + score card).
        const val BarHeightDp = 10
        const val BarMarkerDp = 16
        // Sheets: the M3 drag handle and its (generous) grab zone.
        const val HandleWidthDp = 64 // twice as wide, user order 2026-12-12
        const val HandleHeightDp = 4
        const val DragZoneDp = 24 // title just under the handle, no empty band (user order 2026-12-16)
        // Bottom sheets open at the default fraction, unchanged,
        // and drag up to completely fullscreen (user order
        // 2026-12-13): the grown height is the whole window,
        // margins and corners morphing away as it docks.
        const val SheetDefaultFraction = 0.55f
        const val SheetFullscreenFraction = 1f
        // The centered settings panel's scroll cap. It is not a
        // bottom sheet and does not grow. The announcement
        // dialogue derives its height cap from the settings
        // panel height built on this fraction, grows with its
        // content to that cap, and scrolls past it.
        const val SheetMaxFraction = 0.78f
        // Tablet cap: sheets and centered panels stop growing at
        // this width and center, instead of stretching edge to edge.
        const val MaxSheetWidthDp = 640
        const val MaxPanelWidthDp = 600
    }

    /** M3 motion: emphasized easings and the duration ladder. */
    object Motion {
        // Material 3 duration ladder (user order 2026-12-25,
        // after the one-speed 450 ms road read dull): the
        // base duration is ours by surface size, the speed
        // multiplier is the OS animator duration scale.
        // ValueAnimator and ViewPropertyAnimator apply that
        // scale themselves, so no code here or in view code
        // ever multiplies it in again; doing so would
        // double-scale. The one road the OS does not scale,
        // the sheet OverScroller settle, reads the scale
        // once in MainActivity.osScaledMs. Animators off
        // (scale 0, remove animations, Battery Saver) snaps
        // instantly at every areAnimatorsEnabled gate.
        // Entries and cards are medium in-place changes:
        // expand medium2, collapse medium1, exits leaving
        // quicker than entrances arrive. Sheets are larger:
        // enter medium4, exit medium2. The tab slide is a
        // medium change. Only the fullscreen settle, the
        // one large-surface motion, keeps long1. Micro
        // press feedback stays short; it is touch response,
        // not menu motion. While a finger drags a menu
        // there is no timed animation at all: the menu
        // follows the touch 1:1, and only automatic motion
        // after release, Back, or a tap runs these tokens.
        // No raw ms in view code.
        const val ExpandMs = 300L
        const val CollapseMs = 250L
        const val SheetEnterMs = 400L
        const val SheetExitMs = 300L
        const val TabMs = 300L
        const val FullscreenMs = 450L
        const val FadeMs = 200L
        const val PressMs = 100L
        const val PressReleaseMs = 200L
        // Drag settle after release: proportional to the
        // remaining travel, floored so a short settle stays
        // visible and capped at the medium token so a long
        // remainder never drags at sheet-enter speed.
        const val SettleMinMs = 120L
        const val SettleMaxMs = 300L

        // Cached: PathInterpolator is stateless, and these are asked
        // for on every animation start. One instance each, no churn.
        private val emphasizedInterpolator: Interpolator = PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f)
        private val emphasizedDecelerateInterpolator: Interpolator =
            PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f)
        private val emphasizedAccelerateInterpolator: Interpolator =
            PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f)
        private val standardDecelerateInterpolator: Interpolator =
            PathInterpolator(0.0f, 0.0f, 0.0f, 1.0f)

        /** Emphasized: expand, tab slide and fullscreen settle. */
        fun emphasized(): Interpolator = emphasizedInterpolator

        /** Emphasized decelerate: sheet entrances and drag settles land softly. */
        fun emphasizedDecelerate(): Interpolator = emphasizedDecelerateInterpolator

        /** Emphasized accelerate: collapse and sheet exits leave quickly. */
        fun emphasizedAccelerate(): Interpolator = emphasizedAccelerateInterpolator

        /** Standard decelerate: plain fades, the flag crossfade included. */
        fun standardDecelerate(): Interpolator = standardDecelerateInterpolator
    }

    /** WCAG relative luminance of a color, channels linearized. */
    fun luminance(color: Int): Double {
        fun linear(channel: Int): Double {
            val v = channel / 255.0
            return if (v <= 0.03928) v / 12.92
            else Math.pow((v + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * linear(Color.red(color)) +
            0.7152 * linear(Color.green(color)) +
            0.0722 * linear(Color.blue(color))
    }

    /** WCAG contrast ratio between two colors, 1 to 21. */
    fun contrastRatio(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /**
     * Readable text color on an arbitrary fill (the risk
     * chip sits on Bettbox's data colors): whichever of
     * the dark ink and white actually contrasts more,
     * never a luminance guess that left mid fills with
     * the weaker side.
     */
    fun readableOn(fill: Int): Int =
        if (contrastRatio(Seed.N10, fill) >= contrastRatio(Color.WHITE, fill)) {
            Seed.N10
        } else {
            Color.WHITE
        }

    /**
     * A preview color (another theme's primary standing
     * on the current surface) that stays visible: the
     * color itself when it clears the large-mark floor
     * on the standing surface, the fallback ink when a
     * dark theme's pale primary would wash out on a
     * light row, or the reverse.
     */
    fun previewOn(color: Int, surface: Int, fallback: Int): Int =
        if (contrastRatio(color, surface) >= 3.0) color else fallback
}
