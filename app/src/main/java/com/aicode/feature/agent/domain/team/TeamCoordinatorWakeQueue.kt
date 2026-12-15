package com.aicode.feature.agent.domain.team

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A fixed short window batches simultaneous completions without waiting for a quiet period. */
class TeamCoordinatorWakeQueue(
    private val scope: CoroutineScope,
    private val windowMs: Long = 200L,
    private val deliver: suspend (String, List<String>) -> Unit
) {
    private val pending = mutableMapOf<String, LinkedHashSet<String>>()
    private val delivering = mutableMapOf<String, Int>()

    fun hasPending(runId: String): Boolean = synchronized(pending) { runId in pending || runId in delivering }

    fun request(runId: String, reason: String) {
        val start = synchronized(pending) {
            val existing = pending[runId]
            if (existing != null) {
                if (existing.size < 24) existing += reason.take(600)
                false
            } else {
                pending[runId] = linkedSetOf(reason.take(600))
                true
            }
        }
        if (!start) return
        scope.launch {
            delay(windowMs)
            val reasons = synchronized(pending) {
                delivering[runId] = (delivering[runId] ?: 0) + 1
                pending.remove(runId)?.toList()
            }.orEmpty()
            try {
                if (reasons.isNotEmpty()) deliver(runId, reasons)
            } finally {
                synchronized(pending) {
                    val left = (delivering[runId] ?: 1) - 1
                    if (left == 0) delivering.remove(runId) else delivering[runId] = left
                }
            }
        }
    }
}

object TeamCoordinatorDigest {
    fun build(run: TeamRun, reasons: List<String>): String = buildString {
        appendLine("Team revision=${run.revision}; accepted=${run.tasks.count { it.status == TeamTaskStatus.ACCEPTED }}/${run.tasks.size}.")
        appendLine("B: handle all ready decisions in this wake. Inspect each task's actual tool evidence and current scoped fingerprint; accept or rework it immediately. Independent workers may continue. Do not repeat planning, poll, or ask A to perform acceptance.")
        appendLine(reasons.joinToString("\n").take(1_600))
        val ready = run.tasks.filter {
            it.status == TeamTaskStatus.AWAITING_REVIEW && it.activeSessionId == null &&
                (run.reviewMode != ReviewMode.PER_TASK || it.reviewCompleted)
        }
        appendLine("Ready decision ids: ${ready.joinToString { it.id }}")
        ready.forEach { task ->
            appendLine("Ready: ${task.id} attempt=${task.attempt} version=${task.artifactVersion}; report=${task.output.take(250)}")
        }
        if (run.tasks.isNotEmpty() && run.tasks.all { it.status == TeamTaskStatus.ACCEPTED }) {
            appendLine(if (run.finalReviewCompleted) "Final review finished: read task_id=@final; if it passed the team may already be auto-completed — check the current state instead of completing twice."
                else "All tasks accepted: final review starts automatically; do not call final_review; wait for its result.")
        }
    }.take(20_000)
}
