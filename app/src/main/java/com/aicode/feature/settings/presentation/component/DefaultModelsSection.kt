package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import com.aicode.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.annotation.StringRes
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.feature.agent.domain.subagent.SubagentModelTier
import com.aicode.feature.agent.domain.subagent.SubagentTierSelection
import com.aicode.feature.onboarding.domain.OnboardingStep
import com.aicode.feature.onboarding.presentation.onboardingTarget
import com.aicode.feature.settings.data.local.ModelSheetCollapseStore
import com.aicode.feature.settings.data.remote.ModelTestResult
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.modelMetadataKey
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowDown
import compose.icons.feathericons.ArrowUp
import compose.icons.feathericons.Check
import compose.icons.feathericons.Camera
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.Eye
import compose.icons.feathericons.Image
import compose.icons.feathericons.Minimize2
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.Sliders
import compose.icons.feathericons.Tool
import compose.icons.feathericons.Type
import compose.icons.feathericons.X
import compose.icons.feathericons.Zap
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 默认模型二级页：集中管理应用中的默认/特定用途模型设置（如识图模型、压缩模型）。
 */
@Composable
internal fun DefaultModelsSection(
    providers: List<AIProviderConfig>,
    visionProviderId: String,
    visionModel: String,
    compactionProviderId: String,
    compactionModel: String,
    titleProviderId: String,
    titleModel: String,
    imageGenProviderId: String,
    imageGenModel: String,
    subagentTierSelections: Map<SubagentModelTier, SubagentTierSelection>,
    modelMetadata: Map<String, ModelMetadata>,
    onLoadMetadata: () -> Unit,
    onSelectVisionModel: (providerId: String, model: String) -> Unit,
    onClearVisionModel: () -> Unit,
    onSelectCompactionModel: (providerId: String, model: String) -> Unit,
    onClearCompactionModel: () -> Unit,
    onSelectTitleModel: (providerId: String, model: String) -> Unit,
    onClearTitleModel: () -> Unit,
    onSelectImageGenModel: (providerId: String, model: String) -> Unit,
    onClearImageGenModel: () -> Unit,
    onSelectSubagentTierModel: (SubagentModelTier, providerId: String, model: String) -> Unit,
    onClearSubagentTierModel: (SubagentModelTier) -> Unit
) {
    var showVisionSheet by remember { mutableStateOf(false) }
    var showCompactionSheet by remember { mutableStateOf(false) }
    var showTitleSheet by remember { mutableStateOf(false) }
    var showImageGenSheet by remember { mutableStateOf(false) }
    // 三档共用一个弹层：记下当前在编辑哪一档即可，不必三个 boolean。
    var tierSheet by remember { mutableStateOf<SubagentModelTier?>(null) }

    LaunchedEffect(Unit) { onLoadMetadata() }

    val visionValue = if (visionProviderId.isBlank() || visionModel.isBlank()) {
        stringResource(R.string.settings_vision_follow_chat)
    } else {
        visionModel
    }

    val compactionValue = if (compactionProviderId.isBlank() || compactionModel.isBlank()) {
        stringResource(R.string.settings_compaction_follow_chat)
    } else {
        compactionModel
    }

    val titleValue = if (titleProviderId.isBlank() || titleModel.isBlank()) {
        stringResource(R.string.settings_title_follow_chat)
    } else {
        titleModel
    }

    val imageGenValue = if (imageGenProviderId.isBlank() || imageGenModel.isBlank()) {
        stringResource(R.string.settings_image_gen_unconfigured)
    } else {
        imageGenModel
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Image,
                title = stringResource(R.string.settings_vision_model),
                onClick = { showVisionSheet = true },
                trailing = {
                    Text(
                        text = visionValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Minimize2,
                title = stringResource(R.string.settings_compaction_model),
                onClick = { showCompactionSheet = true },
                trailing = {
                    Text(
                        text = compactionValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Type,
                title = stringResource(R.string.settings_title_model),
                onClick = { showTitleSheet = true },
                trailing = {
                    Text(
                        text = titleValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Camera,
                title = stringResource(R.string.settings_image_gen_model),
                onClick = { showImageGenSheet = true },
                trailing = {
                    Text(
                        text = imageGenValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
        }

        // 子代理模型档位：AI 派发子代理时按任务难度选档，这里定义「哪一档对应哪个模型」。
        SettingsGroupHeader(text = stringResource(R.string.settings_subagent_tiers_header))
        SettingsGroup {
            SubagentModelTier.entries.forEachIndexed { index, tier ->
                if (index > 0) SettingsDivider()
                val selection = subagentTierSelections[tier] ?: SubagentTierSelection()
                SettingsRow(
                    icon = tierIcon(tier),
                    title = stringResource(tierTitleRes(tier)),
                    onClick = { tierSheet = tier },
                    trailing = {
                        Text(
                            text = if (selection.isConfigured) {
                                selection.model
                            } else {
                                stringResource(R.string.settings_subagent_tier_unconfigured)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(2f)
                        )
                    }
                )
            }
        }
    }

    if (showVisionSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_vision_model),
            noModelsText = stringResource(R.string.vision_no_models),
            providers = providers,
            currentProviderId = visionProviderId,
            currentModel = visionModel,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectVisionModel(pid, model)
                showVisionSheet = false
            },
            onClear = {
                onClearVisionModel()
                showVisionSheet = false
            },
            onDismiss = { showVisionSheet = false }
        )
    }

    if (showCompactionSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_compaction_model),
            noModelsText = stringResource(R.string.compaction_no_models),
            providers = providers,
            currentProviderId = compactionProviderId,
            currentModel = compactionModel,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectCompactionModel(pid, model)
                showCompactionSheet = false
            },
            onClear = {
                onClearCompactionModel()
                showCompactionSheet = false
            },
            onDismiss = { showCompactionSheet = false }
        )
    }

    if (showTitleSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_title_model),
            noModelsText = stringResource(R.string.title_no_models),
            providers = providers,
            currentProviderId = titleProviderId,
            currentModel = titleModel,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectTitleModel(pid, model)
                showTitleSheet = false
            },
            onClear = {
                onClearTitleModel()
                showTitleSheet = false
            },
            onDismiss = { showTitleSheet = false }
        )
    }

    if (showImageGenSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_image_gen_model),
            noModelsText = stringResource(R.string.image_gen_no_models),
            providers = providers,
            currentProviderId = imageGenProviderId,
            currentModel = imageGenModel,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectImageGenModel(pid, model)
                showImageGenSheet = false
            },
            onClear = {
                onClearImageGenModel()
                showImageGenSheet = false
            },
            onDismiss = { showImageGenSheet = false }
        )
    }

    tierSheet?.let { tier ->
        val selection = subagentTierSelections[tier] ?: SubagentTierSelection()
        ModelSelectionSheet(
            title = stringResource(tierTitleRes(tier)),
            noModelsText = stringResource(R.string.subagent_no_models),
            providers = providers,
            currentProviderId = selection.providerId,
            currentModel = selection.model,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectSubagentTierModel(tier, pid, model)
                tierSheet = null
            },
            onClear = {
                onClearSubagentTierModel(tier)
                tierSheet = null
            },
            onDismiss = { tierSheet = null }
        )
    }
}

/** 档位显示名：轻量 / 标准 / 强力。 */
@StringRes
private fun tierTitleRes(tier: SubagentModelTier): Int = when (tier) {
    SubagentModelTier.LIGHT -> R.string.settings_subagent_tier_light
    SubagentModelTier.STANDARD -> R.string.settings_subagent_tier_standard
    SubagentModelTier.STRONG -> R.string.settings_subagent_tier_strong
}

/** 档位图标：由弱到强用不同图示，方便一屏扫读。 */
private fun tierIcon(tier: SubagentModelTier): ImageVector = when (tier) {
    SubagentModelTier.LIGHT -> FeatherIcons.Zap
    SubagentModelTier.STANDARD -> FeatherIcons.Sliders
    SubagentModelTier.STRONG -> FeatherIcons.Cpu
}

/**
 * 模型选择弹窗：风格与拉取模型弹窗保持一致（iOS 胶囊搜索框、提供商分组卡片、能力 Tag）。
 * 识图模型、压缩模型与主页聊天模型共用此组件，仅文案不同；右上角「重置」清除专用模型配置（回退跟随聊天模型），主页场景传 null 不显示。
 *
 * 测试支持：传入 [onTestModel]（主页场景）时每个模型行尾显示「测试」按钮与结果，不显示选中小勾；
 * 未传（识图/压缩等设置页场景）保持原样，仅在选中行尾显示小勾。测试态与结果由调用方持有，key 用 [modelMetadataKey]。
 *
 * 聊天面板新模式（设置页不传这些参数，保持原样）：
 * - [flatList]：平铺全列表（每行带真实供应商名），列表撑满面板高度，标题行加显式关闭按钮；
 *   粘性小标题右侧可在「按供应商 ▾ / 平铺 ▾」之间切换，两种视图都保留；搜索时一律平铺。
 * - [showFilters]：显示「看图 / 工具 / 思考」能力筛选芯片（多选）与「重置」。
 * - [recentModels]：面板顶部的最近使用小卡（providerId + 模型），当前模型那张高亮。
 * - [onRecentPersist]：选中后回调新的最近使用列表（LRU 去重，最多 [MAX_RECENT_MODELS] 个），持久化由调用方负责。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun ModelSelectionSheet(
    title: String,
    noModelsText: String,
    providers: List<AIProviderConfig>,
    currentProviderId: String,
    currentModel: String,
    modelMetadata: Map<String, ModelMetadata>,
    onSelect: (providerId: String, model: String) -> Unit,
    onClear: (() -> Unit)?,
    onDismiss: () -> Unit,
    onTestModel: ((provider: AIProviderConfig, model: String) -> Unit)? = null,
    testingModels: Set<String> = emptySet(),
    testResults: Map<String, ModelTestResult> = emptyMap(),
    flatList: Boolean = false,
    showFilters: Boolean = false,
    recentModels: List<Pair<String, String>> = emptyList(),
    onRecentPersist: ((List<Pair<String, String>>) -> Unit)? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val collapseStore = remember { ModelSheetCollapseStore(context.applicationContext) }
    var searchQuery by remember { mutableStateOf("") }
    var collapsedProviderIds by remember { mutableStateOf(collapseStore.collapsedProviderIds()) }
    // 以下状态只在聊天面板新模式生效；设置页（flatList / showFilters 均为 false）不进入这些分支。
    var groupedView by remember { mutableStateOf(!flatList) }
    var visionOnly by remember { mutableStateOf(false) }
    var toolsOnly by remember { mutableStateOf(false) }
    var reasoningOnly by remember { mutableStateOf(false) }
    var detailTarget by remember { mutableStateOf<Pair<AIProviderConfig, String>?>(null) }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetGesturesEnabled = true,
        containerColor = settingsPageBackground()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (flatList) Modifier.heightIn(max = screenHeight * 0.88f) else Modifier)
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                onClear?.let { onClear ->
                    Text(
                        text = stringResource(R.string.common_reset),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { onClear() }
                    )
                }
                if (flatList) {
                    Spacer(Modifier.width(Spacing.sm))
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = FeatherIcons.X,
                            contentDescription = stringResource(R.string.common_close),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            ModelSearchField(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = stringResource(R.string.provider_filter_models_hint)
            )

            val activeProviders = providers.filter { it.isEnabled && it.models.isNotEmpty() }
            // 三个芯片全未选中时恒为 true，设置页行为不变。
            val capabilityFilter: (ModelMetadata?) -> Boolean = { metadata ->
                (!visionOnly || metadata?.supportsVision == true) &&
                    (!toolsOnly || metadata?.supportsTools == true) &&
                    (!reasoningOnly || metadata?.supportsReasoning == true)
            }
            val matches: (AIProviderConfig, String) -> Boolean = { provider, model ->
                (searchQuery.isBlank() || model.contains(searchQuery, ignoreCase = true)) &&
                    capabilityFilter(modelMetadata[modelMetadataKey(provider.id, model)])
            }
            val selectModel: (String, String) -> Unit = { providerId, model ->
                onRecentPersist?.invoke(
                    (listOf(providerId to model) + recentModels).distinct().take(MAX_RECENT_MODELS)
                )
                onSelect(providerId, model)
            }
            val recentEntries = remember(recentModels, providers) {
                recentModels.mapNotNull { (providerId, model) ->
                    val provider = providers.firstOrNull { candidate ->
                        candidate.id == providerId && candidate.isEnabled && model in candidate.models
                    } ?: return@mapNotNull null
                    RecentModelEntry(
                        providerId = providerId,
                        providerName = provider.name,
                        model = model
                    )
                }.take(MAX_RECENT_MODELS)
            }
            // 搜索时直接平铺结果（仅新模式）；设置页始终走分组。
            val useFlatList = flatList && (searchQuery.isNotBlank() || !groupedView)

            if (recentEntries.isNotEmpty()) {
                RecentModelsRow(
                    entries = recentEntries,
                    currentProviderId = currentProviderId,
                    currentModel = currentModel,
                    onPick = { entry -> selectModel(entry.providerId, entry.model) }
                )
            }

            if (showFilters) {
                ModelFilterRow(
                    visionOnly = visionOnly,
                    toolsOnly = toolsOnly,
                    reasoningOnly = reasoningOnly,
                    onToggleVision = { visionOnly = !visionOnly },
                    onToggleTools = { toolsOnly = !toolsOnly },
                    onToggleReasoning = { reasoningOnly = !reasoningOnly },
                    onReset = {
                        visionOnly = false
                        toolsOnly = false
                        reasoningOnly = false
                    }
                )
            }

            if (activeProviders.isEmpty()) {
                SettingsGroup {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 360.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = noModelsText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(Spacing.lg)
                        )
                    }
                }
            } else if (useFlatList) {
                val flatEntries = activeProviders.flatMap { provider ->
                    provider.models.map { model -> provider to model }
                }.filter { (provider, model) -> matches(provider, model) }
                if (flatEntries.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "没有匹配的模型",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(Spacing.lg)
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        stickyHeader(key = "flat_view_header") {
                            ModelListViewHeader(
                                title = "全部模型 · ${flatEntries.size}",
                                toggleText = if (searchQuery.isBlank()) "按供应商 ▾" else null,
                                onToggle = { groupedView = true }
                            )
                        }
                        itemsIndexed(
                            items = flatEntries,
                            key = { index, entry -> "flat_${entry.first.id}_${entry.second}_$index" }
                        ) { _, entry ->
                            val provider = entry.first
                            val model = entry.second
                            val testKey = modelMetadataKey(provider.id, model)
                            FlatModelRow(
                                provider = provider,
                                model = model,
                                selected = provider.id == currentProviderId && model == currentModel,
                                metadata = modelMetadata[testKey],
                                onClick = { selectModel(provider.id, model) },
                                onTest = onTestModel?.let { test -> { test(provider, model) } },
                                testing = testKey in testingModels,
                                result = testResults[testKey],
                                onShowDetail = { detailTarget = provider to model }
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (flatList) Modifier.weight(1f)
                            else Modifier.heightIn(min = 360.dp, max = 420.dp)
                        ),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    if (flatList) {
                        stickyHeader(key = "grouped_view_header") {
                            ModelListViewHeader(
                                title = "全部模型 · ${activeProviders.sumOf { provider -> provider.models.count { model -> matches(provider, model) } }}",
                                toggleText = "平铺 ▾",
                                onToggle = { groupedView = false }
                            )
                        }
                    }
                    activeProviders.forEach { provider ->
                        val filteredModels = provider.models.filter { model -> matches(provider, model) }
                        if (filteredModels.isNotEmpty()) {
                            // 搜索时强制展开，否则用折叠状态：用户搜到名字却看不到结果会很困惑。
                            val expanded = searchQuery.isNotBlank() || provider.id !in collapsedProviderIds
                            item(key = "header_${provider.id}") {
                                CollapsibleGroupHeader(
                                    text = "${provider.name} (${filteredModels.size})",
                                    expanded = expanded,
                                    onToggle = {
                                        val updated = if (provider.id in collapsedProviderIds) {
                                            collapsedProviderIds - provider.id
                                        } else {
                                            collapsedProviderIds + provider.id
                                        }
                                        collapsedProviderIds = updated
                                        collapseStore.save(updated)
                                    }
                                )
                            }
                            if (expanded) {
                                item(key = "card_${provider.id}") {
                                    SettingsGroup {
                                        filteredModels.forEachIndexed { index, model ->
                                            if (index > 0) {
                                                SettingsDivider()
                                            }
                                            val testKey = modelMetadataKey(provider.id, model)
                                            ModelSelectionRow(
                                                model = model,
                                                selected = provider.id == currentProviderId && model == currentModel,
                                                metadata = modelMetadata[testKey],
                                                onClick = { selectModel(provider.id, model) },
                                                onTest = onTestModel?.let { test -> { test(provider, model) } },
                                                testing = testKey in testingModels,
                                                result = if (onTestModel != null) testResults[testKey] else null
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    detailTarget?.let { (provider, model) ->
        ModelDetailDialog(
            provider = provider,
            model = model,
            metadata = modelMetadata[modelMetadataKey(provider.id, model)],
            onDismiss = { detailTarget = null }
        )
    }
}

/**
 * 单个模型行。传 [onTest]（主页场景）时行尾显示「测试」按钮 / 测试中转圈与结果行，选中态只用名称颜色表达；
 * 未传时保持原样：选中行尾显示小勾。
 */
@Composable
private fun ModelSelectionRow(
    model: String,
    selected: Boolean,
    metadata: ModelMetadata?,
    onClick: () -> Unit,
    onTest: (() -> Unit)? = null,
    testing: Boolean = false,
    result: ModelTestResult? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = Spacing.sm, horizontal = Spacing.lg),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ModelLogoIcon(modelName = model, size = 20.dp)
        Spacer(Modifier.width(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = model,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            ModelMetadataTags(metadata)
            result?.let {
                ModelTestResultLine(model = model, result = it, modifier = Modifier.padding(top = 2.dp))
            }
        }
        if (onTest != null) {
            // 弹层行高较紧凑，关掉 48dp 最小触摸尺寸约束，让按钮贴合行高。
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                if (testing) {
                    Box(
                        modifier = Modifier.width(56.dp).height(36.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    }
                } else {
                    TextButton(
                        onClick = onTest,
                        contentPadding = PaddingValues(horizontal = Spacing.xs, vertical = 0.dp),
                        modifier = Modifier.width(56.dp).height(32.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.provider_test),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }
        } else if (selected) {
            Spacer(Modifier.width(Spacing.sm))
            Icon(
                imageVector = FeatherIcons.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ModelMetadataTags(metadata: ModelMetadata?) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (metadata != null) {
            if (metadata.supportsVision) {
                ModelTag(text = "Image", isHighlight = true)
            }
            if (metadata.supportsTools) {
                ModelTag(text = "Tools")
            }
            val input = metadata.inputTokens?.takeIf { it > 0 } ?: metadata.contextTokens.takeIf { it > 0 }
            if (input != null) {
                ModelTag(text = formatTokenLimit(input), icon = FeatherIcons.ArrowUp)
            }
            metadata.outputTokens?.takeIf { it > 0 }?.let { output ->
                ModelTag(text = formatTokenLimit(output), icon = FeatherIcons.ArrowDown)
            }
        }
    }
}

@Composable
private fun ModelTag(
    text: String,
    isHighlight: Boolean = false,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null
) {
    val backgroundColor = if (isHighlight) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val textColor = if (isHighlight) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        color = backgroundColor,
        shape = RoundedCornerShape(50),
        modifier = Modifier.padding(end = 4.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = textColor
                )
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = textColor
            )
        }
    }
}

private fun formatTokenLimit(tokens: Int): String =
    when {
        tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
        tokens >= 1_000_000 -> "${tokens / 1_000_000.0}".trimDecimal() + "M"
        tokens >= 1_000 && tokens % 1_000 == 0 -> "${tokens / 1_000}K"
        tokens >= 1_000 -> "${tokens / 1_000.0}".trimDecimal() + "K"
        else -> tokens.toString()
    }

private fun String.trimDecimal(): String =
    replace(Regex("(\\.\\d)\\d+"), "$1").removeSuffix(".0")

/** 最近使用小卡的数据：供应商 id + 真实供应商名 + 模型名。 */
private data class RecentModelEntry(
    val providerId: String,
    val providerName: String,
    val model: String
)

/** 最近使用最多保留 5 个（与聊天面板持久化上限一致）。 */
private const val MAX_RECENT_MODELS = 5

/** 最近使用区：横向小卡，点一下即选中并关闭面板；当前模型那张高亮。 */
@Composable
private fun RecentModelsRow(
    entries: List<RecentModelEntry>,
    currentProviderId: String,
    currentModel: String,
    onPick: (RecentModelEntry) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        entries.forEach { entry ->
            val isCurrent = entry.providerId == currentProviderId && entry.model == currentModel
            val shape = RoundedCornerShape(12.dp)
            Surface(
                modifier = Modifier
                    .size(width = 104.dp, height = 56.dp)
                    .border(
                        width = 1.dp,
                        color = if (isCurrent) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outline
                        },
                        shape = shape
                    )
                    .clickable { onPick(entry) },
                color = if (isCurrent) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surface
                },
                shape = shape
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ModelInitialBadge(model = entry.model, size = 28.dp)
                        Spacer(Modifier.width(6.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.model,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                                fontWeight = FontWeight.SemiBold,
                                color = if (isCurrent) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = entry.providerName,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                                color = if (isCurrent) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (isCurrent) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(4.dp)
                                .size(14.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = FeatherIcons.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(10.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 能力筛选行：「筛选」标签 + 看图 / 工具 / 思考 芯片（多选）+ 右侧「重置」。 */
@Composable
private fun ModelFilterRow(
    visionOnly: Boolean,
    toolsOnly: Boolean,
    reasoningOnly: Boolean,
    onToggleVision: () -> Unit,
    onToggleTools: () -> Unit,
    onToggleReasoning: () -> Unit,
    onReset: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        Text(
            text = "筛选",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(Spacing.xs))
        ModelFilterChip(text = "看图", selected = visionOnly, onClick = onToggleVision)
        ModelFilterChip(text = "工具", selected = toolsOnly, onClick = onToggleTools)
        ModelFilterChip(text = "思考", selected = reasoningOnly, onClick = onToggleReasoning)
        Spacer(Modifier.weight(1f))
        Text(
            text = stringResource(R.string.common_reset),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clickable { onReset() }
        )
    }
}

@Composable
private fun ModelFilterChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .clickable { onClick() },
        color = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        shape = RoundedCornerShape(50)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

/** 列表视图小标题（粘性）：左侧「全部模型 · N」，右侧可在分组 / 平铺之间切换。 */
@Composable
private fun ModelListViewHeader(
    title: String,
    toggleText: String?,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(settingsPageBackground())
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        if (toggleText != null) {
            Text(
                text = toggleText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable { onToggle() }
            )
        }
    }
}

/** 平铺列表的模型行：真实供应商名随行显示，行尾 ⋯ 菜单承载「测试连接 / 查看详情」。 */
@Composable
private fun FlatModelRow(
    provider: AIProviderConfig,
    model: String,
    selected: Boolean,
    metadata: ModelMetadata?,
    onClick: () -> Unit,
    onTest: (() -> Unit)?,
    testing: Boolean,
    result: ModelTestResult?,
    onShowDetail: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                } else {
                    Color.Transparent
                }
            )
            .clickable { onClick() }
            .heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(3.5.dp)
                .height(26.dp)
                .background(
                    if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
                )
        )
        Spacer(Modifier.width(Spacing.sm))
        ModelInitialBadge(model = model, size = 26.dp)
        Spacer(Modifier.width(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = model,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = provider.name,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            result?.let {
                ModelTestResultLine(model = model, result = it, modifier = Modifier.padding(top = 2.dp))
            }
        }
        Spacer(Modifier.width(Spacing.sm))
        ModelCapabilityIcons(metadata = metadata)
        Spacer(Modifier.width(Spacing.xs))
        if (selected) {
            Icon(
                imageVector = FeatherIcons.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        } else {
            ModelRowMenu(testing = testing, onTest = onTest, onShowDetail = onShowDetail)
        }
    }
}

/** 行尾紧凑能力图标组：眼睛=看图、扳手=工具、一个上下文窗口数字胶囊。 */
@Composable
private fun ModelCapabilityIcons(metadata: ModelMetadata?) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (metadata?.supportsVision == true) {
            Icon(
                imageVector = FeatherIcons.Eye,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp)
            )
        }
        if (metadata?.supportsTools == true) {
            Icon(
                imageVector = FeatherIcons.Tool,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp)
            )
        }
        metadata?.contextTokens?.takeIf { it > 0 }?.let { context ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(50)
            ) {
                Text(
                    text = formatCompactTokens(context),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        }
    }
}

/** 行尾 ⋯ 小菜单：测试连接（保留原有测试能力）/ 查看详情。 */
@Composable
private fun ModelRowMenu(
    testing: Boolean,
    onTest: (() -> Unit)?,
    onShowDetail: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .clickable { expanded = true },
            contentAlignment = Alignment.Center
        ) {
            if (testing) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    imageVector = FeatherIcons.MoreHorizontal,
                    contentDescription = stringResource(R.string.common_more),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (onTest != null) {
                DropdownMenuItem(
                    text = { Text(text = "测试连接") },
                    onClick = {
                        expanded = false
                        onTest()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text(text = "查看详情") },
                onClick = {
                    expanded = false
                    onShowDetail()
                }
            )
        }
    }
}

/** 模型首字母圆形徽标：底色取主题容器色，深浅色主题都安全。 */
@Composable
private fun ModelInitialBadge(model: String, size: Dp) {
    val letter = remember(model) {
        model.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
    }
    val slot = ((model.hashCode() % 3) + 3) % 3
    val background = when (slot) {
        0 -> MaterialTheme.colorScheme.primaryContainer
        1 -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.tertiaryContainer
    }
    val foreground = when (slot) {
        0 -> MaterialTheme.colorScheme.onPrimaryContainer
        1 -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onTertiaryContainer
    }
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(background),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = letter,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = (size.value * 0.45f).sp),
            fontWeight = FontWeight.SemiBold,
            color = foreground
        )
    }
}

/** 行尾「查看详情」：展示真实供应商与模型元数据（没有元数据时明说）。 */
@Composable
private fun ModelDetailDialog(
    provider: AIProviderConfig,
    model: String,
    metadata: ModelMetadata?,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = "模型详情", style = MaterialTheme.typography.titleMedium)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ModelDetailLine(label = "供应商", value = provider.name)
                ModelDetailLine(label = "模型 ID", value = model)
                if (metadata == null) {
                    Text(
                        text = "暂无该模型的元数据",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    val context = metadata.contextTokens.takeIf { it > 0 }
                    ModelDetailLine(
                        label = "上下文窗口",
                        value = if (context != null) formatCompactTokens(context) else "未知"
                    )
                    metadata.inputTokens?.takeIf { it > 0 }?.let { input ->
                        ModelDetailLine(label = "输入上限", value = formatCompactTokens(input))
                    }
                    metadata.outputTokens?.takeIf { it > 0 }?.let { output ->
                        ModelDetailLine(label = "输出上限", value = formatCompactTokens(output))
                    }
                    ModelDetailLine(label = "看图", value = if (metadata.supportsVision) "支持" else "不支持")
                    ModelDetailLine(label = "工具", value = if (metadata.supportsTools) "支持" else "不支持")
                    ModelDetailLine(label = "思考", value = if (metadata.supportsReasoning) "支持" else "不支持")
                    ModelDetailLine(
                        label = "数据来源",
                        value = if (metadata.source == ModelMetadata.Source.MODELS_DEV) "models.dev" else "自动推断"
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.common_close))
            }
        }
    )
}

@Composable
private fun ModelDetailLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

/** 上下文窗口的紧凑写法：1M / 1.5M / 524K。 */
private fun formatCompactTokens(tokens: Int): String = when {
    tokens >= 1_000_000 -> {
        val text = String.format(Locale.US, "%.1f", tokens / 1_000_000.0).removeSuffix(".0")
        "${text}M"
    }
    tokens >= 1_000 -> "${(tokens / 1000.0).roundToInt()}K"
    else -> tokens.toString()
}
