package com.aicode.feature.agent.domain.subagent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SubAgentEventConsumerTest {
    @Test fun failedStartupReleasesItsSlotAndTheNextQueuedEventStillRuns() = runTest {
        val bus = SubAgentEventBus()
        val handled = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val consumer = SubAgentEventConsumer(bus, handle = { event ->
            if (event.subSessionId == "broken") error("database unavailable")
            handled += event.subSessionId
            bus.acknowledgeStartup(event.subSessionId)
        }, onFailure = { event, error ->
            failed += "${event.subSessionId}:${error.message}"
        }, onRecoveryFailure = { _, _ -> fail("Recovery should succeed") })
        bus.emit(SubAgentEvent(subSessionId = "broken", parentSessionId = "parent", type = SubAgentEventType.SPAWNED))
        bus.emit(SubAgentEvent(subSessionId = "healthy", parentSessionId = "parent", type = SubAgentEventType.SPAWNED))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { consumer.run() }
        runCurrent()
        assertEquals(listOf("healthy"), handled)
        assertEquals(listOf("broken:database unavailable"), failed)
        assertEquals(setOf("healthy"), bus.activeSubSessionIds.value)
        assertTrue(bus.pruneOrphanedSessions(emptySet()).contains("healthy"))
    }

    @Test fun aFailingRecoveryDoesNotKillTheEventConsumer() = runTest {
        val bus = SubAgentEventBus()
        val handled = mutableListOf<String>()
        var recoveryFailures = 0
        val consumer = SubAgentEventConsumer(bus, handle = { event ->
            if (event.subSessionId == "broken") error("first failure")
            handled += event.subSessionId
        }, onFailure = { _, _ -> error("recovery database also failed") },
            onRecoveryFailure = { _, error ->
                assertEquals("recovery database also failed", error.message)
                recoveryFailures++
            })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { consumer.run() }
        bus.emit(SubAgentEvent(subSessionId = "broken", parentSessionId = "parent", type = SubAgentEventType.SPAWNED))
        bus.emit(SubAgentEvent(subSessionId = "healthy", parentSessionId = "parent", type = SubAgentEventType.SPAWNED))
        runCurrent()
        assertEquals(listOf("healthy"), handled)
        assertEquals(1, recoveryFailures)
        assertFalse("broken" in bus.activeSubSessionIds.value)
    }

    @Test fun cancellationIsNotConvertedIntoAStartupFailure() = runTest {
        val bus = SubAgentEventBus()
        var failures = 0
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            SubAgentEventConsumer(bus,
                handle = { throw CancellationException("shutdown") },
                onFailure = { _, _ -> failures++ }, onRecoveryFailure = { _, _ -> failures++ }).run()
        }
        bus.emit(SubAgentEvent(subSessionId = "child", parentSessionId = "parent", type = SubAgentEventType.SPAWNED))
        runCurrent()
        assertTrue(job.isCancelled)
        assertEquals(0, failures)
        assertEquals(0, bus.activeCount)
    }
}
