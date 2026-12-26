package com.aicode.feature.agent.presentation.component

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.Image as ComposeImage
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.aicode.R
import com.aicode.core.theme.Brand
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.LocalImageViewer
import com.aicode.core.ui.ThumbnailCache
import com.aicode.core.util.ApkInstaller
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.workspace.domain.FileAccessProvider
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Image
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 附件缩略图边长：一行一个文件时左侧的小图，够看清是截图还是照片即可。 */
private val AttachmentThumbSize = 44.dp

/**
 * 已发送 / 已生成附件的列表：**一行一个文件**。
 *
 * 每行是「左侧缩略图（图片放真缩略图，其余按类型给图标）+ 文件名 + 大小 · 容器路径」，
 * 整行可点。不再用横向滚动的方形卡片带：76dp 的格子里文件名必被截断，多个文件还得左右滑，
 * 一行一个才能一眼看清发的是哪几份。
 *
 * 点击语义：图片一律走内置全屏查看器（隐式依赖组合树上层提供 [LocalImageViewer]，聊天区都满足）；
 * 非图片用调用方给的 [onClick] —— 工具卡片传的是「系统 app 打开」，助手气泡不传即不可点。
 */
@Composable
internal fun MessageAttachmentList(
    attachments: List<AgentAttachment>,
    onClick: ((AgentAttachment) -> Unit)? = null
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        attachments.forEach { attachment ->
            MessageAttachmentRow(attachment = attachment, onClick = onClick)
        }
    }
}

@Composable
private fun MessageAttachmentRow(
    attachment: AgentAttachment,
    onClick: ((AgentAttachment) -> Unit)? = null
) {
    val viewer = LocalImageViewer.current
    val handler: (() -> Unit)? = if (attachment.isImage) {
        { viewer.show(attachment.toViewerRequest()) }
    } else if (onClick != null) {
        { onClick(attachment) }
    } else {
        null
    }
    val fallbackName = stringResource(R.string.common_file)
    val name = attachment.fileName.ifBlank { fallbackName }
    // 读屏与长按提示用：图片是「预览」，其它是「打开」，两者落到的地方不一样。
    val actionLabel = if (attachment.isImage) {
        stringResource(R.string.chat_attachment_preview, name)
    } else {
        stringResource(R.string.chat_attachment_open, name)
    }
    // 次要信息：大小 + 容器路径。路径对「AI 发过来的文件」是关键信息（能直接在终端/编辑器里找到），
    // 整行放不下时靠省略号截断，不换行。
    val meta = remember(attachment.sizeBytes, attachment.containerPath) {
        listOf(formatBytes(attachment.sizeBytes), attachment.containerPath)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
    }
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = chatMutedSurfaceColor(),
        modifier = Modifier
            .fillMaxWidth()
            // 先裁圆角再挂 clickable：涟漪才会被裁在圆角内，不会溢出成直角方块
            .clip(RoundedCornerShape(Radius.md))
            .then(
                if (handler != null) {
                    Modifier.clickable(onClickLabel = actionLabel, onClick = handler)
                } else {
                    Modifier
                }
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            AttachmentThumb(attachment = attachment)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            // 有动作才给指示箭头：不可点的行不该长得像能点（如助手气泡里的非图片附件）
            if (handler != null) {
                Icon(
                    FeatherIcons.ChevronRight,
                    contentDescription = null,
                    tint = Brand.IconGray,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun AttachmentThumb(attachment: AgentAttachment) {
    Surface(
        shape = RoundedCornerShape(Radius.sm),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.size(AttachmentThumbSize)
    ) {
        if (attachment.isImage) {
            AttachmentImageThumb(attachment = attachment)
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    FeatherIcons.FileText,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun AttachmentImageThumb(attachment: AgentAttachment) {
    ThumbnailContent(
        load = rememberHostThumbnail(attachment.localPath, attachment.containerPath),
        contentDescription = attachment.fileName.ifBlank { stringResource(R.string.common_image_preview) },
        modifier = Modifier.fillMaxSize()
    )
}

/**
 * 聊天卡片读取容器路径所需的 [FileAccessProvider]：与 ViewModel 注入的是同一个 Hilt 单例
 * （[com.aicode.feature.workspace.domain.DelegatingFileAccess]，按当前执行后端转发）。
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ChatFileAccessEntryPoint {
    fun fileAccess(): FileAccessProvider
}

/**
 * 取当前进程的 [FileAccessProvider]。工具卡片手上只有容器路径（`/root/workspace/...`），
 * 必须经它落到宿主文件才能解码；拿不到时（非 Hilt 进程、预览、单测）返回 null，
 * 调用方退回宿主路径直读，失败落到占位而不是崩。
 */
@Composable
internal fun rememberChatFileAccess(): FileAccessProvider? {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                ChatFileAccessEntryPoint::class.java
            ).fileAccess()
        }.getOrNull()
    }
}

/** 缩略图三态：骨架（还在读盘解码）/ 真图 / 失败占位。 */
internal sealed interface ThumbnailLoad {
    object Loading : ThumbnailLoad
    object Failed : ThumbnailLoad
    data class Ready(val bitmap: ImageBitmap) : ThumbnailLoad
}

/** 缩略图源文件上限：超过就不为一张小图去下载（远程模式）或解码整份大文件。 */
private const val THUMBNAIL_MAX_SOURCE_BYTES = 24L * 1024 * 1024

/** 宿主本地路径的缩略图：命中 [ThumbnailCache] 时直接给真图，不闪占位。 */
@Composable
internal fun rememberHostThumbnail(path: String, fallbackContainerPath: String? = null): ThumbnailLoad {
    val fileAccess = rememberChatFileAccess()
    // 状态按 path 重新 remember：列表回收复用同一个组合位时，路径一变必须回到骨架，
    // 否则会把上一张图挂在新路径上。
    val state = remember(path, fallbackContainerPath) {
        mutableStateOf<ThumbnailLoad>(path.takeIf { it.isNotBlank() }?.let { ThumbnailCache.peek(it) }?.let { ThumbnailLoad.Ready(it) } ?: ThumbnailLoad.Loading)
    }
    LaunchedEffect(path, fallbackContainerPath, fileAccess) {
        if (state.value is ThumbnailLoad.Ready) return@LaunchedEffect
        var load = withContext(Dispatchers.IO) { loadHostThumbnail(path) }
        if (load is ThumbnailLoad.Failed && !fallbackContainerPath.isNullOrBlank()) {
            load = withContext(Dispatchers.IO) { loadContainerThumbnail(fallbackContainerPath, fileAccess) }
        }
        state.value = load
    }
    return state.value
}

/** 容器路径的缩略图：先经 [FileAccessProvider.copyToLocal] 落到宿主文件，再走同一套解码与缓存。 */
@Composable
internal fun rememberContainerThumbnail(path: String): ThumbnailLoad {
    val fileAccess = rememberChatFileAccess()
    val state = remember(path, fileAccess) { mutableStateOf<ThumbnailLoad>(ThumbnailLoad.Loading) }
    LaunchedEffect(path, fileAccess) {
        state.value = withContext(Dispatchers.IO) { loadContainerThumbnail(path, fileAccess) }
    }
    return state.value
}

private fun loadHostThumbnail(path: String): ThumbnailLoad {
    if (path.isBlank()) return ThumbnailLoad.Failed
    val file = File(path)
    if (!file.isFile || file.length() <= 0L) return ThumbnailLoad.Failed
    return ThumbnailCache.load(path)?.let { ThumbnailLoad.Ready(it) } ?: ThumbnailLoad.Failed
}

private fun loadContainerThumbnail(path: String, fileAccess: FileAccessProvider?): ThumbnailLoad {
    if (path.isBlank()) return ThumbnailLoad.Failed
    if (fileAccess == null) return loadHostThumbnail(path)
    return runCatching {
        if (!fileAccess.isFile(path)) return@runCatching ThumbnailLoad.Failed
        if (fileAccess.fileSize(path) > THUMBNAIL_MAX_SOURCE_BYTES) return@runCatching ThumbnailLoad.Failed
        loadHostThumbnail(fileAccess.copyToLocal(path).absolutePath)
    }.getOrDefault(ThumbnailLoad.Failed)
}

/** 缩略图内容：骨架块 / 真图 / 失败占位三态共用一处，尺寸与圆角由调用方给。 */
@Composable
internal fun ThumbnailContent(
    load: ThumbnailLoad,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.Center
) {
    when (load) {
        is ThumbnailLoad.Ready -> ComposeImage(
            bitmap = load.bitmap,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            alignment = alignment,
            modifier = modifier
        )
        ThumbnailLoad.Loading -> Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
        )
        ThumbnailLoad.Failed -> Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                FeatherIcons.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/**
 * 打开已发送的非图片附件（用系统 app）。默认空实现，与 `LocalImageViewer` 同一套路 ——
 * 卡片渲染在 `ToolMessageBody` 这类中间层，用 CompositionLocal 避免一路加回调参数、
 * 免去中间层为转发 lambda 改签名。
 */
fun interface AttachmentOpener {
    fun open(attachment: AgentAttachment)
}

internal val LocalAttachmentOpener = staticCompositionLocalOf<AttachmentOpener> { AttachmentOpener { } }

/**
 * 用系统对应 app 打开附件文件（FileProvider 授权 URI）。
 *
 * 卡片记录的 [AgentAttachment.localPath] 不保证仍然有效：远程 SSH 模式下它是 `copyToLocal` 的临时副本
 * （进程重启或系统清缓存后消失），外部本地目录工作区、自定义挂载源的文件又落在 FileProvider 声明的目录树之外。
 * 因此失效时退回 [AgentAttachment.containerPath] 经 [fileAccess] 重取，重取到的路径仍无法授权时
 * 再复制进 cacheDir（已由 cache-path 覆盖）分享。文件确实不存在与最终无法分享分别提示，不再混用一句文案。
 */
internal suspend fun openSentAttachment(
    context: Context,
    attachment: AgentAttachment,
    fileAccess: FileAccessProvider
) {
    val local = withContext(Dispatchers.IO) { resolveLocalFile(attachment, fileAccess) }
    if (local == null) {
        Toast.makeText(context, context.getString(R.string.chat_open_file_missing), Toast.LENGTH_SHORT).show()
        return
    }
    // APK 安装包：统一走 ApkInstaller（含「允许安装未知应用」的授权判定与设置页引导）。
    // 外部本地目录工作区、自定义挂载源的文件不在 FileProvider 目录树内，先拷进 cacheDir 再授权。
    if (isApk(attachment)) {
        val installable = withContext(Dispatchers.IO) {
            if (isShareable(context, local)) local else copyToShareCache(context, local)
        }
        if (installable == null) {
            Toast.makeText(context, context.getString(R.string.chat_open_file_unshareable), Toast.LENGTH_SHORT).show()
            return
        }
        when (ApkInstaller.install(context, installable)) {
            ApkInstaller.Result.STARTED -> Unit
            ApkInstaller.Result.NEED_PERMISSION -> {
                Toast.makeText(context, context.getString(R.string.chat_open_apk_permission), Toast.LENGTH_LONG).show()
                if (!ApkInstaller.openInstallPermissionSettings(context)) {
                    Toast.makeText(context, context.getString(R.string.chat_open_file_no_app), Toast.LENGTH_SHORT).show()
                }
            }
            ApkInstaller.Result.NO_HANDLER ->
                Toast.makeText(context, context.getString(R.string.chat_open_file_no_app), Toast.LENGTH_SHORT).show()
        }
        return
    }
    val shareable = withContext(Dispatchers.IO) {
        if (isShareable(context, local)) local else copyToShareCache(context, local)
    }
    val uri = shareable?.let {
        runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) }.getOrNull()
    }
    if (uri == null) {
        Toast.makeText(context, context.getString(R.string.chat_open_file_unshareable), Toast.LENGTH_SHORT).show()
        return
    }
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, attachment.mimeType.ifBlank { "*/*" })
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(context, context.getString(R.string.chat_open_file_no_app), Toast.LENGTH_SHORT).show()
    }
}

/** 卡片记录的宿主路径失效（远程临时副本被清、文件被删或移动）时，退回容器路径重取。 */
private suspend fun resolveLocalFile(attachment: AgentAttachment, fileAccess: FileAccessProvider?): File? {
    attachment.localPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }?.let { return it }
    val containerPath = attachment.containerPath
    if (fileAccess == null || containerPath.isBlank()) return null
    return runCatching { fileAccess.copyToLocal(containerPath) }.getOrNull()?.takeIf { it.isFile }
}

/** 另存的图片统一落在相册的 Pictures/AiCode 下。 */
private const val GALLERY_SUBDIR = "AiCode"

/**
 * 把已发送的图片附件另存到系统相册，返回成功张数。
 *
 * Android 10+ 走 MediaStore 分区存储（无需权限）；更低版本写公共 Pictures 目录
 * （清单已声明 WRITE_EXTERNAL_STORAGE，targetSdk 28 下为安装期授权）。
 */
internal suspend fun saveImagesToGallery(
    context: Context,
    attachments: List<AgentAttachment>,
    fileAccess: FileAccessProvider?
): Int = withContext(Dispatchers.IO) {
    var saved = 0
    attachments.forEach { attachment ->
        val source = resolveLocalFile(attachment, fileAccess) ?: return@forEach
        if (runCatching { copyIntoGallery(context, source, attachment) }.getOrDefault(false)) saved++
    }
    saved
}

private fun copyIntoGallery(context: Context, source: File, attachment: AgentAttachment): Boolean {
    val name = attachment.fileName.ifBlank { source.name }
    val mime = attachment.mimeType.ifBlank { "image/*" }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$GALLERY_SUBDIR")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        val ok = try {
            val copied = resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(source).use { input -> input.copyTo(out) }
                true
            } ?: false
            if (copied) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null) > 0
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
        if (!ok) runCatching { resolver.delete(uri, null, null) }
        return ok
    }
    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), GALLERY_SUBDIR)
    if (!dir.isDirectory && !dir.mkdirs()) return false
    val base = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "")
    var target = File(dir, name)
    var seq = 1
    while (target.exists()) {
        val candidate = if (ext.isEmpty()) "$base ($seq)" else "$base ($seq).$ext"
        target = File(dir, candidate)
        seq++
    }
    source.copyTo(target, overwrite = false)
    MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mime), null)
    return true
}

/** 路径落在 FileProvider 声明的目录树内时可直接授权；不能就抛异常，故按能否取到 URI 判定。 */
private fun isShareable(context: Context, file: File): Boolean =
    runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file) }.isSuccess

/**
 * 把无法直接授权的文件（外部本地目录工作区、自定义挂载源、SD 卡等）复制进 cacheDir 再分享。
 * 目标目录按源路径散列分隔：既避开同名文件互相覆盖，也不把散列值挂进分享出去的文件名。
 */
private fun copyToShareCache(context: Context, source: File): File? = runCatching {
    val dir = File(File(context.cacheDir, SHARE_CACHE_DIR), source.absolutePath.hashCode().toString())
    dir.mkdirs()
    val target = File(dir, source.name.ifBlank { "file" })
    source.copyTo(target, overwrite = true)
    target
}.getOrNull()

private const val SHARE_CACHE_DIR = "sent_files"

private fun isApk(attachment: AgentAttachment): Boolean {
    if (attachment.mimeType.equals("application/vnd.android.package-archive", ignoreCase = true)) return true
    val name = attachment.fileName.lowercase()
    return name.endsWith(".apk") || name.endsWith(".apks") || name.endsWith(".xapk")
}
