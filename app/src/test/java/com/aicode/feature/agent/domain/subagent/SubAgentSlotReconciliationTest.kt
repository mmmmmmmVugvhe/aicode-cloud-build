package com.aicode.feature.agent.domain.subagent

import org.junit.Assert.*
import org.junit.Test

class SubAgentSlotReconciliationTest {
    private fun spawn(bus: SubAgentEventBus, id: String, parentId: String = "parent") = bus.emit(
        SubAgentEvent(subSessionId = id, parentSessionId = parentId, type = SubAgentEventType.SPAWNED)
    )

    @Test fun anonymousReservationReleaseWakesCapacityObservers() {
        val bus = SubAgentEventBus()
        assertTrue(bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
        val before = bus.slotRevision.value
        bus.releaseSlots(1)
        assertEquals(SubAgentEventBus.MAX_RUNNING - 1, bus.activeCount)
        assertTrue(bus.slotRevision.value > before)
    }

    @Test fun queuedStartsAreProtectedButAcknowledgedOrphansAreReclaimed() {
        val bus = SubAgentEventBus()
        repeat(SubAgentEventBus.MAX_RUNNING) { spawn(bus, "s$it") }
        assertTrue(bus.pruneOrphanedSessions(emptySet()).isEmpty())
        assertTrue(bus.isFull)
        bus.acknowledgeStartup("s0")
        assertEquals(setOf("s0"), bus.pruneOrphanedSessions(emptySet()))
        assertEquals(SubAgentEventBus.MAX_RUNNING - 1, bus.activeCount)
        assertTrue(bus.tryReserveSlots(1))
    }

    @Test fun liveRunnersAndAnonymousReservationsAreNotDiscarded() {
        val bus = SubAgentEventBus()
        spawn(bus, "live")
        bus.acknowledgeStartup("live")
        assertTrue(bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING - 1))
        assertTrue(bus.pruneOrphanedSessions(setOf("live")).isEmpty())
        assertTrue(bus.isFull)
        assertFalse(bus.tryReserveSlots(1))
    }

    @Test fun terminalReleaseIsIdempotentAndDoesNotConsumeAnotherReservation() {
        val bus = SubAgentEventBus()
        assertTrue(bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
        spawn(bus, "child")
        assertTrue(bus.release("child"))
        val after = bus.slotRevision.value
        assertFalse(bus.release("child"))
        bus.emit(
            SubAgentEvent(
                subSessionId = "child",
                parentSessionId = "parent",
                type = SubAgentEventType.COMPLETED
            )
        )
        assertEquals(after, bus.slotRevision.value)
        assertEquals(SubAgentEventBus.MAX_RUNNING - 1, bus.activeCount)
    }
}
