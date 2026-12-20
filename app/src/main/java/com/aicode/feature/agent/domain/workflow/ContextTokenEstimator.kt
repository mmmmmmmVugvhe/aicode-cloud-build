package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.modelToolResultText
import com.aicode.feature.settings.domain.model.ModelContextPolicy
import com.google.gson.Gson

object ContextTokenEstimator {
    private val gson = Gson()

    fun estimate(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        charsPerToken: Int = ModelContextPolicy.CHARS_PER_TOKEN
    ): Int {
        val total = ModelContextPolicy.estimateTextTokens(systemPrompt, charsPerToken).toLong() +
            tools.sumOf { tool ->
                ModelContextPolicy.estimateTextTokens(tool.name + tool.description + gson.toJson(tool.toJsonSchema()), charsPerToken).toLong() + 16
            } + messages.sumOf { estimate(it, charsPerToken).toLong() }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun estimate(message: AgentMessage, charsPerToken: Int = ModelContextPolicy.CHARS_PER_TOKEN): Int {
        // 分段累加而不是先拼成一条字符串：长会话里单条消息的拼接串本身就是一次大分配。
        var tokens = 0L
        val images: Int
        when (message) {
            is AgentMessage.UserMessage -> {
                tokens = ModelContextPolicy.estimateTextTokens(message.content, charsPerToken).toLong()
                images = message.images.size
            }
            is AgentMessage.AssistantMessage -> {
                tokens = ModelContextPolicy.estimateTextTokens(message.content, charsPerToken).toLong() +
                    ModelContextPolicy.estimateTextTokens(message.reasoning, charsPerToken).toLong()
                message.toolCalls.forEach { call ->
                    tokens += ModelContextPolicy.estimateTextTokens(call.name, charsPerToken).toLong() +
                        ModelContextPolicy.estimateTextTokens(gson.toJson(call.arguments), charsPerToken).toLong()
                }
                images = message.images.size
            }
            is AgentMessage.ToolResultMessage -> {
                tokens = ModelContextPolicy.estimateTextTokens(message.toolName, charsPerToken).toLong() +
                    ModelContextPolicy.estimateTextTokens(
                        message.modelResult ?: modelToolResultText(message.toolName, message.result) ?: message.result,
                        charsPerToken
                    ).toLong()
                images = message.images.size
            }
        }
        return (tokens + images * 4_096L + 12).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * 有上游实测用量时以它为锚点，只把锚点之后新增内容的估算增量叠上去；
     * 不能再和整体估算取大——固定开销（系统提示词与工具定义）的估算偏高时，
     * 取大会让真实 10k 的上下文被判成超预算。
     */
    fun calibrated(estimated: Int, baselineEstimate: Int, baselineUsage: Int): Int =
        if (baselineUsage > 0) {
            (baselineUsage.toLong() + (estimated.toLong() - baselineEstimate).coerceAtLeast(0))
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else estimated
}
