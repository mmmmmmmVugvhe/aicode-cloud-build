package com.aicode.feature.agent.domain.team

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TeamRuntimeCancelTest {
    private val owner = TeamRuntimeStartTest()

    @Test
    fun cancelTaskJoinsRunnerOutsideMutationLock() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val run = fixture.runtime.start(owner.context(), "goal", listOf(owner.modules().first()))
        val task = run.tasks.single()
        val worker = requireNotNull(task.activeSessionId) { "task was not dispatched" }
        val childReported = CompletableDeferred<Boolean>()
        fixture.runtime.attachCancellation { sessionId ->
            fixture.bus.release(sessionId)
            // Mirrors AgentRunManager's child finally: onSessionFinished must take the
            // mutation lock while cancelTask is waiting for this callback. If cancelTask
            // holds the lock across the join, the callback times out and cancel deadlocks.
            val acquired = withTimeoutOrNull(1_000) {
                fixture.runtime.onSessionFinished(
                    sessionId, success = false, stopped = true, detail = "Cancelled by user"
                )
            } != null
            childReported.complete(acquired)
        }

        val cancelled = fixture.runtime.cancelTask(run.id, task.id, "Cancelled by user")

        assertTrue("onSessionFinished could not enter the mutation lock while cancelTask joined", childReported.await())
        assertEquals(TeamTaskStatus.CANCELLED, cancelled.tasks.single().status)
        assertNull(cancelled.tasks.single().activeSessionId)
        assertEquals(TeamStatus.RUNNING, cancelled.status)
        assertEquals(1, cancelled.dispatchCount)
        assertEquals(0, fixture.bus.activeCount)
        assertEquals(cancelled, fixture.records.value.single())
    }

    @Test
    fun cancellationCleanupDoesNotRelaunchTheCancelledTask() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val run = fixture.runtime.start(owner.context(), "goal", listOf(owner.modules().first()))
        val task = run.tasks.single()
        val worker = requireNotNull(task.activeSessionId) { "task was not dispatched" }
        fixture.runtime.attachCancellation {
            // A stale terminal report (duplicate finally / stall watcher) can mark the task
            // FAILED while the runner is still being joined. Its retry budget would normally
            // re-dispatch it; cancellation must own the task until the cleanup lock section.
            fixture.repository.update(run.id) { current ->
                TeamTransitions.finish(current, worker, "stale failure", success = false)
            }
            val pumped = withTimeoutOrNull(1_000) {
                fixture.runtime.onSlotsAvailable()
                true
            } ?: false
            assertTrue("slot pump could not enter the mutation lock during cancellation cleanup", pumped)
            val during = fixture.records.value.single()
            assertEquals(1, during.dispatchCount)
            assertNull(during.tasks.single().activeSessionId)
            assertEquals(1, during.dispatchedSessionIds.size)
            assertEquals(worker, during.dispatchedSessionIds.single())
        }

        val finished = fixture.runtime.cancelTask(run.id, task.id, "Cancelled by user")

        assertEquals(TeamTaskStatus.CANCELLED, finished.tasks.single().status)
        assertNull(finished.tasks.single().activeSessionId)
        assertEquals(TeamStatus.RUNNING, finished.status)
        assertEquals(1, finished.dispatchCount)
        assertEquals(1, finished.dispatchedSessionIds.size)
        assertEquals(0, fixture.bus.activeCount)
    }

    @Test
    fun workerCannotCancelItself() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val run = fixture.runtime.start(owner.context(), "goal", listOf(owner.modules().first()))
        val task = run.tasks.single()
        val worker = requireNotNull(task.activeSessionId)
        var cancellations = 0
        fixture.runtime.attachCancellation { cancellations++ }

        try {
            fixture.runtime.cancelTask(run.id, task.id, "self cancel", callerSessionId = worker)
            fail("Self cancellation would wait for the calling runner to finish")
        } catch (error: IllegalArgumentException) {
            val message = error.message.orEmpty()
            assertTrue(
                "unexpected rejection: $message",
                message.contains("A or B") || message.contains("own task")
            )
        }

        assertEquals(0, cancellations)
        assertEquals(run, fixture.records.value.single())
        assertTrue(worker in fixture.bus.activeSubSessionIds.value)
    }

    @Test
    fun cancellationImmediatelyDispatchesTheNextReadyTaskInTheSameTeam() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        fixture.sessionCustomizations[TeamRuntimeStartTest.ROOT] = TeamCustomization(workerParallelism = 1)
        val run = fixture.runtime.start(owner.context(), "goal", owner.modules().take(2))
        val first = run.tasks.first()
        val worker = requireNotNull(first.activeSessionId)
        assertEquals(TeamTaskStatus.PENDING, run.tasks.last().status)
        fixture.runtime.attachCancellation { fixture.bus.release(it) }

        val cancelled = fixture.runtime.cancelTask(run.id, first.id, "drop first")

        assertEquals(TeamTaskStatus.CANCELLED, cancelled.tasks.first().status)
        assertEquals(TeamTaskStatus.RUNNING, cancelled.tasks.last().status)
        assertTrue(cancelled.tasks.last().activeSessionId != null)
        assertEquals(2, cancelled.dispatchCount)
        assertTrue(worker !in fixture.bus.activeSubSessionIds.value)
    }

    @Test
    fun cancellingTaskDoesNotBlockTheSameIdInAnotherTeam() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        fixture.addRoot(TeamRuntimeStartTest.OTHER_ROOT, TeamDispatchMode.DIRECT_FOUR)
        assertTrue(fixture.bus.tryReserveSlots(com.aicode.feature.agent.domain.subagent.SubAgentEventBus.MAX_RUNNING - 1))
        val task = owner.modules().first().copy(writePaths = emptyList(), readOnly = true)
        val first = fixture.runtime.start(owner.context(), "first", listOf(task))
        val second = fixture.runtime.start(owner.context(TeamRuntimeStartTest.OTHER_ROOT), "second", listOf(task))
        assertEquals(0, second.dispatchCount)
        fixture.runtime.attachCancellation { sessionId ->
            fixture.bus.release(sessionId)
            fixture.runtime.onSlotsAvailable()
            val during = fixture.records.value.single { it.id == second.id }
            assertEquals(1, during.dispatchCount)
            assertEquals(TeamTaskStatus.RUNNING, during.tasks.single().status)
        }

        fixture.runtime.cancelTask(first.id, task.id, "drop first team's task")

        assertEquals(TeamTaskStatus.CANCELLED, fixture.records.value.single { it.id == first.id }.tasks.single().status)
        assertEquals(TeamTaskStatus.RUNNING, fixture.records.value.single { it.id == second.id }.tasks.single().status)
    }

    @Test
    fun duplicateCancellationDoesNotClearAnInFlightMarker() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val run = fixture.runtime.start(owner.context(), "goal", listOf(owner.modules().first()))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var cancellations = 0
        fixture.runtime.attachCancellation {
            cancellations++
            entered.complete(Unit)
            release.await()
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.runtime.cancelTask(run.id, run.tasks.single().id, "first cancel")
        }
        entered.await()
        try {
            fixture.runtime.cancelTask(run.id, run.tasks.single().id, "duplicate cancel")
            fail("Concurrent cancellation must not share or clear the first marker")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("already in progress"))
        } finally {
            release.complete(Unit)
        }

        assertEquals(TeamTaskStatus.CANCELLED, first.await().tasks.single().status)
        assertEquals(1, cancellations)
    }

    @Test
    fun cancellationWakesCoordinatorToReconcileDependencies() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val run = fixture.runtime.start(owner.context(), "goal", listOf(owner.modules().first()))
        fixture.runtime.attachCancellation { fixture.bus.release(it) }
        val wake = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000) {
                fixture.bus.events.first {
                    it.subSessionId == run.coordinatorSessionId &&
                        it.type == com.aicode.feature.agent.domain.subagent.SubAgentEventType.SPAWNED
                }
            }
        }

        fixture.runtime.cancelTask(run.id, run.tasks.single().id, "drop task")
        wake.await()

        val notification = fixture.notifications.peek(run.coordinatorSessionId).single()
        assertTrue(notification.message.orEmpty().contains("reconcile affected dependencies"))
        assertEquals(TeamStatus.RUNNING, fixture.records.value.single().status)
        assertEquals(TeamTaskStatus.CANCELLED, fixture.records.value.single().tasks.single().status)
    }

    @Test
    fun cancelledTaskStaysCancelledAndDependentsWait() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val first = owner.modules().first()
        val dependent = TeamTask(
            id = "module-2",
            title = "Consume module-1",
            prompt = "Consume module-1 and verify its acceptance criteria",
            dependencies = listOf(first.id),
            writePaths = listOf("src/module-2"),
            readOnly = false
        )
        val run = fixture.runtime.start(owner.context(), "goal", listOf(first, dependent))
        val task = run.tasks.first { it.id == first.id }
        val worker = requireNotNull(task.activeSessionId) { "first task was not dispatched" }
        fixture.runtime.attachCancellation { fixture.bus.release(it) }

        val cancelled = fixture.runtime.cancelTask(run.id, task.id, "drop this work")

        assertEquals(TeamTaskStatus.CANCELLED, cancelled.tasks.first { it.id == first.id }.status)
        assertEquals(TeamTaskStatus.PENDING, cancelled.tasks.first { it.id == dependent.id }.status)
        // A duplicate shutdown report for the explicitly cancelled runner must not turn the
        // team into a manual pause or restore the cancelled task.
        fixture.runtime.onSessionFinished(worker, success = false, stopped = true, detail = "duplicate finally")

        val after = fixture.records.value.single()
        assertEquals(TeamStatus.RUNNING, after.status)
        assertEquals(TeamTaskStatus.CANCELLED, after.tasks.first { it.id == first.id }.status)
        assertEquals(TeamTaskStatus.PENDING, after.tasks.first { it.id == dependent.id }.status)
        assertEquals(1, after.dispatchCount)
        assertEquals(0, fixture.bus.activeCount)
    }

    @Test
    fun workerCannotCancelASiblingTask() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val run = fixture.runtime.start(owner.context(), "goal", owner.modules().take(2))
        val first = run.tasks.first()
        val second = run.tasks.last()
        val worker = requireNotNull(first.activeSessionId) { "first task was not dispatched" }
        var cancellations = 0
        fixture.runtime.attachCancellation { cancellations++ }

        try {
            fixture.runtime.cancelTask(run.id, second.id, "sibling cancel", callerSessionId = worker)
            fail("A worker must not be able to cancel a sibling task")
        } catch (error: IllegalArgumentException) {
            assertTrue(
                "unexpected rejection: ${error.message}",
                error.message.orEmpty().contains("A or B")
            )
        }

        assertEquals(0, cancellations)
        assertEquals(run, fixture.records.value.single())
        assertTrue(worker in fixture.bus.activeSubSessionIds.value)
    }

    @Test
    fun stopDuringCancelJoinClearsTheStoppedTaskActiveSession() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val run = fixture.runtime.start(owner.context(), "goal", listOf(owner.modules().first()))
        val task = run.tasks.single()
        val worker = requireNotNull(task.activeSessionId) { "task was not dispatched" }
        val gate = CompletableDeferred<Unit>()
        var joins = 0
        fixture.runtime.attachCancellation { sessionId ->
            joins++
            // Hold the first join open so stop() can mark the team STOPPED mid-cancellation.
            // The stop path re-enters this callback; that second call must not block.
            if (joins == 1) gate.await() else fixture.bus.release(sessionId)
        }
        val cancelling = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.runtime.cancelTask(run.id, task.id, "cancel while stopping")
        }

        val stopped = fixture.runtime.stop(run.id, "user stop")

        assertEquals(TeamStatus.STOPPED, stopped.status)
        gate.complete(Unit)
        val finalized = cancelling.await()
        assertEquals(TeamStatus.STOPPED, finalized.status)
        assertNull(finalized.tasks.single().activeSessionId)
        assertEquals(finalized, fixture.records.value.single())
        assertEquals(0, fixture.bus.activeCount)
    }

    @Test
    fun failedRunnerJoinStillReleasesCancellationMarkers() = runTest {
        val fixture = TeamRuntimeStartTest.Fixture()
        val run = fixture.runtime.start(owner.context(), "goal", listOf(owner.modules().first()))
        val task = run.tasks.single()
        var joins = 0
        fixture.runtime.attachCancellation {
            joins++
            if (joins == 1) throw IllegalStateException("runner join failed")
            fixture.bus.release(it)
        }

        try {
            fixture.runtime.cancelTask(run.id, task.id, "cancel with failing join")
            fail("The runner join failure must surface to the caller")
        } catch (error: IllegalStateException) {
            assertEquals("runner join failed", error.message)
        }
        assertEquals(1, joins)

        // The in-flight marker must be released by the finally block: a retry may not be
        // rejected as "already in progress" even though the first join threw.
        val retried: TeamRun = try {
            fixture.runtime.cancelTask(run.id, task.id, "retry after failing join")
        } catch (error: IllegalArgumentException) {
            fail("Cancellation marker leaked after a failing join: ${error.message}")
            throw error
        }
        assertEquals(TeamTaskStatus.CANCELLED, retried.tasks.single().status)
        assertNull(retried.tasks.single().activeSessionId)
        assertEquals(retried, fixture.records.value.single())
    }
}
