package com.aicode.feature.workspace.domain

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 历史会话空沙箱目录的清理器。当前沙箱模式已改为复用真实工作区，不再绑定此目录；
 * 保留此类仅用于删除旧版本遗留的 session-sandboxes 目录。
 */
@Singleton
class SessionSandboxManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val baseDir: File
        get() = File(context.filesDir, "session-sandboxes")

    fun sandboxRoot(sessionId: String): String = dirFor(sessionId).absolutePath

    suspend fun ensure(sessionId: String): String = withContext(Dispatchers.IO) {
        val dir = dirFor(sessionId)
        if (!dir.exists() && !dir.mkdirs()) {
            error("无法创建会话沙箱: ${dir.absolutePath}")
        }
        dir.absolutePath
    }

    suspend fun clear(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        val dir = dirFor(sessionId)
        val deleted = !dir.exists() || dir.deleteRecursively()
        if (deleted && !dir.mkdirs()) {
            error("无法清空会话沙箱: ${dir.absolutePath}")
        }
        deleted
    }

    suspend fun delete(sessionId: String) {
        withContext(Dispatchers.IO) {
            dirFor(sessionId).deleteRecursively()
        }
    }

    suspend fun deleteAll(sessionIds: Collection<String>) {
        sessionIds.forEach { delete(it) }
    }

    private fun dirFor(sessionId: String): File {
        val safeId = sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "unknown" }
        return File(baseDir, safeId)
    }
}
