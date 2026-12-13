package com.aicode.feature.agent.domain.subagent

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 活跃子代理集合的维护语义：并发槽位靠它计数，只要有一条路径忘了交回槽位，
 * 用户就会在没有任何子代理运行时被告知「已达上限」，直到进程重启。
 */
class SubAgentEventBusTest {

    @Test
    fun eventsAreQueuedBeforeCollectorStartsWithoutDroppingLifecycleMessages() = runBlocking {
        val bus = SubAgentEventBus()
        repeat(512) { index ->
            bus.emit(
                SubAgentEvent(
                    subSessionId = "sub",
                    parentSessionId = "parent",
                    type = SubAgentEventType.PROGRESS,
                    detail = index.toString()
                )
            )
        }
        val received = withTimeout(2000) { bus.events.take(512).toList() }
        assertEquals((0 until 512).map(Int::toString), received.map { it.detail })
    }

    private fun spawn(bus: SubAgentEventBus, id: String, parentId: String = "parent") = bus.emit(
        SubAgentEvent(subSessionId = id, parentSessionId = parentId, type = SubAgentEventType.SPAWNED)
    )

    @Test
    fun globalRunningLimit_isThirty() {
        assertEquals(30, SubAgentEventBus.MAX_RUNNING)
    }

    @Test
    fun notificationContinuationRestoresItsReleasedSlotExactlyOnce() {
        val bus = SubAgentEventBus()
        spawn(bus, "coordinator")
        bus.release("coordinator")

        assertTrue(bus.tryActivateSession("coordinator"))
        assertTrue(bus.tryActivateSession("coordinator"))
        assertEquals(setOf("coordinator"), bus.activeSubSessionIds.value)
        assertEquals(1, bus.activeCount)
    }

    @Test
    fun activeContinuationRemainsIdempotentWhenPoolIsFull() {
        val bus = SubAgentEventBus()
        repeat(SubAgentEventBus.MAX_RUNNING) { spawn(bus, "child-$it") }
        assertTrue(bus.tryActivateSession("child-0"))
        assertFalse(bus.tryActivateSession("new-coordinator"))
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeCount)
    }

    @Test
    fun continuationCannotStealAnUnspawnedReservation() {
        val bus = SubAgentEventBus()
        assertTrue(bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
        assertFalse(bus.tryActivateSession("coordinator"))
        assertTrue(bus.activeSubSessionIds.value.isEmpty())
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeCount)
    }

    @Test
    fun concurrentNotificationContinuationsShareTheGlobalLimit() {
        val bus = SubAgentEventBus()
        val contenders = SubAgentEventBus.MAX_RUNNING + 2
        val start = CountDownLatch(1)
        val done = CountDownLatch(contenders)
        val successful = AtomicInteger()
        val threads = (1..contenders).map { index ->
            Thread {
                try {
                    start.await()
                    if (bus.tryActivateSession("continuation-$index")) successful.incrementAndGet()
                } finally { done.countDown() }
            }.apply { isDaemon = true }
        }
        threads.forEach { it.start() }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(SubAgentEventBus.MAX_RUNNING, successful.get())
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeCount)
    }

    @Test
    fun spawn_marksActive() {
        val bus = SubAgentEventBus()
        spawn(bus, "sub-1")

        assertEquals(setOf("sub-1"), bus.activeSubSessionIds.value)
        assertEquals(1, bus.activeCount)
        assertFalse(bus.isFull)
    }

    @Test
    fun terminalEvents_freeSlot() {
        listOf(
            SubAgentEventType.COMPLETED,
            SubAgentEventType.FAILED,
            SubAgentEventType.STOPPED,
            SubAgentEventType.DELETED
        ).forEach { type ->
            val bus = SubAgentEventBus()
            spawn(bus, "sub-1")
            bus.emit(SubAgentEvent(subSessionId = "sub-1", parentSessionId = "parent", type = type))

            assertEquals("$type 应交回槽位", emptySet<String>(), bus.activeSubSessionIds.value)
        }
    }

    @Test
    fun stopRequest_keepsSlotUntilTheRunActuallyStops() {
        val bus = SubAgentEventBus()
        spawn(bus, "sub-1")

        bus.emit(
            SubAgentEvent(
                subSessionId = "sub-1",
                parentSessionId = "parent",
                type = SubAgentEventType.STOP_REQUESTED
            )
        )

        assertEquals(setOf("sub-1"), bus.activeSubSessionIds.value)
        assertEquals(1, bus.activeCount)
        bus.emit(SubAgentEvent(subSessionId = "sub-1", parentSessionId = "parent", type = SubAgentEventType.STOPPED))
        assertEquals(emptySet<String>(), bus.activeSubSessionIds.value)
    }

    @Test
    fun progress_doesNotReleaseTheActiveSlot() {
        val bus = SubAgentEventBus()
        spawn(bus, "sub-1")

        bus.emit(
            SubAgentEvent(
                subSessionId = "sub-1",
                parentSessionId = "parent",
                type = SubAgentEventType.PROGRESS,
                detail = "正在检查认证模块"
            )
        )

        assertEquals(setOf("sub-1"), bus.activeSubSessionIds.value)
        assertEquals(1, bus.activeCount)
    }

    @Test
    fun isFull_atMaxRunning() {
        val bus = SubAgentEventBus()
        repeat(SubAgentEventBus.MAX_RUNNING) { spawn(bus, "sub-$it") }

        assertTrue(bus.isFull)

        bus.emit(SubAgentEvent(subSessionId = "sub-0", parentSessionId = "parent", type = SubAgentEventType.COMPLETED))
        assertFalse("腾出一个后应能再派发", bus.isFull)
    }

    /** 用户手动停止走 release：必须真的交回槽位，否则上限被永久占用。 */
    @Test
    fun release_freesSlotAndReportsWhetherItWasActive() {
        val bus = SubAgentEventBus()
        spawn(bus, "sub-1")

        assertTrue(bus.release("sub-1"))
        assertEquals(emptySet<String>(), bus.activeSubSessionIds.value)
    }

    /**
     * 幂等且如实回报：TaskTool 的 stop 已经 emit 过 STOPPED 时，ViewModel 随后的 release
     * 必须返回 false，否则会给父代理重复投递一条「已被终止」通知。
     */
    @Test
    fun release_isIdempotentForUnknownId() {
        val bus = SubAgentEventBus()
        spawn(bus, "sub-1")
        bus.release("sub-1")

        assertFalse(bus.release("sub-1"))
        assertFalse(bus.release("never-existed"))
    }

    @Test
    fun release_doesNotTouchOtherSubAgents() {
        val bus = SubAgentEventBus()
        spawn(bus, "sub-1")
        spawn(bus, "sub-2")

        bus.release("sub-1")

        assertEquals(setOf("sub-2"), bus.activeSubSessionIds.value)
    }

    // ── 预留槽位：task(create) 的「检查+占位」必须原子，否则同一批并行工具会超额创建 ──

    @Test
    fun reserve_countsAgainstLimitUntilSpawned() {
        val bus = SubAgentEventBus()
        assertTrue(bus.tryReserveSlots(3))

        // 预留未落地时 active 集合还是空，但计数必须把预留算进去，否则并行的创建会双双通过检查
        assertEquals(0, bus.activeSubSessionIds.value.size)
        assertEquals(3, bus.activeCount)
        assertTrue("3 预留 + 12 再要 = 15，应允许", bus.tryReserveSlots(12))
        assertEquals(15, bus.activeCount)
        assertTrue(
            "15 个已预留 + 15 再要 = 30（上限），应允许",
            bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING - 15)
        )
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeCount)
        assertFalse("30 个已预留 + 1 再要 = 31，应拒绝", bus.tryReserveSlots(1))
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeCount)
    }

    @Test
    fun spawned_consumesOneReservation() {
        val bus = SubAgentEventBus()
        bus.tryReserveSlots(2)

        spawn(bus, "sub-1")

        // 1 个已落地 + 1 个尚未落地的预留，都算在占用里
        assertEquals(2, bus.activeCount)
        spawn(bus, "sub-2")
        assertEquals(2, bus.activeCount)
        // 无预留时 SPAWNED 不应把计数减到负数
        spawn(bus, "sub-3")
        assertEquals(3, bus.activeCount)
    }

    @Test
    fun releaseSlots_returnsUnusedReservations() {
        val bus = SubAgentEventBus()
        bus.tryReserveSlots(3)
        spawn(bus, "sub-1")

        bus.releaseSlots(2)

        assertEquals(1, bus.activeCount)
        // 归还多余的不应减到负
        bus.releaseSlots(10)
        assertEquals(1, bus.activeCount)
    }

    @Test
    fun reserve_beyondMaxIsRejected() {
        val bus = SubAgentEventBus()
        assertFalse(bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING + 1))
        assertTrue(bus.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
    }

    @Test
    fun activeSessionsAndReservations_shareOneGlobalLimitAcrossParents() {
        val bus = SubAgentEventBus()
        val firstParent = SubAgentEventBus.MAX_RUNNING / 2
        val secondParent = SubAgentEventBus.MAX_RUNNING - firstParent
        assertTrue(bus.tryReserveSlots(firstParent))
        repeat(firstParent) { spawn(bus, "first-$it", parentId = "first-parent") }
        assertTrue(bus.tryReserveSlots(secondParent))

        assertEquals(firstParent, bus.activeSubSessionIds.value.size)
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeCount)
        assertTrue(bus.isFull)
        assertFalse(bus.tryReserveSlots(1))
        repeat(secondParent) { spawn(bus, "second-$it", parentId = "second-parent") }
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeSubSessionIds.value.size)
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeCount)

        bus.emit(
            SubAgentEvent(
                subSessionId = "first-0",
                parentSessionId = "first-parent",
                type = SubAgentEventType.COMPLETED
            )
        )
        assertFalse(bus.isFull)
        assertEquals(SubAgentEventBus.MAX_RUNNING - 1, bus.activeCount)
        assertTrue(bus.tryReserveSlots(1))
        spawn(bus, "replacement", parentId = "second-parent")
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeCount)
        assertTrue(bus.isFull)
        assertFalse(bus.tryReserveSlots(1))
    }

    /** 同步起跑后占住名额，所有线程结束前都不归还，避免测试退化为串行抢占。 */
    @Test
    fun reserve_concurrentRequestsDoNotOversubscribe() {
        val bus = SubAgentEventBus()
        val acquired = AtomicInteger()
        val contenders = SubAgentEventBus.MAX_RUNNING + 4
        val ready = CountDownLatch(contenders)
        val start = CountDownLatch(1)
        val threads = (1..contenders).map {
            Thread {
                ready.countDown()
                start.await()
                if (bus.tryReserveSlots(1)) acquired.incrementAndGet()
            }.apply { isDaemon = true }
        }
        threads.forEach { it.start() }
        try {
            assertTrue("所有抢槽线程应及时就绪", ready.await(5, TimeUnit.SECONDS))
        } finally {
            start.countDown()
            threads.forEach { it.join(1000) }
        }

        assertTrue("所有抢槽线程应及时结束", threads.none { it.isAlive })
        assertEquals(
            "并发下恰好只有 ${SubAgentEventBus.MAX_RUNNING} 个线程能占住名额",
            SubAgentEventBus.MAX_RUNNING,
            acquired.get()
        )
        assertEquals(SubAgentEventBus.MAX_RUNNING, bus.activeCount)
        assertTrue(bus.isFull)
        assertFalse(bus.tryReserveSlots(1))
    }
}
