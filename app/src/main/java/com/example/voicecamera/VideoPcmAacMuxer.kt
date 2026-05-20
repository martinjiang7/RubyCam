package com.example.voicecamera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Muxes a **video-only** MP4 (CameraX / Camera2) with audio into one MP4 with AAC.
 *
 * **Preferred path:** live AAC sidecar ([LiveAacStreamRecorder] `.vca1`) — stop-time work is
 * interleave-only (video streamed from disk, audio frames read sequentially).
 *
 * **Legacy path:** raw PCM (`.pcm`) — full-duration encode-on-stop (slow for long clips).
 */
object VideoPcmAacMuxer {

    private const val TAG = "VideoPcmAacMuxer"
    private const val SAMPLE_RATE = LiveAacStreamRecorder.SAMPLE_RATE
    private const val CHANNELS = LiveAacStreamRecorder.CHANNELS
    private const val BYTES_PER_SAMPLE = LiveAacStreamRecorder.BYTES_PER_SAMPLE
    private const val BIT_RATE = LiveAacStreamRecorder.BIT_RATE
    private const val VIDEO_READ_BUF_BYTES = 1024 * 1024

    private data class EncodedSample(val data: ByteArray, val info: MediaCodec.BufferInfo)

    fun mux(videoOnlyMp4: File, audioSidecar: File, outMp4: File): Boolean {
        if (!videoOnlyMp4.exists() || !audioSidecar.exists()) {
            Log.e(TAG, "missing input")
            return false
        }
        return when {
            isLiveAacSidecar(audioSidecar) -> muxFromLiveAacStream(videoOnlyMp4, audioSidecar, outMp4)
            audioSidecar.extension.equals("pcm", ignoreCase = true) ->
                muxFromPcm(videoOnlyMp4, audioSidecar, outMp4)
            else -> {
                Log.w(TAG, "unknown audio sidecar ${audioSidecar.name}; trying live AAC header")
                if (isLiveAacSidecar(audioSidecar)) {
                    muxFromLiveAacStream(videoOnlyMp4, audioSidecar, outMp4)
                } else {
                    muxFromPcm(videoOnlyMp4, audioSidecar, outMp4)
                }
            }
        }
    }

    /**
     * Same as [mux] but writes the finished MP4 directly to a [ParcelFileDescriptor] (e.g.
     * MediaStore `rw` PFD) so the final gallery write avoids an extra full-file copy.
     */
    fun muxToParcelFileDescriptor(
        videoOnlyMp4: File,
        audioSidecar: File,
        pfd: ParcelFileDescriptor,
    ): Boolean {
        if (!videoOnlyMp4.exists() || !audioSidecar.exists()) {
            Log.e(TAG, "missing input")
            return false
        }
        if (!isLiveAacSidecar(audioSidecar)) {
            Log.e(TAG, "muxToParcelFileDescriptor requires live AAC sidecar")
            return false
        }
        val t0 = System.nanoTime()
        val videoDurationUs = probeVideoDurationUsFast(videoOnlyMp4)
        val audioFormat = readLiveAacFormat(audioSidecar) ?: return false
        val ok =
            muxStreamingFromAacFileToFd(
                videoOnlyMp4,
                audioSidecar,
                audioFormat,
                pfd.fileDescriptor,
                maxAudioPtsUs = if (videoDurationUs > 0L) videoDurationUs else Long.MAX_VALUE,
            )
        if (ok) {
            val ms = (System.nanoTime() - t0) / 1_000_000L
            Log.i(TAG, "muxToParcelFileDescriptor ok ms=$ms videoUs=$videoDurationUs")
        }
        return ok
    }

    private fun isLiveAacSidecar(file: File): Boolean {
        if (!file.exists() || file.length() < LiveAacStreamRecorder.MAGIC.size + 4) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val magic = ByteArray(LiveAacStreamRecorder.MAGIC.size)
                raf.readFully(magic)
                magic.contentEquals(LiveAacStreamRecorder.MAGIC)
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Fast path: audio already AAC on disk during record. */
    private fun muxFromLiveAacStream(videoOnlyMp4: File, aacSidecar: File, outMp4: File): Boolean {
        val t0 = System.nanoTime()
        val videoDurationUs = probeVideoDurationUsFast(videoOnlyMp4)
        val audioFormat = readLiveAacFormat(aacSidecar) ?: return false
        val ok =
            muxStreamingFromAacFile(
                videoOnlyMp4,
                aacSidecar,
                audioFormat,
                outMp4,
                maxAudioPtsUs = if (videoDurationUs > 0L) videoDurationUs else Long.MAX_VALUE,
            )
        if (ok) {
            val ms = (System.nanoTime() - t0) / 1_000_000L
            Log.i(TAG, "muxFromLiveAacStream ok ms=$ms videoUs=$videoDurationUs")
        }
        return ok
    }

    private fun readLiveAacFormat(file: File): MediaFormat? {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val magic = ByteArray(LiveAacStreamRecorder.MAGIC.size)
                raf.readFully(magic)
                if (!magic.contentEquals(LiveAacStreamRecorder.MAGIC)) return null
                val blobLen = raf.readInt()
                if (blobLen <= 0 || blobLen > 64 * 1024) return null
                val blob = ByteArray(blobLen)
                raf.readFully(blob)
                val bb = ByteBuffer.wrap(blob).order(ByteOrder.BIG_ENDIAN)
                val csdLen = bb.int
                if (csdLen <= 0 || csdLen > blobLen) return null
                val csd = ByteArray(csdLen)
                bb.get(csd)
                val sampleRate = bb.int
                val channels = bb.int
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
                    .apply {
                        setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                        setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                    }
            }
        } catch (e: Exception) {
            Log.e(TAG, "readLiveAacFormat", e)
            null
        }
    }

    private fun muxStreamingFromAacFile(
        videoOnlyMp4: File,
        aacSidecar: File,
        audioFormat: MediaFormat,
        outMp4: File,
        maxAudioPtsUs: Long,
    ): Boolean {
        outMp4.parentFile?.mkdirs()
        if (outMp4.exists()) outMp4.delete()

        val videoEx = MediaExtractor()
        val aacRaf = RandomAccessFile(aacSidecar, "r")
        return try {
            if (!setDataSourceCompat(videoEx, videoOnlyMp4)) {
                Log.e(TAG, "setDataSource failed for video file")
                return false
            }
            val vTrack = findTrack(videoEx, "video/")
            if (vTrack < 0) {
                logExtractorTrackDiagnostics(videoOnlyMp4, videoEx)
                return false
            }
            videoEx.selectTrack(vTrack)
            val videoFormat = videoEx.getTrackFormat(vTrack)

            val magic = ByteArray(LiveAacStreamRecorder.MAGIC.size)
            aacRaf.readFully(magic)
            val formatBlobLen = aacRaf.readInt()
            aacRaf.seek(LiveAacStreamRecorder.MAGIC.size + 4L + formatBlobLen)

            val mux = MediaMuxer(outMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxVideo = mux.addTrack(videoFormat)
            val muxAudio = mux.addTrack(audioFormat)
            mux.start()

            val buf = ByteBuffer.allocate(VIDEO_READ_BUF_BYTES)
            var videoDone = false
            var audioDone = false
            var nextAudio: EncodedSample? = readNextAacFrame(aacRaf, maxAudioPtsUs)

            while (!videoDone || !audioDone) {
                val videoPts =
                    if (!videoDone) {
                        videoEx.sampleTime
                    } else {
                        Long.MAX_VALUE
                    }
                val audioPts =
                    if (!audioDone && nextAudio != null) {
                        nextAudio!!.info.presentationTimeUs
                    } else {
                        Long.MAX_VALUE
                    }

                val pickVideo =
                    when {
                        videoDone -> false
                        audioDone -> true
                        else -> videoPts <= audioPts
                    }

                if (pickVideo) {
                    buf.clear()
                    val n = videoEx.readSampleData(buf, 0)
                    if (n < 0) {
                        videoDone = true
                        continue
                    }
                    val inf = MediaCodec.BufferInfo()
                    inf.set(0, n, videoEx.sampleTime, videoEx.sampleFlags)
                    buf.position(0)
                    buf.limit(n)
                    mux.writeSampleData(muxVideo, buf, inf)
                    if (!videoEx.advance()) {
                        videoDone = true
                    }
                } else {
                    val s = nextAudio!!
                    val bb = ByteBuffer.wrap(s.data)
                    mux.writeSampleData(muxAudio, bb, s.info)
                    nextAudio = readNextAacFrame(aacRaf, maxAudioPtsUs)
                    if (nextAudio == null) {
                        audioDone = true
                    }
                }
            }

            mux.stop()
            mux.release()
            Log.d(TAG, "mux ok (live AAC stream)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "muxStreamingFromAacFile", e)
            false
        } finally {
            try {
                videoEx.release()
            } catch (_: Throwable) {
            }
            try {
                aacRaf.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun muxStreamingFromAacFileToFd(
        videoOnlyMp4: File,
        aacSidecar: File,
        audioFormat: MediaFormat,
        outFd: java.io.FileDescriptor,
        maxAudioPtsUs: Long,
    ): Boolean {
        val videoEx = MediaExtractor()
        val aacRaf = RandomAccessFile(aacSidecar, "r")
        return try {
            if (!setDataSourceCompat(videoEx, videoOnlyMp4)) {
                Log.e(TAG, "setDataSource failed for video file")
                return false
            }
            val vTrack = findTrack(videoEx, "video/")
            if (vTrack < 0) {
                logExtractorTrackDiagnostics(videoOnlyMp4, videoEx)
                return false
            }
            videoEx.selectTrack(vTrack)
            val videoFormat = videoEx.getTrackFormat(vTrack)

            val magic = ByteArray(LiveAacStreamRecorder.MAGIC.size)
            aacRaf.readFully(magic)
            val formatBlobLen = aacRaf.readInt()
            aacRaf.seek(LiveAacStreamRecorder.MAGIC.size + 4L + formatBlobLen)

            val mux = MediaMuxer(outFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxVideo = mux.addTrack(videoFormat)
            val muxAudio = mux.addTrack(audioFormat)
            mux.start()

            val buf = ByteBuffer.allocate(VIDEO_READ_BUF_BYTES)
            var videoDone = false
            var audioDone = false
            var nextAudio: EncodedSample? = readNextAacFrame(aacRaf, maxAudioPtsUs)

            while (!videoDone || !audioDone) {
                val videoPts =
                    if (!videoDone) {
                        videoEx.sampleTime
                    } else {
                        Long.MAX_VALUE
                    }
                val audioPts =
                    if (!audioDone && nextAudio != null) {
                        nextAudio!!.info.presentationTimeUs
                    } else {
                        Long.MAX_VALUE
                    }

                val pickVideo =
                    when {
                        videoDone -> false
                        audioDone -> true
                        else -> videoPts <= audioPts
                    }

                if (pickVideo) {
                    buf.clear()
                    val n = videoEx.readSampleData(buf, 0)
                    if (n < 0) {
                        videoDone = true
                        continue
                    }
                    val inf = MediaCodec.BufferInfo()
                    inf.set(0, n, videoEx.sampleTime, videoEx.sampleFlags)
                    buf.position(0)
                    buf.limit(n)
                    mux.writeSampleData(muxVideo, buf, inf)
                    if (!videoEx.advance()) {
                        videoDone = true
                    }
                } else {
                    val s = nextAudio!!
                    val bb = ByteBuffer.wrap(s.data)
                    mux.writeSampleData(muxAudio, bb, s.info)
                    nextAudio = readNextAacFrame(aacRaf, maxAudioPtsUs)
                    if (nextAudio == null) {
                        audioDone = true
                    }
                }
            }

            mux.stop()
            mux.release()
            Log.d(TAG, "mux ok (live AAC stream → fd)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "muxStreamingFromAacFileToFd", e)
            false
        } finally {
            try {
                videoEx.release()
            } catch (_: Throwable) {
            }
            try {
                aacRaf.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readNextAacFrame(raf: RandomAccessFile, maxPtsUs: Long): EncodedSample? {
        while (raf.filePointer < raf.length()) {
            val pts = raf.readLong()
            val size = raf.readInt()
            if (pts < 0L || size <= 0) {
                if (size > 0) {
                    raf.seek(raf.filePointer + size)
                    raf.readInt() // flags
                }
                return null
            }
            if (pts > maxPtsUs) {
                raf.seek(raf.filePointer + size)
                raf.readInt()
                return null
            }
            val data = ByteArray(size)
            raf.readFully(data)
            val flags = raf.readInt()
            val info = MediaCodec.BufferInfo()
            info.set(0, size, pts, flags)
            return EncodedSample(data, info)
        }
        return null
    }

    private fun muxFromPcm(videoOnlyMp4: File, pcm16Mono16k: File, outMp4: File): Boolean {
        val t0 = System.nanoTime()
        outMp4.parentFile?.mkdirs()
        if (outMp4.exists()) outMp4.delete()

        val videoDurationUs = probeVideoDurationUs(pcm16Mono16k, videoOnlyMp4)
        if (videoDurationUs <= 0L) {
            Log.w(TAG, "video duration unknown; using full PCM length (${pcm16Mono16k.length()} bytes)")
        }
        val maxPcmBytes =
            if (videoDurationUs > 0L) {
                ((videoDurationUs / 1_000_000.0) * SAMPLE_RATE * BYTES_PER_SAMPLE).toLong()
                    .coerceIn(0L, pcm16Mono16k.length())
            } else {
                pcm16Mono16k.length()
            }

        val encoded = encodePcmToAac(pcm16Mono16k, maxPcmBytes) ?: return false
        val ok = muxStreaming(videoOnlyMp4, encoded.samples, encoded.format, outMp4)
        if (ok) {
            val ms = (System.nanoTime() - t0) / 1_000_000L
            Log.i(TAG, "muxFromPcm ok ms=$ms")
        }
        return ok
    }

    private data class EncodedAudioTrack(
        val format: MediaFormat,
        val samples: List<EncodedSample>,
    )

    private fun encodePcmToAac(pcm16Mono16k: File, maxPcmBytes: Long): EncodedAudioTrack? {
        val encFmt =
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS)
                .apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
                }

        val encoder =
            try {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            } catch (e: Exception) {
                Log.e(TAG, "createEncoder", e)
                return null
            }

        var audioOutFormat: MediaFormat? = null
        val audioSamples = ArrayList<EncodedSample>()

        try {
            encoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val pcmIn = FileInputStream(pcm16Mono16k)
            try {
                val pcmChunk = ByteArray(8192)
                var pcmReadTotal = 0L
                var samplesQueued = 0L
                var inputEos = false

                encodeLoop@ while (true) {
                    if (!inputEos && pcmReadTotal < maxPcmBytes) {
                        val inIx = encoder.dequeueInputBuffer(10_000)
                        if (inIx >= 0) {
                            val inBuf = encoder.getInputBuffer(inIx) ?: continue@encodeLoop
                            inBuf.clear()
                            val want =
                                min(pcmChunk.size.toLong(), maxPcmBytes - pcmReadTotal).toInt()
                            if (want <= 0) {
                                encoder.queueInputBuffer(
                                    inIx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEos = true
                            } else {
                                val n = pcmIn.read(pcmChunk, 0, want)
                                if (n <= 0) {
                                    encoder.queueInputBuffer(
                                        inIx,
                                        0,
                                        0,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                    )
                                    inputEos = true
                                } else {
                                    val ptsUs = samplesQueued * 1_000_000L / SAMPLE_RATE
                                    inBuf.put(pcmChunk, 0, n)
                                    encoder.queueInputBuffer(inIx, 0, n, ptsUs, 0)
                                    pcmReadTotal += n
                                    samplesQueued += n / BYTES_PER_SAMPLE
                                }
                            }
                        }
                    } else if (!inputEos) {
                        val inIx = encoder.dequeueInputBuffer(10_000)
                        if (inIx >= 0) {
                            encoder.queueInputBuffer(
                                inIx,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEos = true
                        }
                    }

                    val info = MediaCodec.BufferInfo()
                    val outIx = encoder.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        outIx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            audioOutFormat = encoder.outputFormat
                        }
                        outIx >= 0 -> {
                            val ob = encoder.getOutputBuffer(outIx)
                            if (ob == null) {
                                encoder.releaseOutputBuffer(outIx, false)
                                continue@encodeLoop
                            }
                            if (info.size > 0) {
                                val copy = ByteArray(info.size)
                                ob.position(info.offset)
                                ob.limit(info.offset + info.size)
                                ob.get(copy)
                                val ni = MediaCodec.BufferInfo()
                                ni.set(0, copy.size, info.presentationTimeUs, info.flags)
                                audioSamples.add(EncodedSample(copy, ni))
                            }
                            encoder.releaseOutputBuffer(outIx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break@encodeLoop
                            }
                        }
                    }
                }
            } finally {
                try {
                    pcmIn.close()
                } catch (_: Throwable) {
                }
            }

            encoder.stop()
            encoder.release()

            val af = audioOutFormat
            if (af == null) {
                Log.e(TAG, "no audio output format")
                return null
            }
            if (audioSamples.isEmpty()) {
                Log.e(TAG, "no audio samples encoded")
                return null
            }
            Log.d(TAG, "aac encoded: samples=${audioSamples.size} pcmBytes=$maxPcmBytes")
            return EncodedAudioTrack(af, audioSamples)
        } catch (e: Exception) {
            Log.e(TAG, "encodePcmToAac", e)
            try {
                encoder.release()
            } catch (_: Throwable) {
            }
            return null
        }
    }

    private fun muxStreaming(
        videoOnlyMp4: File,
        audioSamples: List<EncodedSample>,
        audioFormat: MediaFormat,
        outMp4: File,
    ): Boolean {
        val videoEx = MediaExtractor()
        return try {
            if (!setDataSourceCompat(videoEx, videoOnlyMp4)) {
                Log.e(TAG, "setDataSource failed for video file")
                return false
            }
            val vTrack = findTrack(videoEx, "video/")
            if (vTrack < 0) {
                logExtractorTrackDiagnostics(videoOnlyMp4, videoEx)
                return false
            }
            videoEx.selectTrack(vTrack)
            val videoFormat = videoEx.getTrackFormat(vTrack)

            val mux = MediaMuxer(outMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxVideo = mux.addTrack(videoFormat)
            val muxAudio = mux.addTrack(audioFormat)
            mux.start()

            val buf = ByteBuffer.allocate(VIDEO_READ_BUF_BYTES)
            var ai = 0
            var videoDone = false

            while (!videoDone || ai < audioSamples.size) {
                val videoPts =
                    if (!videoDone) {
                        videoEx.sampleTime
                    } else {
                        Long.MAX_VALUE
                    }
                val audioPts =
                    if (ai < audioSamples.size) {
                        audioSamples[ai].info.presentationTimeUs
                    } else {
                        Long.MAX_VALUE
                    }

                val pickVideo =
                    when {
                        videoDone -> false
                        ai >= audioSamples.size -> true
                        else -> videoPts <= audioPts
                    }

                if (pickVideo) {
                    buf.clear()
                    val n = videoEx.readSampleData(buf, 0)
                    if (n < 0) {
                        videoDone = true
                        continue
                    }
                    val inf = MediaCodec.BufferInfo()
                    inf.set(0, n, videoEx.sampleTime, videoEx.sampleFlags)
                    buf.position(0)
                    buf.limit(n)
                    mux.writeSampleData(muxVideo, buf, inf)
                    if (!videoEx.advance()) {
                        videoDone = true
                    }
                } else {
                    val s = audioSamples[ai++]
                    val bb = ByteBuffer.wrap(s.data)
                    mux.writeSampleData(muxAudio, bb, s.info)
                }
            }

            mux.stop()
            mux.release()
            Log.d(TAG, "mux ok (streaming video): audioSamples=${audioSamples.size}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "muxStreaming", e)
            false
        } finally {
            try {
                videoEx.release()
            } catch (_: Throwable) {
            }
        }
    }

    /** Metadata-only duration (no full sample scan) — used for live-AAC mux trim. */
    private fun probeVideoDurationUsFast(file: File): Long {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            if (ms != null && ms > 0L) {
                return ms * 1000L
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaMetadataRetriever duration failed", e)
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
        return 0L
    }

    private fun probeVideoDurationUs(pcmFile: File, videoFile: File): Long {
        var best = probeVideoDurationUsFast(videoFile)
        if (best > 0L) {
            return best
        }

        val ex = MediaExtractor()
        try {
            if (!setDataSourceCompat(ex, videoFile)) {
                return best
            }
            val vi = findTrack(ex, "video/")
            if (vi < 0) {
                logExtractorTrackDiagnostics(videoFile, ex)
                return best
            }
            ex.selectTrack(vi)
            var maxUs = 0L
            val buf = ByteBuffer.allocate(VIDEO_READ_BUF_BYTES)
            while (true) {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                maxUs = maxOf(maxUs, ex.sampleTime)
                if (!ex.advance()) break
            }
            val scanned = maxUs + 33_333L
            if (scanned > best) best = scanned
        } catch (e: Exception) {
            Log.w(TAG, "MediaExtractor duration scan failed", e)
        } finally {
            ex.release()
        }
        if (best <= 0L) {
            val pcmBytes = pcmFile.length()
            if (pcmBytes > 0L) {
                best = pcmBytes * 1_000_000L / (SAMPLE_RATE * BYTES_PER_SAMPLE)
            }
        }
        return best
    }

    private fun logExtractorTrackDiagnostics(file: File, ex: MediaExtractor) {
        try {
            val n = ex.trackCount
            val mimes = buildString {
                for (i in 0 until n) {
                    val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: "?"
                    append(if (i > 0) ", " else "")
                    append("[$i]=$mime")
                }
            }
            Log.e(
                TAG,
                "video track missing or unreadable: path=${file.absolutePath} len=${file.length()} tracks=$n $mimes",
            )
        } catch (e: Exception) {
            Log.e(TAG, "video track missing (could not list tracks)", e)
        }
    }

    private fun setDataSourceCompat(ex: MediaExtractor, file: File): Boolean {
        if (!file.exists() || file.length() == 0L) return false
        try {
            ex.setDataSource(file.absolutePath)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "setDataSource(path) failed, trying fd", e)
        }
        return try {
            RandomAccessFile(file, "r").use { raf ->
                ex.setDataSource(raf.fd, 0, file.length())
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "setDataSource(fd) failed", e)
            false
        }
    }

    private fun findTrack(ex: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }
}
