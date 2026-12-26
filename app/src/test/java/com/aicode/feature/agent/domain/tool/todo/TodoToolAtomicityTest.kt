package com.aicode.feature.agent.domain.tool.todo

import com.aicode.feature.agent.data.local.dao.TodoItemDao
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.ToolResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.addJsonObject
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TodoToolAtomicityTest {

    private fun argsOf(subject: String) = mapOf<String, kotlinx.serialization.json.JsonElement>(
        "items" to buildJsonArray {
            addJsonObject {
                put("subject", subject)
            }
        }
    )

    private fun contextFor(sid: String) = AgentContext(null, null, "/workspace", null, sessionId = sid)

    @Test
    fun replaceTodos_usesSingleTransactionalDaoMethod() = runBlocking {
        val dao = mockk<TodoItemDao>(relaxed = true)
        coEvery { dao.getBySessionOnce(any()) } returns emptyList()
        val tool = TodoTool(dao)

        val result = tool.executeWithContext(argsOf("写测试"), contextFor("s1"))

        coVerify(exactly = 1) { dao.replaceBySession("s1", any()) }
        coVerify(exactly = 0) { dao.deleteBySession(any()) }
        coVerify(exactly = 0) { dao.upsertAll(any()) }
        assertTrue(result is ToolResult.Success)
    }

    @Test
    fun executeWithContext_propagatesCancellationException() = runBlocking {
        val dao = mockk<TodoItemDao>(relaxed = true)
        coEvery { dao.getBySessionOnce(any()) } returns emptyList()
        coEvery { dao.replaceBySession(any(), any()) } throws CancellationException("cancelled")
        val tool = TodoTool(dao)

        try {
            tool.executeWithContext(argsOf("写测试"), contextFor("s1"))
            fail("CancellationException 不应被吞成 ToolResult.Error")
        } catch (e: CancellationException) {
            // expected
        }
    }
}
