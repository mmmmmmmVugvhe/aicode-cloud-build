package com.aicode.feature.agent.domain.team

/** Converts four independent modules to two bounded assignments without losing their checks. */
object TeamTaskGrouping {
    fun prepare(tasks: List<TeamTask>, mode: TeamDispatchMode): List<TeamTask> {
        if (mode != TeamDispatchMode.PAIRED_TWO || tasks.size <= 2) return tasks
        require(tasks.size <= 4 && tasks.all { it.dependencies.isEmpty() }) {
            "Paired mode accepts at most four independent modules; combine dependent modules into at most two assignments or select direct mode"
        }
        return tasks.chunked(2).map { modules ->
            val paths = modules.flatMap { it.writePaths }.distinct()
            val tier = when {
                modules.any { it.tier == "strong" } -> "strong"
                modules.any { it.tier == "standard" } -> "standard"
                else -> "light"
            }
            modules.first().copy(
                title = modules.joinToString(" + ") { it.title },
                prompt = "Complete every module below within this one assignment. Preserve each module's acceptance criteria and report its checks separately. Do not delegate.\n\n" +
                    modules.joinToString("\n\n") { "Module ${it.id}: ${it.title}\n${it.prompt}" },
                writePaths = paths,
                readOnly = paths.isEmpty(),
                tier = tier
            )
        }
    }
}
