package com.aicode.feature.workspace.data.repository

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.RemoteConnectionConfig
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.acquireSshResource
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.credentials.data.CredentialInjectSettingsRepository
import com.aicode.feature.credentials.domain.repository.CredentialRepository
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.workspace.domain.PathHomeResolver
import com.aicode.feature.workspace.domain.UriPathResolver
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.tool.browser.BrowserWorkspaceState
import com.aicode.feature.agent.domain.tool.browser.BrowserWorkspaceToken
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.plugin.runtime.PluginExecutionBackendAdapter
import com.aicode.feature.plugin.runtime.PluginHostGateway
import com.aicode.feature.plugin.runtime.PluginWorkspaceRegistry
import javax.inject.Provider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.util.UUID
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import javax.inject.Inject
import javax.inject.Singleton

private val Context.workspaceDataStore by preferencesDataStore(
    name = "workspace_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 管理 App 内的"工作区/项目"。
 *
 * **本地模式**：所有项目放在内部私有目录 `filesDir/projects/<name>` 下——ext4 真实路径，
 * [java.io.File] 工具与 PRoot 容器挂载都能直接使用，无需运行时存储权限，且支持 symlink。
 *
 * **远程模式**：工作区 = 远程 SSH 服务器上 `remoteWorkspacePath` 下的子文件夹。
 * 列表/新建/删除通过 SFTP 操作远程目录，[Workspace.path] 为远程绝对路径。
 *
 * 当前选中的工作区名持久化在 DataStore 中，重启后保留（本地/远程共用同一份名字）。
 */
@Singleton
class WorkspaceRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val executionModeHolder: ExecutionModeHolder,
    private val remoteSshConnection: RemoteSshConnection,
    private val pathHomeResolver: PathHomeResolver,
    private val sessionUseCase: SessionUseCase,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val credentialInjectSettings: CredentialInjectSettingsRepository,
    private val credentialRepository: CredentialRepository,
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val backendRegistry: Provider<ExecutionBackendRegistry>? = null,
    private val pluginWorkspaces: Provider<PluginWorkspaceRegistry>? = null,
    private val pluginGateway: Provider<PluginHostGateway>? = null
) {
    /** 校验失败时给 UI 的提示文案（如目录不可写/无法解析），消费后置 null。 */
    private val _addError = MutableStateFlow<String?>(null)
    val addError: StateFlow<String?> = _addError.asStateFlow()

    /** UI 消费添加失败提示后调用，清除待展示的文案。 */
    fun consumeAddError() {
        _addError.value = null
    }

    companion object {
        private const val TAG = "WorkspaceRepository"
        private const val DEFAULT_WORKSPACE = "default"
        private val json = Json { ignoreUnknownKeys = true }

        /** 外部工作区记录 → 工作区列表；[isDir] 判定目录当前是否存在，决定 available。 */
        internal fun mapExternalWorkspaces(
            records: List<ExternalWorkspaceRecord>,
            isDir: (String) -> Boolean
        ): List<Workspace> = records.map { rec ->
            Workspace(
                name = rec.name,
                path = rec.path,
                type = WorkspaceType.EXTERNAL_LOCAL,
                available = isDir(rec.path)
            )
        }

        /** 生成不与现有工作区重名的目录名，冲突时追加 " (n)" 后缀。 */
        internal fun uniqueName(base: String, existing: Set<String>): String {
            if (base !in existing) return base
            var i = 2
            while ("$base ($i)" in existing) i++
            return "$base ($i)"
        }
    }

    private val currentNameKey = stringPreferencesKey("current_workspace_name")
    private val selectedPluginWorkspaceKey = stringPreferencesKey("plugin_workspace_ref")
    private var pluginReadyPublication: ExecutionBackendRegistry.Publication? = null
    private var pluginReadyRevision = -1L
    private var nativeReferenceProfileId: String? = null

    fun pluginLaunchRoot(): String = projectsRoot.canonicalPath

    internal val pluginLaunchProjects: File get() = File(context.filesDir, "projects")

    fun currentWorkspaceRef(): WorkspaceRef? = _current.value?.let(::referenceOf)

    internal fun referenceOf(workspace: Workspace): WorkspaceRef? {
        workspace.ref?.let { return it }
        if (workspace.type == WorkspaceType.PLUGIN) return null
        return if (workspace.type == WorkspaceType.REMOTE) {
            val config = remoteSshConnection.config ?: return null
            WorkspaceRef.nativeSsh(config.host, config.port, config.username, workspace.path)
        } else {
            val profileId = nativeReferenceProfileId ?: return null
            WorkspaceRef.nativeLocal(profileId, workspace.path)
        }
    }

    private fun withReference(workspace: Workspace): Workspace =
        if (workspace.ref == null) workspace.copy(ref = referenceOf(workspace)) else workspace

    /**
     * 当前工作区名按模式分开存：本地沿用原 key，远程按服务器（host:port）单独存。
     * 共用一个 key 时，切到远程会把本地选中的工作区名覆盖成远程的，切回本地就丢了。
     */
    private fun currentNameKeyForMode(): androidx.datastore.preferences.core.Preferences.Key<String> {
        if (isLocal()) return currentNameKey
        val cfg = remoteSshConnection.config
        val suffix = if (cfg != null) "${cfg.host}:${cfg.port}" else ""
        return stringPreferencesKey("current_workspace_name_remote_$suffix")
    }
    private val externalWarningDismissedKey = booleanPreferencesKey("external_workspace_warning_dismissed")
    val externalWarningDismissed = context.workspaceDataStore.data
        .map { it[externalWarningDismissedKey] ?: false }

    suspend fun setExternalWarningDismissed(dismissed: Boolean) {
        context.workspaceDataStore.edit { it[externalWarningDismissedKey] = dismissed }
    }

    /** 外部本地工作区列表（用户所选设备目录），JSON 序列化持久化，重启保留。 */
    private val externalWorkspacesKey = stringPreferencesKey("external_workspaces")

    /**
     * 所有项目的父目录，固定用内部 filesDir（app 私有 ext4）。
     *
     * 必须是 ext4：外部私有目录（getExternalFilesDir）落在 emulated/FUSE 存储，内核拒绝
     * symlink()，npm/pnpm/yarn/git 建软链时会 `EACCES symlink` 而失败。filesDir 是 ext4，
     * symlink 原生可用，所有工具链零配置即可跑。对外可见性由 DocumentsProvider 暴露，不依赖物理位置。
     */
    private val projectsRoot: File by lazy {
        File(context.filesDir, "projects").apply { mkdirs() }
    }

    private val _workspaces = MutableStateFlow<List<Workspace>>(emptyList())
    val workspaces: StateFlow<List<Workspace>> = _workspaces.asStateFlow()

    /** 移除外部本地工作区时是否一并删除其聊天记录（供删除确认文案判断）。 */
    val deleteExternalWorkspaceSessionsFlow: Flow<Boolean> =
        generalSettingsRepository.deleteExternalWorkspaceSessionsFlow

    private val _current = MutableStateFlow<Workspace?>(null)
    val current: StateFlow<Workspace?> = _current.asStateFlow()

    class Selection internal constructor(val workspace: Workspace?) {
        val id: String = UUID.randomUUID().toString()
    }
    private val _selection = MutableStateFlow(Selection(null))
    internal val selection: StateFlow<Selection> = _selection.asStateFlow()

    private val browserWorkspace by lazy { backendRegistry?.get()?.browserWorkspaceState ?: BrowserWorkspaceState() }
    private val currentTransition = Mutex()
    private val selectionRequests = java.util.concurrent.atomic.AtomicLong()
    val browserWorkspaceToken: StateFlow<BrowserWorkspaceToken?> get() = browserWorkspace.token

    fun bindBrowserWorkspace(execution: WorkspaceExecutionContext): BrowserWorkspaceToken? = browserWorkspace.bind(execution)

    private suspend fun invalidateBrowserWorkspace() {
        browserWorkspace.invalidate()
        browserWorkspace.drainAndClear()
    }

    private suspend fun publishCurrent(
        workspace: Workspace?, forceSelection: Boolean = false, checkCurrent: () -> Unit = {}
    ) {
        checkCurrent()
        if (!forceSelection && _current.value == workspace) return
        invalidateBrowserWorkspace()
        synchronized(browserWorkspace.lock) {
            checkCurrent()
            _selection.value = Selection(workspace)
            _current.value = workspace
        }
    }

    private fun activateBrowserWorkspace() = synchronized(browserWorkspace.lock) {
        val selected = _selection.value
        val target = selected.workspace?.takeIf { it.available && _initialized.value } ?: return@synchronized
        val registry = backendRegistry?.get()
        val revision = registry?.selectionRevision
        val backend = registry?.activeBackend?.value
        val publication = backend?.let { registry?.publication(it.id) }
        if (registry != null && (publication == null || target.ref?.backendInstanceId != backend?.instanceId)) return@synchronized
        val native = readySource
        val plugin = pluginReadyPublication
        if (target.type == WorkspaceType.PLUGIN && plugin !== publication) return@synchronized
        val verify: () -> Unit = {
            if (_selection.value !== selected || !_initialized.value || registry?.selectionRevision != revision ||
                registry?.activeBackend?.value !== backend || pluginReadyPublication !== plugin ||
                (native == null && readySource != null || native != null && readySource?.sameSource(native) != true)) {
                throw CancellationException("Browser workspace source changed")
            }
            publication?.checkCurrent()
            native?.let(::checkInitializationSource)
        }
        browserWorkspace.activate(target.ref, selected, revision, publication, verify)
    }

    private class InitializationSource(
        val mode: ExecutionMode,
        val modeRevision: Long,
        val profile: ContainerProfileSnapshot,
        val remoteConfig: RemoteConnectionConfig?,
        val remoteIdentity: RemoteConnectionIdentity?,
        val backendRevision: Long?,
        val publication: ExecutionBackendRegistry.Publication?
    ) {
        fun sameSource(other: InitializationSource): Boolean = mode == other.mode && modeRevision == other.modeRevision &&
            profile.selectionRevision == other.profile.selectionRevision &&
            profile.configurationRevision == other.profile.configurationRevision && profile.activeProfile == other.profile.activeProfile &&
            remoteConfig == other.remoteConfig && remoteIdentity === other.remoteIdentity &&
            backendRevision == other.backendRevision && publication === other.publication
    }

    private class InitializationSelectionChanged : CancellationException("Workspace selection changed during initialization")

    private val initializationMutex = Mutex()
    private var initializationSource: InitializationSource? = null
    private var readySource: InitializationSource? = null
    private val _initialized = MutableStateFlow(false)
    val initialized: StateFlow<Boolean> = _initialized.asStateFlow()
    private val _initializing = MutableStateFlow(false)
    val initializing: StateFlow<Boolean> = _initializing.asStateFlow()
    private val remoteInitializationChanges = combine(
        containerSettingsRepository.activeProfileFlow, remoteSshConnection.identityState, remoteSshConnection.connectionState
    ) { profile, identity, state ->
        Triple(profile, identity, state)
    }.distinctUntilChanged()
    private val nativeInitializationChanges = combine(
        executionModeHolder.mode,
        executionModeHolder.modeSelectionRevisions,
        containerSettingsRepository.activeProfileSelectionRevisions,
        containerSettingsRepository.profileConfigurationRevisions,
        remoteInitializationChanges
    ) { mode, modeRevision, profileRevision, configurationRevision, remote ->
        listOf(mode, modeRevision, profileRevision, configurationRevision, remote)
    }.distinctUntilChanged()

    internal val initializationChanges: Flow<Any> = backendRegistry?.let { provider ->
        val directories = pluginWorkspaces?.get()?.workspacesByBackend ?: MutableStateFlow(emptyMap())
        combine(nativeInitializationChanges, provider.get().selectionRevisions, directories) { native, backend, metadata ->
            listOf(native, backend, metadata)
        }
    } ?: nativeInitializationChanges

    /** 初始化失败保留到重试；成功后的工作区回退提示可由 UI 消费。 */
    private val _initError = MutableStateFlow<String?>(null)
    val initError: StateFlow<String?> = _initError.asStateFlow()

    fun consumeInitError() {
        if (_initialized.value) _initError.value = null
    }

    suspend fun initialize() = initialize(forceRefresh = false)

    private suspend fun initialize(forceRefresh: Boolean) = withContext(Dispatchers.IO) {
        val registry = backendRegistry?.get()
        val selectedBackend = registry?.activeBackendId?.value
        val backendRevision = registry?.selectionRevision
        val publication = selectedBackend?.let { registry?.publication(it) }
        fun checkBackendSelection() {
            if (registry?.selectionRevision != backendRevision || registry?.activeBackendId?.value != selectedBackend) {
                throw CancellationException("Workspace initialization backend changed")
            }
            publication?.checkCurrent()
        }
        if (selectedBackend != null && selectedBackend !in setOf(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID)) {
            currentTransition.withLock {
                currentCoroutineContext().ensureActive()
                checkBackendSelection()
                browserWorkspace.drainAndClear()
                checkBackendSelection()
                initializePluginWorkspace(registry, selectedBackend, forceRefresh)
                browserWorkspace.drainAndClear()
                activateBrowserWorkspace()
            }
            return@withContext
        }
        val mode = executionModeHolder.currentMode()
        val modeRevision = executionModeHolder.modeSelectionRevision
        val profileRevision = containerSettingsRepository.activeProfileSelectionRevision
        val configurationRevision = containerSettingsRepository.profileConfigurationRevision
        val remoteConfig = if (mode == ExecutionMode.REMOTE_SSH) remoteSshConnection.config else null
        checkBackendSelection()
        val remoteIdentity = if (mode == ExecutionMode.REMOTE_SSH) remoteSshConnection.identityState.value else null
        currentTransition.withLock {
        initializationMutex.withLock initialization@ {
            currentCoroutineContext().ensureActive()
            checkBackendSelection()
            if (executionModeHolder.currentMode() != mode || executionModeHolder.modeSelectionRevision != modeRevision ||
                containerSettingsRepository.activeProfileSelectionRevision != profileRevision ||
                containerSettingsRepository.profileConfigurationRevision != configurationRevision) {
                throw CancellationException("Workspace initialization source changed")
            }
            if (mode == ExecutionMode.REMOTE_SSH) {
                if (remoteConfig != null && remoteSshConnection.config != remoteConfig) {
                    throw CancellationException("Workspace initialization SSH configuration changed")
                }
                remoteIdentity?.let(remoteSshConnection::checkIdentity)
            }
            browserWorkspace.drainAndClear()
            currentCoroutineContext().ensureActive()
            checkBackendSelection()
            pluginReadyPublication = null
            pluginReadyRevision = -1L
            val ready = readySource
            var ownsAttempt = forceRefresh || ready == null || ready.mode != mode || ready.modeRevision != modeRevision ||
                ready.profile.selectionRevision != profileRevision || ready.profile.configurationRevision != configurationRevision ||
                ready.remoteConfig != remoteConfig || ready.remoteIdentity !== remoteIdentity ||
                ready.backendRevision != backendRevision || ready.publication !== publication
            if (ownsAttempt) _initializing.value = true
            try {
                val profile = containerSettingsRepository.captureProfileSnapshot()
                nativeReferenceProfileId = profile.activeProfile.id
                val connectedIdentity = if (mode == ExecutionMode.REMOTE_SSH && remoteIdentity == null &&
                    remoteSshConnection.connectionState.value == ConnectionState.CONNECTED) remoteSshConnection.captureIdentity() else remoteIdentity
                var source = InitializationSource(mode, modeRevision, profile,
                    remoteConfig ?: if (mode == ExecutionMode.REMOTE_SSH) remoteSshConnection.config else null, connectedIdentity,
                    backendRevision, publication)
                if (source.profile.selectionRevision != profileRevision || source.profile.configurationRevision != configurationRevision) {
                    throw CancellationException("Workspace initialization profile changed")
                }
                checkInitializationSource(source)
                val sameReadySource = readySource?.sameSource(source) == true
                if (!forceRefresh && sameReadySource) return@initialization
                ownsAttempt = true
                _initializing.value = true
                if (!sameReadySource) {
                    _initialized.value = false
                    readySource = null
                    invalidateBrowserWorkspace()
                }
                if (initializationSource?.sameSource(source) != true) {
                    initializationSource = source
                    publishCurrent(null, forceSelection = true)
                    _workspaces.value = emptyList()
                }
                _initError.value = null
                if (mode == ExecutionMode.REMOTE_SSH && !sameReadySource) {
                    waitForConnection(source)
                    source = InitializationSource(mode, modeRevision, source.profile,
                        remoteSshConnection.config ?: throw IOException(context.getString(R.string.workspace_initialization_failed)),
                        source.remoteIdentity ?: remoteSshConnection.captureIdentity(), source.backendRevision, source.publication)
                    checkInitializationSource(source)
                    initializationSource = source
                    if (!ensureRemoteWorkspaceRoot(source)) {
                        throw IOException(context.getString(R.string.workspace_remote_root_create_failed))
                    }
                }
                var workspaces = loadInitializationWorkspaces(source)
                if (workspaces.none { it.available }) {
                    val fallbackName = uniqueName(DEFAULT_WORKSPACE, workspaces.map { it.name }.toSet())
                    checkInitializationSource(source)
                    if (mode == ExecutionMode.REMOTE_SSH) {
                        val root = remoteWorkspaceRoot(source)
                        if (execRemoteExit("mkdir -p ${shellQuote("$root/$fallbackName")}", source) != 0) {
                            throw IOException(context.getString(R.string.workspace_remote_default_create_failed))
                        }
                    } else {
                        val directory = File(projectsRoot, fallbackName)
                        if (!directory.isDirectory && !directory.mkdirs()) {
                            throw IOException(context.getString(R.string.workspace_initialization_failed))
                        }
                    }
                    workspaces = loadInitializationWorkspaces(source)
                }
                checkInitializationSource(source)
                val key = currentNameKeyForSource(source)
                val savedName = context.workspaceDataStore.data.first()[key]
                currentCoroutineContext().ensureActive()
                checkInitializationSource(source)
                val prepared = withTimeoutOrNull(10_000) {
                    val preparationContext = currentCoroutineContext()
                    var complete = false
                    var needsPreparation = !sameReadySource
                    while (!complete) {
                        preparationContext.ensureActive()
                        checkInitializationSource(source)
                        val selectionBeforePreparation = _selection.value
                        val previous = selectionBeforePreparation.workspace
                        val saved = savedName?.let { name -> workspaces.firstOrNull { it.name == name } }
                        val retained = previous?.let { current -> workspaces.firstOrNull { it.path == current.path && it.available } }
                        val target = retained ?: saved?.takeIf { it.available } ?: workspaces.firstOrNull { it.available }
                            ?: throw IOException(context.getString(R.string.workspace_initialization_failed))
                        val checkSelection = {
                            preparationContext.ensureActive()
                            checkInitializationSelection(source, selectionBeforePreparation)
                        }
                        try {
                            checkSelection()
                            if (previous?.ref != target.ref || previous?.path != target.path || needsPreparation) invalidateBrowserWorkspace()
                            checkSelection()
                            if (mode == ExecutionMode.REMOTE_SSH && (needsPreparation || previous?.path != target.path)) {
                                remoteSshConnection.updateWorkspaceSymlink(target.path, requireNotNull(source.remoteIdentity), checkSelection)
                                checkSelection()
                                syncRemoteCredentials(target.path, source, checkSelection)
                            }
                            checkSelection()
                            if (previous != null && retained == null) {
                                context.workspaceDataStore.edit { prefs ->
                                    checkSelection()
                                    prefs[key] = target.name
                                }
                                checkSelection()
                            }
                            val unavailable = previous?.takeIf { retained == null } ?: saved?.takeIf { !it.available }
                            completeInitialization(source, workspaces, selectionBeforePreparation, target, unavailable)
                            FileLogger.i(TAG, "工作区初始化完成，当前: ${target.name}")
                            complete = true
                        } catch (_: InitializationSelectionChanged) {
                            preparationContext.ensureActive()
                            checkInitializationSource(source)
                            val selected = _selection.value.workspace
                            if (selected != null && workspaces.none { it.path == selected.path && it.available }) {
                                workspaces = loadInitializationWorkspaces(source)
                            }
                            needsPreparation = true
                        }
                    }
                    true
                } ?: false
                if (!prepared) throw IOException(context.getString(R.string.workspace_connection_timeout))
            } catch (cancelled: CancellationException) {
                if (ownsAttempt) {
                    _initialized.value = false
                    readySource = null
                    invalidateBrowserWorkspace()
                }
                throw cancelled
            } catch (failure: Exception) {
                if (ownsAttempt) {
                    _initialized.value = false
                    readySource = null
                    invalidateBrowserWorkspace()
                    _initError.value = failure.message ?: context.getString(R.string.workspace_initialization_failed)
                }
                FileLogger.w(TAG, "工作区初始化失败", failure)
                throw failure
            } finally {
                if (ownsAttempt) _initializing.value = false
            }
        }
        browserWorkspace.drainAndClear()
        activateBrowserWorkspace()
        }
    }

    private fun checkInitializationSource(source: InitializationSource) {
        val registry = backendRegistry?.get()
        if (registry?.selectionRevision != source.backendRevision || source.publication != null &&
            registry?.activeBackend?.value !== source.publication.backend) {
            throw CancellationException("Workspace initialization backend changed")
        }
        source.publication?.checkCurrent()
        if (executionModeHolder.currentMode() != source.mode || executionModeHolder.modeSelectionRevision != source.modeRevision) {
            throw CancellationException("Workspace initialization mode changed")
        }
        containerSettingsRepository.checkProfileSnapshot(source.profile)
        if (source.mode == ExecutionMode.REMOTE_SSH) {
            if (source.remoteConfig != null && remoteSshConnection.config != source.remoteConfig) {
                throw CancellationException("Workspace initialization SSH configuration changed")
            }
            source.remoteIdentity?.let(remoteSshConnection::checkIdentity)
        }
    }

    private fun checkInitializationSelection(source: InitializationSource, expectedSelection: Selection) {
        checkInitializationSource(source)
        if (_selection.value !== expectedSelection) throw InitializationSelectionChanged()
    }

    private suspend fun completeInitialization(
        source: InitializationSource, workspaces: List<Workspace>, expectedSelection: Selection,
        target: Workspace, unavailable: Workspace?
    ) {
        checkInitializationSelection(source, expectedSelection)
        _workspaces.value = workspaces
        checkInitializationSelection(source, expectedSelection)
        if (unavailable != null) {
            _initError.value = context.getString(R.string.workspace_unavailable_fallback, unavailable.name, target.name)
        }
        publishCurrent(target) { checkInitializationSelection(source, expectedSelection) }
        markInitialized(source)
    }

    private fun markInitialized(source: InitializationSource) {
        initializationSource = source
        readySource = source
        _initialized.value = true
    }

    private fun currentNameKeyForSource(source: InitializationSource): androidx.datastore.preferences.core.Preferences.Key<String> {
        if (source.mode != ExecutionMode.REMOTE_SSH) return currentNameKey
        val config = requireNotNull(source.remoteConfig)
        return stringPreferencesKey("current_workspace_name_remote_${config.host}:${config.port}")
    }

    private fun remoteWorkspaceRoot(source: InitializationSource): String {
        checkInitializationSource(source)
        val path = requireNotNull(source.remoteConfig).remoteWorkspacePath.trimEnd('/')
        val home = requireNotNull(source.remoteIdentity).home.trimEnd('/')
        return when {
            path == "~" -> home
            path.startsWith("~/") -> home + path.removePrefix("~")
            else -> path
        }
    }

    private suspend fun loadInitializationWorkspaces(source: InitializationSource): List<Workspace> {
        currentCoroutineContext().ensureActive()
        checkInitializationSource(source)
        val result = if (source.mode == ExecutionMode.REMOTE_SSH) refreshRemoteWorkspaces(source) else refreshLocalWorkspaces()
        currentCoroutineContext().ensureActive()
        checkInitializationSource(source)
        return if (backendRegistry == null) result else result.map(::withReference)
    }

    private suspend fun initializePluginWorkspace(registry: ExecutionBackendRegistry, backendId: String, forceRefresh: Boolean) {
        initializationMutex.withLock {
            val revision = registry.selectionRevision
            val publication = registry.publication(backendId)
            val backend = publication?.backend as? PluginExecutionBackendAdapter
            if (publication == null || backend == null) {
                _initialized.value = false
                _initializing.value = false
                readySource = null
                publishCurrent(_current.value?.takeIf { it.backendId == backendId }?.copy(available = false), forceSelection = true)
                _initError.value = "BACKEND_UNAVAILABLE"
                return@withLock
            }
            val sameReadySource = _initialized.value && pluginReadyPublication === publication && pluginReadyRevision == revision
            if (!forceRefresh && sameReadySource) {
                val metadata = requireNotNull(pluginWorkspaces).get().workspacesFor(backendId)
                _workspaces.value = metadata
                val selected = _current.value
                if (selected != null) {
                    val current = metadata.firstOrNull { it.ref == selected.ref }
                    if (current == null || !current.available) publishCurrent(selected.copy(available = false))
                    else publishCurrent(current)
                }
                return@withLock
            }
            val profile = containerSettingsRepository.captureProfileSnapshot()
            val mode = executionModeHolder.currentMode()
            val modeRevision = executionModeHolder.modeSelectionRevision
            val expectedSelection = _selection.value
            fun checkDiscovery() {
                publication.checkCurrent()
                if (registry.selectionRevision != revision || registry.activeBackendId.value != backendId ||
                    executionModeHolder.currentMode() != mode || executionModeHolder.modeSelectionRevision != modeRevision) {
                    throw CancellationException("Plugin workspace discovery source changed")
                }
                containerSettingsRepository.checkProfileSnapshot(profile)
            }
            _initializing.value = true
            if (!sameReadySource) {
                _initialized.value = false
                readySource = null
                invalidateBrowserWorkspace()
            }
            _initError.value = null
            try {
                checkDiscovery()
                val directories = requireNotNull(pluginWorkspaces).get()
                val workspaces = if (backend.capabilities.workspaceDiscovery == com.aicode.feature.agent.domain.container.WorkspaceDiscoveryMode.REGISTER) {
                    directories.workspacesFor(backendId)
                } else {
                    val invocation = requireNotNull(pluginGateway).get().captureBackendDiscoveryContext(backend.capture, ::checkDiscovery)
                    try { directories.scan(backend, invocation) } finally { invocation.close() }
                }
                currentCoroutineContext().ensureActive()
                checkDiscovery()
                if (_selection.value !== expectedSelection) throw InitializationSelectionChanged()
                val saved = context.workspaceDataStore.data.first()[selectedPluginWorkspaceKey]
                checkDiscovery()
                val previousRef = expectedSelection.workspace?.ref
                val target = workspaces.firstOrNull { it.ref == previousRef && it.available }
                    ?: workspaces.firstOrNull { it.ref?.stableKey == saved && it.available }
                    ?: workspaces.firstOrNull { it.available }
                if (_selection.value !== expectedSelection) throw InitializationSelectionChanged()
                _workspaces.value = workspaces
                publishCurrent(target, forceSelection = pluginReadyPublication !== publication) {
                    checkDiscovery()
                    if (_selection.value !== expectedSelection) throw InitializationSelectionChanged()
                }
                pluginReadyPublication = publication
                pluginReadyRevision = revision
                _initialized.value = true
            } catch (cancelled: CancellationException) {
                _initialized.value = false
                readySource = null
                invalidateBrowserWorkspace()
                throw cancelled
            } catch (failure: Exception) {
                _initialized.value = false
                readySource = null
                invalidateBrowserWorkspace()
                _initError.value = (failure as? com.aicode.feature.plugin.runtime.PluginHostException)?.code
                    ?: (failure as? com.aicode.feature.plugin.runtime.PluginProcessException)?.code ?: "WORKSPACE_DISCOVERY_FAILED"
                publishCurrent(expectedSelection.workspace?.copy(available = false), forceSelection = true)
                throw failure
            } finally { _initializing.value = false }
        }
    }

    private suspend fun syncRemoteCredentials(
        workspacePath: String, source: InitializationSource? = null, checkSelection: (() -> Unit)? = null
    ) {
        checkSelection?.invoke()
        source?.let(::checkInitializationSource)
        val config = source?.remoteConfig ?: remoteSshConnection.config ?: return
        val key = credentialInjectSettings.serverKey(config.host, config.port)
        if (!credentialInjectSettings.isAutoInjectEnabled(key)) return
        val credentials = credentialRepository.getAll().first()
        currentCoroutineContext().ensureActive()
        source?.let(::checkInitializationSource)
        checkSelection?.invoke()
        val uploaded = if (source == null) remoteSshConnection.uploadGitCredentialConfig(credentials, workspacePath)
        else {
            val initializationContext = currentCoroutineContext()
            remoteSshConnection.uploadGitCredentialConfig(credentials, workspacePath, requireNotNull(source.remoteIdentity)) {
                initializationContext.ensureActive()
                checkInitializationSource(source)
                checkSelection?.invoke()
            }
        }
        check(uploaded) { "Workspace credential preparation failed" }
    }

    private fun requireNativeWorkspaceBackend() {
        val registry = backendRegistry?.get() ?: return
        val selected = registry.activeBackendId.value
        if (selected !in setOf(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID) ||
            _current.value?.type == WorkspaceType.PLUGIN || pluginReadyPublication != null) {
            throw IllegalStateException("A native workspace backend must be selected")
        }
        registry.currentBackend()
    }

    private fun isLocal(): Boolean =
        executionModeHolder.currentMode() != ExecutionMode.REMOTE_SSH

    private suspend fun waitForConnection(source: InitializationSource) {
        val state = withTimeoutOrNull(5_000) {
            remoteSshConnection.connectionState.first {
                it == ConnectionState.CONNECTED || it == ConnectionState.FAILED
            }
        } ?: throw IOException(context.getString(R.string.workspace_connection_timeout))
        currentCoroutineContext().ensureActive()
        checkInitializationSource(source)
        if (state == ConnectionState.FAILED) throw IOException(context.getString(R.string.workspace_initialization_failed))
    }

    /** 远程模式：确保 remoteWorkspacePath 存在（用户填写的路径可能尚不存在），不存在则 mkdir -p 创建。
     *  @return 是否成功；连接不可用时不提示直接返回 false。 */
    private suspend fun ensureRemoteWorkspaceRoot(source: InitializationSource): Boolean {
        val wsRoot = remoteWorkspaceRoot(source)
        if (wsRoot.isEmpty()) return false
        val exit = execRemoteExit("mkdir -p ${shellQuote(wsRoot)}", source)
        if (exit != 0) {
            FileLogger.w(TAG, "创建远程工作区根目录失败: $wsRoot (exit=$exit)")
            _initError.value = context.getString(R.string.workspace_remote_root_create_failed)
            return false
        }
        return true
    }

    /** 重新扫描工作区可用性（打开面板、拔插存储后调用），失联项置灰并在必要时回退当前工作区。 */
    suspend fun refreshAvailability() = initialize(forceRefresh = true)

    /** 重新读取工作区目录列表。本地扫 projectsRoot + 外部本地工作区，远程 exec ls remoteWorkspacePath。 */
    private suspend fun refreshWorkspaces() = currentTransition.withLock {
        val source = readySource ?: throw IllegalStateException("Workspace is not ready")
        val selected = _selection.value
        checkInitializationSelection(source, selected)
        val refreshed = if (source.mode == ExecutionMode.REMOTE_SSH) refreshRemoteWorkspaces(source) else refreshLocalWorkspaces()
        checkInitializationSelection(source, selected)
        _workspaces.value = refreshed
        ensureCurrentReachable()
        browserWorkspace.drainAndClear()
        activateBrowserWorkspace()
    }

    /**
     * 刷新后校验当前工作区：已被移除或不可用（目录被移动/删除）时回退到第一个可用工作区，
     * 并在实际发生切换时通过 [_initError] 提示用户。
     */
    private suspend fun ensureCurrentReachable() {
        val current = _current.value ?: return
        val matched = _workspaces.value.firstOrNull { it.name == current.name }
        if (matched != null && matched.available) return
        var fallback = _workspaces.value.firstOrNull { it.available }
        if (fallback == null && isLocal()) {
            fallback = createLocalFallbackWorkspace()
        }
        val source = readySource ?: throw IllegalStateException("Workspace is not ready")
        val previous = _selection.value
        val checkSelection = { checkInitializationSelection(source, previous) }
        checkSelection()
        invalidateBrowserWorkspace()
        checkSelection()
        if (source.mode == ExecutionMode.REMOTE_SSH && fallback != null) {
            remoteSshConnection.updateWorkspaceSymlink(fallback.path, requireNotNull(source.remoteIdentity), checkSelection)
            syncRemoteCredentials(fallback.path, source, checkSelection)
        }
        context.workspaceDataStore.edit { prefs ->
            checkSelection()
            val key = currentNameKeyForSource(source)
            if (fallback != null) prefs[key] = fallback.name else prefs.remove(key)
        }
        publishCurrent(fallback, checkCurrent = checkSelection)
        if (fallback != null && fallback.name != current.name) {
            _initError.value = context.getString(R.string.workspace_unavailable_fallback, current.name, fallback.name)
        }
        FileLogger.w(TAG, "当前工作区不可用，回退: ${current.name} -> ${fallback?.name}")
    }

    private suspend fun createLocalFallbackWorkspace(): Workspace? {
        val fallbackName = uniqueName(DEFAULT_WORKSPACE, _workspaces.value.map { it.name }.toSet())
        val fallbackDir = File(projectsRoot, fallbackName)
        if (!fallbackDir.isDirectory && !fallbackDir.mkdirs()) return null
        _workspaces.value = refreshLocalWorkspaces()
        return _workspaces.value.firstOrNull { it.name == fallbackName && it.available }
    }

    private suspend fun refreshLocalWorkspaces(): List<Workspace> {
        val internal = projectsRoot.listFiles { f -> f.isDirectory && !PluginLaunchDirectory.isReserved(projectsRoot, f.name) }
            ?.sortedBy { it.name.lowercase() }
            ?.map { Workspace(name = it.name, path = it.absolutePath) }
            ?: emptyList()
        // 外部本地工作区：失联（目录被移动/删除）时保留记录并标记不可用，目录恢复后自动重新可用
        val external = mapExternalWorkspaces(readExternalWorkspaces()) { File(it).isDirectory }
        return (internal + external).map(::withReference)
    }

    /** exec 列出 remoteWorkspacePath 下的子目录作为工作区（不用 SFTP，避免 sshj Buffer bug）。 */
    private suspend fun refreshRemoteWorkspaces(source: InitializationSource? = null): List<Workspace> {
        source?.let(::checkInitializationSource)
        val cfg = source?.remoteConfig ?: remoteSshConnection.config ?: run {
            FileLogger.w(TAG, "远程工作区列表失败：SSH 未配置")
            return emptyList()
        }
        val wsRoot = if (source == null) pathHomeResolver.expandHome(cfg.remoteWorkspacePath.trimEnd('/')) else remoteWorkspaceRoot(source)
        return runCatching {
            // 目录名可含空格，不能交给 xargs/basename 按空白分词（会把 "new api" 拆成两条），
            // 用 glob 逐项原样输出目录名。
            val output = execRemote(
                "cd ${shellQuote(wsRoot)} 2>/dev/null || exit ${if (source == null) 0 else 1}; " +
                    "for d in */; do [ -d \"\$d\" ] && printf '%s\\n' \"\${d%/}\"; done; true",
                source
            )
            if (output.isBlank()) emptyList()
            else output.lines().filter { it.isNotBlank() }
                .sortedBy { it.lowercase() }
                .map { withReference(Workspace(name = it, path = "$wsRoot/$it", type = WorkspaceType.REMOTE)) }
        }.getOrElse {
            if (it is CancellationException || source != null) throw it
            FileLogger.w(TAG, "远程工作区列表失败: $wsRoot", it)
            emptyList()
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun execInitialization(command: String, source: InitializationSource): Pair<String, Int?> {
        val result = withTimeoutOrNull(10_000) {
            currentCoroutineContext().ensureActive()
            checkInitializationSource(source)
            val operationContext = currentCoroutineContext()
            val session = acquireSshResource(close = { it: net.schmizz.sshj.connection.channel.direct.Session.Command -> it.close() }) {
                remoteSshConnection.startExecSession(command, requireNotNull(source.remoteIdentity)) {
                    operationContext.ensureActive()
                    checkInitializationSource(source)
                }
            }
            val cancellation = currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
                if (cause != null) runCatching { session.close() }
            }
            try {
                val output = java.io.BufferedReader(java.io.InputStreamReader(session.inputStream)).readText()
                session.join()
                currentCoroutineContext().ensureActive()
                checkInitializationSource(source)
                output to session.exitStatus
            } finally {
                cancellation?.dispose()
                runCatching { session.close() }
            }
        }
        currentCoroutineContext().ensureActive()
        checkInitializationSource(source)
        return result ?: throw IOException(context.getString(R.string.workspace_connection_timeout))
    }

    /** 同步执行远程命令并返回 stdout（供工作区列表/新建/删除用）。 */
    private suspend fun execRemote(command: String, source: InitializationSource? = null): String =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            source?.let(::checkInitializationSource)
            if (source != null) {
                val (output, exit) = execInitialization(command, source)
                if (exit != 0) throw IOException(context.getString(R.string.workspace_initialization_failed))
                return@withContext output
            }
            val session = remoteSshConnection.startExecSession(command)
            try {
                val output = java.io.BufferedReader(java.io.InputStreamReader(session.inputStream)).readText()
                runCatching { session.close() }
                currentCoroutineContext().ensureActive()
                source?.let(::checkInitializationSource)
                output
            } finally {
                runCatching { session.close() }
            }
        }

    /** 同步执行远程命令并返回退出码。 */
    private suspend fun execRemoteExit(command: String, source: InitializationSource? = null): Int =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            source?.let(::checkInitializationSource)
            if (source != null) return@withContext execInitialization(command, source).second ?: -1
            val session = remoteSshConnection.startExecSession(command)
            try {
                java.io.BufferedReader(java.io.InputStreamReader(session.inputStream)).readText()
                runCatching { session.close() }
                currentCoroutineContext().ensureActive()
                source?.let(::checkInitializationSource)
                session.exitStatus ?: -1
            } catch (e: Exception) {
                if (e is CancellationException || source != null) throw e
                -1
            } finally {
                runCatching { session.close() }
            }
        }

    private fun managementTargetCheck(
        target: Workspace,
        source: InitializationSource,
        selection: Selection,
        checkCurrent: () -> Unit = {}
    ): () -> Unit {
        val checkTarget = {
            checkCurrent()
            checkInitializationSelection(source, selection)
            check(_initialized.value && readySource === source && _workspaces.value.any { it == target && it.available } &&
                (target.type != WorkspaceType.INTERNAL || !PluginLaunchDirectory.isReserved(projectsRoot, target.name))) {
                "Workspace management target changed"
            }
        }
        checkTarget()
        return checkTarget
    }

    private fun pluginManagementCheck(target: Workspace, expected: Selection, extra: () -> Unit = {}): () -> Unit {
        val publication = pluginReadyPublication ?: throw IllegalStateException("Plugin workspace is not ready")
        val revision = pluginReadyRevision
        val verify = {
            extra()
            publication.checkCurrent()
            if (_selection.value !== expected || !_initialized.value || pluginReadyPublication !== publication ||
                backendRegistry?.get()?.selectionRevision != revision ||
                _workspaces.value.none { it == target && it.available }) {
                throw CancellationException("Plugin workspace management source changed")
            }
        }
        verify()
        return verify
    }

    internal fun captureManagementTarget(target: Workspace): () -> Unit =
        if (target.type == WorkspaceType.PLUGIN) pluginManagementCheck(target, _selection.value)
        else managementTargetCheck(target, readySource ?: throw IllegalStateException("Workspace is not ready"), _selection.value)

    internal fun captureManagedSelection(selection: Selection): () -> Unit {
        val target = selection.workspace ?: throw IllegalStateException("Workspace is not selected")
        return if (target.type == WorkspaceType.PLUGIN) pluginManagementCheck(target, selection)
        else managementTargetCheck(target, readySource ?: throw IllegalStateException("Workspace is not ready"), selection)
    }

    internal suspend fun selectManagedWorkspace(
        target: Workspace,
        expectedSelectionId: String,
        checkCurrent: () -> Unit = {}
    ): Selection {
        val request = selectionRequests.incrementAndGet()
        return currentTransition.withLock {
            selectManagedWorkspaceNow(target, expectedSelectionId) {
                if (selectionRequests.get() != request) throw InitializationSelectionChanged()
                checkCurrent()
            }
        }
    }

    private suspend fun selectManagedWorkspaceNow(
        target: Workspace, expectedSelectionId: String, checkCurrent: () -> Unit = {}
    ): Selection = withContext(Dispatchers.IO) {
        if (target.type == WorkspaceType.PLUGIN) {
            val previous = _selection.value
            if (previous.id != expectedSelectionId) throw InitializationSelectionChanged()
            val verify = pluginManagementCheck(target, previous, checkCurrent)
            try {
                invalidateBrowserWorkspace()
                verify()
                selectPluginWorkspace(target, verify)
                activateBrowserWorkspace()
                _initError.value = null
                return@withContext _selection.value
            } catch (failure: Exception) {
                markSelectionUnavailable()
                throw failure
            }
        }
        val source = readySource ?: throw IllegalStateException("Workspace is not ready")
        val previous = _selection.value
        if (previous.id != expectedSelectionId) throw InitializationSelectionChanged()
        val checkTarget = managementTargetCheck(target, source, previous, checkCurrent)
        checkTarget()
        try {
            invalidateBrowserWorkspace()
            checkTarget()
            if (source.mode == ExecutionMode.REMOTE_SSH) {
                remoteSshConnection.updateWorkspaceSymlink(target.path, requireNotNull(source.remoteIdentity), checkTarget)
                syncRemoteCredentials(target.path, source, checkTarget)
            }
            currentCoroutineContext().ensureActive()
            checkTarget()
            context.workspaceDataStore.edit {
                checkTarget()
                it[currentNameKeyForSource(source)] = target.name
            }
            currentCoroutineContext().ensureActive()
            checkTarget()
            publishCurrent(target, checkCurrent = checkTarget)
            activateBrowserWorkspace()
            _initError.value = null
            _selection.value
        } catch (failure: Exception) {
            recoverNativeSelection(source, previous)
            throw failure
        }
    }

    private suspend fun markSelectionUnavailable() = withContext(NonCancellable) {
        _initialized.value = false
        readySource = null
        _initError.value = context.getString(R.string.workspace_initialization_failed)
        invalidateBrowserWorkspace()
    }

    private suspend fun recoverNativeSelection(source: InitializationSource, previous: Selection) = withContext(NonCancellable) {
        try {
            val checkPrevious = { checkInitializationSelection(source, previous) }
            checkPrevious()
            check(_initialized.value && readySource?.sameSource(source) == true)
            val target = previous.workspace?.takeIf { old ->
                old.available && _workspaces.value.any { it == old && it.available }
            } ?: throw InitializationSelectionChanged()
            if (source.mode == ExecutionMode.REMOTE_SSH) {
                remoteSshConnection.updateWorkspaceSymlink(target.path, requireNotNull(source.remoteIdentity), checkPrevious)
                syncRemoteCredentials(target.path, source, checkPrevious)
            }
            context.workspaceDataStore.edit {
                checkPrevious()
                it[currentNameKeyForSource(source)] = target.name
            }
            checkPrevious()
            browserWorkspace.drainAndClear()
            activateBrowserWorkspace()
        } catch (recoveryFailure: Exception) {
            markSelectionUnavailable()
            FileLogger.w(TAG, "Workspace selection recovery is unavailable", recoveryFailure)
        }
    }

    suspend fun selectWorkspace(target: Workspace) {
        val request = selectionRequests.incrementAndGet()
        currentTransition.withLock {
            withContext(Dispatchers.IO) {
                val actual = _workspaces.value.firstOrNull { candidate ->
                    candidate.available && if (target.ref != null) candidate.ref == target.ref
                        else candidate.name == target.name && candidate.path == target.path && candidate.type == target.type
                } ?: throw IllegalStateException("Workspace selection is unavailable")
                selectManagedWorkspaceNow(actual, _selection.value.id) {
                    if (selectionRequests.get() != request) throw InitializationSelectionChanged()
                }
            }
        }
    }

    private suspend fun selectPluginWorkspace(target: Workspace, checkCurrent: () -> Unit) {
        val ref = requireNotNull(target.ref)
        val factory = requireNotNull(pluginGateway).get()
        val registry = requireNotNull(backendRegistry).get()
        val adapter = registry.findInstance(ref.backendInstanceId) as? PluginExecutionBackendAdapter
            ?: throw IllegalStateException("Plugin execution backend is unavailable")
        checkCurrent()
        val invocation = factory.captureBackendContext(adapter.capture, ref, target.path, checkCurrent = checkCurrent)
        try {
            val bound = adapter.bind(invocation, ref) as PluginExecutionBackendAdapter.Bound
            check(bound.selectWorkspace()) { "Plugin workspace selection was not acknowledged" }
            currentCoroutineContext().ensureActive()
            checkCurrent()
            context.workspaceDataStore.edit { prefs -> checkCurrent(); prefs[selectedPluginWorkspaceKey] = ref.stableKey }
            checkCurrent()
            publishCurrent(target, checkCurrent = checkCurrent)
        } finally { invocation.close() }
    }

    /** 切换当前工作区并持久化。 */
    suspend fun selectWorkspace(name: String) {
        val request = selectionRequests.incrementAndGet()
        currentTransition.withLock {
            withContext(Dispatchers.IO) {
                if (_current.value?.type == WorkspaceType.PLUGIN || pluginReadyPublication != null) {
                    throw IllegalArgumentException("Plugin workspaces require an exact workspace reference")
                }
                val matches = _workspaces.value.filter { it.name == name && it.available && it.type != WorkspaceType.PLUGIN }
                val target = matches.singleOrNull() ?: return@withContext
                selectManagedWorkspaceNow(target, _selection.value.id) {
                    if (selectionRequests.get() != request) throw InitializationSelectionChanged()
                }
                FileLogger.i(TAG, "切换工作区: $name")
            }
        }
    }

    /**
     * 新建工作区目录。名称会被清洗为安全的文件夹名。
     * 本地模式 mkdirs projectsRoot/name；远程模式 SFTP mkdirs remoteWorkspacePath/name。
     * @return 创建成功的 [Workspace]；名称非法或已存在返回 null。
     */
    suspend fun createWorkspace(rawName: String): Workspace? = withContext(Dispatchers.IO) {
        val selected = _current.value
        if (selected?.type == WorkspaceType.PLUGIN) {
            if (!selected.canCreateChild) throw IllegalStateException("Workspace creation is not supported")
            val ref = requireNotNull(selected.ref)
            val verify = pluginManagementCheck(selected, _selection.value)
            val adapter = requireNotNull(backendRegistry).get().findInstance(ref.backendInstanceId) as? PluginExecutionBackendAdapter
                ?: throw IllegalStateException("Plugin execution backend is unavailable")
            val invocation = requireNotNull(pluginGateway).get().captureBackendContext(adapter.capture, ref, selected.path, checkCurrent = verify)
            try {
                val created = (adapter.bind(invocation, ref) as PluginExecutionBackendAdapter.Bound).createWorkspace(rawName)
                verify()
                initialize(forceRefresh = true)
                return@withContext created
            } finally { invocation.close() }
        }
        requireNativeWorkspaceBackend()
        val name = sanitize(rawName)
        if (name.isEmpty()) {
            FileLogger.w(TAG, "新建工作区失败：名称非法 '$rawName'")
            return@withContext null
        }
        if (isLocal()) {
            val dir = File(projectsRoot, name)
            if (dir.exists() || _workspaces.value.any { it.name == name }) {
                FileLogger.w(TAG, "新建工作区失败：已存在 '$name'")
                return@withContext null
            }
            if (!dir.mkdirs()) {
                FileLogger.e(TAG, "新建工作区失败：无法创建目录 ${dir.absolutePath}")
                return@withContext null
            }
            refreshWorkspaces()
            FileLogger.i(TAG, "新建工作区: $name")
            withReference(Workspace(name = name, path = dir.absolutePath))
        } else {
            val cfg = remoteSshConnection.config ?: return@withContext null
            val wsRoot = pathHomeResolver.expandHome(cfg.remoteWorkspacePath.trimEnd('/'))
            val remotePath = "$wsRoot/$name"
            runCatching {
                if (execRemoteExit("test -d ${shellQuote(remotePath)}") == 0) {
                    FileLogger.w(TAG, "新建工作区失败：已存在 '$name'")
                    return@withContext null
                }
                execRemoteExit("mkdir -p ${shellQuote(remotePath)}")
            }.getOrElse {
                FileLogger.e(TAG, "远程新建工作区失败: $remotePath", it)
                return@withContext null
            }
            refreshWorkspaces()
            FileLogger.i(TAG, "新建工作区(远程): $name")
            withReference(Workspace(name = name, path = remotePath, type = WorkspaceType.REMOTE))
        }
    }

    /**
     * 注册用户所选设备目录为外部本地工作区（双向直读该目录，不复制）。
     * 校验：能解析为真实路径、是目录、可写。与现有工作区同名时自动加后缀。
     * @return 注册成功的 [Workspace]；校验失败返回 null（同时通过 [addError] 给出提示文案）。
     */
    suspend fun addExternalWorkspace(uri: Uri): Workspace? = withContext(Dispatchers.IO) {
        requireNativeWorkspaceBackend()
        check(isLocal()) { "External local workspaces require the local backend" }
        val uriFlags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val path = UriPathResolver.toFilePath(context, uri)
        if (path == null) {
            _addError.value = context.getString(R.string.workspace_external_unresolvable)
            FileLogger.w(TAG, "添加本地工作区失败：无法解析 uri")
            releaseUriGrant(uri, uriFlags)
            return@withContext null
        }
        // 实际读写走 targetSdk 28 的 legacy storage + java.io.File；SAF grant 仅记录目录选择授权，不是文件后端。
        if (path.contains(':')) {
            _addError.value = context.getString(R.string.workspace_external_unsupported_path)
            FileLogger.w(TAG, "添加本地工作区失败：路径包含不支持的冒号 $path")
            releaseUriGrant(uri, uriFlags)
            return@withContext null
        }
        val dir = File(path)
        val existing = readExternalWorkspaces()
        if (existing.any { it.path == path }) {
            _addError.value = context.getString(R.string.workspace_external_exists)
            FileLogger.w(TAG, "添加本地工作区失败：目录已是工作区 $path")
            return@withContext null
        }
        if (!dir.isDirectory) {
            _addError.value = context.getString(R.string.workspace_external_invalid)
            FileLogger.w(TAG, "添加本地工作区失败：不是目录 $path")
            releaseUriGrant(uri, uriFlags)
            return@withContext null
        }
        val writable = runCatching {
            val probe = File.createTempFile(".aicode_write_probe_", ".tmp", dir)
            try {
                probe.writeText("ok")
                if (!probe.delete()) error("probe delete failed")
                true
            } catch (e: Exception) {
                runCatching { probe.delete() }
                throw e
            }
        }.getOrDefault(false)
        if (!writable) {
            _addError.value = context.getString(R.string.workspace_external_unwritable)
            FileLogger.w(TAG, "添加本地工作区失败：目录不可写 $path")
            releaseUriGrant(uri, uriFlags)
            return@withContext null
        }
        val allNames = (_workspaces.value.map { it.name } + existing.map { it.name }).toSet()
        val baseName = sanitize(dir.name).ifBlank { DEFAULT_WORKSPACE }
        val name = uniqueName(baseName, allNames)
        writeExternalWorkspaces(existing + ExternalWorkspaceRecord(name, path, uri.toString()))
        refreshWorkspaces()
        val created = _workspaces.value.firstOrNull { it.path == path }
        FileLogger.i(TAG, "添加本地工作区: $name ($path)")
        created
    }

    private suspend fun releaseUriGrant(uri: Uri, flags: Int) {
        try {
            containerSettingsRepository.releaseIfUnusedByChroot(uri.toString()) {
                context.contentResolver.releasePersistableUriPermission(uri, flags)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            FileLogger.w(TAG, "Could not safely release the workspace directory permission")
        }
    }

    /** 删除工作区。内部/远程工作区连同文件与会话记录删除；外部本地工作区只解除关联，不删除物理目录，
     *  其会话记录是否一并删除由「偏好设置」中的开关决定。
     *  若删的是当前工作区，则自动切到剩余的第一个。 */
    suspend fun deleteWorkspace(target: Workspace) = withContext(Dispatchers.IO) {
        if (target.type != WorkspaceType.PLUGIN) {
            val actual = _workspaces.value.singleOrNull { it.ref == target.ref && it.path == target.path && it.name == target.name }
                ?: throw IllegalStateException("Workspace deletion target changed")
            deleteWorkspace(actual.name)
            if (actual.type != WorkspaceType.EXTERNAL_LOCAL || generalSettingsRepository.deleteExternalWorkspaceSessions()) {
                actual.ref?.let { sessionUseCase.deleteSessionsByWorkspace(it) }
            }
            return@withContext
        }
        if (!target.canDelete) throw IllegalStateException("Workspace deletion is not supported")
        val ref = requireNotNull(target.ref)
        val verify = pluginManagementCheck(target, _selection.value)
        val adapter = requireNotNull(backendRegistry).get().findInstance(ref.backendInstanceId) as? PluginExecutionBackendAdapter
            ?: throw IllegalStateException("Plugin execution backend is unavailable")
        val invocation = requireNotNull(pluginGateway).get().captureBackendContext(adapter.capture, ref, target.path, checkCurrent = verify)
        try {
            (adapter.bind(invocation, ref) as PluginExecutionBackendAdapter.Bound).deleteWorkspace()
            verify()
            sessionUseCase.deleteSessionsByWorkspace(ref)
        } finally { invocation.close() }
        initialize(forceRefresh = true)
    }

    suspend fun deleteWorkspace(name: String) = withContext(Dispatchers.IO) {
        requireNativeWorkspaceBackend()
        val target = _workspaces.value.singleOrNull { it.name == name && it.type != WorkspaceType.PLUGIN } ?: return@withContext
        if (isLocal() && target?.type == WorkspaceType.EXTERNAL_LOCAL) {
            val records = readExternalWorkspaces()
            val removed = records.firstOrNull { it.name == name }
            writeExternalWorkspaces(records.filterNot { it.name == name })
            removed?.let { record ->
                releaseUriGrant(Uri.parse(record.uri), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            if (generalSettingsRepository.deleteExternalWorkspaceSessions()) {
                sessionUseCase.deleteSessionsByWorkspace(target.path)
            }
            FileLogger.i(TAG, "移除外部工作区关联: $name")
        } else if (isLocal()) {
            if (PluginLaunchDirectory.isReserved(projectsRoot, name)) return@withContext
            File(projectsRoot, name).deleteRecursively()
            target?.let { sessionUseCase.deleteSessionsByWorkspace(it.path) }
        } else {
            val cfg = remoteSshConnection.config
            if (cfg != null) {
                val remotePath = "${pathHomeResolver.expandHome(cfg.remoteWorkspacePath).trimEnd('/')}/$name"
                runCatching { execRemoteExit("rm -rf ${shellQuote(remotePath)}") }
                    .onFailure { FileLogger.e(TAG, "远程删除工作区失败: $remotePath", it) }
            }
            target?.let { sessionUseCase.deleteSessionsByWorkspace(it.path) }
        }
        refreshWorkspaces()
        FileLogger.i(TAG, "删除工作区: $name")
    }

    internal class BackupLocalWorkspace(val workspace: Workspace, val checkCurrent: () -> Unit)

    internal suspend fun captureBackupLocalWorkspaces(): List<BackupLocalWorkspace> = withContext(Dispatchers.IO) {
        val appRoot = context.filesDir.canonicalFile
        val root = File(appRoot, "projects")
        fun attributes(file: File): BasicFileAttributes? = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) { null }
        fun directoryIdentity(file: File): Any? {
            var path = file.toPath().toAbsolutePath().normalize()
            while (true) {
                val attrs = attributes(path.toFile())
                if (attrs != null && !attrs.isDirectory) throw IOException("Unsafe backup workspace parent")
                path = path.parent ?: break
            }
            val attrs = attributes(file) ?: return null
            if (!attrs.isDirectory || !Files.isReadable(file.toPath())) throw IOException("Backup workspace is unavailable")
            return attrs.fileKey() ?: throw IOException("Backup workspace identity is unavailable")
        }
        suspend fun records(): List<ExternalWorkspaceRecord> {
            val raw = context.workspaceDataStore.data.first()[externalWorkspacesKey] ?: return emptyList()
            return json.decodeFromString<List<ExternalWorkspaceRecord>>(raw)
        }
        fun checkGrant(record: ExternalWorkspaceRecord) {
            val uri = Uri.parse(record.uri)
            if (UriPathResolver.toFilePath(context, uri) != record.path ||
                context.contentResolver.persistedUriPermissions.none {
                    it.uri == uri && it.isReadPermission && it.isWritePermission
                }
            ) throw IOException("Backup workspace authorization is unavailable")
        }
        val result = arrayListOf<BackupLocalWorkspace>()
        val rootIdentity = directoryIdentity(root)
        if (rootIdentity != null) {
            Files.newDirectoryStream(root.toPath()).use { children ->
                for (entry in children) {
                    if (result.size >= 20_000) throw IOException("Too many backup workspaces")
                    val attrs = attributes(entry.toFile()) ?: throw IOException("Backup workspace disappeared")
                    if (attrs.isSymbolicLink) throw IOException("Linked backup workspace is not supported")
                    if (!attrs.isDirectory) continue
                    val directory = entry.toFile()
                    if (PluginLaunchDirectory.isReserved(root, directory.name)) continue
                    val identity = directoryIdentity(directory) ?: throw IOException("Backup workspace disappeared")
                    val workspace = Workspace(directory.name, directory.absolutePath)
                    result += BackupLocalWorkspace(workspace) {
                        if (directoryIdentity(root) != rootIdentity || directoryIdentity(directory) != identity) {
                            throw IOException("Backup workspace source changed")
                        }
                    }
                }
            }
            if (directoryIdentity(root) != rootIdentity) throw IOException("Backup workspace registry changed")
        }
        val captured = records()
        for (record in captured) {
            val directory = File(record.path)
            val identity = try {
                checkGrant(record)
                directoryIdentity(directory)
            } catch (_: IOException) { null } catch (_: SecurityException) { null } catch (_: IllegalArgumentException) { null }
            val workspace = Workspace(record.name, record.path, WorkspaceType.EXTERNAL_LOCAL, available = identity != null)
            result += BackupLocalWorkspace(workspace) {
                if (identity == null) throw IOException("Backup workspace is unavailable")
                val current = runBlocking(Dispatchers.IO) { records() }
                if (record !in current || current.count { it.name == record.name } != 1 ||
                    directoryIdentity(directory) != identity
                ) throw IOException("Backup workspace registration changed")
                checkGrant(record)
            }
        }
        if (result.map { it.workspace.name }.toSet().size != result.size) throw IOException("Ambiguous backup workspace name")
        result.sortedBy { it.workspace.name }
    }

    /** 外部本地工作区持久化记录。 */
    @Serializable
    internal data class ExternalWorkspaceRecord(
        val name: String,
        val path: String,
        val uri: String
    )

    private suspend fun readExternalWorkspaces(): List<ExternalWorkspaceRecord> {
        val raw = context.workspaceDataStore.data.first()[externalWorkspacesKey] ?: return emptyList()
        return runCatching { json.decodeFromString<List<ExternalWorkspaceRecord>>(raw) }
            .getOrElse {
                FileLogger.w(TAG, "外部工作区记录解析失败，已忽略", it)
                emptyList()
            }
    }

    private suspend fun writeExternalWorkspaces(list: List<ExternalWorkspaceRecord>) {
        context.workspaceDataStore.edit { it[externalWorkspacesKey] = json.encodeToString(list) }
    }

    /** 单引号转义，保证 shell 命令安全。 */
    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 当前工作区的路径，供 projectRoot / 命令执行目录使用。
     * 本地模式返回宿主工作区绝对路径；远程模式返回选中工作区的远程绝对路径（命令 cd 到此）。
     * 无选中时本地回退到项目根目录，远程回退到配置的 remoteWorkspacePath。 */
    fun currentWorkspacePath(): String = _current.value?.let {
        if (!_initialized.value || !it.available) throw IllegalStateException("Workspace is not ready")
        it.path
    } ?: currentPath()

    fun currentPath(): String {
        if (_current.value?.type == WorkspaceType.PLUGIN || pluginReadyPublication != null ||
            backendRegistry?.get()?.activeBackendId?.value?.let {
                it !in setOf(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID)
            } == true) {
            throw IllegalStateException("Plugin workspace paths require a captured execution backend")
        }
        if (!isLocal()) {
            return _current.value?.path
                ?: remoteSshConnection.config?.remoteWorkspacePath
                    ?.let { pathHomeResolver.expandHome(it) }
                    ?.takeIf { it.isNotBlank() }
                ?: "/"
        }
        return _current.value?.path ?: projectsRoot.absolutePath
    }

    internal fun localMcpWorkspace(sourceIdentity: String): String {
        require(sourceIdentity.isNotBlank())
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(sourceIdentity.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        val base = File(projectsRoot, ".mcp")
        val directory = File(base, digest)
        for (current in listOf(projectsRoot, base, directory)) {
            if (!Files.exists(current.toPath(), NOFOLLOW_LINKS)) current.mkdir()
            val stat = Files.readAttributes(current.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!stat.isDirectory || stat.isSymbolicLink) throw IOException("Local MCP workspace is not an ordinary private directory")
        }
        return directory.absolutePath
    }

    /** 仅保留字母数字、下划线、连字符、点和空格，去掉路径分隔符等危险字符。 */
    private fun sanitize(raw: String): String =
        raw.trim()
            .replace(Regex("[^A-Za-z0-9 ._\\u4e00-\\u9fa5-]"), "")
            .trim()
            .take(64)
}
