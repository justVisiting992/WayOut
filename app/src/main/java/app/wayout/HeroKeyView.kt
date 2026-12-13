package app.wayout

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The hero key (design elevation pass): one custom view, one draw pass.
 * It draws its own soft shadow, the state halo, the disc (a flat fill
 * with a whisper of vertical gradient), the state ring and the power
 * glyph on a single canvas, so the whole key costs one view and no
 * layered drawables.
 *
 * Ring language: Off is a quiet hairline in the border token; Connected
 * is a steady luminous stroke in the accent with a low-alpha halo
 * behind it; Failed tints the ring with the danger token; Connecting
 * breathes (a slow scale/alpha pulse in the halo) while the ring's arc
 * renders the connect percentage as a determinate sweep from the top
 * (setProgress, final interface batch item 3). One animator drives the
 * pulse, and it runs only in the Connecting state.
 *
 * Motion discipline: every animation honors the system animator scale.
 * With animators disabled, colors snap, the sweep stands still as a
 * static arc, and [setMotionEnabled] stops the pulse outright (the
 * activity calls it from onStop, so nothing animates while paused).
 */
class HeroKeyView(context: Context) : View(context) {

    enum class RingMode { HAIRLINE, STEADY, SWEEP }

    private val density: Float = resources.displayMetrics.density
    // Window width, not full display width: in split screen the key
    // scales to the half it actually gets.
    private fun dp(value: Float): Float {
        val widthDp = resources.configuration.screenWidthDp.toFloat()
            .takeIf { it > 0f } ?: (resources.displayMetrics.widthPixels / density)
        return value * density * (widthDp / 411f).coerceIn(0.85f, 1.15f)
    }

    // Displayed colors (mutated only by the transition animator or a snap).
    private var fill: Int = 0
    private var glyphColor: Int = 0
    private var ringColor: Int = 0
    // Targets of the last setVisual call, for snapping when paused.
    private var targetFill: Int = 0
    private var targetGlyph: Int = 0
    private var targetRing: Int = 0
    private var pressedFill: Int = 0
    private var hairlineColor: Int = 0
    private var mode: RingMode = RingMode.HAIRLINE
    private var colorsReady: Boolean = false

    private var colorAnimator: ValueAnimator? = null
    private var sweepAnimator: ValueAnimator? = null
    private var pulse: Float = 0f
    private var motionEnabled: Boolean = true

    /** The connect percentage as a 0..1 fraction, drawn by the SWEEP arc. */
    private var progress: Float = 0f

    /** Feeds the determinate arc while connecting (Engine.connectPercent). */
    fun setProgress(percent: Int) {
        val value = percent.coerceIn(0, 100) / 100f
        if (value == progress) return
        progress = value
        if (mode == RingMode.SWEEP) invalidate()
    }

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(46, 2, 6, 17)
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    // The state word (Connect, Connecting, Disconnect) drawn inside the
    // disc under the glyph, in the glyph's own color, so the key carries
    // its whole meaning in one place.
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = resources.getFont(if (L10n.isFa) R.font.vazirmatn_bold else R.font.rajdhani_bold)
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            DesignTokens.Type.KeyLabel,
            resources.displayMetrics,
        )
    }
    private var labelText: String = ""
    // Reused draw geometry and the label's base size: onDraw runs per
    // animation frame and must not allocate.
    private val arcOval = RectF()
    private val glyphOval = RectF()
    private val labelBasePx: Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        DesignTokens.Type.KeyLabel,
        resources.displayMetrics,
    )

    fun setLabel(text: String) {
        val shown = L10n.t(text)
        if (shown == labelText) return
        labelText = shown
        invalidate()
    }

    private var shaderKey: Long = Long.MIN_VALUE
    private var discShader: LinearGradient? = null

    init {
        isClickable = true
        isFocusable = true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(
        info: android.view.accessibility.AccessibilityNodeInfo,
    ) {
        super.onInitializeAccessibilityNodeInfo(info)
        // A canvas-drawn key still reads as a button to TalkBack; the
        // activity keeps contentDescription on the offered action.
        info.className = android.widget.Button::class.java.name
        info.isClickable = true
    }

    /**
     * Sets the key's state colors and ring mode. Color changes cross over
     * 250 ms (the token transition) when animating is allowed; the ring
     * mode applies at once.
     */
    fun setVisual(
        fill: Int,
        pressedFill: Int,
        glyph: Int,
        ring: Int,
        hairline: Int,
        mode: RingMode,
        animate: Boolean,
    ) {
        // Refresh calls this on a cadence: an unchanged visual
        // must not cancel a running cross-fade or redraw the key.
        if (colorsReady && fill == targetFill && glyph == targetGlyph &&
            ring == targetRing && pressedFill == this.pressedFill &&
            hairline == hairlineColor && mode == this.mode
        ) {
            return
        }
        this.pressedFill = pressedFill
        this.hairlineColor = hairline
        targetFill = fill
        targetGlyph = glyph
        targetRing = ring
        val first = !colorsReady
        colorsReady = true
        applyMode(mode)
        if (first || !animate || !ValueAnimator.areAnimatorsEnabled() ||
            (fill == this.fill && glyph == this.glyphColor && ring == this.ringColor)
        ) {
            colorAnimator?.cancel()
            colorAnimator = null
            snapToTargets()
            invalidate()
            return
        }
        val fromFill = this.fill
        val fromGlyph = this.glyphColor
        val fromRing = this.ringColor
        val evaluator = ArgbEvaluator()
        colorAnimator?.cancel()
        colorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DesignTokens.Component.TransitionMs
            interpolator = DesignTokens.Motion.emphasized()
            addUpdateListener { animator ->
                val f = animator.animatedValue as Float
                this@HeroKeyView.fill = evaluator.evaluate(f, fromFill, fill) as Int
                this@HeroKeyView.glyphColor = evaluator.evaluate(f, fromGlyph, glyph) as Int
                this@HeroKeyView.ringColor = evaluator.evaluate(f, fromRing, ring) as Int
                invalidate()
            }
            start()
        }
    }

    /** The activity gates motion with its lifecycle: paused means still. */
    fun setMotionEnabled(enabled: Boolean) {
        if (motionEnabled == enabled && enabled) return
        motionEnabled = enabled
        if (!enabled) {
            stopSweep()
            colorAnimator?.cancel()
            colorAnimator = null
            snapToTargets()
            invalidate()
        } else if (mode == RingMode.SWEEP) {
            startSweep()
        }
    }

    private fun snapToTargets() {
        fill = targetFill
        glyphColor = targetGlyph
        ringColor = targetRing
    }

    private fun applyMode(newMode: RingMode) {
        mode = newMode
        if (newMode == RingMode.SWEEP) startSweep() else stopSweep()
    }

    private fun startSweep() {
        if (sweepAnimator != null) return
        if (!motionEnabled || !ValueAnimator.areAnimatorsEnabled()) {
            pulse = 0f
            return
        }
        sweepAnimator = ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { animator ->
                val theta = (animator.animatedValue as Float).toDouble()
                // The pulse only: the arc itself is the determinate
                // connect percentage now, not a rotating sweep.
                pulse = ((1.0 - cos(theta)) / 2.0).toFloat()
                invalidate()
            }
            start()
        }
    }

    private fun stopSweep() {
        sweepAnimator?.cancel()
        sweepAnimator = null
        pulse = 0f
    }

    private var drawnPressed: Boolean = false

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        if (isPressed != drawnPressed) {
            drawnPressed = isPressed
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // The touch floor holds even when a short landscape or
        // split window shrinks the fraction-derived size.
        val floor = (DesignTokens.Component.MinTouchDp * density).toInt()
        setMeasuredDimension(
            resolveSize(maxOf(suggestedMinimumWidth, floor), widthMeasureSpec),
            resolveSize(maxOf(suggestedMinimumHeight, floor), heightMeasureSpec),
        )
    }

    override fun onDetachedFromWindow() {
        colorAnimator?.cancel()
        colorAnimator = null
        stopSweep()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mode == RingMode.SWEEP) startSweep()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!colorsReady) return
        val cx = width / 2f
        val cy = height / 2f
        // Everything inside scales with the disc itself, never a
        // fixed dp: the key shrinks on short screens and the glyph,
        // label, halo and strokes shrink in exact proportion.
        val unit = min(width, height) / 184f
        val haloR = min(width, height) / 2f - unit
        val discR = haloR - DesignTokens.Component.KeyHaloDp * unit

        // Soft shadow under the disc (drawn, so the key needs no layered
        // elevation shadows).
        canvas.drawCircle(cx, cy + 3f * unit, discR, shadowPaint)

        // Halo: a larger, low-alpha disc of the ring color behind the key.
        if (mode != RingMode.HAIRLINE) {
            val haloAlpha = when (mode) {
                RingMode.STEADY -> 30
                RingMode.SWEEP -> (14f + 22f * pulse).roundToInt()
                RingMode.HAIRLINE -> 0
            }
            haloPaint.color = Color.argb(
                haloAlpha,
                Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor),
            )
            canvas.drawCircle(cx, cy, haloR, haloPaint)
        }

        canvas.save()
        if (isPressed) canvas.scale(0.97f, 0.97f, cx, cy)

        // The disc: fill with a whisper of vertical gradient, top lighter.
        // Mid color-transition the fill changes every frame; rebuilding
        // the gradient each frame is churn for a 250 ms cross-fade, so
        // the transition paints flat and the gradient returns at rest
        // (and at once for the pressed fill, which snaps).
        val effFill = if (isPressed) pressedFill else fill
        if (!isPressed && effFill != targetFill) {
            discPaint.shader = null
            discPaint.color = effFill
        } else {
            val key = (effFill.toLong() shl 32) or (width.toLong() shl 16) or height.toLong()
            if (key != shaderKey || discShader == null) {
                discShader = LinearGradient(
                    0f, cy - discR, 0f, cy + discR,
                    lighten(effFill), effFill, Shader.TileMode.CLAMP,
                )
                shaderKey = key
            }
            discPaint.shader = discShader
        }
        canvas.drawCircle(cx, cy, discR, discPaint)
        discPaint.shader = null

        // The ring.
        when (mode) {
            RingMode.HAIRLINE -> {
                ringPaint.strokeWidth = 1.5f * unit
                ringPaint.color = hairlineColor
                ringPaint.alpha = 255
                canvas.drawCircle(cx, cy, discR - 0.75f * unit, ringPaint)
            }
            RingMode.STEADY -> {
                ringPaint.strokeWidth = DesignTokens.Component.KeyRingStrokeDp * unit
                ringPaint.color = ringColor
                ringPaint.alpha = 255
                canvas.drawCircle(cx, cy, discR - DesignTokens.Component.KeyRingStrokeDp / 2f * unit, ringPaint)
            }
            RingMode.SWEEP -> {
                ringPaint.strokeWidth = 1.5f * unit
                ringPaint.color = hairlineColor
                ringPaint.alpha = 255
                canvas.drawCircle(cx, cy, discR - 0.75f * unit, ringPaint)
                if (progress > 0f) {
                    val r = discR - DesignTokens.Component.KeyRingStrokeDp / 2f * unit
                    val oval = arcOval.apply { set(cx - r, cy - r, cx + r, cy + r) }
                    ringPaint.strokeWidth = DesignTokens.Component.KeyRingStrokeDp * unit
                    ringPaint.color = ringColor
                    ringPaint.alpha = if (sweepAnimator != null) (190f + 65f * pulse).roundToInt() else 255
                    val sweepSign = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f
                    canvas.drawArc(oval, -90f, sweepSign * progress * 360f, false, ringPaint)
                    ringPaint.alpha = 255
                }
            }
        }

        // The power glyph, drawn: an arc open at the top and a vertical
        // stem. Never an emoji. It rides above center so the glyph and
        // the state word under it read as one centered group.
        val stroke = 3.5f * unit
        glyphPaint.color = glyphColor
        glyphPaint.strokeWidth = stroke
        val gr = 29f * unit
        val r = gr - stroke / 2f
        val glyphCy = cy - 15f * unit
        val oval = glyphOval.apply { set(cx - r, glyphCy - r, cx + r, glyphCy + r) }
        canvas.drawArc(oval, -38f, 256f, false, glyphPaint)
        canvas.drawLine(cx, glyphCy - r - stroke * 0.4f, cx, glyphCy + r * 0.15f, glyphPaint)
        if (labelText.isNotEmpty()) {
            labelPaint.color = glyphColor
            labelPaint.textSize = labelBasePx * unit / density
            canvas.drawText(labelText, cx, glyphCy + gr + 22f * unit, labelPaint)
        }

        canvas.restore()
    }

    private fun lighten(color: Int): Int {
        fun scale(channel: Int): Int = (channel * 1.08f).roundToInt().coerceAtMost(255)
        return Color.rgb(
            scale(Color.red(color)), scale(Color.green(color)), scale(Color.blue(color)),
        )
    }
}
