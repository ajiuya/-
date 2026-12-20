package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.aicode.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AppSwitch
import com.aicode.core.ui.AppTextField
import com.aicode.feature.settings.data.repository.ProxyConfig
import com.aicode.feature.settings.domain.model.ProxyType
import com.aicode.feature.settings.presentation.SettingsViewModel.ProxyTestUiState
import com.aicode.feature.settings.presentation.XrayViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Eye
import compose.icons.feathericons.EyeOff

/** 默认测试目标：返回 204 的连通性端点，不依赖响应体格式。 */
private const val DEFAULT_TEST_URL = "https://www.google.com"

/** 全局与供应商共用手动代理表单，只有全局设置传入 [xrayViewModel]。 */
@Composable
internal fun ProxySection(
    modifier: Modifier = Modifier,
    config: ProxyConfig,
    testState: ProxyTestUiState,
    onTestProxy: (String) -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onSetType: (ProxyType) -> Unit,
    onSetHost: (String) -> Unit,
    onSetPort: (Int) -> Unit,
    onSetUsername: (String) -> Unit,
    onSetPassword: (String) -> Unit,
    onSetNoProxy: (String) -> Unit,
    showNoProxy: Boolean = true,
    xrayViewModel: XrayViewModel? = null
) {
    var testUrl by remember(config.valid) { mutableStateOf(DEFAULT_TEST_URL) }
    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        if (xrayViewModel != null) {
            val state by xrayViewModel.state.collectAsStateWithLifecycle()
            XrayProxyCard(
                state = state,
                onAdd = xrayViewModel::add,
                onReplace = xrayViewModel::replace,
                onDelete = xrayViewModel::delete,
                onDeleteNodes = xrayViewModel::deleteNodes,
                onSelect = xrayViewModel::select,
                onStart = xrayViewModel::start,
                onStop = xrayViewModel::stop,
                onTestLatency = xrayViewModel::testLatency,
                onSetEnhancedKeepalive = xrayViewModel::setEnhancedKeepalive,
                onSetRouteChecks = xrayViewModel::setRouteChecks,
                onSetBackup = xrayViewModel::setBackup,
                onSetRestoreOnOpen = xrayViewModel::setRestoreOnOpen,
                onRetry = xrayViewModel::retry
            )
            if (state.running) {
                SettingsGroup {
                    SettingsRow(
                        title = stringResource(R.string.proxy_manual_paused),
                        subtitle = stringResource(R.string.proxy_manual_retained)
                    )
                    if (showNoProxy) NoProxyField(config.noProxy, onSetNoProxy)
                }
                return@Column
            }
            SettingsGroupHeader(text = stringResource(R.string.proxy_manual_title))
        }

        var showTypeSheet by remember { mutableStateOf(false) }
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.proxy_enable),
                subtitle = stringResource(R.string.proxy_enable_subtitle),
                trailing = {
                    AppSwitch(
                        checked = config.enabled,
                        onCheckedChange = onSetEnabled
                    )
                }
            )

            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.proxy_type),
                onClick = { showTypeSheet = true },
                trailing = {
                    Text(
                        text = proxyTypeLabel(config.type),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )

            SettingsDivider()
            Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)) {
                AppTextField(
                    value = config.host,
                    onValueChange = onSetHost,
                    label = stringResource(R.string.proxy_host),
                    placeholder = stringResource(R.string.proxy_host_placeholder),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(Spacing.sm))
                AppTextField(
                    value = if (config.port == 0) "" else config.port.toString(),
                    onValueChange = { text ->
                        onSetPort(text.filter { it.isDigit() }.take(5).toIntOrNull() ?: 0)
                    },
                    label = stringResource(R.string.proxy_port),
                    placeholder = stringResource(R.string.proxy_port_placeholder),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            var passwordVisible by remember { mutableStateOf(false) }
            Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)) {
                AppTextField(
                    value = config.username,
                    onValueChange = onSetUsername,
                    label = stringResource(R.string.proxy_username),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(Spacing.sm))
                AppTextField(
                    value = config.password,
                    onValueChange = onSetPassword,
                    label = stringResource(R.string.proxy_password),
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    trailingIcon = {
                        Icon(
                            imageVector = if (passwordVisible) FeatherIcons.Eye else FeatherIcons.EyeOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(20.dp)
                                .clickable { passwordVisible = !passwordVisible }
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (showNoProxy) NoProxyField(config.noProxy, onSetNoProxy)
        }

        if (showTypeSheet) {
            ProxyTypeSelectionSheet(
                selected = config.type,
                onSelected = onSetType,
                onDismiss = { showTypeSheet = false }
            )
        }

        // ── 连通性测试（独立卡片：测试 URL + 按钮） ──
        if (config.valid) {
            SettingsGroupHeader(text = stringResource(R.string.proxy_test_title))
            SettingsGroup {
                Column(modifier = Modifier.padding(Spacing.lg)) {
                    AppTextField(
                        value = testUrl,
                        onValueChange = { testUrl = it },
                        label = stringResource(R.string.proxy_test_url_label),
                        placeholder = stringResource(R.string.proxy_test_url_placeholder),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(Spacing.sm))
                    Button(
                        onClick = { onTestProxy(testUrl) },
                        enabled = testState !is ProxyTestUiState.Testing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (testState is ProxyTestUiState.Testing) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(Spacing.sm))
                        }
                        Text(
                            text = stringResource(
                                if (testState is ProxyTestUiState.Testing) R.string.proxy_testing else R.string.proxy_test
                            )
                        )
                    }
                    when (val s = testState) {
                        is ProxyTestUiState.Success -> Text(
                            text = "✓ ${s.message}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = Spacing.sm)
                        )
                        is ProxyTestUiState.Error -> Text(
                            text = s.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = Spacing.sm)
                        )
                        else -> {}
                    }
                }
            }
        }
    }
}

@Composable
private fun NoProxyField(value: String, onValueChange: (String) -> Unit) {
    Column(modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.lg)) {
        AppTextField(
            value = value,
            onValueChange = onValueChange,
            label = stringResource(R.string.proxy_no_proxy),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = stringResource(R.string.proxy_no_proxy_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.semanticColors.subtleText,
            modifier = Modifier.padding(top = Spacing.sm)
        )
    }
}

@Composable
internal fun proxyTypeLabel(type: ProxyType): String = stringResource(
    if (type == ProxyType.HTTP) R.string.proxy_type_http else R.string.proxy_type_socks5
)

/** 代理类型底部弹窗选择（与提供商类型选择同风格）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProxyTypeSelectionSheet(
    selected: ProxyType,
    onSelected: (ProxyType) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = stringResource(R.string.proxy_type),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.md)
            )
            ProxyType.entries.forEach { type ->
                val isSelected = type == selected
                Surface(
                    onClick = {
                        onDismiss()
                        onSelected(type)
                    },
                    color = Color.Transparent
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = proxyTypeLabel(type),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.weight(1f)
                        )
                        if (isSelected) {
                            Icon(
                                imageVector = FeatherIcons.Check,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}
