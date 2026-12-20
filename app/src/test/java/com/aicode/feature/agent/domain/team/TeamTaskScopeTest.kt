package com.aicode.feature.agent.domain.team

import org.junit.Assert.*
import org.junit.Test

class TeamTaskScopeTest {
    private fun task(id: String, dependencies: List<String> = emptyList()) = TeamTask(id, id, "Verify", dependencies, listOf("src/$id"))
    private fun run() = TeamRun("run", "a", "b", "goal", createdAt = 0, updatedAt = 0, tasks = listOf(
        task("base"), task("child", listOf("base")), task("leaf", listOf("child")), task("independent")
    ))

    @Test fun taskFingerprintIncludesTransitiveDependenciesOnly() {
        val run = run()
        assertEquals(listOf("src/base", "src/child", "src/leaf"), TeamTaskScope.fingerprintPaths(run, run.tasks[2]))
    }

    @Test fun reworkTouchesDescendantsButNotIndependentWorkers() {
        assertEquals(setOf("base", "child", "leaf"), TeamTaskScope.affectedIds(run(), "base"))
        assertEquals(setOf("child", "leaf"), TeamTaskScope.affectedIds(run(), "child"))
        assertEquals(setOf("independent"), TeamTaskScope.affectedIds(run(), "independent"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unknownReworkTaskIsRejected() {
        TeamTaskScope.affectedIds(run(), "missing")
    }
}
