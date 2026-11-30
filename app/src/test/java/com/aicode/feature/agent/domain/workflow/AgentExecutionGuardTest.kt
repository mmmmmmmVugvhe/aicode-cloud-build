package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.toTransportString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentExecutionGuardTest {
    private fun failure(id: String = "c", path: String = "app.py", message: String = "missing path") =
        AgentExecutionGuard.Outcome(
            ToolCall(id, "editFile", mapOf("path" to JsonPrimitive(path))),
            ToolResult.Error(message, "INVALID_TOOL_ARGUMENTS").toTransportString(), true
        )

    private fun success(name: String, id: String = "s", data: String = "same") =
        AgentExecutionGuard.Outcome(
            ToolCall(id, name, mapOf("path" to JsonPrimitive("app.py"))),
            ToolResult.Success(JsonPrimitive(data)).toTransportString(), false
        )

    @Test
    fun subagentNudgeTriggersOnlyForMultipleCodeAreasAndOnlyOnce() {
        val guard = SubagentNudgeGuard()
            .recordSuccessfulRead("/workspace/src/main/java/com/aicode/feature/auth/Login.kt")
            .recordSuccessfulRead("/workspace/src/main/java/com/aicode/feature/billing/Invoice.kt")
        assertTrue(guard.needsNudge)
        assertTrue(guard.reminderMessage().contains("auth, billing"))
        assertFalse(guard.markReviewed().needsNudge)
        assertFalse(guard.recordSuccessfulTaskCreation().needsNudge)
    }

    @Test
    fun simpleOrSameAreaReadsDoNotTriggerSubagentNudge() {
        val guard = SubagentNudgeGuard()
            .recordSuccessfulRead("/workspace/src/main/java/com/aicode/feature/auth/Login.kt")
            .recordSuccessfulRead("/workspace/src/main/java/com/aicode/feature/auth/Repository.kt")
        assertFalse(guard.needsNudge)
        assertFalse(guard.recordSuccessfulRead("/workspace/README.md").needsNudge)
    }

    @Test
    fun warnsOnThirdIdenticalFailureAndStopsOnFourthDespiteDifferentCallIds() {
        var guard = AgentExecutionGuard()
        repeat(2) { guard = guard.recordBatch(listOf(failure("c$it"))) }
        assertFalse(guard.shouldWarn)
        guard = guard.recordBatch(listOf(failure("c3")))
        assertTrue(guard.shouldWarn)
        assertFalse(guard.shouldStop)
        guard = guard.recordBatch(listOf(failure("c4")))
        assertTrue(guard.shouldStop)
    }

    @Test
    fun changedArgumentsOrDifferentErrorsHaveIndependentCounts() {
        var guard = AgentExecutionGuard()
        repeat(3) { guard = guard.recordBatch(listOf(failure())) }
        guard = guard.recordBatch(listOf(failure(path = "other.py")))
        assertEquals(1, guard.repeatedFailureCount)
        guard = guard.recordBatch(listOf(failure(message = "stale version")))
        assertEquals(1, guard.repeatedFailureCount)
        assertFalse(guard.shouldStop)
    }

    @Test
    fun newReadEvidenceResetsFailuresButReplayedReadDoesNot() {
        var guard = AgentExecutionGuard().recordBatch(listOf(success("readFile")))
        repeat(2) { guard = guard.recordBatch(listOf(failure())) }
        guard = guard.recordBatch(listOf(success("readFile", id = "r2")))
        guard = guard.recordBatch(listOf(failure()))
        assertTrue(guard.shouldWarn)
        guard = guard.recordBatch(listOf(success("readFile", data = "updated")))
        guard = guard.recordBatch(listOf(failure()))
        assertEquals(1, guard.repeatedFailureCount)
    }

    @Test
    fun successfulTerminalPollingNeverTripsFailureGuard() {
        var guard = AgentExecutionGuard()
        repeat(30) { guard = guard.recordBatch(listOf(success("terminal", "poll$it"))) }
        assertFalse(guard.shouldStop)
        assertFalse(guard.needsCompletionReview)
    }

    @Test
    fun successfulWritesTriggerSingleCompletionReview() {
        val guard = AgentExecutionGuard().recordBatch(listOf(success("writeFile")))
        assertTrue(guard.needsCompletionReview)
        assertFalse(guard.copy(completionReviewed = true).needsCompletionReview)
        assertFalse(AgentExecutionGuard().recordBatch(listOf(failure())).needsCompletionReview)
    }

    @Test
    fun partialWriteDoesNotEstablishSuccessfulEdit() {
        val outcome = success("writeFile").copy(
            result = ToolResult.Partial(JsonPrimitive("pending"), "incomplete").toTransportString()
        )
        assertFalse(AgentExecutionGuard().recordBatch(listOf(outcome)).needsCompletionReview)
    }

    @Test
    fun sameBatchCheckCannotVerifyWriteAndLaterWriteInvalidatesOldEvidence() {
        var guard = AgentExecutionGuard().recordBatch(listOf(success("writeFile"), success("Bash", "same-batch")))
        assertTrue(guard.completionReviewMessage().contains("No later tool results recorded"))
        guard = guard.recordBatch(listOf(success("Bash", "later-check")))
        assertTrue(guard.completionReviewMessage().contains("later-check"))
        guard = guard.recordBatch(listOf(success("editFile", "new-edit")))
        assertFalse(guard.completionReviewMessage().contains("later-check"))
    }

    @Test
    fun auditRecordsReferencesNotCommandsSecretsOrOutputs() {
        val write = success("writeFile").copy(result = ToolResult.Success(
            JsonObject(mapOf("path" to JsonPrimitive("/workspace/app.py")))
        ).toTransportString())
        val command = AgentExecutionGuard.Outcome(
            ToolCall("check", "Bash", mapOf("command" to JsonPrimitive("secret command"))),
            ToolResult.Success(JsonPrimitive("private output")).toTransportString(), false
        )
        val audit = AgentExecutionGuard().recordBatch(listOf(write)).recordBatch(listOf(command))
            .completionReviewMessage()
        assertTrue(audit.startsWith(com.aicode.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX))
        assertTrue(audit.contains("/workspace/app.py"))
        assertTrue(audit.contains("check"))
        assertFalse(audit.contains("secret command"))
        assertFalse(audit.contains("private output"))
        assertTrue(audit.contains("does not establish acceptance"))
        assertTrue(audit.contains("unverified"))
    }

    @Test
    fun identicalNoOpWritesCannotKeepErasingFailures() {
        val write = success("writeFile")
        var guard = AgentExecutionGuard().recordBatch(listOf(write))
        repeat(4) {
            guard = guard.recordBatch(listOf(write.copy(call = write.call.copy(id = "write-$it"))))
            guard = guard.recordBatch(listOf(failure("failure-$it")))
        }
        assertTrue(guard.shouldStop)
    }

    @Test
    fun repeatedNonzeroCommandExitCountsAsFailureEvenWhenTransportIsNotError() {
        val command = AgentExecutionGuard.Outcome(
            ToolCall("command", "Bash", mapOf("command" to JsonPrimitive("run-checks"))),
            ToolResult.Partial(JsonObject(mapOf(
                "output" to JsonPrimitive("test failure"), "exit_code" to JsonPrimitive(1)
            )), "Command exited with status 1").toTransportString(), false
        )
        var guard = AgentExecutionGuard()
        repeat(4) { guard = guard.recordBatch(listOf(command.copy(call = command.call.copy(id = "c$it")))) }
        assertTrue(guard.shouldStop)
        assertFalse(guard.needsCompletionReview)
    }

    @Test
    fun successfulCommandExitDoesNotCountAsFailureOrVerifyTask() {
        val command = AgentExecutionGuard.Outcome(
            ToolCall("command", "Bash", mapOf("command" to JsonPrimitive("run-checks"))),
            ToolResult.Success(JsonObject(mapOf(
                "output" to JsonPrimitive("finished"), "exit_code" to JsonPrimitive(0)
            ))).toTransportString(), false
        )
        var guard = AgentExecutionGuard()
        repeat(8) { guard = guard.recordBatch(listOf(command)) }
        assertFalse(guard.shouldStop)
        assertFalse(guard.needsCompletionReview)
    }

    @Test
    fun argumentObjectOrderDoesNotResetFailureCounter() {
        val first = failure().copy(call = ToolCall("a", "editFile", linkedMapOf(
            "path" to JsonPrimitive("app.py"), "overwrite" to JsonPrimitive(true)
        )))
        val reordered = first.copy(call = first.call.copy(id = "b", arguments = linkedMapOf(
            "overwrite" to JsonPrimitive(true), "path" to JsonPrimitive("app.py")
        )))
        var guard = AgentExecutionGuard().recordBatch(listOf(first))
        repeat(3) { guard = guard.recordBatch(listOf(reordered)) }
        assertTrue(guard.shouldStop)
    }
}
