package com.aicode.feature.agent.domain.tool.explorer

import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.RslivePreparingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

internal fun rslivePath(row: JsonObject): String {
    val path = (row["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw RsliveClient.Failure("rslive 返回了无效文件路径。", "RSLIVE_PROTOCOL_ERROR")
    if (path.isBlank() || path.startsWith('/') || path.any { it == '\u0000' || it == '\n' || it == '\r' } ||
        path.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
        throw RsliveClient.Failure("rslive 返回了越界或无效文件路径。", "RSLIVE_PROTOCOL_ERROR")
    }
    return path
}

@Singleton
class RsliveClient @Inject constructor(private val commandEngine: CommandEngine) {
    private val queryMutex = Mutex()

    data class Reply(val rows: List<JsonObject>, val diagnostics: String)

    class Failure(message: String, val code: String) : IllegalStateException(message)

    suspend fun query(arguments: List<String>, projectPath: String, timeoutMs: Long = 30_000L): Reply =
        queryMutex.withLock { queryPrepared(arguments, projectPath, timeoutMs) }

    private suspend fun queryPrepared(arguments: List<String>, projectPath: String, timeoutMs: Long): Reply {
        try {
            if (!commandEngine.isContainerInstalled()) {
                throw Failure("执行环境未就绪，请先打开终端完成初始化或连接远端。", "RSLIVE_UNAVAILABLE")
            }
            commandEngine.prepareRslive(projectPath)
            val result = commandEngine.runCommandSyncUnbounded(
                command = command(arguments),
                projectPath = projectPath,
                timeoutMs = timeoutMs
            )
            if (result.outputTruncated) {
                throw Failure("rslive 输出超过接收上限，请缩小目录或结果数量后重试。", "RSLIVE_TRUNCATED")
            }
            val exitCode = result.exitCode
                ?: throw Failure("rslive 查询被中断或超时，请重试。", "RSLIVE_INTERRUPTED")
            val separator = result.output.indexOf("\n$DIAGNOSTICS\n")
            val output = if (separator >= 0) result.output.substring(0, separator) else ""
            val diagnostic = if (separator >= 0) result.output.substring(separator + DIAGNOSTICS.length + 2).trim()
                else result.output.trim()
            if (exitCode !in 0..1) {
                throw Failure(
                    diagnostic.ifBlank { "rslive 查询失败（退出码 $exitCode）。请在终端检查 rslive status。" },
                    if (exitCode == 127) "RSLIVE_MISSING" else "RSLIVE_ERROR"
                )
            }
            if (separator < 0) throw Failure("rslive 响应不完整，请重试。", "RSLIVE_PROTOCOL_ERROR")
            val rows = output.lineSequence().filter { it.isNotBlank() }.map { line ->
                val row = try {
                    Json.parseToJsonElement(line) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                } ?: throw Failure("rslive 返回了无效的结果格式。", "RSLIVE_PROTOCOL_ERROR")
                rslivePath(row)
                row
            }.toList()
            if (exitCode == 1 && rows.isNotEmpty()) {
                throw Failure("rslive 退出状态与返回结果不一致，请检查服务。", "RSLIVE_PROTOCOL_ERROR")
            }
            if (exitCode == 0 && rows.isEmpty()) {
                throw Failure("rslive 未返回完整结果，请检查服务。", "RSLIVE_PROTOCOL_ERROR")
            }
            return Reply(rows, diagnostic)
        } catch (error: CancellationException) {
            throw error
        } catch (error: RslivePreparingException) {
            throw Failure(error.message.orEmpty(), "RSLIVE_PREPARING")
        } catch (error: Failure) {
            throw error
        } catch (error: Exception) {
            throw Failure("rslive 查询失败：${error.message ?: "无法读取结果"}", "RSLIVE_ERROR")
        }
    }

    companion object {
        internal const val DIAGNOSTICS = "__AICODE_RSLIVE_DIAGNOSTICS__"

        internal fun command(arguments: List<String>): String {
            require(arguments.firstOrNull() in setOf("find", "file", "def"))
            require(arguments.none { '\u0000' in it })
            val args = arguments.mapIndexed { index, value ->
                when {
                    index == 2 && value == "/root/workspace" -> "\"${'$'}RS_ROOT\""
                    index == 2 && value.startsWith("/root/workspace/") -> "\"${'$'}RS_ROOT/\"" + shellQuote(value.removePrefix("/root/workspace/"))
                    else -> shellQuote(value)
                }
            }.joinToString(" ")
            return """
                rslive_bin="${'$'}{AICODE_RSLIVE_BIN:-${'$'}{RSLIVE:-${'$'}HOME/.aicode/bin/rslive}}"
                if [ ! -x "${'$'}rslive_bin" ]; then
                    rslive_bin=${'$'}(command -v rslive) || { printf '%s\n' '未找到 rslive，请在当前执行环境安装 RevSearch。'; exit 127; }
                fi
                export RS_ROOT="${'$'}{AICODE_RSLIVE_ROOT:-${'$'}PWD}"
                export RS_NAMESPACE="${'$'}{AICODE_RSLIVE_NAMESPACE:-${'$'}{RS_NAMESPACE:-}}"
                rslive_err=${'$'}(mktemp) || exit 2
                trap 'rm -f "${'$'}rslive_err"' EXIT
                "${'$'}rslive_bin" $args 2>"${'$'}rslive_err"
                rslive_code=${'$'}?
                printf '\n%s\n' '$DIAGNOSTICS'
                cat "${'$'}rslive_err"
                exit "${'$'}rslive_code"
            """.trimIndent()
        }
    }
}
