package com.aicode.feature.plugin.presentation.web

import com.aicode.feature.plugin.domain.PluginHostException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginWebWorkspaceRequestTest {
    private fun params(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun parse(text: String) = PluginWebWorkspaceRequest.parse(params(text))

    private fun invalid(text: String) {
        val error = assertThrows(PluginHostException::class.java) { parse(text) }
        assertEquals("PARAM_INVALID", error.code)
    }

    @Test
    fun `accepts saved instances and the first and last profile slots`() {
        val request = parse("""{"instances":[{"instanceId":0,"url":"https://example.com/","callbackScheme":"raccoon-auth"},{"instanceId":15}],"focusId":15,"columns":4}""")
        assertEquals(listOf(0, 15), request.instances.map { it.instanceId })
        assertEquals("https://example.com/", request.instances.first().url)
        assertEquals("raccoon-auth", request.instances.first().callbackScheme)
        assertEquals(null, request.instances.last().url)
        assertEquals(15, request.focusId)
        assertEquals(4, request.columns)
        assertEquals(2, parse("""{"instances":[{"instanceId":0}]}""").columns)
    }

    @Test
    fun `requires numeric integer instance IDs in range`() {
        for (value in listOf("\"0\"", "-1", "16", "1.5", "true", "null")) {
            invalid("""{"instances":[{"instanceId":$value}]}""")
        }
        invalid("""{"instances":[{}]}""")
    }

    @Test
    fun `rejects empty duplicate oversized or malformed instance lists`() {
        invalid("""{"instances":[]}""")
        invalid("""{"instances":[{"instanceId":0},{"instanceId":0}]}""")
        invalid("""{"instances":[0]}""")
        invalid("{}")
        val all = (0..15).joinToString(",") { """{"instanceId":$it}""" }
        assertEquals(16, parse("""{"instances":[$all]}""").instances.size)
        invalid("""{"instances":[$all,{"instanceId":0}]}""")
    }

    @Test
    fun `requires focus to belong to the batch and columns to be numeric 2 through 4`() {
        invalid("""{"instances":[{"instanceId":0}],"focusId":1}""")
        invalid("""{"instances":[{"instanceId":0}],"focusId":"0"}""")
        for (columns in listOf("1", "5", "2.5", "\"2\"", "null")) {
            invalid("""{"instances":[{"instanceId":0}],"columns":$columns}""")
        }
    }

    @Test
    fun `allows only HTTP URLs with hosts and valid custom callback schemes`() {
        for (url in listOf("javascript:alert(1)", "file:///etc/hosts", "https:///missing-host", "https://")) {
            invalid("""{"instances":[{"instanceId":0,"url":"$url"}]}""")
        }
        for (scheme in listOf("https", "FILE", "intent", "javascript", "0invalid", "has space")) {
            invalid("""{"instances":[{"instanceId":0,"callbackScheme":"$scheme"}]}""")
        }
        invalid("""{"instances":[{"instanceId":0,"url":null}]}""")
        invalid("""{"instances":[{"instanceId":0,"callbackScheme":123}]}""")
    }

    @Test
    fun `batch commands validate all IDs before performing any operation`() {
        assertEquals(listOf(0, 15), PluginWebWorkspaceRules.commandIds(params("""{"instanceIds":[0,15]}""")))
        for (json in listOf("{}", """{"instanceIds":[]}""", """{"instanceIds":[0,0]}""", """{"instanceIds":[0,16]}""", """{"instanceIds":["0"]}""")) {
            val error = assertThrows(PluginHostException::class.java) {
                PluginWebWorkspaceRules.commandIds(params(json))
            }
            assertEquals("PARAM_INVALID", error.code)
        }
    }

    @Test
    fun `profile names stay stable and isolate plugins and instance IDs`() {
        val first = PluginWebWorkspaceRules.profileName("plugin.a", 0)
        assertEquals(first, PluginWebWorkspaceRules.profileName("plugin.a", 0))
        assertNotEquals(first, PluginWebWorkspaceRules.profileName("plugin.b", 0))
        assertNotEquals(first, PluginWebWorkspaceRules.profileName("plugin.a", 1))
        assertTrue(PluginWebWorkspaceRules.profileName("../opaque/plugin", 15)
            .matches(Regex("plugin_web_[a-f0-9]{64}_15")))
    }
}
