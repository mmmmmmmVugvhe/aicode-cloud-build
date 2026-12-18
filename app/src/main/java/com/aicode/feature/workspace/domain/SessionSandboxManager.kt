package com.aicode.feature.workspace.domain

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 会话级空沙箱：每个根会话一个私有 ext4 目录，供本地 PRoot 容器绑定为 ~/workspace。
 * 目录不复制真实工作区；会话切回执行模式后仍保留，删除会话时清理。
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
