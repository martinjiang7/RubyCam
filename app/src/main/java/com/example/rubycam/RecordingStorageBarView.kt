package com.example.rubycam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

/** Label-sized storage pill for the top bar (green OK, red warning). */
class RecordingStorageBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val barHeight = 14f * density
    private val horizontalPadding = 6f * density
    private val cornerRadius = 3f * density
    private val stroke = 1f * density
    private val textPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, android.R.color.white)
            textAlign = Paint.Align.CENTER
            textSize = 10f * density
        }
    private val outlinePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            color = ContextCompat.getColor(context, android.R.color.white)
        }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barRect = RectF()
    private var label = ""

    fun setStorage(level: Float, freeBytes: Long, barLevel: RecordingStorageMonitor.BarLevel) {
        label = RecordingStorageMonitor.formatFreeStorage(freeBytes)
        fillPaint.color =
            if (barLevel == RecordingStorageMonitor.BarLevel.LOW) COLOR_WARNING else COLOR_OK
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val textWidth = textPaint.measureText(label)
        val width = (textWidth + horizontalPadding * 2f + paddingStart + paddingEnd).toInt()
        val height = (barHeight + paddingTop + paddingBottom).toInt().coerceAtLeast(36)
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val barWidth = textPaint.measureText(label) + horizontalPadding * 2f
        val left = paddingStart.toFloat()
        val top = (height - barHeight) / 2f
        barRect.set(left, top, left + barWidth, top + barHeight)
        canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, fillPaint)
        canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, outlinePaint)
        canvas.drawText(
            label,
            barRect.centerX(),
            barRect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f,
            textPaint,
        )
    }

    companion object {
        private const val COLOR_OK = 0xFF43A047.toInt()
        private const val COLOR_WARNING = 0xFFE53935.toInt()
    }
}
