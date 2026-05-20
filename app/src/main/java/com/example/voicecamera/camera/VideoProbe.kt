package com.example.voicecamera.camera

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.Log

/** Reads encoded video dimensions from a growing or finalized MP4. */
object VideoProbe {
    private const val TAG = "VoiceCamera"

    data class VideoSize(val width: Int, val height: Int) {
        override fun toString(): String = "${width}x$height"
    }

    fun readSize(path: String): VideoSize? {
        readWithExtractor(path)?.let { return it }
        return readWithRetriever(path)
    }

    private fun readWithExtractor(path: String): VideoSize? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(path)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                val w = format.getInteger(MediaFormat.KEY_WIDTH)
                val h = format.getInteger(MediaFormat.KEY_HEIGHT)
                Log.i(TAG, "MediaExtractor track $i mime=$mime size=${w}x$h path=$path")
                return VideoSize(w, h)
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "MediaExtractor failed path=$path", e)
            null
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readWithRetriever(path: String): VideoSize? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            if (w != null && h != null) {
                Log.i(TAG, "MediaMetadataRetriever size=${w}x$h path=$path")
                VideoSize(w, h)
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaMetadataRetriever failed path=$path", e)
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }
}
