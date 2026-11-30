package com.aicode.feature.agent.presentation.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.feature.agent.domain.team.TeamDispatchMode

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TeamDispatchModeSelector(
    mode: TeamDispatchMode,
    onModeSelected: (TeamDispatchMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.lg),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = stringResource(R.string.team_dispatch_mode_title),
                style = MaterialTheme.typography.labelLarge
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                FilterChip(
                    selected = mode == TeamDispatchMode.DIRECT_FOUR,
                    onClick = { onModeSelected(TeamDispatchMode.DIRECT_FOUR) },
                    label = { Text(stringResource(R.string.team_dispatch_mode_direct_four)) }
                )
                FilterChip(
                    selected = mode == TeamDispatchMode.PAIRED_TWO,
                    onClick = { onModeSelected(TeamDispatchMode.PAIRED_TWO) },
                    label = { Text(stringResource(R.string.team_dispatch_mode_paired_two)) }
                )
            }
            Text(
                text = stringResource(
                    if (mode == TeamDispatchMode.DIRECT_FOUR) {
                        R.string.team_dispatch_mode_direct_hint
                    } else {
                        R.string.team_dispatch_mode_paired_hint
                    }
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.team_dispatch_mode_independent_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.semanticColors.warning
            )
        }
    }
}
