// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * The exit-country card's flag wash: the proven or selected
 * country's whole flag fitted inside the card height at
 * the trailing end, melting toward the text through a
 * gradient mask across its own width, under a dark
 * surface scrim that keeps the card text legible over
 * any flag. The card is always dark (user order
 * 2026-12-25), so this view takes no theme flag: the
 * caller hands it the dark palette's surface color in
 * every theme. Two soft diagonal bands over the flag give
 * the waving-fabric feel of the reference photo without
 * photo assets; everything is static, so reduced motion
 * and battery see no animation except the short country
 * crossfade, which reduced motion makes instant.
 *
 * Flag artwork: yammadev/flag-icons (MIT), rasterized at
 * build time to 320px WebP under assets/flags. Decoding
 * runs off the main thread and one bitmap is cached, so
 * the wash never stalls a frame or holds the whole set.
 * In RTL the wash mirrors to the left end: the text start
 * side stays clean in every language.
 */
class FlagWashView(
    context: Context,
    private val surfaceColor: Int,
    private val densityDpi: Int,
    private val cornerRadiusPx: Float,
) : View(context) {

    private var shownCode: String? = null
    // A valid two-letter code with no bundled asset (XX and
    // its kin from a trace proof): the wash stands empty
    // and the caller must fall back to the flag emoji it
    // suppressed while the wash was expected to stand.
    private var unavailableCode: String? = null

    /** Fired once when a code turns out to have no asset. */
    var onUnavailable: (() -> Unit)? = null

    /** True while [code]'s flag is decoded or decoding. */
    fun isShowing(code: String?): Boolean {
        val clean = FlagWashPolicy.normalize(code) ?: return false
        return clean == shownCode && clean != unavailableCode
    }

    private var current: Bitmap? = null
    private var previous: Bitmap? = null
    private var fade = 1f
    private var generation = 0
    private var animator: ValueAnimator? = null

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val maskPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val scrimPaint = Paint()
    private val wavePaint = Paint()
    private val clipPath = Path()
    private val cardRect = RectF()

    init {
        // Decorative: the card itself carries the label and
        // the country name as text.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
    }

    /**
     * The wash is a background, never a sizing voice. A
     * plain View measured AT_MOST reports the whole
     * available size (getDefaultSize), so inside the
     * wrap-content country card this view demanded the
     * full body height and the card ballooned to half the
     * screen, squeezing hero, status and traffic out and
     * pushing the footer off (user screenshots
     * 2026-12-25). Desired size is zero: the card's text
     * row and minimum height size the card, and
     * MATCH_PARENT layout then stretches the wash to
     * exactly that compact card, flag inside only.
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(0, widthMeasureSpec),
            resolveSize(0, heightMeasureSpec),
        )
    }

    /**
     * Stand [code]'s flag, or none for null. Repeated calls
     * with the standing code cost nothing, so the render
     * tick may call this every pass.
     */
    fun show(code: String?) {
        val clean = FlagWashPolicy.normalize(code)
        if (clean == shownCode) return
        shownCode = clean
        val gen = ++generation
        if (clean != unavailableCode) unavailableCode = null
        if (clean == null) {
            crossfadeTo(null)
            return
        }
        cachedBitmap(clean)?.let {
            crossfadeTo(it)
            return
        }
        decodeExecutor.execute {
            val bitmap = try {
                context.assets.open(FlagWashPolicy.assetName(clean)!!).use {
                    BitmapFactory.decodeStream(it)
                }
            } catch (e: Exception) {
                null
            }
            if (bitmap != null) cacheBitmap(clean, bitmap)
            post {
                // A newer country, or a detached card, wins:
                // a late decode never paints over either.
                if (gen == generation && isAttachedToWindow) {
                    if (bitmap == null) {
                        unavailableCode = clean
                        onUnavailable?.invoke()
                    }
                    crossfadeTo(bitmap)
                }
            }
        }
    }

    private fun crossfadeTo(next: Bitmap?) {
        animator?.cancel()
        previous = current
        current = next
        if (previous == null || !ValueAnimator.areAnimatorsEnabled()) {
            fade = 1f
            previous = null
            invalidate()
            return
        }
        fade = 0f
        // Cleanup rides the animator's own end, never a
        // timed post: the OS animator scale stretches or
        // shrinks the fade, and a fixed delay cleared the
        // outgoing flag mid-fade at scale 2 or left it
        // standing forever when the delay fired early.
        // The identity guard keeps a cancelled fade's end
        // from clearing the newer fade that replaced it.
        // The outgoing bitmap is released by the cache
        // policy, never recycled here: it may be the cached
        // one a later country change stands again.
        val fadeAnimator = ValueAnimator.ofFloat(0f, 1f)
        fadeAnimator.duration = FlagWashPolicy.CROSSFADE_MS
        fadeAnimator.interpolator =
            DesignTokens.Motion.standardDecelerate()
        fadeAnimator.addUpdateListener {
            fade = it.animatedValue as Float
            invalidate()
        }
        fadeAnimator.addListener(object :
            android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(
                animation: android.animation.Animator,
            ) {
                if (animator === fadeAnimator) {
                    animator = null
                    fade = 1f
                    previous = null
                    invalidate()
                }
            }
        })
        animator = fadeAnimator
        fadeAnimator.start()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // A decode that landed while detached was dropped
        // by the generation guard, but shownCode still
        // names it, so the standing show() call would
        // no-op forever over an empty card. Re-ask.
        val code = shownCode
        if (code != null && current == null &&
            code != unavailableCode
        ) {
            shownCode = null
            show(code)
        }
    }

    override fun onDetachedFromWindow() {
        generation++
        animator?.cancel()
        animator = null
        previous = null
        fade = 1f
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || height == 0) return
        if (current == null && previous == null) return
        cardRect.set(0f, 0f, width.toFloat(), height.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(
            cardRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW,
        )
        canvas.save()
        canvas.clipPath(clipPath)
        // Outgoing flag at full strength under the
        // incoming one: fading both toward transparent
        // dipped the wash to the bare card mid-crossfade.
        previous?.let { drawFlag(canvas, it, 1f) }
        current?.let { drawFlag(canvas, it, fade) }
        drawScrim(canvas)
        canvas.restore()
    }

    private fun drawFlag(canvas: Canvas, bitmap: Bitmap, alpha: Float) {
        if (alpha <= 0f) return
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        // Whole flag, fit inside, never cropped: center
        // crop cut the top and bottom off the 320x229
        // artwork in this short wide card and the flag
        // read as a faint tint (user screenshot
        // 2026-12-25). The fitted rect keeps the bitmap
        // aspect, stands at the trailing end and centers
        // vertically; the full bitmap draws into it.
        val rect = FlagWashPolicy.flagRect(
            width.toFloat(), height.toFloat(),
            bitmap.width, bitmap.height, rtl,
        )
        val dest = RectF(rect[0], rect[1], rect[2], rect[3])
        if (dest.width() <= 0f || dest.height() <= 0f) return
        val layer = canvas.saveLayer(cardRect, null)
        bitmapPaint.alpha = (alpha * 255).roundToInt()
        canvas.drawBitmap(bitmap, null, dest, bitmapPaint)
        drawWaveBands(canvas, dest, alpha)
        // Gradient mask across the flag itself, text side
        // to trailing end, mirrored in RTL so the melt
        // always falls away from the words. Local to the
        // fitted rect: a card-wide mask left the fitted
        // flag standing at one flat alpha with a hard
        // rectangle edge.
        val alphas = FlagWashPolicy.flagAlphas(densityDpi)
        val positions = FlagWashPolicy.STOP_POSITIONS
        val colors = IntArray(alphas.size) {
            Color.argb((alphas[it] * 255).roundToInt(), 0, 0, 0)
        }
        maskPaint.shader = if (rtl) {
            LinearGradient(
                dest.right, 0f, dest.left, 0f,
                colors, positions, Shader.TileMode.CLAMP,
            )
        } else {
            LinearGradient(
                dest.left, 0f, dest.right, 0f,
                colors, positions, Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(cardRect, maskPaint)
        // Vertical melt over the same layer: DST_IN again,
        // so the two masks multiply and every edge of the
        // fitted rect, text side, top and bottom, fades
        // into the card instead of ending on a hard line.
        // The trailing edge stands at the card border
        // under the chevron chip and keeps full strength.
        val verticalColors = IntArray(
            FlagWashPolicy.VERTICAL_ALPHAS.size,
        ) {
            Color.argb(
                (FlagWashPolicy.VERTICAL_ALPHAS[it] * 255)
                    .roundToInt(),
                0, 0, 0,
            )
        }
        maskPaint.shader = LinearGradient(
            0f, dest.top, 0f, dest.bottom,
            verticalColors,
            FlagWashPolicy.VERTICAL_STOP_POSITIONS,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(cardRect, maskPaint)
        canvas.restoreToCount(layer)
    }

    /**
     * Two soft diagonal bands, highlight then shadow, at
     * most 10% alpha: fabric folds without a photo. They
     * ride inside the mask layer, so they melt with the
     * flag and never stripe the text side.
     */
    private fun drawWaveBands(canvas: Canvas, dest: RectF, alpha: Float) {
        val highlight = (0.10f * alpha * 255).roundToInt()
        val shadow = (0.08f * alpha * 255).roundToInt()
        wavePaint.shader = LinearGradient(
            dest.left, dest.top, dest.right, dest.bottom,
            intArrayOf(
                Color.argb(0, 255, 255, 255),
                Color.argb(highlight, 255, 255, 255),
                Color.argb(0, 255, 255, 255),
                Color.argb(shadow, 0, 0, 0),
                Color.argb(0, 0, 0, 0),
            ),
            floatArrayOf(0f, 0.35f, 0.55f, 0.78f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(dest, wavePaint)
    }

    /**
     * Surface scrim over the wash, strongest under the text
     * column: the legibility guarantee over white-heavy
     * flags, fading so the trailing flag still shows.
     */
    private fun drawScrim(canvas: Canvas) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val alphas = FlagWashPolicy.scrimAlphas()
        val colors = IntArray(alphas.size) {
            Color.argb(
                (alphas[it] * 255).roundToInt(),
                Color.red(surfaceColor),
                Color.green(surfaceColor),
                Color.blue(surfaceColor),
            )
        }
        scrimPaint.shader = if (rtl) {
            LinearGradient(
                width.toFloat(), 0f, 0f, 0f,
                colors, FlagWashPolicy.SCRIM_POSITIONS,
                Shader.TileMode.CLAMP,
            )
        } else {
            LinearGradient(
                0f, 0f, width.toFloat(), 0f,
                colors, FlagWashPolicy.SCRIM_POSITIONS,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(cardRect, scrimPaint)
    }

    companion object {
        // One decode thread, daemon by factory default of
        // the pool's threads being non-daemon is avoided by
        // never holding the process: the pool is shared and
        // idle threads time out only in cached pools, so a
        // single thread executor is created lazily and the
        // app process owns its lifetime either way.
        private val decodeExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "wayout-flag-decode").apply { isDaemon = true }
        }

        // Exactly one cached bitmap: the standing flag.
        // A country change replaces it; the outgoing bitmap
        // is left for GC once the crossfade ends, never
        // recycled under a view that may still draw it.
        private var cachedCode: String? = null
        private var cached: Bitmap? = null

        @Synchronized
        private fun cachedBitmap(code: String): Bitmap? =
            if (code == cachedCode) cached else null

        @Synchronized
        private fun cacheBitmap(code: String, bitmap: Bitmap) {
            cachedCode = code
            cached = bitmap
        }
    }
}
