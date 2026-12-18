package com.aicode.feature.terminal.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerInitState
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.chroot.ChrootMobileBuildSyncException
import com.aicode.feature.agent.domain.container.runtime.MobileBuildRecovery
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.terminal.data.repository.TerminalTaskHistoryRepository
import com.aicode.feature.terminal.domain.RemoteTerminalSessionManager
import com.aicode.feature.terminal.domain.TerminalTaskRecord
import com.aicode.feature.terminal.domain.TerminalTaskScopeResolver
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.terminal.domain.TerminalSessionManager
import com.aicode.feature.terminal.domain.TerminalTab
import com.aicode.feature.terminal.presentation.component.TerminalKeyModifiers
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import com.aicode.feature.terminal.data.repository.TerminalSettings
import com.aicode.feature.terminal.data.repository.TerminalSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 终端页的薄观察层。
 *
 * 会话的所有权在 [TerminalSessionManager]（Singleton），本 ViewModel 只转发 UI 操作并暴露其状态流，
 * **不持有也不销毁任何会话**——这正是「常驻后台」的关键：离开终端页导致本 VM onCleared 时，
 * 会话仍由管理器持有、继续在后台运行，下次回到终端页直接复用。
 */
@HiltViewModel
class TerminalViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val localManager: TerminalSessionManager,
    private val remoteManager: RemoteTerminalSessionManager,
    private val modeHolder: ExecutionModeHolder,
    private val containerEngine: LinuxContainerEngine,
    private val terminalSettingsRepository: TerminalSettingsRepository,
    private val historyRepository: TerminalTaskHistoryRepository,
    private val historyScopeResolver: TerminalTaskScopeResolver,
    private val workspaceRepository: WorkspaceRepository,
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val remoteConnection: RemoteSshConnection
) : ViewModel() {

    private companion object { const val TAG = "TerminalViewModel" }

    private fun isRemote() = modeHolder.currentMode() == ExecutionMode.REMOTE_SSH

    /** 当前是否远程 SSH 模式（UI 据此隐藏本地容器专属入口，如环境工具）。 */
    val isRemoteMode: Boolean get() = isRemote()
    val executionMode: StateFlow<ExecutionMode> = modeHolder.mode

    private val _historyState = MutableStateFlow(TerminalHistoryUiState())
    val historyState: StateFlow<TerminalHistoryUiState> = _historyState.asStateFlow()
    private var historyJob: Job? = null

    private data class HistoryEnvironment(
        val mode: ExecutionMode,
        val modeRevision: Long,
        val workspace: WorkspaceRepository.Selection,
        val profileRevision: Long,
        val profile: ContainerProfile
    )

    private fun HistoryEnvironment.isCurrent(): Boolean =
        mode == modeHolder.currentMode() && modeRevision == modeHolder.modeSelectionRevision &&
            workspace === workspaceRepository.selection.value &&
            profileRevision == containerSettingsRepository.activeProfileSelectionRevision

    fun showHistory() {
        if (isRemote() || _historyState.value.visible) return
        _historyState.value = TerminalHistoryUiState(visible = true, loading = true)
        historyJob = viewModelScope.launch {
            try {
                combine(
                    modeHolder.mode,
                    modeHolder.modeSelectionRevisions,
                    workspaceRepository.selection,
                    containerSettingsRepository.activeProfileSelectionRevisions,
                    containerSettingsRepository.activeProfileFlow
                ) { mode, modeRevision, workspace, profileRevision, profile ->
                    HistoryEnvironment(mode, modeRevision, workspace, profileRevision, profile)
                }.collectLatest { environment ->
                    _historyState.value = TerminalHistoryUiState(visible = true, loading = true)
                    if (environment.mode != ExecutionMode.LOCAL_PROOT) {
                        _historyState.value = TerminalHistoryUiState(visible = true, unavailable = true)
                        return@collectLatest
                    }
                    try {
                        val scope = historyScopeResolver.capture()
                        if (!environment.isCurrent()) return@collectLatest
                        if (scope == null || environment.workspace.workspace == null ||
                            scope.profileId != environment.profile.id) {
                            _historyState.value = TerminalHistoryUiState(visible = true, unavailable = true)
                            return@collectLatest
                        }
                        coroutineScope {
                            launch { historyRepository.load() }
                            historyRepository.state.collect { saved ->
                                if (!environment.isCurrent()) {
                                    _historyState.value = TerminalHistoryUiState(visible = true, loading = true)
                                    return@collect
                                }
                                val currentScope = historyScopeResolver.capture()
                                if (!environment.isCurrent() || currentScope != scope) {
                                    _historyState.value = TerminalHistoryUiState(visible = true, unavailable = true)
                                    return@collect
                                }
                                val records = saved.records.filter { it.scope == scope }
                                    .sortedWith(compareByDescending<TerminalTaskRecord> { it.startedAt }.thenBy { it.historyId })
                                val selectedId = _historyState.value.selectedHistoryId
                                    ?.takeIf { id -> records.any { it.historyId == id } }
                                _historyState.value = TerminalHistoryUiState(
                                    visible = true,
                                    loading = !saved.loaded && saved.error == null,
                                    storageError = saved.error != null,
                                    records = records,
                                    selectedHistoryId = selectedId
                                )
                            }
                        }
                    } catch (_: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        _historyState.value = TerminalHistoryUiState(visible = true, unavailable = true)
                    } catch (_: Exception) {
                        _historyState.value = TerminalHistoryUiState(visible = true, storageError = true)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _historyState.value = TerminalHistoryUiState(visible = true, storageError = true)
            }
        }
    }

    fun hideHistory() {
        historyJob?.cancel()
        historyJob = null
        _historyState.value = TerminalHistoryUiState()
    }

    fun selectHistory(historyId: String) {
        val state = _historyState.value
        if (state.visible && state.records.any { it.historyId == historyId }) {
            _historyState.value = state.copy(selectedHistoryId = historyId)
        }
    }

    fun backToHistoryList() {
        _historyState.value = _historyState.value.copy(selectedHistoryId = null)
    }

    /** 容器准备阶段的整体状态：仅用于首个标签创建前的 Loading/Error 提示。 */
    sealed interface PrepareState {
        data object Loading : PrepareState
        data object Ready : PrepareState
        data class Error(
            val message: String,
            val recovery: MobileBuildRecovery? = null,
            val mobileBuildFailure: Boolean = recovery != null
        ) : PrepareState
    }

    private val _prepareState = MutableStateFlow<PrepareState>(PrepareState.Loading)
    val prepareState: StateFlow<PrepareState> = _prepareState.asStateFlow()

    /** 正在新建标签：SSH 模式下建立 shell channel 需等服务器响应，UI 据此显示等待动画并拦截重复点击。 */
    private val _creatingTab = MutableStateFlow(false)
    val creatingTab: StateFlow<Boolean> = _creatingTab.asStateFlow()

    internal class StartupError(val message: String, val recovery: MobileBuildRecovery? = null)

    private val _terminalStartupError = MutableStateFlow<StartupError?>(null)
    internal val terminalStartupError = _terminalStartupError.asStateFlow()

    internal fun clearTerminalStartupError(error: StartupError) {
        _terminalStartupError.compareAndSet(error, null)
    }

    // Closing the workbench pane retires its prompts without cancelling the terminal handoff.
    private var activeScreen: Any? = Any()

    internal fun onTerminalScreenOpened() {
        if (activeScreen == null) activeScreen = Any()
    }

    internal fun onTerminalScreenClosed() {
        activeScreen = null
        _terminalStartupError.value = null
        val error = _prepareState.value as? PrepareState.Error
        if (error?.mobileBuildFailure == true) _prepareState.value = PrepareState.Ready
        hideHistory()
    }

    /** 容器初始化实时进度（解压/部署/装包），Loading 阶段用它展示细粒度文案。 */
    val containerInit: StateFlow<ContainerInitState> = containerEngine.initProgress

    val tabs get() = if (isRemote()) remoteManager.tabs else localManager.tabs
    val activeTabId get() = if (isRemote()) remoteManager.activeTabId else localManager.activeTabId
    val revision get() = if (isRemote()) remoteManager.revision else localManager.revision

    /** 额外按键行驱动的虚拟修饰键，供 TerminalView 读取。 */
    val modifiers = TerminalKeyModifiers()

    val terminalSettings: StateFlow<TerminalSettings> = terminalSettingsRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TerminalSettings())

    internal fun setAdaptiveWifi(tab: TerminalTab, enabled: Boolean) {
        if (modeHolder.currentMode() == ExecutionMode.LOCAL_PROOT) localManager.setAdaptiveWifi(tab, enabled)
    }

    internal fun setLongTaskProtection(tab: TerminalTab, enabled: Boolean) {
        if (modeHolder.currentMode() == ExecutionMode.LOCAL_PROOT) localManager.setLongTaskProtection(tab, enabled)
    }

    fun setTheme(themeId: String) {
        viewModelScope.launch { terminalSettingsRepository.setThemeId(themeId) }
    }

    fun setFontSize(sizeSp: Int) {
        viewModelScope.launch { terminalSettingsRepository.setFontSizeSp(sizeSp) }
    }

    fun setCursorStyle(style: Int) {
        viewModelScope.launch { terminalSettingsRepository.setCursorStyle(style) }
    }

    fun setFontPath(path: String) {
        viewModelScope.launch { terminalSettingsRepository.setFontPath(path) }
    }

    private data class PrepareEnvironment(
        val mode: ExecutionMode,
        val modeRevision: Long,
        val workspace: WorkspaceRepository.Selection,
        val profileRevision: Long?,
        val profileConfigurationRevision: Long?,
        val connectionState: ConnectionState?,
        val identity: RemoteConnectionIdentity?
    )

    private var prepareEnvironment: PrepareEnvironment? = null
    private var requestGeneration = 0L
    private var prepareJob: Job? = null
    private var createJob: Job? = null

    private fun capturePrepareEnvironment(): PrepareEnvironment {
        val mode = modeHolder.currentMode()
        val remote = mode == ExecutionMode.REMOTE_SSH
        return PrepareEnvironment(
            mode,
            modeHolder.modeSelectionRevision,
            workspaceRepository.selection.value,
            if (remote) null else containerSettingsRepository.activeProfileSelectionRevision,
            if (remote) null else containerSettingsRepository.profileConfigurationRevision,
            if (remote) remoteConnection.connectionState.value else null,
            if (remote) remoteConnection.identityState.value else null
        )
    }

    private fun isCurrent(environment: PrepareEnvironment, generation: Long): Boolean =
        generation == requestGeneration && environment == prepareEnvironment &&
            environment == capturePrepareEnvironment()

    init {
        viewModelScope.launch {
            val profileChanges = combine(
                containerSettingsRepository.activeProfileSelectionRevisions,
                containerSettingsRepository.profileConfigurationRevisions
            ) { selection, configuration -> selection to configuration }
            val connectionChanges = combine(
                remoteConnection.connectionState,
                remoteConnection.identityState
            ) { state, identity -> state to identity }
            combine(
                modeHolder.mode,
                modeHolder.modeSelectionRevisions,
                workspaceRepository.selection,
                profileChanges,
                connectionChanges
            ) { mode, modeRevision, workspace, profile, connection ->
                val remote = mode == ExecutionMode.REMOTE_SSH
                PrepareEnvironment(
                    mode, modeRevision, workspace,
                    if (remote) null else profile.first,
                    if (remote) null else profile.second,
                    if (remote) connection.first else null,
                    if (remote) connection.second else null
                )
            }.distinctUntilChanged().collect { environment ->
                if (environment != prepareEnvironment) startPreparation(environment)
            }
        }
    }

    /** 进入终端页：确保至少有一个标签（首次会解压容器或连 SSH）。 */
    fun prepare() {
        val environment = capturePrepareEnvironment()
        if (environment == prepareEnvironment &&
            (prepareJob?.isActive == true || createJob?.isActive == true || _prepareState.value == PrepareState.Ready)) {
            return
        }
        startPreparation(environment)
    }

    private fun startPreparation(environment: PrepareEnvironment) {
        if (environment != capturePrepareEnvironment()) return
        val generation = ++requestGeneration
        val screen = activeScreen
        prepareEnvironment = environment
        prepareJob?.cancel()
        createJob?.cancel()
        _terminalStartupError.value = null
        prepareJob = null
        createJob = null
        _creatingTab.value = false
        if (!isCurrent(environment, generation)) return
        if (environment.mode == ExecutionMode.REMOTE_SSH &&
            (environment.connectionState == ConnectionState.FAILED || environment.connectionState == ConnectionState.DISCONNECTED)) {
            val message = context.getString(R.string.chat_remote_connect_failed)
            if (isCurrent(environment, generation)) _prepareState.value = PrepareState.Error(message)
            return
        }
        _prepareState.value = PrepareState.Loading
        if (environment.mode == ExecutionMode.REMOTE_SSH &&
            (environment.connectionState != ConnectionState.CONNECTED || environment.identity == null)) {
            return
        }
        prepareJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!isCurrent(environment, generation)) return@launch
                if (environment.mode == ExecutionMode.REMOTE_SSH) {
                    remoteManager.ensureInitialTab()
                } else {
                    localManager.ensureInitialTab()
                }
                currentCoroutineContext().ensureActive()
                if (isCurrent(environment, generation)) _prepareState.value = PrepareState.Ready
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (isCurrent(environment, generation)) {
                    FileLogger.e(TAG, "终端准备失败", e)
                    _prepareState.value = if (e is ChrootMobileBuildSyncException && (screen == null || screen !== activeScreen)) {
                        PrepareState.Ready
                    } else {
                        PrepareState.Error(
                            e.message ?: context.getString(R.string.terminal_prepare_error_unknown),
                            (e as? ChrootMobileBuildSyncException)?.recovery,
                            mobileBuildFailure = e is ChrootMobileBuildSyncException
                        )
                    }
                }
            }
        }
        prepareJob?.start()
    }

    fun newTab() {
        val environment = capturePrepareEnvironment()
        if (environment != prepareEnvironment || _prepareState.value != PrepareState.Ready) {
            prepare()
            return
        }
        createTab(environment)
    }

    internal fun openMobileBuildRecovery(recovery: MobileBuildRecovery) {
        val environment = capturePrepareEnvironment()
        if (activeScreen == null || environment.mode != ExecutionMode.LOCAL_PROOT || environment != prepareEnvironment) return
        when (val state = _prepareState.value) {
            PrepareState.Loading -> return
            PrepareState.Ready -> if (_terminalStartupError.value?.recovery !== recovery) return
            is PrepareState.Error -> if (state.recovery !== recovery) return
        }
        createTab(environment, recovery)
    }

    private fun createTab(environment: PrepareEnvironment, recovery: MobileBuildRecovery? = null) {
        if (_creatingTab.value || prepareJob?.isActive == true || createJob?.isActive == true) return
        val generation = requestGeneration
        if (!isCurrent(environment, generation)) return
        val screen = activeScreen
        val firstFailure = _prepareState.value as? PrepareState.Error
        if (firstFailure != null) _prepareState.value = firstFailure.copy(recovery = null)
        _terminalStartupError.value = null
        _creatingTab.value = true
        createJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!isCurrent(environment, generation)) return@launch
                when {
                    recovery != null -> localManager.createMobileBuildRecoveryTab(recovery)
                    environment.mode == ExecutionMode.REMOTE_SSH -> remoteManager.createInteractiveTab()
                    else -> localManager.createInteractiveTab()
                }
                currentCoroutineContext().ensureActive()
                if (firstFailure != null && isCurrent(environment, generation)) _prepareState.value = PrepareState.Ready
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is CancellationException && recovery == null) throw e
                if (isCurrent(environment, generation)) {
                    FileLogger.e(TAG, "新建标签失败", e)
                    if (screen == null || screen !== activeScreen) {
                        if (firstFailure != null) _prepareState.value = PrepareState.Ready
                    } else if (recovery != null) {
                        val message = context.getString(R.string.mobile_build_recovery_failed)
                        if (firstFailure != null) _prepareState.value = PrepareState.Error(message, mobileBuildFailure = true)
                        else _terminalStartupError.value = StartupError(message)
                    } else if (e is ChrootMobileBuildSyncException) {
                        _terminalStartupError.value = StartupError(
                            e.message ?: context.getString(R.string.mobile_build_chroot_sync_failed), e.recovery
                        )
                    }
                }
            } finally {
                if (isCurrent(environment, generation)) _creatingTab.value = false
            }
        }
        createJob?.start()
    }

    fun activate(id: String) = if (isRemote()) remoteManager.activate(id) else localManager.activate(id)

    fun closeTab(id: String) = if (isRemote()) remoteManager.closeTab(id) else localManager.closeTab(id)

    /** 关闭所有终端标签（切换工作区前调用）。 */
    fun closeAllTabs() {
        (if (isRemote()) remoteManager.tabs else localManager.tabs).value.map { it.id }.forEach { closeTab(it) }
    }

    /** 向当前活动标签写入文本（额外按键行：方向键/Tab 等）。 */
    fun write(text: String) = if (isRemote()) remoteManager.writeToActive(text) else localManager.writeToActive(text)

    /** 向当前活动标签写入原始字节（发送控制字符，如 Ctrl-C=0x03、Ctrl-D=0x04）。 */
    fun writeBytes(vararg bytes: Int) = if (isRemote()) remoteManager.writeBytesToActive(*bytes) else localManager.writeBytesToActive(*bytes)

    // 注意：故意不在 onCleared 里销毁会话——会话归 Singleton 管理器所有，需常驻后台。
}

data class TerminalHistoryUiState(
    val visible: Boolean = false,
    val loading: Boolean = false,
    val unavailable: Boolean = false,
    val storageError: Boolean = false,
    val records: List<TerminalTaskRecord> = emptyList(),
    val selectedHistoryId: String? = null
) {
    val selectedRecord: TerminalTaskRecord?
        get() = records.firstOrNull { it.historyId == selectedHistoryId }
}
