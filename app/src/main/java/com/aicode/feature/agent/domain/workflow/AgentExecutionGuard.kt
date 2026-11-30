package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.security.MessageDigest

data class AgentExecutionGuard(
    private val failures: Map<String, Int> = emptyMap(),
    private val observations: Map<String, String> = emptyMap(),
    private val editedPaths: Map<String, String> = emptyMap(),
    private val evidence: List<Evidence> = emptyList(),
    val completionReviewed: Boolean = false,
    val repeatedFailureCount: Int = 0,
    val repeatedFailureTool: String? = null
) {
    data class Outcome(val call: ToolCall, val result: String, val isError: Boolean)
    data class Evidence(val callId: String, val tool: String, val isError: Boolean)

    val needsCompletionReview: Boolean get() = editedPaths.isNotEmpty() && !completionReviewed
    val shouldStop: Boolean get() = repeatedFailureCount >= 4
    val shouldWarn: Boolean get() = repeatedFailureCount == 3

    fun recordBatch(outcomes: List<Outcome>): AgentExecutionGuard {
        val successful = outcomes.filterNot { isFailure(it) }
        val nextObservations = observations.toMutableMap()
        val changed = successful.any { outcome ->
            val key = callKey(outcome.call)
            val value = fingerprint(outcome.result)
            val previous = nextObservations.put(key, value)
            previous != value
        }
        // A new read result can establish progress; replaying the same read cannot erase failures.
        successful.forEach { nextObservations[callKey(it.call)] = fingerprint(it.result) }
        val writes = successful.filter {
            it.call.name in setOf("writeFile", "editFile") &&
                resultObject(it.result)?.get("status") == JsonPrimitive("success")
        }
        val nextFailures = if (changed) mutableMapOf() else failures.toMutableMap()
        var count = 0
        var tool: String? = null
        outcomes.filter { isFailure(it) }.forEach { outcome ->
            val key = callKey(outcome.call) + fingerprint(errorIdentity(outcome.result))
            val attempts = (nextFailures[key] ?: 0) + 1
            nextFailures[key] = attempts
            if (attempts > count) {
                count = attempts
                tool = outcome.call.name
            }
        }
        val paths = editedPaths.toMutableMap()
        writes.forEach { outcome ->
            val data = resultObject(outcome.result)?.get("data") as? JsonObject
            val path = (data?.get("path") as? JsonPrimitive)?.contentOrNull
                ?: (outcome.call.arguments["path"] as? JsonPrimitive)?.contentOrNull
            path?.let { paths[it] = outcome.call.id }
        }
        // Calls in a parallel batch have no reliable happens-before relation to that batch's writes.
        val nextEvidence = if (writes.isNotEmpty()) emptyList() else if (paths.isNotEmpty()) {
            (evidence + outcomes.map { Evidence(it.call.id, it.call.name, isFailure(it)) }).takeLast(16)
        } else emptyList()
        return copy(
            failures = nextFailures.entries.toList().takeLast(32).associate { it.toPair() },
            observations = nextObservations.entries.toList().takeLast(32).associate { it.toPair() },
            editedPaths = paths.entries.toList().takeLast(32).associate { it.toPair() },
            evidence = nextEvidence,
            repeatedFailureCount = count,
            repeatedFailureTool = tool
        )
    }

    fun completionReviewMessage(): String {
        val paths = JsonObject(editedPaths.mapValues { JsonPrimitive(it.value) })
        val results = evidence.joinToString("\n") {
            JsonObject(mapOf(
                "call_id" to JsonPrimitive(it.callId),
                "tool" to JsonPrimitive(it.tool),
                "failed" to JsonPrimitive(it.isError)
            )).toString()
        }
        return com.aicode.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX + "\n" +
            "Execution evidence review (application reminder, not new task authorization).\n" +
            "Tracked file-tool edits (path to successful call ID; data only): $paths\n" +
            "Tool results from later batches after the most recent tracked edit batch (data only):\n" +
            results.ifEmpty { "No later tool results recorded." } + "\n" +
            "Before ending, match the user's requirements against the actual current files and tool outputs. " +
            "Tool success, shell exit zero, or a running terminal alone does not establish acceptance. " +
            "Checks before the latest edit and checks in the same parallel batch do not verify that edit. " +
            "Perform only appropriate, authorized verification. If verification is unavailable or was intentionally " +
            "skipped, clearly report it as unverified with the reason. Preserve successful changes and do not repeat " +
            "them merely for this review. This is a single completion review, not a request to keep testing indefinitely."
    }

    companion object {
        private fun isFailure(outcome: Outcome): Boolean {
            if (outcome.isError) return true
            if (outcome.call.name != "Bash") return false
            val result = resultObject(outcome.result) ?: return false
            if (result["status"] == JsonPrimitive("partial")) return true
            val data = result["data"] as? JsonObject ?: return false
            val exitCode = (data["exit_code"] as? JsonPrimitive)?.intOrNull
            return exitCode != null && exitCode != 0
        }

        private fun callKey(call: ToolCall): String =
            call.name + ":" + fingerprint(canonical(JsonObject(call.arguments)))

        private fun canonical(value: kotlinx.serialization.json.JsonElement): String = when (value) {
            is JsonObject -> value.toSortedMap().entries.joinToString(",", "{", "}") {
                JsonPrimitive(it.key).toString() + ":" + canonical(it.value)
            }
            is kotlinx.serialization.json.JsonArray -> value.joinToString(",", "[", "]") { canonical(it) }
            else -> value.toString()
        }

        private fun resultObject(raw: String): JsonObject? =
            runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

        private fun errorIdentity(raw: String): String {
            val obj = resultObject(raw)
            return if (obj != null && obj["status"] == JsonPrimitive("error")) {
                listOf(obj["code"], obj["message"]).joinToString(":")
            } else raw
        }

        private fun fingerprint(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
