package com.aicode.feature.agent.domain.team

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Shared input boundary for team(start, tasks=...) and team(plan). */
object TeamTaskInput {
    fun startup(value: JsonElement?): List<TeamTask> {
        if (value == null) return emptyList()
        require(value is JsonArray && value.isNotEmpty()) { "tasks must be a non-empty array when supplied" }
        return parse(value)
    }

    fun parse(tasks: JsonArray): List<TeamTask> = tasks.map { element ->
        val item = element as? JsonObject ?: error("Each task must be an object")
        fun field(name: String, required: Boolean = true): String {
            val value = item[name]
            if (value == null && !required) return ""
            require(value is JsonPrimitive && value.isString) { "$name must be a string" }
            return value.content.also { if (required) require(it.isNotBlank()) { "$name must not be blank" } }
        }
        fun list(name: String): List<String> = (item[name] as? JsonArray
            ?: error("$name must be an array")).map { value ->
            require(value is JsonPrimitive && value.isString) { "$name must contain strings" }
            value.content
        }
        val fileToolsOnly = item["file_tools_only"]?.let { value ->
            require(value is JsonPrimitive && !value.isString && value.booleanOrNull != null) { "file_tools_only must be a boolean" }
            requireNotNull(value.booleanOrNull)
        } ?: false
        val sharedWrites = item["shared_writes"]?.let { value ->
            require(value is JsonPrimitive && !value.isString && value.booleanOrNull != null) { "shared_writes must be a boolean" }
            requireNotNull(value.booleanOrNull)
        } ?: false
        val writePaths = list("write_paths")
        val tier = field("tier", required = false).ifBlank { "standard" }
        require(tier in setOf("light", "standard", "strong")) { "Unknown task tier" }
        TeamTask(
            id = field("id"), title = field("title"), prompt = field("prompt"),
            dependencies = list("dependencies"), writePaths = writePaths,
            readOnly = writePaths.isEmpty(), tier = tier, fileToolsOnly = fileToolsOnly, sharedWrites = sharedWrites
        )
    }
}
