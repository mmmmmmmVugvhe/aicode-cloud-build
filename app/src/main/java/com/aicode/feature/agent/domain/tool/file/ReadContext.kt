package com.aicode.feature.agent.domain.tool.file

import com.aicode.feature.agent.domain.tool.explorer.RelatedCode
import com.aicode.feature.agent.domain.tool.explorer.RelatedHit
import com.aicode.feature.agent.domain.tool.explorer.RsliveClient
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal const val MAX_READ_PARTS = 10
internal const val MAX_READ_CHARS = 40_000
internal class ReadBudgetExceeded(message: String) : IllegalStateException(message)
private const val MAX_LINES = 2000

internal data class ReadRange(
    val path: String, val first: Int, val last: Int, val hits: List<RelatedHit> = emptyList(),
    val overlapsPrevious: Boolean = false
) {
    init {
        require(path.isNotBlank() && '\u0000' !in path) { "文件路径不能为空或含 NUL。" }
        require(first > 0 && last >= first) { "行号必须从 1 开始，且 end_line 不小于 start_line。" }
    }
}

private fun Map<String, JsonElement>.text(key: String): String? = get(key)?.let {
    (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: throw IllegalArgumentException("$key 必须是字符串。")
}

private fun Map<String, JsonElement>.line(key: String): Int? = get(key)?.let {
    (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull ?: throw IllegalArgumentException("$key 必须是整数行号。")
}

internal class ReadPlan(args: Map<String, JsonElement>, private val primaryPath: (String) -> String) {
    val symbol = args.text("symbol")
    val scope = args.text("scope") ?: "."
    val batch = symbol != null || "ranges" in args || "paths" in args
    private val requests = mutableListOf<ReadRange>()
    private val notes = mutableListOf<String>()

    init {
        require(symbol != null || "scope" !in args) { "scope 仅与 symbol 一起使用。" }
        require(listOf("path", "paths", "ranges").count { it in args } <= 1) { "path、paths、ranges 不能混用。" }
        val first = args.line("start_line") ?: 1
        val last = args.line("end_line") ?: Int.MAX_VALUE
        when {
            "ranges" in args -> {
                val parts = args["ranges"] as? JsonArray
                require(parts != null && parts.size in 1..MAX_READ_PARTS) { "ranges 需要 1～10 个片段。" }
                parts.forEach { part ->
                    require(part is JsonObject && part.keys.all { it in setOf("path", "start_line", "end_line") }) { "ranges 项只接受 path、start_line、end_line。" }
                    requests += ReadRange(requireNotNull(part.text("path")) { "ranges 缺少 path。" },
                        part.line("start_line") ?: first, part.line("end_line") ?: last)
                }
            }
            "paths" in args -> {
                val paths = args["paths"] as? JsonArray
                require(paths != null && paths.size in 1..MAX_READ_PARTS) { "paths 需要 1～10 个路径。" }
                paths.distinct().forEach { path ->
                    require(path is JsonPrimitive && path.isString) { "paths 每项必须是文件路径。" }
                    requests += ReadRange(path.content, first, last)
                }
            }
            "path" in args -> requests += ReadRange(requireNotNull(args.text("path")), first, last)
            else -> require("start_line" !in args && "end_line" !in args) { "指定行号需提供读取路径。" }
        }
        require(symbol == null || requests.size < MAX_READ_PARTS) { "请至少为 symbol 留一个片段。" }
    }

    suspend fun locate(related: RelatedCode?) {
        if (symbol == null) return
        if (related == null) {
            if (requests.isEmpty()) throw RsliveClient.Failure("关联读取需要当前会话的 search 权限。", "SEARCH_NOT_ALLOWED")
            notes += "无 search 权限，仅返回显式路径。"
            return
        }
        try {
            val hits = related.find(symbol, scope)
            if (hits.isEmpty()) notes += "未命中；搜索受 rslive 的文件类型、大小与忽略规则限制。"
            val room = MAX_READ_PARTS - requests.size
            val reserve = if (room >= 6 && hits.any { it.kind == "definition" }) 2 else 0
            val selected = hits.take(room - reserve)
            selected.forEach { hit ->
                val definition = hit.kind == "definition"
                val first = if (definition) hit.line else maxOf(1, hit.line - 4)
                val last = (hit.line.toLong() + if (definition) 299 else 6).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                requests += ReadRange(hit.path, first, last, listOf(hit))
            }
            if (hits.size >= room - reserve) notes += "关联候选有上限，必要时缩小 scope。"
        } catch (e: RsliveClient.Failure) {
            if (requests.isEmpty()) throw e
            notes += "${e.code}：${e.message.orEmpty().take(160)}；只读取显式路径。"
        }
    }

    fun merged(ranges: List<ReadRange> = requests): List<ReadRange> = ranges.groupBy { primaryPath(it.path) }.flatMap { (path, group) ->
        val merged = mutableListOf<ReadRange>()
        for (request in group.sortedBy { it.first }) {
            val range = if (path == request.path) request else request.copy(path = path)
            val prev = merged.lastOrNull()
            if (prev == null || range.first > prev.last) {
                merged += range
                continue
            }
            val last = maxOf(prev.last, range.last)
            val hits = prev.hits + range.hits
            if (range.first > prev.first) {
                // 先按原始起点切分，扫描后再拼接；否则前段的超长行会挡住后段。
                merged[merged.lastIndex] = prev.copy(last = range.first - 1, hits = hits.filter { it.line < range.first })
                merged += range.copy(last = last, hits = hits.filter { it.line >= range.first }, overlapsPrevious = true)
            } else {
                merged[merged.lastIndex] = prev.copy(last = last, hits = hits)
            }
        }
        merged
    }

    suspend fun dependencies(parts: List<ReadPart>, related: RelatedCode?): List<ReadRange> {
        if (related == null || symbol == null || parts.size >= MAX_READ_PARTS) return emptyList()
        val definition = parts.firstOrNull { it.fixed == null && it.range.hits.any { hit -> hit.kind == "definition" } } ?: return emptyList()
        val start = definition.range.hits.first { it.kind == "definition" }.line - definition.range.first
        val names = definition.lines.asSequence().drop(start).take(80)
            .flatMap { dependency.findAll(it.substringBefore("//")).map { m -> m.groupValues[1] } }
            .filter { it != symbol && it !in keywords }.distinct().take(3)
        val result = mutableListOf<ReadRange>()
        try {
            for (name in names) {
                if (result.size + parts.size >= MAX_READ_PARTS) break
                val hit = related.definitions(name, scope).firstOrNull() ?: continue
                val primary = primaryPath(hit.path)
                if (parts.any { it.range.path == primary }) {
                    notes += "$name 定义候选 ${hit.path}:${hit.line}"
                    continue
                }
                val end = (hit.line.toLong() + 39).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                result += ReadRange(hit.path, hit.line, end, listOf(hit.copy(kind = "dependency:$name")))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RsliveClient.Failure) {
            notes += "依赖检索未完成：${e.code}"
        }
        requests += result
        return merged(result)
    }

    fun assemble(parts: List<ReadPart>, budget: Int): JsonObject {
        fun pack(rows: List<JsonObject>) = if (!batch) rows.single() else buildJsonObject {
            put("files", JsonArray(rows))
            put("requested", rows.size)
            if (requests.size != rows.size) put("before_merge", requests.size)
            put("succeeded", rows.count { "error" !in it && !(it["read_lines"] == JsonPrimitive(0) && it["truncated"] == JsonPrimitive(true)) })
            if (symbol != null) put("symbol", symbol)
            if (notes.isNotEmpty()) put("notes", JsonArray(notes.map { JsonPrimitive(it) }))
        }
        val base = pack(parts.map { it.row(0) })
        val room = budget - base.toString().length - 12 * parts.size
        if (room < 0) throw ReadBudgetExceeded("读取元数据已超过当前预算，请减少片段或缩小范围。")
        val weights = parts.map { part -> when {
            part.fixed != null || part.lines.isEmpty() -> 0
            part.range.hits.any { it.kind == "definition" } -> 4
            part.range.hits.isEmpty() -> 2
            else -> 1
        } }
        var left = room
        val counts = IntArray(parts.size)
        val active = parts.indices.filter { weights[it] > 0 }.toMutableList()
        while (active.isNotEmpty()) {
            val weight = active.sumOf { weights[it] }
            val before = left
            val iterator = active.iterator()
            while (iterator.hasNext()) {
                val i = iterator.next()
                val part = parts[i]
                var share = before * weights[i] / weight
                while (counts[i] < part.lines.size) {
                    val size = part.costs[counts[i]]
                    if (size > share) break
                    share -= size
                    left -= size
                    counts[i]++
                }
                if (counts[i] == part.lines.size) iterator.remove()
            }
            if (before == left) {
                val i = active.firstOrNull { parts[it].costs[counts[it]] <= left } ?: break
                left -= parts[i].costs[counts[i]++]
            }
        }
        return pack(parts.mapIndexed { i, part -> part.row(counts[i]) }).also {
            if (it.toString().length > budget) throw ReadBudgetExceeded("读取结果超过当前预算，请减少片段。")
        }
    }

    private companion object {
        val dependency = Regex("""\b([A-Za-z_][A-Za-z_0-9]{1,99}(?=\s*\()|[A-Z][A-Za-z_0-9]{1,99}\b)""")
        val keywords = setOf("if", "when", "for", "while", "catch", "switch", "return", "throw", "try", "with", "map", "let", "also", "require", "check", "assert", "String", "Int", "Boolean", "Unit")
    }
}

internal class ReadPart(var range: ReadRange) {
    var fixed: JsonObject? = null
    var version: String? = null
    var total = 0
    val lines = mutableListOf<String>()
    val costs = mutableListOf<Int>()
    private var chars = 0
    private var longLine = false

    fun joinOverlap(next: ReadPart, allowance: Int): Boolean {
        if (!next.range.overlapsPrevious || range.path != next.range.path || fixed != null || next.fixed != null ||
            range.last != next.range.first - 1 || next.range.last - range.first >= MAX_LINES ||
            lines.size != range.last - range.first + 1 || next.lines.isEmpty() || chars + next.chars + 2 > allowance) return false
        range = range.copy(last = next.range.last, hits = range.hits + next.range.hits)
        lines.addAll(next.lines)
        val start = costs.size
        costs.addAll(next.costs)
        costs[start] += 2
        chars += next.chars + 2
        longLine = next.longLine
        return true
    }

    fun accept(line: String) {
        if (longLine || lines.size >= MAX_LINES || chars >= MAX_READ_CHARS) return
        if (line.length > MAX_READ_CHARS) {
            longLine = true
            return
        }
        var cost = if (lines.isEmpty()) 0 else 2
        for (c in line) cost += when (c) {
            '\t', '\b', '\n', '\r', '\u000c', '\\', '"' -> 2
            else -> if (c.code < 32) 6 else 1
        }
        if (cost > MAX_READ_CHARS) longLine = true
        if (chars + cost <= MAX_READ_CHARS) {
            lines += line
            costs += cost
        }
        chars += cost
    }

    fun row(count: Int): JsonObject = fixed ?: buildJsonObject {
        val end = range.first - 1 + count
        val wanted = minOf(range.last, total)
        put("path", range.path)
        put("content", lines.subList(0, count).joinToString("\n"))
        put("total_lines", total)
        put("start_line", range.first)
        put("end_line", end)
        put("read_lines", count)
        put("truncated", end < wanted)
        if (end < wanted) {
            put("next_line", end + 1)
            put("through_line", wanted)
            put("note", when {
                longLine && count == lines.size || count == 0 && (costs.firstOrNull() ?: 0) > MAX_READ_CHARS - 320 -> "下一行过长，请改用定向检索。"
                count == 0 -> "片段预算不足，缩小范围或单独读取。"
                else -> "从 next_line 续读。"
            })
        }
        version?.let { put("version", it) }
        if (range.hits.isNotEmpty()) put("hits", JsonArray(range.hits.map { hit ->
            buildJsonObject { put("kind", hit.kind); put("line", hit.line) }
        }))
    }
}
