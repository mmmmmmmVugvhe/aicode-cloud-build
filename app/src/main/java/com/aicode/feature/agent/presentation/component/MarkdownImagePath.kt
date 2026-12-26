package com.aicode.feature.agent.presentation.component

/** `file://` 前缀剥成纯路径（`file:///a/b.png` → `/a/b.png`），供 copyToLocal/resolveFile 解析。 */
internal fun normalizeMarkdownImagePath(link: String): String {
    val t = link.trim()
    return if (t.startsWith("file://")) t.removePrefix("file://") else t
}
