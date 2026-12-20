package com.aicode.feature.agent.domain.tool.explorer

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.PathHomeResolver
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

class SearchCodeTool @Inject constructor(
    private val rsliveClient: RsliveClient,
    private val workspaceRepository: WorkspaceRepository,
    private val pathHomeResolver: PathHomeResolver
) : AgentTool() {
    override val name = "search"
    override val description =
        "使用 rslive 常驻内存服务搜索当前源文件。默认按字面量区分大小写；正则使用 --regex，文件过滤使用 -g。只接受末尾 | head [-n N] 限量。服务不可用时返回明确错误。"
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE
    override val capabilities = setOf(ToolCapability.READ_WORKSPACE)
    override val parameters = mapOf(
        "args" to ToolParameter(
            name = "args",
            type = ParameterType.STRING,
            description = "如 -F 'fun main' ~/workspace/app。支持 -i/-s、-F、--regex、-e、-g '*.kt'、-C/-A/-B、--and/--or/--exclude、-l/-c。一次一个路径，默认最多 $SEARCH_DEFAULT_MAX_LINES 行。rslive 按 .rsignore、隐藏项和源文件类型过滤，不读取 .gitignore；不支持 --hidden/--no-ignore。",
            required = true
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val raw = (args["args"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (raw.isEmpty()) return ToolResult.Error("缺少必需参数 args（例：-F 'fun main' ~/workspace/app）。", "MISSING_ARGS")
        val query = try {
            parseRsliveSearchArgs(raw, pathHomeResolver.home())
        } catch (error: IllegalArgumentException) {
            return ToolResult.Error(error.message ?: "搜索参数无效。", "INVALID_ARGS")
        }
        return try {
            val started = System.nanoTime()
            val reply = rsliveClient.query(query.arguments, workspaceRepository.currentPath())
            val lines = reply.rows.map { row ->
                val path = rslivePath(row)
                val line = (row["line"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
                    ?: throw RsliveClient.Failure("rslive 返回了无效行号。", "RSLIVE_PROTOCOL_ERROR")
                val text = (row["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw RsliveClient.Failure("rslive 返回了无效行文本。", "RSLIVE_PROTOCOL_ERROR")
                SearchLine(path, line, text, (row["context"] as? JsonPrimitive)?.booleanOrNull == true)
            }.filter { matchesRsliveGlobs(it.path, query.globs) }
            val matched = lines.count { !it.context }
            val formatted = when {
                query.count -> listOf(matched.toString())
                query.filesOnly -> lines.filterNot { it.context }.map { it.path }.distinct()
                else -> lines.map { "${it.path}${if (it.context) '-' else ':'}${it.line}:${it.text}" }
            }
            val truncated = formatted.size > query.limit
            val kept = formatted.take(query.limit)
            val content = when {
                kept.isEmpty() -> "无匹配。搜索范围受 rslive 的 .rsignore、隐藏项、源文件类型和大小限制。"
                truncated -> kept.joinToString("\n") + "\n… 已显示前 ${query.limit} 行，请缩小目录或用 -g 过滤文件。"
                else -> kept.joinToString("\n")
            }
            ToolResult.Success(JsonObject(mapOf(
                "content" to JsonPrimitive(content),
                "matches" to JsonPrimitive(matched),
                "returned" to JsonPrimitive(kept.size),
                "truncated" to JsonPrimitive(truncated),
                "diagnostics" to JsonPrimitive(reply.diagnostics),
                "elapsed_ms" to JsonPrimitive((System.nanoTime() - started) / 1_000_000),
                "backend" to JsonPrimitive("rslive")
            )))
        } catch (error: CancellationException) {
            throw error
        } catch (error: RsliveClient.Failure) {
            val message = error.message.orEmpty()
            val hint = if (error.code == "RSLIVE_ERROR" || error.code == "RSLIVE_MISSING") {
                "\n搜索服务当前不可用。不要重复调用 search：改用 readFile（多个文件用 paths 一次读取）或 list；只读任务无法执行终端命令时，直接基于 readFile 内容判断。"
            } else ""
            ToolResult.Error(message + hint, error.code)
        } catch (error: Exception) {
            FileLogger.e("SearchTool", "rslive 搜索失败", error)
            ToolResult.Error(error.message ?: "rslive 搜索失败。", "SEARCH_ERROR")
        }
    }

    private data class SearchLine(val path: String, val line: Int, val text: String, val context: Boolean)
}
