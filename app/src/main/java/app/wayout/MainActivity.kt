package app.wayout

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import app.wayout.engine.Cleanness
import app.wayout.engine.Engine
import app.wayout.engine.LivingLog
import app.wayout.proxy.Countries
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The one screen (user spec): header, the big on/off key, a status line
 * with flag, country, exit IP and ping, the cleanness card (tap opens
 * Bettbox's IP information sheet), and at the very bottom the country
 * card that opens the selection menu. Share log stays a minor
 * affordance; the living log itself is export-only.
 *
 * All styling comes from DesignTokens (primitives, semantic roles,
 * component specs); no raw hex lives in this file. Both palettes are
 * explicit, from the phone's night mode. Nothing is left to theme
 * defaults: an unstyled button rendered invisible on the user's phone
 * once, and that bug does not come back.
 *
 * Elevation pass: the key is a circular hero key (HeroKeyView) in a
 * state-tinted ambient glow, cards carry gradient depth from the
 * cardTop/cardBottom tokens, and the cleanness card shows its percent
 * as a sweeping ring (CleanRingView). Layout order and behavior are
 * unchanged.
 */
class MainActivity : Activity() {
    private lateinit var palette: DesignTokens.Palette
    private var darkMode: Boolean = false
    private lateinit var heroKey: HeroKeyView
    private lateinit var keyLabel: TextView
    private lateinit var glowBack: View
    private lateinit var glowFront: View
    private var glowOnFront: Boolean = true
    private var glowColorShown: Int = 0
    private var glowAnimator: ValueAnimator? = null
    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var cleanCard: LinearLayout
    private lateinit var cleanPercentView: TextView
    private lateinit var cleanLevelView: TextView
    private lateinit var cleanRing: CleanRingView
    private lateinit var countryValueView: TextView
    private val handler = Handler(Looper.getMainLooper())

    // The ping shown on the status line; it tweens to new measurements
    // instead of snapping (the elevation pass's number transitions).
    private var pingShown: Long = -1
    private var pingTarget: Long = -1
    private var pingAnimator: ValueAnimator? = null

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 700)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LivingLog.init(this)
        Engine.loadSelection(this)
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        darkMode = dark
        palette = DesignTokens.palette(dark)
        val space = DesignTokens.Space

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(space.S3), dp(space.S4), dp(space.S3), dp(space.S3))
            setBackgroundColor(palette.background)
            // The ambient glow overflows its section on purpose.
            clipChildren = false
        }

        // Header: the wordmark, larger and lighter with wider spacing.
        root.addView(TextView(this).apply {
            text = "WayOut"
            textSize = DesignTokens.Type.Wordmark
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            letterSpacing = DesignTokens.Type.WordmarkSpacing
            gravity = Gravity.CENTER
            setTextColor(palette.textPrimary)
            setLineSpacing(0f, 1.15f)
        })

        // The hero key section: two stacked glow washes (cross-faded on
        // state changes) behind a column holding the circular key and
        // its label. The glow views are laid out at the key's size and
        // scaled up, so the wash can spill past the section without
        // inflating its height.
        val keySection = FrameLayout(this).apply { clipChildren = false }
        val keySize = dp(DesignTokens.Component.KeyDiameterDp + 2 * DesignTokens.Component.KeyHaloDp)
        glowBack = View(this)
        glowFront = View(this)
        for (glow in listOf(glowBack, glowFront)) {
            glow.scaleX = DesignTokens.Component.GlowSizeDp.toFloat() /
                (DesignTokens.Component.KeyDiameterDp + 2 * DesignTokens.Component.KeyHaloDp)
            glow.scaleY = glow.scaleX
            // Center the wash on the disc, above the section's middle.
            glow.translationY = -dp(space.S2 + 15).toFloat()
            keySection.addView(
                glow,
                FrameLayout.LayoutParams(keySize, keySize).apply { gravity = Gravity.CENTER },
            )
        }
        glowFront.background = glowDrawable(palette.primary)
        glowFront.alpha = 1f
        glowBack.alpha = 0f
        glowColorShown = palette.primary
        val keyColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        heroKey = HeroKeyView(this).apply {
            contentDescription = "Connect"
            setOnClickListener { toggle() }
        }
        keyColumn.addView(
            heroKey,
            LinearLayout.LayoutParams(keySize, keySize).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        keyLabel = TextView(this).apply {
            text = "Connect"
            textSize = DesignTokens.Type.KeyLabel
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(palette.textPrimary)
            setOnClickListener { toggle() }
        }
        keyColumn.addView(
            keyLabel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(space.S2), 0, 0)
            },
        )
        keySection.addView(
            keyColumn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            keySection,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, dp(space.S4), 0, 0) },
        )

        // Status line, detail, and the connecting indicator: the phases
        // ENTRY, LIST, TESTING and PROVING read as one calm progress
        // state, a subtle indeterminate bar near the status line, never
        // a blocking spinner.
        statusView = TextView(this).apply {
            textSize = DesignTokens.Type.Status
            gravity = Gravity.CENTER
            setTextColor(palette.textPrimary)
            setPadding(0, dp(space.S2), 0, 0)
            setLineSpacing(0f, 1.2f)
        }
        root.addView(statusView)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            progressTintList = ColorStateList.valueOf(palette.accent)
            indeterminateTintList = ColorStateList.valueOf(palette.accent)
            visibility = View.GONE
        }
        root.addView(
            progressBar,
            LinearLayout.LayoutParams(dp(120), dp(3)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(space.S1), 0, 0)
            },
        )
        detailView = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            gravity = Gravity.CENTER
            setTextColor(palette.textMuted)
            setPadding(0, dp(space.S1 / 2), 0, 0)
            setLineSpacing(0f, 1.25f)
            runCatching { fontFeatureSettings = "tnum" }
        }
        root.addView(detailView)

        // Cleanness card: tappable, opens the IP information sheet.
        cleanCard = card()
        cleanCard.contentDescription = "IP cleanness. Tap for full IP information."
        val cleanHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cleanHead.addView(TextView(this).apply {
            text = "IP CLEANNESS"
            textSize = DesignTokens.Type.Label
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textMuted)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        cleanHead.addView(TextView(this).apply {
            text = "›"
            textSize = 22f
            setTextColor(palette.textMuted)
        })
        cleanCard.addView(cleanHead)
        val cleanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(space.S1), 0, dp(space.S1))
        }
        // The percent as a ring: the arc carries Bettbox's score color,
        // the number sits centered inside it in the primary text color
        // (the score colors do not hold 4.5:1 as small text in both
        // palettes; the level word beside the ring names the risk too,
        // so meaning never rides on color alone).
        val ringFrame = FrameLayout(this)
        cleanRing = CleanRingView(this)
        cleanRing.setColors(palette.track, palette.accent)
        val ringSize = dp(DesignTokens.Component.CleanRingDiameterDp)
        ringFrame.addView(cleanRing, FrameLayout.LayoutParams(ringSize, ringSize))
        cleanPercentView = TextView(this).apply {
            text = "—"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(palette.textMuted)
            runCatching { fontFeatureSettings = "tnum" }
        }
        ringFrame.addView(
            cleanPercentView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        cleanRow.addView(ringFrame)
        cleanLevelView = TextView(this).apply {
            text = "Not scored yet"
            textSize = 14f
            setTextColor(palette.textMuted)
            setPadding(dp(space.S2), 0, 0, 0)
        }
        cleanRow.addView(cleanLevelView)
        cleanCard.addView(cleanRow)
        // The ring reports its displayed value while sweeping, so the
        // centered number tweens with the arc.
        cleanRing.valueListener = { shown ->
            if (Engine.cleanPercent >= 0) {
                cleanPercentView.text = "${shown.roundToInt()}%"
            }
        }
        cleanCard.setOnClickListener { showCleannessSheet() }
        root.addView(
            cleanCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, dp(space.S4), 0, 0)
            },
        )

        // Flexible space pushes the bottom block down.
        root.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        // Share log: deliberately minor, still a full touch target.
        val share = TextView(this).apply {
            text = "Share log"
            textSize = DesignTokens.Type.Detail
            gravity = Gravity.CENTER
            setTextColor(palette.accentText)
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(space.S2), dp(space.S1), dp(space.S2), dp(space.S1))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleColor()),
                null,
                rounded(Color.WHITE, DesignTokens.Radius.Chip),
            )
            setOnClickListener { shareLog() }
        }
        root.addView(
            share,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(space.S1))
            },
        )

        // Country card at the very bottom.
        val countryCard = card()
        countryCard.orientation = LinearLayout.HORIZONTAL
        countryCard.gravity = Gravity.CENTER_VERTICAL
        countryCard.contentDescription = "Exit country. Tap to choose."
        val countryTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        countryTexts.addView(TextView(this).apply {
            text = "EXIT COUNTRY"
            textSize = DesignTokens.Type.Label
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textMuted)
        })
        countryValueView = TextView(this).apply {
            textSize = DesignTokens.Type.Body
            setTextColor(palette.textPrimary)
            setPadding(0, dp(2), 0, 0)
        }
        countryTexts.addView(countryValueView)
        countryCard.addView(countryTexts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        countryCard.addView(TextView(this).apply {
            text = "›"
            textSize = 26f
            setTextColor(palette.textMuted)
        })
        countryCard.setOnClickListener { showCountryDialog() }
        root.addView(countryCard)

        setContentView(root)
        refresh()
    }

    override fun onStart() {
        super.onStart()
        if (::heroKey.isInitialized) heroKey.setMotionEnabled(true)
        handler.post(ticker)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        // Nothing animates while the activity is paused: the key's
        // pulse stops and the glow snaps to its settled state.
        if (::heroKey.isInitialized) heroKey.setMotionEnabled(false)
        glowAnimator?.cancel()
        glowAnimator = null
        if (::glowFront.isInitialized && ::glowBack.isInitialized) {
            val shownGlow = if (glowOnFront) glowFront else glowBack
            val hiddenGlow = if (glowOnFront) glowBack else glowFront
            shownGlow.alpha = 1f
            hiddenGlow.alpha = 0f
        }
        pingAnimator?.cancel()
        super.onStop()
    }

    // -------------------------------------------------------------- styling

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = DesignTokens.Component.CardPaddingDp
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        background = cardSurface()
        elevation = dp(DesignTokens.Component.CardElevationDp).toFloat()
    }

    /**
     * Card depth from the tokens: a vertical gradient from cardTop to
     * cardBottom (the lighter top stop is the highlight edge) inside the
     * 1dp hairline border. One GradientDrawable, drawn once and cached
     * by the system; no layered drawables.
     */
    private fun cardSurface(): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(palette.cardTop, palette.cardBottom),
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(DesignTokens.Radius.Card).toFloat()
            setStroke(dp(1), palette.border)
        }

    private fun rounded(color: Int, cornerDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(cornerDp).toFloat()
            setColor(color)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun rippleColor(): Int = Color.argb(31, Color.red(palette.textPrimary), Color.green(palette.textPrimary), Color.blue(palette.textPrimary))

    /**
     * One static radial gradient per glow state: the state color at low
     * alpha in the center, fading to transparent at the radius. Near
     * invisible in light mode by design (the brief's wash is a dark
     * mode pleasure; light mode keeps only a hint of it).
     */
    private fun glowDrawable(color: Int): GradientDrawable {
        val alpha = if (darkMode) 56 else 26
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            gradientType = GradientDrawable.RADIAL_GRADIENT
            // Local radius: the glow view is laid out at key size and
            // scaled to GlowSizeDp, so this radius lands at half the
            // glow's displayed size.
            gradientRadius = dp(
                DesignTokens.Component.KeyDiameterDp + 2 * DesignTokens.Component.KeyHaloDp,
            ).toFloat() / 2f
            colors = intArrayOf(
                Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)),
                Color.TRANSPARENT,
            )
        }
    }

    /**
     * Cross-fades the ambient glow to a new state color over the token
     * fade: the hidden wash takes the new gradient and fades in while
     * the shown one fades out. Both washes are translucent, so the
     * overlap mid-fade is a true blend, not a dip.
     */
    private fun setGlow(color: Int, animate: Boolean) {
        if (color == glowColorShown) return
        glowColorShown = color
        val incoming = if (glowOnFront) glowBack else glowFront
        val outgoing = if (glowOnFront) glowFront else glowBack
        incoming.background = glowDrawable(color)
        glowOnFront = !glowOnFront
        glowAnimator?.cancel()
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            incoming.alpha = 1f
            outgoing.alpha = 0f
            glowAnimator = null
            return
        }
        glowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DesignTokens.Component.GlowFadeMs
            addUpdateListener { animator ->
                val f = animator.animatedValue as Float
                incoming.alpha = f
                outgoing.alpha = 1f - f
            }
            start()
        }
    }

    // -------------------------------------------------------------- refresh

    private fun refresh() {
        val phase = Engine.phase
        val connected = phase == Engine.Phase.CONNECTED
        val connecting = phase == Engine.Phase.ENTRY || phase == Engine.Phase.LIST ||
            phase == Engine.Phase.TESTING || phase == Engine.Phase.PROVING
        val failed = phase == Engine.Phase.FAILED
        val active = connected || connecting
        // Key per state: primary slate disc to connect, accent green
        // while connected (dark slate glyph on it: white would be
        // 2.28:1), a sweeping accent arc while connecting, and a danger
        // ring after a failure. The glow behind the key follows the
        // same state color.
        when {
            connected -> {
                keyLabel.text = "Disconnect"
                heroKey.contentDescription = "Disconnect"
                heroKey.setVisual(
                    palette.accent, palette.accentPressed, palette.onAccent,
                    palette.accent, palette.border, HeroKeyView.RingMode.STEADY, animate = true,
                )
                setGlow(palette.accent, animate = true)
            }
            connecting -> {
                keyLabel.text = "Connecting"
                heroKey.contentDescription = "Connecting. Tap to cancel."
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.accent, palette.border, HeroKeyView.RingMode.SWEEP, animate = true,
                )
                setGlow(palette.primary, animate = true)
            }
            failed -> {
                keyLabel.text = "Connect"
                heroKey.contentDescription = "Connect"
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.danger, palette.border, HeroKeyView.RingMode.STEADY, animate = true,
                )
                setGlow(palette.danger, animate = true)
            }
            else -> {
                keyLabel.text = "Connect"
                heroKey.contentDescription = "Connect"
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.border, palette.border, HeroKeyView.RingMode.HAIRLINE, animate = true,
                )
                setGlow(palette.primary, animate = true)
            }
        }
        progressBar.visibility = if (connecting) View.VISIBLE else View.GONE
        if (connected && Engine.exitIp.isNotEmpty()) {
            // The ping tweens to each new measurement instead of
            // snapping; the first value lands directly.
            val target = Engine.pingMs
            if (target > 0 && target != pingTarget) {
                pingTarget = target
                val from = if (pingShown > 0) pingShown else target
                pingAnimator?.cancel()
                if (from == target || !ValueAnimator.areAnimatorsEnabled()) {
                    pingShown = target
                    pingAnimator = null
                } else {
                    pingAnimator = ValueAnimator.ofFloat(from.toFloat(), target.toFloat()).apply {
                        duration = DesignTokens.Component.GlowFadeMs
                        interpolator = DecelerateInterpolator()
                        addUpdateListener { animator ->
                            pingShown = (animator.animatedValue as Float).roundToLong()
                            statusView.text = composeStatus()
                        }
                        start()
                    }
                }
            }
            statusView.text = composeStatus()
        } else {
            pingAnimator?.cancel()
            pingAnimator = null
            pingTarget = -1
            pingShown = -1
            statusView.text = if (connected) "Connected" else Engine.statusLine
        }
        statusView.setTextColor(if (failed) palette.dangerText else palette.textPrimary)
        runCatching { statusView.fontFeatureSettings = "tnum" }
        detailView.text = when {
            connected -> listOf(Engine.activeName, "SOCKS ${Engine.socksAddress}")
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            active -> Engine.activeName
            else -> ""
        }
        // Cleanness card: the ring sweeps to the percent (its listener
        // tweens the centered number with the arc).
        val percent = Engine.cleanPercent
        if (percent >= 0) {
            cleanRing.setColors(palette.track, Cleanness.scoreColor(100 - percent))
            cleanPercentView.setTextColor(palette.textPrimary)
            cleanLevelView.text = when (Engine.cleanLevel) {
                "LOW" -> "Low risk"
                "MEDIUM" -> "Medium risk"
                "HIGH" -> "High risk"
                "VERY_HIGH" -> "Very high risk"
                else -> ""
            }
            cleanRing.setPercent(percent, animate = true)
        } else {
            cleanRing.setPercent(-1, animate = false)
            cleanPercentView.text = "—"
            cleanPercentView.setTextColor(palette.textMuted)
            cleanLevelView.text = if (connected) "Not scored yet" else "Scores when connected"
        }
        // Country card.
        val selected = Countries.of(Engine.selectedCountryCode)
        countryValueView.text = if (selected != null) {
            "${selected.flag} ${selected.name}"
        } else {
            "Automatic · priority pool"
        }
    }

    /** The connected status line, composed with the ping as currently displayed (it tweens). */
    private fun composeStatus(): String {
        val flag = Countries.flagOf(Engine.exitCountry)
        val name = Countries.nameOf(Engine.exitCountry)
        val ping = if (pingShown > 0) " · $pingShown ms" else ""
        return "$flag $name · ${Engine.exitIp}$ping".trim()
    }

    // -------------------------------------------------------- country sheet

    /**
     * Sheets rise over a fading scrim: the sheet's translation and the
     * window's dim share the token duration and the decelerate curve.
     * With animators disabled at the system level, the sheet simply
     * appears, final state at once.
     */
    private fun showSheet(dialog: Dialog, sheet: View) {
        dialog.show()
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val window = dialog.window ?: return
        val targetDim = window.attributes.dimAmount
        if (targetDim > 0f) {
            window.setDimAmount(0f)
            ValueAnimator.ofFloat(0f, targetDim).apply {
                duration = DesignTokens.Component.SheetRiseMs
                interpolator = DecelerateInterpolator()
                addUpdateListener { animator ->
                    runCatching { window.setDimAmount(animator.animatedValue as Float) }
                }
                start()
            }
        }
        sheet.post {
            val h = sheet.height
            if (h > 0) {
                sheet.translationY = h.toFloat()
                sheet.animate().translationY(0f)
                    .setDuration(DesignTokens.Component.SheetRiseMs)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
    }

    private fun sheetDialog(content: LinearLayout): Dialog {
        val dialog = Dialog(this)
        dialog.setContentView(content)
        dialog.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.78).toInt())
            setGravity(Gravity.BOTTOM)
            setBackgroundDrawableResource(android.R.color.transparent)
        }
        return dialog
    }

    /** A bottom sheet in the Bettbox language: 24dp top corners and a drag handle. */
    private fun sheetRoot(): LinearLayout {
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = DesignTokens.Component.SheetPaddingDp
            setPadding(dp(pad), dp(DesignTokens.Space.S1), dp(pad), dp(DesignTokens.Space.S2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dp(DesignTokens.Radius.SheetTop).toFloat(), dp(DesignTokens.Radius.SheetTop).toFloat(),
                    dp(DesignTokens.Radius.SheetTop).toFloat(), dp(DesignTokens.Radius.SheetTop).toFloat(),
                    0f, 0f, 0f, 0f,
                )
                setColor(palette.card)
            }
        }
        val handle = View(this).apply {
            background = rounded(palette.border, 2)
        }
        sheet.addView(
            handle,
            LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(DesignTokens.Space.S1), 0, dp(DesignTokens.Space.S2))
            },
        )
        return sheet
    }

    private fun showCountryDialog() {
        val sheet = sheetRoot()
        sheet.addView(TextView(this).apply {
            text = "Exit country"
            textSize = DesignTokens.Type.SheetTitle
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
        })
        sheet.addView(TextView(this).apply {
            text = "Only exits proven to be in the country are used. With none working, the priority pool serves instead."
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.textMuted)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, dp(DesignTokens.Space.S1))
            setLineSpacing(0f, 1.25f)
        })
        val dialog = sheetDialog(sheet)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(countryRow(dialog, null, "Automatic", "Priority pool, North America and Europe first"))
        for (country in Countries.ALL) {
            list.addView(countryRow(dialog, country.code, "${country.flag}  ${country.name}", null))
        }
        val scroll = ScrollView(this).apply { addView(list) }
        sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        showSheet(dialog, sheet)
    }

    private fun countryRow(dialog: Dialog, code: String?, label: String, sub: String?): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.track, DesignTokens.Radius.Chip))
            states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
            background = states
            setOnClickListener {
                Engine.setCountry(this@MainActivity, code)
                dialog.dismiss()
                refresh()
            }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = label
            textSize = DesignTokens.Type.Body
            setTextColor(palette.textPrimary)
        })
        if (sub != null) {
            texts.addView(TextView(this).apply {
                text = sub
                textSize = DesignTokens.Type.Small
                setTextColor(palette.textMuted)
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (Engine.selectedCountryCode == code) {
            row.addView(TextView(this).apply {
                text = "✓"
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.accentText)
            })
        }
        return row
    }

    // ------------------------------------------------------- cleanness sheet

    /**
     * Bettbox's "More IP Information" sheet, in this app's design
     * language: the IP card, the fraud score card with its gradient bar,
     * the three check groups as chip flows, the info rows, and the source
     * line. Not connected: the sheet says so plainly (the honest option).
     * Connected but unscored: it says so and offers Check now, Bettbox's
     * force-refresh through the chain.
     */
    private fun showCleannessSheet() {
        val sheet = sheetRoot()
        val dialog = sheetDialog(sheet)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        if (Engine.phase != Engine.Phase.CONNECTED) {
            content.addView(sheetTitle("IP information"))
            content.addView(TextView(this).apply {
                text = "Not connected"
                textSize = DesignTokens.Type.Body
                setTextColor(palette.textPrimary)
                setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
            })
            content.addView(TextView(this).apply {
                text = "Connect first. The exit's IP information appears here."
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.textMuted)
                setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, 0)
            })
            finishSheet(sheet, dialog, content)
            return
        }

        val risk = Engine.exitRisk
        if (risk == null) {
            if (Engine.exitIp.isNotEmpty()) content.addView(ipCard(Engine.exitIp))
            content.addView(TextView(this).apply {
                text = "This exit has not been scored yet."
                textSize = DesignTokens.Type.Body
                setTextColor(palette.textPrimary)
                setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
            })
            val checkNow = Button(this).apply {
                text = "Check now"
                textSize = DesignTokens.Type.Body
                isAllCaps = false
                setTextColor(palette.onPrimary)
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Chip))
                states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Chip))
                background = RippleDrawable(ColorStateList.valueOf(Color.argb(64, 255, 255, 255)), states, rounded(Color.WHITE, DesignTokens.Radius.Chip))
                setOnClickListener {
                    Engine.checkCleannessNow()
                    dialog.dismiss()
                }
            }
            content.addView(
                checkNow,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(DesignTokens.Component.MinTouchDp + 4)).apply {
                    setMargins(0, dp(DesignTokens.Space.S2), 0, 0)
                },
            )
            finishSheet(sheet, dialog, content)
            return
        }

        content.addView(ipCard(risk.ip))
        content.addView(scoreCard(risk))
        addCheckGroups(content, risk)
        content.addView(infoCard(risk))
        content.addView(TextView(this).apply {
            text = "Source Scamalytics"
            textSize = DesignTokens.Type.Small
            gravity = Gravity.END
            setTextColor(palette.textMuted)
            setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
        })
        finishSheet(sheet, dialog, content)
    }

    private fun finishSheet(sheet: LinearLayout, dialog: Dialog, content: LinearLayout) {
        val scroll = ScrollView(this).apply { addView(content) }
        sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        showSheet(dialog, sheet)
    }

    private fun sheetTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = DesignTokens.Type.SheetTitle
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(palette.textPrimary)
    }

    private fun sheetCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = DesignTokens.Component.CardPaddingDp
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        background = cardSurface()
    }

    private fun withTopMargin(view: View, marginDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, dp(marginDp), 0, 0)
        }

    private fun ipCard(ip: String): View {
        val card = sheetCard()
        card.addView(TextView(this).apply {
            text = "IP ADDRESS"
            textSize = DesignTokens.Type.Label
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textMuted)
        })
        card.addView(TextView(this).apply {
            text = ip
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, 0)
            runCatching { fontFeatureSettings = "tnum" }
        })
        return card
    }

    private fun scoreCard(risk: Cleanness.Result): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val card = sheetCard()
        val score = risk.fraudScore
        val scoreColor = Cleanness.scoreColor(score)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val number = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        number.addView(TextView(this).apply {
            text = score.toString()
            textSize = 40f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(scoreColor)
            runCatching { fontFeatureSettings = "tnum" }
        })
        number.addView(TextView(this).apply {
            text = " / 100"
            textSize = DesignTokens.Type.Body
            setTextColor(palette.textMuted)
            setPadding(0, 0, 0, dp(6))
            runCatching { fontFeatureSettings = "tnum" }
        })
        head.addView(number, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // The risk level as a chip tinted with the score color.
        head.addView(TextView(this).apply {
            text = when (risk.level) {
                Cleanness.Level.LOW -> "Low risk"
                Cleanness.Level.MEDIUM -> "Medium risk"
                Cleanness.Level.HIGH -> "High risk"
                Cleanness.Level.VERY_HIGH -> "Very high risk"
            }
            textSize = DesignTokens.Type.Small
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(DesignTokens.readableOn(scoreColor))
            setPadding(dp(DesignTokens.Space.S1), dp(5), dp(DesignTokens.Space.S1), dp(5))
            background = rounded(scoreColor, DesignTokens.Radius.Chip)
        })
        card.addView(head)
        card.addView(TextView(this).apply {
            text = "Fraud score"
            textSize = DesignTokens.Type.Small
            setTextColor(palette.textMuted)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, dp(DesignTokens.Space.S1))
        })
        // Bettbox's gradient bar: the full green-to-red gradient dimmed
        // as the track, full strength up to the score, and a ring marker
        // at the score position.
        val bar = FrameLayout(this)
        val gradient = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, Cleanness.gradientColors())
        gradient.cornerRadius = dp(5).toFloat()
        val trackView = View(this).apply {
            background = gradient
            alpha = 0.22f
        }
        bar.addView(trackView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(10)))
        // The full-strength part: a full-width gradient inside a clip
        // frame only as wide as the score, so the colors sit at their
        // true positions and the bar is clipped at the score, not
        // stretched into it.
        val fillClip = FrameLayout(this).apply { clipChildren = true }
        val fillView = View(this).apply {
            val fillGradient = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, Cleanness.gradientColors())
            fillGradient.cornerRadius = dp(5).toFloat()
            background = fillGradient
        }
        fillClip.addView(fillView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(10)))
        bar.addView(fillClip, FrameLayout.LayoutParams(0, dp(10)))
        val marker = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(scoreColor)
                setStroke(dp(2), palette.card)
            }
        }
        bar.addView(marker, FrameLayout.LayoutParams(dp(16), dp(16)))
        bar.post {
            val w = bar.width
            if (w > 0) {
                fillView.layoutParams = FrameLayout.LayoutParams(w, dp(10))
                fillClip.layoutParams = FrameLayout.LayoutParams((w * score / 100f).toInt(), dp(10))
                val markerX = (w * score / 100f).toInt() - dp(8)
                marker.layoutParams = (marker.layoutParams as FrameLayout.LayoutParams).apply {
                    leftMargin = markerX.coerceIn(0, w - dp(16))
                    topMargin = -dp(3)
                }
            }
        }
        card.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(10)))
        val ends = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
        }
        ends.addView(TextView(this).apply {
            text = "Low risk"
            textSize = DesignTokens.Type.Small
            setTextColor(palette.textMuted)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        ends.addView(TextView(this).apply {
            text = "High risk"
            textSize = DesignTokens.Type.Small
            gravity = Gravity.END
            setTextColor(palette.textMuted)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(ends)
        wrap.addView(card, withTopMargin(card, DesignTokens.Space.S2))
        return wrap
    }

    private fun addCheckGroups(content: LinearLayout, risk: Cleanness.Result) {
        val groups = listOf(
            "datacenter" to "Hosting or proxy",
            "blacklist" to "Blacklist flags",
            "proxy" to "Proxy type",
        )
        // Bettbox's hit color: the error color when the score is over 10,
        // else its pinned amber (the gradient's middle stop).
        val hitColor = if (risk.fraudScore > 10) palette.danger else Cleanness.gradientColors()[1]
        for ((group, title) in groups) {
            val checks = risk.checks.filter { it.group == group }
            val isHomeCase = group == "datacenter" && risk.homeBroadband
            if (checks.isEmpty() && !isHomeCase) continue
            val card = sheetCard()
            card.addView(TextView(this).apply {
                text = title
                textSize = DesignTokens.Type.Label
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.textMuted)
                setPadding(0, 0, 0, dp(DesignTokens.Space.S1))
            })
            val flow = FlowLayout(this).apply {
                horizontalGap = dp(DesignTokens.Space.S1)
                verticalGap = dp(DesignTokens.Space.S1)
            }
            if (isHomeCase) {
                flow.addView(chip("✓ Premium Residential IP", Cleanness.scoreColor(0), filled = true))
            } else {
                for (check in checks) {
                    when (check.hit) {
                        true -> flow.addView(chip("! ${check.name}", hitColor, filled = false).apply {
                            typeface = Typeface.DEFAULT_BOLD
                        })
                        false -> flow.addView(chip("○ ${check.name}", palette.textMuted, filled = false))
                        null -> flow.addView(chip("? ${check.name}", palette.textMuted, filled = false))
                    }
                }
            }
            card.addView(flow)
            content.addView(card, withTopMargin(card, DesignTokens.Space.S2))
        }
    }

    private fun chip(label: String, color: Int, filled: Boolean): TextView = TextView(this).apply {
        text = label
        textSize = DesignTokens.Type.Small
        setPadding(dp(DesignTokens.Space.S1), dp(6), dp(DesignTokens.Space.S1), dp(6))
        if (filled) {
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(DesignTokens.readableOn(color))
            background = rounded(color, DesignTokens.Radius.Chip)
        } else {
            setTextColor(color)
            background = rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip, color)
        }
    }

    private fun infoCard(risk: Cleanness.Result): View {
        val card = sheetCard()
        val rows = ArrayList<Pair<String, String>>()
        val countryLabel = when {
            risk.countryName != null && risk.countryCode != null ->
                "${Countries.flagOf(risk.countryCode)} ${risk.countryName}"
            risk.countryName != null -> risk.countryName
            risk.countryCode != null -> "${Countries.flagOf(risk.countryCode)} ${Countries.nameOf(risk.countryCode)}"
            else -> null
        }
        if (countryLabel != null) rows.add("Country" to countryLabel)
        val provinceCity = listOfNotNull(risk.region, risk.city).joinToString(" · ")
        if (provinceCity.isNotEmpty()) rows.add("Province / City" to provinceCity)
        val orgAsn = listOfNotNull(risk.organization, risk.asn).joinToString(" · ")
        if (orgAsn.isNotEmpty()) rows.add("Organization / ASN" to orgAsn)
        // Bettbox hides the ISP row when it repeats the organization.
        if (risk.isp != null && risk.isp != risk.organization) rows.add("ISP" to risk.isp)
        if (risk.hostname != null) rows.add("Hostname" to risk.hostname)
        for ((index, row) in rows.withIndex()) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                if (index > 0) setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
            }
            line.addView(TextView(this).apply {
                text = row.first
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.textMuted)
            }, LinearLayout.LayoutParams(dp(140), LinearLayout.LayoutParams.WRAP_CONTENT))
            line.addView(TextView(this).apply {
                text = row.second
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.textPrimary)
                runCatching { fontFeatureSettings = "tnum" }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(line)
        }
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(card, withTopMargin(card, DesignTokens.Space.S2))
        return wrap
    }

    // ---------------------------------------------------------------- misc

    private fun toggle() {
        val active = Engine.phase != Engine.Phase.OFF && Engine.phase != Engine.Phase.FAILED
        if (active) {
            startService(Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_STOP))
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            startActivityForResult(prepare, 1)
        } else {
            startEngine()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) startEngine()
    }

    private fun startEngine() {
        val intent = Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_START)
        startForegroundService(intent)
    }

    private fun shareLog() {
        val file = LivingLog.exportFile(this)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share log"))
    }
}
