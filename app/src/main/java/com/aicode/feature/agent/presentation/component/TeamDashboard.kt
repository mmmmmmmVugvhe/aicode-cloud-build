package com.aicode.feature.agent.presentation.component

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.ExpandableChevronIcon
import com.aicode.feature.agent.domain.model.ChatSession
import com.aicode.feature.agent.domain.team.TeamCustomization
import com.aicode.feature.agent.domain.team.TeamDispatchMode
import com.aicode.feature.agent.domain.team.TeamProgressEstimator
import com.aicode.feature.agent.domain.team.TeamProgressSnapshot
import com.aicode.feature.agent.domain.team.ReviewMode
import com.aicode.feature.agent.domain.team.TeamReviewGate
import com.aicode.feature.agent.domain.team.TeamRun
import com.aicode.feature.agent.domain.team.TeamSchedulingState
import com.aicode.feature.agent.domain.team.TeamStatus
import com.aicode.feature.agent.domain.team.TeamTask
import com.aicode.feature.agent.domain.team.TeamTaskStatus
import kotlinx.coroutines.delay

internal fun findTeamForSession(runs: List<TeamRun>, sessionId: String?): TeamRun? {
    if (sessionId == null) return null
    return runs.filter { run ->
        sessionId == run.rootSessionId || sessionId == run.coordinatorSessionId ||
            sessionId == run.finalReviewSessionId || sessionId in run.dispatchedSessionIds ||
            run.tasks.any { task ->
                sessionId == task.sessionId || sessionId == task.reviewSessionId ||
                    sessionId == task.activeSessionId
            }
    }.let { matches ->
        matches.filter { it.status == TeamStatus.RUNNING }.ifEmpty { matches }.maxByOrNull { it.updatedAt }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TeamDispatchModeSelector(
    mode: TeamDispatchMode,
    customization: TeamCustomization,
    availableModels: List<String>,
    onModeSelected: (TeamDispatchMode) -> Unit,
    onCustomizationChanged: (TeamCustomization) -> Unit,
    modifier: Modifier = Modifier,
    forceCollapse: Boolean = false,
    teamEnabled: Boolean = false,
    onTeamEnabledChange: (Boolean) -> Unit = {}
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val effectiveExpanded = expanded && !forceCollapse
    val parallelism = customization.workerParallelism
    val summary = if (parallelism != null) {
        stringResource(R.string.team_compact_dispatch_custom, parallelism)
    } else {
        stringResource(
            when (mode) {
                TeamDispatchMode.DIRECT_FOUR -> R.string.team_compact_dispatch_direct
                TeamDispatchMode.DIRECT_EIGHT -> R.string.team_compact_dispatch_direct_eight
                TeamDispatchMode.PAIRED_TWO -> R.string.team_compact_dispatch_paired
            }
        )
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.lg),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.lg))
                    .clickable(enabled = !forceCollapse, role = Role.Button) { expanded = !expanded }
                    .heightIn(min = Spacing.xl * 2)
                    .padding(horizontal = Spacing.md, vertical = Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.team_compact_dispatch_settings_summary, summary),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                ExpandableChevronIcon(
                    expanded = effectiveExpanded,
                    contentDescription = stringResource(
                        if (effectiveExpanded) R.string.team_compact_settings_collapse
                        else R.string.team_compact_settings_expand
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AnimatedVisibility(visible = effectiveExpanded) {
                Column(
                    modifier = Modifier.padding(horizontal = Spacing.md).padding(bottom = Spacing.sm)
                        .heightIn(max = 430.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.team_enabled_title),
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                text = stringResource(
                                    if (teamEnabled) R.string.team_enabled_on_hint else R.string.team_enabled_off_hint
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = teamEnabled,
                            onCheckedChange = onTeamEnabledChange
                        )
                    }
                    Text(
                        text = stringResource(R.string.team_dispatch_mode_title),
                        style = MaterialTheme.typography.labelLarge
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        FilterChip(
                            selected = parallelism == null && mode == TeamDispatchMode.DIRECT_FOUR,
                            onClick = { onModeSelected(TeamDispatchMode.DIRECT_FOUR) },
                            label = { Text(stringResource(R.string.team_dispatch_mode_direct_four)) }
                        )
                        FilterChip(
                            selected = parallelism == null && mode == TeamDispatchMode.DIRECT_EIGHT,
                            onClick = { onModeSelected(TeamDispatchMode.DIRECT_EIGHT) },
                            label = { Text(stringResource(R.string.team_dispatch_mode_direct_eight)) }
                        )
                        FilterChip(
                            selected = parallelism == null && mode == TeamDispatchMode.PAIRED_TWO,
                            onClick = { onModeSelected(TeamDispatchMode.PAIRED_TWO) },
                            label = { Text(stringResource(R.string.team_dispatch_mode_paired_two)) }
                        )
                        TextButton(onClick = { showSettings = true }) {
                            Text(stringResource(R.string.team_customization_button))
                        }
                    }
                    Text(
                        text = if (parallelism != null) {
                            stringResource(R.string.team_customization_parallelism_hint, parallelism)
                        } else {
                            stringResource(
                                when (mode) {
                                    TeamDispatchMode.DIRECT_FOUR -> R.string.team_dispatch_mode_direct_hint
                                    TeamDispatchMode.DIRECT_EIGHT -> R.string.team_dispatch_mode_direct_eight_hint
                                    TeamDispatchMode.PAIRED_TWO -> R.string.team_dispatch_mode_paired_hint
                                }
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.team_dispatch_mode_independent_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.semanticColors.warning
                    )
                    Text(
                        text = stringResource(R.string.team_customization_scope_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    if (showSettings) {
        TeamCustomizationDialog(
            mode = mode,
            customization = customization,
            availableModels = availableModels,
            onDismiss = { showSettings = false },
            onSave = { value ->
                onCustomizationChanged(value)
                showSettings = false
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TeamCustomizationDialog(
    mode: TeamDispatchMode,
    customization: TeamCustomization,
    availableModels: List<String>,
    onDismiss: () -> Unit,
    onSave: (TeamCustomization) -> Unit
) {
    var parallelism by rememberSaveable { mutableStateOf(customization.workerParallelism) }
    var coordinatorModel by rememberSaveable { mutableStateOf(customization.coordinatorModel) }
    var workerModel by rememberSaveable { mutableStateOf(customization.workerModel) }
    var reviewerModel by rememberSaveable { mutableStateOf(customization.reviewerModel) }
    val modelsValid = listOfNotNull(coordinatorModel, workerModel, reviewerModel)
        .all { it in availableModels }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.team_customization_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.team_customization_scope_hint),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = stringResource(R.string.team_customization_parallelism),
                    style = MaterialTheme.typography.labelLarge
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    FilterChip(
                        selected = parallelism == null,
                        onClick = { parallelism = null },
                        label = {
                            Text(stringResource(R.string.team_customization_parallelism_default, mode.maxWorkers))
                        }
                    )
                    (1..8).forEach { count ->
                        FilterChip(
                            selected = parallelism == count,
                            onClick = { parallelism = count },
                            label = { Text(stringResource(R.string.team_customization_parallelism_value, count)) }
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.team_customization_models_hint),
                    style = MaterialTheme.typography.bodySmall
                )
                if (availableModels.isEmpty()) {
                    Text(
                        text = stringResource(R.string.team_customization_models_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.semanticColors.warning
                    )
                }
                TeamRoleModelDropdown(
                    label = stringResource(R.string.team_workflow_role_b),
                    selectedModel = coordinatorModel,
                    availableModels = availableModels,
                    onModelSelected = { coordinatorModel = it }
                )
                TeamRoleModelDropdown(
                    label = stringResource(R.string.team_workflow_role_c_worker),
                    selectedModel = workerModel,
                    availableModels = availableModels,
                    onModelSelected = { workerModel = it }
                )
                TeamRoleModelDropdown(
                    label = stringResource(R.string.team_workflow_role_c_reviewer),
                    selectedModel = reviewerModel,
                    availableModels = availableModels,
                    onModelSelected = { reviewerModel = it }
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = modelsValid,
                onClick = {
                    if (modelsValid) {
                        onSave(
                            TeamCustomization(
                                workerParallelism = parallelism,
                                coordinatorModel = coordinatorModel,
                                workerModel = workerModel,
                                reviewerModel = reviewerModel
                            )
                        )
                    }
                }
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

@Composable
private fun TeamRoleModelDropdown(
    label: String,
    selectedModel: String?,
    availableModels: List<String>,
    onModelSelected: (String?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Text(text = label, style = MaterialTheme.typography.labelLarge)
        Box {
            FilterChip(
                modifier = Modifier.fillMaxWidth(),
                selected = selectedModel != null,
                onClick = { expanded = !expanded },
                label = {
                    Text(
                        text = selectedModel ?: stringResource(R.string.team_customization_model_default),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                trailingIcon = {
                    ExpandableChevronIcon(
                        expanded = expanded,
                        contentDescription = label,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(R.string.team_customization_model_default),
                            fontWeight = if (selectedModel == null) FontWeight.Bold else FontWeight.Normal
                        )
                    },
                    onClick = { onModelSelected(null); expanded = false }
                )
                availableModels.forEach { model ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = model,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (selectedModel == model) FontWeight.Bold else FontWeight.Normal
                            )
                        },
                        onClick = { onModelSelected(model); expanded = false }
                    )
                }
            }
        }
        if (selectedModel != null && selectedModel !in availableModels) {
            Text(
                text = stringResource(R.string.team_customization_model_unavailable, selectedModel),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TeamDashboard(
    team: TeamRun,
    currentSessionId: String?,
    sessionsById: Map<String, ChatSession>,
    runningSessionIds: Set<String>,
    onOpenSession: (String) -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onStop: (String) -> Unit,
    onRebuildCoordinator: (String) -> Unit = {},
    onDismiss: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    forceCollapse: Boolean = false,
    onExpandedChange: (Boolean) -> Unit = {},
    history: List<TeamRun> = emptyList()
) {
    var expanded by rememberSaveable(team.id) { mutableStateOf(false) }
    var confirmResume by rememberSaveable(team.id) { mutableStateOf(false) }
    var confirmStop by rememberSaveable(team.id) { mutableStateOf(false) }
    val effectiveExpanded = expanded && !forceCollapse
    LaunchedEffect(effectiveExpanded) { onExpandedChange(effectiveExpanded) }
    val isTerminal = team.status == TeamStatus.COMPLETED || team.status == TeamStatus.STOPPED
    var collapsedForTerminal by rememberSaveable(team.id) { mutableStateOf(false) }
    // 完成/已停止都不留在对话里：任务全部验收或用户停止后自动移除团队卡片。
    LaunchedEffect(team.id, team.status) {
        if (team.status == TeamStatus.COMPLETED || team.status == TeamStatus.STOPPED) onDismiss(team.id)
    }
    if (team.status == TeamStatus.COMPLETED || team.status == TeamStatus.STOPPED) return
    // 进入终态时只折叠一次，避免任务列表霸屏；用户随后手动展开不再被覆盖。
    LaunchedEffect(team.status) {
        if (isTerminal && !collapsedForTerminal) {
            expanded = false
            collapsedForTerminal = true
        }
    }

    val workerSessionIds = buildSet {
        addAll(team.dispatchedSessionIds)
        team.tasks.forEach { task ->
            task.sessionId?.let { add(it) }
            task.reviewSessionId?.let { add(it) }
            task.activeSessionId?.let { add(it) }
        }
        team.finalReviewSessionId?.let { add(it) }
        remove(team.rootSessionId)
        remove(team.coordinatorSessionId)
    }
    fun isRunning(id: String?): Boolean = id in runningSessionIds
    val runningWorkers = workerSessionIds.count(::isRunning)
    val stopping = com.aicode.feature.agent.domain.team.TeamSessionPolicy.isStopping(team, runningSessionIds)
    val teamIsSettling = stopping || runningWorkers > 0 || isRunning(team.coordinatorSessionId)
    val canPause = team.status == TeamStatus.RUNNING
    // 已停止的团队也允许恢复：停止只结束当前调度，不销毁任务与工作区状态。
    val canResume =
        (team.status == TeamStatus.PAUSED || team.status == TeamStatus.STOPPED) && !teamIsSettling
    val canStop = team.status == TeamStatus.RUNNING || team.status == TeamStatus.PAUSED
    val waitingTasks = remember(team, history) { TeamSchedulingState.waitingTasks(team, history) }
    var progressTick by remember(team.id) { mutableStateOf(0L) }
    LaunchedEffect(team.id, team.status) {
        while (true) {
            delay(1_000)
            progressTick++
        }
    }
    val progress = remember(team, history, waitingTasks, progressTick) {
        TeamProgressEstimator.estimate(team, history = history, schedulingBlocked = waitingTasks.isNotEmpty())
    }
    val waitingForAnotherTeam = waitingTasks.isNotEmpty() && runningWorkers == 0 && !isRunning(team.coordinatorSessionId)
    val statusColor = teamStatusColor(team.status)
    val coordinatorUnavailable =
        team.status != TeamStatus.COMPLETED && sessionsById[team.coordinatorSessionId] == null

    Surface(
        modifier = modifier.fillMaxWidth().padding(bottom = Spacing.xs),
        shape = RoundedCornerShape(Radius.lg),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.sm))
                    .clickable(enabled = !forceCollapse, role = Role.Button) { expanded = !expanded }
                    .heightIn(min = Spacing.xl * 2)
                    .padding(vertical = Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    Text(
                        text = stringResource(
                            R.string.team_compact_progress_summary,
                            progress.progressPercent,
                            progress.acceptedTasks,
                            progress.totalTasks
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    TeamTimingSummary(
                        progress = progress,
                        status = team.status,
                        createdAt = team.createdAt,
                        updatedAt = team.updatedAt
                    )
                }
                TeamStatusLabel(
                    stringResource(
                        if (stopping) R.string.team_workflow_status_stopping
                        else if (waitingForAnotherTeam) R.string.team_workflow_status_waiting_scope
                        else if (team.status == TeamStatus.RUNNING && team.tasks.isEmpty()) {
                            R.string.team_workflow_status_starting
                        } else teamStatusLabel(team.status)
                    ),
                    statusColor
                )
                ExpandableChevronIcon(
                    expanded = effectiveExpanded,
                    contentDescription = stringResource(
                        if (effectiveExpanded) R.string.team_workflow_collapse else R.string.team_workflow_expand
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            waitingTasks.firstOrNull()?.let { wait ->
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(
                            when (wait.reason) {
                                "other_team_final_review" -> R.string.team_workflow_waiting_other_review
                                "other_team_unrestricted" -> R.string.team_workflow_waiting_other_unrestricted
                                else -> R.string.team_workflow_waiting_other_scope
                            },
                            wait.taskId, wait.blockingTeamId.orEmpty().take(8)
                        ),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    wait.blockingRootSessionId?.let { blockingRoot ->
                        TextButton(onClick = { onOpenSession(blockingRoot) }) {
                            Text(stringResource(R.string.team_workflow_open_blocking_team))
                        }
                    }
                }
            }
            AnimatedVisibility(visible = effectiveExpanded) {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(
                        text = stringResource(R.string.team_workflow_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(text = team.goal, style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
                        Text(
                            stringResource(R.string.team_workflow_running_count, runningWorkers, team.maxParallel),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            stringResource(R.string.team_workflow_dispatch_budget, team.dispatchCount, team.maxDispatches),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (team.customization.workerParallelism != null) {
                                stringResource(
                                    R.string.team_dispatch_mode_run_custom,
                                    team.customization.workerParallelism,
                                    team.maxParallel
                                )
                            } else {
                                stringResource(
                                    when (team.dispatchMode) {
                                        TeamDispatchMode.DIRECT_FOUR -> R.string.team_dispatch_mode_run_direct
                                        TeamDispatchMode.DIRECT_EIGHT -> R.string.team_dispatch_mode_run_direct_eight
                                        TeamDispatchMode.PAIRED_TWO -> R.string.team_dispatch_mode_run_paired
                                        null -> R.string.team_dispatch_mode_run_legacy
                                    }
                                )
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = stringResource(R.string.team_compact_eta_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.team_workflow_roles_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TeamSessionLink(
                        label = stringResource(R.string.team_workflow_role_a),
                        sessionId = team.rootSessionId,
                        currentSessionId = currentSessionId,
                        sessionsById = sessionsById,
                        onOpenSession = onOpenSession
                    )
                    TeamSessionLink(
                        label = stringResource(R.string.team_workflow_role_b),
                        sessionId = team.coordinatorSessionId,
                        currentSessionId = currentSessionId,
                        sessionsById = sessionsById,
                        onOpenSession = onOpenSession
                    )
                    if (coordinatorUnavailable) {
                        CoordinatorUnavailableRow(
                            onRebuild = { onRebuildCoordinator(team.id) }
                        )
                    }
                    Text(
                        stringResource(R.string.team_workflow_attempt_budget, team.maxAttempts, team.revision),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.team_workflow_shared_workspace_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        TextButton(onClick = { onPause(team.id) }, enabled = canPause) {
                            Text(stringResource(R.string.team_workflow_pause))
                        }
                        TextButton(onClick = { confirmResume = true }, enabled = canResume) {
                            Text(stringResource(R.string.team_workflow_resume))
                        }
                        TextButton(
                            onClick = { confirmStop = true },
                            enabled = canStop,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        ) {
                            Text(stringResource(R.string.team_workflow_stop))
                        }
                        if (isTerminal) {
                            TextButton(onClick = { onDismiss(team.id) }, enabled = !stopping) {
                                Text(stringResource(R.string.team_workflow_dismiss_record))
                            }
                        }
                    }
                    if (team.status == TeamStatus.PAUSED || team.status == TeamStatus.STOPPED) {
                        Text(
                            stringResource(
                                when {
                                    teamIsSettling -> R.string.team_workflow_settling
                                    team.status == TeamStatus.STOPPED -> R.string.team_workflow_stopped_hint
                                    else -> R.string.team_workflow_resume_hint
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.semanticColors.warning
                        )
                    }
                    Text(
                        stringResource(finalReviewLabel(team)),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (team.finalAccepted) MaterialTheme.semanticColors.success
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    team.finalReviewSessionId?.let { reviewId ->
                        TeamSessionLink(
                            label = stringResource(R.string.team_workflow_final_review_session),
                            sessionId = reviewId,
                            currentSessionId = currentSessionId,
                            sessionsById = sessionsById,
                            onOpenSession = onOpenSession
                        )
                    }
                    if (team.finalReviewCompleted && !team.finalReviewSucceeded && team.finalReviewOutput.isNotBlank()) {
                        Text(
                            team.finalReviewOutput,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.semanticColors.warning,
                            maxLines = 6,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    team.events.lastOrNull()?.reason?.takeIf { it.isNotBlank() }?.let { reason ->
                        Text(
                            stringResource(R.string.team_workflow_latest_reason, reason),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (team.tasks.isNotEmpty()) {
                        Text(
                            stringResource(R.string.team_workflow_task_list_title, team.tasks.size),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (team.tasks.isEmpty()) {
                        Text(
                            stringResource(R.string.team_workflow_no_tasks),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    team.tasks.forEachIndexed { index, task ->
                        key(task.id) {
                            TeamTaskRow(
                                index = index,
                                task = task,
                                team = team,
                                currentSessionId = currentSessionId,
                                sessionsById = sessionsById,
                                onOpenSession = onOpenSession
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmResume && (team.status == TeamStatus.PAUSED || team.status == TeamStatus.STOPPED)) {
        AlertDialog(
            onDismissRequest = { confirmResume = false },
            title = { Text(stringResource(R.string.team_workflow_resume_title)) },
            text = { Text(stringResource(R.string.team_workflow_resume_hint)) },
            confirmButton = {
                TextButton(
                    enabled = canResume,
                    onClick = { confirmResume = false; onResume(team.id) }
                ) { Text(stringResource(R.string.team_workflow_resume_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmResume = false }) {
                    Text(stringResource(R.string.team_workflow_cancel))
                }
            }
        )
    }
    if (confirmStop && canStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text(stringResource(R.string.team_workflow_stop)) },
            text = { Text(stringResource(R.string.team_workflow_stop_hint_resumable)) },
            confirmButton = {
                TextButton(onClick = { confirmStop = false; onStop(team.id) }) {
                    Text(stringResource(R.string.team_workflow_stop))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmStop = false }) {
                    Text(stringResource(R.string.team_workflow_cancel))
                }
            }
        )
    }
}

@Composable
private fun TeamTimingSummary(
    progress: TeamProgressSnapshot,
    status: TeamStatus,
    createdAt: Long,
    updatedAt: Long
) {
    val lowerMs = progress.remainingLowerMs
    val upperMs = progress.remainingUpperMs
    val remaining = when {
        status == TeamStatus.COMPLETED && progress.progressPercent == 100 ->
            stringResource(R.string.team_compact_eta_complete)
        status == TeamStatus.PAUSED -> stringResource(R.string.team_compact_eta_paused)
        status == TeamStatus.STOPPED -> stringResource(R.string.team_compact_eta_stopped)
        progress.stage == "blocked" -> stringResource(R.string.team_compact_eta_blocked)
        lowerMs == null || upperMs == null -> stringResource(R.string.team_compact_eta_waiting)
        upperMs < 60_000 -> stringResource(R.string.team_compact_eta_soon)
        else -> {
            val lowerMinutes = ((lowerMs + 59_999) / 60_000).coerceAtLeast(1)
            val upperMinutes = ((upperMs + 59_999) / 60_000).coerceAtLeast(lowerMinutes)
            if (lowerMinutes == upperMinutes) {
                stringResource(R.string.team_compact_eta_minutes, upperMinutes)
            } else {
                stringResource(R.string.team_compact_eta_range, lowerMinutes, upperMinutes)
            }
        }
    }
    val terminal = status == TeamStatus.COMPLETED || status == TeamStatus.STOPPED
    val elapsedSeconds by produceState(
        initialValue = ((if (terminal) updatedAt else System.currentTimeMillis()) - createdAt).coerceAtLeast(0) / 1_000,
        key1 = createdAt,
        key2 = updatedAt,
        key3 = terminal
    ) {
        while (!terminal) {
            value = (System.currentTimeMillis() - createdAt).coerceAtLeast(0) / 1_000
            delay(1_000)
        }
    }
    val elapsed = stringResource(
        R.string.team_compact_elapsed_value,
        elapsedSeconds / 60,
        elapsedSeconds % 60
    )
    val stage = stringResource(
        when (progress.stage) {
            "planning" -> R.string.team_compact_stage_planning
            "executing" -> R.string.team_compact_stage_executing
            "queued" -> R.string.team_compact_stage_queued
            "awaiting_slot" -> R.string.team_compact_stage_awaiting_slot
            "awaiting_decision" -> R.string.team_compact_stage_awaiting_decision
            "awaiting_final_review" -> R.string.team_compact_stage_awaiting_final_review
            "final_review" -> R.string.team_compact_stage_final_review
            "awaiting_completion" -> R.string.team_compact_stage_awaiting_completion
            "completed" -> R.string.team_compact_stage_completed
            "paused" -> R.string.team_compact_stage_paused
            "stopped" -> R.string.team_compact_stage_stopped
            else -> R.string.team_compact_stage_blocked
        }
    )
    Text(
        text = stringResource(R.string.team_compact_timing_summary, stage, elapsed, remaining),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TeamTaskRow(
    index: Int,
    task: TeamTask,
    team: TeamRun,
    currentSessionId: String?,
    sessionsById: Map<String, ChatSession>,
    onOpenSession: (String) -> Unit
) {
    var expanded by rememberSaveable(team.id, task.id) { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(Radius.mdLarge), color = MaterialTheme.semanticColors.mutedSurface) {
        Column(modifier = Modifier.fillMaxWidth().padding(Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.sm))
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .heightIn(min = Spacing.xl * 2)
                    .padding(vertical = Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.team_workflow_task_index, index + 1, task.title),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TeamStatusLabel(stringResource(taskStatusLabel(task.status)), taskStatusColor(task.status))
                ExpandableChevronIcon(
                    expanded = expanded,
                    contentDescription = stringResource(
                        if (expanded) R.string.team_workflow_collapse else R.string.team_workflow_expand
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (expanded) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
                    Text(
                        stringResource(R.string.team_workflow_task_attempt, task.attempt, team.maxAttempts),
                    style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.team_workflow_task_tier, task.tier),
                    style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    stringResource(
                        R.string.team_workflow_task_progress,
                    progressSnippet(task.output)
                        ?: stringResource(taskProgressFallbackLabel(task.status))
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis
            )
            task.writePaths.firstOrNull()?.takeIf { it.isNotBlank() }?.let { path ->
                val version = task.artifactVersion.take(7)
                Text(
                    text = if (version.isBlank()) {
                        stringResource(R.string.team_workflow_task_artifact_path, path)
                    } else {
                        stringResource(R.string.team_workflow_task_artifact, path, version)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                stringResource(
                    R.string.team_workflow_worker_model,
                    task.model.ifBlank { stringResource(R.string.team_workflow_model_unrecorded) }
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis
            )
            val waitingOn = task.dependencies.filter { id ->
                team.tasks.none { it.id == id && it.status == TeamTaskStatus.ACCEPTED }
            }
            val reason = task.decisionReason.takeIf { it.isNotBlank() }
                ?: when {
                    task.status == TeamTaskStatus.FAILED -> stringResource(R.string.team_workflow_failure_unrecorded)
                    waitingOn.isNotEmpty() && (task.status == TeamTaskStatus.PENDING || task.status == TeamTaskStatus.BLOCKED) ->
                        stringResource(
                            R.string.team_workflow_waiting_dependencies,
                            waitingOn.joinToString { id -> team.tasks.find { it.id == id }?.title ?: id }
                        )
                    task.status == TeamTaskStatus.BLOCKED -> stringResource(R.string.team_workflow_block_unrecorded)
                    else -> null
                }
            reason?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (task.status == TeamTaskStatus.FAILED || task.status == TeamTaskStatus.BLOCKED) {
                        MaterialTheme.semanticColors.warning
                    } else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
                if (task.dependencies.isNotEmpty()) {
                    Text(
                        stringResource(
                            R.string.team_workflow_dependencies,
                            task.dependencies.joinToString { id -> team.tasks.find { it.id == id }?.title ?: id }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TeamSessionLink(
                    label = stringResource(R.string.team_workflow_role_c_worker),
                    sessionId = task.sessionId,
                    currentSessionId = currentSessionId,
                    sessionsById = sessionsById,
                    onOpenSession = onOpenSession
                )
                TeamSessionLink(
                    label = stringResource(R.string.team_workflow_role_c_reviewer),
                    sessionId = task.reviewSessionId,
                    currentSessionId = currentSessionId,
                    sessionsById = sessionsById,
                    onOpenSession = onOpenSession
                )
            }
        }
    }
}

@Composable
private fun CoordinatorUnavailableRow(onRebuild: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(Radius.mdLarge),
        color = MaterialTheme.semanticColors.warning.copy(alpha = 0.12f)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                stringResource(R.string.team_workflow_coordinator_missing),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.semanticColors.warning
            )
            TextButton(onClick = onRebuild) {
                Text(stringResource(R.string.team_workflow_coordinator_rebuild))
            }
        }
    }
}

private fun progressSnippet(output: String): String? = output
    .replace('\n', ' ')
    .replace('\r', ' ')
    .trim()
    .takeIf { it.isNotBlank() }
    ?.take(60)

@StringRes
private fun taskProgressFallbackLabel(status: TeamTaskStatus): Int = when (status) {
    TeamTaskStatus.PENDING -> R.string.team_workflow_task_progress_pending
    TeamTaskStatus.RUNNING -> R.string.team_workflow_task_progress_running
    TeamTaskStatus.AWAITING_REVIEW -> R.string.team_workflow_task_progress_review
    TeamTaskStatus.ACCEPTED -> R.string.team_workflow_task_progress_accepted
    TeamTaskStatus.FAILED -> R.string.team_workflow_task_progress_failed
    TeamTaskStatus.BLOCKED -> R.string.team_workflow_task_progress_blocked
    TeamTaskStatus.CANCELLED -> R.string.team_workflow_task_progress_cancelled
}

@Composable
private fun TeamSessionLink(
    label: String,
    sessionId: String?,
    currentSessionId: String?,
    sessionsById: Map<String, ChatSession>,
    onOpenSession: (String) -> Unit
) {
    val session = sessionsById[sessionId]
    Column {
        TextButton(
            onClick = { sessionId?.let(onOpenSession) },
            enabled = session != null && sessionId != currentSessionId
        ) {
            Text(
                when {
                    sessionId == currentSessionId -> stringResource(R.string.team_workflow_current_session, label)
                    sessionId == null -> stringResource(R.string.team_workflow_session_pending, label)
                    session == null -> stringResource(R.string.team_workflow_session_unavailable, label)
                    else -> label
                }
            )
        }
        session?.model?.takeIf { it.isNotBlank() }?.let { model ->
            Text(
                stringResource(R.string.team_workflow_session_model, model),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.md)
            )
        }
    }
}

@Composable
private fun TeamStatusLabel(text: String, color: Color) {
    Surface(
        modifier = Modifier.widthIn(max = Spacing.xxl * 4),
        shape = RoundedCornerShape(Radius.xs),
        color = color.copy(alpha = 0.12f)
    ) {
        Text(
            text,
            color = color,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs)
        )
    }
}

@StringRes
private fun teamStatusLabel(status: TeamStatus): Int = when (status) {
    TeamStatus.RUNNING -> R.string.team_workflow_status_running
    TeamStatus.PAUSED -> R.string.team_workflow_status_paused
    TeamStatus.STOPPED -> R.string.team_workflow_status_stopped
    TeamStatus.COMPLETED -> R.string.team_workflow_status_completed
}

@StringRes
private fun taskStatusLabel(status: TeamTaskStatus): Int = when (status) {
    TeamTaskStatus.PENDING -> R.string.team_workflow_task_pending
    TeamTaskStatus.RUNNING -> R.string.team_workflow_task_running
    TeamTaskStatus.AWAITING_REVIEW -> R.string.team_workflow_task_review
    TeamTaskStatus.ACCEPTED -> R.string.team_workflow_task_accepted
    TeamTaskStatus.FAILED -> R.string.team_workflow_task_failed
    TeamTaskStatus.BLOCKED -> R.string.team_workflow_task_blocked
    TeamTaskStatus.CANCELLED -> R.string.team_workflow_task_cancelled
}

@StringRes
private fun finalReviewLabel(team: TeamRun): Int = when {
    team.finalAccepted -> R.string.team_workflow_final_accepted
    team.status == TeamStatus.STOPPED -> R.string.team_workflow_final_stopped
    team.status == TeamStatus.PAUSED -> R.string.team_workflow_final_paused
    team.finalReviewActive -> R.string.team_workflow_final_reviewing
    team.finalReviewQueued -> R.string.team_workflow_final_review_queued
    team.finalReviewCompleted && team.finalReviewSucceeded &&
        (team.reviewMode == ReviewMode.NONE || TeamReviewGate.rejection(team.finalReviewOutput) == null) ->
        R.string.team_workflow_final_awaiting_acceptance
    team.finalReviewCompleted -> R.string.team_workflow_final_changes_requested
    team.tasks.isNotEmpty() && team.tasks.all { it.status == TeamTaskStatus.ACCEPTED } ->
        R.string.team_workflow_final_awaiting_review
    else -> R.string.team_workflow_final_awaiting_tasks
}

@Composable
private fun teamStatusColor(status: TeamStatus): Color = when (status) {
    TeamStatus.RUNNING -> MaterialTheme.semanticColors.info
    TeamStatus.PAUSED -> MaterialTheme.semanticColors.warning
    TeamStatus.STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant
    TeamStatus.COMPLETED -> MaterialTheme.semanticColors.success
}

@Composable
private fun taskStatusColor(status: TeamTaskStatus): Color = when (status) {
    TeamTaskStatus.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
    TeamTaskStatus.RUNNING, TeamTaskStatus.AWAITING_REVIEW -> MaterialTheme.semanticColors.info
    TeamTaskStatus.ACCEPTED -> MaterialTheme.semanticColors.success
    TeamTaskStatus.FAILED -> MaterialTheme.colorScheme.error
    TeamTaskStatus.BLOCKED -> MaterialTheme.semanticColors.warning
    TeamTaskStatus.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
}
