package com.aicode.feature.agent.domain.team

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamWriteScopeTest {
    @Test fun acceptsOnlyTheDeclaredFileOrDirectory() {
        assertTrue(TeamWriteScope.allows("/root/workspace/project", listOf("src"), "src/A.kt"))
        assertTrue(TeamWriteScope.allows("/root/workspace/project", listOf("src/A.kt"), "/root/workspace/project/src/A.kt"))
        assertFalse(TeamWriteScope.allows("/root/workspace/project", listOf("src"), "src-other/A.kt"))
        assertFalse(TeamWriteScope.allows("/root/workspace/project", listOf("src/A.kt"), "src/B.kt"))
        assertFalse(TeamWriteScope.allows("/root/workspace/project", emptyList(), "src/A.kt"))
    }

    @Test fun rejectsTraversalAndWorkspaceEscapes() {
        listOf("../other/file", "src/../../file", "/etc/config", "", "src\\file").forEach {
            assertFalse(it, TeamWriteScope.allows("/root/workspace/project", listOf("src"), it))
        }
        assertFalse(TeamWriteScope.allows("/root/workspace/project", listOf("../other"), "file"))
    }

    @Test fun supportsHomeRelativeWorkspacesWithoutAssumingRemoteHome() {
        assertTrue(TeamWriteScope.allows("~/workspace/project", listOf("src"), "~/workspace/project/src/A.kt"))
        assertFalse(TeamWriteScope.allows("~/workspace/project", listOf("src"), "/root/workspace/project/src/A.kt"))
        assertTrue(TeamWriteScope.allows("/home/remote/project", listOf("src"), "/home/remote/project/src/A.kt"))
    }
}
