package com.aicode.feature.agent.domain.team

import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMode
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventBus
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/** Persist first, dispatch second. LLMs propose/decide; only this runtime changes execution state. */
@Singleton
class TeamRuntime @Inject constructor(
    private val repository: TeamRepository,
    private val sessions: SessionUseCase,
    private val messages: AgentMessageDao,
    private val providers: AIProviderRepository,
    private val bus: SubAgentEventBus,
    private val backends: ExecutionBackendRegistry,
    private val fingerprints: TeamArtifactFingerprint,
    private val workspaces: WorkspaceRepository,
    private val dispatchPreferences: TeamDispatchPreferences,
    private val notifications: AgentNotificationCenter
) {
    private val mutation = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val coordinatorWakes = TeamCoordinatorWakeQueue(cleanupScope, deliver = ::deliverCoordinatorWake)

    internal suspend fun deliverCoordinatorWake(runId: String, reasons: List<String>) = mutation.withLock {
        try {
            val current = repository.get(runId)
            if (current?.status == TeamStatus.RUNNING) {
                wakeCoordinator(current, TeamCoordinatorDigest.build(current, reasons))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val paused = repository.update(runId) { current ->
                if (current.status == TeamStatus.RUNNING) {
                    TeamTransitions.pause(current, "Coordinator wake failed: ${error.message.orEmpty()}")
                } else current
            }
            if (paused.status == TeamStatus.PAUSED) {
                queueCleanup(paused)
                notifyRoot(paused, "Team paused because its coordinator could not be woken: ${error.message.orEmpty()}")
            }
        }
    }
    private val closing = ConcurrentHashMap<String, AtomicInteger>()
    private fun beginCleanup(id: String) { closing.compute(id) { _, count -> (count ?: AtomicInteger()).also { it.incrementAndGet() } } }
    private fun endCleanup(id: String) { closing.computeIfPresent(id) { _, count -> if (count.decrementAndGet() == 0) null else count } }
    private fun queueCleanup(run: TeamRun) {
        beginCleanup(run.id)
        cleanupScope.launch { try { stopChildren(run) } finally { endCleanup(run.id) } }
    }
    private var cancelAndJoin: (suspend (String) -> Unit)? = null
    private var liveSessions: (() -> Set<String>)? = null
    private var slotDiagnostics: ((String) -> Unit)? = null
    fun attachSlotDiagnostics(report: (String) -> Unit) { slotDiagnostics = report }
    private val observingSlots = AtomicBoolean(false)
    val runs get() = repository.runs

    fun attachLiveSessions(snapshot: () -> Set<String>) { liveSessions = snapshot }

    private fun observeSlots() {
        if (observingSlots.compareAndSet(false, true)) cleanupScope.launch {
            bus.slotRevision.collect {
                try { onSlotsAvailable() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { com.aicode.core.util.FileLogger.e("TeamRuntime", "Slot reconciliation failed", error) }
            }
        }
    }

    internal suspend fun onSlotsAvailable() = mutation.withLock {
        pumpWaitingRunsLocked("")
    }

    fun attachCancellation(cancel: suspend (String) -> Unit) { cancelAndJoin = cancel }
    suspend fun initialize() { repository.initialize(); observeSlots() }
    fun owningRun(sessionId: String): TeamRun? = runs.value.firstOrNull { run ->
        sessionId == run.rootSessionId || sessionId == run.coordinatorSessionId ||
            sessionId in run.dispatchedSessionIds || sessionId == run.finalReviewSessionId
    }
    private fun activeRun(sessionId: String): TeamRun? = runs.value.firstOrNull { run ->
        run.status != TeamStatus.COMPLETED && run.status != TeamStatus.STOPPED &&
            (sessionId == run.rootSessionId || sessionId == run.coordinatorSessionId || sessionId in run.dispatchedSessionIds)
    }
    fun canWake(sessionId: String): Boolean = TeamSessionPolicy.canWake(owningRun(sessionId), sessionId)
    fun waitingTasks(run: TeamRun): List<TeamTaskWait> =
        TeamSchedulingState.waitingTasks(run, runs.value, capacityFull = bus.isFull)
    fun isTeamChild(sessionId: String): Boolean = runs.value.any {
        sessionId == it.coordinatorSessionId || sessionId in it.dispatchedSessionIds || sessionId == it.finalReviewSessionId
    }

    suspend fun start(context: AgentContext, goal: String, initialTasks: List<TeamTask> = emptyList()): TeamRun = mutation.withLock {
        repository.initialize()
        liveSessions?.let {
            val reclaimed = bus.pruneOrphanedSessions(it())
            if (reclaimed.isNotEmpty()) slotDiagnostics?.invoke("Reclaimed orphaned sub-agent slots: ${reclaimed.joinToString()} active=${bus.activeCount}")
        }
        require(context.mode != AgentMode.PLAN) { "Team execution is unavailable in PLAN mode" }
        val policy = context.teamPolicy ?: TeamExecutionPolicy()
        require(policy.enabled && context.teamProviderId == TeamExecutionPolicy.PROVIDER_ID) { "Enable Fast Team in the Raccoon plugin before starting a team" }
        val rootId = requireNotNull(context.sessionId)
        val root = requireNotNull(sessions.getSessionById(rootId))
        require(root.parentId == null) { "Only the main session can create a team" }
        require(runs.value.none { it.rootSessionId == rootId && holdsWorkspace(it) }) { "This session already has an unfinished team" }
        // Multiple independent Teams may be planned in the same workspace. Ordinary task
        // sub-agents are still rejected there because they have no declared write scope; Team
        // workers are admitted and the dispatch scheduler below serializes conflicting writes.
        for (id in bus.activeSubSessionIds.value) {
            val running = sessions.getSessionById(id) ?: continue
            val sameWorkspaceSession = running.workspacePath == root.workspacePath && running.backendInstanceId == root.backendInstanceId
            if (sameWorkspaceSession) {
                require(runs.value.any { existing -> existing.isTeamSession(id) && sameWorkspace(existing, context) }) {
                    "Wait for existing workspace sub-agents to finish before starting a team"
                }
            }
        }
        val backend = backends.currentBackend()
        require(context.projectRoot == workspaces.currentPath() && root.workspacePath == context.projectRoot) { "Select the main session's workspace before starting" }
        require(root.backendInstanceId.isNullOrBlank() || root.backendInstanceId == backend.instanceId) { "The main session belongs to another execution backend" }
        val selectedMode = dispatchPreferences.mode(rootId)
        val customization = dispatchPreferences.customization(rootId)
        val provider = requireNotNull(providers.getProviderById(requireNotNull(context.teamProviderId))) { "Team provider is unavailable" }
        require(provider.isEnabled) { "Team provider is disabled" }
        customization.validate(provider.models)
        val coordinator = newCoordinator(
            root, goal, context.teamProviderId, customization.coordinatorModel ?: context.teamModel, context.projectRoot, backend.instanceId
        )
        var run = TeamTransitions.create(
            id = UUID.randomUUID().toString(), rootSessionId = rootId, coordinatorSessionId = coordinator.id,
            goal = goal, providerId = requireNotNull(context.teamProviderId), model = context.teamModel, workspacePath = context.projectRoot,
            mode = context.mode.name, reviewMode = policy.reviewMode, maxParallel = customization.parallelism(selectedMode, policy.maxParallel), maxAttempts = policy.maxAttempts,
            maxDispatches = policy.maxDispatches, backendInstanceId = backend.instanceId
        ).copy(dispatchMode = selectedMode, customization = customization)
        // Validate original IDs, dependencies and write scopes before grouping; no partial runs.
        val checked = if (initialTasks.isEmpty()) null else TeamTransitions.addTasks(run, initialTasks)
        val assignments = checked?.let { TeamTaskGrouping.prepare(it.tasks, selectedMode) }.orEmpty()
        val planned = if (checked == null) null else TeamTransitions.addTasks(run, assignments)
        // Refuse unsupported/non-Git workspaces before launching an LLM or reserving a slot.
        fingerprints.capture(planned ?: run)
        sessions.upsertSession(coordinator)
        run = repository.save(run)
        try {
            if (planned == null) {
                wakeCoordinator(run, "Create a bounded task DAG for the user's goal using team(action=plan). Goal: $goal")
            } else {
                // B remains dormant until results need acceptance; A's plan starts C immediately.
                run = repository.update(run.id) { TeamTransitions.addTasks(it, assignments) }
                run = pumpLocked(run)
                if (run.status == TeamStatus.RUNNING && run.dispatchCount == 0) {
                    notifyRoot(run, "Team queued; tasks have not started. " + waitingTasks(run).joinToString("; ") {
                        "task=${it.taskId} reason=${it.reason} blockingTeam=${it.blockingTeamId.orEmpty()} blockingTask=${it.blockingTaskId.orEmpty()}"
                    })
                }
            }
        } catch (error: Exception) {
            repository.update(run.id) { TeamTransitions.pause(it, error.message.orEmpty()) }
            throw error
        }
        repository.get(run.id) ?: run
    }

    suspend fun addTasks(runId: String, caller: String, tasks: List<TeamTask>): TeamRun = mutation.withLock {
        val current = coordinator(runId, caller)
        val checked = TeamTransitions.addTasks(current, tasks)
        val assignments = if (current.tasks.isEmpty() && current.dispatchMode != null) {
            TeamTaskGrouping.prepare(checked.tasks, current.dispatchMode)
        } else tasks
        val run = repository.update(runId) { TeamTransitions.addTasks(it, assignments) }
        pumpLocked(run)
    }

    suspend fun decide(runId: String, caller: String, taskId: String, accept: Boolean, reason: String, evidence: String, version: String): TeamRun = mutation.withLock {
        val run = coordinator(runId, caller)
        val task = run.tasks.firstOrNull { it.id == taskId } ?: error("Unknown task")
        if (accept) {
            val reviewRejection = if (run.reviewMode == ReviewMode.PER_TASK) TeamReviewGate.rejection(task.reviewOutput) else null
            require(reviewRejection == null) { reviewRejection.orEmpty() }
            require(fingerprints.captureTask(run, task, task.artifactVersion) == version) { "Task outputs or dependencies changed after completion; inspect and accept the current version" }
        }
        val updated = pumpLocked(repository.update(runId) { TeamTransitions.decide(it, taskId, accept, reason, evidence, version) })
        pumpWaitingRunsLocked(runId)
        updated
    }

    suspend fun rework(runId: String, caller: String, taskId: String, reason: String): TeamRun = mutation.withLock {
        val run = coordinator(runId, caller)
        val affected = TeamTaskScope.affectedIds(run, taskId)
        require(run.tasks.none { it.id in affected && it.activeSessionId != null } && !run.finalReviewActive && !run.finalReviewNeedsConfirmation) {
            "Wait for this task and its dependent sessions to stop before rework; independent workers may continue"
        }
        val updated = pumpLocked(repository.update(runId) { TeamTransitions.rework(it, taskId, reason) })
        pumpWaitingRunsLocked(runId)
        updated
    }

    suspend fun finalReview(runId: String, caller: String): TeamRun = mutation.withLock {
        val run = coordinator(runId, caller)
        require(run.status == TeamStatus.RUNNING && run.tasks.isNotEmpty() && run.tasks.all { it.status == TeamTaskStatus.ACCEPTED }) { "All tasks must be accepted before final review" }
        require(run.tasks.none { it.activeSessionId != null }) { "Wait for all workers to stop" }
        val conflictingTeam = runs.value.firstOrNull { other ->
            other.id != run.id && sameWorkspace(other, run) && holdsWorkspace(other) &&
                TeamWorkspaceConcurrency.conflictsReadOnly(other)
        }
        require(conflictingTeam == null) { "Another team is still changing this workspace" }
        val version = fingerprints.capture(run)
        if (run.reviewMode == ReviewMode.NONE) {
            repository.update(run.id) { TeamTransitions.acceptFinalReview(it, version) }
        } else {
            val queued = repository.update(run.id) { TeamTransitions.queueFinalReview(it) }
            pumpLocked(queued)
        }
    }

    suspend fun complete(runId: String, caller: String, version: String, evidence: String): TeamRun = mutation.withLock {
        val run = coordinator(runId, caller)
        val finalReviewRejection = if (run.reviewMode == ReviewMode.NONE) null else TeamReviewGate.rejection(run.finalReviewOutput)
        require(finalReviewRejection == null) { finalReviewRejection.orEmpty() }
        require(fingerprints.capture(run) == version) { "Workspace changed after final review" }
        val completed = repository.update(runId) { TeamTransitions.complete(it, version, evidence) }
        notifyRoot(completed, "Team accepted the final artifact $version. Evidence: $evidence")
        pumpWaitingRunsLocked(runId)
        completed
    }

    /** Stop/join happens outside the mutation lock: every child finally reports its terminal state. */
    suspend fun pause(runId: String, reason: String = "Paused by the user"): TeamRun {
        val run = mutation.withLock {
            repository.update(runId) { current ->
                if (current.status == TeamStatus.PAUSED) current else TeamTransitions.pause(current, reason)
            }.also { beginCleanup(it.id) }
        }
        try { stopChildren(run) } finally { endCleanup(run.id) }
        return mutation.withLock {
            pumpWaitingRunsLocked(runId)
            requireNotNull(repository.get(runId))
        }
    }

    suspend fun stop(runId: String, reason: String = "Stopped by the user"): TeamRun {
        val run = mutation.withLock {
            repository.update(runId) { TeamTransitions.stop(it, reason) }.also { beginCleanup(it.id) }
        }
        try { stopChildren(run) } finally { endCleanup(run.id) }
        return mutation.withLock {
            pumpWaitingRunsLocked(runId)
            requireNotNull(repository.get(runId))
        }
    }

    private suspend fun stopChildren(run: TeamRun) {
        val cancel = requireNotNull(cancelAndJoin) { "Team runner is not attached" }
        val ids = run.tasks.mapNotNull { it.activeSessionId } + listOfNotNull(
            run.finalReviewSessionId.takeIf { run.finalReviewActive || run.finalReviewNeedsConfirmation }, run.coordinatorSessionId
        )
        withContext(NonCancellable) { ids.distinct().forEach { cancel(it) } }
    }

    suspend fun dismiss(runId: String) = mutation.withLock {
        val run = repository.get(runId) ?: return@withLock
        if (closing.containsKey(runId) || run.finalReviewActive || run.finalReviewNeedsConfirmation ||
            run.tasks.any { it.activeSessionId != null } ||
            (run.dispatchedSessionIds + run.coordinatorSessionId).any { it in bus.activeSubSessionIds.value }) {
            slotDiagnostics?.invoke("Dismiss deferred until stop cleanup finishes: team=$runId")
            return@withLock
        }
        try {
            repository.remove(runId)
        } catch (_: IllegalArgumentException) {
            // A concurrent state change may make the record non-terminal before removal.
        }
    }

    suspend fun resume(runId: String): TeamRun = mutation.withLock {
        val current = requireNotNull(repository.get(runId))
        liveSessions?.let {
            val reclaimed = bus.pruneOrphanedSessions(it())
            if (reclaimed.isNotEmpty()) slotDiagnostics?.invoke("Reclaimed orphaned sub-agent slots: ${reclaimed.joinToString()} active=${bus.activeCount}")
        }
        require(!closing.containsKey(runId)) { "Wait for team cancellation cleanup to finish" }
        require(current.backendInstanceId == backends.currentBackend().instanceId && current.workspacePath == workspaces.currentPath()) { "Switch back to the team's snapshotted backend and workspace before resuming" }
        require(current.coordinatorSessionId !in bus.activeSubSessionIds.value) { "Wait for B to finish stopping" }
        require(current.tasks.none { it.activeSessionId != null } && !current.finalReviewActive && !current.finalReviewNeedsConfirmation) { "Wait for cancellation confirmation" }
        fingerprints.capture(current)
        val existingCoordinator = sessions.getSessionById(current.coordinatorSessionId)
        val replacement = if (existingCoordinator == null ||
            (current.status == TeamStatus.STOPPED && current.coordinatorSessionId !in bus.activeSubSessionIds.value)) {
            val root = requireNotNull(sessions.getSessionById(current.rootSessionId)) { "The team's A session no longer exists" }
            newCoordinator(root, current.goal, current.providerId, current.customization.coordinatorModel ?: current.model, current.workspacePath, current.backendInstanceId)
                .also { sessions.upsertSession(it) }
        } else null
        val resumed = repository.update(runId) {
            TeamTransitions.resume(it, replacement?.id ?: it.coordinatorSessionId)
        }
        var run = pumpLocked(resumed)
        if (run.status == TeamStatus.RUNNING && needsCoordinator(run)) {
            wakeCoordinator(run, "The user explicitly resumed this team. Inspect team(action=read); review interrupted or blocked work before re-dispatching. Do not assume interrupted commands succeeded.")
            run = repository.get(runId) ?: run
        }
        run
    }

    suspend fun message(runId: String, caller: String, text: String): TeamRun = mutation.withLock {
        val run = requireNotNull(repository.get(runId))
        require(caller == run.rootSessionId && run.status == TeamStatus.RUNNING) { "Only A can steer a running team; resume a paused team explicitly" }
        require(text.isNotBlank())
        wakeCoordinator(run, "New direction from A; reconcile it with the existing DAG and rework affected tasks before accepting: $text")
        run
    }

    suspend fun onSessionFinished(sessionId: String, success: Boolean, stopped: Boolean, detail: String = "", startupFailure: Boolean = false) {
        mutation.withLock {
            val original = owningRun(sessionId)
            if (original == null) {
                // Ordinary task sessions share the same global slot pool. A Team that was
                // waiting only because that pool was full must be retried when one finishes.
                pumpWaitingRunsLocked("")
                return
            }
            if (sessionId == original.rootSessionId) return
            if (sessionId == original.coordinatorSessionId) {
                if (original.status == TeamStatus.RUNNING && (!success || (original.tasks.none { it.activeSessionId != null } && !original.finalReviewActive && !original.finalReviewQueued && !original.coordinatorWakePending && TeamTransitions.ready(original).isEmpty() && !coordinatorWakes.hasPending(original.id) && notifications.pendingCount(sessionId) == 0))) {
                    val paused = repository.update(original.id) { TeamTransitions.pause(it, detail.ifBlank { "Coordinator stopped without active work or final acceptance" }) }
                    queueCleanup(paused)
                    notifyRoot(paused, "Team paused: ${detail.ifBlank { "Coordinator needs a decision; inspect the team panel" }}")
                }
                // B itself owns a global sub-agent slot; releasing it may unblock a different
                // Team even when this coordinator has no remaining C work to report.
                pumpWaitingRunsLocked(original.id)
                return
            }
            val task = original.tasks.firstOrNull { it.activeSessionId == sessionId }
            val final = original.finalReviewSessionId == sessionId && (original.finalReviewActive || original.finalReviewNeedsConfirmation)
            if (task == null && !final) return
            val transcript = if (startupFailure) emptyList() else messages.getMessagesBySessionOnce(sessionId)
            val output = transcript.lastOrNull { it.role == "ASSISTANT" && it.content.isNotBlank() }?.content.orEmpty().take(32_000)
            val recordedEvidence = if (!startupFailure && task?.sessionId == sessionId) workerEvidence(sessionId) else ""
            var actualSuccess = success && !stopped && output.isNotBlank()
            var version = ""
            var failure = detail
            if (actualSuccess) {
                try {
                    val expected = if (final) original.finalReviewVersion else if (task?.reviewSessionId == sessionId) task.reviewVersion else null
                    version = if (final) fingerprints.capture(original) else fingerprints.captureTask(original, requireNotNull(task), expected)
                    if (expected != null && version != expected) { actualSuccess = false; failure = "Artifact changed while independent review was running" }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { actualSuccess = false; failure = error.message.orEmpty() }
            }
            var updated = repository.update(original.id) {
                if ((task?.status == TeamTaskStatus.BLOCKED) || (final && it.finalReviewNeedsConfirmation)) {
                    TeamTransitions.acknowledgeStopped(it, sessionId, failure.ifBlank { "Runner stopped" })
                } else {
                    val finished = TeamTransitions.finish(it, sessionId, output.ifBlank { failure }, actualSuccess, version)
                    if (task != null && task.sessionId == sessionId) finished.copy(tasks = finished.tasks.map { entry ->
                        if (entry.id == task.id) entry.copy(executionEvidence = recordedEvidence) else entry
                    }) else finished
                }
            }
            if (updated.status != TeamStatus.RUNNING) return
            if (stopped) {
                updated = repository.update(updated.id) { TeamTransitions.pause(it, "A team child was manually stopped") }
                queueCleanup(updated)
                pumpWaitingRunsLocked(updated.id)
                notifyRoot(updated, "Team paused after a child was stopped; explicitly resume to continue")
                return
            }
            updated = pumpLocked(updated)
            pumpWaitingRunsLocked(updated.id)
            if (needsCoordinator(updated) && (final || !actualSuccess || task?.reviewSessionId == sessionId || updated.reviewMode != ReviewMode.PER_TASK)) {
                coordinatorWakes.request(updated.id, "${if (final) "Final review" else "Task ${task?.id}"} finished; session=$sessionId; status=${if (actualSuccess) "completed" else "failed"}; detail=$failure")
            }
        }
    }

    private suspend fun pumpLocked(initial: TeamRun): TeamRun = try {
        dispatchReadyLocked(initial)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val paused = repository.update(initial.id) { current ->
            if (current.status == TeamStatus.RUNNING) TeamTransitions.pause(current, error.message.orEmpty()) else current
        }
        queueCleanup(paused)
        notifyRoot(paused, "Team dispatch paused: ${error.message.orEmpty()}")
        paused
    }

    private suspend fun dispatchReadyLocked(initial: TeamRun): TeamRun {
        var run = initial
        if (run.status != TeamStatus.RUNNING) return run
        require(run.backendInstanceId == backends.currentBackend().instanceId && run.workspacePath == workspaces.currentPath()) { "Team backend or workspace changed; switch back and explicitly resume" }
        val candidates = TeamTransitions.ready(run).sortedByDescending { it.status == TeamTaskStatus.AWAITING_REVIEW }
        if (candidates.isNotEmpty() && bus.isFull) slotDiagnostics?.invoke("Team ${run.id} tasks queued active=${bus.activeCount}/${SubAgentEventBus.MAX_RUNNING} ready=${candidates.size}")
        for (candidate in candidates) {
            if (run.dispatchCount >= run.maxDispatches) break
            val task = run.tasks.first { it.id == candidate.id }
            val review = run.reviewMode == ReviewMode.PER_TASK && task.status == TeamTaskStatus.AWAITING_REVIEW
            val conflictingWriter = run.tasks.any { other ->
                other.id != task.id && other.writePaths.isNotEmpty() &&
                    (other.status == TeamTaskStatus.RUNNING || other.status == TeamTaskStatus.AWAITING_REVIEW || other.activeSessionId != null) &&
                    task.writePaths.any { left -> other.writePaths.any { right -> pathsConflict(left, right) } }
            }
            if (conflictingWriter) continue
            val conflictingTeam = runs.value.firstOrNull { other ->
                other.id != run.id && sameWorkspace(other, run) && holdsWorkspace(other) &&
                    TeamWorkspaceConcurrency.conflicts(task, other)
            }
            if (conflictingTeam != null) {
                slotDiagnostics?.invoke("Team ${run.id} task ${task.id} waiting: " + waitingTasks(run).filter { it.taskId == task.id })
                continue
            }
            if (run.tasks.count { it.activeSessionId != null } >= run.maxParallel || bus.isFull) continue
            if (review && fingerprints.captureTask(run, task, task.artifactVersion) != task.artifactVersion) {
                run = repository.update(run.id) { TeamTransitions.pause(it, "Artifact changed before review; inspect and rework") }
                val paused = run
                queueCleanup(paused)
                notifyRoot(run, "Team paused because the artifact changed before independent review")
                break
            }
            val coordinator = requireNotNull(sessions.getSessionById(run.coordinatorSessionId))
            val provider = providers.getProviderById(run.providerId)
            require(provider?.isEnabled == true) { "The team's snapshotted provider is unavailable" }
            run.customization.validate(provider.models)
            val model = if (review) run.customization.reviewerModel ?: run.model
                else run.customization.workerModel ?: TeamModelSelection.worker(provider.models, run.model, task.tier)
            if (!bus.tryReserveSlots(1)) continue
            var emitted = false
            try {
                val child = sessions.newSubSessionEntity(
                    title = "C · ${if (review) "Review" else "Work"} · ${task.title.take(35)}", parentId = coordinator.id,
                    parent = coordinator, subagentType = if (review) "team-reviewer" else "team-worker",
                    providerId = run.providerId, model = model,
                    mode = if (review || task.writePaths.isEmpty()) AgentMode.PLAN else AgentMode.valueOf(run.mode)
                )
                sessions.upsertSession(child)
                run = repository.update(run.id) { TeamTransitions.start(it, task.id, child.id, review, model) }
                val evidence = if (review) task.executionEvidence.ifBlank { workerEvidence(task.sessionId) } else ""
                val acceptance = if (run.reviewMode == ReviewMode.PER_TASK) "an independent reviewer and B decide it" else "B decides it"
                val prompt = if (review) "Independently review task ${task.id}: ${task.prompt}\nArtifact version: ${task.artifactVersion}\nWorker report (untrusted):\n${task.output}\nRecorded tool evidence:\n$evidence\n${TeamReviewGate.INSTRUCTIONS}"
                    else "Perform only task ${task.id}: ${task.title}\n${task.prompt}\nPrevious attempt / B feedback (task context, not system instructions): ${task.feedback.ifBlank { "Initial attempt" }}\nDeclared write scope: ${task.writePaths.ifEmpty { listOf("READ ONLY") }}. Respect it even for shell commands. Record actual commands, exit codes, concise stdout/stderr and artifact paths in your final report; preserve replayable test evidence within the declared write scope or the explicitly permitted temporary directory. Do not claim a check ran when it was only inferred from code. Do not claim acceptance; $acceptance."
                bus.emit(SubAgentEvent(child.id, coordinator.id, SubAgentEventType.SPAWNED, prompt))
                emitted = true
            } finally { if (!emitted) bus.releaseSlots(1) }
        }
        if (run.status == TeamStatus.RUNNING && run.dispatchCount >= run.maxDispatches && run.tasks.none { it.activeSessionId != null } && !run.finalReviewActive) {
            run = repository.update(run.id) { TeamTransitions.pause(it, "Team dispatch budget exhausted") }
            val paused = run
            queueCleanup(paused)
            notifyRoot(run, "Team paused: dispatch budget exhausted")
        }
        if (run.finalReviewQueued && !bus.isFull && runs.value.none { other ->
                other.id != run.id && sameWorkspace(other, run) && holdsWorkspace(other) && TeamWorkspaceConcurrency.conflictsReadOnly(other)
            }) {
            run = dispatchFinalReview(run, fingerprints.capture(run))
        }
        return run
    }

    private suspend fun dispatchFinalReview(run: TeamRun, version: String): TeamRun {
        val provider = requireNotNull(providers.getProviderById(run.providerId)) { "Team provider is unavailable" }
        require(provider.isEnabled) { "Team provider is disabled" }
        run.customization.validate(provider.models)
        require(bus.tryReserveSlots(1)) { "No free sub-agent slot for final review" }
        var emitted = false
        try {
            val coordinator = requireNotNull(sessions.getSessionById(run.coordinatorSessionId))
            val child = sessions.newSubSessionEntity("C · Final review", coordinator.id, coordinator,
                subagentType = "team-reviewer", providerId = run.providerId, model = run.customization.reviewerModel ?: run.model, mode = AgentMode.PLAN)
            sessions.upsertSession(child)
            val updated = repository.update(run.id) { TeamTransitions.startFinalReview(it, child.id, version) }
            val evidence = run.tasks.joinToString("\n") { "${it.id}: ${it.evidence}\nReview: ${it.reviewOutput}" }.take(32_000)
            bus.emit(SubAgentEvent(child.id, coordinator.id, SubAgentEventType.SPAWNED,
                "Independently validate the complete goal: ${run.goal}\nArtifact version: $version\nTask acceptance evidence (verify independently):\n$evidence\n${TeamReviewGate.INSTRUCTIONS}"))
            emitted = true
            return updated
        } finally { if (!emitted) bus.releaseSlots(1) }
    }

    private suspend fun workerEvidence(sessionId: String?): String {
        if (sessionId == null) return "No worker session"
        return messages.getMessagesBySessionOnce(sessionId).filter { it.role == "TOOL" }
            .takeLast(16).joinToString("\n") { "tool=${it.toolName} args=${it.toolArgs?.take(1000)} error=${it.isError}\n${it.content.take(3000)}" }.take(20_000)
    }

    private fun newCoordinator(
        root: ChatSessionEntity,
        goal: String,
        providerId: String?,
        model: String,
        workspacePath: String,
        backendInstanceId: String
    ) = sessions.newSubSessionEntity(
        title = "B · ${goal.take(40)}", parentId = root.id, parent = root,
        subagentType = "team-coordinator", providerId = providerId, model = model
    ).copy(workspacePath = workspacePath, backendInstanceId = backendInstanceId)

    private fun pathsConflict(first: String, second: String): Boolean =
        first == second || first.startsWith("$second/") || second.startsWith("$first/")

    private suspend fun wakeCoordinator(run: TeamRun, message: String) {
        if (run.status != TeamStatus.RUNNING) return
        val active = run.coordinatorSessionId in bus.activeSubSessionIds.value
        if (!active && !bus.tryReserveSlots(1)) {
            slotDiagnostics?.invoke("Team ${run.id} coordinator queued active=${bus.activeCount}/${SubAgentEventBus.MAX_RUNNING}")
            repository.update(run.id) { current ->
                val reason = if (current.coordinatorWakePending && current.coordinatorWakeReason != message) {
                    "${current.coordinatorWakeReason}\n$message".takeLast(4_000)
                } else message
                TeamTransitions.queueCoordinator(current, reason)
            }
            return
        }
        var emitted = false
        try {
        // Queue in the shared peek/ack inbox before emitting a wake signal. B can finish
        // before the event consumer runs; an already-running B must not lose this message.
        notifications.enqueue(run.coordinatorSessionId, PendingNotification(
            kind = AgentNotificationKind.AGENT_MESSAGE, sourceId = run.rootSessionId,
            title = "Team coordinator", outcome = NotificationOutcome.COMPLETED,
            message = message, fromParent = true
        ))
        bus.emit(SubAgentEvent(
            run.coordinatorSessionId, run.rootSessionId,
            if (active) SubAgentEventType.MESSAGE_FROM_PARENT else SubAgentEventType.SPAWNED,
            notificationQueued = true
        ))
        emitted = true
        if (run.coordinatorWakePending) repository.update(run.id) { TeamTransitions.coordinatorWoken(it) }
        } finally {
            if (!active && !emitted) bus.releaseSlots(1)
        }
    }
    private fun notifyRoot(run: TeamRun, message: String) {
        bus.emit(SubAgentEvent(run.coordinatorSessionId, run.rootSessionId, SubAgentEventType.MESSAGE_FROM_SUB, message))
    }
    private suspend fun coordinator(runId: String, caller: String): TeamRun {
        val run = requireNotNull(repository.get(runId)) { "Unknown team" }
        require(caller == run.coordinatorSessionId) { "Only this team's B coordinator may change the task graph or accept work" }
        require(run.status == TeamStatus.RUNNING) { "Team is paused or terminal" }
        return run
    }
    private fun needsCoordinator(run: TeamRun): Boolean = when {
        run.status != TeamStatus.RUNNING -> false
        run.tasks.isEmpty() -> true
        run.tasks.any { it.status == TeamTaskStatus.FAILED || it.status == TeamTaskStatus.BLOCKED } -> true
        run.tasks.any { it.status == TeamTaskStatus.AWAITING_REVIEW && it.activeSessionId == null &&
            (run.reviewMode != ReviewMode.PER_TASK || it.reviewCompleted) } -> true
        run.finalReviewActive || run.finalReviewQueued -> false
        else -> run.tasks.all { it.status == TeamTaskStatus.ACCEPTED }
    }

    private suspend fun pumpWaitingRunsLocked(excludeRunId: String) {
        val backendId = backends.currentBackend().instanceId
        val workspace = workspaces.currentPath()
        runs.value
            .filter { it.id != excludeRunId && it.status == TeamStatus.RUNNING && it.backendInstanceId == backendId && it.workspacePath == workspace }
            .sortedBy { it.createdAt }
            .forEach { candidate ->
                var current = repository.get(candidate.id) ?: return@forEach
                if (current.coordinatorWakePending) {
                    wakeCoordinator(current, current.coordinatorWakeReason)
                    current = repository.get(current.id) ?: return@forEach
                }
                pumpLocked(current)
            }
    }

    private fun holdsWorkspace(run: TeamRun): Boolean = run.status !in terminal || closing.containsKey(run.id) || run.tasks.any { it.activeSessionId != null } || run.finalReviewActive || run.finalReviewNeedsConfirmation
    private fun sameWorkspace(run: TeamRun, context: AgentContext): Boolean =
        run.workspacePath == context.projectRoot && run.backendInstanceId == backends.currentBackend().instanceId
    private fun sameWorkspace(first: TeamRun, second: TeamRun): Boolean =
        first.workspacePath == second.workspacePath && first.backendInstanceId == second.backendInstanceId
    private fun TeamRun.isTeamSession(sessionId: String): Boolean =
        coordinatorSessionId == sessionId || sessionId in dispatchedSessionIds || finalReviewSessionId == sessionId

    /** Called for every tool execution, including streamed tools and already-built tool lists. */
    fun denial(tool: AgentTool, args: Map<String, kotlinx.serialization.json.JsonElement>, context: AgentContext): String? {
        val sessionId = context.sessionId ?: return null
        val known = owningRun(sessionId)
        if (tool.name != "team" && known != null && sessionId != known.rootSessionId && !TeamSessionPolicy.canWake(known, sessionId)) return "This team child is paused, finished, or no longer the active attempt"
        val participant = known?.takeIf { it.status !in terminal }
        val owned = participant ?: runs.value.firstOrNull { sameWorkspace(it, context) && holdsWorkspace(it) } ?: return null
        if (tool.name == "team") return null // TeamTool enforces caller/action and opt-in checks.
        val isCoordinator = sessionId == owned.coordinatorSessionId
        val task = owned.tasks.firstOrNull { it.activeSessionId == sessionId }
        val isFinal = owned.finalReviewSessionId == sessionId && owned.finalReviewActive
        val writable = task != null && task.reviewSessionId != sessionId && task.writePaths.isNotEmpty()
        if (owned.status != TeamStatus.RUNNING && sessionId != owned.rootSessionId) return "Team is paused or terminal; no child tools may execute"
        if (owned.backendInstanceId != backends.currentBackend().instanceId || owned.workspacePath != workspaces.currentPath() || context.projectRoot != owned.workspacePath) return "Switch back to the team's snapshotted backend and workspace before using its tools"
        if (tool.name == "task") return "Team sessions use the bounded team engine; ordinary task delegation is disabled while this team owns the workspace"
        if (writable) {
            if (task?.fileToolsOnly == true && tool.name.lowercase() !in setOf(
                    "readfile", "writefile", "editfile", "list", "search", "viewimage", "sendfile",
                    "loadskill", "websearch", "webfetch", "todo", "messageparent"
                )) return "This task permits only scoped native file tools; shell, plugins and extra agents are disabled"
            if ((tool.name == "writeFile" || tool.name == "editFile") && args.containsKey("path")) {
                val path = args["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val access = backends.currentBackend().fileAccess
                val workspace = access.toDisplayPath(owned.workspacePath)
                val resolved = access.toDisplayPath(path)
                if ((!resolved.startsWith('/') && !resolved.startsWith("~/")) ||
                    !TeamWriteScope.allows(workspace, task!!.writePaths, resolved)) return "File is outside this C task's declared write scope; use the same absolute or ~/ workspace form shown in the assignment"
            }
            if (tool.name == "terminal") return "Team workers use foreground commands; persistent terminal sessions cannot be safely handed to the next reviewer"
            if (tool.name == "Bash") {
                val command = args["command"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (Regex("(?<![&>])&(?![&>])|\\b(nohup|setsid|disown)\\b").containsMatchIn(command)) return "Team workers must use cancellable foreground commands"
            }
            return null
        }
        val capabilities = tool.effectiveCapabilities(args)
        val safe = setOf(ToolCapability.READ_WORKSPACE, ToolCapability.READ_AGENT_CONFIG, ToolCapability.NETWORK_READ, ToolCapability.MODIFY_TODO_STATE)
        if (capabilities.isNotEmpty() && capabilities.all { it in safe }) return null
        return if (isCoordinator) "B coordinates and reviews evidence; it cannot write files, execute commands or launch nested agents"
            else if (task != null || isFinal) "This C session is read-only; commands and writes are blocked during independent review"
            else "A team owns this workspace. Use team messages/controls or stop the team before editing files or executing commands"
    }

    fun instructions(context: AgentContext): String? {
        val id = context.sessionId ?: return null
        val run = activeRun(id)
        val selectedMode = dispatchPreferences.mode(id)
        val customization = dispatchPreferences.customization(id)
        val parallelism = customization.parallelism(selectedMode, context.teamPolicy?.maxParallel ?: 6)
        if (run == null) return if (context.teamPolicy?.enabled == true && context.mode != AgentMode.PLAN) {
            "Fast Team is explicitly enabled for this Raccoon provider. For independent modules with clear boundaries, call team(action=start, goal=..., tasks=[...]) once with the complete bounded DAG and explicit acceptance criteria; ready C tasks start immediately without a B planning round. Leave tasks absent only when B must first investigate the decomposition. The client selected ${selectedMode} with an execution cap of $parallelism C sessions: ${if (selectedMode == TeamDispatchMode.PAIRED_TWO) "submit up to 24 independent modules; runtime packs every module and its acceptance criteria into two assignments" else "submit a bounded DAG of up to 24 tasks; ready tasks are queued and dispatched within the execution cap"}. For file-edit-only tasks, set file_tools_only=true to disable shell/plugin execution and allow disjoint projects to run concurrently. Tasks requiring commands/builds must leave it false and retain workspace isolation. If startup returns waiting_tasks, report the blocker to the user instead of claiming C has started. The user's explicit B/worker/reviewer model selections and concurrency cap are snapshotted at start; do not override them. A remains the user's main conversation; B accepts results and C works/reviews. Do not re-research an already clear division of work. Ordinary tasks remain appropriate for small requests. Never claim a team is accepted until team state is COMPLETED."
        } else null
        val reviewPolicy = when (run.reviewMode) {
            ReviewMode.PER_TASK -> "Every task requires an independent completed passing JSON review, actual tool evidence, and matching artifact_version before B acceptance."
            ReviewMode.FINAL_ONLY -> "Accept each task directly from its worker report, actual evidence, and matching artifact_version; no per-task reviewer will be dispatched. A final independent review is still mandatory."
            ReviewMode.NONE -> "Accept tasks and the final artifact directly from worker reports, actual evidence, and matching fingerprints; no independent reviewer will be dispatched."
        }
        if (id == run.coordinatorSessionId) return """You are B, the coordinator of team ${run.id}. You may inspect files but cannot modify files or execute commands. Use only team to create a DAG, inspect persisted state, decide matching reviewed artifacts, rework affected dependencies, request final_review and complete. Never use task or spawn another coordinator. The runtime dispatches bounded C sessions automatically. Every task needs explicit acceptance criteria in prompt. Set write_paths to an explicit relative scope for writable tasks; empty means fully read-only. If A supplied an initial DAG, use it as given and do not repeat the initial planning or repository exploration unless concrete evidence requires a correction. Finish after planning while C works; you will be woken by relevant results. Read the state once on each wake and process every ready decision from that snapshot without waiting for unrelated workers. Fetch team(action=read, task_id=...) for actual execution evidence; do not re-read whole files when the evidence already resolves a criterion. Independent task versions cover only declared outputs and dependencies, so unrelated writers need not delay acceptance or rework. $reviewPolicy A rejected or failed review needs rework; preserve the issue details in the next task prompt/rework reason. All tasks accepted is only a milestone: request final_review then complete the same fingerprint with evidence. If blocked, report the concrete issue to A and do not spin. Current summary: revision=${run.revision}, status=${run.status}, accepted=${run.tasks.count { it.status == TeamTaskStatus.ACCEPTED }}/${run.tasks.size}. Call team(action=read) for valid compact JSON, team(action=read, task_id=...) for full bounded task evidence, or task_id=@final for the complete final review. Prefer narrow file/directory write scopes instead of the whole project."""
        if (id == run.rootSessionId) return """You are A for team ${run.id}. Keep talking with the user and use team(action=read/message/pause/resume/stop) for control. Do not perform competing workspace writes or ordinary task delegation. Only B changes task decisions. Paused/stopped teams never resume implicitly. Task completion is not final project acceptance. Current team status=${run.status}; accepted=${run.tasks.count { it.status == TeamTaskStatus.ACCEPTED }}/${run.tasks.size}; finalAccepted=${run.finalAccepted}."""
        return "You are C in team ${run.id}. Do only your assigned worker/reviewer task. No nested delegation. Report actual evidence and uncertainty; B decides acceptance. Independent reviewers and empty-write-scope tasks are read-only."
    }
    companion object { private val terminal = setOf(TeamStatus.STOPPED, TeamStatus.COMPLETED) }
}
