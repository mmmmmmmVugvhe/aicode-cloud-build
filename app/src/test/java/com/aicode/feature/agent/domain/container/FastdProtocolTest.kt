package com.aicode.feature.agent.domain.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastdProtocolTest {
    @Test
    fun completeResponsePreservesOutputAndExitCode() {
        val result = parseFastdExec2Response("0\t0\thello")
        assertEquals("hello", result?.output)
        assertEquals(0, result?.exitCode)
        assertFalse(result!!.outputTruncated)
    }

    @Test
    fun truncatedNonzeroResponseIsNotReportedAsComplete() {
        val result = parseFastdExec2Response("124\t1\tpartial")
        assertEquals("partial", result?.output)
        assertEquals(124, result?.exitCode)
        assertTrue(result!!.outputTruncated)
    }

    @Test
    fun tabsAndNewlinesAfterSecondSeparatorBelongToOutput() {
        val result = parseFastdExec2Response("7\t0\ta\tb\nline2")
        assertEquals("a\tb\nline2", result?.output)
        assertEquals(7, result?.exitCode)
    }

    @Test
    fun malformedResponsesAreRejected() {
        assertNull(parseFastdExec2Response(""))
        assertNull(parseFastdExec2Response("0\tmissing-second-tab"))
        assertNull(parseFastdExec2Response("bad\t0\tout"))
        assertNull(parseFastdExec2Response("0\t2\tout"))
    }
}
