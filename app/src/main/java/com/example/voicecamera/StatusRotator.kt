package com.example.voicecamera

import android.widget.TextView

/**
 * Alternates between two status lines on one [TextView] (走马灯-style), e.g. listening hint
 * and person-detection hint while the app is idle.
 */
class StatusRotator(
    private val textView: TextView,
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
) {
    private var running = false
    private var showingListening = true
    private var listeningMsg: String = ""
    private var personMsgSupplier: () -> String = { "" }

    private val tickRunnable = Runnable { tick() }

    fun isRunning(): Boolean = running

    fun start(listeningMsg: String, personMsgSupplier: () -> String) {
        this.listeningMsg = listeningMsg
        this.personMsgSupplier = personMsgSupplier
        val wasRunning = running
        running = true
        if (!wasRunning) {
            showingListening = true
            textView.text = listeningMsg
        }
        scheduleNext()
    }

    fun stop() {
        if (!running) return
        running = false
        textView.removeCallbacks(tickRunnable)
    }

    /** Updates the person line immediately when that half of the cycle is visible. */
    fun refreshPersonIfShowing() {
        if (running && !showingListening) {
            textView.text = personMsgSupplier()
        }
    }

    private fun tick() {
        if (!running) return
        showingListening = !showingListening
        textView.text =
            if (showingListening) {
                listeningMsg
            } else {
                personMsgSupplier()
            }
        scheduleNext()
    }

    private fun scheduleNext() {
        textView.removeCallbacks(tickRunnable)
        textView.postDelayed(tickRunnable, intervalMs)
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 3_500L
    }
}
