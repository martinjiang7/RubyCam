package com.example.rubycam

import android.content.Context

/** Two-line idle listening hint for the status bar. */
fun Context.listeningStatusText(phrases: VoiceCommandPhrases): String =
    getString(
        R.string.vosk_listening,
        phrases.photoHint(),
        phrases.startHint(),
        phrases.stopHint(),
    ) + "\n" + getString(R.string.vosk_listening_or_tap)
