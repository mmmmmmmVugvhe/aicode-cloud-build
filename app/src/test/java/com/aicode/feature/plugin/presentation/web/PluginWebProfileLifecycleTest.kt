package com.aicode.feature.plugin.presentation.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginWebProfileLifecycleTest {
    private val base = PluginWebWorkspaceRules.profileName("plugin.a", 0)
    private val firstGeneration = "a".repeat(32)
    private val secondGeneration = "b".repeat(32)

    @Test
    fun `existing installations keep the original profile until explicitly reset or deleted`() {
        val state = PluginWebProfileLifecycle.restore(base, null)
        assertEquals(base, state.active)
        assertTrue(state.retired.isEmpty())
        assertEquals(state, PluginWebProfileLifecycle.restore(base, state.encode()))
    }

    @Test
    fun `rotation isolates a reused slot and durably tracks the previous login environment`() {
        val original = PluginWebProfileLifecycle.restore(base, null)
        val rotated = original.rotate(base, firstGeneration)
        assertNotEquals(original.active, rotated.active)
        assertEquals("${base}_$firstGeneration", rotated.active)
        assertEquals(listOf(original.active), rotated.retired)
        assertEquals(rotated, PluginWebProfileLifecycle.restore(base, rotated.encode()))
    }

    @Test
    fun `repeated reset preserves every old profile and never reuses a retired generation`() {
        val first = PluginWebProfileLifecycle.restore(base, null).rotate(base, firstGeneration)
        val second = first.rotate(base, secondGeneration)
        assertEquals(listOf(base, first.active), second.retired)
        assertFalse(second.active in second.retired)
        assertThrows(IllegalArgumentException::class.java) { second.rotate(base, firstGeneration) }
        assertThrows(IllegalArgumentException::class.java) { second.rotate(base, secondGeneration) }
    }

    @Test
    fun `cleaning one retired profile preserves both the active profile and other pending generations`() {
        val first = PluginWebProfileLifecycle.restore(base, null).rotate(base, firstGeneration)
        val second = first.rotate(base, secondGeneration)
        val cleaned = second.cleaned(base, base)
        assertEquals(second.active, cleaned.active)
        assertEquals(listOf(first.active), cleaned.retired)
        assertEquals(cleaned, PluginWebProfileLifecycle.restore(base, cleaned.encode()))
        assertTrue(cleaned.cleaned(base, first.active).retired.isEmpty())
    }

    @Test
    fun `cleanup cannot target an active profile or an untracked profile`() {
        val state = PluginWebProfileLifecycle.restore(base, null).rotate(base, firstGeneration)
        assertThrows(IllegalArgumentException::class.java) { state.cleaned(base, state.active) }
        assertThrows(IllegalArgumentException::class.java) {
            state.cleaned(base, PluginWebWorkspaceRules.profileName("plugin.a", 1))
        }
    }

    @Test
    fun `profile retirement never crosses plugin or slot boundaries`() {
        val others = listOf(
            PluginWebWorkspaceRules.profileName("plugin.b", 0),
            PluginWebWorkspaceRules.profileName("plugin.a", 1),
            PluginWebWorkspaceRules.profileName("plugin.a", 15)
        )
        for (other in others) {
            val state = PluginWebProfileLifecycle.restore(other, null).rotate(other, firstGeneration)
            assertThrows(IllegalArgumentException::class.java) {
                PluginWebProfileLifecycle.restore(base, state.encode())
            }
            assertThrows(IllegalArgumentException::class.java) { state.rotate(base, secondGeneration) }
        }
    }

    @Test
    fun `corrupt persisted state cannot drop pending cleanup or include a foreign profile`() {
        val invalidStates = listOf(
            "{}",
            """{"active":"$base","retired":["$base"]}""",
            """{"active":"${base}_$firstGeneration","retired":["$base","$base"]}""",
            """{"active":"$base","retired":["Default"]}""",
            """{"active":"$base","retired":["${base}_invalid"]}""",
            """{"active":"$base","retired":[0]}""",
            """{"active":"Default","retired":[]}""",
            "not json"
        )
        for (saved in invalidStates) {
            assertThrows(Exception::class.java) { PluginWebProfileLifecycle.restore(base, saved) }
        }
    }

    @Test
    fun `generation must be a safe opaque identifier`() {
        val original = PluginWebProfileLifecycle.restore(base, null)
        for (generation in listOf("", "../profile", "0", "A".repeat(32), "a".repeat(33))) {
            assertThrows(IllegalArgumentException::class.java) { original.rotate(base, generation) }
        }
    }
}
