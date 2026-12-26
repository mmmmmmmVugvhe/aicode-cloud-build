package com.aicode.feature.agent.presentation

import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.team.TeamRun
import com.aicode.feature.agent.domain.team.TeamStatus
import com.aicode.feature.agent.domain.team.TeamTaskStatus
import com.aicode.feature.agent.presentation.component.parseEditDiff
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.contentOrNull

internal enum class ToolVisualKind { FILE_WRITE, EXPLORE, VERIFY, SUBAGENT, OTHER }

internal fun toolKindFor(toolName: String?): ToolVisualKind {
    val name = toolName?.trim().orEmpty()
    return when (name) {
        "writeFile", "editFile", "multi_edit", "str_replace", "apply_patch", "write", "edit" -> ToolVisualKind.FILE_WRITE
        "task" -> ToolVisualKind.SUBAGENT
        "readFile", "search", "list", "rs", "grep", "find", "Glob", "Grep", "Read", "Search" -> ToolVisualKind.EXPLORE
        "Bash", "ExecuteCommand", "Terminal", "execute_command", "run_command", "shell" -> ToolVisualKind.VERIFY
        else -> when {
            name.contains("terminal", ignoreCase = true) || name.contains("command", ignoreCase = true) ||
                name.equals("bash", ignoreCase = true) || name.equals("shell", ignoreCase = true) -> ToolVisualKind.VERIFY
            name.contains("read", ignoreCase = true) || name.contains("search", ignoreCase = true) ||
                name.contains("grep", ignoreCase = true) || name.contains("glob", ignoreCase = true) ||
                name.contains("list", ignoreCase = true) || name.contains("find", ignoreCase = true) -> ToolVisualKind.EXPLORE
            else -> ToolVisualKind.OTHER
        }
    }
}

internal fun toolPathFromArgs(argsJson: String?): String? {
    if (argsJson.isNullOrBlank()) return null
    parseFullObject(argsJson)?.let { obj ->
        for (key in listOf("path", "file_path", "file", "filename", "target_file")) {
            val v = (obj[key] as? JsonPrimitive)?.contentOrNull
            if (!v.isNullOrBlank()) return v
        }
    }
    for (key in listOf("path", "file_path", "file", "filename", "target_file")) {
        val v = PartialToolArgsReader.stringField(argsJson, key)
        if (!v.isNullOrBlank()) return v
    }
    return null
}

private val COMMAND_TOOL_NAMES = setOf(
    "Bash", "ExecuteCommand", "Terminal", "execute_command", "run_command", "shell"
)

internal fun isCommandTool(toolName: String?): Boolean =
    toolName != null && (toolName in COMMAND_TOOL_NAMES || toolKindFor(toolName) == ToolVisualKind.VERIFY)

internal fun commandFromToolArgs(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    parseFullObject(raw)?.let { obj ->
        for (key in listOf("command", "cmd", "script")) {
            val v = (obj[key] as? JsonPrimitive)?.contentOrNull
            if (!v.isNullOrBlank()) return v.trim()
        }
    }
    for (key in listOf("command", "cmd", "script")) {
        val v = PartialToolArgsReader.stringField(raw, key)
        if (!v.isNullOrBlank()) return v.trim()
    }
    return null
}

internal fun commandOutputFromResult(content: String?): String {
    if (content.isNullOrBlank()) return ""
    val trimmedStart = content.trimStart()
    if (trimmedStart.startsWith(SessionUseCase.PENDING_TOOL_MARKER) ||
        trimmedStart.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
    ) {
        return ""
    }
    val obj = parseTransportData(trimmedStart)
    if (obj != null) {
        for (key in listOf("output", "stdout", "content", "text")) {
            val v = (obj[key] as? JsonPrimitive)?.contentOrNull
            if (!v.isNullOrBlank()) return v
        }
        if (obj["output"] != null || obj["exit_code"] != null || obj["status"] != null) return ""
    }
    val trimmed = content.trim()
    return if (trimmed.startsWith("{") && trimmed.endsWith("}")) "" else trimmed
}

internal fun extractCommandFromToolResult(content: String?): String? {
    val data = parseTransportData(content?.trim().orEmpty()) ?: return null
    val cmd = (data["command"] as? JsonPrimitive)?.contentOrNull
    return cmd?.trim()?.takeIf { it.isNotBlank() }
}

internal fun middleEllipsis(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    if (maxChars <= 3) return text.take(maxChars)
    val keep = maxChars - 1
    val head = (keep + 1) / 2
    val tail = keep - head
    return text.substring(0, head) + "…" + if (tail > 0) text.takeLast(tail) else ""
}

private fun parseFullObject(raw: String): JsonObject? = runCatching {
    Json.parseToJsonElement(raw.trim()).let { it as? JsonObject }
}.getOrNull()

private fun parseTransportData(raw: String): JsonObject? {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start < 0 || end <= start) return null
    val root = runCatching { Json.parseToJsonElement(raw.substring(start, end + 1)) as? JsonObject }.getOrNull() ?: return null
    val data = root["data"] as? JsonObject
    return if (data != null && root["status"] != null) data else root
}

/**
 * 容错提取被截断（如 argsPreview 的 500 字符截断）的 JSON 字符串字段。
 * 字符串字面量整体跳过，因此 value 文本内部出现的 "path": 不会被误判为字段名。
 */
internal object PartialToolArgsReader {
    private class StringScan(val value: String, val endIndex: Int, val closed: Boolean)

    private fun scanString(raw: String, quoteIndex: Int): StringScan {
        val sb = StringBuilder()
        var i = quoteIndex + 1
        while (i < raw.length) {
            val c = raw[i]
            if (c == '"') return StringScan(sb.toString(), i + 1, true)
            if (c == '\\') {
                if (i + 1 >= raw.length) return StringScan(sb.toString(), raw.length, false)
                when (val esc = raw[i + 1]) {
                    '"', '\\', '/', '\'' -> sb.append(esc)
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'u' -> {
                        if (i + 6 > raw.length) return StringScan(sb.toString(), raw.length, false)
                        val hex = raw.substring(i + 2, i + 6)
                        if (!hex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
                            return StringScan(sb.toString(), raw.length, false)
                        }
                        sb.append(hex.toInt(16).toChar())
                        i += 6
                        continue
                    }
                    else -> sb.append(esc)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return StringScan(sb.toString(), raw.length, false)
    }

    fun stringField(raw: String, fieldName: String): String? {
        var i = 0
        while (i < raw.length) {
            if (raw[i] != '"') {
                i++
                continue
            }
            val keyScan = scanString(raw, i)
            i = keyScan.endIndex
            if (!keyScan.closed || keyScan.value != fieldName) continue
            var j = i
            while (j < raw.length && raw[j].isWhitespace()) j++
            if (j >= raw.length) return null
            if (raw[j] != ':') continue
            j++
            while (j < raw.length && raw[j].isWhitespace()) j++
            if (j >= raw.length || raw[j] != '"') continue
            return scanString(raw, j).value
        }
        return null
    }

    /** 按出现顺序返回 old_string / new_string 字段的值，用于 editFile 流式/截断参数预览。 */
    fun editPairs(raw: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var i = 0
        while (i < raw.length) {
            if (raw[i] != '"') {
                i++
                continue
            }
            val keyScan = scanString(raw, i)
            i = keyScan.endIndex
            if (!keyScan.closed || (keyScan.value != "old_string" && keyScan.value != "new_string")) continue
            var j = i
            while (j < raw.length && raw[j].isWhitespace()) j++
            if (j >= raw.length || raw[j] != ':') continue
            j++
            while (j < raw.length && raw[j].isWhitespace()) j++
            if (j >= raw.length || raw[j] != '"') continue
            val v = scanString(raw, j)
            out.add(keyScan.value to v.value)
            i = v.endIndex
            if (!v.closed) break
        }
        return out
    }
}

internal enum class VisualStageKind { EXPLORE, MODIFY, SUBAGENTS, VERIFY }

internal enum class VisualStageStatus { DONE, RUNNING, PENDING, FAILED }

internal data class VisualStageItem(
    val kind: VisualStageKind,
    val status: VisualStageStatus,
    val count: Int,
    val secondaryCount: Int = 0
)

internal enum class VisualLineKind { CONTEXT, ADD, REMOVE }

internal data class VisualCodeLine(
    val lineNo: Int,
    val text: String,
    val kind: VisualLineKind
)

internal enum class VisualFileStatus { WRITING, WRITTEN, ERROR }

internal data class VisualFileItem(
    val key: String,
    val path: String,
    val name: String,
    val dirPath: String,
    val status: VisualFileStatus,
    val lane: Int,
    val ownerLabel: String?,
    val subSessionId: String?,
    val added: Int,
    val removed: Int,
    val statsKnown: Boolean,
    val lines: List<VisualCodeLine>
)

internal data class VisualSubAgentItem(
    val subSessionId: String,
    val agentName: String?,
    val title: String,
    val status: SubAgentCardStatus,
    val lane: Int,
    val latestProgress: String?,
    val changedFiles: List<String>,
    val startedAtMs: Long?
)

internal enum class VisualActionKind { COMMAND, WRITE_FILE, READ_FILE, SEARCH, SUBAGENT, TEAM, PLAN_TODO, OTHER }

internal enum class VisualActionStatus { RUNNING, DONE, ERROR, STOPPED }

internal data class VisualThoughtItem(
    val id: String,
    val text: String,
    val ownerLabel: String,
    val lane: Int,
    val timestampMs: Long,
    val isRunning: Boolean
)

internal data class VisualActionItem(
    val id: String,
    val toolName: String,
    val kind: VisualActionKind,
    val title: String,
    val summary: String,
    val outputLines: List<String>,
    val status: VisualActionStatus,
    val durationMs: Long?,
    val lane: Int,
    val ownerLabel: String,
    val subSessionId: String?,
    val timestampMs: Long
)

internal data class VisualTeamLaneItem(
    val key: String,
    val roleTag: String,
    val title: String,
    val sessionId: String?,
    val statusLabel: String,
    val running: Boolean,
    val lane: Int,
    val latestAction: String?
)

internal data class VisualTerminalEntry(
    val id: String,
    val command: String,
    val outputLines: List<String>,
    val running: Boolean,
    val ownerLabel: String
)

internal data class ExecutionVisualModel(
    val turnKey: String,
    val running: Boolean,
    val activeFileName: String?,
    val stages: List<VisualStageItem>,
    val files: List<VisualFileItem>,
    val subAgents: List<VisualSubAgentItem>,
    val terminalCommand: String?,
    val terminalLines: List<String>,
    val terminalRunning: Boolean,
    val thoughts: List<VisualThoughtItem> = emptyList(),
    val actions: List<VisualActionItem> = emptyList(),
    val teamLanes: List<VisualTeamLaneItem> = emptyList(),
    val terminals: List<VisualTerminalEntry> = emptyList()
)

private data class SessionSlice(
    val sessionId: String?,
    val messages: List<AgentUIMessage>,
    val runningTools: List<RunningToolOutput>,
    val ownerLabel: String?,
    val lane: Int,
    val laneOrder: Int,
    val childSessionId: String?,
    val turnStartedAtMs: Long
)

/**
 * 把本轮消息、当前会话实时工具与子代理卡片合成为可视化模型。
 * 所有代码行与增删统计均来自真实工具参数或落库结果（parseEditDiff），不生成示例/占位代码。
 */
internal fun buildExecutionVisualModel(
    turnKey: String,
    turnMessages: List<AgentUIMessage>,
    running: Boolean,
    runningTools: List<RunningToolOutput>,
    subAgents: List<SubAgentCardState>,
    childRunningTools: Map<String, Map<String, RunningToolOutput>> = emptyMap(),
    childRecentMessages: Map<String, List<AgentUIMessage>> = emptyMap(),
    teamRuns: List<TeamRun> = emptyList(),
    currentSessionId: String? = null,
    runningSessionIds: Set<String> = emptySet(),
    sessionLabels: Map<String, String> = emptyMap()
): ExecutionVisualModel {
    val rootSlice = SessionSlice(
        sessionId = null,
        messages = turnMessages,
        runningTools = runningTools,
        ownerLabel = null,
        lane = 0,
        laneOrder = 0,
        childSessionId = null,
        turnStartedAtMs = turnMessages.firstOrNull()?.timestamp ?: 0L
    )
    val subSlices = subAgents.mapIndexed { index, sa ->
        val completedToolIds = childRecentMessages[sa.subSessionId].orEmpty()
            .filter { it.role == MessageRole.TOOL }.map { it.id }.toHashSet()
        val liveForChild = childRunningTools[sa.subSessionId].orEmpty().values
            .filter { it.messageId !in completedToolIds }
        SessionSlice(
            sessionId = sa.subSessionId,
            messages = childRecentMessages[sa.subSessionId].orEmpty(),
            runningTools = liveForChild,
            ownerLabel = sa.agentName,
            lane = index + 1,
            laneOrder = index + 1,
            childSessionId = sa.subSessionId,
            turnStartedAtMs = sa.startedAt
        )
    }

    val fileCards = LinkedHashMap<String, VisualFileItem>()
    val fileRecency = HashMap<String, Long>()
    var exploreCount = 0
    var latestCommand: String? = null
    var latestCommandOutput: String = ""
    var latestCommandRunning = false
    var verifySeen = false
    var verifyFailed = false
    var verifyRunning = false
    var sequence = 0L

    val activeTeam = relatedTeamForCanvas(teamRuns, currentSessionId, subAgents, childRecentMessages)
    val teamSessionLane = HashMap<String, Int>()
    var laneCursor = subSlices.size + 1
    val teamSlices = ArrayList<SessionSlice>()
    val teamSliceTeamIds = HashMap<String, Set<String>>()
    if (activeTeam != null) {
        val minTimestamp = activeTeam.createdAt - 10_000L
        fun addTeamSessionSlice(sid: String?, label: String) {
            if (sid.isNullOrBlank() || teamSessionLane.containsKey(sid)) return
            val lane = laneCursor++
            teamSessionLane[sid] = lane
            val allMsgs = childRecentMessages[sid].orEmpty().filter { !it.isCompactionFailure && it.timestamp >= minTimestamp }
            val completedToolIds = allMsgs.filter { it.role == MessageRole.TOOL }.mapTo(HashSet()) { it.id }
            val live = childRunningTools[sid].orEmpty().values.filter { it.messageId !in completedToolIds }
            teamSlices += SessionSlice(
                sessionId = sid,
                messages = allMsgs,
                runningTools = live,
                ownerLabel = label,
                lane = lane,
                laneOrder = lane,
                childSessionId = sid,
                turnStartedAtMs = minTimestamp
            )
        }
        addTeamSessionSlice(activeTeam.coordinatorSessionId, sessionLabels[activeTeam.coordinatorSessionId] ?: "B·协调")
        for (task in activeTeam.tasks) {
            val execSid = task.activeSessionId ?: task.sessionId
            addTeamSessionSlice(execSid, "C·" + task.title.take(10))
            val revSid = task.reviewSessionId
            if (!revSid.isNullOrBlank() && revSid != execSid &&
                (task.status == TeamTaskStatus.AWAITING_REVIEW || revSid in runningSessionIds ||
                    childRecentMessages[revSid].orEmpty().any { it.timestamp >= minTimestamp })
            ) {
                addTeamSessionSlice(revSid, "审查·" + task.title.take(8))
            }
        }
    }

    val slices = listOf(rootSlice) + subSlices + teamSlices
    for (slice in slices) {
        val runningIds = slice.runningTools.mapTo(HashSet()) { it.messageId }

        for (m in slice.messages) {
            if (m.isCompactionFailure) continue
            if (m.role != MessageRole.TOOL) continue
            val isPendingContent = m.content.startsWith(SessionUseCase.PENDING_TOOL_MARKER) ||
                m.content.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
            val inProgress = m.id in runningIds || (running && isPendingContent)
            val kind = toolKindFor(m.toolName)
            sequence++
            when (kind) {
                ToolVisualKind.EXPLORE -> exploreCount++
                ToolVisualKind.VERIFY -> {
                    if (isCommandTool(m.toolName)) {
                        verifySeen = true
                        latestCommand = commandFromToolArgs(m.toolArgs) ?: extractCommandFromToolResult(m.content) ?: latestCommand
                        latestCommandOutput = commandOutputFromResult(m.content)
                        if (inProgress) {
                            verifyRunning = true
                            latestCommandRunning = true
                        } else {
                            latestCommandRunning = false
                            if (m.isError || looksLikeFailureExit(m.content)) verifyFailed = true
                            else verifyFailed = false
                        }
                    }
                }
                ToolVisualKind.FILE_WRITE -> {
                    val rawLinesFromPreview = previewLinesFromArgs(toolName = m.toolName, rawArgs = m.toolArgs)
                    val fallbackPath = toolPathFromArgs(m.toolArgs)
                    val diff = if (!m.isError) runCatching { parseEditDiff(m.content) }.getOrNull() else null
                    val path = diff?.path?.takeIf { it.isNotBlank() } ?: fallbackPath.orEmpty()
                    if (path.isNotBlank()) {
                        val status = when {
                            m.isError -> VisualFileStatus.ERROR
                            inProgress -> VisualFileStatus.WRITING
                            else -> VisualFileStatus.WRITTEN
                        }
                        val lines = if (diff != null) linesFromHunks(diff.hunks.map { it.startLine to it.diff })
                            else rawLinesFromPreview.ifEmpty { emptyList() }
                        val added = diff?.added ?: if (status == VisualFileStatus.WRITING) 0 else lines.count { it.kind == VisualLineKind.ADD }
                        val removed = diff?.removed ?: if (status == VisualFileStatus.WRITING) 0 else lines.count { it.kind == VisualLineKind.REMOVE }
                        val key = path + "#" + (slice.ownerLabel ?: "main")
                        val previous = fileCards[key]
                        val mergedLines = if (status == VisualFileStatus.WRITING && lines.size < (previous?.lines?.size ?: 0) && diff == null) {
                            previous?.lines ?: lines
                        } else lines
                        fileCards[key] = VisualFileItem(
                            key = key,
                            path = path,
                            name = path.substringAfterLast('/'),
                            dirPath = path.substringBeforeLast('/', ""),
                            status = status,
                            lane = slice.lane,
                            ownerLabel = slice.ownerLabel,
                            subSessionId = slice.childSessionId,
                            added = if (status == VisualFileStatus.WRITING && diff == null) 0 else added,
                            removed = if (status == VisualFileStatus.WRITING && diff == null) 0 else removed,
                            statsKnown = status != VisualFileStatus.WRITING || diff != null,
                            lines = mergedLines
                        )
                        fileRecency[key] = sequence
                    }
                }
                else -> Unit
            }
        }

        // 正在执行但尚未产生 TOOL 结果行的写文件 / 命令工具（模型已发 ToolCallStarted）。
        for (rt in slice.runningTools) {
            val alreadyInMessages = slice.messages.any { it.id == rt.messageId && it.role == MessageRole.TOOL && !it.isCompactionFailure }
            if (alreadyInMessages) continue // 已在上面按 TOOL 消息处理过
            val kind = toolKindFor(rt.toolName)
            sequence++
            if (kind == ToolVisualKind.FILE_WRITE) {
                val path = toolPathFromArgs(rt.toolArgs).orEmpty()
                if (path.isBlank()) continue
                val key = path + "#" + (slice.ownerLabel ?: "main")
                val prev = fileCards[key]
                val preview = previewLinesFromArgs(rt.toolName, rt.toolArgs).takeLast(24)
                val lane = slice.lane
                fileCards[key] = VisualFileItem(
                    key = key,
                    path = path,
                    name = path.substringAfterLast('/'),
                    dirPath = path.substringBeforeLast('/', ""),
                    status = VisualFileStatus.WRITING,
                    lane = lane,
                    ownerLabel = slice.ownerLabel,
                    subSessionId = slice.childSessionId,
                    added = 0,
                    removed = 0,
                    statsKnown = false,
                    lines = if (preview.isNotEmpty()) preview else prev?.lines.orEmpty()
                )
                fileRecency[key] = sequence
            } else if (isCommandTool(rt.toolName)) {
                verifySeen = true
                verifyRunning = true
                latestCommand = commandFromToolArgs(rt.toolArgs) ?: latestCommand
                if (rt.text.isNotBlank()) latestCommandOutput = rt.text
                latestCommandRunning = true
            }
        }
    }

    val orderedFiles = fileCards.values.sortedBy { fileRecency[it.key] ?: 0L }
    val activeWriting = orderedFiles.lastOrNull { it.status == VisualFileStatus.WRITING }

    val stages = buildList {
        if (exploreCount > 0) {
            val modifyStarted = orderedFiles.isNotEmpty()
            add(
                VisualStageItem(
                    kind = VisualStageKind.EXPLORE,
                    status = if (running && !modifyStarted && orderedFiles.isEmpty() && verifySeen.not()) VisualStageStatus.RUNNING else VisualStageStatus.DONE,
                    count = exploreCount
                )
            )
        }
        if (orderedFiles.isNotEmpty()) {
            val anyWriting = orderedFiles.any { it.status == VisualFileStatus.WRITING }
            val anyError = orderedFiles.all { it.status == VisualFileStatus.ERROR }
            add(
                VisualStageItem(
                    kind = VisualStageKind.MODIFY,
                    status = when {
                        anyError -> VisualStageStatus.FAILED
                        anyWriting || (running && !verifySeen && subAgents.isEmpty()) -> VisualStageStatus.RUNNING
                        else -> VisualStageStatus.DONE
                    },
                    count = orderedFiles.map { it.path }.distinct().size,
                    secondaryCount = orderedFiles.sumOf { if (it.statsKnown) it.added else 0 }
                )
            )
        }
        if (subAgents.isNotEmpty()) {
            val runningCount = subAgents.count { it.status == SubAgentCardStatus.RUNNING }
            add(
                VisualStageItem(
                    kind = VisualStageKind.SUBAGENTS,
                    status = when {
                        runningCount > 0 || (running && runningCount == 0) -> VisualStageStatus.RUNNING
                        subAgents.all { it.status == SubAgentCardStatus.FAILED } -> VisualStageStatus.FAILED
                        else -> VisualStageStatus.DONE
                    },
                    count = runningCount,
                    secondaryCount = subAgents.size
                )
            )
        }
        if (verifySeen) {
            add(
                VisualStageItem(
                    kind = VisualStageKind.VERIFY,
                    status = when {
                        verifyRunning -> VisualStageStatus.RUNNING
                        verifyFailed -> VisualStageStatus.FAILED
                        else -> VisualStageStatus.DONE
                    },
                    count = 1
                )
            )
        }
    }

    val subItems = subAgents.mapIndexed { idx, sa ->
        VisualSubAgentItem(
            subSessionId = sa.subSessionId,
            agentName = sa.agentName,
            title = sa.title,
            status = sa.status,
            lane = idx + 1,
            latestProgress = sa.latestProgress,
            changedFiles = sa.changedFiles,
            startedAtMs = sa.startedAt
        )
    }

    val tailLines = latestCommandOutput.lineSequence()
        .map { it.trimEnd() }
        .filter { it.isNotBlank() }
        .toList()
        .takeLast(5)

    val defaultOwner = "主 Agent"
    val thoughts = ArrayList<VisualThoughtItem>()
    for (slice in slices) {
        val sliceRunning = if (slice.childSessionId == null) {
            running
        } else {
            slice.childSessionId in runningSessionIds || slice.runningTools.isNotEmpty()
        }
        val sliceThoughts = slice.messages.filter {
            it.role == MessageRole.ASSISTANT && !it.reasoning.isNullOrBlank() &&
                !it.isCompactionMarker && !it.isContextSummary && !it.isCompactionFailure && !it.isBackgroundNotification
        }
        val lastThoughtId = sliceThoughts.lastOrNull()?.id
        for (m in sliceThoughts) {
            thoughts += VisualThoughtItem(
                id = (slice.sessionId ?: "main") + ":" + m.id,
                text = m.reasoning!!.trim(),
                ownerLabel = slice.ownerLabel ?: defaultOwner,
                lane = slice.lane,
                timestampMs = m.timestamp,
                isRunning = sliceRunning && m.id == lastThoughtId
            )
        }
    }
    val sortedThoughts = thoughts.sortedBy { it.timestampMs }

    val actions = ArrayList<VisualActionItem>()
    val terminalsInternal = ArrayList<VisualTerminalEntry>()
    var actionSeq = 0L
    for (slice in slices) {
        val runningIds = slice.runningTools.mapTo(HashSet()) { it.messageId }
        val liveByMessageId = slice.runningTools.associateBy { it.messageId }
        val sliceRunning = if (slice.childSessionId == null) {
            running
        } else {
            slice.childSessionId in runningSessionIds || slice.runningTools.isNotEmpty()
        }
        val owner = slice.ownerLabel ?: defaultOwner
        val seenIds = HashSet<String>()
        for (m in slice.messages) {
            if (m.role != MessageRole.TOOL || m.isCompactionFailure) continue
            seenIds += m.id
            actionSeq++
            val pendingPrefix = m.content.trimStart().let {
                it.startsWith(SessionUseCase.PENDING_TOOL_MARKER) || it.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
            }
            val inProgress = pendingPrefix && (sliceRunning || m.id in runningIds)
            val status = when {
                m.isError -> VisualActionStatus.ERROR
                inProgress -> VisualActionStatus.RUNNING
                m.content.contains(SessionUseCase.LEGACY_STOPPED_TOOL_MARKER) -> VisualActionStatus.STOPPED
                else -> VisualActionStatus.DONE
            }
            val (actionKind, title, summary) = visualActionSpecFor(m.toolName, m.toolArgs)
            val rawOutput = if (inProgress) {
                val liveText = liveByMessageId[m.id]?.text.orEmpty().trimStart()
                if (liveText.startsWith(SessionUseCase.PENDING_TOOL_MARKER) ||
                    liveText.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
                ) "" else liveText
            } else {
                commandOutputFromResult(m.content)
            }
            val outLines = rawOutput.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList().takeLast(30)
            val item = VisualActionItem(
                id = (slice.sessionId ?: "main") + ":" + m.id + ":" + actionSeq,
                toolName = m.toolName.orEmpty(),
                kind = actionKind,
                title = title,
                summary = summary,
                outputLines = outLines,
                status = status,
                durationMs = m.durationMillis?.toLong()?.takeIf { !inProgress && it >= 0L },
                lane = slice.lane,
                ownerLabel = owner,
                subSessionId = slice.childSessionId,
                timestampMs = m.timestamp
            )
            actions += item
            if (actionKind == VisualActionKind.COMMAND) {
                val cmd = summary.ifBlank { extractCommandFromToolResult(m.content).orEmpty() }
                if (cmd.isNotBlank()) {
                    terminalsInternal += VisualTerminalEntry(
                        id = item.id,
                        command = cmd,
                        outputLines = outLines.takeLast(8),
                        running = inProgress,
                        ownerLabel = owner
                    )
                }
            }
        }
        for (rt in slice.runningTools) {
            if (rt.messageId in seenIds) continue
            actionSeq++
            val (actionKind, title, summary) = visualActionSpecFor(rt.toolName, rt.toolArgs)
            val item = VisualActionItem(
                id = (slice.sessionId ?: "main") + ":live:" + rt.messageId + ":" + actionSeq,
                toolName = rt.toolName,
                kind = actionKind,
                title = title,
                summary = summary,
                outputLines = emptyList(),
                status = VisualActionStatus.RUNNING,
                durationMs = null,
                lane = slice.lane,
                ownerLabel = owner,
                subSessionId = slice.childSessionId,
                timestampMs = (slice.messages.lastOrNull()?.timestamp ?: 0L) + actionSeq
            )
            actions += item
            if (actionKind == VisualActionKind.COMMAND && summary.isNotBlank()) {
                terminalsInternal += VisualTerminalEntry(
                    id = item.id,
                    command = summary,
                    outputLines = emptyList(),
                    running = true,
                    ownerLabel = owner
                )
            }
        }
    }
    val sortedActions = actions.sortedBy { it.timestampMs }
    val sortedTerminals = terminalsInternal.takeLast(20)

    val teamLanes = ArrayList<VisualTeamLaneItem>()
    if (activeTeam != null) {
        val rootRunning = if (currentSessionId == null || currentSessionId == activeTeam.rootSessionId) {
            running || activeTeam.rootSessionId in runningSessionIds
        } else {
            activeTeam.rootSessionId in runningSessionIds
        }
        teamLanes += VisualTeamLaneItem(
            key = "team-a:" + activeTeam.id,
            roleTag = "A·主会话",
            title = activeTeam.goal.lineSequence().firstOrNull().orEmpty().take(28).ifBlank { activeTeam.rootSessionId },
            sessionId = activeTeam.rootSessionId,
            statusLabel = if (rootRunning) "运行中" else "在线",
            running = rootRunning,
            lane = 0,
            latestAction = sortedActions.lastOrNull { it.lane == 0 }?.title
        )
        val coordSid = activeTeam.coordinatorSessionId
        val coordLane = teamSessionLane[coordSid] ?: 1
        val coordRunning = coordSid in runningSessionIds || childRunningTools[coordSid].orEmpty().isNotEmpty()
        teamLanes += VisualTeamLaneItem(
            key = "team-b:" + activeTeam.id,
            roleTag = "B·协调",
            title = sessionLabels[coordSid] ?: "协调与验收",
            sessionId = coordSid,
            statusLabel = if (coordRunning) "运行中" else "待命",
            running = coordRunning,
            lane = coordLane,
            latestAction = sortedActions.lastOrNull { it.lane == coordLane }?.title
        )
        for (task in activeTeam.tasks) {
            val sid = task.activeSessionId ?: task.sessionId
            val lane = sid?.let { teamSessionLane[it] } ?: (laneCursor++)
            val taskRunning = task.status == TeamTaskStatus.RUNNING ||
                (sid != null && (sid in runningSessionIds || childRunningTools[sid].orEmpty().isNotEmpty()))
            val roleTag = if (task.readOnly) "C·调研" else "C·执行"
            teamLanes += VisualTeamLaneItem(
                key = "team-task:" + task.id,
                roleTag = roleTag,
                title = task.title,
                sessionId = sid,
                statusLabel = teamTaskStatusLabel(task.status),
                running = taskRunning,
                lane = lane,
                latestAction = sortedActions.lastOrNull { it.lane == lane }?.let { last ->
                    if (last.summary.isNotBlank() && last.kind == VisualActionKind.COMMAND) last.title else last.title
                }
            )
        }
    }

    return ExecutionVisualModel(
        turnKey = turnKey,
        running = running,
        activeFileName = activeWriting?.name,
        stages = stages,
        files = orderedFiles,
        subAgents = subItems,
        terminalCommand = latestCommand,
        terminalLines = tailLines,
        terminalRunning = latestCommandRunning,
        thoughts = sortedThoughts,
        actions = sortedActions,
        teamLanes = teamLanes,
        terminals = sortedTerminals
    )
}

private fun stringArgFromToolArgs(raw: String?, vararg keys: String): String? {
    if (raw.isNullOrBlank()) return null
    parseFullObject(raw)?.let { obj ->
        for (k in keys) {
            val v = (obj[k] as? JsonPrimitive)?.contentOrNull
            if (!v.isNullOrBlank()) return v.trim()
        }
    }
    for (k in keys) {
        val v = PartialToolArgsReader.stringField(raw, k)
        if (!v.isNullOrBlank()) return v.trim()
    }
    return null
}

internal fun visualActionSpecFor(toolName: String?, rawArgs: String?): Triple<VisualActionKind, String, String> {
    val name = toolName.orEmpty()
    val lower = name.lowercase()
    val toolKind = toolKindFor(toolName)
    val commandText = commandFromToolArgs(rawArgs)
    if (isCommandTool(toolName) || (commandText != null && (toolKind == ToolVisualKind.OTHER || lower.startsWith("mcp__")))) {
        return Triple(VisualActionKind.COMMAND, "执行命令", commandText.orEmpty())
    }
    when (toolKind) {
        ToolVisualKind.FILE_WRITE -> {
            val path = toolPathFromArgs(rawArgs).orEmpty()
            val fileName = path.substringAfterLast('/')
            return Triple(VisualActionKind.WRITE_FILE, if (fileName.isNotBlank()) "修改 $fileName" else "写入文件", path)
        }
        ToolVisualKind.SUBAGENT -> {
            val desc = stringArgFromToolArgs(rawArgs, "description", "title", "prompt").orEmpty().take(80)
            return Triple(VisualActionKind.SUBAGENT, "派发子代理", desc)
        }
        else -> Unit
    }
    if ("team" in lower) {
        val summary = stringArgFromToolArgs(rawArgs, "title", "goal", "task", "description", "action").orEmpty().take(100)
        return Triple(VisualActionKind.TEAM, "极速团队调度", summary)
    }
    if ("todo" in lower) {
        val summary = stringArgFromToolArgs(rawArgs, "title", "text", "subject").orEmpty().take(100)
        return Triple(VisualActionKind.PLAN_TODO, "更新待办", summary)
    }
    if (toolKind == ToolVisualKind.EXPLORE) {
        val isSearch = "search" in lower || "grep" in lower || "find" in lower || "glob" in lower || name == "rs"
        val q = stringArgFromToolArgs(rawArgs, "pattern", "query", "fragment", "keyword").orEmpty()
        val path = toolPathFromArgs(rawArgs).orEmpty()
        if (isSearch || q.isNotEmpty()) {
            val title = if (q.isNotBlank()) "搜索 ${q.take(22)}" else "搜索代码与文件"
            return Triple(VisualActionKind.SEARCH, title, path.ifBlank { q.take(120) })
        }
        val fileName = path.substringAfterLast('/')
        val title = when {
            "viewimage" in lower -> "查看图片"
            fileName.isNotBlank() -> "读取 $fileName"
            else -> "读取内容"
        }
        return Triple(VisualActionKind.READ_FILE, title, path)
    }
    val summary = stringArgFromToolArgs(rawArgs, "command", "path", "url", "description", "query", "text").orEmpty().take(120)
    return Triple(VisualActionKind.OTHER, name.ifBlank { "工具调用" }, summary)
}

internal fun teamTaskStatusLabel(status: TeamTaskStatus): String = when (status) {
    TeamTaskStatus.PENDING -> "排队中"
    TeamTaskStatus.RUNNING -> "执行中"
    TeamTaskStatus.AWAITING_REVIEW -> "待验收"
    TeamTaskStatus.ACCEPTED -> "已验收"
    TeamTaskStatus.FAILED -> "失败"
    TeamTaskStatus.BLOCKED -> "受阻"
    TeamTaskStatus.CANCELLED -> "已取消"
}

internal fun relatedTeamForCanvas(
    teamRuns: List<TeamRun>,
    currentSessionId: String?,
    subAgents: List<SubAgentCardState>,
    childRecentMessages: Map<String, List<AgentUIMessage>>
): TeamRun? {
    if (teamRuns.isEmpty()) return null
    fun TeamRun.containsSession(sid: String?): Boolean {
        if (sid == null) return false
        if (rootSessionId == sid || coordinatorSessionId == sid || sid in dispatchedSessionIds || finalReviewSessionId == sid) return true
        return tasks.any { sid == it.sessionId || sid == it.activeSessionId || sid == it.reviewSessionId }
    }
    if (currentSessionId != null) {
        teamRuns.lastOrNull { it.rootSessionId == currentSessionId }?.let { return it }
        teamRuns.lastOrNull { it.containsSession(currentSessionId) }?.let { return it }
    }
    val knownChildIds = HashSet<String>()
    subAgents.forEach { knownChildIds += it.subSessionId }
    knownChildIds += childRecentMessages.keys
    teamRuns.lastOrNull { team ->
        team.status == TeamStatus.RUNNING && (
            (currentSessionId != null && team.rootSessionId == currentSessionId) ||
                team.dispatchedSessionIds.any { it in knownChildIds } ||
                team.tasks.any { (it.sessionId != null && it.sessionId in knownChildIds) || (it.activeSessionId != null && it.activeSessionId in knownChildIds) }
        )
    }?.let { return it }
    return null
}

private fun looksLikeFailureExit(content: String): Boolean {
    val data = parseTransportData(content.trim()) ?: return false
    val exit = (data["exit_code"] as? JsonPrimitive)?.intOrNull ?: return false
    return exit != 0
}

private fun previewLinesFromArgs(toolName: String?, rawArgs: String?): List<VisualCodeLine> {
    if (rawArgs.isNullOrBlank()) return emptyList()
    val obj = parseFullObject(rawArgs)
    val normalized = toolKindFor(toolName)
    if (normalized != ToolVisualKind.FILE_WRITE) return emptyList()
    val fullContent = obj?.let { (it["content"] as? JsonPrimitive)?.contentOrNull }
    if (fullContent != null) {
        val rows = fullContent.split('\n')
        val startNo = (rows.size - 30).coerceAtLeast(0)
        return rows.drop(startNo).take(30).mapIndexed { idx, line ->
            VisualCodeLine(lineNo = startNo + idx + 1, text = line, kind = VisualLineKind.ADD)
        }
    }
    val partialContent = PartialToolArgsReader.stringField(rawArgs, "content")
    if (!partialContent.isNullOrEmpty()) {
        val rows = partialContent.split('\n')
        val startNo = (rows.size - 30).coerceAtLeast(0)
        return rows.drop(startNo).take(30).mapIndexed { idx, line ->
            VisualCodeLine(lineNo = startNo + idx + 1, text = line, kind = VisualLineKind.ADD)
        }
    }
    val pairs = PartialToolArgsReader.editPairs(rawArgs)
    if (pairs.isEmpty()) {
        val singleOld = obj?.let { (it["old_string"] as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val singleNew = obj?.let { (it["new_string"] as? JsonPrimitive)?.contentOrNull }.orEmpty()
        if (singleOld.isEmpty() && singleNew.isEmpty()) return emptyList()
        val out = ArrayList<VisualCodeLine>()
        var lineNo = 1
        singleOld.lines().take(20).forEach { out.add(VisualCodeLine(lineNo++, it, VisualLineKind.REMOVE)) }
        singleNew.lines().take(20).forEach { out.add(VisualCodeLine(lineNo++, it, VisualLineKind.ADD)) }
        return out
    }
    val out = ArrayList<VisualCodeLine>()
    var pendingOld: String? = null
    var lineNo = 1
    fun appendLines(text: String, kind: VisualLineKind) {
        val rows = text.split('\n')
        val slice = if (rows.size > 12) rows.takeLast(12) else rows
        for (r in slice) out.add(VisualCodeLine(lineNo++, r, kind))
    }
    for ((field, value) in pairs) {
        if (field == "old_string") {
            val o = pendingOld
            if (o != null) appendLines(o, VisualLineKind.REMOVE)
            pendingOld = value
        } else {
            val o = pendingOld
            if (o != null) {
                appendLines(o, VisualLineKind.REMOVE)
                pendingOld = null
            }
            appendLines(value, VisualLineKind.ADD)
        }
    }
    val lastOld = pendingOld
    if (lastOld != null) appendLines(lastOld, VisualLineKind.REMOVE)
    return out.takeLast(24)
}

private fun linesFromHunks(hunks: List<Pair<Int, String>>): List<VisualCodeLine> {
    val out = ArrayList<VisualCodeLine>()
    for ((startLine, diff) in hunks) {
        var lineNo = startLine.coerceAtLeast(1)
        val rawLines = diff.lineSequence().toList()
        for (raw in rawLines) {
            if (raw.startsWith("@@") || raw.startsWith("\\")) continue
            val kind = when {
                raw.startsWith("+") && !raw.startsWith("+++") -> VisualLineKind.ADD
                raw.startsWith("-") && !raw.startsWith("---") -> VisualLineKind.REMOVE
                else -> VisualLineKind.CONTEXT
            }
            val text = if (raw.isEmpty()) "" else when (kind) {
                VisualLineKind.CONTEXT -> raw.removePrefix(" ")
                else -> raw.drop(1)
            }
            out.add(VisualCodeLine(lineNo = lineNo, text = text, kind = kind))
            if (kind != VisualLineKind.REMOVE) lineNo++
        }
    }
    return out.takeLast(40)
}

internal fun selectRelevantSubAgents(
    cards: Map<String, SubAgentCardState>,
    turnMessages: List<AgentUIMessage>,
    turnStartedAtMs: Long,
    childSessionIdsForCurrentSession: Set<String>
): List<SubAgentCardState> {
    if (cards.isEmpty()) return emptyList()
    val pool = if (childSessionIdsForCurrentSession.isEmpty()) {
        cards.values.filter { it.status == SubAgentCardStatus.RUNNING || it.startedAt >= turnStartedAtMs - 15_000L }
    } else {
        cards.values.filter { it.subSessionId in childSessionIdsForCurrentSession }
    }
    val recent = pool.filter { it.startedAt >= turnStartedAtMs - 15_000L }
    val hasTaskInTurn = turnMessages.any { it.role == MessageRole.TOOL && it.toolName == "task" }
    val chosen = when {
        recent.isNotEmpty() -> recent
        hasTaskInTurn -> pool.filter { it.status == SubAgentCardStatus.RUNNING }.ifEmpty { pool.takeLast(2) }
        else -> pool.filter { it.status == SubAgentCardStatus.RUNNING }
    }
    return chosen.sortedBy { it.startedAt }
}
