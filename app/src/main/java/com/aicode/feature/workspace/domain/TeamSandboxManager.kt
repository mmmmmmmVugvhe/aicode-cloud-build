package com.aicode.feature.workspace.domain

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * 团队沙箱：为并行子代理会话提供项目级写隔离。
 *
 * 设计要点（承接上一轮复盘结论）：
 * - 「项目级快照 + 变更清单」，不做全盘克隆：仅对启用 sandbox 的子会话，
 *   复制该项目工作区根目录到 filesDir/team-sandboxes/<runId>/；
 * - 容器引擎对 projectPath 做 `-b <root>:/root/workspace` 绑定，因此只要子会话的
 *   workspacePath 指向沙箱根，Bash/命令执行即天然隔离；
 * - 文件工具走 [WorkspacePathMapper]，通过协程上下文元素 [SandboxPathOverride]
 *   在子代理运行协程内把宿主根重定向到沙箱根；
 * - 子会话完成后按创建时 manifest 合并回真实工作区（mtime+size 双判），冲突文件
 *   以 .sandbox-conflict 后缀保留双方版本。
 */
@Singleton
class TeamSandboxManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val baseDir: File
        get() = File(context.filesDir, "team-sandboxes")

    /** 沙箱根目录；runId 使用子会话 id。 */
    fun sandboxRoot(runId: String): File = File(baseDir, runId)

    /**
     * 创建沙箱：递归复制 sourceRoot 到沙箱目录并生成 manifest.json。
     * 返回沙箱根的宿主绝对路径。
     */
    suspend fun createSandbox(runId: String, sourceRoot: File): String = withContext(Dispatchers.IO) {
        val dest = sandboxRoot(runId)
        if (dest.exists()) dest.deleteRecursively()
        dest.mkdirs()
        val manifest = JSONObject()
        sourceRoot.copyRecursivelyTracked(dest, relativeBase = sourceRoot, manifest = manifest)
        File(dest, MANIFEST_NAME).writeText(manifest.toString())
        dest.absolutePath
    }

    /**
     * 合并回真实工作区。仅 COMPLETED 的子会话调用。
     * 返回 [MergeResult]；无论如何清理沙箱目录。
     */
    suspend fun mergeBack(
        runId: String,
        sandboxRoot: String,
        realRoot: String,
        onCompleted: Boolean,
    ): MergeResult = withContext(Dispatchers.IO) {
        if (!onCompleted) {
            // FAILED：半成品丢弃，仅清理
            deleteSandbox(runId)
            return@withContext MergeResult(0, 0, emptyList())
        }
        val manifest = runCatching {
            JSONObject(File(sandboxRoot, MANIFEST_NAME).takeIf { it.exists() }?.readText() ?: "{}")
        }.getOrDefault(JSONObject())

        var copied = 0
        var overwritten = 0
        val conflicts = mutableListOf<String>()

        val sandboxDir = File(sandboxRoot)
        val realDir = File(realRoot)
        sandboxDir.walkTopDown().onEnter { it.name !in EXCLUDED_DIRS }.filter { it.isFile && it.name != MANIFEST_NAME }.forEach { file ->
            val rel = file.relativeTo(sandboxDir).invariantSeparatorsPath
            val target = File(realDir, rel)
            val changedHere = isChangedVsManifest(file, manifest.optJSONObject(rel))
            val existedBefore = manifest.optJSONObject(rel) != null

            if (!target.exists()) {
                target.parentFile?.mkdirs()
                file.copyTo(target, overwrite = true)
                copied++
            } else if (existedBefore && !changedHere) {
                // 沙箱内未改动，跳过，避免覆盖父会话在沙箱创建后的更新
                return@forEach
            } else {
                val realChanged = isChangedVsManifest(target, manifest.optJSONObject(rel))
                if (realChanged && changedHere) {
                    val conflictFile = File(target.parentFile, "${target.name}.sandbox-conflict")
                    file.copyTo(conflictFile, overwrite = true)
                    conflicts += rel
                } else {
                    file.copyTo(target, overwrite = true)
                    overwritten++
                }
            }
        }

        deleteSandbox(runId)
        MergeResult(copied = copied, overwritten = overwritten, conflicts = conflicts)
    }

    /** 删除沙箱目录（FAILED / 手动回收用）。 */
    suspend fun deleteSandbox(runId: String): Unit = withContext(Dispatchers.IO) {
        sandboxRoot(runId).deleteRecursively()
    }

    private fun isChangedVsManifest(file: File, entry: JSONObject?): Boolean {
        if (entry == null) return true // manifest 中没有，视为新建文件
        if (!file.exists()) return true
        val size = Files.size(file.toPath().toRealPathOrNull() ?: file.toPath())
        val mtime = Files.getLastModifiedTime(file.toPath()).toMillis()
        return size != entry.optLong("size", -1L) || mtime != entry.optLong("mtime", -1L)
    }

    private fun Path.toRealPathOrNull(): Path? = runCatching {
        toRealPath(LinkOption.NOFOLLOW_LINKS)
    }.getOrNull()

    private fun File.copyRecursivelyTracked(
        destRoot: File,
        relativeBase: File,
        manifest: JSONObject,
    ) {
        if (!isDirectory) return
        listFiles()?.sortedBy { it.name }?.forEach { child ->
            if (child.isDirectory && child.name in EXCLUDED_DIRS) return@forEach
            val dest = File(destRoot, child.relativeTo(relativeBase).path)
            if (child.isDirectory) {
                dest.mkdirs()
                child.copyRecursivelyTracked(dest, relativeBase, manifest)
            } else {
                child.copyTo(dest, overwrite = true)
                val entry = JSONObject()
                    .put("size", dest.length())
                    .put("mtime", dest.lastModified())
                manifest.put(child.relativeTo(relativeBase).invariantSeparatorsPath, entry)
            }
        }
    }

    data class MergeResult(
        val copied: Int,
        val overwritten: Int,
        val conflicts: List<String>,
    ) {
        fun summary(): String = buildString {
            append("沙箱合并完成：新增 ${copied} 个文件，覆盖 ${overwritten} 个文件")
            if (conflicts.isNotEmpty()) {
                append("，冲突 ${conflicts.size} 个（已保存为 *.sandbox-conflict）：${conflicts.joinToString()}")
            }
        }
    }

    private companion object {
        const val MANIFEST_NAME = ".sandbox-manifest.json"
        // 沙箱复制/合并跳过可重建的大目录（build/.git 等），避免整棵产物树拖慢创建与合并。
        val EXCLUDED_DIRS = setOf(".git", "build", ".gradle", "node_modules", ".idea", "out", "dist", "target", "caches")
    }
}

/**
 * 协程级沙箱路径覆盖：安装到子代理运行协程后，文件工具经
 * [WorkspacePathMapper] 解析宿主根时会被重定向到沙箱根。
 */
class SandboxPathOverride(private val sandboxRoot: String) : ThreadContextElement<String?> {

    override val key: CoroutineContext.Key<*> get() = Key

    override fun updateThreadContext(context: CoroutineContext): String? {
        val old = CURRENT.get()
        CURRENT.set(sandboxRoot)
        return old
    }

    override fun restoreThreadContext(context: CoroutineContext, oldSideState: String?) {
        CURRENT.set(oldSideState)
    }

    companion object Key : CoroutineContext.Key<SandboxPathOverride> {
        private val CURRENT = ThreadLocal<String?>()

        /** 当前协程线程上的沙箱根；未安装时返回 null。 */
        fun current(): String? = CURRENT.get()

        /** 便捷包装：在协程内 withContext(SandboxPathOverride(root)) { ... } 使用。 */
        suspend inline fun <T> withSandbox(sandboxRoot: String, crossinline block: suspend () -> T): T {
            val element = SandboxPathOverride(sandboxRoot)
            return withContext(coroutineContext + element) { block() }
        }
    }
}
