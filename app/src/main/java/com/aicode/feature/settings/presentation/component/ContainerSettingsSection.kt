package com.aicode.feature.settings.presentation.component

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.aicode.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.Surface
import com.aicode.core.ui.AppSwitch
import com.aicode.core.ui.SegmentedTabs
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import com.aicode.core.ui.AppTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.ui.containerOsLogo
import com.aicode.core.ui.SwipeToDeleteRow
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import com.aicode.feature.agent.domain.container.chroot.ChrootHostDirectories
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.agent.presentation.runtime.ExecutionBackendSwitchCoordinator.Choices as BackendChoices
import com.aicode.feature.agent.presentation.runtime.ExecutionBackendSwitchCoordinator.Request as BackendSwitchRequest
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.DEFAULT_REMOTE_WORKSPACE_ROOT
import com.aicode.feature.settings.presentation.ContainerResetUiState
import com.aicode.feature.settings.presentation.ContainerProfileAdditionUiState
import com.aicode.feature.settings.presentation.immutableContainerProfile
import com.aicode.feature.settings.presentation.newContainerProfile
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.settings.presentation.ChrootInstanceAction
import com.aicode.feature.settings.presentation.ChrootSettingsUiState
import com.aicode.feature.settings.presentation.chrootRemovalAction
import com.aicode.feature.settings.presentation.isAvailable
import com.aicode.feature.agent.domain.container.runtime.ChrootVitals
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorization
import com.aicode.feature.settings.data.repository.DownloadedImageRecord
import com.aicode.feature.workspace.domain.model.RemoteConnection
import com.aicode.feature.workspace.domain.model.RemoteProtocol
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Edit3
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.Plus
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Server
import compose.icons.feathericons.Trash2
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExecutionBackendSelector(
    choices: BackendChoices,
    error: Int?,
    onSelect: (BackendSwitchRequest) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<BackendSwitchRequest?>(null) }
    val active = choices.active?.backend
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm)) {
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
            AppTextField(
                value = active?.displayName ?: stringResource(R.string.execution_backend_unavailable),
                onValueChange = {},
                readOnly = true,
                label = stringResource(R.string.execution_backend_label),
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).testTag("execution-backend-selector")
            )
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                choices.targets.forEach { request ->
                    val backend = request.target.backend
                    DropdownMenuItem(
                        text = { Text(backend.displayName) },
                        modifier = Modifier.testTag("execution-backend-${backend.id}"),
                        onClick = { expanded = false; if (choices.active !== request.target) pending = request }
                    )
                }
            }
        }
        if (active != null && !active.id.startsWith("builtin:")) {
            Text(
                stringResource(if (active.capabilities.isRemoteEnvironment) R.string.execution_backend_plugin_remote else R.string.execution_backend_plugin_local),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(stringResource(R.string.execution_backend_runtime_local), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
    pending?.let { request ->
        val current = request in choices.targets
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.execution_backend_label)) },
            text = { Text(stringResource(if (current) R.string.execution_backend_switch_confirm else R.string.execution_backend_changed, request.target.backend.displayName)) },
            confirmButton = { TextButton(enabled = current, onClick = { pending = null; onSelect(request) }) { Text(stringResource(R.string.common_switch)) } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
}

private data class PendingContainerSwitch(
    val profile: ContainerProfile,
    val activeProfileId: String,
    val backend: BackendSwitchRequest?
) {
    val returningToChroot = profile.isChroot && profile.id == activeProfileId
}

private fun BackendChoices.localRequestFor(profile: ContainerProfile): BackendSwitchRequest? = targets.singleOrNull { request ->
    val publication = request.target
    val snapshot = publication.owner as? ContainerProfileSnapshot ?: return@singleOrNull false
    request.source.publication === active && request.allowed &&
        publication.backend.id == ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID &&
        WorkspaceRef(publication.backend.instanceId, "/").profileId == profile.id &&
        snapshot.selectedProfileId == profile.id && snapshot.activeProfile == profile &&
        snapshot.selectionRevision == request.profileRevision && snapshot.configurationRevision == request.configurationRevision
}

/**
 * 容器镜像二级页：所有容器（含内置 Alpine）统一管理——列表单选切换、编辑、重置、左滑删除；
 * 删光后空态可一键恢复内置 Alpine。内置 Alpine 首次启动自动写入列表，不享受特殊待遇。
 *
 * 选中某个 profile 时按其 [ContainerProfile.mode] 同步切全局执行模式——本地镜像走 PRoot 容器，
 * 远程 SSH 镜像走 SSH exec/SFTP。
 */
@Composable
internal fun ContainerSection(
    profiles: List<ContainerProfile>,
    activeProfileId: String,
    defaultContainerId: String = ContainerProfile.BUILTIN_ID,
    osMap: Map<String, String> = emptyMap(),
    showAddSheetExternal: Boolean = false,
    onDismissAddSheet: () -> Unit = {},
    onSelect: (String) -> Unit,
    onSaveCustom: (ContainerProfile, Boolean, RootAccessState) -> Unit,
    onEditCustom: (ContainerProfile, Boolean) -> Unit,
    onDeleteProfile: (ContainerProfile) -> Unit,
    onSwitchConfirmed: () -> Unit = {},
    onResetProfile: (ContainerProfile) -> Unit = {},
    /** 非 null 说明正在重置，界面弹不可取消的进度框直到删完。 */
    resetState: ContainerResetUiState? = null,
    onRestoreBuiltin: () -> Unit = {},
    remoteConnections: List<RemoteConnection> = emptyList(),
    downloadedImages: List<DownloadedImageRecord> = emptyList(),
    chrootUiState: ChrootSettingsUiState = ChrootSettingsUiState(),
    onChrootInstanceAction: (String, ChrootInstanceAction) -> Unit = { _, _ -> },
    onChrootAuthorization: (LocalRuntimeAuthorization) -> Unit = {},
    onChrootConfirm: () -> Unit = {},
    onChrootRestore: (String) -> Unit = {},
    onChrootTransfer: (Uri, CharArray) -> Unit = { _, _ -> },
    onChrootCancelTransfer: () -> Unit = {},
    observeChroot: ((ContainerProfile) -> kotlinx.coroutines.flow.Flow<ChrootVitals>)? = null,
    onChrootCancel: () -> Unit = {},
    onChrootClearError: () -> Unit = {},
    onCancelAddition: () -> Unit = {},
    onClearAdditionResult: () -> Unit = {},
    /** 长按拖拽排序落库（顺序即列表存储顺序）。 */
    onReorder: (fromIndex: Int, toIndex: Int) -> Unit = { _, _ -> },
    backendChoices: BackendChoices = BackendChoices(),
    backendError: Int? = null,
    onSelectBackend: (BackendSwitchRequest) -> Unit = {}
) {
    val context = LocalContext.current
    val activeBackend = backendChoices.active?.backend
    // 长按拖拽排序的触感反馈（与「供应商」页一致：进入拖拽与松手各一次）
    val hapticFeedback = LocalHapticFeedback.current
    var showAddSheetInternal by remember { mutableStateOf(false) }
    val showAddSheet = showAddSheetInternal || showAddSheetExternal
    var editingProfile by remember { mutableStateOf<ContainerProfile?>(null) }
    var deletingProfile by remember { mutableStateOf<ContainerProfile?>(null) }
    var pendingSwitch by remember { mutableStateOf<PendingContainerSwitch?>(null) }
    var pendingReset by remember { mutableStateOf<ContainerProfile?>(null) }

    Column(Modifier.fillMaxSize()) {
        ExecutionBackendSelector(backendChoices, backendError, onSelectBackend)
        ContainerAdditionFeedback(chrootUiState.addition, onCancelAddition, onClearAdditionResult)
        ChrootRestoreButton(chrootUiState, onChrootRestore)
        if (profiles.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(Spacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = stringResource(R.string.container_empty),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.container_empty_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.xs, bottom = Spacing.lg)
                )
                Button(onClick = onRestoreBuiltin, enabled = chrootUiState.workingProfileId == null) {
                    Text(stringResource(R.string.container_restore_builtin))
                }
            }
        } else {
            // 与「供应商」页一致：一行一张独立圆角卡片（8dp 间距），长按行内容拖拽排序
            val listState = rememberLazyListState()
            val reorderableState = rememberReorderableLazyListState(listState) { from, to ->
                if (chrootUiState.workingProfileId == null) onReorder(from.index, to.index)
            }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.xl),
                contentPadding = PaddingValues(top = Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                itemsIndexed(
                    items = profiles,
                    key = { _, profile -> profile.id }
                ) { _, profile ->
                    ReorderableItem(
                        state = reorderableState,
                        key = profile.id
                    ) { isDragging ->
                        val dragScale by animateFloatAsState(
                            targetValue = if (isDragging) 0.95f else 1f,
                            animationSpec = tween(durationMillis = if (isDragging) 120 else 220),
                            label = "containerDragScale"
                        )
                        val dragElevation by animateDpAsState(
                            targetValue = if (isDragging) 8.dp else 0.dp,
                            animationSpec = tween(durationMillis = if (isDragging) 120 else 220),
                            label = "containerDragElevation"
                        )
                        val chrootState = chrootUiState.states[profile.id]
                        val removalAction = chrootRemovalAction(chrootState)
                        Surface(
                            shape = RoundedCornerShape(Radius.lg),
                            color = MaterialTheme.semanticColors.cardSurface,
                            shadowElevation = dragElevation,
                            modifier = Modifier
                                .fillMaxWidth()
                                .zIndex(if (isDragging) 1f else 0f)
                                .graphicsLayer {
                                    scaleX = dragScale
                                    scaleY = dragScale
                                }
                        ) {
                            ContainerRow(
                                profile = profile,
                                active = profile.id == activeProfileId && (activeBackend == null || activeBackend.id.startsWith("builtin:")),
                                defaultContainerId = defaultContainerId,
                                osId = osMap[profile.id],
                                subtitle = if (profile.isChroot) context.getString(chrootStatusResource(
                                    chrootState,
                                    chrootUiState.workingAction.takeIf { chrootUiState.workingProfileId == profile.id }
                                )) else profileSubtitle(context, profile, remoteConnections),
                                deleteEnabled = chrootUiState.workingProfileId == null && (!profile.isChroot ||
                                    removalAction.isAvailable(profile, chrootState, chrootUiState.rootState)),
                                onSelect = {
                                    if (chrootUiState.workingProfileId == null &&
                                        (profile.id != activeProfileId || activeBackend?.id?.startsWith("builtin:") == false)) {
                                        val backend = if (profile.isChroot && profile.id == activeProfileId)
                                            backendChoices.localRequestFor(profile) else null
                                        pendingSwitch = PendingContainerSwitch(profile, activeProfileId, backend)
                                    }
                                },
                                onEdit = { if (chrootUiState.workingProfileId == null) editingProfile = profile },
                                onDelete = {
                                    if (profile.isChroot) onChrootInstanceAction(profile.id, removalAction)
                                    else deletingProfile = profile
                                },
                                dragModifier = Modifier.longPressDraggableHandle(
                                    onDragStarted = {
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                    },
                                    onDragStopped = {
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    }
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddSheet) {
        ProfileEditSheet(
            initial = null,
            defaultContainerId = defaultContainerId,
            remoteConnections = remoteConnections,
            downloadedImages = downloadedImages,
            chrootUiState = chrootUiState,
            onDismiss = {
                showAddSheetInternal = false
                onDismissAddSheet()
            },
            onConfirm = { profile, setDefault, rootAtConsent ->
                val final = if (profile.mode == ExecutionMode.REMOTE_SSH) {
                    profile.copy(name = profile.name.ifBlank { context.getString(R.string.container_remote_ssh) })
                } else {
                    profile.copy(name = profile.name.ifBlank { context.getString(R.string.container_custom_image) })
                }
                onSaveCustom(final, setDefault, rootAtConsent)
                showAddSheetInternal = false
                onDismissAddSheet()
            }
        )
    }

    editingProfile?.let { selected -> profiles.firstOrNull { it.id == selected.id } }?.let { editing ->
        key(editing) {
            ProfileEditSheet(
                initial = editing,
                defaultContainerId = defaultContainerId,
                remoteConnections = remoteConnections,
                chrootUiState = chrootUiState,
                onChrootInstanceAction = onChrootInstanceAction,
                onChrootAuthorization = onChrootAuthorization,
                observeChroot = observeChroot,
                onDismiss = { editingProfile = null },
                onReset = { pendingReset = editing },
                onConfirm = { profile, setDefault, _ ->
                    onEditCustom(profile.copy(id = editing.id), setDefault)
                    editingProfile = null
                }
            )
        }
    }

    ChrootSettingsDialogs(chrootUiState, onChrootConfirm, onChrootCancel, onChrootClearError, onChrootTransfer, onChrootCancelTransfer)

    deletingProfile?.let { deleting ->
        AlertDialog(
            onDismissRequest = { deletingProfile = null },
            title = { Text(stringResource(R.string.container_delete_config)) },
            text = { Text(stringResource(R.string.container_delete_confirm, deleting.name, deleteHint(context, deleting))) },
            confirmButton = {
                TextButton(onClick = {
                    deleteImageCopy(deleting)
                    onDeleteProfile(deleting)
                    deletingProfile = null
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = { TextButton(onClick = { deletingProfile = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    pendingSwitch?.let { pending ->
        val target = pending.profile
        val current = profiles.any { it == target } && chrootUiState.workingProfileId == null &&
            chrootUiState.addition?.inProgress != true && pending.activeProfileId == activeProfileId &&
            (!pending.returningToChroot || (pending.backend != null && pending.backend == backendChoices.localRequestFor(target)))
        AlertDialog(
            onDismissRequest = { pendingSwitch = null },
            title = { Text(stringResource(R.string.container_switch_image)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(stringResource(R.string.container_switch_confirm, target.name))
                    if (target.isChroot) {
                        Text(stringResource(R.string.container_chroot_selection_notice))
                        ChrootHostDirectorySummary(target.chrootHostDirectories, target.shareHostRoot)
                    }
                    if (!current) Text(stringResource(if (pending.returningToChroot) R.string.execution_backend_changed
                        else R.string.container_chroot_summary_stale), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(enabled = current, onClick = {
                    if (pending.returningToChroot) {
                        pending.backend?.let(onSelectBackend)
                    } else {
                        onSwitchConfirmed()
                        onSelect(target.id)
                    }
                    pendingSwitch = null
                }) { Text(stringResource(R.string.common_switch)) }
            },
            dismissButton = { TextButton(onClick = { pendingSwitch = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    pendingReset?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingReset = null },
            title = { Text(stringResource(R.string.container_reset_title)) },
            text = { Text(stringResource(R.string.container_reset_confirm, target.name)) },
            confirmButton = {
                TextButton(onClick = {
                    onResetProfile(target)
                    pendingReset = null
                    if (editingProfile?.id == target.id) editingProfile = null
                }) { Text(stringResource(R.string.container_reset)) }
            },
            dismissButton = { TextButton(onClick = { pendingReset = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    // 大容器删一遍要几十秒：删完前用不可取消的进度框占住界面，避免用户以为卡住或重复点。
    resetState?.let { state ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.container_resetting_title)) },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(Spacing.md))
                    Text(stringResource(R.string.container_resetting_message, state.name, state.deleted))
                }
            },
            confirmButton = {}
        )
    }
}

internal fun containerProfileSubmitLabel(
    isNew: Boolean,
    isChroot: Boolean,
    importing: Boolean = false,
    download: Boolean = false
): Int = when {
    importing -> R.string.container_importing
    !isNew -> R.string.common_save
    isChroot -> R.string.container_chroot_add_and_create
    download -> R.string.container_download_import
    else -> R.string.common_add
}

/** The add button is explicit consent to the disk write/Root create, not a source-use grant. */
@Composable
internal fun ContainerChrootAddNotice(root: RootAccessState) {
    Text(
        stringResource(R.string.container_chroot_add_create_notice),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (!root.enabled) {
        Text(
            stringResource(R.string.container_chroot_root_disabled),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
    ChrootPreflightButton(root)
}

/** Shared by Container and Downloads; results are state, not replayable creation events. */
@Composable
internal fun ContainerAdditionFeedback(
    state: ContainerProfileAdditionUiState?,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    if (state == null) return
    SettingsGroup {
        Column(Modifier.fillMaxWidth().padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            if (state.profileName.isNotBlank()) Text(state.profileName, style = MaterialTheme.typography.titleSmall)
            val message = when {
                state.inProgress && state.creatingInstance -> R.string.container_chroot_status_installing
                state.inProgress -> R.string.container_profile_adding
                state.completed && state.createsInstance -> R.string.container_chroot_add_create_success
                state.completed -> R.string.container_profile_added
                state.cancelled -> R.string.container_profile_add_cancelled
                else -> state.error ?: R.string.container_profile_add_failed
            }
            Text(stringResource(message), style = MaterialTheme.typography.bodySmall,
                color = if (state.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            if (state.saved && state.createsInstance && !state.completed && !state.inProgress &&
                state.error != R.string.container_chroot_status_unpublished) {
                Text(stringResource(R.string.container_chroot_add_create_failed), style = MaterialTheme.typography.bodySmall)
            }
            if (state.inProgress) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                TextButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
            }
        }
    }
}

/** 删除确认的补充说明：内置可恢复、自定义本地清 rootfs、远程 SSH 无额外说明。 */
private fun deleteHint(context: Context, profile: ContainerProfile): String = when {
    profile.isBuiltin -> context.getString(R.string.container_builtin_restorable)
    profile.mode == ExecutionMode.REMOTE_SSH -> ""
    else -> context.getString(R.string.container_rootfs_will_be_cleared)
}

/**
 * 单个容器行：卡片内白底行，左侧图标方块 + 名称（内置带徽章）/副标题，右侧编辑按钮，左滑删除。
 * 行主体点击切换镜像（未选中时弹确认）；选中的容器以名称变主题色表示（不再额外放勾选图标）。
 * [dragModifier] 由列表侧提供（长按拖动排序的手柄），只挂在左侧信息区，避免与左滑删除抢手势。
 */
@Composable
private fun ContainerRow(
    profile: ContainerProfile,
    active: Boolean,
    defaultContainerId: String = ContainerProfile.BUILTIN_ID,
    osId: String?,
    subtitle: String,
    deleteEnabled: Boolean = true,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    dragModifier: Modifier = Modifier
) {
    val light = settingsLightMode()
    val sortDescription = stringResource(R.string.container_sort_long_press)

    SwipeToDeleteRow(
        onDelete = onDelete,
        deleteEnabled = deleteEnabled,
        onClick = onSelect
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = 12.dp)
                // 去掉勾选图标后，选中状态靠语义属性保留给读屏
                .semantics { selected = active },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .then(dragModifier)
                    .semantics { contentDescription = sortDescription },
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 左侧图标方块
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .background(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(8.dp)
                        )
                ) {
                    val osIcon = containerOsLogo(osId)
                    if (osIcon != null) {
                        Icon(
                            painter = osIcon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(22.dp)
                                .align(Alignment.Center)
                        )
                    } else {
                        Icon(
                            imageVector = if (profile.mode == ExecutionMode.REMOTE_SSH) FeatherIcons.Server else FeatherIcons.HardDrive,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(22.dp)
                                .align(Alignment.Center)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(Spacing.md))

                // 中间：名称（内置徽章）+ 副标题
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = profile.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Normal,
                            // 选中态：名称变主题色（替代原先行尾的勾选图标）
                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (profile.isBuiltin) {
                            Spacer(modifier = Modifier.width(Spacing.xs))
                            SourceBadge(
                                text = stringResource(R.string.container_builtin_badge),
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else if (profile.isChroot) {
                            Spacer(modifier = Modifier.width(Spacing.xs))
                            SourceBadge(
                                text = stringResource(R.string.container_runtime_chroot),
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        } else if (profile.mode == ExecutionMode.REMOTE_SSH) {
                            Spacer(modifier = Modifier.width(Spacing.xs))
                            SourceBadge(
                                text = stringResource(R.string.container_ssh_badge),
                                color = MaterialTheme.colorScheme.secondary
                            )
                        } else {
                            Spacer(modifier = Modifier.width(Spacing.xs))
                            SourceBadge(
                                text = stringResource(R.string.container_custom_badge),
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        if (profile.id == defaultContainerId) {
                            Spacer(modifier = Modifier.width(Spacing.xs))
                            SourceBadge(
                                text = stringResource(R.string.container_default_badge),
                                color = MaterialTheme.semanticColors.warning
                            )
                        }
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }

            // 编辑入口（所有容器）：行尾铅笔，点击进入编辑弹窗（行主体点击是切换）
            IconButton(onClick = onEdit) {
                Icon(
                    imageVector = FeatherIcons.Edit3,
                    contentDescription = stringResource(R.string.common_edit),
                    tint = MaterialTheme.semanticColors.subtleText,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/** 来源徽章：主题色浅底胶囊小字，按来源类型传入不同颜色。 */
@Composable
private fun SourceBadge(text: String, color: Color) {
    Box(
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(Radius.pill))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color
        )
    }
}

/** 镜像列表项副标题：本地镜像（内置/自定义）统一显示生效 shell，不区分来源；远程 SSH 显示通道名。 */
private fun profileSubtitle(context: Context, profile: ContainerProfile, connections: List<RemoteConnection>): String {
    if (profile.mode == ExecutionMode.REMOTE_SSH) {
        val ssh = profile.rootfsSource as? RootfsSource.RemoteSsh
        val connName = ssh?.connectionId?.let { cid -> connections.firstOrNull { it.id == cid }?.name }
        return connName ?: context.getString(R.string.container_channel_deleted)
    }
    val shellDesc = profile.shellPath?.ifBlank { null } ?: "/bin/sh"
    return context.getString(R.string.container_shell_desc, shellDesc)
}

/**
 * 添加/编辑镜像的 ModalBottomSheet：顶部标签切换本地镜像 / 远程 SSH（仅添加时可选，编辑时锁定——
 * 模式创建后不可改，本地切远程会丢本地 rootfs，换模式只能新建）。
 * 本地镜像分支：名称、shell 路径、额外绑定、额外参数、选 tar.gz 文件。
 * 远程 SSH 分支：名称、下拉选工作区已配置的 SFTP 通道、远程工作区路径。
 * 编辑内置 Alpine 时镜像来源保持内置（可选导入新文件覆盖，导入后转为自定义容器）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileEditSheet(
    initial: ContainerProfile?,
    defaultContainerId: String = ContainerProfile.BUILTIN_ID,
    remoteConnections: List<RemoteConnection>,
    downloadedImages: List<DownloadedImageRecord> = emptyList(),
    chrootUiState: ChrootSettingsUiState = ChrootSettingsUiState(),
    onChrootInstanceAction: (String, ChrootInstanceAction) -> Unit = { _, _ -> },
    onChrootAuthorization: (LocalRuntimeAuthorization) -> Unit = {},
    observeChroot: ((ContainerProfile) -> kotlinx.coroutines.flow.Flow<ChrootVitals>)? = null,
    onDismiss: () -> Unit,
    onReset: (() -> Unit)? = null,
    onConfirm: (ContainerProfile, Boolean, RootAccessState) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val configuration = LocalConfiguration.current
    val screenHeight = configuration.screenHeightDp.dp
    val flingFix = rememberSheetFlingFix(sheetState)
    val localScrollState = rememberScrollState()
    val remoteScrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    var importJob by remember { mutableStateOf<Job?>(null) }
    var verifying by remember { mutableStateOf(false) }
    val hostDraft = remember { ChrootHostDirectoryDraft(initial?.chrootHostDirectories.orEmpty()) }
    var shareHostRoot by remember { mutableStateOf(initial?.shareHostRoot == true) }
    val dismiss = { importJob?.cancel(); hostDraft.pending?.let { hostDraft.finish(it) }; onDismiss() }
    val chrootState = initial?.takeIf { it.isChroot }?.let { chrootUiState.states[it.id] }
    val chrootEditable = initial?.isChroot != true || (chrootState != null && chrootState.journalHealthy &&
        !chrootState.recoveryRequired && !chrootState.removalPending && !chrootState.busy && chrootState.instance == initial.chrootInstance)
    val formAvailable = chrootEditable && chrootUiState.workingProfileId == null &&
        chrootUiState.confirmation == null && chrootUiState.addition?.inProgress != true
    fun formReady() = formAvailable && !importing && hostDraft.pending == null
    // SFTP 通道才适合 SSH exec（FTP/LOCAL 不走 sshj）
    val sshConnections = remoteConnections.filter { it.protocol == RemoteProtocol.SFTP }
    // 编辑内置 Alpine 时保持 Asset 来源（可选导入覆盖）
    val initialAsset = initial?.rootfsSource as? RootfsSource.Asset

    var mode by remember { mutableStateOf(initial?.mode ?: ExecutionMode.LOCAL_PROOT) }
    var runtime by remember { mutableStateOf(initial?.localRuntime ?: LocalContainerRuntime.PROOT) }
    var useBundledImage by remember { mutableStateOf(initial?.rootfsSource is RootfsSource.Asset) }
    var name by remember { mutableStateOf(initial?.name ?: "") }
    // 是否设为默认容器（仅本地镜像生效；默认容器是远程模式下本地 MCP 等服务的运行容器）
    var setAsDefault by remember { mutableStateOf(initial?.id == defaultContainerId) }
    // 本地镜像字段
    var shellPath by remember { mutableStateOf(initial?.shellPath ?: "/bin/sh") }
    val bindingsList = remember {
        mutableStateListOf<Pair<String, String>>().apply {
            addAll(initial?.extraBindings?.map { b ->
                val parts = b.split(":", limit = 2)
                if (parts.size == 2) parts[0] to parts[1] else b to ""
            } ?: emptyList())
        }
    }
    val argsList = remember {
        mutableStateListOf<String>().apply { addAll(initial?.extraArgs ?: emptyList()) }
    }
    val envList = remember {
        mutableStateListOf<Pair<String, String>>().apply {
            addAll(initial?.env?.toList() ?: emptyList())
        }
    }
    val initialUri = (initial?.rootfsSource as? RootfsSource.LocalFile)?.uri
    var pickedUri by remember { mutableStateOf(initialUri) }
    var pickedName by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val chrootForm = mode == ExecutionMode.LOCAL_PROOT && runtime == LocalContainerRuntime.CHROOT
    val directoryListValid = !chrootForm || remember(hostDraft.directories, context.applicationInfo.uid) {
        validHostDirectoryList(hostDraft.directories, context.applicationInfo.uid)
    }
    val validDirectories = directoryListValid && !(chrootForm && shareHostRoot)
    val consentVersion = remember(initial, formAvailable, chrootUiState.rootState.takeIf { chrootForm }) { Any() }
    val saveVersion = if (chrootForm) remember(consentVersion, name, shellPath, setAsDefault, pickedUri,
        useBundledImage, envList.toList(), hostDraft.directories, shareHostRoot) { Any() } else consentVersion
    val latestVersion by rememberUpdatedState(saveVersion)
    var submitError by remember(mode, runtime, hostDraft.directories) { mutableStateOf<String?>(null) }
    LaunchedEffect(pickedUri) {
        pickedName = pickedUri?.let { queryImageDisplayName(context, it) }
    }
    val pickLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && formReady() && mode == ExecutionMode.LOCAL_PROOT) {
            pickedUri = uri.toString()
            useBundledImage = false
        }
    }
    // 远程 SSH 字段
    val initialSsh = (initial?.rootfsSource as? RootfsSource.RemoteSsh)
    var selectedConnId by remember { mutableStateOf(initialSsh?.connectionId ?: sshConnections.firstOrNull()?.id ?: "") }
    var remotePath by remember { mutableStateOf(initialSsh?.remoteWorkspacePath ?: "") }
    var connExpanded by remember { mutableStateOf(false) }

    AdaptiveModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = { WindowInsets(0.dp) },
        dialogMaxWidth = 600.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = screenHeight * 0.85f)
                .imePadding()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 顶部：居中标题 + 右上角重置（编辑态）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(modifier = Modifier.size(36.dp))
                Text(
                    text = if (initial == null) stringResource(R.string.container_add_image) else stringResource(R.string.container_edit_image),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center
                )
                if (initial != null && !initial.isChroot && onReset != null) {
                    IconButton(
                        onClick = onReset,
                        enabled = !importing && chrootUiState.workingProfileId == null,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            FeatherIcons.RefreshCw,
                            contentDescription = stringResource(R.string.container_reset),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.size(36.dp))
                }
            }

            // 本地镜像 / 远程 SSH 切换：与侧边栏共用同一份滑块分段控件。
            // 仅添加时可选；编辑时锁定——模式一旦创建不可改（本地切远程会丢本地 rootfs），换模式只能新建。
            val modes = listOf(ExecutionMode.LOCAL_PROOT, ExecutionMode.REMOTE_SSH)
            SegmentedTabs(
                selected = modes.indexOf(mode).coerceAtLeast(0),
                labels = listOf(
                    stringResource(R.string.container_local_image),
                    stringResource(R.string.container_remote_ssh)
                ),
                onSelect = { if (formReady()) mode = modes[it] },
                enabled = initial == null && formReady()
            )

            // 中间可滚动表单区域：通过 weight(1f) 撑满剩余高度，杜绝左右 tab 切换时高度跳动
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(flingFix)
            ) {
                if (mode == ExecutionMode.LOCAL_PROOT) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(localScrollState),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ContainerField(
                            value = name,
                            onValueChange = { name = it },
                            label = stringResource(R.string.common_name)
                        )

                        ContainerRuntimePicker(
                            runtime = runtime,
                            locked = initial != null || !formReady(),
                            onChange = { if (formReady()) runtime = it }
                        )
                        if (initial?.isChroot == true) {
                            ChrootProfileSettings(initial, chrootUiState, onChrootInstanceAction, onChrootAuthorization,
                                actionsEnabled = !importing && hostDraft.pending == null, observeChroot = observeChroot)
                        }
                        if (runtime == LocalContainerRuntime.CHROOT) {
                            Text(
                                stringResource(R.string.container_chroot_limits),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (runtime == LocalContainerRuntime.CHROOT && initial == null) {
                            ContainerChrootAddNotice(chrootUiState.rootState)
                        }

                        ContainerField(
                            value = shellPath,
                            onValueChange = { shellPath = it },
                            label = stringResource(R.string.container_shell_path)
                        )

                        if (runtime == LocalContainerRuntime.CHROOT) {
                            if (initial?.shareHostRoot == true) {
                                ChrootHostRootEditor(
                                    checked = shareHostRoot,
                                    enabled = shareHostRoot && formAvailable && !importing && hostDraft.pending == null,
                                    onCheckedChange = { shareHostRoot = it }
                                )
                            }
                            key(consentVersion) {
                                ChrootHostDirectoryEditor(hostDraft, enabled = formAvailable && !importing,
                                    listValid = directoryListValid)
                            }
                        } else {
                            MountListEditor(
                                title = stringResource(R.string.container_extra_bindings),
                                items = bindingsList,
                                emptyText = stringResource(R.string.container_no_bindings),
                                addText = stringResource(R.string.container_add_binding)
                            )
                            StringListEditor(
                                title = stringResource(R.string.container_extra_proot_args),
                                items = argsList,
                                itemLabel = stringResource(R.string.container_arg_value),
                                itemHint = "-k",
                                emptyText = stringResource(R.string.container_no_args),
                                addText = stringResource(R.string.container_add_arg)
                            )
                        }

                        PairListEditor(
                            title = stringResource(R.string.container_env_vars),
                            items = envList,
                            keyLabel = stringResource(R.string.container_env_name),
                            keyHint = "MY_VAR",
                            valueLabel = stringResource(R.string.container_env_value),
                            valueHint = "value",
                            emptyText = stringResource(R.string.container_no_env_vars),
                            addText = stringResource(R.string.container_add_env_var)
                        )

                        // 内置镜像固定为内置来源，不支持导入覆盖，隐藏文件选择
                        if (initial?.rootfsSource !is RootfsSource.Asset && initial?.isChroot != true) {
                            Spacer(modifier = Modifier.size(Spacing.xs))
                            Surface(
                                enabled = formReady(),
                                onClick = { if (formReady()) pickLauncher.launch(arrayOf("*/*")) },
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        FeatherIcons.HardDrive,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = pickedName
                                            ?: if (pickedUri != null) stringResource(R.string.container_file_selected)
                                            else stringResource(R.string.container_select_image_file),
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        if (runtime == LocalContainerRuntime.CHROOT && initial == null) {
                            TextButton(onClick = { useBundledImage = true; pickedUri = null }, enabled = formReady()) {
                                Text(stringResource(R.string.container_chroot_use_bundled))
                            }
                            if (useBundledImage) {
                                Text(stringResource(R.string.container_chroot_bundled_selected))
                            }
                            if (downloadedImages.isNotEmpty()) {
                                SettingsGroupHeader(stringResource(R.string.container_chroot_downloaded_images))
                                SettingsGroup {
                                    downloadedImages.forEachIndexed { index, image ->
                                        if (index > 0) SettingsDivider()
                                        SettingsRow(
                                            title = Uri.parse(image.fileUri).lastPathSegment ?: image.entryId,
                                            enabled = formReady(),
                                            onClick = { pickedUri = image.fileUri; useBundledImage = false }
                                        )
                                    }
                                }
                            }
                        }

                        // 设为默认容器：远程工作区模式下本地 MCP 等服务的运行容器
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                    RoundedCornerShape(12.dp)
                                )
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.container_set_as_default),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = stringResource(R.string.container_default_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                            AppSwitch(
                                checked = setAsDefault,
                                onCheckedChange = { setAsDefault = it },
                                enabled = formReady()
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(remoteScrollState),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ContainerField(
                            value = name,
                            onValueChange = { name = it },
                            label = stringResource(R.string.common_name)
                        )

                        ExposedDropdownMenuBox(
                            expanded = connExpanded,
                            onExpandedChange = { connExpanded = !connExpanded }
                        ) {
                            val selectedName = sshConnections.firstOrNull { it.id == selectedConnId }?.name
                                ?: stringResource(R.string.container_select_ssh_channel)
                            ContainerField(
                                value = selectedName,
                                onValueChange = {},
                                readOnly = true,
                                label = stringResource(R.string.container_ssh_channel),
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = connExpanded) },
                                modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                            )
                            ExposedDropdownMenu(
                                expanded = connExpanded,
                                onDismissRequest = { connExpanded = false }
                            ) {
                                if (sshConnections.isEmpty()) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.container_no_sftp_channel)) },
                                        onClick = { connExpanded = false }
                                    )
                                } else {
                                    sshConnections.forEach { conn ->
                                        DropdownMenuItem(
                                            text = { Text("${conn.name} (${conn.host}:${conn.port})") },
                                            onClick = {
                                                selectedConnId = conn.id
                                                if (remotePath.isBlank()) {
                                                    remotePath = DEFAULT_REMOTE_WORKSPACE_ROOT
                                                }
                                                connExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        ContainerField(
                            value = remotePath,
                            onValueChange = { remotePath = it },
                            label = stringResource(R.string.container_remote_workspace_path),
                            placeholder = DEFAULT_REMOTE_WORKSPACE_ROOT
                        )
                    }
                }
            }

            submitError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Spacer(modifier = Modifier.size(Spacing.xs))
            Button(
                onClick = {
                    if (formReady() && validDirectories) {
                        // Freeze all fields and the Root generation BEFORE the asynchronous private copy.
                        val draft = buildContainerProfile(
                            initial = initial, mode = mode, runtime = runtime, useBundledImage = useBundledImage,
                            name = name, shellPath = shellPath,
                            bindings = bindingsList.filter { it.first.isNotBlank() && it.second.isNotBlank() }
                                .map { (local, container) -> "${local.trim()}:${container.trim()}" },
                            args = argsList.map { it.trim() }.filter { it.isNotEmpty() },
                            env = envList.map { it.first.trim() to it.second }.filter { it.first.isNotEmpty() }.toMap(),
                            pickedUri = pickedUri, selectedConnId = selectedConnId, remotePath = remotePath,
                            chrootHostDirectories = hostDraft.directories, hostDirectoryUid = context.applicationInfo.uid,
                            shareHostRoot = shareHostRoot
                        )
                        if (draft != null) {
                            val captured = if (initial == null) newContainerProfile(draft) else immutableContainerProfile(draft.copy(id = initial.id))
                            val directoryReview = hostDraft.freezeForSave(captured.chrootHostDirectories)
                            val selectedUri = pickedUri
                            val selectedDefault = setAsDefault && captured.mode == ExecutionMode.LOCAL_PROOT
                            val rootAtConsent = chrootUiState.rootState
                            importing = true
                            submitError = null
                            importJob = scope.launch {
                                if (captured.chrootHostDirectories.isNotEmpty()) {
                                    verifying = true
                                    val invalid = directoryReview.firstInaccessible(context)
                                    verifying = false
                                    if (invalid != null || latestVersion !== saveVersion) {
                                        submitError = if (invalid != null) context.getString(R.string.container_chroot_host_verify_failed, invalid.sourcePath)
                                            else context.getString(R.string.container_chroot_summary_stale)
                                        importing = false
                                        return@launch
                                    }
                                }
                                val finalUri = if (captured.mode != ExecutionMode.LOCAL_PROOT || selectedUri == initialUri) selectedUri
                                else selectedUri?.let { uri ->
                                    withContext(Dispatchers.IO) { copyImageToPrivate(context, uri, captured.id) }
                                        ?: selectedUri.takeIf { !captured.isChroot }
                                }
                                currentCoroutineContext().ensureActive()
                                val error = when {
                                    latestVersion !== saveVersion -> R.string.container_chroot_summary_stale
                                    captured.isChroot && selectedUri != null && finalUri == null -> R.string.container_chroot_import_failed
                                    captured.chrootHostDirectories.isEmpty() -> null
                                    else -> withContext(Dispatchers.IO) {
                                        val saving = currentCoroutineContext()[Job]
                                        directoryReview.persistIfCurrent(
                                            current = { saving?.isActive == true && latestVersion === saveVersion },
                                            verifyExisting = { ChrootHostDirectories.verify(context, it) },
                                            persistSelected = { ChrootHostDirectories.persistSelections(context, it) }
                                        )
                                    }
                                }
                                if (error != null || latestVersion !== saveVersion) {
                                    submitError = context.getString(error ?: R.string.container_chroot_summary_stale)
                                    importing = false
                                    return@launch
                                }
                                val final = if (captured.mode == ExecutionMode.LOCAL_PROOT && finalUri != null) {
                                    captured.copy(rootfsSource = RootfsSource.LocalFile(finalUri))
                                } else captured
                                // Keep importing=true until dismissed, even if a stale double click fires.
                                onConfirm(final, selectedDefault, rootAtConsent)
                            }
                        }
                    }
                },
                enabled = formReady() && validDirectories && canConfirm(
                    mode, pickedUri, initialAsset, selectedConnId, sshConnections,
                    useBundledImage && runtime == LocalContainerRuntime.CHROOT
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    stringResource(
                        if (verifying) R.string.container_chroot_host_verifying else containerProfileSubmitLabel(
                            isNew = initial == null,
                            isChroot = mode == ExecutionMode.LOCAL_PROOT && runtime == LocalContainerRuntime.CHROOT,
                            importing = importing
                        )
                    ),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
            }
        }
    }
}

@Composable
internal fun ContainerRuntimePicker(
    runtime: LocalContainerRuntime,
    locked: Boolean,
    onChange: (LocalContainerRuntime) -> Unit
) {
    SettingsGroup {
        Column(Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Text(stringResource(R.string.container_runtime_title), style = MaterialTheme.typography.titleSmall)
            SegmentedTabs(
                selected = if (runtime == LocalContainerRuntime.CHROOT) 1 else 0,
                labels = listOf(stringResource(R.string.container_runtime_proot), stringResource(R.string.container_runtime_chroot)),
                onSelect = { onChange(if (it == 1) LocalContainerRuntime.CHROOT else LocalContainerRuntime.PROOT) },
                enabled = !locked
            )
            Text(
                stringResource(R.string.container_runtime_locked),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 字符串列表编辑器：标题 + 逐项卡片（输入框 + 删除）+ 底部「添加」按钮，样式对齐 MCP 弹窗的参数编辑。 */
@Composable
private fun StringListEditor(
    title: String,
    items: SnapshotStateList<String>,
    itemLabel: String,
    itemHint: String?,
    emptyText: String,
    addText: String
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface
    )
    if (items.isEmpty()) {
        Text(
            text = emptyText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    } else {
        items.forEachIndexed { index, value ->
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ContainerField(
                        value = value,
                        onValueChange = { items[index] = it },
                        label = itemLabel,
                        placeholder = itemHint,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        IconButton(
                            onClick = { items.removeAt(index) },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                FeatherIcons.Trash2,
                                contentDescription = stringResource(R.string.common_delete),
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
    Row {
        Surface(
            onClick = { items.add("") },
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    FeatherIcons.Plus,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = addText,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 挂载编辑器：每项卡片「本地目录 + 容器目录」两个输入框与删除按钮，保存时拼成 `本地:容器`。 */
@Composable
private fun MountListEditor(
    title: String,
    items: SnapshotStateList<Pair<String, String>>,
    emptyText: String,
    addText: String
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface
    )
    if (items.isEmpty()) {
        Text(
            text = emptyText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    } else {
        items.forEachIndexed { index, (local, container) ->
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ContainerField(
                        value = local,
                        onValueChange = { items[index] = it to container },
                        label = stringResource(R.string.container_mount_local),
                        placeholder = "/sdcard",
                    )
                    ContainerField(
                        value = container,
                        onValueChange = { items[index] = local to it },
                        label = stringResource(R.string.container_mount_container),
                        placeholder = "/mnt/sdcard",
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        IconButton(
                            onClick = { items.removeAt(index) },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                FeatherIcons.Trash2,
                                contentDescription = stringResource(R.string.common_delete),
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
    Row {
        Surface(
            onClick = { items.add("" to "") },
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    FeatherIcons.Plus,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = addText,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 键值对列表编辑器：每项卡片含「变量名 + 变量值」与删除按钮，样式对齐 MCP 弹窗的环境变量编辑。 */
@Composable
private fun PairListEditor(
    title: String,
    items: SnapshotStateList<Pair<String, String>>,
    keyLabel: String,
    keyHint: String?,
    valueLabel: String,
    valueHint: String?,
    emptyText: String,
    addText: String
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface
    )
    if (items.isEmpty()) {
        Text(
            text = emptyText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    } else {
        items.forEachIndexed { index, (k, v) ->
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ContainerField(
                        value = k,
                        onValueChange = { items[index] = it to v },
                        label = keyLabel,
                        placeholder = keyHint,
                    )
                    ContainerField(
                        value = v,
                        onValueChange = { items[index] = k to it },
                        label = valueLabel,
                        placeholder = valueHint,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        IconButton(
                            onClick = { items.removeAt(index) },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                FeatherIcons.Trash2,
                                contentDescription = stringResource(R.string.common_delete),
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
    Row {
        Surface(
            onClick = { items.add("" to "") },
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    FeatherIcons.Plus,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = addText,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 据表单状态构造 ContainerProfile；校验不通过返回 null（按钮已 disabled，此处再兜底）。
 * 本地镜像：选了文件 → 导入的自定义容器（isBuiltin=false）；未选文件且原为内置 → 保持内置 Asset 来源（isBuiltin=true）。
 */
internal fun buildContainerProfile(
    initial: ContainerProfile?,
    mode: ExecutionMode,
    runtime: LocalContainerRuntime,
    useBundledImage: Boolean,
    name: String,
    shellPath: String,
    bindings: List<String>,
    args: List<String>,
    env: Map<String, String>,
    pickedUri: String?,
    selectedConnId: String,
    remotePath: String,
    chrootHostDirectories: List<ChrootHostDirectory>? = null,
    hostDirectoryUid: Int? = null,
    shareHostRoot: Boolean = initial?.shareHostRoot == true
): ContainerProfile? {
    if (initial != null && (initial.mode != mode || initial.localRuntime != runtime)) return null
    if (mode == ExecutionMode.LOCAL_PROOT && runtime == LocalContainerRuntime.CHROOT && shareHostRoot) return null
    return when (mode) {
        ExecutionMode.LOCAL_PROOT -> {
            val assetSource = initial?.rootfsSource as? RootfsSource.Asset
                ?: RootfsSource.Asset("alpine-rootfs.bin").takeIf { useBundledImage && runtime == LocalContainerRuntime.CHROOT }
            val rootfsSource = if (pickedUri != null) RootfsSource.LocalFile(pickedUri) else assetSource ?: return null
            if (initial?.isChroot == true && rootfsSource != initial.rootfsSource) return null
            val directories = if (runtime == LocalContainerRuntime.CHROOT) {
                val entries = chrootHostDirectories ?: initial?.chrootHostDirectories.orEmpty()
                val copy = java.util.Collections.unmodifiableList(entries.toList())
                if (chrootHostDirectories != null && copy.isNotEmpty() &&
                    (hostDirectoryUid == null || !validHostDirectoryList(copy, hostDirectoryUid))) return null
                copy
            } else emptyList()
            ContainerProfile(
                id = "", // 由调用方覆写
                name = name,
                rootfsSource = rootfsSource,
                shellPath = shellPath.ifBlank { null },
                extraBindings = if (runtime == LocalContainerRuntime.CHROOT) emptyList() else bindings,
                extraArgs = when {
                    runtime == LocalContainerRuntime.CHROOT -> emptyList()
                    args.isEmpty() && rootfsSource is RootfsSource.LocalFile -> ContainerProfile.DEFAULT_PROOT_ARGS
                    else -> args
                },
                env = env,
                isBuiltin = runtime == LocalContainerRuntime.PROOT && rootfsSource is RootfsSource.Asset,
                mode = ExecutionMode.LOCAL_PROOT,
                createdAt = initial?.createdAt ?: 0,
                localRuntime = runtime,
                chrootInstance = initial?.chrootInstance,
                chrootHostDirectories = directories
            )
        }

        ExecutionMode.REMOTE_SSH -> {
            if (selectedConnId.isBlank()) return null
            ContainerProfile(
                id = "", // 由调用方覆写
                name = name,
                rootfsSource = RootfsSource.RemoteSsh(selectedConnId, remotePath),
                shellPath = null,
                isBuiltin = false,
                mode = ExecutionMode.REMOTE_SSH
            )
        }
    }
}

/** 保存按钮可用条件：本地镜像需选了文件（编辑内置时保持内置也可保存），远程 SSH 需选了通道。 */
private fun canConfirm(
    mode: ExecutionMode,
    pickedUri: String?,
    initialAsset: RootfsSource.Asset?,
    selectedConnId: String,
    sshConnections: List<RemoteConnection>,
    useBundledImage: Boolean = false
): Boolean = when (mode) {
    ExecutionMode.LOCAL_PROOT -> pickedUri != null || initialAsset != null || useBundledImage
    ExecutionMode.REMOTE_SSH -> sshConnections.isNotEmpty() && selectedConnId.isNotBlank()
}

/**
 * 把所选镜像文件复制一份到 App 私有目录（rootfs_images/）保存副本，返回副本 file uri；
 * 已是 file uri（私有副本或历史数据）时不复制直接返回原值；复制失败返回 null（调用方回退原 uri）。
 */
private fun copyImageToPrivate(context: Context, uriString: String, profileId: String?): String? {
    if (uriString.startsWith("file://")) return uriString
    val uri = Uri.parse(uriString)
    return runCatching {
        val ext = uri.lastPathSegment?.substringAfterLast('.', "")?.let { ".$it" } ?: ""
        val destDir = File(context.filesDir, "rootfs_images").apply { mkdirs() }
        val dest = File(destDir, "import_${profileId ?: System.currentTimeMillis()}$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        } ?: return null
        Uri.fromFile(dest).toString()
    }.getOrNull()
}

/**
 * 删除 profile 时清理其私有目录镜像副本（仅清理 rootfs_images/ 下的 file uri 副本）。
 * 跳过 `download_` 前缀的副本——那是「下载镜像」页下载的镜像文件，删除容器不应连带清掉，
 * 否则下载页记录还在但文件没了；手动导入的副本（import_*）照旧清理。
 */
private fun deleteImageCopy(profile: ContainerProfile) {
    if (profile.isChroot) return
    val src = profile.rootfsSource as? RootfsSource.LocalFile ?: return
    if (!src.uri.startsWith("file://")) return
    runCatching {
        val file = File(Uri.parse(src.uri).path ?: return)
        if (file.parentFile?.name == "rootfs_images" && !file.name.startsWith("download_")) file.delete()
    }
}

/** 查询所选镜像文件的显示名：content uri 用 OpenableColumns，file uri 回退路径末段。 */
private fun queryImageDisplayName(context: Context, uriString: String): String? {
    val uri = Uri.parse(uriString)
    if (uri.scheme == "content") {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()
    }
    return uri.lastPathSegment
}

/**
 * 本文件统一的输入框样式：圆角 + 定制 colors + 全宽。
 * 历史上有 19 处整块复制，抽成此组件消除重复；需要 readOnly/placeholder/trailingIcon 的场景也走这里。
 */
/** 统一使用全局 AppTextField 组件。 */
@Composable
private fun ContainerField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    singleLine: Boolean = true,
    readOnly: Boolean = false,
    trailingIcon: (@Composable () -> Unit)? = null
) {
    AppTextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        placeholder = placeholder,
        singleLine = singleLine,
        readOnly = readOnly,
        trailingIcon = trailingIcon,
        modifier = modifier.fillMaxWidth()
    )
}
