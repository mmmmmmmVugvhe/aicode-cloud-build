package com.aicode.feature.agent.domain.team

/** A lexical allowlist for native file edits. Shell execution is serialized at workspace scope;
 * this allowlist intentionally does not claim to sandbox arbitrary programs or symlinks. */
object TeamWriteScope {
    private fun normalize(value: String, localRootHomeAlias: Boolean = false): String? {
        val absolute = when {
            value.startsWith("~/") -> (if (localRootHomeAlias) "/root/" else "/~/") + value.removePrefix("~/")
            value.startsWith("/") -> value
            else -> return null
        }
        val parts = mutableListOf<String>()
        for (part in absolute.split('/')) when (part) {
            "", "." -> Unit
            ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
            else -> { if ('\u0000' in part || '\\' in part) return null; parts.add(part) }
        }
        return "/" + parts.joinToString("/")
    }

    fun allows(workspace: String, declared: List<String>, path: String, localRootHomeAlias: Boolean = false): Boolean {
        val root = normalize(workspace, localRootHomeAlias)?.trimEnd('/') ?: return false
        val target = normalize(if (path.startsWith('/') || path.startsWith("~/")) path else "$root/$path", localRootHomeAlias) ?: return false
        if (!target.startsWith("$root/")) return false
        return declared.any { scope ->
            if (scope.startsWith('/') || scope.startsWith('~') || scope.split('/').any { it == ".." }) false
            else {
                val allowed = normalize("$root/$scope")?.trimEnd('/')
                allowed != null && (target == allowed || target.startsWith("$allowed/"))
            }
        }
    }
}
