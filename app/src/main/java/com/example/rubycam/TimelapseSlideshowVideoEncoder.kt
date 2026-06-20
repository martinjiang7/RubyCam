package com.example.rubycam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import kotlin.math.max

/**
 * Incrementally writes a video-only H.264 MP4 for timelapse-with-audio.
 *
 * Each [appendHold] encodes **one** keyframe at the segment start PTS; the next segment's PTS
 * defines how long players hold that still (variable frame rate). No duplicate frames within an
 * interval — e.g. a 5 s hold is one encoded sample, not five copies.
 */
class TimelapseSlideshowVideoEncoder(private val outputFile: File) {

    private var encoder: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var muxTrack = -1
    private var muxStarted = false
    /** PTS (µs) for the next segment's single keyframe. */
    private var nextPtsUs = 0L
    private var width = 0
    private var height = 0
    private var started = false
    private var finished = false

    /** Prepare encoder/muxer using dimensions from the first JPEG. */
    fun startFromJpeg(jpegBytes: ByteArray): Boolean {
        if (started || finished) return false
        val bitmap = decodeJpegBytes(jpegBytes) ?: return false
        width = makeEven(bitmap.width)
        height = makeEven(bitmap.height)
        bitmap.recycle()
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()
        nextPtsUs = 0L
        return try {
            val format =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BIT_RATE)
                    // Nominal rate; actual spacing is driven by input PTS per [appendHold].
                    setInteger(MediaFormat.KEY_FRAME_RATE, 1)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            encoder = enc
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            started = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "startFromJpeg", e)
            releaseQuietly()
            false
        }
    }

    /**
     * Encode one keyframe for [jpegBytes] displayed for [durationMs].
     * Players hold the frame until the next sample PTS (VFR slideshow).
     */
    fun appendHold(jpegBytes: ByteArray, durationMs: Long): Boolean {
        if (!started || finished) return false
        val enc = encoder ?: return false
        val bitmap = decodeAndScale(jpegBytes, width, height) ?: return false
        val yuv = bitmapToNv12(bitmap, width, height)
        bitmap.recycle()
        val ptsUs = nextPtsUs
        return try {
            queueYuvKeyframe(enc, yuv, ptsUs)
            drainEncoder(endOfStream = false)
            nextPtsUs = ptsUs + durationMs.coerceAtLeast(1L) * 1_000L
            true
        } catch (e: Exception) {
            Log.e(TAG, "appendHold", e)
            false
        }
    }

    fun finish(): Boolean {
        if (finished) return outputFile.exists() && outputFile.length() > 0L
        finished = true
        val enc = encoder
        val mux = muxer
        if (!started || enc == null || mux == null) {
            releaseQuietly()
            return false
        }
        return try {
            var inputDone = false
            while (!inputDone) {
                val inIx = enc.dequeueInputBuffer(10_000)
                if (inIx >= 0) {
                    enc.queueInputBuffer(
                        inIx,
                        0,
                        0,
                        nextPtsUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                    )
                    inputDone = true
                }
            }
            drainEncoder(endOfStream = true)
            mux.stop()
            releaseQuietly()
            outFileExists()
        } catch (e: Exception) {
            Log.e(TAG, "finish", e)
            releaseQuietly()
            false
        }
    }

    fun cancel() {
        finished = true
        releaseQuietly()
        try {
            outputFile.delete()
        } catch (_: Throwable) {
        }
    }

    /** Wall-clock video duration encoded so far (µs). */
    fun encodedDurationUs(): Long = nextPtsUs

    private fun outFileExists(): Boolean = outputFile.exists() && outputFile.length() > 0L

    private fun drainEncoder(endOfStream: Boolean) {
        val enc = encoder ?: return
        val mux = muxer ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIx = enc.dequeueOutputBuffer(info, 10_000)
            when {
                outIx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    continue
                }
                outIx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxStarted) throw IllegalStateException("format changed twice")
                    muxTrack = mux.addTrack(enc.outputFormat)
                    mux.start()
                    muxStarted = true
                }
                outIx >= 0 -> {
                    if (!muxStarted) {
                        enc.releaseOutputBuffer(outIx, false)
                        continue
                    }
                    val ob = enc.getOutputBuffer(outIx)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        mux.writeSampleData(muxTrack, ob, info)
                    }
                    enc.releaseOutputBuffer(outIx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return
                    }
                }
            }
        }
    }

    private fun releaseQuietly() {
        try {
            muxer?.release()
        } catch (_: Throwable) {
        }
        muxer = null
        try {
            encoder?.release()
        } catch (_: Throwable) {
        }
        encoder = null
    }

    companion object {
        private const val TAG = "TimelapseSlideshowEnc"
        /** Still-heavy slideshow; one I-frame per interval compresses well at moderate bitrate. */
        private const val VIDEO_BIT_RATE = 2_000_000

        fun decodeJpegBytes(jpegBytes: ByteArray): Bitmap? =
            try {
                BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
            } catch (e: Exception) {
                Log.e(TAG, "decodeJpegBytes", e)
                null
            }

        fun decodeJpegFile(file: File): Bitmap? {
            if (!file.exists() || file.length() == 0L) return null
            return try {
                BitmapFactory.decodeFile(file.absolutePath)
            } catch (e: Exception) {
                Log.e(TAG, "decodeJpegFile ${file.name}", e)
                null
            }
        }

        fun decodeAndScale(jpegBytes: ByteArray, width: Int, height: Int): Bitmap? {
            val raw = decodeJpegBytes(jpegBytes) ?: return null
            return scaleBitmap(raw, width, height)
        }

        fun decodeAndScale(file: File, width: Int, height: Int): Bitmap? {
            val raw = decodeJpegFile(file) ?: return null
            return scaleBitmap(raw, width, height)
        }

        private fun scaleBitmap(raw: Bitmap, width: Int, height: Int): Bitmap {
            if (raw.width == width && raw.height == height) return raw
            val scaled = Bitmap.createScaledBitmap(raw, width, height, true)
            if (scaled !== raw) raw.recycle()
            return scaled
        }

        fun makeEven(value: Int): Int {
            val v = max(2, value)
            return if (v % 2 == 0) v else v - 1
        }

        /** Queue a full YUV420 frame as a sync (I) sample at [ptsUs]. */
        fun queueYuvKeyframe(
            encoder: MediaCodec,
            yuv: ByteArray,
            ptsUs: Long,
        ) {
            var offset = 0
            var remaining = yuv.size
            while (remaining > 0) {
                val inIx = encoder.dequeueInputBuffer(10_000)
                if (inIx < 0) continue
                val inBuf = encoder.getInputBuffer(inIx) ?: break
                inBuf.clear()
                val chunk = minOf(inBuf.remaining(), remaining)
                inBuf.put(yuv, offset, chunk)
                val eosChunk = remaining - chunk == 0
                val flags =
                    if (eosChunk) {
                        MediaCodec.BUFFER_FLAG_SYNC_FRAME
                    } else {
                        0
                    }
                encoder.queueInputBuffer(inIx, 0, chunk, ptsUs, flags)
                offset += chunk
                remaining -= chunk
            }
        }

        /** NV12 layout for [MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible]. */
        fun bitmapToNv12(bitmap: Bitmap, width: Int, height: Int): ByteArray {
            val argb = IntArray(width * height)
            bitmap.getPixels(argb, 0, width, 0, 0, width, height)
            val ySize = width * height
            val uvSize = ySize / 2
            val out = ByteArray(ySize + uvSize)
            var yIndex = 0
            var uvIndex = ySize
            for (j in 0 until height) {
                for (i in 0 until width) {
                    val c = argb[j * width + i]
                    val r = c shr 16 and 0xFF
                    val g = c shr 8 and 0xFF
                    val b = c and 0xFF
                    val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                    out[yIndex++] = y.coerceIn(0, 255).toByte()
                    if (j % 2 == 0 && i % 2 == 0) {
                        val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                        val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                        out[uvIndex++] = u.coerceIn(0, 255).toByte()
                        out[uvIndex++] = v.coerceIn(0, 255).toByte()
                    }
                }
            }
            return out
        }
    }
}
