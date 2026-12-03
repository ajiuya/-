package com.aicode.feature.workspace.presentation

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

internal val Workspace.presentationKey: String
    get() = ref?.stableKey ?: listOf(type.name, backendId.orEmpty(), instanceId.orEmpty(), id, path)
        .joinToString("") { "${it.length}:$it" }

internal fun sameWorkspace(left: Workspace?, right: Workspace?): Boolean =
    left != null && right != null && left.presentationKey == right.presentationKey

@HiltViewModel
class WorkspaceViewModel @Inject constructor(
    private val repository: WorkspaceRepository,
    private val executionModeHolder: ExecutionModeHolder,
    private val backendRegistry: ExecutionBackendRegistry = ExecutionBackendRegistry()
) : ViewModel() {

    val workspaces: StateFlow<List<Workspace>> = repository.workspaces
    val current: StateFlow<Workspace?> = repository.current
    val selection: StateFlow<WorkspaceRepository.Selection> = repository.selection
    val initialized: StateFlow<Boolean> = repository.initialized
    val initializing: StateFlow<Boolean> = repository.initializing
    private val mutableOperationError = MutableStateFlow<Int?>(null)
    val operationError: StateFlow<Int?> = mutableOperationError.asStateFlow()

    fun consumeOperationError() { mutableOperationError.value = null }

    /** 本地执行模式（非远程 SSH）：本地模式下才可添加外部本地目录工作区。 */
    val isLocalMode: StateFlow<Boolean> = combine(executionModeHolder.mode, backendRegistry.activeBackend) { mode, backend ->
        mode != ExecutionMode.REMOTE_SSH && backend?.id == ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 远程工作区初始化失败提示（根路径/默认工作区创建失败）。 */
    val initError: StateFlow<String?> = repository.initError

    /** 添加外部本地工作区失败提示（目录不可写/无法解析等）。 */
    val addError: StateFlow<String?> = repository.addError
    val externalWarningDismissed: StateFlow<Boolean> = repository.externalWarningDismissed
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 移除外部本地工作区时是否一并删除其聊天记录（用于删除确认文案）。 */
    val deleteExternalWorkspaceSessions: StateFlow<Boolean> = repository.deleteExternalWorkspaceSessionsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 消费初始化错误提示，避免重复弹 Toast。 */
    fun consumeInitError() {
        repository.consumeInitError()
    }

    /** 消费添加外部工作区失败提示，避免重复弹 Toast。 */
    fun consumeAddError() {
        repository.consumeAddError()
    }

    init {
        viewModelScope.launch {
            repository.initializationChanges.collectLatest { initializeWorkspace() }
        }
    }

    private suspend fun initializeWorkspace() {
        try {
            repository.initialize()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }

    fun retryInitialization() = viewModelScope.launch { initializeWorkspace() }

    fun selectWorkspace(target: Workspace, onResult: (Boolean) -> Unit = {}) = viewModelScope.launch {
        try {
            repository.selectWorkspace(target)
            onResult(true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableOperationError.value = R.string.workspace_operation_failed
            onResult(false)
        }
    }

    fun selectWorkspace(name: String) = viewModelScope.launch {
        try { repository.selectWorkspace(name) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { mutableOperationError.value = R.string.workspace_operation_failed }
    }

    internal fun captureManagedSelection(selection: WorkspaceRepository.Selection): () -> Unit =
        repository.captureManagedSelection(selection)

    internal suspend fun selectManagedWorkspace(
        target: Workspace,
        expectedSelectionId: String,
        checkCurrent: () -> Unit = {}
    ): WorkspaceRepository.Selection = repository.selectManagedWorkspace(target, expectedSelectionId, checkCurrent)

    fun createWorkspace(name: String, onResult: (Workspace?) -> Unit = {}) = viewModelScope.launch {
        val ws = runCatching { repository.createWorkspace(name) }.getOrNull()
        onResult(ws)
    }

    /** 打开面板前刷新外部工作区可用性（存储卡拔插后列表与当前选中及时更新）。 */
    fun refreshAvailability() = viewModelScope.launch {
        runCatching { repository.refreshAvailability() }
    }

    fun setExternalWarningDismissed(dismissed: Boolean) = viewModelScope.launch {
        runCatching { repository.setExternalWarningDismissed(dismissed) }
    }

    /** 注册用户所选设备目录为外部本地工作区，不自动切换；切换由调用方走确认流程。 */
    fun addExternalWorkspace(uri: Uri, onResult: (Workspace?) -> Unit = {}) = viewModelScope.launch {
        val ws = runCatching { repository.addExternalWorkspace(uri) }.getOrNull()
        onResult(ws)
    }

    fun deleteWorkspace(target: Workspace) = viewModelScope.launch {
        try { repository.deleteWorkspace(target) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { mutableOperationError.value = R.string.workspace_operation_failed }
    }

    fun deleteWorkspace(name: String) = viewModelScope.launch {
        try { repository.deleteWorkspace(name) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { mutableOperationError.value = R.string.workspace_operation_failed }
    }
}
