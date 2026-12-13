package com.aicode.feature.settings.presentation.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenOutputRateTest {

    @Test
    fun calculates_output_tokens_per_second_from_total_duration() {
        assertEquals(200.0, calculateOutputTokensPerSecond(500, 2_500, "success")!!, 0.001)
    }

    @Test
    fun does_not_calculate_rate_for_unsuccessful_or_empty_calls() {
        assertNull(calculateOutputTokensPerSecond(500, 2_500, "error"))
        assertNull(calculateOutputTokensPerSecond(500, 2_500, "cancelled"))
        assertNull(calculateOutputTokensPerSecond(500, 2_500, ""))
        assertNull(calculateOutputTokensPerSecond(500, 2_500, "unknown"))
        assertNull(calculateOutputTokensPerSecond(0, 2_500, "success"))
        assertNull(calculateOutputTokensPerSecond(-1, 2_500, "success"))
    }

    @Test
    fun does_not_calculate_rate_for_missing_or_non_positive_duration() {
        assertNull(calculateOutputTokensPerSecond(500, null, "success"))
        assertNull(calculateOutputTokensPerSecond(500, 0, "success"))
        assertNull(calculateOutputTokensPerSecond(500, -1, "success"))
    }
}
