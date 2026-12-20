package com.aicode.feature.agent.presentation

import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.plugin.domain.session.ExternalMessageBlock
import com.aicode.feature.plugin.domain.session.ExternalSessionMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class ExternalSessionUiMapperTest {
    @Test
    fun toolDurationSurvivesUiAndHistoryMapping() {
        val message = ExternalSessionMessage(
            id = "message",
            role = "assistant",
            blocks = listOf(
                ExternalMessageBlock.Tool(
                    id = "call",
                    name = "Bash",
                    result = "done",
                    durationMillis = 700
                )
            )
        )

        val uiMessage = ExternalSessionUiMapper.toUiMessages(message).single()
        val historyMessage = ExternalSessionUiMapper.toAgentHistory(listOf(message))
            .filterIsInstance<AgentMessage.ToolResultMessage>().single()

        assertEquals(700, uiMessage.durationMillis)
        assertEquals(700, historyMessage.durationMs)
    }
}
