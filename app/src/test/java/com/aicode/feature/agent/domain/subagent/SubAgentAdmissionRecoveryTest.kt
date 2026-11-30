package com.aicode.feature.agent.domain.subagent

import org.junit.Assert.*
import org.junit.Test

class SubAgentAdmissionRecoveryTest {
    private fun fillStartedSlots(bus: SubAgentEventBus) {
        repeat(16) { index ->
            val id = "old-$index"
            bus.emit(SubAgentEvent(id, "parent", SubAgentEventType.SPAWNED))
            bus.acknowledgeStartup(id)
        }
        assertEquals(16, bus.activeCount)
    }

    @Test fun ordinaryTaskAdmissionReclaimsSlotsWithNoRunner() {
        val bus = SubAgentEventBus()
        fillStartedSlots(bus)
        bus.attachLiveSessions { emptySet() }
        assertTrue(bus.tryReserveSlots(1))
        assertEquals(1, bus.activeCount)
        assertTrue(bus.activeSubSessionIds.value.isEmpty())
    }

    @Test fun notificationTurnCanStartAfterOrphanedPoolWasFull() {
        val bus = SubAgentEventBus()
        fillStartedSlots(bus)
        bus.attachLiveSessions { emptySet() }
        assertTrue(bus.tryActivateSession("new-turn"))
        assertEquals(setOf("new-turn"), bus.activeSubSessionIds.value)
    }

    @Test fun queuedStartsAreNeverMistakenForOrphans() {
        val bus = SubAgentEventBus()
        repeat(16) { bus.emit(SubAgentEvent("queued-$it", "parent", SubAgentEventType.SPAWNED)) }
        bus.attachLiveSessions { emptySet() }
        assertFalse(bus.tryReserveSlots(1))
        assertEquals(16, bus.activeCount)
    }

    @Test fun runningAndNotificationStartingSessionsRemainReserved() {
        val bus = SubAgentEventBus()
        fillStartedSlots(bus)
        bus.attachLiveSessions { setOf("old-0", "old-1") }
        assertTrue(bus.tryReserveSlots(14))
        assertEquals(setOf("old-0", "old-1"), bus.activeSubSessionIds.value)
        assertEquals(16, bus.activeCount)
    }

    @Test fun anonymousBatchReservationsAreNotPruned() {
        val bus = SubAgentEventBus()
        assertTrue(bus.tryReserveSlots(16))
        bus.attachLiveSessions { emptySet() }
        assertFalse(bus.tryReserveSlots(1))
        assertEquals(16, bus.activeCount)
    }
}
