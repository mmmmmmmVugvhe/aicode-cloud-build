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
        assertEquals(3, enabled.maxParallel)
        assertEquals(40, enabled.maxDispatches)
    }

    @Test fun malformedOrOutOfBudgetPoliciesFailClosed() {
        listOf("\"maxParallel\":4", "\"maxParallel\":0", "\"maxAttempts\":4", "\"maxDispatches\":61",
            "\"maxDispatches\":0", "\"maxParallel\":[]", "\"maxAttempts\":true").forEach { field ->
            assertFalse(field, parse("{\"version\":1,\"enabled\":true,$field}").enabled)
        }
    }
}
