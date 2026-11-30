package com.aicode.feature.agent.domain.team

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TeamDispatchPreferences @Inject constructor(
    @ApplicationContext context: Context
) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val legacyDefault = MutableStateFlow(readLegacyDefault())
    private val selections = MutableStateFlow(readSelections())
    private val json = Json { ignoreUnknownKeys = true }
    private val customizations = MutableStateFlow(readCustomizations())

    fun customization(sessionId: String?): TeamCustomization =
        customizations.value[sessionId] ?: TeamCustomization()

    fun customizationFlow(sessionId: String?): Flow<TeamCustomization> =
        customizations.map { it[sessionId] ?: TeamCustomization() }

    @Synchronized
    fun setCustomization(sessionId: String, value: TeamCustomization) {
        require(sessionId.isNotBlank()) { "A root session is required" }
        value.validate()
        customizations.value = customizations.value + (sessionId to value)
        preferences.edit().putString("$CUSTOM_PREFIX$sessionId", json.encodeToString(value)).apply()
    }

    private fun readCustomizations(): Map<String, TeamCustomization> =
        preferences.all.mapNotNull { (key, value) ->
            if (!key.startsWith(CUSTOM_PREFIX) || value !is String) return@mapNotNull null
            val selected = runCatching { json.decodeFromString<TeamCustomization>(value).validate() }.getOrNull()
                ?: return@mapNotNull null
            key.removePrefix(CUSTOM_PREFIX) to selected
        }.toMap()

    fun mode(sessionId: String?): TeamDispatchMode =
        sessionId?.let(selections.value::get) ?: legacyDefault.value

    fun modeFlow(sessionId: String?): Flow<TeamDispatchMode> =
        combine(selections, legacyDefault) { selected, default ->
            sessionId?.let(selected::get) ?: default
        }

    @Synchronized
    fun setMode(sessionId: String, mode: TeamDispatchMode) {
        require(sessionId.isNotBlank()) { "A root session is required" }
        selections.value = selections.value + (sessionId to mode)
        val selected = customization(sessionId).copy(workerParallelism = null)
        customizations.value = customizations.value + (sessionId to selected)
        preferences.edit().putString(selectionKey(sessionId), mode.name)
            .putString("$CUSTOM_PREFIX$sessionId", json.encodeToString(selected)).apply()
    }

    private fun readSelections(): Map<String, TeamDispatchMode> =
        preferences.all.mapNotNull { (key, value) ->
            val sessionId = key.removePrefix(SELECTION_PREFIX).takeIf { it != key } ?: return@mapNotNull null
            val mode = (value as? String)?.let { stored ->
                runCatching { TeamDispatchMode.valueOf(stored) }.getOrNull()
            } ?: return@mapNotNull null
            sessionId to mode
        }.toMap()

    private fun readLegacyDefault(): TeamDispatchMode =
        preferences.getString(LEGACY_MODE_KEY, null)
            ?.let { stored -> runCatching { TeamDispatchMode.valueOf(stored) }.getOrNull() }
            ?: TeamDispatchMode.DIRECT_FOUR

    private fun selectionKey(sessionId: String) = "$SELECTION_PREFIX$sessionId"

    private companion object {
        const val PREFERENCES_NAME = "agent_team_dispatch"
        const val LEGACY_MODE_KEY = "mode"
        const val SELECTION_PREFIX = "session:"
        const val CUSTOM_PREFIX = "custom:"
    }
}
