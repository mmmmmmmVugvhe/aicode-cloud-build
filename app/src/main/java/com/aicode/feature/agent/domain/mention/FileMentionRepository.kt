package com.aicode.feature.agent.domain.mention

import com.aicode.feature.agent.domain.tool.explorer.RsliveClient
import com.aicode.feature.agent.domain.tool.explorer.rslivePath
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

/**
 * @ 文件引用的文件清单来源：读取 rslive 当前源文件路径表，并提供内存模糊匹配。
 *
 * 清单不跨「@ 会话」缓存——每次打开菜单由调用方拉取最新列表，关闭即丢弃；
 * 一次会话内的按键只在内存里对已拉取的列表做匹配，不再触发命令。
 */
class FileMentionRepository @Inject constructor(
    private val rsliveClient: RsliveClient
) {

    suspend fun loadFiles(projectPath: String): LoadResult {
        if (projectPath.isBlank()) return LoadResult.Unavailable
        return try {
            val reply = rsliveClient.query(listOf("file", "", "--json", "-n", "0"), projectPath, TIMEOUT_MS)
            val files = reply.rows.asSequence().map(::rslivePath).filter(::isMentionable).distinct().toList()
            LoadResult.Success(files)
        } catch (error: CancellationException) {
            throw error
        } catch (error: RsliveClient.Failure) {
            when (error.code) {
                "RSLIVE_UNAVAILABLE" -> LoadResult.Unavailable
                "RSLIVE_PREPARING" -> LoadResult.Preparing(error.message.orEmpty())
                else -> LoadResult.Failed(error.message ?: "rslive 文件清单加载失败。")
            }
        }
    }

    /**
     * 模糊匹配：空 [query] 返回前 [limit] 条；否则按子序列匹配质量排序后截断。
     * 匹配不区分大小写，越连续、层级越浅、路径越短排得越前。
     */
    fun match(files: List<String>, query: String, limit: Int = MAX_RESULTS): List<String> {
        val q = query.trim()
        if (q.isEmpty()) return files.take(limit)
        return files.asSequence()
            .mapNotNull { path -> score(path, q)?.let { path to it } }
            .sortedWith(compareBy({ it.second }, { it.first.length }, { it.first }))
            .map { it.first }
            .take(limit)
            .toList()
    }

    /** 返回匹配质量（越小越好），不匹配返回 null。同一评分下由调用方按路径长度/字典序排。 */
    private fun score(path: String, query: String): Int? {
        val lower = path.lowercase()
        val q = query.lowercase()
        var qi = 0
        var gap = 0
        var lastIndex = -1
        for (i in lower.indices) {
            if (qi < q.length && lower[i] == q[qi]) {
                if (lastIndex >= 0) gap += i - lastIndex - 1
                lastIndex = i
                qi++
            }
        }
        return if (qi == q.length) gap else null
    }

    /** 清单拉取结果。 */
    sealed interface LoadResult {
        /** 成功拉到清单（可能为空）。 */
        data class Success(val files: List<String>) : LoadResult

        data class Preparing(val message: String) : LoadResult

        /** 当前执行环境尚未就绪。 */
        data object Unavailable : LoadResult

        /** 文件清单查询失败。 */
        data class Failed(val message: String) : LoadResult
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        /** 菜单一次最多展示的匹配条数。 */
        const val MAX_RESULTS = 50

        val EXCLUDED_DIRECTORIES = setOf("build", "node_modules", "vendor", "dist", "target", "out", "__pycache__")
        val EXCLUDED_EXTENSIONS = setOf("apk", "aab", "dex", "class", "jar", "so", "o", "a", "zip", "gz", "xz", "7z", "png", "jpg", "jpeg", "webp", "gif", "mp4", "pdf")

        fun isMentionable(path: String): Boolean {
            val parts = path.split('/')
            return parts.none { it.startsWith('.') } &&
                parts.dropLast(1).none { it in EXCLUDED_DIRECTORIES } &&
                path.substringAfterLast('.', "").lowercase() !in EXCLUDED_EXTENSIONS
        }
    }
}
