package app.wayout

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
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
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import app.wayout.engine.Cleanness
import app.wayout.engine.Engine
import app.wayout.engine.LivingLog
import app.wayout.proxy.Countries
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The one screen (user spec): header, the big on/off key, and directly
 * under the key's label ONE status rectangle with exactly three lines:
 * the proven exit's flag and country, its IP and latency (refreshed by
 * every heartbeat measurement), and the cleanness gauge as a Bettbox
 * style bar. Under it the Next exit pill, and at the very bottom the
 * country card that opens the selection menu. Tapping the rectangle
 * opens Bettbox's IP information sheet. Share log stays a minor
 * affordance; the living log itself is export-only.
 *
 * The serving config's identity is never displayed anywhere on this
 * screen: the user's traffic goes through the MASQUE entry and the exit
 * config is internal plumbing, so the user sees the exit's country, IP,
 * latency and cleanness only.
 *
 * All styling comes from DesignTokens, rebuilt on Material 3 with
 * Material You dynamic color (item 4): roles, type scale, shape scale,
 * state layers and emphasized motion. Nothing is left to theme
 * defaults: an unstyled button rendered invisible on the user's phone
 * once, and that bug does not come back.
 *
 * Sheets are M3 modal bottom sheets (SheetSession): they rise with the
 * emphasized easing while the scrim fades in, the drag handle actually
 * drags (item 5), and EVERY dismissal, drag, scrim tap, back press,
 * selection or programmatic, animates out the same way.
 */
class MainActivity : Activity() {
    private lateinit var palette: DesignTokens.Palette
    private var darkMode: Boolean = false
    private lateinit var heroKey: HeroKeyView
    private lateinit var keyLabel: TextView
    private lateinit var statusView: TextView
    private lateinit var glowBack: View
    private lateinit var glowFront: View
    private var glowOnFront: Boolean = true
    private var glowColorShown: Int = 0
    private var glowAnimator: ValueAnimator? = null
    private lateinit var statusCard: LinearLayout
    private lateinit var line1View: TextView
    private lateinit var line2View: TextView
    private lateinit var line3Row: LinearLayout
    private lateinit var percentView: TextView
    private lateinit var levelView: TextView
    private lateinit var gaugeBar: GradientBar
    private lateinit var nextExitButton: Button
    private lateinit var countryValueView: TextView
    private val handler = Handler(Looper.getMainLooper())

    // The latency shown on line 2; it tweens to each new heartbeat
    // measurement instead of snapping.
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
        palette = DesignTokens.palette(this, dark)
        val space = DesignTokens.Space

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(space.S3), dp(space.S4), dp(space.S3), dp(space.S3))
            setBackgroundColor(palette.surface)
            // The ambient glow overflows its section on purpose.
            clipChildren = false
        }

        // Header: the wordmark (M3 headlineLarge, light, no tracking).
        root.addView(TextView(this).apply {
            text = "WayOut"
            textSize = DesignTokens.Type.Wordmark
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            letterSpacing = DesignTokens.Type.WordmarkSpacing
            gravity = Gravity.CENTER
            setTextColor(palette.onSurface)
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
            setTextColor(palette.onSurface)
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
        // The live status line under the key label: a running caption
        // of the engine's current action (Engine.displayStatus), the
        // Aether stage while the entry rises, wave progress, proofs,
        // failovers, cleanness, entry events. Gone only while Off,
        // where the key label alone speaks.
        statusView = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            gravity = Gravity.CENTER
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.2f)
        }
        keyColumn.addView(
            statusView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(space.S1), 0, 0)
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

        // The status rectangle (item 1): one filled M3 card, three
        // lines. Line 1: flag + country. Line 2: exit IP + latency (or
        // the connect percentage while connecting). Line 3: the
        // cleanness gauge as a bar, Bettbox style, with the percent and
        // the level word. The whole rectangle opens the cleanness
        // sheet, as the old cleanness card did.
        statusCard = filledCard()
        statusCard.contentDescription = "Connection status. Tap for full IP information."
        line1View = TextView(this).apply {
            textSize = DesignTokens.Type.Status
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.onSurface)
            setLineSpacing(0f, 1.2f)
            runCatching { fontFeatureSettings = "tnum" }
        }
        statusCard.addView(line1View)
        line2View = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(space.S1 / 2), 0, 0)
            setLineSpacing(0f, 1.25f)
            runCatching { fontFeatureSettings = "tnum" }
        }
        statusCard.addView(line2View)
        line3Row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(space.S1), 0, 0)
        }
        percentView = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.onSurface)
            runCatching { fontFeatureSettings = "tnum" }
        }
        line3Row.addView(percentView)
        levelView = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(dp(space.S1), 0, 0, 0)
        }
        line3Row.addView(levelView)
        // The gauge's gradient runs red to green: the filled part is
        // clipped at the cleanness percent, so a clean exit fills green.
        gaugeBar = GradientBar(Cleanness.gradientColors().reversedArray())
        line3Row.addView(
            gaugeBar.root,
            LinearLayout.LayoutParams(0, dp(DesignTokens.Component.BarHeightDp), 1f).apply {
                setMargins(dp(space.S2), 0, 0, 0)
            },
        )
        statusCard.addView(line3Row)
        statusCard.setOnClickListener { showCleannessSheet() }
        root.addView(
            statusCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, dp(space.S3), 0, 0)
            },
        )

        // Next exit pill, directly beneath the rectangle: the same
        // rotation the notification's Next exit action runs
        // (Engine.nextExit). An M3 tonal button: secondaryContainer
        // fill, onSecondaryContainer text, full-round shape. In every
        // state but Connected it stays visible but disabled at reduced
        // alpha (chosen over hiding it, so the layout never jumps).
        nextExitButton = Button(this).apply {
            text = "Next exit"
            textSize = DesignTokens.Type.Detail
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            setTextColor(palette.onSecondaryContainer)
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(space.S2), dp(space.S1), dp(space.S2), dp(space.S1))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSecondaryContainer)),
                rounded(palette.secondaryContainer, DesignTokens.Radius.Full),
                rounded(Color.WHITE, DesignTokens.Radius.Full),
            )
            contentDescription = "Next exit. Switch to another tested exit."
            setOnClickListener { Engine.nextExit() }
        }
        root.addView(
            nextExitButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(space.S2), 0, 0)
            },
        )

        // Flexible space pushes the bottom block down.
        root.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        // Share log: deliberately minor, still a full touch target.
        val share = TextView(this).apply {
            text = "Share log"
            textSize = DesignTokens.Type.Detail
            gravity = Gravity.CENTER
            setTextColor(palette.primary)
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(space.S2), dp(space.S1), dp(space.S2), dp(space.S1))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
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

        // Country card at the very bottom: an M3 outlined card.
        val countryCard = outlinedCard()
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
            setTextColor(palette.onSurfaceVariant)
        })
        countryValueView = TextView(this).apply {
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setPadding(0, dp(2), 0, 0)
        }
        countryTexts.addView(countryValueView)
        countryCard.addView(countryTexts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        countryCard.addView(TextView(this).apply {
            text = "›"
            textSize = 26f
            setTextColor(palette.onSurfaceVariant)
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

    /** An M3 filled card: surfaceContainer, large radius, outlineVariant hairline, no shadow. */
    private fun filledCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = DesignTokens.Component.CardPaddingDp
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(DesignTokens.Radius.Card).toFloat()
            setColor(palette.surfaceContainer)
            setStroke(dp(1), palette.outlineVariant)
        }
        elevation = dp(DesignTokens.Component.CardElevationDp).toFloat()
    }

    /** An M3 outlined card: surface fill, outlineVariant border. */
    private fun outlinedCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = DesignTokens.Component.CardPaddingDp
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(DesignTokens.Radius.Card).toFloat()
            setColor(palette.surface)
            setStroke(dp(1), palette.outlineVariant)
        }
    }

    private fun rounded(color: Int, cornerDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(cornerDp).toFloat()
            setColor(color)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    /** The M3 pressed state layer of [on] at 12%, as a ripple color. */
    private fun rippleOf(on: Int): Int =
        Color.argb(
            (DesignTokens.StateLayer.Pressed * 255).roundToInt(),
            Color.red(on), Color.green(on), Color.blue(on),
        )

    /**
     * One static radial gradient per glow state: the state color at low
     * alpha in the center, fading to transparent at the radius. Near
     * invisible in light mode by design (the wash is a dark mode
     * pleasure; light mode keeps only a hint of it).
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

    // --------------------------------------------------- the gradient bar

    /**
     * Bettbox's gradient bar, shared by the status rectangle (line 3)
     * and the cleanness sheet's score card: the full gradient dimmed as
     * the track, full strength inside a clip frame only as wide as the
     * value (so colors sit at their true positions, clipped at the
     * value, never stretched into it), and a ring marker at the value.
     * Widths are applied on layout and on every setValue, so the bar is
     * correct at any width.
     */
    private inner class GradientBar(colors: IntArray) {
        val root: FrameLayout = FrameLayout(this@MainActivity)
        private val fillClip: FrameLayout = FrameLayout(this@MainActivity).apply { clipChildren = true }
        private val fillView: View = View(this@MainActivity)
        private val marker: View = View(this@MainActivity)
        private var fraction: Float = 0f
        private var markerColor: Int = Color.TRANSPARENT

        init {
            val h = dp(DesignTokens.Component.BarHeightDp)
            val track = View(this@MainActivity).apply {
                background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
                    cornerRadius = dp(5).toFloat()
                }
                alpha = 0.22f
            }
            root.addView(track, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h))
            fillView.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
                cornerRadius = dp(5).toFloat()
            }
            fillClip.addView(fillView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h))
            root.addView(fillClip, FrameLayout.LayoutParams(0, h))
            root.addView(
                marker,
                FrameLayout.LayoutParams(
                    dp(DesignTokens.Component.BarMarkerDp),
                    dp(DesignTokens.Component.BarMarkerDp),
                ),
            )
            root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyFraction() }
        }

        fun setValue(fraction: Float, markerColor: Int) {
            this.fraction = fraction.coerceIn(0f, 1f)
            this.markerColor = markerColor
            applyFraction()
        }

        private fun applyFraction() {
            val w = root.width
            if (w <= 0) return
            val h = dp(DesignTokens.Component.BarHeightDp)
            // The fill keeps the bar's full width inside the clip, so
            // the gradient is clipped at the value, not stretched.
            fillView.layoutParams = FrameLayout.LayoutParams(w, h)
            fillClip.layoutParams = FrameLayout.LayoutParams((w * fraction).toInt(), h)
            marker.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(markerColor)
                setStroke(dp(2), palette.surfaceContainer)
            }
            val markerSize = dp(DesignTokens.Component.BarMarkerDp)
            marker.layoutParams = (marker.layoutParams as FrameLayout.LayoutParams).apply {
                leftMargin = ((w * fraction).toInt() - markerSize / 2).coerceIn(0, w - markerSize)
                topMargin = (h - markerSize) / 2
            }
        }
    }

    // -------------------------------------------------------------- refresh

    private fun refresh() {
        val phase = Engine.phase
        val connected = phase == Engine.Phase.CONNECTED
        val connecting = phase == Engine.Phase.ENTRY || phase == Engine.Phase.LIST ||
            phase == Engine.Phase.TESTING || phase == Engine.Phase.PROVING
        val failed = phase == Engine.Phase.FAILED
        // The status line narrates the engine's current action at all
        // times; it is hidden only while Off.
        statusView.text = Engine.displayStatus
        statusView.visibility = if (phase == Engine.Phase.OFF) View.GONE else View.VISIBLE
        // The hero key is the M3 primary filled control in every state;
        // the state reads from the ring, the halo and the glow: a
        // luminous primary ring when connected, the determinate connect
        // arc while connecting, an error ring after a failure, a quiet
        // outlineVariant hairline while off.
        when {
            connected -> {
                keyLabel.text = "Disconnect"
                heroKey.contentDescription = "Disconnect"
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.primary, palette.outlineVariant, HeroKeyView.RingMode.STEADY, animate = true,
                )
                setGlow(palette.primary, animate = true)
            }
            connecting -> {
                keyLabel.text = "Connecting"
                heroKey.contentDescription = "Connecting. Tap to cancel."
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.primary, palette.outlineVariant, HeroKeyView.RingMode.SWEEP, animate = true,
                )
                heroKey.setProgress(Engine.connectPercent)
                setGlow(palette.primary, animate = true)
            }
            failed -> {
                keyLabel.text = "Connect"
                heroKey.contentDescription = "Connect"
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.error, palette.outlineVariant, HeroKeyView.RingMode.STEADY, animate = true,
                )
                setGlow(palette.error, animate = true)
            }
            else -> {
                keyLabel.text = "Connect"
                heroKey.contentDescription = "Connect"
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.outlineVariant, palette.outlineVariant, HeroKeyView.RingMode.HAIRLINE, animate = true,
                )
                setGlow(palette.primary, animate = true)
            }
        }
        // The status rectangle, one state at a time.
        when {
            connected && Engine.exitIp.isNotEmpty() -> {
                line1View.text = "${Countries.flagOf(Engine.exitCountry)} ${Countries.nameOf(Engine.exitCountry)}".trim()
                line1View.setTextColor(palette.onSurface)
                // Line 2's latency follows the heartbeat: Engine.pingMs
                // is written on every beat pass, and the number tweens
                // to each new measurement instead of snapping.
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
                                line2View.text = composeLine2()
                            }
                            start()
                        }
                    }
                }
                line2View.text = composeLine2()
                renderGauge()
            }
            connected -> {
                // Defensive only: since the PROVING gate, CONNECTED is
                // set only after a proof has landed and the exit fields
                // are never cleared while connected, so the branch above
                // is the one that renders. If this branch were ever
                // reached, it still shows the live status and the
                // heartbeat latency rather than a bare "Connected" over
                // an empty line.
                line1View.text = Engine.displayStatus
                line1View.setTextColor(palette.onSurface)
                line2View.text = if (Engine.pingMs > 0) "${Engine.pingMs} ms" else ""
                renderGauge()
            }
            connecting -> {
                stopPingTween()
                val selected = Countries.of(Engine.selectedCountryCode)
                line1View.text = if (selected != null) "${selected.flag} ${selected.name}" else "Automatic"
                line1View.setTextColor(palette.onSurface)
                line2View.text = "${Engine.connectPercent}%"
                dimGauge()
            }
            failed -> {
                stopPingTween()
                line1View.text = Engine.statusLine
                line1View.setTextColor(palette.error)
                line2View.text = ""
                dimGauge()
            }
            else -> {
                stopPingTween()
                line1View.text = "Not connected"
                line1View.setTextColor(palette.onSurfaceVariant)
                line2View.text = ""
                dimGauge()
            }
        }
        // Next exit pill: live only while connected.
        if (::nextExitButton.isInitialized) {
            nextExitButton.isEnabled = connected
            nextExitButton.alpha = if (connected) 1f else 0.45f
        }
        // Country card.
        val selected = Countries.of(Engine.selectedCountryCode)
        countryValueView.text = if (selected != null) {
            "${selected.flag} ${selected.name}"
        } else {
            "Automatic · priority pool"
        }
    }

    private fun stopPingTween() {
        pingAnimator?.cancel()
        pingAnimator = null
        pingTarget = -1
        pingShown = -1
    }

    /** Line 2 while connected: the exit IP and the latency as currently displayed (it tweens). */
    private fun composeLine2(): String =
        if (pingShown > 0) "${Engine.exitIp} · $pingShown ms" else Engine.exitIp

    /** Line 3 while connected: the cleanness percent, its level word, and the bar. */
    private fun renderGauge() {
        val percent = Engine.cleanPercent
        line3Row.alpha = 1f
        if (percent >= 0) {
            percentView.text = "$percent%"
            percentView.setTextColor(palette.onSurface)
            levelView.text = when (Engine.cleanLevel) {
                "LOW" -> "Low risk"
                "MEDIUM" -> "Medium risk"
                "HIGH" -> "High risk"
                "VERY_HIGH" -> "Very high risk"
                else -> ""
            }
            gaugeBar.setValue(percent / 100f, Cleanness.scoreColor(100 - percent))
        } else {
            percentView.text = "—"
            percentView.setTextColor(palette.onSurfaceVariant)
            levelView.text = "Not scored yet"
            gaugeBar.setValue(0f, palette.outlineVariant)
        }
    }

    /** Line 3 dormant: no numbers, the bar an empty dimmed track. */
    private fun dimGauge() {
        line3Row.alpha = 0.45f
        percentView.text = ""
        levelView.text = ""
        gaugeBar.setValue(0f, palette.outlineVariant)
    }

    // ---------------------------------------------------------------- sheets

    /**
     * An M3 modal bottom sheet session (item 5): a full-window dialog
     * whose scrim is a real view, so the scrim fade, the sheet's rise
     * and the drag all run on the app's own animators, in sync.
     *
     * Enter: the sheet rises from below with the emphasized-decelerate
     * curve while the scrim fades to its 32% on the same duration.
     * Exit: EVERY dismissal goes through [dismiss] (drag release past
     * the threshold or a downward flick, scrim tap, back press, a
     * selection, a button): the sheet slides down with the
     * emphasized-accelerate curve, the scrim fades with it, and the
     * dialog is dismissed only when the animation completes. There is
     * no instant-vanish path; the dialog is not cancelable by the
     * framework at all, so nothing can bypass the animation.
     *
     * Drag: the grab zone is the sheet's top 48dp (the M3 handle sits
     * in it). The sheet follows the finger 1:1 from the first pixel:
     * translation is set from the raw Y delta on every MOVE, with no
     * touch slop and no dead zone. Release past 25% of the sheet
     * height, or a downward flick, exits from the dragged position
     * (a flick keeps its velocity as the exit's duration); below the
     * threshold the sheet springs back with the emphasized-decelerate
     * curve. With the system animator scale at 0, sheets appear and
     * disappear instantly, as the reduced-motion rule requires.
     */
    private inner class SheetSession {
        private val dialog: Dialog
        private val scrim: View
        val sheet: LinearLayout
        private val sheetHeightPx: Int =
            (resources.displayMetrics.heightPixels * 0.78).toInt()
        private var dismissing = false
        private var sheetAnimator: ValueAnimator? = null
        private var animGen = 0
        private var dragStartRawY = 0f
        private var dragStartTranslation = 0f
        private var velocityTracker: VelocityTracker? = null

        init {
            val root = FrameLayout(this@MainActivity)
            scrim = View(this@MainActivity).apply {
                setBackgroundColor(palette.scrim)
                alpha = 0f
                setOnClickListener { dismiss() }
            }
            root.addView(
                scrim,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            sheet = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                val pad = DesignTokens.Component.SheetPaddingDp
                setPadding(dp(pad), 0, dp(pad), dp(DesignTokens.Space.S2))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    val r = dp(DesignTokens.Radius.SheetTop).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                    setColor(palette.surfaceContainerLow)
                }
                // Parked below the window until show() animates it in.
                translationY = sheetHeightPx.toFloat()
            }
            root.addView(
                sheet,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    sheetHeightPx,
                ).apply { gravity = Gravity.BOTTOM },
            )
            // The drag zone: the M3 handle (32dp, outlineVariant)
            // centered in the top 48dp, all of it grabbable.
            val dragZone = FrameLayout(this@MainActivity)
            val handle = View(this@MainActivity).apply {
                background = rounded(
                    palette.outlineVariant,
                    DesignTokens.Component.HandleHeightDp / 2,
                )
            }
            dragZone.addView(
                handle,
                FrameLayout.LayoutParams(
                    dp(DesignTokens.Component.HandleWidthDp),
                    dp(DesignTokens.Component.HandleHeightDp),
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
                    topMargin = dp(DesignTokens.Space.S1)
                },
            )
            dragZone.setOnTouchListener { _, event -> onDragTouch(event) }
            sheet.addView(
                dragZone,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(DesignTokens.Component.DragZoneDp),
                ),
            )
            dialog = Dialog(this@MainActivity)
            dialog.setContentView(root)
            // Not framework-cancelable: back and outside touches reach
            // the animated exit through our own handlers, never an
            // instant framework dismiss.
            dialog.setCancelable(false)
            dialog.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    true
                } else {
                    false
                }
            }
            dialog.window?.apply {
                setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                )
                setBackgroundDrawableResource(android.R.color.transparent)
                // The scrim is ours; the window adds no dim of its own.
                setDimAmount(0f)
            }
        }

        fun show() {
            dialog.show()
            if (!ValueAnimator.areAnimatorsEnabled()) {
                sheet.translationY = 0f
                scrim.alpha = DesignTokens.ScrimAlpha
                return
            }
            animateSheet(
                0f,
                DesignTokens.Motion.SheetEnterMs,
                DesignTokens.Motion.emphasizedDecelerate(),
                scaleByDistance = true,
                onEnd = null,
            )
        }

        /** The one and only way a sheet leaves. Safe to call twice. */
        fun dismiss() {
            if (dismissing || !dialog.isShowing) return
            dismissing = true
            if (!ValueAnimator.areAnimatorsEnabled()) {
                dialog.dismiss()
                return
            }
            animateSheet(
                sheetHeightPx.toFloat(),
                DesignTokens.Motion.SheetExitMs,
                DesignTokens.Motion.emphasizedAccelerate(),
                scaleByDistance = true,
                onEnd = { dialog.dismiss() },
            )
        }

        /**
         * Animates the sheet to [toY], the scrim fading in proportion.
         * Duration scales with the distance left to travel, so a
         * release mid-drag continues at the drag's own pace instead of
         * restarting from rest. A generation counter keeps a cancelled
         * animator's end callback from firing a stale completion.
         */
        private fun animateSheet(
            toY: Float,
            baseDurationMs: Long,
            interpolator: Interpolator,
            scaleByDistance: Boolean,
            onEnd: (() -> Unit)?,
        ) {
            val gen = ++animGen
            sheetAnimator?.cancel()
            val fromY = sheet.translationY
            val fraction = if (sheetHeightPx > 0) {
                (abs(toY - fromY) / sheetHeightPx).coerceIn(0f, 1f)
            } else {
                1f
            }
            val duration = if (scaleByDistance) {
                (baseDurationMs * fraction).toLong().coerceAtLeast(60L)
            } else {
                baseDurationMs
            }
            sheetAnimator = ValueAnimator.ofFloat(fromY, toY).apply {
                this.duration = duration
                this.interpolator = interpolator
                addUpdateListener { animator ->
                    val y = animator.animatedValue as Float
                    sheet.translationY = y
                    scrim.alpha = DesignTokens.ScrimAlpha *
                        (1f - (y / sheetHeightPx).coerceIn(0f, 1f))
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (gen == animGen) onEnd?.invoke()
                    }
                })
                start()
            }
        }

        private fun onDragTouch(event: MotionEvent): Boolean {
            // A sheet on its way out takes no new drags.
            if (dismissing) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Grabbing mid-animation (a rise, a spring-back)
                    // takes over from the current position, seamlessly.
                    animGen++
                    sheetAnimator?.cancel()
                    sheetAnimator = null
                    dragStartRawY = event.rawY
                    dragStartTranslation = sheet.translationY
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    // 1:1 from the first pixel: the raw delta, clamped
                    // at rest above, no slop, no dead zone.
                    val newT = (dragStartTranslation + (event.rawY - dragStartRawY))
                        .coerceAtLeast(0f)
                    sheet.translationY = newT
                    scrim.alpha = DesignTokens.ScrimAlpha *
                        (1f - (newT / sheetHeightPx).coerceIn(0f, 1f))
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    var velocityY = 0f
                    velocityTracker?.let { tracker ->
                        tracker.addMovement(event)
                        tracker.computeCurrentVelocity(1000)
                        velocityY = tracker.yVelocity
                        tracker.recycle()
                    }
                    velocityTracker = null
                    val flickPxPerSec = dp(400).toFloat()
                    if (sheet.translationY > sheetHeightPx * 0.25f || velocityY > flickPxPerSec) {
                        dismissing = true
                        if (!ValueAnimator.areAnimatorsEnabled()) {
                            dialog.dismiss()
                        } else {
                            // The exit continues from the dragged
                            // position; a flick's velocity becomes the
                            // exit's pace rather than restarting it.
                            val remaining = sheetHeightPx - sheet.translationY
                            val byVelocity = if (velocityY > 1f) {
                                (remaining / velocityY * 1000f).toLong()
                            } else {
                                DesignTokens.Motion.SheetExitMs
                            }
                            animateSheet(
                                sheetHeightPx.toFloat(),
                                byVelocity.coerceIn(100L, DesignTokens.Motion.SheetExitMs),
                                DesignTokens.Motion.emphasizedAccelerate(),
                                scaleByDistance = false,
                                onEnd = { dialog.dismiss() },
                            )
                        }
                    } else {
                        animateSheet(
                            0f,
                            DesignTokens.Motion.SpringBackMs,
                            DesignTokens.Motion.emphasizedDecelerate(),
                            scaleByDistance = true,
                            onEnd = null,
                        )
                    }
                }
            }
            return true
        }
    }

    private fun showCountryDialog() {
        val session = SheetSession()
        val sheet = session.sheet
        sheet.addView(TextView(this).apply {
            text = "Exit country"
            textSize = DesignTokens.Type.SheetTitle
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.onSurface)
        })
        sheet.addView(TextView(this).apply {
            text = "Only exits proven to be in the country are used. With none working, the priority pool serves instead."
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, dp(DesignTokens.Space.S1))
            setLineSpacing(0f, 1.25f)
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(countryRow(session, null, "Automatic", "Priority pool, North America and Europe first"))
        for (country in Countries.ALL) {
            list.addView(countryRow(session, country.code, "${country.flag}  ${country.name}", null))
        }
        val scroll = ScrollView(this).apply { addView(list) }
        sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        session.show()
    }

    private fun countryRow(session: SheetSession, code: String?, label: String, sub: String?): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
            states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
            background = states
            setOnClickListener {
                Engine.setCountry(this@MainActivity, code)
                session.dismiss()
                refresh()
            }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = label
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
        })
        if (sub != null) {
            texts.addView(TextView(this).apply {
                text = sub
                textSize = DesignTokens.Type.Small
                setTextColor(palette.onSurfaceVariant)
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (Engine.selectedCountryCode == code) {
            row.addView(TextView(this).apply {
                text = "✓"
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.primary)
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
        val session = SheetSession()
        val sheet = session.sheet
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        if (Engine.phase != Engine.Phase.CONNECTED) {
            content.addView(sheetTitle("IP information"))
            content.addView(TextView(this).apply {
                text = "Not connected"
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
                setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
            })
            content.addView(TextView(this).apply {
                text = "Connect first. The exit's IP information appears here."
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.onSurfaceVariant)
                setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, 0)
            })
            finishSheet(session, content)
            return
        }

        val risk = Engine.exitRisk
        if (risk == null) {
            if (Engine.exitIp.isNotEmpty()) content.addView(ipCard(Engine.exitIp))
            content.addView(TextView(this).apply {
                text = "This exit has not been scored yet."
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
                setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
            })
            val checkNow = Button(this).apply {
                text = "Check now"
                textSize = DesignTokens.Type.Body
                isAllCaps = false
                setTextColor(palette.onPrimary)
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
                states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
                background = RippleDrawable(ColorStateList.valueOf(Color.argb(64, 255, 255, 255)), states, rounded(Color.WHITE, DesignTokens.Radius.Full))
                setOnClickListener {
                    Engine.checkCleannessNow()
                    session.dismiss()
                }
            }
            content.addView(
                checkNow,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(DesignTokens.Component.MinTouchDp + 4)).apply {
                    setMargins(0, dp(DesignTokens.Space.S2), 0, 0)
                },
            )
            finishSheet(session, content)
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
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
        })
        finishSheet(session, content)
    }

    private fun finishSheet(session: SheetSession, content: LinearLayout) {
        val scroll = ScrollView(this).apply { addView(content) }
        session.sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        session.show()
    }

    private fun sheetTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = DesignTokens.Type.SheetTitle
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(palette.onSurface)
    }

    private fun sheetCard(): LinearLayout = filledCard()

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
            setTextColor(palette.onSurfaceVariant)
        })
        card.addView(TextView(this).apply {
            text = ip
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.onSurface)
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
            setTextColor(palette.onSurfaceVariant)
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
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, dp(DesignTokens.Space.S1))
        })
        // Bettbox's gradient bar, the shared builder: fraud colors at
        // their true positions, clipped at the score, ring marker there.
        val bar = GradientBar(Cleanness.gradientColors())
        bar.setValue(score / 100f, scoreColor)
        card.addView(
            bar.root,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(DesignTokens.Component.BarHeightDp),
            ),
        )
        val ends = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
        }
        ends.addView(TextView(this).apply {
            text = "Low risk"
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        ends.addView(TextView(this).apply {
            text = "High risk"
            textSize = DesignTokens.Type.Small
            gravity = Gravity.END
            setTextColor(palette.onSurfaceVariant)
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
        val hitColor = if (risk.fraudScore > 10) palette.error else Cleanness.gradientColors()[1]
        for ((group, title) in groups) {
            val checks = risk.checks.filter { it.group == group }
            val isHomeCase = group == "datacenter" && risk.homeBroadband
            if (checks.isEmpty() && !isHomeCase) continue
            val card = sheetCard()
            card.addView(TextView(this).apply {
                text = title
                textSize = DesignTokens.Type.Label
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.onSurfaceVariant)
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
                        false -> flow.addView(chip("○ ${check.name}", palette.onSurfaceVariant, filled = false))
                        null -> flow.addView(chip("? ${check.name}", palette.onSurfaceVariant, filled = false))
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
                setTextColor(palette.onSurfaceVariant)
            }, LinearLayout.LayoutParams(dp(140), LinearLayout.LayoutParams.WRAP_CONTENT))
            line.addView(TextView(this).apply {
                text = row.second
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.onSurface)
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
