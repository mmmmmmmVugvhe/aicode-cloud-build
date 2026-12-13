package com.aicode.feature.settings.presentation.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenStatsRateTest {

    @Test
    fun `calculates output tokens per second from request duration`() {
        assertEquals(40.0, calculateOutputTokensPerSecond(outputTokens = 1200, durationMillis = 30_000, status = "success")!!, 0.0001)
    }

    @Test
    fun `returns null when request has no output tokens`() {
        assertNull(calculateOutputTokensPerSecond(outputTokens = 0, durationMillis = 1000, status = "success"))
        assertNull(calculateOutputTokensPerSecond(outputTokens = -1, durationMillis = 1000, status = "success"))
    }

    @Test
    fun `returns null when duration is missing or not positive`() {
        assertNull(calculateOutputTokensPerSecond(outputTokens = 100, durationMillis = null, status = "success"))
        assertNull(calculateOutputTokensPerSecond(outputTokens = 100, durationMillis = 0, status = "success"))
        assertNull(calculateOutputTokensPerSecond(outputTokens = 100, durationMillis = -1, status = "success"))
    }

    @Test
    fun `preserves millisecond precision for subsecond calls`() {
        assertEquals(40.0, calculateOutputTokensPerSecond(10, 250, "success")!!, 0.0001)
    }

    @Test
    fun `does not overflow when converting a large token count to a per second rate`() {
        assertEquals(2_147_483_647_000.0, calculateOutputTokensPerSecond(Int.MAX_VALUE, 1, "success")!!, 0.0001)
        assertEquals(1000.0, calculateOutputTokensPerSecond(Int.MAX_VALUE, Int.MAX_VALUE, "success")!!, 0.0001)
    }
}
