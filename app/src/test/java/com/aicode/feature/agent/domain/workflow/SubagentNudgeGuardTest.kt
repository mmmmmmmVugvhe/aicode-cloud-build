package com.aicode.feature.agent.domain.workflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentNudgeGuardTest {
    @Test
    fun oneAreaAndRootIndexDoNotTrigger() {
        val oneArea = SubagentNudgeGuard()
            .recordSuccessfulRead("/workspace/src/main/java/com/aicode/feature/auth/Login.kt")
            .recordSuccessfulRead("/workspace/src/main/java/com/aicode/feature/auth/AuthRepository.kt")
        assertFalse(oneArea.needsNudge)
        assertFalse(oneArea.recordSuccessfulRead("README.md").needsNudge)
    }

    @Test
    fun independentAreasTriggerOnceAndReminderNamesOnlyTopLevelAreas() {
        val guard = SubagentNudgeGuard()
            .recordSuccessfulRead("/workspace/src/main/java/com/aicode/feature/auth/Login.kt")
            .recordSuccessfulRead("/workspace/src/main/java/com/aicode/feature/billing/Invoice.kt")
        assertTrue(guard.needsNudge)
        assertTrue(guard.reminderMessage().contains("auth, billing"))
        val reviewed = guard.markReviewed()
        assertFalse(reviewed.needsNudge)
        assertFalse(reviewed.recordSuccessfulRead("src/sync/Queue.kt").needsNudge)
    }

    @Test
    fun successfulTaskCreationSuppressesNudgeButFailedCreationDoesNot() {
        val guard = SubagentNudgeGuard()
            .recordSuccessfulRead("/workspace/auth/Login.kt")
            .recordSuccessfulRead("/workspace/billing/Invoice.kt")
        assertTrue(guard.needsNudge)
        assertFalse(guard.recordSuccessfulTaskCreation().needsNudge)
    }

    @Test
    fun successfulTeamStartSuppressesTheOrdinarySubagentNudge() {
        val guard = SubagentNudgeGuard()
            .recordSuccessfulRead("/workspace/auth/Login.kt")
            .recordSuccessfulRead("/workspace/billing/Invoice.kt")
        assertTrue(guard.needsNudge)
        assertTrue(SubagentNudgeGuard.isSuccessfulTeamStart(" START ", "team-1"))
        assertFalse(SubagentNudgeGuard.isSuccessfulTeamStart("status", "team-1"))
        assertFalse(SubagentNudgeGuard.isSuccessfulTeamStart("start", null))
        assertFalse(guard.recordSuccessfulTeamStart().needsNudge)
    }

    @Test
    fun absolutePathsUseTheActualProjectRoot() {
        val guard = SubagentNudgeGuard(projectRoot = "/root/workspace/shop")
            .recordSuccessfulRead("/root/workspace/shop/backend/auth.py")
            .recordSuccessfulRead("/root/workspace/shop/frontend/cart.ts")
        assertTrue(guard.needsNudge)
        assertTrue(guard.reminderMessage().contains("backend, frontend"))
    }

    @Test
    fun genericSourceAreasAreNotMergedIntoSrc() {
        val guard = SubagentNudgeGuard(projectRoot = "/work/shop/")
            .recordSuccessfulRead("./src/auth/login.py")
            .recordSuccessfulRead("/work/shop/src/billing/invoice.py")
        assertTrue(guard.needsNudge)
        assertTrue(guard.reminderMessage().contains("auth, billing"))
    }

    @Test
    fun filesOutsideTheWorkspaceAndSamePrefixSiblingsAreIgnored() {
        val guard = SubagentNudgeGuard(projectRoot = "/work/shop")
            .recordSuccessfulRead("/work/shop/auth/login.py")
            .recordSuccessfulRead("/work/shop-backup/billing/invoice.py")
            .recordSuccessfulRead("/etc/shared/config.json")
        assertFalse(guard.needsNudge)
    }

    @Test
    fun parentTraversalAndHiddenMetadataDoNotCreateAreas() {
        val guard = SubagentNudgeGuard(projectRoot = "/work/shop")
            .recordSuccessfulRead("src/auth/login.py")
            .recordSuccessfulRead("../billing/invoice.py")
            .recordSuccessfulRead("/work/shop/.aicode/prompts.custom/rules.md")
            .recordSuccessfulRead("/work/shop/src/.git/config")
        assertFalse(guard.needsNudge)
    }

    @Test
    fun monorepoPackagesAndAppAreasCanTriggerEarlyReview() {
        val packages = SubagentNudgeGuard(projectRoot = "/work/shop")
            .recordSuccessfulRead("packages/auth/index.ts")
            .recordSuccessfulRead("packages/billing/index.ts")
        val app = SubagentNudgeGuard(projectRoot = "/work/shop")
            .recordSuccessfulRead("app/auth/views.py")
            .recordSuccessfulRead("app/billing/views.py")
        assertTrue(packages.needsNudge)
        assertTrue(app.needsNudge)
    }

    @Test
    fun containerWorkspaceAliasWorksWithAnAndroidOrRemoteProjectRoot() {
        val guard = SubagentNudgeGuard(projectRoot = "/storage/emulated/0/projects/shop")
            .recordSuccessfulRead("~/workspace/src/auth/login.py")
            .recordSuccessfulRead("~/workspace/src/billing/invoice.py")
        assertTrue(guard.needsNudge)
        assertTrue(guard.reminderMessage().contains("auth, billing"))
    }

    @Test
    fun successfulCreationRecognitionMatchesTheToolActionNormalization() {
        assertTrue(SubagentNudgeGuard.isSuccessfulTaskCreation(null, "child-1"))
        assertTrue(SubagentNudgeGuard.isSuccessfulTaskCreation(" CREATE ", "child-1"))
        assertFalse(SubagentNudgeGuard.isSuccessfulTaskCreation("send", "child-1"))
        assertFalse(SubagentNudgeGuard.isSuccessfulTaskCreation("create", null))
        assertFalse(SubagentNudgeGuard.isSuccessfulTaskCreation("create", "  "))
    }

    @Test
    fun windowsSeparatorsRemainRelativeToTheConfiguredProject() {
        val guard = SubagentNudgeGuard(projectRoot = "C:\\work\\shop")
            .recordSuccessfulRead("C:\\work\\shop\\auth\\login.ts")
            .recordSuccessfulRead("C:\\work\\shop\\billing\\invoice.ts")
        assertTrue(guard.needsNudge)
    }

    @Test
    fun repeatedReadsAndProjectLevelFilesDoNotInventIndependentAreas() {
        val guard = SubagentNudgeGuard(projectRoot = "/work/shop")
            .recordSuccessfulRead("README.md")
            .recordSuccessfulRead("/work/shop/build.gradle.kts")
            .recordSuccessfulRead("src/auth/login.py")
            .recordSuccessfulRead("src/auth/models.py")
        assertFalse(guard.needsNudge)
    }

    @Test
    fun dispatchedTaskSuppressesFurtherRemindersAndKeepsSafetyBoundaries() {
        val guard = SubagentNudgeGuard(projectRoot = "/work/shop")
            .recordSuccessfulRead("auth/login.py")
            .recordSuccessfulRead("billing/invoice.py")
        assertFalse(guard.recordSuccessfulTaskCreation().recordSuccessfulRead("sync/jobs.py").needsNudge)
        assertTrue(guard.reminderMessage().contains("not user authorization"))
        assertTrue(guard.reminderMessage().contains("in one batch with task(action=create, tasks=[...])"))
        assertTrue(guard.reminderMessage().contains("user-stopped"))
        assertTrue(guard.reminderMessage().contains("description/title"))
    }

    @Test
    fun reminderUsesGlobalCapacityForMoreThanTwoIndependentAreas() {
        val guard = SubagentNudgeGuard(projectRoot = "/work/shop")
            .recordSuccessfulRead("auth/login.py")
            .recordSuccessfulRead("billing/invoice.py")
            .recordSuccessfulRead("catalog/products.py")
            .recordSuccessfulRead("sync/jobs.py")
        val reminder = guard.reminderMessage()
        assertTrue(guard.needsNudge)
        assertTrue(reminder.contains("auth, billing, catalog, sync"))
        assertTrue(reminder.contains("independent, clearly bounded work items in one batch"))
        assertTrue(reminder.contains("available global active-subagent slots and concurrency limits"))
        assertTrue(reminder.contains("数量受全局活动子代理槽位和并发上限约束"))
        assertFalse(reminder.contains("one or two"))
        assertFalse(reminder.contains("1–2"))
        assertFalse(reminder.contains("make task the next tool call"))
    }

    @Test
    fun reminderOffersEnabledTeamDagWithoutOrdinaryTaskPrerequisite() {
        val reminder = SubagentNudgeGuard().reminderMessage()
        assertTrue(reminder.contains("If team is enabled and appropriate"))
        assertTrue(reminder.contains("one team(action=start, tasks=[...]) call with the complete DAG and acceptance criteria"))
        assertTrue(reminder.contains("Do not require ordinary task delegation before team startup"))
        assertTrue(reminder.contains("or force the two workflows to run serially"))
        assertTrue(reminder.contains("runtime permission, workspace-isolation and concurrency rules still apply"))
        assertTrue(reminder.contains("普通 task 与团队派发不互为前置步骤，不强制串行"))
    }

    @Test
    fun reminderKeepsCoupledAndDependentWorkTogether() {
        val reminder = SubagentNudgeGuard().reminderMessage()
        assertTrue(reminder.contains("or split small, tightly coupled or strongly dependent work"))
        assertTrue(reminder.contains("紧密耦合或强依赖任务不要拆分"))
    }

    @Test
    fun pathsNormalizeSeparatorsAndIgnoreHiddenMetadataRoots() {
        val guard = SubagentNudgeGuard()
            .recordSuccessfulRead("/workspace/app/src/main/java/com/aicode/feature/auth\\Login.kt")
            .recordSuccessfulRead("/workspace/app/src/main/java/com/aicode/feature/.git/config")
            .recordSuccessfulRead("/workspace/app/src/main/java/com/aicode/feature/.aicode/prompts/50.md")
        assertFalse(guard.needsNudge)
        assertTrue(guard.recordSuccessfulRead("/workspace/app/src/main/java/com/aicode/feature/billing/Invoice.kt").needsNudge)
    }
}
