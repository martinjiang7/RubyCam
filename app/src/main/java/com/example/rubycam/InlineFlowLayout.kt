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

    private data class Row(val children: MutableList<View> = mutableListOf())

    private fun buildRows(maxWidth: Int): List<Row> {
        val rows = mutableListOf<Row>()
        var current = Row()
        var rowWidth = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val childWidth = child.measuredWidth
            val spacing = if (rowWidth > 0) horizontalSpacingPx else 0
            if (rowWidth > 0 && rowWidth + spacing + childWidth > maxWidth) {
                rows.add(current)
                current = Row()
                rowWidth = 0
            }
            if (rowWidth > 0) rowWidth += horizontalSpacingPx
            current.children.add(child)
            rowWidth += childWidth
        }
        if (current.children.isNotEmpty()) rows.add(current)
        return rows
    }

    private fun rowHeight(row: Row): Int {
        var aboveBaseline = 0
        var belowBaseline = 0
        var maxFallback = 0
        for (child in row.children) {
            val baseline = child.baseline
            if (baseline >= 0) {
                aboveBaseline = maxOf(aboveBaseline, baseline)
                belowBaseline = maxOf(belowBaseline, child.measuredHeight - baseline)
            } else {
                maxFallback = maxOf(maxFallback, child.measuredHeight)
            }
        }
        val baselineHeight = aboveBaseline + belowBaseline
        return maxOf(baselineHeight, maxFallback)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            measureChild(child, widthMeasureSpec, heightMeasureSpec)
        }
        val rows = buildRows(maxWidth)
        var totalHeight = paddingTop + paddingBottom
        var maxRowWidth = 0
        rows.forEachIndexed { index, row ->
            if (index > 0) totalHeight += verticalSpacingPx
            totalHeight += rowHeight(row)
            var rowWidth = 0
            row.children.forEachIndexed { childIndex, child ->
                if (childIndex > 0) rowWidth += horizontalSpacingPx
                rowWidth += child.measuredWidth
            }
            maxRowWidth = maxOf(maxRowWidth, rowWidth)
        }
        setMeasuredDimension(
            resolveSize(maxRowWidth + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(totalHeight, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxWidth = width - paddingLeft - paddingRight
        val rows = buildRows(maxWidth)
        var y = paddingTop
        rows.forEachIndexed { index, row ->
            if (index > 0) y += verticalSpacingPx
            val height = rowHeight(row)
            var aboveBaseline = 0
            var belowBaseline = 0
            for (child in row.children) {
                val baseline = child.baseline
                if (baseline >= 0) {
                    aboveBaseline = maxOf(aboveBaseline, baseline)
                    belowBaseline = maxOf(belowBaseline, child.measuredHeight - baseline)
                }
            }
            var x = paddingLeft
            row.children.forEachIndexed { childIndex, child ->
                if (childIndex > 0) x += horizontalSpacingPx
                val childTop =
                    if (child.baseline >= 0 && aboveBaseline > 0) {
                        y + aboveBaseline - child.baseline
                    } else {
                        y + (height - child.measuredHeight) / 2
                    }
                child.layout(x, childTop, x + child.measuredWidth, childTop + child.measuredHeight)
                x += child.measuredWidth
            }
            y += height
        }
    }
}
