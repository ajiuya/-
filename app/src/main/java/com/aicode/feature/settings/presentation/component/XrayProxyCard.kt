package com.aicode.feature.settings.presentation.component

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.core.ui.AppSwitch
import com.aicode.core.ui.AppTextField
import com.aicode.core.ui.ExpandableChevronIcon
import com.aicode.core.ui.dialogTextFieldColors
import com.aicode.core.ui.rememberListSelectionState
import com.aicode.feature.settings.data.repository.XrayNodeStore
import com.aicode.feature.settings.domain.XrayError
import com.aicode.feature.settings.domain.XrayHealth
import com.aicode.feature.settings.domain.XrayNodeOption
import com.aicode.feature.settings.domain.XrayState
import com.aicode.feature.settings.domain.model.XrayNode
import com.aicode.feature.settings.presentation.canRetry
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.CheckSquare
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Server
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.Zap

private enum class XrayDialog { ADD, REPLACE, CLEAR, SELECT, BACKUP }

@StringRes
internal fun xrayHealthStatusResource(health: XrayHealth): Int? = when (health) {
    XrayHealth.NORMAL -> null
    XrayHealth.OFFLINE -> R.string.xray_health_status_offline
    XrayHealth.CHECKING -> R.string.xray_health_status_checking
    XrayHealth.DEGRADED -> R.string.xray_health_status_degraded
    XrayHealth.RECOVERING -> R.string.xray_health_status_recovering
    XrayHealth.FAILED -> R.string.xray_health_status_failed
}

@Composable
internal fun XrayProxyCard(
    state: XrayState,
    onAdd: (String) -> Unit,
    onReplace: (String, String) -> Unit,
    onDelete: (String?) -> Unit,
    onDeleteNodes: (Set<String>) -> Unit,
    onSelect: (String) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onTestLatency: () -> Unit,
    onSetEnhancedKeepalive: (Boolean) -> Unit = {},
    onSetRouteChecks: (Boolean) -> Unit = {},
    onSetBackup: (String?) -> Unit = {},
    onSetRestoreOnOpen: (Boolean) -> Unit = {},
    onRetry: () -> Unit = {}
) {
    val idle = !state.busy && !state.testing && !state.testingAll && !state.switching
    val hasNodes = !state.unreadable && state.nodes.isNotEmpty()
    val selected = if (hasNodes) state.nodes.firstOrNull { it.id == state.selectedId } else null
    val showControls = state.running || selected != null
    val canMeasure = state.health != XrayHealth.FAILED && state.health != XrayHealth.RECOVERING
    var details by remember(state.running, state.selectedId) { mutableStateOf(false) }
    var dialog by remember(state.nodes, state.selectedId, state.backupId, state.running, state.unreadable, idle) {
        mutableStateOf<XrayDialog?>(null)
    }

    SettingsGroupHeader(text = stringResource(R.string.proxy_xray_title))
    SettingsGroup {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(
                    text = selected?.label ?: stringResource(when {
                        state.unreadable -> R.string.proxy_xray_unreadable
                        !idle || state.running -> R.string.proxy_menu_busy
                        else -> R.string.proxy_xray_empty
                    }),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                if (showControls) {
                    XrayConnectionStatus(state, idle && canMeasure && state.error == null)
                } else if (state.unreadable) {
                    Text(stringResource(R.string.proxy_xray_recover), style = MaterialTheme.typography.bodySmall)
                }
            }
            when {
                !idle && !state.testing -> CircularProgressIndicator(Modifier.size(Spacing.xl))
                showControls -> Button(onClick = if (state.running) onStop else onStart, enabled = idle) {
                    Text(stringResource(if (state.running) R.string.proxy_xray_stop else R.string.proxy_xray_start))
                }
                !state.saved -> Button(onClick = { dialog = XrayDialog.ADD }, enabled = idle) {
                    Text(stringResource(R.string.proxy_xray_add))
                }
                state.unreadable -> TextButton(onClick = { dialog = XrayDialog.CLEAR }, enabled = idle) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (showControls) {
            SettingsDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.sm),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (state.canRetry && !state.testing) {
                    TextButton(onClick = onRetry, enabled = idle) { Text(stringResource(R.string.xray_health_retry)) }
                } else {
                    TextButton(
                        onClick = onTestLatency, enabled = idle && canMeasure && selected != null,
                        modifier = Modifier.weight(1f, fill = false)
                    ) {
                        Icon(FeatherIcons.Zap, null, Modifier.size(Spacing.lg))
                        Spacer(Modifier.size(Spacing.xs))
                        Text(stringResource(if (state.testing) R.string.proxy_testing else R.string.proxy_xray_test))
                    }
                }
                TextButton(onClick = { details = !details }, modifier = Modifier.testTag("xray-details")) {
                    Text(stringResource(R.string.proxy_xray_details), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.size(Spacing.xs))
                    ExpandableChevronIcon(expanded = details, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (details) {
                Column(
                    modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    if (state.running && !state.switching && canMeasure) {
                        if (state.httpPort != null && state.socksPort != null) {
                            Text(stringResource(R.string.proxy_xray_ports, state.httpPort, state.socksPort),
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        Text(stringResource(R.string.proxy_xray_routing), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.semanticColors.subtleText)
                    }
                    Text(
                        text = stringResource(if (state.running) R.string.proxy_xray_test_hint else R.string.proxy_xray_test_stopped_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            }
        }
        if (idle) {
            val message = xrayErrorText(state) ?: state.imported?.let {
                stringResource(R.string.proxy_xray_import_result, it, state.skipped)
            }
            if (message != null) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (state.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md)
                )
            }
        }
    }
    if (hasNodes) {
        SettingsGroup {
            Row(Modifier.fillMaxWidth().padding(end = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                SettingsRow(
                    icon = FeatherIcons.Server,
                    title = stringResource(R.string.proxy_xray_manage, state.nodes.size),
                    modifier = Modifier.weight(1f).testTag("xray-manage"),
                    enabled = idle,
                    onClick = { dialog = XrayDialog.SELECT }
                )
                TextButton(onClick = { dialog = XrayDialog.ADD }, enabled = idle) {
                    Icon(FeatherIcons.Plus, null, Modifier.size(Spacing.lg))
                    Spacer(Modifier.size(Spacing.xs))
                    Text(stringResource(R.string.proxy_xray_add))
                }
            }
        }
    }
    SettingsGroupHeader(text = stringResource(R.string.proxy_xray_protection))
    SettingsGroup {
        XrayHealthSwitch(
            R.string.xray_health_enhanced_keepalive_title, R.string.xray_health_enhanced_keepalive_summary,
            state.enhancedKeepalive, idle, "xray-health-enhanced-keepalive", onSetEnhancedKeepalive
        )
        SettingsDivider()
        XrayHealthSwitch(
            R.string.xray_health_route_checks_title, R.string.xray_health_route_checks_summary,
            state.routeChecks, idle, "xray-health-route-checks", onSetRouteChecks
        )
        if (state.routeChecks) {
            SettingsDivider()
            val backup = state.nodes.firstOrNull { it.id == state.backupId }
            SettingsRow(
                title = stringResource(R.string.xray_health_backup_title),
                trailing = {
                    Text(
                        text = backup?.label ?: stringResource(R.string.xray_health_backup_none),
                        modifier = Modifier.weight(1f),
                        textAlign = TextAlign.End,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                },
                onClick = { dialog = XrayDialog.BACKUP },
                modifier = Modifier.testTag("xray-health-backup"),
                enabled = idle && hasNodes && state.nodes.any { it.id != state.selectedId }
            )
        }
        SettingsDivider()
        XrayHealthSwitch(
            R.string.xray_health_restore_title, R.string.xray_health_restore_summary,
            state.restoreOnOpen, idle, "xray-health-restore-on-open", onSetRestoreOnOpen
        )
    }

    if (!idle) return
    val dismiss = { dialog = null }
    when (dialog) {
        XrayDialog.SELECT -> if (hasNodes) {
            XrayNodePicker(
                state, dismiss,
                onReplace = { dialog = XrayDialog.REPLACE },
                onDelete = { id ->
                    dismiss()
                    onDelete(id)
                },
                onDeleteNodes = { ids ->
                    dismiss()
                    onDeleteNodes(ids)
                }
            ) { it?.let(onSelect) }
        }
        XrayDialog.BACKUP -> if (state.routeChecks && hasNodes) {
            XrayNodePicker(state, dismiss, backup = true, onSelect = onSetBackup)
        }
        XrayDialog.ADD -> if (!state.unreadable) {
            XrayLinkDialog(replacing = false, onDismiss = dismiss, onSave = onAdd)
        }
        XrayDialog.REPLACE -> if (!state.running && selected != null) {
            XrayLinkDialog(replacing = true, onDismiss = dismiss, onSave = { onReplace(selected.id, it) })
        }
        XrayDialog.CLEAR -> if (!state.running && state.unreadable) {
            XrayDeleteDialog(stringResource(R.string.proxy_xray_delete_damaged_message), dismiss) {
                dismiss()
                onDelete(null)
            }
        }
        null -> Unit
    }
}

@Composable
private fun XrayConnectionStatus(state: XrayState, showLatency: Boolean) {
    val status = when {
        state.switching -> R.string.proxy_menu_switching
        state.running -> xrayHealthStatusResource(state.health) ?: R.string.proxy_xray_running
        else -> R.string.proxy_xray_stopped
    }
    val color = when {
        !state.running -> MaterialTheme.semanticColors.subtleText
        state.health == XrayHealth.FAILED -> MaterialTheme.colorScheme.error
        state.health != XrayHealth.NORMAL || state.switching -> MaterialTheme.semanticColors.warning
        else -> MaterialTheme.semanticColors.success
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Spacer(Modifier.size(Spacing.sm).background(color, CircleShape))
        Text(stringResource(status), style = MaterialTheme.typography.bodySmall)
        if (showLatency && state.latencyMs != null) {
            Text(stringResource(R.string.proxy_xray_latency, state.latencyMs),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun XrayHealthSwitch(
    @StringRes title: Int,
    @StringRes summary: Int,
    checked: Boolean,
    enabled: Boolean,
    tag: String,
    onChange: (Boolean) -> Unit
) {
    SettingsRow(
        title = stringResource(title),
        subtitle = stringResource(summary),
        enabled = enabled,
        modifier = Modifier.testTag(tag).toggleable(value = checked, enabled = enabled, role = Role.Switch) {
            if (enabled) onChange(it)
        },
        trailing = { AppSwitch(checked = checked, onCheckedChange = null, enabled = enabled) }
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun XrayNodePicker(
    state: XrayState,
    onDismiss: () -> Unit,
    backup: Boolean = false,
    onReplace: (() -> Unit)? = null,
    onDelete: ((String) -> Unit)? = null,
    onDeleteNodes: ((Set<String>) -> Unit)? = null,
    onSelect: (String?) -> Unit
) {
    var deleteId by remember { mutableStateOf<String?>(null) }
    val selection = rememberListSelectionState()
    val selecting = selection.isActive
    var pendingBatch by remember { mutableStateOf(emptyList<XrayNodeOption>()) }
    val activeId = state.selectedId.takeIf { state.running }
    val deletable = remember(state.nodes, activeId) { state.nodes.filterNot { it.id == activeId } }
    val selectedId = if (backup) state.backupId else state.selectedId
    val options = remember(state.nodes, state.selectedId, backup) {
        if (backup) listOf<XrayNodeOption?>(null) + state.nodes.filterNot { it.id == state.selectedId } else state.nodes
    }
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = when {
                    backup -> stringResource(R.string.xray_health_backup_title)
                    selecting -> stringResource(R.string.common_selected_count, selection.selectedCount)
                    else -> stringResource(R.string.proxy_xray_manage, state.nodes.size)
                },
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.align(Alignment.CenterVertically).semantics {
                    if (selecting) liveRegion = LiveRegionMode.Polite
                }
            )
            if (selecting) {
                val allSelected = selection.selectedCount == deletable.size
                TextButton(onClick = {
                    if (allSelected) selection.clear() else selection.replaceAll(deletable.map { it.id })
                }) {
                    Text(stringResource(if (allSelected) R.string.common_deselect_all else R.string.common_select_all))
                }
                TextButton(
                    modifier = Modifier.testTag("xray-delete-selected"),
                    enabled = selection.selectedCount > 0,
                    onClick = { pendingBatch = deletable.filter { selection.isSelected(it.id) } },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text(stringResource(R.string.common_batch_delete)) }
                TextButton(onClick = selection::exit) { Text(stringResource(R.string.proxy_xray_exit_selection)) }
            } else {
                if (onReplace != null && !state.running) {
                    TextButton(onClick = onReplace) { Text(stringResource(R.string.proxy_xray_replace)) }
                }
                if (onDeleteNodes != null) {
                    TextButton(onClick = selection::enter, enabled = deletable.isNotEmpty()) {
                        Icon(FeatherIcons.CheckSquare, null, Modifier.size(Spacing.lg))
                        Spacer(Modifier.size(Spacing.xs))
                        Text(stringResource(R.string.common_select_mode))
                    }
                }
            }
        }
        Text(
            text = stringResource(when {
                backup -> R.string.xray_health_backup_summary
                selecting -> R.string.proxy_xray_selection_hint
                state.running -> R.string.proxy_xray_active_hint
                else -> R.string.proxy_xray_select_hint
            }),
            modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.sm),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.semanticColors.subtleText
        )
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false).then(if (selecting) Modifier else Modifier.selectableGroup()),
            state = rememberLazyListState(
                initialFirstVisibleItemIndex = options.indexOfFirst { it?.id == selectedId }.coerceAtLeast(0)
            ),
            contentPadding = PaddingValues(bottom = Spacing.lg)
        ) {
            items(options, key = { it?.id ?: "xray-backup-none" }) { node ->
                val locked = node != null && node.id == activeId
                val subtitle = if (!backup && node?.id == state.backupId) stringResource(R.string.xray_health_backup_title) else null
                if (selecting && node != null) {
                    val checked = selection.isSelected(node.id)
                    SettingsRow(
                        title = node.label,
                        subtitle = if (locked) stringResource(R.string.proxy_xray_running) else subtitle,
                        enabled = !locked,
                        modifier = Modifier.heightIn(min = Spacing.xl * 2).testTag("xray-check-${node.id}")
                            .toggleable(value = checked, enabled = !locked, role = Role.Checkbox) {
                                if (!locked) selection.toggle(node.id)
                            },
                        trailing = { Checkbox(checked = checked, onCheckedChange = null, enabled = !locked) }
                    )
                    return@items
                }
                val selected = node?.id == selectedId
                Row(Modifier.fillMaxWidth().padding(end = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                    SettingsRow(
                        title = node?.label ?: stringResource(R.string.xray_health_backup_none),
                        subtitle = subtitle,
                        modifier = Modifier.weight(1f).heightIn(min = Spacing.xl * 2)
                            .selectable(selected = selected, role = Role.RadioButton) {
                                onDismiss()
                                if (!selected) onSelect(node?.id)
                            },
                        trailing = {
                            if (selected) Icon(FeatherIcons.Check, null, Modifier.size(Spacing.xl),
                                tint = MaterialTheme.colorScheme.primary)
                        }
                    )
                    if (onDelete != null && node != null) {
                        IconButton(
                            modifier = Modifier.testTag("xray-delete-${node.id}"),
                            enabled = !locked,
                            onClick = { if (!locked) deleteId = node.id }
                        ) {
                            Icon(FeatherIcons.Trash2, stringResource(R.string.proxy_xray_delete_node, node.label),
                                modifier = Modifier.size(Spacing.lg + Spacing.xs))
                        }
                    }
                }
            }
        }
    }
    val targets = pendingBatch
    if (targets.isNotEmpty() && onDeleteNodes != null) {
        XrayDeleteDialog(
            message = stringResource(R.string.proxy_xray_batch_delete_message),
            onDismiss = { pendingBatch = emptyList() },
            nodes = targets
        ) {
            if (pendingBatch === targets) {
                pendingBatch = emptyList()
                onDeleteNodes(targets.mapTo(mutableSetOf()) { it.id })
            }
        }
    }
    val target = deletable.firstOrNull { it.id == deleteId }
    if (target != null && onDelete != null) {
        XrayDeleteDialog(stringResource(R.string.proxy_xray_delete_selected_message, target.label), { deleteId = null }) {
            deleteId = null
            onDelete(target.id)
        }
    }
}

@Composable
private fun XrayDeleteDialog(
    message: String,
    onDismiss: () -> Unit,
    nodes: List<XrayNodeOption> = emptyList(),
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        title = {
            Text(if (nodes.isEmpty()) stringResource(R.string.proxy_xray_delete_title)
                else stringResource(R.string.proxy_xray_batch_delete_title, nodes.size))
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(message)
                nodes.forEach { Text(it.label) }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun XrayLinkDialog(replacing: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val draft = remember(replacing) { XrayLinkDraft(replacing) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (replacing) R.string.proxy_xray_replace else R.string.proxy_xray_add)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(stringResource(if (replacing) R.string.proxy_xray_replace_hint else R.string.proxy_xray_format))
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                    AppTextField(
                        value = draft.text,
                        onValueChange = draft::edit,
                        label = stringResource(R.string.proxy_xray_link),
                        singleLine = false,
                        minLines = if (replacing) 1 else 3,
                        maxLines = 6,
                        isError = draft.problem != null,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        colors = dialogTextFieldColors()
                    )
                }
                draft.problem?.let {
                    Text(
                        text = xrayErrorText(it.error, it.line),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Text(
                    text = stringResource(R.string.proxy_xray_storage_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.semanticColors.subtleText
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = draft.canSave,
                onClick = {
                    draft.takeForSave()?.let { submitted ->
                        onDismiss()
                        onSave(submitted)
                    }
                }
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
        shape = RoundedCornerShape(Radius.xl)
    )
}

internal class XrayLinkDraft(private val replacing: Boolean) {
    data class Problem(val error: XrayError, val line: Int? = null)

    var text by mutableStateOf("")
        private set
    var problem by mutableStateOf<Problem?>(null)
        private set
    val canSave: Boolean get() = problem == null && text.isNotBlank()

    fun edit(input: String) {
        problem = validate(input)
        text = if (problem == null) input else ""
    }

    fun takeForSave(): String? {
        if (!canSave) return null
        val submitted = if (replacing) text.trim() else text
        text = ""
        return submitted
    }

    private fun validate(input: String): Problem? {
        if (input.length > XrayNodeStore.MAX_IMPORT_CHARS) return Problem(XrayError.LIMIT)
        var foundLink = false
        for ((index, raw) in input.lineSequence().withIndex()) {
            val link = raw.trim()
            if (link.isEmpty()) continue
            if (link.length > XrayNode.MAX_LINK_CHARS) return Problem(XrayError.LIMIT, index + 1)
            if (replacing && foundLink) return Problem(XrayError.INVALID_LINK, index + 1)
            foundLink = true
        }
        return null
    }
}

@Composable
internal fun xrayErrorText(state: XrayState): String? = state.error?.let { xrayErrorText(it, state.errorLine) }

@Composable
private fun xrayErrorText(error: XrayError, line: Int?): String {
    val message = stringResource(xrayErrorResource(error))
    return if (line == null) message else stringResource(R.string.proxy_xray_line_error, line, message)
}

@StringRes
private fun xrayErrorResource(error: XrayError): Int = when (error) {
    XrayError.INVALID_LINK -> R.string.proxy_xray_error_invalid_link
    XrayError.UNSUPPORTED_PROTOCOL -> R.string.proxy_xray_error_protocol
    XrayError.UNSUPPORTED_TRANSPORT -> R.string.proxy_xray_error_transport
    XrayError.UNSUPPORTED_SECURITY -> R.string.proxy_xray_error_security
    XrayError.UNSUPPORTED -> R.string.proxy_xray_error_unsupported
    XrayError.LIMIT -> R.string.proxy_xray_error_limit
    XrayError.DUPLICATE -> R.string.proxy_xray_error_duplicate
    XrayError.STORAGE -> R.string.proxy_xray_error_storage
    XrayError.CORE -> R.string.proxy_xray_error_core
    XrayError.START -> R.string.proxy_xray_error_start
    XrayError.STOP -> R.string.proxy_xray_error_stop
    XrayError.SWITCH_RESTORED -> R.string.proxy_xray_error_switch_restored
    XrayError.SWITCH_FAILED -> R.string.proxy_xray_error_switch_failed
    XrayError.LISTENER -> R.string.proxy_xray_error_listener
    XrayError.TLS -> R.string.proxy_xray_error_tls
    XrayError.RESPONSE -> R.string.proxy_xray_error_response
    XrayError.TIMEOUT -> R.string.proxy_xray_error_timeout
    XrayError.PROBE -> R.string.proxy_xray_error_probe
    XrayError.BATCH_INCOMPLETE -> R.string.proxy_xray_batch_incomplete
    XrayError.NETWORK_CHANGED -> R.string.proxy_xray_test_network_changed
    XrayError.OFFLINE -> R.string.xray_health_status_offline
}
