package com.example.voicecamera

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferFormatTest {

    @Test
    fun formatBytesSi_bytes() {
        assertEquals("0 bytes", TransferFormat.formatBytesSi(0))
        assertEquals("1 byte", TransferFormat.formatBytesSi(1))
        assertEquals("999 bytes", TransferFormat.formatBytesSi(999))
    }

    @Test
    fun formatBytesSi_kilobytes() {
        assertEquals("1.0 kB", TransferFormat.formatBytesSi(1000))
        assertEquals("1.5 kB", TransferFormat.formatBytesSi(1500))
        assertEquals("999.9 kB", TransferFormat.formatBytesSi(999_900))
    }

    @Test
    fun formatBytesSi_megabytes() {
        assertEquals("1.0 MB", TransferFormat.formatBytesSi(1_000_000))
        assertEquals("1.5 MB", TransferFormat.formatBytesSi(1_500_000))
    }

    @Test
    fun formatBytesSi_gigabytes() {
        assertEquals("1.0 GB", TransferFormat.formatBytesSi(1_000_000_000))
        assertEquals("2.5 GB", TransferFormat.formatBytesSi(2_500_000_000))
    }

    @Test
    fun uniqueZipEntryName_deduplicates() {
        val used = linkedSetOf<String>()
        assertEquals("clip.mp4", TransferFormat.uniqueZipEntryName("clip.mp4", used))
        assertEquals("clip_1.mp4", TransferFormat.uniqueZipEntryName("clip.mp4", used))
        assertEquals("clip_2.mp4", TransferFormat.uniqueZipEntryName("clip.mp4", used))
        assertEquals("readme", TransferFormat.uniqueZipEntryName("readme", used))
        assertEquals("readme_1", TransferFormat.uniqueZipEntryName("readme", used))
    }
}
