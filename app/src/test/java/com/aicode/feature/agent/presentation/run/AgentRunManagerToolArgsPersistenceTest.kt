package com.aicode.feature.agent.presentation.run

import android.content.Context
import android.os.PowerManager
import com.aicode.R
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.dao.CallSummary
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.checkpoint.CheckpointManager
import com.aicode.feature.agent.domain.command.CompressCommandHandler
import com.aicode.feature.agent.domain.command.GoalCommandHandler
import com.aicode.feature.agent.domain.command.InitCommandHandler
import com.aicode.feature.agent.domain.command.SlashCommandRegistry
import com.aicode.feature.agent.domain.command.UsageCommandHandler
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.model.AgentMode
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.session.AgentChatRequestBus
import com.aicode.feature.agent.domain.session.AgentRunStateStore
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.skill.SkillRepository
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.agent.domain.subagent.SubAgentEventBus
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.mode.PlanApprovalManager
import com.aicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.domain.workflow.AgentWorkflow
import com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.aicode.feature.agent.presentation.MessageRole
import com.aicode.feature.agent.presentation.notification.AgentApprovalNotificationManager
import com.aicode.feature.agent.presentation.notification.AgentLiveNotificationManager
import com.aicode.feature.settings.data.repository.AgentSoundSettingsRepository
import com.aicode.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.KeepaliveSettingsRepository
import com.aicode.feature.settings.data.repository.LiveNotificationSettingsRepository
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.settings.domain.service.ModelCostCalculator
import com.aicode.feature.terminal.domain.TerminalSessionManager
import com.aicode.feature.terminal.domain.TerminalSessionProvider
import io.mockk.every
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 正常工具完成事件 [AgentEvent.ToolCallFinished] 不带 argsPreview（默认 null），
 * 落库 REPLACE 时必须保留 ToolCallStarted 阶段缓存的参数，不能把 toolArgs 覆盖为 NULL。
 */
class AgentRunManagerToolArgsPersistenceTest {

    private val agentWorkflow = mockk<AgentWorkflow>(relaxed = true)
    private val workflowRegistry = AgentWorkflowRegistry(agentWorkflow)
    private val toolRegistry = mockk<ToolRegistry>(relaxed = true)
    private val agentMessageDao = mockk<AgentMessageDao>(relaxed = true)
    private val chatSessionDao = mockk<ChatSessionDao>(relaxed = true)
    private val llmCallRecordDao = mockk<LlmCallRecordDao>(relaxed = true)
    private val aiProviderRepository = mockk<AIProviderRepository>(relaxed = true)
    private val modelCostCalculator = mockk<ModelCostCalculator>(relaxed = true)
    private val toolPermissionManager = mockk<ToolPermissionManager>(relaxed = true)
    private val askUserQuestionManager = mockk<AskUserQuestionManager>(relaxed = true)
    private val containerEngine = mockk<LinuxContainerEngine>(relaxed = true)
    private val sessionUseCase = mockk<SessionUseCase>(relaxed = true)
    private val messagePersistenceUseCase = mockk<MessagePersistenceUseCase>(relaxed = true)
    private val checkpointManager = mockk<CheckpointManager>(relaxed = true)
    private val skillRepository = mockk<SkillRepository>(relaxed = true)
    private val systemPromptProvider = mockk<SystemPromptProvider>(relaxed = true)
    private val defaultModelSettingsRepository = mockk<DefaultModelSettingsRepository>(relaxed = true)
    private val agentChatRequestBus = mockk<AgentChatRequestBus>(relaxed = true)
    private val agentRunStateStore = mockk<AgentRunStateStore>(relaxed = true)
    private val planApprovalManager = mockk<PlanApprovalManager>(relaxed = true)
    private val terminalSessionManager = mockk<TerminalSessionManager>(relaxed = true)
    private val terminalSessionProvider = mockk<TerminalSessionProvider>(relaxed = true)
    private val agentSoundSettings = mockk<AgentSoundSettingsRepository>(relaxed = true)
    private val generalSettingsRepository = mockk<GeneralSettingsRepository>(relaxed = true)
    private val keepaliveSettings = mockk<KeepaliveSettingsRepository>(relaxed = true)
    private val liveNotificationSettings = mockk<LiveNotificationSettingsRepository>(relaxed = true)
    private val agentLiveNotificationManager = mockk<AgentLiveNotificationManager>(relaxed = true)
    private val approvalNotificationSettings = mockk<ApprovalNotificationSettingsRepository>(relaxed = true)
    private val agentApprovalNotificationManager = mockk<AgentApprovalNotificationManager>(relaxed = true)
    private val subAgentEventBus = mockk<SubAgentEventBus>(relaxed = true)
    private val agentNotificationCenter = mockk<AgentNotificationCenter>(relaxed = true)
    private val agentDefinitionRepository = mockk<AgentDefinitionRepository>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private val powerManager = mockk<PowerManager>(relaxed = true)
    private val wakeLock = mockk<PowerManager.WakeLock>(relaxed = true)

    private lateinit var manager: AgentRunManager

    private val sessionId = "session-1"
    private val workspace = "/root/workspace"

    @Before
    fun setUp() {
        every { context.getSystemService(Context.POWER_SERVICE) } returns powerManager
        every { powerManager.newWakeLock(any(), any()) } returns wakeLock
        every { skillRepository.listSkills() } returns emptyList()
        every { toolRegistry.getAvailableTools() } returns emptyList()
        coEvery { defaultModelSettingsRepository.getDefaultProviderId() } returns "p1"
        coEvery { defaultModelSettingsRepository.getDefaultModel() } returns "m1"
        every { llmCallRecordDao.getSummary(any()) } returns flowOf(
            CallSummary(0, 0, 0, 0, 0, 0, null, null, 0)
        )
        every { llmCallRecordDao.getModelProviderCostStats(any()) } returns flowOf(emptyList())
        every { aiProviderRepository.getAllProviders() } returns flowOf(emptyList())
        every { agentNotificationCenter.peek(any()) } returns emptyList()
        coEvery { sessionUseCase.getSessionById(sessionId) } returns ChatSessionEntity(
            id = sessionId,
            title = "测试会话",
            workspacePath = workspace,
            createdAt = 1L,
            updatedAt = 1L,
            providerId = "p1",
            model = "m1",
            mode = AgentMode.BUILD.name
        )
        coEvery { messagePersistenceUseCase.buildHistory(any(), any()) } returns emptyList()

        val slashCommandRegistry = SlashCommandRegistry(
            actionHandlers = setOf(
                CompressCommandHandler(),
                UsageCommandHandler(),
                InitCommandHandler(systemPromptProvider),
                GoalCommandHandler()
            ),
            skillRepository = skillRepository,
            context = context
        )
        runBlocking { slashCommandRegistry.refresh() }

        manager = AgentRunManager(
            teamSandboxManager = mockk(relaxed = true),
            workflowRegistry = workflowRegistry,
            toolRegistry = toolRegistry,
            agentMessageDao = agentMessageDao,
            chatSessionDao = chatSessionDao,
            llmCallRecordDao = llmCallRecordDao,
            aiProviderRepository = aiProviderRepository,
            modelCostCalculator = modelCostCalculator,
            toolPermissionManager = toolPermissionManager,
            askUserQuestionManager = askUserQuestionManager,
            containerEngine = containerEngine,
            executionBackendRegistry = mockk<com.aicode.feature.agent.domain.container.ExecutionBackendRegistry>(relaxed = true),
            sessionUseCase = sessionUseCase,
            messagePersistenceUseCase = messagePersistenceUseCase,
            checkpointManager = checkpointManager,
            slashCommandRegistry = slashCommandRegistry,
            defaultModelSettingsRepository = defaultModelSettingsRepository,
            agentChatRequestBus = agentChatRequestBus,
            agentRunStateStore = agentRunStateStore,
            planApprovalManager = planApprovalManager,
            terminalSessionManager = terminalSessionManager,
            terminalSessionProvider = terminalSessionProvider,
            agentSoundSettings = agentSoundSettings,
            generalSettingsRepository = generalSettingsRepository,
            keepaliveSettings = keepaliveSettings,
            liveNotificationSettings = liveNotificationSettings,
            agentLiveNotificationManager = agentLiveNotificationManager,
            approvalNotificationSettings = approvalNotificationSettings,
            agentApprovalNotificationManager = agentApprovalNotificationManager,
            subAgentEventBus = subAgentEventBus,
            agentNotificationCenter = agentNotificationCenter,
            agentDefinitionRepository = agentDefinitionRepository,
            context = context
        )
    }

    @Test
    fun toolCallFinished_withoutArgsPreview_preservesStartedArgsInEnqueue() {
        val argsJson = """{"path":"/tmp/a.txt"}"""
        val resultJson = """{"text":"ok"}"""
        every { agentWorkflow.executeEvents(any(), any(), any()) } returns flowOf(
            AgentEvent.ToolCallStarted("call-1", "readFile", argsJson),
            AgentEvent.ToolCallFinished("call-1", "readFile", resultJson, false)
        )
        every {
            messagePersistenceUseCase.enqueue(
                any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        } returns Job()

        manager.enqueueAgentRequest(
            request = "read a file",
            projectRoot = workspace,
            targetSessionId = sessionId
        )

        verify(timeout = 3000) {
            messagePersistenceUseCase.enqueue(
                eq(sessionId),
                eq(MessageRole.TOOL),
                eq(resultJson),
                eq("tool_call-1"),
                any(),
                eq("call-1"),
                eq("readFile"),
                eq(argsJson),
                eq(false),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    @Test
    fun stopAgentSession_cancelsRunningSlashCommand() {
        val gate = CompletableDeferred<Unit>()
        coEvery {
            agentWorkflow.compactSession(
                any<com.aicode.feature.agent.domain.model.AgentContext>(),
                any<suspend (com.aicode.feature.agent.domain.workflow.AgentEvent) -> Unit>()
            )
        } coAnswers {
            gate.await()
            true
        }

        manager.compactSession(sessionId)

        coVerify(timeout = 2000) {
            agentWorkflow.compactSession(
                any<com.aicode.feature.agent.domain.model.AgentContext>(),
                any<suspend (com.aicode.feature.agent.domain.workflow.AgentEvent) -> Unit>()
            )
        }
        assertTrue(sessionId in manager.runningCommandSessions.value)

        manager.stopAgentSession(sessionId)

        assertFalse(sessionId in manager.runningCommandSessions.value)
        gate.complete(Unit)
    }
}
