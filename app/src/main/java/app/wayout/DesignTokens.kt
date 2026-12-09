package app.wayout

import android.graphics.Color

/**
 * The design system in code (item 5): three layers, and view code reads
 * only the outer two.
 *
 * Layer 1, primitives: the raw slate/green/red family from the design
 * search for a minimal privacy tool (shield-dark slate: background
 * #0F172A, card #192134, primary deep slate #1E3A5F, connected accent
 * green #22C55E, muted #94A3B8, destructive #DC2626).
 * Layer 2, semantic roles: background, card, border, textPrimary,
 * textMuted, accent, onAccent, primary, danger and friends, resolved
 * explicitly for light and dark from the night-mode flag.
 * Layer 3, component specs: sizes, radii, spacing and type scale that
 * reference the 8dp scale only.
 *
 * Contrast floor: every text/background pair in use is at least 4.5:1 in
 * both palettes (verified numerically). The known trap is designed out:
 * white on the accent green is 2.28:1, so text on the green key is slate
 * 950 (7.83:1); white on the destructive red is 4.83:1 and passes. The
 * anchor red as TEXT on the dark background is only 3.70:1, so dark mode
 * carries a lighter dangerText role (#F87171, 6.45:1) while the fill role
 * keeps the anchor #DC2626.
 *
 * Elevation pass: card surfaces are a vertical gradient from cardTop to
 * cardBottom (the lighter top stop is the card's highlight), so text on
 * cards is verified against the gradient extremes: cardTop in dark mode
 * (the lightest dark surface) and cardBottom in light mode (the darkest
 * light surface). The hero key's ring, halo and ambient glow are
 * decoration and carry no text; the key's label sits on the background,
 * not on the disc.
 */
object DesignTokens {

    // ---------------------------------------------------------- primitives

    object Primitive {
        val Slate950: Int = Color.rgb(0x0F, 0x17, 0x2A)
        val Slate900Card: Int = Color.rgb(0x19, 0x21, 0x34)
        val CardTopDark: Int = Color.rgb(0x1E, 0x27, 0x40)
        val CardBottomDark: Int = Color.rgb(0x16, 0x1D, 0x2E)
        val Slate50: Int = Color.rgb(0xF8, 0xFA, 0xFC)
        val Slate800: Int = Color.rgb(0x1E, 0x29, 0x3B)
        val Slate200: Int = Color.rgb(0xE2, 0xE8, 0xF0)
        val Slate100: Int = Color.rgb(0xF1, 0xF5, 0xF9)
        val Slate600: Int = Color.rgb(0x47, 0x55, 0x69)
        val Primary: Int = Color.rgb(0x1E, 0x3A, 0x5F)
        val PrimaryPressed: Int = Color.rgb(0x17, 0x2E, 0x4D)
        val Green: Int = Color.rgb(0x22, 0xC5, 0x5E)
        val GreenPressed: Int = Color.rgb(0x1D, 0xA8, 0x51)
        val Green700: Int = Color.rgb(0x15, 0x80, 0x3D)
        val MutedAnchor: Int = Color.rgb(0x94, 0xA3, 0xB8)
        val Red: Int = Color.rgb(0xDC, 0x26, 0x26)
        val Red400: Int = Color.rgb(0xF8, 0x71, 0x71)
        val Red700: Int = Color.rgb(0xB9, 0x1C, 0x1C)
        val White: Int = Color.WHITE
    }

    // ------------------------------------------------------- semantic roles

    class Palette(
        val background: Int,
        val card: Int,
        /** Card surface gradient stops: cardTop is the highlight edge, cardBottom the shade. */
        val cardTop: Int,
        val cardBottom: Int,
        val border: Int,
        val textPrimary: Int,
        val textMuted: Int,
        val accent: Int,
        val accentPressed: Int,
        /** Accent used as text on background/card (the fill green is too light for text in light mode). */
        val accentText: Int,
        /** Text drawn on an accent fill: slate 950, never white (2.28:1). */
        val onAccent: Int,
        val primary: Int,
        val primaryPressed: Int,
        val onPrimary: Int,
        val danger: Int,
        /** Danger used as text; the fill red fails 4.5:1 as text on the dark background. */
        val dangerText: Int,
        val onDanger: Int,
        val track: Int,
    )

    fun palette(dark: Boolean): Palette = if (dark) {
        Palette(
            background = Primitive.Slate950,
            card = Primitive.Slate900Card,
            cardTop = Primitive.CardTopDark,
            cardBottom = Primitive.CardBottomDark,
            border = Color.argb(20, 255, 255, 255), // rgba(255,255,255,0.08)
            textPrimary = Primitive.Slate100,
            textMuted = Primitive.MutedAnchor,
            accent = Primitive.Green,
            accentPressed = Primitive.GreenPressed,
            accentText = Primitive.Green,
            onAccent = Primitive.Slate950,
            primary = Primitive.Primary,
            primaryPressed = Primitive.PrimaryPressed,
            onPrimary = Primitive.White,
            danger = Primitive.Red,
            dangerText = Primitive.Red400,
            onDanger = Primitive.White,
            track = Primitive.Slate800,
        )
    } else {
        Palette(
            // The same slate family on a soft off-white, never pure white.
            background = Primitive.Slate100,
            card = Primitive.White,
            cardTop = Primitive.White,
            cardBottom = Primitive.Slate50,
            border = Primitive.Slate200,
            textPrimary = Primitive.Slate950,
            textMuted = Primitive.Slate600,
            accent = Primitive.Green,
            accentPressed = Primitive.GreenPressed,
            accentText = Primitive.Green700,
            onAccent = Primitive.Slate950,
            primary = Primitive.Primary,
            primaryPressed = Primitive.PrimaryPressed,
            onPrimary = Primitive.White,
            danger = Primitive.Red,
            dangerText = Primitive.Red700,
            onDanger = Primitive.White,
            track = Primitive.Slate200,
        )
    }

    // ----------------------------------------------------- component specs

    /** The single 8dp spacing scale: padding, card gaps and sheet insets use only these. */
    object Space {
        const val S1 = 8
        const val S2 = 16
        const val S3 = 24
        const val S4 = 32
    }

    object Radius {
        const val Card = 20
        const val SheetTop = 24
        const val Chip = 12
    }

    /** Type scale (platform sans; Inter is the reference face). Nothing below 12sp. */
    object Type {
        const val Wordmark = 36f
        const val WordmarkSpacing = 0.08f
        const val KeyLabel = 20f
        const val SheetTitle = 18f
        const val Status = 17f
        const val Body = 16f
        const val Detail = 13f
        const val Label = 12f
        const val Small = 12f
    }

    object Component {
        const val MinTouchDp = 44
        const val CardPaddingDp = 16
        const val SheetPaddingDp = 24
        const val TransitionMs = 250L
        // Hero key (elevation pass): a circular key, its state ring and
        // the ambient glow behind its section.
        const val KeyDiameterDp = 160
        const val KeyHaloDp = 12
        const val KeyRingStrokeDp = 3
        const val GlowSizeDp = 340
        const val GlowFadeMs = 400L
        // Card depth: soft elevation under the gradient surface.
        const val CardElevationDp = 3
        // Cleanness ring in the card: arc sweeps to the percent.
        const val CleanRingDiameterDp = 56
        const val CleanRingStrokeDp = 5
        const val RingSweepMs = 500L
        // Sheets rise over a fading scrim on this one duration.
        const val SheetRiseMs = 280L
    }

    /** Readable text color on an arbitrary fill (the risk chip sits on Bettbox's data colors). */
    fun readableOn(fill: Int): Int {
        val luminance = 0.2126 * Color.red(fill) + 0.7152 * Color.green(fill) + 0.0722 * Color.blue(fill)
        return if (luminance > 150) Primitive.Slate950 else Primitive.White
    }
}
