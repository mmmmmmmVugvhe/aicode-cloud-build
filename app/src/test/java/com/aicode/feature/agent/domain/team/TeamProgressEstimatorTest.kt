package com.aicode.feature.agent.domain.team

import org.junit.Assert.*
import org.junit.Test

class TeamProgressEstimatorTest {
    private fun task(id: String, dependencies: List<String> = emptyList(), path: String = id) = TeamTask(
        id = id, title = id, prompt = "Verify $id", dependencies = dependencies, writePaths = listOf(path)
    )
    private val passingReview = """{"verdict":"pass","summary":"Verified","evidence":["Inspected scoped output"],"findings":[]}"""
    private fun run(tasks: List<TeamTask>) = TeamRun(
        id = "run", rootSessionId = "a", coordinatorSessionId = "b", goal = "Goal",
        createdAt = 0, updatedAt = 1_000, tasks = tasks, maxParallel = 4
    )

    @Test fun externalTeamWaitDoesNotInventACompletionTime() {
        val result = TeamProgressEstimator.estimate(run(listOf(task("one"))), now = 30_000, schedulingBlocked = true)
        assertEquals("awaiting_slot", result.stage)
        assertNull(result.remainingLowerMs)
        assertNull(result.remainingUpperMs)
        assertEquals(30_000L, result.elapsedMs)
        assertEquals(0, result.progressPercent)
    }

    @Test fun partialExecutionStillCannotPredictAnUnboundedExternalWait() {
        val working = task("one").copy(status = TeamTaskStatus.RUNNING, activeSessionId = "c")
        val result = TeamProgressEstimator.estimate(run(listOf(working, task("two"))), now = 30_000, schedulingBlocked = true)
        assertEquals("executing", result.stage)
        assertNull(result.remainingUpperMs)
        assertEquals(1, result.runningTasks)
    }

    @Test fun independentWorkUsesWorkerParallelism() {
        val parallel = TeamProgressEstimator.estimate(run((1..4).map { task("$it") }), now = 0)
        val serial = TeamProgressEstimator.estimate(run((1..4).map { task("$it") }).copy(maxParallel = 1), now = 0)
        assertTrue(parallel.remainingUpperMs!! < serial.remainingUpperMs!!)
        assertEquals(0, parallel.progressPercent)
        assertEquals(0, parallel.sampleCount)
    }

    @Test fun dependencyChainCannotBeEstimatedAsFourParallelWorkers() {
        val parallel = TeamProgressEstimator.estimate(run(listOf(task("one"), task("two"))), now = 0)
        val chain = TeamProgressEstimator.estimate(run(listOf(task("one"), task("two", listOf("one")))), now = 0)
        assertTrue(chain.remainingUpperMs!! > parallel.remainingUpperMs!!)
    }

    @Test fun overlappingWriteScopesAreSerialized() {
        val separate = TeamProgressEstimator.estimate(run(listOf(task("one"), task("two"))), now = 0)
        val conflict = TeamProgressEstimator.estimate(run(listOf(task("one", path = "src"), task("two", path = "src/child"))), now = 0)
        assertTrue(conflict.remainingUpperMs!! > separate.remainingUpperMs!!)
    }

    @Test fun workerCompletionDoesNotClaimAcceptance() {
        val result = TeamProgressEstimator.estimate(run(listOf(task("one").copy(status = TeamTaskStatus.AWAITING_REVIEW))), now = 0)
        assertEquals(70, result.progressPercent)
        assertEquals(0, result.acceptedTasks)
        assertEquals("awaiting_decision", result.stage)
    }

    @Test fun allTasksAcceptedShowFullTaskProgressWhileAwaitingFinalReview() {
        val result = TeamProgressEstimator.estimate(run(listOf(task("one").copy(status = TeamTaskStatus.ACCEPTED))), now = 0)
        assertEquals(100, result.progressPercent)
        assertEquals("awaiting_final_review", result.stage)
        assertTrue(result.remainingLowerMs!! > 0)
    }

    @Test fun queuedFinalReviewWaitsForSlotWithoutCountdownOrCompletionClaim() {
        val result = TeamProgressEstimator.estimate(run(listOf(task("one").copy(status = TeamTaskStatus.ACCEPTED))).copy(
            finalReviewQueued = true
        ), now = 10_000)
        assertEquals(90, result.progressPercent)
        assertEquals("awaiting_slot", result.stage)
        assertNull(result.remainingLowerMs)
        assertNull(result.remainingUpperMs)
    }

    @Test fun queuedCoordinatorWaitsForSlotEvenWhenOtherWorkCouldBeEstimated() {
        val active = task("one").copy(status = TeamTaskStatus.RUNNING, activeSessionId = "c")
        val result = TeamProgressEstimator.estimate(run(listOf(active)).copy(coordinatorWakePending = true), now = 10_000)
        assertEquals("awaiting_slot", result.stage)
        assertNull(result.remainingUpperMs)
    }

    @Test fun finishedReviewStillNeedsCoordinatorCompletion() {
        val result = TeamProgressEstimator.estimate(run(listOf(task("one").copy(status = TeamTaskStatus.ACCEPTED))).copy(
            finalReviewCompleted = true, finalReviewSucceeded = true, finalReviewOutput = passingReview
        ), now = 0)
        assertEquals(95, result.progressPercent)
        assertEquals("awaiting_completion", result.stage)
        assertTrue(result.remainingLowerMs!! > 0)
    }

    @Test fun failedOrInvalidFinalReviewWaitsForDecisionWithoutCountdown() {
        val base = run(listOf(task("one").copy(status = TeamTaskStatus.ACCEPTED))).copy(finalReviewCompleted = true)
        for (item in listOf(base, base.copy(finalReviewSucceeded = true),
            base.copy(finalReviewSucceeded = true, finalReviewOutput = """{"verdict":"fail"}"""))) {
            val result = TeamProgressEstimator.estimate(item, now = 0)
            assertEquals("awaiting_decision", result.stage)
            assertEquals(90, result.progressPercent)
            assertNull(result.remainingLowerMs)
            assertNull(result.remainingUpperMs)
        }
    }

    @Test fun rejectedPerTaskReviewDoesNotInventAnAcceptanceCountdown() {
        val rejected = task("one").copy(status = TeamTaskStatus.AWAITING_REVIEW, reviewCompleted = true)
        val result = TeamProgressEstimator.estimate(run(listOf(rejected)).copy(reviewMode = ReviewMode.PER_TASK), now = 0)
        assertEquals("awaiting_decision", result.stage)
        assertEquals(70, result.progressPercent)
        assertNull(result.remainingUpperMs)
    }

    @Test fun explicitNoReviewModeKeepsItsCompletionEstimate() {
        val ready = run(listOf(task("one").copy(status = TeamTaskStatus.ACCEPTED))).copy(
            reviewMode = ReviewMode.NONE, finalReviewCompleted = true, finalReviewSucceeded = true
        )
        val result = TeamProgressEstimator.estimate(ready, now = 0)
        assertEquals("awaiting_completion", result.stage)
        assertEquals(95, result.progressPercent)
        assertTrue(result.remainingUpperMs!! > 0)
    }

    @Test fun onlyAcceptedCompletedRunReachesOneHundred() {
        val completed = run(listOf(task("one").copy(status = TeamTaskStatus.ACCEPTED))).copy(status = TeamStatus.COMPLETED, finalAccepted = true)
        val result = TeamProgressEstimator.estimate(completed, now = 99_000)
        assertEquals(100, result.progressPercent)
        assertEquals(1_000L, result.elapsedMs)
        assertEquals(0L, result.remainingUpperMs)
        assertEquals("completed", result.stage)
    }

    @Test fun pauseStopAndAttemptExhaustionDoNotShowCountdown() {
        val base = run(listOf(task("one")))
        for (item in listOf(base.copy(status = TeamStatus.PAUSED), base.copy(status = TeamStatus.STOPPED),
            base.copy(tasks = listOf(task("one").copy(status = TeamTaskStatus.FAILED, attempt = 3))))) {
            assertNull(TeamProgressEstimator.estimate(item, now = 10_000).remainingUpperMs)
        }
    }

    @Test fun planningDoesNotInventACompletionTime() {
        val result = TeamProgressEstimator.estimate(run(emptyList()), now = 1_000)
        assertEquals("planning", result.stage)
        assertNull(result.remainingUpperMs)
    }

    @Test fun completedTaskTimingsCalibrateTheEstimate() {
        val history = run(emptyList()).copy(id = "history", events = listOf(
            TeamEvent(1, "task_started", 1_000, sessionId = "c1"), TeamEvent(2, "task_finished", 31_000, sessionId = "c1"),
            TeamEvent(3, "task_started", 1_000, sessionId = "c2"), TeamEvent(4, "task_finished", 41_000, sessionId = "c2")
        ))
        val baseline = TeamProgressEstimator.estimate(run(listOf(task("one"))), now = 0)
        val calibrated = TeamProgressEstimator.estimate(run(listOf(task("one"))), now = 0, history = listOf(history))
        assertEquals(2, calibrated.sampleCount)
        assertTrue(calibrated.remainingUpperMs!! < baseline.remainingUpperMs!!)
    }

    @Test fun currentRecordWinsOverStaleHistoryForSameRun() {
        val current = run(listOf(task("one"))).copy(events = listOf(
            TeamEvent(1, "task_started", 1_000, sessionId = "c"), TeamEvent(2, "task_finished", 31_000, sessionId = "c")
        ))
        assertEquals(1, TeamProgressEstimator.estimate(current, now = 0, history = listOf(current.copy(events = emptyList()))).sampleCount)
    }

    @Test fun overdueWorkGetsPositiveUncertainRangeAndNonnegativeElapsed() {
        val current = run(listOf(task("one").copy(status = TeamTaskStatus.RUNNING, activeSessionId = "c"))).copy(
            events = listOf(TeamEvent(1, "task_started", 0, sessionId = "c"))
        )
        val result = TeamProgressEstimator.estimate(current, now = 600_000)
        assertTrue(result.remainingLowerMs!! > 0)
        assertTrue(result.remainingUpperMs!! > result.remainingLowerMs)
        assertEquals(0L, TeamProgressEstimator.estimate(current.copy(createdAt = 100), now = 0).elapsedMs)
    }

    @Test fun perTaskReviewReservesAdditionalTime() {
        val base = run(listOf(task("one")))
        val finalOnly = TeamProgressEstimator.estimate(base, now = 0)
        val perTask = TeamProgressEstimator.estimate(base.copy(reviewMode = ReviewMode.PER_TASK), now = 0)
        assertTrue(perTask.remainingUpperMs!! > finalOnly.remainingUpperMs!!)
    }
}
