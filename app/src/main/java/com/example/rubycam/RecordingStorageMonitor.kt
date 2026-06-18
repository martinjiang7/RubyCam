package com.example.rubycam

import android.os.StatFs
import java.io.File
import java.util.Locale
import kotlin.math.max

/** Storage polling while video is recording. */
object RecordingStorageMonitor {
    const val LOW_STORAGE_BYTES = 5L * 1024L * 1024L * 1024L
    const val POLL_INTERVAL_MS = 30_000L

    data class Snapshot(
        val freeBytes: Long,
        val totalBytes: Long,
    )

    enum class BarLevel {
        OK,
        LOW,
    }

    fun querySnapshot(path: File): Snapshot {
        val stat = StatFs(path.absolutePath)
        val blockSize = stat.blockSizeLong
        val freeBytes = stat.availableBlocksLong * blockSize
        val totalBytes = max(stat.blockCountLong * blockSize, 1L)
        return Snapshot(freeBytes = freeBytes, totalBytes = totalBytes)
    }

    fun fillLevel(snapshot: Snapshot): Float {
        if (snapshot.totalBytes <= 0L) return 0f
        return (snapshot.freeBytes.toDouble() / snapshot.totalBytes.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
    }

    fun isLowStorage(freeBytes: Long): Boolean = freeBytes < LOW_STORAGE_BYTES

    fun barLevel(snapshot: Snapshot): BarLevel =
        if (isLowStorage(snapshot.freeBytes)) BarLevel.LOW else BarLevel.OK

    fun formatFreeStorage(freeBytes: Long): String {
        val gb = freeBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 10.0) {
            String.format(Locale.US, "%.0f GB", gb)
        } else {
            String.format(Locale.US, "%.1f GB", gb)
        }
    }
}
