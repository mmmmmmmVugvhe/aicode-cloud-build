package com.aicode.feature.agent.domain.notification

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentNotificationStartGateTest {
    @Test
    fun simultaneousSignalsScheduleOneTurnUntilItsJobIsRegistered() {
        val gate = AgentNotificationStartGate()
        val start = CountDownLatch(1)
        val done = CountDownLatch(32)
        val scheduled = AtomicInteger()
        repeat(32) {
            Thread {
                try {
                    start.await()
                    if (gate.tryAcquire("coordinator")) scheduled.incrementAndGet()
                } finally { done.countDown() }
            }.apply { isDaemon = true }.start()
        }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(1, scheduled.get())
        assertFalse(gate.tryAcquire("coordinator"))
        gate.release("coordinator")
        assertTrue(gate.tryAcquire("coordinator"))
    }

    @Test
    fun independentTeamsDoNotBlockEachOthersNotificationStarts() {
        val gate = AgentNotificationStartGate()
        assertTrue(gate.tryAcquire("team-one"))
        assertTrue(gate.tryAcquire("team-two"))
        gate.release("team-one")
        assertTrue(gate.tryAcquire("team-one"))
        assertFalse(gate.tryAcquire("team-two"))
    }

    @Test
    fun cancelledSchedulingReleasesItsSessionReservation() = runTest {
        val gate = AgentNotificationStartGate()
        val suspended = CompletableDeferred<Unit>()
        assertTrue(gate.tryAcquire("coordinator"))
        val scheduled = launch(start = CoroutineStart.UNDISPATCHED) {
            try { suspended.await() }
            finally { gate.release("coordinator") }
        }
        assertFalse(gate.tryAcquire("coordinator"))
        scheduled.cancelAndJoin()
        assertTrue(gate.tryAcquire("coordinator"))
    }
}
