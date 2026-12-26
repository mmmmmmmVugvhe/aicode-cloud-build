package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.provider.AIProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import kotlinx.coroutines.flow.flowOf
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.domain.model.ModelMetadata
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ContextCompactorTest {
    private val dao = mockk<AgentMessageDao>(relaxed = true)
    private val records = mockk<LlmCallRecordDao>(relaxed = true)
    private val metadata = mockk<ModelMetadataService>()
    private val prompts = mockk<SystemPromptProvider>()
    private val settings = mockk<GeneralSettingsRepository>()
    private val persistence = mockk<MessagePersistenceUseCase>(relaxed = true)
    private val provider = mockk<AIProvider>(relaxed = true)
    private val compactor = ContextCompactor(dao, metadata, prompts, records, settings, persistence)

    private fun prepare(context: Int = 16_000) {
        every { provider.providerId } returns "provider"
        every { provider.model } returns "summary"
        every { provider.maxOutputTokens } returns 8_000
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata(id = "summary", contextTokens = context)
        coEvery { settings.compactionThresholdPercent() } returns 90
        every { prompts.resolvePrompt(any()) } returns "{{INSTRUCTION}}"
        every { provider.completeStream(any(), any(), any(), any(), any()) } answers {
            flowOf(AIStreamChunk.Final(AIResponse("Concise handoff", stopReason = "stop")))
        }
    }

    private fun history(size: Int = 20_000): List<AgentMessage> = listOf(
        AgentMessage.UserMessage(id = "old", content = "汉".repeat(size)),
        AgentMessage.AssistantMessage(id = "answer", content = "done"),
        AgentMessage.UserMessage(id = "goal", content = "continue the task")
    )

    @Test
    fun projectionUsesModelResultAndPreservesBothEnds() {
        val message = AgentMessage.ToolResultMessage(id = "call", toolName = "read", result = "not sent to model",
            modelResult = "BEGIN" + "x".repeat(3_000) + "END")
        val text = CompactionText.project(message)
        assertTrue(text.contains("BEGIN"))
        assertTrue(text.endsWith("END"))
        assertFalse(text.contains("not sent to model"))
        assertEquals(3_008, message.modelResult!!.length)
    }

    @Test
    fun projectionRemovesMediaAndProtocolThinkingForEveryRole() {
        val image = AgentImage("image/png", "secret-media")
        val messages = listOf(
            AgentMessage.UserMessage(content = "data:image/png;base64,c2VjcmV0", images = listOf(image)),
            AgentMessage.AssistantMessage(content = "answer", reasoning = "private-thinking", signature = "signature",
                thinkingBlocksJson = "snapshot", images = listOf(image)),
            AgentMessage.ToolResultMessage(toolName = "image", result = "{\"images\":[{\"base64Data\":\"secret-media\"}],\"value\":\"kept\"}", images = listOf(image))
        )
        val text = messages.joinToString { CompactionText.project(it) }
        assertFalse(text.contains("secret-media"))
        assertFalse(text.contains("c2VjcmV0"))
        assertFalse(text.contains("private-thinking"))
        assertFalse(text.contains("signature"))
        assertFalse(text.contains("snapshot"))
        assertTrue(text.contains("kept"))
    }

    @Test
    fun splitKeepsAllToolResultsWithAssistant() {
        val messages = listOf(
            AgentMessage.UserMessage(content = "goal"),
            AgentMessage.AssistantMessage(content = "", toolCalls = listOf(ToolCall("one", "read", emptyMap()), ToolCall("two", "read", emptyMap()))),
            AgentMessage.ToolResultMessage(id = "one", toolName = "read", result = "one"),
            AgentMessage.ToolResultMessage(id = "two", toolName = "read", result = "two")
        )
        assertEquals(1, CompactionText.adjustSplitIndex(messages, 3))
        assertEquals(2, CompactionText.units(messages).size)
    }

    @Test
    fun splitDoesNotSeparatePreviousSummaryPair() {
        val messages = listOf(
            AgentMessage.UserMessage(content = com.aicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER),
            AgentMessage.AssistantMessage(content = "summary"),
            AgentMessage.UserMessage(content = "continue")
        )
        assertEquals(0, CompactionText.adjustSplitIndex(messages, 1))
    }

    @Test
    fun cursorNeverDiscardsOversizedOrLeadingAssistantMaterial() {
        val source = "汉".repeat(1_000)
        val cursor = CompactionText.Cursor(listOf(source, "LAST"))
        val chunks = mutableListOf<String>()
        repeat(32) { if (!cursor.finished) chunks.add(cursor.next(100)) }
        assertTrue(cursor.finished)
        assertEquals(1_000, chunks.sumOf { chunk -> chunk.count { it == '汉' } })
        assertTrue(chunks.last().contains("LAST"))
        assertTrue(chunks.all { CompactionText.tokens(it) <= 100 })
        assertTrue(CompactionText.units(listOf(AgentMessage.AssistantMessage(content = "leading"))).single().contains("leading"))
    }

    @Test
    fun cursorIncrementalBudgetMatchesWholeTextCounting() {
        val units = List(120) { index -> if (index % 2 == 0) "ascii-$index" else "混合-$index" }
        val cursor = CompactionText.Cursor(units)
        val chunks = mutableListOf<String>()
        while (!cursor.finished) chunks.add(cursor.next(160))
        assertTrue(chunks.all { CompactionText.tokens(it) <= 160 })
        assertEquals(units.size, chunks.sumOf { chunk -> Regex("\\[history-unit ").findAll(chunk).count() })
        units.forEach { unit -> assertTrue(chunks.any { it.contains("\n$unit\n") }) }
    }

    @Test
    fun plainTextIsNeitherParsedNorTruncated() {
        val payload = "x".repeat(400 * 1024)
        val json = "{\"head\":\"BEGIN\",\"payload\":\"" + payload + "\",\"tail\":\"END\"}"
        // 不带图片字段的文本不需要建树，原样保留：既不解析也不截断。
        val user = CompactionText.project(AgentMessage.UserMessage(id = "u", content = json))
        assertTrue(user.length > 400_000)
        assertTrue(user.contains("BEGIN") && user.contains("END"))
        val tool = CompactionText.project(
            AgentMessage.ToolResultMessage(id = "call", toolName = "read", result = "unused", modelResult = json)
        )
        assertTrue(tool.contains("BEGIN") && tool.contains("END"))
        assertTrue(tool.length < 8_000)
    }

    @Test
    fun mediaFieldsAreStrippedAndOversizedMediaJsonIsBounded() {
        val payload = "x".repeat(400 * 1024)
        val withMedia = "{\"head\":\"BEGIN\",\"payload\":\"" + payload + "\",\"images\":[\"a\"],\"tail\":\"END\"}"
        val user = CompactionText.project(AgentMessage.UserMessage(id = "u", content = withMedia))
        assertFalse(user.contains("images"))
        assertTrue(user.contains("BEGIN") && user.contains("END"))

        val huge = "{\"payload\":\"" + "x".repeat(3 * 1024 * 1024) + "\",\"images\":[\"a\"]}"
        val bounded = CompactionText.project(AgentMessage.UserMessage(id = "u", content = huge))
        assertTrue(bounded.length < 2 * 1024 * 1024 + 1_000)
    }

    @Test
    fun lazyCursorMatchesEagerUnits() {
        val messages = listOf(
            AgentMessage.UserMessage(id = "u", content = "goal"),
            AgentMessage.AssistantMessage(id = "a", content = "plan", toolCalls = listOf(ToolCall("one", "read", emptyMap()))),
            AgentMessage.ToolResultMessage(id = "one", toolName = "read", result = "one"),
            AgentMessage.ToolResultMessage(id = "two", toolName = "read", result = "two"),
            AgentMessage.AssistantMessage(id = "b", content = "done")
        )
        val eager = CompactionText.Cursor(CompactionText.units(messages))
        val lazy = CompactionText.Cursor.of(messages)
        val eagerChunks = mutableListOf<String>()
        val lazyChunks = mutableListOf<String>()
        while (!eager.finished) eagerChunks.add(eager.next(40))
        while (!lazy.finished) lazyChunks.add(lazy.next(40))
        assertTrue(eagerChunks.isNotEmpty())
        assertEquals(eagerChunks, lazyChunks)
        assertTrue(eager.finished && lazy.finished)
    }

    @Test
    fun multipleBlocksSummarizeConcurrentlyThenMergeOnce() = runTest {
        prepare()
        val requests = java.util.Collections.synchronizedList(mutableListOf<List<AgentMessage>>())
        every { provider.completeStream(any(), capture(requests), any(), any(), any()) } answers {
            flowOf(AIStreamChunk.Final(AIResponse("Concise handoff", stopReason = "stop")))
        }
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertTrue(result.compacted)
        assertTrue(requests.size > 2)
        val merge = (requests.last().single() as AgentMessage.UserMessage).content
        assertTrue(merge.contains("<block-summary index=\"1\">"))
        assertTrue(merge.contains("Never drop file paths"))
        assertTrue(requests.flatten().all { it is AgentMessage.UserMessage })
        assertSame(original.last(), result.messages.last())
        coVerify { provider.maxOutputTokens = 8_000 }
        coVerify(exactly = requests.size) { records.insert(any()) }
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any()) }
    }

    @Test
    fun summaryRequestsUseStreamingTransport() = runTest {
        prepare()
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        verify(atLeast = 1) { provider.completeStream(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any()) }
    }

    @Test
    fun truncatedSummarySplitsBlockInsteadOfFailingWholeCompaction() = runTest {
        prepare()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        every { provider.completeStream(any(), any(), any(), any(), any()) } answers {
            val n = calls.incrementAndGet()
            if (n == 1) flowOf(AIStreamChunk.Final(AIResponse("partial", stopReason = "length")))
            else flowOf(AIStreamChunk.Final(AIResponse("segment $n", stopReason = "stop")))
        }
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        assertTrue(calls.get() >= 3)
        val summary = result.messages.filterIsInstance<AgentMessage.AssistantMessage>().first().content
        assertTrue(summary.contains("segment"))
        assertFalse(summary.contains("partial"))
    }

    @Test
    fun mergeFailureFallsBackToConcatenatingEveryBlockSummary() = runTest {
        prepare()
        every { provider.completeStream(any(), any(), any(), any(), any()) } answers {
            val text = (secondArg<List<AgentMessage>>().single() as AgentMessage.UserMessage).content
            if (text.contains("<block-summary index=")) {
                flowOf(AIStreamChunk.Final(AIResponse("broken", stopReason = "length")))
            } else {
                flowOf(AIStreamChunk.Final(AIResponse("block fact", stopReason = "stop")))
            }
        }
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        val summary = result.messages.filterIsInstance<AgentMessage.AssistantMessage>().first().content
        assertTrue(summary.contains("[\u5386\u53f2\u5757 1]"))
        assertTrue(summary.contains("block fact"))
        assertFalse(summary.contains("broken"))
    }

    @Test
    fun codeExtractedFactsSurviveModelSummary() = runTest {
        prepare()
        val original = listOf(
            AgentMessage.UserMessage(id = "old", content = "\u4fee\u6539 ~/workspace/demo/Main.kt \u65f6\u62a5 NullPointerException\uff0c\u53c2\u8003 https://example.com/doc " + "\u6c49".repeat(20_000)),
            AgentMessage.AssistantMessage(id = "a", content = "", toolCalls = listOf(
                ToolCall("c", "Bash", mapOf("command" to kotlinx.serialization.json.JsonPrimitive("./gradlew test --tests Demo"))))),
            AgentMessage.ToolResultMessage(id = "c", toolName = "Bash", result = "HTTP 502 failed"),
            // 工具调用对儿必须落在被压缩的 head 里：尾部原文完整保留，不进摘要附录。
            AgentMessage.UserMessage(id = "later", content = "\u6c49".repeat(20_000)),
            AgentMessage.UserMessage(id = "goal", content = "continue")
        )
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertTrue(result.compacted)
        val summary = result.messages.filterIsInstance<AgentMessage.AssistantMessage>().first().content
        assertTrue(summary.contains("Main.kt"))
        assertTrue(summary.contains("./gradlew test --tests Demo"))
        assertTrue(summary.contains("NullPointerException"))
        assertTrue(summary.contains("https://example.com/doc"))
    }

    @Test
    fun currentUsageTriggersBeforeSending() = runTest {
        prepare()
        val original = history(100)
        assertFalse(compactor.compactIfNeeded(original, provider).compacted)
        verify(exactly = 0) { provider.completeStream(any(), any(), any(), any(), any()) }
        val events = mutableListOf<AgentEvent>()
        compactor.compactIfNeeded(original, provider, currentInputTokens = 99_999, onEvent = { events.add(it) })
        assertTrue(events.any { it is AgentEvent.CompactionStarted })
    }

    @Test
    fun skipsWhenFixedOverheadMakesCompactionUseless() = runTest {
        prepare(30_000)
        // 预算 27k、触发线 90% = 24.3k：系统提示词估算 ~25k，历史再怎么压也降不到触发线以下。
        val original = history()
        val events = mutableListOf<AgentEvent>()
        val result = compactor.compactIfNeeded(original, provider, systemPrompt = "汉".repeat(25_000),
            currentInputTokens = 25_000, onEvent = { events.add(it) })
        assertFalse(result.compacted)
        assertTrue(events.none { it is AgentEvent.CompactionStarted })
        verify(exactly = 0) { provider.completeStream(any(), any(), any(), any(), any()) }
    }

    @Test
    fun invalidResponsesDoNotCommitAndCountFailedCalls() = runTest {
        prepare()
        for (response in listOf(AIResponse(""), AIResponse("partial", stopReason = "length"), AIResponse("blocked", stopReason = "refusal"))) {
            every { provider.completeStream(any(), any(), any(), any(), any()) } answers { flowOf(AIStreamChunk.Final(response)) }
            val original = history()
            val result = compactor.compactIfNeeded(original, provider, force = true)
            assertFalse(result.compacted)
            assertSame(original, result.messages)
        }
        // 空响应与 refusal 在 summarize 内抛出，记为 error；length 走切块自愈，记录保留 success + stopReason=length。
        // 每次真实模型调用（含自愈/重试）都落一条统计记录，条数随内部重试次数变化，
        // 因此只断言「有失败计数」而不断言精确条数；本测试的核心是不提交、原样返回。
        coVerify(atLeast = 2) { records.insert(match { it.status == "error" }) }
        coVerify(atLeast = 2) { records.insert(match { it.status == "success" && it.stopReason == "length" }) }
        coVerify(exactly = 0) { dao.commitCompaction(any(), any(), any(), any(), expectedHistory = any()) }
    }

    @Test
    fun blankLengthTruncationSplitsInsteadOfFailingWholeCompaction() = runTest {
        prepare()
        val blankTruncatedOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        every { provider.completeStream(any(), any(), any(), any(), any()) } answers {
            val response = if (blankTruncatedOnce.getAndSet(false)) {
                AIResponse("", stopReason = "length")
            } else {
                AIResponse("Concise handoff", stopReason = "stop")
            }
            flowOf(AIStreamChunk.Final(response))
        }
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        assertTrue(result.messages.filterIsInstance<AgentMessage.AssistantMessage>().any { it.content.isNotBlank() })
        coVerify(atLeast = 1) { records.insert(match { it.status == "success" && it.stopReason == "length" }) }
        coVerify(exactly = 0) { records.insert(match { it.status == "error" }) }
    }

    @Test
    fun outputLimitIsRaisedToReduceTruncationAndRestored() = runTest {
        prepare()
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        coVerify { provider.maxOutputTokens = 8_000 }
        verify { provider.maxNetworkRetries = any() }
    }

    @Test
    fun blockLimitReturnsOriginalWithoutCommitting() = runTest {
        prepare(2_000)
        val original = history(100_000)
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertFalse(result.compacted)
        assertSame(original, result.messages)
        // 新实现先把全部块切完再调模型：第 33 块在切块阶段就超限，一次模型调用都不会发生。
        verify(exactly = 0) { provider.completeStream(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { dao.commitCompaction(any(), any(), any(), any(), expectedHistory = any()) }
    }

    @Test
    fun missingPersistedAnchorFailsBeforeSummaryCall() = runTest {
        prepare()
        coEvery { dao.getCompactionCandidates("session") } returns emptyList()
        val original = history()
        assertSame(original, compactor.compactIfNeeded(original, provider, sessionId = "session", force = true).messages)
        verify(exactly = 0) { provider.completeStream(any(), any(), any(), any(), any()) }
    }

    @Test
    fun commitUsesHeadIdsAndCompactionTriggerTimestamp() = runTest {
        prepare()
        every { persistence.nextTimestamp() } returnsMany listOf(300L, 301L)
        val expectedHistory = listOf(
            AgentMessageEntity(id = "old", sessionId = "session", role = "USER", content = "history", timestamp = 50),
            AgentMessageEntity(id = "goal", sessionId = "session", role = "USER", content = "goal", timestamp = 100),
            AgentMessageEntity(id = "answer", sessionId = "session", role = "ASSISTANT", content = "done", timestamp = 200)
        )
        coEvery { dao.getCompactionCandidates("session") } returns expectedHistory
        val result = compactor.compactIfNeeded(history(), provider, sessionId = "session", force = true)
        assertTrue(result.compacted)
        coVerify(exactly = 1) {
            dao.commitCompaction(
                sessionId = "session",
                headIds = listOf("old"),
                messages = match { it.map { row -> row.timestamp } == listOf(300L, 301L) },
                summaryId = any(),
                expectedHistory = expectedHistory
            )
        }
        coVerify(exactly = 1) { persistence.invalidateHistory("session") }
    }

    @Test
    fun adjustedEmptyHeadFailsWithoutCallingModel() = runTest {
        prepare()
        val original = listOf(
            AgentMessage.AssistantMessage(id = "assistant", content = "", toolCalls = listOf(ToolCall("call", "read", emptyMap()))),
            AgentMessage.ToolResultMessage(id = "call", toolName = "read", result = "result")
        )
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertFalse(result.compacted)
        assertSame(original, result.messages)
        verify(exactly = 0) { provider.completeStream(any(), any(), any(), any(), any()) }
    }

    @Test
    fun mainSystemBudgetIsIncludedInFinalValidation() = runTest {
        prepare()
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, force = true, systemPrompt = "汉".repeat(20_000))
        assertFalse(result.compacted)
        assertSame(original, result.messages)
    }

    @Test
    fun transactionFailureReturnsOriginal() = runTest {
        prepare()
        val expectedHistory = listOf(
            AgentMessageEntity(id = "old", sessionId = "session", role = "USER", content = "history", timestamp = 50),
            AgentMessageEntity(id = "goal", sessionId = "session", role = "USER", content = "goal", timestamp = 100)
        )
        coEvery { dao.getCompactionCandidates("session") } returns expectedHistory
        coEvery {
            dao.commitCompaction("session", listOf("old"), any(), any(), expectedHistory = expectedHistory)
        } throws IllegalStateException("transaction failed")
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, sessionId = "session", force = true)
        assertFalse(result.compacted)
        assertSame(original, result.messages)
        coVerify(exactly = 1) {
            dao.commitCompaction("session", listOf("old"), any(), any(), expectedHistory = expectedHistory)
        }
        coVerify(exactly = 0) { persistence.invalidateHistory(any()) }
    }

    @Test
    fun cancellationPropagatesAndRecordsFailure() = runTest {
        prepare()
        every { provider.completeStream(any(), any(), any(), any(), any()) } throws CancellationException("cancelled")
        try {
            compactor.compactIfNeeded(history(), provider, force = true)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            // 多块并发时每块各自记一次失败，取消仍然向外传播。
            coVerify(atLeast = 1) { records.insert(match { it.status == "error" }) }
            coVerify { provider.maxOutputTokens = 8_000 }
        }
    }

    @Test
    fun oversizedTailFailsWithoutReplacingHistory() = runTest {
        prepare()
        val original = history() + AgentMessage.UserMessage(id = "huge-tail", content = "汉".repeat(30_000))
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertFalse(result.compacted)
        assertSame(original, result.messages)
    }

    @Test
    fun alignedSummaryReusesMainPrefixAndLowEffort() = runTest {
        prepare(context = 200_000)
        val systems = mutableListOf<String>()
        val efforts = mutableListOf<String?>()
        every { provider.completeStream(capture(systems), any(), any(), captureNullable(efforts), any()) } answers {
            flowOf(AIStreamChunk.Final(AIResponse("Concise handoff", stopReason = "stop")))
        }
        val result = compactor.compactIfNeeded(history(5_000), provider, force = true, systemPrompt = "MAIN_SYSTEM")
        assertTrue(result.compacted)
        assertEquals("MAIN_SYSTEM", systems.first())
        assertEquals("low", efforts.first())
    }

    @Test
    fun alignedSummaryFallsBackToProjectionOnInvalidResponse() = runTest {
        prepare(context = 200_000)
        val systems = mutableListOf<String>()
        every { provider.completeStream(capture(systems), any(), any(), any(), any()) } answers {
            if (firstArg<String>() == "MAIN_SYSTEM") {
                flowOf(AIStreamChunk.Final(AIResponse("continuing task", stopReason = "tool_calls",
                    toolCalls = listOf(ToolCall("c", "Bash", mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls")))))))
            } else {
                flowOf(AIStreamChunk.Final(AIResponse("Concise handoff", stopReason = "stop")))
            }
        }
        val result = compactor.compactIfNeeded(history(5_000), provider, force = true, systemPrompt = "MAIN_SYSTEM")
        assertTrue(result.compacted)
        assertTrue(systems.contains("MAIN_SYSTEM"))
        assertTrue(systems.any { it != "MAIN_SYSTEM" })
    }

    @Test
    fun multiBlockSummariesUseLowEffort() = runTest {
        prepare()
        val efforts = java.util.Collections.synchronizedList(mutableListOf<String?>())
        every { provider.completeStream(any(), any(), any(), captureNullable(efforts), any()) } answers {
            flowOf(AIStreamChunk.Final(AIResponse("Concise handoff", stopReason = "stop")))
        }
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        assertTrue(efforts.size > 2)
        assertTrue(efforts.all { it == "low" })
    }

    @Test
    fun alignedCancellationPropagatesInsteadOfFallingBack() = runTest {
        prepare(context = 200_000)
        every { provider.completeStream(any(), any(), any(), any(), any()) } answers {
            if (firstArg<String>() == "MAIN_SYSTEM") throw CancellationException("cancelled")
            flowOf(AIStreamChunk.Final(AIResponse("Concise handoff", stopReason = "stop")))
        }
        try {
            compactor.compactIfNeeded(history(5_000), provider, force = true, systemPrompt = "MAIN_SYSTEM")
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun alreadyCompactedHistorySkipsSilently() = runTest {
        prepare()
        val original = listOf(
            AgentMessage.UserMessage(id = "marker", content = com.aicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER),
            AgentMessage.AssistantMessage(id = "summary", content = "handoff summary"),
            AgentMessage.UserMessage(id = "recent", content = "汉".repeat(3_000))
        )
        val events = mutableListOf<AgentEvent>()
        val result = compactor.compactIfNeeded(original, provider, currentInputTokens = 99_999, onEvent = { events.add(it) })
        assertFalse(result.compacted)
        assertTrue(events.none { it is AgentEvent.CompactionFailed })
        verify(exactly = 0) { provider.completeStream(any(), any(), any(), any(), any()) }
    }

    @Test
    fun oversizedBlockSummariesSkipMergeCall() = runTest {
        prepare()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        every { provider.completeStream(any(), any(), any(), any(), any()) } answers {
            calls.incrementAndGet()
            flowOf(AIStreamChunk.Final(AIResponse("汉".repeat(5_000), stopReason = "stop")))
        }
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        assertEquals(2, calls.get())
        val summary = result.messages.filterIsInstance<AgentMessage.AssistantMessage>().first().content
        assertTrue(summary.contains("[历史块 1]"))
    }

    @Test
    fun noCompactionSkipsWriteDrainWait() = runTest {
        prepare()
        val tiny = listOf(AgentMessage.UserMessage(id = "u", content = "hi"))
        val result = compactor.compactIfNeeded(tiny, provider)
        assertFalse(result.compacted)
        coVerify(exactly = 0) { persistence.awaitQueued(any()) }
    }

    @Test
    fun compactionDrainsWriteQueueBeforeRoomRead() = runTest {
        prepare(context = 200_000)
        val expectedHistory = listOf(
            AgentMessageEntity(id = "old", sessionId = "session", role = "USER", content = "history", timestamp = 50),
            AgentMessageEntity(id = "goal", sessionId = "session", role = "USER", content = "goal", timestamp = 100),
            AgentMessageEntity(id = "answer", sessionId = "session", role = "ASSISTANT", content = "done", timestamp = 200)
        )
        coEvery { dao.getCompactionCandidates("session") } returns expectedHistory
        val result = compactor.compactIfNeeded(history(), provider, sessionId = "session", force = true)
        assertTrue(result.compacted)
        coVerifyOrder {
            persistence.awaitQueued(any())
            dao.getCompactionCandidates("session")
        }
    }
}
