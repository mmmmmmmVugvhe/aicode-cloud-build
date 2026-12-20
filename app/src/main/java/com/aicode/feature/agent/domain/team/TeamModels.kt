package com.aicode.feature.agent.domain.team

import kotlinx.serialization.Serializable

@Serializable
enum class TeamStatus { RUNNING, PAUSED, STOPPED, COMPLETED }

@Serializable
enum class TeamTaskStatus { PENDING, RUNNING, AWAITING_REVIEW, ACCEPTED, FAILED, BLOCKED, CANCELLED }

@Serializable
data class TeamEvent(
    val revision: Int,
    val type: String,
    val at: Long,
    val taskId: String? = null,
    val sessionId: String? = null,
    val reason: String = ""
)

@Serializable
data class TeamTask(
    val id: String,
    val title: String,
    val prompt: String,
    val dependencies: List<String> = emptyList(),
    val writePaths: List<String> = emptyList(),
    val tier: String = "standard",
    val readOnly: Boolean = true,
    val fileToolsOnly: Boolean = false,
    /**
     * Opt-in cooperative editing: tasks that both set this may run concurrently even when their
     * declared write scopes overlap. Conflicts are still caught by the workspace file lock and the
     * per-session write-before-version check (STALE_FILE), so a stale edit is rejected, never
     * silently merged.
     */
    val sharedWrites: Boolean = false,
    val status: TeamTaskStatus = TeamTaskStatus.PENDING,
    val attempt: Int = 0,
    val sessionId: String? = null,
    val reviewSessionId: String? = null,
    val output: String = "",
    val executionEvidence: String = "",
    val evidence: String = "",
    val artifactVersion: String = "",
    val reviewOutput: String = "",
    val reviewVersion: String = "",
    val feedback: String = "",
    val decisionReason: String = "",
    val model: String = "",
    val reviewCompleted: Boolean = false,
    val reviewSucceeded: Boolean = false,
    val activeSessionId: String? = null
)

@Serializable
data class TeamRun(
    val id: String,
    val rootSessionId: String,
    val coordinatorSessionId: String,
    val goal: String,
    val providerId: String = "",
    val model: String = "",
    val workspacePath: String = "",
    val mode: String = "BUILD",
    val backendInstanceId: String = "",
    val revision: Int = 1,
    val status: TeamStatus = TeamStatus.RUNNING,
    val reviewMode: ReviewMode = ReviewMode.FINAL_ONLY,
    val maxParallel: Int = 6,
    val maxAttempts: Int = 3,
    val maxTasks: Int = 24,
    val maxDispatches: Int = 60,
    val dispatchCount: Int = 0,
    val tasks: List<TeamTask> = emptyList(),
    val createdAt: Long,
    val updatedAt: Long,
    val events: List<TeamEvent> = emptyList(),
    val dispatchedSessionIds: List<String> = emptyList(),
    val finalReviewSessionId: String? = null,
    val finalReviewOutput: String = "",
    val finalReviewVersion: String = "",
    val finalReviewCompleted: Boolean = false,
    val finalReviewSucceeded: Boolean = false,
    val finalAccepted: Boolean = false,
    val finalEvidence: String = "",
    val finalReviewActive: Boolean = false,
    val finalReviewNeedsConfirmation: Boolean = false,
    /** Null on legacy records; new runs snapshot the client's selection. */
    val dispatchMode: TeamDispatchMode? = null,
    val customization: TeamCustomization = TeamCustomization(),
    /** Durable coordinator wake: capacity pressure is a queue, never implicit cancellation. */
    val coordinatorWakePending: Boolean = false,
    val coordinatorWakeReason: String = "",
    val finalReviewQueued: Boolean = false
)
