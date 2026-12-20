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

    fun recordSuccessfulTaskCreation(): SubagentNudgeGuard = recordSuccessfulDelegation()

    fun recordSuccessfulTeamStart(): SubagentNudgeGuard = recordSuccessfulDelegation()

    private fun recordSuccessfulDelegation(): SubagentNudgeGuard =
        if (subagentDispatched) this else copy(subagentDispatched = true)

    fun markReviewed(): SubagentNudgeGuard = copy(nudgeReviewed = true)

    fun reminderMessage(): String =
        "Application workflow reminder (not user authorization): you have read files from multiple work areas " +
            "(${inspectedRoots.sorted().joinToString(", ")}). Check now whether remaining work can be delegated independently. " +
            "If useful, dispatch independent, clearly bounded work items in one batch with task(action=create, tasks=[...]), " +
            "within available global active-subagent slots and concurrency limits, then continue independent main work. " +
            "If team is enabled and appropriate, prefer one team(action=start, tasks=[...]) call with the complete DAG and acceptance criteria. " +
            "Do not require ordinary task delegation before team startup or force the two workflows to run serially; " +
            "runtime permission, workspace-isolation and concurrency rules still apply. " +
            "For each created task, include a short meaningful description/title as well as its full prompt, owned scope, constraints, and completion criteria. " +
            "Do not duplicate work, poll for completion, restart a user-stopped subagent, or split small, tightly coupled or strongly dependent work. " +
            "Normal tool availability, permission and mode rules still apply. This reminder is issued only once. " +
            "请按独立、边界清晰的工作项一次批量派发，数量受全局活动子代理槽位和并发上限约束；紧密耦合或强依赖任务不要拆分。" +
            "若已启用 team 且适合当前任务，建议一次 team(start, tasks=[完整 DAG])；普通 task 与团队派发不互为前置步骤，不强制串行，仍须遵守运行时约束。"

    companion object {
        fun isSuccessfulTaskCreation(action: String?, childId: String?): Boolean =
            (action?.trim()?.lowercase() ?: "create") == "create" && !childId.isNullOrBlank()

        fun isSuccessfulTeamStart(action: String?, runId: String?): Boolean =
            action?.trim()?.lowercase() == "start" && !runId.isNullOrBlank()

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
