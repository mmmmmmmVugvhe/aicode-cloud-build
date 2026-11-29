package com.aicode.feature.agent.domain.team

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamProtocolViewTest {
    private val run = TeamRun(
        id = "team", rootSessionId = "a", coordinatorSessionId = "b", goal = "goal", createdAt = 1, updatedAt = 1,
        tasks = (1..24).map { index -> TeamTask(
            id = "task-$index", title = "Task $index", prompt = "p".repeat(6000),
            output = "o".repeat(32000), executionEvidence = "e".repeat(20000),
            evidence = "x".repeat(4000), reviewOutput = "r".repeat(32000),
            feedback = "f".repeat(4000), decisionReason = "d".repeat(4000), artifactVersion = "version-$index"
        ) },
        finalReviewOutput = "v".repeat(32000)
    )

    @Test fun compactViewIsBoundedAndDoesNotMutateDurableRecords() {
        val view = TeamProtocolView.project(run)
        assertEquals(24, view.tasks.size)
        assertEquals("version-1", view.tasks.first().artifactVersion)
        assertTrue(Json.encodeToString(view).length < 140000)
        assertEquals(32000, run.tasks.first().output.length)
        assertEquals(20000, run.tasks.first().executionEvidence.length)
        assertTrue(view.tasks.first().output.contains("View shortened"))
    }

    @Test fun detailSelectsOneTaskAndPreservesFullBoundedReview() {
        val view = TeamProtocolView.project(run, "task-3")
        assertEquals(listOf("task-3"), view.tasks.map { it.id })
        assertEquals(run.tasks[2].reviewOutput, view.tasks.single().reviewOutput)
        assertTrue(view.tasks.single().executionEvidence.length > 12000)
        assertTrue(Json.encodeToString(view).length < 80000)
    }

    @Test fun finalDetailKeepsFullFinalReview() {
        val view = TeamProtocolView.project(run, "@final")
        assertTrue(view.tasks.isEmpty())
        assertEquals(run.finalReviewOutput, view.finalReviewOutput)
    }

    @Test(expected = IllegalArgumentException::class)
    fun unknownTaskCannotSilentlyReturnUnrelatedEvidence() {
        TeamProtocolView.project(run, "not-this-team")
    }
}
