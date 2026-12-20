package com.aicode.feature.agent.domain.tool.memory

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

private const val TAG = "RecallTool"

/**
 * 取回已被上下文压缩归档的原始消息。
 *
 * 压缩只给消息打 isCompacted 标记、从不删除，所以原文始终在库里。
 * 摘要里给出 [msg_id]，模型需要细节时用本工具取回。
 *
 * 双重上限是硬要求：模型一次 recall 太多会把上下文重新撑爆，
 * 上游随即按超长请求体返回 429。单条与单次总量都卡住，超出部分明确告知如何续取。
 */
class RecallTool @Inject constructor(
    private val agentMessageDao: AgentMessageDao
) : AgentTool() {

    override val name = "recall"
    override val description =
        "取回已被上下文压缩归档的原始对话内容。摘要里给出 msg_id 时，用本工具读取该条原文。" +
            "只在确实需要原始细节时调用；知道结论就不要再取回。"
    override val capabilities = setOf(ToolCapability.READ_AGENT_CONFIG)
    override val parameters = mapOf(
        "msg_ids" to ToolParameter(
            "msg_ids",
            ParameterType.ARRAY,
            "要取回的消息 id 列表，来自压缩摘要的归档索引。一次最多 $MAX_IDS 条。",
            required = true,
            itemsSchema = mapOf("type" to "string")
        )
    )

    companion object {
        /** 单次最多取回条数。 */
        const val MAX_IDS = 5
        /** 单条返回上限（字符）。超出按行窗口截断。 */
        const val MAX_CHARS_PER_MSG = 8000
        /** 单次返回总量上限（字符）。 */
        const val MAX_CHARS_TOTAL = 24000
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        return ToolResult.Error("recall 需要会话上下文，不能独立执行", "NO_CONTEXT")
    }

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult {
        val sessionId = context.sessionId
            ?: return ToolResult.Error("当前会话没有 sessionId，无法取回归档内容", "NO_SESSION")

        val ids = (args["msg_ids"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.filter { it.isNotBlank() }
            ?.distinct()
            ?: return ToolResult.Error("缺少必需参数：msg_ids（字符串数组）", "MISSING_IDS")

        if (ids.isEmpty()) {
            return ToolResult.Error("msg_ids 为空", "EMPTY_IDS")
        }
        if (ids.size > MAX_IDS) {
            return ToolResult.Error(
                "一次最多取回 $MAX_IDS 条，本次请求 ${ids.size} 条；请分批调用",
                "TOO_MANY_IDS"
            )
        }

        return try {
            val rows = withContext(Dispatchers.IO) {
                agentMessageDao.getArchivedMessagesByIds(sessionId, ids)
            }
            if (rows.isEmpty()) {
                return ToolResult.Error(
                    "这些 id 在当前会话里没有已归档的消息：${ids.joinToString(",")}",
                    "NOT_FOUND"
                )
            }

            val byId = rows.associateBy { it.id }
            val out = mutableListOf<JsonElement>()
            var budget = MAX_CHARS_TOTAL
            val missing = ids.filter { it !in byId }

            for (id in ids) {
                val row = byId[id] ?: continue
                if (budget <= 0) {
                    out.add(
                        JsonObject(
                            mapOf(
                                "id" to JsonPrimitive(id),
                                "skipped" to JsonPrimitive("超出本次取回总量上限，请单独再调一次")
                            )
                        )
                    )
                    continue
                }
                val allowed = minOf(MAX_CHARS_PER_MSG, budget)
                val body = bind(row.content, allowed)
                budget -= body.length
                val item = mutableMapOf<String, JsonElement>(
                    "id" to JsonPrimitive(row.id),
                    "role" to JsonPrimitive(row.role),
                    "content" to JsonPrimitive(body)
                )
                row.toolName?.let { item["tool_name"] = JsonPrimitive(it) }
                row.toolArgs?.let { item["tool_args"] = JsonPrimitive(bind(it, 400)) }
                if (body.length < row.content.length) {
                    item["truncated"] = JsonPrimitive(true)
                    item["total_chars"] = JsonPrimitive(row.content.length)
                }
                out.add(JsonObject(item))
            }

            FileLogger.i(
                TAG,
                "recall session=$sessionId ids=${ids.size} hit=${out.size} 剩余预算=$budget"
            )

            val payload = mutableMapOf<String, JsonElement>(
                "messages" to JsonArray(out)
            )
            if (missing.isNotEmpty()) {
                payload["missing_ids"] = JsonArray(missing.map { JsonPrimitive(it) })
            }
            ToolResult.Success(JsonObject(payload))
        } catch (e: Exception) {
            FileLogger.e(TAG, "recall 失败", e)
            ToolResult.Error("取回归档内容失败：${e.message ?: e.javaClass.simpleName}", "RECALL_FAILED")
        }
    }

    /** 按字符上限截断，保留头部并注明剩余量与续取方式。 */
    private fun bind(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val head = text.take(limit)
        val rest = text.length - limit
        return head + "\n…（已截断，剩余 $rest 字符；如需更多请单独 recall 该 id，或直接在原始文件中查看）"
    }
}
