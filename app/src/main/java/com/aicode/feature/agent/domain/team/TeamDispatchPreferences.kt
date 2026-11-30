package com.aicode.feature.agent.domain.team

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TeamDispatchPreferences @Inject constructor(
    @ApplicationContext context: Context
) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val _mode = MutableStateFlow(readMode())

    val mode: StateFlow<TeamDispatchMode> = _mode.asStateFlow()

    @Synchronized
    fun setMode(mode: TeamDispatchMode) {
        _mode.value = mode
        preferences.edit().putString(MODE_KEY, mode.name).apply()
    }

    private fun readMode(): TeamDispatchMode =
        preferences.getString(MODE_KEY, null)
            ?.let { stored -> runCatching { TeamDispatchMode.valueOf(stored) }.getOrNull() }
            ?: TeamDispatchMode.DIRECT_FOUR

    private companion object {
        const val PREFERENCES_NAME = "agent_team_dispatch"
        const val MODE_KEY = "mode"
    }
}
