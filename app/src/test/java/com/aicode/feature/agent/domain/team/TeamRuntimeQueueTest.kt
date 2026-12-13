package com.aicode.feature.agent.domain.team

import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventBus
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.team.TeamRuntimeStartTest.Companion.GOAL
import com.aicode.feature.agent.domain.team.TeamRuntimeStartTest.Companion.ROOT
import io.mockk.coEvery
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TeamRuntimeQueueTest {
    private val helpers = TeamRuntimeStartTest()

    @Test fun workersStartAfterAnAnonymousReservationIsReleased() = runTest {
        val f = TeamRuntimeStartTest.Fixture()
        assertTrue(f.bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
        val queued = f.runtime.start(helpers.context(), GOAL, helpers.modules())
        assertEquals(TeamStatus.RUNNING, queued.status)
        assertEquals(0, queued.dispatchCount)
        f.bus.releaseSlots(1)
        f.runtime.onSlotsAvailable()
        val running = f.records.value.single()
        assertEquals(TeamStatus.RUNNING, running.status)
        assertEquals(1, running.dispatchCount)
        assertEquals(1, running.tasks.count { it.status == TeamTaskStatus.RUNNING })
        assertEquals(SubAgentEventBus.MAX_RUNNING, f.bus.activeCount)
    }

    @Test fun coordinatorWaitsForCapacityWithoutPausingTheTeam() = runTest {
        val f = TeamRuntimeStartTest.Fixture()
        assertTrue(f.bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
        val queued = f.runtime.start(helpers.context(), GOAL)
        assertEquals(TeamStatus.RUNNING, queued.status)
        assertTrue(queued.coordinatorWakePending)
        assertTrue(f.notifications.peek(queued.coordinatorSessionId).isEmpty())
        f.bus.releaseSlots(1)
        f.runtime.onSlotsAvailable()
        val running = f.records.value.single()
        assertFalse(running.coordinatorWakePending)
        assertTrue(running.coordinatorSessionId in f.bus.activeSubSessionIds.value)
        assertEquals(1, f.notifications.pendingCount(running.coordinatorSessionId))
        assertEquals(SubAgentEventBus.MAX_RUNNING, f.bus.activeCount)
    }

    @Test fun resumeOfQueuedWorkersDoesNotSpawnAnIdleCoordinatorOrPauseAgain() = runTest {
        val f = TeamRuntimeStartTest.Fixture()
        f.runtime.attachCancellation { f.bus.release(it) }
        assertTrue(f.bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
        val queued = f.runtime.start(helpers.context(), GOAL, helpers.modules())
        f.runtime.pause(queued.id)
        val resumed = f.runtime.resume(queued.id)
        assertEquals(TeamStatus.RUNNING, resumed.status)
        assertFalse(resumed.coordinatorWakePending)
        assertFalse(resumed.coordinatorSessionId in f.bus.activeSubSessionIds.value)
        f.runtime.onSessionFinished(resumed.coordinatorSessionId, true, false)
        assertEquals(TeamStatus.RUNNING, f.records.value.single().status)
        f.bus.releaseSlots(2)
        f.runtime.onSlotsAvailable()
        assertEquals(2, f.records.value.single().dispatchCount)
        assertEquals(SubAgentEventBus.MAX_RUNNING, f.bus.activeCount)
    }

    @Test fun releasingCapacityDoesNotReviveAPausedOrStoppedQueue() = runTest {
        for (stop in listOf(false, true)) {
            val f = TeamRuntimeStartTest.Fixture()
            f.runtime.attachCancellation { f.bus.release(it) }
            assertTrue(f.bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
            val queued = f.runtime.start(helpers.context(), GOAL)
            if (stop) f.runtime.stop(queued.id) else f.runtime.pause(queued.id)
            f.bus.releaseSlots(SubAgentEventBus.MAX_RUNNING)
            f.runtime.onSlotsAvailable()
            val current = f.records.value.single()
            assertEquals(if (stop) TeamStatus.STOPPED else TeamStatus.PAUSED, current.status)
            assertFalse(current.coordinatorWakePending)
            assertEquals(0, f.bus.activeCount)
            assertTrue(f.notifications.peek(current.coordinatorSessionId).isEmpty())
        }
    }

    @Test fun aNewStartReclaimsAcknowledgedOrphansButProtectsQueuedStarts() = runTest {
        for (acknowledged in listOf(true, false)) {
            val f = TeamRuntimeStartTest.Fixture()
            repeat(SubAgentEventBus.MAX_RUNNING) {
                f.bus.emit(SubAgentEvent(subSessionId = "old-$it", parentSessionId = "old-parent", type = SubAgentEventType.SPAWNED))
                if (acknowledged) f.bus.acknowledgeStartup("old-$it")
            }
            f.runtime.attachLiveSessions { emptySet() }
            val started = f.runtime.start(helpers.context(), GOAL, helpers.modules())
            assertEquals(if (acknowledged) 4 else 0, started.dispatchCount)
            assertEquals(if (acknowledged) 4 else SubAgentEventBus.MAX_RUNNING, f.bus.activeCount)
        }
    }

    @Test fun finalReviewQueuesAndFingerprintsAgainWhenCapacityReturns() = runTest {
        val f = TeamRuntimeStartTest.Fixture()
        var run = f.runtime.start(helpers.context(), GOAL, helpers.modules())
        for (task in run.tasks.toList()) {
            val session = requireNotNull(task.activeSessionId)
            run = TeamTransitions.finish(run, session, "Verified output", true, "worker-version")
            run = TeamTransitions.decide(run, task.id, true, "Evidence accepted", "tests passed", "worker-version")
            f.bus.release(session)
        }
        f.records.value = listOf(run)
        assertTrue(f.bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
        val queued = f.runtime.finalReview(run.id, run.coordinatorSessionId)
        assertTrue(queued.finalReviewQueued)
        assertFalse(queued.finalReviewActive)
        assertEquals(TeamStatus.RUNNING, queued.status)
        coEvery { f.fingerprints.capture(any()) } returns "version-at-actual-review-start"
        f.bus.releaseSlots(1)
        f.runtime.onSlotsAvailable()
        val reviewing = f.records.value.single()
        assertFalse(reviewing.finalReviewQueued)
        assertTrue(reviewing.finalReviewActive)
        assertEquals("version-at-actual-review-start", reviewing.finalReviewVersion)
        assertEquals(SubAgentEventBus.MAX_RUNNING, f.bus.activeCount)
    }

    @Test fun queuedStateSurvivesJsonAndRecoveryRequiresExplicitResume() {
        val run = TeamRun(
            id = "run", rootSessionId = ROOT, coordinatorSessionId = "b", goal = GOAL,
            workspacePath = "/workspace/project", backendInstanceId = "backend",
            providerId = TeamExecutionPolicy.PROVIDER_ID, model = "model", createdAt = 1L, updatedAt = 1L
        )
        val queued = TeamTransitions.queueCoordinator(run, "No slot yet")
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        val restored = json.decodeFromString(TeamRun.serializer(), json.encodeToString(TeamRun.serializer(), queued))
        assertTrue(restored.coordinatorWakePending)
        assertEquals("No slot yet", restored.coordinatorWakeReason)
        val recovered = TeamTransitions.recover(restored)
        assertEquals(TeamStatus.PAUSED, recovered.status)
        assertFalse(recovered.coordinatorWakePending)
    }
}
