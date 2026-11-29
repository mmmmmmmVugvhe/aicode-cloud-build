package com.aicode.feature.agent.domain.tool

import java.math.BigDecimal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

object ToolArgumentValidator {
    private const val MAX_ERRORS = 32
    private const val MAX_SCHEMA_DEPTH = 32
    private const val MAX_PATH_LENGTH = 256
    private val supportedTypes = setOf("object", "array", "string", "boolean", "integer", "number", "null")
    private val numberPattern = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    fun validate(schema: Map<String, Any>, arguments: Map<String, JsonElement>): List<String> {
        val errors = mutableListOf<String>()
        validateValue(schema, JsonObject(arguments), "$", 0, errors)
        return errors
    }

    private fun validateValue(
        schema: Map<*, *>,
        value: JsonElement,
        path: String,
        depth: Int,
        errors: MutableList<String>
    ) {
        if (depth >= MAX_SCHEMA_DEPTH || errors.size >= MAX_ERRORS) return

        // Unsupported schema branches are left to the tool; only explicit sibling constraints apply.
        val types = declaredTypes(schema["type"])
        if (types != null && types.none { matchesType(value, it) }) {
            errors.add("$path: expected ${types.joinToString(" or ")}")
            return
        }

        val enum = schema["enum"] as? List<*>
        if (enum != null) {
            var matched = false
            var unknown = false
            for (candidate in enum) {
                when (matchesEnum(value, candidate, depth)) {
                    true -> {
                        matched = true
                        break
                    }
                    null -> unknown = true
                    false -> Unit
                }
            }
            if (!matched && !unknown) {
                errors.add("$path: expected enum")
                return
            }
        }

        when (value) {
            is JsonObject -> {
                val properties = schema["properties"] as? Map<*, *> ?: emptyMap<Any, Any>()
                for (entry in schema["required"] as? List<*> ?: emptyList<Any>()) {
                    if (errors.size >= MAX_ERRORS) return
                    val name = schemaString(entry) ?: continue
                    if (!value.containsKey(name)) {
                        errors.add("${propertyPath(path, name)}: required field is missing")
                    }
                }
                for ((key, property) in properties) {
                    if (errors.size >= MAX_ERRORS) return
                    val name = key as? String ?: continue
                    val child = value[name] ?: continue
                    val childSchema = property as? Map<*, *> ?: continue
                    validateValue(childSchema, child, propertyPath(path, name), depth + 1, errors)
                }
                val hasPatterns = (schema["patternProperties"] as? Map<*, *>)?.isNotEmpty() == true
                if (errors.size < MAX_ERRORS && isFalse(schema["additionalProperties"]) && !hasPatterns &&
                    value.keys.any { !properties.containsKey(it) }
                ) {
                    // Unknown keys may themselves contain secrets, so report only the declared parent path.
                    errors.add("$path: additional properties are not allowed")
                }
            }
            is JsonArray -> {
                val items = schema["items"] as? Map<*, *> ?: return
                for ((index, item) in value.withIndex()) {
                    if (errors.size >= MAX_ERRORS) return
                    validateValue(items, item, "$path[$index]".take(MAX_PATH_LENGTH), depth + 1, errors)
                }
            }
            else -> Unit
        }
    }

    private fun declaredTypes(raw: Any?): Set<String>? {
        val entries = raw as? List<*> ?: listOf(raw)
        val types = linkedSetOf<String>()
        for (entry in entries) {
            val type = schemaString(entry) ?: return null
            if (type !in supportedTypes) return null
            types.add(type)
        }
        return types.takeIf { it.isNotEmpty() }
    }

    private fun schemaString(value: Any?): String? = when (value) {
        is String -> value
        is JsonPrimitive -> value.content.takeIf { value.isString }
        else -> null
    }

    private fun isFalse(value: Any?): Boolean =
        value == false || (value is JsonPrimitive && !value.isString && value.booleanOrNull == false)

    private fun matchesType(value: JsonElement, type: String): Boolean = when (type) {
        "object" -> value is JsonObject
        "array" -> value is JsonArray
        "string" -> value is JsonPrimitive && value.isString
        "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
        "null" -> value == JsonNull
        "number" -> value is JsonPrimitive && !value.isString && numberPattern.matches(value.content)
        "integer" -> numberValue(value)?.let { it.scale() <= 0 || it.stripTrailingZeros().scale() <= 0 } == true
        else -> true
    }

    private fun numberValue(value: JsonElement): BigDecimal? {
        if (value !is JsonPrimitive || value.isString || !numberPattern.matches(value.content)) return null
        return value.content.toBigDecimalOrNull()
    }

    private fun matchesEnum(value: JsonElement, expected: Any?, depth: Int): Boolean? {
        if (depth >= MAX_SCHEMA_DEPTH) return null
        return when (expected) {
            null, JsonNull -> value == JsonNull
            is String -> value is JsonPrimitive && value.isString && value.content == expected
            is Boolean -> value is JsonPrimitive && !value.isString && value.booleanOrNull == expected
            is Number -> matchesNumber(value, expected.toString())
            is JsonPrimitive -> when {
                expected.isString -> value is JsonPrimitive && value.isString && value.content == expected.content
                expected.booleanOrNull != null ->
                    value is JsonPrimitive && !value.isString && value.booleanOrNull == expected.booleanOrNull
                else -> matchesNumber(value, expected.content)
            }
            is Map<*, *> -> {
                if (expected.keys.any { it !is String }) return null
                if (value !is JsonObject || value.size != expected.size) return false
                var result: Boolean? = true
                for ((key, child) in expected) {
                    val item = value[key as String] ?: return false
                    when (matchesEnum(item, child, depth + 1)) {
                        false -> return false
                        null -> result = null
                        true -> Unit
                    }
                }
                result
            }
            is List<*> -> {
                if (value !is JsonArray || value.size != expected.size) return false
                var result: Boolean? = true
                for ((index, child) in expected.withIndex()) {
                    when (matchesEnum(value[index], child, depth + 1)) {
                        false -> return false
                        null -> result = null
                        true -> Unit
                    }
                }
                result
            }
            else -> null
        }
    }

    private fun matchesNumber(value: JsonElement, expected: String): Boolean? {
        val number = expected.toBigDecimalOrNull() ?: return null
        return numberValue(value)?.compareTo(number) == 0
    }

    private fun propertyPath(parent: String, name: String): String {
        val safeName = name.take(MAX_PATH_LENGTH).map { if (it.isISOControl()) '?' else it }.joinToString("")
        return (if (parent == "$") safeName else "$parent.$safeName").take(MAX_PATH_LENGTH)
    }
}
