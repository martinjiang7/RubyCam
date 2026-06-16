package com.example.rubycam

/**
 * Presets for ML Kit pose "person present" thresholds.
 * Auto-record hold times are configured in Settings — see [PersonWatchdog].
 */
enum class PersonDetectionSensitivity(
    val prefValue: String,
    val labelRes: Int,
    val minLikelihood: Float,
    val minConfidentLandmarks: Int,
) {
    HIGH("high", R.string.settings_sensitivity_high, 0.50f, 3),
    MEDIUM("medium", R.string.settings_sensitivity_medium, 0.65f, 5),
    LOW("low", R.string.settings_sensitivity_low, 0.75f, 8),
    ;

    companion object {
        fun fromPref(value: String?): PersonDetectionSensitivity =
            entries.firstOrNull { it.prefValue == value } ?: HIGH
    }
}
