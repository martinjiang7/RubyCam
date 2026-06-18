package com.example.rubycam

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/** Lays out children left-to-right, wrapping when horizontal space runs out. */
class InlineFlowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {
    var horizontalSpacingPx: Int = 0
    var verticalSpacingPx: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        var rowWidth = 0
        var rowHeight = 0
        var totalHeight = paddingTop + paddingBottom
        var maxRowWidth = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            measureChild(child, widthMeasureSpec, heightMeasureSpec)
            val childWidth = child.measuredWidth
            val childHeight = child.measuredHeight
            if (rowWidth > 0 && rowWidth + horizontalSpacingPx + childWidth > maxWidth) {
                totalHeight += rowHeight + verticalSpacingPx
                maxRowWidth = maxOf(maxRowWidth, rowWidth)
                rowWidth = 0
                rowHeight = 0
            }
            if (rowWidth > 0) rowWidth += horizontalSpacingPx
            rowWidth += childWidth
            rowHeight = maxOf(rowHeight, childHeight)
        }
        totalHeight += rowHeight
        maxRowWidth = maxOf(maxRowWidth, rowWidth)
        setMeasuredDimension(
            resolveSize(maxRowWidth + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(totalHeight, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxWidth = width - paddingLeft - paddingRight
        var x = paddingLeft
        var y = paddingTop
        var rowHeight = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val childWidth = child.measuredWidth
            val childHeight = child.measuredHeight
            if (x > paddingLeft && x + horizontalSpacingPx + childWidth > paddingLeft + maxWidth) {
                y += rowHeight + verticalSpacingPx
                x = paddingLeft
                rowHeight = 0
            }
            if (x > paddingLeft) x += horizontalSpacingPx
            child.layout(x, y, x + childWidth, y + childHeight)
            x += childWidth
            rowHeight = maxOf(rowHeight, childHeight)
        }
    }
}
