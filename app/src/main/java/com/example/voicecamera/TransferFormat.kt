package com.example.voicecamera

import java.util.Locale

/** SI base-1000 human sizes, aligned with Ubuntu Files (GLib g_format_size). */
object TransferFormat {
    fun formatBytesSi(bytes: Long): String =
        when {
            bytes < 1000L -> if (bytes == 1L) "1 byte" else "$bytes bytes"
            bytes < 1_000_000L -> String.format(Locale.US, "%.1f kB", bytes / 1000.0)
            bytes < 1_000_000_000L -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
            else -> String.format(Locale.US, "%.1f GB", bytes / 1_000_000_000.0)
        }

    /**
     * Zip entries cannot share paths; append _2, _3, … before the extension until unique.
     */
    fun uniqueZipEntryName(original: String, used: MutableSet<String>): String {
        if (used.add(original)) return original
        val dot = original.lastIndexOf('.')
        val base = if (dot > 0) original.substring(0, dot) else original
        val ext = if (dot > 0) original.substring(dot) else ""
        var counter = 1
        while (true) {
            val candidate = "${base}_${counter}$ext"
            if (used.add(candidate)) return candidate
            counter++
        }
    }
}
