package com.aicode.feature.agent.presentation.run

import com.aicode.feature.agent.presentation.QueuedRequest

/** 连续催促只保留一个待执行轮次；有新指令、附件或上下文时仍按原顺序排队。 */
internal object ContinuationRequestPolicy {
    fun append(queue: List<QueuedRequest>, request: QueuedRequest): List<QueuedRequest> {
        val previous = queue.lastOrNull()
        if (previous != null && isBareContinuation(previous) && isBareContinuation(request) &&
            previous.currentFile == request.currentFile &&
            previous.selectedCode == request.selectedCode &&
            previous.projectRoot == request.projectRoot
        ) {
            return queue
        }
        return queue + request
    }

    private fun isBareContinuation(request: QueuedRequest): Boolean =
        request.persistUserMessage && !request.isAutoTrigger &&
            request.inputImages.isEmpty() && request.inputAttachments.isEmpty() &&
            request.modelRequest.trim() == request.request.trim() &&
            request.request.trim().trimEnd('。', '！', '!', '.').lowercase() in
            setOf("继续", "继续吧", "继续执行", "continue", "go on")
}
