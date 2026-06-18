package com.example.rubycam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingStorageMonitorTest {

    @Test
    fun fillLevel_usesFreeOverTotal() {
        val snapshot =
            RecordingStorageMonitor.Snapshot(
                freeBytes = 25L * 1024L * 1024L * 1024L,
                totalBytes = 100L * 1024L * 1024L * 1024L,
            )
        assertEquals(0.25f, RecordingStorageMonitor.fillLevel(snapshot), 0.001f)
    }

    @Test
    fun fillLevel_clampsToOne() {
        val snapshot =
            RecordingStorageMonitor.Snapshot(
                freeBytes = 120L * 1024L * 1024L * 1024L,
                totalBytes = 100L * 1024L * 1024L * 1024L,
            )
        assertEquals(1f, RecordingStorageMonitor.fillLevel(snapshot), 0.001f)
    }

    @Test
    fun isLowStorage_trueBelowFiveGb() {
        assertTrue(
            RecordingStorageMonitor.isLowStorage(RecordingStorageMonitor.LOW_STORAGE_BYTES - 1L),
        )
    }

    @Test
    fun isLowStorage_falseAtFiveGb() {
        assertFalse(RecordingStorageMonitor.isLowStorage(RecordingStorageMonitor.LOW_STORAGE_BYTES))
    }

    @Test
    fun barLevel_lowWhenBelowFiveGb() {
        val snapshot =
            RecordingStorageMonitor.Snapshot(
                freeBytes = 4L * 1024L * 1024L * 1024L,
                totalBytes = 128L * 1024L * 1024L * 1024L,
            )
        assertEquals(RecordingStorageMonitor.BarLevel.LOW, RecordingStorageMonitor.barLevel(snapshot))
    }

    @Test
    fun barLevel_okWhenAboveFiveGbEvenIfFillLow() {
        val snapshot =
            RecordingStorageMonitor.Snapshot(
                freeBytes = 10L * 1024L * 1024L * 1024L,
                totalBytes = 100L * 1024L * 1024L * 1024L,
            )
        assertEquals(RecordingStorageMonitor.BarLevel.OK, RecordingStorageMonitor.barLevel(snapshot))
    }

    @Test
    fun barLevel_okWhenPlentyRemaining() {
        val snapshot =
            RecordingStorageMonitor.Snapshot(
                freeBytes = 40L * 1024L * 1024L * 1024L,
                totalBytes = 128L * 1024L * 1024L * 1024L,
            )
        assertEquals(RecordingStorageMonitor.BarLevel.OK, RecordingStorageMonitor.barLevel(snapshot))
    }

    @Test
    fun formatFreeStorage_showsOneDecimalUnderTenGb() {
        val bytes = (4.25 * 1024.0 * 1024.0 * 1024.0).toLong()
        assertEquals("4.3 GB", RecordingStorageMonitor.formatFreeStorage(bytes))
    }

    @Test
    fun formatFreeStorage_roundsWholeGbAtTenOrMore() {
        val bytes = 12L * 1024L * 1024L * 1024L
        assertEquals("12 GB", RecordingStorageMonitor.formatFreeStorage(bytes))
    }
}
