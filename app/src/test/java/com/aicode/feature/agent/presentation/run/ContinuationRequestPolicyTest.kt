package com.aicode.feature.agent.presentation.run

import com.aicode.feature.agent.presentation.QueuedRequest
import com.aicode.feature.agent.domain.model.AgentImage
import org.junit.Assert.assertEquals
import org.junit.Test

class ContinuationRequestPolicyTest {
    private fun request(id: String, text: String = "继续") = QueuedRequest(
        id = id, request = text, currentFile = null, selectedCode = null, projectRoot = "/workspace"
    )

    @Test fun repeatedContinueCreatesOnlyOnePendingTurn() {
        val queue = (1..30).fold(emptyList<QueuedRequest>()) { pending, index ->
            ContinuationRequestPolicy.append(pending, request(index.toString()))
        }
        assertEquals(listOf("1"), queue.map { it.id })
    }

    @Test fun bareContinuationVariantsAreCoalesced() {
        val queue = listOf("继续", "继续吧。", "Continue!", "go on", "继续执行")
            .mapIndexed { index, text -> request(index.toString(), text) }
            .fold(emptyList<QueuedRequest>(), ContinuationRequestPolicy::append)
        assertEquals(1, queue.size)
    }

    @Test fun newInstructionsKeepTheirOrder() {
        val first = request("1", "继续检查数据库")
        val second = request("2", "接着修复登录")
        val result = ContinuationRequestPolicy.append(listOf(first), second)
        assertEquals(listOf("1", "2"), result.map { it.id })
    }

    @Test fun changedFileContextIsNotDiscarded() {
        val result = ContinuationRequestPolicy.append(
            listOf(request("1")), request("2").copy(currentFile = "src/Main.kt")
        )
        assertEquals(2, result.size)
    }

    @Test fun enrichedModelRequestIsNotDiscarded() {
        val result = ContinuationRequestPolicy.append(
            listOf(request("1")), request("2").copy(modelRequest = "继续\n新的上下文")
        )
        assertEquals(2, result.size)
    }

    @Test fun requestWithImageIsNotDiscarded() {
        val result = ContinuationRequestPolicy.append(
            listOf(request("1")), request("2").copy(inputImages = listOf(AgentImage("image/png", "test")))
        )
        assertEquals(2, result.size)
    }

    @Test fun internalAutoTriggerIsNotDiscarded() {
        val result = ContinuationRequestPolicy.append(
            listOf(request("1")), request("2").copy(isAutoTrigger = true, persistUserMessage = false)
        )
        assertEquals(2, result.size)
    }

    @Test fun continuationAfterNewInstructionIsNotAnAdjacentDuplicate() {
        val result = ContinuationRequestPolicy.append(
            listOf(request("1"), request("2", "检查另一个文件")), request("3")
        )
        assertEquals(listOf("1", "2", "3"), result.map { it.id })
    }
}
