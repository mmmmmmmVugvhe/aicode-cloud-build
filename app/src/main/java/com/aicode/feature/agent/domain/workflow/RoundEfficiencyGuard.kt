package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonArray

/**
 * 轮次效率守卫：工具执行引擎已并行（异路径并发），但模型常「一轮只发一个独立查询」，
 * 把本可同轮并行的取证拆成串行多轮，每轮多付一次完整 prefill + 网络往返。
 * 连续多轮单工具且非串行类工具时，一次性提醒模型把独立调用合并到同一轮。
 * 纯提醒，不强制；模型仍按依赖关系自行决定是否并行。
 */
data class RoundEfficiencyGuard(
    private val singleStreak: Int = 0,
    val nudged: Boolean = false,
    val totalToolRounds: Int = 0,
    val singleToolRounds: Int = 0
) {
    val shouldNudge: Boolean
        get() = !nudged && singleStreak >= SINGLE_STREAK_THRESHOLD

    fun recordBatch(calls: List<ToolCall>): RoundEfficiencyGuard {
        if (calls.isEmpty()) return this
        val single = calls.size == 1
        // 串行类工具（写文件/派发/交互/模式）单发是合理的，不计入碎片化连击。
        val call = calls.first()
        val aggregateRead = call.name == "readFile" && ("symbol" in call.arguments ||
            listOf("paths", "ranges").any { (call.arguments[it] as? JsonArray)?.size?.let { n -> n > 1 } == true })
        val fragmenting = single && !aggregateRead && call.name !in SERIAL_TOOLS
        return copy(
            singleStreak = if (fragmenting) singleStreak + 1 else 0,
            totalToolRounds = totalToolRounds + 1,
            singleToolRounds = singleToolRounds + if (single) 1 else 0
        )
    }

    fun markNudged(): RoundEfficiencyGuard = copy(nudged = true, singleStreak = 0)

    /** 提醒正文（中文人话）：随系统提醒注入模型上下文，并在聊天里渲染为居中灰胶囊。 */
    fun nudgeMessage(): String =
        "工具执行是并行的：最近连续 $singleStreak 轮都只发了一个工具调用。相互独立的下一步（读不同文件、" +
            "查不同日志/符号、核对不同模块）请在同一轮里一次发出多个调用；读多个片段优先合为一次 readFile(ranges)，" +
            "查调用链用 symbol 和 scope。确有依赖的步骤按顺序。本提醒只发一次，不改变权限与模式规则。"

    /** 提醒的英文原文：只作为系统提醒的「技术详情」块落库，供 UI 折叠展示。 */
    fun nudgeTechnicalDetail(): String =
        "Round-efficiency reminder (application workflow hint, not new task authorization): " +
            "the last $singleStreak tool rounds each issued a single call. Tool execution here is parallel " +
            "(independent calls run concurrently; only same-path writes serialize). When several next steps are " +
            "independent — e.g. reading different files, querying different logs/symbols, or checking different " +
            "modules — issue them together in ONE round as multiple tool_calls instead of one per round, then " +
            "continue with the results. Keep genuinely dependent steps sequential. This does not change permission " +
            "or mode rules and is issued only once."

    companion object {
        private const val SINGLE_STREAK_THRESHOLD = 5
        private val SERIAL_TOOLS = setOf(
            "writeFile", "editFile", "task", "team", "todo", "memory",
            "askUserQuestion", "planMode", "goalStatus", "manageMcp", "loadSkill"
        )
    }
}