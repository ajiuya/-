package com.aicode.feature.devicedebug.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.feature.settings.presentation.component.SettingsDivider
import com.aicode.feature.settings.presentation.component.SettingsGroup
import com.aicode.feature.settings.presentation.component.SettingsGroupHeader
import com.aicode.feature.settings.presentation.component.SettingsRow
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.Shield
import compose.icons.feathericons.XCircle

@Composable
internal fun DeviceDebugSettings(
    connected: Boolean,
    packageName: String?,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.device_debug_title))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Activity,
                title = stringResource(R.string.device_debug_connection_title),
                subtitle = stringResource(R.string.device_debug_service_hint),
                trailing = {
                    Text(
                        text = stringResource(
                            if (connected) R.string.device_debug_connected else R.string.device_debug_disconnected
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Shield,
                title = stringResource(R.string.device_debug_target_title),
                subtitle = packageName?.takeIf(String::isNotBlank)
                    ?: stringResource(R.string.device_debug_target_none)
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.XCircle,
                title = stringResource(R.string.device_debug_stop),
                subtitle = stringResource(R.string.device_debug_stop_hint),
                onClick = onStop
            )
        }
    }
}
