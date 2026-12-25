// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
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
 * Ring language: Off is a quiet hairline in the border token; Failed
 * tints the ring with the danger token. Connecting has no narrow
 * ring at the disc edge (user order, 2026-12-16, after the blue
 * secondary ring read as a meaningless circle in every theme):
 * broken arc segments orbit outside the disc in the theme secondary
 * while the disc, glyph and label breathe, the shape the user
 * pointed at in a reference video that evening. Connected keeps
 * its luminous accent ring and adds a double-beat heartbeat, the
 * disc and halo swelling twice per cycle, so landing from the
 * orbit into the heartbeat reads as the tunnel coming alive.
 * One animator drives both motions, only in those two states.
 *
 * Motion discipline: every animation honors the system animator scale.
 * With animators disabled, colors snap, the arcs stand still, and
 * [setMotionEnabled] stops the motion outright (the activity calls
 * it from onStop, so nothing animates while paused). Battery saver
 * or a low RAM device stands the ambient orbit and heartbeat still
 * through [setAmbientStatic]: infinite decoration is the first
 * thing to stop, the state colors and label still stand.
 */
class HeroKeyView(context: Context) : View(context) {

    enum class RingMode { HAIRLINE, STEADY, CONNECTING, CONNECTED }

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
    private var motionAnimator: ValueAnimator? = null
    // Orbit angle in degrees while connecting; heartbeat phase
    // 0..1 while connected. One field, one animator, never both.
    private var orbitDegrees: Float = 0f
    private var pulse: Float = 0f
    private var motionEnabled: Boolean = true
    private var ambientStatic: Boolean = false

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
        typeface = when {
            L10n.isFa -> resources.getFont(R.font.vazirmatn_bold)
            L10n.usesPlatformSans -> android.graphics.Typeface.DEFAULT_BOLD
            else -> resources.getFont(R.font.rajdhani_bold)
        }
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

    // ---------------------------------------------------------- visual state and motion gate
    // MainActivity paints phase truth here; the view owns only
    // color targets, ring mode and one animator. Paused or
    // animators off means snap and still: decor never keeps
    // the CPU awake behind a live tunnel.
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
        if (first || !animate || !motionEnabled ||
            !ValueAnimator.areAnimatorsEnabled() ||
            (fill == this.fill && glyph == this.glyphColor && ring == this.ringColor)
        ) {
            // Paused snaps too: a refresh behind a stopped
            // activity must not run a color animator nobody
            // sees and leave the key mid-crossfade on return.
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
            // Same token as the glow crossfade it rides
            // with: two durations read as the disc and its
            // halo arriving at different moments.
            duration = DesignTokens.Component.GlowFadeMs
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

    /**
     * Battery saver or low RAM (AdaptivePolicy STATIC): the
     * orbit and heartbeat stand still at rest. The activity
     * re-reads the level on its refresh cadence, so toggling
     * battery saver lands without a restart either way.
     */
    fun setAmbientStatic(static: Boolean) {
        if (ambientStatic == static) return
        ambientStatic = static
        if (static) {
            stopMotion()
            invalidate()
        } else if (motionEnabled &&
            (mode == RingMode.CONNECTING || mode == RingMode.CONNECTED)
        ) {
            startMotion()
        }
    }

    /** The activity gates motion with its lifecycle: paused means still. */
    fun setMotionEnabled(enabled: Boolean) {
        if (motionEnabled == enabled && enabled) return
        motionEnabled = enabled
        if (!enabled) {
            stopMotion()
            colorAnimator?.cancel()
            colorAnimator = null
            snapToTargets()
            invalidate()
        } else if (mode == RingMode.CONNECTING || mode == RingMode.CONNECTED) {
            startMotion()
        }
    }

    private fun snapToTargets() {
        fill = targetFill
        glyphColor = targetGlyph
        ringColor = targetRing
    }

    private fun applyMode(newMode: RingMode) {
        val changed = newMode != mode
        mode = newMode
        if (newMode == RingMode.CONNECTING || newMode == RingMode.CONNECTED) {
            if (changed) {
                // A fresh landing starts its heartbeat from rest;
                // a fresh connect starts its orbit at the top.
                pulse = 0f
                orbitDegrees = 0f
                stopMotion()
            }
            startMotion()
        } else {
            stopMotion()
        }
    }

    private fun startMotion() {
        if (motionAnimator != null) return
        if (!motionEnabled || ambientStatic ||
            !ValueAnimator.areAnimatorsEnabled()
        ) {
            pulse = 0f
            return
        }
        // Connecting: one orbit every 2.4 s with the breath on
        // the same cycle. Connected: one heartbeat every 2.6 s,
        // two slow beats then a long rest, the lub-dub shape.
        // The user found the old 1.6 s cycle too hurried
        // (2026-12-17): longer intervals, gentler beats.
        val connecting = mode == RingMode.CONNECTING
        motionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (connecting) 2400 else 2600
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { animator ->
                val f = animator.animatedValue as Float
                if (connecting) {
                    orbitDegrees = f * 360f
                    pulse = ((1.0 - cos(f * 2.0 * Math.PI)) / 2.0).toFloat()
                } else {
                    pulse = heartbeat(f)
                }
                invalidate()
            }
            start()
        }
    }

    /**
     * Double-beat envelope: strong beat, softer beat, rest.
     * On the 2.6 s cycle the beats land near 0.29 s and
     * 0.86 s with wide envelopes, so each swell and fall
     * takes its time, and the rest after them runs past
     * a full second before the next pair.
     */
    private fun heartbeat(f: Float): Float {
        fun beat(center: Float, width: Float, height: Float): Float {
            val d = (f - center) / width
            return height * kotlin.math.exp(-d * d).toFloat()
        }
        return maxOf(beat(0.11f, 0.07f, 1f), beat(0.33f, 0.09f, 0.55f))
    }

    private fun stopMotion() {
        motionAnimator?.cancel()
        motionAnimator = null
        pulse = 0f
    }

    private var drawnPressed: Boolean = false
    private var pressFactor: Float = 1f
    private var pressAnimator: ValueAnimator? = null

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        if (isPressed != drawnPressed) {
            drawnPressed = isPressed
            // The dip rides the press tokens like every
            // other press in the app instead of snapping
            // in one frame while the glow fades.
            pressAnimator?.cancel()
            val target = if (isPressed) 0.97f else 1f
            if (!ValueAnimator.areAnimatorsEnabled()) {
                pressFactor = target
                invalidate()
                return
            }
            val from = pressFactor
            pressAnimator = ValueAnimator.ofFloat(from, target).apply {
                duration = if (isPressed) {
                    DesignTokens.Motion.PressMs
                } else {
                    DesignTokens.Motion.PressReleaseMs
                }
                interpolator = if (isPressed) {
                    DesignTokens.Motion.emphasized()
                } else {
                    DesignTokens.Motion.emphasizedDecelerate()
                }
                addUpdateListener {
                    pressFactor = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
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
        pressAnimator?.cancel()
        pressAnimator = null
        pressFactor = 1f
        drawnPressed = false
        colorAnimator?.cancel()
        colorAnimator = null
        // Snap on detach: the unchanged-visual guard in
        // setVisual would otherwise keep the intermediate
        // crossfade colors standing after reattach, because
        // the targets never changed.
        snapToTargets()
        stopMotion()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mode == RingMode.CONNECTING || mode == RingMode.CONNECTED) startMotion()
    }

    // ---------------------------------------------------------- draw pass
    // One canvas, no allocation per frame, geometry scaled
    // from the disc so rotation and split screen keep the
    // key, glyph, label and rings in proportion.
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
                RingMode.CONNECTING -> (16f + 30f * pulse).roundToInt()
                RingMode.CONNECTED -> (26f + 42f * pulse).roundToInt()
                RingMode.HAIRLINE -> 0
            }
            haloPaint.color = Color.argb(
                haloAlpha,
                Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor),
            )
            canvas.drawCircle(cx, cy, haloR, haloPaint)
        }

        canvas.save()
        // The button itself moves: connecting breathes slowly,
        // connected beats twice per cycle, press still dips.
        val breath = when (mode) {
            RingMode.CONNECTING -> 1f + 0.020f * pulse
            RingMode.CONNECTED -> 1f + 0.028f * pulse
            else -> 1f
        }
        val discScale = breath * pressFactor
        if (discScale != 1f) canvas.scale(discScale, discScale, cx, cy)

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
            RingMode.STEADY, RingMode.CONNECTED -> {
                ringPaint.strokeWidth = DesignTokens.Component.KeyRingStrokeDp * unit
                ringPaint.color = ringColor
                ringPaint.alpha = 255
                canvas.drawCircle(cx, cy, discR - DesignTokens.Component.KeyRingStrokeDp / 2f * unit, ringPaint)
            }
            RingMode.CONNECTING -> {
                // No ring at the disc edge. Three broken arc
                // segments orbit in the halo band instead, in
                // the theme secondary, lengths and alphas
                // staggered so the rotation reads at a glance.
                // RTL mirrors the orbit direction with the
                // layout, like every directional sign here.
                val r = discR + DesignTokens.Component.KeyHaloDp * 0.55f * unit
                val oval = arcOval.apply { set(cx - r, cy - r, cx + r, cy + r) }
                val dir = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f
                ringPaint.color = ringColor
                ringPaint.strokeWidth = 3.2f * unit
                // Unrolled, no allocation in the draw pass: this
                // view redraws per animation frame on every phone.
                ringPaint.alpha = 255
                canvas.drawArc(oval, -90f + dir * orbitDegrees, dir * 105f, false, ringPaint)
                ringPaint.alpha = 170
                canvas.drawArc(oval, -90f + dir * (orbitDegrees + 150f), dir * 62f, false, ringPaint)
                ringPaint.alpha = 110
                canvas.drawArc(oval, -90f + dir * (orbitDegrees + 248f), dir * 38f, false, ringPaint)
                ringPaint.alpha = 255
            }
        }

        // The power glyph, drawn: an arc open at the top and a vertical
        // stem. Never an emoji. It rides above center so the glyph and
        // the state word under it read as one centered group.
        val stroke = 3.5f * unit
        glyphPaint.color = glyphColor
        glyphPaint.alpha = when (mode) {
            RingMode.CONNECTING -> (205f + 50f * pulse).roundToInt()
            RingMode.CONNECTED -> (220f + 35f * pulse).roundToInt()
            else -> 255
        }
        glyphPaint.strokeWidth = stroke
        val gr = 29f * unit
        val r = gr - stroke / 2f
        val glyphCy = cy - 15f * unit
        val oval = glyphOval.apply { set(cx - r, glyphCy - r, cx + r, glyphCy + r) }
        canvas.drawArc(oval, -38f, 256f, false, glyphPaint)
        canvas.drawLine(cx, glyphCy - r - stroke * 0.4f, cx, glyphCy + r * 0.15f, glyphPaint)
        if (labelText.isNotEmpty()) {
            labelPaint.color = glyphColor
            labelPaint.alpha = glyphPaint.alpha
            // Fit the disc chord at the label baseline:
            // a long state word (Russian) or a large font
            // scale shrinks toward the floor instead of
            // spilling past the disc edge. Chord half width
            // at 36 units below center inside a 79 unit
            // disc is about 70 units; 132 leaves padding.
            val baseSize = labelBasePx * unit / density
            labelPaint.textSize = baseSize
            val desired = labelPaint.measureText(labelText)
            val available = 132f * unit
            if (desired > available) {
                // Fit the chord exactly: a floor above the
                // fitted size spilled long words past the
                // disc edge, which reads worse than a
                // smaller word inside it.
                labelPaint.textSize = baseSize * available / desired
            }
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
