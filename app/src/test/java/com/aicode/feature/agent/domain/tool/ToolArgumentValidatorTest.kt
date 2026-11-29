package com.aicode.feature.agent.domain.tool

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolArgumentValidatorTest {

    private val editSchema: Map<String, Any> = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "path" to mapOf("type" to "string"),
            "edits" to mapOf(
                "type" to "array",
                "items" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "old_string" to mapOf("type" to "string"),
                        "new_string" to mapOf("type" to "string")
                    ),
                    "required" to listOf("old_string", "new_string")
                )
            )
        ),
        "required" to listOf("path", "edits")
    )

    @Test
    fun missingPath_reportsRequiredFieldPath() {
        val arguments = mapOf("edits" to JsonArray(emptyList()))

        assertEquals(
            listOf("path: required field is missing"),
            ToolArgumentValidator.validate(editSchema, arguments)
        )
    }

    @Test
    fun nestedEditMissingNewString_reportsArrayIndexAndField() {
        val arguments = mapOf(
            "path" to JsonPrimitive("/repo/file.kt"),
            "edits" to JsonArray(listOf(JsonObject(mapOf("old_string" to JsonPrimitive("old")))))
        )

        assertEquals(
            listOf("edits[0].new_string: required field is missing"),
            ToolArgumentValidator.validate(editSchema, arguments)
        )
    }

    @Test
    fun stringCannotStandInForIntegerOrBoolean() {
        val schema = mapOf(
            "properties" to mapOf(
                "count" to mapOf("type" to "integer"),
                "enabled" to mapOf("type" to "boolean")
            )
        )
        val arguments = mapOf("count" to JsonPrimitive("12"), "enabled" to JsonPrimitive("true"))
        val before = arguments.toMap()

        assertEquals(
            listOf("count: expected integer", "enabled: expected boolean"),
            ToolArgumentValidator.validate(schema, arguments)
        )
        assertEquals(before, arguments)
        assertTrue(arguments.getValue("count").isString)
    }

    @Test
    fun actualIntegerAndBooleanAreAccepted() {
        val schema = mapOf(
            "properties" to mapOf(
                "count" to mapOf("type" to "integer"),
                "enabled" to mapOf("type" to "boolean")
            )
        )

        assertTrue(
            ToolArgumentValidator.validate(
                schema,
                mapOf("count" to JsonPrimitive(12), "enabled" to JsonPrimitive(true))
            ).isEmpty()
        )
    }

    @Test
    fun emptyNewStringIsAcceptedForDeletion() {
        val arguments = Json.parseToJsonElement(
            """{"path":"/repo/file.kt","edits":[{"old_string":"old","new_string":""}]}"""
        ) as JsonObject

        assertTrue(ToolArgumentValidator.validate(editSchema, arguments).isEmpty())
    }

    @Test
    fun noArgumentToolAcceptsEmptyObject() {
        assertTrue(ToolArgumentValidator.validate(emptyMap(), emptyMap()).isEmpty())
        assertTrue(
            ToolArgumentValidator.validate(
                mapOf("type" to "object", "properties" to emptyMap<String, Any>(), "additionalProperties" to false),
                emptyMap()
            ).isEmpty()
        )
    }

    @Test
    fun optionalPropertiesAndDefaultsDoNotCreateRequiredFields() {
        val schema = mapOf(
            "properties" to mapOf("path" to mapOf("type" to "string", "default" to "/default"))
        )
        val arguments = mutableMapOf<String, JsonElement>()

        assertTrue(ToolArgumentValidator.validate(schema, arguments).isEmpty())
        assertTrue(arguments.isEmpty())
    }

    @Test
    fun requiredNullFailsNonNullableType() {
        val schema = mapOf(
            "properties" to mapOf("path" to mapOf("type" to "string")),
            "required" to listOf("path")
        )

        assertEquals(
            listOf("path: expected string"),
            ToolArgumentValidator.validate(schema, mapOf("path" to JsonNull))
        )
    }

    @Test
    fun nullableExternalSchemaAcceptsNullAndItsDeclaredType() {
        val schema = mapOf(
            "type" to "object",
            "properties" to mapOf("limit" to mapOf("type" to listOf("integer", "null"))),
            "required" to listOf("limit"),
            "additionalProperties" to false
        )

        assertTrue(ToolArgumentValidator.validate(schema, mapOf("limit" to JsonNull)).isEmpty())
        assertTrue(ToolArgumentValidator.validate(schema, mapOf("limit" to JsonPrimitive(3))).isEmpty())
        assertEquals(
            listOf("limit: expected integer or null"),
            ToolArgumentValidator.validate(schema, mapOf("limit" to JsonPrimitive("3")))
        )
        assertEquals(
            listOf("limit: required field is missing"),
            ToolArgumentValidator.validate(schema, emptyMap())
        )
    }

    @Test
    fun nestedJsonSchemaContainersAreAccepted() {
        val external = Json.parseToJsonElement(
            """{"type":"object","properties":{"name":{"type":["string","null"]}},"required":["name"],"additionalProperties":false}"""
        ) as JsonObject
        val schema: Map<String, Any> = external

        assertTrue(ToolArgumentValidator.validate(schema, mapOf("name" to JsonNull)).isEmpty())
        assertEquals(
            listOf("name: expected string or null"),
            ToolArgumentValidator.validate(schema, mapOf("name" to JsonPrimitive(true)))
        )
        assertEquals(
            listOf("$: additional properties are not allowed"),
            ToolArgumentValidator.validate(schema, mapOf("name" to JsonNull, "extra" to JsonPrimitive(1)))
        )
    }

    @Test
    fun nullableObjectsAndArrayItemsKeepTheirOwnRequiredConstraints() {
        val schema = mapOf(
            "properties" to mapOf(
                "config" to mapOf(
                    "type" to listOf("object", "null"),
                    "required" to listOf("path")
                ),
                "edits" to mapOf(
                    "type" to "array",
                    "items" to mapOf("type" to listOf("string", "null"))
                )
            )
        )

        assertTrue(
            ToolArgumentValidator.validate(
                schema,
                mapOf("config" to JsonNull, "edits" to JsonArray(listOf(JsonNull, JsonPrimitive(""))))
            ).isEmpty()
        )
        assertEquals(
            listOf("config.path: required field is missing", "edits[0]: expected string or null"),
            ToolArgumentValidator.validate(
                schema,
                mapOf("config" to JsonObject(emptyMap()), "edits" to JsonArray(listOf(JsonPrimitive(1))))
            )
        )
    }

    @Test
    fun onlyExplicitRequiredFieldsAreMandatoryEvenWithoutProperties() {
        val schema = mapOf("required" to listOf("path"))

        assertEquals(
            listOf("path: required field is missing"),
            ToolArgumentValidator.validate(schema, emptyMap())
        )
        assertTrue(ToolArgumentValidator.validate(schema, mapOf("path" to JsonNull)).isEmpty())
    }

    @Test
    fun basicTypesRejectDifferentJsonStructures() {
        val schema = mapOf(
            "properties" to mapOf(
                "text" to mapOf("type" to "string"),
                "items" to mapOf("type" to "array"),
                "config" to mapOf("type" to "object"),
                "nothing" to mapOf("type" to "null"),
                "amount" to mapOf("type" to "number")
            )
        )

        assertEquals(
            listOf(
                "text: expected string", "items: expected array", "config: expected object",
                "nothing: expected null", "amount: expected number"
            ),
            ToolArgumentValidator.validate(
                schema,
                mapOf(
                    "text" to JsonPrimitive(false), "items" to JsonObject(emptyMap()),
                    "config" to JsonArray(emptyList()), "nothing" to JsonPrimitive("null"),
                    "amount" to JsonPrimitive("1.25")
                )
            )
        )
    }

    @Test
    fun numberAndIntegerFollowJsonNumericSemantics() {
        val integerSchema = mapOf("properties" to mapOf("value" to mapOf("type" to "integer")))
        val numberSchema = mapOf("properties" to mapOf("value" to mapOf("type" to "number")))

        for (literal in listOf("0", "-12", "1.0", "2e3", "9223372036854775808")) {
            assertTrue(
                ToolArgumentValidator.validate(integerSchema, mapOf("value" to Json.parseToJsonElement(literal))).isEmpty()
            )
        }
        assertEquals(
            listOf("value: expected integer"),
            ToolArgumentValidator.validate(integerSchema, mapOf("value" to JsonPrimitive(1.5)))
        )
        for (literal in listOf("1.25", "-1e-3", "1e400")) {
            assertTrue(
                ToolArgumentValidator.validate(numberSchema, mapOf("value" to Json.parseToJsonElement(literal))).isEmpty()
            )
        }
        assertEquals(
            listOf("value: expected number"),
            ToolArgumentValidator.validate(numberSchema, mapOf("value" to JsonPrimitive(true)))
        )
    }

    @Test
    fun enumUsesJsonTypesAndDoesNotListExpectedValues() {
        val schema = mapOf(
            "properties" to mapOf(
                "mode" to mapOf("enum" to listOf("allowed-mode")),
                "count" to mapOf("enum" to listOf(1)),
                "enabled" to mapOf("enum" to listOf(true))
            )
        )

        assertEquals(
            listOf("mode: expected enum", "count: expected enum", "enabled: expected enum"),
            ToolArgumentValidator.validate(
                schema,
                mapOf("mode" to JsonPrimitive("other-mode"), "count" to JsonPrimitive("1"), "enabled" to JsonPrimitive("true"))
            )
        )
        assertTrue(
            ToolArgumentValidator.validate(
                schema,
                mapOf("mode" to JsonPrimitive("allowed-mode"), "count" to JsonPrimitive(1.0), "enabled" to JsonPrimitive(true))
            ).isEmpty()
        )
    }

    @Test
    fun enumSupportsNullAndStructuredValues() {
        val schema = mapOf(
            "properties" to mapOf(
                "config" to mapOf("enum" to listOf(null, mapOf("names" to listOf("a", "b")))),
                "values" to mapOf("enum" to JsonArray(listOf(JsonPrimitive(2), JsonNull)))
            )
        )

        assertTrue(ToolArgumentValidator.validate(schema, mapOf("config" to JsonNull, "values" to JsonNull)).isEmpty())
        assertTrue(
            ToolArgumentValidator.validate(
                schema,
                mapOf(
                    "config" to JsonObject(mapOf("names" to JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))))),
                    "values" to JsonPrimitive(2.0)
                )
            ).isEmpty()
        )
        assertEquals(
            listOf("config: expected enum"),
            ToolArgumentValidator.validate(schema, mapOf("config" to JsonObject(emptyMap())))
        )
    }

    @Test
    fun explicitAdditionalPropertiesFalseRejectsExtraFields() {
        val schema = mapOf(
            "properties" to mapOf("path" to mapOf("type" to "string")),
            "additionalProperties" to false
        )

        assertEquals(
            listOf("$: additional properties are not allowed"),
            ToolArgumentValidator.validate(schema, mapOf("path" to JsonPrimitive("/repo"), "extra" to JsonPrimitive(1)))
        )
        assertTrue(
            ToolArgumentValidator.validate(
                mapOf("properties" to emptyMap<String, Any>()),
                mapOf("extra" to JsonPrimitive(1))
            ).isEmpty()
        )
    }

    @Test
    fun nestedAdditionalPropertiesFalseReportsItsDeclaredParent() {
        val schema = mapOf(
            "properties" to mapOf(
                "edits" to mapOf("items" to mapOf("type" to "object", "additionalProperties" to false))
            )
        )

        assertEquals(
            listOf("edits[0]: additional properties are not allowed"),
            ToolArgumentValidator.validate(
                schema,
                mapOf("edits" to JsonArray(listOf(JsonObject(mapOf("extra" to JsonPrimitive(1))))))
            )
        )
    }

    @Test
    fun unknownKeywordsDoNotBreakExternalSchemaCompatibility() {
        val schema = mapOf(
            "\$schema" to "https://json-schema.org/draft/2020-12/schema",
            "properties" to mapOf(
                "path" to mapOf("type" to "string", "minLength" to 1, "pattern" to "^/", "format" to "uri"),
                "count" to mapOf("type" to "integer", "minimum" to 100),
                "custom" to mapOf("type" to "vendor-type", "vendor-extension" to true)
            ),
            "unevaluatedProperties" to false
        )

        assertTrue(
            ToolArgumentValidator.validate(
                schema,
                mapOf("path" to JsonPrimitive(""), "count" to JsonPrimitive(1), "custom" to JsonNull, "extra" to JsonPrimitive(true))
            ).isEmpty()
        )
    }

    @Test
    fun unsupportedCompositionsAndReferencesDoNotSelectABranch() {
        val branch = mapOf("type" to "object", "required" to listOf("hidden"))
        for (keyword in listOf("anyOf", "oneOf", "allOf")) {
            val schema = mapOf("properties" to mapOf("input" to mapOf(keyword to listOf(branch))))

            assertTrue(ToolArgumentValidator.validate(schema, mapOf("input" to JsonPrimitive("opaque"))).isEmpty())
            assertTrue(ToolArgumentValidator.validate(schema, mapOf("input" to JsonObject(emptyMap()))).isEmpty())
        }
        val referenced = mapOf(
            "properties" to mapOf("input" to mapOf("\$ref" to "#/\$defs/Input")),
            "\$defs" to mapOf("Input" to branch)
        )
        assertTrue(ToolArgumentValidator.validate(referenced, mapOf("input" to JsonObject(emptyMap()))).isEmpty())
    }

    @Test
    fun unsupportedBranchesKeepExplicitSiblingConstraints() {
        val schema = mapOf(
            "properties" to mapOf(
                "input" to mapOf(
                    "type" to "string",
                    "anyOf" to listOf(mapOf("enum" to listOf("branch-only")))
                )
            ),
            "required" to listOf("path")
        )

        assertEquals(
            listOf("path: required field is missing", "input: expected string"),
            ToolArgumentValidator.validate(schema, mapOf("input" to JsonPrimitive(1)))
        )
        assertEquals(
            listOf("path: required field is missing"),
            ToolArgumentValidator.validate(schema, mapOf("input" to JsonPrimitive("not-a-branch-value")))
        )
    }

    @Test
    fun patternPropertiesPreventGuessingWhichKeysAreAdditional() {
        val schema = mapOf(
            "patternProperties" to mapOf("^option_" to mapOf("type" to "string")),
            "additionalProperties" to false
        )

        assertTrue(ToolArgumentValidator.validate(schema, mapOf("option_name" to JsonPrimitive("ok"))).isEmpty())
    }

    @Test
    fun malformedTypeDeclarationIsIgnoredConservatively() {
        for (type in listOf(listOf("string", "vendor-type"), emptyList<String>(), 42)) {
            val schema = mapOf("properties" to mapOf("input" to mapOf("type" to type)))

            assertTrue(ToolArgumentValidator.validate(schema, mapOf("input" to JsonNull)).isEmpty())
        }
    }

    @Test
    fun errorsNeverContainSensitiveValuesOrUnknownKeys() {
        val schema = mapOf(
            "properties" to mapOf(
                "token" to mapOf("type" to "integer"),
                "enabled" to mapOf("type" to "boolean"),
                "mode" to mapOf("enum" to listOf("private-enum-option"))
            ),
            "additionalProperties" to false
        )
        val arguments = mapOf(
            "token" to JsonPrimitive("sensitive-api-token"),
            "enabled" to JsonPrimitive("sensitive-password"),
            "mode" to JsonPrimitive("sensitive-mode"),
            "sensitive-unknown-key" to JsonObject(mapOf("value" to JsonPrimitive("sensitive-nested-value")))
        )
        val errors = ToolArgumentValidator.validate(schema, arguments)

        assertEquals(4, errors.size)
        for (sensitive in listOf(
            "sensitive-api-token", "sensitive-password", "sensitive-mode",
            "sensitive-unknown-key", "sensitive-nested-value", "private-enum-option"
        )) {
            assertFalse(errors.joinToString("\n").contains(sensitive))
        }
    }

    @Test
    fun requiredErrorListIsBounded() {
        val schema = mapOf("required" to List(1000) { "field_$it" })
        val errors = ToolArgumentValidator.validate(schema, emptyMap())

        assertEquals(32, errors.size)
        assertEquals("field_0: required field is missing", errors.first())
    }

    @Test
    fun arrayItemErrorsShareTheSameBound() {
        val schema = mapOf("properties" to mapOf("items" to mapOf("items" to mapOf("type" to "integer"))))
        val errors = ToolArgumentValidator.validate(
            schema,
            mapOf("items" to JsonArray(List(1000) { JsonPrimitive("invalid") }))
        )

        assertEquals(32, errors.size)
        assertEquals("items[0]: expected integer", errors.first())
    }

    @Test
    fun schemaTraversalDepthIsBounded() {
        var schema: Map<String, Any> = mapOf("type" to "object", "required" to listOf("missing"))
        var value: JsonElement = JsonObject(emptyMap())
        repeat(256) {
            schema = mapOf("properties" to mapOf("child" to schema))
            value = JsonObject(mapOf("child" to value))
        }

        assertTrue(ToolArgumentValidator.validate(schema, value as JsonObject).isEmpty())
    }

    @Test
    fun enumComparisonDepthIsBounded() {
        var expected: Any = "leaf"
        var value: JsonElement = JsonPrimitive("leaf")
        repeat(256) {
            expected = listOf(expected)
            value = JsonArray(listOf(value))
        }
        val schema = mapOf("properties" to mapOf("value" to mapOf("enum" to listOf(expected))))

        assertTrue(ToolArgumentValidator.validate(schema, mapOf("value" to value)).isEmpty())
    }

    @Test
    fun longSchemaFieldNamesCannotExpandErrorOutputWithoutBound() {
        val schema = mapOf("required" to listOf("field_".repeat(10000)))
        val errors = ToolArgumentValidator.validate(schema, emptyMap())

        assertEquals(1, errors.size)
        assertTrue(errors.single().length <= 320)
    }
}
