package com.aicode.feature.agent.presentation.component

import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.feature.agent.presentation.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 每轮任务的 token 合计口径（[computeTurnUsage]）：**1 轮 n 步求和**，只挂在轮末那条助手消息上。
 */
class TurnUsageTest {

    private fun user(id: String, ts: Long, marker: Boolean = false) = AgentUIMessage(
        id = id,
        role = MessageRole.USER,
        content = "hi",
        timestamp = ts,
        isCompactionMarker = marker
    )

    private fun assistant(
        id: String,
        ts: Long,
        input: Int = 0,
        output: Int = 0,
        cached: Int = 0,
        summary: Boolean = false
    ) = AgentUIMessage(
        id = id,
        role = MessageRole.ASSISTANT,
        content = "ok",
        timestamp = ts,
        inputTokens = input,
        outputTokens = output,
        cachedInputTokens = cached,
        isContextSummary = summary
    )

    private fun tool(id: String, ts: Long, durationMs: Int? = null) = AgentUIMessage(
        id = id,
        role = MessageRole.TOOL,
        content = "result",
        timestamp = ts,
        toolName = "Bash",
        durationMillis = durationMs
    )

    @Test
    fun sums_every_step_of_the_turn() {
        // 一轮三步（assistant → tool → assistant → tool → assistant）：用量是三条之和
        val messages = listOf(
            user("u1", 1_000),
            assistant("a1", 2_000, input = 1_000, output = 100, cached = 400),
            tool("t1", 3_000),
            assistant("a2", 4_000, input = 2_000, output = 200, cached = 900),
            tool("t2", 5_000),
            assistant("a3", 6_000, input = 3_000, output = 300, cached = 1_500)
        )
        val usage = computeTurnUsage(messages, lastTurnFinished = true)
        assertEquals(1, usage.size)
        // 中间步骤不单独挂统计
        assertNull(usage["a1"])
        assertNull(usage["a2"])
        val total = usage.getValue("a3")
        assertEquals(6_000, total.inputTokens)
        assertEquals(600, total.outputTokens)
        assertEquals(2_800, total.cachedInputTokens)
    }

    @Test
    fun each_turn_has_its_own_total() {
        val messages = listOf(
            user("u1", 1_000),
            assistant("a1", 2_000, input = 100, output = 10),
            user("u2", 3_000),
            assistant("a2", 4_000, input = 500, output = 50),
            tool("t1", 5_000),
            assistant("a3", 6_000, input = 700, output = 70)
        )
        val usage = computeTurnUsage(messages, lastTurnFinished = true)
        assertEquals(100, usage.getValue("a1").inputTokens)
        assertEquals(1_200, usage.getValue("a3").inputTokens)
        assertEquals(120, usage.getValue("a3").outputTokens)
    }

    @Test
    fun unfinished_turn_has_no_total() {
        val messages = listOf(user("u1", 1_000), assistant("a1", 2_000, input = 100))
        assertTrue(computeTurnUsage(messages, lastTurnFinished = false).isEmpty())
    }

    @Test
    fun compaction_summary_does_not_count_into_the_turn() {
        val messages = listOf(
            user("u1", 1_000),
            assistant("a1", 2_000, input = 100, output = 10),
            user("marker", 3_000, marker = true),
            assistant("summary", 3_001, input = 5_000, output = 500, summary = true),
            assistant("a2", 9_000, input = 200, output = 20)
        )
        val usage = computeTurnUsage(messages, lastTurnFinished = true)
        assertNull(usage["summary"])
        val total = usage.getValue("a2")
        assertEquals(300, total.inputTokens)
        assertEquals(30, total.outputTokens)
    }

    @Test
    fun assistant_without_a_preceding_user_message_has_no_total() {
        val messages = listOf(assistant("a1", 2_000, input = 100))
        assertTrue(computeTurnUsage(messages, lastTurnFinished = true).isEmpty())
    }

    @Test
    fun plain_turn_has_one_round_and_no_parallel_tools() {
        val usage = computeTurnUsage(
            listOf(user("u1", 1_000), assistant("a1", 2_000, input = 100, cached = 80)),
            lastTurnFinished = true
        ).getValue("a1")
        assertEquals(1, usage.rounds)
        assertEquals(0, usage.maxParallelTools)
    }

    @Test
    fun parallel_tools_count_as_one_round_and_four_concurrent() {
        // 同一批 4 个工具在 8_000 左右同时开始、10_000 左右同时结束（耗时 2s）
        val messages = listOf(
            user("u1", 1_000),
            tool("t1", 10_000, durationMs = 2_000),
            tool("t2", 10_001, durationMs = 2_000),
            tool("t3", 10_002, durationMs = 2_000),
            tool("t4", 10_003, durationMs = 2_000),
            assistant("a1", 11_000, input = 1_000, cached = 850)
        )
        val usage = computeTurnUsage(messages, lastTurnFinished = true).getValue("a1")
        assertEquals(2, usage.rounds)
        assertEquals(4, usage.maxParallelTools)
    }

    @Test
    fun sequential_tool_batches_are_separate_rounds() {
        val messages = listOf(
            user("u1", 1_000),
            tool("t1", 10_000, durationMs = 1_000),
            tool("t2", 15_000, durationMs = 1_000),
            assistant("a1", 16_000, input = 100)
        )
        val usage = computeTurnUsage(messages, lastTurnFinished = true).getValue("a1")
        assertEquals(3, usage.rounds)
        assertEquals(1, usage.maxParallelTools)
    }

    @Test
    fun legacy_tool_messages_without_duration_fall_back_to_timestamp_window() {
        val messages = listOf(
            user("u1", 1_000),
            tool("t1", 10_000),
            tool("t2", 10_005),
            tool("t3", 20_000),
            assistant("a1", 21_000, input = 100)
        )
        val usage = computeTurnUsage(messages, lastTurnFinished = true).getValue("a1")
        assertEquals(3, usage.rounds)
        assertEquals(2, usage.maxParallelTools)
    }
}
