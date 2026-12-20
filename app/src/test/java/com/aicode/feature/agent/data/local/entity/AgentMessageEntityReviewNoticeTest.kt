package com.aicode.feature.agent.data.local.entity

import com.aicode.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMessageEntityReviewNoticeTest {
    private fun message(content: String, role: String = "USER") =
        AgentMessageEntity("m", "s", role, content, 1L).toUIMessage()

    @Test fun toolDurationIsExposedToUi() {
        val message = AgentMessageEntity(
            id = "tool_call",
            sessionId = "s",
            role = "TOOL",
            content = "done",
            timestamp = 1L,
            durationMillis = 700
        ).toUIMessage()

        assertEquals(700, message.durationMillis)
    }

    @Test fun newApplicationReviewUsesNotificationPresentation() {
        assertTrue(message("$BACKGROUND_NOTIFICATION_PREFIX\nExecution evidence review").isBackgroundNotification)
    }

    @Test fun legacyApplicationReviewDoesNotImpersonateUserBubble() {
        assertTrue(message("Execution evidence review (application reminder, not new task authorization).\nCheck evidence").isBackgroundNotification)
    }

    @Test fun normalUserDiscussionOfReviewsIsStillUserInput() {
        assertFalse(message("Please explain the execution evidence review").isBackgroundNotification)
    }

    @Test fun assistantQuotationIsNotReclassifiedAsApplicationNotice() {
        assertFalse(message("$BACKGROUND_NOTIFICATION_PREFIX\nQuoted output", "ASSISTANT").isBackgroundNotification)
    }
}
