package com.aicode.feature.agent.domain.team

/** A task depends on its own outputs and the declared outputs of its transitive dependencies. */
object TeamTaskScope {
    fun affectedIds(run: TeamRun, taskId: String): Set<String> {
        require(run.tasks.any { it.id == taskId }) { "Unknown task: $taskId" }
        val affected = mutableSetOf(taskId)
        var changed: Boolean
        do {
            changed = false
            run.tasks.forEach { task ->
                if (task.id !in affected && task.dependencies.any { it in affected }) {
                    affected += task.id
                    changed = true
                }
            }
        } while (changed)
        return affected
    }

    /** Declared outputs of the task, its dependencies, and every scope another task may edit concurrently. */
    fun fingerprintPaths(run: TeamRun, task: TeamTask): List<String> {
        val byId = run.tasks.associateBy { it.id }
        val visited = mutableSetOf<String>()
        val paths = mutableSetOf<String>()
        fun visit(current: TeamTask) {
            if (!visited.add(current.id)) return
            paths += current.writePaths
            current.dependencies.forEach { id -> byId[id]?.let(::visit) }
        }
        visit(task)
        // Shared-write peers can change the same files; their scopes must invalidate this version.
        if (task.sharedWrites) {
            run.tasks.filter { it.id != task.id && it.sharedWrites }.forEach { peer ->
                if (task.writePaths.any { left -> peer.writePaths.any { right -> overlaps(left, right) } }) {
                    paths += peer.writePaths
                }
            }
        }
        return paths.sorted()
    }

    private fun overlaps(first: String, second: String): Boolean =
        first == second || first.startsWith("$second/") || second.startsWith("$first/")
}
