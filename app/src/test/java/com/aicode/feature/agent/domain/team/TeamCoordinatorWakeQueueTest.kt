package com.aicode.feature.agent.domain.team

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TeamCoordinatorWakeQueueTest {
    @Test fun fourSimultaneousResultsProduceOneWake() = runTest {
        val wakes = mutableListOf<List<String>>()
        val queue = TeamCoordinatorWakeQueue(this) { _, reasons -> wakes += reasons }
        repeat(4) { queue.request("run", "task-$it") }
        runCurrent()
        assertTrue(wakes.isEmpty())
        advanceTimeBy(200)
        runCurrent()
        assertEquals(1, wakes.size)
        assertEquals(4, wakes.single().size)
        assertFalse(queue.hasPending("run"))
    }

    @Test fun continuousResultsCannotPostponeTheWindowForever() = runTest {
        val wakes = mutableListOf<Long>()
        val queue = TeamCoordinatorWakeQueue(this) { _, _ -> wakes += testScheduler.currentTime }
        queue.request("run", "one")
        runCurrent()
        advanceTimeBy(150)
        queue.request("run", "two")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(listOf(200L), wakes)
    }

    @Test fun separateTeamsKeepTheirOwnReasons() = runTest {
        val wakes = mutableMapOf<String, List<String>>()
        val queue = TeamCoordinatorWakeQueue(this) { id, reasons -> wakes[id] = reasons }
        queue.request("one", "first")
        queue.request("two", "second")
        runCurrent()
        advanceTimeBy(200)
        runCurrent()
        assertEquals(listOf("first"), wakes["one"])
        assertEquals(listOf("second"), wakes["two"])
    }

    @Test fun pendingRemainsVisibleWhileDeliveryWaitsForRuntimeLock() = runTest {
        val gate = CompletableDeferred<Unit>()
        val queue = TeamCoordinatorWakeQueue(this) { _, _ -> gate.await() }
        queue.request("run", "one")
        runCurrent()
        advanceTimeBy(200)
        runCurrent()
        assertTrue(queue.hasPending("run"))
        gate.complete(Unit)
        runCurrent()
        assertFalse(queue.hasPending("run"))
    }

    @Test fun newResultDuringDeliveryIsNotLost() = runTest {
        val gate = CompletableDeferred<Unit>()
        val wakes = mutableListOf<List<String>>()
        val queue = TeamCoordinatorWakeQueue(this) { _, reasons ->
            wakes += reasons
            if (wakes.size == 1) gate.await()
        }
        queue.request("run", "first")
        runCurrent()
        advanceTimeBy(200)
        runCurrent()
        queue.request("run", "second")
        runCurrent()
        gate.complete(Unit)
        advanceTimeBy(200)
        runCurrent()
        assertEquals(listOf(listOf("first"), listOf("second")), wakes)
    }

    @Test fun digestContainsEveryReadyTaskAndFinalReviewNextStep() {
        val task = TeamTask("one", "One", "Verify", status = TeamTaskStatus.AWAITING_REVIEW, artifactVersion = "task-v1:abc", output = "exit=0")
        val run = TeamRun("run", "a", "b", "goal", createdAt = 0, updatedAt = 0, tasks = listOf(task, task.copy(id = "two")))
        val digest = TeamCoordinatorDigest.build(run, listOf("completion"))
        assertTrue(digest.contains("Ready: one"))
        assertTrue(digest.contains("Ready: two"))
        assertTrue(digest.contains("exit=0"))
        assertTrue(TeamCoordinatorDigest.build(run.copy(tasks = listOf(task.copy(status = TeamTaskStatus.ACCEPTED))), emptyList()).contains("final review starts automatically"))
    }
}
