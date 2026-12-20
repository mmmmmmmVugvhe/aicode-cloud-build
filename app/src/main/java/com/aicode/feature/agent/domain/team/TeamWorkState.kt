package com.aicode.feature.agent.domain.team

/** Derived from the current snapshot; never persisted, so it cannot go stale. */
data class TeamWaitItem(
    val taskId: String,
    val title: String,
    /** Stable machine reason: dependency, write_scope, parallel, budget, other_team_*, capacity. */
    val reason: String,
    val blockingTaskId: String? = null
)

/**
 * Answers "who is idle and why" for a run. [TeamSchedulingState] only explains cross-team
 * conflicts; most real idle time comes from inside the run: unaccepted dependencies, a write scope
 * still held by a live worker, the worker cap, or an exhausted dispatch budget.
 */
object TeamWorkState {
    fun waiting(run: TeamRun, allRuns: List<TeamRun>, capacityFull: Boolean = false): List<TeamWaitItem> {
        if (run.status != TeamStatus.RUNNING) return emptyList()
        val crossTeam = TeamSchedulingState.waitingTasks(run, allRuns, capacityFull).associateBy { it.taskId }
        val byId = run.tasks.associateBy { it.id }
        val activeWriters = run.tasks.filter { it.activeSessionId != null && it.writePaths.isNotEmpty() }
        val occupied = run.tasks.count { it.activeSessionId != null } + if (run.finalReviewActive) 1 else 0
        return run.tasks.mapNotNull { task ->
            if (task.status != TeamTaskStatus.PENDING && task.status != TeamTaskStatus.FAILED) return@mapNotNull null
            if (task.attempt >= run.maxAttempts) return@mapNotNull null
            crossTeam[task.id]?.let { wait ->
                return@mapNotNull TeamWaitItem(task.id, task.title, wait.reason, wait.blockingTaskId)
            }
            val blocker = task.dependencies.firstOrNull { byId[it]?.status != TeamTaskStatus.ACCEPTED }
            if (blocker != null) return@mapNotNull TeamWaitItem(task.id, task.title, "dependency", blocker)
            if (run.dispatchCount >= run.maxDispatches) return@mapNotNull TeamWaitItem(task.id, task.title, "budget")
            val writer = activeWriters.firstOrNull { other ->
                other.id != task.id && !(task.sharedWrites && other.sharedWrites) &&
                    task.writePaths.any { left -> other.writePaths.any { right -> overlaps(left, right) } }
            }
            if (writer != null) return@mapNotNull TeamWaitItem(task.id, task.title, "write_scope", writer.id)
            if (occupied >= run.maxParallel) return@mapNotNull TeamWaitItem(task.id, task.title, "parallel")
            if (capacityFull) return@mapNotNull TeamWaitItem(task.id, task.title, "capacity")
            null
        }
    }

    fun working(run: TeamRun): Int = run.tasks.count { it.activeSessionId != null } +
        if (run.finalReviewActive) 1 else 0

    private fun overlaps(first: String, second: String): Boolean =
        first == second || first.startsWith("$second/") || second.startsWith("$first/")
}
