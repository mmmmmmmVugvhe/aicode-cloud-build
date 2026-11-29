package com.aicode.feature.agent.domain.tool.container

import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandEvent
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.ToolStreamEvent
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecuteCommandToolTest {
    private val engine = mockk<CommandEngine>()
    private val workspace = mockk<WorkspaceRepository>()
    private val tool = ExecuteCommandTool(engine, workspace)
    private val args = mapOf("command" to JsonPrimitive("run-checks"))
    private val context = AgentContext(null, null, "/workspace", null)

    init {
        every { workspace.currentPath() } returns "/workspace"
    }

    @Test
    fun syncResultPreservesOutputExitAndTruncation() = runTest {
        coEvery { engine.runCommandSyncWithExit("run-checks", "/workspace", any()) } returns
            CommandResult("checks finished", 0, true)
        val result = tool.execute(args) as ToolResult.Success
        val data = result.data as JsonObject
        assertEquals(JsonPrimitive("checks finished"), data["output"])
        assertEquals(JsonPrimitive(0), data["exit_code"])
        assertEquals(JsonPrimitive(true), data["output_truncated"])
    }

    @Test
    fun nonzeroSyncExitRetainsDiagnosticsWithoutSuccess() = runTest {
        coEvery { engine.runCommandSyncWithExit("run-checks", "/workspace", any()) } returns
            CommandResult("one assertion failed", 1)
        val result = tool.execute(args) as ToolResult.Partial
        val data = result.data as JsonObject
        assertEquals(JsonPrimitive(1), data["exit_code"])
        assertEquals(JsonPrimitive("one assertion failed"), data["output"])
    }

    @Test
    fun streamResultUsesActualExitEvent() = runTest {
        every { engine.runCommandStream("run-checks", "/workspace", any()) } returns flowOf(
            CommandEvent.Line("compiler failed"), CommandEvent.Exit(2)
        )
        val events = tool.executeStream(args, context).toList()
        val result = (events.last() as ToolStreamEvent.Completed).result as ToolResult.Partial
        assertEquals(JsonPrimitive(2), (result.data as JsonObject)["exit_code"])
        assertTrue((result.data as JsonObject)["output"].toString().contains("compiler failed"))
        assertEquals(1, events.filterIsInstance<ToolStreamEvent.Progress>().size)
    }

    @Test
    fun missingExitIsExplicitlyUnverified() = runTest {
        every { engine.runCommandStream("run-checks", "/workspace", any()) } returns
            flowOf(CommandEvent.Line("some output"))
        val result = (tool.executeStream(args, context).toList().last() as ToolStreamEvent.Completed).result as ToolResult.Partial
        assertEquals(JsonNull, (result.data as JsonObject)["exit_code"])
        assertTrue(result.message.contains("unverified"))
    }

    @Test
    fun exceptionAfterProgressPreservesOutputAsIncomplete() = runTest {
        every { engine.runCommandStream("run-checks", "/workspace", any()) } returns flow {
            emit(CommandEvent.Line("before disconnect"))
            throw IllegalStateException("disconnected")
        }
        val result = (tool.executeStream(args, context).toList().last() as ToolStreamEvent.Completed).result as ToolResult.Partial
        val data = result.data as JsonObject
        assertEquals(JsonNull, data["exit_code"])
        assertTrue(data["output"].toString().contains("before disconnect"))
    }

    @Test
    fun cancellationPropagatesInsteadOfBecomingToolResult() = runTest {
        every { engine.runCommandStream("run-checks", "/workspace", any()) } returns flow {
            throw CancellationException("cancelled")
        }
        var cancelled = false
        try {
            tool.executeStream(args, context).toList()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
