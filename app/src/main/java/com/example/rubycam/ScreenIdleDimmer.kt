package com.example.rubycam

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * After [IDLE_MS] without [notifyUserActivity], sets window brightness to [DIM_BRIGHTNESS]
 * (5% of full). Dims the whole display including system status and navigation bars.
 * Works on battery and when charging; applies during recording as well as idle preview.
 *
 * While [setBlocked] is true (e.g. modal dialog open), dimming is paused and brightness stays normal.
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
        cancelPendingDim()
        restoreBrightness()
    }

    /**
     * Pause idle dim while a modal dialog is open. Dialog touches do not reach
     * [android.app.Activity.onUserInteraction], so blocking prevents dim during Settings, etc.
     */
    fun setBlocked(blocked: Boolean) {
        if (this.blocked == blocked) return
        this.blocked = blocked
        if (blocked) {
            cancelPendingDim()
            restoreBrightness()
        } else if (active) {
            notifyUserActivity()
        }
    }

    fun notifyUserActivity() {
        if (!active) return
        cancelPendingDim()
        restoreBrightness()
        if (!blocked) {
            handler.postDelayed(dimRunnable, IDLE_MS)
        }
    }

    private fun cancelPendingDim() {
        handler.removeCallbacks(dimRunnable)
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
        /** Window brightness override: 0.0–1.0 scale (0.05 = 5% of full). */
        private const val DIM_BRIGHTNESS = 0.05f
    }
}
