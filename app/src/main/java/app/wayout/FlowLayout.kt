package app.wayout

import android.content.Context
import android.view.View
import android.view.ViewGroup

/**
 * A minimal wrapping flow layout (the framework has none): children are
 * laid out left to right and wrap to the next line when they would pass
 * the right edge. Used by the cleanness sheet's check chips, the way
 * Bettbox's sheet wraps its check chips.
 */
class FlowLayout(context: Context) : ViewGroup(context) {
    var horizontalGap: Int = 0
    var verticalGap: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val available = width - paddingLeft - paddingRight
        var x = 0
        var lineHeight = 0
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
                x = 0
                lineHeight = 0
            }
            x += child.measuredWidth + horizontalGap
            lineHeight = maxOf(lineHeight, child.measuredHeight)
        }
        totalHeight += lineHeight + paddingBottom
        setMeasuredDimension(width, totalHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val available = (r - l) - paddingLeft - paddingRight
        var x = paddingLeft
        var y = paddingTop
        var lineHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            if (x > paddingLeft && x - paddingLeft + child.measuredWidth > available) {
                y += lineHeight + verticalGap
                x = paddingLeft
                lineHeight = 0
            }
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
            x += child.measuredWidth + horizontalGap
            lineHeight = maxOf(lineHeight, child.measuredHeight)
        }
    }
}
