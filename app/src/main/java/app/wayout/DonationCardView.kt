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
 * the background travels.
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
 * loudest surface in the panel, which is the point.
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

    private val glow = GlowDrawable(
        stops = gradientStops(palette),
        strokeColor = alphaOf(palette.onPrimary, 0.35f),
        cornerRadiusPx = cornerRadiusPx,
    )

    private var animator: ValueAnimator? = null
    private var glowWanted = true
    private var lastDrawMs = 0L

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
                alphaOf(palette.onPrimary, DesignTokens.StateLayer.Pressed),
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
    fun stopGlow() {
        glowWanted = false
        updateGlow()
    }

    /** The card is uncovered again: let the flow resume where it froze. */
    fun startGlow() {
        glowWanted = true
        updateGlow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateGlow()
    }

    override fun onDetachedFromWindow() {
        // Cancel, never just pause: a detached card must hold
        // no animator the choreographer still ticks. The phase
        // survives in the drawable, and the next attach seeks
        // a fresh animator back to it.
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateGlow()
    }

    override fun setVisibility(visibility: Int) {
        super.setVisibility(visibility)
        updateGlow()
    }

    private fun updateGlow() {
        val shouldRun = glowWanted && isAttachedToWindow &&
            windowVisibility == VISIBLE && visibility == VISIBLE &&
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

    /**
     * The flowing background: one wide mirrored linear
     * gradient translated by phase, plus two drifting radial
     * glow spots. The gradient spans twice the card width and
     * mirrors at its ends, so translating it by two spans is
     * an exact repeat and the loop never jumps.
     */
    private class GlowDrawable(
        private val stops: IntArray,
        private val strokeColor: Int,
        private val cornerRadiusPx: Float,
    ) : Drawable() {

        /** Flow position, 0 to 1. Starts mid-mix so a static card still shows all three hues. */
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
            // Diagonal travel: the hues cross the card corner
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
            // Two glow spots drifting against each other on
            // the same phase, white at a tenth strength: the
            // contrast budget above already pays for them.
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
                alphaOf(Color.WHITE, 0.10f), Color.TRANSPARENT,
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
    }

    companion object {
        /** One full flow loop. Slow on purpose: glow, not a screensaver. */
        private const val FLOW_MS = 20_000L

        /** Redraw throttle: about 20 frames a second. */
        private const val FRAME_MS = 50L

        private fun alphaOf(color: Int, alpha: Float): Int = Color.argb(
            (alpha * 255f).roundToInt(),
            Color.red(color), Color.green(color), Color.blue(color),
        )

        /** WCAG relative luminance, the contrast yardstick. */
        private fun luminance(color: Int): Float {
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
        private fun gradientStops(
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
