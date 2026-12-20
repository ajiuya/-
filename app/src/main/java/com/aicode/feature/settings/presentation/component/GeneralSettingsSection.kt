package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import com.aicode.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AppSwitch
import com.aicode.core.ui.AppTextField
import com.aicode.feature.settings.data.repository.StartupSessionMode
import com.aicode.feature.settings.data.repository.StreamRecoverySettings
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Zap

/**
 * 偏好设置：集中放置不属于单个提供商配置、也不针对某个专用模型的全局偏好。
 */
@Composable
internal fun GeneralSettingsSection(
    autoRemoveStaleModels: Boolean,
    onToggleAutoRemoveStaleModels: (Boolean) -> Unit,
    startupSessionMode: StartupSessionMode,
    onSelectStartupSessionMode: (StartupSessionMode) -> Unit,
    firstByteTimeoutSec: Int,
    onSetFirstByteTimeoutSec: (Int) -> Unit,
    streamIdleTimeoutSec: Int,
    onSetStreamIdleTimeoutSec: (Int) -> Unit,
    maxNetworkRetries: Int,
    onSetMaxNetworkRetries: (Int) -> Unit,
    sftpChannelLimit: Int,
    onSetSftpChannelLimit: (Int) -> Unit,
    enterToSend: Boolean,
    onToggleEnterToSend: (Boolean) -> Unit,
    autoExpandReasoning: Boolean,
    onToggleAutoExpandReasoning: (Boolean) -> Unit,
    compactionThresholdPercent: Int,
    onSetCompactionThresholdPercent: (Int) -> Unit,
    sendFileMaxSizeMb: Int,
    onSetSendFileMaxSizeMb: (Int) -> Unit,
    goalMaxTurns: Int,
    onSetGoalMaxTurns: (Int) -> Unit,
    goalMaxTokens: Int,
    onSetGoalMaxTokens: (Int) -> Unit,
    deleteExternalWorkspaceSessions: Boolean,
    onToggleDeleteExternalWorkspaceSessions: (Boolean) -> Unit,
    typewriterCharsPerSecond: Int,
    onSetTypewriterCharsPerSecond: (Int) -> Job,
    streamRecovery: StreamRecoverySettings,
    onChangeStreamRecovery: ((StreamRecoverySettings) -> StreamRecoverySettings) -> Unit
) {
    var showStartupSessionSheet by remember { mutableStateOf(false) }
    var showTypewriterSpeedSheet by remember { mutableStateOf(false) }
    var pendingTypewriterSpeed by remember { mutableStateOf<Pair<Int, Job>?>(null) }
    LaunchedEffect(pendingTypewriterSpeed, typewriterCharsPerSecond) {
        val pending = pendingTypewriterSpeed ?: return@LaunchedEffect
        val (value, save) = pending
        if (value == typewriterCharsPerSecond) {
            // 快速复位可能合并成与旧值相同的回读，须等这次保存真正结束。
            save.join()
            if (pendingTypewriterSpeed === pending) pendingTypewriterSpeed = null
        }
    }
    val displayedTypewriterSpeed = pendingTypewriterSpeed?.first ?: typewriterCharsPerSecond
    var editingFirstByteTimeout by remember { mutableStateOf(false) }
    var editingStreamIdleTimeout by remember { mutableStateOf(false) }
    var editingMaxNetworkRetries by remember { mutableStateOf(false) }
    var editingStreamLimit by remember { mutableStateOf(false) }
    var editingSftpChannelLimit by remember { mutableStateOf(false) }
    var editingCompactionThreshold by remember { mutableStateOf(false) }
    var editingSendFileMaxSize by remember { mutableStateOf(false) }
    var editingGoalMaxTurns by remember { mutableStateOf(false) }
    var editingGoalMaxTokens by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.settings_general_models))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_auto_remove_stale_models),
                subtitle = stringResource(R.string.settings_auto_remove_stale_models_desc),
                trailing = {
                    AppSwitch(
                        checked = autoRemoveStaleModels,
                        onCheckedChange = onToggleAutoRemoveStaleModels
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_compaction_threshold),
                subtitle = stringResource(R.string.settings_compaction_threshold_desc),
                onClick = { editingCompactionThreshold = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_percent_value, compactionThresholdPercent),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_session))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_startup_session),
                onClick = { showStartupSessionSheet = true },
                trailing = {
                    Text(
                        text = stringResource(startupSessionMode.labelRes()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_delete_external_workspace_sessions),
                subtitle = stringResource(R.string.settings_delete_external_workspace_sessions_desc),
                trailing = {
                    AppSwitch(
                        checked = deleteExternalWorkspaceSessions,
                        onCheckedChange = onToggleDeleteExternalWorkspaceSessions
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_input))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_enter_to_send),
                subtitle = stringResource(R.string.settings_enter_to_send_desc),
                trailing = {
                    AppSwitch(
                        checked = enterToSend,
                        onCheckedChange = onToggleEnterToSend
                    )
                }
            )
        }

        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_auto_expand_reasoning),
                subtitle = stringResource(R.string.settings_auto_expand_reasoning_desc),
                trailing = {
                    AppSwitch(
                        checked = autoExpandReasoning,
                        onCheckedChange = onToggleAutoExpandReasoning
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.settings_typewriter_speed),
                onClick = { showTypewriterSpeedSheet = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_typewriter_speed_value, displayedTypewriterSpeed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_network))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_first_byte_timeout),
                subtitle = stringResource(R.string.settings_first_byte_timeout_desc),
                onClick = { editingFirstByteTimeout = true },
                trailing = {
                    Text(
                        text = timeoutLabel(firstByteTimeoutSec),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_stream_idle_timeout),
                subtitle = stringResource(R.string.settings_stream_idle_timeout_desc),
                onClick = { editingStreamIdleTimeout = true },
                trailing = {
                    Text(
                        text = timeoutLabel(streamIdleTimeoutSec),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_max_network_retries),
                subtitle = stringResource(R.string.settings_max_network_retries_desc),
                onClick = { editingMaxNetworkRetries = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_retries_count, maxNetworkRetries),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            val proxyCheckTitle = stringResource(R.string.settings_check_proxy_failure)
            SettingsRow(
                title = proxyCheckTitle,
                subtitle = stringResource(R.string.settings_check_proxy_failure_desc),
                trailing = {
                    AppSwitch(
                        modifier = Modifier.semantics { contentDescription = proxyCheckTitle },
                        checked = streamRecovery.checkProxy,
                        onCheckedChange = { enabled -> onChangeStreamRecovery { it.copy(checkProxy = enabled) } }
                    )
                }
            )
            SettingsDivider()
            val recoveryTitle = stringResource(R.string.settings_stream_recovery)
            SettingsRow(
                title = recoveryTitle,
                subtitle = stringResource(R.string.settings_stream_recovery_desc),
                trailing = {
                    AppSwitch(
                        modifier = Modifier.semantics { contentDescription = recoveryTitle },
                        checked = streamRecovery.enabled,
                        onCheckedChange = { enabled -> onChangeStreamRecovery { it.copy(enabled = enabled) } }
                    )
                }
            )
            SettingsDivider()
            val subagentRecoveryTitle = stringResource(R.string.settings_subagent_stream_recovery)
            SettingsRow(
                title = subagentRecoveryTitle,
                subtitle = stringResource(R.string.settings_subagent_stream_recovery_desc),
                trailing = {
                    AppSwitch(
                        modifier = Modifier.semantics { contentDescription = subagentRecoveryTitle },
                        checked = streamRecovery.subagentsEnabled,
                        onCheckedChange = { enabled -> onChangeStreamRecovery { it.copy(subagentsEnabled = enabled) } }
                    )
                }
            )
            if (streamRecovery.enabled || streamRecovery.subagentsEnabled) {
                SettingsDivider()
                SettingsRow(
                    icon = null, title = stringResource(R.string.settings_stream_recovery_limit),
                    subtitle = stringResource(R.string.settings_stream_recovery_limit_hint),
                    onClick = { editingStreamLimit = true },
                    trailing = { Text(stringResource(R.string.settings_retries_count, streamRecovery.limit),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.semanticColors.subtleText) }
                )
                SettingsDivider()
                val waitTitle = stringResource(R.string.settings_stream_recovery_wait)
                SettingsRow(
                    title = waitTitle,
                    subtitle = stringResource(R.string.settings_stream_recovery_wait_desc),
                    trailing = {
                        AppSwitch(
                            modifier = Modifier.semantics { contentDescription = waitTitle },
                            checked = streamRecovery.waitForNetwork,
                            onCheckedChange = { enabled -> onChangeStreamRecovery { it.copy(waitForNetwork = enabled) } }
                        )
                    }
                )
                SettingsDivider()
                val statusTitle = stringResource(R.string.settings_stream_recovery_status)
                SettingsRow(
                    title = statusTitle,
                    trailing = {
                        AppSwitch(
                            modifier = Modifier.semantics { contentDescription = statusTitle },
                            checked = streamRecovery.showStatus,
                            onCheckedChange = { enabled -> onChangeStreamRecovery { it.copy(showStatus = enabled) } }
                        )
                    }
                )
            }
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_remote))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_sftp_channel_limit),
                subtitle = stringResource(R.string.settings_sftp_channel_limit_desc),
                onClick = { editingSftpChannelLimit = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_sftp_channel_limit_value, sftpChannelLimit),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_tools))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_sendfile_max_size),
                subtitle = stringResource(R.string.settings_sendfile_max_size_desc),
                onClick = { editingSendFileMaxSize = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_mb_value, sendFileMaxSizeMb),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_goal))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_goal_max_turns),
                subtitle = stringResource(R.string.settings_goal_max_turns_desc),
                onClick = { editingGoalMaxTurns = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_turns_value, goalMaxTurns),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_goal_max_tokens),
                subtitle = stringResource(R.string.settings_goal_max_tokens_desc),
                onClick = { editingGoalMaxTokens = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_tokens_value, goalMaxTokens),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }
    }

    if (showStartupSessionSheet) {
        StartupSessionSheet(
            selected = startupSessionMode,
            onSelect = {
                onSelectStartupSessionMode(it)
                showStartupSessionSheet = false
            },
            onDismiss = { showStartupSessionSheet = false }
        )
    }

    if (showTypewriterSpeedSheet) {
        TypewriterSpeedSheet(
            speed = displayedTypewriterSpeed,
            onChangeSpeed = { value ->
                if (value != (pendingTypewriterSpeed?.first ?: typewriterCharsPerSecond)) {
                    pendingTypewriterSpeed = value to onSetTypewriterCharsPerSecond(value)
                }
            },
            onDismiss = { showTypewriterSpeedSheet = false }
        )
    }

    if (editingFirstByteTimeout) {
        NumberInputDialog(
            title = stringResource(R.string.settings_first_byte_timeout),
            initialValue = firstByteTimeoutSec,
            hint = stringResource(R.string.settings_timeout_input_hint),
            onConfirm = {
                onSetFirstByteTimeoutSec(it)
                editingFirstByteTimeout = false
            },
            onDismiss = { editingFirstByteTimeout = false }
        )
    }

    if (editingStreamIdleTimeout) {
        NumberInputDialog(
            title = stringResource(R.string.settings_stream_idle_timeout),
            initialValue = streamIdleTimeoutSec,
            hint = stringResource(R.string.settings_timeout_input_hint),
            onConfirm = {
                onSetStreamIdleTimeoutSec(it)
                editingStreamIdleTimeout = false
            },
            onDismiss = { editingStreamIdleTimeout = false }
        )
    }

    if (editingStreamLimit) {
        NumberInputDialog(
            title = stringResource(R.string.settings_stream_recovery_limit),
            initialValue = streamRecovery.limit,
            hint = stringResource(R.string.settings_stream_recovery_limit_hint),
            minValue = 1, maxValue = 3,
            onConfirm = { limit ->
                onChangeStreamRecovery { it.copy(limit = limit) }
                editingStreamLimit = false
            },
            onDismiss = { editingStreamLimit = false }
        )
    }

    if (editingMaxNetworkRetries) {
        NumberInputDialog(
            title = stringResource(R.string.settings_max_network_retries),
            initialValue = maxNetworkRetries,
            hint = stringResource(R.string.settings_retries_input_hint),
            onConfirm = {
                onSetMaxNetworkRetries(it)
                editingMaxNetworkRetries = false
            },
            onDismiss = { editingMaxNetworkRetries = false }
        )
    }

    if (editingSftpChannelLimit) {
        NumberInputDialog(
            title = stringResource(R.string.settings_sftp_channel_limit),
            initialValue = sftpChannelLimit,
            hint = stringResource(R.string.settings_sftp_channel_limit_input_hint),
            minValue = GeneralSettingsRepository.MIN_SFTP_CHANNEL_LIMIT,
            maxValue = GeneralSettingsRepository.MAX_SFTP_CHANNEL_LIMIT,
            onConfirm = {
                onSetSftpChannelLimit(it)
                editingSftpChannelLimit = false
            },
            onDismiss = { editingSftpChannelLimit = false }
        )
    }

    if (editingCompactionThreshold) {
        NumberInputDialog(
            title = stringResource(R.string.settings_compaction_threshold),
            initialValue = compactionThresholdPercent,
            hint = stringResource(R.string.settings_compaction_threshold_input_hint),
            minValue = 1,
            maxValue = 100,
            onConfirm = {
                onSetCompactionThresholdPercent(it)
                editingCompactionThreshold = false
            },
            onDismiss = { editingCompactionThreshold = false }
        )
    }

    if (editingSendFileMaxSize) {
        NumberInputDialog(
            title = stringResource(R.string.settings_sendfile_max_size),
            initialValue = sendFileMaxSizeMb,
            hint = stringResource(R.string.settings_sendfile_max_size_input_hint),
            minValue = 1,
            onConfirm = {
                onSetSendFileMaxSizeMb(it)
                editingSendFileMaxSize = false
            },
            onDismiss = { editingSendFileMaxSize = false }
        )
    }

    if (editingGoalMaxTurns) {
        NumberInputDialog(
            title = stringResource(R.string.settings_goal_max_turns),
            initialValue = goalMaxTurns,
            hint = stringResource(R.string.settings_goal_max_turns_input_hint),
            minValue = 1,
            onConfirm = {
                onSetGoalMaxTurns(it)
                editingGoalMaxTurns = false
            },
            onDismiss = { editingGoalMaxTurns = false }
        )
    }

    if (editingGoalMaxTokens) {
        NumberInputDialog(
            title = stringResource(R.string.settings_goal_max_tokens),
            initialValue = goalMaxTokens,
            hint = stringResource(R.string.settings_goal_max_tokens_input_hint),
            minValue = 1000,
            onConfirm = {
                onSetGoalMaxTokens(it)
                editingGoalMaxTokens = false
            },
            onDismiss = { editingGoalMaxTokens = false }
        )
    }
}

/** 超时值的行尾展示：0（或负数）视为不限制。 */
@Composable
private fun timeoutLabel(sec: Int): String =
    if (sec <= 0) stringResource(R.string.settings_timeout_unlimited)
    else stringResource(R.string.settings_timeout_seconds, sec)

/**
 * 数值输入弹窗：只接受非负整数，留空或填 0 按 0 处理（由调用方决定 0 的语义）。
 */
@Composable
private fun NumberInputDialog(
    title: String,
    initialValue: Int,
    hint: String,
    minValue: Int = 0,
    maxValue: Int = Int.MAX_VALUE,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf(if (initialValue > 0) initialValue.toString() else "") }
    val parsed = text.trim().toIntOrNull()
    // 留空按 [minValue] 的语义处理：允许 0 的场景（超时/重试）视为不限制，否则视为未填。
    val isValid = if (text.isBlank()) minValue <= 0 else parsed != null && parsed in minValue..maxValue

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title) },
        text = {
            AppTextField(
                value = text,
                onValueChange = { input -> text = input.filter { it.isDigit() } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = !isValid,
                supportingText = { Text(hint) }
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(parsed ?: 0) },
                enabled = isValid
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StartupSessionSheet(
    selected: StartupSessionMode,
    onSelect: (StartupSessionMode) -> Unit,
    onDismiss: () -> Unit
) {
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = stringResource(R.string.settings_startup_session),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.md)
            )

            StartupSessionMode.entries.forEach { mode ->
                val isSelected = mode == selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(mode) }
                        .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(mode.labelRes()),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(mode.descRes()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (isSelected) {
                        Icon(
                            imageVector = FeatherIcons.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TypewriterSpeedSheet(
    speed: Int,
    onChangeSpeed: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val title = stringResource(R.string.settings_typewriter_speed)
    val defaultSpeed = GeneralSettingsRepository.DEFAULT_TYPEWRITER_CHARS_PER_SECOND
    var preview by remember { mutableFloatStateOf(speed.toFloat()) }
    var editing by remember { mutableStateOf(false) }
    LaunchedEffect(speed) {
        if (!editing) preview = speed.toFloat()
    }

    fun saveSpeed(value: Int) {
        editing = false
        preview = value.toFloat()
        onChangeSpeed(value)
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = {
            if (editing) saveSpeed(preview.roundToInt())
            onDismiss()
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg, vertical = Spacing.md)
                .padding(bottom = Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                text = stringResource(R.string.settings_typewriter_speed_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.settings_typewriter_speed_value, preview.roundToInt()),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.settings_typewriter_speed_slow),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = preview,
                    onValueChange = {
                        editing = true
                        preview = it
                    },
                    onValueChangeFinished = { if (editing) saveSpeed(preview.roundToInt()) },
                    valueRange = GeneralSettingsRepository.MIN_TYPEWRITER_CHARS_PER_SECOND.toFloat()..
                        GeneralSettingsRepository.MAX_TYPEWRITER_CHARS_PER_SECOND.toFloat(),
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = Spacing.sm)
                        .semantics { contentDescription = title }
                )
                Text(
                    text = stringResource(R.string.settings_typewriter_speed_fast),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(
                onClick = { saveSpeed(defaultSpeed) },
                modifier = Modifier.align(Alignment.CenterHorizontally)
            ) {
                Text(stringResource(R.string.settings_typewriter_speed_reset, defaultSpeed))
            }
        }
    }
}

private fun StartupSessionMode.labelRes(): Int = when (this) {
    StartupSessionMode.NEW_SESSION -> R.string.settings_startup_session_new
    StartupSessionMode.RECENT_SESSION -> R.string.settings_startup_session_recent
}

private fun StartupSessionMode.descRes(): Int = when (this) {
    StartupSessionMode.NEW_SESSION -> R.string.settings_startup_session_new_desc
    StartupSessionMode.RECENT_SESSION -> R.string.settings_startup_session_recent_desc
}