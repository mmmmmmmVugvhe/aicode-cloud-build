package com.aicode.feature.agent.domain.team

/** A bounded protocol view; the repository and acceptance checks retain complete evidence. */
object TeamProtocolView {
    fun project(run: TeamRun, taskId: String? = null, summaryOnly: Boolean = false): TeamRun {
        val detailed = !taskId.isNullOrBlank()
        val selected = if (taskId == "@final") emptyList() else if (detailed) {
            listOf(requireNotNull(run.tasks.firstOrNull { it.id == taskId }) { "Unknown task: $taskId" })
        } else run.tasks
        return run.copy(
            goal = clip(run.goal, if (summaryOnly) 600 else 3000),
            tasks = selected.map { task -> task.copy(
                prompt = clip(task.prompt, if (detailed) 6000 else if (summaryOnly) 0 else 800),
                output = clip(task.output, if (detailed) 8000 else if (summaryOnly) 160 else 350),
                executionEvidence = clip(task.executionEvidence, if (detailed) 12000 else 0),
                evidence = clip(task.evidence, if (detailed) 3000 else if (summaryOnly) 0 else 300),
                reviewOutput = clip(task.reviewOutput, if (detailed) 32000 else if (summaryOnly) 0 else 1200),
                feedback = clip(task.feedback, if (detailed) 3000 else 600),
                decisionReason = clip(task.decisionReason, if (detailed) 3000 else 300)
            ) },
            events = run.events.takeLast(16).map { it.copy(reason = clip(it.reason, 300)) },
            finalReviewOutput = clip(run.finalReviewOutput, if (taskId == "@final") 32000 else if (summaryOnly) 0 else 8000)
        )
    }

    private fun clip(value: String, limit: Int): String = if (value.length <= limit) value else {
        value.take(limit) + "\n[View shortened; use team(action=read, task_id=...) for task evidence. Full records remain persisted.]"
    }
}
