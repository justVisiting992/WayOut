// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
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
// Decor only: MainActivity's animator moves scale and alpha
// while connected and stops with the activity, so the ring
// costs the compositor, not the tunnel's CPU or battery.
class PulseRingView(context: Context) : View(context) {

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    var ringColor: Int
        get() = ringPaint.color
        set(value) {
            if (ringPaint.color == value) return
            ringPaint.color = value
            invalidate()
        }

    init {
        // Decorative: the key itself carries the state for TalkBack.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        // HeroKeyView geometry, proportional to the laid-out key:
        // haloR = min/2 - unit, discR = haloR - KeyHaloDp units.
        // The ring rides 3 units outside the disc, stroke 3 units.
        val unit = minOf(width, height) / 184f
        ringPaint.strokeWidth = 3f * unit
        val discR = minOf(width, height) / 2f -
            (1f + DesignTokens.Component.KeyHaloDp) * unit
        canvas.drawCircle(cx, cy, discR + 3f * unit, ringPaint)
    }
}
