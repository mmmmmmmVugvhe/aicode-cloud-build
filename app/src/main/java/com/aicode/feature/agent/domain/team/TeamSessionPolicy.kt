package com.aicode.feature.agent.domain.team

/** A remains usable for control/chat; only currently dispatched B/C work may wake itself. */
object TeamSessionPolicy {
    fun canWake(run: TeamRun?, sessionId: String): Boolean {
        if (run == null || sessionId == run.rootSessionId) return true
        if (run.status != TeamStatus.RUNNING) return false
        if (sessionId == run.coordinatorSessionId) return true
        if (run.finalReviewActive && run.finalReviewSessionId == sessionId) return true
        return run.tasks.any { it.activeSessionId == sessionId }
    }
}
