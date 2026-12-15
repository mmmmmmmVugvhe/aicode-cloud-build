package com.aicode.feature.agent.domain.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamTransitionsTest {
    private fun run(
        maxParallel: Int = 3,
        maxAttempts: Int = 3,
        maxDispatches: Int = 40,
        reviewMode: ReviewMode = ReviewMode.PER_TASK
    ) = TeamTransitions.create(
        id = "team-1", rootSessionId = "root", coordinatorSessionId = "coord",
        goal = "ship a bounded change", providerId = TeamExecutionPolicy.PROVIDER_ID,
        reviewMode = reviewMode, maxParallel = maxParallel, maxAttempts = maxAttempts, maxDispatches = maxDispatches, now = 1L
    )

    private fun task(
        id: String,
        dependencies: List<String> = emptyList(),
        writePaths: List<String> = emptyList(),
        readOnly: Boolean = writePaths.isEmpty()
    ) = TeamTask(
        id = id, title = "Task $id", prompt = "Implement and report testable evidence",
        dependencies = dependencies, writePaths = writePaths, readOnly = readOnly
    )

    private fun accept(run: TeamRun, taskId: String, prefix: String): TeamRun {
        val worker = TeamTransitions.start(run, taskId, "${prefix}-worker")
        val workerDone = TeamTransitions.finish(worker, "${prefix}-worker", "Implemented $taskId", true, "tree-$taskId")
        val artifactVersion = workerDone.tasks.first { it.id == taskId }.artifactVersion
        val reviewer = TeamTransitions.start(workerDone, taskId, "${prefix}-review", review = true)
        val reviewDone = TeamTransitions.finish(reviewer, "${prefix}-review", "{\"pass\":true,\"version\":\"$artifactVersion\"}", true, artifactVersion)
        return TeamTransitions.decide(reviewDone, taskId, true, "Checks passed", "Independent review and test evidence", artifactVersion)
    }

    @Test fun enforcesProviderDAGPathNormalizationAndReadOnlyScope() {
        val selectedProvider = TeamTransitions.create("x", "root", "coord", "goal", "other")
        assertEquals("other", selectedProvider.providerId)
        TeamTransitions.validate(selectedProvider)
        assertThrows<IllegalArgumentException> {
            TeamTransitions.create("x", "root", "coord", "goal", " ")
        }
        assertThrows<IllegalArgumentException> {
            TeamTransitions.addTasks(run(), listOf(task("bad", writePaths = listOf("../escape"), readOnly = false)))
        }
        assertThrows<IllegalArgumentException> {
            TeamTransitions.addTasks(run(), listOf(task("bad", writePaths = listOf("src/a", "src/a"), readOnly = false)))
        }
        assertThrows<IllegalArgumentException> {
            TeamTransitions.addTasks(run(), listOf(task("bad", dependencies = listOf("missing"))))
        }
        assertThrows<IllegalArgumentException> {
            TeamTransitions.addTasks(run(), listOf(task("bad", writePaths = listOf("src/a"), readOnly = true)))
        }

        val normalized = TeamTransitions.addTasks(run(), listOf(task("ok", writePaths = listOf("src//./main"), readOnly = false)))
        assertEquals(listOf("src/main"), normalized.tasks.single().writePaths)
        TeamTransitions.validate(normalized)
    }

    @Test fun retryBudgetAndVersionSpecificIndependentReviewAreRequiredForAcceptance() {
        var state = TeamTransitions.addTasks(run(maxAttempts = 2), listOf(task("a", writePaths = listOf("src"), readOnly = false)))
        state = TeamTransitions.start(state, "a", "a-worker-1")
        state = TeamTransitions.finish(state, "a-worker-1", "first attempt", true, "v1")
        state = TeamTransitions.start(state, "a", "a-review-1", review = true)
        state = TeamTransitions.finish(state, "a-review-1", "review failed", false, "v1")
        state = TeamTransitions.decide(state, "a", false, "Review rejected", "", "v1")
        assertTrue(state.tasks.single().feedback.contains("Review rejected"))
        assertTrue(state.tasks.single().feedback.contains("review failed"))
        assertEquals(TeamTaskStatus.FAILED, state.tasks.single().status)
        assertEquals(1, state.tasks.single().attempt)

        state = TeamTransitions.start(state, "a", "a-worker-2")
        state = TeamTransitions.finish(state, "a-worker-2", "second attempt", true, "v2")
        state = TeamTransitions.start(state, "a", "a-review-2", review = true)
        state = TeamTransitions.finish(state, "a-review-2", "review passed but stale", true, "v1")
        assertThrows<IllegalArgumentException> {
            TeamTransitions.decide(state, "a", true, "accept", "evidence", "v1")
        }
        state = TeamTransitions.decide(state, "a", false, "Reject stale review", "", "v1")
        assertEquals(2, state.tasks.single().attempt)
        assertThrows<IllegalArgumentException> { TeamTransitions.start(state, "a", "a-worker-3") }
    }

    @Test fun reworkPreservesThePreviousReportForTheNextWorkerAttempt() {
        var state = TeamTransitions.addTasks(run(), listOf(task("a", writePaths = listOf("src"), readOnly = false)))
        state = TeamTransitions.start(state, "a", "a-worker-1")
        state = TeamTransitions.finish(state, "a-worker-1", "previous report", true, "v1")
        state = TeamTransitions.rework(state, "a", "Add the missing section")
        val reworked = state.tasks.single()
        assertEquals("previous report", reworked.output)
        assertEquals(TeamTaskStatus.PENDING, reworked.status)
        val next = TeamTransitions.start(state, "a", "a-worker-2")
        assertEquals("", next.tasks.single().output)
    }

    @Test fun reworkBlocksInFlightDescendantsAndRecoveryNeverSilentlyReschedulesThem() {
        var state = TeamTransitions.addTasks(run(), listOf(
            task("a", writePaths = listOf("src/core"), readOnly = false),
            task("b", dependencies = listOf("a"), writePaths = listOf("src/ui"), readOnly = false)
        ))
        state = accept(state, "a", "first")
        state = TeamTransitions.start(state, "b", "b-worker")
        state = TeamTransitions.rework(state, "a", "Change the contract")
        assertTrue(state.tasks.first { it.id == "a" }.feedback.contains("Change the contract"))
        assertTrue(state.tasks.first { it.id == "b" }.feedback.contains("Dependency task a changed"))
        assertEquals(TeamStatus.PAUSED, state.status)
        assertEquals(TeamTaskStatus.PENDING, state.tasks.first { it.id == "a" }.status)
        assertEquals(TeamTaskStatus.BLOCKED, state.tasks.first { it.id == "b" }.status)
        assertEquals("b-worker", state.tasks.first { it.id == "b" }.activeSessionId)
        assertThrows<IllegalArgumentException> { TeamTransitions.resume(state) }

        state = TeamTransitions.finish(state, "b-worker", "stopped descendant", true, "ignored")
        assertNull(state.tasks.first { it.id == "b" }.activeSessionId)
        assertEquals(TeamTaskStatus.BLOCKED, state.tasks.first { it.id == "b" }.status)
        state = TeamTransitions.resume(state)
        assertEquals(listOf("a"), TeamTransitions.ready(state).map { it.id })

        val interrupted = TeamTransitions.start(state, "a", "a-worker-interrupted")
        assertEquals(state.tasks.first { it.id == "a" }.feedback, interrupted.tasks.first { it.id == "a" }.feedback)
        val recovered = TeamTransitions.recover(interrupted, now = 50L)
        assertEquals(TeamStatus.PAUSED, recovered.status)
        assertEquals(TeamTaskStatus.BLOCKED, recovered.tasks.first { it.id == "a" }.status)
        assertNull(recovered.tasks.first { it.id == "a" }.activeSessionId)
        assertTrue(TeamTransitions.ready(recovered).isEmpty())
        val resumed = TeamTransitions.resume(recovered)
        assertTrue(TeamTransitions.ready(resumed).isEmpty())
        val explicitlyReworked = TeamTransitions.rework(resumed, "a", "Check interrupted work before retry")
        assertEquals(2, explicitlyReworked.tasks.first { it.id == "a" }.attempt)
        assertEquals(listOf("a"), TeamTransitions.ready(explicitlyReworked).map { it.id })
    }

    @Test fun finalAcceptanceRequiresSuccessfulIndependentReviewAndEvidence() {
        var state = TeamTransitions.addTasks(run(), listOf(task("a", writePaths = listOf("src"), readOnly = false)))
        state = accept(state, "a", "final")
        assertThrows<IllegalArgumentException> { TeamTransitions.complete(state, "tree-a", "proof") }
        assertThrows<IllegalArgumentException> { TeamTransitions.startFinalReview(state, "final-review", "tree-a") }
        state = TeamTransitions.startFinalReview(state, "whole-project-review", "tree-a")
        state = TeamTransitions.finish(state, "whole-project-review", "{\"pass\":true}", true, "tree-a")
        assertThrows<IllegalArgumentException> { TeamTransitions.complete(state, "tree-a", "") }
        assertThrows<IllegalArgumentException> { TeamTransitions.complete(state, "tree-b", "proof") }
        state = TeamTransitions.complete(state, "tree-a", "Independent end-to-end verification")
        assertEquals(TeamStatus.COMPLETED, state.status)
        assertTrue(state.finalAccepted)
        TeamTransitions.validate(state)
    }

    @Test fun restartClearsStoppedExecutionLeasesWithoutReopeningTheTeam() {
        var state = TeamTransitions.addTasks(run(), listOf(task("a")))
        state = TeamTransitions.start(state, "a", "worker-before-restart")
        state = TeamTransitions.stop(state, "User stopped before the child finally block")
        assertNotNull(state.tasks.single().activeSessionId)
        val recovered = TeamTransitions.recover(state)
        assertEquals(TeamStatus.STOPPED, recovered.status)
        assertNull(recovered.tasks.single().activeSessionId)
        assertFalse(recovered.finalReviewActive)
        assertFalse(recovered.finalReviewNeedsConfirmation)
        assertEquals(recovered, TeamTransitions.recover(recovered))
        assertTrue(TeamTransitions.ready(recovered).isEmpty())
    }

    @Test fun dispatchAndEventBudgetsAreBounded() {
        var state = TeamTransitions.addTasks(run(maxParallel = 1, maxDispatches = 1), listOf(task("a")))
        state = TeamTransitions.start(state, "a", "one-session")
        assertEquals(1, state.dispatchCount)
        assertTrue(TeamTransitions.ready(state).isEmpty())
        assertThrows<IllegalArgumentException> { TeamTransitions.start(state, "a", "second-session") }
        repeat(120) { state = TeamTransitions.pause(state) ; state = TeamTransitions.resume(state) }
        assertTrue(state.events.size <= 100)
        assertEquals(state.revision, state.events.last().revision)
    }

    @Test fun independentTeamsKeepTheirOwnParallelBudgets() {
        val tasks = (1..4).map { task("read-$it") }
        val first = TeamTransitions.start(
            TeamTransitions.addTasks(run(maxParallel = 1), tasks), "read-1", "first-worker"
        )
        var second = TeamTransitions.addTasks(
            run(maxParallel = 3).copy(
                id = "team-2", rootSessionId = "root-2", coordinatorSessionId = "coord-2"
            ),
            tasks
        )
        repeat(3) { index ->
            second = TeamTransitions.start(second, "read-${index + 1}", "second-worker-$index")
        }

        assertEquals(1, first.tasks.count { it.activeSessionId != null })
        assertEquals(3, second.tasks.count { it.activeSessionId != null })
        assertTrue(TeamTransitions.ready(first).isEmpty())
        assertTrue(TeamTransitions.ready(second).isEmpty())
        assertThrows<IllegalArgumentException> { TeamTransitions.start(first, "read-2", "first-extra") }
        assertThrows<IllegalArgumentException> { TeamTransitions.start(second, "read-4", "second-extra") }

        second = TeamTransitions.finish(second, "second-worker-0", "Inspection report", true, "v1")
        second = TeamTransitions.start(second, "read-1", "second-reviewer", review = true)
        second = TeamTransitions.finish(
            second, "second-reviewer", "{\"pass\":true,\"version\":\"v1\"}", true, "v1"
        )
        second = TeamTransitions.decide(second, "read-1", true, "verified", "review evidence", "v1")
        second = TeamTransitions.start(second, "read-4", "second-replacement")
        assertEquals(3, second.tasks.count { it.activeSessionId != null })
        assertTrue(TeamTransitions.ready(first).isEmpty())
        TeamTransitions.validate(first)
        TeamTransitions.validate(second)
    }

    @Test fun readOnlyTasksOverlapWritersButConflictingWriteScopesRemainExclusive() {
        var state = TeamTransitions.addTasks(run(maxParallel = 6), listOf(
            task("write", writePaths = listOf("src/a"), readOnly = false),
            task("write-conflict", writePaths = listOf("src/a/feature"), readOnly = false),
            task("write-independent", writePaths = listOf("src/b"), readOnly = false),
            task("read-1"), task("read-2")
        ))
        state = TeamTransitions.start(state, "write", "w1")
        assertEquals(listOf("read-1", "read-2", "write-independent"), TeamTransitions.ready(state).map { it.id }.sorted())
        state = TeamTransitions.start(state, "read-1", "r1")
        state = TeamTransitions.start(state, "write-independent", "w2")
        assertThrows<IllegalArgumentException> { TeamTransitions.start(state, "write-conflict", "w3") }
        state = TeamTransitions.finish(state, "w1", "changed tree", true, "v1")
        assertTrue(TeamTransitions.ready(state).any { it.id == "write" })
        assertTrue(TeamTransitions.ready(state).any { it.id == "read-2" })
        val reviewer = TeamTransitions.start(state, "write", "review-1", review = true)
        val reviewed = TeamTransitions.finish(reviewer, "review-1", "{\"pass\":true,\"version\":\"v1\"}", true, "v1")
        state = TeamTransitions.decide(reviewed, "write", true, "accepted", "proof", "v1")
        state = TeamTransitions.finish(state, "r1", "inspected", true, "v2")
        state = TeamTransitions.finish(state, "w2", "changed independently", true, "v3")
        state = TeamTransitions.start(state, "write-conflict", "w3")
        assertEquals(TeamTaskStatus.RUNNING, state.tasks.first { it.id == "write-conflict" }.status)
    }

    @Test fun finalOnlyAndNoneLetBAcceptWorkersWithoutPerTaskReviewSessions() {
        listOf(ReviewMode.FINAL_ONLY, ReviewMode.NONE).forEach { mode ->
            var state = TeamTransitions.addTasks(run(reviewMode = mode), listOf(task("a")))
            state = TeamTransitions.start(state, "a", "$mode-worker")
            state = TeamTransitions.finish(state, "$mode-worker", "Implemented", true, "v1")
            assertTrue(TeamTransitions.ready(state).isEmpty())
            assertThrows<IllegalArgumentException> {
                TeamTransitions.start(state, "a", "$mode-review", review = true)
            }
            state = TeamTransitions.decide(state, "a", true, "B verified the evidence", "worker checks", "v1")
            assertEquals(TeamTaskStatus.ACCEPTED, state.tasks.single().status)
            assertFalse(state.tasks.single().reviewCompleted)
            TeamTransitions.validate(state)
        }
    }

    @Test fun perTaskStillRequiresACompletedIndependentReview() {
        var state = TeamTransitions.addTasks(run(), listOf(task("a")))
        state = TeamTransitions.start(state, "a", "worker")
        state = TeamTransitions.finish(state, "worker", "Implemented", true, "v1")
        assertEquals(listOf("a"), TeamTransitions.ready(state).map { it.id })
        assertThrows<IllegalArgumentException> {
            TeamTransitions.decide(state, "a", true, "premature", "worker checks", "v1")
        }
    }

    @Test fun finalOnlyStillRequiresIndependentFinalReview() {
        var state = TeamTransitions.addTasks(run(reviewMode = ReviewMode.FINAL_ONLY), listOf(task("a")))
        state = TeamTransitions.start(state, "a", "worker")
        state = TeamTransitions.finish(state, "worker", "Implemented", true, "v1")
        state = TeamTransitions.decide(state, "a", true, "verified", "task checks", "v1")
        assertThrows<IllegalArgumentException> { TeamTransitions.complete(state, "v1", "premature") }
        state = TeamTransitions.startFinalReview(state, "final-review", "v1")
        state = TeamTransitions.finish(state, "final-review", "{\"pass\":true}", true, "v1")
        state = TeamTransitions.complete(state, "v1", "final checks")
        assertEquals(TeamStatus.COMPLETED, state.status)
    }

    @Test fun noneModeSkipsIndependentFinalReviewAndCompletesWithBEvidence() {
        var state = TeamTransitions.addTasks(run(reviewMode = ReviewMode.NONE), listOf(task("a")))
        state = TeamTransitions.start(state, "a", "worker")
        state = TeamTransitions.finish(state, "worker", "Implemented", true, "v1")
        state = TeamTransitions.decide(state, "a", true, "verified", "task checks", "v1")
        assertThrows<IllegalArgumentException> { TeamTransitions.startFinalReview(state, "review", "v1") }
        state = TeamTransitions.acceptFinalReview(state, "v1")
        assertNull(state.finalReviewSessionId)
        assertTrue(state.finalReviewSucceeded)
        state = TeamTransitions.complete(state, "v1", "B verified the complete artifact")
        assertEquals(TeamStatus.COMPLETED, state.status)
        TeamTransitions.validate(state)
    }

    @Test fun stoppedRunsResumeAndMayReplaceTheCoordinator() {
        var state = TeamTransitions.stop(run(), "stop")
        state = TeamTransitions.resume(state, coordinatorSessionId = "replacement-coordinator")
        assertEquals(TeamStatus.RUNNING, state.status)
        assertEquals("replacement-coordinator", state.coordinatorSessionId)
        assertThrows<IllegalArgumentException> { TeamTransitions.resume(state) }
    }

    @Test fun sixReadOnlyWorkersCanUseTheNewDefaultParallelBudget() {
        var state = TeamTransitions.addTasks(run(maxParallel = 6), (1..6).map { task("read-$it") })
        repeat(6) { index ->
            state = TeamTransitions.start(state, "read-${index + 1}", "worker-$index")
        }
        assertEquals(6, state.tasks.count { it.activeSessionId != null })
        assertTrue(TeamTransitions.ready(state).isEmpty())
        TeamTransitions.validate(state)
    }

    @Test fun createDefaultsToFinalOnlyAndSixParallelWorkers() {
        val state = TeamTransitions.create(
            id = "defaults", rootSessionId = "root", coordinatorSessionId = "coord",
            goal = "defaults", providerId = TeamExecutionPolicy.PROVIDER_ID
        )
        assertEquals(ReviewMode.FINAL_ONLY, state.reviewMode)
        assertEquals(6, state.maxParallel)
        assertEquals(6, TeamRun(
            id = "legacy", rootSessionId = "root", coordinatorSessionId = "coord", goal = "legacy",
            createdAt = 1L, updatedAt = 1L
        ).maxParallel)
    }
}

private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
    try {
        block()
    } catch (actual: Throwable) {
        if (actual is T) return
        throw AssertionError("Expected ${T::class.java.name}, got ${actual::class.java.name}", actual)
    }
    throw AssertionError("Expected ${T::class.java.name} to be thrown")
}
