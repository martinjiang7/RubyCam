package com.example.rubycam

import android.os.SystemClock

/**
 * Auto video rules:
 * - Person(s) visible continuously for [personHoldMs] → [onAutoStartRecording]
 * - While recording started by person auto-record, no person for [noPersonHoldMs]
 *   → [onAutoStopRecording] (manual recordings are not auto-stopped)
 */
class PersonWatchdog(
    private val personHoldMs: () -> Long = { DEFAULT_PERSON_HOLD_MS },
    private val noPersonHoldMs: () -> Long = { DEFAULT_NO_PERSON_HOLD_MS },
    private val isEnabled: () -> Boolean,
    private val isRecording: () -> Boolean,
    private val isAutoStartedRecording: () -> Boolean,
    private val canStartRecording: () -> Boolean,
    private val onAutoStartRecording: () -> Unit,
    private val onAutoStopRecording: () -> Unit,
    private val onPresenceHint: (personCount: Int, recording: Boolean) -> Unit,
) {
    private var personPresentSince: Long? = null
    private var noPersonSince: Long? = null
    /** Latched after [onAutoStartRecording] until [resetTimers]. */
    private var autoStartTriggered = false

    @Synchronized
    fun onPersonCount(count: Int) {
        if (!isEnabled()) {
            resetTimers()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val hasPerson = count > 0
        val recording = isRecording()

        if (hasPerson) {
            noPersonSince = null
            if (!recording) {
                if (personPresentSince == null) {
                    personPresentSince = now
                }
                val held = now - (personPresentSince ?: now)
                onPresenceHint(count, false)
                if (held >= personHoldMs() && canStartRecording() && !autoStartTriggered) {
                    autoStartTriggered = true
                    personPresentSince = null
                    onAutoStartRecording()
                }
            } else {
                personPresentSince = null
                onPresenceHint(count, true)
            }
        } else {
            personPresentSince = null
            if (recording) {
                if (noPersonSince == null) {
                    noPersonSince = now
                }
                val empty = now - (noPersonSince ?: now)
                onPresenceHint(0, true)
                if (empty >= noPersonHoldMs() && isAutoStartedRecording()) {
                    noPersonSince = null
                    onAutoStopRecording()
                }
            } else {
                noPersonSince = null
                onPresenceHint(0, false)
            }
        }
    }

    @Synchronized
    fun resetTimers() {
        personPresentSince = null
        noPersonSince = null
        autoStartTriggered = false
    }

    companion object {
        const val DEFAULT_PERSON_HOLD_MS = 2_000L
        const val DEFAULT_NO_PERSON_HOLD_MS = 5_000L
    }
}
