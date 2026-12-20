package com.aicode.feature.agent.domain.team

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class TeamCustomizationTest {
    @Test fun defaultsKeepPresetAndInheritedModels() {
        val value = TeamCustomization().validate(listOf("configured"))
        assertEquals(4, value.parallelism(TeamDispatchMode.DIRECT_FOUR, 6))
        assertEquals(2, value.parallelism(TeamDispatchMode.PAIRED_TWO, 6))
        assertNull(value.workerModel)
    }

    @Test fun explicitConcurrencyStillRespectsProviderLimit() {
        assertEquals(3, TeamCustomization(workerParallelism = 3).parallelism(TeamDispatchMode.DIRECT_FOUR, 6))
        assertEquals(4, TeamCustomization(workerParallelism = 6).parallelism(TeamDispatchMode.DIRECT_FOUR, 4))
    }

    @Test fun rolesMayUseDifferentConfiguredModels() {
        val value = TeamCustomization(2, "coordinator", "worker", "reviewer")
        assertEquals(value, value.validate(listOf("coordinator", "worker", "reviewer")))
        assertEquals(value, Json.decodeFromString<TeamCustomization>(Json.encodeToString(value)))
    }

    @Test fun unconfiguredModelIsRejectedInsteadOfSilentlyFallingBack() {
        try {
            TeamCustomization(workerModel = "removed").validate(listOf("configured"))
            fail("Missing model must be explicit")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun invalidConcurrencyAndBlankModelAreRejected() {
        for (count in listOf(1, 7, 8)) {
            assertEquals(count, TeamCustomization(workerParallelism = count).validate().parallelism(TeamDispatchMode.DIRECT_FOUR, 8))
        }
        for (count in listOf(0, 9)) {
            try { TeamCustomization(workerParallelism = count).validate(); fail("Invalid worker count") }
            catch (_: IllegalArgumentException) { }
        }
        try { TeamCustomization(reviewerModel = " ").validate(); fail("Blank model") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun oldRunWithoutCustomizationKeepsDefaults() {
        val old = """{"id":"run","rootSessionId":"a","coordinatorSessionId":"b","goal":"goal","providerId":"p","createdAt":1,"updatedAt":1}"""
        assertEquals(TeamCustomization(), Json.decodeFromString<TeamRun>(old).customization)
    }
}
