package com.example.voicecamera

import android.content.Context
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions

/**
 * Offline human detection via ML Kit pose landmarks (bundled model).
 * The current ML Kit API returns one dominant [Pose] per frame; that counts as one person.
 * Model is bundled in the APK ([com.google.mlkit.vision.DEPENDENCIES] = pose).
 */
class PersonDetector(context: Context) {
    private val detector: PoseDetector =
        PoseDetection.getClient(
            PoseDetectorOptions.Builder()
                .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
                .build(),
        )

    fun detectAsync(
        image: InputImage,
        onResult: (personCount: Int) -> Unit,
    ) {
        detector
            .process(image)
            .addOnSuccessListener { pose -> onResult(countPersons(pose)) }
            .addOnFailureListener { onResult(0) }
    }

    fun close() {
        detector.close()
    }

  companion object {
        /** At least this many landmarks must be confident to treat the frame as “person present”. */
        private const val MIN_CONFIDENT_LANDMARKS = 3
        private const val MIN_LIKELIHOOD = 0.5f

        fun countPersons(pose: Pose?): Int {
            if (pose == null) return 0
            val confident =
                pose.allPoseLandmarks.count { it.inFrameLikelihood >= MIN_LIKELIHOOD }
            return if (confident >= MIN_CONFIDENT_LANDMARKS) 1 else 0
        }
    }
}
