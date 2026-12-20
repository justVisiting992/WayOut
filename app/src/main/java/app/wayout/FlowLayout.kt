// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.content.Context
import android.view.View
import android.view.ViewGroup

/**
 * A minimal wrapping flow layout (the framework has none): children are
 * laid out in reading order and wrap to the next line when they would
 * pass the far edge. Used by the cleanness sheet's check chips, the way
 * Bettbox's sheet wraps its check chips. Reading order follows the
 * layout direction, so an RTL locale starts each line at the right.
 */
// Measure and layout run the same wrap walk, so the height
// promised in onMeasure is the height onLayout fills, in
// LTR and RTL alike. GONE children take no space; gaps sit
// between children and lines, never at the edges.
class FlowLayout(context: Context) : ViewGroup(context) {
    var horizontalGap: Int = 0
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }
    var verticalGap: Int = 0
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val available = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE / 2
        } else {
            (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        }
        var x = 0
        var lineHeight = 0
        var widestLine = 0
        var totalHeight = paddingTop
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            child.measure(
                MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            if (x > 0 && x + child.measuredWidth > available) {
                totalHeight += lineHeight + verticalGap
                widestLine = maxOf(widestLine, x - horizontalGap)
                x = 0
                lineHeight = 0
            }
            x += child.measuredWidth + horizontalGap
            lineHeight = maxOf(lineHeight, child.measuredHeight)
        }
        if (x > 0) widestLine = maxOf(widestLine, x - horizontalGap)
        totalHeight += lineHeight + paddingBottom
        val wantedWidth = widestLine + paddingLeft + paddingRight
        setMeasuredDimension(
            resolveSize(wantedWidth, widthMeasureSpec),
            resolveSize(totalHeight, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val available = (r - l) - paddingLeft - paddingRight
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL ||
            (layoutDirection == View.LAYOUT_DIRECTION_INHERIT &&
                resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        // Distance from the reading-start edge, so one walk serves
        // both directions: LTR places at paddingLeft + offset, RTL
        // mirrors the child against the right padding edge.
        var offset = 0
        var y = paddingTop
        var lineHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            if (offset > 0 && offset + child.measuredWidth > available) {
                y += lineHeight + verticalGap
                offset = 0
                lineHeight = 0
            }
            val left = if (rtl) {
                (r - l) - paddingRight - offset - child.measuredWidth
            } else {
                paddingLeft + offset
            }
            child.layout(left, y, left + child.measuredWidth, y + child.measuredHeight)
            offset += child.measuredWidth + horizontalGap
            lineHeight = maxOf(lineHeight, child.measuredHeight)
        }
    }
}
