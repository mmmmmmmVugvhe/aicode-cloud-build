package com.aicode.feature.agent.domain.team

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class TeamRunCompatibilityTest {
    @Test fun legacyJsonUsesFinalOnlyAndSixParallelWorkers() {
        val legacy = """
            {
              "id":"legacy","rootSessionId":"root","coordinatorSessionId":"coord",
              "goal":"legacy goal","createdAt":1,"updatedAt":1
            }
        """.trimIndent()

        val decoded = Json.decodeFromString<TeamRun>(legacy)

        assertEquals(ReviewMode.FINAL_ONLY, decoded.reviewMode)
        assertEquals(6, decoded.maxParallel)
    }

    @Test fun reviewModeRoundTripsWithoutChangingTheRunContract() {
        val json = Json { encodeDefaults = false }
        ReviewMode.entries.forEach { mode ->
            val run = TeamRun(
                id = "run-$mode", rootSessionId = "root", coordinatorSessionId = "coord",
                goal = "goal", reviewMode = mode, createdAt = 1L, updatedAt = 1L
            )
            assertEquals(mode, json.decodeFromString<TeamRun>(json.encodeToString(TeamRun.serializer(), run)).reviewMode)
        }
    }
}
