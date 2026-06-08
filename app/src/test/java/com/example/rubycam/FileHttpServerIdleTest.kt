package com.example.rubycam

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileHttpServerIdleTest {

    private val idleTimeoutMs = RemoteTransferManager.DEFAULT_IDLE_TIMEOUT_MS

    @Test
    fun shouldIdleTimeout_trueAfterIdlePeriodWithNoClients() {
        val t0 = 1_000_000L
        assertTrue(
            shouldIdleTimeout(
                lastActivityMs = t0,
                nowMs = t0 + 6 * 60 * 1000L,
                activeClientCount = 0,
                idleTimeoutMs = idleTimeoutMs,
            ),
        )
    }

    @Test
    fun shouldIdleTimeout_falseWhileTransferInProgress() {
        val t0 = 1_000_000L
        assertFalse(
            shouldIdleTimeout(
                lastActivityMs = t0,
                nowMs = t0 + 6 * 60 * 1000L,
                activeClientCount = 1,
                idleTimeoutMs = idleTimeoutMs,
            ),
        )
    }

    @Test
    fun shouldIdleTimeout_falseShortlyAfterTransferEnded() {
        val t0 = 1_000_000L
        val transferEnd = t0 + 7 * 60 * 1000L
        assertFalse(
            shouldIdleTimeout(
                lastActivityMs = transferEnd,
                nowMs = transferEnd + 4 * 60 * 1000L,
                activeClientCount = 0,
                idleTimeoutMs = idleTimeoutMs,
            ),
        )
    }

    @Test
    fun shouldIdleTimeout_trueAfterTransferEndedAndIdlePeriod() {
        val t0 = 1_000_000L
        val transferEnd = t0 + 7 * 60 * 1000L
        assertTrue(
            shouldIdleTimeout(
                lastActivityMs = transferEnd,
                nowMs = transferEnd + 6 * 60 * 1000L,
                activeClientCount = 0,
                idleTimeoutMs = idleTimeoutMs,
            ),
        )
    }
}
