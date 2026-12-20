package com.aicode.feature.agent.domain.team

import org.junit.Assert.*
import org.junit.Test

class TeamTaskGroupingTest {
    private fun modules() = (1..4).map { index ->
        TeamTask("m$index", "Module $index", "Acceptance $index: verify result", writePaths = listOf("src/m$index"), readOnly = false)
    }

    @Test fun directModeKeepsFourIndependentAssignments() {
        val tasks = modules()
        assertEquals(tasks, TeamTaskGrouping.prepare(tasks, TeamDispatchMode.DIRECT_FOUR))
    }

    @Test fun pairedModePreservesEveryModuleAndItsAcceptanceCriteria() {
        val tasks = TeamTaskGrouping.prepare(modules(), TeamDispatchMode.PAIRED_TWO)
        assertEquals(2, tasks.size)
        assertEquals(listOf("m1", "m3"), tasks.map { it.id })
        assertEquals(listOf("src/m1", "src/m2"), tasks[0].writePaths)
        assertEquals(listOf("src/m3", "src/m4"), tasks[1].writePaths)
        for (index in 1..4) assertTrue(tasks[(index - 1) / 2].prompt.contains("Acceptance $index: verify result"))
        assertTrue(tasks.none { it.readOnly })
    }

    @Test fun pairedReadOnlyModulesRemainReadOnly() {
        val tasks = modules().map { it.copy(writePaths = emptyList(), readOnly = true) }
        assertTrue(TeamTaskGrouping.prepare(tasks, TeamDispatchMode.PAIRED_TWO).all { it.readOnly && it.writePaths.isEmpty() })
    }

    @Test fun pairedAssignmentKeepsTheStrongestRequestedTier() {
        val tasks = modules().mapIndexed { index, task -> task.copy(tier = if (index == 1) "strong" else "light") }
        assertEquals(listOf("strong", "light"), TeamTaskGrouping.prepare(tasks, TeamDispatchMode.PAIRED_TWO).map { it.tier })
    }

    @Test fun preGroupedAssignmentsAreNotCombinedAgain() {
        val tasks = modules().take(2)
        assertEquals(tasks, TeamTaskGrouping.prepare(tasks, TeamDispatchMode.PAIRED_TWO))
    }

    @Test fun groupingDoesNotSilentlyDropDependencies() {
        val tasks = modules().mapIndexed { index, task -> if (index == 3) task.copy(dependencies = listOf("m1")) else task }
        try {
            TeamTaskGrouping.prepare(tasks, TeamDispatchMode.PAIRED_TWO)
            fail("Dependent modules must not be silently paired")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun moreThanFourModulesArePackedIntoExactlyTwoAssignments() {
        val originals = (1..9).map { TeamTask("m$it", "Module $it", "Verify module $it", writePaths = listOf("src/m$it"), readOnly = false) }
        val paired = TeamTaskGrouping.prepare(originals, TeamDispatchMode.PAIRED_TWO)
        assertEquals(2, paired.size)
        assertEquals(originals.flatMap { it.writePaths }, paired.flatMap { it.writePaths })
        originals.forEach { original ->
            assertEquals(1, paired.count { it.prompt.contains("Module ${original.id}:") })
        }
    }

    @Test fun excessivePlansRemainBounded() {
        try {
            TeamTaskGrouping.prepare((1..25).map { TeamTask("m$it", "Module $it", "Verify") }, TeamDispatchMode.PAIRED_TWO)
            fail("A plan must remain within the task budget")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun pairedAssignmentsCanBeScheduledTogetherWithTheirDeclaredScopes() {
        val run = TeamTransitions.create("run", "root", "b", "goal", TeamExecutionPolicy.PROVIDER_ID, maxParallel = 2)
        val planned = TeamTransitions.addTasks(run, TeamTaskGrouping.prepare(modules(), TeamDispatchMode.PAIRED_TWO))
        assertEquals(2, TeamTransitions.ready(planned).size)
        val first = TeamTransitions.start(planned, "m1", "worker1")
        val second = TeamTransitions.start(first, "m3", "worker2")
        assertEquals(2, second.tasks.count { it.activeSessionId != null })
        assertTrue(TeamTransitions.ready(second).isEmpty())
    }
}
