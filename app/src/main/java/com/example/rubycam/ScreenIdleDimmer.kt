package com.example.rubycam

import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager

/**
 * After [IDLE_MS] without [notifyUserActivity], dims the UI to ~10% apparent brightness.
 *
 * Uses a full-screen overlay (not [WindowManager.LayoutParams.screenBrightness]) so Camera2
 * recording is not disturbed. Works on battery and when charging.
 */
class ScreenIdleDimmer(
    private val activity: Activity,
    private val overlayParent: ViewGroup,
    private val mayDim: () -> Boolean,
) {

    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private var blocked = false
    private var dimmed = false

    private val overlay: View =
        View(activity).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
            visibility = View.GONE
            isClickable = true
            isFocusable = false
            setOnClickListener { notifyUserActivity() }
        }

    private val dimRunnable = Runnable { applyDim() }

    init {
        overlayParent.addView(
            overlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        overlay.bringToFront()
    }

    fun onResume() {
        active = true
        notifyUserActivity()
    }

    fun onPause() {
        active = false
        cancelPendingDim()
        hideOverlay()
        clearWindowBrightnessOverride()
    }

    /** Pause idle countdown (recording, dialogs). */
    fun setBlocked(blocked: Boolean) {
        if (this.blocked == blocked) return
        this.blocked = blocked
        if (blocked) {
            cancelPendingDim()
            hideOverlay()
            clearWindowBrightnessOverride()
        } else if (active && mayDim()) {
            scheduleIdleDim()
        }
    }

    fun notifyUserActivity() {
        if (!active) return
        cancelPendingDim()
        hideOverlay()
        clearWindowBrightnessOverride()
        if (!blocked && mayDim()) {
            scheduleIdleDim()
        }
    }

    private fun scheduleIdleDim() {
        if (!active || blocked || !mayDim()) return
        handler.postDelayed(dimRunnable, IDLE_MS)
    }

    private fun cancelPendingDim() {
        handler.removeCallbacks(dimRunnable)
    }

    private fun applyDim() {
        if (!active || blocked || !mayDim()) return
        // Overlay at 90% black ≈ 10% of underlying content visible; safe during idle only.
        overlay.visibility = View.VISIBLE
        overlay.alpha = OVERLAY_ALPHA_DIM
        overlay.bringToFront()
        dimmed = true
    }

    private fun hideOverlay() {
        if (!dimmed && overlay.visibility == View.GONE) return
        overlay.visibility = View.GONE
        overlay.alpha = 0f
        dimmed = false
    }

    /** Clear any legacy window override from older builds. */
    private fun clearWindowBrightnessOverride() {
        val lp = activity.window.attributes
        if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            activity.window.attributes = lp
        }
    }

    companion object {
        private const val IDLE_MS = 60_000L
        /** Black overlay opacity (0.9 → ~10% of scene brightness visible). */
        private const val OVERLAY_ALPHA_DIM = 0.9f
    }
}
