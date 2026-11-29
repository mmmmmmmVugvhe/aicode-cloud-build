package com.aicode.feature.agent.domain.team

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TeamReviewGateTest {
    private val pass = """{"verdict":"pass","summary":"Inspected the patch","evidence":["Read changed source and recorded successful tests"],"findings":[]}"""

    @Test fun acceptsCompleteIndependentReport() {
        assertNull(TeamReviewGate.rejection(pass))
        assertNull(TeamReviewGate.rejection("```json\n$pass\n```"))
    }

    @Test fun rejectsClaimsWithoutEvidenceOrFindings() {
        listOf("done", "{}", "[]", pass.replace("\"findings\":[]", "\"other\":[]"),
            pass.replace("[\"Read changed source and recorded successful tests\"]", "[]"),
            pass.replace("[\"Read changed source and recorded successful tests\"]", "[{}]"),
            pass.replace("[\"Read changed source and recorded successful tests\"]", "[true]"),
            pass.replace("[\"Read changed source and recorded successful tests\"]", "[\"\"]"),
            pass.replace("\"pass\"", "\"fail\"")
        ).forEach { assertNotNull(it, TeamReviewGate.rejection(it)) }
    }

    @Test fun rejectsEveryUnresolvedBlockingFinding() {
        listOf("critical", "high", "medium", "unknown").forEach { severity ->
            assertNotNull(TeamReviewGate.rejection(pass.replace("\"findings\":[]",
                "\"findings\":[{\"severity\":\"$severity\",\"message\":\"Concrete defect\"}]")))
        }
    }
}
