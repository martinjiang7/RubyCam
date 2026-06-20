package com.example.rubycam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

/** Label-sized storage pill for the top bar (green OK, pulsing orange below 5 GB free). */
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
    private var pulseAnimator: ValueAnimator? = null

    fun setStorage(level: Float, freeBytes: Long, barLevel: RecordingStorageMonitor.BarLevel) {
        label = RecordingStorageMonitor.formatFreeStorage(freeBytes)
        if (barLevel == RecordingStorageMonitor.BarLevel.LOW) {
            fillPaint.color = COLOR_LOW
            startLowStoragePulse()
        } else {
            stopLowStoragePulse()
            fillPaint.color = COLOR_OK
            fillPaint.alpha = 255
        }
        requestLayout()
        invalidate()
    }

    private fun startLowStoragePulse() {
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator?.cancel()
        pulseAnimator =
            ValueAnimator.ofInt(255, 110).apply {
                duration = PULSE_DURATION_MS
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { anim ->
                    fillPaint.alpha = anim.animatedValue as Int
                    invalidate()
                }
                start()
            }
    }

    private fun stopLowStoragePulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    override fun onDetachedFromWindow() {
        stopLowStoragePulse()
        super.onDetachedFromWindow()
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
        private const val COLOR_LOW = 0xFFFB8C00.toInt()
        private const val PULSE_DURATION_MS = 500L
    }
}
