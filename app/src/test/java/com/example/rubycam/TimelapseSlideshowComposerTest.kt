package com.example.rubycam

import org.junit.Assert.assertEquals
import org.junit.Test

class TimelapseSlideshowComposerTest {

    @Test
    fun oneMinuteAtFiveSeconds_yieldsTwelveFiveSecondSegments() {
        val segments =
            TimelapseSlideshowComposer.buildSegmentDurationsMs(
                frameCount = 12,
                totalDurationMs = 60_000L,
                intervalMs = 5_000L,
            )
        assertEquals(12, segments.size)
        assertEquals(List(12) { 5_000L }, segments)
    }

    @Test
    fun partialLastSegment_whenStopBeforeFullInterval() {
        val segments =
            TimelapseSlideshowComposer.buildSegmentDurationsMs(
                frameCount = 12,
                totalDurationMs = 58_000L,
                intervalMs = 5_000L,
            )
        assertEquals(12, segments.size)
        assertEquals(5_000L, segments[10])
        assertEquals(3_000L, segments[11])
    }

    @Test
    fun shortRecording_singleFrameFillsDuration() {
        val segments =
            TimelapseSlideshowComposer.buildSegmentDurationsMs(
                frameCount = 1,
                totalDurationMs = 3_500L,
                intervalMs = 5_000L,
            )
        assertEquals(listOf(3_500L), segments)
    }

    @Test
    fun empty_whenNoFrames() {
        assertEquals(
            emptyList<Long>(),
            TimelapseSlideshowComposer.buildSegmentDurationsMs(0, 60_000L, 5_000L),
        )
    }
}
