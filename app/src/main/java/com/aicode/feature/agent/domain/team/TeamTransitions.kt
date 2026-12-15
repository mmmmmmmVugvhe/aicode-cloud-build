package com.aicode.feature.agent.domain.team

object TeamTransitions {
    private const val EVENT_LIMIT = 100
    private const val OUTPUT_LIMIT = 32_000
    private const val VERSION_LIMIT = 256
    private const val EVIDENCE_LIMIT = 8_000
    private const val REASON_LIMIT = 2_000
    private const val REVIEW_FEEDBACK_LIMIT = 4_000
    private const val EXECUTION_EVIDENCE_LIMIT = 24_000
    private const val FEEDBACK_LIMIT = 8_000
    private val idPattern = Regex("[A-Za-z0-9_-]{1,128}")

    fun create(
        id: String,
        rootSessionId: String,
        coordinatorSessionId: String,
        goal: String,
        providerId: String,
        model: String = "",
        workspacePath: String = "",
        mode: String = "BUILD",
        backendInstanceId: String = "",
        reviewMode: ReviewMode = ReviewMode.FINAL_ONLY,
        maxParallel: Int = 6,
        maxAttempts: Int = 3,
        maxTasks: Int = 24,
        maxDispatches: Int = 40,
        now: Long = System.currentTimeMillis()
    ): TeamRun {
        require(providerId.isNotBlank()) { "A team run needs a provider" }
        require(idPattern.matches(id)) { "Invalid team run id" }
        require(rootSessionId.isNotBlank() && coordinatorSessionId.isNotBlank() && goal.isNotBlank())
        require(maxParallel in 1..8 && maxAttempts in 1..3 && maxTasks in 1..24 && maxDispatches in 1..60)
        return TeamRun(
            id = id,
            rootSessionId = rootSessionId,
            coordinatorSessionId = coordinatorSessionId,
            goal = goal,
            providerId = providerId,
            model = model,
            workspacePath = workspacePath,
            mode = mode,
            backendInstanceId = backendInstanceId,
            reviewMode = reviewMode,
            maxParallel = maxParallel,
            maxAttempts = maxAttempts,
            maxTasks = maxTasks,
            maxDispatches = maxDispatches,
            createdAt = now,
            updatedAt = now,
            events = listOf(TeamEvent(revision = 1, type = "created", at = now))
        )
    }

    fun addTasks(run: TeamRun, tasks: List<TeamTask>, now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.RUNNING) { "Tasks can only be added to a running team" }
        require(!run.finalReviewActive && !run.finalReviewQueued && run.finalReviewSessionId == null && !run.finalAccepted) { "The task graph is frozen once final review begins" }
        require(tasks.isNotEmpty()) { "At least one task is required" }
        require(run.tasks.size + tasks.size <= run.maxTasks) { "Team task limit exceeded" }
        tasks.forEach { task ->
            require(idPattern.matches(task.id)) { "Invalid task id: ${task.id}" }
            require(task.title.isNotBlank() && task.prompt.isNotBlank()) { "Task title and prompt are required" }
            require(task.status == TeamTaskStatus.PENDING && task.attempt == 0 && task.activeSessionId == null) {
                "New tasks must start pending"
            }
            require(task.dependencies.distinct().size == task.dependencies.size) { "Duplicate dependency in task ${task.id}" }
            require(task.dependencies.none { it == task.id }) { "Task ${task.id} depends on itself" }
        }
        val allTasks = run.tasks + tasks
        require(allTasks.map { it.id }.distinct().size == allTasks.size) { "Duplicate task id" }
        validateDag(allTasks)
        val normalized = tasks.map { task -> task.copy(writePaths = normalizePaths(task.writePaths)) }
        require(normalized.all { it.readOnly == it.writePaths.isEmpty() }) {
            "Tasks must be either read-only with no write paths or writable with a declared write scope"
        }
        return run.mutate("tasks_added", now, reason = "${tasks.size} tasks added") {
            copy(tasks = this.tasks + normalized)
        }
    }

    /** Returns runnable worker tasks and tasks ready for independent review. */
    fun ready(run: TeamRun): List<TeamTask> {
        if (run.status != TeamStatus.RUNNING || run.dispatchCount >= run.maxDispatches) return emptyList()
        val occupied = occupiedDispatches(run)
        val free = run.maxParallel - occupied
        if (free <= 0) return emptyList()
        val byId = run.tasks.associateBy { it.id }
        val candidates = run.tasks.filter { task ->
            when (task.status) {
                TeamTaskStatus.PENDING -> task.attempt < run.maxAttempts && task.dependencies.all { byId[it]?.status == TeamTaskStatus.ACCEPTED }
                TeamTaskStatus.FAILED -> task.attempt < run.maxAttempts && task.dependencies.all { byId[it]?.status == TeamTaskStatus.ACCEPTED }
                TeamTaskStatus.AWAITING_REVIEW -> run.reviewMode == ReviewMode.PER_TASK &&
                    !task.reviewCompleted && task.activeSessionId == null &&
                    task.dependencies.all { byId[it]?.status == TeamTaskStatus.ACCEPTED }
                else -> false
            }
        }.sortedWith(compareBy<TeamTask> { if (it.status == TeamTaskStatus.AWAITING_REVIEW) 0 else 1 }.thenBy { it.id })
        val selected = mutableListOf<TeamTask>()
        for (task in candidates) {
            val others = run.tasks.filter { it.id != task.id }
            val heldPaths = others.filter { holdsWriteLock(it) && !mayShareWrites(task, it) }
                .flatMap { it.writePaths.map(::normalizePath) }
            if (task.writePaths.map(::normalizePath).any { candidate -> heldPaths.any { pathsConflict(candidate, it) } }) continue
            if (selected.any { other ->
                    !mayShareWrites(task, other) &&
                        task.writePaths.any { left -> other.writePaths.any { right -> pathsConflict(normalizePath(left), normalizePath(right)) } }
                }) continue
            selected += task
            if (selected.size == free) break
        }
        return selected
    }

    fun start(
        run: TeamRun,
        taskId: String,
        sessionId: String,
        review: Boolean = false,
        model: String = "",
        now: Long = System.currentTimeMillis()
    ): TeamRun {
        require(run.status == TeamStatus.RUNNING) { "Team is not running" }
        require(sessionId.isNotBlank() && sessionId != run.rootSessionId && sessionId != run.coordinatorSessionId)
        require(sessionId !in run.dispatchedSessionIds && run.tasks.none { sessionId == it.sessionId || sessionId == it.reviewSessionId }) {
            "Session has already been used by this team"
        }
        require(run.dispatchCount < run.maxDispatches) { "Team dispatch budget exhausted" }
        require(occupiedDispatches(run) < run.maxParallel) { "Team parallel limit reached" }
        val index = run.tasks.indexOfFirst { it.id == taskId }
        require(index >= 0) { "Unknown task: $taskId" }
        val task = run.tasks[index]
        val byId = run.tasks.associateBy { it.id }
        require(task.dependencies.all { byId[it]?.status == TeamTaskStatus.ACCEPTED }) { "Task dependencies are not accepted" }
        if (review) {
            require(run.reviewMode == ReviewMode.PER_TASK) { "Independent task review is disabled by the review mode" }
            require(task.status == TeamTaskStatus.AWAITING_REVIEW && !task.reviewCompleted && task.activeSessionId == null) {
                "Task is not ready for independent review"
            }
            require(task.output.isNotBlank() && task.artifactVersion.isNotBlank()) {
                "Worker output and artifact version are required before independent review"
            }
            require(noConflictingWriter(run, task)) { "A reviewer cannot overlap a conflicting workspace write lease" }
        } else {
            require(task.status == TeamTaskStatus.PENDING || task.status == TeamTaskStatus.FAILED) {
                "Task is not ready for worker dispatch"
            }
            require(task.attempt < run.maxAttempts) { "Task attempt budget exhausted" }
            require(noConflictingWriter(run, task)) { "A task cannot overlap a conflicting workspace write lease" }
        }
        val updatedTask = if (review) {
            task.copy(reviewSessionId = sessionId, reviewVersion = task.artifactVersion, activeSessionId = sessionId)
        } else {
            task.copy(
                status = TeamTaskStatus.RUNNING,
                attempt = task.attempt + 1,
                sessionId = sessionId,
                model = model,
                activeSessionId = sessionId,
                output = "",
                executionEvidence = "",
                evidence = "",
                artifactVersion = "",
                reviewSessionId = null,
                reviewOutput = "",
                reviewVersion = "",
                decisionReason = "",
                reviewCompleted = false,
                reviewSucceeded = false
            )
        }
        return run.mutate(if (review) "review_started" else "task_started", now, taskId, sessionId) {
            copy(
                dispatchCount = dispatchCount + 1,
                dispatchedSessionIds = dispatchedSessionIds + sessionId,
                tasks = tasks.toMutableList().also { it[index] = updatedTask }
            )
        }
    }

    fun finish(
        run: TeamRun,
        sessionId: String,
        output: String,
        success: Boolean,
        artifactVersion: String = "",
        now: Long = System.currentTimeMillis()
    ): TeamRun {
        if (run.finalReviewSessionId == sessionId && run.finalReviewActive) {
            return run.mutate("final_review_finished", now, sessionId = sessionId) {
                copy(
                    finalReviewActive = false,
                    finalReviewCompleted = true,
                    finalReviewSucceeded = run.status != TeamStatus.STOPPED && success && output.isNotBlank() &&
                        (artifactVersion.isBlank() || artifactVersion == finalReviewVersion),
                    finalReviewOutput = output.take(OUTPUT_LIMIT)
                )
            }
        }
        val index = run.tasks.indexOfFirst { it.activeSessionId == sessionId }
        require(index >= 0) { "Unknown or inactive team session" }
        val task = run.tasks[index]
        val isReview = task.reviewSessionId == sessionId
        val updatedTask = when {
            task.status == TeamTaskStatus.BLOCKED || run.status == TeamStatus.STOPPED -> task.copy(
                status = TeamTaskStatus.BLOCKED,
                activeSessionId = null,
                output = if (isReview) task.output else output.take(OUTPUT_LIMIT),
                reviewOutput = if (isReview) output.take(OUTPUT_LIMIT) else task.reviewOutput
            )
            isReview -> task.copy(
                activeSessionId = null,
                reviewOutput = output.take(OUTPUT_LIMIT),
                reviewCompleted = true,
                reviewSucceeded = success && output.isNotBlank() && task.reviewVersion.isNotBlank() &&
                    task.reviewVersion == task.artifactVersion && (artifactVersion.isBlank() || artifactVersion == task.reviewVersion)
            )
            else -> task.copy(
                status = if (success && output.isNotBlank() && artifactVersion.isNotBlank()) TeamTaskStatus.AWAITING_REVIEW else TeamTaskStatus.FAILED,
                activeSessionId = null,
                output = output.take(OUTPUT_LIMIT),
                artifactVersion = artifactVersion.take(VERSION_LIMIT),
                evidence = "",
                reviewSessionId = null,
                reviewOutput = "",
                reviewVersion = "",
                reviewCompleted = false,
                reviewSucceeded = false
            )
        }
        return run.mutate(if (task.status == TeamTaskStatus.BLOCKED || run.status == TeamStatus.STOPPED) "stop_confirmed" else if (isReview) "review_finished" else "task_finished", now, task.id, sessionId) {
            copy(tasks = tasks.toMutableList().also { it[index] = updatedTask })
        }
    }

    fun decide(
        run: TeamRun,
        taskId: String,
        accept: Boolean,
        reason: String,
        evidence: String,
        version: String,
        now: Long = System.currentTimeMillis()
    ): TeamRun {
        require(run.status == TeamStatus.RUNNING || run.status == TeamStatus.PAUSED) { "Team is terminal" }
        val index = run.tasks.indexOfFirst { it.id == taskId }
        require(index >= 0) { "Unknown task: $taskId" }
        val task = run.tasks[index]
        require(task.status == TeamTaskStatus.AWAITING_REVIEW && task.activeSessionId == null &&
            (run.reviewMode != ReviewMode.PER_TASK || task.reviewCompleted)) {
            "Task is not ready for B's decision"
        }
        if (accept) {
            require(version.isNotBlank() && version == task.artifactVersion &&
                (run.reviewMode != ReviewMode.PER_TASK || version == task.reviewVersion)) {
                "Accepted version must match the worker artifact and required review"
            }
            require(run.reviewMode != ReviewMode.PER_TASK || task.reviewSucceeded) { "Independent review did not succeed for this version" }
            require(task.output.isNotBlank() && (run.reviewMode != ReviewMode.PER_TASK || task.reviewOutput.isNotBlank())) {
                "Worker report and required review output are required"
            }
            require(evidence.isNotBlank()) { "Acceptance evidence is required" }
            require(task.dependencies.all { dependency -> run.tasks.any { it.id == dependency && it.status == TeamTaskStatus.ACCEPTED } }) {
                "Task dependencies are not accepted"
            }
        }
        val updatedTask = task.copy(
            status = if (accept) TeamTaskStatus.ACCEPTED else TeamTaskStatus.FAILED,
            evidence = evidence.take(EVIDENCE_LIMIT),
            decisionReason = reason.take(REASON_LIMIT),
            feedback = if (accept) task.feedback else mergeFeedback(
                "B rejected this attempt: ${reason.take(REASON_LIMIT)}" +
                    if (run.reviewMode == ReviewMode.PER_TASK) "\nIndependent review feedback:\n${task.reviewOutput.take(REVIEW_FEEDBACK_LIMIT)}" else "",
                task.feedback
            ),
            activeSessionId = null
        )
        return run.mutate(if (accept) "task_accepted" else "task_rejected", now, taskId, reason = reason) {
            copy(tasks = tasks.toMutableList().also { it[index] = updatedTask })
        }
    }

    fun rework(run: TeamRun, taskId: String, reason: String, now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.RUNNING || run.status == TeamStatus.PAUSED) { "Team is terminal" }
        val index = run.tasks.indexOfFirst { it.id == taskId }
        require(index >= 0) { "Unknown task: $taskId" }
        val task = run.tasks[index]
        require(task.attempt < run.maxAttempts) { "Task attempt budget exhausted" }
        require(!run.finalReviewActive && !run.finalReviewNeedsConfirmation) { "Stop the final reviewer before reworking tasks" }
        val descendants = descendantsOf(run.tasks, taskId)
        val affected = descendants + taskId
        val active = run.tasks.filter { it.id in affected && it.activeSessionId != null }
        val updatedTasks = run.tasks.map { current ->
            if (current.id !in affected) current
            else {
                val feedback = if (current.id == taskId) {
                    "B requested rework: ${reason.take(REASON_LIMIT)}"
                } else {
                    "Dependency task $taskId changed. Re-check this task's assumptions before continuing: ${reason.take(REASON_LIMIT)}"
                }
                val priorFeedback = mergeFeedback(feedback, current.feedback)
                if (current.activeSessionId != null) current.copy(status = TeamTaskStatus.BLOCKED, feedback = priorFeedback)
                else resetTask(current).copy(
                    feedback = priorFeedback,
                    output = if (current.id == taskId) current.output.take(OUTPUT_LIMIT) else ""
                )
            }
        }
        val nextStatus = if (active.isNotEmpty()) TeamStatus.PAUSED else run.status
        return run.mutate("task_rework_requested", now, taskId, reason = reason) {
            copy(
                status = nextStatus,
                tasks = updatedTasks,
                finalReviewSessionId = null,
                finalReviewOutput = "",
                finalReviewVersion = "",
                finalReviewCompleted = false,
                finalReviewSucceeded = false,
                finalAccepted = false,
                finalEvidence = "",
                finalReviewActive = false,
                finalReviewNeedsConfirmation = false,
                finalReviewQueued = false
            )
        }
    }

    fun acknowledgeStopped(run: TeamRun, sessionId: String, reason: String, now: Long = System.currentTimeMillis()): TeamRun {
        if (run.finalReviewSessionId == sessionId && run.finalReviewNeedsConfirmation) {
            return run.mutate("final_review_stop_confirmed", now, sessionId = sessionId, reason = reason) {
                copy(finalReviewNeedsConfirmation = false, finalReviewActive = false)
            }
        }
        val index = run.tasks.indexOfFirst { it.activeSessionId == sessionId && it.status == TeamTaskStatus.BLOCKED }
        require(index >= 0) { "Session is not waiting for stop confirmation" }
        val task = run.tasks[index].copy(activeSessionId = null)
        return run.mutate("task_stop_confirmed", now, task.id, sessionId, reason) {
            copy(tasks = tasks.toMutableList().also { it[index] = task })
        }
    }

    fun queueFinalReview(run: TeamRun, now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.RUNNING && run.reviewMode != ReviewMode.NONE)
        require(run.tasks.isNotEmpty() && run.tasks.all { it.status == TeamTaskStatus.ACCEPTED && it.activeSessionId == null })
        require(!run.finalReviewActive && !run.finalReviewNeedsConfirmation && !run.finalAccepted)
        if (run.finalReviewQueued) return run
        return run.mutate("final_review_queued", now, reason = "Waiting for a final-review execution slot") {
            copy(finalReviewQueued = true)
        }
    }

    fun queueCoordinator(run: TeamRun, reason: String, now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.RUNNING)
        val bounded = reason.take(4_000)
        if (run.coordinatorWakePending && run.coordinatorWakeReason == bounded) return run
        return run.mutate("coordinator_queued", now, reason = "Waiting for a coordinator execution slot") {
            copy(coordinatorWakePending = true, coordinatorWakeReason = bounded)
        }
    }

    fun coordinatorWoken(run: TeamRun, now: Long = System.currentTimeMillis()): TeamRun {
        if (!run.coordinatorWakePending) return run
        return run.mutate("coordinator_woken", now) {
            copy(coordinatorWakePending = false, coordinatorWakeReason = "")
        }
    }

    fun pause(run: TeamRun, reason: String = "", now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.RUNNING) { "Only a running team can be paused" }
        return run.mutate("paused", now, reason = reason) { copy(status = TeamStatus.PAUSED, coordinatorWakePending = false, coordinatorWakeReason = "", finalReviewQueued = false) }
    }

    fun resume(run: TeamRun, coordinatorSessionId: String = run.coordinatorSessionId, now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.PAUSED || run.status == TeamStatus.STOPPED) { "Only a paused or stopped team can be resumed" }
        require(run.tasks.none { it.status == TeamTaskStatus.BLOCKED && it.activeSessionId != null } && !run.finalReviewNeedsConfirmation) {
            "Stopped sessions require confirmation before resuming"
        }
        require(coordinatorSessionId.isNotBlank() && coordinatorSessionId != run.rootSessionId && coordinatorSessionId !in run.dispatchedSessionIds)
        return run.mutate("resumed", now) { copy(status = TeamStatus.RUNNING, coordinatorSessionId = coordinatorSessionId) }
    }

    fun stop(run: TeamRun, reason: String = "", now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status != TeamStatus.COMPLETED && run.status != TeamStatus.STOPPED) { "Team is terminal" }
        return run.mutate("stopped", now, reason = reason) { copy(status = TeamStatus.STOPPED, coordinatorWakePending = false, coordinatorWakeReason = "", finalReviewQueued = false) }
    }

    fun failStalled(run: TeamRun, taskIds: Set<String>, reason: String, now: Long = System.currentTimeMillis()): TeamRun =
        run.mutate("task_stalled", now, reason = reason) {
            copy(tasks = tasks.map { task ->
                if (task.id in taskIds && task.status == TeamTaskStatus.RUNNING) {
                    task.copy(status = TeamTaskStatus.FAILED, activeSessionId = null)
                } else task
            })
        }

    /**
     * A delivered artifact changed before its independent review started. Only that task returns to
     * the queue; concurrent writers must not pause the whole team.
     */
    fun invalidateArtifact(run: TeamRun, taskId: String, reason: String, now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.RUNNING) { "Team is not running" }
        val index = run.tasks.indexOfFirst { it.id == taskId }
        require(index >= 0) { "Unknown task $taskId" }
        val task = run.tasks[index]
        require(task.status == TeamTaskStatus.AWAITING_REVIEW && task.activeSessionId == null) {
            "Only a delivered task without an active reviewer can be invalidated"
        }
        val updated = task.copy(
            status = TeamTaskStatus.FAILED,
            output = "",
            executionEvidence = "",
            evidence = "",
            artifactVersion = "",
            reviewSessionId = null,
            reviewOutput = "",
            reviewVersion = "",
            reviewCompleted = false,
            reviewSucceeded = false,
            feedback = mergeFeedback("Artifact changed after delivery: ${reason.take(REASON_LIMIT)}", task.feedback)
        )
        return run.mutate("task_artifact_invalidated", now, taskId, reason = reason) {
            copy(tasks = tasks.toMutableList().also { it[index] = updated })
        }
    }

    fun cancelTask(run: TeamRun, taskId: String, reason: String = "", now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status != TeamStatus.COMPLETED && run.status != TeamStatus.STOPPED) { "Team is terminal" }
        val task = run.tasks.firstOrNull { it.id == taskId } ?: error("Unknown task $taskId")
        require(task.status != TeamTaskStatus.ACCEPTED && task.status != TeamTaskStatus.CANCELLED) { "Task is already closed" }
        return run.mutate("task_cancelled", now, reason = reason) {
            copy(tasks = tasks.map { current ->
                if (current.id == taskId) current.copy(status = TeamTaskStatus.CANCELLED, activeSessionId = null, sessionId = null, reviewSessionId = null) else current
            })
        }
    }

    fun recover(run: TeamRun, now: Long = System.currentTimeMillis()): TeamRun {
        if (run.status == TeamStatus.COMPLETED) return run
        val interrupted = run.finalReviewActive || run.tasks.any {
            it.activeSessionId != null || it.status == TeamTaskStatus.RUNNING
        }
        val tasks = run.tasks.map { task ->
            if (task.activeSessionId != null || task.status == TeamTaskStatus.RUNNING) {
                task.copy(
                    status = if (task.status == TeamTaskStatus.CANCELLED) TeamTaskStatus.CANCELLED else TeamTaskStatus.BLOCKED,
                    activeSessionId = null
                )
            } else task
        }
        val recoveredStatus = when {
            run.status == TeamStatus.STOPPED || run.status == TeamStatus.COMPLETED -> run.status
            run.status == TeamStatus.PAUSED || interrupted || run.coordinatorWakePending -> TeamStatus.PAUSED
            tasks.any { it.status == TeamTaskStatus.AWAITING_REVIEW } -> TeamStatus.RUNNING
            else -> TeamStatus.STOPPED
        }
        var changed = run.status != recoveredStatus || tasks != run.tasks
        val finalNeedsConfirmation = false
        if (run.finalReviewActive || run.finalReviewNeedsConfirmation || run.finalReviewQueued || run.coordinatorWakePending) changed = true
        if (!changed) return run
        return run.mutate("recovered_interrupted", now, reason = "Interrupted tasks are blocked; B must review and explicitly rework them") {
            copy(status = recoveredStatus, tasks = tasks, finalReviewActive = false, finalReviewNeedsConfirmation = finalNeedsConfirmation,
                coordinatorWakePending = recoveredStatus == TeamStatus.RUNNING, coordinatorWakeReason = if (recoveredStatus == TeamStatus.RUNNING) "Recovered tasks awaiting review" else "", finalReviewQueued = false)
        }
    }

    fun startFinalReview(run: TeamRun, sessionId: String, version: String, now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.RUNNING) { "Team is not running" }
        require(run.reviewMode != ReviewMode.NONE) { "Independent final review is disabled by the review mode" }
        require(version.isNotBlank() && version.length <= VERSION_LIMIT && sessionId.isNotBlank() && sessionId !in run.dispatchedSessionIds)
        require(sessionId != run.rootSessionId && sessionId != run.coordinatorSessionId)
        require(run.dispatchCount < run.maxDispatches) { "Team dispatch budget exhausted" }
        require(occupiedDispatches(run) < run.maxParallel) { "Team parallel limit reached" }
        require(run.tasks.isNotEmpty() && run.tasks.all { it.status == TeamTaskStatus.ACCEPTED && it.activeSessionId == null }) { "All tasks must be accepted before final review" }
        require(!run.finalReviewActive && !run.finalReviewNeedsConfirmation && !run.finalAccepted &&
            (!run.finalReviewCompleted || !run.finalReviewSucceeded)) { "Final review is active, awaiting confirmation, or already accepted" }
        return run.mutate("final_review_started", now, sessionId = sessionId) {
            copy(
                dispatchCount = dispatchCount + 1,
                dispatchedSessionIds = dispatchedSessionIds + sessionId,
                finalReviewSessionId = sessionId,
                finalReviewVersion = version.take(VERSION_LIMIT),
                finalReviewOutput = "",
                finalReviewCompleted = false,
                finalReviewSucceeded = false,
                finalReviewActive = true,
                finalReviewQueued = false
            )
        }
    }

    fun acceptFinalReview(run: TeamRun, version: String, now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.RUNNING && run.reviewMode == ReviewMode.NONE) { "B can directly accept the final artifact only in NONE mode" }
        require(version.isNotBlank() && version.length <= VERSION_LIMIT)
        require(run.tasks.isNotEmpty() && run.tasks.all { it.status == TeamTaskStatus.ACCEPTED && it.activeSessionId == null }) { "All tasks must be accepted before final acceptance" }
        require(!run.finalReviewActive && !run.finalReviewNeedsConfirmation && !run.finalAccepted)
        return run.mutate("final_review_accepted", now) {
            copy(
                finalReviewSessionId = null,
                finalReviewVersion = version,
                finalReviewOutput = "",
                finalReviewCompleted = true,
                finalReviewSucceeded = true,
                finalReviewActive = false
            )
        }
    }

    fun complete(run: TeamRun, version: String, evidence: String, now: Long = System.currentTimeMillis()): TeamRun {
        require(run.status == TeamStatus.RUNNING) { "Only a running team can complete" }
        require(run.tasks.isNotEmpty() && run.tasks.all { it.status == TeamTaskStatus.ACCEPTED }) { "All tasks must be accepted before completion" }
        require(run.finalReviewCompleted && run.finalReviewSucceeded && !run.finalReviewActive && !run.finalReviewNeedsConfirmation) {
            "Final acceptance is not ready"
        }
        require(run.finalReviewVersion.isNotBlank())
        require(run.reviewMode == ReviewMode.NONE || run.finalReviewSessionId in run.dispatchedSessionIds)
        require(version.isNotBlank() && version == run.finalReviewVersion) { "Completion version must match the final review" }
        require(evidence.isNotBlank() && (run.reviewMode == ReviewMode.NONE || run.finalReviewOutput.isNotBlank())) {
            "Final acceptance evidence and required review output are required"
        }
        return run.mutate("completed", now, reason = "Final review accepted") {
            copy(status = TeamStatus.COMPLETED, finalAccepted = true, finalEvidence = evidence.take(EVIDENCE_LIMIT),
                coordinatorWakePending = false, coordinatorWakeReason = "", finalReviewQueued = false)
        }
    }

    fun validate(run: TeamRun) {
        require(run.providerId.isNotBlank()) { "A team run needs a provider" }
        require(idPattern.matches(run.id) && run.rootSessionId.isNotBlank() && run.coordinatorSessionId.isNotBlank() && run.goal.isNotBlank())
        require(run.maxParallel in 1..8 && run.maxAttempts in 1..3 && run.maxTasks in 1..24 && run.maxDispatches in 1..60)
        require(run.tasks.size <= run.maxTasks && run.dispatchCount in 0..run.maxDispatches)
        require(run.revision >= 1 && run.createdAt >= 0 && run.updatedAt >= run.createdAt)
        require(run.coordinatorWakeReason.length <= 4_000)
        require(!run.coordinatorWakePending || run.status == TeamStatus.RUNNING)
        require(!run.finalReviewQueued || (run.status == TeamStatus.RUNNING && !run.finalReviewActive &&
            !run.finalReviewNeedsConfirmation && run.tasks.isNotEmpty() && run.tasks.all { it.status == TeamTaskStatus.ACCEPTED }))
        require(run.events.size <= EVENT_LIMIT)
        require(run.events.isNotEmpty() && run.events.last().revision == run.revision)
        require(run.events.zipWithNext().all { (previous, next) -> next.revision == previous.revision + 1 })
        require(run.dispatchedSessionIds.distinct().size == run.dispatchedSessionIds.size)
        require(run.dispatchedSessionIds.size == run.dispatchCount)
        require(run.finalReviewOutput.length <= OUTPUT_LIMIT && run.finalEvidence.length <= EVIDENCE_LIMIT)
        require(run.rootSessionId !in run.dispatchedSessionIds && run.coordinatorSessionId !in run.dispatchedSessionIds)
        require(run.finalReviewSessionId == null || run.finalReviewSessionId in run.dispatchedSessionIds)
        require(!(run.finalReviewActive && run.finalReviewNeedsConfirmation))
        if (run.finalReviewActive || run.finalReviewNeedsConfirmation || run.finalReviewCompleted || run.finalAccepted) {
            require((run.reviewMode == ReviewMode.NONE || run.finalReviewSessionId != null) &&
                run.finalReviewVersion.isNotBlank() && run.finalReviewVersion.length <= VERSION_LIMIT)
        }
        if (run.finalReviewSucceeded) require(run.finalReviewCompleted && run.finalReviewVersion.isNotBlank() &&
            (run.reviewMode == ReviewMode.NONE || run.finalReviewOutput.isNotBlank()))
        require(run.finalAccepted == (run.status == TeamStatus.COMPLETED))
        if (run.finalAccepted) require(run.finalReviewSucceeded && run.finalEvidence.isNotBlank())
        require(run.tasks.map { it.id }.distinct().size == run.tasks.size)
        validateDag(run.tasks)
        run.tasks.forEach { task ->
            require(idPattern.matches(task.id) && task.attempt in 0..run.maxAttempts)
            require(task.dependencies.distinct().size == task.dependencies.size && task.dependencies.none { it == task.id })
            require(task.writePaths == normalizePaths(task.writePaths)) { "Task write paths must be normalized relative paths" }
            require(task.readOnly == task.writePaths.isEmpty()) { "Read-only tasks have no write paths; writable tasks declare their scope" }
            require(task.feedback.length <= FEEDBACK_LIMIT && task.output.length <= OUTPUT_LIMIT && task.reviewOutput.length <= OUTPUT_LIMIT)
            require(task.executionEvidence.length <= EXECUTION_EVIDENCE_LIMIT)
            require(task.evidence.length <= EVIDENCE_LIMIT && task.decisionReason.length <= REASON_LIMIT)
            require(task.sessionId == null || task.sessionId in run.dispatchedSessionIds)
            require(task.reviewSessionId == null || task.reviewSessionId in run.dispatchedSessionIds)
            require(task.activeSessionId == null || task.activeSessionId in run.dispatchedSessionIds)
            require(task.activeSessionId == null || task.activeSessionId == task.sessionId || task.activeSessionId == task.reviewSessionId) {
                "Active task session does not belong to the worker or reviewer"
            }
            when (task.status) {
                TeamTaskStatus.PENDING, TeamTaskStatus.ACCEPTED, TeamTaskStatus.FAILED, TeamTaskStatus.CANCELLED ->
                    require(task.activeSessionId == null) { "Inactive task states cannot hold a live session" }
                TeamTaskStatus.AWAITING_REVIEW -> require(task.activeSessionId == null ||
                    (task.activeSessionId == task.reviewSessionId && !task.reviewCompleted)) {
                    "A task awaiting review can only hold its unfinished independent reviewer"
                }
                TeamTaskStatus.RUNNING -> require(task.activeSessionId == task.sessionId) { "Running tasks require their active worker session" }
                TeamTaskStatus.BLOCKED -> Unit
            }
            if (task.status == TeamTaskStatus.AWAITING_REVIEW) {
                require(task.output.isNotBlank() && task.artifactVersion.isNotBlank()) { "An unreviewed task requires worker output and an artifact version" }
                if (task.reviewCompleted) require(task.activeSessionId == null) { "Completed reviews cannot hold an active session" }
            }
            if (task.reviewCompleted) require(task.reviewSessionId != null)
            if (task.reviewSucceeded) require(task.reviewCompleted && task.reviewOutput.isNotBlank() && task.reviewVersion == task.artifactVersion)
            if (task.status == TeamTaskStatus.ACCEPTED) {
                require((run.reviewMode != ReviewMode.PER_TASK || task.reviewSucceeded) &&
                    task.evidence.isNotBlank() && task.artifactVersion.isNotBlank())
            }
        }
    }

    private fun validateDag(tasks: List<TeamTask>) {
        val byId = tasks.associateBy { it.id }
        tasks.forEach { task -> task.dependencies.forEach { dependency -> require(dependency in byId) { "Missing dependency $dependency for task ${task.id}" } } }
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        fun visit(id: String) {
            if (id in visited) return
            require(visiting.add(id)) { "Task dependency cycle detected" }
            byId.getValue(id).dependencies.forEach(::visit)
            visiting.remove(id)
            visited.add(id)
        }
        byId.keys.forEach(::visit)
    }

    private fun normalizePaths(paths: List<String>): List<String> = paths.map(::normalizePath).also { normalized ->
        require(normalized.distinct().size == normalized.size) { "Duplicate normalized write paths are not allowed" }
    }

    private fun normalizePath(path: String): String {
        require(path.isNotBlank() && path.none(Char::isWhitespace) && '\\' !in path && '\u0000' !in path) {
            "Write paths must be non-empty relative paths without whitespace or backslashes"
        }
        require(!path.startsWith('/') && !Regex("^[A-Za-z]:").containsMatchIn(path)) { "Absolute write paths are not allowed" }
        val segments = path.split('/').filter { it.isNotEmpty() && it != "." }
        require(segments.isNotEmpty() && segments.none { it == ".." }) { "Parent traversal is not allowed in write paths" }
        return segments.joinToString("/")
    }

    private fun pathsConflict(first: String, second: String): Boolean =
        first == second || first.startsWith("$second/") || second.startsWith("$first/")

    private fun holdsWriteLock(task: TeamTask): Boolean =
        // Only a live session holds the lease. A delivered task that is merely waiting for B's
        // decision no longer blocks other workers: acceptance re-fingerprints the artifact, so a
        // later change is detected instead of silently accepted.
        task.writePaths.isNotEmpty() && task.activeSessionId != null

    private fun mayShareWrites(first: TeamTask, second: TeamTask): Boolean =
        first.sharedWrites && second.sharedWrites

    private fun noConflictingWriter(run: TeamRun, task: TeamTask): Boolean =
        task.writePaths.isEmpty() || run.tasks.none { other ->
            other.id != task.id && holdsWriteLock(other) && !mayShareWrites(task, other) && task.writePaths.any { left ->
                other.writePaths.any { right -> pathsConflict(normalizePath(left), normalizePath(right)) }
            }
        }

    private fun occupiedDispatches(run: TeamRun): Int =
        run.tasks.count { it.activeSessionId != null } + if (run.finalReviewActive) 1 else 0

    private fun descendantsOf(tasks: List<TeamTask>, taskId: String): Set<String> {
        val result = mutableSetOf<String>()
        var changed: Boolean
        do {
            changed = false
            tasks.forEach { task ->
                if (task.id !in result && (taskId in task.dependencies || task.dependencies.any { it in result })) {
                    result += task.id
                    changed = true
                }
            }
        } while (changed)
        return result
    }

    private fun resetTask(task: TeamTask): TeamTask = task.copy(
        status = TeamTaskStatus.PENDING,
        sessionId = null,
        reviewSessionId = null,
        output = "",
        executionEvidence = "",
        evidence = "",
        artifactVersion = "",
        reviewOutput = "",
        reviewVersion = "",
        decisionReason = "",
        reviewCompleted = false,
        reviewSucceeded = false,
        activeSessionId = null
    )

    private fun mergeFeedback(latest: String, previous: String): String =
        if (previous.isBlank()) latest.take(FEEDBACK_LIMIT)
        else (latest.take(FEEDBACK_LIMIT / 2) + "\nPrevious feedback:\n" + previous.take(FEEDBACK_LIMIT / 2)).take(FEEDBACK_LIMIT)

    private inline fun TeamRun.mutate(
        type: String,
        now: Long,
        taskId: String? = null,
        sessionId: String? = null,
        reason: String = "",
        crossinline change: TeamRun.() -> TeamRun
    ): TeamRun {
        val nextRevision = revision + 1
        val changed = change(this).copy(
            revision = nextRevision,
            updatedAt = now,
            events = (events + TeamEvent(nextRevision, type, now, taskId, sessionId, reason.take(REASON_LIMIT))).takeLast(EVENT_LIMIT)
        )
        validate(changed)
        return changed
    }
}
