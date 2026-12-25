package com.aicode.feature.agent.domain.tool.file

import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.FileVersionRegistry
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.STALE_FILE_CODE
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.WorkspaceFileLock
import com.aicode.feature.agent.domain.tool.staleFileMessage
import com.aicode.feature.agent.domain.tool.explorer.RelatedCode
import com.aicode.feature.agent.domain.tool.explorer.RsliveClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.aicode.core.util.FileLogger
import com.aicode.core.util.LineDiff
import com.aicode.feature.workspace.domain.FileAccessProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

private const val TAG = "FileTools"

/**
 * 读取文件内容（工作区文件或容器绝对路径的系统文件）。
 *
 * 除返回内容外，本工具还承担一个**副作用**：把本次读到的文件内容指纹登记到
 * [FileVersionRegistry]，供后续 `editFile` / `writeFile` 做写前版本校验。因此
 * 「先 readFile 再改」不只是好习惯，也是拿到并发保护的前提。
 */
class ReadFileTool @Inject constructor(
    private val fileAccess: FileAccessProvider,
    private val versions: FileVersionRegistry,
    private val related: RelatedCode? = null
) : AgentTool() {
    override val name = "readFile"
    override val description = "读取工作区或容器文件。多段代码优先用 ranges 一次取齐，调查调用链用 symbol 和 scope。每段最多 2000 行，共享上下文预算，按 next_line 续读。二进制仅返回摘要。"
    override val capabilities = setOf(ToolCapability.READ_WORKSPACE)
    override val parameters = mapOf(
        "path" to ToolParameter("path", ParameterType.STRING, "单个文件路径。与 paths、ranges 三选一。", false),
        "paths" to ToolParameter("paths", ParameterType.ARRAY, "最多 10 个文件，共用起止行号。", false),
        "ranges" to ToolParameter("ranges", ParameterType.ARRAY, "最多 10 段，可同文件不同区间，重叠合并。", false,
            itemsSchema = mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "path" to mapOf("type" to "string"),
                    "start_line" to mapOf("type" to "integer"),
                    "end_line" to mapOf("type" to "integer")
                ),
                "required" to listOf("path"), "additionalProperties" to false
            )),
        "start_line" to ToolParameter("start_line", ParameterType.INTEGER, "默认开始行号，从 1 计。", false),
        "end_line" to ToolParameter("end_line", ParameterType.INTEGER, "默认结束行号（含）。", false),
        "symbol" to ToolParameter("symbol", ParameterType.STRING, "单个标识符，按 search 权限取定义、调用、测试及一层依赖候选，可与路径同用。", false),
        "scope" to ToolParameter("scope", ParameterType.STRING, "symbol 检索范围，指定工作区内目录或文件，默认当前工作区。", false)
    )

    override suspend fun execute(args: Map<String, JsonElement>) = read(args, null)

    override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext) =
        read(args, context.sessionId)

    internal suspend fun read(
        args: Map<String, JsonElement>, sessionId: String?, budget: Int = MAX_READ_CHARS, searchAllowed: Boolean = false
    ): ToolResult = withContext(Dispatchers.IO) {
        if (args.keys.none { it in setOf("path", "paths", "ranges", "symbol") }) {
            return@withContext ToolResult.Error("请提供 path、paths、ranges 或 symbol。", "MISSING_PATH")
        }
        if (budget < 320) return@withContext ToolResult.Error("当前上下文不足，请先压缩或减少同轮读取。", "READ_BUDGET")
        try {
            val aliases = mutableMapOf<Pair<FileAccessProvider, String>, String>()
            val plan = ReadPlan(args) { path ->
                try {
                    val key = fileAccess.backendFor(path) to fileAccess.toDisplayPath(path)
                    aliases.getOrPut(key) { path }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    path
                }
            }
            val search = related.takeIf { searchAllowed }
            plan.locate(search)
            val parts = mutableListOf<ReadPart>()
            suspend fun collect(ranges: List<ReadRange>) {
                for ((path, group) in ranges.groupBy { it.path }) {
                    currentCoroutineContext().ensureActive()
                    val items = group.map { ReadPart(it) }
                    val fixed = try {
                        scan(path, items)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ToolResult.Error(e.message ?: "读取失败", "READ_ERROR")
                    }
                    when (fixed) {
                        is ToolResult.Error -> items.forEach { item ->
                            item.fixed = JsonObject(mapOf("path" to JsonPrimitive(path),
                                "start_line" to JsonPrimitive(item.range.first),
                                "error" to JsonPrimitive(fixed.message.take(640)), "code" to JsonPrimitive(fixed.code)))
                        }
                        is ToolResult.Success -> items.forEach { it.fixed = fixed.data.jsonObject }
                        else -> Unit
                    }
                    val allowance = (budget / ranges.size - 320).coerceAtLeast(0)
                    for (item in items) {
                        if (parts.lastOrNull()?.joinOverlap(item, allowance) != true) parts.add(item)
                    }
                }
            }
            collect(plan.merged())
            collect(plan.dependencies(parts, search))
            if (!plan.batch) parts.single().fixed?.let { row ->
                if ("error" in row) return@withContext ToolResult.Error(row.getValue("error").jsonPrimitive.content, row.getValue("code").jsonPrimitive.content)
            }
            val data = plan.assemble(parts, minOf(budget, MAX_READ_CHARS))
            val rows = data["files"] as? JsonArray ?: JsonArray(listOf(data))
            if (rows.isNotEmpty() && data["succeeded"] == JsonPrimitive(0)) {
                val allErrors = rows.all { "error" in it.jsonObject }
                val details = rows.joinToString("；") { entry ->
                    val row = entry.jsonObject
                    val note = row["error"] ?: row["note"]
                    "${row["path"]?.jsonPrimitive?.content}:${row["start_line"]} ${note?.jsonPrimitive?.content}"
                }
                return@withContext ToolResult.Error(details.take(minOf(2000, budget)), if (allErrors) "READ_FAILED" else "READ_BUDGET")
            }
            val recorded = mutableSetOf<String>()
            rows.forEachIndexed { i, row ->
                val part = parts[i]
                val version = part.version ?: return@forEachIndexed
                if (!sessionId.isNullOrBlank() && part.fixed == null &&
                    (part.total == 0 || row.jsonObject["read_lines"] != JsonPrimitive(0))) {
                    val key = fileAccess.toDisplayPath(part.range.path)
                    if (recorded.add(key)) versions.record(sessionId, key, version)
                }
            }
            ToolResult.Success(data)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ReadBudgetExceeded) {
            ToolResult.Error(e.message.orEmpty(), "READ_BUDGET")
        } catch (e: RsliveClient.Failure) {
            ToolResult.Error(e.message.orEmpty().take(500), e.code)
        } catch (e: IllegalArgumentException) {
            ToolResult.Error(e.message ?: "读取参数无效", "INVALID_ARGS")
        } catch (e: Exception) {
            ToolResult.Error(e.message ?: "读取文件失败", "READ_ERROR")
        }
    }

    private suspend fun scan(path: String, parts: List<ReadPart>): ToolResult? {
        FilePathSuggestions.wildcardHint(path)?.let { hint ->
            return ToolResult.Error(hint, "WILDCARD_NOT_EXPANDED")
        }

        if (!fileAccess.exists(path)) {
            FileLogger.w(TAG, "read_file 文件不存在: $path")
            return ToolResult.Error(
                "文件不存在：$path\n${FilePathSuggestions.notFoundDetail(path, fileAccess)}",
                "FILE_NOT_FOUND"
            )
        }
        if (fileAccess.isDirectory(path)) {
            return ToolResult.Error("$path 是目录，不是文件。用 list $path 查看目录内容。", "IS_DIRECTORY")
        }

        var binary: Pair<ByteArray, BinaryFileProbe.Verdict>? = null
        val context = currentCoroutineContext()
        var lineNo = 0
        var index = 0
        val version = fileAccess.scanText(path, BinaryFileProbe.PROBE_BYTES, { head ->
            val verdict = BinaryFileProbe.detect(head)
            if (verdict.binary) binary = head to verdict
            !verdict.binary
        }) { line ->
            lineNo++
            if (lineNo % 256 == 0) context.ensureActive()
            while (index < parts.size && parts[index].range.last < lineNo) index++
            if (index < parts.size && lineNo >= parts[index].range.first) parts[index].accept(line)
        }
        binary?.let { (head, verdict) -> return binarySummary(path, head, verdict) }
        parts.forEach { part ->
            part.total = lineNo
            part.version = version
            if (part.range.first > maxOf(1, lineNo)) {
                part.fixed = JsonObject(mapOf("path" to JsonPrimitive(path), "start_line" to JsonPrimitive(part.range.first),
                    "total_lines" to JsonPrimitive(lineNo), "code" to JsonPrimitive("LINE_OUT_OF_RANGE"),
                    "error" to JsonPrimitive("起点 ${part.range.first} 超过文件总行数 $lineNo。")))
            }
        }
        return null
    }

    /**
     * 二进制文件不返回原文：给出判断依据、大小、类型专项信息与可打印行预览，
     * 并明确指出应当改用的专用工具。
     */
    private fun binarySummary(path: String, head: ByteArray, verdict: BinaryFileProbe.Verdict): ToolResult {
        val size = runCatching { fileAccess.fileSize(path) }.getOrDefault(head.size.toLong())
        val preview = BinaryFileProbe.printablePreview(head)
        val typeDesc = FilePathSuggestions.describeType(verdict, head)
        val toolHint = when (verdict.kind) {
            "elf" -> "用 RevForge（rf_info / rf_funcs / rf_decompile）查看符号与反编译"
            "zip" -> "用 unzip -l 看条目、unzip -p 取单个文件，或 adb_audit 审计 APK"
            "dex" -> "用 jadx / baksmali 反编译"
            "png", "jpeg", "gif", "webp", "bmp" -> "用 viewImage 查看图片"
            "sqlite" -> "用 sqlite3 查询"
            "pdf" -> "用 pdftotext 抽取文本"
            else -> "用对应的专用工具查看（file/strings/xxd 等），不要把二进制当文本读"
        }
        val summary = buildString {
            append("$path 是二进制文件（$typeDesc），未返回原文。\n")
            append("大小：${FilePathSuggestions.humanSize(size)}（$size 字节）")
            if (head.size < size) append("，仅探测前 ${head.size} 字节")
            append('\n')
            append("建议：$toolHint")
        }
        val resultMap = mutableMapOf<String, JsonElement>(
            "path" to JsonPrimitive(path),
            "binary" to JsonPrimitive(true),
            "file_type" to JsonPrimitive(typeDesc ?: "二进制"),
            "type_basis" to JsonPrimitive(verdict.magicLabel ?: "未知"),
            "size_bytes" to JsonPrimitive(size),
            "content" to JsonPrimitive(""),
            "summary" to JsonPrimitive(summary),
            "preview" to JsonArray(preview.map { JsonPrimitive(it) }),
            "tool_hint" to JsonPrimitive(toolHint),
            "truncated" to JsonPrimitive(true)
        )
        addElfFields(resultMap, head, verdict)
        return ToolResult.Success(JsonObject(resultMap))
    }

    /** ELF 额外给出架构与入口，省掉模型再跑一次 file/readelf。 */
    private fun addElfFields(target: MutableMap<String, JsonElement>, head: ByteArray, verdict: BinaryFileProbe.Verdict) {
        if (verdict.kind != "elf" || head.size < 24) return
        val describe = BinaryFileProbe.describeElf(head) ?: return
        target["file_type"] = JsonPrimitive(describe)
        if (head.size >= 24) {
            val little = head[5].toInt() == 1
            val entry = if (head[4].toInt() == 2 && head.size >= 32) {
                longAt(head, 24, little, 8)
            } else {
                longAt(head, 24, little, 4)
            }
            target["elf_entry"] = JsonPrimitive("0x%X".format(entry))
        }
    }

    private fun longAt(bytes: ByteArray, offset: Int, littleEndian: Boolean, width: Int): Long {
        var value = 0L
        for (i in 0 until width) {
            val b = bytes[offset + i].toLong() and 0xFF
            value = if (littleEndian) value or (b shl (8 * i)) else (value shl 8) or b
        }
        return value
    }
}

/**
 * 写入整个文件，文件不存在时会自动创建（含父目录）。
 *
 * 通过 overwrite 参数吸收了旧 create_file 的「不覆盖已有文件」语义：
 * overwrite=false 且目标已存在时报错，可用于安全地新建文件。
 *
 * ### 并发保护
 *
 * 覆盖已有文件时做写前版本校验（[FileVersionRegistry]）：若模型上次读到的内容与磁盘当前
 * 内容不一致，说明文件已被其他会话或用户改过，**拒绝覆盖**并提示重新读取。
 * 新建文件不做校验（没有可比较的旧版本）。校验与写入都在 [WorkspaceFileLock] 内进行。
 */
class WriteFileTool @Inject constructor(
    private val fileAccess: FileAccessProvider,
    private val fileLock: WorkspaceFileLock,
    private val versions: FileVersionRegistry
) : AgentTool() {
    override val name = "writeFile"
    override val description = "写入完整文件内容，文件不存在时自动创建（含父目录）。局部修改请用 editFile。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.WRITE_WORKSPACE)
    override val parameters = mapOf(
        "path" to ToolParameter("path", ParameterType.STRING, "文件路径：~/workspace/... 为项目文件；其它绝对路径（如 /etc/...、/root/...）为容器系统文件。", required = true),
        "content" to ToolParameter("content", ParameterType.STRING, "文件内容", required = true),
        "overwrite" to ToolParameter("overwrite", ParameterType.BOOLEAN, "目标已存在时是否覆盖。默认 true；设为 false 时若文件已存在则报错。", required = false)
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val path = args["path"]?.jsonPrimitive?.contentOrNull ?: "未知文件"
        val content = args["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val overwrite = args["overwrite"]?.jsonPrimitive?.booleanOrNull ?: true
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认写入文件",
            summary = "AI 请求写入 $path",
            details = "字符数：${content.length}\n行数：${content.lines().size}\n允许覆盖：${if (overwrite) "是" else "否"}",
            argsPreview = argsPreview
        )
    }

    /** 有会话上下文的执行路径（`StatefulAgentWorkflow` 走这条），带并发保护。 */
    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult {
        val path = args["path"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：path", "MISSING_PATH")

        val key = fileAccess.toDisplayPath(path)
        val existedBefore = fileAccess.exists(path)
        checkVersion(path, key, context.sessionId, existedBefore)?.let { return it }

        return fileLock.withLock(key) {
            checkVersion(path, key, context.sessionId, existedBefore)?.let { return@withLock it }
            val result = performWrite(path, args)
            // 写成功后登记新版本；登记失败不能把已成功的写入报成失败（见 EditFileTool 同处注释）。
            if (result is ToolResult.Success) {
                runCatching { fileAccess.fingerprint(path) }
                    .onFailure { FileLogger.w(TAG, "write_file 写后登记版本失败: $key", it) }
                    .getOrNull()
                    ?.let { versions.record(context.sessionId, key, it) }
            }
            result
        }
    }

    /**
     * 无上下文的执行路径。正常流程不会走到这里，保留以兼容直接调用工具的测试与内部调用方；
     * 此路径**没有**并发保护（没有 sessionId 就无从判断"你读到的版本"）。
     */
    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val path = args["path"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：path", "MISSING_PATH")
        return performWrite(path, args)
    }

    /**
     * 版本比对。返回 null 表示可以继续，返回 Error 表示内容已过期、拒绝写入。
     *
     * [existed] 为 false（新建文件）时直接放行：没有旧版本可比较，登记表里的任何记录
     * 也不代表"这个文件曾经存在过"。
     *
     * **fail-open**：拿不到当前指纹时（远端文件超上限、IO 瞬时失败）放行并记日志。
     * 版本校验是辅助保护，它自己的失败不应阻塞正常写入。
     */
    private fun checkVersion(
        path: String,
        key: String,
        sessionId: String?,
        existed: Boolean
    ): ToolResult? {
        if (!existed) return null
        val recorded = versions.get(sessionId, key) ?: return null
        val current = runCatching { fileAccess.fingerprint(path) }.getOrElse { e ->
            FileLogger.w(TAG, "write_file 无法计算当前指纹，跳过版本校验: $key", e)
            return null
        } ?: return null
        if (recorded == current) return null
        FileLogger.w(TAG, "write_file 拒绝过期写: $key（记录版本与当前不一致）")
        return ToolResult.Error(staleFileMessage(key), STALE_FILE_CODE)
    }

    /** 真正的写入逻辑：不涉及锁与版本，纯粹按 [args] 完成一次整文件写。 */
    private suspend fun performWrite(path: String, args: Map<String, JsonElement>): ToolResult {
        return try {
            val content = args["content"]?.jsonPrimitive?.contentOrNull ?: ""
            val overwrite = args["overwrite"]?.jsonPrimitive?.booleanOrNull ?: true

            FileLogger.d(TAG, "write_file path=$path (${content.length} 字符, overwrite=$overwrite)")
            val existed = fileAccess.exists(path)
            if (existed && !overwrite) {
                FileLogger.w(TAG, "write_file 文件已存在且 overwrite=false: $path")
                return ToolResult.Error("文件已存在：$path（overwrite=false）", "FILE_EXISTS")
            }

            // 写前留存旧内容，供生成「旧→新」差异（与 edit_file 同构，UI 据此渲染彩色 diff）。
            val oldContent = if (existed) runCatching { fileAccess.readFile(path) }.getOrDefault("") else ""

            fileAccess.writeFile(path, content, overwrite = true)

            // 生成统一差异文本：新建文件按「整体新增」呈现（旧内容视为空，避免一行伪删除）；
            // 覆盖写则计算旧→新的行级增删。LineDiff 为 O(n·m) 内存，超大文件重写时跳过 LCS、
            // 退化为整体新增，防止移动端因构造 DP 表而 OOM。
            val diff = buildWriteDiff(existed, oldContent, content)
            val added = diff.lines().count { it.startsWith("+") }
            val removed = diff.lines().count { it.startsWith("-") }
            val hunksJson = JsonArray(listOf(
                JsonObject(mapOf(
                    "start_line" to JsonPrimitive(1),
                    "added" to JsonPrimitive(added),
                    "removed" to JsonPrimitive(removed),
                    "diff" to JsonPrimitive(diff)
                ))
            ))

            FileLogger.v(TAG, "write_file 成功 path=$path created=${!existed} lines=${content.lines().size} (+$added -$removed)")
            ToolResult.Success(
                JsonObject(mapOf(
                    "path" to JsonPrimitive(fileAccess.toDisplayPath(path)),
                    "created" to JsonPrimitive(!existed),
                    "bytes_written" to JsonPrimitive(content.length),
                    "lines_written" to JsonPrimitive(content.lines().size),
                    "added_lines" to JsonPrimitive(added),
                    "removed_lines" to JsonPrimitive(removed),
                    "hunks" to hunksJson
                ))
            )
        } catch (e: Exception) {
            FileLogger.e(TAG, "write_file 异常", e)
            ToolResult.Error(e.message ?: "写入文件失败", "WRITE_ERROR")
        }
    }

    /**
     * 构造 write_file 的统一差异文本（每行以 `+`/`-`/` ` 起头）：
     * - 新建文件：旧内容视为空，整篇按「全部新增」呈现，不跑 LCS；
     * - 覆盖写且规模可控：计算旧→新的行级 LCS 差异；
     * - 覆盖写但任一侧行数超过 [MAX_DIFF_LINES]：跳过 O(n·m) 的 LCS（移动端易 OOM），
     *   退化为整篇「全部新增」，仅展示落盘后的内容。
     */
    private fun buildWriteDiff(existed: Boolean, oldContent: String, newContent: String): String {
        val newLines = newContent.split("\n")
        if (!existed) return newLines.joinToString("\n") { "+$it" }
        val oldLines = oldContent.split("\n")
        if (maxOf(oldLines.size, newLines.size) > MAX_DIFF_LINES) {
            FileLogger.w(TAG, "write_file 文件过大跳过 LCS 差异 (old=${oldLines.size}, new=${newLines.size})")
            return newLines.joinToString("\n") { "+$it" }
        }
        return LineDiff.toUnified(oldContent, newContent)
    }

    private companion object {
        /** 旧/新任一侧行数超过此值即跳过 LCS：DP 表为 O(n·m) ints，过大会拖垮移动端内存。 */
        const val MAX_DIFF_LINES = 2000
    }
}
