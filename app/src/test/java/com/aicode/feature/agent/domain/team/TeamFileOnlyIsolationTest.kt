package com.aicode.feature.agent.domain.team

import com.aicode.feature.agent.domain.tool.AgentTool
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class TeamFileOnlyIsolationTest {
    @Test fun shellAndPluginExecutionAreUnavailableInCrossProjectFileOnlyTasks() = runTest {
        val owner = TeamRuntimeStartTest()
        val f = TeamRuntimeStartTest.Fixture()
        val run = f.runtime.start(owner.context(), "goal", listOf(owner.modules().first().copy(fileToolsOnly = true)))
        val workerContext = owner.context(run.tasks.single().activeSessionId!!)
        for (name in listOf("Bash", "terminal", "Shizuku", "plugin__execute", "task")) {
            val tool = mockk<AgentTool>()
            every { tool.name } returns name
            assertNotNull(name, f.runtime.denial(tool, emptyMap(), workerContext))
        }
        val tool = mockk<AgentTool>()
        every { tool.name } returns "writeFile"
        assertNotNull(f.runtime.denial(tool, mapOf("path" to JsonPrimitive("/workspace/outside.txt")), workerContext))
        assertNull(f.runtime.denial(tool, mapOf("path" to JsonPrimitive("/workspace/project/src/module-1/changed.kt")), workerContext))
    }

    @Test fun nonTeamSessionKeepsOrdinaryDelegationWhileTeamRuns() = runTest {
        val owner = TeamRuntimeStartTest()
        val f = TeamRuntimeStartTest.Fixture()
        f.runtime.start(owner.context(), "goal", listOf(owner.modules().first()))
        val ordinary = "ordinary-session"
        f.storedSessions[ordinary] = f.storedSessions.getValue(TeamRuntimeStartTest.ROOT).copy(
            id = ordinary,
            parentId = null,
            subagentType = null
        )
        val ordinaryContext = owner.context(ordinary)

        val task = mockk<AgentTool>()
        every { task.name } returns "task"
        assertNull(f.runtime.denial(task, emptyMap(), ordinaryContext))

        val write = mockk<AgentTool>()
        every { write.name } returns "writeFile"
        assertNull(f.runtime.denial(write, emptyMap(), ordinaryContext))
        f.run {
            records.value.single().dispatchedSessionIds.forEach { bus.release(it) }
        }
    }

    @Test fun mixedPairedGroupRetainsWorkspaceIsolation() {
        val tasks = (1..4).map { i ->
            TeamTask("module-$i", "Module $i", "edit", writePaths = listOf("module-$i"), fileToolsOnly = i != 2)
        }
        val grouped = TeamTaskGrouping.prepare(tasks, TeamDispatchMode.PAIRED_TWO)
        assertFalse(grouped.first().fileToolsOnly)
        assertTrue(grouped.last().fileToolsOnly)
    }
}
