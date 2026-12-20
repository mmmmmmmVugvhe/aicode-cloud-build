package com.aicode.feature.agent.presentation.component

import com.aicode.feature.agent.domain.team.TeamRun
import com.aicode.feature.agent.domain.team.TeamStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class TeamDashboardSelectionTest {
    private fun run(id: String, updatedAt: Long, status: TeamStatus) = TeamRun(
        id = id,
        rootSessionId = "root",
        coordinatorSessionId = "coordinator-$id",
        goal = id,
        createdAt = 0,
        updatedAt = updatedAt,
        status = status
    )

    @Test
    fun runningRunWinsOverLaterUpdatedTerminalRecordForSameRootSession() {
        val old = run("old", updatedAt = 2_000, status = TeamStatus.COMPLETED)
        val current = run("current", updatedAt = 1_000, status = TeamStatus.RUNNING)

        assertEquals("current", findTeamForSession(listOf(old, current), "root")?.id)
    }

    @Test
    fun latestMatchingRunIsUsedWhenNeitherIsRunning() {
        val stopped = run("stopped", updatedAt = 1_000, status = TeamStatus.STOPPED)
        val completed = run("completed", updatedAt = 2_000, status = TeamStatus.COMPLETED)

        assertEquals("completed", findTeamForSession(listOf(stopped, completed), "root")?.id)
    }
}
