package com.aicode.feature.agent.domain.team

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Hash Git artifacts plus every explicitly declared write scope, even when Git ignores it. */
object TeamFingerprintScript {
    fun build(writePaths: List<String>, includeAllGitArtifacts: Boolean = true): String {
        val scopes = writePaths.distinct().sorted()
        require(scopes.all { path ->
            path == "." || (path.isNotBlank() && !path.startsWith('/') && !path.startsWith('~') &&
                '\u0000' !in path && '\\' !in path && path.split('/').none { it == ".." || it == ".git" })
        }) { "Artifact scopes must remain inside the Git workspace" }
        val encoded = Json.encodeToString(Json.encodeToString(scopes))
        val gitPaths = if (includeAllGitArtifacts) "[]" else "json.loads($encoded)"
        return """
import hashlib, json, os, stat, subprocess
scopes = json.loads($encoded)
git_scopes = $gitPaths
paths = set(subprocess.check_output(['git','--literal-pathspecs','ls-files','--cached','--others','--exclude-standard','-z'] + (['--'] + git_scopes if git_scopes else [])).split(b'\0'))
paths.discard(b'')
root = os.path.realpath(b'.')
def add_path(p):
    p = os.path.normpath(p)
    if b'.git' in p.split(b'/'): return
    paths.add(p)
    if len(paths) > 50000: raise RuntimeError('Too many artifact paths')
for name in scopes:
    scope = os.fsencode(name)
    if os.path.commonpath([root, os.path.realpath(scope)]) != root:
        raise RuntimeError('Artifact scope leaves the workspace')
    add_path(scope)
    if os.path.isdir(scope) and not os.path.islink(scope):
        for base, dirs, files in os.walk(scope, followlinks=False):
            dirs[:] = sorted(d for d in dirs if d != b'.git')
            for name in sorted(dirs + files): add_path(os.path.join(base, name))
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
    if stat.S_ISDIR(s.st_mode): h.update(b'directory\0'); continue
    if not stat.S_ISREG(s.st_mode): raise RuntimeError('Unsupported artifact file')
    total += s.st_size
    if s.st_size > 33554432 or total > 268435456: raise RuntimeError('Artifact exceeds fingerprint budget')
    with open(p, 'rb') as f:
        for chunk in iter(lambda: f.read(1048576), b''): h.update(chunk)
    h.update(b'\0')
print(h.hexdigest())
""".trimIndent()
    }
}
