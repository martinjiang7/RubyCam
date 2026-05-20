package com.example.voicecamera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Encodes 16 kHz mono PCM to AAC on the shared mic thread and appends frames to a sidecar file
 * ([MAGIC] + format blob + length-prefixed AAC access units). Used so stop-time mux only interleaves
 * video with disk-backed audio — no full-duration PCM→AAC pass.
 */
class LiveAacStreamRecorder(private val outputFile: File) : AutoCloseable {

    private val encoder: MediaCodec
    private val raf: RandomAccessFile
    private var audioFormat: MediaFormat? = null
    private var finished = false

    init {
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()
        raf = RandomAccessFile(outputFile, "rw")
        raf.write(MAGIC)
        raf.writeInt(0) // format blob length — patched in [finish]

        val encFmt =
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS)
                .apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
                }
        encoder =
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { enc ->
                enc.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                enc.start()
            }
    }

    /** Feed mono 16-bit PCM samples (same layout as [android.media.AudioRecord]). */
    fun feedPcm16(samples: ShortArray, count: Int) {
        if (finished || count <= 0) return
        var offset = 0
        var samplesQueued = totalPcmSamplesFed
        while (offset < count) {
            val inIx = encoder.dequeueInputBuffer(5_000)
            if (inIx < 0) {
                drainEncoder()
                continue
            }
            val inBuf = encoder.getInputBuffer(inIx) ?: break
            inBuf.clear()
            val chunkSamples = minOf((inBuf.capacity() / BYTES_PER_SAMPLE), count - offset)
            val byteCount = chunkSamples * BYTES_PER_SAMPLE
            for (i in 0 until chunkSamples) {
                val s = samples[offset + i]
                inBuf.put((s.toInt() and 0xFF).toByte())
                inBuf.put((s.toInt() shr 8 and 0xFF).toByte())
            }
            val ptsUs = samplesQueued * 1_000_000L / SAMPLE_RATE
            encoder.queueInputBuffer(inIx, 0, byteCount, ptsUs, 0)
            offset += chunkSamples
            samplesQueued += chunkSamples
            totalPcmSamplesFed = samplesQueued
            drainEncoder()
        }
    }

    /** Signal EOS, drain remaining AAC, write format header. Call from mic thread before join. */
    fun finish() {
        if (finished) return
        finished = true
        try {
            var eosSent = false
            repeat(64) {
                if (!eosSent) {
                    val inIx = encoder.dequeueInputBuffer(10_000)
                    if (inIx >= 0) {
                        encoder.queueInputBuffer(
                            inIx,
                            0,
                            0,
                            totalPcmSamplesFed * 1_000_000L / SAMPLE_RATE,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        eosSent = true
                    }
                }
                drainEncoder()
                if (encoderOutputEos) return@repeat
            }
            while (!encoderOutputEos) {
                drainEncoder()
            }
            writeFormatHeader()
            appendEndMarker()
        } catch (e: Exception) {
            Log.e(TAG, "finish", e)
        } finally {
            try {
                encoder.stop()
            } catch (_: Throwable) {
            }
            try {
                encoder.release()
            } catch (_: Throwable) {
            }
        }
    }

    override fun close() {
        if (!finished) finish()
        try {
            raf.close()
        } catch (_: Throwable) {
        }
    }

    private var totalPcmSamplesFed = 0L
    private var encoderOutputEos = false

    private fun drainEncoder() {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIx = encoder.dequeueOutputBuffer(info, 0)
            when {
                outIx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                outIx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    audioFormat = encoder.outputFormat
                }
                outIx >= 0 -> {
                    if (info.size > 0) {
                        val ob = encoder.getOutputBuffer(outIx) ?: continue
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        val copy = ByteArray(info.size)
                        ob.get(copy)
                        appendFrame(info.presentationTimeUs, copy, info.flags)
                    }
                    encoder.releaseOutputBuffer(outIx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoderOutputEos = true
                        return
                    }
                }
                else -> return
            }
        }
    }

    private fun appendFrame(ptsUs: Long, data: ByteArray, flags: Int) {
        raf.seek(raf.length())
        raf.writeLong(ptsUs)
        raf.writeInt(data.size)
        raf.write(data)
        raf.writeInt(flags)
    }

    private fun appendEndMarker() {
        raf.seek(raf.length())
        raf.writeLong(-1L)
        raf.writeInt(0)
        raf.writeInt(0)
    }

    private fun writeFormatHeader() {
        val fmt = audioFormat ?: return
        val csd = fmt.getByteBuffer("csd-0") ?: return
        val csdBytes = ByteArray(csd.remaining())
        csd.duplicate().get(csdBytes)
        val blob =
            ByteBuffer.allocate(4 + csdBytes.size + 4 + 4 + 4).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(csdBytes.size)
                put(csdBytes)
                putInt(SAMPLE_RATE)
                putInt(CHANNELS)
                putInt(BIT_RATE)
            }.array()
        raf.seek(MAGIC.size.toLong())
        raf.writeInt(blob.size)
        raf.write(blob)
    }

    companion object {
        private const val TAG = "LiveAacStream"
        val MAGIC = "VCA1".toByteArray(Charsets.US_ASCII)
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val BYTES_PER_SAMPLE = 2 * CHANNELS
        const val BIT_RATE = 96_000
        const val FILE_EXTENSION = "vca1"
    }
}
