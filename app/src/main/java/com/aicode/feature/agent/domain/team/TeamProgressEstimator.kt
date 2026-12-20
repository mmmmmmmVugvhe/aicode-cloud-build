package com.aicode.feature.agent.domain.team

import kotlinx.serialization.Serializable
import kotlin.math.ceil
import kotlin.math.max

@Serializable
data class TeamProgressSnapshot(
    val progressPercent: Int,
    val elapsedMs: Long,
    val remainingLowerMs: Long?,
    val remainingUpperMs: Long?,
    val stage: String,
    val sampleCount: Int,
    val acceptedTasks: Int,
    val totalTasks: Int,
    val runningTasks: Int,
    val awaitingReviewTasks: Int
)

/** Estimates phase completion, not token progress. Time ranges include dependency and write-scope waits. */
object TeamProgressEstimator {
    private const val MINUTE = 60_000L
    private const val DEFAULT_WORK_MS = 3 * MINUTE
    private const val DEFAULT_REVIEW_MS = 2 * MINUTE
    private const val DEFAULT_DECISION_MS = 15_000L

    fun estimate(
        run: TeamRun,
        now: Long = System.currentTimeMillis(),
        history: List<TeamRun> = emptyList(),
        schedulingBlocked: Boolean = false
    ): TeamProgressSnapshot {
        val records = (listOf(run) + history.filter { it.providerId == run.providerId && it.model == run.model }).distinctBy { it.id }
        val workSamples = durations(records, "task_started", "task_finished")
        val reviewSamples = durations(records, "review_started", "review_finished") +
            durations(records, "final_review_started", "final_review_finished")
        val samples = workSamples.size + reviewSamples.size
        val workMs = median(workSamples, DEFAULT_WORK_MS)
        val reviewMs = median(reviewSamples, DEFAULT_REVIEW_MS)
        val accepted = run.tasks.count { it.status == TeamTaskStatus.ACCEPTED }
        val running = run.tasks.count { it.activeSessionId != null }
        val awaiting = run.tasks.count { it.status == TeamTaskStatus.AWAITING_REVIEW }
        val finalReviewReady = run.finalReviewCompleted && run.finalReviewSucceeded &&
            (run.reviewMode == ReviewMode.NONE || TeamReviewGate.rejection(run.finalReviewOutput) == null)
        val reviewRejected = (run.finalReviewCompleted && !finalReviewReady) ||
            (run.reviewMode == ReviewMode.PER_TASK && run.tasks.any {
                it.reviewCompleted && (!it.reviewSucceeded || TeamReviewGate.rejection(it.reviewOutput) != null)
            })
        val terminal = run.status == TeamStatus.COMPLETED || run.status == TeamStatus.STOPPED
        val elapsed = ((if (terminal) run.updatedAt else now) - run.createdAt).coerceAtLeast(0L)
        val blocked = run.tasks.any {
            it.status == TeamTaskStatus.BLOCKED ||
                (it.status == TeamTaskStatus.FAILED && it.attempt >= run.maxAttempts)
        }
        val stage = when {
            run.status == TeamStatus.COMPLETED && run.finalAccepted -> "completed"
            run.status == TeamStatus.STOPPED -> "stopped"
            run.status == TeamStatus.PAUSED -> "paused"
            blocked -> "blocked"
            run.coordinatorWakePending || run.finalReviewQueued || (schedulingBlocked && running == 0) -> "awaiting_slot"
            run.tasks.isEmpty() -> "planning"
            run.finalReviewActive -> "final_review"
            reviewRejected -> "awaiting_decision"
            finalReviewReady || run.finalAccepted -> "awaiting_completion"
            accepted == run.tasks.size -> "awaiting_final_review"
            running > 0 -> "executing"
            awaiting > 0 -> "awaiting_decision"
            else -> "queued"
        }
        val phases = run.tasks.sumOf {
            when (it.status) {
                TeamTaskStatus.ACCEPTED -> 0.9
                TeamTaskStatus.AWAITING_REVIEW -> 0.7
                else -> 0.0
            }
        }
        val percent = when {
            stage == "completed" || stage == "awaiting_final_review" || run.status == TeamStatus.STOPPED -> 100
            run.tasks.isEmpty() -> 0
            finalReviewReady || run.finalAccepted -> 95
            else -> (phases / run.tasks.size * 100).toInt().coerceIn(0, 90)
        }
        fun snapshot(lower: Long?, upper: Long?) = TeamProgressSnapshot(
            percent, elapsed, lower, upper, stage, samples, accepted, run.tasks.size, running, awaiting
        )
        if (stage == "completed") return snapshot(0, 0)
        if (schedulingBlocked && run.status == TeamStatus.RUNNING) return snapshot(null, null)
        if (stage in setOf("planning", "paused", "stopped", "blocked", "awaiting_slot") || run.finalReviewNeedsConfirmation || reviewRejected) {
            return snapshot(null, null)
        }

        fun activeRemaining(sessionId: String?, default: Long): Pair<Long, Boolean> {
            val start = run.events.lastOrNull { it.sessionId == sessionId && it.type.endsWith("_started") }?.at
            val spent = start?.let { (now - it).coerceAtLeast(0L) } ?: 0L
            return max(10_000L, default - spent) to (spent >= default)
        }
        var overrun = false
        val jobs = run.tasks.filter { it.status != TeamTaskStatus.ACCEPTED }.map { task ->
            val isReview = task.activeSessionId != null && task.activeSessionId == task.reviewSessionId
            val active = task.activeSessionId != null
            val needsWork = task.status != TeamTaskStatus.AWAITING_REVIEW
            val base = if (needsWork) workMs else reviewMs
            val left = if (active) activeRemaining(task.activeSessionId, if (isReview) reviewMs else base) else base to false
            overrun = overrun || left.second
            val service = (if (needsWork) left.first else 0L) +
                (if (run.reviewMode == ReviewMode.PER_TASK && !task.reviewCompleted) {
                    if (isReview) left.first else reviewMs
                } else 0L) + DEFAULT_DECISION_MS
            ScheduledTask(task, service)
        }
        val taskRemaining = schedule(jobs, run.maxParallel.coerceAtLeast(1)) ?: return snapshot(null, null)
        val finalRemaining = when {
            finalReviewReady || run.finalAccepted || run.reviewMode == ReviewMode.NONE -> DEFAULT_DECISION_MS
            run.finalReviewActive -> activeRemaining(run.finalReviewSessionId, reviewMs).let {
                overrun = overrun || it.second
                it.first + DEFAULT_DECISION_MS
            }
            else -> reviewMs + DEFAULT_DECISION_MS
        }
        val estimate = taskRemaining + finalRemaining
        // No samples and overdue active phases get a deliberately wider range.
        val lowerFactor = if (samples < 2 || overrun) 0.5 else 0.75
        val upperFactor = if (overrun) 2.5 else if (samples < 2) 2.0 else 1.5
        return snapshot((estimate * lowerFactor).toLong(), ceil(estimate * upperFactor).toLong())
    }

    private data class ScheduledTask(val task: TeamTask, val serviceMs: Long)
    private data class ActiveTask(val task: TeamTask, val end: Long)

    /** Small bounded list scheduling: dependency edges, worker slots and overlapping output leases. */
    private fun schedule(jobs: List<ScheduledTask>, workers: Int): Long? {
        val remaining = jobs.toMutableList()
        val active = mutableListOf<ActiveTask>()
        val unfinishedIds = jobs.map { it.task.id }.toSet()
        val done = mutableSetOf<String>()
        var time = 0L
        while (remaining.isNotEmpty() || active.isNotEmpty()) {
            val candidates = remaining.sortedByDescending { it.task.activeSessionId != null }
            for (job in candidates) {
                if (active.size >= workers) break
                if (job.task.dependencies.any { it in unfinishedIds && it !in done }) continue
                if (active.any { other -> conflicts(job.task.writePaths, other.task.writePaths) }) continue
                active += ActiveTask(job.task, time + job.serviceMs)
                remaining.remove(job)
            }
            if (active.isEmpty()) return null
            time = active.minOf { it.end }
            val finished = active.filter { it.end <= time }
            done += finished.map { it.task.id }
            active.removeAll(finished.toSet())
        }
        return time
    }

    private fun conflicts(first: List<String>, second: List<String>): Boolean = first.any { left ->
        second.any { right -> left == right || left.startsWith("$right/") || right.startsWith("$left/") }
    }

    private fun durations(runs: List<TeamRun>, started: String, finished: String): List<Long> = runs.flatMap { run ->
        val starts = run.events.filter { it.type == started && it.sessionId != null }.associateBy { it.sessionId }
        run.events.filter { it.type == finished }.mapNotNull { event ->
            starts[event.sessionId]?.let { (event.at - it.at).takeIf { duration -> duration in 1..86_400_000L } }
        }
    }

    private fun median(values: List<Long>, fallback: Long): Long {
        if (values.isEmpty()) return fallback
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2 else sorted[middle]
    }
}
