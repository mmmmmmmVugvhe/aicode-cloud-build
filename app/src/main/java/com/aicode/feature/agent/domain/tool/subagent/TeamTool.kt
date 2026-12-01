package com.aicode.feature.agent.domain.tool.subagent

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.team.TeamRuntime
import com.aicode.feature.agent.domain.team.TeamTaskInput
import com.aicode.feature.agent.domain.team.TeamProtocolView
import com.aicode.feature.agent.domain.team.TeamProgressEstimator
import com.aicode.feature.agent.domain.tool.AbstractContextualTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import javax.inject.Inject

/** The only mutation interface for durable A → B → C teams. Caller identity comes from context. */
class TeamTool @Inject constructor(private val runtime: TeamRuntime) : AbstractContextualTool() {
    override val name = "team"
    override val description = "Opt-in Raccoon team: A starts with goal and optional tasks for immediate bounded C dispatch (no B planning round), or omits tasks for B planning. The client's selected team mode controls four direct modules or two paired workers. Assigned B accepts/reworks results, requests final_review and completes. Empty write_paths = read-only. Read is compact and includes stage, milestone progress and an estimated remaining-time range; read with task_id gets evidence. Completion is not acceptance; a matching passing independent review is mandatory."
    override val capabilities = setOf(ToolCapability.MODIFY_SESSION_STATE)
    override fun effectiveCapabilities(args: Map<String, JsonElement>) =
        if (args["action"]?.jsonPrimitive?.content == "read") emptySet() else capabilities
    override val parameters = listOf(
        ToolParameter("action", ParameterType.STRING, "Team operation", enum = listOf("start", "read", "plan", "decide", "rework", "final_review", "complete", "message", "pause", "resume", "stop")),
        ToolParameter("run_id", ParameterType.STRING, "Team id; omit to select the caller's team", false),
        ToolParameter("goal", ParameterType.STRING, "Full goal for A to start", false),
        ToolParameter("tasks", ParameterType.ARRAY, "Initial DAG for start (omit only if B must plan), or new DAG tasks for plan; each prompt needs explicit acceptance criteria", false, itemsSchema = mapOf(
            "type" to "object", "properties" to mapOf(
                "id" to mapOf("type" to "string"), "title" to mapOf("type" to "string"),
                "prompt" to mapOf("type" to "string"),
                "dependencies" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
                "write_paths" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
                "tier" to mapOf("type" to "string", "enum" to listOf("light", "standard", "strong")),
                "file_tools_only" to mapOf("type" to "boolean", "description" to "Use only native scoped file tools; disables shell/plugin execution and permits disjoint projects to run in parallel. Omit/false when commands or builds are required.")
            ), "required" to listOf("id", "title", "prompt", "dependencies", "write_paths")
        )),
        ToolParameter("task_id", ParameterType.STRING, "Task to decide/rework; read with task_id gets task evidence; @final gets full final review", false),
        ToolParameter("accept", ParameterType.BOOLEAN, "Explicit B decision after independent review", false),
        ToolParameter("reason", ParameterType.STRING, "Decision, rework or control reason", false),
        ToolParameter("evidence", ParameterType.STRING, "Concrete acceptance evidence", false),
        ToolParameter("version", ParameterType.STRING, "Exact reviewed artifact fingerprint", false),
        ToolParameter("message", ParameterType.STRING, "Direction from A to B", false)
    ).associateBy { it.name }
    private val json = Json { encodeDefaults = true }

    override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
        val actionForLog = logText((args["action"] as? JsonPrimitive)?.contentOrNull)
        val runForLog = logText((args["run_id"] as? JsonPrimitive)?.contentOrNull)
        return try {
            runtime.initialize()
            val caller = requireNotNull(context.sessionId) { "Session context is required" }
            fun text(key: String): String = args[key]?.jsonPrimitive?.contentOrNull.orEmpty()
            fun required(key: String): String = text(key).also { require(it.isNotBlank()) { "$key is required" } }
            val action = required("action")
            val run = if (action == "start") runtime.start(context, required("goal"), TeamTaskInput.startup(args["tasks"])) else {
                val id = text("run_id").ifBlank { runtime.owningRun(caller)?.id.orEmpty() }
                val existing = runtime.runs.value.firstOrNull { it.id == id } ?: error("Unknown team")
                require(caller == existing.rootSessionId || caller == existing.coordinatorSessionId || caller in existing.dispatchedSessionIds) { "This team belongs to a different session" }
                if (action in setOf("message", "pause", "resume", "stop")) require(caller == existing.rootSessionId) { "Only A may control this team" }
                when (action) {
                    "read" -> existing
                    "plan" -> {
                        val tasks = args["tasks"] as? JsonArray ?: error("tasks must be an array")
                        runtime.addTasks(id, caller, TeamTaskInput.parse(tasks))
                    }
                    "decide" -> runtime.decide(id, caller, required("task_id"), args["accept"]?.jsonPrimitive?.booleanOrNull ?: error("accept must be a boolean"), required("reason"), text("evidence"), text("version"))
                    "rework" -> runtime.rework(id, caller, required("task_id"), required("reason"))
                    "final_review" -> runtime.finalReview(id, caller)
                    "complete" -> runtime.complete(id, caller, required("version"), required("evidence"))
                    "message" -> runtime.message(id, caller, required("message"))
                    "pause" -> runtime.pause(id, text("reason").ifBlank { "Paused by A" })
                    "resume" -> runtime.resume(id)
                    "stop" -> runtime.stop(id, text("reason").ifBlank { "Stopped by A" })
                    else -> error("Unknown team action: $action")
                }
            }
            val taskId = if (action == "read") text("task_id").takeIf { it.isNotBlank() } else null
            val view = json.parseToJsonElement(json.encodeToString(TeamProtocolView.project(run, taskId))).jsonObject
            val result = ToolResult.Success(JsonObject(view + mapOf(
                "view" to JsonPrimitive(if (taskId == null) "compact" else "task_evidence"),
                "total_tasks" to JsonPrimitive(run.tasks.size),
                "progress" to json.parseToJsonElement(json.encodeToString(TeamProgressEstimator.estimate(run, history = runtime.runs.value, schedulingBlocked = runtime.waitingTasks(run).isNotEmpty()))),
                "waiting_tasks" to json.parseToJsonElement(json.encodeToString(runtime.waitingTasks(run))),
                "ready_decision_ids" to JsonArray(run.tasks.filter {
                    it.status == com.aicode.feature.agent.domain.team.TeamTaskStatus.AWAITING_REVIEW &&
                        it.activeSessionId == null &&
                        (run.reviewMode != com.aicode.feature.agent.domain.team.ReviewMode.PER_TASK || it.reviewCompleted)
                }.map { JsonPrimitive(it.id) }),
                "complete_evidence_persisted" to JsonPrimitive(true)
            )))
            FileLogger.i(TAG, "Team tool succeeded: session=${logText(context.sessionId)} action=$actionForLog " +
                "run=${run.id} revision=${run.revision} status=${run.status} dispatchCount=${run.dispatchCount} tasks=${run.tasks.size}")
            result
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            FileLogger.e(TAG, "Team tool failed: session=${logText(context.sessionId)} " +
                "action=$actionForLog " +
                "run=$runForLog", error)
            ToolResult.Error(error.message ?: "Team operation failed", "TEAM_OPERATION_REJECTED")
        }
    }

    private fun logText(value: String?) = value.orEmpty().replace(Regex("[\\r\\n]+"), " ").take(128)

    private companion object {
        const val TAG = "TeamTool"
    }
}
