package com.aicode.feature.agent.domain.team

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamExecutionPolicyTest {
    private fun parse(text: String) = TeamExecutionPolicy.parse(Json.parseToJsonElement(text).jsonObject)

    @Test fun requiresAnExplicitVersionedOptIn() {
        assertFalse(TeamExecutionPolicy.parse(null).enabled)
        listOf("{}", "{\"enabled\":true}", "{\"version\":1}",
            "{\"version\":2,\"enabled\":true}", "{\"version\":1,\"enabled\":false}",
            "{\"version\":[],\"enabled\":true}").forEach { assertFalse(it, parse(it).enabled) }
        val enabled = parse("{\"version\":1,\"enabled\":true}")
        assertTrue(enabled.enabled)
        assertEquals(ReviewMode.FINAL_ONLY, enabled.reviewMode)
        assertEquals(8, enabled.maxParallel)
        assertEquals(40, enabled.maxDispatches)
    }

    @Test fun malformedOrOutOfBudgetPoliciesFailClosed() {
        listOf("\"maxParallel\":9", "\"maxParallel\":0", "\"maxAttempts\":4", "\"maxDispatches\":61",
            "\"maxDispatches\":0", "\"maxParallel\":[]", "\"maxAttempts\":true").forEach { field ->
            assertFalse(field, parse("{\"version\":1,\"enabled\":true,$field}").enabled)
        }
    }

    @Test fun reviewModeAcceptsLooseNamesAndFallsBackToFinalOnly() {
        mapOf(
            "per-task" to ReviewMode.PER_TASK,
            "PER_TASK" to ReviewMode.PER_TASK,
            "final-only" to ReviewMode.FINAL_ONLY,
            "Final_Only" to ReviewMode.FINAL_ONLY,
            "none" to ReviewMode.NONE,
            "NONE" to ReviewMode.NONE,
            "unknown" to ReviewMode.FINAL_ONLY
        ).forEach { (value, expected) ->
            assertEquals(value, expected, parse("{\"version\":1,\"enabled\":true,\"reviewMode\":\"$value\"}").reviewMode)
        }
        assertEquals(ReviewMode.FINAL_ONLY, parse("{\"version\":1,\"enabled\":true,\"reviewMode\":[]}").reviewMode)
    }

    @Test fun acceptsEightParallelWorkers() {
        val policy = parse("{\"version\":1,\"enabled\":true,\"maxParallel\":8}")
        assertTrue(policy.enabled)
        assertEquals(8, policy.maxParallel)
    }
}
