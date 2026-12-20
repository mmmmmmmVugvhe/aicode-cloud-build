package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.sp
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.TokenStatsPalette
import com.aicode.core.theme.semanticColors
import com.aicode.core.util.formatCostUsd
import com.aicode.feature.agent.data.local.dao.CallSummary
import com.aicode.feature.agent.data.local.dao.DayCallStats
import com.aicode.feature.agent.data.local.dao.ModelCallStats
import com.aicode.feature.agent.data.local.dao.ProviderCallStats
import com.aicode.feature.agent.data.local.dao.RecentCallRecord
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import com.aicode.feature.agent.presentation.component.formatTokenCount
import com.aicode.feature.settings.presentation.TokenStatsPeriod
import com.aicode.feature.settings.presentation.TokenStatsUiState
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberBottom
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberStart
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.common.component.rememberTextComponent
import com.patrykandpatrick.vico.core.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.core.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.core.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.core.cartesian.data.lineSeries
import com.patrykandpatrick.vico.core.cartesian.layer.LineCartesianLayer
import com.patrykandpatrick.vico.core.common.Fill
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.X
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

private val INPUT_COLOR = TokenStatsPalette.Input
private val OUTPUT_COLOR = TokenStatsPalette.Output
private val CACHE_COLOR = TokenStatsPalette.Cache
private val SUCCESS_COLOR = Color(0xFF2E7D32)
private val WARNING_COLOR = Color(0xFFE65100)

private const val STATS_PAGE_SIZE = 5
private const val CALLS_PAGE_SIZE = 10

/** Token 统计页：周期与维度筛选 + 概览 + 趋势图 + 渠道/模型排行 + 调用明细。使用 LazyColumn 实现虚拟化渲染，消除首帧卡顿。 */
@Composable
internal fun TokenStatsSection(
    state: TokenStatsUiState,
    onSelectPeriod: (TokenStatsPeriod) -> Unit,
    onSelectPage: (Int) -> Unit,
    onSelectProviderPage: (Int) -> Unit = {},
    onSelectModelPage: (Int) -> Unit = {},
    onSelectFilterProvider: (String?) -> Unit = {},
    onSelectFilterModel: (String?) -> Unit = {},
    onClearFilters: () -> Unit = {}
) {
    val context = LocalContext.current
    val lazyListState = rememberLazyListState()

    LazyColumn(
        state = lazyListState,
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Spacing.lg),
        contentPadding = PaddingValues(top = Spacing.sm, bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        // ── 周期切换 ──
        item(key = "period_selector") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                TokenStatsPeriod.entries.forEach { period ->
                    FilterChip(
                        selected = state.period == period,
                        onClick = { onSelectPeriod(period) },
                        label = { Text(stringResource(period.labelRes), fontSize = 13.sp) },
                        shape = RoundedCornerShape(50),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                            containerColor = MaterialTheme.semanticColors.cardSurface,
                            labelColor = MaterialTheme.colorScheme.onSurface
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = state.period == period,
                            borderColor = MaterialTheme.semanticColors.subtleBorder,
                            selectedBorderColor = Color.Transparent
                        ),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // ── 筛选栏（供应商 + 模型 + 清除） ──
        item(key = "filter_bar") {
            TokenStatsFilterBar(
                selectedProviderId = state.filterProviderId,
                selectedModel = state.filterModel,
                availableProviders = state.availableProviders,
                availableModels = state.availableModels,
                onSelectProvider = onSelectFilterProvider,
                onSelectModel = onSelectFilterModel,
                onClearFilters = onClearFilters
            )
        }

        // ── 概览卡片（无数据时保留占位，值显示 -）──
        item(key = "summary_cards") {
            val summary = state.summary
            val hasData = summary != null && summary.calls > 0
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    SummaryCard(
                        label = stringResource(R.string.settings_token_stats_total),
                        value = if (hasData) formatTokenCount(summary.inputTokens + summary.outputTokens) else "-",
                        sub = if (hasData) stringResource(
                            R.string.settings_token_stats_token_breakdown,
                            formatTokenCount(summary.inputTokens),
                            formatTokenCount(summary.outputTokens)
                        ) else null,
                        modifier = Modifier.weight(1f)
                    )
                    SummaryCard(
                        label = stringResource(R.string.settings_token_stats_requests),
                        value = if (hasData) String.format(Locale.getDefault(), "%,d", summary.calls) else "-",
                        sub = if (hasData && summary.errors > 0) {
                            stringResource(
                                R.string.settings_token_stats_request_failures,
                                String.format(Locale.getDefault(), "%,d", summary.errors)
                            )
                        } else null,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    SummaryCard(
                        label = stringResource(R.string.settings_token_stats_cost),
                        value = if (hasData) formatCostUsd(state.totalCostUsd) else "-",
                        modifier = Modifier.weight(1f)
                    )
                    SummaryCard(
                        label = stringResource(R.string.settings_token_stats_cache_hit_rate),
                        value = if (hasData) formatCacheHitRate(summary) else "-",
                        sub = if (hasData) formatCache(context, summary.cachedInputTokens, summary.cacheCreationTokens) else null,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // ── 趋势图（无数据或仅单点时整块不渲染，避免 Vico 空 series / 单点 xStep 异常）──
        if (state.trend.size > 1) {
            item(key = "trend_chart") {
                Column {
                    SettingsGroupHeader(text = stringResource(R.string.settings_token_stats_trend))
                    Spacer(Modifier.height(Spacing.xs))
                    SettingsGroup {
                        TokenTrendChart(
                            trend = state.trend,
                            isHourly = state.period == TokenStatsPeriod.TODAY
                        )
                        SettingsDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.lg)
                        ) {
                            LegendDot(INPUT_COLOR, stringResource(R.string.settings_token_stats_legend_input))
                            LegendDot(OUTPUT_COLOR, stringResource(R.string.settings_token_stats_legend_output))
                            LegendDot(CACHE_COLOR, stringResource(R.string.settings_token_stats_legend_cached))
                        }
                    }
                }
            }
        }

        // ── 渠道统计（无数据时显示占位）──
        item(key = "provider_stats_header") {
            SettingsGroupHeader(text = stringResource(R.string.settings_token_stats_provider))
        }
        item(key = "provider_stats_content") {
            SettingsGroup {
                if (state.providers.isEmpty()) {
                    EmptyStatsPlaceholder()
                } else {
                    state.providers.forEachIndexed { index, p ->
                        if (index > 0) SettingsDivider()
                        ProviderStatsRow(
                            p = p,
                            keyCount = state.providerKeyCounts[p.providerId],
                            isSelected = state.filterProviderId == p.providerId,
                            onClick = {
                                if (state.filterProviderId == p.providerId) {
                                    onSelectFilterProvider(null)
                                } else {
                                    onSelectFilterProvider(p.providerId)
                                }
                            }
                        )
                    }
                    if (state.providersTotal > STATS_PAGE_SIZE) {
                        SettingsDivider()
                        StatsPaginationBar(
                            page = state.providersPage,
                            total = state.providersTotal,
                            pageSize = STATS_PAGE_SIZE,
                            onSelectPage = onSelectProviderPage
                        )
                    }
                }
            }
        }

        // ── 模型统计（无数据时显示占位）──
        item(key = "model_stats_header") {
            SettingsGroupHeader(text = stringResource(R.string.settings_token_stats_model))
        }
        item(key = "model_stats_content") {
            SettingsGroup {
                if (state.models.isEmpty()) {
                    EmptyStatsPlaceholder()
                } else {
                    state.models.forEachIndexed { index, m ->
                        if (index > 0) SettingsDivider()
                        ModelStatsRow(
                            m = m,
                            isSelected = state.filterModel == m.model,
                            onClick = {
                                if (state.filterModel == m.model) {
                                    onSelectFilterModel(null)
                                } else {
                                    onSelectFilterModel(m.model)
                                }
                            }
                        )
                    }
                    if (state.modelsTotal > STATS_PAGE_SIZE) {
                        SettingsDivider()
                        StatsPaginationBar(
                            page = state.modelsPage,
                            total = state.modelsTotal,
                            pageSize = STATS_PAGE_SIZE,
                            onSelectPage = onSelectModelPage
                        )
                    }
                }
            }
        }

        // ── 调用明细（无数据时显示占位）──
        item(key = "calls_header") {
            SettingsGroupHeader(text = stringResource(R.string.settings_token_stats_recent_calls))
        }
        item(key = "calls_content") {
            SettingsGroup {
                if (state.recentCalls.isEmpty()) {
                    EmptyStatsPlaceholder()
                } else {
                    CallRecordsTable(
                        calls = state.recentCalls,
                        costs = state.recentCallCosts,
                        page = state.callsPage,
                        total = state.callsTotal,
                        onSelectPage = onSelectPage
                    )
                }
            }
        }
    }
}

/** 顶部筛选条：提供商下拉、模型下拉以及一键清除。 */
@Composable
private fun TokenStatsFilterBar(
    selectedProviderId: String?,
    selectedModel: String?,
    availableProviders: List<Pair<String, String>>,
    availableModels: List<String>,
    onSelectProvider: (String?) -> Unit,
    onSelectModel: (String?) -> Unit,
    onClearFilters: () -> Unit
) {
    var providerMenuExpanded by remember { mutableStateOf(false) }
    var modelMenuExpanded by remember { mutableStateOf(false) }

    val hasFilter = selectedProviderId != null || selectedModel != null
    val providerDisplayName = availableProviders.firstOrNull { it.first == selectedProviderId }?.second
        ?: selectedProviderId

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 供应商筛选下拉
        Box(modifier = Modifier.weight(1f)) {
            FilterChip(
                selected = selectedProviderId != null,
                onClick = { providerMenuExpanded = true },
                label = {
                    Text(
                        text = if (selectedProviderId != null) {
                            stringResource(R.string.settings_token_stats_filter_provider, providerDisplayName.orEmpty())
                        } else {
                            stringResource(R.string.settings_token_stats_filter_all_providers)
                        },
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                trailingIcon = {
                    Icon(
                        imageVector = FeatherIcons.ChevronDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                shape = RoundedCornerShape(Radius.mdLarge),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    containerColor = MaterialTheme.semanticColors.cardSurface,
                    labelColor = MaterialTheme.colorScheme.onSurface
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = selectedProviderId != null,
                    borderColor = MaterialTheme.semanticColors.subtleBorder,
                    selectedBorderColor = MaterialTheme.colorScheme.primary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
            )
            DropdownMenu(
                expanded = providerMenuExpanded,
                onDismissRequest = { providerMenuExpanded = false }
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.settings_token_stats_filter_all_providers)) },
                    trailingIcon = if (selectedProviderId == null) {
                        { Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    } else null,
                    onClick = {
                        onSelectProvider(null)
                        providerMenuExpanded = false
                    }
                )
                availableProviders.forEach { (id, name) ->
                    DropdownMenuItem(
                        text = { Text(name) },
                        trailingIcon = if (selectedProviderId == id) {
                            { Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else null,
                        onClick = {
                            onSelectProvider(id)
                            providerMenuExpanded = false
                        }
                    )
                }
            }
        }

        // 模型筛选下拉
        Box(modifier = Modifier.weight(1f)) {
            FilterChip(
                selected = selectedModel != null,
                onClick = { modelMenuExpanded = true },
                label = {
                    Text(
                        text = if (selectedModel != null) {
                            stringResource(R.string.settings_token_stats_filter_model, selectedModel)
                        } else {
                            stringResource(R.string.settings_token_stats_filter_all_models)
                        },
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                trailingIcon = {
                    Icon(
                        imageVector = FeatherIcons.ChevronDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                shape = RoundedCornerShape(Radius.mdLarge),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    containerColor = MaterialTheme.semanticColors.cardSurface,
                    labelColor = MaterialTheme.colorScheme.onSurface
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = selectedModel != null,
                    borderColor = MaterialTheme.semanticColors.subtleBorder,
                    selectedBorderColor = MaterialTheme.colorScheme.primary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
            )
            DropdownMenu(
                expanded = modelMenuExpanded,
                onDismissRequest = { modelMenuExpanded = false }
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.settings_token_stats_filter_all_models)) },
                    trailingIcon = if (selectedModel == null) {
                        { Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    } else null,
                    onClick = {
                        onSelectModel(null)
                        modelMenuExpanded = false
                    }
                )
                availableModels.forEach { modelName ->
                    DropdownMenuItem(
                        text = { Text(modelName) },
                        trailingIcon = if (selectedModel == modelName) {
                            { Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else null,
                        onClick = {
                            onSelectModel(modelName)
                            modelMenuExpanded = false
                        }
                    )
                }
            }
        }

        // 清除筛选按钮
        if (hasFilter) {
            FilterChip(
                selected = true,
                onClick = onClearFilters,
                label = { Text(stringResource(R.string.settings_token_stats_filter_clear), fontSize = 13.sp) },
                trailingIcon = {
                    Icon(
                        imageVector = FeatherIcons.X,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                shape = RoundedCornerShape(Radius.mdLarge),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.semanticColors.cardSurface,
                    selectedLabelColor = MaterialTheme.colorScheme.error
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = true,
                    borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.5f),
                    selectedBorderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                ),
                modifier = Modifier.height(40.dp)
            )
        }
    }
}

@Composable
private fun SummaryCard(label: String, value: String, sub: String? = null, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(Radius.lg),
        color = MaterialTheme.semanticColors.cardSurface
    ) {
        Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.md)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (sub != null) {
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = sub,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2
                )
            } else {
                // 无副文本时占位，保持四张卡片等高
                Spacer(Modifier.height(Spacing.xs + 16.dp))
            }
        }
    }
}

@Composable
private fun TokenTrendChart(trend: List<DayCallStats>, isHourly: Boolean) {
    val modelProducer = remember { CartesianChartModelProducer() }
    val axisLabel = rememberTextComponent(
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textSize = 10.sp
    )
    // y 轴：token 数用 k/M 单位展示，避免大数字拥挤
    val yAxisFormatter = remember {
        CartesianValueFormatter { _, value, _ -> formatTokenCount(value.toLong()) }
    }
    val hourSuffix = stringResource(R.string.token_stats_hour_suffix)
    val xAxisFormatter = remember(trend, isHourly, hourSuffix) {
        CartesianValueFormatter { _, value, _ ->
            if (isHourly) {
                "${value.toLong() % 24}$hourSuffix"
            } else {
                SimpleDateFormat("M/d", Locale.getDefault())
                    .format(Date(value.toLong() * 86_400_000L + tzOffsetNow()))
            }
        }
    }
    val itemPlacer = remember(trend.size) {
        if (trend.size <= 10) HorizontalAxis.ItemPlacer.aligned() else HorizontalAxis.ItemPlacer.segmented()
    }
    LaunchedEffect(trend) {
        modelProducer.runTransaction {
            val x = trend.map { it.day.toDouble() }
            lineSeries {
                series(x = x, y = trend.map { it.inputTokens })
                series(x = x, y = trend.map { it.outputTokens })
                series(x = x, y = trend.map { it.cachedInputTokens })
            }
        }
    }
    CartesianChartHost(
        chart = rememberCartesianChart(
            rememberLineCartesianLayer(
                lineProvider = LineCartesianLayer.LineProvider.series(
                    trendLine(INPUT_COLOR),
                    trendLine(OUTPUT_COLOR),
                    trendLine(CACHE_COLOR)
                )
            ),
            startAxis = VerticalAxis.rememberStart(
                label = axisLabel,
                valueFormatter = yAxisFormatter
            ),
            bottomAxis = HorizontalAxis.rememberBottom(
                label = axisLabel,
                valueFormatter = xAxisFormatter,
                itemPlacer = itemPlacer
            )
        ),
        modelProducer = modelProducer,
        modifier = Modifier
            .fillMaxWidth()
            .height(200.dp)
            .padding(top = Spacing.md)
    )
}

/** 趋势线：实色线 + 半透明面积填充，多条线重叠时仍可辨识。 */
private fun trendLine(color: Color): LineCartesianLayer.Line = LineCartesianLayer.Line(
    fill = LineCartesianLayer.LineFill.single(Fill(color.toArgb())),
    stroke = LineCartesianLayer.LineStroke.Continuous(thicknessDp = 2f),
    areaFill = LineCartesianLayer.AreaFill.single(Fill(color.copy(alpha = 0.18f).toArgb()))
)

private fun tzOffsetNow(): Long =
    java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()).toLong()

@Composable
private fun EmptyStatsPlaceholder() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(R.string.settings_token_stats_no_data),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(color, CircleShape)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * 渠道统计行（重构版）：
 * 整合参考图的请求量、成功率、凭证数量与进度条视觉层级，
 * 隐藏重试展示，支持点击直接联动筛选该渠道。
 */
@Composable
private fun ProviderStatsRow(
    p: ProviderCallStats,
    keyCount: Int?,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val successRateFloat = if (p.calls > 0) (p.calls - p.errors).toFloat() / p.calls else 0f
    val successRatePercent = String.format(Locale.getDefault(), "%.1f%%", successRateFloat * 100f)
    val successColor = if (successRateFloat >= 0.95f) SUCCESS_COLOR else WARNING_COLOR

    val backgroundColor = if (isSelected) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
    } else {
        Color.Transparent
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(backgroundColor)
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.lg, vertical = 12.dp)
    ) {
        // 顶部行：渠道名 + 请求量大字突出
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = p.providerName ?: p.providerId ?: stringResource(R.string.settings_token_stats_unknown),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = String.format(Locale.getDefault(), "%,d", p.calls),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.settings_token_stats_requests_unit),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(4.dp))

        // 第二行：凭证数量 + 成功率百分比 + Token 消耗
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (keyCount != null && keyCount > 0) {
                Text(
                    text = stringResource(R.string.settings_token_stats_provider_keys, keyCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(Spacing.sm))
            }
            Text(
                text = successRatePercent,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = successColor
            )

            Spacer(Modifier.weight(1f))

            Text(
                text = "↑${formatTokenCount(p.inputTokens)} ↓${formatTokenCount(p.outputTokens)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.height(8.dp))

        // 第三行：成功率细条进度条
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.semanticColors.subtleBorder)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction = successRateFloat.coerceIn(0f, 1f))
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(successColor)
            )
        }
    }
}

/**
 * 模型统计行：
 * 隐藏重试芯片，展示调用次数与成功率，支持点击直接联动筛选该模型。
 */
@Composable
private fun ModelStatsRow(
    m: ModelCallStats,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val successRate = if (m.calls > 0) {
        String.format(Locale.getDefault(), "%.1f%%", (m.calls - m.errors) * 100.0 / m.calls)
    } else {
        "-"
    }

    val backgroundColor = if (isSelected) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
    } else {
        Color.Transparent
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(backgroundColor)
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.lg, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = m.model ?: stringResource(R.string.settings_token_stats_unknown),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "↑${formatTokenCount(m.inputTokens)} ↓${formatTokenCount(m.outputTokens)}",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
            StatChip(stringResource(R.string.settings_token_stats_calls_suffix2, m.calls))
            StatChip(stringResource(R.string.settings_token_stats_success_rate, successRate))
        }
        Spacer(Modifier.height(6.dp))
        // 消耗占比进度条（输入 + 输出两段）
        Row(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .weight((m.inputTokens + 1f).toFloat())
                    .height(6.dp)
                    .background(INPUT_COLOR, RoundedCornerShape(3.dp))
            )
            Spacer(Modifier.width(2.dp))
            Box(
                modifier = Modifier
                    .weight((m.outputTokens + 1f).toFloat())
                    .height(6.dp)
                    .background(OUTPUT_COLOR, RoundedCornerShape(3.dp))
            )
        }
    }
}

@Composable
private fun StatChip(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun StatsPaginationBar(
    page: Int,
    total: Int,
    pageSize: Int,
    onSelectPage: (Int) -> Unit
) {
    val pageCount = if (total == 0) 1 else (total - 1) / pageSize + 1
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.sm, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = { onSelectPage(page - 1) }, enabled = page > 0) {
            Text(stringResource(R.string.common_prev))
        }
        Text(
            text = stringResource(R.string.settings_token_stats_page, page + 1, pageCount),
            style = MaterialTheme.typography.bodySmall,
            color = mutedColor
        )
        TextButton(onClick = { onSelectPage(page + 1) }, enabled = page < pageCount - 1) {
            Text(stringResource(R.string.common_next))
        }
    }
}

@Composable
private fun CallRecordsTable(
    calls: List<RecentCallRecord>,
    costs: Map<Long, Double?>,
    page: Int,
    total: Int,
    onSelectPage: (Int) -> Unit
) {
    var expandedCallId by remember(calls.map { it.record.id }) { mutableStateOf<Long?>(null) }
    Column {
        Text(
            text = stringResource(R.string.settings_token_stats_output_rate_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(Spacing.md)
        )
        SettingsDivider()
        calls.forEachIndexed { index, call ->
            if (index > 0) SettingsDivider()
            CallRecordRow(
                call = call,
                cost = costs[call.record.id],
                expanded = expandedCallId == call.record.id,
                onToggleExpanded = {
                    expandedCallId = if (expandedCallId == call.record.id) null else call.record.id
                }
            )
        }
        if (total > CALLS_PAGE_SIZE) {
            SettingsDivider()
            StatsPaginationBar(
                page = page,
                total = total,
                pageSize = CALLS_PAGE_SIZE,
                onSelectPage = onSelectPage
            )
        }
    }
}

@Composable
private fun CallRecordRow(
    call: RecentCallRecord,
    cost: Double?,
    expanded: Boolean,
    onToggleExpanded: () -> Unit
) {
    val record = call.record
    val model = record.model ?: stringResource(R.string.settings_token_stats_unknown)
    val provider = call.providerName ?: record.providerId ?: stringResource(R.string.settings_token_stats_unknown)
    val outputTokensPerSecond = calculateOutputTokensPerSecond(record.outputTokens, record.durationMillis, record.status)
    val outputRate = formatOutputRate(outputTokensPerSecond)
    val statusLabel = formatCallStatus(record.status)
    val collapsedState = stringResource(R.string.settings_token_stats_call_collapsed)
    val expandedState = stringResource(R.string.settings_token_stats_call_expanded)
    val description = stringResource(
        R.string.settings_token_stats_call_accessibility,
        model,
        provider,
        formatCallTime(record.createdAt),
        statusLabel,
        formatTokenCount(record.outputTokens.toLong()),
        outputRate
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = Spacing.md)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(Radius.mdLarge))
                .clickable(
                    onClickLabel = stringResource(
                        if (expanded) R.string.settings_token_stats_collapse_call
                        else R.string.settings_token_stats_expand_call
                    ),
                    role = Role.Button,
                    onClick = onToggleExpanded
                )
                .semantics {
                    contentDescription = description
                    stateDescription = if (expanded) expandedState else collapsedState
                }
                .padding(vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = model,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = stringResource(
                        R.string.settings_token_stats_call_subtitle,
                        provider,
                        formatCallTime(record.createdAt)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            CallStatusBadge(status = record.status, label = statusLabel)
            Icon(
                imageVector = FeatherIcons.ChevronDown,
                contentDescription = null,
                tint = MaterialTheme.semanticColors.subtleText,
                modifier = Modifier
                    .size(20.dp)
                    .rotate(if (expanded) 180f else 0f)
            )
        }

        Spacer(Modifier.height(Spacing.md))

        Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            CallTokenMetric(
                label = stringResource(R.string.settings_token_stats_output_speed),
                value = outputRate,
                highlight = outputTokensPerSecond != null,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.Top
            ) {
                CallTokenMetric(
                    label = stringResource(R.string.settings_token_stats_col_input),
                    value = formatTokenCount(record.inputTokens.toLong()),
                    modifier = Modifier.weight(1f)
                )
                CallTokenMetric(
                    label = stringResource(R.string.settings_token_stats_col_output),
                    value = formatTokenCount(record.outputTokens.toLong()),
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.Top
            ) {
                CallTokenMetric(
                    label = stringResource(R.string.settings_token_stats_col_ttfb),
                    value = formatDuration(record.ttfbMillis, stringResource(R.string.settings_token_stats_timing_not_available)),
                    modifier = Modifier.weight(1f)
                )
                CallTokenMetric(
                    label = stringResource(R.string.settings_token_stats_col_duration),
                    value = formatDuration(record.durationMillis?.takeIf { it > 0 }, stringResource(R.string.settings_token_stats_timing_not_available)),
                    modifier = Modifier.weight(1f)
                )
            }
        }

        if (expanded) {
            Spacer(Modifier.height(Spacing.md))
            SettingsDivider()
            Spacer(Modifier.height(Spacing.md))
            CallExpandedDetails(call = call, cost = cost)
        }
    }
}

@Composable
private fun CallTokenMetric(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    highlight: Boolean = false
) {
    val containerColor = if (highlight) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.semanticColors.mutedSurface
    }
    val valueColor = if (highlight) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(Radius.md))
            .background(containerColor)
            .padding(horizontal = Spacing.sm, vertical = Spacing.sm)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (highlight) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = valueColor
        )
    }
}

@Composable
private fun CallStatusBadge(status: String, label: String) {
    val (containerColor, textColor) = when (status) {
        "error" -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        "success" -> MaterialTheme.semanticColors.successContainer to MaterialTheme.semanticColors.onSuccessContainer
        else -> MaterialTheme.semanticColors.mutedSurface to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(Radius.pill),
        color = containerColor
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = textColor,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs),
            maxLines = 1
        )
    }
}

@Composable
private fun CallExpandedDetails(call: RecentCallRecord, cost: Double?) {
    val record = call.record
    val provider = call.providerName ?: record.providerId ?: stringResource(R.string.settings_token_stats_unknown)
    val reasoningWire = record.reasoningClampedFrom?.let { from -> "$from → ${record.reasoningWire}" }
        ?: record.reasoningWire
        ?: stringResource(R.string.settings_token_stats_not_available)
    val details = listOf(
        stringResource(R.string.settings_token_stats_call_kind) to formatCallKind(record.kind),
        stringResource(R.string.settings_token_stats_col_status) to formatCallStatus(record.status),
        stringResource(R.string.settings_token_stats_col_time) to formatCallTime(record.createdAt),
        stringResource(R.string.settings_token_stats_col_provider) to provider,
        stringResource(R.string.settings_token_stats_col_model) to (record.model ?: stringResource(R.string.settings_token_stats_unknown)),
        stringResource(R.string.settings_token_stats_col_reasoning_effort) to (record.reasoningEffort ?: stringResource(R.string.settings_token_stats_not_available)),
        stringResource(R.string.settings_token_stats_col_reasoning_wire) to reasoningWire,
        stringResource(R.string.settings_token_stats_col_input) to record.inputTokens.toString(),
        stringResource(R.string.settings_token_stats_col_output) to record.outputTokens.toString(),
        stringResource(R.string.settings_token_stats_col_cached_read) to record.cachedInputTokens.toString(),
        stringResource(R.string.settings_token_stats_col_cached_write) to record.cacheCreationTokens.toString(),
        stringResource(R.string.settings_token_stats_col_cache_hit_rate) to formatRecordCacheHitRate(record),
        stringResource(R.string.settings_token_stats_col_ttfb) to formatDuration(record.ttfbMillis, stringResource(R.string.settings_token_stats_timing_not_available)),
        stringResource(R.string.settings_token_stats_col_duration) to formatDuration(record.durationMillis?.takeIf { it > 0 }, stringResource(R.string.settings_token_stats_timing_not_available)),
        stringResource(R.string.settings_token_stats_output_speed) to formatOutputRate(calculateOutputTokensPerSecond(record.outputTokens, record.durationMillis, record.status)),
        stringResource(R.string.settings_token_stats_col_cost) to if (cost == null) stringResource(R.string.settings_token_stats_not_available) else formatCostUsd(cost)
    )

    val detailRows = details.chunked(2)
    detailRows.forEachIndexed { index, row ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
            verticalAlignment = Alignment.Top
        ) {
            row.forEach { (label, value) ->
                CallDetailMetric(label = label, value = value, modifier = Modifier.weight(1f))
            }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
        if (index < detailRows.lastIndex) Spacer(Modifier.height(Spacing.md))
    }
}

@Composable
private fun CallDetailMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun formatOutputRate(rate: Double?): String {
    if (rate == null) return stringResource(R.string.settings_token_stats_not_available)
    return stringResource(R.string.settings_token_stats_output_rate_value, rate)
}

@Composable
private fun formatCallStatus(status: String): String = when (status) {
    "success" -> stringResource(R.string.settings_token_stats_status_success)
    "error" -> stringResource(R.string.settings_token_stats_status_error)
    "cancelled" -> stringResource(R.string.settings_token_stats_status_cancelled)
    else -> status.ifBlank { stringResource(R.string.settings_token_stats_unknown) }
}

@Composable
private fun formatCallKind(kind: String): String = when (kind) {
    "chat" -> stringResource(R.string.settings_token_stats_kind_chat)
    "compaction" -> stringResource(R.string.settings_token_stats_kind_compaction)
    "vision" -> stringResource(R.string.settings_token_stats_kind_vision)
    else -> kind.ifBlank { stringResource(R.string.settings_token_stats_kind_other) }
}

/** 与对话页头部一致的 token 缩写格式（见 MarkdownContent.formatTokenCount）：1234 -> 1.2k。 */
private fun formatCache(context: android.content.Context, cachedRead: Long, cachedWrite: Long): String =
    if (cachedRead > 0 || cachedWrite > 0) {
        context.getString(
            R.string.settings_token_stats_cache_read_write,
            formatTokenCount(cachedRead),
            formatTokenCount(cachedWrite)
        )
    } else {
        ""
    }

private fun formatCallTime(epochMillis: Long): String =
    SimpleDateFormat("yyyy/M/d HH:mm", Locale.getDefault()).format(Date(epochMillis))

/** 单次调用缓存命中率：缓存输入 / 总输入（inputTokens 含缓存命中部分，各 provider 适配器已统一该口径）。 */
private fun formatRecordCacheHitRate(call: LlmCallRecordEntity): String {
    if (call.inputTokens <= 0) return "-"
    val rate = min(call.cachedInputTokens * 100.0 / call.inputTokens, 100.0)
    return String.format(Locale.getDefault(), "%.1f%%", rate)
}

/** 概览缓存命中率：缓存输入 / 总输入（与单次调用同口径）；clamp 到 100% 兜住个别服务端上报的异常值。 */
private fun formatCacheHitRate(s: CallSummary): String {
    if (s.inputTokens <= 0) return "-"
    val rate = min(s.cachedInputTokens * 100.0 / s.inputTokens, 100.0)
    return String.format(Locale.getDefault(), "%.1f%%", rate)
}

private fun formatDuration(ms: Int?, unavailable: String): String {
    if (ms == null || ms < 0) return unavailable
    return if (ms >= 1000) String.format(Locale.getDefault(), "%.1fs", ms / 1000.0)
    else "${ms}ms"
}
