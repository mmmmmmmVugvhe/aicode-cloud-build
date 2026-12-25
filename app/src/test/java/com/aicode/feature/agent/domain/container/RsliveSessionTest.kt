package com.aicode.feature.agent.domain.container

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RsliveSessionTest {
    @Test
    fun lateStartupFailureIsReportedInsteadOfStartingAnotherScan() = runTest {
        val process = mockk<Process>()
        every { process.isAlive } returns false
        val session = LinuxContainerEngine.RsliveSession("workspace", process)
        assertNull(withTimeoutOrNull(1500L) { session.ready.await() })
        assertTrue(session.shouldAwait("workspace"))
        session.ready.completeExceptionally(IllegalStateException("startup diagnostic"))
        assertTrue(session.shouldAwait("workspace"))
        assertFalse(session.shouldAwait("another"))
        assertEquals("startup diagnostic", runCatching { session.ready.await() }.exceptionOrNull()?.message)
    }

    @Test
    fun readySessionRequiresLiveProcessAndSameWorkspace() {
        val process = mockk<Process>()
        every { process.isAlive } returns true
        val session = LinuxContainerEngine.RsliveSession("workspace", process)
        session.ready.complete(Unit)
        assertTrue(session.shouldAwait("workspace"))
        assertFalse(session.shouldAwait("another"))
        every { process.isAlive } returns false
        assertFalse(session.shouldAwait("workspace"))
    }
}
