package com.aicode.feature.agent.domain.team

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import javax.inject.Inject
import javax.inject.Singleton

/** Fingerprint Git artifacts and declared write scopes, including ignored files and deletions. */
@Singleton
class TeamArtifactFingerprint @Inject constructor(private val backends: ExecutionBackendRegistry) {
    suspend fun capture(run: TeamRun): String = capturePaths(run, run.tasks.flatMap { it.writePaths }, true)

    /** Legacy versions stay workspace-wide; new task versions cannot be invalidated by unrelated workers. */
    suspend fun captureTask(run: TeamRun, task: TeamTask, expectedVersion: String? = null): String {
        if (expectedVersion != null && !expectedVersion.startsWith(TASK_PREFIX)) return capture(run)
        val paths = TeamTaskScope.fingerprintPaths(run, task)
        // A read-only task has no bounded output scope, so keep the complete workspace snapshot.
        return TASK_PREFIX + capturePaths(run, paths, task.writePaths.isEmpty())
    }

    private suspend fun capturePaths(run: TeamRun, paths: List<String>, includeAllGitArtifacts: Boolean): String {
        val backend = backends.currentBackend()
        require(run.backendInstanceId.isNotBlank() && run.backendInstanceId == backend.instanceId) {
            "Execution backend changed; switch back to the team's original backend before resuming"
        }
        val script = TeamFingerprintScript.build(paths, includeAllGitArtifacts)
        val quoted = "'" + script.replace("'", "'\"'\"'") + "'"
        val result = backend.commandEngine.runCommandSyncWithExit(
            "python3 -c $quoted", projectPath = run.workspacePath, timeoutMs = 30_000
        )
        require(result.exitCode == 0 && !result.outputTruncated) { "Could not fingerprint the Git workspace; a ready Git workspace and Python 3 are required" }
        val fingerprint = result.output.lineSequence().map(String::trim).lastOrNull { it.matches(Regex("[0-9a-f]{64}")) }
        return requireNotNull(fingerprint) { "Artifact fingerprint was incomplete" }
    }

    private companion object { const val TASK_PREFIX = "task-v1:" }
}
