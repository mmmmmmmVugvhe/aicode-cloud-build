package com.aicode.feature.agent.domain.team

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TeamDispatchPreferences @Inject constructor(
    @ApplicationContext context: Context
) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val legacyDefault = MutableStateFlow(readLegacyDefault())
    private val selections = MutableStateFlow(readSelections())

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
        preferences.edit().putString(selectionKey(sessionId), mode.name).apply()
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
    }
}
