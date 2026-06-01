package com.example.rubycam

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * After [IDLE_MS] without [notifyUserActivity], dims the activity window to [DIM_BRIGHTNESS]
 * (10% of full). Works on battery and when charging; does not turn the screen off.
 */
class ScreenIdleDimmer(private val activity: Activity) {

    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private var blocked = false
    private var dimmed = false

    private val dimRunnable = Runnable { applyDim() }

    fun onResume() {
        active = true
        notifyUserActivity()
    }

    fun onPause() {
        active = false
        handler.removeCallbacks(dimRunnable)
        restoreBrightness()
    }

    /** Pause idle countdown and restore brightness (recording, dialogs). */
    fun setBlocked(blocked: Boolean) {
        if (this.blocked == blocked) return
        this.blocked = blocked
        if (blocked) {
            handler.removeCallbacks(dimRunnable)
            restoreBrightness()
        } else if (active) {
            notifyUserActivity()
        }
    }

    fun notifyUserActivity() {
        if (!active) return
        handler.removeCallbacks(dimRunnable)
        restoreBrightness()
        if (!blocked) {
            handler.postDelayed(dimRunnable, IDLE_MS)
        }
    }

    private fun applyDim() {
        if (!active || blocked) return
        activity.window.attributes =
            activity.window.attributes.apply {
                screenBrightness = DIM_BRIGHTNESS
            }
        dimmed = true
    }

    private fun restoreBrightness() {
        if (!dimmed) return
        activity.window.attributes =
            activity.window.attributes.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        dimmed = false
    }

    companion object {
        private const val IDLE_MS = 60_000L
        /** 10% of full window brightness (0.0–1.0 override scale). */
        private const val DIM_BRIGHTNESS = 0.1f
    }
}
