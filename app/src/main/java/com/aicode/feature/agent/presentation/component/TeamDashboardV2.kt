package com.aicode.feature.agent.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aicode.feature.agent.domain.model.ChatSession
import com.aicode.feature.agent.domain.team.TeamProgressEstimator
import com.aicode.feature.agent.domain.team.TeamRun
import com.aicode.feature.agent.domain.team.TeamSchedulingState
import com.aicode.feature.agent.domain.team.TeamStatus
import com.aicode.feature.agent.domain.team.TeamTask
import com.aicode.feature.agent.domain.team.TeamTaskStatus

@Composable
internal fun TeamDashboardV2(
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
    LaunchedEffect(forceCollapse) { if (forceCollapse) expanded = false }
    LaunchedEffect(team.id, expanded) { onExpandedChange(expanded) }
    LaunchedEffect(team.id, team.status) {
        if (team.status == TeamStatus.COMPLETED || team.status == TeamStatus.STOPPED) onDismiss(team.id)
    }
    if (team.status == TeamStatus.COMPLETED || team.status == TeamStatus.STOPPED) return

    val waiting = remember(team, history) { TeamSchedulingState.waitingTasks(team, history) }
    val progress = remember(team, history, waiting.size) {
        TeamProgressEstimator.estimate(team, history = history, schedulingBlocked = waiting.isNotEmpty())
    }
    val coordinatorMissing = sessionsById[team.coordinatorSessionId] == null
    val accent = when (team.status) {
        TeamStatus.COMPLETED -> MaterialTheme.colorScheme.primary
        TeamStatus.STOPPED, TeamStatus.PAUSED -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }

    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f)) {
                    Text("团队 · ${team.statusLabel()}", fontWeight = FontWeight.SemiBold, color = accent)
                    Text(
                        "${progress.acceptedTasks}/${progress.totalTasks} 已验收 · ${progress.stageLabel()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(if (expanded) "收起" else "展开", style = MaterialTheme.typography.labelMedium, color = accent)
            }

            LinearProgressIndicator(
                progress = progress.progressPercent / 100f,
                modifier = Modifier.fillMaxWidth(),
                color = accent
            )

            if (expanded) {
                Column(
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (coordinatorMissing) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    "协调会话不可用，团队无法继续验收",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { onRebuildCoordinator(team.id) }) { Text("重建") }
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (team.status == TeamStatus.PAUSED) {
                            TextButton(onClick = { onResume(team.id) }) { Text("恢复") }
                        } else {
                            TextButton(onClick = { onPause(team.id) }) { Text("暂停") }
                        }
                        TextButton(onClick = { onStop(team.id) }) { Text("停止") }
                    }

                    team.tasks.forEach { task ->
                        TaskRowV2(task = task, onOpenSession = onOpenSession)
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskRowV2(task: TeamTask, onOpenSession: (String) -> Unit) {
    val preview = task.output.lineSequence().firstOrNull { it.isNotBlank() }?.take(80)
        ?: when (task.status) {
            TeamTaskStatus.RUNNING -> "正在执行…"
            TeamTaskStatus.PENDING -> "等待执行"
            TeamTaskStatus.CANCELLED -> "已取消"
            else -> "暂无输出"
        }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = task.sessionId != null) {
                task.sessionId?.let(onOpenSession)
            },
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(task.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(task.statusLabel(), style = MaterialTheme.typography.labelSmall, color = task.statusColor())
            }
            Text(preview, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
private fun TeamTask.statusColor() = when (status) {
    TeamTaskStatus.ACCEPTED -> MaterialTheme.colorScheme.primary
    TeamTaskStatus.FAILED -> MaterialTheme.colorScheme.error
    TeamTaskStatus.CANCELLED, TeamTaskStatus.BLOCKED -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> MaterialTheme.colorScheme.tertiary
}
