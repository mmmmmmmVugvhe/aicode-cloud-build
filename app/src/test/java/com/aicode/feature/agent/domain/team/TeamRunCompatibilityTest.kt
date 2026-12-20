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
        assertEquals(null, decoded.dispatchMode)
    }

    @Test fun dispatchModeSnapshotsRoundTripIndependently() {
        val json = Json { encodeDefaults = false }
        TeamDispatchMode.entries.forEach { mode ->
            val run = TeamRun(
                id = "run-$mode", rootSessionId = "root-$mode", coordinatorSessionId = "coord",
                goal = "goal", dispatchMode = mode, maxParallel = mode.maxWorkers,
                createdAt = 1L, updatedAt = 1L
            )
            val restored = json.decodeFromString<TeamRun>(
                json.encodeToString(TeamRun.serializer(), run)
            )
            assertEquals(mode, restored.dispatchMode)
            assertEquals(mode.maxWorkers, restored.maxParallel)
            assertEquals("root-$mode", restored.rootSessionId)
        }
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
