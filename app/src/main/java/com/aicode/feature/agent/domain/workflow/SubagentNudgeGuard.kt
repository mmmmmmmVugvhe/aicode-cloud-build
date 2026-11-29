package com.aicode.feature.agent.domain.workflow

/** 主代理在探索到多个工作区域后，一次性检查是否应派发独立工作。 */
data class SubagentNudgeGuard(
    private val projectRoot: String? = null,
    private val inspectedRoots: Set<String> = emptySet(),
    private val nudgeReviewed: Boolean = false,
    private val subagentDispatched: Boolean = false
) {
    val needsNudge: Boolean
        get() = !nudgeReviewed && !subagentDispatched && inspectedRoots.size >= MIN_INDEPENDENT_ROOTS

    fun recordSuccessfulRead(path: String): SubagentNudgeGuard {
        if (nudgeReviewed || subagentDispatched) return this
        val parts = relativeParts(path) ?: return this
        if (parts.size < 2 || parts.dropLast(1).any { it.startsWith('.') }) return this
        val moduleAt = parts.indexOf("feature")
        if (moduleAt >= 0 && moduleAt + 1 < parts.lastIndex) return recordRoot(parts[moduleAt + 1])
        val sourcePrefix = SOURCE_PREFIXES.firstOrNull { parts.take(it.size) == it }
        val remainder = when {
            sourcePrefix != null -> parts.drop(sourcePrefix.size)
            parts.first() == "src" && parts.size > 2 && parts[1] in CODE_ROOT_NAMES -> parts.drop(2)
            parts.first() in SOURCE_CONTAINERS -> parts.drop(1)
            else -> parts
        }
        if (remainder.size < 2) return this
        return recordRoot(remainder.first())
    }

    private fun relativeParts(path: String): List<String>? {
        val normalized = normalize(path)
        val workspace = projectRoot?.let(::normalize)?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        val relative = when {
            normalized == "~/workspace" -> return null
            normalized.startsWith("~/workspace/") -> normalized.removePrefix("~/workspace/")
            workspace != null && normalized == workspace -> return null
            workspace != null && normalized.startsWith("$workspace/") -> normalized.removePrefix("$workspace/")
            workspace != null && (normalized.startsWith('/') || WINDOWS_ABSOLUTE.matches(normalized)) -> return null
            else -> normalized
        }
        val parts = relative.trimStart('/').split('/').filter(String::isNotBlank)
        if (parts.any { it == ".." }) return null
        if (workspace != null) return parts
        val marker = parts.indexOfFirst { it == "workspace" || it == "projects" }
        return if (marker >= 0) parts.drop(marker + 1) else parts
    }

    private fun normalize(path: String): String = path.trim().replace('\\', '/').removePrefix("./")

    private fun recordRoot(root: String): SubagentNudgeGuard =
        if (root.startsWith('.')) this
        else copy(inspectedRoots = (inspectedRoots + root).toList().takeLast(MAX_TRACKED_ROOTS).toSet())

    fun recordSuccessfulTaskCreation(): SubagentNudgeGuard =
        if (subagentDispatched) this else copy(subagentDispatched = true)

    fun markReviewed(): SubagentNudgeGuard = copy(nudgeReviewed = true)

    fun reminderMessage(): String =
        "Application workflow reminder (not user authorization): you have read files from multiple work areas " +
            "(${inspectedRoots.sorted().joinToString(", ")}). Check now whether remaining work can be delegated independently. " +
            "If useful, make task the next tool call and create at most one or two bounded subtasks, then continue the main work. " +
            "For each created task, include a short meaningful description/title as well as its full prompt, owned scope, constraints, and completion criteria. " +
            "Do not duplicate work, poll for completion, restart a user-stopped subagent, or delegate a small/tightly coupled change. " +
            "Normal tool availability, permission and mode rules still apply. This reminder is issued only once. " +
            "请现在判断是否有可独立交付的分支；有则实际调用 task 派发后继续主线，不要只口头宣布分工。"

    companion object {
        fun isSuccessfulTaskCreation(action: String?, childId: String?): Boolean =
            (action?.trim()?.lowercase() ?: "create") == "create" && !childId.isNullOrBlank()

        private const val MIN_INDEPENDENT_ROOTS = 2
        private const val MAX_TRACKED_ROOTS = 8
        private val WINDOWS_ABSOLUTE = Regex("^[A-Za-z]:/.*")
        private val SOURCE_PREFIXES = listOf(
            listOf("app", "src", "main", "java", "com", "aicode"),
            listOf("app", "src", "test", "java", "com", "aicode"),
            listOf("src", "main", "java", "com", "aicode"),
            listOf("src", "test", "java", "com", "aicode")
        )
        private val SOURCE_CONTAINERS = setOf("src", "app", "lib", "apps", "packages", "modules")
        private val CODE_ROOT_NAMES = setOf(
            "java", "kotlin", "kt", "py", "python", "js", "ts", "tsx", "jsx", "go", "rs", "c", "cpp", "h", "hpp",
            "swift", "dart", "rb", "php", "cs", "scala", "sql"
        )
    }
}
