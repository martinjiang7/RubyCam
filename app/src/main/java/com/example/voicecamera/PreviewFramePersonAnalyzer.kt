package com.example.voicecamera

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.TextureView
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Samples the live [TextureView] preview (idle or embedded during record) via throttled
 * [TextureView.getBitmap] and runs ML Kit pose detection. No extra HAL YUV output is required.
 */
class PreviewFramePersonAnalyzer(
    private val personDetector: PersonDetector,
    private val onPersonCount: (Int) -> Unit,
    private val minIntervalMs: Long = DEFAULT_INTERVAL_MS,
    private val maxAnalysisLongEdge: Int = DEFAULT_MAX_LONG_EDGE,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private var generation = 0
    private var textureView: TextureView? = null
    private var rotationDegrees = 0
    private var lastTickAt = 0L

    private val tickRunnable =
        object : Runnable {
            override fun run() {
                if (!running.get()) return
                tick()
                if (running.get()) {
                    mainHandler.postDelayed(this, minIntervalMs)
                }
            }
        }

    fun start(textureView: TextureView, rotationDegrees: Int) {
        stop()
        this.textureView = textureView
        this.rotationDegrees = rotationDegrees
        generation++
        running.set(true)
        lastTickAt = 0L
        Log.i(TAG, "PreviewFrame person detection started rotation=$rotationDegrees")
        mainHandler.post(tickRunnable)
    }

    fun updateRotation(rotationDegrees: Int) {
        this.rotationDegrees = rotationDegrees
    }

    fun stop() {
        if (!running.getAndSet(false)) {
            textureView = null
            return
        }
        generation++
        mainHandler.removeCallbacks(tickRunnable)
        textureView = null
        busy.set(false)
        Log.i(TAG, "PreviewFrame person detection stopped")
    }

    private fun tick() {
        val gen = generation
        if (!running.get()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTickAt < minIntervalMs) return
        if (!busy.compareAndSet(false, true)) return
        lastTickAt = now

        val tv = textureView
        if (tv == null || !tv.isAvailable) {
            busy.set(false)
            return
        }
        val viewW = tv.width
        val viewH = tv.height
        if (viewW <= 0 || viewH <= 0) {
            busy.set(false)
            return
        }

        val longEdge = maxOf(viewW, viewH)
        val scale =
            if (longEdge > maxAnalysisLongEdge) {
                maxAnalysisLongEdge.toFloat() / longEdge
            } else {
                1f
            }
        val bmpW = (viewW * scale).toInt().coerceAtLeast(1)
        val bmpH = (viewH * scale).toInt().coerceAtLeast(1)

        val bitmap =
            try {
                tv.getBitmap(bmpW, bmpH)
            } catch (e: Throwable) {
                Log.w(TAG, "getBitmap failed", e)
                busy.set(false)
                return
            }
        if (bitmap == null) {
            busy.set(false)
            return
        }

        val input =
            try {
                InputImage.fromBitmap(bitmap, rotationDegrees)
            } catch (e: Throwable) {
                Log.w(TAG, "InputImage.fromBitmap failed", e)
                bitmap.recycle()
                busy.set(false)
                onPersonCount(0)
                return
            }

        val rot = rotationDegrees
        personDetector.detectAsync(input) { count ->
            try {
                bitmap.recycle()
            } catch (_: Throwable) {
            }
            busy.set(false)
            if (running.get() && gen == generation) {
                onPersonCount(count)
            }
        }
    }

    companion object {
        private const val TAG = "VoiceCamera"
        const val DEFAULT_INTERVAL_MS = 200L
        private const val DEFAULT_MAX_LONG_EDGE = 640
    }
}
