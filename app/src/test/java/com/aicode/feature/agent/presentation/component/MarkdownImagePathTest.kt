package com.aicode.feature.agent.presentation.component

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownImagePathTest {

    @Test
    fun fileUri_isNormalizedToAbsolutePath() {
        assertEquals("/tmp/shot.png", normalizeMarkdownImagePath("file:///tmp/shot.png"))
        assertEquals("/root/workspace/a b.png", normalizeMarkdownImagePath("  file:///root/workspace/a b.png  "))
    }

    @Test
    fun plainAndHomePaths_areTrimmedAndKept() {
        assertEquals("~/workspace/a.png", normalizeMarkdownImagePath(" ~/workspace/a.png "))
        assertEquals("/data/data/com.aicode.beta/files/a.png", normalizeMarkdownImagePath("/data/data/com.aicode.beta/files/a.png"))
        assertEquals("relative.png", normalizeMarkdownImagePath(" relative.png "))
    }
}
