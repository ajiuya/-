package com.aicode.feature.settings.presentation.component

import android.content.ClipData
import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.LogLevelColors
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.core.ui.AppSwitch
import com.aicode.core.util.LogLevel
import com.aicode.feature.settings.presentation.AiLogBlock
import com.aicode.feature.settings.presentation.AiLogDetail
import com.aicode.feature.settings.presentation.LogFileItem
import com.aicode.feature.settings.presentation.LogLevelFilter
import com.aicode.feature.settings.presentation.LogSearchMode
import com.aicode.feature.settings.presentation.LogSourceTab
import com.aicode.feature.settings.presentation.LogViewerUiState
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowDown
import compose.icons.feathericons.ArrowUp
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronUp
import compose.icons.feathericons.Copy
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.X
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun LogSection(
    current: LogLevel,
    onSelect: (LogLevel) -> Unit,
    state: LogViewerUiState,
    onSelectSource: (LogSourceTab) -> Unit,
    onSelectFile: (String) -> Unit,
    onLevelFilterChange: (LogLevelFilter) -> Unit,
    onTagFilterChange: (String?) -> Unit,
    onClearFilter: () -> Unit,
    onRefresh: (silent: Boolean) -> Unit,
    onLoadEarlier: () -> Unit,
    onLoadAiDetail: (id: String) -> Unit,
    onDeleteFile: (String) -> Unit,
    onClearLogs: (currentSourceOnly: Boolean) -> Unit,
    onShareCurrent: (includeRawCrash: Boolean) -> Unit,
    onShareAll: (includeRawCrash: Boolean) -> Unit,
    isActive: Boolean
) {
    key(state.source, state.selectedFileName) {
        var showLevelSheet by remember { mutableStateOf(false) }
        var showFileSheet by remember { mutableStateOf(false) }
        var showTagSheet by remember { mutableStateOf(false) }
        var showActions by remember { mutableStateOf(false) }
        var pendingDelete by remember { mutableStateOf<String?>(null) }
        var pendingClear by remember { mutableStateOf<Boolean?>(null) }
        var pendingShareAll by remember { mutableStateOf<Boolean?>(null) }
        var lineActions by remember { mutableStateOf<GroupedLogEntry?>(null) }
        var textDetail by remember { mutableStateOf<String?>(null) }
        var query by remember { mutableStateOf("") }
        var searchMode by remember { mutableStateOf(LogSearchMode.FILTER) }
        var errorsOnly by remember { mutableStateOf(false) }
        var wrapLines by remember { mutableStateOf(true) }
        var followLatest by remember { mutableStateOf(true) }
        var expandedStacks by remember { mutableStateOf(emptySet<String>()) }
        var expandedAi by remember { mutableStateOf(emptySet<String>()) }
        var expandedAiBodies by remember { mutableStateOf(emptySet<Pair<String, String>>()) }
        val listState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val clipboard = LocalClipboard.current
        val refresh by rememberUpdatedState(onRefresh)
        val latestState by rememberUpdatedState(state)
        val entries = remember(state.content, state.source) {
            parseGroupedLogEntries(state.content, state.source == LogSourceTab.APP)
        }
        val search = query.trim()
        val filteredEntries = remember(entries, search, searchMode) {
            if (search.isEmpty() || searchMode == LogSearchMode.FIND) entries
            else entries.filter { it.raw.contains(search, ignoreCase = true) }
        }
        val errorLabel = stringResource(R.string.log_ai_error_badge)
        val streamLabel = stringResource(R.string.log_ai_stream_badge)
        val filteredBlocks = remember(state.aiBlocks, search, searchMode, errorsOnly, errorLabel, streamLabel) {
            state.aiBlocks.filter { block ->
                (!errorsOnly || block.isError) &&
                    (search.isEmpty() || searchMode == LogSearchMode.FIND ||
                        block.searchMetadata(errorLabel, streamLabel).contains(search, ignoreCase = true))
            }
        }
        val matchIndices = remember(filteredEntries, filteredBlocks, state.source, search, searchMode, errorLabel, streamLabel) {
            when {
                search.isEmpty() || searchMode != LogSearchMode.FIND -> emptyList()
                state.source == LogSourceTab.AI -> filteredBlocks.indices.filter {
                    filteredBlocks[it].searchMetadata(errorLabel, streamLabel).contains(search, ignoreCase = true)
                }
                else -> filteredEntries.indices.filter { filteredEntries[it].raw.contains(search, ignoreCase = true) }
            }
        }
        var matchPosition by remember(matchIndices) { mutableIntStateOf(0) }
        val activeMatch = matchIndices.getOrNull(matchPosition)
        val count = if (state.source == LogSourceTab.AI) filteredBlocks.size else filteredEntries.size
        val enabled = isActive && !state.operationRunning
        val copyPayload = remember(state.source, filteredEntries, filteredBlocks, state.aiBlockDetails, errorLabel, streamLabel) {
            if (state.source == LogSourceTab.AI) {
                filteredBlocks.joinToString("\n\n") { block ->
                    state.aiBlockDetails[block.id]?.rawText ?: block.searchMetadata(errorLabel, streamLabel)
                }
            } else {
                filteredEntries.joinToString("\n") { it.raw }
            }
        }
        fun copy(text: String) {
            scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("log", text))) }
        }

        LaunchedEffect(isActive, followLatest) {
            if (isActive && followLatest) {
                while (true) {
                    delay(3000)
                    if (!latestState.loading && !latestState.operationRunning) refresh(true)
                }
            }
        }
        LaunchedEffect(activeMatch, search, searchMode) {
            if (activeMatch != null) {
                followLatest = false
                listState.scrollToItem(activeMatch)
            }
        }
        LaunchedEffect(state.content, state.aiBlocks.map { it.id }, followLatest, isActive, search, searchMode) {
            if (isActive && followLatest && count > 0 && search.isEmpty()) listState.scrollToItem(count - 1)
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(Spacing.md).testTag("log-viewer"),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            TabRow(selectedTabIndex = state.source.ordinal, containerColor = MaterialTheme.semanticColors.cardSurface) {
                LogSourceTab.entries.forEach { source ->
                    Tab(
                        selected = source == state.source,
                        onClick = { if (source != state.source) onSelectSource(source) },
                        enabled = enabled,
                        modifier = Modifier.testTag("log-source-${source.name}"),
                        text = { Text(stringResource(source.titleRes()), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                }
            }
            SettingsGroup {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val selected = state.files.firstOrNull { it.fileName == state.selectedFileName }
                    TextButton(
                        onClick = { showFileSheet = true },
                        enabled = enabled && state.files.isNotEmpty(),
                        modifier = Modifier.weight(1f).testTag("log-file-picker")
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                selected?.displayName ?: stringResource(R.string.settings_log_no_files),
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelLarge
                            )
                            selected?.let {
                                Text(fileMetadata(it), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.semanticColors.subtleText,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Icon(FeatherIcons.ChevronDown, contentDescription = stringResource(R.string.log_files),
                            modifier = Modifier.size(Spacing.lg))
                    }
                    TextButton(onClick = { showLevelSheet = true }, enabled = enabled,
                        modifier = Modifier.testTag("log-recording-level")) {
                        Text(current.name, color = logLevelColor(current), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                ModelSearchField(
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = stringResource(R.string.log_search_hint),
                    modifier = Modifier.weight(1f).testTag("log-search"),
                    trailing = {
                        if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                            Icon(FeatherIcons.X, contentDescription = stringResource(R.string.common_clear),
                                modifier = Modifier.size(Spacing.lg))
                        }
                    }
                )
                TextButton(
                    onClick = { searchMode = if (searchMode == LogSearchMode.FILTER) LogSearchMode.FIND else LogSearchMode.FILTER },
                    modifier = Modifier.testTag("log-search-mode")
                ) {
                    Text(stringResource(if (searchMode == LogSearchMode.FIND) R.string.log_search_mode_find else R.string.log_search_mode_filter))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    when (state.source) {
                        LogSourceTab.APP -> {
                            LogLevelFilter.entries.forEach { filter ->
                                FilterChip(
                                    selected = filter == state.levelFilter,
                                    onClick = { onLevelFilterChange(filter) }, enabled = enabled,
                                    label = { Text(stringResource(filter.titleRes()), maxLines = 1) },
                                    modifier = Modifier.testTag("log-level-filter-${filter.name}")
                                )
                            }
                            FilterChip(
                                selected = state.filterTag != null,
                                onClick = { showTagSheet = true }, enabled = enabled,
                                label = { Text(state.filterTag?.let { stringResource(R.string.log_tag_prefix, it) }
                                    ?: stringResource(R.string.log_filter_tag)) },
                                modifier = Modifier.testTag("log-tag-filter")
                            )
                            if (state.filterTag != null) TextButton(onClick = { onTagFilterChange(null) }, enabled = enabled,
                                modifier = Modifier.testTag("log-clear-tag")) { Text(stringResource(R.string.log_clear_filter)) }
                            state.filterServerName?.let { server ->
                                TextButton(onClick = onClearFilter, enabled = enabled,
                                    modifier = Modifier.testTag("log-clear-mcp")) {
                                    Text(stringResource(R.string.log_mcp_prefix, server))
                                    Icon(FeatherIcons.X, stringResource(R.string.log_clear_filter), modifier = Modifier.size(Spacing.lg))
                                }
                            }
                        }
                        LogSourceTab.AI -> {
                            FilterChip(selected = !errorsOnly, onClick = { errorsOnly = false },
                                label = { Text(stringResource(R.string.log_filter_all)) },
                                modifier = Modifier.testTag("log-ai-all"))
                            FilterChip(selected = errorsOnly, onClick = { errorsOnly = !errorsOnly },
                                label = { Text(stringResource(R.string.log_filter_errors_only, state.aiBlocks.count { it.isError })) },
                                modifier = Modifier.testTag("log-ai-errors"))
                        }
                        LogSourceTab.CRASH -> Text(stringResource(R.string.log_source_crash), style = MaterialTheme.typography.labelMedium)
                    }
                }
                LogIconButton(FeatherIcons.RefreshCw, stringResource(R.string.settings_refresh_logs), "log-refresh",
                    enabled && !state.loading) { onRefresh(false) }
                CopyLogButton(copyPayload, enabled && copyPayload.isNotEmpty())
                LogIconButton(FeatherIcons.MoreHorizontal, stringResource(R.string.log_more_actions), "log-actions", enabled) {
                    showActions = true
                }
            }
            if (state.source == LogSourceTab.AI && current.ordinal >= LogLevel.INFO.ordinal) {
                Surface(
                    onClick = { showLevelSheet = true }, enabled = enabled,
                    shape = RoundedCornerShape(Radius.md), color = MaterialTheme.semanticColors.warningContainer
                ) {
                    Text(stringResource(R.string.log_ai_level_hint, current.name),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.semanticColors.onWarningContainer,
                        modifier = Modifier.fillMaxWidth().padding(Spacing.sm).testTag("log-ai-recording-disabled"))
                }
            }
            Surface(
                modifier = Modifier.fillMaxWidth().weight(1f), shape = RoundedCornerShape(Radius.mdLarge),
                color = MaterialTheme.semanticColors.cardSurface,
                border = BorderStroke(1.dp, MaterialTheme.semanticColors.subtleBorder)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Spacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (state.source == LogSourceTab.AI) stringResource(R.string.log_ai_calls_count, count, state.totalLines)
                            else stringResource(R.string.log_show_last_lines, state.shownLines, state.totalLines),
                            style = MaterialTheme.typography.labelSmall
                        )
                        Text(stringResource(R.string.log_follow_latest), style = MaterialTheme.typography.labelSmall)
                        AppSwitch(checked = followLatest, onCheckedChange = { followLatest = it },
                            modifier = Modifier.testTag("log-follow"))
                        TextButton(onClick = { wrapLines = !wrapLines }, modifier = Modifier.testTag("log-wrap")) {
                            Text(stringResource(if (wrapLines) R.string.log_wrap_lines else R.string.log_no_wrap))
                        }
                        LogIconButton(FeatherIcons.ArrowUp, stringResource(R.string.log_scroll_top), "log-jump-top", count > 0) {
                            followLatest = false
                            scope.launch { listState.scrollToItem(0) }
                        }
                        LogIconButton(FeatherIcons.ArrowDown, stringResource(R.string.log_scroll_bottom), "log-jump-bottom", count > 0) {
                            scope.launch { listState.scrollToItem(count - 1) }
                        }
                    }
                    if (search.isNotEmpty()) Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(R.string.log_find_counter,
                                if (searchMode == LogSearchMode.FIND) (if (matchIndices.isEmpty()) 0 else matchPosition + 1) else count,
                                if (searchMode == LogSearchMode.FIND) matchIndices.size else count),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f).testTag("log-match-count")
                        )
                        if (searchMode == LogSearchMode.FIND) {
                            LogIconButton(FeatherIcons.ChevronUp, stringResource(R.string.log_find_previous), "log-find-previous", matchIndices.isNotEmpty()) {
                                matchPosition = (matchPosition - 1 + matchIndices.size) % matchIndices.size
                            }
                            LogIconButton(FeatherIcons.ChevronDown, stringResource(R.string.log_find_next), "log-find-next", matchIndices.isNotEmpty()) {
                                matchPosition = (matchPosition + 1) % matchIndices.size
                            }
                        }
                    }
                    if (state.hasMoreEarlier || state.loading) {
                        TextButton(
                            onClick = { followLatest = false; onLoadEarlier() },
                            enabled = enabled && !state.loading && state.hasMoreEarlier,
                            modifier = Modifier.fillMaxWidth().testTag("log-load-earlier")
                        ) {
                            if (state.loading) {
                                CircularProgressIndicator(modifier = Modifier.size(Spacing.lg), strokeWidth = 2.dp)
                                Text(stringResource(R.string.log_loading), modifier = Modifier.padding(start = Spacing.sm))
                            } else {
                                val step = if (state.source == LogSourceTab.AI) LogViewerUiState.AI_BLOCKS_PAGE_STEP else LogViewerUiState.LOG_LINES_PAGE_STEP
                                Text(stringResource(R.string.log_load_earlier, minOf(step, (state.totalLines - state.shownLines).coerceAtLeast(1))))
                            }
                        }
                    }
                    if (state.operationRunning) Text(stringResource(R.string.log_operation_running),
                        modifier = Modifier.padding(Spacing.sm), style = MaterialTheme.typography.labelSmall)
                    if (state.truncated) Text(stringResource(R.string.log_preview_truncated, LogViewerUiState.MAX_PREVIEW_CHARS),
                        modifier = Modifier.padding(Spacing.sm).testTag("log-preview-truncated"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.semanticColors.warning)
                    state.error?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth().padding(Spacing.sm).testTag("log-error"))
                    }
                    HorizontalDivider(color = MaterialTheme.semanticColors.subtleBorder)
                    if (count == 0) {
                        Box(modifier = Modifier.fillMaxSize().padding(Spacing.lg), contentAlignment = Alignment.Center) {
                            if (!state.loading) Text(
                                stringResource(when {
                                    search.isNotEmpty() || errorsOnly || state.filterServerName != null || state.filterTag != null || state.levelFilter != LogLevelFilter.ALL -> R.string.log_no_match
                                    state.source == LogSourceTab.AI -> R.string.log_ai_empty
                                    state.source == LogSourceTab.CRASH -> R.string.log_crash_empty
                                    else -> R.string.settings_log_no_files
                                }), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.semanticColors.subtleText
                            )
                        }
                    } else {
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().testTag("log-list"),
                            contentPadding = PaddingValues(Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            if (state.source == LogSourceTab.AI) {
                                items(filteredBlocks, key = { it.id }) { block ->
                                    AiLogCard(
                                        block = block, detail = state.aiBlockDetails[block.id],
                                        loading = block.id in state.aiDetailsLoading, expanded = block.id in expandedAi,
                                        requestExpanded = (block.id to "request") in expandedAiBodies,
                                        responseExpanded = (block.id to "response") in expandedAiBodies,
                                        enabled = enabled,
                                        activeMatch = filteredBlocks.getOrNull(activeMatch ?: -1)?.id == block.id,
                                        query = search, wrapLines = wrapLines,
                                        onToggle = {
                                            if (block.id in expandedAi) expandedAi = expandedAi - block.id
                                            else {
                                                expandedAi = expandedAi + block.id
                                                if (state.aiBlockDetails[block.id] == null && block.id !in state.aiDetailsLoading) onLoadAiDetail(block.id)
                                            }
                                        },
                                        onToggleBody = { part ->
                                            val bodyKey = block.id to part
                                            expandedAiBodies = if (bodyKey in expandedAiBodies) expandedAiBodies - bodyKey else expandedAiBodies + bodyKey
                                        },
                                        onRetry = { if (enabled) onLoadAiDetail(block.id) }, onCopy = ::copy
                                    )
                                }
                            } else {
                                items(filteredEntries, key = { it.id }) { entry ->
                                    val stackMatch = search.isNotEmpty() && entry.stackLines.any { it.contains(search, ignoreCase = true) }
                                    GroupedLogLine(
                                        entry = entry, query = search, wrapLines = wrapLines,
                                        activeMatch = filteredEntries.getOrNull(activeMatch ?: -1)?.id == entry.id,
                                        expanded = entry.id in expandedStacks || stackMatch,
                                        onToggleStack = { expandedStacks = if (entry.id in expandedStacks) expandedStacks - entry.id else expandedStacks + entry.id },
                                        onTag = if (state.source == LogSourceTab.APP && enabled) onTagFilterChange else null,
                                        onCopy = { copy(entry.raw) }, onActions = { lineActions = entry }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (showLevelSheet) LogLevelSheet(current, { onSelect(it); showLevelSheet = false }, { showLevelSheet = false })
        if (showFileSheet) LogFileSheet(state.files, state.selectedFileName,
            onSelect = { onSelectFile(it); showFileSheet = false },
            onDelete = { pendingDelete = it; showFileSheet = false }, onDismiss = { showFileSheet = false })
        if (showTagSheet) LogTagSheet(entries.mapNotNull { it.tag }.plus(listOfNotNull(state.filterTag)).distinct().sorted(),
            state.filterTag, onSelect = { onTagFilterChange(it); showTagSheet = false }, onDismiss = { showTagSheet = false })
        if (showActions) LogActionsSheet(
            hasFile = state.selectedFileName != null,
            onShareCurrent = { pendingShareAll = false; showActions = false },
            onShareAll = { pendingShareAll = true; showActions = false },
            onDelete = { pendingDelete = state.selectedFileName; showActions = false },
            onClearCurrent = { pendingClear = true; showActions = false },
            onClearAll = { pendingClear = false; showActions = false }, onDismiss = { showActions = false })
        pendingDelete?.let { fileName ->
            LogDeleteConfirmation(stringResource(R.string.log_delete_file), stringResource(R.string.log_delete_file_confirm, fileName), enabled,
                onConfirm = { pendingDelete = null; onDeleteFile(fileName) }, onDismiss = { pendingDelete = null })
        }
        pendingClear?.let { currentOnly ->
            LogDeleteConfirmation(stringResource(if (currentOnly) R.string.log_clear_current else R.string.log_clear_all),
                stringResource(if (currentOnly) R.string.log_clear_current_confirm else R.string.log_clear_all_confirm), enabled,
                onConfirm = { pendingClear = null; onClearLogs(currentOnly) }, onDismiss = { pendingClear = null })
        }
        pendingShareAll?.let { all ->
            LogShareConfirmation(all, enabled, onConfirm = { includeRaw ->
                pendingShareAll = null
                if (all) onShareAll(includeRaw) else onShareCurrent(includeRaw)
            }, onDismiss = { pendingShareAll = null })
        }
        lineActions?.let { entry ->
            LogLineActionsSheet(entry,
                onCopy = { copy(it); lineActions = null },
                onTag = if (state.source == LogSourceTab.APP) { tag -> onTagFilterChange(tag); lineActions = null } else null,
                onDetail = { textDetail = entry.raw; lineActions = null }, onDismiss = { lineActions = null })
        }
        textDetail?.let { text -> LogTextDetail(text, onCopy = { copy(text) }, onDismiss = { textDetail = null }) }
    }
}

@Composable
private fun LogIconButton(icon: ImageVector, label: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.testTag(tag)) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun CopyLogButton(text: String, enabled: Boolean) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    LogIconButton(if (copied) FeatherIcons.Check else FeatherIcons.Copy,
        stringResource(if (copied) R.string.log_copied else R.string.log_copy), "log-copy", enabled) {
        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("log", text))); copied = true }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupedLogLine(
    entry: GroupedLogEntry,
    query: String,
    wrapLines: Boolean,
    activeMatch: Boolean,
    expanded: Boolean,
    onToggleStack: () -> Unit,
    onTag: ((String) -> Unit)?,
    onCopy: () -> Unit,
    onActions: () -> Unit
) {
    val background = when {
        activeMatch -> MaterialTheme.colorScheme.primaryContainer
        entry.level == LogLevel.ERROR -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
        else -> MaterialTheme.semanticColors.mutedSurface
    }
    Surface(shape = RoundedCornerShape(Radius.sm), color = background) {
        Column(modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onCopy, onLongClick = onActions)
            .padding(Spacing.sm).testTag("log-entry-${entry.id}")) {
            if (entry.level != null) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(entry.level.name, style = MaterialTheme.typography.labelSmall, color = logLevelColor(entry.level))
                Text(entry.time.orEmpty(), style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.weight(1f).padding(horizontal = Spacing.sm), color = MaterialTheme.semanticColors.subtleText)
                entry.tag?.let { tag ->
                    TextButton(onClick = { onTag?.invoke(tag) }, enabled = onTag != null,
                        modifier = Modifier.testTag("log-entry-tag-$tag")) {
                        Text(tag, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            LogBody(entry.message, query, wrapLines)
            if (entry.stackLines.isNotEmpty()) {
                TextButton(onClick = onToggleStack, modifier = Modifier.testTag("log-stack-${entry.id}")) {
                    Icon(if (expanded) FeatherIcons.ChevronUp else FeatherIcons.ChevronDown, null, modifier = Modifier.size(Spacing.lg))
                    Text(stringResource(R.string.log_stack_lines, entry.stackLines.size))
                }
                if (expanded) LogBody(entry.stackLines.joinToString("\n"), query, wrapLines)
            }
        }
    }
}

@Composable
private fun AiLogCard(
    block: AiLogBlock,
    detail: AiLogDetail?,
    loading: Boolean,
    expanded: Boolean,
    requestExpanded: Boolean,
    responseExpanded: Boolean,
    enabled: Boolean,
    activeMatch: Boolean,
    query: String,
    wrapLines: Boolean,
    onToggle: () -> Unit,
    onToggleBody: (String) -> Unit,
    onRetry: () -> Unit,
    onCopy: (String) -> Unit
) {
    val status = when {
        block.isError -> R.string.log_ai_error_badge
        block.isStream -> R.string.log_ai_stream_badge
        block.responseHeader != null -> R.string.log_ai_ok_badge
        else -> R.string.log_ai_pending_badge
    }
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = if (activeMatch) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.semanticColors.mutedSurface,
        border = if (block.isError) BorderStroke(1.dp, MaterialTheme.colorScheme.error) else null,
        modifier = Modifier.testTag("log-ai-${block.id}")
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(Spacing.sm)) {
            TextButton(onClick = onToggle, enabled = enabled, modifier = Modifier.fillMaxWidth().testTag("log-ai-toggle-${block.id}")) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(stringResource(R.string.log_ai_call_title, block.seq, block.providerModel),
                        style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(block.requestTime, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.semanticColors.subtleText)
                }
                Text(stringResource(status), style = MaterialTheme.typography.labelSmall,
                    color = if (block.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                Icon(if (expanded) FeatherIcons.ChevronUp else FeatherIcons.ChevronDown, null, modifier = Modifier.size(Spacing.lg))
            }
            LogBody(block.methodUrl, query, wrapLines)
            if (block.isError && block.isStream) Text(stringResource(R.string.log_ai_stream_badge), style = MaterialTheme.typography.labelSmall)
            block.responseTime?.let { Text(stringResource(R.string.log_ai_response_time, it), style = MaterialTheme.typography.labelSmall) }
            block.responseHeader?.let { LogBody(it, query, wrapLines) }
            if (expanded) {
                HorizontalDivider(color = MaterialTheme.semanticColors.subtleBorder)
                when {
                    loading -> Row(modifier = Modifier.padding(Spacing.sm).testTag("log-ai-loading-${block.id}"),
                        verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(Spacing.lg), strokeWidth = 2.dp)
                        Text(stringResource(R.string.log_loading), modifier = Modifier.padding(start = Spacing.sm))
                    }
                    detail == null -> Column {
                        Text(stringResource(R.string.log_ai_detail_unavailable), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = onRetry, enabled = enabled, modifier = Modifier.testTag("log-ai-retry-${block.id}")) {
                            Text(stringResource(R.string.settings_refresh_logs))
                        }
                    }
                    else -> {
                        Text(stringResource(R.string.log_ai_detail_limit, LogViewerUiState.MAX_DETAIL_CHARS),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.semanticColors.subtleText,
                            modifier = Modifier.padding(vertical = Spacing.xs))
                        if (detail.truncated) Text(stringResource(R.string.log_ai_detail_truncated),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.semanticColors.warning,
                            modifier = Modifier.testTag("log-ai-truncated-${block.id}"))
                        AiLogBody(block.id, "request", stringResource(R.string.log_ai_request_body), detail.requestBody, query, wrapLines,
                            requestExpanded, { onToggleBody("request") }, onCopy)
                        if (detail.responseBody != null) {
                            AiLogBody(block.id, "response", stringResource(if (block.isError) R.string.log_ai_error_body else R.string.log_ai_response_body),
                                detail.responseBody, query, wrapLines, responseExpanded, { onToggleBody("response") }, onCopy)
                        } else Text(stringResource(R.string.log_ai_no_response), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun AiLogBody(id: String, part: String, title: String, body: String, query: String, wrapLines: Boolean,
    expanded: Boolean, onToggle: () -> Unit, onCopy: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onToggle, modifier = Modifier.weight(1f).testTag("log-ai-$part-$id")) {
            Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            Icon(if (expanded) FeatherIcons.ChevronUp else FeatherIcons.ChevronDown, null, modifier = Modifier.size(Spacing.lg))
        }
        LogIconButton(FeatherIcons.Copy, stringResource(R.string.log_copy), "log-ai-copy-$part-$id") { onCopy(body) }
    }
    if (expanded) LogBody(body.ifEmpty { stringResource(R.string.log_ai_empty_body) }, query, wrapLines, bounded = true)
}

@Composable
private fun LogBody(text: String, query: String, wrapLines: Boolean, bounded: Boolean = false) {
    val highlight = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
    val display = remember(text, query, highlight) {
        if (query.isBlank()) AnnotatedString(text) else buildAnnotatedString {
            append(text)
            var index = text.indexOf(query, ignoreCase = true)
            while (index >= 0) {
                addStyle(SpanStyle(background = highlight, fontWeight = FontWeight.SemiBold), index, index + query.length)
                index = text.indexOf(query, index + query.length, ignoreCase = true)
            }
        }
    }
    val height = (LocalConfiguration.current.screenHeightDp * 0.4f).dp
    val vertical = if (bounded) Modifier.heightIn(max = height).verticalScroll(rememberScrollState()) else Modifier
    val horizontal = if (wrapLines) Modifier else Modifier.horizontalScroll(rememberScrollState())
    Box(modifier = Modifier.fillMaxWidth().then(vertical).then(horizontal)) {
        SelectionContainer {
            Text(display, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), softWrap = wrapLines)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogLevelSheet(current: LogLevel, onSelect: (LogLevel) -> Unit, onDismiss: () -> Unit) {
    LogSheet(stringResource(R.string.log_level), onDismiss) {
        Text(stringResource(R.string.log_level_desc), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(Spacing.md), color = MaterialTheme.semanticColors.subtleText)
        LogLevel.entries.forEach { level ->
            SettingsRow(title = level.name, modifier = Modifier.testTag("log-level-${level.name}")
                .selectable(selected = level == current, role = Role.RadioButton, onClick = { onSelect(level) }),
                trailing = {
                    if (level == current) Icon(FeatherIcons.Check, null, tint = logLevelColor(level), modifier = Modifier.size(Spacing.lg))
                })
        }
    }
}

@Composable
private fun LogFileSheet(files: List<LogFileItem>, selectedFileName: String?, onSelect: (String) -> Unit,
    onDelete: (String) -> Unit, onDismiss: () -> Unit) {
    LogSheet(stringResource(R.string.log_files), onDismiss) {
        files.forEach { file ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                SettingsRow(title = file.displayName, subtitle = fileMetadata(file),
                    onClick = { onSelect(file.fileName) }, modifier = Modifier.weight(1f).testTag("log-file-${file.fileName}"),
                    trailing = { if (file.fileName == selectedFileName) Icon(FeatherIcons.Check, null, modifier = Modifier.size(Spacing.lg)) })
                LogIconButton(FeatherIcons.Trash2, stringResource(R.string.log_delete_file), "log-delete-${file.fileName}") {
                    onDelete(file.fileName)
                }
            }
            if (file.displayName != file.fileName) Text(file.fileName, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = Spacing.lg), color = MaterialTheme.semanticColors.subtleText)
            file.subLabel?.let { Text(it, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = Spacing.lg)) }
        }
    }
}

@Composable
private fun LogTagSheet(tags: List<String>, selected: String?, onSelect: (String?) -> Unit, onDismiss: () -> Unit) {
    LogSheet(stringResource(R.string.log_filter_tag), onDismiss) {
        SettingsRow(title = stringResource(R.string.log_filter_all), onClick = { onSelect(null) },
            modifier = Modifier.testTag("log-tag-all"))
        tags.forEach { tag ->
            SettingsRow(title = tag, onClick = { onSelect(tag) }, modifier = Modifier.testTag("log-tag-$tag"),
                trailing = { if (tag == selected) Icon(FeatherIcons.Check, null, modifier = Modifier.size(Spacing.lg)) })
        }
        if (tags.isEmpty()) Text(stringResource(R.string.log_no_tags), modifier = Modifier.padding(Spacing.md))
    }
}

@Composable
private fun LogActionsSheet(hasFile: Boolean, onShareCurrent: () -> Unit, onShareAll: () -> Unit, onDelete: () -> Unit,
    onClearCurrent: () -> Unit, onClearAll: () -> Unit, onDismiss: () -> Unit) {
    LogSheet(stringResource(R.string.log_more_actions), onDismiss) {
        SettingsRow(title = stringResource(R.string.log_share_current), enabled = hasFile, onClick = onShareCurrent,
            modifier = Modifier.testTag("log-share-current"))
        SettingsRow(title = stringResource(R.string.log_share_all_zip), onClick = onShareAll,
            modifier = Modifier.testTag("log-share-all"))
        SettingsDivider()
        SettingsRow(title = stringResource(R.string.log_delete_file), enabled = hasFile, onClick = onDelete,
            modifier = Modifier.testTag("log-delete-current"))
        SettingsRow(title = stringResource(R.string.log_clear_current), onClick = onClearCurrent,
            modifier = Modifier.testTag("log-clear-current"))
        SettingsRow(title = stringResource(R.string.log_clear_all), onClick = onClearAll,
            modifier = Modifier.testTag("log-clear-all"))
    }
}

@Composable
private fun LogLineActionsSheet(entry: GroupedLogEntry, onCopy: (String) -> Unit, onTag: ((String) -> Unit)?,
    onDetail: () -> Unit, onDismiss: () -> Unit) {
    LogSheet(stringResource(R.string.log_copy_menu_title), onDismiss) {
        SettingsRow(title = stringResource(R.string.log_copy_line), onClick = { onCopy(entry.firstLineRaw) })
        if (entry.stackLines.isNotEmpty()) SettingsRow(title = stringResource(R.string.log_copy_with_stack), onClick = { onCopy(entry.raw) })
        SettingsRow(title = stringResource(R.string.log_copy_message), onClick = { onCopy(entry.message) })
        if (entry.tag != null && onTag != null) SettingsRow(title = stringResource(R.string.log_filter_this_tag, entry.tag), onClick = { onTag(entry.tag) })
        SettingsRow(title = stringResource(R.string.log_view_detail), onClick = onDetail)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogSheet(title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.semanticColors.cardSurface
    ) {
        Column(modifier = Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(bottom = Spacing.xl)) {
            Text(title, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md))
            content()
        }
    }
}

@Composable
private fun LogDeleteConfirmation(title: String, message: String, enabled: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm, enabled = enabled, modifier = Modifier.testTag("log-confirm-delete")) {
            Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
        } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("log-cancel-delete")) { Text(stringResource(R.string.common_cancel)) } })
}

@Composable
private fun LogShareConfirmation(all: Boolean, enabled: Boolean, onConfirm: (Boolean) -> Unit, onDismiss: () -> Unit) {
    var includeRaw by remember(all) { mutableStateOf(false) }
    val rawLabel = stringResource(R.string.log_share_include_raw_crash)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (all) R.string.log_share_all_zip else R.string.log_share_current)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                Text(stringResource(R.string.log_share_warning))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(rawLabel, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    AppSwitch(includeRaw, { includeRaw = it }, modifier = Modifier.testTag("log-share-raw")
                        .semantics { contentDescription = rawLabel })
                }
                Text(stringResource(R.string.log_share_raw_crash_warning), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.semanticColors.warning)
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(includeRaw) }, enabled = enabled,
            modifier = Modifier.testTag("log-confirm-share")) { Text(stringResource(R.string.log_share_continue)) } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("log-cancel-share")) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun LogTextDetail(text: String, onCopy: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.log_detail_title)) },
        text = { LogBody(text, "", wrapLines = true, bounded = true) },
        confirmButton = { TextButton(onClick = onCopy) { Text(stringResource(R.string.log_copy)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } })
}

@Composable
private fun fileMetadata(file: LogFileItem): String {
    val size = Formatter.formatShortFileSize(LocalContext.current, file.sizeBytes)
    val time = if (file.lastModified > 0) DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(file.lastModified))
    else stringResource(R.string.log_time_unknown)
    return stringResource(R.string.log_file_metadata, size, time)
}

private fun LogSourceTab.titleRes(): Int = when (this) {
    LogSourceTab.APP -> R.string.log_source_app
    LogSourceTab.AI -> R.string.log_source_ai
    LogSourceTab.CRASH -> R.string.log_source_crash
}

private fun LogLevelFilter.titleRes(): Int = when (this) {
    LogLevelFilter.ALL -> R.string.log_filter_all
    LogLevelFilter.ERROR -> R.string.log_filter_error
    LogLevelFilter.WARN_PLUS -> R.string.log_filter_warn_plus
    LogLevelFilter.INFO_PLUS -> R.string.log_filter_info_plus
}

private fun logLevelColor(level: LogLevel): Color = when (level) {
    LogLevel.VERBOSE -> LogLevelColors.Verbose
    LogLevel.DEBUG -> LogLevelColors.Debug
    LogLevel.INFO -> LogLevelColors.Info
    LogLevel.WARN -> LogLevelColors.Warn
    LogLevel.ERROR -> LogLevelColors.Error
    LogLevel.NONE -> LogLevelColors.None
}

private fun AiLogBlock.searchMetadata(errorLabel: String, streamLabel: String): String = listOfNotNull(
    "#$seq", providerModel, requestTime, methodUrl, responseHeader, responseTime,
    if (isError) errorLabel else null, if (isStream) streamLabel else null
).joinToString(" ")

private data class GroupedLogEntry(
    val id: String,
    val level: LogLevel?,
    val time: String?,
    val tag: String?,
    val message: String,
    val stackLines: List<String>,
    val firstLineRaw: String,
    val raw: String
)

private val LOG_LINE_REGEX = Regex(
    """^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) (VERBOSE|DEBUG|INFO|WARN|ERROR)(?: \[([^\]]*)\])? (.*)$"""
)

private fun parseGroupedLogEntries(content: String, groupContinuations: Boolean): List<GroupedLogEntry> {
    if (content.isEmpty()) return emptyList()
    val result = ArrayList<GroupedLogEntry>()
    val occurrences = mutableMapOf<String, Int>()
    var firstLine: String? = null
    var header: MatchResult? = null
    val stack = ArrayList<String>()
    fun flush() {
        val first = firstLine ?: return
        val match = header
        val occurrence = occurrences.getOrDefault(first, 0)
        occurrences[first] = occurrence + 1
        result += GroupedLogEntry(
            id = "$first\u0000$occurrence", level = match?.groupValues?.get(2)?.let { LogLevel.valueOf(it) },
            time = match?.groupValues?.get(1), tag = match?.groupValues?.get(3)?.takeIf { it.isNotEmpty() },
            message = match?.groupValues?.get(4) ?: first, stackLines = stack.toList(), firstLineRaw = first,
            raw = (listOf(first) + stack).joinToString("\n")
        )
        stack.clear()
    }
    for (line in content.lineSequence()) {
        val match = LOG_LINE_REGEX.matchEntire(line)
        if (match != null || firstLine == null || !groupContinuations || header == null) {
            flush()
            firstLine = line
            header = match
        } else stack += line
    }
    flush()
    return result
}
