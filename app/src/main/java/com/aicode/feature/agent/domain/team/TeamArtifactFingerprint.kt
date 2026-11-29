package com.aicode.feature.agent.domain.team

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import javax.inject.Inject
import javax.inject.Singleton

/** Fingerprint the actual tracked/untracked (non-ignored) artifact, including deletions. */
@Singleton
class TeamArtifactFingerprint @Inject constructor(private val backends: ExecutionBackendRegistry) {
    suspend fun capture(run: TeamRun): String {
        val backend = backends.currentBackend()
        require(run.backendInstanceId.isNotBlank() && run.backendInstanceId == backend.instanceId) {
            "Execution backend changed; switch back to the team's original backend before resuming"
        }
        val script = """
import hashlib, os, stat, subprocess
paths = set(subprocess.check_output(['git','ls-files','--cached','--others','--exclude-standard','-z']).split(b'\0'))
paths.discard(b'')
if len(paths) > 50000: raise RuntimeError('Too many artifact paths')
h = hashlib.sha256()
total = 0
for p in sorted(paths):
    h.update(p + b'\0')
    try: s = os.lstat(p)
    except FileNotFoundError:
        h.update(b'deleted\0'); continue
    h.update(str(stat.S_IMODE(s.st_mode)).encode() + b'\0')
    if stat.S_ISLNK(s.st_mode): h.update(b'link\0' + os.readlink(p) + b'\0'); continue
    if not stat.S_ISREG(s.st_mode): raise RuntimeError('Unsupported artifact file')
    total += s.st_size
    if s.st_size > 33554432 or total > 268435456: raise RuntimeError('Artifact exceeds fingerprint budget')
    with open(p, 'rb') as f:
        for chunk in iter(lambda: f.read(1048576), b''): h.update(chunk)
    h.update(b'\0')
print(h.hexdigest())
""".trimIndent()
        val quoted = "'" + script.replace("'", "'\"'\"'") + "'"
        val result = backend.commandEngine.runCommandSyncWithExit(
            "python3 -c $quoted", projectPath = run.workspacePath, timeoutMs = 30_000
        )
        require(result.exitCode == 0 && !result.outputTruncated) { "Could not fingerprint the Git workspace; a ready Git workspace and Python 3 are required" }
        val fingerprint = result.output.lineSequence().map(String::trim).lastOrNull { it.matches(Regex("[0-9a-f]{64}")) }
        return requireNotNull(fingerprint) { "Artifact fingerprint was incomplete" }
    }
}
