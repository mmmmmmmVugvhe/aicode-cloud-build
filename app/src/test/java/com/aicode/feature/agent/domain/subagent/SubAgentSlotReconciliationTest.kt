package com.aicode.feature.agent.domain.subagent

import org.junit.Assert.*
import org.junit.Test

class SubAgentSlotReconciliationTest {
    @Test fun anonymousReservationReleaseWakesCapacityObservers() {
        val bus = SubAgentEventBus()
        assertTrue(bus.tryReserveSlots(16))
        val before = bus.slotRevision.value
        bus.releaseSlots(1)
        assertEquals(15, bus.activeCount)
        assertTrue(bus.slotRevision.value > before)
    }

    @Test fun queuedStartsAreProtectedButAcknowledgedOrphansAreReclaimed() {
        val bus = SubAgentEventBus()
        repeat(16) { bus.emit(SubAgentEvent("s$it", "parent", SubAgentEventType.SPAWNED)) }
        assertTrue(bus.pruneOrphanedSessions(emptySet()).isEmpty())
        assertTrue(bus.isFull)
        bus.acknowledgeStartup("s0")
        assertEquals(setOf("s0"), bus.pruneOrphanedSessions(emptySet()))
        assertEquals(15, bus.activeCount)
        assertTrue(bus.tryReserveSlots(1))
    }

    @Test fun liveRunnersAndAnonymousReservationsAreNotDiscarded() {
        val bus = SubAgentEventBus()
        bus.emit(SubAgentEvent("live", "parent", SubAgentEventType.SPAWNED))
        bus.acknowledgeStartup("live")
        assertTrue(bus.tryReserveSlots(15))
        assertTrue(bus.pruneOrphanedSessions(setOf("live")).isEmpty())
        assertTrue(bus.isFull)
        assertFalse(bus.tryReserveSlots(1))
    }

    @Test fun terminalReleaseIsIdempotentAndDoesNotConsumeAnotherReservation() {
        val bus = SubAgentEventBus()
        assertTrue(bus.tryReserveSlots(16))
        bus.emit(SubAgentEvent("child", "parent", SubAgentEventType.SPAWNED))
        assertTrue(bus.release("child"))
        val after = bus.slotRevision.value
        assertFalse(bus.release("child"))
        bus.emit(SubAgentEvent("child", "parent", SubAgentEventType.COMPLETED))
        assertEquals(after, bus.slotRevision.value)
        assertEquals(15, bus.activeCount)
    }
}
