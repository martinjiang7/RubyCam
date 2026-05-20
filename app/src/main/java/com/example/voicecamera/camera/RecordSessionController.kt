package com.example.voicecamera.camera

import android.content.Context
import android.util.Log
import com.example.voicecamera.RecordingStartMode

/**
 * Chooses Camera2 record path and owns the [Camera2VideoRecorder].
 *
 * All recording uses Camera2 + MediaRecorder (video-only); audio is muxed separately.
 * Person detection during record samples the embedded [android.view.TextureView] preview
 * ([com.example.voicecamera.PreviewFramePersonAnalyzer]) — no parallel YUV analysis stream.
 */
class RecordSessionController(context: Context) {

    enum class RecordPath {
        /** Camera2 + MediaRecorder video-only (+ optional embedded TextureView preview). */
        CAMERA2,
    }

    val camera2 = Camera2VideoRecorder(context)

    fun pathFor(@Suppress("UNUSED_PARAMETER") startMode: RecordingStartMode = RecordingStartMode.MANUAL): RecordPath =
        RecordPath.CAMERA2

    fun pathLabel(path: RecordPath): String =
        when (path) {
            RecordPath.CAMERA2 -> "Camera2"
        }

    fun logPathChoice(cameraId: String, path: RecordPath) {
        Log.i(TAG, "record path=${pathLabel(path)} cameraId=$cameraId")
    }

    fun release() {
        camera2.release()
    }

    companion object {
        private const val TAG = "VoiceCamera"
    }
}
