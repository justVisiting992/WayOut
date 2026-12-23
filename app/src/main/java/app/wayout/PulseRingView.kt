// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * A ring around the big key, drawn once. All motion happens through
 * the view's own scale, alpha and rotation properties (MainActivity
 * drives them), which the compositor animates on the render thread:
 * this view never redraws per frame, never measures, never lays out
 * while a ring moves. It carries no blur, no shadow and no
 * gradient, by the user's performance ruling and the standard
 * transform/alpha animation guidelines.
 *
 * Default geometry mirrors HeroKeyView exactly: the view is laid
 * out at the key's own size (diameter plus halo on both sides), and
 * the ring's center line sits just outside the key's disc, in the
 * halo band. That is the connected pulse and burst.
 *
 * The landscape field rings (user order, 2026-12-23) reuse the same
 * view at the key's size with [segments] broken arc lines near the
 * view's edge and a thinner [strokeUnits]; MainActivity scales each
 * layer to a different diameter so the dashed lines cover the wide
 * landscape space around the key, and rotates the layers in
 * opposite directions while connecting. The drawing itself stays
 * static: one recorded layer per ring, transformed by the GPU.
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

    /**
     * Broken arc lines instead of one full circle: [segments] arcs
     * of [sweepDegrees] each, evenly spaced, round caps. Zero (the
     * default) keeps the plain full ring. Set once at creation;
     * rotation is the view property, never a redraw.
     */
    var segments: Int = 0
    var sweepDegrees: Float = 40f

    /** Stroke in HeroKeyView units (view size / 184). */
    var strokeUnits: Float = 3f

    /**
     * Ring radius as a fraction of half the view size. Negative
     * (the default) keeps the halo-band radius just outside the
     * disc; field rings sit near the edge (about 0.96) and reach
     * their diameter through the view's scale transform.
     */
    var radiusFraction: Float = -1f

    init {
        // Decorative: the key itself carries the state for TalkBack.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = null
        ringPaint.strokeCap = Paint.Cap.ROUND
    }

    private val arcOval = android.graphics.RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        // HeroKeyView geometry, proportional to the laid-out key:
        // haloR = min/2 - unit, discR = haloR - KeyHaloDp units.
        // The plain ring rides 3 units outside the disc.
        val unit = minOf(width, height) / 184f
        ringPaint.strokeWidth = strokeUnits * unit
        val radius = if (radiusFraction > 0f) {
            minOf(width, height) / 2f * radiusFraction
        } else {
            minOf(width, height) / 2f -
                (1f + DesignTokens.Component.KeyHaloDp) * unit + 3f * unit
        }
        if (segments <= 0) {
            canvas.drawCircle(cx, cy, radius, ringPaint)
            return
        }
        // Broken arc lines, drawn once into the layer. The gaps
        // are what make the rotation read; a full circle rotating
        // would be invisible motion burning the same frames.
        arcOval.set(cx - radius, cy - radius, cx + radius, cy + radius)
        val step = 360f / segments
        for (i in 0 until segments) {
            canvas.drawArc(arcOval, -90f + i * step, sweepDegrees, false, ringPaint)
        }
    }
}
