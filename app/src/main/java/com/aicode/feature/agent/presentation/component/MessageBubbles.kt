package com.aicode.feature.agent.presentation.component

import android.content.ClipData
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aicode.R
import com.aicode.core.theme.Brand
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.ChevronRotationStyle
import com.aicode.core.ui.ContentWidth
import com.aicode.core.ui.ExpandableChevronIcon
import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.feature.agent.presentation.hasVisibleContent
import com.aicode.feature.agent.presentation.isSystemReminderContent
import com.aicode.feature.agent.presentation.MessageRole
import com.aicode.feature.agent.presentation.parseCompactionFailureCardContent
import com.aicode.feature.agent.presentation.systemReminderDisplayText
import com.aicode.feature.agent.presentation.systemReminderTechnicalDetail
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.ChevronUp
import compose.icons.feathericons.Clock
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Database
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.RotateCcw
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** 工具卡片入场时长（ms）与上浮起点：略微下移再淡入到位，只走 draw 层不影响布局。 */
private const val MESSAGE_ENTRY_ANIM_MS = 260
private val MESSAGE_ENTRY_RISE = 10.dp

/** 用户长气泡默认折叠的行数：超过即折起，点「展开全文」看全量。 */
private const val USER_BUBBLE_COLLAPSED_LINES = 6
private const val USER_BUBBLE_EXPAND_LABEL = "展开全文"
private const val USER_BUBBLE_COLLAPSE_LABEL = "收起"

/** 整轮状态胶囊卡高度与「已停止」文案。 */
private val TURN_CAPSULE_HEIGHT = 28.dp
private const val TURN_STOPPED_LABEL = "已停止"

/** 系统提醒胶囊高度与「技术详情」文字链文案。 */
private val SYSTEM_REMINDER_PILL_HEIGHT = 26.dp
private const val TECH_DETAIL_LABEL = "查看技术详情"

/** 压缩失败说明卡：左侧琥珀条宽度与动作按钮文案。 */
private val COMPACTION_AMBER_BAR_WIDTH = 3.5.dp
private const val COMPACTION_RETRY_LABEL = "重试压缩"
private const val COMPACTION_SWITCH_MODEL_LABEL = "换个模型"

/** 左侧状态轨：竖线中心 x、线宽、节点直径、节点距 item 顶部、内容让出的左缩进。 */
private val TURN_RAIL_LINE_X = 21.dp
private val TURN_RAIL_LINE_WIDTH = 2.dp
private val TURN_RAIL_NODE_SIZE = 4.dp
private val TURN_RAIL_NODE_TOP = 14.dp
private val TURN_RAIL_CONTENT_INDENT = 34.dp

/** 一轮任务的划分结果：轮起点 + 轮内全部消息 + 轮内所有助手消息（1 轮 n 步）+ 轮末那条。 */
private data class AgentTurn(
    val startMillis: Long,
    val messages: List<AgentUIMessage>,
    val assistantMessages: List<AgentUIMessage>,
    val endMessage: AgentUIMessage
)

/**
 * 一轮任务内的 token 合计：轮内**每一步**（每次 LLM 调用）的输入/输出/缓存命中求和。
 * 与 [computeTaskDurations] 同挂在轮末那条助手消息下，见 [computeTurnUsage]。
 */
internal data class TurnUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedInputTokens: Int = 0,
    /** 轮内所有调用「总耗时 − 首字延迟」之和（ms）：纯生成时间，吞吐的分母。 */
    val generationMillis: Long = 0,
    /** 轮次：本轮内的模型调用轮数（工具循环下 1 轮任务可含 n 轮）。 */
    val rounds: Int = 0,
    /** 并发：本轮单个步骤内并行执行的工具调用数峰值（无工具时为 0）。 */
    val maxParallelTools: Int = 0
)

/**
 * 把消息按「用户消息 → 下一个用户消息之前」切成轮。
 *
 * 轮末判定：其后第一条消息是用户消息，或它就是列表末条且本轮已结束（[lastTurnFinished]，
 * 由 agent 是否空闲给出）。仍在生成中的末轮不计入——耗时与用量都要等本轮收工才成立。
 *
 * 上下文压缩插入的锚点/摘要落在轮内（压缩发生在请求前），若参与划分会把轮起点算到压缩
 * 时刻上，故先剔除。应用注入的系统提醒与后台通知同理：它们不是用户输入，既不能当轮起点，
 * 也不能把一轮从中间切开（否则轮次统计会被「已完成」提前截断）。
 */
private fun splitTurns(messages: List<AgentUIMessage>, lastTurnFinished: Boolean): List<AgentTurn> {
    val turnMessages = messages.filter {
        !it.isCompactionMarker && !it.isContextSummary && !it.isCompactionFailure &&
            !it.isBackgroundNotification && !isSystemReminderContent(it.content)
    }
    if (turnMessages.isEmpty()) return emptyList()
    val turns = mutableListOf<AgentTurn>()
    var turnStart: Long? = null
    var assistants = mutableListOf<AgentUIMessage>()
    var body = mutableListOf<AgentUIMessage>()
    turnMessages.forEachIndexed { index, message ->
        when (message.role) {
            MessageRole.USER -> {
                turnStart = message.timestamp
                assistants = mutableListOf()
                body = mutableListOf()
            }
            MessageRole.ASSISTANT -> {
                val start = turnStart ?: return@forEachIndexed
                assistants += message
                body += message
                val isTurnEnd = if (index == turnMessages.lastIndex) {
                    lastTurnFinished
                } else {
                    turnMessages[index + 1].role == MessageRole.USER
                }
                if (isTurnEnd) {
                    turns += AgentTurn(start, body.toList(), assistants.toList(), message)
                    assistants = mutableListOf()
                    body = mutableListOf()
                }
            }
            MessageRole.TOOL -> if (turnStart != null) body += message
        }
    }
    return turns
}

/**
 * 同一批并发工具的结果事件在批末连续落库，时间戳彼此相差极小；两批工具之间隔着一次模型调用。
 * 无耗时字段（1.3.97 前的历史消息、被拒绝未执行的调用）时按该最小窗口当成同一批。
 */
private const val MIN_TOOL_BATCH_WINDOW_MS = 100L

private data class TurnToolStats(
    /** 有工具调用的模型轮数（每个工具批次对应一轮）。 */
    val toolRounds: Int,
    /** 单个步骤内并行工具数的峰值。 */
    val maxParallelTools: Int
)

/**
 * 按工具执行区间统计单轮任务内的工具并发：每条 TOOL 消息的区间为
 * [timestamp − durationMillis, timestamp]，区间重叠的工具属于同一并发批次。
 * 用扫描线求最大重叠数（并发数）与区间簇数（工具轮次）。
 */
private fun computeTurnToolStats(messages: List<AgentUIMessage>): TurnToolStats {
    val events = ArrayList<Pair<Long, Int>>()
    for (message in messages) {
        if (message.role != MessageRole.TOOL) continue
        val duration = (message.durationMillis ?: 0).coerceAtLeast(0).toLong()
        val start = message.timestamp - maxOf(duration, MIN_TOOL_BATCH_WINDOW_MS)
        // 同一时刻先结束再开始，避免相邻批次的区间首尾相接被当成重叠。
        events += start to 1
        events += message.timestamp to -1
    }
    if (events.isEmpty()) return TurnToolStats(toolRounds = 0, maxParallelTools = 0)
    events.sortWith(compareBy<Pair<Long, Int>> { it.first }.thenBy { it.second })
    var active = 0
    var toolRounds = 0
    var maxParallel = 0
    for ((_, delta) in events) {
        if (delta > 0) {
            if (active == 0) toolRounds += 1
            active += 1
            if (active > maxParallel) maxParallel = active
        } else {
            active -= 1
        }
    }
    return TurnToolStats(toolRounds, maxParallel)
}

/**
 * 每轮任务的总耗时（毫秒）：轮末助手消息落库时刻 − 该轮用户消息发出时刻，即用户按下发送
 * 到本轮 AI 收工的挂钟时间（含工具执行与等待用户授权的时间）。返回「消息 id → 耗时」，
 * 只有轮末的那条助手消息才有条目。
 */
internal fun computeTaskDurations(
    messages: List<AgentUIMessage>,
    lastTurnFinished: Boolean
): Map<String, Long> = splitTurns(messages, lastTurnFinished)
    .filter { it.endMessage.timestamp > it.startMillis }
    .associate { it.endMessage.id to (it.endMessage.timestamp - it.startMillis) }

/**
 * 每轮任务的 token 合计：轮内**所有步骤**的输入/输出/缓存命中求和，返回「消息 id → [TurnUsage]」，
 * 同样只有轮末的那条助手消息才有条目。
 *
 * 口径是「这一轮总共花了多少」，不是「这一步花了多少」：一轮里可能调了 n 次模型（工具循环），
 * 逐步显示会把一次任务的开销拆成碎片，中间步骤的数字对用户也没有意义。
 */
internal fun computeTurnUsage(
    messages: List<AgentUIMessage>,
    lastTurnFinished: Boolean
): Map<String, TurnUsage> = splitTurns(messages, lastTurnFinished).associate { turn ->
    val toolStats = computeTurnToolStats(turn.messages)
    turn.endMessage.id to TurnUsage(
        inputTokens = turn.assistantMessages.sumOf { it.inputTokens },
        outputTokens = turn.assistantMessages.sumOf { it.outputTokens },
        cachedInputTokens = turn.assistantMessages.sumOf { it.cachedInputTokens },
        generationMillis = turn.assistantMessages.sumOf { msg ->
            val total = msg.durationMillis ?: return@sumOf 0L
            (total - (msg.ttfbMillis ?: 0)).coerceAtLeast(0).toLong()
        },
        // 每个工具批次对应一轮模型调用，最后的收尾助手回复再算一轮。
        rounds = toolStats.toolRounds + 1,
        maxParallelTools = toolStats.maxParallelTools
    )
}

/** 任务耗时格式化：不足 1 分钟显示 `12s`，不足 1 小时显示 `2:05`，更长显示 `1:02:05`；工具耗时可选亚秒精度。 */
internal fun formatTaskDuration(millis: Long, includeSubSeconds: Boolean = false): String {
    if (includeSubSeconds && millis in 0..999) {
        return String.format(java.util.Locale.US, "%.1fs", millis / 1000.0)
    }
    val totalSeconds = ((millis + 500) / 1000).coerceAtLeast(1)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    val paddedSeconds = seconds.toString().padStart(2, '0')
    return when {
        hours > 0 -> "$hours:${minutes.toString().padStart(2, '0')}:$paddedSeconds"
        minutes > 0 -> "$minutes:$paddedSeconds"
        else -> "${seconds}s"
    }
}

/**
 * 单条消息的缓存命中率：命中缓存的输入 / 总输入（inputTokens 含缓存命中部分），与设置页 Token 统计同口径。
 * 无输入统计或本次未命中缓存时返回 null（不占位，避免把「渠道不报缓存数据」误示为 0% 命中）。
 */
internal fun formatCacheHitRate(inputTokens: Int, cachedInputTokens: Int): String? {
    if (inputTokens <= 0 || cachedInputTokens <= 0) return null
    val rate = (cachedInputTokens * 100.0 / inputTokens).coerceAtMost(100.0)
    return "${rate.roundToInt()}%"
}

/**
 * 单轮吞吐：输出 tokens ÷ 纯生成时间（各次调用「总耗时 − 首字延迟」之和）。
 * 无输出或无计时（旧消息、未走流式计时的调用）时返回 null，不占位。
 */
internal fun formatThroughput(outputTokens: Int, generationMillis: Long): String? {
    if (outputTokens <= 0 || generationMillis <= 0) return null
    val rate = outputTokens * 1000.0 / generationMillis
    return "${rate.roundToInt()} tok/s"
}

@Composable
internal fun AgentMessageItem(
    message: AgentUIMessage,
    /** 是否为整段会话最新的一条消息（只有它挂「复制 / 更多」）。用户消息不受此限：每条都常驻
     *  这一排按钮，随时能复制或回退自己发的话；助手消息只挂最新一条，避免历史回复下面吊满
     *  重复按钮把聊天记录割碎。时间戳与用量、耗时属于信息，不受它控制。 */
    showActions: Boolean = false,
    liveOutput: String? = null,
    markdownCache: MarkdownRenderCache? = null,
    onRewindClick: ((String) -> Unit)? = null,
    onMoreClick: ((AgentUIMessage) -> Unit)? = null,
    onToolToggle: (() -> Unit)? = null,
    /** 工具行展开态的持久化覆盖（null = 尚未手动开关过，按内容类型取默认）；见 [ToolMessageBody]。 */
    toolExpandedOverride: Boolean? = null,
    /** 工具行手动展开/收起时回传新状态，由上层持久化。 */
    onToolExpandedChange: ((Boolean) -> Unit)? = null,
    reasoningExpandedOverride: Boolean? = null,
    /** 思考卡片没有手动展开/收起记录的初始展开态，取自「思考自动展开」偏好。 */
    reasoningDefaultExpanded: Boolean = false,
    onReasoningExpandedChange: ((Boolean) -> Unit)? = null,
    /** 本 item 内容的外层内边距：工具调用分组展开时由 [AIChatPanel] 传入缩进，用于区分层级。 */
    contentPadding: PaddingValues = PaddingValues(0.dp),
    /** 本轮任务总耗时（ms）：仅轮末助手消息非空，见 [computeTaskDurations]。 */
    taskDurationMs: Long? = null,
    /** 本轮任务的 token 合计（1 轮 n 步求和）：仅轮末助手消息非空，见 [computeTurnUsage]。 */
    turnUsage: TurnUsage? = null,
    /** 新消息入场动画延迟（ms）：null 表示历史消息直接显示；非 null 时首次组合延迟后淡入展开。 */
    entryDelayMs: Long? = null,
    /** 长消息分块渲染：非 null 时正文 MarkdownContent 只渲染该片段。
     *  分块之间气泡无缝衔接（首块带思考、末块带操作行与底部圆角），复制按钮仍复制整条 message.content。 */
    contentSlice: String? = null,
    /** 是否为分块的首块（渲染思考块、顶部圆角）；非分块消息恒为 true。 */
    isChunkHeader: Boolean = true,
    /** 是否渲染本条消息自带的思考块。默认 true；整轮折叠把思考抽出为独立过程项时传 false，避免重复。 */
    reasoningVisible: Boolean = true,
    /** 思考过程耗时（ms）：由上层记录的思考实际耗时。 */
    reasoningDurationMs: Long? = null,
    /** 是否为分块的末块（渲染操作行、底部圆角、与下一条列表 item 的间距）；非分块消息恒为 true。 */
    isChunkFooter: Boolean = true,
    /** 压缩失败说明卡的「重试压缩」回调；null 时只渲染按钮外观（调用链未接线）。 */
    onRetryCompaction: (() -> Unit)? = null,
    /** 压缩失败说明卡的「换个模型」回调；null 时只渲染按钮外观（调用链未接线）。 */
    onOpenModelPicker: (() -> Unit)? = null,
    /** 左侧状态轨节点；null 表示本 item 不画轨（由调用方按轮内 item 数决定）。 */
    rail: TurnRailNode? = null,
) {
    if (message.isCompactionMarker) {
        // 压缩内部锚点不再渲染分隔线：摘要卡片已提供压缩反馈，避免与卡片重复。
        return
    }

    if (message.isContextSummary) {
        CompactionSummaryCard(message, markdownCache)
        return
    }

    if (message.isCompactionFailure) {
        CompactionFailureCard(message, onRetryCompaction, onOpenModelPicker)
        return
    }

    // 应用注入的系统提醒：居中灰胶囊，不作为用户气泡，也就没有操作行。必须排在后台通知条之前
    // （系统提醒落库时同样带后台通知前缀，会被识别成通知条）。
    if (isSystemReminderContent(message.content)) {
        SystemReminderPill(message)
        return
    }

    if (message.isBackgroundNotification) {
        BackgroundNotificationBar(message)
        return
    }

    val hasReasoning = message.role == MessageRole.ASSISTANT && !message.reasoning.isNullOrEmpty()
    val hasContent = message.content.hasVisibleContent()
    val hasAttachments = message.attachments.isNotEmpty()
    // 模型直出的图片走附件落库，纯图消息没有正文与思考，同样要展示（不能提前 return）。
    if (message.role == MessageRole.ASSISTANT && !hasContent && !hasReasoning && !hasAttachments) return

    val isUser = message.role == MessageRole.USER
    // 分块消息：块间只留一个段落间距，视觉上仍是连续的一段正文（DSH 扁平文档流下不再有描边接缝）。
    val chunked = contentSlice != null
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    // 用户气泡随文字撑开，最大撑到与 AI 气泡同宽（消息列宽 - 列表两侧 padding）。
    // 大屏下消息列已限宽居中，气泡上限跟着收窄，不能再拿整个屏宽算。
    val maxUserBubbleWidth = remember(screenWidthDp) {
        minOf(screenWidthDp.dp, ContentWidth.readable) - Spacing.lg * 2
    }
    var copied by remember { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val copyScope = rememberCoroutineScope()

    // 工具卡片入场：只对本次浏览期间新追加进来的消息播（entryDelayMs 非空），
    // 历史、切页返回、item 回收重挂载都直接显示（谁该入场由 MessageEntryScheduler 定）。
    // 入场只改 alpha 与 translationY（draw 阶段生效），卡片高度从插入那一帧就到位：
    // 用 AnimatedVisibility 的话未入场的卡片完全不占位，每张卡片入场都让列表高度跳一次，
    // 与贴底跟随的 scrollToItem 叠加就是一连串抖动——而那正是这个动画本来要消除的。
    // 现在列表高度只在消息插入时变一次，之后动画全程不碰布局。
    var entered by rememberSaveable(message.id) { mutableStateOf(entryDelayMs == null) }
    LaunchedEffect(message.id) {
        if (entered) return@LaunchedEffect
        val delayMs = entryDelayMs ?: return@LaunchedEffect
        if (delayMs > 0) delay(delayMs)
        entered = true
    }
    val entryProgress by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = MESSAGE_ENTRY_ANIM_MS, easing = LinearOutSlowInEasing),
        label = "tool-entry"
    )

    // 用户长气泡（语音转写等）默认折到 6 行，点「展开全文」看全量；不伪造语音原文。
    var userExpanded by rememberSaveable(message.id) { mutableStateOf(false) }
    var userOverflowing by remember(message.id) { mutableStateOf(false) }

    // 超长助手消息由 AIChatPanel 拆成多条有界 item（拆块）渲染，这里不再做任何限高内滚；
    // 每条分块都视为普通消息的一段：正文按块渲染、思考只在首块、操作行只在末块。
    // 左侧状态轨：节点与连线画在 item 自身范围（含底部间距）内，相邻 item 的线段首尾相接。
    val railModifier = if (rail != null) Modifier.turnRail(rail) else Modifier
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(railModifier)
            // 分组成员的层级缩进（见 contentPadding 注释）：加在最外层，卡片自带的分隔细线与
            // 「指令 / 结果」面板都跟着内缩，不会出现分组头与成员行起始位置齐平的观感。
            .padding(contentPadding)
            // LazyColumn 不再统一 spacedBy：末块（或非分块消息）自带与下一条 item 的间距，
            // 相邻分块之间零间距无缝衔接，整段长回复在外观上仍是连续的一整段。
            // 扁平文档流下正文之间没有气泡边框兜底，紧凑排布分清「轮次」。
            .padding(bottom = if (isChunkFooter) Spacing.sm else 0.dp),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        if (hasReasoning && isChunkHeader && reasoningVisible) {
            // 思考默认收起：折叠行只占一行（显示思考的第一行），要看全文手动点开
            ReasoningBubble(
                text = message.reasoning.orEmpty(),
                cache = markdownCache,
                durationMs = reasoningDurationMs,
                expandedOverride = reasoningExpandedOverride,
                defaultExpanded = reasoningDefaultExpanded,
                onExpandedChange = onReasoningExpandedChange
            )
        }
        if (hasContent || hasAttachments || message.role != MessageRole.ASSISTANT) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                // 助手消息左对齐，用户消息右对齐
                horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
            ) {
                if (hasContent || message.role == MessageRole.TOOL) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (message.role == MessageRole.TOOL) {
                            // 工具行自带 1px 细线与状态图标；这里只负责入场动画（只改 draw 层，不动布局）
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        alpha = entryProgress
                                        translationY = (1f - entryProgress) * MESSAGE_ENTRY_RISE.toPx()
                                    }
                            ) {
                                ToolMessageBody(
                                    message = message,
                                    liveOutput = liveOutput,
                                    expandedOverride = toolExpandedOverride,
                                    onExpandedChange = onToolExpandedChange,
                                    onToggle = onToolToggle
                                )
                            }
                        } else if (isUser) {
                            // 用户消息：右对齐浅色药丸 + 深色文字（不再整块主题色反白）。
                            Surface(
                                shape = RoundedCornerShape(ChatStyle.bubbleCorner),
                                color = chatUserBubbleColor(),
                                modifier = Modifier.widthIn(max = maxUserBubbleWidth)
                            ) {
                                SelectionContainer {
                                    CompositionLocalProvider(
                                        LocalTextSelectionColors provides TextSelectionColors(
                                            handleColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                            backgroundColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.24f),
                                        )
                                    ) {
                                        Column(horizontalAlignment = Alignment.End) {
                                            Text(
                                                text = message.content,
                                                color = chatUserBubbleTextColor(),
                                                style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 20.sp),
                                                maxLines = if (userExpanded) Int.MAX_VALUE else USER_BUBBLE_COLLAPSED_LINES,
                                                overflow = if (userExpanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                                                onTextLayout = { result ->
                                                    if (!userExpanded && !userOverflowing && result.hasVisualOverflow) {
                                                        userOverflowing = true
                                                    }
                                                },
                                                modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
                                            )
                                            if (userOverflowing) {
                                                Text(
                                                    text = if (userExpanded) USER_BUBBLE_COLLAPSE_LABEL else USER_BUBBLE_EXPAND_LABEL,
                                                    color = chatUserBubbleTextColor().copy(alpha = 0.72f),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    modifier = Modifier
                                                        .padding(end = Spacing.md, bottom = Spacing.sm)
                                                        .clickable { userExpanded = !userExpanded }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            // 助手正文：不套容器，直接铺在页面底色上（文档流）。分块之间只留一个段落间距，
                            // 整条消息看起来仍是连续的一段正文。
                            SelectionContainer {
                                CompositionLocalProvider(
                                    LocalTextSelectionColors provides TextSelectionColors(
                                        handleColor = MaterialTheme.colorScheme.primary,
                                        backgroundColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.32f),
                                    )
                                ) {
                                    MarkdownContent(
                                        text = contentSlice ?: message.content,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.fillMaxWidth(),
                                        cache = markdownCache,
                                    )
                                }
                            }
                        }
                    }
                }
                if ((isUser || message.role == MessageRole.ASSISTANT) && hasAttachments) {
                    MessageAttachmentList(attachments = message.attachments)
                }
                // 气泡下方的元信息行（工具消息不显示）：用户消息每条都常驻「时间 + 复制/回退/更多」，
                // 助手消息只挂整段会话最新的一条，避免每条回复下面都吊一排按钮把聊天记录割碎。
                // 排列固定为「统计（用量/缓存/耗时）→ 复制 → 更多选项」：信息在前，操作入口收在行尾。
                //
                // 用量与耗时按**本轮合计**（1 轮 n 步的所有调用求和）挂在轮末那条助手消息上：
                // 逐步显示会把一次任务的开销拆成碎片，中间步骤的数字对用户也没有意义。
                val tokenStats = turnUsage
                    ?.takeIf { it.inputTokens > 0 || it.outputTokens > 0 }
                    ?.let {
                        val inStr = formatTokenCount(it.inputTokens.toLong())
                        val outStr = formatTokenCount(it.outputTokens.toLong())
                        "↑$inStr ↓$outStr"
                    }
                val cacheHitRate = turnUsage?.let {
                    formatCacheHitRate(it.inputTokens, it.cachedInputTokens)
                }
                val durationText = taskDurationMs?.let { formatTaskDuration(it) }
                val throughputText = turnUsage?.let { formatThroughput(it.outputTokens, it.generationMillis) }
                val hasMeta = isUser || tokenStats != null || cacheHitRate != null || durationText != null ||
                    throughputText != null
                val actionsVisible = isUser || showActions
                if ((hasContent || hasAttachments) && message.role != MessageRole.TOOL && isChunkFooter &&
                    (actionsVisible || hasMeta)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val iconTint = MaterialTheme.colorScheme.onSurfaceVariant
                        // 排过内容才补间隔，否则本行首个元素会被凭空缩进一格
                        var emitted = false
                        // 用户消息：时间戳排在复制按钮之前（对齐参考图里气泡下方的「17:55 ⧉」）
                        if (isUser) {
                            ChatMetaText(text = formatClockTime(message.timestamp))
                            emitted = true
                        }
                        val copyButton: @Composable () -> Unit = {
                            MessageActionIconButton(
                                icon = if (copied) FeatherIcons.Check else FeatherIcons.Copy,
                                contentDescription = if (copied) stringResource(R.string.chat_copied) else stringResource(R.string.chat_copy),
                                tint = iconTint,
                                onClick = {
                                    copyScope.launch {
                                        clipboard.setClipEntry(
                                            ClipEntry(ClipData.newPlainText("message", message.content))
                                        )
                                        copied = true
                                    }
                                }
                            )
                        }
                        // 用户消息：复制紧跟时间戳，回退按钮在其后（保持原顺序）
                        if (isUser && actionsVisible) {
                            if (emitted) Spacer(Modifier.width(Spacing.xs))
                            if (hasContent) copyButton()
                            if (onRewindClick != null) {
                                MessageActionIconButton(
                                    icon = FeatherIcons.RotateCcw,
                                    contentDescription = stringResource(R.string.checkpoint_rewind_title),
                                    tint = iconTint,
                                    onClick = { onRewindClick(message.id) }
                                )
                            }
                            emitted = true
                        }
                        if (tokenStats != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            ChatMetaText(text = tokenStats)
                            emitted = true
                        }
                        if (throughputText != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            ChatMetaText(text = throughputText)
                            emitted = true
                        }
                        if (cacheHitRate != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            Icon(
                                FeatherIcons.Database,
                                contentDescription = stringResource(R.string.chat_cache_hit_rate, cacheHitRate),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(12.dp)
                            )
                            Spacer(Modifier.width(2.dp))
                            ChatMetaText(text = cacheHitRate)
                            emitted = true
                        }
                        if (durationText != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            Icon(
                                FeatherIcons.Clock,
                                contentDescription = stringResource(R.string.chat_task_duration, durationText),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(2.dp))
                            ChatMetaText(text = durationText)
                            emitted = true
                        }
                        // 助手消息的复制按钮排在「更多选项」左边（统计信息之后）
                        if (!isUser && actionsVisible && hasContent) {
                            if (emitted) Spacer(Modifier.width(Spacing.xs))
                            copyButton()
                            emitted = true
                        }
                        // 「更多选项」排在这一行的**最后**：助手消息里它跟在复制按钮后面（先给信息，
                        // 再给操作入口）；用户消息没有统计项，它自然接着回退按钮，间距与按钮组一致。
                        if (actionsVisible && onMoreClick != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.xs))
                            MessageActionIconButton(
                                icon = FeatherIcons.MoreHorizontal,
                                contentDescription = stringResource(R.string.chat_more_options),
                                tint = iconTint,
                                onClick = { onMoreClick(message) }
                            )
                        }
                    }
                    // 复制成功 1.5s 后恢复图标
                    if (copied) {
                        LaunchedEffect(copied) {
                            delay(1500)
                            copied = false
                        }
                    }
                }
            }
        }
    }
}

/**
 * 整轮任务折叠头（最外层）：一行状态胶囊卡，点一下展开/收起整轮过程。
 *
 * 胶囊卡：surface 底 + 1dp outline 边框 + 圆角 12dp；左侧 14dp 状态圆点
 * （运行中蓝 / 已完成绿 / 已停止琥珀），状态词 12.5sp 半粗，一句话成果 12.5sp，
 * 耗时 11sp，右侧箭头。收起态右箭头、展开态下箭头，与参考图一致。
 */
@Composable
internal fun TurnCollapseHeader(
    running: Boolean,
    durationMs: Long?,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    turnUsage: TurnUsage? = null,
    /** 本轮是否被用户停止（已停止 = 琥珀圆点 + 「已停止」）。 */
    stopped: Boolean = false,
    /** 一句话成果；为空时回落到轮内统计（轮数 / 并发 / 缓存命中）。 */
    outcome: String? = null,
    /** 左侧状态轨节点；null 表示本 item 不画轨。节点颜色取本轮状态色。 */
    rail: TurnRailNode? = null
) {
    val statusColor = turnStatusColor(running = running, stopped = stopped)
    val statParts = ArrayList<String>(3)
    val usage = turnUsage
    if (usage != null && usage.rounds > 0) {
        statParts += stringResource(R.string.chat_turn_stat_rounds, usage.rounds)
    }
    if (usage != null && usage.maxParallelTools > 0) {
        statParts += stringResource(R.string.chat_turn_stat_parallel, usage.maxParallelTools)
    }
    val cacheHitRate = if (usage != null) formatCacheHitRate(usage.inputTokens, usage.cachedInputTokens) else null
    if (cacheHitRate != null) {
        statParts += stringResource(R.string.chat_turn_stat_cache, cacheHitRate)
    }
    val outcomeText = outcome?.takeIf { it.isNotBlank() } ?: statParts.joinToString("·")
    val durationText = durationMs?.let { formatTaskDuration(it) }
    val railModifier = if (rail != null) Modifier.turnRail(rail.copy(nodeColor = statusColor)) else Modifier
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(railModifier)
            .heightIn(min = TURN_CAPSULE_HEIGHT)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .border(ChatStyle.hairline, MaterialTheme.colorScheme.outline, shape)
            .clickable(
                onClickLabel = stringResource(
                    if (expanded) R.string.common_collapse_action else R.string.common_expand
                ),
                onClick = onToggle
            )
            .padding(horizontal = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(14.dp)
                .clip(CircleShape)
                .background(statusColor)
        )
        Spacer(Modifier.width(Spacing.sm))
        Text(
            text = when {
                running -> stringResource(R.string.chat_turn_running)
                stopped -> TURN_STOPPED_LABEL
                // 拿不到耗时（被窗口截断的半轮、消息缺时间戳）时只说「已完成」，不留空档
                else -> stringResource(R.string.chat_turn_completed_plain)
            },
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelMedium,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (outcomeText.isNotEmpty()) {
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = outcomeText,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
                fontSize = 12.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (durationText != null) {
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = durationText,
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.sp,
                maxLines = 1
            )
        }
        Spacer(Modifier.width(Spacing.xs))
        ExpandableChevronIcon(
            expanded = expanded,
            style = ChevronRotationStyle.RIGHT_DOWN,
            contentDescription = if (expanded) stringResource(R.string.common_collapse_action) else stringResource(R.string.common_expand),
            tint = Brand.IconGray,
            size = 16.dp
        )
    }
}

@Composable
private fun MessageActionIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(24.dp),
        colors = IconButtonDefaults.iconButtonColors(contentColor = tint),
    ) {
        Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(14.dp))
    }
}

/**
 * 后台任务完成通知的轻量提示条：不作为普通用户气泡展示，仅以紧凑横条形式告知用户
 * 哪个后台命令结束了、成功与否。从通知文本里提取 <status>/<summary> 字段。
 */
@Composable
private fun BackgroundNotificationBar(message: AgentUIMessage) {
    val content = message.content
    val statuses = Regex("<status>(.*?)</status>")
        .findAll(content).map { it.groupValues.getOrNull(1)?.trim()?.lowercase() }.filterNotNull().toList()
    val summaries = Regex("<summary>(.*?)</summary>")
        .findAll(content).map { it.groupValues.getOrNull(1)?.trim() }.filterNotNull().toList()
    val dotColor = when {
        // status 为 message 的是代理间消息（非失败），用主色；其余非 completed 视为失败。
        statuses.any { it != "completed" && it != "message" } -> MaterialTheme.colorScheme.error
        statuses.any { it == "message" } -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.semanticColors.success
    }
    val label = when {
        summaries.size <= 1 -> summaries.firstOrNull() ?: stringResource(R.string.chat_bg_command_done)
        else -> {
            // 摘要原文由 domain 层生成（同一份还要喂给 AI），这里不按中文标记切字符串取任务名——
            // 换文案或切到英文界面这段解析就废了。多条时只报数量与失败数。
            val failedCount = statuses.count { it != "completed" }
            if (failedCount > 0) {
                stringResource(R.string.chat_bg_commands_partial_failed, summaries.size, failedCount)
            } else {
                stringResource(R.string.chat_bg_commands_done, summaries.size)
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ChatStyle.toolRowMinHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * 上下文压缩成功行：默认折叠为「圆点 + 上下文已压缩 + 箭头」，点击展开查看摘要全文。
 * 扁平行 + 弱底面板，与工具行同构，只用圆点颜色区分事件类型。
 */
@Composable
private fun CompactionSummaryCard(message: AgentUIMessage, markdownCache: MarkdownRenderCache?) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(ChatStyle.panelCorner))
                .background(chatMutedSurfaceColor())
                .clickable { expanded = !expanded }
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = stringResource(R.string.chat_context_compressed),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                ExpandableChevronIcon(
                    expanded = expanded,
                    contentDescription = if (expanded) stringResource(R.string.common_collapse_action) else stringResource(R.string.common_expand),
                    tint = Brand.IconGray,
                    size = 16.dp
                )
            }
            if (expanded && message.content.hasVisibleContent()) {
                Spacer(Modifier.height(Spacing.xs))
                MarkdownContent(
                    text = message.content,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth(),
                    cache = markdownCache
                )
            }
        }
    }
}

/**
 * 上下文压缩失败说明卡：surface 卡 + 左侧琥珀条 + 标题/正文 + 「重试压缩 / 换个模型 / 查看技术详情」。
 *
 * 内容带说明卡标记时按结构化数据渲染（见 `parseCompactionFailureCardContent`）；历史失败消息
 * （只存了英文原因）回落成旧样式。回调为 null 时按钮只渲染外观，由调用方接线。
 */
@Composable
private fun CompactionFailureCard(
    message: AgentUIMessage,
    onRetryCompaction: (() -> Unit)? = null,
    onOpenModelPicker: (() -> Unit)? = null
) {
    val card = parseCompactionFailureCardContent(message.content)
    if (card == null) {
        LegacyCompactionFailureCard(message)
        return
    }
    var showDetail by remember(message.id) { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surface)
                .border(ChatStyle.hairline, chatHairlineColor(), shape)
        ) {
            Box(
                modifier = Modifier
                    .width(COMPACTION_AMBER_BAR_WIDTH)
                    .fillMaxHeight()
                    .background(compactionAmberColor())
            )
            Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)) {
                Text(
                    text = card.title,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = card.body,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.5.sp
                )
                Spacer(Modifier.height(Spacing.sm))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Button(
                        onClick = { onRetryCompaction?.invoke() },
                        contentPadding = PaddingValues(horizontal = Spacing.md, vertical = Spacing.xs),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        Text(text = COMPACTION_RETRY_LABEL, fontSize = 12.5.sp)
                    }
                    OutlinedButton(
                        onClick = { onOpenModelPicker?.invoke() },
                        contentPadding = PaddingValues(horizontal = Spacing.md, vertical = Spacing.xs),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text(text = COMPACTION_SWITCH_MODEL_LABEL, fontSize = 12.5.sp)
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = 30.dp)
                            .clickable { showDetail = !showDetail }
                            .padding(horizontal = Spacing.xs),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = TECH_DETAIL_LABEL,
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelMedium,
                            fontSize = 12.5.sp
                        )
                    }
                }
                if (showDetail && card.technicalDetail != null) {
                    Spacer(Modifier.height(Spacing.sm))
                    ChatMonoPanel {
                        Text(
                            text = card.technicalDetail,
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 上下文压缩失败行（历史样式）：默认折叠为「圆点 + 压缩失败 + 原因首行 + 箭头」，点击展开查看完整原因。
 * 与工具行同构的扁平行，用 error 色圆点区分。
 */
@Composable
private fun LegacyCompactionFailureCard(message: AgentUIMessage) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    val reason = message.content.ifBlank { stringResource(R.string.chat_compaction_failed) }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(ChatStyle.panelCorner))
                .background(chatMutedSurfaceColor())
                .clickable { expanded = !expanded }
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = stringResource(R.string.chat_compaction_failed),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium
                )
                if (!expanded) {
                    Spacer(Modifier.width(Spacing.sm))
                    Text(
                        text = reason.replace("\n", " ").trim(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                ExpandableChevronIcon(
                    expanded = expanded,
                    contentDescription = if (expanded) stringResource(R.string.common_collapse_action) else stringResource(R.string.common_expand),
                    tint = Brand.IconGray,
                    size = 16.dp
                )
            }
            if (expanded && reason.isNotBlank()) {
                Spacer(Modifier.height(Spacing.xs))
                ChatMonoPanel {
                    Text(
                        text = reason,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                }
            }
        }
    }
}

/**
 * 应用注入的系统提醒（轮次效率提醒等）：居中灰胶囊 + 可展开的「查看技术详情」。
 * 不作为用户气泡（无操作行）、不参与轮次统计；胶囊单行省略，英文原文收在技术详情里。
 */
@Composable
private fun SystemReminderPill(message: AgentUIMessage) {
    var showDetail by remember(message.id) { mutableStateOf(false) }
    val text = systemReminderDisplayText(message.content)
    val detail = systemReminderTechnicalDetail(message.content)
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Box(
                modifier = Modifier
                    .heightIn(min = SYSTEM_REMINDER_PILL_HEIGHT)
                    .padding(horizontal = Spacing.md),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = text,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (detail != null) {
            Box(
                modifier = Modifier
                    .heightIn(min = 24.dp)
                    .clickable { showDetail = !showDetail }
                    .padding(horizontal = Spacing.xs),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = TECH_DETAIL_LABEL,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.5.sp
                )
            }
            if (showDetail) {
                ChatMonoPanel {
                    Text(
                        text = detail,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                }
            }
        }
    }
}

/** 状态轨节点在轮内的位置：决定 2dp 竖线从节点往哪一侧延伸。 */
internal enum class TurnRailPosition { ONLY, FIRST, MIDDLE, LAST }

/** 左侧状态轨的一个节点：4dp 圆点 + 连到相邻节点的 2dp 竖线。 */
@Immutable
internal data class TurnRailNode(val position: TurnRailPosition, val nodeColor: Color)

/**
 * 给一个 item 画上状态轨节点与连线，并把内容让出轨道宽度。
 *
 * 竖线画在 item 自身范围（含底部间距）内，相邻 item 的线段首尾相接；是否画线由调用方
 * 按轮内 item 数决定（只有一条时不画线，[TurnRailPosition.ONLY]）。
 */
@Composable
internal fun Modifier.turnRail(node: TurnRailNode): Modifier {
    val lineColor = chatHairlineColor()
    return this
        .drawBehind {
            val x = TURN_RAIL_LINE_X.toPx()
            val nodeCenterY = TURN_RAIL_NODE_TOP.toPx()
            if (node.position != TurnRailPosition.ONLY) {
                val startY = if (node.position == TurnRailPosition.FIRST) nodeCenterY else 0f
                val endY = if (node.position == TurnRailPosition.LAST) nodeCenterY else size.height
                drawLine(
                    color = lineColor,
                    start = Offset(x, startY),
                    end = Offset(x, endY),
                    strokeWidth = TURN_RAIL_LINE_WIDTH.toPx()
                )
            }
            drawCircle(
                color = node.nodeColor,
                radius = TURN_RAIL_NODE_SIZE.toPx() / 2f,
                center = Offset(x, nodeCenterY)
            )
        }
        .padding(start = TURN_RAIL_CONTENT_INDENT)
}

/** 状态圆点的固定色：浅色用规格原色，深色下提亮一档，避免压在深色表面上发暗。 */
@Composable
private fun turnStatusColor(running: Boolean, stopped: Boolean): Color {
    val dark = isSystemInDarkTheme()
    return when {
        running -> if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB)
        stopped -> if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)
        else -> if (dark) Color(0xFF4ADE80) else Color(0xFF16A34A)
    }
}

/** 压缩失败卡左侧琥珀条：浅色 #D97706，深色下提亮。 */
@Composable
private fun compactionAmberColor(): Color = if (isSystemInDarkTheme()) Color(0xFFFBBF24) else Color(0xFFD97706)
