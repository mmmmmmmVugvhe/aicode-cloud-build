package com.aicode.feature.agent.domain.team

import kotlinx.serialization.Serializable

@Serializable
enum class TeamDispatchMode {
    DIRECT_FOUR,
    DIRECT_EIGHT,
    PAIRED_TWO;

    val maxWorkers: Int
        get() = when (this) {
            DIRECT_FOUR -> 4
            DIRECT_EIGHT -> 8
            PAIRED_TWO -> 2
        }
}
