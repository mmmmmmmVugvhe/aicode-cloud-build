package com.aicode.feature.agent.domain.tool.explorer

import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.PathHomeResolver
import com.aicode.feature.workspace.domain.WorkspacePathMapper.Companion.CONTAINER_ROOT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import javax.inject.Inject

data class RelatedHit(val path: String, val line: Int, val kind: String)

class RelatedCode @Inject constructor(
    private val rsliveClient: RsliveClient,
    private val workspaceRepository: WorkspaceRepository,
    private val pathHomeResolver: PathHomeResolver,
    private val fileAccess: FileAccessProvider
) {
    suspend fun find(symbol: String, scope: String): List<RelatedHit> = lookup(symbol, scope, definitionsOnly = false)

    suspend fun definitions(symbol: String, scope: String): List<RelatedHit> = lookup(symbol, scope, definitionsOnly = true)

    private suspend fun lookup(symbol: String, scope: String, definitionsOnly: Boolean) = withContext(Dispatchers.IO) {
        require(identifier.matches(symbol)) { "symbol 必须是单个标识符。" }
        val project = workspaceRepository.currentPath()
        if (project.trimEnd('/').isBlank()) {
            throw RsliveClient.Failure("当前没有可搜索的工作区。", "RSLIVE_UNAVAILABLE")
        }
        val relative = relativeScope(scope, project)
        val root = fileAccess.resolvePath(CONTAINER_ROOT).trimEnd('/')
        require(root.startsWith('/')) { "无法确认工作区根路径。" }
        if (relative.isNotEmpty()) {
            val path = "$CONTAINER_ROOT/$relative"
            require(fileAccess.resolvePath(path) == "$root/$relative" && fileAccess.exists(path)) {
                "scope 必须是工作区内已存在且不含符号链接的路径。"
            }
        }

        suspend fun query(operation: String, limit: Int): List<JsonObject> {
            ensureActive()
            val args = listOf(operation, symbol, relative.ifEmpty { "." }, "-s", "--json", "-n", limit.toString())
            val reply = rsliveClient.query(args, project)
            if (workspaceRepository.currentPath() != project) {
                throw RsliveClient.Failure("搜索期间工作区已切换。", "RSLIVE_INTERRUPTED")
            }
            return reply.rows
        }

        val word = Regex("""(?<![\p{L}\p{M}\p{N}_$])${Regex.escape(symbol)}(?![\p{L}\p{M}\p{N}_$])""")
        val call = Regex("""${word.pattern}\s*\(""")
        fun hit(row: JsonObject, definition: Boolean): RelatedHit? {
            if ((row["context"] as? JsonPrimitive)?.booleanOrNull == true) return null
            val path = rslivePath(row)
            if (relative.isNotEmpty() && path != relative && !path.startsWith("$relative/")) return null
            if (!validPath(path)) return null
            val line = (row["line"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
                ?: throw RsliveClient.Failure("rslive 返回了无效行号。", "RSLIVE_PROTOCOL_ERROR")
            val text = (row["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw RsliveClient.Failure("rslive 返回了无效行文本。", "RSLIVE_PROTOCOL_ERROR")
            if (!word.containsMatchIn(text)) return null
            // 旧版或远端 def 可能把嵌套调用当定义，也可能漏掉注入构造器；两路结果都核对声明名。
            val declared = if (path.endsWith(".kt") || path.endsWith(".kts")) {
                kotlinDeclaration.find(text)?.groupValues?.get(1) == symbol
            } else definition
            if (definitionsOnly && !declared) return null
            val kind = when {
                declared -> "definition"
                testPath.containsMatchIn(path) -> "test"
                call.containsMatchIn(text) -> "call"
                else -> "reference"
            }
            return RelatedHit("$CONTAINER_ROOT/$path", line, kind)
        }

        val limit = if (definitionsOnly) MAX_DEPENDENCY_HITS else MAX_HITS
        val definitions = query("def", limit).mapNotNull { hit(it, definition = true) }
        val matches = if (definitionsOnly) emptyList() else {
            query("find", MATCH_SCAN_LIMIT).mapNotNull { hit(it, definition = false) }
        }
        val ranked = (definitions + matches).distinctBy { it.path to it.line }.sortedBy { priority.indexOf(it.kind) }
        val byFile = ranked.distinctBy { it.path }
        val firstOfKind = ranked.filterNot { it.kind == "reference" }.distinctBy { it.kind }
        val verified = mutableMapOf<String, Boolean>()
        (firstOfKind + byFile + ranked).asSequence().distinct().filter { hit ->
            ensureActive()
            verified.getOrPut(hit.path) {
                fileAccess.resolvePath(hit.path) == root + hit.path.removePrefix(CONTAINER_ROOT)
            }
        }.take(limit).toList()
    }

    private fun relativeScope(scope: String, project: String): String {
        val input = scope.trimEnd('/')
        if (input == ".") return ""
        val roots = listOf(CONTAINER_ROOT, expandTilde(CONTAINER_ROOT, pathHomeResolver.home()), project.trimEnd('/'))
        val root = roots.firstOrNull { input == it || input.startsWith("$it/") }
        if (input == root) return ""
        val relative = if (root != null) input.removePrefix("$root/") else input.removePrefix("./")
        require(validPath(relative)) { "scope 必须是当前工作区或其下的单个路径。" }
        return relative
    }

    private fun validPath(path: String): Boolean = path.split('/').all {
        it != "." && it != ".." && it == it.trim() && !it.startsWith('-') && " -" !in it && component.matches(it)
    }

    private companion object {
        const val MAX_HITS = 10
        const val MAX_DEPENDENCY_HITS = 2
        const val MATCH_SCAN_LIMIT = 60
        val identifier = Regex("""[\p{L}_][\p{L}\p{M}\p{Nd}_]{0,127}""")
        val kotlinDeclaration = Regex(
            """^\s*(?:(?:\w+|@[\w.]+(?:\([^()]*\))?)\s+){0,8}""" +
                """(?:class|interface|object|typealias|fun|val|var)\s+""" +
                """(?:<[^(){}=;]+>\s*)?""" +
                """(?:[\p{L}\p{M}\p{N}_`.]+(?:<[^(){}=;]+>)?\??\s*\.\s*)?""" +
                """`?(${identifier.pattern})`?"""
        )
        val component = Regex("""[\p{L}\p{M}\p{N}_.@+ -]+""")
        val testPath = Regex("""(?:^|/)(?:[Tt]ests?|androidTest|commonTest|__tests__|specs?)/|(?:^|/)test_|(?:Tests?|Spec|[._-](?:tests?|spec))\.""")
        val priority = listOf("definition", "call", "test", "reference")
    }
}
