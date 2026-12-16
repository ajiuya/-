package com.aicode.feature.settings.presentation.component

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AppTextField
import com.aicode.core.ui.dialogTextFieldColors
import com.aicode.feature.settings.domain.XrayError
import com.aicode.feature.settings.domain.XrayState

@Composable
internal fun XrayProxyCard(
    state: XrayState,
    onSave: (String) -> Unit,
    onDelete: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onTestLatency: () -> Unit
) {
    val idle = !state.busy && !state.testing
    val editable = !state.running && idle
    val nodeName = state.name?.takeIf { it.isNotBlank() }
    val showControls = state.running || nodeName != null
    var showEditor by remember(editable, state.saved) { mutableStateOf(false) }
    var showDelete by remember(editable, state.saved) { mutableStateOf(false) }

    SettingsGroupHeader(text = stringResource(R.string.proxy_xray_title))
    SettingsGroup {
        SettingsRow(
            title = nodeName ?: stringResource(
                if (state.saved) R.string.proxy_xray_unreadable else R.string.proxy_xray_empty
            ),
            subtitle = stringResource(
                when {
                    state.running -> R.string.proxy_xray_running
                    nodeName != null -> R.string.proxy_xray_stopped
                    state.saved -> R.string.proxy_xray_recover
                    else -> R.string.proxy_xray_format
                }
            ),
            trailing = {
                when {
                    state.busy && !state.testing -> CircularProgressIndicator(Modifier.size(Spacing.xl))
                    showControls -> Button(
                        onClick = if (state.running) onStop else onStart,
                        enabled = idle
                    ) {
                        Text(stringResource(if (state.running) R.string.proxy_xray_stop else R.string.proxy_xray_start))
                    }
                    !state.saved -> Button(onClick = { showEditor = true }, enabled = editable) {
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
                if (state.running) {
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
                    enabled = idle,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(if (state.testing) R.string.proxy_testing else R.string.proxy_xray_test))
                }
                if (!state.testing && state.error == null && state.latencyMs != null) {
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
        state.error?.let { error ->
            Text(
                text = stringResource(xrayErrorResource(error)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md)
            )
        }
        if (state.saved && !state.running) {
            SettingsDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.sm),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = { showEditor = true }, enabled = editable) {
                    Text(stringResource(R.string.proxy_xray_replace))
                }
                TextButton(
                    onClick = { showDelete = true },
                    enabled = editable,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.common_delete))
                }
            }
        }
    }

    if (showEditor && editable) {
        XrayLinkDialog(
            replacing = state.saved,
            onDismiss = { showEditor = false },
            onSave = onSave
        )
    }
    if (showDelete && editable && state.saved) {
        AlertDialog(
            onDismissRequest = { showDelete = false },
            shape = RoundedCornerShape(Radius.xl),
            title = { Text(stringResource(R.string.proxy_xray_delete_title)) },
            text = { Text(stringResource(R.string.proxy_xray_delete_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showDelete = false
                    onDelete()
                }) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDelete = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

@Composable
private fun XrayLinkDialog(replacing: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var link by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (replacing) R.string.proxy_xray_replace else R.string.proxy_xray_add)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(stringResource(R.string.proxy_xray_format))
                AppTextField(
                    value = link,
                    onValueChange = { link = it },
                    label = stringResource(R.string.proxy_xray_link),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    colors = dialogTextFieldColors()
                )
                Text(
                    text = stringResource(R.string.proxy_xray_storage_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.semanticColors.subtleText
                )
                if (replacing) Text(stringResource(R.string.proxy_xray_replace_hint))
            }
        },
        confirmButton = {
            TextButton(
                enabled = link.isNotBlank(),
                onClick = {
                    val submitted = link.trim()
                    link = ""
                    onDismiss()
                    onSave(submitted)
                }
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
        shape = RoundedCornerShape(Radius.xl)
    )
}

@StringRes
private fun xrayErrorResource(error: XrayError): Int = when (error) {
    XrayError.INVALID_LINK -> R.string.proxy_xray_error_invalid_link
    XrayError.UNSUPPORTED -> R.string.proxy_xray_error_unsupported
    XrayError.STORAGE -> R.string.proxy_xray_error_storage
    XrayError.CORE -> R.string.proxy_xray_error_core
    XrayError.START -> R.string.proxy_xray_error_start
    XrayError.STOP -> R.string.proxy_xray_error_stop
    XrayError.LISTENER -> R.string.proxy_xray_error_listener
    XrayError.TLS -> R.string.proxy_xray_error_tls
    XrayError.RESPONSE -> R.string.proxy_xray_error_response
    XrayError.TIMEOUT -> R.string.proxy_xray_error_timeout
    XrayError.PROBE -> R.string.proxy_xray_error_probe
}
