package com.aicode.feature.agent.domain.team

import kotlinx.serialization.Serializable

/** Per-root preferences; a run keeps a snapshot so editing settings cannot change active work. */
@Serializable
data class TeamCustomization(
    val workerParallelism: Int? = null,
    val coordinatorModel: String? = null,
    val workerModel: String? = null,
    val reviewerModel: String? = null
) {
    fun validate(availableModels: List<String>? = null): TeamCustomization {
        require(workerParallelism == null || workerParallelism in 1..8) { "Worker concurrency must be between 1 and 8" }
        for (model in listOfNotNull(coordinatorModel, workerModel, reviewerModel)) {
            require(model.isNotBlank() && model.length <= 256) { "Choose a valid configured model" }
            require(availableModels == null || model in availableModels) { "The selected team model is no longer available: $model" }
        }
        return this
    }

    fun parallelism(mode: TeamDispatchMode, policyLimit: Int): Int =
        minOf(workerParallelism ?: mode.maxWorkers, policyLimit)
}
