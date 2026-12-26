package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoundEfficiencyGuardTest {
    private fun call(name: String) = ToolCall(id = "id-$name", name = name, arguments = emptyMap())

    @Test
    fun singleIndependentRoundsAccumulateAndTriggerOnce() {
        var guard = RoundEfficiencyGuard()
        repeat(4) {
            guard = guard.recordBatch(listOf(call("Bash")))
            assertFalse(guard.shouldNudge)
        }
        guard = guard.recordBatch(listOf(call("readFile")))
        assertTrue(guard.shouldNudge)
        assertEquals(5, guard.totalToolRounds)
        assertEquals(5, guard.singleToolRounds)
        val nudged = guard.markNudged()
        assertFalse(nudged.shouldNudge)
        // 提醒只发一次：后续连击不再触发。
        repeat(6) { assertFalse(nudged.recordBatch(listOf(call("Bash"))).shouldNudge) }
    }

    @Test
    fun multiCallRoundResetsStreak() {
        var guard = RoundEfficiencyGuard()
        repeat(4) { guard = guard.recordBatch(listOf(call("Bash"))) }
        guard = guard.recordBatch(listOf(call("Bash"), call("readFile")))
        assertFalse(guard.shouldNudge)
        assertEquals(5, guard.totalToolRounds)
        assertEquals(4, guard.singleToolRounds)
        // 重新累积到阈值才触发。
        repeat(5) { guard = guard.recordBatch(listOf(call("search"))) }
        assertTrue(guard.shouldNudge)
    }

    @Test
    fun serialToolsSingleCallDoesNotCountAsFragmentation() {
        var guard = RoundEfficiencyGuard()
        repeat(6) { guard = guard.recordBatch(listOf(call("editFile"))) }
        assertFalse(guard.shouldNudge)
        assertEquals(6, guard.singleToolRounds)
        // 串行工具之后接独立单发，从 0 重新累积。
        repeat(4) { guard = guard.recordBatch(listOf(call("Bash"))) }
        assertFalse(guard.shouldNudge)
    }

    @Test
    fun groupedReadsAreNotFragmentation() {
        val pair = JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))
        for (args in listOf(mapOf("paths" to pair), mapOf("ranges" to pair), mapOf("symbol" to JsonPrimitive("login")))) {
            var guard = RoundEfficiencyGuard()
            repeat(6) { guard = guard.recordBatch(listOf(call("readFile").copy(arguments = args))) }
            assertFalse(guard.shouldNudge)
        }
    }

    @Test
    fun emptyBatchIsNoOp() {
        val guard = RoundEfficiencyGuard()
        assertEquals(guard, guard.recordBatch(emptyList()))
    }

    @Test
    fun nudgeMessageIsChineseAndTechnicalDetailKeepsEnglishOriginal() {
        val guard = RoundEfficiencyGuard()
        val msg = guard.nudgeMessage()
        assertTrue(msg.contains("工具执行是并行的"))
        assertTrue(msg.contains("只发一次"))
        val detail = guard.nudgeTechnicalDetail()
        assertTrue(detail.contains("parallel"))
        assertTrue(detail.contains("ONE round"))
        assertTrue(detail.contains("not new task authorization"))
    }
}