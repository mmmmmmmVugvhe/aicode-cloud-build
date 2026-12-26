package com.aicode.feature.agent.presentation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionVisualModelsTest {

    private fun toolMsg(
        id: String,
        toolName: String,
        args: String?,
        content: String,
        isError: Boolean = false,
        timestamp: Long = 10_000L
    ) = AgentUIMessage(
        id = id,
        role = MessageRole.TOOL,
        content = content,
        timestamp = timestamp,
        toolName = toolName,
        toolArgs = args,
        isError = isError
    )

    private fun subAgent(
        id: String,
        name: String,
        status: SubAgentCardStatus = SubAgentCardStatus.RUNNING,
        startedAt: Long = 10_000L
    ) = SubAgentCardState(
        subSessionId = id,
        agentName = name,
        title = "task-$id",
        status = status,
        startedAt = startedAt
    )

    @Test
    fun toolKindClassificationCoversMainCategories() {
        assertEquals(ToolVisualKind.FILE_WRITE, toolKindFor("writeFile"))
        assertEquals(ToolVisualKind.FILE_WRITE, toolKindFor("editFile"))
        assertEquals(ToolVisualKind.EXPLORE, toolKindFor("readFile"))
        assertEquals(ToolVisualKind.EXPLORE, toolKindFor("search"))
        assertEquals(ToolVisualKind.SUBAGENT, toolKindFor("task"))
        assertEquals(ToolVisualKind.VERIFY, toolKindFor("Bash"))
        assertEquals(ToolVisualKind.VERIFY, toolKindFor("execute_command"))
        assertEquals(ToolVisualKind.VERIFY, toolKindFor("my_terminal_tool"))
        assertEquals(ToolVisualKind.OTHER, toolKindFor("sendFile"))
    }

    @Test
    fun completedEditUsesPersistedHunksWithExactStatsAndLineNumbers() {
        val content = "{\"status\":\"success\",\"data\":{\"path\":\"app/src/Main.kt\"," +
            "\"added_lines\":2,\"removed_lines\":1,\"hunks\":[{\"start_line\":42," +
            "\"diff\":\"@@ -42,2 +42,3 @@\\n-oldLine\\n+newLine1\\n+newLine2\\n keepLine\"}]}}"
        val model = buildExecutionVisualModel(
            turnKey = "t1",
            turnMessages = listOf(toolMsg("tool_1", "editFile", "{\"path\":\"app/src/Main.kt\"}", content)),
            running = true,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        assertEquals(1, model.files.size)
        val file = model.files[0]
        assertEquals("app/src/Main.kt", file.path)
        assertEquals("Main.kt", file.name)
        assertEquals("app/src", file.dirPath)
        assertEquals(VisualFileStatus.WRITTEN, file.status)
        assertEquals(2, file.added)
        assertEquals(1, file.removed)
        assertTrue(file.statsKnown)
        val removeLine = file.lines.first { it.kind == VisualLineKind.REMOVE }
        assertEquals("oldLine", removeLine.text)
        assertEquals(42, removeLine.lineNo)
        val addLines = file.lines.filter { it.kind == VisualLineKind.ADD }
        assertEquals(listOf("newLine1", "newLine2"), addLines.map { it.text })
        assertEquals(42, addLines[0].lineNo)
        assertEquals(43, addLines[1].lineNo)
        assertFalse(file.lines.any { it.text.startsWith("@@") })
    }

    @Test
    fun completedWriteWithoutDiffUsesRealToolArgsContent() {
        val args = "{\"path\":\"src/Hello.kt\",\"content\":\"fun main() {\\n    println(1)\\n}\"}"
        val model = buildExecutionVisualModel(
            turnKey = "t1",
            turnMessages = listOf(toolMsg("tool_1", "writeFile", args, "{\"bytes_written\":40}", isError = false)),
            running = false,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        assertEquals(1, model.files.size)
        assertEquals(listOf("fun main() {", "    println(1)", "}"), model.files[0].lines.map { it.text })
        assertTrue(model.files[0].lines.all { it.kind == VisualLineKind.ADD })
    }

    @Test
    fun liveRunningToolShowsWritingCardWithoutFakeStats() {
        val rt = RunningToolOutput(
            messageId = "tool_live",
            toolName = "writeFile",
            text = "",
            toolArgs = "{\"path\":\"src/New.kt\",\"content\":\"alpha\\nbeta\"}"
        )
        val model = buildExecutionVisualModel(
            turnKey = "t1",
            turnMessages = emptyList(),
            running = true,
            runningTools = listOf(rt),
            subAgents = emptyList()
        )
        assertEquals(1, model.files.size)
        val file = model.files[0]
        assertEquals(VisualFileStatus.WRITING, file.status)
        assertFalse(file.statsKnown)
        assertEquals("New.kt", file.name)
        assertEquals(listOf("alpha", "beta"), file.lines.map { it.text })
        assertEquals("New.kt", model.activeFileName)
    }

    @Test
    fun truncatedJsonPreviewExtractsPathAndStopsBeforeBrokenUnicodeEscape() {
        val head = "{\"path\":\"app/src/Feature.kt\",\"content\":\"first\\nsecond\\nthird\\u004"
        val path = toolPathFromArgs(head)
        assertEquals("app/src/Feature.kt", path)
        val content = PartialToolArgsReader.stringField(head, "content")
        assertEquals("first\nsecond\nthird", content)
    }

    @Test
    fun partialScannerIgnoresFieldNamesInsideValues() {
        val raw = "{\"content\":\"val path = 1 // \\\"path\\\": \\\"fake.kt\\\"\",\"path\":\"real.kt\"}"
        assertEquals("real.kt", PartialToolArgsReader.stringField(raw, "path"))

        val unclosed = "{\"path\":\"real.kt\",\"content\":\"注释 \\\"path\\\": \\\"fake.kt\\\" 还没闭合"
        assertEquals("real.kt", PartialToolArgsReader.stringField(unclosed, "path"))
    }

    @Test
    fun partialEditPairsRenderRemoveAndAddLinesInOrder() {
        val truncated = "{\"path\":\"A.kt\",\"edits\":[{\"old_string\":\"oldA\",\"new_string\":\"newA\"}," +
            "{\"old_string\":\"oldB\",\"new_string\":\"newB_first\\nnewB_se"
        val pairs = PartialToolArgsReader.editPairs(truncated)
        assertEquals(4, pairs.size)
        assertEquals("old_string" to "oldB", pairs[2])

        val rt = RunningToolOutput("tool_edit", "", "editFile", truncated)
        val model = buildExecutionVisualModel(
            turnKey = "t",
            turnMessages = emptyList(),
            running = true,
            runningTools = listOf(rt),
            subAgents = emptyList()
        )
        assertEquals(1, model.files.size)
        val kinds = model.files[0].lines.map { it.kind }
        assertTrue(kinds.contains(VisualLineKind.REMOVE))
        assertTrue(kinds.contains(VisualLineKind.ADD))
        assertTrue(model.files[0].lines.any { it.text == "newB_first" })
    }

    @Test
    fun errorWriteMarksFileErrorAndStageFailedWhenAllFailed() {
        val msg = toolMsg("tool_err", "editFile", "{\"path\":\"A.kt\"}", "{\"message\":\"not found\"}", isError = true)
        val model = buildExecutionVisualModel(
            turnKey = "t",
            turnMessages = listOf(msg),
            running = true,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        assertEquals(VisualFileStatus.ERROR, model.files[0].status)
        val modify = model.stages.first { it.kind == VisualStageKind.MODIFY }
        assertEquals(VisualStageStatus.FAILED, modify.status)
    }

    @Test
    fun pendingPlaceholderDoesNotFlashWrittenBeforeResultPersisted() {
        val pendingMsg = toolMsg("tool_p", "editFile", "{\"path\":\"A.kt\",\"content\":\"line1\"}", "[running] 正在执行…")
        val modelRunning = buildExecutionVisualModel(
            turnKey = "t",
            turnMessages = listOf(pendingMsg),
            running = true,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        assertEquals(VisualFileStatus.WRITING, modelRunning.files[0].status)
        assertTrue(modelRunning.files[0].lines.isNotEmpty())

        val modelSettled = buildExecutionVisualModel(
            turnKey = "t",
            turnMessages = listOf(pendingMsg.copy(timestamp = 20_000L)),
            running = false,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        assertEquals(VisualFileStatus.WRITTEN, modelSettled.files[0].status)
    }

    @Test
    fun subAgentFilesHaveIndependentOwnersAndLanesEvenForSamePath() {
        val sa1 = subAgent("sub-1", "Explore")
        val sa2 = subAgent("sub-2", "GqReverse")
        val diffContent = "{\"status\":\"success\",\"data\":{\"path\":\"shared/Foo.kt\",\"added_lines\":1," +
            "\"removed_lines\":0,\"hunks\":[{\"start_line\":1,\"diff\":\"+val a = 1\"}]}}"
        val childMessages = mapOf(
            "sub-1" to listOf(toolMsg("tool_s1", "editFile", "{\"path\":\"shared/Foo.kt\"}", diffContent)),
            "sub-2" to listOf(toolMsg("tool_s2", "editFile", "{\"path\":\"other/Bar.kt\"}", diffContent.replace("shared/Foo.kt", "other/Bar.kt")))
        )
        val childRunning = mapOf(
            "sub-2" to mapOf("tool_s3" to RunningToolOutput("tool_s3", "", "writeFile", "{\"path\":\"shared/Foo.kt\",\"content\":\"child write\"}"))
        )
        val model = buildExecutionVisualModel(
            turnKey = "t",
            turnMessages = listOf(toolMsg("tool_main", "writeFile", "{\"path\":\"shared/Foo.kt\",\"content\":\"main write\"}", diffContent)),
            running = true,
            runningTools = emptyList(),
            subAgents = listOf(sa1, sa2),
            childRunningTools = childRunning,
            childRecentMessages = childMessages
        )
        val fooCards = model.files.filter { it.path == "shared/Foo.kt" }
        assertEquals(3, fooCards.size)
        val lanes = fooCards.map { it.lane }.toSet()
        assertEquals(setOf(0, 1, 2), lanes)
        assertEquals(setOf(null, "Explore", "GqReverse"), fooCards.map { it.ownerLabel }.toSet())
        val mainCard = fooCards.first { it.lane == 0 }
        assertNull(mainCard.subSessionId)
        val sub2Card = fooCards.first { it.lane == 2 }
        assertEquals("GqReverse", sub2Card.ownerLabel)
        assertEquals("sub-2", sub2Card.subSessionId)
    }

    @Test
    fun stagesDoNotIncludeUnobservedFakePendingVerifyOrSubagents() {
        val exploreMsg = toolMsg("tool_r", "readFile", "{\"path\":\"A.kt\"}", "{\"content\":\"abc\"}")
        val model = buildExecutionVisualModel(
            turnKey = "t",
            turnMessages = listOf(exploreMsg),
            running = true,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        assertEquals(listOf(VisualStageKind.EXPLORE), model.stages.map { it.kind })
        assertFalse(model.stages.any { it.status == VisualStageStatus.PENDING })
    }

    @Test
    fun failedCommandExitCodeMarksVerifyFailedAndExtractsStdout() {
        val args = "{\"command\":\"./gradlew test\"}"
        val content = "{\"status\":\"error\",\"data\":{\"command\":\"./gradlew test\",\"exit_code\":1,\"output\":\"FAIL: 3 tests failed\"}}"
        val msg = toolMsg("tool_b", "Bash", args, content, isError = true)
        val model = buildExecutionVisualModel(
            turnKey = "t",
            turnMessages = listOf(msg),
            running = true,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        val verify = model.stages.first { it.kind == VisualStageKind.VERIFY }
        assertEquals(VisualStageStatus.FAILED, verify.status)
        assertEquals("./gradlew test", model.terminalCommand)
        assertEquals(listOf("FAIL: 3 tests failed"), model.terminalLines)
        assertFalse(model.terminalRunning)
    }

    @Test
    fun liveRunningCommandUsesAccumulatedProgressTail() {
        val rt = RunningToolOutput("tool_cmd", "l3\nl4\nl5", "Bash", "{\"command\":\"pytest -q\"}")
        val model = buildExecutionVisualModel(
            turnKey = "t",
            turnMessages = emptyList(),
            running = true,
            runningTools = listOf(rt),
            subAgents = emptyList()
        )
        assertEquals("pytest -q", model.terminalCommand)
        assertTrue(model.terminalRunning)
        assertEquals(listOf("l3", "l4", "l5"), model.terminalLines)
        assertEquals(VisualStageStatus.RUNNING, model.stages.first { it.kind == VisualStageKind.VERIFY }.status)
    }

    @Test
    fun selectRelevantSubAgentsFiltersByTurnTimeAndSessionParent() {
        val cards = mapOf(
            "old-sub" to subAgent("old-sub", "Old", SubAgentCardStatus.COMPLETED, startedAt = 1_000L),
            "cur-sub-a" to subAgent("cur-sub-a", "NewA", SubAgentCardStatus.RUNNING, startedAt = 50_000L),
            "cur-sub-b" to subAgent("cur-sub-b", "NewB", SubAgentCardStatus.RUNNING, startedAt = 51_000L)
        )
        val turnMessages = listOf(
            AgentUIMessage(id = "u1", role = MessageRole.USER, content = "go", timestamp = 49_000L)
        )
        val selected = selectRelevantSubAgents(
            cards = cards,
            turnMessages = turnMessages,
            turnStartedAtMs = 49_000L,
            childSessionIdsForCurrentSession = setOf("cur-sub-a", "cur-sub-b", "old-sub")
        )
        assertEquals(listOf("cur-sub-a", "cur-sub-b"), selected.map { it.subSessionId })

        val wrongParent = selectRelevantSubAgents(
            cards = cards,
            turnMessages = turnMessages,
            turnStartedAtMs = 49_000L,
            childSessionIdsForCurrentSession = setOf("someone-elses-sub")
        )
        assertTrue(wrongParent.isEmpty())
    }

    @Test
    fun middleEllipsisKeepsTailExtensionAndRespectsMax() {
        val s = middleEllipsis("app/src/main/java/com/aicode/feature/AgentWorkflowRunner.kt", 28)
        assertEquals(28, s.length)
        assertTrue(s.contains("…"))
        assertTrue(s.endsWith(".kt"))
        assertEquals("abc", middleEllipsis("abc", 10))
        assertNotNull(middleEllipsis("abcdef", 3))
    }

    @Test
    fun pendingPlaceholderIsNotRenderedAsTerminalOutput() {
        assertEquals("", commandOutputFromResult("[running] Bash 执行中…"))
        assertEquals("", commandOutputFromResult("  ⏳ 执行中"))
        val realJson = """{"status":"success","data":{"output":"hello\nworld"}}"""
        assertEquals("hello\nworld", commandOutputFromResult(realJson))

        val messages = listOf(
            toolMsg("t1", "Bash", """{"command":"./gradlew test"}""", "[running] Bash 执行中…", timestamp = 2_000L)
        )
        val model = buildExecutionVisualModel(
            turnKey = "turn:p",
            turnMessages = messages,
            running = true,
            runningTools = listOf(RunningToolOutput("t1", "", "Bash", """{"command":"./gradlew test"}""")),
            subAgents = emptyList()
        )
        assertEquals("./gradlew test", model.terminalCommand)
        assertEquals(emptyList<String>(), model.terminalLines)
        assertTrue(model.terminalRunning)
    }
}
