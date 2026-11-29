package com.aicode.feature.agent.domain.team

import org.junit.Assert.assertEquals
import org.junit.Test

class TeamModelSelectionTest {
    @Test fun strongAndUnavailableCandidatesInheritTheActualRootModel() {
        assertEquals("root", TeamModelSelection.worker(listOf("glm-5-3"), "root", "strong"))
        assertEquals("root", TeamModelSelection.worker(listOf("another-provider-model"), "root", "light"))
    }

    @Test fun selectsOnlyAnAdvertisedModelAndKeepsItsExactId() {
        assertEquals("GLM-5-3-Flash", TeamModelSelection.worker(listOf("GLM-5-3-Flash", "glm-5-3"), "root", "light"))
        assertEquals("glm-5-3", TeamModelSelection.worker(listOf("GLM-5-3-Flash", "glm-5-3"), "root", "standard"))
    }
}
