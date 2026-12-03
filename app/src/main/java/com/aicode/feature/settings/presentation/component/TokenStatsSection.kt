package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
import com.aicode.feature.settings.presentation.TOKEN_STATS_CALLS_PAGE_SIZE
import com.aicode.feature.settings.presentation.TOKEN_STATS_RANK_PAGE_SIZE
import com.aicode.feature.settings.presentation.TokenStatsHealth
import com.aicode.feature.settings.presentation.health
import com.aicode.feature.settings.presentation.outputTokensAfterFirstTokenPerSecond
import com.aicode.feature.settings.presentation.tokenStatsBucketDate
import com.aicode.feature.settings.presentation.tokenStatsSuccessRate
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
private val ERROR_COLOR = TokenStatsPalette.Error
private val CANCELLED_COLOR = TokenStatsPalette.Cancelled
private const val STATS_PAGE_SIZE = TOKEN_STATS_RANK_PAGE_SIZE
private const val CALLS_PAGE_SIZE = TOKEN_STATS_CALLS_PAGE_SIZE

private enum class TokenStatsTab(val labelRes: Int) {
    OVERVIEW(R.string.settings_token_stats_overview_tab),
    CALLS(R.string.settings_token_stats_calls_tab),
    ANALYSIS(R.string.settings_token_stats_analysis_tab)
}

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
    onSelectFilterCallKind: (String?) -> Unit = {},
    onSelectFilterCallStatus: (String?) -> Unit = {},
    onClearFilters: () -> Unit = {}
) {
    val context = LocalContext.current
    val lazyListState = rememberLazyListState()
    var selectedTab by rememberSaveable { mutableStateOf(TokenStatsTab.OVERVIEW) }
    LaunchedEffect(selectedTab, state.filterRevision) { lazyListState.scrollToItem(0) }

    Column(Modifier.fillMaxSize().padding(horizontal = Spacing.lg)) {
        Row(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            TokenStatsTab.entries.forEach { tab ->
                FilterChip(
                    selected = selectedTab == tab,
                    onClick = { selectedTab = tab },
                    label = { Text(stringResource(tab.labelRes)) },
                    shape = RoundedCornerShape(Radius.mdLarge),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { role = Role.Tab }
                )
            }
        }
        LazyColumn(
            state = lazyListState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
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
        if (selectedTab == TokenStatsTab.OVERVIEW) item(key = "summary_cards") {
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
                        modifier = Modifier.weight(1f)
                    )
                    SummaryCard(
                        label = stringResource(R.string.settings_token_stats_requests),
                        value = if (hasData) summary.calls.toString() else "-",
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    SummaryCard(
                        label = stringResource(R.string.settings_token_stats_output_rate),
                        value = formatRate(summary?.outputTokensPerSecond),
                        modifier = Modifier.weight(1f)
                    )
                    SummaryCard(
                        label = stringResource(R.string.settings_token_stats_avg_ttfb),
                        value = formatDuration(summary?.avgTtfbMillis),
                        modifier = Modifier.weight(1f)
                    )
                }
                Text(
                    stringResource(R.string.settings_token_stats_client_timing_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (selectedTab == TokenStatsTab.OVERVIEW) {
            if (state.period == TokenStatsPeriod.ALL) item(key = "chart_window") {
                Text(
                    stringResource(R.string.settings_token_stats_week_window),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            item(key = "recent_activity") { TokenActivityGrid(state.trend, state.period) }
            item(key = "request_health") { RequestHealthGrid(state.trend, state.period) }
        }

        // ── 趋势图（无数据或仅单点时整块不渲染，避免 Vico 空 series / 单点 xStep 异常）──
        if (selectedTab == TokenStatsTab.OVERVIEW && state.trend.size > 1) {
            item(key = "trend_chart") {
                Column {
                    SettingsGroupHeader(text = stringResource(R.string.settings_token_stats_trend))
                    Spacer(Modifier.height(Spacing.xs))
                    SettingsGroup {
                        TokenTrendChart(
                            trend = state.trend,
                            period = state.period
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

        if (selectedTab == TokenStatsTab.ANALYSIS) {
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

        }
        if (selectedTab == TokenStatsTab.CALLS) {
        item(key = "call_record_filters") {
            CallRecordFilterBar(
                state.filterCallKind, state.filterCallStatus,
                onSelectFilterCallKind, onSelectFilterCallStatus, onClearFilters
            )
        }
        item(key = "calls_header") {
            SettingsGroupHeader(text = stringResource(R.string.settings_token_stats_recent_calls))
        }
        item(key = "calls_content") {
            SettingsGroup {
                if (state.recentCalls.isEmpty()) EmptyStatsPlaceholder()
                CallRecordsTable(
                        calls = state.recentCalls.take(CALLS_PAGE_SIZE),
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
}

@Composable
private fun CallRecordFilterBar(
    selectedKind: String?,
    selectedStatus: String?,
    onSelectKind: (String?) -> Unit,
    onSelectStatus: (String?) -> Unit,
    onClearFilters: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            CallFilterMenu(
                label = stringResource(R.string.settings_token_stats_call_kind),
                options = listOf(
                    null to R.string.settings_token_stats_call_kind_all,
                    "chat" to R.string.settings_token_stats_kind_chat,
                    "compaction" to R.string.settings_token_stats_kind_compaction,
                    "title" to R.string.settings_token_stats_kind_title,
                    "vision" to R.string.settings_token_stats_kind_vision
                ),
                selected = selectedKind,
                onSelect = onSelectKind,
                modifier = Modifier.weight(1f)
            )
            CallFilterMenu(
                label = stringResource(R.string.settings_token_stats_call_status),
                options = listOf(
                    null to R.string.settings_token_stats_call_status_all,
                    "success" to R.string.settings_token_stats_status_success,
                    "error" to R.string.settings_token_stats_status_error,
                    "cancelled" to R.string.settings_token_stats_status_cancelled
                ),
                selected = selectedStatus,
                onSelect = onSelectStatus,
                modifier = Modifier.weight(1f)
            )
        }
        if (selectedKind != null || selectedStatus != null) {
            TextButton(onClick = onClearFilters) {
                Text(stringResource(R.string.settings_token_stats_filter_clear))
            }
        }
    }
}

@Composable
private fun CallFilterMenu(
    label: String,
    options: List<Pair<String?, Int>>,
    selected: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second?.let { stringResource(it) } ?: selected.orEmpty()
    Box(modifier) {
        FilterChip(
            selected = selected != null,
            onClick = { expanded = true },
            label = {
                Text(
                    stringResource(R.string.settings_token_stats_filter_value, label, selectedLabel),
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            },
            trailingIcon = { Icon(FeatherIcons.ChevronDown, null, Modifier.size(16.dp)) },
            shape = RoundedCornerShape(Radius.mdLarge),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (value, labelRes) ->
                DropdownMenuItem(
                    text = { Text(stringResource(labelRes)) },
                    trailingIcon = if (selected == value) {
                        { Icon(FeatherIcons.Check, null, Modifier.size(16.dp)) }
                    } else null,
                    onClick = { onSelect(value); expanded = false }
                )
            }
        }
    }
}

@Composable
private fun TokenActivityGrid(trend: List<DayCallStats>, period: TokenStatsPeriod) {
    Column {
        SettingsGroupHeader(text = stringResource(R.string.settings_token_stats_recent_activity))
        SettingsGroup {
            Column(Modifier.fillMaxWidth().padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(
                    stringResource(
                        R.string.settings_token_stats_activity_breakdown,
                        formatTokenCount(trend.sumOf { it.inputTokens }), formatTokenCount(trend.sumOf { it.outputTokens })
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                StatsBucketGrid(trend, period, activity = true)
            }
        }
    }
}

@Composable
private fun RequestHealthGrid(trend: List<DayCallStats>, period: TokenStatsPeriod) {
    val calls = trend.sumOf { it.calls }
    val errors = trend.sumOf { it.errors }
    val cancelled = trend.sumOf { it.cancelled }
    val successes = (calls - errors - cancelled).coerceAtLeast(0)
    Column {
        SettingsGroupHeader(text = stringResource(R.string.settings_token_stats_health_timeline))
        SettingsGroup {
            Column(Modifier.fillMaxWidth().padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(
                    text = formatSuccessRate(tokenStatsSuccessRate(calls, errors, cancelled)),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    stringResource(R.string.settings_token_stats_health_counts, successes, errors, cancelled),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                StatsBucketGrid(trend, period, activity = false)
                Text(
                    stringResource(R.string.settings_token_stats_health_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun StatsBucketGrid(trend: List<DayCallStats>, period: TokenStatsPeriod, activity: Boolean) {
    val bounded = trend.takeLast(if (period == TokenStatsPeriod.ALL) 52 else if (period == TokenStatsPeriod.TODAY) 24 else if (period == TokenStatsPeriod.LAST_7_DAYS) 7 else 30)
    val maxTokens = bounded.maxOfOrNull { it.inputTokens + it.outputTokens }?.coerceAtLeast(1L) ?: 1L
    val semantics = MaterialTheme.semanticColors
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        bounded.chunked(26).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                row.forEach { point ->
                    val tokens = point.inputTokens + point.outputTokens
                    val color = if (activity) {
                        if (point.calls == 0 || tokens <= 0) semantics.subtleBorder
                        else INPUT_COLOR.copy(alpha = (0.2f + 0.8f * tokens.toFloat() / maxTokens).coerceIn(0.2f, 1f))
                    } else when (point.health()) {
                        TokenStatsHealth.EMPTY -> semantics.subtleBorder
                        TokenStatsHealth.CANCELLED -> CANCELLED_COLOR
                        TokenStatsHealth.SUCCESS -> semantics.success
                        TokenStatsHealth.WARNING -> semantics.warning
                        TokenStatsHealth.ERROR -> ERROR_COLOR
                    }
                    val healthLabel = when (point.health()) {
                        TokenStatsHealth.EMPTY -> stringResource(R.string.settings_token_stats_no_data)
                        TokenStatsHealth.CANCELLED -> stringResource(R.string.settings_token_stats_status_cancelled)
                        TokenStatsHealth.SUCCESS -> stringResource(R.string.settings_token_stats_status_success)
                        TokenStatsHealth.WARNING -> stringResource(R.string.settings_token_stats_health_mixed)
                        TokenStatsHealth.ERROR -> stringResource(R.string.settings_token_stats_status_error)
                    }
                    val description = stringResource(
                        R.string.settings_token_stats_bucket_description,
                        formatBucketLabel(point.day, period),
                        (point.calls - point.errors - point.cancelled).coerceAtLeast(0), point.errors, point.cancelled,
                        formatTokenCount(point.inputTokens), formatTokenCount(point.outputTokens)
                    )
                    Box(
                        Modifier.weight(1f).height(16.dp).clip(RoundedCornerShape(Radius.xs))
                            .background(color).semantics {
                                contentDescription = description
                                if (!activity) stateDescription = healthLabel
                            }
                    )
                }
            }
        }
    }
}

private fun formatBucketLabel(key: Long, period: TokenStatsPeriod): String {
    val date = tokenStatsBucketDate(key, period).format(java.time.format.DateTimeFormatter.ofPattern("M/d", Locale.getDefault()))
    return if (period == TokenStatsPeriod.TODAY) "$date ${Math.floorMod(key, 24L)}:00" else date
}

private fun formatSuccessRate(rate: Double?): String =
    rate?.let { String.format(Locale.getDefault(), "%.1f%%", it * 100) } ?: "-"

@Composable
private fun formatRate(rate: Double?): String =
    rate?.takeIf { it.isFinite() && it > 0 }?.let {
        stringResource(R.string.settings_token_stats_rate_value, String.format(Locale.getDefault(), "%.1f", it))
    } ?: "-"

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
        Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = 12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (sub != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = sub,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            } else {
                // 无副文本时占位，保持四张卡片等高
                Spacer(Modifier.height(2.dp + 16.dp))
            }
        }
    }
}

@Composable
private fun TokenTrendChart(trend: List<DayCallStats>, period: TokenStatsPeriod) {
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
    val xAxisFormatter = remember(period, hourSuffix) {
        CartesianValueFormatter { _, value, _ ->
            if (period == TokenStatsPeriod.TODAY) {
                "${Math.floorMod(value.toLong(), 24L)}$hourSuffix"
            } else {
                formatBucketLabel(value.toLong(), period)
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
    val successRate = tokenStatsSuccessRate(p.calls, p.errors, p.cancelled)
    val successRateFloat = successRate?.toFloat() ?: 0f
    val successRatePercent = formatSuccessRate(successRate)
    val successColor = when {
        successRate == null -> MaterialTheme.colorScheme.onSurfaceVariant
        successRate >= 0.95 -> MaterialTheme.semanticColors.success
        else -> MaterialTheme.semanticColors.warning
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
    val successRate = formatSuccessRate(tokenStatsSuccessRate(m.calls, m.errors, m.cancelled))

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

private val COL_MODEL_W = 150.dp
private val COL_PROVIDER_W = 100.dp
private val COL_TIME_W = 120.dp
private val COL_STATUS_W = 70.dp
private val COL_TOKENS_W = 60.dp
private val COL_DURATION_W = 62.dp
private val COL_EFFORT_W = 72.dp
private val COL_COST_W = 80.dp
private val COL_RATE_W = 120.dp
private val COL_KIND_W = 90.dp

@Composable
private fun CallRecordsTable(
    calls: List<RecentCallRecord>,
    costs: Map<Long, Double?>,
    page: Int,
    total: Int,
    onSelectPage: (Int) -> Unit
) {
    val textColor = MaterialTheme.colorScheme.onSurface
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        // 表头与数据行共用一个横向滚动容器，滑动时保持列对齐
        Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
            Column {
                Row(modifier = Modifier.padding(horizontal = Spacing.md, vertical = 8.dp)) {
                    TableCell(stringResource(R.string.settings_token_stats_col_time), mutedColor, COL_TIME_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_provider), mutedColor, COL_PROVIDER_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_model), mutedColor, COL_MODEL_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_reasoning_effort), mutedColor, COL_EFFORT_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_reasoning_wire), mutedColor, COL_EFFORT_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_call_kind), mutedColor, COL_KIND_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_status), mutedColor, COL_STATUS_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_input), mutedColor, COL_TOKENS_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_output), mutedColor, COL_TOKENS_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_cached_read), mutedColor, COL_TOKENS_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_cached_write), mutedColor, COL_TOKENS_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_cache_hit_rate), mutedColor, COL_TOKENS_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_ttfb), mutedColor, COL_DURATION_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_duration), mutedColor, COL_DURATION_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_output_rate), mutedColor, COL_RATE_W, FontWeight.Medium)
                    TableCell(stringResource(R.string.settings_token_stats_col_cost), mutedColor, COL_COST_W, FontWeight.Medium)
                }
                calls.forEach { call ->
                    CallRecordRow(call, costs[call.record.id], textColor, mutedColor)
                }
            }
        }
        StatsPaginationBar(
            page = page,
            total = total,
            pageSize = CALLS_PAGE_SIZE,
            onSelectPage = onSelectPage
        )
    }
}

@Composable
private fun CallRecordRow(call: RecentCallRecord, cost: Double?, textColor: Color, mutedColor: Color) {
    val statusColor = when (call.record.status) {
        "success" -> MaterialTheme.semanticColors.success
        "error" -> ERROR_COLOR
        "cancelled" -> CANCELLED_COLOR
        else -> mutedColor
    }
    val statusLabel = callStatusLabel(call.record.status)
    val kindLabel = callKindLabel(call.record.kind)
    val rate = call.record.outputTokensAfterFirstTokenPerSecond()
    val description = stringResource(
        R.string.settings_token_stats_request_description,
        formatCallTime(call.record.createdAt), call.providerName ?: call.record.providerId.orEmpty(),
        call.record.model.orEmpty(), kindLabel, statusLabel
    )
    Row(modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = description }
        .padding(horizontal = Spacing.md, vertical = Spacing.sm)) {
        TableCell(formatCallTime(call.record.createdAt), mutedColor, COL_TIME_W)
        TableCell(call.providerName ?: call.record.providerId ?: stringResource(R.string.settings_token_stats_unknown), textColor, COL_PROVIDER_W)
        TableCell(call.record.model ?: stringResource(R.string.settings_token_stats_unknown), textColor, COL_MODEL_W)
        TableCell(call.record.reasoningEffort ?: "-", mutedColor, COL_EFFORT_W)
        // 发生降级时显示「原档位 → 实际发出」，否则只显示实际发出的思考参数。
        TableCell(
            call.record.reasoningClampedFrom?.let { from -> "$from → ${call.record.reasoningWire}" }
                ?: call.record.reasoningWire
                ?: "-",
            mutedColor,
            COL_EFFORT_W
        )
        TableCell(kindLabel, mutedColor, COL_KIND_W)
        TableCell(statusLabel, statusColor, COL_STATUS_W, FontWeight.Medium)
        TableCell(call.record.inputTokens.toString(), textColor, COL_TOKENS_W)
        TableCell(call.record.outputTokens.toString(), textColor, COL_TOKENS_W)
        TableCell(call.record.cachedInputTokens.toString(), textColor, COL_TOKENS_W)
        TableCell(call.record.cacheCreationTokens.toString(), textColor, COL_TOKENS_W)
        TableCell(formatRecordCacheHitRate(call.record), textColor, COL_TOKENS_W)
        TableCell(formatDuration(call.record.ttfbMillis?.takeIf { it >= 0 }?.toDouble()), mutedColor, COL_DURATION_W)
        TableCell(formatDuration(call.record.durationMillis?.toDouble()), mutedColor, COL_DURATION_W)
        TableCell(formatRate(rate), textColor, COL_RATE_W)
        TableCell(if (cost == null) "-" else formatCostUsd(cost), textColor, COL_COST_W)
    }
}

@Composable
private fun callStatusLabel(status: String): String = when (status) {
    "success" -> stringResource(R.string.settings_token_stats_status_success)
    "error" -> stringResource(R.string.settings_token_stats_status_error)
    "cancelled" -> stringResource(R.string.settings_token_stats_status_cancelled)
    else -> status
}

@Composable
private fun callKindLabel(kind: String): String = when (kind) {
    "chat" -> stringResource(R.string.settings_token_stats_kind_chat)
    "compaction" -> stringResource(R.string.settings_token_stats_kind_compaction)
    "title" -> stringResource(R.string.settings_token_stats_kind_title)
    "vision" -> stringResource(R.string.settings_token_stats_kind_vision)
    else -> kind
}

@Composable
private fun TableCell(text: String, color: Color, width: Dp, fontWeight: FontWeight = FontWeight.Normal) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        fontWeight = fontWeight,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.width(width)
    )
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

private fun formatDuration(ms: Double?): String {
    if (ms == null || !ms.isFinite() || ms < 0) return "-"
    return if (ms >= 1000) String.format(Locale.getDefault(), "%.1fs", ms / 1000)
    else "${ms.toInt()}ms"
}
