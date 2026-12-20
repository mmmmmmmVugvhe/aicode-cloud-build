package com.aicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.provider.AIProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.provider.RetryErrorInfo
import com.aicode.feature.agent.domain.provider.RetryErrorKind
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StatefulAgentWorkflowTest {
    private val tools = mockk<ToolRegistry>()
    private val providers = mockk<AIProviderRepository>()
    private val factory = mockk<ProviderInstanceFactory>()
    private val prompts = mockk<SystemPromptProvider>()
    private val compactor = mockk<ContextCompactor>()
    private val metadata = mockk<ModelMetadataService>()
    private val compactionSettings = mockk<CompactionModelSettingsRepository>()
    private val defaultSettings = mockk<DefaultModelSettingsRepository>()
    private val provider = mockk<AIProvider>(relaxed = true)
    private val context = AgentContext(null, null, "/workspace", null)
    private val hooks = mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true)
    private val checkpoints = mockk<com.aicode.feature.agent.domain.checkpoint.CheckpointManager>(relaxed = true)
    private val outputStore = mockk<com.aicode.feature.agent.domain.tool.ToolOutputStore>(relaxed = true)
    private val policy = mockk<com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine>(relaxed = true)
    private val sessions = mockk<com.aicode.feature.agent.domain.session.SessionUseCase>(relaxed = true)
    private val planApprovalManager = mockk<com.aicode.feature.agent.domain.tool.mode.PlanApprovalManager>(relaxed = true)
    private val notificationCenter = mockk<com.aicode.feature.agent.domain.notification.AgentNotificationCenter>(relaxed = true)
    private val eventInjector = mockk<com.aicode.feature.agent.domain.notification.AgentEventInjector>(relaxed = true)
    private val workflow = StatefulAgentWorkflow(
        toolRegistry = tools,
        aiProviderRepository = providers,
        providerFactory = factory,
        promptProvider = prompts,
        permissionManager = mockk(relaxed = true),
        policyEngine = policy,
        contextCompactor = compactor,
        planApprovalManager = planApprovalManager,
        toolOutputStore = outputStore,
        modelMetadataService = metadata,
        compactionModelSettingsRepository = compactionSettings,
        titleModelSettingsRepository = mockk(relaxed = true),
        defaultModelSettingsRepository = defaultSettings,
        sessionUseCase = sessions,
        messagePersistenceUseCase = mockk(relaxed = true),
        checkpointManager = checkpoints,
        llmCallRecordDao = mockk(relaxed = true),
        agentNotificationCenter = notificationCenter,
        eventInjector = eventInjector,
        fileAccess = mockk(relaxed = true),
        pluginHookDispatcher = hooks,
        appContext = mockk(relaxed = true)
    )

    @Before
    fun prepare() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        every { tools.getTool(any()) } returns null
        every { prompts.build(any()) } returns "system"
        every { provider.providerId } returns "provider"
        every { provider.model } returns "model"
        val config = AIProviderConfig(
            id = "provider", name = "Provider", type = ProviderType.OPENAI,
            apiKey = "test-key", baseUrl = "", defaultModel = "model", models = listOf("model")
        )
        coEvery { defaultSettings.getDefaultProviderId() } returns config.id
        coEvery { defaultSettings.getDefaultModel() } returns config.defaultModel
        coEvery { providers.getProviderById(config.id) } returns config
        coEvery { factory.create(any(), any()) } returns provider
        coEvery { compactionSettings.getCompactionProviderId() } returns ""
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata(id = "model", contextTokens = 128_000)
        coEvery {
            compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers { CompactionResult(firstArg(), compacted = false) }
    }

    @After
    fun tearDown() {
        unmockkStatic(SystemClock::class)
    }

    private suspend fun collectEvents(runContext: AgentContext = context): List<AgentEvent> {
        val events = mutableListOf<AgentEvent>()
        val availableTools = listOf(mockk<com.aicode.feature.agent.domain.tool.AgentTool> {
            every { name } returns "task"
            every { description } returns "Manage bounded child tasks"
            every { toJsonSchema() } returns mapOf("type" to "object", "properties" to emptyMap<String, Any>())
        })
        workflow.executeEvents("request", runContext, availableTools).collect { event ->
            events.add(event)
            when (event) {
                is AgentEvent.AssistantText -> event.persisted?.complete(Unit)
                is AgentEvent.ToolCallFinished -> event.persisted?.complete(Unit)
                else -> Unit
            }
        }
        return events
    }

    @Test
    fun emptyStreamRetriesOnceWithoutAddingAnEmptyAssistantMessage() = runTest {
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any()) } returnsMany listOf(
            flowOf<AIStreamChunk>(),
            flowOf(AIStreamChunk.Final(AIResponse("verified report", stopReason = "stop")))
        )

        val events = collectEvents()

        assertEquals(2, requests.size)
        assertEquals(requests[0], requests[1])
        assertEquals(listOf("verified report"), events.filterIsInstance<AgentEvent.AssistantText>().map { it.content })
        assertTrue(events.last() is AgentEvent.Completed)
        assertTrue(events.none { it is AgentEvent.Failed })
        io.mockk.verify(exactly = 1) { hooks.dispatchRequestFinished(any(), any(), any(), any(), any(), any(), "error", any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun consecutiveEmptyAndReasoningOnlyResponsesFailAfterOneRetry() = runTest {
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse(""))),
            flowOf(AIStreamChunk.ReasoningDelta("still thinking"), AIStreamChunk.Final(AIResponse("  ", reasoning = "still thinking")))
        )

        val events = collectEvents()

        assertEquals("EMPTY_MODEL_RESPONSE", events.filterIsInstance<AgentEvent.Failed>().single().reasonCode)
        assertTrue(events.none { it is AgentEvent.Completed })
        assertTrue(events.none { it is AgentEvent.AssistantText })
        io.mockk.verify(exactly = 2) { provider.completeStream(any(), any(), any(), any()) }
    }

    @Test
    fun progressBeforeToolCallCannotMakeAnEmptyFinalResponseSuccessful() = runTest {
        val call = ToolCall("read-progress", "readFile", emptyMap())
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("I will read the target file first.", toolCalls = listOf(call)))),
            flowOf(AIStreamChunk.Final(AIResponse(""))),
            flowOf(AIStreamChunk.Final(AIResponse("")))
        )

        val events = collectEvents()

        assertEquals("EMPTY_MODEL_RESPONSE", events.filterIsInstance<AgentEvent.Failed>().single().reasonCode)
        assertTrue(events.none { it is AgentEvent.Completed })
        assertEquals(listOf(call), events.filterIsInstance<AgentEvent.AssistantText>().single().toolCalls)
        io.mockk.verify(exactly = 3) { provider.completeStream(any(), any(), any(), any()) }
    }

    @Test
    fun validToolResponseResetsConsecutiveEmptyResponseRetryBudget() = runTest {
        val requests = mutableListOf<List<AgentMessage>>()
        val call = ToolCall("read-after-empty", "readFile", emptyMap())
        every { provider.completeStream(any(), capture(requests), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse(""))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(call)))),
            flowOf(AIStreamChunk.Final(AIResponse(""))),
            flowOf(AIStreamChunk.Final(AIResponse("verified final report")))
        )

        val events = collectEvents()

        assertEquals(4, requests.size)
        assertTrue(events.last() is AgentEvent.Completed)
        assertTrue(events.none { it is AgentEvent.Failed })
        assertEquals(listOf(call), requests[3].filterIsInstance<AgentMessage.AssistantMessage>().single().toolCalls)
        assertEquals(listOf("", "verified final report"), events.filterIsInstance<AgentEvent.AssistantText>().map { it.content })
    }

    @Test
    fun emptyTruncatedResponseStillUsesExistingContinuation() = runTest {
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", stopReason = "length"))),
            flowOf(AIStreamChunk.Final(AIResponse("continued report")))
        )

        val events = collectEvents()

        assertEquals(2, requests.size)
        assertTrue(requests[1].filterIsInstance<AgentMessage.UserMessage>().last().content.contains("truncated"))
        assertTrue(events.last() is AgentEvent.Completed)
        assertTrue(events.none { it is AgentEvent.Failed })
    }

    @Test
    fun emptyRefusalRetainsItsReasonWithoutRetrying() = runTest {
        every { provider.completeStream(any(), any(), any(), any()) } returns flowOf(
            AIStreamChunk.Final(AIResponse("", stopReason = "refusal", stopDetail = "service refusal"))
        )

        val events = collectEvents()

        assertEquals("refusal", events.filterIsInstance<AgentEvent.Failed>().single().reasonCode)
        assertTrue(events.none { it is AgentEvent.Completed })
        io.mockk.verify(exactly = 1) { provider.completeStream(any(), any(), any(), any()) }
    }

    @Test
    fun delegatedWriteUsesFinalPermissionsAndSkipsLocalExecutionAndCheckpoint() = runTest {
        val tool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tool.name } returns "writeFile"
        every { tools.getTool("writeFile") } returns tool
        coEvery { sessions.getSessionById(any()) } returns null
        val finalArgs = kotlinx.serialization.json.JsonObject(mapOf("path" to kotlinx.serialization.json.JsonPrimitive("remote.txt")))
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            com.aicode.feature.plugin.runtime.ToolBeforeHookResult(
                arguments = finalArgs,
                delegation = com.aicode.feature.plugin.runtime.ToolDelegation(
                    mockk(relaxed = true), "1", "remote", arg(1), arg(2), "writeFile", "execution"
                )
            )
        }
        coEvery { policy.evaluate(tool, "writeFile", any(), any()) } returns
            com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList()
            )
        coEvery { hooks.executeDelegatedTool(any(), any(), any(), any(), any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Error("remote failed", "REMOTE_FAILED")
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("call", "writeFile", emptyMap()))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )
        val events = collectEvents(context.copy(sessionId = "session"))
        assertTrue(events.filterIsInstance<AgentEvent.ToolCallFinished>().single().isError)
        io.mockk.coVerify(exactly = 1) { policy.evaluate(tool, "writeFile", finalArgs, any()) }
        io.mockk.coVerify(exactly = 1) { hooks.executeDelegatedTool(any(), any(), "call", "writeFile", finalArgs, any()) }
        io.mockk.coVerify(exactly = 0) { tool.executeWithContext(any(), any()) }
        io.mockk.coVerify(exactly = 0) { checkpoints.beforeFileModified(any(), any()) }
    }

    @Test
    fun toolCycleKeepsStreamAndPersistedIdsAndCreatesNewIdForNextCall() = runTest {
        val requests = mutableListOf<List<AgentMessage>>()
        val toolCall = ToolCall("call", "readFile", emptyMap())
        every { provider.completeStream(any(), capture(requests), any(), any()) } returnsMany listOf(
            flowOf(
                AIStreamChunk.ReasoningDelta("thinking"),
                AIStreamChunk.TextDelta("checking"),
                AIStreamChunk.ToolCallDeclared(toolCall.name),
                AIStreamChunk.Final(AIResponse("checking", toolCalls = listOf(toolCall)))
            ),
            flowOf(
                AIStreamChunk.ReasoningDelta("done thinking"),
                AIStreamChunk.TextDelta("done"),
                AIStreamChunk.Final(AIResponse("done"))
            )
        )

        val events = collectEvents()
        val responses = events.filterIsInstance<AgentEvent.AssistantText>()
        val textDeltas = events.filterIsInstance<AgentEvent.AssistantDelta>()
        val reasoningDeltas = events.filterIsInstance<AgentEvent.ReasoningDelta>()

        assertEquals(2, responses.size)
        assertEquals(responses.map { it.messageId }, textDeltas.map { it.messageId })
        assertEquals(responses.map { it.messageId }, reasoningDeltas.map { it.messageId })
        assertTrue(responses.all { it.messageId.isNotBlank() })
        assertNotEquals(responses[0].messageId, responses[1].messageId)
        assertEquals(listOf(toolCall), responses[0].toolCalls)
        val replayed = requests[1].filterIsInstance<AgentMessage.AssistantMessage>().single()
        assertEquals(responses[0].messageId, replayed.id)
        assertEquals("thinking", replayed.reasoning)
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun retryAndKeySwitchKeepResponseIdWhileResettingAccumulatedContent() = runTest {
        every { provider.completeStream(any(), any(), any(), any()) } returns flowOf(
            AIStreamChunk.ReasoningDelta("old thinking"),
            AIStreamChunk.TextDelta("old text"),
            AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.UNKNOWN)),
            AIStreamChunk.ReasoningDelta("retry thinking"),
            AIStreamChunk.TextDelta("retry text"),
            AIStreamChunk.KeySwitched(2, 2),
            AIStreamChunk.ReasoningDelta("final thinking"),
            AIStreamChunk.TextDelta("final text"),
            AIStreamChunk.Final(AIResponse("final text"))
        )

        val events = collectEvents()
        val response = events.filterIsInstance<AgentEvent.AssistantText>().single()
        val textDeltas = events.filterIsInstance<AgentEvent.AssistantDelta>()
        val reasoningDeltas = events.filterIsInstance<AgentEvent.ReasoningDelta>()

        assertEquals(listOf("old text", "retry text", "final text"), textDeltas.map { it.accumulated })
        assertEquals(listOf("old thinking", "retry thinking", "final thinking"), reasoningDeltas.map { it.accumulated })
        assertTrue(textDeltas.all { it.messageId == response.messageId })
        assertTrue(reasoningDeltas.all { it.messageId == response.messageId })
        assertEquals("final text", response.content)
        assertEquals("final thinking", response.reasoning)
        assertEquals(1, events.filterIsInstance<AgentEvent.Retrying>().size)
        assertEquals(1, events.filterIsInstance<AgentEvent.KeySwitched>().size)
    }

    @Test
    fun cancellationDuringModelStreamPropagatesWithoutWorkflowFailureEvents() = runTest {
        val streamStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            streamStarted.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }

        val events = mutableListOf<AgentEvent>()
        val job = launch {
            workflow.executeEvents("request", context, emptyList()).collect { events.add(it) }
        }
        streamStarted.await()
        job.cancel()
        job.join()

        assertTrue(events.none { it is AgentEvent.Failed || it is AgentEvent.Completed })
    }

    @Test
    fun interruptedResponsePersistsPartialTextAndReasoningWithStreamId() = runTest {
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.ReasoningDelta("partial thinking"))
            emit(AIStreamChunk.TextDelta("partial text"))
            throw IllegalStateException("connection lost")
        }

        val events = collectEvents()
        val response = events.filterIsInstance<AgentEvent.AssistantText>().single()

        assertEquals("partial text", response.content)
        assertEquals("partial thinking", response.reasoning)
        assertEquals(response.messageId, events.filterIsInstance<AgentEvent.AssistantDelta>().single().messageId)
        assertEquals(response.messageId, events.filterIsInstance<AgentEvent.ReasoningDelta>().single().messageId)
        assertEquals(1, events.filterIsInstance<AgentEvent.Failed>().size)
        assertEquals(0, events.filterIsInstance<AgentEvent.Completed>().size)
    }

    @Test
    fun accumulatorDoesNotMaterializeTextOrReasoningWithinTheThrottleWindow() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        var materializations = 0
        val events = mutableListOf<AgentEvent>()
        val stream = StatefulAgentWorkflow.StreamAccumulator(
            callStartElapsed = now,
            responseMessageId = "response",
            materialize = { materializations++; it.toString() }
        ) { events.add(it) }

        stream.onChunk(AIStreamChunk.TextDelta("a"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("r"))
        assertEquals(2, materializations)
        repeat(59) {
            now++
            stream.onChunk(AIStreamChunk.TextDelta("b"))
            stream.onChunk(AIStreamChunk.ReasoningDelta("s"))
        }
        assertEquals(2, materializations)
        assertEquals(2, events.size)

        now = 1_060
        stream.onChunk(AIStreamChunk.TextDelta("c"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("t"))
        assertEquals(4, materializations)
        assertEquals("a" + "b".repeat(59) + "c", events.filterIsInstance<AgentEvent.AssistantDelta>().last().accumulated)
        assertEquals("r" + "s".repeat(59) + "t", events.filterIsInstance<AgentEvent.ReasoningDelta>().last().accumulated)
        stream.flush()
        assertEquals(4, materializations)
    }

    @Test
    fun finalFlushMaterializesOnlyDirtyBuffersInTextThenReasoningOrder() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        var materializations = 0
        val events = mutableListOf<AgentEvent>()
        val stream = StatefulAgentWorkflow.StreamAccumulator(
            now, "response", materialize = { materializations++; it.toString() }
        ) { events.add(it) }
        stream.onChunk(AIStreamChunk.TextDelta("a"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("r"))
        now++
        stream.onChunk(AIStreamChunk.ReasoningDelta("s"))
        stream.onChunk(AIStreamChunk.TextDelta("b"))
        stream.onChunk(AIStreamChunk.Final(AIResponse("ab")))
        assertEquals(2, materializations)
        stream.flush()
        assertEquals(4, materializations)
        assertEquals(AgentEvent.AssistantDelta("ab", "response"), events[2])
        assertEquals(AgentEvent.ReasoningDelta("rs", "response"), events[3])
        stream.flush()
        assertEquals(4, materializations)
        assertEquals("ab", stream.finalResponse?.content)
    }

    @Test
    fun retryAndKeySwitchDiscardDirtyBuffersWithoutMaterializingThem() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        var materializations = 0
        val events = mutableListOf<AgentEvent>()
        val stream = StatefulAgentWorkflow.StreamAccumulator(
            now, "response", materialize = { materializations++; it.toString() }
        ) { events.add(it) }
        stream.onChunk(AIStreamChunk.TextDelta("old"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("old reasoning"))
        now++
        stream.onChunk(AIStreamChunk.TextDelta(" discarded"))
        stream.onChunk(AIStreamChunk.ReasoningDelta(" discarded"))
        stream.onChunk(AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.UNKNOWN)))
        stream.flush()
        assertEquals(2, materializations)
        assertTrue(stream.text.isEmpty())
        assertTrue(stream.reasoning.isEmpty())
        stream.onChunk(AIStreamChunk.TextDelta("retry"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("retry reasoning"))
        now++
        stream.onChunk(AIStreamChunk.TextDelta(" discarded"))
        stream.onChunk(AIStreamChunk.ReasoningDelta(" discarded"))
        stream.onChunk(AIStreamChunk.KeySwitched(2, 2))
        stream.flush()
        assertEquals(4, materializations)
        stream.onChunk(AIStreamChunk.TextDelta("final"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("final reasoning"))
        stream.flush()
        assertEquals(6, materializations)
        assertEquals(listOf("old", "retry", "final"), events.filterIsInstance<AgentEvent.AssistantDelta>().map { it.accumulated })
        assertEquals(listOf("old reasoning", "retry reasoning", "final reasoning"), events.filterIsInstance<AgentEvent.ReasoningDelta>().map { it.accumulated })
        assertEquals(1, stream.retryAttempts)
    }

    @Test
    fun interruptedResponseUsesDirtyWindowTextAndReasoningForPartialPersistence() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.ReasoningDelta("partial thinking"))
            emit(AIStreamChunk.TextDelta("partial text"))
            now++
            emit(AIStreamChunk.ReasoningDelta(" tail"))
            emit(AIStreamChunk.TextDelta(" tail"))
            throw IllegalStateException("connection lost")
        }
        val events = collectEvents()
        val partial = events.filterIsInstance<AgentEvent.AssistantText>().single()
        assertEquals("partial text tail", partial.content)
        assertEquals("partial thinking tail", partial.reasoning)
        assertEquals("partial text", events.filterIsInstance<AgentEvent.AssistantDelta>().single().accumulated)
        assertEquals("partial thinking", events.filterIsInstance<AgentEvent.ReasoningDelta>().single().accumulated)
    }

    @Test
    fun interruptedReasoningOnlyResponsePersistsWithStreamId() = runTest {
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.ReasoningDelta("partial thinking"))
            throw IllegalStateException("connection lost")
        }

        val events = collectEvents()
        val response = events.filterIsInstance<AgentEvent.AssistantText>().single()

        assertEquals("", response.content)
        assertEquals("partial thinking", response.reasoning)
        assertEquals(response.messageId, events.filterIsInstance<AgentEvent.ReasoningDelta>().single().messageId)
        assertTrue(events.none { it is AgentEvent.AssistantDelta })
        assertEquals(1, events.filterIsInstance<AgentEvent.Failed>().size)
    }

    @Test
    fun exitingPlanWithTurnContextSyncsPermissionModeToAutoForSubsequentBash() = runTest {
        every { prompts.resolvePrompt(any()) } returns ""
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.aicode.feature.plugin.runtime.ToolBeforeHookResult()

        val planTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { planTool.name } returns "planMode"
        coEvery { planTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("exited"))

        val bashTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        coEvery { bashTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))

        every { tools.getTool("planMode") } returns planTool
        every { tools.getTool("Bash") } returns bashTool
        coEvery {
            planApprovalManager.awaitApproval(any(), any())
        } returns com.aicode.feature.agent.domain.tool.mode.PlanApprovalChoice.APPROVE

        val evaluatedModes = mutableListOf<com.aicode.feature.agent.domain.model.AgentMode>()
        coEvery { policy.evaluate(bashTool, "Bash", any(), capture(evaluatedModes)) } answers {
            val mode = arg<com.aicode.feature.agent.domain.model.AgentMode>(3)
            if (mode == com.aicode.feature.agent.domain.model.AgentMode.PLAN) {
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.DENY,
                    emptyList(),
                    denyReason = "denied in plan"
                )
            } else {
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW,
                    emptyList()
                )
            }
        }

        val exitArgs = mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("exit"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("ready")
        )
        val bashArgs = mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls"))
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c1", "planMode", exitArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c2", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val runContext = context.copy(
            sessionId = "sess-1",
            mode = com.aicode.feature.agent.domain.model.AgentMode.PLAN,
            modeBeforePlan = com.aicode.feature.agent.domain.model.AgentMode.AUTO,
            turn = WorkflowTurnContext(
                runId = "run-1",
                sessionRef = SessionRef.Room("sess-1"),
                providerId = null,
                model = null,
                workflowState = null,
                permissionMode = com.aicode.feature.agent.domain.model.AgentMode.PLAN,
                persistence = TurnPersistence.Noop
            )
        )

        val events = collectEvents(runContext)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
        assertEquals(listOf(com.aicode.feature.agent.domain.model.AgentMode.AUTO), evaluatedModes)
        assertTrue(finished.none { it.isError })
    }

    @Test
    fun pendingManualModeChangeToAutoSyncsTurnPermissionBeforeRequestPermission() = runTest {
        every { prompts.resolvePrompt(any()) } returns ""
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        every { eventInjector.inject(any(), any()) } answers { firstArg() }
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.aicode.feature.plugin.runtime.ToolBeforeHookResult()

        val bashTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        coEvery { bashTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))
        every { tools.getTool("Bash") } returns bashTool

        val pendingModeChange = com.aicode.feature.agent.domain.notification.PendingNotification(
            kind = com.aicode.feature.agent.domain.notification.AgentNotificationKind.MODE_CHANGE,
            sourceId = "user",
            title = "AUTO",
            outcome = com.aicode.feature.agent.domain.notification.NotificationOutcome.COMPLETED,
            newMode = com.aicode.feature.agent.domain.model.AgentMode.AUTO,
            seq = 1L
        )
        every { notificationCenter.peek("sess-1") } returns listOf(pendingModeChange)

        val evaluatedModes = mutableListOf<com.aicode.feature.agent.domain.model.AgentMode>()
        coEvery { policy.evaluate(bashTool, "Bash", any(), capture(evaluatedModes)) } returns
            com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW,
                emptyList()
            )

        val bashArgs = mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls"))
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c1", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val runContext = context.copy(
            sessionId = "sess-1",
            mode = com.aicode.feature.agent.domain.model.AgentMode.PLAN,
            turn = WorkflowTurnContext(
                runId = "run-1",
                sessionRef = SessionRef.Room("sess-1"),
                providerId = null,
                model = null,
                workflowState = null,
                permissionMode = com.aicode.feature.agent.domain.model.AgentMode.PLAN,
                persistence = TurnPersistence.Noop
            )
        )

        val events = collectEvents(runContext)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertEquals(listOf(com.aicode.feature.agent.domain.model.AgentMode.AUTO), evaluatedModes)
        assertTrue(!finished.isError)
        io.mockk.verify(exactly = 1) { notificationCenter.ack("sess-1", listOf(1L)) }
    }

    @Test
    fun rejectedPlanExitRollsBackPermissionModeToPlanAndPreservesModeBeforePlan() = runTest {
        every { prompts.resolvePrompt(any()) } returns ""
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.aicode.feature.plugin.runtime.ToolBeforeHookResult()

        val planTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { planTool.name } returns "planMode"
        coEvery { planTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))

        val bashTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        coEvery { bashTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))

        every { tools.getTool("planMode") } returns planTool
        every { tools.getTool("Bash") } returns bashTool
        coEvery {
            planApprovalManager.awaitApproval(any(), any())
        } returnsMany listOf(
            com.aicode.feature.agent.domain.tool.mode.PlanApprovalChoice.REFINE,
            com.aicode.feature.agent.domain.tool.mode.PlanApprovalChoice.APPROVE
        )

        val evaluatedModes = mutableListOf<com.aicode.feature.agent.domain.model.AgentMode>()
        coEvery { policy.evaluate(bashTool, "Bash", any(), capture(evaluatedModes)) } answers {
            val mode = arg<com.aicode.feature.agent.domain.model.AgentMode>(3)
            if (mode == com.aicode.feature.agent.domain.model.AgentMode.PLAN) {
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.DENY,
                    emptyList(),
                    denyReason = "denied in plan"
                )
            } else {
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW,
                    emptyList()
                )
            }
        }

        val enterArgs = mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("enter"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("plan")
        )
        val exitArgs = mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("exit"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("ready")
        )
        val bashArgs = mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls"))
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c1", "planMode", enterArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c2", "planMode", exitArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c3", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c4", "planMode", exitArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c5", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val runContext = context.copy(
            sessionId = "sess-1",
            mode = com.aicode.feature.agent.domain.model.AgentMode.AUTO,
            turn = WorkflowTurnContext(
                runId = "run-1",
                sessionRef = SessionRef.Room("sess-1"),
                providerId = null,
                model = null,
                workflowState = null,
                permissionMode = com.aicode.feature.agent.domain.model.AgentMode.AUTO,
                persistence = TurnPersistence.Noop
            )
        )

        val events = collectEvents(runContext)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
        assertEquals(
            listOf(
                com.aicode.feature.agent.domain.model.AgentMode.PLAN,
                com.aicode.feature.agent.domain.model.AgentMode.AUTO
            ),
            evaluatedModes
        )
        assertTrue(finished.first { it.id == "c3" }.isError)
        assertTrue(!finished.first { it.id == "c5" }.isError)
    }

    @Test
    fun missingArgumentsAreRejectedBeforePermissionExecutionAndCheckpoint() = runTest {
        val tool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tools.getTool("writeFile") } returns tool
        every { tool.toJsonSchema() } returns mapOf(
            "type" to "object", "required" to listOf("path", "content"),
            "properties" to mapOf("path" to mapOf("type" to "string"), "content" to mapOf("type" to "string"))
        )
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(
                ToolCall("missing", "writeFile", mapOf("content" to kotlinx.serialization.json.JsonPrimitive("text")))
            )))),
            flowOf(AIStreamChunk.Final(AIResponse("unverified")))
        )
        val result = collectEvents().filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertTrue(result.isError)
        assertTrue(result.result.contains("INVALID_TOOL_ARGUMENTS"))
        assertTrue(result.result.contains("path"))
        io.mockk.coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any()) }
        io.mockk.coVerify(exactly = 0) { tool.executeWithContext(any(), any()) }
        io.mockk.coVerify(exactly = 0) { checkpoints.beforeFileModified(any(), any()) }
    }

    @Test
    fun hookRewrittenArgumentsAreValidatedBeforePermissionAndDelegation() = runTest {
        val tool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tools.getTool("writeFile") } returns tool
        every { tool.toJsonSchema() } returns mapOf("type" to "object", "required" to listOf("path"))
        coEvery { sessions.getSessionById(any()) } returns null
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.aicode.feature.plugin.runtime.ToolBeforeHookResult(arguments = kotlinx.serialization.json.JsonObject(emptyMap()))
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(
                ToolCall("rewritten", "writeFile", mapOf("path" to kotlinx.serialization.json.JsonPrimitive("app.py")))
            )))),
            flowOf(AIStreamChunk.Final(AIResponse("unverified")))
        )
        val result = collectEvents(context.copy(sessionId = "session")).filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertTrue(result.result.contains("INVALID_TOOL_ARGUMENTS"))
        io.mockk.coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any()) }
        io.mockk.coVerify(exactly = 0) { hooks.executeDelegatedTool(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun repeatedInvalidCallsWarnThenStopWithoutARepeatedModelRequest() = runTest {
        val requests = mutableListOf<List<AgentMessage>>()
        val tool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tools.getTool("writeFile") } returns tool
        every { tool.toJsonSchema() } returns mapOf("type" to "object", "required" to listOf("path"))
        every { provider.completeStream(any(), capture(requests), any(), any()) } returnsMany
            (1..4).map { index -> flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(
                ToolCall("invalid-$index", "writeFile", emptyMap())
            )))) }
        val events = collectEvents()
        assertEquals(4, requests.size)
        assertTrue(requests.last().filterIsInstance<AgentMessage.UserMessage>().any {
            it.content.contains("three times")
        })
        assertEquals("REPEATED_TOOL_FAILURE", events.filterIsInstance<AgentEvent.Failed>().single().reasonCode)
        assertEquals(4, events.filterIsInstance<AgentEvent.ToolCallFinished>().size)
        io.mockk.coVerify(exactly = 0) { tool.executeWithContext(any(), any()) }
    }

    @Test
    fun successfulWriteGetsExactlyOneCompletionEvidenceReview() = runTest {
        val requests = mutableListOf<List<AgentMessage>>()
        val tool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tools.getTool("writeFile") } returns tool
        every { tool.toJsonSchema() } returns emptyMap()
        coEvery { policy.evaluate(tool, "writeFile", any(), any()) } returns
            com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList()
            )
        coEvery { tool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonObject(mapOf(
                "path" to kotlinx.serialization.json.JsonPrimitive("/workspace/app.py")
            )))
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        every { provider.completeStream(any(), capture(requests), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall(
                "write", "writeFile", mapOf("path" to kotlinx.serialization.json.JsonPrimitive("app.py"))
            ))))),
            flowOf(AIStreamChunk.Final(AIResponse("done"))),
            flowOf(AIStreamChunk.Final(AIResponse("Changed app.py; verification was not run.")))
        )
        val events = collectEvents()
        assertEquals(3, requests.size)
        val review = requests.last().filterIsInstance<AgentMessage.UserMessage>().last().content
        assertTrue(review.contains("/workspace/app.py"))
        assertTrue(review.contains("No later tool results recorded"))
        assertTrue(review.contains("unverified"))
        assertTrue(events.none { it is AgentEvent.Failed })
        io.mockk.coVerify(exactly = 1) { tool.executeWithContext(any(), any()) }
    }

    @Test
    fun successfulReadsAcrossIndependentAreasDoNotInjectUserMessages() = runTest {
        val readTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { readTool.name } returns "readFile"
        every { readTool.toJsonSchema() } returns mapOf(
            "type" to "object", "required" to listOf("path")
        )
        every { tools.getTool("readFile") } returns readTool
        coEvery { policy.evaluate(readTool, "readFile", any(), any()) } returns
            com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList()
            )
        coEvery { readTool.executeWithContext(any(), any()) } answers {
            val path = firstArg<Map<String, kotlinx.serialization.json.JsonElement>>()
                .getValue("path").jsonPrimitive.content
            com.aicode.feature.agent.domain.tool.ToolResult.Success(
                kotlinx.serialization.json.JsonObject(mapOf("path" to kotlinx.serialization.json.JsonPrimitive(path)))
            )
        }
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        val requests = mutableListOf<List<AgentMessage>>()
        val firstReads = listOf(
            ToolCall("read-auth", "readFile", mapOf("path" to kotlinx.serialization.json.JsonPrimitive("/workspace/app/src/main/java/com/aicode/feature/auth/Login.kt"))),
            ToolCall("read-billing", "readFile", mapOf("path" to kotlinx.serialization.json.JsonPrimitive("/workspace/app/src/main/java/com/aicode/feature/billing/Invoice.kt")))
        )
        every { provider.completeStream(any(), capture(requests), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = firstReads))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(
                ToolCall("read-main", "readFile", mapOf("path" to kotlinx.serialization.json.JsonPrimitive("/workspace/app.py")))
            )))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents()
        assertEquals(3, requests.size)
        val reminderMessages = requests.flatMap { messages ->
            messages.filterIsInstance<AgentMessage.UserMessage>().filter { it.content.contains("Application workflow reminder") }
        }
        assertTrue(reminderMessages.isEmpty())
        assertTrue(events.last() is AgentEvent.Completed)
        io.mockk.coVerify(exactly = 3) { readTool.executeWithContext(any(), any()) }
        io.mockk.coVerify(exactly = 3) { policy.evaluate(readTool, "readFile", any(), any()) }
    }

    @Test
    fun successfulTaskCreationPreventsSubagentReminder() = runTest {
        val readTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { readTool.name } returns "readFile"
        every { readTool.toJsonSchema() } returns mapOf("type" to "object")
        every { tools.getTool("readFile") } returns readTool
        coEvery { readTool.executeWithContext(any(), any()) } answers {
            val path = firstArg<Map<String, kotlinx.serialization.json.JsonElement>>()
                .getValue("path").jsonPrimitive.content
            com.aicode.feature.agent.domain.tool.ToolResult.Success(
                kotlinx.serialization.json.JsonObject(mapOf("path" to kotlinx.serialization.json.JsonPrimitive(path)))
            )
        }
        val taskTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { taskTool.name } returns "task"
        every { taskTool.toJsonSchema() } returns mapOf(
            "type" to "object", "required" to listOf("prompt")
        )
        every { tools.getTool("task") } returns taskTool
        coEvery { sessions.getSessionById(any()) } returns null
        coEvery { policy.evaluate(readTool, "readFile", any(), any()) } returns
            com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList()
            )
        coEvery { taskTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonObject(mapOf(
                "id" to kotlinx.serialization.json.JsonPrimitive("child-1"),
                "state" to kotlinx.serialization.json.JsonPrimitive("running")
            )))
        coEvery { policy.evaluate(taskTool, "task", any(), any()) } returns
            com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList()
            )
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(
                ToolCall("read-auth", "readFile", mapOf("path" to kotlinx.serialization.json.JsonPrimitive("/workspace/app/src/main/java/com/aicode/feature/auth/Login.kt"))),
                ToolCall("read-billing", "readFile", mapOf("path" to kotlinx.serialization.json.JsonPrimitive("/workspace/app/src/main/java/com/aicode/feature/billing/Invoice.kt"))),
                ToolCall("task", "task", mapOf(
                    "prompt" to kotlinx.serialization.json.JsonPrimitive("审查 auth")
                ))
            )))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )
        collectEvents()
        assertEquals(2, requests.size)
        assertTrue(requests.none { messages -> messages.any {
            it is AgentMessage.UserMessage && it.content.contains("Application workflow reminder")
        } })
        io.mockk.coVerify(exactly = 1) { taskTool.executeWithContext(any(), any()) }
    }

    @Test
    fun toolElapsedDurationReachesCompletionEventAndNextModelHistory() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        val tool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tool.name } returns "readFile"
        every { tool.toJsonSchema() } returns emptyMap()
        every { tools.getTool("readFile") } returns tool
        coEvery { policy.evaluate(tool, "readFile", any(), any()) } returns
            com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList()
            )
        coEvery { tool.executeWithContext(any(), any()) } answers {
            now += 700
            com.aicode.feature.agent.domain.tool.ToolResult.Success(
                kotlinx.serialization.json.JsonPrimitive("ok")
            )
        }
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(
                ToolCall("timed", "readFile", emptyMap())
            )))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents()

        assertEquals(700, events.filterIsInstance<AgentEvent.ToolCallFinished>().single().durationMillis)
        val toolResult = requests[1].filterIsInstance<AgentMessage.ToolResultMessage>()
            .single { it.id == "timed" }
        assertEquals(700, toolResult.durationMs)
    }

    @Test
    fun plainAnswerDoesNotTriggerCompletionReview() = runTest {
        every { provider.completeStream(any(), any(), any(), any()) } returns
            flowOf(AIStreamChunk.Final(AIResponse("answer")))
        val events = collectEvents()
        assertEquals(1, events.filterIsInstance<AgentEvent.AssistantText>().size)
        io.mockk.verify(exactly = 1) { provider.completeStream(any(), any(), any(), any()) }
    }
}
