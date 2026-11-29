package com.aicode.feature.plugin.presentation.web

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.core.theme.AppThemePreset
import com.aicode.feature.settings.data.repository.AppThemeMode
import com.aicode.feature.settings.data.repository.ThemeSettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class PluginWebWorkspaceActivity : ComponentActivity() {
    @Inject lateinit var themeSettings: ThemeSettingsRepository
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PluginWebWorkspace.state.value.pluginId.isBlank()) {
            finish()
            return
        }
        setContent {
            val mode by themeSettings.themeModeFlow.collectAsStateWithLifecycle(AppThemeMode.AUTO)
            val preset by themeSettings.themePresetIdFlow.collectAsStateWithLifecycle(null)
            val dynamic by themeSettings.dynamicColorFlow.collectAsStateWithLifecycle(false)
            val dark = when (mode) {
                AppThemeMode.AUTO -> isSystemInDarkTheme()
                AppThemeMode.DARK -> true
                AppThemeMode.LIGHT -> false
            }
            AIEditorTheme(darkTheme = dark, preset = AppThemePreset.findById(preset), dynamicColor = dynamic) {
                PluginWebWorkspaceScreen(
                    onBack = ::finish,
                    onCommand = ::command
                )
            }
        }
    }

    private fun command(command: String, ids: List<Int>) {
        val state = PluginWebWorkspace.state.value
        lifecycleScope.launch {
            runCatching {
                PluginWebWorkspace.command(applicationContext, state.pluginId, state.pageKey, command, ids)
            }.onFailure {
                Toast.makeText(this@PluginWebWorkspaceActivity,
                    R.string.plugin_web_workspace_operation_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        PluginWebWorkspace.resumeActivity(this)
    }

    override fun onPause() {
        PluginWebWorkspace.pauseActivity(this)
        super.onPause()
    }

    override fun onDestroy() {
        PluginWebWorkspace.releaseActivity(this)
        super.onDestroy()
    }
}
