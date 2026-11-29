package com.aicode.feature.agent.domain.tool.subagent

import com.aicode.feature.agent.domain.session.AgentRunSnapshot
import com.aicode.feature.agent.domain.session.AgentRunStateStore
import org.junit.Assert.assertEquals
import org.junit.Test

class SubagentRunStateTest {
    @Test fun failureIsNotCompletion() {
        assertEquals("failed", SubagentRunState.resolve(false, ended("error")))
    }

    @Test fun cancellationIsNotCompletion() {
        assertEquals("stopped", SubagentRunState.resolve(false, ended("cancelled")))
    }

    @Test fun onlySuccessfulTerminalRunIsCompleted() {
        assertEquals("completed", SubagentRunState.resolve(false, ended("success")))
    }

    @Test fun missingSnapshotIsUnknown() {
        assertEquals("unknown", SubagentRunState.resolve(false, null))
    }

    @Test fun unrecognisedTerminalStateIsNotSuccess() {
        assertEquals("unknown", SubagentRunState.resolve(false, ended("unexpected")))
    }

    @Test fun pendingSpawnIsRunningEvenBeforeSnapshotExists() {
        assertEquals("running", SubagentRunState.resolve(true, null))
    }

    @Test fun manualResumeIsRunningWithoutBusActiveFlag() {
        assertEquals("running", SubagentRunState.resolve(false, AgentRunSnapshot("child", true, "running")))
    }

    @Test fun explicitContinuationStartsANewTurnAfterFailure() {
        val store = AgentRunStateStore()
        store.started("child")
        store.finished("child", "error", "unsupported model")
        assertEquals("failed", SubagentRunState.resolve(false, store.snapshot("child")))
        store.started("child")
        assertEquals("running", SubagentRunState.resolve(false, store.snapshot("child")))
        store.finished("child", "success", null)
        assertEquals("completed", SubagentRunState.resolve(false, store.snapshot("child")))
    }

    private fun ended(status: String) = AgentRunSnapshot("child", false, status)
}
