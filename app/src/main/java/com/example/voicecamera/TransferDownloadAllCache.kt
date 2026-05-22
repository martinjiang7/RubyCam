package com.example.voicecamera

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds a cached VCEN-encrypted ZIP for `/download-all` so the server can serve
 * [Content-Length], `Accept-Ranges: bytes`, and resume interrupted transfers.
 */
class TransferDownloadAllCache(
    private val context: Context,
    private val cacheDir: File,
) {
    data class Entry(
        val encryptedFile: File,
        val zipDisplayName: String,
        val sourceFiles: List<RemoteMediaFile>,
        val totalBytes: Long,
        val fingerprint: String,
    ) {
        fun deleteFiles() {
            encryptedFile.delete()
        }
    }

    @Volatile
    private var entry: Entry? = null

    fun getOrBuild(
        files: List<RemoteMediaFile>,
        pin: CharArray,
        salt: ByteArray,
    ): Entry? {
        if (files.isEmpty()) return null
        val fp = fingerprint(files)
        synchronized(this) {
            entry?.let { cached ->
                if (cached.fingerprint == fp && cached.encryptedFile.isFile) {
                    return cached
                }
                cached.deleteFiles()
            }
            return buildLocked(files, fp, pin, salt)?.also { entry = it }
        }
    }

    fun current(): Entry? = entry

    fun clear() {
        synchronized(this) {
            entry?.deleteFiles()
            entry = null
        }
    }

    private fun buildLocked(
        files: List<RemoteMediaFile>,
        fp: String,
        pin: CharArray,
        salt: ByteArray,
    ): Entry? {
        cacheDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val zipName = "VoiceCamera-$stamp.zip"
        val encFile = File(cacheDir, "download-all-$stamp.vcen")
        try {
            FileOutputStream(encFile).use { fileOut ->
                StreamingFileCipher.encryptingOutputStream(fileOut, pin, salt).use { encOut ->
                    ZipOutputStream(encOut).use { zos ->
                        for (item in files.sortedBy { it.displayName }) {
                            zos.putNextEntry(ZipEntry(item.displayName))
                            VoiceCameraMedia.openInputStream(context, item)?.use { input ->
                                input.copyTo(zos)
                            } ?: Log.w(TAG, "zip skip unreadable: ${item.displayName}")
                            zos.closeEntry()
                        }
                        zos.finish()
                    }
                }
            }
            val size = encFile.length()
            if (size <= 0L) {
                encFile.delete()
                return null
            }
            Log.i(TAG, "download-all cache ready ${encFile.name} bytes=$size files=${files.size}")
            return Entry(
                encryptedFile = encFile,
                zipDisplayName = zipName,
                sourceFiles = files,
                totalBytes = size,
                fingerprint = fp,
            )
        } catch (e: Exception) {
            Log.e(TAG, "download-all cache build failed", e)
            encFile.delete()
            return null
        }
    }

    companion object {
        private const val TAG = "TransferDlAll"

        fun fingerprint(files: List<RemoteMediaFile>): String =
            files
                .sortedBy { it.displayName }
                .joinToString("|") { "${it.displayName}:${VoiceCameraMedia.contentLength(it)}" }
    }
}

/** Parsed HTTP Range: bytes=start-end (single range only). */
data class HttpByteRange(
    val start: Long,
    val endInclusive: Long,
) {
    val length: Long get() = endInclusive - start + 1
}

fun parseHttpByteRange(
    header: String?,
    totalSize: Long,
): HttpByteRange? {
    if (header.isNullOrBlank() || totalSize <= 0L) return null
    val trimmed = header.trim()
    if (!trimmed.lowercase(Locale.US).startsWith("bytes=")) return null
    val spec = trimmed.substring(6).trim()
    if (spec.contains(',')) return null
    val dash = spec.indexOf('-')
    if (dash < 0) return null
    val startPart = spec.substring(0, dash)
    val endPart = spec.substring(dash + 1)
    val start: Long
    val end: Long
    when {
        startPart.isEmpty() -> {
            val suffix = endPart.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            start = (totalSize - suffix).coerceAtLeast(0L)
            end = totalSize - 1
        }
        endPart.isEmpty() -> {
            start = startPart.toLongOrNull() ?: return null
            end = totalSize - 1
        }
        else -> {
            start = startPart.toLongOrNull() ?: return null
            end = endPart.toLongOrNull() ?: return null
        }
    }
    if (start < 0 || end < start || start >= totalSize) return null
    return HttpByteRange(start, end.coerceAtMost(totalSize - 1))
}

fun copyFileRange(
    file: File,
    output: java.io.OutputStream,
    range: HttpByteRange,
) {
    FileInputStream(file).use { input ->
        var toSkip = range.start
        while (toSkip > 0) {
            val skipped = input.skip(toSkip)
            if (skipped <= 0) break
            toSkip -= skipped
        }
        val buffer = ByteArray(8192)
        var remaining = range.length
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
    }
}
