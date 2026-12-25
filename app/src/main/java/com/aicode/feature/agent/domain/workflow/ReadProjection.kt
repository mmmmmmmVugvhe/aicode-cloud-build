package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.file.MAX_READ_CHARS
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal fun readBudget(input: Int, used: Int, assistant: AgentMessage?, calls: List<ToolCall>): Int {
    val reads = calls.count { it.name == "readFile" }
    if (reads == 0) return 0
    val remaining = input.toLong() - used - (assistant?.let { ContextTokenEstimator.estimate(it) } ?: 0) - 512L
    return (remaining.coerceAtLeast(0) / calls.size).coerceAtMost(MAX_READ_CHARS.toLong()).toInt()
}

// 压缩可能丢掉引用的来源；只从保留的原始结果按时间顺序重建可见片段。
internal fun restoreReadResults(messages: List<AgentMessage>): List<AgentMessage> {
    val reads = ReadProjection(emptyList())
    return messages.map { message ->
        if (message is AgentMessage.ToolResultMessage && message.toolName == "readFile") {
            val shown = reads.project(message.result)
            if (shown == message.modelResult) message else message.copy(modelResult = shown)
        } else message
    }
}

internal class ReadProjection(private val history: List<AgentMessage>) {
    private data class Key(val path: String, val version: String)
    private data class Slice(val key: Key, val first: Int, val lines: List<String>)
    private val visible = mutableMapOf<Key, MutableList<Slice>>()
    private var loaded = false

    private fun decode(text: String): JsonObject? {
        if (!text.contains("\"version\"")) return null
        val obj = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: IllegalArgumentException) { null }
        return obj?.takeIf { it["status"] == JsonPrimitive("success") }
    }

    private fun slice(row: JsonObject): Slice? {
        val version = (row["version"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val path = (row["path"] as? JsonPrimitive)?.contentOrNull ?: return null
        val first = (row["start_line"] as? JsonPrimitive)?.intOrNull ?: return null
        val count = (row["read_lines"] as? JsonPrimitive)?.intOrNull ?: return null
        val content = (row["content"] as? JsonPrimitive)?.contentOrNull ?: return null
        if (count !in 1..2000 || first <= 0 || "error" in row) return null
        val lines = content.split('\n')
        if (lines.size != count) return null
        return Slice(Key(path, version), first, lines)
    }

    private fun remember(row: JsonObject) {
        val sections = row["sections"] as? JsonArray
        if (sections != null) {
            for (entry in sections) {
                val section = entry as? JsonObject ?: continue
                if ("content" !in section) continue
                val first = (section["start_line"] as? JsonPrimitive)?.intOrNull ?: continue
                val last = (section["end_line"] as? JsonPrimitive)?.intOrNull ?: continue
                if (first <= 0 || last < first) continue
                remember(JsonObject(row - "sections" + section + ("read_lines" to JsonPrimitive(last - first + 1))))
            }
            return
        }
        val span = slice(row) ?: return
        visible.getOrPut(span.key) { mutableListOf() }.add(span)
    }

    private fun loadHistory() {
        if (loaded) return
        loaded = true
        var remaining = 240_000
        for (message in history.asReversed()) {
            if (message !is AgentMessage.ToolResultMessage || message.toolName != "readFile") continue
            val shown = message.modelResult ?: message.result
            remaining -= shown.length
            if (remaining < 0) break
            val data = decode(shown)?.get("data") as? JsonObject ?: continue
            val rows = data["files"] as? JsonArray
            if (rows == null) remember(data) else rows.forEach { if (it is JsonObject) remember(it) }
        }
    }

    private fun project(row: JsonObject): JsonObject {
        val span = slice(row) ?: return row
        loadHistory()
        val earlier = visible.getOrPut(span.key) { mutableListOf() }
        val overlap = BooleanArray(span.lines.size)
        for (source in earlier) {
            val offset = source.first - span.first
            val from = maxOf(0, offset)
            val until = minOf(span.lines.size.toLong(), offset.toLong() + source.lines.size).toInt()
            for (i in from until until) {
                if (span.lines[i] == source.lines[i - offset]) overlap[i] = true
            }
        }
        earlier += span
        if (overlap.none { it }) return row
        val sections = mutableListOf<JsonObject>()
        var start = 0
        while (start < overlap.size) {
            var end = start + 1
            while (end < overlap.size && overlap[start] == overlap[end]) end++
            if (sections.size >= 16) return row
            sections += buildJsonObject {
                put("start_line", span.first + start)
                put("end_line", span.first + end - 1)
                if (overlap[start]) put("already_visible", true)
                else put("content", span.lines.subList(start, end).joinToString("\n"))
            }
            start = end
        }
        val projected = JsonObject(row - "content" + ("sections" to JsonArray(sections)))
        return if (projected.toString().length < row.toString().length) projected else row
    }

    fun project(text: String): String? {
        val obj = decode(text) ?: return null
        val data = obj["data"] as? JsonObject ?: return null
        val files = data["files"] as? JsonArray
        val output = if (files == null) project(data) else {
            val rows = files.map { if (it is JsonObject) project(it) else it }
            if (rows == files) return null
            JsonObject(data + ("files" to JsonArray(rows)))
        }
        if (output === data) return null
        return JsonObject(obj + ("data" to output)).toString()
    }
}
