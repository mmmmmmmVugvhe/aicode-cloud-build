package com.aicode.feature.agent.domain.team

/**
 * Cross-team workspace admission rules.
 *
 * Read-only work may run concurrently with other read-only work. A task with a write scope
 * holds the entire workspace while its session is active and throughout AWAITING_REVIEW,
 * including session-free gaps before B's decision, because shell commands have no reliable
 * path sandbox. Slots limit capacity; this lease protects artifact consistency.
 */
internal object TeamWorkspaceConcurrency {
    /** A final reviewer has no write scope, but must not inspect a workspace being mutated. */
    fun conflictsReadOnly(other: TeamRun): Boolean =
        other.tasks.any { it.writePaths.isNotEmpty() && (
            it.activeSessionId != null || it.status == TeamTaskStatus.AWAITING_REVIEW
        ) }

    fun conflicts(current: TeamTask, other: TeamRun): Boolean {
        val activeTasks = other.tasks.filter { it.activeSessionId != null }
        // A writable task remains the workspace owner after its worker/reviewer sessions end:
        // B must accept or reject it before another Team can observe or mutate that workspace.
        val writableTaskAwaitingDecision = other.tasks.any {
            it.writePaths.isNotEmpty() && it.status == TeamTaskStatus.AWAITING_REVIEW
        }
        val otherFinalReviewActive = other.finalReviewActive || other.finalReviewNeedsConfirmation
        if (activeTasks.isEmpty() && !writableTaskAwaitingDecision && !otherFinalReviewActive) return false

        // A writable task needs an exclusive workspace, including while another Team is in
        // final review or has a worker awaiting B's decision. A read-only task only conflicts
        // with another Team's writable work (including that decision window).
        if (current.writePaths.isNotEmpty()) return true
        return writableTaskAwaitingDecision || activeTasks.any { it.writePaths.isNotEmpty() }
    }
}
