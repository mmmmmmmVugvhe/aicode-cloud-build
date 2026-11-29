package com.aicode.feature.plugin.presentation.web

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@ConsistentCopyVisibility
internal data class PluginWebProfileLifecycle private constructor(
    val active: String,
    val retired: List<String>
) {
    fun rotate(baseName: String, generation: String): PluginWebProfileLifecycle {
        require(generation.matches(Regex("[a-f0-9]{32}")))
        val next = "${baseName}_$generation"
        require(next != active && next !in retired)
        return PluginWebProfileLifecycle(next, retired + active).also { it.validate(baseName) }
    }

    fun cleaned(baseName: String, profileName: String): PluginWebProfileLifecycle {
        require(profileName in retired)
        return copy(retired = retired - profileName).also { it.validate(baseName) }
    }

    fun encode(): String = buildJsonObject {
        put("active", active)
        put("retired", JsonArray(retired.map(::JsonPrimitive)))
    }.toString()

    private fun validate(baseName: String) {
        fun belongs(name: String) = name == baseName ||
            name.startsWith("${baseName}_") && name.removePrefix("${baseName}_")
                .matches(Regex("[a-f0-9]{32}"))
        require(belongs(active) && retired.all(::belongs))
        require(active !in retired && retired.distinct().size == retired.size)
    }

    companion object {
        fun restore(baseName: String, saved: String?): PluginWebProfileLifecycle {
            if (saved == null) return PluginWebProfileLifecycle(baseName, emptyList())
            val obj = Json.parseToJsonElement(saved) as JsonObject
            val active = (obj.getValue("active") as JsonPrimitive).also { require(it.isString) }.content
            val retired = (obj.getValue("retired") as JsonArray).map {
                (it as JsonPrimitive).also { name -> require(name.isString) }.content
            }
            return PluginWebProfileLifecycle(active, retired).also { it.validate(baseName) }
        }
    }
}
