package com.aicode.feature.settings.presentation.component

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.core.ui.AppTextField
import com.aicode.feature.agent.domain.container.runtime.ChrootVitals
import kotlinx.coroutines.flow.Flow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.container.chroot.ChrootCheck
import com.aicode.feature.agent.domain.container.chroot.ChrootComponent
import com.aicode.feature.agent.domain.container.chroot.ChrootPreflight
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorization
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeState
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.settings.presentation.ChrootConfirmation
import com.aicode.feature.settings.presentation.ChrootInstanceAction
import com.aicode.feature.settings.presentation.ChrootSettingsUiState
import com.aicode.feature.settings.presentation.isAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@StringRes
internal fun chrootStatusResource(state: LocalRuntimeState?, action: ChrootInstanceAction?): Int = when {
    action == ChrootInstanceAction.CREATE -> R.string.container_chroot_status_installing
    action == ChrootInstanceAction.REPAIR_JOURNAL -> R.string.container_chroot_status_repairing
    action == ChrootInstanceAction.STOP || action == ChrootInstanceAction.REMOVE ||
        action == ChrootInstanceAction.RECOVER_REMOVE -> R.string.container_chroot_status_cleanup
    state?.removalPending == true -> R.string.container_chroot_status_removal_pending
    state?.unpublishedInstall == true -> R.string.container_chroot_status_unpublished
    state == null || state.recoveryRequired || !state.journalHealthy -> R.string.container_chroot_status_unknown
    state.busy -> R.string.container_chroot_status_busy
    state.instance == null -> R.string.container_chroot_status_not_installed
    state.activeLaunches > 0 -> R.string.container_chroot_status_active
    // Legacy resource ID now means installed/ready; an owner count is not a permission gate.
    else -> R.string.container_chroot_status_unauthorized
}

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun ChrootProfileSettings(
    profile: ContainerProfile,
    uiState: ChrootSettingsUiState,
    onInstanceAction: (String, ChrootInstanceAction) -> Unit,
    onAuthorization: (LocalRuntimeAuthorization) -> Unit,
    actionsEnabled: Boolean = true,
    observeChroot: ((ContainerProfile) -> Flow<ChrootVitals>)? = null
) {
    val state = uiState.states[profile.id]
    val action = uiState.workingAction.takeIf { uiState.workingProfileId == profile.id }
    fun available(action: ChrootInstanceAction) = actionsEnabled && uiState.workingProfileId == null &&
        action.isAvailable(profile, state, uiState.rootState)
    val rootAvailable = uiState.rootState.enabled && state?.rootEnabled == true
    SettingsGroup {
        SettingsRow(
            title = stringResource(R.string.container_runtime_chroot),
            subtitle = stringResource(chrootStatusResource(state, action)),
            trailing = {
                if (uiState.workingProfileId == profile.id) CircularProgressIndicator()
            }
        )
        if (!rootAvailable) {
            SettingsDivider()
            SettingsRow(title = stringResource(R.string.container_chroot_root_disabled))
        }
        if (state?.removalPending == true) {
            SettingsDivider()
            SettingsRow(title = stringResource(R.string.container_chroot_removal_pending))
        }
        if (state?.instance != null && observeChroot != null) {
            val stream = remember(profile, observeChroot) { observeChroot(profile) }
            val sample by stream.collectAsStateWithLifecycle(initialValue = ChrootVitals())
            val context = LocalContext.current
            SettingsDivider()
            SettingsRow(title = stringResource(R.string.chroot_metrics, state.activeLaunches, state.authorizedOwners, sample.unknownCount),
                subtitle = listOfNotNull(
                    if (state.activeLaunches == 0) null else stringResource(R.string.chroot_sample,
                        sample.cpuPercent?.let { "%.1f%%".format(it) } ?: "—",
                        sample.memoryBytes?.let { Formatter.formatShortFileSize(context, it) } ?: "—",
                        sample.processes?.toString() ?: "—", sample.ageMillis?.let { "$it ms" } ?: "—"),
                    if (state.activeLaunches == 0) null else stringResource(R.string.chroot_isolation,
                        chrootFlag(sample.ipcIsolated), chrootFlag(sample.utsIsolated), chrootFlag(sample.processGuard)),
                    sample.readyMillis?.let { stringResource(R.string.chroot_start_time, sample.prepareMillis ?: 0L,
                        sample.handshakeMillis ?: 0L, it) },
                    if (sample.dnsStale) stringResource(R.string.chroot_dns_stale) else null
                ).joinToString("\n").ifEmpty { null })
        }
        ChrootPreflightButton(uiState.rootState)
        if (state?.instance != null) {
            SettingsDivider()
            SettingsRow(title = stringResource(R.string.chroot_inspect), enabled = available(ChrootInstanceAction.INSPECT),
                onClick = { onInstanceAction(profile.id, ChrootInstanceAction.INSPECT) })
            if (state.installationReconciliationAvailable) {
                SettingsDivider()
                SettingsRow(title = stringResource(R.string.chroot_reconcile), enabled = available(ChrootInstanceAction.RECONCILE),
                    onClick = { onInstanceAction(profile.id, ChrootInstanceAction.RECONCILE) })
            }
            SettingsDivider()
            SettingsRow(title = stringResource(R.string.chroot_export), enabled = available(ChrootInstanceAction.EXPORT),
                onClick = { onInstanceAction(profile.id, ChrootInstanceAction.EXPORT) })
        }
        SettingsDivider()
        SettingsRow(
            title = stringResource(R.string.container_chroot_create),
            enabled = available(ChrootInstanceAction.CREATE),
            onClick = { onInstanceAction(profile.id, ChrootInstanceAction.CREATE) }
        )
        SettingsDivider()
        SettingsRow(
            title = stringResource(R.string.container_chroot_stop),
            enabled = available(ChrootInstanceAction.STOP),
            onClick = { onInstanceAction(profile.id, ChrootInstanceAction.STOP) }
        )
        SettingsDivider()
        SettingsRow(
            title = stringResource(if (profile.chrootInstance == null) R.string.container_chroot_remove_configuration else R.string.container_chroot_remove),
            enabled = available(ChrootInstanceAction.REMOVE),
            onClick = { onInstanceAction(profile.id, ChrootInstanceAction.REMOVE) }
        )
        SettingsDivider()
        SettingsRow(
            title = stringResource(R.string.container_chroot_repair_journal),
            enabled = available(ChrootInstanceAction.REPAIR_JOURNAL),
            onClick = { onInstanceAction(profile.id, ChrootInstanceAction.REPAIR_JOURNAL) }
        )
        SettingsDivider()
        SettingsRow(
            title = stringResource(R.string.container_chroot_recover_remove),
            enabled = available(ChrootInstanceAction.RECOVER_REMOVE),
            onClick = { onInstanceAction(profile.id, ChrootInstanceAction.RECOVER_REMOVE) }
        )
    }
}

@Composable
private fun chrootFlag(value: Boolean?) = stringResource(when (value) {
    true -> R.string.chroot_yes
    false -> R.string.chroot_no
    null -> R.string.chroot_unknown
})

@Composable
internal fun ChrootRestoreButton(state: ChrootSettingsUiState, onRestore: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    val enabled = state.rootState.enabled && state.workingProfileId == null && state.confirmation == null
    TextButton(onClick = { show = true }, enabled = enabled) { Text(stringResource(R.string.chroot_restore)) }
    if (show) {
        var name by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { show = false }, title = { Text(stringResource(R.string.chroot_restore)) }, text = {
            AppTextField(value = name, onValueChange = { if (it.length <= 80) name = it }, label = stringResource(R.string.common_name))
        }, confirmButton = {
            TextButton(enabled = enabled && name.isNotBlank(), onClick = { show = false; onRestore(name) }) {
                Text(stringResource(R.string.common_confirm))
            }
        }, dismissButton = { TextButton(onClick = { show = false }) { Text(stringResource(R.string.common_cancel)) } })
    }
}

@Composable
internal fun ChrootSettingsDialogs(
    uiState: ChrootSettingsUiState,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onClearError: () -> Unit,
    onTransfer: (Uri, CharArray) -> Unit = { _, _ -> },
    onCancelTransfer: () -> Unit = {}
) {
    val context = LocalContext.current
    uiState.inspection?.let { data ->
        val unknown = stringResource(R.string.chroot_unknown)
        AlertDialog(onDismissRequest = onClearError, title = { Text(stringResource(R.string.chroot_inspect)) }, text = {
            Text(stringResource(R.string.chroot_inspection_result, chrootFlag(data.busy), data.views, chrootFlag(data.removalReceipt),
                data.rootfsBytes?.let { Formatter.formatShortFileSize(context, it) } ?: unknown,
                data.homeBytes?.let { Formatter.formatShortFileSize(context, it) } ?: unknown))
        }, confirmButton = { TextButton(onClick = onClearError) { Text(stringResource(R.string.common_confirm)) } })
    }
    if (uiState.workingAction?.transfer == true) {
        AlertDialog(onDismissRequest = {}, text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                CircularProgressIndicator()
                Text(stringResource(R.string.chroot_transfer_progress, Formatter.formatShortFileSize(context, uiState.transferred)))
            }
        }, confirmButton = { TextButton(onClick = onCancelTransfer) { Text(stringResource(R.string.common_cancel)) } })
    }
    (uiState.confirmation as? ChrootConfirmation.Instance)?.let { confirmation ->
        val profileId = confirmation.profile.id
        val state = uiState.states[profileId]
        val restoring = confirmation.action == ChrootInstanceAction.RESTORE
        val transfer = confirmation.action.transfer
        val current = confirmation.rootState == uiState.rootState && uiState.workingProfileId == null &&
            (if (restoring) state == null && uiState.rootState.enabled else confirmation.action.isAvailable(confirmation.profile, state, uiState.rootState))
        var uri by remember(confirmation) { mutableStateOf<Uri?>(null) }
        var password by remember(confirmation) { mutableStateOf("") }
        var repeat by remember(confirmation) { mutableStateOf("") }
        val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri = it }
        val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri = it }
        AlertDialog(
            onDismissRequest = onCancel,
            title = {
                Text(stringResource(when (confirmation.action) {
                    ChrootInstanceAction.INSPECT -> R.string.chroot_inspect
                    ChrootInstanceAction.RECONCILE -> R.string.chroot_reconcile
                    ChrootInstanceAction.EXPORT -> R.string.chroot_export
                    ChrootInstanceAction.RESTORE -> R.string.chroot_restore
                    ChrootInstanceAction.CREATE -> R.string.container_chroot_create
                    ChrootInstanceAction.STOP -> R.string.container_chroot_stop
                    ChrootInstanceAction.REMOVE -> if (confirmation.profile.chrootInstance == null)
                        R.string.container_chroot_remove_configuration else R.string.container_chroot_remove
                    ChrootInstanceAction.REPAIR_JOURNAL -> R.string.container_chroot_repair_journal
                    ChrootInstanceAction.RECOVER_REMOVE -> R.string.container_chroot_recover_remove
                }))
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    SummaryField(R.string.container_chroot_summary_profile, "${confirmation.profile.name}\n${confirmation.profile.id}")
                    if (confirmation.action.removesProfile) {
                        confirmation.snapshot.chrootRemovalFallback(confirmation.profile)?.let { fallback ->
                            val remote = fallback.rootfsSource as? RootfsSource.RemoteSsh
                            if (remote != null) Text(stringResource(R.string.container_chroot_remove_ssh_fallback,
                                fallback.name, remote.connectionId))
                        }
                        if (confirmation.importCopy != null) Text(stringResource(R.string.container_chroot_remove_import_copy))
                    }
                    SummaryField(R.string.container_chroot_summary_configuration, confirmation.snapshot.configurationRevision.toString())
                    SummaryField(R.string.container_chroot_summary_image, when (val source = confirmation.profile.rootfsSource) {
                        is RootfsSource.Asset -> source.path
                        is RootfsSource.LocalFile -> source.uri
                        is RootfsSource.RemoteSsh -> source.connectionId
                    })
                    ChrootHostDirectorySummary(confirmation.profile.chrootHostDirectories, confirmation.profile.shareHostRoot)
                    confirmation.profile.chrootInstance?.let { InstanceSummary(it) }
                    RootSummary(confirmation.rootState)
                    Text(stringResource(when (confirmation.action) {
                        ChrootInstanceAction.INSPECT -> R.string.chroot_inspect_notice
                        ChrootInstanceAction.RECONCILE -> R.string.chroot_reconcile_notice
                        ChrootInstanceAction.EXPORT -> R.string.chroot_export_notice
                        ChrootInstanceAction.RESTORE -> R.string.chroot_restore_notice
                        ChrootInstanceAction.CREATE -> R.string.container_chroot_create_notice
                        ChrootInstanceAction.STOP -> R.string.container_chroot_stop_notice
                        ChrootInstanceAction.REMOVE -> if (confirmation.profile.chrootInstance == null)
                            R.string.container_chroot_remove_configuration_notice else R.string.container_chroot_remove_notice
                        ChrootInstanceAction.REPAIR_JOURNAL -> R.string.container_chroot_repair_journal_notice
                        ChrootInstanceAction.RECOVER_REMOVE -> R.string.container_chroot_recover_remove_notice
                    }))
                    if (transfer) {
                        TextButton(enabled = current, onClick = {
                            if (restoring) open.launch(arrayOf("*/*")) else create.launch("moli-$profileId.mchroot")
                        }) { Text(stringResource(if (uri == null) R.string.chroot_choose_document else R.string.chroot_document_ready)) }
                        val keys = KeyboardOptions(keyboardType = KeyboardType.Password)
                        AppTextField(value = password, onValueChange = { password = it }, label = stringResource(R.string.chroot_password),
                            keyboardOptions = keys, visualTransformation = PasswordVisualTransformation())
                        if (!restoring) AppTextField(value = repeat, onValueChange = { repeat = it }, label = stringResource(R.string.chroot_password_repeat),
                            keyboardOptions = keys, visualTransformation = PasswordVisualTransformation())
                    }
                    if (!current) Text(stringResource(R.string.container_chroot_summary_stale), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (transfer) {
                        onTransfer(checkNotNull(uri), password.toCharArray())
                        password = ""
                        repeat = ""
                    } else onConfirm()
                }, enabled = current && (!transfer || uri?.scheme == "content" && password.isNotEmpty() && (restoring || password == repeat))) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
            dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
    uiState.info?.let { info ->
        AlertDialog(
            onDismissRequest = onClearError,
            title = { Text(stringResource(R.string.container_chroot_info_title)) },
            text = { Text(stringResource(info)) },
            confirmButton = { TextButton(onClick = onClearError) { Text(stringResource(R.string.common_confirm)) } }
        )
    }
    uiState.error?.let { error ->
        AlertDialog(
            onDismissRequest = onClearError,
            title = { Text(stringResource(R.string.container_chroot_error_title)) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    val reason = stringResource(error)
                    Text(if (error == R.string.container_chroot_status_unpublished) reason
                        else stringResource(R.string.container_chroot_error_message, reason))
                    uiState.errorDiagnostic?.takeIf { it.isNotBlank() }?.let { diagnostic ->
                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            Text(stringResource(R.string.container_chroot_error_diagnostic),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            SelectionContainer {
                                Text(diagnostic, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onClearError) { Text(stringResource(R.string.common_confirm)) } }
        )
    }
}

@Composable
internal fun ChrootAuthorizationSummary(authorization: LocalRuntimeAuthorization) {
    SummaryField(R.string.container_chroot_summary_owner, "${ownerKindLabel(authorization.owner.kind)}\n${authorization.owner.scopeId}")
    SummaryField(R.string.container_chroot_summary_profile, authorization.profileId)
    SummaryField(R.string.container_chroot_summary_configuration, authorization.configurationRevision.toString())
    SummaryField(R.string.container_chroot_summary_source, authorization.sourceFingerprint)
    SummaryField(R.string.container_chroot_summary_digest, authorization.digest)
    InstanceSummary(authorization.instance)
    RootSummary(authorization.rootState)
    SummaryField(R.string.container_chroot_summary_workspace, authorization.workspacePath)
    SummaryField(R.string.container_chroot_summary_home, authorization.homePath)
    SummaryField(R.string.container_chroot_summary_mounts, authorization.mounts.map {
        chrootMountLabel(it.source, it.target, it.readOnly)
    }.joinToString("\n"))
    Text(stringResource(R.string.container_chroot_authorization_scope_notice))
}

@Composable
internal fun ChrootHostDirectorySummary(directories: List<ChrootHostDirectory>, shareHostRoot: Boolean = false) {
    val mounts = directories.map { chrootMountLabel(it.sourcePath, it.targetPath, it.readOnly) }
    SummaryField(R.string.container_chroot_host_directories,
        if (mounts.isEmpty()) stringResource(R.string.container_chroot_host_empty) else mounts.joinToString("\n"))
    if (shareHostRoot) Text(stringResource(R.string.container_chroot_host_root_unavailable))
}

@Composable
internal fun ChrootPreflightButton(root: RootAccessState) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text(stringResource(R.string.container_chroot_preflight)) }
    if (!open) return
    val app = LocalContext.current.applicationContext
    val report by produceState<ChrootPreflight?>(null, app) {
        value = withContext(Dispatchers.IO) { ChrootPreflight.inspect(app) }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.container_chroot_preflight)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(stringResource(R.string.container_chroot_preflight_scope), style = MaterialTheme.typography.bodySmall)
                val details = report
                if (details == null) {
                    CircularProgressIndicator()
                } else {
                    SummaryField(R.string.container_chroot_preflight_abi, stringResource(
                        if (details.arm64) R.string.container_chroot_preflight_arm64 else R.string.container_chroot_need_arm64))
                    SummaryField(R.string.settings_root_access, stringResource(
                        if (root.enabled) R.string.container_chroot_preflight_root_on else R.string.container_chroot_root_disabled))
                    Text(stringResource(if (details.suVisible) R.string.container_chroot_preflight_su_visible
                        else R.string.container_chroot_preflight_su_hidden))
                    SummaryField(R.string.container_chroot_preflight_cgroup, stringResource(when (details.cgroupV2) {
                        ChrootCheck.PRESENT -> R.string.container_chroot_preflight_cgroup_visible
                        ChrootCheck.FAILED -> R.string.container_chroot_preflight_cgroup_other
                        ChrootCheck.UNKNOWN -> R.string.container_chroot_preflight_unknown
                    }))
                    Text(stringResource(R.string.container_chroot_preflight_files), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    details.components.forEach { (component, result) ->
                        val label = when (component) {
                            ChrootComponent.BROKER -> R.string.container_chroot_preflight_broker
                            ChrootComponent.INSTALLER -> R.string.container_chroot_preflight_installer
                            ChrootComponent.RUNTIME -> R.string.container_chroot_preflight_runtime
                            ChrootComponent.FILE_WORKER -> R.string.container_chroot_preflight_worker
                        }
                        val status = when (result) {
                            ChrootCheck.PRESENT -> R.string.container_chroot_preflight_verified
                            ChrootCheck.FAILED -> R.string.container_chroot_preflight_failed
                            ChrootCheck.UNKNOWN -> R.string.container_chroot_preflight_unknown
                        }
                        Text(stringResource(R.string.container_chroot_preflight_item, stringResource(label), stringResource(status)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (result == ChrootCheck.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.common_close)) } }
    )
}

@Composable
private fun InstanceSummary(instance: ChrootInstance) {
    SummaryField(
        R.string.container_chroot_summary_instance,
        stringResource(R.string.container_chroot_instance_identity, instance.id, instance.device, instance.inode, instance.installGeneration)
    )
}

@Composable
private fun RootSummary(root: RootAccessState) {
    SummaryField(
        R.string.container_chroot_summary_root,
        stringResource(R.string.container_chroot_root_identity, root.authorityId, root.generation,
            stringResource(if (root.enabled) R.string.common_enabled else R.string.common_disabled))
    )
}

@Composable
private fun SummaryField(@StringRes title: Int, value: String) {
    Column(Modifier.padding(vertical = Spacing.xs)) {
        Text(stringResource(title), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ownerKindLabel(kind: RuntimeOwnerKind): String = stringResource(when (kind) {
    RuntimeOwnerKind.AGENT -> R.string.container_chroot_owner_agent
    RuntimeOwnerKind.TERMINAL -> R.string.container_chroot_owner_terminal
    RuntimeOwnerKind.GIT -> R.string.container_chroot_owner_git
    RuntimeOwnerKind.MCP -> R.string.container_chroot_owner_mcp
    RuntimeOwnerKind.PLUGIN -> R.string.container_chroot_owner_plugin
    RuntimeOwnerKind.FILE -> R.string.container_chroot_owner_file
})
