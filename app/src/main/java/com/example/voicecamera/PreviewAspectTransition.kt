package com.example.voicecamera

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.util.Log
import android.widget.ImageView
import kotlin.math.max

/**
 * Snapshot blur overlay for 16:9 ↔ 4:3 aspect toggles — masks Camera2 rebind gap.
 */
object PreviewAspectTransition {

    private const val TAG = "VoiceCamera"

    private val mainHandler = Handler(Looper.getMainLooper())

    class Session(
        val sharp: Bitmap,
        val blurred: Bitmap,
    ) {
        fun recycle() {
            if (!sharp.isRecycled) sharp.recycle()
            if (!blurred.isRecycled && blurred !== sharp) blurred.recycle()
        }
    }

    /**
     * Captures the visible preview via [PixelCopy] from the activity window.
     * [onReady] runs on the main thread.
     */
    fun beginSession(
        activity: Activity,
        srcRect: Rect,
        onReady: (Session?) -> Unit,
    ) {
        val w = srcRect.width()
        val h = srcRect.height()
        if (w <= 0 || h <= 0) {
            Log.w(TAG, "aspect snapshot skip: rect $srcRect")
            onReady(null)
            return
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(
                activity.window,
                srcRect,
                bitmap,
                { result ->
                    if (result != PixelCopy.SUCCESS) {
                        Log.w(TAG, "aspect snapshot PixelCopy failed result=$result")
                        bitmap.recycle()
                        onReady(null)
                        return@request
                    }
                    onReady(Session(bitmap, blurBitmap(bitmap)))
                },
                mainHandler,
            )
        } catch (e: Throwable) {
            Log.w(TAG, "aspect snapshot PixelCopy threw", e)
            bitmap.recycle()
            onReady(null)
        }
    }

    /** Fast box-style blur via downscale/upscale; works on minSdk 26 without RenderEffect. */
    fun blurBitmap(source: Bitmap, passes: Int = 2): Bitmap {
        val width = source.width
        val height = source.height
        var current = source
        repeat(passes.coerceAtLeast(1)) {
            val smallW = max(1, width / 8)
            val smallH = max(1, height / 8)
            val small = Bitmap.createScaledBitmap(current, smallW, smallH, true)
            val restored = Bitmap.createScaledBitmap(small, width, height, true)
            if (small !== current && !small.isRecycled) small.recycle()
            if (current !== source && !current.isRecycled) current.recycle()
            current = restored
        }
        return current
    }

    fun showOverlay(overlay: ImageView, bitmap: Bitmap) {
        overlay.setImageBitmap(bitmap)
        overlay.visibility = View.VISIBLE
        overlay.alpha = 1f
    }

    fun animateBlurIn(
        overlay: ImageView,
        session: Session,
        durationMs: Long = 200L,
        onEnd: () -> Unit,
    ) {
        showOverlay(overlay, session.sharp)
        val half = (durationMs / 2).coerceAtLeast(1L)
        overlay.animate()
            .alpha(0.82f)
            .setDuration(half)
            .withEndAction {
                overlay.setImageBitmap(session.blurred)
                overlay.animate()
                    .alpha(1f)
                    .setDuration(half)
                    .withEndAction { onEnd() }
                    .start()
            }
            .start()
    }

    fun fadeOutOverlay(
        overlay: ImageView,
        session: Session?,
        durationMs: Long = 200L,
        onEnd: () -> Unit,
    ) {
        overlay.animate().cancel()
        overlay.animate()
            .alpha(0f)
            .setDuration(durationMs)
            .withEndAction {
                overlay.visibility = View.GONE
                overlay.setImageDrawable(null)
                overlay.alpha = 1f
                session?.recycle()
                onEnd()
            }
            .start()
    }

    fun dismissOverlayImmediate(overlay: ImageView?, session: Session?) {
        if (overlay == null) {
            session?.recycle()
            return
        }
        overlay.animate().cancel()
        overlay.visibility = View.GONE
        overlay.setImageDrawable(null)
        overlay.alpha = 1f
        session?.recycle()
    }
}
