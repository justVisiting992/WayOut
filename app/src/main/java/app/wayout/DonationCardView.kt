// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The About donation card (user order 2026-12-21): the one
 * card that does not look like the others. A saturated
 * primary into secondary into tertiary gradient flows slowly
 * behind constant text, with two soft white glow spots
 * drifting against it, so the eye lands here first in every
 * theme. The text itself never moves, fades or scales: only
 * the background travels. The announcement dialogue wears
 * the same flowing background through [FlowingGlowDrawable]
 * and [FlowingGlowController], so the two surfaces glow with
 * one road, one contrast budget and one battery rule.
 *
 * Contrast is the design constraint, checked numerically over
 * every palette the app ships (Obsidian, Daylight, pure
 * black, the seven accents in light, dark and pure black):
 * primary, secondary and tertiary always share one lightness
 * band, bright with near-black onPrimary in dark themes, mid
 * with white onPrimary in light ones. Light themes deepen
 * each stop 28 percent toward black, because raw Daylight
 * emerald under white text is only 3.8:1; deepened, the worst
 * point of the whole flow, glow spot included, stays at or
 * above 4.9:1 for the onPrimary text and heart. Pure black
 * needs no help: the bright gradient on true black is the
 * loudest surface in the panel, which is the point. Anything
 * standing on the flow therefore wears onPrimary, never the
 * surface text colors.
 *
 * Battery: the flow runs only while the card is attached,
 * visible and wanted. About pausing it on dismiss and while
 * the donation dialogue covers it is [stopGlow]; detach,
 * window hide and visibility change pause it here. The
 * animator throttles redraws to about 20 a second and one
 * full flow takes 20 seconds, so the cost is a small
 * gradient repaint, never a per-frame layout. With animators
 * disabled system-wide (reduced motion) no animator is
 * created at all and the card wears the same gradient,
 * standing still.
 */
class DonationCardView(
    context: Context,
    palette: DesignTokens.Palette,
    cornerRadiusPx: Float,
) : FrameLayout(context) {

    /** Text and heart color on the gradient: the palette's own onPrimary. */
    val onCardColor: Int = palette.onPrimary

    private val glow = FlowingGlowDrawable(palette, cornerRadiusPx)
    private val glowController = FlowingGlowController(this, glow)

    init {
        background = glow
        isClickable = true
        isFocusable = true
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(
                    0, 0, view.width, view.height, cornerRadiusPx,
                )
            }
        }
        // The press ripple rides in the foreground so it flows
        // over the gradient and under nothing else; the mask
        // keeps it inside the card's corners.
        foreground = RippleDrawable(
            ColorStateList.valueOf(
                flowingGlowAlphaOf(
                    palette.onPrimary,
                    DesignTokens.StateLayer.Pressed,
                ),
            ),
            null,
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerRadiusPx
                setColor(Color.WHITE)
            },
        )
    }

    /** About is leaving, or the dialogue covers the card: freeze the flow. */
    fun stopGlow() = glowController.stop()

    /** The card is uncovered again: let the flow resume where it froze. */
    fun startGlow() = glowController.start()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        glowController.update()
    }

    override fun onDetachedFromWindow() {
        glowController.detach()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        glowController.update()
    }

    override fun setVisibility(visibility: Int) {
        super.setVisibility(visibility)
        glowController.update()
    }
}

/**
 * Drives one [FlowingGlowDrawable] behind one view: the
 * donation card and the announcement panel share it. The
 * flow runs only while the view is attached, its window and
 * the view itself are visible, the owner still wants it
 * ([start] and [stop], the dismiss and covered roads), and
 * animators are enabled system-wide. Redraws throttle to
 * about 20 a second and one full flow takes 20 seconds, so
 * the cost is a small gradient repaint, never a per-frame
 * layout, and only the background invalidates: text standing
 * on the flow never moves. With animators disabled (reduced
 * motion) no animator is created at all and the same
 * gradient stands still. The phase survives every pause in
 * the drawable, so resuming continues where it froze.
 */
internal class FlowingGlowController(
    private val view: View,
    private val glow: FlowingGlowDrawable,
) {
    private var animator: ValueAnimator? = null
    private var glowWanted = true
    private var lastDrawMs = 0L

    /** The owner is leaving or covered: freeze the flow. */
    fun stop() {
        glowWanted = false
        update()
    }

    /** The owner stands visible again: resume where it froze. */
    fun start() {
        glowWanted = true
        update()
    }

    /**
     * Detach cancels, never just pauses: a detached view must
     * hold no animator the choreographer still ticks. The
     * phase survives in the drawable, and the next attach
     * seeks a fresh animator back to it.
     */
    fun detach() {
        animator?.cancel()
        animator = null
    }

    fun update() {
        val shouldRun = glowWanted && view.isAttachedToWindow &&
            view.windowVisibility == View.VISIBLE &&
            view.visibility == View.VISIBLE &&
            ValueAnimator.areAnimatorsEnabled()
        if (!shouldRun) {
            animator?.pause()
            return
        }
        val current = animator ?: ValueAnimator.ofFloat(0f, 1f).apply {
            duration = FLOW_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { animation ->
                glow.phase = animation.animatedValue as Float
                // About 20 redraws a second: the flow is slow
                // enough that 60 would only burn battery
                // repainting a gradient nobody can see move.
                val now = SystemClock.uptimeMillis()
                if (now - lastDrawMs >= FRAME_MS) {
                    lastDrawMs = now
                    glow.invalidateSelf()
                }
            }
            animator = this
        }
        if (!current.isStarted) {
            current.currentPlayTime =
                (glow.phase * FLOW_MS).toLong()
            current.start()
        } else if (current.isPaused) {
            current.resume()
        }
    }

    private companion object {
        /** One full flow loop. Slow on purpose: glow, not a screensaver. */
        const val FLOW_MS = 20_000L

        /** Redraw throttle: about 20 frames a second. */
        const val FRAME_MS = 50L
    }
}

/**
 * The flowing background itself: one wide mirrored linear
 * gradient translated by phase, plus two drifting radial
 * glow spots. The gradient spans twice the surface width and
 * mirrors at its ends, so translating it by two spans is an
 * exact repeat and the loop never jumps. Text on it wears
 * the palette onPrimary; the contrast budget is in
 * [DonationCardView]'s note and binds every wearer.
 */
internal class FlowingGlowDrawable(
    palette: DesignTokens.Palette,
    private val cornerRadiusPx: Float,
) : Drawable() {

    private val stops: IntArray = gradientStops(palette)
    private val strokeColor: Int =
        flowingGlowAlphaOf(palette.onPrimary, 0.35f)

    /** Flow position, 0 to 1. Starts mid-mix so a static surface still shows all three hues. */
    var phase: Float = 0.18f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = strokeColor
    }
    private val clipPath = Path()
    private val matrix = Matrix()
    private var gradient: LinearGradient? = null
    private var spanPx = 0f

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        if (width <= 0f || height <= 0f) return
        spanPx = width * 2f
        // Diagonal travel: the hues cross the surface corner
        // to corner instead of sliding in flat bands.
        gradient = LinearGradient(
            0f, 0f, spanPx, height * 0.6f,
            stops, null, Shader.TileMode.MIRROR,
        )
        fillPaint.shader = gradient
        clipPath.reset()
        clipPath.addRoundRect(
            RectF(bounds), cornerRadiusPx, cornerRadiusPx,
            Path.Direction.CW,
        )
    }

    override fun draw(canvas: Canvas) {
        val bounds = bounds
        if (bounds.isEmpty || gradient == null) return
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        canvas.save()
        canvas.clipPath(clipPath)
        matrix.setTranslate(-phase * 2f * spanPx, 0f)
        gradient?.setLocalMatrix(matrix)
        canvas.drawRect(bounds, fillPaint)
        // Two glow spots drifting against each other on the
        // same phase, white at a tenth strength: the contrast
        // budget above already pays for them.
        val drift = sin(phase * 2f * PI).toFloat()
        drawGlow(
            canvas,
            cx = width * (0.22f + 0.14f * drift),
            cy = height * 0.15f,
            radius = width * 0.55f,
        )
        drawGlow(
            canvas,
            cx = width * (0.82f - 0.14f * drift),
            cy = height * 0.95f,
            radius = width * 0.5f,
        )
        canvas.restore()
        strokePaint.strokeWidth =
            (bounds.width() / 340f).coerceIn(1f, 3f)
        val inset = strokePaint.strokeWidth / 2f
        canvas.drawRoundRect(
            RectF(
                bounds.left + inset, bounds.top + inset,
                bounds.right - inset, bounds.bottom - inset,
            ),
            cornerRadiusPx, cornerRadiusPx, strokePaint,
        )
    }

    private fun drawGlow(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
    ) {
        glowPaint.shader = RadialGradient(
            cx, cy, radius,
            flowingGlowAlphaOf(Color.WHITE, 0.10f), Color.TRANSPARENT,
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, radius, glowPaint)
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        glowPaint.alpha = alpha
        strokePaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        glowPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE

    private companion object {
        /** WCAG relative luminance, the contrast yardstick. */
        fun luminance(color: Int): Float {
            fun channel(value: Int): Float {
                val c = value / 255f
                return if (c <= 0.03928f) {
                    c / 12.92f
                } else {
                    ((c + 0.055f) / 1.055f).pow(2.4f)
                }
            }
            return 0.2126f * channel(Color.red(color)) +
                0.7152f * channel(Color.green(color)) +
                0.0722f * channel(Color.blue(color))
        }

        /**
         * The gradient stops, primary into secondary into
         * tertiary and back, so the mirrored flow is seamless.
         * Light text means a light theme, whose mid-tone stops
         * deepen toward black until white text clears 4.5:1
         * at every point of the flow; dark text means the
         * stops are already bright and stand as the palette
         * made them.
         */
        fun gradientStops(
            palette: DesignTokens.Palette,
        ): IntArray {
            val roles = intArrayOf(
                palette.primary, palette.secondary, palette.tertiary,
            )
            val adjusted = if (luminance(palette.onPrimary) > 0.35f) {
                roles.map {
                    DesignTokens.stateLayer(it, Color.BLACK, 0.28f)
                }.toIntArray()
            } else {
                roles
            }
            return intArrayOf(
                adjusted[0], adjusted[1], adjusted[2],
                adjusted[1], adjusted[0],
            )
        }
    }
}

/** A color at a fractional alpha, for glow strokes and ripples. */
internal fun flowingGlowAlphaOf(color: Int, alpha: Float): Int =
    Color.argb(
        (alpha * 255f).roundToInt(),
        Color.red(color), Color.green(color), Color.blue(color),
    )
