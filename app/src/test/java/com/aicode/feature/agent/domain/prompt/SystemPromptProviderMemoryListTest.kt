package com.aicode.feature.agent.domain.prompt

import android.content.Context
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.memory.Memory
import com.aicode.feature.agent.domain.memory.MemoryRepository
import com.aicode.feature.agent.domain.memory.MemoryScope
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.skill.SkillRepository
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 记忆清单注入上限：未超限保持原格式，超限只列最近修改的条目并给出未列出条数与 `memory` 工具入口。
 */
class SystemPromptProviderMemoryListTest {

    private lateinit var root: File
    private lateinit var workspace: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("prompt-memory-test").toFile()
        workspace = File(root, "ws").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun providerFor(memories: List<Memory>): SystemPromptProvider {
        val context = mockk<Context>()
        val skillRepository = mockk<SkillRepository>()
        every { skillRepository.listSkills() } returns emptyList()
        val memoryRepository = mockk<MemoryRepository>()
        every { memoryRepository.listMemories(any()) } returns memories
        val promptCatalog = mockk<PromptFragmentCatalog>()
        every { promptCatalog.renderStatic(any()) } returns "## 记忆\n{{AICODE_MEMORY_PROJECT}}"
        val containerInstaller = mockk<ContainerInstaller>()
        every { containerInstaller.aicodeDir } returns File(root, "aicode").apply { mkdirs() }
        val agentDefinitionRepository = mockk<AgentDefinitionRepository>()
        every { agentDefinitionRepository.definitionsVersion } returns 0L
        every { agentDefinitionRepository.listEnabled() } returns emptyList()
        val executionModeHolder = mockk<ExecutionModeHolder>()
        val backend = mockk<ExecutionBackend>()
        every { backend.environmentDescription() } returns "本地容器"
        every { backend.environmentCacheKey() } returns "local"
        every { executionModeHolder.currentBackend() } returns backend
        return SystemPromptProvider(
            context,
            skillRepository,
            memoryRepository,
            promptCatalog,
            containerInstaller,
            agentDefinitionRepository,
            executionModeHolder
        )
    }

    private fun context(): AgentContext = AgentContext(
        currentFile = null,
        selectedCode = null,
        projectRoot = workspace.absolutePath,
        language = null
    )

    @Test
    fun listWithinBudgetKeepsLegacyFormat() {
        val memories = listOf(
            Memory("alpha", "第一件事", MemoryScope.PROJECT, null, ""),
            Memory("beta", "第二件事", MemoryScope.PROJECT, null, "")
        )
        val prompt = providerFor(memories).build(context())
        assertTrue(prompt.contains("- alpha: 第一件事\n- beta: 第二件事"))
        assertFalse(prompt.contains("条记忆未列出"))
    }

    @Test
    fun oversizedListKeepsNewestEntriesWithinBudget() {
        val dir = File(root, "memories").apply { mkdirs() }
        val memories = (0 until 200).map { i ->
            val file = File(dir, "m%03d.md".format(i)).apply { writeText("body") }
            file.setLastModified(1_000_000L + i * 1_000L)
            Memory("m%03d".format(i), "描述".repeat(30), MemoryScope.PROJECT, file, "")
        }
        val prompt = providerFor(memories).build(context())
        val section = prompt.substringAfter("## 记忆\n").trim()
        val lines = section.lines()
        val footer = lines.last()
        val listed = lines.dropLast(1)

        assertTrue(footer.contains("条记忆未列出"))
        assertTrue(footer.contains("memory 工具 action=list"))
        assertTrue(listed.isNotEmpty() && listed.size < 200)
        assertTrue(listed.sumOf { it.length } + listed.size - 1 <= 8_000)
        assertTrue(listed.any { it.startsWith("- m199:") })
        assertFalse(listed.any { it.startsWith("- m000:") })
        assertEquals(200 - listed.size, footer.substringAfter("另有 ").substringBefore(" 条").toInt())
    }
}
