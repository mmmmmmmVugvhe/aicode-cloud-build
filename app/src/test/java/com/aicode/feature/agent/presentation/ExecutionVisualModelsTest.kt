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

    @Test
    fun thoughtsAreCollectedPerLaneAndMarkedRunningOnlyForActiveLane() {
        val mainMsgs = listOf(
            AgentUIMessage(id = "a1", role = MessageRole.ASSISTANT, content = "中间说明", reasoning = "先分析结构", timestamp = 1_000L),
            AgentUIMessage(id = "a2", role = MessageRole.ASSISTANT, content = "第二步", reasoning = "再检查细节", timestamp = 2_000L)
        )
        val childMsgs = mapOf(
            "child_1" to listOf(
                AgentUIMessage(id = "ca1", role = MessageRole.ASSISTANT, content = "子任务思考", reasoning = "子代理思考内容", timestamp = 1_500L)
            )
        )
        val model = buildExecutionVisualModel(
            turnKey = "turn:th",
            turnMessages = mainMsgs,
            running = true,
            runningTools = emptyList(),
            subAgents = listOf(subAgent("child_1", "Explore")),
            childRecentMessages = childMsgs,
            runningSessionIds = setOf("child_1")
        )
        assertEquals(3, model.thoughts.size)
        assertEquals("先分析结构", model.thoughts[0].text)
        assertFalse(model.thoughts[0].isRunning)
        val mainLast = model.thoughts.first { it.text == "再检查细节" }
        assertTrue("主会话在跑，其最后一条思考应标为思考中", mainLast.isRunning)
        val childLast = model.thoughts.first { it.text == "子代理思考内容" }
        assertTrue("子会话在 runningSessionIds 中，其思考也应独立标记为思考中", childLast.isRunning)
        assertEquals("Explore", childLast.ownerLabel)
    }

    @Test
    fun allToolKindsBecomeActionsAndPendingPlaceholderNeverLeaks() {
        val msgs = listOf(
            toolMsg("t1", "readFile", """{"path":"src/Foo.kt"}""", "line1\nline2", timestamp = 1_000L),
            toolMsg("t2", "search", """{"pattern":"TerminalPreviewBlock"}""", "found at 496", timestamp = 2_000L),
            toolMsg("t3", "Bash", """{"command":"ls -la"}""", "[running] Bash 执行中…", timestamp = 3_000L),
            toolMsg("t4", "editFile", """{"path":"src/Bar.kt","old_string":"a","new_string":"b"}""", "{\"status\":\"success\",\"message\":\"ok\"}", timestamp = 4_000L),
            toolMsg("t5", "task", """{"description":"审查模块"}""", "done", timestamp = 5_000L),
            toolMsg("t6", "mcp__adbz__adb_shell", """{"command":"getprop ro.build.version.release"}""", "15", timestamp = 6_000L)
        )
        val model = buildExecutionVisualModel(
            turnKey = "turn:act",
            turnMessages = msgs,
            running = true,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        assertEquals(6, model.actions.size)
        assertEquals(VisualActionKind.READ_FILE, model.actions[0].kind)
        assertEquals("读取 Foo.kt", model.actions[0].title)
        assertEquals(VisualActionKind.SEARCH, model.actions[1].kind)
        assertTrue(model.actions[1].title.contains("TerminalPreviewBlock"))
        val pendingCmd = model.actions[2]
        assertEquals(VisualActionKind.COMMAND, pendingCmd.kind)
        assertEquals("ls -la", pendingCmd.summary)
        assertEquals(VisualActionStatus.RUNNING, pendingCmd.status)
        assertEquals("运行轮中 pending 占位文本绝不能作为输出", emptyList<String>(), pendingCmd.outputLines)
        assertTrue(model.actions[3].title.contains("Bar.kt"))
        assertEquals(VisualActionKind.SUBAGENT, model.actions[4].kind)
        assertEquals(VisualActionKind.COMMAND, model.actions[5].kind)
        assertEquals("getprop ro.build.version.release", model.actions[5].summary)
    }

    @Test
    fun liveRunningToolsWithoutPersistedRowsAppearOnceAndDeduplicate() {
        val rt = RunningToolOutput("live_t1", "", "Bash", """{"command":"./gradlew test"}""")
        val first = buildExecutionVisualModel(
            turnKey = "turn:live",
            turnMessages = emptyList(),
            running = true,
            runningTools = listOf(rt),
            subAgents = emptyList()
        )
        assertEquals(1, first.actions.size)
        assertEquals(VisualActionStatus.RUNNING, first.actions[0].status)
        assertEquals("./gradlew test", first.actions[0].summary)
        assertTrue(first.actions[0].outputLines.isEmpty())

        val persisted = listOf(toolMsg("live_t1", "Bash", """{"command":"./gradlew test"}""", "OK", timestamp = 20_000L))
        val second = buildExecutionVisualModel(
            turnKey = "turn:live",
            turnMessages = persisted,
            running = true,
            runningTools = listOf(rt),
            subAgents = emptyList()
        )
        assertEquals("已落库的同一工具不能在 actions 里重复出现", 1, second.actions.size)
        assertEquals(VisualActionStatus.DONE, second.actions[0].status)
    }

    @Test
    fun teamRunMapsCoordinatorAndWorkersIntoLanesAndFiltersUnrelatedTeams() {
        val team = com.aicode.feature.agent.domain.team.TeamRun(
            id = "team_1",
            rootSessionId = "sA",
            coordinatorSessionId = "sB",
            goal = "修复画布执行可视化",
            status = com.aicode.feature.agent.domain.team.TeamStatus.RUNNING,
            createdAt = 50_000L,
            updatedAt = 50_000L,
            tasks = listOf(
                com.aicode.feature.agent.domain.team.TeamTask(
                    id = "task1", title = "改模型层", prompt = "", readOnly = false,
                    status = com.aicode.feature.agent.domain.team.TeamTaskStatus.RUNNING, sessionId = "sC1"
                ),
                com.aicode.feature.agent.domain.team.TeamTask(
                    id = "task2", title = "调研界面", prompt = "", readOnly = true,
                    status = com.aicode.feature.agent.domain.team.TeamTaskStatus.ACCEPTED, sessionId = "sC2"
                )
            )
        )
        val unrelated = team.copy(id = "team_2", rootSessionId = "otherA", coordinatorSessionId = "otherB")
        val childMsgs = mapOf(
            "sB" to listOf(
                AgentUIMessage(id = "b1", role = MessageRole.ASSISTANT, content = "分派", reasoning = "B协调思考：先拆任务", timestamp = 51_000L)
            ),
            "sC1" to listOf(
                toolMsg("c1_edit", "editFile", """{"path":"src/CWorker.kt","old_string":"x","new_string":"y"}""", "{\"status\":\"success\"}", timestamp = 52_000L)
            ),
            "otherB" to listOf(
                AgentUIMessage(id = "ob1", role = MessageRole.ASSISTANT, content = "别的团队", reasoning = "别的团队思考不应混入", timestamp = 53_000L)
            )
        )
        val model = buildExecutionVisualModel(
            turnKey = "turn:team",
            turnMessages = emptyList(),
            running = false,
            runningTools = emptyList(),
            subAgents = emptyList(),
            childRecentMessages = childMsgs,
            teamRuns = listOf(team, unrelated),
            currentSessionId = "sA",
            runningSessionIds = setOf("sB", "sC1")
        )
        assertEquals(4, model.teamLanes.size)
        assertEquals("A·主会话", model.teamLanes[0].roleTag)
        assertEquals("B·协调", model.teamLanes[1].roleTag)
        assertEquals("C·执行", model.teamLanes[2].roleTag)
        assertEquals("C·调研", model.teamLanes[3].roleTag)
        val laneC1 = model.teamLanes.first { it.title == "改模型层" }
        val laneC2 = model.teamLanes.first { it.title == "调研界面" }
        assertTrue("C1 会话在跑，即使主会话不 busy 也应显示运行中", laneC1.running)
        assertTrue(model.teamLanes[1].running)
        assertFalse("C2 已验收且无运行状态，不应误报运行中", laneC2.running)

        val cFile = model.files.firstOrNull { it.name == "CWorker.kt" }
        assertNotNull("C 执行会话修改的文件应进入画布文件卡", cFile)
        assertEquals("sC1", cFile!!.subSessionId)
        assertEquals(laneC1.lane, cFile.lane)
        assertTrue("B 的思考应进入思考流", model.thoughts.any { it.text == "B协调思考：先拆任务" })
        assertFalse("不属于当前会话的其它团队思考不能串进来", model.thoughts.any { it.text.contains("别的团队") })
    }

    @Test
    fun terminalHistoryCollectsMultipleCommandsWithoutPlaceholders() {
        val msgs = listOf(
            toolMsg("c1", "Bash", """{"command":"echo one"}""", "{\"status\":\"success\",\"data\":{\"output\":\"one\"},\"exit_code\":0}", timestamp = 1_000L),
            toolMsg("c2", "Bash", """{"command":"echo two"}""", "[running] Bash 执行中…", timestamp = 2_000L)
        )
        val model = buildExecutionVisualModel(
            turnKey = "turn:term",
            turnMessages = msgs,
            running = true,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        assertEquals(2, model.terminals.size)
        assertEquals("echo one", model.terminals[0].command)
        assertEquals(listOf("one"), model.terminals[0].outputLines)
        assertEquals("echo two", model.terminals[1].command)
        assertEquals(emptyList<String>(), model.terminals[1].outputLines)
        assertEquals("最新命令预览同步取最后一条", "echo two", model.terminalCommand)
    }

    @Test
    fun historicalTurnProducesCompletedThoughtsAndDurations() {
        val msgs = listOf(
            AgentUIMessage(id = "h1", role = MessageRole.ASSISTANT, content = "结论", reasoning = "历史思考", timestamp = 1_000L),
            toolMsg("h2", "Bash", """{"command":"true"}""", "{\"status\":\"success\",\"data\":{\"output\":\"ok\"}}", timestamp = 2_000L).copy(durationMillis = 120)
        )
        val model = buildExecutionVisualModel(
            turnKey = "turn:hist",
            turnMessages = msgs,
            running = false,
            runningTools = emptyList(),
            subAgents = emptyList()
        )
        assertTrue(model.thoughts.isNotEmpty())
        assertFalse(model.thoughts.all { it.isRunning })
        assertEquals(VisualActionStatus.DONE, model.actions.first().status)
        assertEquals(120L, model.actions.first().durationMs)
    }
}
