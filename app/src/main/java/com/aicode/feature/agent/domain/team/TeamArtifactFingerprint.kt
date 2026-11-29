package com.aicode.feature.agent.domain.team

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import javax.inject.Inject
import javax.inject.Singleton

/** Fingerprint Git artifacts and declared write scopes, including ignored files and deletions. */
@Singleton
class TeamArtifactFingerprint @Inject constructor(private val backends: ExecutionBackendRegistry) {
    suspend fun capture(run: TeamRun): String {
        val backend = backends.currentBackend()
        require(run.backendInstanceId.isNotBlank() && run.backendInstanceId == backend.instanceId) {
            "Execution backend changed; switch back to the team's original backend before resuming"
        }
        val script = TeamFingerprintScript.build(run.tasks.flatMap { it.writePaths })
        val quoted = "'" + script.replace("'", "'\"'\"'") + "'"
        val result = backend.commandEngine.runCommandSyncWithExit(
            "python3 -c $quoted", projectPath = run.workspacePath, timeoutMs = 30_000
        )
        require(result.exitCode == 0 && !result.outputTruncated) { "Could not fingerprint the Git workspace; a ready Git workspace and Python 3 are required" }
        val fingerprint = result.output.lineSequence().map(String::trim).lastOrNull { it.matches(Regex("[0-9a-f]{64}")) }
        return requireNotNull(fingerprint) { "Artifact fingerprint was incomplete" }
    }
}
