package com.example.rubycam

/**
 * Builds per-frame display durations for timelapse-with-audio slideshow export.
 *
 * Each captured still is shown for [intervalMs], except the last which fills the remainder of
 * [totalDurationMs] (e.g. 58 s session @ 5 s interval → twelve 5 s segments + none, last = 3 s).
 */
object TimelapseSlideshowComposer {

    /**
     * @return duration in ms for each frame, same order as [frameCount] captures (index 0 first).
     */
    fun buildSegmentDurationsMs(
        frameCount: Int,
        totalDurationMs: Long,
        intervalMs: Long,
    ): List<Long> {
        if (frameCount <= 0 || totalDurationMs <= 0L || intervalMs <= 0L) {
            return emptyList()
        }
        val cappedFrames =
            minOf(frameCount.toLong(), (totalDurationMs + intervalMs - 1L) / intervalMs)
                .toInt()
            .coerceAtLeast(1)
        val result = ArrayList<Long>(cappedFrames)
        for (i in 0 until cappedFrames) {
            val segStart = i.toLong() * intervalMs
            val segEnd =
                if (i == cappedFrames - 1) {
                    totalDurationMs
                } else {
                    minOf((i + 1).toLong() * intervalMs, totalDurationMs)
                }
            val dur = segEnd - segStart
            if (dur <= 0L) break
            result.add(dur)
        }
        return result
    }
}
