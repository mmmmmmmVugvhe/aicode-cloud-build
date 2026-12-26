package com.aicode.feature.agent.presentation.component

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aicode.R
import com.aicode.core.theme.AgentCursorPalette
import com.aicode.core.theme.Brand
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.feature.agent.presentation.ExecutionVisualModel
import com.aicode.feature.agent.presentation.SubAgentCardStatus
import com.aicode.feature.agent.presentation.VisualCodeLine
import com.aicode.feature.agent.presentation.VisualFileItem
import com.aicode.feature.agent.presentation.VisualFileStatus
import com.aicode.feature.agent.presentation.VisualLineKind
import com.aicode.feature.agent.presentation.VisualStageItem
import com.aicode.feature.agent.presentation.VisualStageKind
import com.aicode.feature.agent.presentation.VisualStageStatus
import com.aicode.feature.agent.presentation.VisualSubAgentItem
import com.aicode.feature.agent.presentation.middleEllipsis
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowUp
import compose.icons.feathericons.ChevronDown
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import com.aicode.feature.agent.presentation.VisualActionItem
import com.aicode.feature.agent.presentation.VisualActionKind
import com.aicode.feature.agent.presentation.VisualActionStatus
import com.aicode.feature.agent.presentation.VisualTeamLaneItem
import com.aicode.feature.agent.presentation.VisualThoughtItem
import compose.icons.feathericons.Check
import compose.icons.feathericons.FileText
import compose.icons.feathericons.GitBranch
import compose.icons.feathericons.Search
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.Maximize
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.X

@Composable
private fun stageTitle(item: VisualStageItem): String = when (item.kind) {
    VisualStageKind.EXPLORE -> stringResource(R.string.exec_viz_stage_explore)
    VisualStageKind.MODIFY -> stringResource(R.string.exec_viz_stage_modify)
    VisualStageKind.SUBAGENTS -> stringResource(R.string.exec_viz_stage_subagents)
    VisualStageKind.VERIFY -> stringResource(R.string.exec_viz_stage_verify)
}

@Composable
private fun stageStatusLabel(status: VisualStageStatus): String = when (status) {
    VisualStageStatus.DONE -> stringResource(R.string.chat_turn_completed_plain)
    VisualStageStatus.RUNNING -> stringResource(R.string.chat_turn_running)
    VisualStageStatus.PENDING -> stringResource(R.string.exec_viz_stage_pending)
    VisualStageStatus.FAILED -> stringResource(R.string.exec_viz_status_error)
}

@Composable
private fun stageDetailLabel(item: VisualStageItem): String = when (item.kind) {
    VisualStageKind.EXPLORE -> stringResource(R.string.exec_viz_stage_explore_detail, item.count)
    VisualStageKind.MODIFY -> stringResource(R.string.exec_viz_stage_modify_detail, item.count, item.secondaryCount)
    VisualStageKind.SUBAGENTS -> if (item.status == VisualStageStatus.RUNNING) {
        stringResource(R.string.exec_viz_stage_subagents_running, item.count)
    } else {
        stringResource(R.string.exec_viz_stage_subagents_total, item.secondaryCount)
    }
    VisualStageKind.VERIFY -> stageStatusLabel(item.status)
}

@Composable
private fun stageNodeColor(status: VisualStageStatus): Color = when (status) {
    VisualStageStatus.DONE -> MaterialTheme.colorScheme.primary
    VisualStageStatus.RUNNING -> Brand.Blue
    VisualStageStatus.PENDING -> MaterialTheme.colorScheme.outlineVariant
    VisualStageStatus.FAILED -> MaterialTheme.semanticColors.diffRemove
}

@Composable
private fun StageNodeRow(
    item: VisualStageItem,
    isFirst: Boolean,
    isLast: Boolean,
    content: @Composable (() -> Unit)?
) {
    Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        // 左轨道列：上段线（首行不画）+ 节点圆点 + 下段线（末行不画），与内容行等高，保证竖线连续无断口。
        Column(
            modifier = Modifier
                .width(20.dp)
                .fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .height(10.dp)
                    .background(if (isFirst) Color.Transparent else chatHairlineColor())
            )
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .border(
                        width = if (item.status == VisualStageStatus.PENDING) 2.dp else 0.dp,
                        color = MaterialTheme.colorScheme.outline,
                        shape = CircleShape
                    )
                    .background(
                        if (item.status == VisualStageStatus.PENDING) chatCardSurfaceColor() else stageNodeColor(item.status),
                        CircleShape
                    )
            )
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .weight(1f)
                    .background(if (isLast) Color.Transparent else chatHairlineColor())
            )
        }
        Spacer(Modifier.width(Spacing.sm))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = if (isLast) 0.dp else Spacing.sm)
        ) {
            Row(
                modifier = Modifier.heightIn(min = 20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stageTitle(item),
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = stageDetailLabel(item),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.status == VisualStageStatus.FAILED) MaterialTheme.semanticColors.diffRemove
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (content != null) {
                Spacer(Modifier.height(Spacing.xs))
                content()
            }
        }
    }
}

@Composable
private fun VisualFileCompactRow(
    item: VisualFileItem,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = fileTypeIconFor(item.name),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(13.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = middleEllipsis(item.name, 30),
            style = MaterialTheme.typography.bodySmall.copy(
                fontWeight = if (item.status == VisualFileStatus.WRITING) FontWeight.Medium else FontWeight.Normal
            ),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(6.dp))
        if (item.statsKnown) DiffStat(added = item.added, removed = item.removed)
        Spacer(Modifier.width(6.dp))
        Text(
            text = when (item.status) {
                VisualFileStatus.WRITING -> stringResource(R.string.exec_viz_status_writing)
                VisualFileStatus.WRITTEN -> stringResource(R.string.exec_viz_status_written)
                VisualFileStatus.ERROR -> stringResource(R.string.exec_viz_status_error)
            },
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

/**
 * 代码预览块 + 底部独立协作光标行。
 * 光标行放在代码区下方的独立布局槽位里，物理上不与代码行重叠，也不会跨骑 diff 色条。
 */
@Composable
private fun VisualCodeBlockWithCursor(
    lines: List<VisualCodeLine>,
    status: VisualFileStatus,
    lane: Int,
    ownerLabel: String
) {
    val laneColor = AgentCursorPalette.colorForLane(lane)
    val codeStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 11.5.sp,
        lineHeight = 17.sp
    )
    var viewportWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val minRowWidthDp = with(density) { viewportWidthPx.toDp() }
    val textMeasurer = rememberTextMeasurer()
    val lastVisibleLine = lines.lastOrNull()
    val measuredLastWidthDp = remember(lastVisibleLine?.text, codeStyle, density) {
        val sample = lastVisibleLine?.text.orEmpty().ifBlank { " " }
        with(density) { textMeasurer.measure(AnnotatedString(sample), style = codeStyle).size.width.toDp() }
    }
    val offsetDp = (38.dp + measuredLastWidthDp).coerceIn(38.dp, 140.dp)
    val scrollState = rememberScrollState()
    val cursorTagBg = chatCardSurfaceColor()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(chatMutedSurfaceColor(), RoundedCornerShape(Radius.sm))
            .padding(top = Spacing.xs, bottom = 2.dp)
    ) {
        if (lines.isEmpty()) {
            Text(
                text = stringResource(R.string.exec_viz_waiting_code),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 2.dp)
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(scrollState)
                    .onSizeChanged { viewportWidthPx = it.width }
            ) {
                for (line in lines) {
                    val bg = when (line.kind) {
                        VisualLineKind.ADD -> DiffAddBg
                        VisualLineKind.REMOVE -> DiffRemoveBg
                        VisualLineKind.CONTEXT -> Color.Transparent
                    }
                    Row(
                        modifier = Modifier
                            .widthIn(min = minRowWidthDp)
                            .background(bg)
                            .height(17.dp)
                            .padding(end = Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = line.lineNo.toString(),
                            style = codeStyle.copy(fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)),
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(30.dp),
                            maxLines = 1
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = (when (line.kind) {
                                VisualLineKind.ADD -> "+ "
                                VisualLineKind.REMOVE -> "- "
                                VisualLineKind.CONTEXT -> "  "
                            }) + line.text,
                            style = codeStyle.copy(
                                color = when (line.kind) {
                                    VisualLineKind.ADD -> MaterialTheme.colorScheme.onSurface
                                    VisualLineKind.REMOVE -> MaterialTheme.semanticColors.diffRemove
                                    VisualLineKind.CONTEXT -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            ),
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }

        // 独立光标行：箭头尖端朝正上方末行代码区域，吊牌紧贴箭头右侧同一行，绝不压字或跨底色。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Spacer(Modifier.width(offsetDp))
            Canvas(modifier = Modifier.size(13.dp)) {
                val p = Path().apply {
                    moveTo(0.5.dp.toPx(), 0f)
                    lineTo(0.5.dp.toPx(), size.height - 1.dp.toPx())
                    lineTo(3.4.dp.toPx(), size.height - 3.8.dp.toPx())
                    lineTo(5.6.dp.toPx(), size.height - 0.6.dp.toPx())
                    lineTo(7.4.dp.toPx(), size.height - 1.4.dp.toPx())
                    lineTo(5.2.dp.toPx(), size.height - 4.6.dp.toPx())
                    lineTo(9.2.dp.toPx(), size.height - 4.6.dp.toPx())
                    close()
                }
                drawPath(p, color = laneColor)
                drawPath(p, color = cursorTagBg, style = Stroke(width = 1.dp.toPx()))
            }
            Spacer(Modifier.width(3.dp))
            Box(
                modifier = Modifier
                    .background(laneColor, RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                if (status == VisualFileStatus.WRITING) {
                    val transition = rememberInfiniteTransition(label = "cursorCaret")
                    val alpha by transition.animateFloat(
                        initialValue = 0.45f,
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(animation = tween(900), repeatMode = RepeatMode.Reverse),
                        label = "cursorAlpha"
                    )
                    Text(
                        text = ownerLabel,
                        color = Color.White.copy(alpha = alpha.coerceIn(0.45f, 1f)),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                } else {
                    Text(
                        text = ownerLabel,
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun SubAgentLaneCard(
    item: VisualSubAgentItem,
    compact: Boolean,
    onOpenSession: (String) -> Unit
) {
    val laneColor = AgentCursorPalette.colorForLane(item.lane)
    val statusLabel = when (item.status) {
        SubAgentCardStatus.RUNNING -> stringResource(R.string.chat_turn_running)
        SubAgentCardStatus.COMPLETED -> stringResource(R.string.exec_viz_subagent_completed)
        SubAgentCardStatus.FAILED -> stringResource(R.string.exec_viz_subagent_failed)
        SubAgentCardStatus.STOPPED -> stringResource(R.string.exec_viz_subagent_stopped)
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpenSession(item.subSessionId) },
        shape = RoundedCornerShape(Radius.sm),
        color = chatMutedSurfaceColor()
    ) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(laneColor)
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = Spacing.sm, vertical = if (compact) 5.dp else Spacing.sm)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = item.agentName ?: stringResource(R.string.exec_viz_subagent_default),
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 110.dp)
                    )
                    Spacer(Modifier.width(Spacing.sm))
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                if (!compact) {
                    val detail = item.latestProgress?.takeIf { it.isNotBlank() } ?: item.changedFiles.joinToString(", ")
                    if (detail.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SubAgentStrip(
    items: List<VisualSubAgentItem>,
    compact: Boolean,
    onOpenSession: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        items.take(if (compact) 3 else Int.MAX_VALUE).forEach { sa ->
            SubAgentLaneCard(item = sa, compact = compact, onOpenSession = onOpenSession)
        }
    }
}

@Composable
private fun TerminalPreviewBlock(model: ExecutionVisualModel) {
    val cmd = model.terminalCommand ?: return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(chatMutedSurfaceColor(), RoundedCornerShape(Radius.sm))
            .padding(horizontal = Spacing.sm, vertical = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = FeatherIcons.Terminal,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(12.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = cmd,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (model.terminalRunning) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(Brand.Blue, CircleShape)
                )
            }
        }
        if (model.terminalLines.isNotEmpty()) {
            Spacer(Modifier.height(3.dp))
            model.terminalLines.takeLast(5).forEach { line ->
                Text(
                    text = line,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * 聊天流运行中轮次的内联可视化执行卡（取代单行胶囊头，展开仍保留原过程明细）。
 */
@Composable
internal fun InlineExecutionCard(
    model: ExecutionVisualModel,
    expanded: Boolean,
    thinkingLabel: String,
    onToggle: () -> Unit,
    onOpenCanvas: () -> Unit,
    onOpenSubSession: (String) -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.xs),
        shape = RoundedCornerShape(ChatStyle.cardCorner),
        color = chatCardSurfaceColor(),
        border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
    ) {
        Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(Brand.Blue, CircleShape)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = stringResource(R.string.chat_turn_running),
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = model.activeFileName?.let { stringResource(R.string.exec_viz_action_writing, it) } ?: thinkingLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(Spacing.sm))
                Row(
                    modifier = Modifier
                        .background(chatMutedSurfaceColor(), RoundedCornerShape(Radius.pill))
                        .clickable(onClick = onOpenCanvas)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = FeatherIcons.Maximize,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(11.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.exec_viz_open_canvas),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                IconButton(onClick = onToggle, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = FeatherIcons.ChevronDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(16.dp)
                            .rotate(if (expanded) 0f else -90f)
                    )
                }
            }

            Spacer(Modifier.height(Spacing.sm))

            if (model.stages.isEmpty()) {
                Text(
                    text = model.actions.lastOrNull()?.let { "${it.title}" } ?: thinkingLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            } else {
                Column {
                    model.stages.forEachIndexed { index, stage ->
                        val isLast = index == model.stages.lastIndex
                        StageNodeRow(item = stage, isFirst = index == 0, isLast = isLast, content = when (stage.kind) {
                            VisualStageKind.MODIFY -> if (model.files.isNotEmpty()) {
                                {
                                    Column {
                                        model.files.take(3).forEach { file ->
                                            VisualFileCompactRow(item = file, onClick = onOpenCanvas)
                                        }
                                        val previewFile = model.files.firstOrNull { it.status == VisualFileStatus.WRITING }
                                        if (previewFile != null && previewFile.lines.isNotEmpty()) {
                                            Spacer(Modifier.height(Spacing.xs))
                                            VisualCodeBlockWithCursor(
                                                lines = previewFile.lines.take(3),
                                                status = previewFile.status,
                                                lane = previewFile.lane,
                                                ownerLabel = previewFile.ownerLabel ?: stringResource(R.string.exec_viz_main_agent)
                                            )
                                        }
                                    }
                                }
                            } else null
                            VisualStageKind.SUBAGENTS -> if (model.subAgents.isNotEmpty()) {
                                { SubAgentStrip(items = model.subAgents, compact = true, onOpenSession = onOpenSubSession) }
                            } else null
                            else -> null
                        })
                    }
                }
            }

            if (model.terminalCommand != null && model.terminalRunning) {
                Spacer(Modifier.height(Spacing.sm))
                TerminalPreviewBlock(model = model)
            }
        }
    }
}

/**
 * 全屏文件画布页：协作者泳道（主 + 分身）、逐作者成卡的代码与归属光标、底部真实终端流与排队输入栏。
 */
@Composable
internal fun CompletedTurnHeaderRow(
    durationMs: Long?,
    expanded: Boolean,
    turnUsage: TurnUsage?,
    onToggle: () -> Unit,
    onOpenCanvas: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(modifier = Modifier.weight(1f)) {
            TurnCollapseHeader(
                running = false,
                durationMs = durationMs,
                expanded = expanded,
                onToggle = onToggle,
                turnUsage = turnUsage
            )
        }
        Spacer(Modifier.width(Spacing.xs))
        Row(
            modifier = Modifier
                .background(chatMutedSurfaceColor(), RoundedCornerShape(Radius.pill))
                .border(ChatStyle.hairline, chatHairlineColor(), RoundedCornerShape(Radius.pill))
                .clickable(onClick = onOpenCanvas)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = FeatherIcons.Maximize,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(11.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.exec_viz_open_turn_canvas),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

private fun actionIconFor(kind: VisualActionKind): ImageVector = when (kind) {
    VisualActionKind.COMMAND -> FeatherIcons.Terminal
    VisualActionKind.WRITE_FILE -> FeatherIcons.FileText
    VisualActionKind.READ_FILE -> FeatherIcons.FileText
    VisualActionKind.SEARCH -> FeatherIcons.Search
    VisualActionKind.TEAM -> FeatherIcons.GitBranch
    VisualActionKind.PLAN_TODO -> FeatherIcons.Check
    VisualActionKind.SUBAGENT -> FeatherIcons.Cpu
    VisualActionKind.OTHER -> FeatherIcons.Cpu
}

@Composable
private fun actionStatusLabel(status: VisualActionStatus): String = when (status) {
    VisualActionStatus.RUNNING -> stringResource(R.string.exec_viz_action_running)
    VisualActionStatus.DONE -> stringResource(R.string.exec_viz_action_done)
    VisualActionStatus.ERROR -> stringResource(R.string.exec_viz_status_error)
    VisualActionStatus.STOPPED -> stringResource(R.string.exec_viz_action_stopped)
}

private fun formatActionDuration(ms: Long): String =
    if (ms >= 1_000L) String.format(java.util.Locale.US, "%.1fs", ms / 1_000.0) else "${ms}ms"

@Composable
private fun CanvasFilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Radius.pill)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) Brand.Blue else chatMutedSurfaceColor())
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@Composable
private fun TeamLaneCard(item: VisualTeamLaneItem, onOpenSession: (String) -> Unit) {
    val laneColor = AgentCursorPalette.colorForLane(item.lane)
    val sessionId = item.sessionId
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (sessionId != null) Modifier.clickable { onOpenSession(sessionId) } else Modifier),
        shape = RoundedCornerShape(ChatStyle.cardCorner),
        color = chatCardSurfaceColor(),
        border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
    ) {
        Column(modifier = Modifier.padding(Spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(if (item.running) Brand.Blue else laneColor, CircleShape)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = item.roleTag,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = laneColor,
                    modifier = Modifier
                        .background(laneColor.copy(alpha = 0.12f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                    maxLines = 1
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = item.statusLabel,
                    fontSize = 10.5.sp,
                    fontWeight = if (item.running) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (item.running) Brand.Blue else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
            if (!item.latestAction.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = item.latestAction.orEmpty(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ThoughtCard(item: VisualThoughtItem) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    val laneColor = AgentCursorPalette.colorForLane(item.lane)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(ChatStyle.cardCorner),
        color = chatCardSurfaceColor(),
        border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
    ) {
        Column(modifier = Modifier.padding(Spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(14.dp)
                        .background(laneColor, RoundedCornerShape(2.dp))
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = item.ownerLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = laneColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(Spacing.sm))
                if (item.isRunning) {
                    Text(
                        text = stringResource(R.string.exec_viz_thinking_now),
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Brand.Blue,
                        modifier = Modifier
                            .background(Brand.Blue.copy(alpha = 0.1f), RoundedCornerShape(Radius.pill))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            SelectionContainer {
                Text(
                    text = item.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    lineHeight = 19.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else 5,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (item.text.length > 220) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(if (expanded) R.string.exec_viz_collapse_text else R.string.exec_viz_expand_text),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { expanded = !expanded }
                )
            }
        }
    }
}

@Composable
private fun ActionCard(item: VisualActionItem, onOpenSession: (String) -> Unit) {
    var outputExpanded by remember(item.id) { mutableStateOf(false) }
    val laneColor = AgentCursorPalette.colorForLane(item.lane)
    val statusColor = when (item.status) {
        VisualActionStatus.RUNNING -> Brand.Blue
        VisualActionStatus.ERROR -> MaterialTheme.colorScheme.error
        VisualActionStatus.STOPPED -> Color(0xFFB7791F)
        VisualActionStatus.DONE -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(ChatStyle.cardCorner),
        color = chatCardSurfaceColor(),
        border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
    ) {
        Column(modifier = Modifier.padding(Spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = actionIconFor(item.kind),
                    contentDescription = null,
                    tint = laneColor,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = actionStatusLabel(item.status) + (item.durationMs?.takeIf { item.status != VisualActionStatus.RUNNING }?.let { " · ${formatActionDuration(it)}" } ?: ""),
                    fontSize = 10.5.sp,
                    color = statusColor,
                    maxLines = 1
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.ownerLabel,
                    fontSize = 10.5.sp,
                    color = laneColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (item.subSessionId != null) {
                    Text(
                        text = stringResource(R.string.exec_viz_view_subagent) + " ›",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { onOpenSession(item.subSessionId) }
                    )
                }
            }
            if (item.summary.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Surface(
                    color = chatMutedSurfaceColor(),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    SelectionContainer {
                        Text(
                            text = if (item.kind == VisualActionKind.COMMAND) ">_ ${item.summary}" else item.summary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            lineHeight = 16.sp,
                            maxLines = if (outputExpanded) 24 else 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                        )
                    }
                }
            }
            if (item.outputLines.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Surface(
                    color = chatMutedSurfaceColor(),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                        val shown = if (outputExpanded) item.outputLines else item.outputLines.take(4)
                        shown.forEach { line ->
                            Text(
                                text = line,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = if (outputExpanded) 5 else 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                if (item.outputLines.size > 4 || item.outputLines.any { it.length > 80 }) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (outputExpanded) stringResource(R.string.exec_viz_collapse_text)
                        else stringResource(R.string.exec_viz_view_result, item.outputLines.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { outputExpanded = !outputExpanded }
                    )
                }
            }
        }
    }
}

@Composable
internal fun ExecutionCanvasDialog(
    model: ExecutionVisualModel,
    thinkingLabel: String,
    inputDraft: String,
    isBusy: Boolean,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
    onOpenSession: (String) -> Unit
) {
    val canSend = inputDraft.isNotBlank()
    var selectedFilter by remember { mutableIntStateOf(0) }
    val mainAgentLabel = stringResource(R.string.exec_viz_main_agent)
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .padding(horizontal = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = FeatherIcons.X,
                            contentDescription = stringResource(R.string.common_cancel),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Column(modifier = Modifier.weight(1f).padding(horizontal = Spacing.xs)) {
                        Text(
                            text = stringResource(R.string.exec_viz_canvas_title),
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                        Text(
                            text = stringResource(
                                R.string.exec_viz_canvas_subtitle_full,
                                model.files.size,
                                model.thoughts.size,
                                model.actions.size,
                                model.subAgents.size + model.teamLanes.size
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(Spacing.sm))
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(ChatStyle.hairline)
                        .background(chatHairlineColor())
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    CanvasFilterChip(
                        label = stringResource(R.string.exec_viz_filter_all),
                        selected = selectedFilter == 0,
                        onClick = { selectedFilter = 0 }
                    )
                    CanvasFilterChip(
                        label = stringResource(R.string.exec_viz_filter_process),
                        selected = selectedFilter == 1,
                        onClick = { selectedFilter = 1 }
                    )
                    CanvasFilterChip(
                        label = stringResource(R.string.exec_viz_filter_code),
                        selected = selectedFilter == 2,
                        onClick = { selectedFilter = 2 }
                    )
                    CanvasFilterChip(
                        label = stringResource(R.string.exec_viz_filter_lanes),
                        selected = selectedFilter == 3,
                        onClick = { selectedFilter = 3 }
                    )
                }

                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.md),
                    verticalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    if (selectedFilter == 0 || selectedFilter == 3) {
                        if (model.teamLanes.isNotEmpty()) {
                            item(key = "team_lanes_header") {
                                Text(
                                    text = stringResource(R.string.exec_viz_team_section),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            items(items = model.teamLanes, key = { "team:" + it.key }) { lane ->
                                TeamLaneCard(item = lane, onOpenSession = onOpenSession)
                            }
                        }
                        if (model.subAgents.isNotEmpty()) {
                            if (model.teamLanes.isEmpty()) {
                                item(key = "subagents_header") {
                                    Text(
                                        text = stringResource(R.string.exec_viz_team_section),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            item(key = "subagents_strip") {
                                SubAgentStrip(items = model.subAgents, compact = false, onOpenSession = onOpenSession)
                            }
                        }
                        if (model.teamLanes.isEmpty() && model.subAgents.isEmpty() && selectedFilter == 3) {
                            item(key = "solo_agent_card") {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(ChatStyle.cardCorner),
                                    color = chatCardSurfaceColor(),
                                    border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
                                ) {
                                    Row(
                                        modifier = Modifier.padding(Spacing.md),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = FeatherIcons.Cpu,
                                            contentDescription = null,
                                            tint = Brand.Blue,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(Spacing.sm))
                                        Text(
                                            text = mainAgentLabel + " · " + if (model.running) thinkingLabel else stringResource(R.string.exec_viz_action_done),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if ((selectedFilter == 0 || selectedFilter == 2) && model.stages.isNotEmpty()) {
                        item(key = "stages_card") {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(ChatStyle.cardCorner),
                                color = chatCardSurfaceColor(),
                                border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
                            ) {
                                Column(modifier = Modifier.padding(Spacing.md)) {
                                    model.stages.forEachIndexed { index, stage ->
                                        StageNodeRow(
                                            item = stage,
                                            isFirst = index == 0,
                                            isLast = index == model.stages.lastIndex,
                                            content = null
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (selectedFilter == 0 || selectedFilter == 2) {
                        if (model.files.isNotEmpty()) {
                            item(key = "files_header") {
                                Text(
                                    text = stringResource(R.string.exec_viz_files_section),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            items(items = model.files, key = { it.key }) { file ->
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(ChatStyle.cardCorner),
                                    color = chatCardSurfaceColor(),
                                    border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
                                ) {
                                    Column(modifier = Modifier.padding(Spacing.md)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(
                                                imageVector = fileTypeIconFor(file.name),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Spacer(Modifier.width(Spacing.sm))
                                            Text(
                                                text = middleEllipsis(file.name, 38),
                                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Spacer(Modifier.width(Spacing.sm))
                                            Text(
                                                text = when (file.status) {
                                                    VisualFileStatus.WRITING -> stringResource(R.string.exec_viz_status_writing)
                                                    VisualFileStatus.WRITTEN -> stringResource(R.string.exec_viz_status_written)
                                                    VisualFileStatus.ERROR -> stringResource(R.string.exec_viz_status_error)
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1
                                            )
                                        }
                                        Spacer(Modifier.height(3.dp))
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = file.dirPath.ifBlank { file.path },
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Spacer(Modifier.width(Spacing.sm))
                                            if (file.statsKnown) DiffStat(added = file.added, removed = file.removed)
                                        }
                                        Spacer(Modifier.height(Spacing.sm))
                                        VisualCodeBlockWithCursor(
                                            lines = file.lines.take(if (selectedFilter == 2) 30 else 14),
                                            status = file.status,
                                            lane = file.lane,
                                            ownerLabel = file.ownerLabel ?: mainAgentLabel
                                        )
                                        if (file.subSessionId != null) {
                                            Spacer(Modifier.height(Spacing.xs))
                                            Text(
                                                text = stringResource(R.string.exec_viz_view_subagent) + " ›",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.clickable { onOpenSession(file.subSessionId) }
                                            )
                                        }
                                    }
                                }
                            }
                        } else if (selectedFilter == 2) {
                            item(key = "code_empty_state") {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(ChatStyle.cardCorner),
                                    color = chatCardSurfaceColor(),
                                    border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
                                ) {
                                    Text(
                                        text = stringResource(R.string.exec_viz_empty_state),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(Spacing.lg)
                                    )
                                }
                            }
                        }
                    }

                    if (selectedFilter == 0 || selectedFilter == 1) {
                        if (model.thoughts.isNotEmpty()) {
                            item(key = "thoughts_header") {
                                Text(
                                    text = stringResource(R.string.exec_viz_thoughts_section) + " (${model.thoughts.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            items(
                                items = model.thoughts.takeLast(if (selectedFilter == 1) 100 else 30),
                                key = { "thought:" + it.id }
                            ) { thought ->
                                ThoughtCard(item = thought)
                            }
                        }
                        if (model.actions.isNotEmpty()) {
                            item(key = "actions_header") {
                                Text(
                                    text = stringResource(R.string.exec_viz_actions_section) + " (${model.actions.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            items(
                                items = model.actions.takeLast(if (selectedFilter == 1) 200 else 60),
                                key = { "action:" + it.id }
                            ) { action ->
                                ActionCard(item = action, onOpenSession = onOpenSession)
                            }
                        }
                        if (model.thoughts.isEmpty() && model.actions.isEmpty()) {
                            item(key = "process_empty_state") {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(ChatStyle.cardCorner),
                                    color = chatCardSurfaceColor(),
                                    border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
                                ) {
                                    Column(modifier = Modifier.padding(Spacing.lg)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(
                                                imageVector = FeatherIcons.Cpu,
                                                contentDescription = null,
                                                tint = Brand.Blue,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(Modifier.width(Spacing.sm))
                                            Text(
                                                text = if (model.running) thinkingLabel else stringResource(R.string.exec_viz_no_process),
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                }

                if (model.terminalCommand != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(chatCardSurfaceColor())
                            .padding(horizontal = Spacing.lg, vertical = Spacing.xs)
                    ) {
                        TerminalPreviewBlock(model = model)
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(ChatStyle.hairline)
                        .background(chatHairlineColor())
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(chatCardSurfaceColor())
                        .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(Radius.pill),
                        color = chatMutedSurfaceColor(),
                        border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BasicTextField(
                                value = inputDraft,
                                onValueChange = onInputChange,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = Spacing.md, vertical = 10.dp),
                                textStyle = TextStyle(
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = 13.sp
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                maxLines = 3,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
                                decorationBox = { innerTextField ->
                                    Box(contentAlignment = Alignment.CenterStart) {
                                        if (inputDraft.isEmpty()) {
                                            Text(
                                                text = stringResource(R.string.exec_viz_input_hint),
                                                fontSize = 12.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        innerTextField()
                                    }
                                }
                            )
                        }
                    }
                    if (isBusy) {
                        Spacer(Modifier.width(Spacing.xs))
                        Surface(
                            modifier = Modifier.clickable(onClick = onStop),
                            shape = CircleShape,
                            color = chatMutedSurfaceColor(),
                            border = BorderStroke(ChatStyle.hairline, chatHairlineColor())
                        ) {
                            Box(modifier = Modifier.padding(9.dp)) {
                                Box(
                                    modifier = Modifier
                                        .size(12.dp)
                                        .background(MaterialTheme.colorScheme.onSurface, RoundedCornerShape(2.dp))
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(Spacing.xs))
                    Surface(
                        modifier = Modifier.clickable(enabled = canSend, onClick = onSend),
                        shape = CircleShape,
                        color = if (canSend) MaterialTheme.colorScheme.primary else chatMutedSurfaceColor()
                    ) {
                        Box(modifier = Modifier.padding(9.dp)) {
                            Icon(
                                imageVector = FeatherIcons.ArrowUp,
                                contentDescription = stringResource(R.string.chat_send),
                                tint = if (canSend) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
