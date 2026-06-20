package com.example.rubycam

import android.util.Log
import java.io.File

/**
 * Builds timelapse-with-audio video incrementally: each time a new still arrives, the previous
 * still is encoded for the elapsed interval. [finish] encodes the final hold segment.
 *
 * Threading: all methods must run on the same background thread (e.g. [java.util.concurrent.Executor]).
 */
class TimelapseSlideshowRecorder(private val outputFile: File) {

    private var encoder: TimelapseSlideshowVideoEncoder? = null
    private var previousJpeg: ByteArray? = null
    private var previousElapsedMs: Long = 0L
    private var stillCount = 0

    val capturedStillCount: Int
        get() = stillCount

    /**
     * @param elapsedMs milliseconds since recording start when this still was captured
     */
    fun onStillCaptured(jpegBytes: ByteArray, elapsedMs: Long): Boolean {
        val prev = previousJpeg
        if (prev != null) {
            val durationMs = (elapsedMs - previousElapsedMs).coerceAtLeast(1L)
            if (encoder == null) {
                encoder = TimelapseSlideshowVideoEncoder(outputFile)
                if (!encoder!!.startFromJpeg(prev)) {
                    Log.e(TAG, "encoder start failed")
                    return false
                }
            }
            if (!encoder!!.appendHold(prev, durationMs)) {
                Log.e(TAG, "appendHold failed at elapsed=$elapsedMs")
                return false
            }
        }
        previousJpeg = jpegBytes.copyOf()
        previousElapsedMs = elapsedMs
        stillCount++
        return true
    }

    /** @param stopElapsedMs wall-clock ms from record start to stop */
    fun finish(stopElapsedMs: Long): Boolean {
        val prev = previousJpeg
        if (prev == null || stillCount == 0) {
            cancel()
            return false
        }
        val tailMs = (stopElapsedMs - previousElapsedMs).coerceAtLeast(1L)
        if (encoder == null) {
            encoder = TimelapseSlideshowVideoEncoder(outputFile)
            if (!encoder!!.startFromJpeg(prev)) {
                cancel()
                return false
            }
        }
        if (!encoder!!.appendHold(prev, tailMs)) {
            cancel()
            return false
        }
        previousJpeg = null
        val ok = encoder!!.finish()
        encoder = null
        return ok
    }

    fun cancel() {
        previousJpeg = null
        encoder?.cancel()
        encoder = null
        stillCount = 0
    }

    companion object {
        private const val TAG = "TimelapseSlideshowRec"
    }
}
