package com.aicode.feature.agent.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AppSwitch
import com.aicode.feature.settings.domain.XrayLatency
import com.aicode.feature.settings.domain.XrayState
import com.aicode.feature.settings.presentation.canRetry
import com.aicode.feature.settings.presentation.component.SettingsDivider
import com.aicode.feature.settings.presentation.component.SettingsRow
import com.aicode.feature.settings.presentation.component.xrayErrorText
import com.aicode.feature.settings.presentation.component.xrayHealthStatusResource
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Globe
import compose.icons.feathericons.Settings

private val ProxyMenuWidth = 220.dp

internal class ProxyMenuModel(
    val state: XrayState,
    val manualActive: Boolean,
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onSelect: (String) -> Unit,
    val onTestAll: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onRetry: () -> Unit
)

@Composable
private fun ProxyMenuTitle(model: ProxyMenuModel) {
    val title = when {
        model.state.running -> model.state.name ?: stringResource(R.string.proxy_title)
        model.manualActive -> stringResource(R.string.proxy_manual_title)
        else -> stringResource(R.string.proxy_title)
    }
    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun ProxyMenuEntry(model: ProxyMenuModel, onClick: () -> Unit) {
    val active = model.state.running || model.manualActive
    val tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    DropdownMenuItem(
        text = { ProxyMenuTitle(model) },
        leadingIcon = { Icon(FeatherIcons.Globe, contentDescription = null) },
        trailingIcon = { Icon(FeatherIcons.ChevronRight, contentDescription = null) },
        colors = MenuDefaults.itemColors(textColor = tint, leadingIconColor = tint, trailingIconColor = tint),
        // 固有宽度不取节点名，实际行宽仍跟随其他菜单项。
        modifier = Modifier.fillMaxWidth().width(ProxyMenuWidth).testTag("proxy-menu-entry")
            .then(if (active) Modifier.background(tint.copy(alpha = 0.12f), RoundedCornerShape(Radius.sm)) else Modifier)
            .semantics { selected = active },
        onClick = onClick
    )
}

@Composable
internal fun ProxyMenu(model: ProxyMenuModel, onBack: () -> Unit, onDismiss: () -> Unit) {
    val state = model.state
    val idle = !state.busy && !state.testing && !state.testingAll && !state.switching
    val canToggle = idle && (state.running || (!state.unreadable && state.name != null))
    val canTestAll = idle && !state.unreadable && state.nodes.isNotEmpty()
    val empty = idle && !state.unreadable && state.nodes.isEmpty()
    val healthStatus = xrayHealthStatusResource(state.health)
    val rowHeight = 48.dp
    Column(Modifier.width(ProxyMenuWidth)) {
        DropdownMenuItem(
            text = { ProxyMenuTitle(model) },
            leadingIcon = { Icon(FeatherIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back)) },
            modifier = Modifier.testTag("proxy-menu-back"),
            onClick = onBack
        )
        SettingsDivider()
        SettingsRow(
            icon = FeatherIcons.Globe,
            title = stringResource(R.string.proxy_xray_title),
            subtitle = stringResource(when {
                state.switching -> R.string.proxy_menu_switching
                state.testing && !state.testingAll -> R.string.proxy_testing
                state.busy && !state.testingAll -> R.string.proxy_menu_busy
                healthStatus != null -> healthStatus
                state.running -> R.string.proxy_xray_running
                else -> R.string.proxy_menu_stopped
            }),
            modifier = Modifier.testTag("proxy-menu-xray").toggleable(
                value = state.running,
                enabled = canToggle,
                role = Role.Switch
            ) { checked ->
                if (canToggle) {
                    if (checked) model.onStart() else model.onStop()
                }
            },
            trailing = {
                AppSwitch(
                    checked = state.running,
                    onCheckedChange = null,
                    modifier = Modifier.testTag("proxy-menu-switch"),
                    enabled = canToggle
                )
            }
        )
        if (idle && state.canRetry) {
            SettingsRow(
                title = stringResource(R.string.xray_health_retry),
                modifier = Modifier.testTag("proxy-menu-retry").heightIn(min = rowHeight)
                    .clickable(role = Role.Button, onClick = model.onRetry)
            )
        }
        if (idle) xrayErrorText(state)?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs)
                    .semantics { liveRegion = LiveRegionMode.Polite }
            )
        }
        SettingsDivider()
        when {
            !idle && state.nodes.isEmpty() -> Unit
            state.unreadable -> {
                ProxyMenuHint(stringResource(R.string.proxy_xray_unreadable))
                ProxyMenuHint(stringResource(R.string.proxy_xray_recover))
            }
            empty -> ProxyMenuHint(stringResource(R.string.proxy_xray_empty))
            else -> {
                ProxyMenuHint(stringResource(R.string.proxy_menu_nodes))
                // DropdownMenu 会查询固有宽高，LazyColumn 需要两轴都给出确定尺寸。
                LazyColumn(
                    modifier = Modifier.size(ProxyMenuWidth, rowHeight * minOf(5, state.nodes.size))
                        .testTag("proxy-menu-nodes"),
                    state = rememberLazyListState(
                        initialFirstVisibleItemIndex = state.nodes.indexOfFirst { it.id == state.selectedId }.coerceAtLeast(0)
                    )
                ) {
                    items(state.nodes, key = { it.id }) { node ->
                        val isSelected = node.id == state.selectedId
                        val latency = state.pendingLatencies[node.id] ?: state.latencies[node.id]
                        DropdownMenuItem(
                            text = { Text(node.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = { if (isSelected) Icon(FeatherIcons.Check, contentDescription = null) },
                            trailingIcon = if (latency == null) null else {
                                { ProxyLatencyBadge(latency, Modifier.testTag("proxy-menu-latency-${node.id}")) }
                            },
                            contentPadding = PaddingValues(start = Spacing.md, end = Spacing.lg),
                            modifier = Modifier.height(rowHeight).testTag("proxy-menu-node-${node.id}")
                                .semantics { selected = isSelected },
                            enabled = idle,
                            onClick = { if (idle && !isSelected) model.onSelect(node.id) }
                        )
                    }
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            icon = Icons.Outlined.Speed,
            title = if (state.testingAll) {
                stringResource(R.string.proxy_menu_test_progress,
                    state.latencies.size + state.pendingLatencies.size, state.nodes.size)
            } else stringResource(R.string.proxy_menu_test_all),
            enabled = canTestAll,
            modifier = Modifier.testTag("proxy-menu-test-all").heightIn(min = rowHeight)
                .clickable(enabled = canTestAll, role = Role.Button) {
                    if (canTestAll) model.onTestAll()
                }
        )
        SettingsDivider()
        DropdownMenuItem(
            text = {
                Column {
                    Text(stringResource(R.string.proxy_menu_settings))
                    if (empty) Text(stringResource(R.string.proxy_xray_add), style = MaterialTheme.typography.bodySmall)
                }
            },
            leadingIcon = { Icon(FeatherIcons.Settings, contentDescription = null) },
            trailingIcon = { Icon(FeatherIcons.ChevronRight, contentDescription = null) },
            modifier = Modifier.testTag("proxy-menu-settings"),
            onClick = {
                onDismiss()
                model.onOpenSettings()
            }
        )
    }
}

@Composable
private fun ProxyLatencyBadge(latency: XrayLatency, modifier: Modifier = Modifier) {
    val text = when (latency) {
        is XrayLatency.Measured -> stringResource(R.string.proxy_menu_latency, latency.ms)
        XrayLatency.Timeout -> stringResource(R.string.proxy_menu_timeout)
        XrayLatency.BadResponse -> stringResource(R.string.proxy_menu_bad_response)
        XrayLatency.Interrupted -> stringResource(R.string.proxy_menu_interrupted)
        XrayLatency.Unavailable -> stringResource(R.string.proxy_menu_unavailable)
        XrayLatency.ListenerError -> stringResource(R.string.proxy_menu_listener)
        XrayLatency.CoreError -> stringResource(R.string.proxy_menu_core_error)
        XrayLatency.Failed -> stringResource(R.string.proxy_menu_failed)
    }
    val colors = MaterialTheme.semanticColors
    val (background, foreground) = when {
        latency !is XrayLatency.Measured ->
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        latency.ms <= 150L -> colors.successContainer to colors.onSuccessContainer
        else -> colors.warningContainer to colors.onWarningContainer
    }
    Text(
        text = text,
        maxLines = 1,
        style = MaterialTheme.typography.labelMedium,
        color = foreground,
        textAlign = TextAlign.Center,
        modifier = modifier.background(background, RoundedCornerShape(Radius.xs))
            .widthIn(min = Spacing.xl)
            .padding(horizontal = Spacing.md / 2, vertical = Spacing.xs / 2)
    )
}

@Composable
private fun ProxyMenuHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.semanticColors.subtleText,
        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
    )
}
