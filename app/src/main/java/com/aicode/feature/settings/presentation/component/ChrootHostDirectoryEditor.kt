package com.aicode.feature.settings.presentation.component

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.aicode.R
import com.aicode.core.ui.AppSwitch
import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import com.aicode.feature.agent.domain.container.chroot.ChrootHostDirectories
import com.aicode.feature.agent.domain.container.chroot.ChrootHostMountPolicy.MAX_DIRECTORIES
import compose.icons.FeatherIcons
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Trash2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun validHostDirectoryList(directories: List<ChrootHostDirectory>, uid: Int): Boolean = try {
    ChrootHostDirectories.validateList(directories, uid)
    true
} catch (_: IllegalArgumentException) {
    false
}

internal class ChrootHostDirectoryDraft(initial: List<ChrootHostDirectory>) {
    class Pick(val readOnly: Boolean)

    private val selectedHere = mutableSetOf<ChrootHostDirectory>()

    fun freezeForSave(submitted: List<ChrootHostDirectory>): HostDirectoryReview {
        val (selected, existing) = submitted.partition { it in selectedHere && it in directories }
        return HostDirectoryReview(existing, selected)
    }

    var directories by mutableStateOf(initial.toList())
        private set
    var pending by mutableStateOf<Pick?>(null)
        private set
    var error by mutableStateOf<Int?>(null)
        private set

    fun start(readOnly: Boolean) {
        if (pending != null || directories.size >= MAX_DIRECTORIES) return
        error = null
        pending = Pick(readOnly)
    }

    fun finish(request: Pick, @StringRes failure: Int? = null) {
        if (pending !== request) return
        error = failure
        pending = null
    }

    fun accept(request: Pick, directory: ChrootHostDirectory, uid: Int) {
        if (pending !== request) return
        if (directory.readOnly != request.readOnly) {
            finish(request, R.string.container_chroot_host_pick_failed)
            return
        }
        val updated = directories + directory
        if (!validHostDirectoryList(updated, uid)) {
            finish(request, R.string.container_chroot_host_list_invalid)
            return
        }
        selectedHere.add(directory)
        directories = updated
        finish(request)
    }

    fun remove(directory: ChrootHostDirectory) {
        if (pending != null) return
        selectedHere.remove(directory)
        directories = directories - directory
        error = null
    }
}

@Composable
internal fun ChrootHostDirectoryEditor(draft: ChrootHostDirectoryDraft, enabled: Boolean, listValid: Boolean) {
    val request = draft.pending
    var writable by remember { mutableStateOf(false) }
    val canAdd = enabled && request == null && draft.directories.size < MAX_DIRECTORIES
    val writeLabel = stringResource(R.string.container_chroot_host_next_writable)
    SettingsGroupHeader(stringResource(R.string.container_chroot_host_directories))
    SettingsGroup {
        if (draft.directories.isEmpty()) {
            SettingsRow(title = stringResource(R.string.container_chroot_host_empty))
        } else {
            draft.directories.forEachIndexed { index, directory ->
                if (index > 0) SettingsDivider()
                SettingsRow(
                    title = chrootMountLabel(directory.sourcePath, directory.targetPath, directory.readOnly),
                    trailing = {
                        IconButton(onClick = { draft.remove(directory) }, enabled = enabled && request == null) {
                            Icon(FeatherIcons.Trash2, stringResource(R.string.container_chroot_host_remove, directory.targetPath))
                        }
                    }
                )
            }
        }
        SettingsDivider()
        SettingsRow(
            title = writeLabel,
            subtitle = stringResource(R.string.container_chroot_host_mode_hint),
            trailing = {
                AppSwitch(checked = writable, onCheckedChange = { writable = it }, enabled = canAdd,
                    modifier = Modifier.semantics { contentDescription = writeLabel })
            }
        )
        SettingsDivider()
        SettingsRow(
            icon = FeatherIcons.Plus,
            title = stringResource(R.string.container_chroot_host_add),
            subtitle = stringResource(R.string.container_chroot_host_count, draft.directories.size, MAX_DIRECTORIES),
            enabled = canAdd,
            onClick = { draft.start(readOnly = !writable); writable = false }
        )
    }
    Text(stringResource(R.string.container_chroot_host_remove_hint), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (request != null && enabled) {
        Text(stringResource(R.string.container_chroot_host_selecting), style = MaterialTheme.typography.bodySmall)
        key(request) { ChrootDirectoryPicker(draft, request) }
    }
    LaunchedEffect(enabled) {
        if (!enabled) {
            writable = false
            draft.pending?.let { draft.finish(it) }
        }
    }
    (draft.error ?: R.string.container_chroot_host_list_invalid.takeUnless { listValid })?.let {
        Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun ChrootHostRootEditor(checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    SettingsGroupHeader(stringResource(R.string.container_chroot_host_root))
    SettingsGroup {
        SettingsRow(
            title = stringResource(R.string.container_chroot_host_root),
            subtitle = stringResource(R.string.container_chroot_host_root_unavailable),
            trailing = {
                AppSwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
            }
        )
    }
}

@Composable
private fun ChrootDirectoryPicker(draft: ChrootHostDirectoryDraft, request: ChrootHostDirectoryDraft.Pick) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (draft.pending !== request) return@rememberLauncherForActivityResult
        if (uri == null) {
            draft.finish(request)
        } else {
            scope.launch {
                try {
                    val directory = withContext(Dispatchers.IO) { ChrootHostDirectories.select(context, uri, request.readOnly) }
                    draft.accept(request, directory, context.applicationInfo.uid)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    draft.finish(request, R.string.container_chroot_host_pick_failed)
                }
            }
        }
    }
    DisposableEffect(request) { onDispose { draft.finish(request) } }
    LaunchedEffect(request) {
        if (draft.pending !== request) return@LaunchedEffect
        try {
            launcher.launch(null)
        } catch (_: android.content.ActivityNotFoundException) {
            draft.finish(request, R.string.container_chroot_host_picker_missing)
        } catch (_: SecurityException) {
            draft.finish(request, R.string.container_chroot_host_pick_failed)
        }
    }
}

@Composable
internal fun chrootMountLabel(source: String, target: String, readOnly: Boolean): String = stringResource(
    if (readOnly) R.string.container_chroot_mount_read_only else R.string.container_chroot_mount_read_write, source, target
)

internal class HostDirectoryReview(val existing: List<ChrootHostDirectory>, val selected: List<ChrootHostDirectory>) {
    suspend fun firstInaccessible(context: Context): ChrootHostDirectory? = withContext(Dispatchers.IO) {
        fun check(entries: List<ChrootHostDirectory>, verify: (Context, ChrootHostDirectory) -> Unit) = entries.firstOrNull {
            try {
                verify(context, it)
                false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                true
            }
        }
        check(existing, ChrootHostDirectories::verify) ?: check(selected, ChrootHostDirectories::verifySelection)
    }

    @StringRes
    fun persistIfCurrent(
        current: () -> Boolean,
        verifyExisting: (ChrootHostDirectory) -> Unit,
        persistSelected: (List<ChrootHostDirectory>) -> Unit
    ): Int? {
        if (!current()) return R.string.container_chroot_summary_stale
        try {
            existing.forEach(verifyExisting)
            if (!current()) return R.string.container_chroot_summary_stale
            if (selected.isNotEmpty()) persistSelected(selected)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return R.string.container_chroot_host_save_failed
        }
        return if (current()) null else R.string.container_chroot_summary_stale
    }
}
