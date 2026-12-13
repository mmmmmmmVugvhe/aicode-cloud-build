package com.aicode.feature.agent.domain.team

import kotlinx.serialization.Serializable

/** Derived from current snapshots, never a second persisted scheduler or a stale cached reason. */
@Serializable
data class TeamTaskWait(
    val taskId: String,
    val reason: String,
    val blockingTeamId: String? = null,
    val blockingRootSessionId: String? = null,
    val blockingTaskId: String? = null
)

object TeamSchedulingState {
    fun waitingTasks(run: TeamRun, allRuns: List<TeamRun>, capacityFull: Boolean = false): List<TeamTaskWait> {
        if (run.status != TeamStatus.RUNNING) return emptyList()
        return TeamTransitions.ready(run).mapNotNull { task ->
            val reviewing = run.reviewMode == ReviewMode.PER_TASK && task.status == TeamTaskStatus.AWAITING_REVIEW
            val other = allRuns.firstOrNull { candidate ->
                candidate.id != run.id && candidate.workspacePath == run.workspacePath &&
                    candidate.backendInstanceId == run.backendInstanceId &&
                    (candidate.status != TeamStatus.STOPPED && candidate.status != TeamStatus.COMPLETED ||
                        candidate.tasks.any { it.activeSessionId != null } || candidate.finalReviewActive || candidate.finalReviewNeedsConfirmation) &&
                    TeamWorkspaceConcurrency.conflicts(task, candidate, reviewing = reviewing)
            }
            when {
                other != null -> TeamTaskWait(
                    task.id, when {
                        other.finalReviewActive || other.finalReviewNeedsConfirmation -> "other_team_final_review"
                        !(task.fileToolsOnly && TeamWorkspaceConcurrency.blockingTask(task, other, reviewing)?.fileToolsOnly == true) -> "other_team_unrestricted"
                        else -> "other_team_scope"
                    },
                    other.id, other.rootSessionId, TeamWorkspaceConcurrency.blockingTask(task, other, reviewing)?.id
                )
                capacityFull -> TeamTaskWait(task.id, "capacity")
                else -> null
            }
        }
    }
}
