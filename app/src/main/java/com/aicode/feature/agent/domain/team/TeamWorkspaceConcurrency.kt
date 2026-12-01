package com.aicode.feature.agent.domain.team

/** Admission rules shared by dispatch and wait-state reporting. Native file writes remain
 * constrained to each worker's declared scope; arbitrary shell programs are not sandboxed. */
internal object TeamWorkspaceConcurrency {
    /** Final review observes the whole artifact and must wait for any unfinished writer. */
    fun conflictsReadOnly(other: TeamRun): Boolean = other.tasks.any(::holdsWriteScope)

    fun conflicts(current: TeamTask, other: TeamRun): Boolean =
        blockingTask(current, other) != null ||
            (current.writePaths.isNotEmpty() && (other.finalReviewActive || other.finalReviewNeedsConfirmation))

    fun blockingTask(current: TeamTask, other: TeamRun): TeamTask? {
        val writable = current.writePaths.isNotEmpty()
        return other.tasks.firstOrNull { task ->
            when {
                // A scope-free active reader can inspect any file: keep its snapshot stable.
                task.activeSessionId != null && (task.writePaths.isEmpty() || task.reviewSessionId == task.activeSessionId) -> writable
                !holdsWriteScope(task) -> false
                // Scope-free reads may inspect any writer's output, so stay conservative.
                !writable -> true
                // Unrestricted shell tools can escape declared paths, so retain their workspace barrier.
                !(current.fileToolsOnly && task.fileToolsOnly) -> true
                // Both workers are restricted to native file tools with enforced write scopes.
                else -> current.writePaths.any { left -> task.writePaths.any { right -> pathsOverlap(left, right) } }
            }
        }
    }

    private fun holdsWriteScope(task: TeamTask): Boolean = task.writePaths.isNotEmpty() && (
        task.activeSessionId != null || task.status == TeamTaskStatus.RUNNING ||
            task.status == TeamTaskStatus.AWAITING_REVIEW
        )

    private fun pathsOverlap(first: String, second: String): Boolean =
        first == second || first.startsWith("$second/") || second.startsWith("$first/")
}
