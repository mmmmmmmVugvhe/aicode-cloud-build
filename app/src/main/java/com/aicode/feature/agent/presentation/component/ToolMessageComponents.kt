package com.aicode.feature.agent.presentation.component

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Construction
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aicode.core.theme.Brand
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.LocalImageViewer
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.core.ui.ExpandableChevronIcon
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.ChevronUp
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.Database
import compose.icons.feathericons.Edit3
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Globe
import compose.icons.feathericons.HelpCircle
import compose.icons.feathericons.Image
import compose.icons.feathericons.Search
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.aicode.R

internal val DiffAddBg: Color
    @Composable get() = MaterialTheme.semanticColors.diffAddBg

internal val DiffAddText: Color
    @Composable get() = MaterialTheme.semanticColors.diffAdd

internal val DiffRemoveBg: Color
    @Composable get() = MaterialTheme.semanticColors.diffRemoveBg

internal val DiffRemoveText: Color
    @Composable get() = MaterialTheme.semanticColors.diffRemove

/** viewImage 缩略图条：缩略图 64dp 方形，文字列略宽以便放下文件名。 */
private val ViewImageThumbSize = 64.dp
private val ViewImageItemWidth = 104.dp

/** 画廊格尺寸与列数：2×2 网格。 */
private val GalleryCellWidth = 140.dp
private val GalleryCellHeight = 90.dp
private const val GALLERY_COLUMNS = 2

internal const val DIFF_COLLAPSE_THRESHOLD = 20
internal const val TOOL_SECTION_LINE_LIMIT = 20

/** 工具「指令 / 结果」展开窗口的最大高度：超出后在窗口内滚动，不再无限撑高。 */
private val ToolSectionMaxHeight = 240.dp

/** 工具窗口底部渐隐遮罩高度（仅当内容还可继续下滚时显示）。 */
private val ToolSectionFadeHeight = 24.dp

/**
 * 工具消息（DSH 扁平行）：一行「工具图标 + 工具名 + 路径 + 增删统计 + 箭头」，行上方一条
 * 1px 细线做分隔，不再套描边卡片；点击展开查看「指令 / 结果」，或对 editFile / writeFile
 * 展开为白底描边的差异卡（头部路径 + 复制，页脚增删统计）。
 *
 * 状态不再只用颜色表达：运行中图标脉冲、失败额外挂一个警示图标，读屏另有状态语义。
 * [liveOutput] 非空时进入「实时输出」模式：显示逐行累积输出。
 *
 * 展开态由 [expandedOverride] + [onExpandedChange] 受控（宿主持久化，见
 * [com.aicode.feature.agent.presentation.AIAgentViewModel.toolExpansionOverrides]）：
 * 从前用 `remember(message.id)` 存在这里，item 滚出视口被 LazyColumn 回收、或全屏路由
 * 把整棵聊天组合 dispose 后就会缩回默认态。null 表示用户还没手动开关过——此时**默认收起**，
 * 所有工具（含差异卡、待办卡）一视同仁，看细节要点开。
 */
@Composable
internal fun ToolMessageBody(
    message: AgentUIMessage,
    liveOutput: String? = null,
    expandedOverride: Boolean? = null,
    onExpandedChange: ((Boolean) -> Unit)? = null,
    onToggle: (() -> Unit)? = null
) {
    val running = message.isToolRunning(liveOutput)
    val isViewImage = message.toolName.equals("viewImage", ignoreCase = true)
    val isGalleryTool = message.toolName.equals("sendFile", ignoreCase = true) ||
        message.toolName.equals("generateImage", ignoreCase = true)
    // produceState 的 key 只重启任务，不重置 value；组合 key 同时隔离旧输入的结果。
    val metadata by key(message.id, message.content, message.toolName, message.isError, running) {
        produceState<ToolMessageMetadata?>(initialValue = null) {
            value = withContext(Dispatchers.Default) {
                ToolMessageMetadata(
                    edit = if (!running && !message.isError &&
                        (message.toolName == "editFile" || message.toolName == "writeFile")
                    ) parseEditDiff(message.content) else null,
                    todo = if (message.toolName == "todo" && !running && !message.isError) {
                        parseTodoResult(message.content)
                    } else null,
                    webSearch = if (message.toolName == "websearch" && !running && !message.isError) {
                        parseWebSearchResult(message.content)
                    } else null,
                    // task 的卡片连「派发中」也要显示（此时结果还没到，只有参数），故不受 running 限制。
                    subAgent = if (message.toolName == "task" && !message.isError) {
                        parseSubAgentDispatch(message.toolArgs, message.content)
                    } else null,
                    notifications = if (!running) parseToolNotifications(message.content) else emptyList(),
                    hasResult = !running && hasToolResult(message.content),
                    resultImagePaths = if (isViewImage && !running && !message.isError) {
                        extractResultImagePaths(message.content)
                    } else emptyList()
                )
            }
        }
    }
    val argumentMetadata by key(message.id, message.toolArgs, message.toolName) {
        produceState<ToolArgumentMetadata?>(initialValue = null) {
            value = withContext(Dispatchers.Default) {
                val imagePaths = extractImagePathArgs(message.toolArgs)
                ToolArgumentMetadata(
                    hint = toolArgHint(message.toolArgs),
                    path = extractFilePathArg(message.toolArgs),
                    hasArgs = hasToolArgs(message.toolArgs),
                    imagePaths = imagePaths,
                    pendingImages = if (isGalleryTool) {
                        buildPendingGalleryImages(message.toolName, imagePaths, message.toolArgs)
                    } else emptyList()
                )
            }
        }
    }
    val edit = metadata?.edit
    val todoData = metadata?.todo
    val argHint = argumentMetadata?.hint
    val notifications = metadata?.notifications.orEmpty()

    val hasLiveOutput = !liveOutput.isNullOrBlank()
    // 参数/结果 JSON 一律收成一行「查看参数」，点开才渲染；运行中也不自动弹开。
    var paramsExpanded by remember(message.id) { mutableStateOf(false) }
    val hasParams = argumentMetadata?.hasArgs == true || metadata?.hasResult == true || hasLiveOutput
    val paramsText by key(
        message.id, message.toolArgs, message.content, message.toolName,
        message.isError, running, paramsExpanded
    ) {
        produceState<ToolParamsText?>(initialValue = null) {
            if (!paramsExpanded) return@produceState
            value = withContext(Dispatchers.Default) {
                ToolParamsText(
                    args = formatToolArgs(message.toolArgs),
                    result = if (running) null else formatToolResult(message.content)
                )
            }
        }
    }
    val liveTail = remember(liveOutput) { liveOutput?.takeLastLines(TOOL_SECTION_LINE_LIMIT) }

    // 标题行下方常显的图片卡片：viewImage 的缩略图条、sendFile / generateImage 的画廊。
    val viewImagePaths = argumentMetadata?.imagePaths.orEmpty()
        .ifEmpty { metadata?.resultImagePaths.orEmpty() }
    val hasViewImageStrip = isViewImage && viewImagePaths.isNotEmpty()
    val galleryImages = message.attachments.filter { it.isImage }
    val pendingImages = if (running && isGalleryTool) argumentMetadata?.pendingImages.orEmpty() else emptyList()
    val hasGallery = isGalleryTool && (pendingImages.isNotEmpty() || galleryImages.isNotEmpty())
    val hideHeaderDetail = hasViewImageStrip || hasGallery

    // 工具行的展开态只管差异卡 / 待办卡 / 联网搜索卡；参数与结果走「查看参数」。
    val hasCard = edit != null || (todoData != null && todoData.items.isNotEmpty()) || metadata?.webSearch != null
    val expandable = hasCard
    // 工具调用一律默认收起（差异卡、待办卡也不例外）：要不要看细节由用户点开，
    // 手动开关过（expandedOverride 非 null）就以用户的选择为准。展开态由宿主保管，
    // 因此滚出视口、切页返回都不会再丢。
    val effectiveExpanded = expandedOverride == true

    val toolLabel = message.toolName ?: stringResource(R.string.common_tool)
    // 文件相关工具：从结构化 diff 或工具参数里取路径，统一按「工具名 + 路径 + 文件名」展示；
    // 图片工具由缩略图条 / 画廊自己带文件名，标题行不再重复一段被截断的路径。
    val filePath = when {
        edit != null -> edit.path
        hideHeaderDetail -> null
        else -> argumentMetadata?.path
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ChatStyle.toolRowMinHeight)
                .then(
                    if (expandable) Modifier.clickable {
                        onExpandedChange?.invoke(!effectiveExpanded)
                        onToggle?.invoke()
                    } else Modifier
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ToolStatusIcon(running = running, isError = message.isError, toolName = message.toolName)
            Spacer(Modifier.width(Spacing.sm))
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!filePath.isNullOrBlank()) {
                    Text(
                        text = toolLabel,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    // 路径段（可省略）+ 文件名段（永远完整，优先级最高）：等宽字，与代码卡头部一致
                    val monoLabel = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace
                    )
                    val pathDir = filePath.substringBeforeLast('/')
                    if (pathDir.isNotEmpty()) {
                        Text(
                            text = pathDir + "/",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = monoLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                    Text(
                        text = filePath.substringAfterLast('/'),
                        color = MaterialTheme.colorScheme.onSurface,
                        style = monoLabel,
                        maxLines = 1
                    )
                } else {
                    Text(
                        text = toolLabel,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!argHint.isNullOrBlank() && !hideHeaderDetail) {
                        Spacer(Modifier.width(Spacing.sm))
                        Text(
                            text = argHint,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }
            }
            if (running) {
                // 运行中的这条：行尾用统一的涟漪场景文案说明「正在做什么」。工具名在开始执行前
                // 就已到达（AgentEvent.ToolCallStarted），所以不必停在笼统的「执行中」；
                // 折叠态也看得见，不必展开才知道它在跑。
                // viewImage 的状态由缩略图条上的「正在看」角标表达，这里不再重复一行文案。
                if (!hasViewImageStrip) {
                    Spacer(Modifier.width(Spacing.sm))
                    RippleText(text = stringResource(toolRunningLabelRes(message.toolName)))
                }
            } else if (message.durationMillis != null) {
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = formatTaskDuration(message.durationMillis.toLong(), includeSubSeconds = true),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            if (edit != null) {
                DiffStat(added = edit.added, removed = edit.removed)
                Spacer(Modifier.width(Spacing.sm))
            }
            if (todoData != null && todoData.total > 0) {
                Text(
                    text = "${todoData.completed}/${todoData.total}",
                    color = if (todoData.completed == todoData.total) DiffAddText
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.width(Spacing.sm))
            }
            if (expandable) {
                ExpandableChevronIcon(
                    expanded = effectiveExpanded,
                    contentDescription = if (effectiveExpanded) stringResource(R.string.common_collapse_action) else stringResource(R.string.common_expand),
                    tint = Brand.IconGray,
                    size = 18.dp
                )
            }
        }
        if (hasViewImageStrip) {
            ViewImageStrip(paths = viewImagePaths, running = running)
        }
        if (hasGallery) {
            ImageGalleryCard(pending = pendingImages, images = galleryImages, running = running)
        }
        if (hasParams) {
            ParamsToggleRow(expanded = paramsExpanded, onToggle = { paramsExpanded = !paramsExpanded })
        }
        if (paramsExpanded) {
            val argsFull = paramsText?.args
            val resultText = paramsText?.result
            if (!argsFull.isNullOrBlank()) {
                Spacer(Modifier.height(Spacing.sm))
                ToolSection(label = stringResource(R.string.tool_instruction), content = argsFull)
            }
            if (!liveTail.isNullOrBlank()) {
                Spacer(Modifier.height(Spacing.sm))
                ToolSection(label = stringResource(R.string.tool_result), content = liveTail, live = true)
            } else if (!resultText.isNullOrBlank()) {
                Spacer(Modifier.height(Spacing.sm))
                ToolSection(label = stringResource(R.string.tool_result), content = resultText)
            }
        }
        if (hasCard) {
            AnimatedVisibility(
                visible = effectiveExpanded,
                enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
            ) {
                // 详情任务跟随 AnimatedVisibility 的内容生命周期，收起时保留至退出动画结束。
                val details by key(
                    message.id, message.content, message.toolName, message.isError, running
                ) {
                    produceState<ToolMessageDetails?>(initialValue = null, key1 = metadata) {
                        val prepared = metadata ?: return@produceState
                        value = withContext(Dispatchers.Default) {
                            ToolMessageDetails(
                                webSearch = prepared.webSearch,
                                diffCopyText = prepared.edit?.hunks?.joinToString("\n") { it.diff }
                            )
                        }
                    }
                }
                val webSearchData = details?.webSearch
                Column(
                    modifier = Modifier.pointerInput(message.id) {
                        detectDoubleTapToCollapse {
                            onExpandedChange?.invoke(false)
                            onToggle?.invoke()
                        }
                    }
                ) {
                if (todoData != null && todoData.items.isNotEmpty()) {
                    Spacer(Modifier.height(Spacing.xs))
                    TodoCard(items = todoData.items)
                } else if (webSearchData != null) {
                    Spacer(Modifier.height(Spacing.xs))
                    WebSearchResultCard(result = webSearchData)
                } else if (edit != null && details != null) {
                    // 差异卡：头部给路径与「复制」，页脚给增删统计（DSH 那块白底描边卡）
                    Spacer(Modifier.height(Spacing.xs))
                    ChatCodeCard(
                        title = edit.path.ifBlank { null },
                        copyText = details?.diffCopyText.orEmpty(),
                        footer = stringResource(
                            R.string.tool_changed_files_summary,
                            edit.added,
                            edit.removed,
                            if (edit.path.isBlank()) 0 else 1
                        )
                    ) {
                        Column {
                            edit.hunks.forEach { h -> DiffView(diff = h.diff, startLine = h.startLine) }
                            Spacer(Modifier.height(Spacing.xs))
                        }
                    }
                }
                }
            }
        }
        // 子代理派发卡片常显，不跟着「工具行展开」走：这是「谁在做什么、结果如何」的主信息，
        // 藏进折叠里就失去意义。原始参数/结果仍可通过展开工具行查看。
        metadata?.subAgent?.let { dispatch ->
            Spacer(Modifier.height(Spacing.xs))
            SubAgentDispatchCard(dispatch = dispatch)
        }
        if (notifications.isNotEmpty()) {
            Spacer(Modifier.height(Spacing.sm))
            notifications.forEach { ToolNotificationRow(it) }
        }
        // 文件列表：工具结束后常显在消息底部，一行一个文件，点击用系统 app 打开。
        // 图片附件已由画廊卡接管，这里只留非图片附件。
        if (!running && message.attachments.isNotEmpty()) {
            val opener = LocalAttachmentOpener.current
            val restAttachments = if (isGalleryTool) message.attachments.filterNot { it.isImage } else message.attachments
            if (restAttachments.isNotEmpty()) {
                MessageAttachmentList(
                    attachments = restAttachments,
                    onClick = { opener.open(it) }
                )
            }
        }
    }
}

private data class ToolMessageMetadata(
    val edit: EditDiff?,
    val todo: ParsedTodoResult?,
    val webSearch: ParsedWebSearchResult?,
    val subAgent: ParsedSubAgentDispatch?,
    val notifications: List<ToolNotificationInfo>,
    val hasResult: Boolean,
    val resultImagePaths: List<String>
)

private data class ToolArgumentMetadata(
    val hint: String?,
    val path: String?,
    val hasArgs: Boolean,
    val imagePaths: List<String>,
    val pendingImages: List<PendingGalleryImage>
)

private data class ToolMessageDetails(
    val webSearch: ParsedWebSearchResult?,
    val diffCopyText: String?
)

/** 「查看参数」展开后的 JSON 文本：指令与结果。 */
private data class ToolParamsText(val args: String?, val result: String?)

internal data class ToolNotificationInfo(val summary: String, val succeeded: Boolean, val isMessage: Boolean = false)

/**
 * 从工具结果 transport JSON 顶层的 `notifications` 字段提取搭车通知（后台任务/子代理完成）。
 * 该字段由 [com.aicode.feature.agent.domain.workflow.StatefulAgentWorkflow] 在 AI 忙碌时注入。
 */
internal fun parseToolNotifications(raw: String): List<ToolNotificationInfo> {
    val array = parseToolTransport(raw.withoutToolStatusPrefix())?.get("notifications") as? JsonArray
        ?: return emptyList()
    return array.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val summary = (obj["summary"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        val status = (obj["status"] as? JsonPrimitive)?.contentOrNull
        ToolNotificationInfo(
            summary = summary,
            succeeded = status == "completed",
            isMessage = status == "message"
        )
    }
}

/** 工具卡片底部的搭车通知提示条：状态点 + 摘要。 */
@Composable
private fun ToolNotificationRow(info: ToolNotificationInfo) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(
                    when {
                        info.isMessage -> MaterialTheme.colorScheme.primary
                        info.succeeded -> MaterialTheme.semanticColors.success
                        else -> MaterialTheme.colorScheme.error
                    }
                )
        )
        Text(
            text = info.summary,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun String.takeLastLines(maxLines: Int): String {
    if (maxLines <= 0 || isEmpty()) return ""
    var seen = 0
    for (i in lastIndex downTo 0) {
        if (this[i] == '\n' && ++seen == maxLines) {
            return substring(i + 1)
        }
    }
    return this
}

/**
 * 双击折叠检测：detectTapGestures 的 awaitFirstDown 默认 requireUnconsumed=true，
 * 而展开区内容包在 SelectionContainer / clickable 里会消费 down，导致首击被忽略、
 * 双击永远不触发。这里首击不要求未消费，只做「快速连点两次」判定。
 */
private suspend fun PointerInputScope.detectDoubleTapToCollapse(onDoubleTap: () -> Unit) {
    val viewConfig = viewConfiguration
    awaitEachGesture {
        val firstDown = awaitFirstDown(requireUnconsumed = false)
        // 两次点击期间若发生明显位移（用户在滑动），放弃双击判定
        if (!awaitTapOrSwipe(firstDown.id, firstDown.position, viewConfig.touchSlop)) return@awaitEachGesture
        val secondDown = withTimeoutOrNull(viewConfig.doubleTapTimeoutMillis) {
            awaitFirstDown(requireUnconsumed = false)
        } ?: return@awaitEachGesture
        if (secondDown.uptimeMillis - firstDown.uptimeMillis < viewConfig.doubleTapMinTimeMillis) {
            return@awaitEachGesture
        }
        if ((secondDown.position - firstDown.position).getDistance() > viewConfig.touchSlop) {
            return@awaitEachGesture
        }
        if (!awaitTapOrSwipe(secondDown.id, secondDown.position, viewConfig.touchSlop)) return@awaitEachGesture
        onDoubleTap()
    }
}

/** 等待指定指针抬起；期间若位移超过 slop（发生滑动），返回 false。 */
private suspend fun AwaitPointerEventScope.awaitTapOrSwipe(
    pointerId: PointerId,
    downPosition: Offset,
    slop: Float
): Boolean {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Main)
        val change = event.changes.firstOrNull { it.id == pointerId } ?: continue
        if ((change.position - downPosition).getDistance() > slop) return false
        if (!change.pressed) return true
    }
}

/**
 * 工具状态图标：按工具类型给出字形（文件 / 终端 / 搜索 / 任务…），并按状态着色——
 * 运行中脉冲、失败整枚图标转红、成功回到中性色（满屏绿色会抢注意力）。
 *
 * 失败不再额外挂一枚警示图标：行首图标格保持一枚字形，状态只由颜色与读屏语义表达，
 * 免得同一行出现两个图标、行首位置还随成败跳动。色弱用户靠 [statusLabel]（读屏）分辨成败。
 */
@Composable
internal fun ToolStatusIcon(running: Boolean, isError: Boolean, toolName: String?) {
    val tint = when {
        isError -> DiffRemoveText
        running -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val pulseAlpha = rememberChatInfiniteFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(animation = tween(650), repeatMode = RepeatMode.Reverse),
        label = "tool-status-pulse-alpha",
        enabled = running
    )
    val statusLabel = stringResource(
        when {
            running -> R.string.chat_tool_running
            isError -> R.string.chat_tool_failed
            else -> R.string.chat_tool_succeeded
        }
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = toolIcon(toolName),
            contentDescription = statusLabel,
            tint = tint,
            modifier = Modifier
                // 与思考行同一格宽：两行的图标中心与后续文字左边缘才对得齐
                .size(ChatStyle.rowIconSize)
                .graphicsLayer { alpha = pulseAlpha.value }
        )
    }
}

/** 工具名字形映射：键与 [com.aicode.feature.agent.domain.tool.ToolRegistry] 注册名一致（比对时忽略大小写）。 */
private fun toolIcon(toolName: String?): ImageVector = when (toolName?.lowercase()) {
    "editfile", "writefile", "generateimage" -> FeatherIcons.Edit3
    "readfile", "list", "sendfile" -> FeatherIcons.FileText
    "viewimage" -> FeatherIcons.Image
    "search", "websearch", "webfetch" -> FeatherIcons.Search
    "browser" -> FeatherIcons.Globe
    "bash", "terminal" -> FeatherIcons.Terminal
    "askuserquestion" -> FeatherIcons.HelpCircle
    "todo" -> FeatherIcons.Check
    "task" -> FeatherIcons.Cpu
    "memory" -> FeatherIcons.Database
    else -> FeatherIcons.Tool
}

/**
 * 工具执行中的场景文案：把工具名归成用户一眼能懂的「正在做什么」，供统一忙碌指示器
 * （[AgentBusyIndicator] / [RippleText]）使用。
 *
 * 键与 [toolIcon] 一致（工具注册名，忽略大小写）。归类原则是「用户视角」而不是「实现视角」：
 * 读文件与列目录都算「正在读取文件」，联网搜索与抓网页都算「正在联网搜索」。工具名在执行前
 * 就已到达（`AgentEvent.ToolCallStarted`），所以文案能跟着实际动作走，而不必停在「正在思考」。
 * MCP 动态注册工具、自定义工具等未归类的，一律回落 [R.string.chat_status_calling_tool]。
 */
@StringRes
internal fun toolRunningLabelRes(toolName: String?): Int = when (toolName?.lowercase()) {
    "editfile", "writefile" -> R.string.chat_status_editing_file
    "readfile", "list", "sendfile" -> R.string.chat_status_reading_file
    "viewimage" -> R.string.chat_status_viewing_image
    "search", "websearch", "webfetch" -> R.string.chat_status_searching_web
    "browser" -> R.string.chat_status_browsing_web
    "bash", "terminal" -> R.string.chat_status_running_command
    "askuserquestion" -> R.string.chat_status_asking_user
    "generateimage" -> R.string.chat_status_generating_image
    "todo" -> R.string.chat_status_updating_todo
    "task" -> R.string.chat_status_starting_subagent
    "memory" -> R.string.chat_status_reading_memory
    else -> R.string.chat_status_calling_tool
}

/**
 * 工具是否仍在执行：实时输出中，或结果仍是 pending 占位。
 * [AIChatPanel] 判定工具调用分组是否要保持展开时复用这一条，避免两处判定漂移。
 */
internal fun AgentUIMessage.isToolRunning(liveOutput: String?): Boolean =
    liveOutput != null ||
        content.startsWith(SessionUseCase.PENDING_TOOL_MARKER) ||
        content.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)

/**
 * 「N 次工具调用」分组头：DSH 把一轮任务里连续的工具调用折成一行，**默认收起**，
 * 点一下手动展开/收起（运行中也不自动弹开）。
 * 布局对齐思考行：左侧工具图标（锤子/施工） + 中间调用计数 + 折叠箭头。
 *
 * [running] 为真时给「N 次工具调用」这行文案本身走涟漪高光，表示这批调用还在跑。
 * 不再另挂三个跳动的点，也不在这里重复场景文案（「正在编辑文件」这类说的是**具体哪个工具**，
 * 展开后由每条工具行的运行状态给出，见 [ToolMessageBody]）。
 */
@Composable
internal fun ToolCallGroupHeader(
    count: Int,
    running: Boolean,
    durationMs: Long?,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = ChatStyle.toolRowMinHeight)
            .clip(RoundedCornerShape(ChatStyle.panelCorner))
            .clickable(
                // 无障碍：点这一行会展开还是收起，读屏能念出来（展开状态本身由 count 文本表达）
                onClickLabel = stringResource(
                    if (expanded) R.string.common_collapse_action else R.string.common_expand
                ),
                onClick = onToggle
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Outlined.Construction,
            contentDescription = null,
            tint = Brand.IconGray,
            modifier = Modifier.size(ChatStyle.rowIconSize)
        )
        Spacer(Modifier.width(Spacing.sm))
        // 权重挂在外层占位，涟漪画在文字自身的尺寸上：光带只扫「N 次工具调用」这几个字，
        // 不会在整行空白里慢慢爬（见 Modifier.rippleHighlight）。
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            RippleText(
                text = stringResource(R.string.chat_tool_calls_count, count),
                highlight = if (running) Color.White else null
            )
        }
        if (!running && durationMs != null) {
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = formatTaskDuration(durationMs, includeSubSeconds = true),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall
            )
            Spacer(Modifier.width(Spacing.sm))
        }
        ExpandableChevronIcon(
            expanded = expanded,
            contentDescription = if (expanded) stringResource(R.string.common_collapse_action) else stringResource(R.string.common_expand),
            tint = Brand.IconGray,
            size = 18.dp
        )
    }
}

/** 展开区的一段带小标题的内容块（如「指令」「结果」）：弱底等宽小面板，超出限高后在窗口内滚动。 */
@Composable
internal fun ToolSection(label: String, content: String, live: Boolean = false) {
    Text(
        text = label,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(Modifier.height(2.dp))

    val scrollState = rememberScrollState()
    var followLive by remember { mutableStateOf(true) }
    var displayedContent by remember { mutableStateOf(content) }
    LaunchedEffect(scrollState, live) {
        if (!live) return@LaunchedEffect
        scrollState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) followLive = false
        }
    }
    LaunchedEffect(scrollState, live) {
        if (!live) return@LaunchedEffect
        snapshotFlow { scrollState.isScrollInProgress to scrollState.canScrollForward }
            .collect { (scrolling, canScrollForward) ->
                if (!scrolling && !canScrollForward) followLive = true
            }
    }
    LaunchedEffect(content, live, followLive, scrollState.isScrollInProgress) {
        if (!live || (followLive && !scrollState.isScrollInProgress)) displayedContent = content
    }
    val fadeColor = MaterialTheme.colorScheme.background
    Box {
        ChatMonoPanel(
            modifier = Modifier
                .heightIn(max = ToolSectionMaxHeight)
                .nestedScroll(rememberBoundNestedScrollConnection(scrollState))
                .verticalScroll(scrollState)
        ) {
            SelectionContainer {
                Text(
                    text = if (live) displayedContent else content,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace
                    )
                )
            }
        }
        // 底部渐隐：只有还能继续往下滚时才盖一层，提示“下面还有内容”
        if (scrollState.canScrollForward) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(ToolSectionFadeHeight)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, fadeColor)))
            )
        }
    }
}

/** 增删统计胶囊：绿色「+N」与红色「−M」。 */
@Composable
internal fun DiffStat(added: Int, removed: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (added > 0) {
            Text(
                text = "+$added",
                color = DiffAddText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
        if (added > 0 && removed > 0) Spacer(Modifier.width(Spacing.xs))
        if (removed > 0) {
            Text(
                text = "−$removed",
                color = DiffRemoveText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/**
 * 彩色行级差异视图
 */
@Composable
internal fun DiffView(diff: String, startLine: Int) {
    val lines = remember(diff) { diff.split("\n") }
    val collapsible = lines.size > DIFF_COLLAPSE_THRESHOLD
    var expanded by remember(diff) { mutableStateOf(false) }
    val visibleLines = if (collapsible && !expanded) lines.take(DIFF_COLLAPSE_THRESHOLD) else lines

    val mono = MaterialTheme.typography.bodySmall.copy(
        fontFamily = FontFamily.Monospace
    )
    val removeCount = lines.count { it.startsWith("-") }
    val addCount = lines.count { it.startsWith("+") }
    val maxLineNo = startLine + lines.size - removeCount - addCount + maxOf(removeCount, addCount)
    val gutterChars = maxOf(2, maxLineNo.toString().length)
    val gutterColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)

    Column(modifier = Modifier.fillMaxWidth()) {
        // 横向滚动容器在外层、文本选择在内层：滚动手势优先，
        // 避免 SelectionContainer 偶发抢占左右滑动（选择模式激活后拖动被选词消费）。
        // 底色与圆角由外层 ChatCodeCard 提供，这里只负责行渲染与横滑。
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
        ) {
            SelectionContainer {
                Column {
                    var oldLineNo = startLine
                    var newLineNo = startLine
                    visibleLines.forEach { line ->
                        val marker = line.firstOrNull()
                        val (bg, fg) = when (marker) {
                            '+' -> DiffAddBg to DiffAddText
                            '-' -> DiffRemoveBg to DiffRemoveText
                            else -> Color.Transparent to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        val lineNo = when (marker) {
                            '-' -> oldLineNo++
                            '+' -> newLineNo++
                            else -> { val n = newLineNo; oldLineNo++; newLineNo++; n }
                        }
                        val gutter = lineNo.toString().padStart(gutterChars)
                        val styled = buildAnnotatedString {
                            withStyle(SpanStyle(color = gutterColor)) {
                                append(gutter)
                                append("  ")
                            }
                            withStyle(SpanStyle(color = fg)) {
                                append(line.ifEmpty { " " })
                            }
                        }
                        Text(
                            text = styled,
                            style = mono,
                            softWrap = false,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(bg)
                                .padding(horizontal = Spacing.sm, vertical = 1.dp)
                        )
                    }
                }
            }
        }
        if (collapsible) {
            DiffExpandToggle(
                expanded = expanded,
                hiddenCount = lines.size - DIFF_COLLAPSE_THRESHOLD,
                onToggle = { expanded = !expanded }
            )
        }
    }
}

/** 长差异的页脚切换 */
@Composable
internal fun DiffExpandToggle(expanded: Boolean, hiddenCount: Int, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.sm))
            .clickable(onClick = onToggle)
            .padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        ExpandableChevronIcon(
            expanded = expanded,
            contentDescription = if (expanded) stringResource(R.string.common_collapse_action) else stringResource(R.string.common_expand),
            tint = Brand.IconGray,
            size = 16.dp
        )
        Spacer(Modifier.width(Spacing.xs))
        Text(
            text = if (expanded) stringResource(R.string.common_collapse_action) else stringResource(R.string.tool_expand_remaining, hiddenCount),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium
        )
    }
}

/** editFile 单处编辑的差异片段。 */
internal data class EditHunk(val startLine: Int, val diff: String)

/** editFile 结果中解析出的结构化差异 */
internal data class EditDiff(
    val path: String,
    val added: Int,
    val removed: Int,
    val hunks: List<EditHunk>
)

/**
 * 从持久化的 TOOL 内容中解析 editFile / writeFile 的结构化差异
 */
internal fun parseEditDiff(content: String): EditDiff? {
    val dataObj = extractToolDataObject(content)
    if (dataObj != null) {
        return parseEditDiffObject(dataObj)
    }

    val start = content.indexOf('{')
    val end = content.lastIndexOf('}')
    if (start < 0 || end <= start) return null
    return runCatching {
        parseEditDiffObject(Json.parseToJsonElement(content.substring(start, end + 1)).jsonObject)
    }.getOrNull()
}

private fun parseEditDiffObject(obj: JsonObject): EditDiff? {
    val path = obj["path"]?.jsonPrimitive?.contentOrNull ?: ""
    val added = obj["added_lines"]?.jsonPrimitive?.intOrNull ?: 0
    val removed = obj["removed_lines"]?.jsonPrimitive?.intOrNull ?: 0

    val hunks = obj["hunks"]?.jsonArray?.mapNotNull { el ->
        val ho = el.jsonObject
        val d = ho["diff"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        EditHunk(startLine = ho["start_line"]?.jsonPrimitive?.intOrNull ?: 1, diff = d)
    } ?: run {
        val d = obj["diff"]?.jsonPrimitive?.contentOrNull ?: return null
        listOf(EditHunk(startLine = obj["start_line"]?.jsonPrimitive?.intOrNull ?: 1, diff = d))
    }
    if (hunks.isEmpty()) return null
    return EditDiff(path = path, added = added, removed = removed, hunks = hunks)
}

/**
 * 把落库的原始工具结果清洗成可读文本
 */
internal fun formatToolResult(raw: String): String {
    val s = raw.withoutToolStatusPrefix()
    parseToolTransport(s)?.let { obj ->
        return when (obj["status"]?.jsonPrimitive?.contentOrNull) {
            "error" -> obj["message"]?.jsonPrimitive?.contentOrNull ?: s
            "success", "partial" -> formatToolData(obj["data"]) ?: s
            else -> s
        }
    }

    when {
        s.startsWith("Error(") -> {
            val msgIdx = s.indexOf("message=")
            if (msgIdx >= 0) {
                var body = s.substring(msgIdx + "message=".length)
                val codeIdx = body.lastIndexOf(", code=")
                body = if (codeIdx >= 0) body.substring(0, codeIdx) else body.removeSuffix(")")
                return body.trim()
            }
        }
        s.startsWith("Success(data=") -> {
            val inner = s.removePrefix("Success(data=").removeSuffix(")")
            return formatJsonData(inner) ?: inner.trim()
        }
        s.startsWith("Partial(data=") -> {
            var inner = s.removePrefix("Partial(data=")
            val msgIdx = inner.lastIndexOf(", message=")
            inner = if (msgIdx >= 0) inner.substring(0, msgIdx) else inner.removeSuffix(")")
            return formatJsonData(inner) ?: inner.trim()
        }
    }
    return s
}

private fun parseToolTransport(raw: String): JsonObject? {
    return runCatching {
        val obj = Json.parseToJsonElement(raw.trim()).jsonObject
        if (obj["status"] != null) obj else null
    }.getOrNull()
}

private fun extractToolDataObject(raw: String): JsonObject? {
    return (parseToolTransport(raw)?.get("data") as? JsonObject)
}

private fun formatToolData(data: JsonElement?): String? {
    return when (data) {
        is JsonPrimitive -> data.contentOrNull ?: data.toString()
        is JsonObject -> {
            val main = data["content"] ?: data["output"] ?: data["stdout"] ?: data["text"]
            val mainStr = (main as? JsonPrimitive)?.contentOrNull
            mainStr ?: data.entries.joinToString("\n") { (k, v) ->
                val vv = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
                "$k: $vv"
            }
        }
        null -> null
        else -> data.toString()
    }
}

internal fun String.withoutToolStatusPrefix(): String = trim()
    .removePrefix(SessionUseCase.LEGACY_STOPPED_TOOL_MARKER)
    .removePrefix(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
    .removePrefix(SessionUseCase.PENDING_TOOL_MARKER)
    .trim()

/**
 * 把 `data=` 里的 JsonElement 文本渲染成可读结果
 */
internal fun formatJsonData(jsonStr: String): String? = runCatching {
    when (val el = Json.parseToJsonElement(jsonStr.trim())) {
        is JsonPrimitive -> formatToolData(el) ?: jsonStr.trim()
        is JsonObject -> formatToolData(el) ?: jsonStr.trim()
        else -> jsonStr.trim()
    }
}.getOrNull()

private fun hasToolResult(raw: String): Boolean {
    val s = raw.withoutToolStatusPrefix()
    parseToolTransport(s)?.let { obj ->
        return when (obj["status"]?.jsonPrimitive?.contentOrNull) {
            "error" -> (obj["message"]?.jsonPrimitive?.contentOrNull ?: s).isNotBlank()
            "success", "partial" -> hasToolData(obj["data"]) ?: s.isNotBlank()
            else -> s.isNotBlank()
        }
    }
    val inner = when {
        s.startsWith("Error(") -> {
            val msgIdx = s.indexOf("message=")
            if (msgIdx < 0) return s.isNotBlank()
            val body = s.substring(msgIdx + "message=".length)
            val codeIdx = body.lastIndexOf(", code=")
            return (if (codeIdx >= 0) body.substring(0, codeIdx) else body.removeSuffix(")")).isNotBlank()
        }
        s.startsWith("Success(data=") -> s.removePrefix("Success(data=").removeSuffix(")")
        s.startsWith("Partial(data=") -> {
            val body = s.removePrefix("Partial(data=")
            val msgIdx = body.lastIndexOf(", message=")
            if (msgIdx >= 0) body.substring(0, msgIdx) else body.removeSuffix(")")
        }
        else -> return s.isNotBlank()
    }
    return runCatching {
        when (val data = Json.parseToJsonElement(inner.trim())) {
            is JsonPrimitive, is JsonObject -> hasToolData(data) ?: inner.isNotBlank()
            else -> inner.isNotBlank()
        }
    }.getOrElse { inner.isNotBlank() }
}

private fun hasToolData(data: JsonElement?): Boolean? = when (data) {
    is JsonPrimitive -> data.contentOrNull?.isNotBlank() ?: true
    is JsonObject -> {
        val main = data["content"] ?: data["output"] ?: data["stdout"] ?: data["text"]
        (main as? JsonPrimitive)?.contentOrNull?.isNotBlank() ?: data.isNotEmpty()
    }
    null -> null
    else -> true
}

private fun hasToolArgs(argsJson: String?): Boolean {
    if (argsJson.isNullOrBlank()) return false
    return runCatching { Json.parseToJsonElement(argsJson).jsonObject.isNotEmpty() }.getOrDefault(true)
}

/** 把传入参数 JSON 列成 `key: value` 多行 */
internal fun formatToolArgs(argsJson: String?): String? {
    if (argsJson.isNullOrBlank()) return null
    return runCatching {
        val obj = Json.parseToJsonElement(argsJson).jsonObject
        if (obj.isEmpty()) return null
        obj.entries.joinToString("\n") { (k, v) ->
            val vv = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
            "$k: $vv"
        }
    }.getOrNull() ?: argsJson.trim()
}

/** 标题行内联的参数摘要 */
internal fun toolArgHint(argsJson: String?): String? {
    if (argsJson.isNullOrBlank()) return null
    return runCatching {
        val obj = Json.parseToJsonElement(argsJson).jsonObject
        val preferred = listOf("command", "cmd", "path", "file_path", "file", "query", "pattern", "url", "name")
        val v = preferred.firstNotNullOfOrNull { obj[it] } ?: obj.values.firstOrNull()
        val str = (v as? JsonPrimitive)?.contentOrNull ?: v?.toString()
        str?.replace("\n", " ")?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()
}

/** 从工具参数 JSON 中提取文件路径（readFile/editFile/writeFile 的 path 参数）。 */
private fun extractFilePathArg(argsJson: String?): String? {
    if (argsJson.isNullOrBlank()) return null
    return runCatching {
        val obj = Json.parseToJsonElement(argsJson).jsonObject
        listOf("path", "file_path", "file").firstNotNullOfOrNull { key ->
            (obj[key] as? JsonPrimitive)?.contentOrNull
        }
    }.getOrNull()
}

/** viewImage / sendFile 的图片路径参数：`images` / `paths` 数组优先，兼容单数 `path`。 */
private fun extractImagePathArgs(argsJson: String?): List<String> {
    if (argsJson.isNullOrBlank()) return emptyList()
    return runCatching {
        val obj = Json.parseToJsonElement(argsJson).jsonObject
        val fromArray = listOf("images", "paths").firstNotNullOfOrNull { key ->
            (obj[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        }
        val single = listOf("path", "file_path", "file").firstNotNullOfOrNull { key ->
            (obj[key] as? JsonPrimitive)?.contentOrNull
        }
        (fromArray ?: listOfNotNull(single))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }.getOrDefault(emptyList())
}

/** viewImage 结果里回传的图片路径：参数里没有 images 时兜底。 */
private fun extractResultImagePaths(content: String): List<String> {
    val data = extractToolDataObject(content.withoutToolStatusPrefix()) ?: return emptyList()
    val paths = data["paths"] as? JsonArray ?: return emptyList()
    return paths.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
}

/** BitmapFactory 能解的扩展名：sendFile 运行中只给图片出缩略图，其余留给文件行。 */
private val THUMBNAIL_IMAGE_EXTS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

private fun isThumbnailImagePath(path: String): Boolean =
    path.substringAfterLast('.', "").lowercase() in THUMBNAIL_IMAGE_EXTS

/** 运行中画廊的待出图项：生成中路径还未知时 path 为 null，只出骨架。 */
private data class PendingGalleryImage(val path: String?, val name: String)

private fun buildPendingGalleryImages(
    toolName: String?,
    imagePaths: List<String>,
    argsJson: String?
): List<PendingGalleryImage> {
    if (toolName.equals("sendFile", ignoreCase = true)) {
        return imagePaths.filter(::isThumbnailImagePath)
            .map { PendingGalleryImage(path = it, name = it.substringAfterLast('/').ifBlank { it }) }
    }
    if (toolName.equals("generateImage", ignoreCase = true)) {
        val count = extractIntArg(argsJson, "n")?.coerceIn(1, 4) ?: 1
        return List(count) { PendingGalleryImage(path = null, name = "生成中") }
    }
    return emptyList()
}

private fun extractIntArg(argsJson: String?, key: String): Int? {
    if (argsJson.isNullOrBlank()) return null
    return runCatching {
        (Json.parseToJsonElement(argsJson).jsonObject[key] as? JsonPrimitive)?.intOrNull
    }.getOrNull()
}

/** viewImage 缩略图条：运行中整条带主题色描边与「正在看」角标，看完换成绿色对勾。 */
@Composable
private fun ViewImageStrip(paths: List<String>, running: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(top = Spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        paths.forEach { path -> ViewImageStripItem(path = path, running = running) }
    }
}

@Composable
private fun ViewImageStripItem(path: String, running: Boolean) {
    val viewer = LocalImageViewer.current
    val load = rememberContainerThumbnail(path)
    val name = path.trimEnd('/').substringAfterLast('/').ifBlank { path }
    val dir = path.trimEnd('/').substringBeforeLast('/', "")
    val previewLabel = stringResource(R.string.common_image_preview)
    Column(modifier = Modifier.width(ViewImageItemWidth)) {
        Box(
            modifier = Modifier
                .size(ViewImageThumbSize)
                .clip(RoundedCornerShape(Radius.md))
                .then(
                    if (running) {
                        Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(Radius.md))
                    } else Modifier
                )
                .clickable(onClickLabel = previewLabel) { viewer.show(markdownViewerRequest(path)) },
            contentAlignment = Alignment.BottomEnd
        ) {
            ThumbnailContent(load = load, contentDescription = name, modifier = Modifier.fillMaxSize())
            if (running) {
                Box(
                    modifier = Modifier
                        .padding(Spacing.xs)
                        .clip(RoundedCornerShape(Radius.xs))
                        .background(MaterialTheme.colorScheme.primary)
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                ) {
                    Text(
                        text = "正在看",
                        color = MaterialTheme.colorScheme.onPrimary,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .padding(Spacing.xs)
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.semanticColors.success),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        FeatherIcons.Check,
                        contentDescription = null,
                        tint = MaterialTheme.semanticColors.onSuccess,
                        modifier = Modifier.size(10.dp)
                    )
                }
            }
        }
        Text(
            text = name,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (dir.isNotEmpty()) {
            Text(
                text = dir,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (load is ThumbnailLoad.Failed) {
            Text(
                text = stringResource(R.string.common_image_load_failed),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * sendFile / generateImage 的图片卡片：运行中按参数先出骨架格与文件名，
 * 完成后换成 2×2 网格画廊，底部给「全屏浏览」「全部保存」。
 */
@Composable
private fun ImageGalleryCard(
    pending: List<PendingGalleryImage>,
    images: List<AgentAttachment>,
    running: Boolean
) {
    val viewer = LocalImageViewer.current
    val context = LocalContext.current
    val fileAccess = rememberChatFileAccess()
    val scope = rememberCoroutineScope()
    Surface(
        shape = RoundedCornerShape(Radius.xl),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Spacing.xs)
    ) {
        Column(modifier = Modifier.padding(Spacing.md)) {
            Text(
                text = if (running) "正在发送 ${pending.size} 张图片" else "${images.size} 张图片已发送",
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(Spacing.sm))
            if (running) {
                pending.chunked(GALLERY_COLUMNS).forEach { rowItems ->
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        rowItems.forEach { item ->
                            PendingGalleryCell(
                                item = item,
                                onClick = { item.path?.let { viewer.show(markdownViewerRequest(it)) } }
                            )
                        }
                    }
                    Spacer(Modifier.height(Spacing.sm))
                }
            } else {
                images.chunked(GALLERY_COLUMNS).forEach { rowItems ->
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        rowItems.forEach { attachment ->
                            AttachmentGalleryCell(
                                attachment = attachment,
                                onClick = { viewer.show(attachment.toViewerRequest()) }
                            )
                        }
                    }
                    Spacer(Modifier.height(Spacing.sm))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    GalleryActionButton(
                        text = "全屏浏览",
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        onClick = { viewer.show(images.first().toViewerRequest()) }
                    )
                    GalleryActionButton(
                        text = "全部保存",
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = {
                            scope.launch {
                                val saved = saveImagesToGallery(context, images, fileAccess)
                                val message = if (saved > 0) "已保存 $saved 张图片到相册" else "保存失败"
                                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PendingGalleryCell(item: PendingGalleryImage, onClick: () -> Unit) {
    val load = if (item.path != null) rememberContainerThumbnail(item.path) else ThumbnailLoad.Loading
    GalleryCellContent(name = item.name, load = load, onClick = onClick, onClickLabel = item.name)
}

@Composable
private fun AttachmentGalleryCell(attachment: AgentAttachment, onClick: () -> Unit) {
    val load = rememberHostThumbnail(attachment.localPath)
    GalleryCellContent(
        name = attachment.fileName.ifBlank { attachment.containerPath.substringAfterLast('/') },
        load = load,
        onClick = onClick,
        onClickLabel = stringResource(R.string.chat_attachment_preview, attachment.fileName)
    )
}

@Composable
private fun GalleryCellContent(
    name: String,
    load: ThumbnailLoad,
    onClick: () -> Unit,
    onClickLabel: String
) {
    Column {
        Box(
            modifier = Modifier
                .size(width = GalleryCellWidth, height = GalleryCellHeight)
                .clip(RoundedCornerShape(Radius.sm))
                .clickable(onClickLabel = onClickLabel, onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            ThumbnailContent(load = load, contentDescription = name, modifier = Modifier.fillMaxSize())
            if (load is ThumbnailLoad.Failed) {
                Text(
                    text = stringResource(R.string.common_image_load_failed),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = Spacing.xs)
                )
            }
        }
        Text(
            text = name,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(GalleryCellWidth)
        )
    }
}

@Composable
private fun RowScope.GalleryActionButton(
    text: String,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = containerColor,
        modifier = Modifier
            .weight(1f)
            .clickable(onClickLabel = text, onClick = onClick)
    ) {
        Text(
            text = text,
            color = contentColor,
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = Spacing.sm)
        )
    }
}

/** 参数/结果 JSON 的唯一入口：一行「查看参数」，点开才渲染 JSON 面板。 */
@Composable
private fun ParamsToggleRow(expanded: Boolean, onToggle: () -> Unit) {
    val label = if (expanded) "收起参数" else "查看参数"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(ChatStyle.panelCorner))
            .clickable(onClickLabel = label, onClick = onToggle)
            .padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ExpandableChevronIcon(expanded = expanded, contentDescription = null, tint = Brand.IconGray, size = 16.dp)
        Spacer(Modifier.width(Spacing.xs))
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium
        )
    }
}
