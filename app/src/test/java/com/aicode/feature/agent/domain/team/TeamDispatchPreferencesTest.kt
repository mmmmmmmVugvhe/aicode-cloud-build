package com.aicode.feature.agent.domain.team

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TeamDispatchPreferencesTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        sharedPreferences().edit().clear().commit()
    }

    @After
    fun tearDown() {
        sharedPreferences().edit().clear().commit()
    }

    @Test
    fun sessionsKeepIndependentSelectionsAcrossRecreation() = runTest {
        val preferences = TeamDispatchPreferences(context)

        preferences.setMode("session-a", TeamDispatchMode.PAIRED_TWO)
        preferences.setMode("session-b", TeamDispatchMode.DIRECT_FOUR)

        val restored = TeamDispatchPreferences(context)
        assertEquals(TeamDispatchMode.PAIRED_TWO, restored.mode("session-a"))
        assertEquals(TeamDispatchMode.DIRECT_FOUR, restored.mode("session-b"))
        assertEquals(TeamDispatchMode.DIRECT_FOUR, restored.mode("session-c"))
        assertEquals(TeamDispatchMode.DIRECT_FOUR, restored.modeFlow("session-b").first())
    }

    @Test
    fun selectingPairedForOneSessionDoesNotChangeAnyOtherSession() = runTest {
        val preferences = TeamDispatchPreferences(context)
        preferences.setMode("session-b", TeamDispatchMode.DIRECT_FOUR)

        preferences.setMode("session-a", TeamDispatchMode.PAIRED_TWO)

        assertEquals(TeamDispatchMode.PAIRED_TWO, preferences.mode("session-a"))
        assertEquals(TeamDispatchMode.DIRECT_FOUR, preferences.mode("session-b"))
        assertEquals(TeamDispatchMode.DIRECT_FOUR, preferences.mode("session-c"))
        assertEquals(TeamDispatchMode.DIRECT_FOUR, preferences.modeFlow("session-b").first())
        assertEquals(null, sharedPreferences().getString("mode", null))
    }

    @Test
    fun legacyGlobalValueIsOnlyTheDefaultForUnselectedSessions() {
        sharedPreferences().edit().putString("mode", TeamDispatchMode.PAIRED_TWO.name).commit()
        val preferences = TeamDispatchPreferences(context)
        preferences.setMode("session-a", TeamDispatchMode.DIRECT_FOUR)

        preferences.setMode("session-b", TeamDispatchMode.DIRECT_FOUR)

        assertEquals(TeamDispatchMode.DIRECT_FOUR, preferences.mode("session-a"))
        assertEquals(TeamDispatchMode.DIRECT_FOUR, preferences.mode("session-b"))
        assertEquals(TeamDispatchMode.PAIRED_TWO, preferences.mode("session-c"))
        assertEquals(TeamDispatchMode.PAIRED_TWO.name, sharedPreferences().getString("mode", null))
    }

    @Test
    fun customModelsAndConcurrencyAreIsolatedAndPersisted() = runTest {
        val preferences = TeamDispatchPreferences(context)
        val selected = TeamCustomization(3, "coordinator", "worker", "reviewer")
        preferences.setCustomization("session-a", selected)
        val restored = TeamDispatchPreferences(context)
        assertEquals(selected, restored.customization("session-a"))
        assertEquals(selected, restored.customizationFlow("session-a").first())
        assertEquals(TeamCustomization(), restored.customization("session-b"))
    }

    @Test
    fun choosingPresetResetsOnlyConcurrencyOverride() {
        val preferences = TeamDispatchPreferences(context)
        preferences.setCustomization("session-a", TeamCustomization(1, workerModel = "worker"))
        preferences.setMode("session-a", TeamDispatchMode.DIRECT_FOUR)
        assertEquals(TeamCustomization(workerModel = "worker"), preferences.customization("session-a"))
        assertEquals(TeamCustomization(workerModel = "worker"), TeamDispatchPreferences(context).customization("session-a"))
    }

    @Test
    fun malformedStoredCustomizationDoesNotBreakModeLoading() {
        sharedPreferences().edit().putString("custom:session-a", "broken").commit()
        val preferences = TeamDispatchPreferences(context)
        assertEquals(TeamCustomization(), preferences.customization("session-a"))
        assertEquals(TeamDispatchMode.DIRECT_FOUR, preferences.mode("session-a"))
    }

    private fun sharedPreferences() =
        context.getSharedPreferences("agent_team_dispatch", Context.MODE_PRIVATE)
}
