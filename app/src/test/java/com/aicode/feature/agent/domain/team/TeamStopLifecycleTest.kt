package com.aicode.feature.agent.domain.team

import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TeamStopLifecycleTest {
    @Test fun stopCannotBeDismissedBeforeChildCancellationIsConfirmed() = runTest {
        val owner = TeamRuntimeStartTest()
        val f = TeamRuntimeStartTest.Fixture()
        val run = f.runtime.start(owner.context(), "goal", listOf(owner.modules().first()))
        val worker = run.tasks.single().activeSessionId!!
        val cancellationStarted = CompletableDeferred<Unit>()
        val allowExit = CompletableDeferred<Unit>()
        f.runtime.attachCancellation { id ->
            if (id == worker) {
                cancellationStarted.complete(Unit)
                allowExit.await()
                f.bus.release(id)
                f.runtime.onSessionFinished(id, success = false, stopped = true, detail = "User stopped", startupFailure = true)
            } else f.bus.release(id)
        }
        coEvery { f.repository.remove(run.id) } coAnswers {
            f.records.value = f.records.value.filterNot { it.id == run.id }
        }

        val stop = launch(start = CoroutineStart.UNDISPATCHED) { f.runtime.stop(run.id) }
        cancellationStarted.await()
        assertEquals(TeamStatus.STOPPED, f.records.value.single().status)
        assertEquals(worker, f.records.value.single().tasks.single().activeSessionId)
        f.runtime.dismiss(run.id)
        assertEquals(run.id, f.records.value.single().id)
        coVerify(exactly = 0) { f.repository.remove(any()) }

        allowExit.complete(Unit)
        stop.join()
        assertTrue(f.records.value.single().tasks.none { it.activeSessionId != null })
        assertEquals(0, f.bus.activeCount)
        f.runtime.dismiss(run.id)
        assertTrue(f.records.value.isEmpty())
        coVerify(exactly = 1) { f.repository.remove(run.id) }
    }

    @Test fun deletedTeamTypesCannotBecomeOrdinaryWakeableSubagents() {
        for (type in listOf("team-coordinator", "team-worker", "team-reviewer", "team-final-review")) {
            assertFalse(type, TeamSessionPolicy.canWake(null, "old-child", type))
        }
        assertTrue(TeamSessionPolicy.canWake(null, "ordinary-child", "explore"))
        assertTrue(TeamSessionPolicy.canWake(null, "root", null))
    }
}
