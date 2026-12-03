package com.aicode.feature.settings.presentation.component

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.core.ui.AppTextField
import com.aicode.core.ui.FloatingSelectionBar
import com.aicode.core.ui.ListSelectionState
import com.aicode.core.ui.SegmentedTabs
import com.aicode.core.ui.SelectionActionIconButton
import com.aicode.core.ui.SelectionToggleAction
import com.aicode.core.ui.dialogTextFieldColors
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.settings.presentation.ManagedMessage
import com.aicode.feature.settings.presentation.ManagedMoveTarget
import com.aicode.feature.settings.presentation.SessionDetailState
import com.aicode.feature.settings.presentation.SessionManagementError
import com.aicode.feature.settings.presentation.SessionManagementEvent
import com.aicode.feature.settings.presentation.SessionManagementState
import com.aicode.feature.settings.presentation.SessionManagementViewModel
import com.aicode.feature.settings.presentation.SessionScopeFilter
import com.aicode.feature.settings.presentation.WorkspaceBucket
import com.aicode.feature.workspace.domain.model.Workspace
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowRight
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.X
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.flow.collect

private data class PendingManagedMove(val ids: Set<String>, val target: ManagedMoveTarget)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionManagementSectionHost(
    viewModel: SessionManagementViewModel,
    currentSessionId: String?,
    onOpenManagedSession: (Workspace, String) -> Unit,
    onManagedSessionsChanged: (Set<String>) -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val selectedSession by rememberUpdatedState(currentSessionId)
    val openSession by rememberUpdatedState(onOpenManagedSession)
    val sessionsChanged by rememberUpdatedState(onManagedSessionsChanged)
    val selection = remember { ListSelectionState() }
    var actionsFor by remember { mutableStateOf<ChatSessionEntity?>(null) }
    var renameSession by remember { mutableStateOf<ChatSessionEntity?>(null) }
    var deleteIds by remember { mutableStateOf<Set<String>?>(null) }
    var moveIds by remember { mutableStateOf<Set<String>?>(null) }
    var confirmMove by remember { mutableStateOf<PendingManagedMove?>(null) }
    var exportSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmCleanup by remember { mutableStateOf(false) }

    DisposableEffect(viewModel, lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) viewModel.start(selectedSession)
            else viewModel.stop()
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) viewModel.start(selectedSession)
        onDispose { lifecycle.removeObserver(observer); viewModel.stop() }
    }
    LaunchedEffect(currentSessionId) { viewModel.updateCurrentSession(currentSessionId) }
    LaunchedEffect(viewModel, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.events.collect { event ->
                when (event) {
                    is SessionManagementEvent.Changed -> {
                        selection.exit()
                        sessionsChanged(event.ids)
                    }
                    is SessionManagementEvent.Open -> {
                        if (viewModel.targetIsCurrent(event.validate)) openSession(event.workspace, event.sessionId)
                    }
                    is SessionManagementEvent.Exported -> Toast.makeText(
                        context,
                        if (event.success) R.string.chat_export_session_done else R.string.chat_export_session_failed,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri: Uri? ->
        val id = exportSessionId
        exportSessionId = null
        if (uri != null && id != null) viewModel.exportSession(id) { context.contentResolver.openOutputStream(uri) }
    }
    val selectableIds = state.filteredBuckets.filterNot { it.isReadOnly }.flatMap { it.sessions }.map { it.id }.toSet()
    LaunchedEffect(selectableIds) { selection.retainOnly(selectableIds) }
    BackHandler(enabled = state.detail.session != null) { viewModel.closeDetail() }

    Column(Modifier.fillMaxSize().padding(horizontal = Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        AppTextField(
            value = state.query,
            onValueChange = viewModel::setQuery,
            placeholder = stringResource(R.string.session_mgmt_search_hint),
            trailingIcon = if (state.query.isEmpty()) null else {
                { IconButton(onClick = { viewModel.setQuery("") }) { Icon(FeatherIcons.X, stringResource(R.string.session_mgmt_clear_search)) } }
            }
        )
        SegmentedTabs(
            selected = state.filter.ordinal,
            labels = listOf(
                stringResource(R.string.session_mgmt_filter_all),
                stringResource(R.string.session_mgmt_filter_current),
                stringResource(R.string.session_mgmt_filter_offline)
            ),
            onSelect = { viewModel.setFilter(SessionScopeFilter.entries[it]) }
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.session_mgmt_totals, state.filteredBuckets.sumOf { it.sessions.size }, state.filteredBuckets.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            SelectionToggleAction(selection, enabled = selectableIds.isNotEmpty() && !state.mutationRunning)
        }
        state.error?.let { error ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(error.messageRes()), color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = viewModel::retry) { Text(stringResource(R.string.common_retry)) }
                IconButton(onClick = viewModel::clearError) { Icon(FeatherIcons.X, stringResource(R.string.common_close)) }
            }
        }
        if (state.cleanupPendingIds.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.session_mgmt_cleanup_pending), modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { confirmCleanup = true }, enabled = !state.mutationRunning) {
                    Text(stringResource(R.string.session_mgmt_retry_cleanup))
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (state.loading) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else {
                SessionManagementList(
                    state, selection,
                    onOpen = { viewModel.openDetail(it.id) },
                    onActions = { actionsFor = it },
                    onHit = viewModel::openDetail
                )
            }
            FloatingSelectionBar(
                visible = selection.isActive && state.detail.session == null,
                selectedCount = selection.selectedCount,
                allSelected = selectableIds.isNotEmpty() && selectableIds.all(selection::isSelected),
                onToggleSelectAll = {
                    if (selectableIds.all(selection::isSelected)) selection.clear() else selection.replaceAll(selectableIds)
                },
                onExit = selection::exit,
                modifier = Modifier.align(Alignment.BottomCenter),
                showCloseButton = true,
                outerPadding = PaddingValues(bottom = Spacing.md)
            ) {
                val ids = selection.selectedKeys.toSet()
                val allowed = viewModel.canMutateTree(ids) && !state.mutationRunning
                SelectionActionIconButton(FeatherIcons.ArrowRight, stringResource(R.string.session_mgmt_move),
                    onClick = { moveIds = ids }, enabled = allowed)
                SelectionActionIconButton(FeatherIcons.Trash2, stringResource(R.string.common_delete),
                    onClick = { deleteIds = ids }, enabled = allowed, tint = MaterialTheme.colorScheme.error)
            }
        }
    }

    actionsFor?.let { oldSession ->
        val session = state.buckets.flatMap { it.sessions }.firstOrNull { it.id == oldSession.id } ?: oldSession
        val bucket = state.buckets.firstOrNull { it.matches(session) }
        AdaptiveModalBottomSheet(onDismissRequest = { actionsFor = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().heightIn(max = 720.dp).verticalScroll(rememberScrollState()).padding(Spacing.lg).imePadding(),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(session.title, style = MaterialTheme.typography.titleMedium)
                if (bucket?.isReadOnly == true) Text(stringResource(R.string.session_mgmt_read_only), style = MaterialTheme.typography.bodySmall)
                if (session.hasInvalidWorkspaceIdentity) Text(stringResource(R.string.chat_workspace_identity_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (session.id in state.protectedIds) Text(stringResource(R.string.session_mgmt_protected), color = MaterialTheme.colorScheme.error)
                ManagementAction(R.string.session_mgmt_view, onClick = { actionsFor = null; viewModel.openDetail(session.id) })
                if (bucket?.canOpen == true) ManagementAction(R.string.session_mgmt_open_chat, onClick = {
                    actionsFor = null; viewModel.requestOpen(session.id)
                })
                ManagementAction(R.string.chat_export_session, onClick = {
                    actionsFor = null
                    exportSessionId = session.id
                    exportLauncher.launch("aicode-session-${session.id.take(48)}.tar.gz")
                })
                if (viewModel.canManage(session.id)) {
                    ManagementAction(if (session.isPinned) R.string.chat_unpin_session else R.string.chat_pin_session,
                        enabled = !state.mutationRunning, onClick = { actionsFor = null; viewModel.togglePinned(session) })
                    ManagementAction(R.string.chat_rename_session, enabled = !state.mutationRunning,
                        onClick = { actionsFor = null; renameSession = session })
                    val mutable = viewModel.canMutateTree(setOf(session.id)) && !state.mutationRunning
                    ManagementAction(R.string.session_mgmt_move, enabled = mutable,
                        onClick = { actionsFor = null; moveIds = setOf(session.id) })
                    ManagementAction(R.string.chat_batch_select, onClick = { actionsFor = null; selection.enterWith(session.id) })
                    ManagementAction(R.string.common_delete, enabled = mutable,
                        onClick = { actionsFor = null; deleteIds = setOf(session.id) })
                }
            }
        }
    }
    renameSession?.let { session ->
        var title by remember(session.id) { mutableStateOf(session.title) }
        AlertDialog(
            onDismissRequest = { renameSession = null },
            title = { Text(stringResource(R.string.chat_rename_session)) },
            text = { AppTextField(title, { title = it }, label = stringResource(R.string.chat_session_name), colors = dialogTextFieldColors()) },
            confirmButton = {
                TextButton(enabled = title.isNotBlank() && !state.mutationRunning, onClick = {
                    renameSession = null; viewModel.renameSession(session.id, title)
                }) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = { TextButton(onClick = { renameSession = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
    deleteIds?.let { ids ->
        val allowed = viewModel.canMutateTree(ids) && !state.mutationRunning
        AlertDialog(
            onDismissRequest = { deleteIds = null },
            title = { Text(stringResource(R.string.chat_delete_session)) },
            text = { Text(if (allowed) stringResource(R.string.session_mgmt_delete_confirm, ids.size) else stringResource(R.string.session_mgmt_protected)) },
            confirmButton = {
                TextButton(enabled = allowed, onClick = { deleteIds = null; viewModel.deleteSessions(ids) }) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteIds = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
    moveIds?.let { ids ->
        val targets = viewModel.moveTargets(ids)
        AdaptiveModalBottomSheet(onDismissRequest = { moveIds = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().padding(Spacing.lg).imePadding(), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(stringResource(R.string.session_mgmt_choose_target), style = MaterialTheme.typography.titleMedium)
                if (targets.isEmpty()) Text(stringResource(R.string.session_mgmt_no_targets))
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(targets, key = { it.key }) { bucket ->
                        TextButton(onClick = {
                            viewModel.captureMoveTarget(bucket)?.let { confirmMove = PendingManagedMove(ids, it) }
                            moveIds = null
                        }) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(bucket.name)
                                Text(bucket.path, style = MaterialTheme.typography.bodySmall)
                                if (bucket.sourceLabel.isNotBlank()) Text(bucket.sourceLabel, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
    confirmMove?.let { pending ->
        AlertDialog(
            onDismissRequest = { confirmMove = null },
            title = { Text(stringResource(R.string.session_mgmt_move)) },
            text = { Text(stringResource(R.string.session_mgmt_move_confirm, pending.ids.size, pending.target.workspace.name)) },
            confirmButton = {
                TextButton(enabled = viewModel.canMutateTree(pending.ids) && !state.mutationRunning, onClick = {
                    confirmMove = null; viewModel.moveSessions(pending.ids, pending.target)
                }) { Text(stringResource(R.string.common_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirmMove = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
    if (confirmCleanup) {
        AlertDialog(
            onDismissRequest = { confirmCleanup = false },
            title = { Text(stringResource(R.string.session_mgmt_retry_cleanup)) },
            text = { Text(stringResource(R.string.session_mgmt_cleanup_confirm)) },
            confirmButton = {
                TextButton(enabled = !state.mutationRunning, onClick = {
                    confirmCleanup = false
                    viewModel.retryPendingMoveCleanup()
                }) { Text(stringResource(R.string.common_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirmCleanup = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
    if (state.detail.session != null) {
        ManagedSessionDetailSheet(
            detail = state.detail,
            bucket = state.buckets.firstOrNull { bucket -> state.detail.session?.let(bucket::matches) == true },
            isProtected = state.detail.session?.id in state.protectedIds,
            onDismiss = viewModel::closeDetail,
            onLoadMore = viewModel::loadMoreMessages,
            onOpenChild = viewModel::openDetail,
            onOpenChat = { state.detail.session?.id?.let(viewModel::requestOpen) }
        )
    }
}

@Composable
private fun ManagementAction(res: Int, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(res), modifier = Modifier.fillMaxWidth())
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionManagementList(
    state: SessionManagementState,
    selection: ListSelectionState,
    onOpen: (ChatSessionEntity) -> Unit,
    onActions: (ChatSessionEntity) -> Unit,
    onHit: (String) -> Unit
) {
    var collapsed by remember { mutableStateOf(emptySet<String>()) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = if (selection.isActive) 96.dp else Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        if (state.filteredBuckets.isEmpty() && state.hits.isEmpty() && !state.searching) {
            item { Text(stringResource(R.string.session_mgmt_empty), modifier = Modifier.padding(Spacing.lg)) }
        }
        state.filteredBuckets.forEach { bucket ->
            item(key = "bucket:${bucket.key}") {
                TextButton(onClick = { collapsed = if (bucket.key in collapsed) collapsed - bucket.key else collapsed + bucket.key }) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.session_mgmt_bucket_count, bucket.name, bucket.sessions.size), style = MaterialTheme.typography.titleSmall)
                        Text(bucket.path, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (bucket.sourceLabel.isNotBlank()) Text(bucket.sourceLabel, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (bucket.hasInvalidWorkspaceIdentity) Text(stringResource(R.string.chat_workspace_identity_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(when {
                            bucket.isReadOnly -> R.string.session_mgmt_read_only
                            bucket.isCurrent -> R.string.session_mgmt_current_workspace
                            bucket.isAvailable -> R.string.session_mgmt_available
                            else -> R.string.session_mgmt_offline_local
                        }), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            if (bucket.key !in collapsed) {
                items(bucket.sessions, key = { "session:${it.id}" }) { session ->
                    Surface(shape = RoundedCornerShape(Radius.mdLarge), color = MaterialTheme.semanticColors.cardSurface,
                        modifier = Modifier.fillMaxWidth().combinedClickable(
                            onClick = { if (selection.isActive && !bucket.isReadOnly) selection.toggle(session.id) else onOpen(session) },
                            onLongClick = { onActions(session) }
                        )) {
                        Row(Modifier.padding(Spacing.md), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            if (selection.isActive && !bucket.isReadOnly) Checkbox(selection.isSelected(session.id), { selection.toggle(session.id) })
                            Column(Modifier.weight(1f)) {
                                Text(session.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(stringResource(R.string.session_mgmt_message_count, state.messageCounts[session.id] ?: 0),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                val childCount = state.childCounts[session.id] ?: 0
                                if (childCount > 0) Text(stringResource(R.string.session_mgmt_child_count, childCount), style = MaterialTheme.typography.bodySmall)
                                Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(session.updatedAt)),
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (session.isPinned) Text(stringResource(R.string.chat_pin_session), style = MaterialTheme.typography.labelSmall)
                                if (session.id in state.protectedIds) Text(stringResource(R.string.session_mgmt_protected),
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                            IconButton(onClick = { onActions(session) }) { Icon(FeatherIcons.MoreHorizontal, stringResource(R.string.session_mgmt_actions)) }
                        }
                    }
                }
            }
        }
        if (state.query.isNotBlank()) {
            item(key = "search-heading") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(stringResource(R.string.session_mgmt_message_hits), style = MaterialTheme.typography.titleSmall)
                    if (state.searching) CircularProgressIndicator(Modifier.size(Spacing.lg))
                }
            }
            items(state.hits, key = { "hit:${it.messageId}" }) { hit ->
                Surface(onClick = { onHit(hit.sessionId) }, shape = RoundedCornerShape(Radius.mdLarge), color = MaterialTheme.semanticColors.cardSurface) {
                    Column(Modifier.fillMaxWidth().padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        Text(hit.sessionTitle, fontWeight = FontWeight.Medium)
                        Text(hit.workspacePath, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(hit.snippet, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (state.searchLimited) item { Text(stringResource(R.string.session_mgmt_search_limited), style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManagedSessionDetailSheet(
    detail: SessionDetailState,
    bucket: WorkspaceBucket?,
    isProtected: Boolean,
    onDismiss: () -> Unit,
    onLoadMore: () -> Unit,
    onOpenChild: (String) -> Unit,
    onOpenChat: () -> Unit
) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().heightIn(max = 720.dp).padding(horizontal = Spacing.lg).imePadding(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(detail.session?.title.orEmpty(), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(FeatherIcons.X, stringResource(R.string.common_close)) }
            }
            Text(detail.session?.workspacePath.orEmpty(), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.session_mgmt_detail_read_only), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (isProtected) Text(stringResource(R.string.session_mgmt_protected), color = MaterialTheme.colorScheme.error)
            if (detail.session?.hasInvalidWorkspaceIdentity == true) Text(stringResource(R.string.chat_workspace_identity_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            if (bucket?.canOpen == true && detail.session?.parentId == null) TextButton(onClick = onOpenChat) { Text(stringResource(R.string.session_mgmt_open_chat)) }
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                contentPadding = PaddingValues(bottom = Spacing.lg)) {
                items(detail.children, key = { "child:${it.id}" }) { child ->
                    TextButton(onClick = { onOpenChild(child.id) }) { Text(stringResource(R.string.session_mgmt_child_session, child.title)) }
                }
                items(detail.messages, key = { "message:${it.id}" }) { message -> ManagedMessageCard(message) }
                if (detail.loading) item { CircularProgressIndicator(Modifier.padding(Spacing.md)) }
                if (detail.error) item { Text(stringResource(R.string.session_mgmt_detail_failed), color = MaterialTheme.colorScheme.error) }
                if (detail.hasMore && !detail.loading) item {
                    Button(onClick = onLoadMore) { Text(stringResource(if (detail.error) R.string.common_retry else R.string.session_mgmt_load_more)) }
                }
                if (detail.messages.isEmpty() && !detail.loading && !detail.hasMore) item { Text(stringResource(R.string.session_mgmt_no_messages)) }
            }
        }
    }
}

@Composable
private fun ManagedMessageCard(message: ManagedMessage) {
    Surface(shape = RoundedCornerShape(Radius.mdLarge), color = MaterialTheme.semanticColors.cardSurface) {
        Column(Modifier.fillMaxWidth().padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Text(stringResource(when (message.role) {
                "USER" -> R.string.session_mgmt_role_user
                "TOOL" -> R.string.session_mgmt_role_tool
                else -> R.string.session_mgmt_role_assistant
            }), style = MaterialTheme.typography.labelLarge,
                color = if (message.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    message.thinking?.let {
                        Text(stringResource(R.string.session_mgmt_thinking), style = MaterialTheme.typography.labelSmall)
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    message.toolName?.let { Text(it, fontWeight = FontWeight.Medium) }
                    message.toolArgs?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (message.content.isNotEmpty()) Text(message.content, style = MaterialTheme.typography.bodyMedium)
                    message.toolCalls?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
            if (message.hasAttachments) Text(stringResource(R.string.session_mgmt_attachment_not_loaded),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun SessionManagementError.messageRes(): Int = when (this) {
    SessionManagementError.DATA -> R.string.session_mgmt_data_failed
    SessionManagementError.SEARCH -> R.string.session_mgmt_search_failed
    SessionManagementError.OPERATION -> R.string.session_mgmt_operation_failed
    SessionManagementError.TARGET_CHANGED -> R.string.session_mgmt_target_changed
    SessionManagementError.PROTECTED -> R.string.session_mgmt_protected
    SessionManagementError.INVALID_SELECTION -> R.string.session_mgmt_invalid_selection
    SessionManagementError.NOT_FOUND -> R.string.session_mgmt_not_found
    SessionManagementError.ROOT_REQUIRED -> R.string.session_mgmt_root_required
    SessionManagementError.STORAGE -> R.string.session_mgmt_storage_failed
    SessionManagementError.CLEANUP_PENDING -> R.string.session_mgmt_cleanup_pending
}
