package com.example.voicecamera

/** How the current video recording was started (controls person auto-stop). */
enum class RecordingStartMode {
    /** Preview tap or voice command (includes voice-start clip path). */
    MANUAL,
    /** Person held in frame ≥2 s. */
    PERSON_AUTO,
}
