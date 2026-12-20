package com.aicode.feature.agent.domain.team

import com.aicode.feature.agent.domain.team.TeamRuntimeStartTest.Companion.GOAL
import com.aicode.feature.agent.domain.team.TeamRuntimeStartTest.Companion.ROOT
import io.mockk.coVerify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TeamRuntimeCustomizationTest {
    private val helpers = TeamRuntimeStartTest()

    @Test fun selectedModelsAndConcurrencyAreAppliedToTheCreatedTeam() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val selection = TeamCustomization(
            workerParallelism = 3,
            coordinatorModel = "sn-glm-5-3-flash",
            workerModel = "sn-glm-5-3",
            reviewerModel = "sn-glm-5-3-flash"
        )
        fixture.sessionCustomizations[ROOT] = selection
        val run = fixture.runtime.start(helpers.context(), GOAL, helpers.modules())
        assertEquals(3, run.maxParallel)
        assertEquals(selection, run.customization)
        assertEquals(3, run.tasks.count { it.status == TeamTaskStatus.RUNNING })
        assertEquals("sn-glm-5-3-flash", fixture.storedSessions.getValue(run.coordinatorSessionId).model)
        run.tasks.filter { it.status == TeamTaskStatus.RUNNING }.forEach {
            assertEquals("sn-glm-5-3", fixture.storedSessions.getValue(requireNotNull(it.sessionId)).model)
        }
        fixture.sessionCustomizations[ROOT] = TeamCustomization(workerParallelism = 1)
        assertEquals(selection, fixture.records.value.single().customization)
        assertEquals(3, fixture.records.value.single().maxParallel)
    }

    @Test fun removedModelIsRejectedBeforeWritingSessionsOrReservingSlots() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        fixture.sessionCustomizations[ROOT] = TeamCustomization(workerModel = "removed-model")
        try {
            fixture.runtime.start(helpers.context(), GOAL, helpers.modules())
            fail("Expected unavailable model to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("removed-model"))
        }
        assertTrue(fixture.records.value.isEmpty())
        assertEquals(0, fixture.bus.activeCount)
        coVerify(exactly = 0) { fixture.sessions.upsertSession(any()) }
    }
}
