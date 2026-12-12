package app.wayout

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * The connected state's ring around the big key: one stroked circle,
 * drawn once. All motion happens through the view's own scale and
 * alpha properties (MainActivity drives them), which the compositor
 * animates on the render thread: this view never redraws per frame,
 * never measures, never lays out while the ring breathes. It carries
 * no blur and no gradient, by the user's performance ruling.
 *
 * Geometry mirrors HeroKeyView exactly: the view is laid out at the
 * key's own size (diameter plus halo on both sides), and the ring's
 * center line sits just outside the key's disc, in the halo band.
 */
class PulseRingView(context: Context) : View(context) {

    private val density: Float = resources.displayMetrics.density
    private fun dp(value: Float): Float {
        val widthDp = resources.displayMetrics.widthPixels / density
        return value * density * (widthDp / 411f).coerceIn(0.85f, 1.15f)
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
    }

    var ringColor: Int
        get() = ringPaint.color
        set(value) {
            ringPaint.color = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        // HeroKeyView: haloR = min/2 - 1dp, discR = haloR - KeyHaloDp.
        // The ring rides 3dp outside the disc.
        val discR = minOf(width, height) / 2f -
            dp(1f + DesignTokens.Component.KeyHaloDp)
        canvas.drawCircle(cx, cy, discR + dp(3f), ringPaint)
    }
}
