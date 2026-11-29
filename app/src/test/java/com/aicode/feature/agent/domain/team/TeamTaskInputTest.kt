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

    @Test fun nonStringScopeIsRejectedAtTheToolInputBoundary() {
        try { tasks("[123]"); fail("Numeric write path must be rejected") }
        catch (_: IllegalArgumentException) { }
    }
}
