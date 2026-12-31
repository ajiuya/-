package com.aicode.feature.settings.presentation.component

import android.app.Activity
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.semantics.Role
import com.aicode.R
import com.aicode.core.ui.AppSwitch
import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import com.aicode.feature.agent.domain.container.chroot.ChrootHostDirectories
import com.aicode.feature.agent.domain.container.chroot.ChrootHostMountPolicy.MAX_DIRECTORIES
import compose.icons.FeatherIcons
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Trash2
import java.io.IOException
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
    class Pick(val readOnly: Boolean, val original: ChrootHostDirectory? = null)

    private val selectedHere = mutableSetOf<ChrootHostDirectory>()

    fun freezeForSave(submitted: List<ChrootHostDirectory>): HostDirectoryReview {
        val (selected, existing) = submitted.partition { it in selectedHere && it in directories }
        return HostDirectoryReview(existing, selected)
    }

    var directories by mutableStateOf(initial.toList())
        private set
    var pending by mutableStateOf<Pick?>(null)
        private set
    private class Failure(@StringRes val message: Int, val directory: ChrootHostDirectory?)
    private var failure by mutableStateOf<Failure?>(null)
    val error get() = failure?.message
    val errorDirectory get() = failure?.directory

    fun start(readOnly: Boolean) {
        if (pending != null || directories.size >= MAX_DIRECTORIES) return
        failure = null
        pending = Pick(readOnly)
    }

    fun setWritable(directory: ChrootHostDirectory, writable: Boolean) {
        if (pending != null || directory !in directories || directory.readOnly == !writable) return
        failure = null
        if (writable) {
            pending = Pick(readOnly = false, original = directory)
        } else {
            val readOnly = directory.copy(readOnly = true)
            if (selectedHere.remove(directory)) selectedHere.add(readOnly)
            directories = directories.map { if (it == directory) readOnly else it }
        }
    }

    fun finish(request: Pick, @StringRes failure: Int? = null) {
        if (pending !== request) return
        this.failure = failure?.let { Failure(it, request.original) }
        pending = null
    }

    fun fail(request: Pick, cause: Exception) {
        val message = when (cause) {
            is CancellationException -> throw cause
            is ChrootHostDirectories.MissingGrant -> R.string.container_chroot_host_grant_missing
            is ChrootHostDirectories.ReadOnlyVolume -> R.string.container_chroot_host_volume_read_only
            is IOException, is SecurityException -> R.string.container_chroot_host_access_denied
            else -> R.string.container_chroot_host_pick_failed
        }
        finish(request, message)
    }

    fun accept(request: Pick, directory: ChrootHostDirectory, uid: Int) {
        if (pending !== request) return
        if (directory.readOnly != request.readOnly) {
            finish(request, R.string.container_chroot_host_pick_failed)
            return
        }
        val original = request.original
        val updated = if (original == null) {
            directories + directory
        } else {
            if (original !in directories || directory != original.copy(readOnly = false)) {
                finish(request, R.string.container_chroot_host_wrong_folder)
                return
            }
            directories.map { if (it == original) directory else it }
        }
        if (!validHostDirectoryList(updated, uid)) {
            finish(request, R.string.container_chroot_host_list_invalid)
            return
        }
        if (original != null) selectedHere.remove(original)
        selectedHere.add(directory)
        directories = updated
        finish(request)
    }

    fun remove(directory: ChrootHostDirectory) {
        if (pending != null) return
        selectedHere.remove(directory)
        directories = directories - directory
        failure = null
    }
}

@Composable
internal fun ChrootHostDirectoryEditor(draft: ChrootHostDirectoryDraft, enabled: Boolean, listValid: Boolean) {
    val request = draft.pending
    var writable by remember { mutableStateOf(false) }
    val canEdit = enabled && request == null
    val canAdd = canEdit && draft.directories.size < MAX_DIRECTORIES
    SettingsGroupHeader(stringResource(R.string.container_chroot_host_directories))
    SettingsGroup {
        if (draft.directories.isEmpty()) {
            SettingsRow(title = stringResource(R.string.container_chroot_host_empty))
        } else {
            draft.directories.forEachIndexed { index, directory ->
                if (index > 0) SettingsDivider()
                SettingsRow(
                    title = stringResource(R.string.container_chroot_host_writable),
                    subtitle = chrootMountLabel(directory.sourcePath, directory.targetPath, directory.readOnly),
                    enabled = canEdit,
                    modifier = Modifier.toggleable(value = !directory.readOnly, enabled = canEdit && listValid, role = Role.Switch) {
                        if (canEdit && listValid) draft.setWritable(directory, it)
                    },
                    trailing = {
                        AppSwitch(checked = !directory.readOnly, onCheckedChange = null, enabled = canEdit && listValid)
                        IconButton(onClick = { draft.remove(directory) }, enabled = canEdit) {
                            Icon(FeatherIcons.Trash2, stringResource(R.string.container_chroot_host_remove, directory.targetPath))
                        }
                    }
                )
                if (directory == draft.errorDirectory) draft.error?.let { HostDirectoryMessage(it) }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = stringResource(R.string.container_chroot_host_next_writable),
            subtitle = stringResource(R.string.container_chroot_host_mode_hint),
            enabled = canAdd,
            modifier = Modifier.toggleable(value = writable, enabled = canAdd, role = Role.Switch) {
                if (canAdd) writable = it
            },
            trailing = { AppSwitch(checked = writable, onCheckedChange = null, enabled = canAdd) }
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
    val message = draft.error?.takeIf { draft.errorDirectory == null } ?: R.string.container_chroot_host_list_invalid.takeUnless { listValid }
    if (message != null) HostDirectoryMessage(message)
}

@Composable
private fun HostDirectoryMessage(@StringRes message: Int) {
    val colors = MaterialTheme.colorScheme
    Text(stringResource(message), style = MaterialTheme.typography.bodySmall,
        color = if (message == R.string.container_chroot_host_pick_cancelled) colors.onSurfaceVariant else colors.error)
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
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (draft.pending !== request) return@rememberLauncherForActivityResult
        val data = result.data
        val uri = data?.data
        when {
            result.resultCode == Activity.RESULT_CANCELED -> draft.finish(request, R.string.container_chroot_host_pick_cancelled)
            result.resultCode != Activity.RESULT_OK || data == null || uri == null -> draft.finish(request, R.string.container_chroot_host_pick_failed)
            request.original != null && uri.toString() != request.original.treeUri ->
                draft.finish(request, R.string.container_chroot_host_wrong_folder)
            else -> scope.launch {
                try {
                    val directory = withContext(Dispatchers.IO) {
                        ChrootHostDirectories.select(context, uri, request.readOnly, data.flags)
                    }
                    draft.accept(request, directory, context.applicationInfo.uid)
                } catch (failure: Exception) {
                    draft.fail(request, failure)
                }
            }
        }
    }
    DisposableEffect(request) { onDispose { draft.finish(request) } }
    LaunchedEffect(request) {
        if (draft.pending !== request) return@LaunchedEffect
        try {
            val initialUri = request.original?.treeUri?.let(Uri::parse)
            val intent = ActivityResultContracts.OpenDocumentTree().createIntent(context, initialUri)
                .addFlags(ChrootHostDirectories.pickerFlags(request.readOnly))
            launcher.launch(intent)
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
