package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.toTransportString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadProjectionTest {
    private val line = "original source ".repeat(25)
    private fun row(start: Int, vararg lines: String, version: String = "v1", path: String = "A.kt") = buildJsonObject {
        put("path", path)
        put("version", version)
        put("start_line", start)
        put("end_line", start + lines.size - 1)
        put("read_lines", lines.size)
        put("content", lines.joinToString("\n"))
    }
    private fun result(row: JsonObject) = ToolResult.Success(row).toTransportString()
    private fun message(raw: String, projected: String? = null) = AgentMessage.ToolResultMessage(
        toolName = "readFile", result = raw, modelResult = projected
    )

    @Test
    fun onlySkipsMatchingLinesAndPreservesNotifications() {
        val previous = message(result(row(2, line, line)))
        val projector = ReadProjection(listOf(previous))
        val next = Json.parseToJsonElement(result(row(1, "new", line, line, "last"))).jsonObject
        val notices = JsonArray(listOf(JsonPrimitive("completed")))
        val projected = projector.project(JsonObject(next + ("notifications" to notices)).toString())
        val obj = Json.parseToJsonElement(requireNotNull(projected)).jsonObject
        assertEquals(notices, obj["notifications"])
        val sections = obj.getValue("data").jsonObject.getValue("sections").jsonArray
        assertEquals(3, sections.size)
        assertEquals(JsonPrimitive("new"), sections[0].jsonObject["content"])
        assertEquals(JsonPrimitive(true), sections[1].jsonObject["already_visible"])
        assertEquals(JsonPrimitive(2), sections[1].jsonObject["start_line"])
        assertEquals(JsonPrimitive(3), sections[1].jsonObject["end_line"])
        assertEquals(JsonPrimitive("last"), sections[2].jsonObject["content"])
        assertFalse(projected.orEmpty().contains(line))
        assertTrue(previous.result.contains(line))
    }

    @Test
    fun pathVersionLineAndContentsMustAllMatch() {
        val history = listOf(message(result(row(5, line))))
        for (other in listOf(row(5, line, version = "v2"), row(5, line, path = "B.kt"), row(4, line),
            row(5, line + "!"), row(5, line, version = ""))) {
            assertNull(ReadProjection(history).project(result(other)))
        }
        assertNull(ReadProjection(emptyList()).project(result(row(5, line))))
        assertNull(ReadProjection(history).project("{\"version\":bad}"))
    }

    @Test
    fun handlesTwoReadsInOneRoundAndRestoresTailAfterCompaction() {
        val raw = result(row(1, line))
        val projector = ReadProjection(emptyList())
        assertNull(projector.project(raw))
        val reduced = requireNotNull(projector.project(raw))
        val other = message("other", "keep").copy(toolName = "editFile")
        val tail = restoreReadResults(listOf(message(raw, reduced), other))
        assertEquals(message(raw).result, (tail[0] as AgentMessage.ToolResultMessage).result)
        assertNull((tail[0] as AgentMessage.ToolResultMessage).modelResult)
        assertEquals(other, tail[1])
        assertTrue(ContextTokenEstimator.estimate(tail[0]) > ContextTokenEstimator.estimate(message(raw, reduced)))
    }

    @Test
    fun compactedTailKeepsOnlyOneCopyOfRepeatedSource() {
        val raw = result(row(1, "a".repeat(32_000)))
        val ref = requireNotNull(ReadProjection(listOf(message(raw))).project(raw))
        val tail = restoreReadResults(List(5) { message(raw, ref) }).filterIsInstance<AgentMessage.ToolResultMessage>()
        assertEquals(5, tail.size)
        assertNull(tail.first().modelResult)
        assertTrue(tail.drop(1).all { it.modelResult == ref && it.result == raw })
        assertTrue(tail.sumOf { ContextTokenEstimator.estimate(it) } < 32_000)
    }

    @Test
    fun referenceAloneCannotHideLinesAfterHistoryChanges() {
        val source = message(result(row(2, line)))
        val next = result(row(1, line, line))
        val projection = requireNotNull(ReadProjection(listOf(source)).project(next))
        val history = listOf(message(next, projection))
        assertNull(ReadProjection(history).project(result(row(2, line))))
        assertTrue(ReadProjection(history).project(result(row(1, line))) != null)
    }

    @Test
    fun batchKeepsErrorsAndFreshRows() {
        val fresh = row(9, "new")
        val error = buildJsonObject { put("error", "missing") }
        val data = buildJsonObject { put("files", JsonArray(listOf(row(1, line), fresh, error))) }
        val projected = ReadProjection(listOf(message(result(row(1, line))))).project(result(data))
        val rows = Json.parseToJsonElement(requireNotNull(projected)).jsonObject.getValue("data").jsonObject.getValue("files").jsonArray
        assertTrue("sections" in rows[0].jsonObject)
        assertEquals(fresh, rows[1])
        assertEquals(error, rows[2])
    }

    @Test
    fun respectsInputHeadroomAndSharesBudgetAcrossTheRound() {
        val read = ToolCall("1", "readFile", emptyMap())
        assertEquals(0, readBudget(1000, 990, null, listOf(read)))
        assertEquals(0, readBudget(1000, 0, null, emptyList()))
        assertEquals(40_000, readBudget(1_000_000, 100, null, listOf(read)))
        val assistant = AgentMessage.AssistantMessage(content = "中文")
        val available = 10_000 - 1000 - 512 - ContextTokenEstimator.estimate(assistant)
        assertEquals(available / 2, readBudget(10_000, 1000, assistant, listOf(read, read.copy(id = "2"))))
    }
}
