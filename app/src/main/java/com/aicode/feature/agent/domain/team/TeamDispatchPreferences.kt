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
    private val enabledSessions = MutableStateFlow(readEnabled())

    /**
     * Durable per-session opt-in. A session that once started a team keeps the team tool even
     * after the run is dismissed, and a user can switch the tool on for a session that never ran
     * one. Gateway /health is a capability hint, not the only source of availability.
     */
    fun teamEnabled(sessionId: String?): Boolean = sessionId?.let(enabledSessions.value::get) == true

    fun teamEnabledFlow(sessionId: String?): Flow<Boolean> =
        enabledSessions.map { sessionId?.let(it::get) == true }

    @Synchronized
    fun setTeamEnabled(sessionId: String, enabled: Boolean) {
        require(sessionId.isNotBlank()) { "A root session is required" }
        enabledSessions.value = enabledSessions.value + (sessionId to enabled)
        preferences.edit().putBoolean("$ENABLED_PREFIX$sessionId", enabled).apply()
    }

    private fun readEnabled(): Map<String, Boolean> =
        preferences.all.mapNotNull { (key, value) ->
            if (!key.startsWith(ENABLED_PREFIX) || value !is Boolean) return@mapNotNull null
            key.removePrefix(ENABLED_PREFIX) to value
        }.toMap()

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
        const val ENABLED_PREFIX = "enabled:"
    }
}
