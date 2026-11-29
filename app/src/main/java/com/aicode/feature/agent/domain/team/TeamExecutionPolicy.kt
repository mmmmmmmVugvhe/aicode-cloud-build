package com.aicode.feature.agent.domain.team

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** A gateway opt-in is snapshotted into the durable run; it never changes an existing run. */
data class TeamExecutionPolicy(
    val enabled: Boolean = false,
    val maxParallel: Int = 3,
    val maxAttempts: Int = 3,
    val maxDispatches: Int = 40
) {
    companion object {
        const val PROVIDER_ID = "plugin:raccoon.gateway:raccoon"
        fun parse(value: JsonObject?): TeamExecutionPolicy {
            if (value == null) return TeamExecutionPolicy()
            fun number(name: String, default: Int, range: IntRange): Int? =
                value[name]?.jsonPrimitive?.intOrNull?.takeIf { it in range }
                    ?: if (name !in value) default else null
            return runCatching {
                if (value["version"]?.jsonPrimitive?.intOrNull != 1 ||
                    value["enabled"]?.jsonPrimitive?.booleanOrNull != true) return TeamExecutionPolicy()
                TeamExecutionPolicy(
                    enabled = true,
                    maxParallel = number("maxParallel", 3, 1..3) ?: return TeamExecutionPolicy(),
                    maxAttempts = number("maxAttempts", 3, 1..3) ?: return TeamExecutionPolicy(),
                    maxDispatches = number("maxDispatches", 40, 1..60) ?: return TeamExecutionPolicy()
                )
            }.getOrDefault(TeamExecutionPolicy())
        }
    }
}
