package com.aicode.feature.settings.presentation.component

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.core.ui.AppSwitch
import com.aicode.core.ui.AppTextField
import com.aicode.core.ui.dialogTextFieldColors
import com.aicode.feature.settings.data.repository.XrayNodeStore
import com.aicode.feature.settings.domain.XrayError
import com.aicode.feature.settings.domain.XrayHealth
import com.aicode.feature.settings.domain.XrayNodeOption
import com.aicode.feature.settings.domain.XrayState
import com.aicode.feature.settings.domain.model.XrayNode
import com.aicode.feature.settings.presentation.canRetry
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check

private enum class XrayDialog { ADD, REPLACE, DELETE, SELECT, BACKUP }

@StringRes
internal fun xrayHealthStatusResource(health: XrayHealth): Int? = when (health) {
    XrayHealth.NORMAL -> null
    XrayHealth.OFFLINE -> R.string.xray_health_status_offline
    XrayHealth.CHECKING -> R.string.xray_health_status_checking
    XrayHealth.DEGRADED -> R.string.xray_health_status_degraded
    XrayHealth.RECOVERING -> R.string.xray_health_status_recovering
    XrayHealth.FAILED -> R.string.xray_health_status_failed
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun XrayProxyCard(
    state: XrayState,
    onAdd: (String) -> Unit,
    onReplace: (String, String) -> Unit,
    onDelete: (String?) -> Unit,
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
    val canManage = !state.running && (selected != null || state.unreadable)
    val healthStatus = xrayHealthStatusResource(state.health)
    val canMeasure = state.health != XrayHealth.FAILED && state.health != XrayHealth.RECOVERING
    var dialog by remember(state.nodes, state.selectedId, state.running, state.busy) {
        mutableStateOf<XrayDialog?>(null)
    }

    SettingsGroupHeader(text = stringResource(R.string.proxy_xray_title))
    SettingsGroup {
        SettingsRow(
            title = selected?.label ?: stringResource(
                when {
                    !idle -> R.string.proxy_menu_busy
                    state.unreadable -> R.string.proxy_xray_unreadable
                    else -> R.string.proxy_xray_empty
                }
            ),
            subtitle = stringResource(
                when {
                    state.switching -> R.string.proxy_menu_switching
                    healthStatus != null -> healthStatus
                    state.running -> R.string.proxy_xray_running
                    selected != null -> R.string.proxy_xray_stopped
                    state.unreadable -> R.string.proxy_xray_recover
                    else -> R.string.proxy_xray_format
                }
            ),
            trailing = {
                when {
                    !idle && !state.testing -> CircularProgressIndicator(Modifier.size(Spacing.xl))
                    showControls -> Button(
                        onClick = if (state.running) onStop else onStart,
                        enabled = idle
                    ) {
                        Text(stringResource(if (state.running) R.string.proxy_xray_stop else R.string.proxy_xray_start))
                    }
                    !state.saved -> Button(onClick = { dialog = XrayDialog.ADD }, enabled = idle) {
                        Text(stringResource(R.string.proxy_xray_add))
                    }
                }
            }
        )
        if (showControls) {
            SettingsDivider()
            Column(
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                if (state.canRetry) {
                    OutlinedButton(onClick = onRetry, enabled = idle, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.xray_health_retry))
                    }
                }
                if (state.running && !state.switching && canMeasure) {
                    if (state.httpPort != null && state.socksPort != null) {
                        Text(
                            text = stringResource(R.string.proxy_xray_ports, state.httpPort, state.socksPort),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Text(
                        text = stringResource(R.string.proxy_xray_routing),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
                OutlinedButton(
                    onClick = onTestLatency,
                    enabled = idle && canMeasure && selected != null,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(if (state.testing) R.string.proxy_testing else R.string.proxy_xray_test))
                }
                if (idle && canMeasure && state.error == null && state.latencyMs != null) {
                    Text(
                        text = stringResource(R.string.proxy_xray_latency, state.latencyMs),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = stringResource(
                        if (state.running) R.string.proxy_xray_test_hint else R.string.proxy_xray_test_stopped_hint
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.semanticColors.subtleText
                )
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
        if (hasNodes) {
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.proxy_menu_nodes),
                enabled = idle,
                onClick = { dialog = XrayDialog.SELECT }
            )
        }
        if (hasNodes || canManage) {
            SettingsDivider()
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.sm),
                horizontalArrangement = Arrangement.End
            ) {
                if (hasNodes) {
                    TextButton(onClick = { dialog = XrayDialog.ADD }, enabled = idle) {
                        Text(stringResource(R.string.proxy_xray_add))
                    }
                }
                if (canManage) {
                    if (selected != null) {
                        TextButton(onClick = { dialog = XrayDialog.REPLACE }, enabled = idle) {
                            Text(stringResource(R.string.proxy_xray_replace))
                        }
                    }
                    TextButton(
                        onClick = { dialog = XrayDialog.DELETE },
                        enabled = idle,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text(stringResource(R.string.common_delete))
                    }
                }
            }
        }
        XrayHealthSwitch(
            R.string.xray_health_enhanced_keepalive_title, R.string.xray_health_enhanced_keepalive_summary,
            state.enhancedKeepalive, idle, "xray-health-enhanced-keepalive", onSetEnhancedKeepalive
        )
        XrayHealthSwitch(
            R.string.xray_health_route_checks_title, R.string.xray_health_route_checks_summary,
            state.routeChecks, idle, "xray-health-route-checks", onSetRouteChecks
        )
        if (state.routeChecks) {
            SettingsDivider()
            val backup = state.nodes.firstOrNull { it.id == state.backupId }
            SettingsRow(
                title = stringResource(R.string.xray_health_backup_title),
                subtitle = backup?.label ?: stringResource(R.string.xray_health_backup_none),
                onClick = { dialog = XrayDialog.BACKUP },
                modifier = Modifier.testTag("xray-health-backup"),
                enabled = idle && hasNodes && state.nodes.any { it.id != state.selectedId }
            )
            Text(
                text = stringResource(R.string.xray_health_backup_summary),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.semanticColors.subtleText,
                modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md)
            )
        }
        XrayHealthSwitch(
            R.string.xray_health_restore_title, R.string.xray_health_restore_summary,
            state.restoreOnOpen, idle, "xray-health-restore-on-open", onSetRestoreOnOpen
        )
    }

    if (!idle) return
    val dismiss = { dialog = null }
    when (dialog) {
        XrayDialog.SELECT -> if (hasNodes) {
            XrayNodePicker(state, dismiss) { it?.let(onSelect) }
        }
        XrayDialog.BACKUP -> if (state.routeChecks && hasNodes) {
            XrayNodePicker(state, dismiss, backup = true, onSelect = onSetBackup)
        }
        XrayDialog.ADD -> if (!state.unreadable) {
            XrayLinkDialog(replacing = false, onDismiss = dismiss, onSave = onAdd)
        }
        XrayDialog.REPLACE -> if (canManage && selected != null) {
            XrayLinkDialog(replacing = true, onDismiss = dismiss, onSave = { onReplace(selected.id, it) })
        }
        XrayDialog.DELETE -> if (canManage) {
            AlertDialog(
                onDismissRequest = dismiss,
                shape = RoundedCornerShape(Radius.xl),
                title = { Text(stringResource(R.string.proxy_xray_delete_title)) },
                text = {
                    Text(
                        if (selected == null) stringResource(R.string.proxy_xray_delete_damaged_message)
                        else stringResource(R.string.proxy_xray_delete_selected_message, selected.label)
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        dismiss()
                        onDelete(selected?.id)
                    }) {
                        Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = dismiss) { Text(stringResource(R.string.common_cancel)) }
                }
            )
        }
        null -> Unit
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
    SettingsDivider()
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun XrayNodePicker(
    state: XrayState,
    onDismiss: () -> Unit,
    backup: Boolean = false,
    onSelect: (String?) -> Unit
) {
    val selectedId = if (backup) state.backupId else state.selectedId
    val options = remember(state.nodes, state.selectedId, backup) {
        if (backup) listOf<XrayNodeOption?>(null) + state.nodes.filterNot { it.id == state.selectedId } else state.nodes
    }
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        SettingsGroupHeader(text = stringResource(if (backup) R.string.xray_health_backup_title else R.string.proxy_menu_nodes))
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false).selectableGroup(),
            state = rememberLazyListState(
                initialFirstVisibleItemIndex = options.indexOfFirst { it?.id == selectedId }.coerceAtLeast(0)
            ),
            contentPadding = PaddingValues(bottom = Spacing.lg)
        ) {
            items(options, key = { it?.id ?: "xray-backup-none" }) { node ->
                val selected = node?.id == selectedId
                SettingsRow(
                    title = node?.label ?: stringResource(R.string.xray_health_backup_none),
                    modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) {
                        onDismiss()
                        if (!selected) onSelect(node?.id)
                    },
                    trailing = {
                        if (selected) {
                            Icon(
                                imageVector = FeatherIcons.Check,
                                contentDescription = null,
                                modifier = Modifier.size(Spacing.xl),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                )
            }
        }
    }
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
}
