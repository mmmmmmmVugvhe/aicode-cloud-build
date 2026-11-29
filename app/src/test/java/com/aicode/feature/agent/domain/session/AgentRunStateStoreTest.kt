package com.aicode.feature.agent.domain.session

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunStateStoreTest {
    @Test
    fun startedAndFinishedUpdateSnapshot() {
        val store = AgentRunStateStore()
        store.started("session-1")
        val running = store.snapshot("session-1")
        assertNotNull(running)
        assertTrue(running!!.running)
        assertEquals("running", running.status)
        store.finished("session-1", "success", null)
        val idle = store.snapshot("session-1")
        assertFalse(idle!!.running)
        assertEquals("success", idle.status)
    }

    @Test
    fun awaitIdleReturnsFinishedSnapshot() = runTest {
        val store = AgentRunStateStore()
        store.started("session-1")
        store.finished("session-1", "error", "boom")
        val snapshot = store.awaitIdle("session-1", 1_000)
        assertEquals("error", snapshot?.status)
        assertEquals("boom", snapshot?.error)
    }

    @Test
    fun awaitIdleReturnsNullForUnknownSession() = runTest {
        assertNull(AgentRunStateStore().awaitIdle("missing", 1_000))
    }

    @Test fun startingANewTurnClearsPreviousFailure() {
        val store = AgentRunStateStore()
        store.started("child")
        store.finished("child", "error", "old failure")
        store.started("child")
        val snapshot = store.snapshot("child")!!
        assertEquals(true, snapshot.running)
        assertEquals("running", snapshot.status)
        assertEquals(null, snapshot.error)
        assertEquals(null, snapshot.finishedAt)
    }

    @Test fun parallelStartsDoNotLoseOtherSessions() {
        val store = AgentRunStateStore()
        parallelSessions { id -> store.started(id) }
        assertEquals(64, store.states.value.size)
        assertEquals(64, store.states.value.values.count { it.running })
    }

    @Test fun parallelFinishesPreserveAllTerminalResults() {
        val store = AgentRunStateStore()
        (0 until 64).forEach { store.started("child-$it") }
        parallelSessions { id -> store.finished(id, "error", "failure-$id") }
        assertEquals(64, store.states.value.size)
        store.states.value.values.forEach {
            assertEquals(false, it.running)
            assertEquals("error", it.status)
            assertEquals("failure-${it.sessionId}", it.error)
            assertNotNull(it.startedAt)
            assertNotNull(it.finishedAt)
        }
    }

    private fun parallelSessions(action: (String) -> Unit) {
        val executor = Executors.newFixedThreadPool(8)
        try {
            val futures = (0 until 64).map { index ->
                executor.submit { repeat(10) { action("child-$index") } }
            }
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }
}
