package com.example.voicecamera

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Plain-file cache for `/file/{name}` with instant HEAD and tee streaming on first GET
 * (write to socket + `.part` cache simultaneously).
 */
class TransferFileCache(
    private val context: Context,
    private val cacheDir: File,
) {
    data class Entry(
        val partFile: File,
        val displayName: String,
        val plainLength: Long,
        val fingerprint: String,
    ) {
        fun deleteFiles() {
            partFile.delete()
        }
    }

    data class FileMeta(
        val displayName: String,
        val plainLength: Long,
        val totalBytes: Long,
        val cacheComplete: Boolean,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    /**
     * Fixed striping avoids an unbounded per-filename mutex map while serializing conflicting work
     * on the same [RemoteMediaFile.displayName] (partial cache mutations + coherent reads).
     */
    private val streamStripes = Array(STREAM_STRIPE_COUNT) { Any() }

    private fun streamStripeFor(displayName: String): Any {
        var h = displayName.hashCode()
        if (h == 0) h = 946_771 // avoid bucket 0 hot-spot collapse
        return streamStripes[(h and Int.MAX_VALUE) % streamStripes.size]
    }

    fun meta(item: RemoteMediaFile): FileMeta {
        val plainLength = VoiceCameraMedia.contentLength(item)
        val cachedLen = partialLength(item)
        return FileMeta(
            displayName = item.displayName,
            plainLength = plainLength,
            totalBytes = plainLength,
            cacheComplete = cachedLen == plainLength && cachedLen > 0L,
        )
    }

    /** On-disk plain bytes available (partial or complete). */
    fun partialLength(item: RemoteMediaFile): Long {
        val fp = fingerprint(item)
        entries[item.displayName]?.let { entry ->
            if (entry.fingerprint == fp && entry.partFile.isFile) {
                return entry.partFile.length()
            }
        }
        val file = cacheFileFor(item, fp)
        return if (file.isFile) file.length() else 0L
    }

    fun cached(item: RemoteMediaFile): Entry? {
        val fp = fingerprint(item)
        val plainLength = VoiceCameraMedia.contentLength(item)
        entries[item.displayName]?.let { entry ->
            if (entry.fingerprint == fp &&
                entry.partFile.isFile &&
                entry.partFile.length() == plainLength
            ) {
                return entry
            }
            entry.deleteFiles()
            entries.remove(item.displayName, entry)
        }
        val legacy = cacheFileFor(item, fp)
        if (legacy.isFile && legacy.length() == plainLength) {
            return Entry(
                partFile = legacy,
                displayName = item.displayName,
                plainLength = plainLength,
                fingerprint = fp,
            ).also { entries[item.displayName] = it }
        }
        return null
    }

    /**
     * Writes plain bytes in [byteRange] to [output].
     * Uses complete or partial on-disk cache; reads from media source for missing suffix.
     */
    fun streamPlain(
        item: RemoteMediaFile,
        output: OutputStream,
        byteRange: HttpByteRange,
        shouldContinue: () -> Boolean = { true },
    ): FileMeta {
        val fp = fingerprint(item)
        val stripe = streamStripeFor(item.displayName)
        val plainLength = VoiceCameraMedia.contentLength(item)

        // Complete cache hits: snapshot path under stripe, stream without holding the lock.
        var completeFile: File? = null
        synchronized(stripe) {
            val partProbe = cacheFileFor(item, fp)
            invalidateStaleCacheFile(item, partProbe, fp)
            cached(item)?.let { entry ->
                if (entry.partFile.isFile && entry.partFile.length() == plainLength) {
                    completeFile = entry.partFile
                }
            }
        }
        completeFile?.let {
            copyFileRange(it, output, byteRange, shouldContinue)
            return fileMeta(item, plainLength, cacheComplete = true)
        }

        // Range starts beyond what is on disk: stream from MediaStore only (parallel with cache builders).
        var suffixOnlyRange: HttpByteRange? = null
        synchronized(stripe) {
            val partFile = cacheFileFor(item, fp)
            invalidateStaleCacheFile(item, partFile, fp)

            cached(item)?.let { entry ->
                if (entry.partFile.isFile && entry.partFile.length() == plainLength) {
                    completeFile = entry.partFile
                    return@synchronized
                }
            }

            val pl = VoiceCameraMedia.contentLength(item)
            var cachedLen = if (partFile.isFile) partFile.length() else 0L

            if (byteRange.start == 0L && cachedLen in 1 until pl) {
                partFile.delete()
                entries.remove(item.displayName)
                cachedLen = 0L
            }

            if (byteRange.start >= pl) {
                throw IOException("range beyond file: ${byteRange.start} >= $pl")
            }

            if (byteRange.start > cachedLen) {
                suffixOnlyRange = byteRange
            }
        }
        completeFile?.let {
            copyFileRange(it, output, byteRange, shouldContinue)
            return fileMeta(item, plainLength, cacheComplete = true)
        }
        suffixOnlyRange?.let { r ->
            streamPlainSuffixOnly(item, output, r, shouldContinue)
            return fileMeta(item, plainLength, cacheComplete = false)
        }

        var racedCompleteOutsideLock: File? = null

        fun transferUnderStripeWithoutCompleteHit(): FileMeta {
            val pl = VoiceCameraMedia.contentLength(item)
            val partFile = cacheFileFor(item, fp)
            invalidateStaleCacheFile(item, partFile, fp)

            var cachedLen = if (partFile.isFile) partFile.length() else 0L

            if (byteRange.start == 0L && cachedLen in 1 until pl) {
                partFile.delete()
                entries.remove(item.displayName)
                cachedLen = 0L
            }

            if (byteRange.start >= pl) {
                throw IOException("range beyond file: ${byteRange.start} >= $pl")
            }

            if (byteRange.start > cachedLen) {
                streamPlainSuffixOnly(item, output, byteRange, shouldContinue)
                return fileMeta(item, pl, cacheComplete = false)
            }

            if (cachedLen > 0L && byteRange.start < cachedLen) {
                val fromCacheEnd = minOf(byteRange.endInclusive, cachedLen - 1)
                copyFileRange(partFile, output, HttpByteRange(byteRange.start, fromCacheEnd), shouldContinue)
                if (byteRange.endInclusive < cachedLen) {
                    return fileMeta(item, pl, cacheComplete = false)
                }
            }

            if (byteRange.endInclusive >= cachedLen) {
                val continueStart = maxOf(byteRange.start, cachedLen)
                cachedLen =
                    appendPlainRange(
                        item = item,
                        partFile = partFile,
                        cachedLen = cachedLen,
                        output = output,
                        byteRange = HttpByteRange(continueStart, byteRange.endInclusive),
                        shouldContinue = shouldContinue,
                    )
            }

            if (cachedLen == pl) {
                entries[item.displayName] =
                    Entry(
                        partFile = partFile,
                        displayName = item.displayName,
                        plainLength = pl,
                        fingerprint = fp,
                    )
                Log.i(TAG, "file cache ready ${item.displayName} bytes=$pl")
                return fileMeta(item, pl, cacheComplete = true)
            }
            return fileMeta(item, pl, cacheComplete = false)
        }

        val metaAfterLock: FileMeta? =
            synchronized(stripe) {
                val plSnap = VoiceCameraMedia.contentLength(item)
                val partProbe = cacheFileFor(item, fp)
                invalidateStaleCacheFile(item, partProbe, fp)
                cached(item)?.let { entry ->
                    if (entry.partFile.isFile && entry.partFile.length() == plSnap) {
                        racedCompleteOutsideLock = entry.partFile
                        return@synchronized null
                    }
                }
                transferUnderStripeWithoutCompleteHit()
            }

        racedCompleteOutsideLock?.let {
            copyFileRange(it, output, byteRange, shouldContinue)
            return fileMeta(item, VoiceCameraMedia.contentLength(item), cacheComplete = true)
        }
        return metaAfterLock!!
    }

    /** Clears in-memory index only; on-disk partial caches are kept for resume. */
    fun dropMemoryIndex() {
        entries.clear()
    }

    /**
     * Clears IndexedDB-remote cache bookkeeping and the fingerprinted `.part` for this logical file.
     * Does not wipe other caches that share the same sanitized basename (distinct fingerprints).
     */
    fun clearItem(item: RemoteMediaFile) {
        val fp = fingerprint(item)
        entries.remove(item.displayName)?.deleteFiles()
        cacheFileFor(item, fp).takeIf { it.isFile }?.delete()
    }

    fun clearAll() {
        for (entry in entries.values) {
            entry.deleteFiles()
        }
        entries.clear()
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    private fun appendPlainRange(
        item: RemoteMediaFile,
        partFile: File,
        cachedLen: Long,
        output: OutputStream,
        byteRange: HttpByteRange,
        shouldContinue: () -> Boolean,
    ): Long {
        val plainLength = VoiceCameraMedia.contentLength(item)
        cacheDir.mkdirs()
        var fileOut: FileOutputStream? = null
        return try {
            fileOut =
                if (cachedLen == 0L) {
                    FileOutputStream(partFile)
                } else {
                    FileOutputStream(partFile, true)
                }
            val tee =
                RangeTeeOutputStream(
                    clientOut = output,
                    cacheOut = fileOut,
                    rangeStart = byteRange.start,
                    rangeEndInclusive = byteRange.endInclusive,
                    streamStartOffset = cachedLen,
                )
            VoiceCameraMedia.openInputStream(context, item)?.use { input ->
                skipInputBytes(input, byteRange.start, shouldContinue)
                copyPlainRangeLimited(input, tee, byteRange.length, shouldContinue)
            } ?: throw IOException("unreadable: ${item.displayName}")
            tee.flush()
            fileOut.flush()
            val size = partFile.length()
            if (size > plainLength) {
                partFile.delete()
                entries.remove(item.displayName)
                throw IOException("cache size overflow: $size vs $plainLength")
            }
            size
        } catch (e: Exception) {
            try {
                fileOut?.flush()
            } catch (_: Exception) {
                // ignore
            }
            entries.remove(item.displayName)
            throw e
        } finally {
            try {
                fileOut?.close()
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    /** Client already holds bytes before [byteRange.start); stream suffix only (no cache backfill). */
    private fun streamPlainSuffixOnly(
        item: RemoteMediaFile,
        output: OutputStream,
        byteRange: HttpByteRange,
        shouldContinue: () -> Boolean,
    ) {
        VoiceCameraMedia.openInputStream(context, item)?.use { input ->
            skipInputBytes(input, byteRange.start, shouldContinue)
            val buffer = ByteArray(8192)
            var remaining = byteRange.length
            while (remaining > 0) {
                if (!shouldContinue()) throw IOException("transfer aborted")
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read <= 0) break
                output.write(buffer, 0, read)
                remaining -= read
            }
        } ?: throw IOException("unreadable: ${item.displayName}")
        output.flush()
    }

    private fun invalidateStaleCacheFile(item: RemoteMediaFile, partFile: File, fp: String) {
        if (!partFile.isFile) return
        entries[item.displayName]?.let { entry ->
            if (entry.fingerprint != fp) {
                entry.deleteFiles()
                entries.remove(item.displayName, entry)
            }
        }
    }

    private fun fileMeta(
        item: RemoteMediaFile,
        plainLength: Long,
        cacheComplete: Boolean,
    ): FileMeta =
        FileMeta(
            displayName = item.displayName,
            plainLength = plainLength,
            totalBytes = plainLength,
            cacheComplete = cacheComplete,
        )

    private fun skipInputBytes(input: InputStream, bytes: Long, shouldContinue: () -> Boolean) {
        var remaining = bytes
        val buf = ByteArray(8192)
        while (remaining > 0) {
            if (!shouldContinue()) throw IOException("transfer aborted")
            val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (read <= 0) throw IOException("truncated plain skip")
            remaining -= read
        }
    }

    private fun copyPlainRangeLimited(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
        shouldContinue: () -> Boolean,
    ) {
        var remaining = maxBytes
        val buffer = ByteArray(8192)
        while (remaining > 0) {
            if (!shouldContinue()) throw IOException("transfer aborted")
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun cacheFileFor(item: RemoteMediaFile, fp: String): File {
        val safeName = item.displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(cacheDir, "$safeName-${fp.hashCode().toUInt()}.part")
    }

    /** Writes all streamed bytes to [cacheOut]; copies only [rangeStart..rangeEnd] to [clientOut]. */
    private class RangeTeeOutputStream(
        private val clientOut: OutputStream,
        private val cacheOut: OutputStream,
        private val rangeStart: Long,
        private val rangeEndInclusive: Long,
        streamStartOffset: Long = 0L,
    ) : OutputStream() {
        private var streamPos = streamStartOffset

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            cacheOut.write(b, off, len)
            val chunkStart = streamPos
            val chunkEnd = streamPos + len
            if (chunkEnd > rangeStart && chunkStart <= rangeEndInclusive) {
                val outStart = maxOf(chunkStart, rangeStart)
                val outEnd = minOf(chunkEnd - 1, rangeEndInclusive)
                val copyOff = off + (outStart - chunkStart).toInt()
                val copyLen = (outEnd - outStart + 1).toInt()
                clientOut.write(b, copyOff, copyLen)
            }
            streamPos = chunkEnd
        }

        override fun flush() {
            clientOut.flush()
            cacheOut.flush()
        }
    }

    companion object {
        private const val TAG = "TransferFileCache"
        private const val STREAM_STRIPE_COUNT = 32

        fun fingerprint(item: RemoteMediaFile): String =
            "${item.displayName}:${VoiceCameraMedia.contentLength(item)}"
    }
}
