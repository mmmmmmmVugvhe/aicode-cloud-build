package com.aicode.feature.agent.domain.tool.explorer

import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.RslivePreparingException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RsliveClientTest {

    private fun readyEngine(): CommandEngine = mockk<CommandEngine>(relaxed = true).also { engine ->
        every { engine.isContainerInstalled() } returns true
    }

    private suspend fun expectFailure(
        client: RsliveClient,
        arguments: List<String> = listOf("find", "needle"),
        projectPath: String = "/workspace",
        expectedCode: String,
        timeoutMs: Long = 30_000L
    ): RsliveClient.Failure {
        val failure = try {
            client.query(arguments, projectPath, timeoutMs)
            fail("Expected rslive failure $expectedCode")
            return error("unreachable")
        } catch (error: RsliveClient.Failure) {
            error
        }
        assertEquals(expectedCode, failure.code)
        return failure
    }

    @Test
    fun query_successParsesJsonRowsAndSeparatesDiagnostics() = runTest {
        val engine = readyEngine()
        val diagnostics = "[memory] 词元行偏移，输出 1，查询 4.2ms"
        val output = """{"path":"src/Agent.kt","line":7,"text":"fun main()"}""" +
            "\n${RsliveClient.DIAGNOSTICS}\n$diagnostics\n"
        coEvery {
            engine.runCommandSyncUnbounded(any(), "/workspace", 12_345L)
        } returns CommandResult(output, 0)

        val reply = RsliveClient(engine).query(
            listOf("find", "main", "/root/workspace/src"),
            "/workspace",
            12_345L
        )

        assertEquals(1, reply.rows.size)
        assertEquals("src/Agent.kt", rslivePath(reply.rows.single()))
        assertEquals(7, reply.rows.single()["line"]?.toString()?.toInt())
        assertEquals(diagnostics, reply.diagnostics)
        coVerify(exactly = 1) { engine.prepareRslive("/workspace") }
        coVerify(exactly = 1) {
            engine.runCommandSyncUnbounded(
                match { it.contains("'find' 'main' \"${'$'}RS_ROOT/\"'src'") && !it.contains("rg") },
                "/workspace",
                12_345L
            )
        }
    }

    @Test
    fun query_exitOneWithNoRowsIsAnEmptySuccessfulReply() = runTest {
        val engine = readyEngine()
        val diagnostics = "[memory] 输出 0"
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "\n${RsliveClient.DIAGNOSTICS}\n$diagnostics\n",
            1
        )

        val reply = RsliveClient(engine).query(listOf("find", "missing"), "/workspace")

        assertTrue(reply.rows.isEmpty())
        assertEquals(diagnostics, reply.diagnostics)
    }

    @Test
    fun query_nonzeroExitReturnsDiagnosticFailureNotResultRows() = runTest {
        val engine = readyEngine()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "{\"path\":\"fake.kt\",\"line\":1,\"text\":\"not a result\"}\n" +
                "${RsliveClient.DIAGNOSTICS}\nrslive: service unavailable\n",
            2
        )

        val failure = expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_ERROR")

        assertEquals("rslive: service unavailable", failure.message)
    }

    @Test
    fun query_missingBinaryExitHasDedicatedFailureCode() = runTest {
        val engine = readyEngine()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "\n${RsliveClient.DIAGNOSTICS}\nrslive: not found\n",
            127
        )

        val failure = expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_MISSING")

        assertEquals("rslive: not found", failure.message)
    }

    @Test
    fun query_nullExitIsExplicitInterruptionOrTimeout() = runTest {
        val engine = readyEngine()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult("partial", null)

        val failure = expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_INTERRUPTED")

        assertTrue(failure.message.orEmpty().contains("超时"))
    }

    @Test
    fun query_truncatedOutputIsRejectedEvenWhenItContainsAValidRow() = runTest {
        val engine = readyEngine()
        val row = """{"path":"src/Agent.kt","line":1,"text":"match"}"""
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "$row\n${RsliveClient.DIAGNOSTICS}\npartial",
            0,
            outputTruncated = true
        )

        expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_TRUNCATED")
    }

    @Test
    fun query_unreadyEngineFailsWithoutPreparingOrRunningACommand() = runTest {
        val engine = mockk<CommandEngine>(relaxed = true)
        every { engine.isContainerInstalled() } returns false

        expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_UNAVAILABLE")

        coVerify(exactly = 0) { engine.prepareRslive(any()) }
        coVerify(exactly = 0) { engine.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test
    fun query_prepareFailureHasExplicitPreparingCode() = runTest {
        val engine = readyEngine()
        coEvery { engine.prepareRslive("/workspace") } throws RslivePreparingException("安装 rslive 失败")

        val failure = expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_PREPARING")

        assertEquals("安装 rslive 失败", failure.message)
        coVerify(exactly = 0) { engine.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test
    fun queriesForDifferentWorkspacesSerializePreparationAndExecution() = runTest {
        val engine = readyEngine()
        val firstStarted = CompletableDeferred<Unit>()
        val allowFirstToFinish = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        coEvery { engine.prepareRslive(any()) } coAnswers {
            events += "prepare:${firstArg<String>()}"
            Unit
        }
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } coAnswers {
            val command = firstArg<String>()
            val projectPath = secondArg<String>()
            val pattern = if (command.contains("'first'")) "first" else "second"
            events += "query:$projectPath:$pattern:start"
            if (pattern == "first") {
                firstStarted.complete(Unit)
                allowFirstToFinish.await()
            }
            events += "query:$projectPath:$pattern:end"
            CommandResult(
                "{\"path\":\"src/$pattern.kt\",\"line\":1,\"text\":\"$pattern\"}\n" +
                    "${RsliveClient.DIAGNOSTICS}\n",
                0
            )
        }

        val client = RsliveClient(engine)
        val first = async { client.query(listOf("find", "first"), "/workspace/one") }
        runCurrent()
        firstStarted.await()
        val second = async { client.query(listOf("find", "second"), "/workspace/two") }
        runCurrent()

        assertEquals(
            listOf("prepare:/workspace/one", "query:/workspace/one:first:start"),
            events
        )
        allowFirstToFinish.complete(Unit)
        first.await()
        second.await()

        assertEquals(
            listOf(
                "prepare:/workspace/one",
                "query:/workspace/one:first:start",
                "query:/workspace/one:first:end",
                "prepare:/workspace/two",
                "query:/workspace/two:second:start",
                "query:/workspace/two:second:end"
            ),
            events
        )
    }

    @Test
    fun query_cancellationPropagatesTheOriginalCancellation() = runTest {
        val engine = readyEngine()
        val cancellation = CancellationException("caller cancelled")
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } throws cancellation

        try {
            RsliveClient(engine).query(listOf("find", "needle"), "/workspace")
            fail("CancellationException should propagate")
        } catch (error: CancellationException) {
            assertSame(cancellation, error)
        }
    }

    @Test
    fun query_errorTextOnStdoutIsNeverAcceptedAsAPathOrMatch() = runTest {
        val engine = readyEngine()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "Error: no results\n${RsliveClient.DIAGNOSTICS}\n",
            1
        )

        val failure = expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_PROTOCOL_ERROR")

        assertFalse(failure.message.orEmpty().contains("Error: no results"))
    }

    @Test
    fun query_rejectsMalformedOrNonObjectJsonRows() = runTest {
        val engine = readyEngine()
        val invalidPayloads = listOf("not json", "[]", "null", "{\"line\":1}")
        for (payload in invalidPayloads) {
            coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
                "$payload\n${RsliveClient.DIAGNOSTICS}\n",
                0
            )
            expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_PROTOCOL_ERROR")
        }
    }

    @Test
    fun query_rejectsMissingDiagnosticsSeparatorAndExitResultMismatch() = runTest {
        val engine = readyEngine()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returnsMany listOf(
            CommandResult("{\"path\":\"src/A.kt\",\"line\":1,\"text\":\"x\"}", 0),
            CommandResult("{\"path\":\"src/A.kt\",\"line\":1,\"text\":\"x\"}\n${RsliveClient.DIAGNOSTICS}\n", 1),
            CommandResult("\n${RsliveClient.DIAGNOSTICS}\n", 0)
        )

        expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_PROTOCOL_ERROR")
        expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_PROTOCOL_ERROR")
        expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_PROTOCOL_ERROR")
    }

    @Test
    fun query_rejectsTraversalAbsoluteAndControlCharacterPaths() = runTest {
        val engine = readyEngine()
        val invalidPaths = listOf("/etc/passwd", "../secret", "src/../secret", "src//A.kt", "src/./A.kt", "src/A.kt\nerror")
        for (path in invalidPaths) {
            val row = """{"path":${kotlinx.serialization.json.JsonPrimitive(path)},"line":1,"text":"x"}"""
            coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
                "$row\n${RsliveClient.DIAGNOSTICS}\n",
                0
            )
            expectFailure(RsliveClient(engine), expectedCode = "RSLIVE_PROTOCOL_ERROR")
        }
    }

    @Test
    fun command_usesOnlyRsliveAndQuotesUntrustedArguments() {
        val pattern = "$(touch /tmp/pwn); it's data"
        val command = RsliveClient.command(listOf("find", pattern, "/root/workspace/src dir"))

        assertTrue(command.contains("${'$'}{AICODE_RSLIVE_BIN:-${'$'}{RSLIVE:-${'$'}HOME/.aicode/bin/rslive}}"))
        assertTrue(command.contains("'${pattern.substringBefore("'")}'\"'\"'${pattern.substringAfter("'")}'"))
        assertTrue(command.contains("\"${'$'}RS_ROOT/\"'src dir'"))
        assertTrue(command.contains("'find'"))
        assertFalse(command.contains("rg"))
        assertFalse(command.contains("$(touch /tmp/pwn)") && !command.contains("'$(touch /tmp/pwn);"))
    }

    @Test
    fun command_rejectsUnknownOperationAndNulArgument() {
        try {
            RsliveClient.command(listOf("rg", "needle"))
            fail("rg must not be an alias for the rslive client")
        } catch (_: IllegalArgumentException) {
        }
        try {
            RsliveClient.command(listOf("find", "bad\u0000arg"))
            fail("NUL arguments cannot be passed to the shell")
        } catch (_: IllegalArgumentException) {
        }
    }
}
