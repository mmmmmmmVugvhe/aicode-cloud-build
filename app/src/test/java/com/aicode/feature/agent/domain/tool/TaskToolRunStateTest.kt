package com.aicode.feature.agent.domain.tool

import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.session.AgentRunStateStore
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventBus
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.tool.subagent.TaskTool
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TaskToolRunStateTest {
    private val runs = AgentRunStateStore()
    private val bus = SubAgentEventBus()
    private val sessions = mockk<SessionUseCase>(relaxed = true)
    private val chats = mockk<ChatSessionDao>(relaxed = true)
    private val messages = mockk<AgentMessageDao>(relaxed = true)
    private val child = mockk<ChatSessionEntity>(relaxed = true) {
        every { id } returns "child"
        every { parentId } returns "parent"
        every { title } returns "Test child"
        every { createdAt } returns 1L
        every { updatedAt } returns 2L
    }
    private val context = AgentContext(null, null, "/workspace", null, sessionId = "parent")
    private val tool = TaskTool(
        teamSandboxManager = mockk(relaxed = true),
        sessionUseCase = sessions,
        chatSessionDao = chats,
        agentMessageDao = messages,
        eventBus = bus,
        agentDefinitionRepository = mockk(relaxed = true),
        aiProviderRepository = mockk(relaxed = true),
        subagentTierSettings = mockk(relaxed = true),
        runStateStore = runs,
        appContext = mockk(relaxed = true)
    )

    init {
        coEvery { chats.getSubSessionsByParentOnce("parent") } returns listOf(child)
        coEvery { sessions.getSessionById("child") } returns child
        coEvery { messages.getMessagesBySessionOnce("child") } returns emptyList()
    }

    private fun output(action: String): JsonObject = runBlocking {
        val result = tool.executeWithContext(
            mapOf("action" to JsonPrimitive(action), "id" to JsonPrimitive("child")), context
        ) as ToolResult.Success
        result.data.jsonObject
    }

    private fun row(): JsonObject = (output("list")["subagents"] as JsonArray).single().jsonObject

    @Test fun failedRunIsNotReportedAsCompleted() {
        runs.started("child")
        runs.finished("child", "error", "unsupported model")
        val row = row()
        assertEquals("failed", row["state"]?.jsonPrimitive?.content)
        assertEquals("unsupported model", row["error"]?.jsonPrimitive?.content)
    }

    @Test fun stoppedRunIsNotReportedAsCompleted() {
        runs.started("child")
        runs.finished("child", "cancelled", null)
        assertEquals("stopped", row()["state"]?.jsonPrimitive?.content)
    }

    @Test fun successfulRunIsReportedAsCompleted() {
        runs.started("child")
        runs.finished("child", "success", null)
        assertEquals("completed", row()["state"]?.jsonPrimitive?.content)
    }

    @Test fun missingRunSnapshotIsUnknownRatherThanSuccess() {
        assertEquals("unknown", row()["state"]?.jsonPrimitive?.content)
    }

    @Test fun manuallyResumedRunIsVisibleEvenWithoutSpawnedEvent() {
        runs.started("child")
        val result = output("list")
        assertEquals("1", result["runningCount"]?.jsonPrimitive?.content)
        assertEquals("running", (result["subagents"] as JsonArray).single().jsonObject["state"]?.jsonPrimitive?.content)
    }

    @Test fun pendingSpawnStillCountsAsRunning() {
        bus.emit(
            SubAgentEvent(
                sandbox = false,
                subSessionId = "child",
                parentSessionId = "parent",
                type = SubAgentEventType.SPAWNED
            )
        )
        assertEquals("running", row()["state"]?.jsonPrimitive?.content)
    }

    @Test fun readReturnsCurrentErrorAndRunBoundary() {
        runs.started("child")
        runs.finished("child", "error", "upstream failed")
        val result = output("read")
        assertEquals("failed", result["state"]?.jsonPrimitive?.content)
        assertEquals("upstream failed", result["error"]?.jsonPrimitive?.content)
        assertFalse(result["startedAt"] == null)
        assertFalse(result["finishedAt"] == null)
    }

    @Test fun explicitNewRunClearsPreviousErrorAndGetsItsOwnStatus() {
        runs.started("child")
        runs.finished("child", "error", "old failure")
        runs.started("child")
        val running = row()
        assertEquals("running", running["state"]?.jsonPrimitive?.content)
        assertFalse(running.containsKey("error"))
        runs.finished("child", "success", null)
        assertEquals("completed", row()["state"]?.jsonPrimitive?.content)
    }
}
