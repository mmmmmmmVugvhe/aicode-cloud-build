package com.aicode.feature.agent.domain.team

import kotlinx.serialization.Serializable

@Serializable
enum class TeamDispatchMode {
    DIRECT_FOUR,
    PAIRED_TWO;

    val maxWorkers: Int
        get() = when (this) {
            DIRECT_FOUR -> 4
            PAIRED_TWO -> 2
        }
}
