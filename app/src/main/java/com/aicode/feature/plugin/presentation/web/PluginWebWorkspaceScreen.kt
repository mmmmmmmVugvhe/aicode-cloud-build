package com.aicode.feature.plugin.presentation.web

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing

@Composable
internal fun PluginWebWorkspaceScreen(onBack: () -> Unit, onCommand: (String, List<Int>) -> Unit) {
    val state by PluginWebWorkspace.state.collectAsState()
    var deleteId by remember { mutableStateOf<Int?>(null) }
    Scaffold(topBar = { WorkspaceTopBar(state, onBack, onCommand) }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).imePadding()) {
            WorkspaceControls(state)
            if (state.pendingDeletionIds.isNotEmpty()) {
                Text(stringResource(R.string.plugin_web_workspace_cleanup_pending, state.pendingDeletionIds.size),
                    Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (state.instanceIds.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.plugin_web_workspace_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else WorkspacePages(state, onCommand, onDelete = { deleteId = it })
        }
    }
    deleteId?.let { id ->
        WorkspaceDeleteDialog(id, onDismiss = { deleteId = null }, onDelete = {
            deleteId = null
            onCommand("delete", listOf(id))
        })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceTopBar(state: PluginWebWorkspaceState, onBack: () -> Unit,
                            onCommand: (String, List<Int>) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    TopAppBar(title = {
        Column {
            Text(stringResource(R.string.plugin_web_workspace_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.plugin_web_workspace_page_count, state.instanceIds.size),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, navigationIcon = {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.plugin_web_workspace_back))
        }
    }, actions = {
        IconButton(onClick = { onCommand("refresh", state.instanceIds) }, enabled = state.instanceIds.isNotEmpty()) {
            Icon(Icons.Default.Refresh, stringResource(R.string.plugin_web_workspace_refresh_all))
        }
        Box {
            IconButton(onClick = { menu = true }) {
                Icon(Icons.Default.MoreVert, stringResource(R.string.plugin_web_workspace_more))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.plugin_web_workspace_close_all)) },
                    enabled = state.instanceIds.isNotEmpty(), onClick = { menu = false; onCommand("close", state.instanceIds) })
            }
        }
    })
}

@Composable
private fun WorkspaceControls(state: PluginWebWorkspaceState) {
    var layoutMenu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.md),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(selected = !state.focused, onClick = { PluginWebWorkspace.focus(null) },
            label = { Text(stringResource(R.string.plugin_web_workspace_grid)) },
            leadingIcon = { Icon(Icons.Default.GridView, null, Modifier.size(18.dp)) })
        if (state.focused) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                state.instanceIds.forEach { id ->
                    FilterChip(selected = state.focusId == id, onClick = { PluginWebWorkspace.focus(id) },
                        label = { Text(stringResource(R.string.plugin_web_workspace_instance, id + 1)) })
                }
            }
        } else {
            Text(stringResource(R.string.plugin_web_workspace_preview_hint), Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box {
                TextButton(onClick = { layoutMenu = true }) {
                    Text(stringResource(R.string.plugin_web_workspace_columns, state.columns))
                }
                DropdownMenu(expanded = layoutMenu, onDismissRequest = { layoutMenu = false }) {
                    for (columns in 2..4) DropdownMenuItem(
                        text = { Text(stringResource(R.string.plugin_web_workspace_columns, columns)) },
                        onClick = { layoutMenu = false; PluginWebWorkspace.columns(columns) })
                }
            }
        }
    }
}

@Composable
private fun WorkspacePages(state: PluginWebWorkspaceState, onCommand: (String, List<Int>) -> Unit,
                           onDelete: (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(Spacing.sm)) {
        val ids = if (state.focused) listOfNotNull(state.focusId) else state.instanceIds
        val columns = if (state.focused) 1 else state.columns
        val rows = ids.chunked(columns)
        val tileHeight = if (state.focused) maxHeight else
            ((maxHeight - Spacing.sm * (rows.size - 1)) / rows.size).coerceAtLeast(128.dp)
        val scroll = if (state.focused) Modifier else Modifier.verticalScroll(rememberScrollState())
        Column(Modifier.fillMaxSize().then(scroll), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            rows.forEach { row ->
                Row(Modifier.fillMaxWidth().height(tileHeight), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    row.forEach { id ->
                        key(state.pluginId, id) {
                            WorkspaceTile(state.pluginId, id, !state.focused, Modifier.weight(1f), onCommand, onDelete)
                        }
                    }
                    repeat(columns - row.size) { Box(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceTile(pluginId: String, id: Int, preview: Boolean, modifier: Modifier,
                          onCommand: (String, List<Int>) -> Unit, onDelete: (Int) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Surface(modifier, shape = RoundedCornerShape(Radius.mdLarge),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            Row(Modifier.fillMaxWidth().height(40.dp).padding(start = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).fillMaxHeight().clickable(enabled = preview,
                    onClickLabel = stringResource(R.string.plugin_web_workspace_focus)
                ) { PluginWebWorkspace.focus(id) }, verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(if (preview) (id + 1).toString().padStart(2, '0')
                        else stringResource(R.string.plugin_web_workspace_instance, id + 1),
                        style = MaterialTheme.typography.labelMedium)
                    if (preview) Icon(Icons.Default.Fullscreen, null, Modifier.size(14.dp))
                }
                Box {
                    IconButton(onClick = { menu = true }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.MoreVert, stringResource(R.string.plugin_web_workspace_more), Modifier.size(18.dp))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.plugin_web_workspace_refresh)) },
                            onClick = { menu = false; onCommand("refresh", listOf(id)) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.plugin_web_workspace_close)) },
                            onClick = { menu = false; onCommand("close", listOf(id)) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.plugin_web_workspace_delete)) },
                            onClick = { menu = false; onDelete(id) })
                    }
                }
            }
            Box(Modifier.fillMaxSize()) {
                AndroidView(modifier = Modifier.fillMaxSize(),
                    factory = { context -> WorkspaceViewportLayout(context) },
                    update = { parent ->
                        parent.preview(preview)
                        PluginWebWorkspace.attach(parent.context, pluginId, id, parent)
                    }, onRelease = { parent -> PluginWebWorkspace.release(pluginId, id, parent) })
            }
        }
    }
}

@Composable
private fun WorkspaceDeleteDialog(id: Int, onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugin_web_workspace_delete)) },
        text = { Text(stringResource(R.string.plugin_web_workspace_delete_message, id + 1)) },
        confirmButton = { TextButton(onClick = onDelete) { Text(stringResource(R.string.plugin_web_workspace_delete)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.plugin_web_workspace_cancel)) } })
}
