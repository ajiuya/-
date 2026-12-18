package com.aicode.feature.settings.presentation.component

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.core.ui.AppSwitch
import com.aicode.feature.settings.domain.model.MobileBuildSettings
import compose.icons.FeatherIcons
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.Sliders
import kotlin.math.roundToInt

@Composable
internal fun MobileBuildSettingsGroup(
    settings: MobileBuildSettings,
    saving: Boolean,
    @StringRes error: Int?,
    optionsSavedVersion: Long,
    optionsSaveOwnerId: String = "",
    onSetEnabled: (Boolean) -> Unit,
    onSaveOptions: (MobileBuildSettings) -> Unit,
    onClearError: () -> Unit = {}
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var submittedBy by rememberSaveable { mutableStateOf<String?>(null) }
    var versionAtSubmit by rememberSaveable { mutableLongStateOf(0L) }
    val saved = submittedBy == optionsSaveOwnerId && optionsSavedVersion > versionAtSubmit
    val showOptions = editing && !saved

    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        SettingsGroupHeader(text = stringResource(R.string.mobile_build_title))
        SettingsGroup {
            val enabledTitle = stringResource(R.string.mobile_build_enable)
            SettingsRow(
                icon = FeatherIcons.Cpu,
                title = enabledTitle,
                subtitle = stringResource(R.string.mobile_build_enable_hint),
                trailing = {
                    AppSwitch(
                        checked = settings.enabled,
                        onCheckedChange = onSetEnabled,
                        enabled = !saving,
                        modifier = Modifier.semantics { contentDescription = enabledTitle }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Sliders,
                title = stringResource(R.string.mobile_build_options),
                subtitle = stringResource(
                    R.string.mobile_build_summary,
                    mobileBuildHeapLabel(settings.gradleHeapMb),
                    stringResource(if (settings.daemonEnabled) R.string.mobile_build_on else R.string.mobile_build_off),
                    stringResource(if (settings.parallelEnabled) R.string.mobile_build_on else R.string.mobile_build_off),
                    settings.maxWorkers,
                    mobileBuildHeapLabel(settings.testHeapMb),
                    stringResource(if (settings.kotlinIncrementalEnabled) R.string.mobile_build_on else R.string.mobile_build_off),
                    stringResource(if (settings.configurationCacheEnabled) R.string.mobile_build_on else R.string.mobile_build_off),
                    settings.testMaxParallelForks
                ),
                enabled = !saving,
                onClick = {
                    onClearError()
                    submittedBy = null
                    editing = true
                }
            )
        }
        Text(
            text = stringResource(R.string.mobile_build_scope_hint),
            modifier = Modifier.padding(horizontal = Spacing.md),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!showOptions) {
            error?.let { MobileBuildMessage(it) }
        }
    }

    if (editing) {
        val draft = rememberMobileBuildDraft(settings)
        if (saved) {
            SideEffect {
                editing = false
                submittedBy = null
            }
        } else {
            MobileBuildOptionsSheet(
                settings = settings,
                draft = draft,
                saving = saving,
                error = error,
                onSave = {
                    submittedBy = optionsSaveOwnerId
                    versionAtSubmit = optionsSavedVersion
                    onSaveOptions(it)
                },
                onDismiss = {
                    if (!saving) {
                        editing = false
                        submittedBy = null
                        onClearError()
                    }
                }
            )
        }
    }
}

@Composable
private fun MobileBuildMessage(@StringRes message: Int) {
    val pending = message == R.string.mobile_build_chroot_pending
    val modifier = if (pending) {
        val requester = remember { BringIntoViewRequester() }
        var placed by remember { mutableStateOf(false) }
        if (placed) LaunchedEffect(requester) { requester.bringIntoView() }
        Modifier.bringIntoViewRequester(requester).onPlaced { placed = true }
    } else Modifier
    Text(
        text = stringResource(message),
        modifier = modifier.padding(horizontal = Spacing.md),
        style = MaterialTheme.typography.bodyMedium,
        color = if (pending) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
    )
}

private val MobileBuildDraftSaver = listSaver<MobileBuildSettings, Any>(
    save = {
        listOf(
            it.gradleHeapMb, it.daemonEnabled, it.parallelEnabled, it.maxWorkers,
            it.testHeapMb, it.kotlinIncrementalEnabled, it.configurationCacheEnabled, it.testMaxParallelForks
        )
    },
    restore = {
        MobileBuildSettings(
            gradleHeapMb = it[0] as Int,
            daemonEnabled = it[1] as Boolean,
            parallelEnabled = it[2] as Boolean,
            maxWorkers = it[3] as Int,
            testHeapMb = it[4] as Int,
            kotlinIncrementalEnabled = it[5] as Boolean,
            configurationCacheEnabled = it[6] as Boolean,
            testMaxParallelForks = it[7] as Int
        )
    }
)

@Composable
private fun rememberMobileBuildDraft(settings: MobileBuildSettings) =
    rememberSaveable(stateSaver = MobileBuildDraftSaver) { mutableStateOf(settings) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MobileBuildOptionsSheet(
    settings: MobileBuildSettings,
    draft: MutableState<MobileBuildSettings>,
    saving: Boolean,
    @StringRes error: Int?,
    onSave: (MobileBuildSettings) -> Unit,
    onDismiss: () -> Unit
) {
    val isSaving by rememberUpdatedState(saving)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { value -> value != SheetValue.Hidden || !isSaving }
    )
    AdaptiveModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        modifier = Modifier.imePadding(),
        sheetState = sheetState,
        sheetGesturesEnabled = !saving
    ) {
        MobileBuildOptionsForm(settings, saving, error, onSave, onDismiss, draft)
    }
}

@Composable
internal fun MobileBuildOptionsForm(
    settings: MobileBuildSettings,
    saving: Boolean,
    @StringRes error: Int?,
    onSave: (MobileBuildSettings) -> Unit,
    onCancel: () -> Unit,
    draftState: MutableState<MobileBuildSettings> = rememberMobileBuildDraft(settings)
) {
    var draft by draftState

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Text(
            text = stringResource(R.string.mobile_build_options_title),
            style = MaterialTheme.typography.titleLarge
        )
        Text(
            text = stringResource(R.string.mobile_build_options_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SettingsGroup {
            val gradleHeapTitle = stringResource(R.string.mobile_build_gradle_heap)
            SettingsRow(
                title = gradleHeapTitle,
                trailing = {
                    Text(
                        text = mobileBuildHeapLabel(draft.gradleHeapMb),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            Slider(
                value = draft.gradleHeapMb / 1024f,
                onValueChange = { draft = draft.copy(gradleHeapMb = (it * 1024f).roundToInt()) },
                valueRange = MobileBuildSettings.GRADLE_HEAP_OPTIONS.first() / 1024f..
                    MobileBuildSettings.GRADLE_HEAP_OPTIONS.last() / 1024f,
                steps = MobileBuildSettings.GRADLE_HEAP_OPTIONS.size - 2,
                enabled = !saving,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg)
                    .semantics { contentDescription = gradleHeapTitle }
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = mobileBuildHeapLabel(MobileBuildSettings.GRADLE_HEAP_OPTIONS.first()),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = mobileBuildHeapLabel(MobileBuildSettings.GRADLE_HEAP_OPTIONS.last()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SettingsDivider()
            val daemonTitle = stringResource(R.string.mobile_build_daemon)
            SettingsRow(
                title = daemonTitle,
                subtitle = stringResource(R.string.mobile_build_daemon_hint),
                trailing = {
                    AppSwitch(
                        checked = draft.daemonEnabled,
                        onCheckedChange = { draft = draft.copy(daemonEnabled = it) },
                        enabled = !saving,
                        modifier = Modifier.semantics { contentDescription = daemonTitle }
                    )
                }
            )
            SettingsDivider()
            val parallelTitle = stringResource(R.string.mobile_build_parallel)
            SettingsRow(
                title = parallelTitle,
                subtitle = stringResource(R.string.mobile_build_parallel_hint),
                trailing = {
                    AppSwitch(
                        checked = draft.parallelEnabled,
                        onCheckedChange = { draft = draft.copy(parallelEnabled = it) },
                        enabled = !saving,
                        modifier = Modifier.semantics { contentDescription = parallelTitle }
                    )
                }
            )
            SettingsDivider()
            val kotlinIncrementalTitle = stringResource(R.string.mobile_build_kotlin_incremental)
            SettingsRow(
                title = kotlinIncrementalTitle,
                subtitle = stringResource(R.string.mobile_build_kotlin_incremental_hint),
                trailing = {
                    AppSwitch(
                        checked = draft.kotlinIncrementalEnabled,
                        onCheckedChange = { draft = draft.copy(kotlinIncrementalEnabled = it) },
                        enabled = !saving,
                        modifier = Modifier.semantics { contentDescription = kotlinIncrementalTitle }
                    )
                }
            )
            SettingsDivider()
            val configurationCacheTitle = stringResource(R.string.mobile_build_configuration_cache)
            SettingsRow(
                title = configurationCacheTitle,
                subtitle = stringResource(R.string.mobile_build_configuration_cache_hint),
                trailing = {
                    AppSwitch(
                        checked = draft.configurationCacheEnabled,
                        onCheckedChange = { draft = draft.copy(configurationCacheEnabled = it) },
                        enabled = !saving,
                        modifier = Modifier.semantics { contentDescription = configurationCacheTitle }
                    )
                }
            )
            SettingsDivider()
            MobileBuildOptionChoices(
                title = stringResource(R.string.mobile_build_workers),
                hint = stringResource(R.string.mobile_build_workers_hint),
                options = MobileBuildSettings.WORKER_OPTIONS,
                selected = draft.maxWorkers,
                enabled = !saving,
                label = { stringResource(R.string.mobile_build_worker_option, it) },
                onSelect = { draft = draft.copy(maxWorkers = it) }
            )
            SettingsDivider()
            val testHeapTitle = stringResource(R.string.mobile_build_test_heap)
            SettingsRow(
                title = testHeapTitle,
                trailing = {
                    Text(
                        text = mobileBuildHeapLabel(draft.testHeapMb),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            Slider(
                value = draft.testHeapMb / 1024f,
                onValueChange = { draft = draft.copy(testHeapMb = (it * 1024f).roundToInt()) },
                valueRange = MobileBuildSettings.TEST_HEAP_OPTIONS.first() / 1024f..
                    MobileBuildSettings.TEST_HEAP_OPTIONS.last() / 1024f,
                steps = MobileBuildSettings.TEST_HEAP_OPTIONS.size - 2,
                enabled = !saving,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg)
                    .semantics { contentDescription = testHeapTitle }
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = mobileBuildHeapLabel(MobileBuildSettings.TEST_HEAP_OPTIONS.first()),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = mobileBuildHeapLabel(MobileBuildSettings.TEST_HEAP_OPTIONS.last()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SettingsDivider()
            MobileBuildOptionChoices(
                title = stringResource(R.string.mobile_build_test_forks),
                hint = stringResource(R.string.mobile_build_test_forks_hint),
                options = MobileBuildSettings.TEST_FORK_OPTIONS,
                selected = draft.testMaxParallelForks,
                enabled = !saving,
                label = { stringResource(R.string.mobile_build_worker_option, it) },
                onSelect = { draft = draft.copy(testMaxParallelForks = it) }
            )
        }
        Text(
            text = stringResource(R.string.mobile_build_scope_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        error?.takeUnless { it == R.string.mobile_build_chroot_pending }?.let {
            Text(
                text = stringResource(it),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
        }
        Button(
            onClick = { if (!saving) onSave(draft.copy(enabled = settings.enabled)) },
            enabled = !saving,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(if (saving) R.string.mobile_build_saving else R.string.common_save))
        }
        TextButton(
            onClick = { if (!saving) onCancel() },
            enabled = !saving,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.common_cancel))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MobileBuildOptionChoices(
    title: String,
    hint: String,
    options: List<Int>,
    selected: Int,
    enabled: Boolean,
    label: @Composable (Int) -> String,
    onSelect: (Int) -> Unit
) {
    SettingsRow(title = title, subtitle = hint)
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        options.forEach { option ->
            val optionLabel = label(option)
            val optionDescription = stringResource(R.string.mobile_build_option_description, title, optionLabel)
            FilterChip(
                selected = selected == option,
                onClick = { onSelect(option) },
                enabled = enabled,
                label = { Text(optionLabel) },
                modifier = Modifier.semantics { contentDescription = optionDescription }
            )
        }
    }
}

@Composable
private fun mobileBuildHeapLabel(heapMb: Int): String = when (heapMb) {
    2048 -> stringResource(R.string.mobile_build_heap_2_gb)
    2560 -> stringResource(R.string.mobile_build_heap_2_5_gb)
    3072 -> stringResource(R.string.mobile_build_heap_3_gb)
    3584 -> stringResource(R.string.mobile_build_heap_3_5_gb)
    4096 -> stringResource(R.string.mobile_build_heap_4_gb)
    4608 -> stringResource(R.string.mobile_build_heap_4_5_gb)
    5120 -> stringResource(R.string.mobile_build_heap_5_gb)
    else -> stringResource(R.string.mobile_build_heap_mb, heapMb)
}
