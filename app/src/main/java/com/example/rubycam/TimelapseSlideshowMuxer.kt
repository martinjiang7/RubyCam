package com.example.rubycam

import android.util.Log
import java.io.File
import kotlin.math.max

/**
 * Batch slideshow export (tests / fallback) and AAC mux helper for timelapse-with-audio.
 * Live recording uses [TimelapseSlideshowRecorder] instead of [encodeSlideshowVideo].
 */
object TimelapseSlideshowMuxer {

    private const val TAG = "TimelapseSlideshow"

    fun compose(
        jpegFrames: List<File>,
        totalDurationMs: Long,
        intervalSec: Float,
        videoOnlyOut: File,
        audioSidecar: File,
        muxedOut: File,
    ): Boolean {
        if (!encodeSlideshowVideo(jpegFrames, totalDurationMs, intervalSec, videoOnlyOut)) {
            return false
        }
        return VideoPcmAacMuxer.mux(videoOnlyOut, audioSidecar, muxedOut)
    }

    /** Offline/batch video-only slideshow (unit/integration fallback). */
    fun encodeSlideshowVideo(
        jpegFrames: List<File>,
        totalDurationMs: Long,
        intervalSec: Float,
        videoOnlyOut: File,
    ): Boolean {
        if (jpegFrames.isEmpty()) {
            Log.e(TAG, "encodeSlideshowVideo: no frames")
            return false
        }
        val intervalMs = max(1L, (intervalSec * 1000f).toLong())
        val segmentDurations =
            TimelapseSlideshowComposer.buildSegmentDurationsMs(
                jpegFrames.size,
                totalDurationMs,
                intervalMs,
            )
        if (segmentDurations.isEmpty()) return false
        val framesToUse = jpegFrames.take(segmentDurations.size)
        val recorder = TimelapseSlideshowRecorder(videoOnlyOut)
        var captureTimeMs = 0L
        for (i in framesToUse.indices) {
            val bytes =
                try {
                    framesToUse[i].readBytes()
                } catch (e: Exception) {
                    Log.e(TAG, "read ${framesToUse[i].name}", e)
                    recorder.cancel()
                    return false
                }
            if (!recorder.onStillCaptured(bytes, captureTimeMs)) {
                recorder.cancel()
                return false
            }
            if (i + 1 < framesToUse.size) {
                captureTimeMs += segmentDurations[i]
            }
        }
        return recorder.finish(totalDurationMs)
    }
}
