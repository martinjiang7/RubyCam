package com.example.voicecamera

import java.io.File
import java.io.FileInputStream
import java.util.Locale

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
    shouldContinue: () -> Boolean = { true },
) {
    FileInputStream(file).use { input ->
        var toSkip = range.start
        while (toSkip > 0) {
            if (!shouldContinue()) throw java.io.IOException("transfer aborted")
            val skipped = input.skip(toSkip)
            if (skipped <= 0) break
            toSkip -= skipped
        }
        val buffer = ByteArray(8192)
        var remaining = range.length
        while (remaining > 0) {
            if (!shouldContinue()) throw java.io.IOException("transfer aborted")
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
    }
}

fun copyWithAbortCheck(
    input: java.io.InputStream,
    output: java.io.OutputStream,
    shouldContinue: () -> Boolean,
    bufferSize: Int = 8192,
) {
    val buffer = ByteArray(bufferSize)
    while (true) {
        if (!shouldContinue()) throw java.io.IOException("transfer aborted")
        val read = input.read(buffer)
        if (read <= 0) break
        output.write(buffer, 0, read)
    }
}

/** Stable entity tag for a phone file (fingerprint = name + plain length). */
fun fileTransferEtag(fingerprint: String): String =
    "\"vc-${fingerprint.hashCode().toUInt()}\""

/** RFC 7233 If-Range: true if range request may use partial content semantics. */
fun ifRangeMatchesEntity(ifRange: String?, etag: String): Boolean {
    if (ifRange.isNullOrBlank()) return true
    val tag = ifRange.trim()
    if (tag.startsWith("W/", ignoreCase = true)) {
        val weak = tag.substring(2).trim()
        return weak == etag || weak == etag.removePrefix("W/")
    }
    return tag == etag
}
