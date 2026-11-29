package com.aicode.feature.agent.domain.team

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamSessionPolicyTest {
    private val running = TeamRun(
        id = "team", rootSessionId = "a", coordinatorSessionId = "b", goal = "goal", createdAt = 1, updatedAt = 1,
        tasks = listOf(TeamTask(
            id = "task", title = "task", prompt = "work", status = TeamTaskStatus.RUNNING,
            sessionId = "current-worker", activeSessionId = "current-worker"
        )),
        dispatchedSessionIds = listOf("old-worker", "current-worker", "old-reviewer")
    )

    @Test fun ordinarySessionsAndRootRemainUsable() {
        assertTrue(TeamSessionPolicy.canWake(null, "ordinary"))
        for (status in TeamStatus.entries) {
            assertTrue(TeamSessionPolicy.canWake(running.copy(status = status), "a"))
        }
    }

    @Test fun completedOrSupersededAttemptsCannotWakeDuringAnotherTask() {
        assertTrue(TeamSessionPolicy.canWake(running, "b"))
        assertTrue(TeamSessionPolicy.canWake(running, "current-worker"))
        assertFalse(TeamSessionPolicy.canWake(running, "old-worker"))
        assertFalse(TeamSessionPolicy.canWake(running, "old-reviewer"))
        assertFalse(TeamSessionPolicy.canWake(running, "unknown-child"))
    }

    @Test fun onlyActiveReviewerMayWake() {
        val reviewing = running.copy(tasks = running.tasks.map {
            it.copy(activeSessionId = "reviewer", reviewSessionId = "reviewer")
        })
        assertTrue(TeamSessionPolicy.canWake(reviewing, "reviewer"))
        assertFalse(TeamSessionPolicy.canWake(reviewing, "current-worker"))
        val final = running.copy(finalReviewSessionId = "final", finalReviewActive = true)
        assertTrue(TeamSessionPolicy.canWake(final, "final"))
        assertFalse(TeamSessionPolicy.canWake(final.copy(finalReviewActive = false), "final"))
    }

    @Test fun pausedAndTerminalTeamsDoNotWakeChildren() {
        for (status in listOf(TeamStatus.PAUSED, TeamStatus.STOPPED, TeamStatus.COMPLETED)) {
            val run = running.copy(status = status, finalReviewSessionId = "final", finalReviewActive = true)
            for (session in listOf("b", "current-worker", "old-worker", "final")) {
                assertFalse("$status woke $session", TeamSessionPolicy.canWake(run, session))
            }
        }
    }
}
