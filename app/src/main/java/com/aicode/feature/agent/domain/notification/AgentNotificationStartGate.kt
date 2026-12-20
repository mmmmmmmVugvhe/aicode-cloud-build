package com.aicode.feature.agent.domain.notification

import java.util.concurrent.ConcurrentHashMap

/** Reserves the gap between scheduling a notification turn and registering its session job. */
class AgentNotificationStartGate {
    private val starting: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun pendingSessionIds(): Set<String> = starting.toSet()
    fun tryAcquire(sessionId: String): Boolean = starting.add(sessionId)
    fun release(sessionId: String) { starting.remove(sessionId) }
}
