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
 * Layer 2, semantic roles: the M3 color roles, resolved two ways.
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
        val secondaryContainer: Int,
        val onSecondaryContainer: Int,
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
         * The one signal green: the connected state's color for the
         * pulse ring, the burst, the glow and the live dot. Like the
         * error roles it is NOT wallpaper-derived (Material You could
         * hand back any hue, and connected must always read green), so
         * both resolutions use the fixed values in paletteOf.
         */
        val connectedGreen: Int,
    ) {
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
        connectedGreen: Int? = null,
    ): Palette = Palette(
        primary = primary,
        onPrimary = onPrimary,
        primaryPressed = stateLayer(primary, onPrimary, StateLayer.Pressed),
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        surface = surface,
        surfaceContainerLow = surfaceContainerLow,
        surfaceContainer = surfaceContainer,
        surfaceContainerHigh = surfaceContainerHigh,
        onSurface = onSurface,
        onSurfaceVariant = onSurfaceVariant,
        outline = outline,
        outlineVariant = outlineVariant,
        error = error ?: if (dark) M3Error.Dark else M3Error.Light,
        onError = if (dark) M3Error.OnDark else M3Error.OnLight,
        errorContainer = if (dark) M3Error.DarkContainer else M3Error.LightContainer,
        onErrorContainer = if (dark) M3Error.OnDarkContainer else M3Error.OnLightContainer,
        scrim = ScrimColor,
        // Dark: the seed's tone-80 green, luminous on the tone-6
        // surface. Light: a mid green that keeps its contrast on the
        // tone-98 surface.
        connectedGreen = connectedGreen ?: if (dark) Seed.P80 else Color.rgb(0x16, 0xA3, 0x4A),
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

    /** Swatch triple for the settings rows: canvas, card, accent. */
    fun themeSwatch(mode: ThemeMode, pureBlack: Boolean, systemDark: Boolean): Triple<Int, Int, Int> {
        val dark = themeIsDark(mode, systemDark)
        return when {
            !dark -> Triple(0xFFF3F6FA.toInt(), 0xFFFFFFFF.toInt(), 0xFF059669.toInt())
            pureBlack -> Triple(0xFF000000.toInt(), 0xFF000000.toInt(), 0xFF00FFA6.toInt())
            else -> Triple(0xFF0B0F17.toInt(), 0xFF131926.toInt(), 0xFF10E59B.toInt())
        }
    }

    fun themedPalette(mode: ThemeMode, pureBlack: Boolean, systemDark: Boolean): Palette =
        if (!themeIsDark(mode, systemDark)) daylightPalette()
        else if (pureBlack) amoledPalette()
        else obsidianPalette()

    private fun obsidianPalette(): Palette = paletteOf(
        primary = 0xFF10E59B.toInt(), onPrimary = 0xFF04140D.toInt(),
        primaryContainer = stateLayer(0xFF131926.toInt(), 0xFF10E59B.toInt(), 0.12f),
        onPrimaryContainer = 0xFF10E59B.toInt(),
        secondaryContainer = 0xFF1B2436.toInt(), onSecondaryContainer = 0xFFF1F5F9.toInt(),
        surface = 0xFF0B0F17.toInt(), surfaceContainerLow = 0xFF0F141F.toInt(),
        surfaceContainer = 0xFF131926.toInt(), surfaceContainerHigh = 0xFF1B2436.toInt(),
        onSurface = 0xFFF1F5F9.toInt(), onSurfaceVariant = 0xFF94A3B8.toInt(),
        outline = 0xFF475569.toInt(), outlineVariant = 0xFF253247.toInt(),
        dark = true, error = 0xFFF43F5E.toInt(), connectedGreen = 0xFF10E59B.toInt(),
    )

    private fun daylightPalette(): Palette = paletteOf(
        primary = 0xFF059669.toInt(), onPrimary = 0xFFFFFFFF.toInt(),
        primaryContainer = stateLayer(0xFFFFFFFF.toInt(), 0xFF059669.toInt(), 0.12f),
        onPrimaryContainer = 0xFF047857.toInt(),
        secondaryContainer = 0xFFE9EFF6.toInt(), onSecondaryContainer = 0xFF0F172A.toInt(),
        surface = 0xFFF3F6FA.toInt(), surfaceContainerLow = 0xFFFFFFFF.toInt(),
        surfaceContainer = 0xFFFFFFFF.toInt(), surfaceContainerHigh = 0xFFE9EFF6.toInt(),
        onSurface = 0xFF0F172A.toInt(), onSurfaceVariant = 0xFF475569.toInt(),
        outline = 0xFF94A3B8.toInt(), outlineVariant = 0xFFD5E0EC.toInt(),
        dark = false, error = 0xFFDC2626.toInt(), connectedGreen = 0xFF059669.toInt(),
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
        dark = true, error = 0xFFFF4D6D.toInt(), connectedGreen = 0xFF00FFA6.toInt(),
    )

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
                secondaryContainer = c(android.R.color.system_accent2_700), // tone 30
                onSecondaryContainer = c(android.R.color.system_accent2_100), // tone 90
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
                secondaryContainer = c(android.R.color.system_accent2_100), // tone 90
                onSecondaryContainer = c(android.R.color.system_accent2_900), // tone 10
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
        const val Detail = 14f // bodyMedium
        const val Label = 12f // labelMedium
        const val Small = 12f // labelMedium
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
        const val GlowFadeMs = 400L
        // M3 filled cards are tonal: no elevation shadow.
        const val CardElevationDp = 0
        // The Bettbox-style gradient bar (status rectangle + score card).
        const val BarHeightDp = 10
        const val BarMarkerDp = 16
        // Sheets: the M3 drag handle and its (generous) grab zone.
        const val HandleWidthDp = 64 // twice as wide, user order 2026-12-12
        const val HandleHeightDp = 4
        const val DragZoneDp = 72 // taller touch area around the handle, user order 2026-12-12
        // Bottom sheets open at the default fraction, unchanged,
        // and drag up to completely fullscreen (user order
        // 2026-12-13): the grown height is the whole window,
        // margins and corners morphing away as it docks.
        const val SheetDefaultFraction = 0.55f
        const val SheetFullscreenFraction = 1f
        // The centered settings panel's scroll cap. It is not a
        // bottom sheet and does not grow.
        const val SheetMaxFraction = 0.78f
        // Tablet cap: sheets and centered panels stop growing at
        // this width and center, instead of stretching edge to edge.
        const val MaxSheetWidthDp = 640
        const val MaxPanelWidthDp = 600
    }

    /** M3 motion: emphasized easings and the sheet durations. */
    object Motion {
        // M3 duration ladder (50ms steps): micro feedback short,
        // small components medium-low, panels medium. Exits run
        // about half their entrance. No raw ms in view code.
        const val PressMs = 100L
        const val PressReleaseMs = 200L
        const val FadeMs = 150L
        const val ExpandMs = 300L
        const val CollapseMs = 250L
        const val SheetEnterMs = 350L
        const val SheetExitMs = 300L
        const val SpringBackMs = 300L

        // Cached: PathInterpolator is stateless, and these are asked
        // for on every animation start. One instance each, no churn.
        private val emphasizedInterpolator: Interpolator = PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f)
        private val emphasizedDecelerateInterpolator: Interpolator =
            PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f)
        private val emphasizedAccelerateInterpolator: Interpolator =
            PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f)

        /** Emphasized: the standard M3 curve for large transitions. */
        fun emphasized(): Interpolator = emphasizedInterpolator

        /** Emphasized decelerate: entrances and spring-backs land softly. */
        fun emphasizedDecelerate(): Interpolator = emphasizedDecelerateInterpolator

        /** Emphasized accelerate: exits leave quickly. */
        fun emphasizedAccelerate(): Interpolator = emphasizedAccelerateInterpolator
    }

    /** Readable text color on an arbitrary fill (the risk chip sits on Bettbox's data colors). */
    fun readableOn(fill: Int): Int {
        // WCAG relative luminance: channels linearized first, so a
        // saturated mid color is judged by the light it emits, not
        // by its raw byte values.
        fun linear(channel: Int): Double {
            val v = channel / 255.0
            return if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
        }
        val luminance = 0.2126 * linear(Color.red(fill)) +
            0.7152 * linear(Color.green(fill)) + 0.0722 * linear(Color.blue(fill))
        return if (luminance > 0.35) Seed.N10 else Color.WHITE
    }
}
