package com.aicode.feature.agent.domain.team

/** A remains usable for control/chat; only currently dispatched B/C work may wake itself. */
object TeamSessionPolicy {
    fun isStopping(run: TeamRun, runningSessionIds: Set<String>): Boolean =
        run.status == TeamStatus.STOPPED && (run.finalReviewActive || run.finalReviewNeedsConfirmation ||
            run.tasks.any { it.activeSessionId != null } ||
            (run.dispatchedSessionIds + run.coordinatorSessionId).any { it in runningSessionIds })

    fun isTeamType(type: String?): Boolean = type?.startsWith("team-") == true

    fun canWake(run: TeamRun?, sessionId: String, subagentType: String? = null): Boolean {
        if (run == null) return !isTeamType(subagentType)
        if (sessionId == run.rootSessionId) return true
        if (run.status != TeamStatus.RUNNING) return false
        if (sessionId == run.coordinatorSessionId) return true
        if (run.finalReviewActive && run.finalReviewSessionId == sessionId) return true
        return run.tasks.any { it.activeSessionId == sessionId }
    }
}
