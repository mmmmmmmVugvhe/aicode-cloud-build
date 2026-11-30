package com.aicode.feature.agent.domain.team

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.*
import org.junit.Test

class TeamTaskInputTest {
    private fun tasks(paths: String) = TeamTaskInput.parse(Json.parseToJsonElement(
        """[{"id":"build","title":"Implement","prompt":"Implement and verify tests","dependencies":[],"write_paths":$paths}]"""
    ).jsonArray)

    @Test fun writablePlanDerivesItsMutabilityFromTheActualWriteScope() {
        val task = tasks("[\"src\"]").single()
        assertFalse(task.readOnly)
        val state = TeamTransitions.create("run", "root", "coordinator", "goal", TeamExecutionPolicy.PROVIDER_ID)
        val planned = TeamTransitions.addTasks(state, listOf(task))
        assertEquals(TeamTaskStatus.RUNNING, TeamTransitions.start(planned, "build", "worker").tasks.single().status)
    }

    @Test fun emptyWriteScopeProducesAReadOnlyTask() {
        assertTrue(tasks("[]").single().readOnly)
    }

    @Test fun omittedStartupTasksRetainCoordinatorPlanning() {
        assertTrue(TeamTaskInput.startup(null).isEmpty())
    }

    @Test fun suppliedStartupTasksUseTheSameScopeAndAcceptanceParser() {
        val input = Json.parseToJsonElement("""[{"id":"module","title":"Module","prompt":"Acceptance: test passes","dependencies":[],"write_paths":["src"]}]""")
        val task = TeamTaskInput.startup(input).single()
        assertEquals("module", task.id)
        assertFalse(task.readOnly)
        assertEquals("Acceptance: test passes", task.prompt)
    }

    @Test fun emptyOrMalformedStartupTasksAreRejectedInsteadOfStartingAPlanningRound() {
        for (input in listOf("[]", "null", "{}", "\"tasks\"")) {
            try { TeamTaskInput.startup(Json.parseToJsonElement(input)); fail("Invalid startup tasks accepted: $input") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun nonStringScopeIsRejectedAtTheToolInputBoundary() {
        try { tasks("[123]"); fail("Numeric write path must be rejected") }
        catch (_: IllegalArgumentException) { }
    }
}
