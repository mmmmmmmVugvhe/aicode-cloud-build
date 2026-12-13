package com.aicode.feature.agent.domain.tool.subagent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.team.TeamRuntime
import com.aicode.feature.agent.domain.team.TeamRun
import com.aicode.feature.agent.domain.team.TeamTransitions
import com.aicode.feature.agent.domain.tool.ToolResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class TeamToolTest {
    @Test fun queuedPausedReadIsPersistedWithZeroDispatchCount() = runTest {
        val runId = "queued-team-${System.nanoTime()}"
        val run = TeamTransitions.create(
            runId, "root-session", "coord", "goal", com.aicode.feature.agent.domain.team.TeamExecutionPolicy.PROVIDER_ID
        ).let { TeamTransitions.pause(it, "No free sub-agent slot for initial tasks") }
        val runtime = mockk<TeamRuntime>()
        coEvery { runtime.initialize() } returns Unit
        every { runtime.runs } returns MutableStateFlow(listOf(run))
        every { runtime.waitingTasks(any()) } returns emptyList()
        val previousLevel = FileLogger.minLevel
        FileLogger.init(ApplicationProvider.getApplicationContext())

        try {
            FileLogger.setMinLevel(com.aicode.core.util.LogLevel.INFO)
            val result = TeamTool(runtime).executeWithContext(
                mapOf("action" to JsonPrimitive("read"), "run_id" to JsonPrimitive(runId)),
                AgentContext(null, null, "/workspace", null, sessionId = "root-session")
            )
            FileLogger.flushSync()

            assertTrue(result is ToolResult.Success)
            assertTrue(FileLogger.listLogFiles().any { file ->
                val text = file.readText()
                text.contains(runId) && text.contains("status=PAUSED") && text.contains("dispatchCount=0")
            })
        } finally {
            FileLogger.setMinLevel(previousLevel)
        }
    }

    @Test fun unknownTeamErrorIsPersistedWithCallContext() = runTest {
        val runId = "missing-team-${System.nanoTime()}"
        val runtime = mockk<TeamRuntime>()
        coEvery { runtime.initialize() } returns Unit
        every { runtime.runs } returns MutableStateFlow(emptyList<TeamRun>())
        val app = ApplicationProvider.getApplicationContext<Application>()
        val previousLevel = FileLogger.minLevel
        FileLogger.init(app)

        try {
            FileLogger.setMinLevel(com.aicode.core.util.LogLevel.ERROR)
            val result = TeamTool(runtime).executeWithContext(
                mapOf("action" to JsonPrimitive("resume"), "run_id" to JsonPrimitive(runId)),
                AgentContext(null, null, "/workspace", null, sessionId = "root-session")
            )
            FileLogger.flushSync()

            val error = result as ToolResult.Error
            assertEquals("TEAM_OPERATION_REJECTED", error.code)
            assertTrue(error.message.startsWith("Unknown team（"))
            assertTrue(error.message.contains("team(action=\"start\")"))
            val logged = FileLogger.listLogFiles().any { file ->
                val text = file.readText()
                text.contains(runId) && text.contains("root-session") && text.contains("Unknown team")
            }
            assertTrue("Expected the failed team call in the durable application log", logged)
        } finally {
            FileLogger.setMinLevel(previousLevel)
        }
    }
}
