package com.aicode.feature.agent.domain.team

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Invalid, truncated, failed or evidence-free reviews are never a passing review. */
object TeamReviewGate {
    fun rejection(output: String): String? = runCatching {
        val text = output.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val document = Json.parseToJsonElement(text) as? JsonObject ?: return "Review must be a JSON object"
        if (document["verdict"]?.jsonPrimitive?.contentOrNull != "pass") return "Independent review did not pass"
        if (document["summary"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) return "Review summary is missing"
        val evidence = document["evidence"] as? JsonArray ?: return "Review evidence is missing"
        if (evidence.isEmpty() || evidence.any { (it as? kotlinx.serialization.json.JsonPrimitive)?.let { value -> !value.isString || value.contentOrNull.isNullOrBlank() } != false }) {
            return "Review evidence is empty"
        }
        val findings = document["findings"] as? JsonArray ?: return "Review findings are missing"
        for (finding in findings) {
            val item = finding as? JsonObject ?: return "Review finding is malformed"
            val severity = item["severity"]?.jsonPrimitive?.contentOrNull ?: return "Finding severity is missing"
            if (severity !in setOf("low", "info")) return "Unresolved independent-review finding: $severity"
            if (item["message"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) return "Finding message is missing"
        }
        null
    }.getOrElse { "Independent review is malformed or incomplete" }

    const val INSTRUCTIONS = """Return exactly one JSON object, with no prose or Markdown fence:
{"verdict":"pass|fail","summary":"conclusion","evidence":["specific inspected files and actual checks, with command/exit code when executed"],"findings":[{"severity":"critical|high|medium|low|info","message":"concrete issue and location"}]}
A pass requires concrete evidence, the assigned acceptance criteria, and no unresolved medium/high/critical issue. Do not infer tests passed from another agent's claim. Start from the provided task evidence; only open a file when a cited fact is missing or contradictory, and do not re-read entire files to confirm already-specific citations. Finish the review in at most two tool batches unless a concrete contradiction requires more. If the evidence is insufficient, return fail and name the missing check instead of exploring the repository broadly. You are independent and must not change the artifact. Use only permitted read tools; report checks requiring commands to the coordinator instead of executing commands yourself."""
}
