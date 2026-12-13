package com.aicode.feature.agent.domain.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamWorkspaceConcurrencyTest {
    @Test fun boundedWritersInDifferentProjectsCanRunTogether() {
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("project-b", true), run(task("project-a", true))))
    }

    @Test fun unrestrictedShellKeepsTheWorkspaceBarrier() {
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("project-b", true).copy(fileToolsOnly = false), run(task("project-a", true))))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("project-b", true), run(task("project-a", true).copy(fileToolsOnly = false))))
    }

    @Test fun directoryBoundariesDoNotMatchSimilarProjectNames() {
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("b", true).copy(writePaths = listOf("project-work")),
            run(task("a", true).copy(writePaths = listOf("project")))))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("b", true).copy(writePaths = listOf("project/sub")),
            run(task("a", true).copy(writePaths = listOf("project")))))
    }

    @Test fun activeReviewStillBlocksAnIndependentProjectWriter() {
        val reviewer = task("a", true).copy(reviewSessionId = "a-session")
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("b", true), run(reviewer)))
    }

    @Test
    fun perTaskReviewerWaitsForOtherTeamWritersRegardlessOfWhichStartsFirst() {
        val reviewer = task("review", true, status = TeamTaskStatus.AWAITING_REVIEW)
            .copy(reviewSessionId = "review-session")
        val writer = task("writer", true)

        assertTrue(TeamWorkspaceConcurrency.conflicts(reviewer, run(writer), reviewing = true))
        assertTrue(TeamWorkspaceConcurrency.conflicts(writer, run(reviewer)))
    }

    @Test
    fun perTaskReviewerCanReadAlongsideFinalReview() {
        val reviewer = task("review", true, status = TeamTaskStatus.AWAITING_REVIEW)
        assertFalse(TeamWorkspaceConcurrency.conflicts(reviewer, run(finalReview = true), reviewing = true))
    }

    @Test
    fun waitingStateReportsReviewerBlockedByAnotherTeamsWriter() {
        val workspace = "/workspace/project"
        val candidate = run(
            task("review", true, active = false, status = TeamTaskStatus.AWAITING_REVIEW)
        ).copy(id = "review-team", workspacePath = workspace, backendInstanceId = "backend")
        val writer = run(task("writer", true)).copy(
            id = "writer-team", workspacePath = workspace, backendInstanceId = "backend"
        )

        val wait = TeamSchedulingState.waitingTasks(candidate, listOf(candidate, writer)).single()
        assertEquals("review", wait.taskId)
        assertEquals("writer-team", wait.blockingTeamId)
        assertEquals("writer", wait.blockingTaskId)
    }

    private fun task(
        id: String,
        write: Boolean,
        active: Boolean = true,
        status: TeamTaskStatus = TeamTaskStatus.RUNNING
    ) = TeamTask(
        id = id,
        title = id,
        prompt = id,
        writePaths = if (write) listOf(if (id == "write-next") "src/write/next" else "src/$id") else emptyList(),
        readOnly = !write,
        fileToolsOnly = true,
        status = status,
        activeSessionId = if (active) "$id-session" else null
    )

    private fun run(
        vararg tasks: TeamTask,
        finalReview: Boolean = false,
        finalReviewNeedsConfirmation: Boolean = false,
        reviewMode: ReviewMode = ReviewMode.PER_TASK
    ) = TeamRun(
        id = "other",
        rootSessionId = "root",
        coordinatorSessionId = "coordinator",
        goal = "goal",
        workspacePath = "/workspace/project",
        backendInstanceId = "backend",
        reviewMode = reviewMode,
        createdAt = 1L,
        updatedAt = 1L,
        tasks = tasks.toList(),
        finalReviewActive = finalReview,
        finalReviewNeedsConfirmation = finalReviewNeedsConfirmation
    )

    @Test
    fun differentProjectWritersShareTheWorkspaceWithoutBlocking() {
        val first = task("a", true).copy(writePaths = listOf("31_RevSearch/core"))
        val second = task("b", true).copy(writePaths = listOf("超能战队_work/battle"))
        assertFalse(TeamWorkspaceConcurrency.conflicts(second, run(first)))
        assertFalse(TeamWorkspaceConcurrency.conflicts(first, run(second)))
    }

    @Test
    fun overlappingDirectoriesStillBlockInBothDirections() {
        val parent = task("a", true).copy(writePaths = listOf("project/src"))
        val child = task("b", true).copy(writePaths = listOf("project/src/main.kt"))
        assertTrue(TeamWorkspaceConcurrency.conflicts(child, run(parent)))
        assertTrue(TeamWorkspaceConcurrency.conflicts(parent, run(child)))
        assertFalse(TeamWorkspaceConcurrency.conflicts(child.copy(writePaths = listOf("project/src-other")), run(parent)))
    }

    @Test
    fun unrelatedWriterCanProceedWhileAnotherProjectAwaitsAcceptance() {
        val awaiting = task("a", true, false, TeamTaskStatus.AWAITING_REVIEW).copy(writePaths = listOf("project-a"))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("b", true).copy(writePaths = listOf("project-b")), run(awaiting)))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("b", true).copy(writePaths = listOf("project-a/nested")), run(awaiting)))
    }

    @Test
    fun activeIndependentReviewerStillBlocksUnrelatedWrites() {
        val review = task("a", true, status = TeamTaskStatus.AWAITING_REVIEW).copy(reviewSessionId = "a-session")
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("b", true), run(review)))
    }

    @Test
    fun readOnlyTeamsMayInspectTogether() {
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("read", write = false), run(task("other", write = false))))
    }

    @Test
    fun writableTaskWaitsForAnyActiveTaskOrFinalReview() {
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write", write = true), run(task("read", write = false))))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write", write = true), run(finalReview = true)))
    }

    @Test
    fun finalReviewCannotInspectWhileAnotherTeamHasWorkspaceLease() {
        assertTrue(TeamWorkspaceConcurrency.conflictsReadOnly(run(task("write", write = true))))
        assertTrue(TeamWorkspaceConcurrency.conflictsReadOnly(run(task(
            "write-awaiting", write = true, active = false, status = TeamTaskStatus.AWAITING_REVIEW
        ))))
        assertFalse(TeamWorkspaceConcurrency.conflictsReadOnly(run(task("read", write = false))))
        assertFalse(TeamWorkspaceConcurrency.conflictsReadOnly(run(finalReview = true)))
    }

    @Test
    fun readOnlyTaskWaitsOnlyForWritableWork() {
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), run(task("write", write = true))))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("read", write = false), run(finalReview = true)))
    }

    @Test
    fun writableTaskAwaitingDecisionContinuesToHoldWorkspace() {
        val awaitingDecision = task(
            "write",
            write = true,
            active = false,
            status = TeamTaskStatus.AWAITING_REVIEW
        )

        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), run(awaitingDecision)))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), run(awaitingDecision)))
    }

    @Test
    fun cancelledFinalReviewBlocksWritesUntilCancellationIsConfirmed() {
        val awaitingConfirmation = run(finalReviewNeedsConfirmation = true)

        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write", write = true), awaitingConfirmation))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("read", write = false), awaitingConfirmation))
        assertFalse(TeamWorkspaceConcurrency.conflicts(
            task("write", write = true),
            awaitingConfirmation.copy(finalReviewNeedsConfirmation = false)
        ))
    }

    @Test
    fun readOnlyTaskAwaitingDecisionDoesNotHoldWorkspace() {
        val awaitingDecision = task(
            "read",
            write = false,
            active = false,
            status = TeamTaskStatus.AWAITING_REVIEW
        )

        assertFalse(TeamWorkspaceConcurrency.conflicts(task("read-next", write = false), run(awaitingDecision)))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("write", write = true), run(awaitingDecision)))
    }

    @Test
    fun activeWritableReviewerKeepsWorkspaceExclusive() {
        val reviewer = task("write", write = true, status = TeamTaskStatus.AWAITING_REVIEW)

        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), run(reviewer)))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), run(reviewer)))
    }

    @Test
    fun acceptedWritableTaskReleasesWorkspace() {
        val accepted = task("write", write = true, active = false, status = TeamTaskStatus.ACCEPTED)

        assertFalse(TeamWorkspaceConcurrency.conflicts(task("read", write = false), run(accepted)))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), run(accepted)))
    }

    @Test
    fun writableTaskHoldsWorkspaceThroughoutIndependentReview() {
        var other = TeamTransitions.addTasks(
            run().copy(providerId = TeamExecutionPolicy.PROVIDER_ID),
            listOf(task("write", write = true, active = false, status = TeamTaskStatus.PENDING))
        )
        other = TeamTransitions.start(other, "write", "worker")
        other = TeamTransitions.finish(other, "worker", "Implemented change", true, "v1")
        assertEquals(TeamTaskStatus.AWAITING_REVIEW, other.tasks.single().status)
        assertNull(other.tasks.single().activeSessionId)
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), other))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), other))

        other = TeamTransitions.start(other, "write", "reviewer", review = true)
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), other))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), other))

        other = TeamTransitions.finish(other, "reviewer", "Review passed", true, "v1")
        assertTrue(other.tasks.single().reviewSucceeded)
        assertNull(other.tasks.single().activeSessionId)
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), other))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), other))

        val accepted = TeamTransitions.decide(other, "write", true, "Checks passed", "Test evidence", "v1")
        assertEquals(TeamTaskStatus.ACCEPTED, accepted.tasks.single().status)
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("read", write = false), accepted))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), accepted))

        val rework = TeamTransitions.rework(other, "write", "Revise implementation")
        assertEquals(TeamTaskStatus.PENDING, rework.tasks.single().status)
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("read", write = false), rework))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), rework))

        val restarted = TeamTransitions.start(rework, "write", "worker-retry")
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), restarted))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), restarted))
    }

    @Test
    fun failedIndependentReviewHoldsWorkspaceUntilBRejects() {
        var other = TeamTransitions.addTasks(
            run().copy(providerId = TeamExecutionPolicy.PROVIDER_ID),
            listOf(task("write", write = true, active = false, status = TeamTaskStatus.PENDING))
        )
        other = TeamTransitions.start(other, "write", "worker")
        other = TeamTransitions.finish(other, "worker", "Implemented change", true, "v1")
        other = TeamTransitions.start(other, "write", "reviewer", review = true)
        other = TeamTransitions.finish(other, "reviewer", "Tests failed", false, "v1")
        assertTrue(other.tasks.single().reviewCompleted)
        assertFalse(other.tasks.single().reviewSucceeded)
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), other))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), other))

        val rejected = TeamTransitions.decide(other, "write", false, "Fix failing tests", "", "v1")
        assertEquals(TeamTaskStatus.FAILED, rejected.tasks.single().status)
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("read", write = false), rejected))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), rejected))
    }

    @Test
    fun pausedTeamRetainsWritableTaskAwaitingDecision() {
        val other = run(task("write", write = true, active = false, status = TeamTaskStatus.AWAITING_REVIEW))
            .copy(status = TeamStatus.PAUSED)

        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), other))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), other))
    }

    @Test
    fun awaitingWritableTaskIsFoundAmongOtherInactiveTasks() {
        val other = run(
            task("done", write = true, active = false, status = TeamTaskStatus.ACCEPTED),
            task("write", write = true, active = false, status = TeamTaskStatus.AWAITING_REVIEW)
        )

        assertTrue(TeamWorkspaceConcurrency.conflicts(task("read", write = false), other))
        assertTrue(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), other))
    }

    @Test
    fun inactiveTasksDoNotBlockAnotherTeam() {
        val inactive = run(task("write", write = true, active = false))

        assertFalse(TeamWorkspaceConcurrency.conflicts(task("read", write = false), inactive))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), inactive))
        assertFalse(TeamWorkspaceConcurrency.conflicts(task("write-next", write = true), run()))
    }
}
