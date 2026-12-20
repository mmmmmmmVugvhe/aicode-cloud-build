package com.aicode.feature.agent.domain.team

import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMode
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventBus
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TeamRuntimeStartTest {
    @Test
    fun fourIndependentTasksSpawnFourWorkersWithoutStartingCoordinator() = runTest {
        val fixture = Fixture()
        val events = observe(fixture.bus)
        val tasks = modules()

        val run = fixture.runtime.start(context(), GOAL, tasks)

        assertEquals(TeamStatus.RUNNING, run.status)
        assertEquals(TeamDispatchMode.DIRECT_FOUR, run.dispatchMode)
        assertEquals(4, run.maxParallel)
        assertEquals(4, run.dispatchCount)
        assertEquals(tasks.map { it.id }, run.tasks.map { it.id })
        assertTrue(run.tasks.all { it.status == TeamTaskStatus.RUNNING && it.activeSessionId != null })
        val spawned = events.filter { it.type == SubAgentEventType.SPAWNED }
        assertEquals(4, spawned.size)
        assertEquals(run.dispatchedSessionIds.toSet(), spawned.map { it.subSessionId }.toSet())
        assertTrue(spawned.all { it.parentSessionId == run.coordinatorSessionId })
        assertTrue(spawned.all { fixture.storedSessions[it.subSessionId]?.subagentType == "team-worker" })
        assertFalse(spawned.any { it.subSessionId == run.coordinatorSessionId })
        assertEquals(run.dispatchedSessionIds.toSet(), fixture.bus.activeSubSessionIds.value)
        assertEquals(4, fixture.bus.activeCount)
        assertEquals(run, fixture.records.value.single())
        assertEquals(setOf(ROOT), fixture.enabledSessions)
    }

    @Test
    fun ordinaryWorkspaceSubagentDoesNotBlockImmediateTeamDispatch() = runTest {
        val fixture = Fixture()
        val ordinary = "ordinary-subagent"
        fixture.storedSessions[ordinary] = fixture.storedSessions.getValue(ROOT).copy(
            id = ordinary,
            parentId = ROOT,
            subagentType = "subagent"
        )
        assertTrue(fixture.bus.tryActivateSession(ordinary))

        val run = fixture.runtime.start(context(), GOAL, modules())

        assertEquals(4, run.dispatchCount)
        assertEquals(5, fixture.bus.activeCount)
        assertTrue(run.tasks.all { it.activeSessionId != null })
        fixture.bus.release(ordinary)
        run.dispatchedSessionIds.forEach { fixture.bus.release(it) }
    }

    @Test
    fun absentTasksRetainCoordinatorPlanning() = runTest {
        val fixture = Fixture()
        val events = observe(fixture.bus)

        val run = fixture.runtime.start(context(), GOAL)

        assertEquals(TeamStatus.RUNNING, run.status)
        assertTrue(run.tasks.isEmpty())
        assertEquals(0, run.dispatchCount)
        val spawned = events.filter { it.type == SubAgentEventType.SPAWNED }.single()
        assertEquals(run.coordinatorSessionId, spawned.subSessionId)
        assertEquals(ROOT, spawned.parentSessionId)
        assertEquals("team-coordinator", fixture.storedSessions[spawned.subSessionId]?.subagentType)
        assertTrue(spawned.notificationQueued)
        assertTrue(spawned.detail.isEmpty())
        assertTrue(fixture.notifications.peek(run.coordinatorSessionId).single().message.orEmpty().contains("team(action=plan)"))
        assertEquals(setOf(run.coordinatorSessionId), fixture.bus.activeSubSessionIds.value)
        assertEquals(1, fixture.bus.activeCount)
        assertEquals(run, fixture.records.value.single())
    }

    @Test
    fun missingDependencyIsRejectedBeforePersistence() = runTest {
        assertRejectedBeforePersistence(
            listOf(module("one").copy(dependencies = listOf("missing"))),
            "Missing dependency"
        )
    }

    @Test
    fun cyclicDagIsRejectedBeforePersistence() = runTest {
        assertRejectedBeforePersistence(
            listOf(
                module("one").copy(dependencies = listOf("two")),
                module("two").copy(dependencies = listOf("one"))
            ),
            "cycle"
        )
    }

    @Test
    fun pairedModeValidatesOriginalIdsBeforeCombiningModules() = runTest {
        assertRejectedBeforePersistence(
            listOf(module("one"), module("two"), module("one"), module("four")),
            "Duplicate task id",
            TeamDispatchMode.PAIRED_TWO
        )
    }

    @Test
    fun invalidWriteScopeIsRejectedBeforePersistence() = runTest {
        assertRejectedBeforePersistence(
            listOf(module("one").copy(writePaths = listOf("../outside"))),
            "Parent traversal"
        )
    }

    @Test
    fun fullSlotPoolQueuesSavedTasksWithoutClaimingExecution() = runTest {
        val fixture = Fixture()
        val events = observe(fixture.bus)
        assertTrue(fixture.bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))

        val run = fixture.runtime.start(context(), GOAL, modules())

        assertEquals(TeamStatus.RUNNING, run.status)
        assertEquals(0, run.dispatchCount)
        assertTrue(run.dispatchedSessionIds.isEmpty())
        assertEquals(4, run.tasks.size)
        assertTrue(run.tasks.all { it.status == TeamTaskStatus.PENDING && it.activeSessionId == null })
        assertTrue(events.none { it.type == SubAgentEventType.SPAWNED })
        assertTrue(events.any { it.type == SubAgentEventType.MESSAGE_FROM_SUB && it.detail.contains("queued") })
        assertTrue(fixture.bus.activeSubSessionIds.value.isEmpty())
        assertEquals(SubAgentEventBus.MAX_RUNNING, fixture.bus.activeCount)
        assertEquals(listOf("team-coordinator"), fixture.storedSessions.values.filter { it.parentId != null }.map { it.subagentType })
        assertEquals(run, fixture.records.value.single())
    }

    @Test
    fun differentProjectsDispatchWritableWorkersFromBothTeamsImmediately() = runTest {
        val fixture = Fixture()
        fixture.addRoot(OTHER_ROOT, TeamDispatchMode.PAIRED_TWO)
        val events = observe(fixture.bus)
        val direct = fixture.runtime.start(context(), GOAL,
            modules().map { it.copy(writePaths = listOf("31_RevSearch/${it.id}"), fileToolsOnly = true) })
        val paired = fixture.runtime.start(context(OTHER_ROOT), GOAL,
            modules().map { it.copy(writePaths = listOf("超能战队_work/${it.id}"), fileToolsOnly = true) })

        assertEquals(4, direct.dispatchCount)
        assertEquals(2, paired.dispatchCount)
        assertEquals(6, fixture.bus.activeCount)
        assertTrue(paired.tasks.all { it.status == TeamTaskStatus.RUNNING && it.attempt == 1 })
        assertEquals(2, events.count { it.type == SubAgentEventType.SPAWNED && it.parentSessionId == paired.coordinatorSessionId })
        assertTrue(fixture.runtime.waitingTasks(paired).isEmpty())
    }

    @Test
    fun conflictingTeamNamesItsBlockerAndStartsWhenThatTeamStops() = runTest {
        val fixture = Fixture()
        fixture.addRoot(OTHER_ROOT, TeamDispatchMode.DIRECT_FOUR)
        fixture.runtime.attachCancellation { sessionId ->
            fixture.bus.release(sessionId)
            fixture.runtime.onSessionFinished(sessionId, success = false, stopped = true,
                detail = "Stopped for regression test", startupFailure = true)
        }
        val tasks = modules().take(1).map { it.copy(fileToolsOnly = true) }
        val direct = fixture.runtime.start(context(), GOAL, tasks)
        val queued = fixture.runtime.start(context(OTHER_ROOT), GOAL, tasks)
        assertEquals(0, queued.dispatchCount)
        assertEquals(0, queued.tasks.single().attempt)
        val wait = fixture.runtime.waitingTasks(queued).single()
        assertEquals("other_team_scope", wait.reason)
        assertEquals(direct.id, wait.blockingTeamId)
        assertEquals(ROOT, wait.blockingRootSessionId)
        assertEquals("module-1", wait.blockingTaskId)

        fixture.runtime.stop(direct.id)
        val resumed = fixture.records.value.single { it.id == queued.id }
        assertEquals(TeamStatus.RUNNING, resumed.status)
        assertEquals(1, resumed.dispatchCount)
        assertEquals(TeamTaskStatus.RUNNING, resumed.tasks.single().status)
        assertTrue(fixture.runtime.waitingTasks(resumed).isEmpty())
    }

    @Test
    fun differentSessionsConstructTheirSelectedModesAndShareTheGlobalSlotPool() = runTest {
        val fixture = Fixture()
        fixture.addRoot(OTHER_ROOT, TeamDispatchMode.PAIRED_TWO)
        val events = observe(fixture.bus)
        val tasks = modules().map { it.copy(writePaths = emptyList(), readOnly = true) }

        val direct = fixture.runtime.start(context(), GOAL, tasks)
        val paired = fixture.runtime.start(context(OTHER_ROOT), GOAL, tasks)

        assertEquals(TeamDispatchMode.DIRECT_FOUR, direct.dispatchMode)
        assertEquals(TeamDispatchMode.PAIRED_TWO, paired.dispatchMode)
        assertEquals(4, direct.maxParallel)
        assertEquals(2, paired.maxParallel)
        assertEquals(listOf("module-1", "module-2", "module-3", "module-4"), direct.tasks.map { it.id })
        assertEquals(listOf("module-1", "module-3"), paired.tasks.map { it.id })
        assertTrue(paired.tasks[0].prompt.contains("Module module-1:"))
        assertTrue(paired.tasks[0].prompt.contains("Module module-2:"))
        assertTrue(paired.tasks[1].prompt.contains("Module module-3:"))
        assertTrue(paired.tasks[1].prompt.contains("Module module-4:"))
        assertEquals(4, direct.dispatchCount)
        assertEquals(2, paired.dispatchCount)
        assertEquals(4, events.count { it.type == SubAgentEventType.SPAWNED && it.parentSessionId == direct.coordinatorSessionId })
        assertEquals(2, events.count { it.type == SubAgentEventType.SPAWNED && it.parentSessionId == paired.coordinatorSessionId })
        assertEquals(6, fixture.bus.activeCount)
    }

    @Test
    fun resumeKeepsTheCreatedTeamSnapshotAfterSessionSelectionsChange() = runTest {
        val fixture = Fixture()
        fixture.runtime.attachCancellation { fixture.bus.release(it) }
        val started = fixture.runtime.start(context(), GOAL)
        assertEquals(TeamDispatchMode.DIRECT_FOUR, started.dispatchMode)
        assertEquals(1, fixture.bus.activeCount)

        fixture.runtime.pause(started.id)
        assertEquals(TeamStatus.PAUSED, fixture.records.value.single().status)
        assertEquals(0, fixture.bus.activeCount)
        fixture.sessionModes[ROOT] = TeamDispatchMode.PAIRED_TWO
        fixture.addRoot(OTHER_ROOT, TeamDispatchMode.DIRECT_FOUR)

        val resumed = fixture.runtime.resume(started.id)

        assertEquals(TeamStatus.RUNNING, resumed.status)
        assertEquals(TeamDispatchMode.DIRECT_FOUR, resumed.dispatchMode)
        assertEquals(4, resumed.maxParallel)
        assertEquals(started.coordinatorSessionId, resumed.coordinatorSessionId)
        assertEquals(TeamDispatchMode.PAIRED_TWO, fixture.sessionModes[ROOT])
        assertEquals(1, fixture.bus.activeCount)
    }

    @Test
    fun configuredModelsAndConcurrencyAreSnapshottedAtStart() = runTest {
        val fixture = Fixture()
        val selected = TeamCustomization(3, "sn-glm-5-3-flash", "sn-glm-5-3", "sn-glm-5-3-flash")
        fixture.sessionCustomizations[ROOT] = selected
        val run = fixture.runtime.start(context(), GOAL, modules())
        assertEquals(selected, run.customization)
        assertEquals(3, run.maxParallel)
        assertEquals(3, run.tasks.count { it.activeSessionId != null })
        assertEquals("sn-glm-5-3-flash", fixture.storedSessions.getValue(run.coordinatorSessionId).model)
        assertTrue(run.tasks.filter { it.activeSessionId != null }.all { fixture.storedSessions.getValue(it.activeSessionId!!).model == "sn-glm-5-3" })
        fixture.sessionCustomizations[ROOT] = TeamCustomization(workerParallelism = 1)
        assertEquals(selected, fixture.records.value.single { it.id == run.id }.customization)
        assertEquals(3, fixture.records.value.single { it.id == run.id }.maxParallel)
    }

    @Test
    fun removedConfiguredModelFailsBeforeCreatingSessions() = runTest {
        val fixture = Fixture()
        fixture.sessionCustomizations[ROOT] = TeamCustomization(workerModel = "no-longer-configured")
        try {
            fixture.runtime.start(context(), GOAL, modules())
            fail("The selected model must be validated before reserving a slot")
        } catch (_: IllegalArgumentException) { }
        assertEquals(0, fixture.bus.activeCount)
        assertTrue(fixture.records.value.isEmpty())
    }

    @Test
    fun pairedModeCombinesFourModulesIntoTwoWorkers() = runTest {
        val fixture = Fixture(TeamDispatchMode.PAIRED_TWO)
        val events = observe(fixture.bus)
        val tasks = modules()

        val run = fixture.runtime.start(context(), GOAL, tasks)

        assertEquals(TeamStatus.RUNNING, run.status)
        assertEquals(TeamDispatchMode.PAIRED_TWO, run.dispatchMode)
        assertEquals(2, run.maxParallel)
        assertEquals(2, run.dispatchCount)
        assertEquals(2, run.tasks.size)
        assertTrue(run.tasks.all { it.status == TeamTaskStatus.RUNNING && it.activeSessionId != null })
        assertEquals(tasks.flatMap { it.writePaths }.toSet(), run.tasks.flatMap { it.writePaths }.toSet())
        for (task in tasks) {
            val assignment = run.tasks.single { task.writePaths.single() in it.writePaths }
            assertTrue(assignment.prompt.contains(task.id))
            assertTrue(assignment.prompt.contains(task.prompt))
        }
        assertTrue(run.tasks.all { it.writePaths.size == 2 && !it.readOnly })
        val spawned = events.filter { it.type == SubAgentEventType.SPAWNED }
        assertEquals(2, spawned.size)
        assertTrue(spawned.all { it.parentSessionId == run.coordinatorSessionId })
        assertTrue(spawned.all { fixture.storedSessions[it.subSessionId]?.subagentType == "team-worker" })
        assertFalse(spawned.any { it.subSessionId == run.coordinatorSessionId })
        assertEquals(run.dispatchedSessionIds.toSet(), fixture.bus.activeSubSessionIds.value)
        assertEquals(2, fixture.bus.activeCount)
        assertEquals(run, fixture.records.value.single())
    }

    @Test
    fun failedTaskCanReworkWhileIndependentWorkersContinue() = runTest {
        val fixture = Fixture()
        observe(fixture.bus)
        val started = fixture.runtime.start(context(), GOAL, modules())
        val target = started.tasks.first()
        val oldSession = requireNotNull(target.activeSessionId)
        fixture.records.value = listOf(TeamTransitions.finish(started, oldSession, "failed check", false))
        fixture.bus.release(oldSession)

        val reworked = fixture.runtime.rework(started.id, started.coordinatorSessionId, target.id, "Fix failing check")

        assertEquals(TeamStatus.RUNNING, reworked.status)
        assertEquals(2, reworked.tasks.first().attempt)
        assertEquals(TeamTaskStatus.RUNNING, reworked.tasks.first().status)
        assertEquals(started.tasks.drop(1), reworked.tasks.drop(1))
        assertEquals(4, fixture.bus.activeCount)
    }

    @Test
    fun finishedTaskCanBeAcceptedWhileIndependentWorkersContinue() = runTest {
        val fixture = Fixture()
        observe(fixture.bus)
        val started = fixture.runtime.start(context(), GOAL, modules())
        val target = started.tasks.first()
        val oldSession = requireNotNull(target.activeSessionId)
        fixture.records.value = listOf(TeamTransitions.finish(started, oldSession, "verified output", true, "task-v1:abc"))
        fixture.bus.release(oldSession)
        coEvery { fixture.fingerprints.captureTask(any(), any(), any()) } returns "task-v1:abc"

        val accepted = fixture.runtime.decide(started.id, started.coordinatorSessionId, target.id, true, "Checks passed", "exit=0", "task-v1:abc")

        assertEquals(TeamTaskStatus.ACCEPTED, accepted.tasks.first().status)
        assertEquals(started.tasks.drop(1), accepted.tasks.drop(1))
        // start() captures one full-workspace baseline; accepting the task must add only its scoped check.
        coVerify(exactly = 1) { fixture.fingerprints.capture(any()) }
        coVerify(exactly = 1) { fixture.fingerprints.captureTask(any(), match { it.id == target.id }, "task-v1:abc") }
    }

    @Test
    fun acceptingTheLastTaskStartsFinalReviewWithoutACoordinatorTurn() = runTest {
        val fixture = Fixture()
        observe(fixture.bus)
        val started = fixture.runtime.start(context(), GOAL, modules().take(1))
        val task = started.tasks.single()
        val worker = requireNotNull(task.activeSessionId)
        fixture.records.value = listOf(TeamTransitions.finish(started, worker, "verified output", true, "task-v1:abc"))
        fixture.bus.release(worker)
        coEvery { fixture.fingerprints.captureTask(any(), any(), any()) } returns "task-v1:abc"

        val accepted = fixture.runtime.decide(started.id, started.coordinatorSessionId, task.id, true, "Checks passed", "exit=0", "task-v1:abc")

        assertEquals(TeamTaskStatus.ACCEPTED, accepted.tasks.single().status)
        assertTrue(accepted.finalReviewActive)
        assertTrue(accepted.finalReviewSessionId != null)
        assertFalse(accepted.finalReviewQueued)
        assertEquals(1, fixture.bus.activeCount)
    }

    @Test
    fun overBudgetWorkerGetsATurnBudgetNudgeOncePerLevel() = runTest {
        val fixture = Fixture()
        val started = fixture.runtime.start(context(), GOAL, modules().take(1))
        val worker = requireNotNull(started.tasks.single().activeSessionId)
        coEvery { fixture.messages.countAssistantMessages(worker) } returns 20

        fixture.runtime.onSlotsAvailable()

        val nudges = fixture.notifications.peek(worker)
        assertEquals(1, nudges.size)
        assertTrue(nudges.single().message.orEmpty().contains("turn budget"))
        fixture.runtime.onSlotsAvailable()
        assertEquals(1, fixture.notifications.peek(worker).size)
    }

    @Test
    fun changedTaskArtifactCannotBeAcceptedAfterItsWorkerReleasesTheLease() = runTest {
        val fixture = Fixture()
        val started = fixture.runtime.start(context(), GOAL, modules().take(1))
        val task = started.tasks.single()
        val worker = requireNotNull(task.activeSessionId)
        val delivered = TeamTransitions.finish(started, worker, "Verified output", true, "task-v1:original")
        fixture.records.value = listOf(delivered)
        fixture.bus.release(worker)
        assertEquals(TeamTaskStatus.AWAITING_REVIEW, delivered.tasks.single().status)
        assertFalse(TeamWorkspaceConcurrency.conflicts(module("next").copy(writePaths = task.writePaths), delivered))
        coEvery { fixture.fingerprints.captureTask(delivered, delivered.tasks.single(), "task-v1:original") } returns "task-v1:changed"

        try {
            fixture.runtime.decide(started.id, started.coordinatorSessionId, task.id, true, "Checks passed", "exit=0", "task-v1:original")
            fail("A changed artifact must be inspected again before acceptance")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("Task outputs or dependencies changed"))
        }

        assertEquals(delivered, fixture.records.value.single())
        assertEquals(0, fixture.bus.activeCount)
        coVerify(exactly = 1) {
            fixture.fingerprints.captureTask(delivered, delivered.tasks.single(), "task-v1:original")
        }
    }

    @Test
    fun queuedWakePreventsPausingBeforeTheEventConsumerRuns() = runTest {
        val fixture = Fixture()
        fixture.runtime.attachCancellation { }
        val started = fixture.runtime.start(context(), GOAL, modules())
        val finished = finishWorkers(fixture, started)

        fixture.runtime.deliverCoordinatorWake(started.id, listOf("All worker outputs are ready"))
        assertEquals(1, fixture.notifications.pendingCount(started.coordinatorSessionId))
        fixture.bus.release(started.coordinatorSessionId)
        fixture.runtime.onSessionFinished(started.coordinatorSessionId, true, false)
        assertEquals(TeamStatus.RUNNING, fixture.records.value.single().status)

        fixture.notifications.ack(started.coordinatorSessionId, fixture.notifications.peek(started.coordinatorSessionId).map { it.seq })
        fixture.runtime.onSessionFinished(started.coordinatorSessionId, true, false)
        assertEquals(TeamStatus.PAUSED, fixture.records.value.single().status)
        assertEquals(finished.tasks, fixture.records.value.single().tasks)
    }

    @Test
    fun notificationDrivenCoordinatorRestartRetainsTheNextWorkerWake() = runTest {
        val fixture = Fixture()
        val events = observe(fixture.bus)
        val started = fixture.runtime.start(context(), GOAL, modules())
        finishWorkers(fixture, started)
        val coordinator = started.coordinatorSessionId
        fixture.runtime.deliverCoordinatorWake(started.id, listOf("First worker result"))
        fixture.bus.release(coordinator)
        fixture.runtime.onSessionFinished(coordinator, true, false)

        assertTrue(fixture.bus.tryActivateSession(coordinator))
        fixture.notifications.ack(coordinator, fixture.notifications.peek(coordinator).map { it.seq })
        fixture.runtime.deliverCoordinatorWake(started.id, listOf("Second worker result"))
        val inbox = fixture.notifications.peek(coordinator)
        assertEquals(1, inbox.size)
        assertTrue(inbox.single().message.orEmpty().contains("Second worker result"))
        val signals = events.filter { it.subSessionId == coordinator }
        assertEquals(listOf(SubAgentEventType.SPAWNED, SubAgentEventType.MESSAGE_FROM_PARENT), signals.map { it.type })
        assertTrue(signals.all { it.notificationQueued && it.detail.isEmpty() })
        fixture.bus.release(coordinator)
        fixture.runtime.onSessionFinished(coordinator, true, false)
        assertEquals(TeamStatus.RUNNING, fixture.records.value.single().status)
    }

    @Test
    fun pendingNotificationsNeverResurrectAStoppedTeam() = runTest {
        val fixture = Fixture()
        val started = fixture.runtime.start(context(), GOAL, modules())
        fixture.runtime.deliverCoordinatorWake(started.id, listOf("Queued result"))
        val stopped = TeamTransitions.stop(fixture.records.value.single(), "User stopped")
        fixture.records.value = listOf(stopped)

        fixture.runtime.onSessionFinished(started.coordinatorSessionId, true, false)

        assertEquals(stopped, fixture.records.value.single())
    }

    private fun finishWorkers(fixture: Fixture, started: TeamRun): TeamRun {
        val finished = started.tasks.fold(started) { run, task ->
            val session = requireNotNull(task.activeSessionId)
            fixture.bus.release(session)
            TeamTransitions.finish(run, session, "Verified worker output", true, "task-v1:test")
        }
        fixture.records.value = listOf(finished)
        return finished
    }

    @Test
    fun asynchronousWakeFailurePausesInsteadOfLeavingAnUnownedRunningTeam() = runTest {
        val fixture = Fixture()
        observe(fixture.bus)
        fixture.runtime.attachCancellation { }
        val started = fixture.runtime.start(context(), GOAL, modules())
        coEvery { fixture.repository.get(started.id) } throws IllegalStateException("wake lookup failed")

        fixture.runtime.deliverCoordinatorWake(started.id, listOf("Task one finished"))

        val saved = fixture.records.value.single()
        assertEquals(TeamStatus.PAUSED, saved.status)
        assertTrue(saved.events.last().reason.contains("wake lookup failed"))
    }

    @Test
    fun cancelledWakePropagatesWithoutChangingTheRun() = runTest {
        val fixture = Fixture()
        observe(fixture.bus)
        val started = fixture.runtime.start(context(), GOAL, modules())
        coEvery { fixture.repository.get(started.id) } throws kotlinx.coroutines.CancellationException("cancelled")
        try {
            fixture.runtime.deliverCoordinatorWake(started.id, listOf("Task finished"))
            fail("Cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(started, fixture.records.value.single())
        }
    }

    @Test
    fun delayedWakeDoesNotRestartAStoppedTeam() = runTest {
        val fixture = Fixture()
        val events = observe(fixture.bus)
        val started = fixture.runtime.start(context(), GOAL, modules())
        val stopped = TeamTransitions.stop(started, "User stopped")
        fixture.records.value = listOf(stopped)
        val before = events.size

        fixture.runtime.deliverCoordinatorWake(started.id, listOf("Late worker completion"))

        assertEquals(stopped, fixture.records.value.single())
        assertEquals(before, events.size)
    }

    private suspend fun TestScope.assertRejectedBeforePersistence(
        tasks: List<TeamTask>,
        expectedReason: String,
        mode: TeamDispatchMode = TeamDispatchMode.DIRECT_FOUR
    ) {
        val fixture = Fixture(mode)
        val events = observe(fixture.bus)
        try {
            fixture.runtime.start(context(), GOAL, tasks)
            fail("Invalid initial tasks must be rejected")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty(), error.message.orEmpty().contains(expectedReason))
        }
        coVerify(exactly = 0) { fixture.repository.save(any()) }
        coVerify(exactly = 0) { fixture.repository.update(any(), any()) }
        coVerify(exactly = 0) { fixture.sessions.upsertSession(any()) }
        assertTrue(fixture.records.value.isEmpty())
        assertTrue(fixture.enabledSessions.isEmpty())
        assertEquals(setOf(ROOT), fixture.storedSessions.keys)
        assertTrue(events.isEmpty())
        assertEquals(0, fixture.bus.activeCount)
    }

    private fun TestScope.observe(bus: SubAgentEventBus): MutableList<SubAgentEvent> {
        val events = mutableListOf<SubAgentEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            bus.events.collect { events += it }
        }
        return events
    }

    internal class Fixture(mode: TeamDispatchMode = TeamDispatchMode.DIRECT_FOUR) {
        val records = MutableStateFlow<List<TeamRun>>(emptyList())
        val repository = mockk<TeamRepository>()
        val sessions = mockk<SessionUseCase>()
        val messages = mockk<AgentMessageDao>()
        val bus = SubAgentEventBus()
        val notifications = AgentNotificationCenter()
        val fingerprints = mockk<TeamArtifactFingerprint>()
        val storedSessions = mutableMapOf(
            ROOT to ChatSessionEntity(
                id = ROOT, title = "Main", createdAt = 1L, updatedAt = 1L,
                workspacePath = WORKSPACE, backendInstanceId = BACKEND,
                providerId = TeamExecutionPolicy.PROVIDER_ID, model = "root-model"
            )
        )
        val sessionModes = mutableMapOf(ROOT to mode)
        val sessionCustomizations = mutableMapOf<String, TeamCustomization>()
        val enabledSessions = mutableSetOf<String>()
        private var nextSession = 0
        val runtime: TeamRuntime

        fun addRoot(sessionId: String, mode: TeamDispatchMode) {
            sessionModes[sessionId] = mode
            storedSessions[sessionId] = storedSessions.getValue(ROOT).copy(id = sessionId)
        }

        init {
            every { repository.runs } returns records
            coEvery { repository.initialize() } returns Unit
            coEvery { repository.get(any()) } coAnswers {
                val id = firstArg<String>()
                records.value.firstOrNull { it.id == id }
            }
            coEvery { repository.save(any()) } coAnswers {
                firstArg<TeamRun>().also { run ->
                    TeamTransitions.validate(run)
                    check(records.value.none { it.id == run.id })
                    records.value = records.value + run
                }
            }
            coEvery { repository.update(any(), any()) } coAnswers {
                val id = firstArg<String>()
                val previous = records.value.single { it.id == id }
                val updated = secondArg<(TeamRun) -> TeamRun>()(previous)
                TeamTransitions.validate(updated)
                records.value = records.value.map { if (it.id == id) updated else it }
                updated
            }
            coEvery { sessions.getSessionById(any()) } coAnswers { storedSessions[firstArg<String>()] }
            coEvery { sessions.upsertSession(any()) } coAnswers {
                val session = firstArg<ChatSessionEntity>()
                storedSessions[session.id] = session
                Unit
            }
            every {
                sessions.newSubSessionEntity(any(), any(), any(), any(), any(), any(), any(), any())
            } answers {
                val parent = thirdArg<ChatSessionEntity>()
                ChatSessionEntity(
                    id = "child-${++nextSession}", title = firstArg(),
                    createdAt = 1L, updatedAt = 1L,
                    workspacePath = parent.workspacePath, backendInstanceId = parent.backendInstanceId,
                    parentId = secondArg(), subagentType = arg(3), providerId = arg(4), model = arg(5),
                    mode = arg<AgentMode?>(7)?.name ?: parent.mode
                )
            }
            val providers = mockk<AIProviderRepository>()
            coEvery { providers.getProviderById(TeamExecutionPolicy.PROVIDER_ID) } returns mockk {
                every { isEnabled } returns true
                every { models } returns listOf("sn-glm-5-3-flash", "sn-glm-5-3")
            }
            val fileAccessProvider = mockk<com.aicode.feature.workspace.domain.FileAccessProvider>()
            every { fileAccessProvider.toDisplayPath(any()) } answers { firstArg() }
            val backends = mockk<ExecutionBackendRegistry>()
            every { backends.currentBackend() } returns mockk {
                every { instanceId } returns BACKEND
                every { fileAccess } returns fileAccessProvider
            }
            coEvery { fingerprints.capture(any()) } returns "artifact-version"
            coEvery { messages.countAssistantMessages(any()) } returns 0
            coEvery { messages.getMessagesBySessionOnce(any()) } returns emptyList()
            val workspaces = mockk<WorkspaceRepository>()
            every { workspaces.currentPath() } returns WORKSPACE
            val preferences = mockk<TeamDispatchPreferences>()
            every { preferences.teamEnabled(any()) } answers { firstArg<String?>()?.let { it in enabledSessions } == true }
            every { preferences.setTeamEnabled(any(), any()) } answers {
                if (secondArg<Boolean>()) enabledSessions.add(firstArg<String>()) else enabledSessions.remove(firstArg<String>())
                Unit
            }
            every { preferences.customization(any()) } answers { sessionCustomizations[firstArg()] ?: TeamCustomization() }
            every { preferences.mode(any()) } answers {
                sessionModes[firstArg()] ?: TeamDispatchMode.DIRECT_FOUR
            }
            runtime = TeamRuntime(
                repository = repository, sessions = sessions, messages = messages, providers = providers,
                bus = bus, backends = backends, fingerprints = fingerprints,
                workspaces = workspaces, dispatchPreferences = preferences, notifications = notifications,
                fileVersions = com.aicode.feature.agent.domain.tool.FileVersionRegistry()
            )
        }
    }

    internal fun context(sessionId: String = ROOT) = AgentContext(
        currentFile = null, selectedCode = null, projectRoot = WORKSPACE, language = null,
        sessionId = sessionId, mode = AgentMode.BUILD,
        teamPolicy = TeamExecutionPolicy(enabled = true, maxParallel = 6),
        teamProviderId = TeamExecutionPolicy.PROVIDER_ID, teamModel = "root-model"
    )

    internal fun modules() = (1..4).map { module("module-$it") }

    internal fun module(id: String) = TeamTask(
        id = id, title = "Implement $id", prompt = "Implement $id and verify its acceptance criteria",
        writePaths = listOf("src/$id"), readOnly = false
    )

    internal companion object {
        const val ROOT = "main-session"
        const val OTHER_ROOT = "other-main-session"
        const val WORKSPACE = "/workspace/project"
        const val BACKEND = "test-backend"
        const val GOAL = "Implement four independent modules"
    }
}
