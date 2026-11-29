package com.aicode.feature.plugin.presentation.web

import com.aicode.feature.plugin.domain.PluginHostException
import java.net.URI
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

internal data class PluginWebWorkspaceInstance(
    val instanceId: Int,
    /** Omit to restore without navigation; an explicit different URL navigates within the same profile. */
    val url: String? = null,
    val callbackScheme: String? = null
)

internal data class PluginWebWorkspaceRequest(
    val instances: List<PluginWebWorkspaceInstance>,
    val focusId: Int?,
    val columns: Int
) {
    companion object {
        fun parse(params: JsonObject): PluginWebWorkspaceRequest {
            val items = params["instances"] as? JsonArray ?: invalid("instances required")
            val instances = items.map { item ->
                val obj = item as? JsonObject ?: invalid("invalid instance")
                PluginWebWorkspaceInstance(
                    instanceId = PluginWebWorkspaceRules.instanceId(obj["instanceId"] as? JsonPrimitive),
                    url = optionalString(obj, "url")?.also(PluginWebWorkspaceRules::requireWebUrl),
                    callbackScheme = optionalString(obj, "callbackScheme")
                        ?.also(PluginWebWorkspaceRules::requireCallbackScheme)
                )
            }
            PluginWebWorkspaceRules.requireIds(instances.map { it.instanceId })
            val focusId = params["focusId"]?.let {
                PluginWebWorkspaceRules.instanceId(it as? JsonPrimitive)
            }
            if (focusId != null && instances.none { it.instanceId == focusId }) {
                invalid("focusId must belong to instances")
            }
            val columns = if ("columns" in params) {
                (params["columns"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                    ?: invalid("invalid columns")
            } else 2
            if (columns !in 2..4) invalid("columns must be 2, 3 or 4")
            return PluginWebWorkspaceRequest(instances, focusId, columns)
        }

        private fun optionalString(obj: JsonObject, key: String): String? {
            if (key !in obj) return null
            return (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: invalid("$key must be a string")
        }
    }
}

internal object PluginWebWorkspaceRules {
    private val callbackPattern = Regex("^[a-z][a-z0-9+.-]*$", RegexOption.IGNORE_CASE)

    fun instanceId(value: JsonPrimitive?): Int {
        val id = value?.takeUnless { it.isString }?.intOrNull ?: invalid("invalid instanceId")
        if (id !in 0 until PluginWebSessionBus.MAX_INSTANCES) invalid("instanceId must be 0..15")
        return id
    }

    fun requireIds(ids: List<Int>) {
        if (ids.isEmpty() || ids.size > PluginWebSessionBus.MAX_INSTANCES ||
            ids.any { it !in 0 until PluginWebSessionBus.MAX_INSTANCES } || ids.distinct().size != ids.size
        ) invalid("expected 1..16 unique instance IDs in 0..15")
    }

    fun requireWebUrl(url: String) {
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) {
            invalid("only HTTP(S) URLs are allowed")
        }
    }

    fun requireCallbackScheme(scheme: String) {
        if (!callbackPattern.matches(scheme) || scheme.lowercase() in
            setOf("http", "https", "file", "content", "data", "javascript", "about", "intent")
        ) invalid("invalid callback scheme")
    }

    fun profileName(pluginId: String, instanceId: Int): String {
        require(pluginId.isNotBlank())
        require(instanceId in 0 until PluginWebSessionBus.MAX_INSTANCES)
        val digest = MessageDigest.getInstance("SHA-256").digest(pluginId.toByteArray(Charsets.UTF_8))
        return "plugin_web_${digest.joinToString("") { "%02x".format(it) }}_$instanceId"
    }

    fun commandIds(params: JsonObject): List<Int> {
        val items = params["instanceIds"] as? JsonArray ?: invalid("instanceIds required")
        return items.map { instanceId(it as? JsonPrimitive) }.also(::requireIds)
    }

    /** 解析 { labels: { "<id>": "<text>" } }，每个实例文字为字符串，空串表示清除。 */
    fun labels(params: JsonObject): Map<Int, String> {
        val obj = params["labels"] as? JsonObject ?: invalid("labels required")
        return obj.map { (key, value) ->
            val id = key.toIntOrNull() ?: invalid("invalid label instance id")
            if (id !in 0 until PluginWebSessionBus.MAX_INSTANCES) invalid("invalid label instance id")
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: invalid("label text must be a string")
            id to text
        }.toMap()
    }
}

private fun invalid(message: String): Nothing = throw PluginHostException("PARAM_INVALID", message)
