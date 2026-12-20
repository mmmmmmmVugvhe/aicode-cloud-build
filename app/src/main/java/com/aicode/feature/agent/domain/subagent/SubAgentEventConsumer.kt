package com.aicode.feature.agent.domain.subagent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

/** One broken startup must not strand every subsequently queued child in the process. */
internal class SubAgentEventConsumer(
    private val bus: SubAgentEventBus,
    private val handle: suspend (SubAgentEvent) -> Unit,
    private val onFailure: suspend (SubAgentEvent, Exception) -> Unit,
    private val onRecoveryFailure: (SubAgentEvent, Exception) -> Unit
) {
    suspend fun run() {
        bus.events.collect { event ->
            try {
                handle(event)
            } catch (cancelled: CancellationException) {
                if (event.type == SubAgentEventType.SPAWNED) bus.release(event.subSessionId)
                throw cancelled
            } catch (error: Exception) {
                if (event.type == SubAgentEventType.SPAWNED) bus.release(event.subSessionId)
                try {
                    onFailure(event, error)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (recoveryError: Exception) {
                    onRecoveryFailure(event, recoveryError)
                }
            }
        }
    }
}
