package com.aicode.feature.agent.domain.tool.file

import com.aicode.feature.workspace.domain.FileAccessProvider
import java.util.Locale

/**
 * 读取路径不存在时的候选建议：在父目录里找名字相近的条目，让模型一次改对路径。
 *
 * 审计里 readFile 失败的主因就是「文件不存在」——以前只回一句「文件不存在：X」，
 * 模型只能猜或者换路径重试，一次错误的代价是一整个模型轮次。
 */
internal object FilePathSuggestions {

    private const val MAX_CANDIDATES = 5
    private const val MAX_SCANNED_ENTRIES = 2000

    /** 给前端展示的尺寸，超过 1KB 用 K/M 表示，省得模型自己算。 */
    fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1fKB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
    }

    /** 文件类型描述：给二进制摘要与候选提示共用，只看扩展名与探测结果。 */
    fun describeType(verdict: BinaryFileProbe.Verdict, head: ByteArray): String? {
        if (!verdict.binary) return null
        if (verdict.kind == "elf") return BinaryFileProbe.describeElf(head) ?: verdict.magicLabel
        return verdict.magicLabel ?: "二进制"
    }

    /**
     * 在 [path] 的父目录里找最接近的条目（文件名包含 / 被包含 / 同扩展名）。
     * 返回「候选路径：说明」列表；父目录不可读时返回空列表，不抛异常。
     */
    fun closest(path: String, fileAccess: FileAccessProvider): List<Pair<String, String>> {
        val parent = fileAccess.parentPath(path) ?: return emptyList()
        if (!runCatching { fileAccess.exists(parent) && fileAccess.isDirectory(parent) }.getOrDefault(false)) {
            return emptyList()
        }
        val leaf = path.trimEnd('/').substringAfterLast('/').lowercase()
        val leafStem = leaf.substringBeforeLast('.', leaf)
        val leafExt = leaf.substringAfterLast('.', "")
        val entries = runCatching { fileAccess.listFiles(parent) }.getOrNull() ?: return emptyList()
        return entries.asSequence()
            .take(MAX_SCANNED_ENTRIES)
            .filter { it.name != "." && it.name != ".." }
            .map { entry -> entry to score(entry.name.lowercase(), leaf, leafStem, leafExt) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(MAX_CANDIDATES)
            .map { (entry, _) ->
                val full = "$parent/${entry.name}".replace("//", "/")
                val kind = if (entry.isDirectory) "目录" else humanSize(entry.size)
                full to kind
            }
            .toList()
    }

    /** 名字相似度打分：完全匹配 > 前缀匹配 > 包含 > 同 stem（换扩展名）> 低分。 */
    private fun score(name: String, leaf: String, leafStem: String, leafExt: String): Int {
        if (name == leaf) return 100
        if (leaf.isNotEmpty() && name.startsWith(leaf)) return 80
        if (leaf.isNotEmpty() && leaf in name) return 70
        if (name in leaf) return 60
        val stem = name.substringBeforeLast('.', name)
        if (stem == leafStem && leafStem.isNotEmpty()) return 50
        if (leafExt.isNotEmpty() && name.endsWith(".$leafExt")) return 20
        if (stem.startsWith(leafStem) && leafStem.isNotEmpty()) return 10
        return 0
    }

    /**
     * 组装「文件不存在」的错误文案：路径 + 候选 + 缩小查找的下一步。
     * 审计里 readFile 失败的主因就是文件不存在，而旧文案只回一句路径，模型只能猜或重试。
     * 候选列表另放在错误正文之后，与 [closest] 的返回结构分开，便于前端按行渲染。
     */
    fun notFoundDetail(path: String, fileAccess: FileAccessProvider): String {
        val candidates = runCatching { closest(path, fileAccess) }.getOrDefault(emptyList())
        return if (candidates.isEmpty()) {
            val parent = runCatching { fileAccess.parentPath(path) }.getOrNull()
            val parentExists = parent != null && runCatching { fileAccess.exists(parent) }.getOrDefault(false)
            when {
                parent == null -> "用 list 查看 / 下的目录结构。"
                parentExists -> "目录 $parent 存在但没有相近条目，用 list $parent 查看实际文件名。"
                else -> "父目录 $parent 也不存在，先用 list 确认上级目录。"
            }
        } else {
            "最接近的候选：\n" + candidates.joinToString("\n") { (p, kind) -> "- $p（$kind）" }
        }
    }

    /**
     * 路径里带通配符时的提示：readFile 按字面路径解析，`*`/`?`/`[]` 不会被展开。
     * 返回 null 表示路径里没有通配符，按正常流程走。
     */
    fun wildcardHint(path: String): String? {
        if (!path.any { it == '*' || it == '?' || it == '[' }) return null
        val parent = path.substringBeforeLast('/', "")
        val dir = parent.ifEmpty { "." }
        return "路径含通配符，readFile 按字面路径解析、不展开通配符：$path\n" +
            "先用 list $dir 拿到真实文件名（或用 search 按内容/文件名定位），再用确切路径读取。"
    }

    /**
     * 当前执行环境里读文件应按哪个根目录（不同的读取后端，其“root”不同）。
     * expand 是扩展函数，避免在两个 provider 之间引入强耦合的 import。
     */
    fun resolveAbsolute(path: String, expand: (String) -> String): String =
        expand(path.trim()).let { if (it.startsWith("/")) it else "/$it" }
}
