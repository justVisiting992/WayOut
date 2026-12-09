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
import android.view.View
import android.view.animation.DecelerateInterpolator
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
 * breathes (a slow scale/alpha pulse) while an arc sweeps. One animator
 * drives both the pulse and the sweep, and it runs only in the
 * Connecting state.
 *
 * Motion discipline: every animation honors the system animator scale.
 * With animators disabled, colors snap, the sweep stands still as a
 * static arc, and [setMotionEnabled] stops the pulse outright (the
 * activity calls it from onStop, so nothing animates while paused).
 */
class HeroKeyView(context: Context) : View(context) {

    enum class RingMode { HAIRLINE, STEADY, SWEEP }

    private val density: Float = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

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
    private var sweepAngle: Float = 300f
    private var pulse: Float = 0f
    private var motionEnabled: Boolean = true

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

    private var shaderKey: Long = Long.MIN_VALUE
    private var discShader: LinearGradient? = null

    init {
        isClickable = true
        isFocusable = true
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
                sweepAngle = (Math.toDegrees(theta) - 90.0).toFloat()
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

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        colorAnimator?.cancel()
        stopSweep()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!colorsReady) return
        val cx = width / 2f
        val cy = height / 2f
        val haloR = min(width, height) / 2f - dp(1f)
        val discR = haloR - dp(DesignTokens.Component.KeyHaloDp.toFloat())

        // Soft shadow under the disc (drawn, so the key needs no layered
        // elevation shadows).
        canvas.drawCircle(cx, cy + dp(3f), discR, shadowPaint)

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
        val effFill = if (isPressed) pressedFill else fill
        val key = (effFill.toLong() shl 32) or (width.toLong() shl 16) or height.toLong()
        if (key != shaderKey || discShader == null) {
            discShader = LinearGradient(
                0f, cy - discR, 0f, cy + discR,
                lighten(effFill), effFill, Shader.TileMode.CLAMP,
            )
            shaderKey = key
        }
        discPaint.shader = discShader
        canvas.drawCircle(cx, cy, discR, discPaint)
        discPaint.shader = null

        // The ring.
        when (mode) {
            RingMode.HAIRLINE -> {
                ringPaint.strokeWidth = dp(1.5f)
                ringPaint.color = hairlineColor
                ringPaint.alpha = 255
                canvas.drawCircle(cx, cy, discR - dp(0.75f), ringPaint)
            }
            RingMode.STEADY -> {
                ringPaint.strokeWidth = dp(DesignTokens.Component.KeyRingStrokeDp.toFloat())
                ringPaint.color = ringColor
                ringPaint.alpha = 255
                canvas.drawCircle(cx, cy, discR - dp(DesignTokens.Component.KeyRingStrokeDp / 2f), ringPaint)
            }
            RingMode.SWEEP -> {
                ringPaint.strokeWidth = dp(1.5f)
                ringPaint.color = hairlineColor
                ringPaint.alpha = 255
                canvas.drawCircle(cx, cy, discR - dp(0.75f), ringPaint)
                val r = discR - dp(DesignTokens.Component.KeyRingStrokeDp / 2f)
                val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                ringPaint.strokeWidth = dp(DesignTokens.Component.KeyRingStrokeDp.toFloat())
                ringPaint.color = ringColor
                ringPaint.alpha = if (sweepAnimator != null) (190f + 65f * pulse).roundToInt() else 255
                canvas.drawArc(oval, sweepAngle, 100f, false, ringPaint)
                ringPaint.alpha = 255
            }
        }

        // The power glyph, drawn: an arc open at the top and a vertical
        // stem. Never an emoji.
        val stroke = dp(3.5f)
        glyphPaint.color = glyphColor
        glyphPaint.strokeWidth = stroke
        val gr = dp(29f)
        val r = gr - stroke / 2f
        val oval = RectF(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(oval, -38f, 256f, false, glyphPaint)
        canvas.drawLine(cx, cy - r - stroke * 0.4f, cx, cy + r * 0.15f, glyphPaint)

        canvas.restore()
    }

    private fun lighten(color: Int): Int {
        fun scale(channel: Int): Int = (channel * 1.08f).roundToInt().coerceAtMost(255)
        return Color.rgb(
            scale(Color.red(color)), scale(Color.green(color)), scale(Color.blue(color)),
        )
    }
}

/**
 * The cleanness ring in the card (elevation pass): a track circle and
 * an arc that sweeps to the cleanness percent, colored with Bettbox's
 * score color. The percent number itself is a TextView centered over
 * this view by the activity; [valueListener] reports the displayed
 * value on every animation frame so the number tweens with the arc.
 * An unscored state (percent below zero) draws the track only.
 */
class CleanRingView(context: Context) : View(context) {

    private val density: Float = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private var trackColor: Int = 0
    private var arcColor: Int = 0
    private var shown: Float = 0f
    private var target: Int = -1
    private var animator: ValueAnimator? = null

    /** Fires with the displayed percent whenever it changes, snap or sweep. */
    var valueListener: ((Float) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    fun setColors(track: Int, arc: Int) {
        if (track == trackColor && arc == arcColor) return
        trackColor = track
        arcColor = arc
        invalidate()
    }

    fun setPercent(percent: Int, animate: Boolean) {
        if (percent == target) return
        target = percent
        if (percent < 0 || !animate || !ValueAnimator.areAnimatorsEnabled()) {
            animator?.cancel()
            animator = null
            shown = if (percent < 0) 0f else percent.toFloat()
            valueListener?.invoke(shown)
            invalidate()
            return
        }
        val from = shown
        animator?.cancel()
        animator = ValueAnimator.ofFloat(from, percent.toFloat()).apply {
            duration = DesignTokens.Component.RingSweepMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                shown = a.animatedValue as Float
                valueListener?.invoke(shown)
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stroke = dp(DesignTokens.Component.CleanRingStrokeDp.toFloat())
        val cx = width / 2f
        val cy = height / 2f
        val r = (min(width, height) - stroke) / 2f - dp(1f)
        if (r <= 0) return
        trackPaint.strokeWidth = stroke
        trackPaint.color = trackColor
        canvas.drawCircle(cx, cy, r, trackPaint)
        if (target >= 0 && shown > 0f) {
            arcPaint.strokeWidth = stroke
            arcPaint.color = arcColor
            val oval = RectF(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(oval, -90f, shown * 3.6f, false, arcPaint)
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}
