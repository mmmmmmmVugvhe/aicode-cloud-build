package com.aicode.feature.agent.presentation.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aicode.feature.agent.domain.model.ChatSession
import com.aicode.feature.agent.domain.team.TeamProgressEstimator
import com.aicode.feature.agent.domain.team.TeamRun
import com.aicode.feature.agent.domain.team.TeamStatus
import com.aicode.feature.agent.domain.team.TeamTask
import com.aicode.feature.agent.domain.team.TeamTaskStatus
import com.aicode.feature.agent.domain.team.TeamWorkState
import kotlinx.coroutines.delay

private enum class TaskFilter(val label: String) {
    ALL("全部"), RUNNING("运行中"), REVIEW("待审"), ISSUES("异常"), DONE("已验收")
}

@Composable
internal fun TeamDashboardV3(
    team: TeamRun,
    currentSessionId: String?,
    sessionsById: Map<String, ChatSession>,
    runningSessionIds: Set<String>,
    history: List<TeamRun>,
    onOpenSession: (String) -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onStop: (String) -> Unit,
    onRebuildCoordinator: (String) -> Unit = {},
    onDismiss: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    forceCollapse: Boolean = false,
    onExpandedChange: (Boolean) -> Unit = {},
) {
    var expanded by rememberSaveable(team.id) { mutableStateOf(!forceCollapse) }
    var filter by rememberSaveable(team.id) { mutableStateOf(TaskFilter.ALL) }
    var expandedTaskId by rememberSaveable(team.id) { mutableStateOf<String?>(null) }
    val terminal = team.status == TeamStatus.COMPLETED || team.status == TeamStatus.STOPPED
    LaunchedEffect(forceCollapse) { if (forceCollapse) expanded = false }
    LaunchedEffect(team.id, expanded) { onExpandedChange(expanded && !terminal) }
    LaunchedEffect(team.id, team.status) {
        if (terminal) onDismiss(team.id)
    }
    // Keep the panel alive while the runtime defers dismissal, so a finished team never leaves a
    // blank gap and its outcome stays readable.
    var tick by remember(team.id) { mutableIntStateOf(0) }
    LaunchedEffect(team.id, terminal) {
        while (!terminal) {
            delay(1_000)
            tick++
        }
    }

    val waiting = remember(team, history) { TeamWorkState.waiting(team, history) }
    val snapshot = remember(team, history, waiting.size, tick) {
        TeamProgressEstimator.estimate(team, history = history, schedulingBlocked = waiting.isNotEmpty())
    }
    val progress by animateFloatAsState(snapshot.progressPercent / 100f, label = "teamProgress")
    val accepted = team.tasks.count { it.status == TeamTaskStatus.ACCEPTED }
    val working = TeamWorkState.working(team)
    val running = team.tasks.count { it.status == TeamTaskStatus.RUNNING }
    val coordinatorMissing = team.status == TeamStatus.PAUSED &&
        sessionsById[team.coordinatorSessionId] == null && team.coordinatorSessionId !in runningSessionIds
    val compactChild = currentSessionId != null && currentSessionId != team.rootSessionId
    LaunchedEffect(team.id, currentSessionId) { if (compactChild) expanded = false }
    val filtered = remember(team, filter) {
        when (filter) {
            TaskFilter.ALL -> team.tasks
            TaskFilter.RUNNING -> team.tasks.filter { it.status == TeamTaskStatus.RUNNING || it.status == TeamTaskStatus.PENDING }
            TaskFilter.REVIEW -> team.tasks.filter { it.status == TeamTaskStatus.AWAITING_REVIEW }
            TaskFilter.ISSUES -> team.tasks.filter { it.status == TeamTaskStatus.FAILED || it.status == TeamTaskStatus.BLOCKED }
            TaskFilter.DONE -> team.tasks.filter { it.status == TeamTaskStatus.ACCEPTED }
        }
    }

    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable {
                    if (compactChild) onOpenSession(team.rootSessionId) else expanded = !expanded
                },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.size(52.dp)) {
                    CircularProgressIndicator(
                        progress = progress,
                        modifier = Modifier.size(52.dp),
                        strokeWidth = 5.dp,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                    Text("$accepted", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("团队 · ${team.statusLabel()}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "$working 干活 · ${waiting.size} 空等 · $accepted/${team.tasks.size} 已验收 · ${snapshot.stageLabel()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    waiting.firstOrNull()?.let { item ->
                        Text(
                            "等待：${item.title} · ${item.reasonLabel()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Text(
                    if (compactChild) "查看团队" else if (expanded) "收起" else "展开",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (!compactChild && coordinatorMissing) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "协调会话不可用",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { onRebuildCoordinator(team.id) }) { Text("重建") }
                    }
                }
            }

            if (!compactChild && !terminal) {
                AnimatedVisibility(
                    visible = expanded,
                    enter = fadeIn(tween(90)) + expandVertically(tween(130)),
                exit = fadeOut(tween(80)) + shrinkVertically(tween(120))
            ) {
                Column {
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (team.status == TeamStatus.PAUSED) {
                            TextButton(onClick = { onResume(team.id) }) { Text("恢复") }
                        } else {
                            TextButton(onClick = { onPause(team.id) }) { Text("暂停") }
                        }
                        TextButton(onClick = { onStop(team.id) }) {
                            Text("停止", color = MaterialTheme.colorScheme.error)
                        }
                        Spacer(Modifier.weight(1f))
                        Text(
                            "$running 运行中 · ${team.tasks.size} 任务",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    ) {
                        TaskFilter.entries.forEach { item ->
                            val count = when (item) {
                                TaskFilter.ALL -> team.tasks.size
                                TaskFilter.RUNNING -> team.tasks.count { it.status == TeamTaskStatus.RUNNING || it.status == TeamTaskStatus.PENDING }
                                TaskFilter.REVIEW -> team.tasks.count { it.status == TeamTaskStatus.AWAITING_REVIEW }
                                TaskFilter.ISSUES -> team.tasks.count { it.status == TeamTaskStatus.FAILED || it.status == TeamTaskStatus.BLOCKED }
                                TaskFilter.DONE -> accepted
                            }
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = if (filter == item) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                modifier = Modifier.clip(RoundedCornerShape(50)).clickable { filter = item }
                            ) {
                                Text(
                                    "${item.label} $count",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    color = if (filter == item) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    if (waiting.isNotEmpty()) {
                        Column(
                            modifier = Modifier.padding(bottom = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            waiting.take(4).forEach { item ->
                                Text(
                                    "${item.title} · ${item.reasonLabel()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 340.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (filtered.isEmpty()) {
                            item { Text("该分组暂无任务", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp)) }
                        }
                        items(filtered, key = { it.id }) { task ->
                            TaskRowV3(
                                task = task,
                                expanded = expandedTaskId == task.id,
                                onToggle = { expandedTaskId = if (expandedTaskId == task.id) null else task.id },
                                onOpenSession = { id ->
                                    expanded = false
                                    expandedTaskId = null
                                    onOpenSession(id)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
}

@Composable
private fun TaskRowV3(
    task: TeamTask,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenSession: (String) -> Unit
) {
    val preview = task.output.lineSequence().firstOrNull { it.isNotBlank() }?.take(90)
        ?: when (task.status) {
            TeamTaskStatus.RUNNING -> "正在执行"
            TeamTaskStatus.PENDING -> "等待执行"
            TeamTaskStatus.CANCELLED -> "已取消"
            else -> "暂无输出"
        }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onToggle() },
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(7.dp).background(task.statusColor(), CircleShape))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(task.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(preview, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                Text(task.statusLabel(), style = MaterialTheme.typography.labelSmall, color = task.statusColor())
            }
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(tween(80)) + expandVertically(tween(110)),
                exit = fadeOut(tween(70)) + shrinkVertically(tween(100))
            ) {
                Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    Text(task.output.ifBlank { "暂无输出" }, style = MaterialTheme.typography.bodySmall, maxLines = 8, overflow = TextOverflow.Ellipsis)
                    Row {
                        if (task.sessionId != null) {
                            TextButton(onClick = { task.sessionId?.let(onOpenSession) }) { Text("进入子会话") }
                        }
                        TextButton(onClick = onToggle) { Text("收起") }
                    }
                }
            }
        }
    }
}

private fun TeamRun.statusLabel(): String = when (status) {
    TeamStatus.RUNNING -> "运行中"
    TeamStatus.PAUSED -> "已暂停"
    TeamStatus.COMPLETED -> "已完成"
    TeamStatus.STOPPED -> "已停止"
    else -> status.name.lowercase()
}

private fun com.aicode.feature.agent.domain.team.TeamProgressSnapshot.stageLabel(): String = when (stage) {
    "completed" -> "已完成"
    "awaiting_final_review" -> "等待最终审查"
    "final_review" -> "最终审查中"
    "awaiting_decision" -> "待决策"
    "awaiting_slot" -> "等待可用执行槽"
    "awaiting_completion" -> "等待最终确认"
    "planning" -> "规划中"
    "blocked" -> "任务受阻"
    "queued" -> "等待调度"
    "paused" -> "已暂停"
    "stopped" -> "已停止"
    "executing" -> "运行中"
    else -> stage
}

private fun com.aicode.feature.agent.domain.team.TeamWaitItem.reasonLabel(): String = when (reason) {
    "dependency" -> "等依赖任务验收"
    "write_scope" -> "写范围被占用"
    "parallel" -> "并发已满"
    "budget" -> "派发预算用尽"
    "capacity" -> "全局执行槽已满"
    "other_team_scope" -> "其他团队占用写范围"
    "other_team_unrestricted" -> "其他团队占用工作区"
    "other_team_final_review" -> "其他团队终审中"
    else -> reason
}

private fun TeamTask.statusLabel(): String = when (status) {
    TeamTaskStatus.PENDING -> "排队"
    TeamTaskStatus.RUNNING -> "运行中"
    TeamTaskStatus.AWAITING_REVIEW -> "待验收"
    TeamTaskStatus.ACCEPTED -> "已验收"
    TeamTaskStatus.FAILED -> "失败"
    TeamTaskStatus.BLOCKED -> "阻塞"
    TeamTaskStatus.CANCELLED -> "已取消"
}

@Composable
private fun TeamTask.statusColor(): Color = when (status) {
    TeamTaskStatus.ACCEPTED -> MaterialTheme.colorScheme.primary
    TeamTaskStatus.FAILED -> MaterialTheme.colorScheme.error
    TeamTaskStatus.CANCELLED, TeamTaskStatus.BLOCKED -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> MaterialTheme.colorScheme.tertiary
}
