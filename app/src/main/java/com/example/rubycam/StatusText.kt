package com.example.rubycam

import android.content.Context

/** Two-line idle listening hint for the status bar. */
fun Context.listeningStatusText(): String =
    "${getString(R.string.vosk_listening)}\n${getString(R.string.vosk_listening_or_tap)}"
