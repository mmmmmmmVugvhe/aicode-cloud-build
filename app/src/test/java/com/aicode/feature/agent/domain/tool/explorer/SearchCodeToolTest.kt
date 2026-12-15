package com.aicode.feature.agent.domain.tool.explorer

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.PathHomeResolver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SearchCodeToolTest {

    private lateinit var engine: CommandEngine
    private lateinit var workspace: WorkspaceRepository
    private lateinit var pathHomeResolver: PathHomeResolver
    private lateinit var tool: SearchCodeTool

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.e(any(), any(), any()) } returns Unit
        engine = mockk(relaxed = true)
        every { engine.isContainerInstalled() } returns true
        workspace = mockk()
        pathHomeResolver = mockk()
        every { workspace.currentPath() } returns "/workspace"
        every { pathHomeResolver.home() } returns "/home/alice"
        tool = SearchCodeTool(RsliveClient(engine), workspace, pathHomeResolver)
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    private fun row(path: String, line: Int, text: String, context: Boolean = false): JsonObject = buildJsonObject {
        put("path", JsonPrimitive(path))
        put("line", JsonPrimitive(line))
        put("text", JsonPrimitive(text))
        put("context", JsonPrimitive(context))
    }

    private fun reply(rows: List<JsonObject>, diagnostics: String = "[memory] ready", exitCode: Int = 0) =
        CommandResult(
            rows.joinToString("\n") { it.toString() } + "\n${RsliveClient.DIAGNOSTICS}\n$diagnostics\n",
            exitCode
        )

    private fun contentOf(result: ToolResult.Success): String =
        (result.data as JsonObject).getValue("content").jsonPrimitive.content

    @Test
    fun execute_successReturnsRsliveRowsDiagnosticsAndBackend() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns
            reply(listOf(row("src/Main.kt", 4, "fun main()")), "[memory] 输出 1")

        val result = tool.execute(mapOf("args" to JsonPrimitive("-F 'fun main' ~/workspace/app")))
            as ToolResult.Success
        val data = result.data as JsonObject

        assertEquals("src/Main.kt:4:fun main()", contentOf(result))
        assertEquals(1, data.getValue("matches").jsonPrimitive.intOrNull)
        assertEquals(1, data.getValue("returned").jsonPrimitive.intOrNull)
        assertEquals(JsonPrimitive(false), data.getValue("truncated"))
        assertEquals(JsonPrimitive("[memory] 输出 1"), data.getValue("diagnostics"))
        assertEquals(JsonPrimitive("rslive"), data.getValue("backend"))
        coVerify(exactly = 1) { engine.prepareRslive("/workspace") }
        coVerify(exactly = 1) {
            engine.runCommandSyncUnbounded(
                match {
                    it.contains("'find' 'fun main' '/home/alice/workspace/app' '-s' '--json' '-n' '601'") &&
                        it.contains("rslive_bin=") && !it.contains("rg")
                },
                "/workspace",
                any()
            )
        }
    }

    @Test
    fun execute_globFiltersRowsAfterRsliveAndKeepsContextOutOfMatchCount() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns reply(
            listOf(
                row("src/Main.kt", 4, "fun main()"),
                row("src/Main.kt", 3, "previous line", context = true),
                row("src/Main.java", 9, "class Main")
            )
        )

        val result = tool.execute(mapOf("args" to JsonPrimitive("-g '*.kt' needle"))) as ToolResult.Success
        val data = result.data as JsonObject

        assertEquals("src/Main.kt:4:fun main()\nsrc/Main.kt-3:previous line", contentOf(result))
        assertEquals(1, data.getValue("matches").jsonPrimitive.intOrNull)
        assertEquals(2, data.getValue("returned").jsonPrimitive.intOrNull)
        coVerify {
            engine.runCommandSyncUnbounded(
                match { it.contains("'find' 'needle' '-s' '--json' '-n' '0'") && !it.contains("rg") },
                "/workspace",
                any()
            )
        }
    }

    @Test
    fun execute_noMatchesReturnsEmptySuccessWithoutTreatingDiagnosticsAsRows() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns reply(
            emptyList(),
            diagnostics = "[memory] 输出 0",
            exitCode = 1
        )

        val result = tool.execute(mapOf("args" to JsonPrimitive("needle"))) as ToolResult.Success
        val data = result.data as JsonObject

        assertTrue(contentOf(result).startsWith("无匹配。"))
        assertEquals(0, data.getValue("matches").jsonPrimitive.intOrNull)
        assertEquals(JsonPrimitive("[memory] 输出 0"), data.getValue("diagnostics"))
    }

    @Test
    fun execute_countAndFilesOnlyFormatOnlyMatchedRows() = runTest {
        val rows = listOf(
            row("src/A.kt", 1, "match A"),
            row("src/A.kt", 2, "context", context = true),
            row("src/B.kt", 3, "match B")
        )
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns reply(rows)

        val count = tool.execute(mapOf("args" to JsonPrimitive("-c match"))) as ToolResult.Success
        assertEquals("2", contentOf(count))
        assertEquals(2, (count.data as JsonObject).getValue("matches").jsonPrimitive.intOrNull)

        val files = tool.execute(mapOf("args" to JsonPrimitive("-l match"))) as ToolResult.Success
        assertEquals("src/A.kt\nsrc/B.kt", contentOf(files))
        assertEquals(2, (files.data as JsonObject).getValue("returned").jsonPrimitive.intOrNull)
    }

    @Test
    fun execute_filesOnlyAppliesLimitAfterDeduplicatingMatchedFiles() = runTest {
        val rows = listOf(
            row("src/A.kt", 1, "match one"),
            row("src/A.kt", 2, "match two"),
            row("src/B.kt", 3, "match three"),
            row("src/C.kt", 4, "match four")
        )
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns reply(rows)

        val result = tool.execute(mapOf("args" to JsonPrimitive("-l match | head -n 2"))) as ToolResult.Success
        val data = result.data as JsonObject

        assertEquals(
            "src/A.kt\nsrc/B.kt\n… 已显示前 2 行，请缩小目录或用 -g 过滤文件。",
            contentOf(result)
        )
        assertEquals(4, data.getValue("matches").jsonPrimitive.intOrNull)
        assertEquals(2, data.getValue("returned").jsonPrimitive.intOrNull)
        assertEquals(JsonPrimitive(true), data.getValue("truncated"))
        coVerify {
            engine.runCommandSyncUnbounded(
                match { it.contains("'find' 'match' '-s' '--json' '-n' '0'") },
                "/workspace",
                any()
            )
        }
    }

    @Test
    fun execute_missingArgsAndUnsupportedRgFlagFailBeforeCallingRslive() = runTest {
        val missing = tool.execute(emptyMap()) as ToolResult.Error
        val unsupported = tool.execute(mapOf("args" to JsonPrimitive("--hidden needle"))) as ToolResult.Error

        assertEquals("MISSING_ARGS", missing.code)
        assertEquals("INVALID_ARGS", unsupported.code)
        coVerify(exactly = 0) { engine.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test
    fun execute_nonzeroExitReturnsRsliveErrorInsteadOfToolSuccess() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns reply(
            listOf(row("fake.kt", 1, "not trusted")),
            diagnostics = "rslive: service unavailable",
            exitCode = 2
        )

        val result = tool.execute(mapOf("args" to JsonPrimitive("needle"))) as ToolResult.Error

        assertEquals("RSLIVE_ERROR", result.code)
        assertTrue(result.message.startsWith("rslive: service unavailable"))
        assertTrue(result.message.contains("不要重复调用 search"))
    }

    @Test
    fun execute_nullExitReturnsExplicitInterruptedError() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult("partial output", null)

        val result = tool.execute(mapOf("args" to JsonPrimitive("needle"))) as ToolResult.Error

        assertEquals("RSLIVE_INTERRUPTED", result.code)
    }

    @Test
    fun execute_protocolErrorIsNotPresentedAsMatchedPath() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "Error: service unavailable\n${RsliveClient.DIAGNOSTICS}\n",
            1
        )

        val result = tool.execute(mapOf("args" to JsonPrimitive("needle"))) as ToolResult.Error

        assertEquals("RSLIVE_PROTOCOL_ERROR", result.code)
        assertFalse(result.message.contains("Error: service unavailable"))
    }

    @Test
    fun execute_cancellationPropagatesTheSameException() = runTest {
        val cancellation = CancellationException("caller cancelled")
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } throws cancellation

        try {
            tool.execute(mapOf("args" to JsonPrimitive("needle")))
            throw AssertionError("CancellationException should propagate")
        } catch (error: CancellationException) {
            assertSame(cancellation, error)
        }
    }
}
