package com.aicode.feature.agent.domain.team

import org.junit.Assert.*
import org.junit.Test

class TeamSchedulingStateTest {
    private fun run(id: String, path: String, active: Boolean = false) = TeamRun(
        id = id, rootSessionId = "$id-root", coordinatorSessionId = "$id-b", goal = id,
        workspacePath = "/workspace", backendInstanceId = "backend", createdAt = 1, updatedAt = 1,
        tasks = listOf(TeamTask(id = "task", title = "task", prompt = "work", writePaths = listOf(path), fileToolsOnly = true,
            status = if (active) TeamTaskStatus.RUNNING else TeamTaskStatus.PENDING,
            activeSessionId = if (active) "$id-c" else null))
    )

    @Test fun independentProjectHasNoFalseWaitingReason() {
        val a = run("a", "31_RevSearch", true)
        val b = run("b", "超能战队_work")
        assertTrue(TeamSchedulingState.waitingTasks(b, listOf(a, b)).isEmpty())
    }

    @Test fun overlapNamesTheTeamConversationAndTask() {
        val a = run("a", "project", true)
        val b = run("b", "project/child")
        val reason = TeamSchedulingState.waitingTasks(b, listOf(a, b)).single()
        assertEquals("other_team_scope", reason.reason)
        assertEquals("a", reason.blockingTeamId)
        assertEquals("a-root", reason.blockingRootSessionId)
        assertEquals("task", reason.blockingTaskId)
    }

    @Test fun stoppedTeamDoesNotLeaveAStaleBlocker() {
        val a = run("a", "project").copy(status = TeamStatus.STOPPED,
            tasks = run("a", "project").tasks.map { it.copy(status = TeamTaskStatus.AWAITING_REVIEW) })
        val b = run("b", "project")
        assertTrue(TeamSchedulingState.waitingTasks(b, listOf(a, b)).isEmpty())
    }

    @Test fun cleanupStillOwnsItsActiveScopeAfterStop() {
        val a = run("a", "project", true).copy(status = TeamStatus.STOPPED)
        val b = run("b", "project")
        assertEquals("a", TeamSchedulingState.waitingTasks(b, listOf(a, b)).single().blockingTeamId)
    }

    @Test fun unrestrictedCommandsExplainWhyDifferentProjectsStillWait() {
        val a = run("a", "project-a", true).let { it.copy(tasks = it.tasks.map { task -> task.copy(fileToolsOnly = false) }) }
        val b = run("b", "project-b")
        assertEquals("other_team_unrestricted", TeamSchedulingState.waitingTasks(b, listOf(a, b)).single().reason)
    }

    @Test fun capacityWaitDoesNotInventABlockingTeam() {
        val b = run("b", "project")
        val reason = TeamSchedulingState.waitingTasks(b, listOf(b), capacityFull = true).single()
        assertEquals("capacity", reason.reason)
        assertNull(reason.blockingTeamId)
    }

    @Test fun wholeArtifactReviewRemainsABarrier() {
        val a = run("a", "project-a").copy(tasks = emptyList(), finalReviewActive = true)
        val b = run("b", "project-b")
        assertEquals("other_team_final_review", TeamSchedulingState.waitingTasks(b, listOf(a, b)).single().reason)
    }
}
