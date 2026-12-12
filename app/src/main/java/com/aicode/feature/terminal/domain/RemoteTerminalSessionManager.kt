package com.aicode.feature.terminal.domain

import com.aicode.feature.agent.domain.session.SessionExecutionGeneration

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.tool.explorer.shellQuote
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import dagger.hilt.android.qualifiers.ApplicationContext
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "RemoteTerminalSessionManager"
private const val TRANSCRIPT_ROWS = 2000
private const val DEFAULT_COLUMNS = 80
private const val DEFAULT_ROWS = 24
private const val EXIT_MARKER_PREFIX = "[command exited: "
private const val EXIT_MARKER_POLL_MS = 1_000L
private const val EXIT_MARKER_GRACE_MS = 1_500L

/**
 * 远程 SSH 终端会话管理器：用 sshj shell channel 驱动 [TerminalSession]（接 [SshShellBackend]），
 * 与本地 [TerminalSessionManager]（fork PTY 进程）共用同一套 UI/工具接口。
 *
 * 生命周期、tab 管理、事件流与本地版对齐；区别仅在 backend。
 */
@Singleton
class RemoteTerminalSessionManager @Inject constructor(
    private val connection: RemoteSshConnection,
    private val modeHolder: ExecutionModeHolder,
    private val workspaceRepository: WorkspaceRepository,
    @param:ApplicationContext private val context: Context,
    private val backendRegistry: ExecutionBackendRegistry? = null
) : TerminalSessionProvider {

    private val _tabs = MutableStateFlow<List<TerminalTab>>(emptyList())
    val tabs: StateFlow<List<TerminalTab>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId.asStateFlow()

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private val _tabFinishedEvents = MutableSharedFlow<TabFinishedEvent>(extraBufferCapacity = 16)
    override val tabFinishedEvents: SharedFlow<TabFinishedEvent> = _tabFinishedEvents.asSharedFlow()

    private val idCounter = AtomicInteger(0)
    private val managementGate = Any()
    private class ShellRecord(
        val id: String,
        val identity: RemoteConnectionIdentity,
        val selection: ExecutionBackendRegistry.Selection?,
        val execution: WorkspaceExecutionContext?
    ) {
        var setup: SshChannelCloser? = null
        var backend: SshShellBackend? = null
        var session: TerminalSession? = null
        var tab: TerminalTab? = null
    }

    private val backendSwitchGate = Mutex()
    private val shellBackends = LinkedHashMap<String, ShellRecord>()
    private var switchingBackend = false
    private val closingTabs = linkedMapOf<String, TerminalTab>()
    private val pendingFinishedTabs = linkedMapOf<String, Pair<TabInfo, Long?>>()
    private val pendingFinishedDeliveries = linkedMapOf<String, TabFinishedEvent>()

    // 后台命令退出兜底监控（见 monitorBackgroundExit），随单例生命周期常驻。
    private val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val activeTab: TerminalTab? get() = _tabs.value.firstOrNull { it.id == _activeTabId.value }

    fun tab(id: String): TerminalTab? = _tabs.value.firstOrNull { it.id == id }

    /** 仅当当前模式是 REMOTE_SSH 且已连接时才可使用。 */
    private fun ensureRemote(): Boolean =
        modeHolder.currentMode() == ExecutionMode.REMOTE_SSH && connection.isConnected()

    private fun checkNativeSsh(source: ExecutionBackendRegistry.Selection) {
        val publication = checkNotNull(source.publication) { "SSH backend publication is unavailable" }
        val backend = publication.backend
        check(source.id == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID && backend.id == source.id &&
            backend is NativeExecutionBackend && backend.terminalSessionProvider === this &&
            backend.capabilities.isRemoteEnvironment && backend.capabilities.terminal) {
            "SSH backend is not owned by this terminal manager"
        }
        publication.checkCurrent()
    }

    private fun selectedSsh(): ExecutionBackendRegistry.Selection? {
        val selected = backendRegistry?.captureSelection() ?: return null
        if (selected.id == null && selected.revision == 0L) return null
        checkNativeSsh(selected)
        return selected
    }

    private suspend fun <T> withStartGate(start: suspend () -> T): T {
        val requested = backendRegistry?.captureSelection()
        return backendSwitchGate.withLock {
            check(backendRegistry?.captureSelection() == requested) { "SSH terminal request is stale" }
            start()
        }
    }

    /** 终端页进入时调用：没有任何标签则建一个交互 shell。幂等。 */
    suspend fun ensureInitialTab(): Unit = withStartGate {
        if (_tabs.value.isEmpty()) {
            createInteractiveTabLocked()
        } else if (_activeTabId.value == null) {
            _activeTabId.value = _tabs.value.first().id
        }
    }

    /** 新建一个交互 shell 标签并设为当前。返回新标签 id。 */
    suspend fun createInteractiveTab(): String = withStartGate { createInteractiveTabLocked() }

    private suspend fun createInteractiveTabLocked(): String {
        if (!ensureRemote()) throw IllegalStateException("非远程模式或 SSH 未连接")
        return openShellTab(command = null, isBackground = false, notify = false, title = null, sourceSessionId = null).also { id ->
            _activeTabId.value = id
            FileLogger.i(TAG, "新建交互远程终端标签 $id")
        }
    }

    override suspend fun startBackgroundCommand(
        command: String,
        title: String?,
        notify: Boolean,
        sourceSessionId: String?
    ): String = withStartGate {
        sourceSessionId?.let { RuntimeOwner(RuntimeOwnerKind.AGENT, it) }
        if (!ensureRemote()) throw IllegalStateException("非远程模式或 SSH 未连接")
        val id = openShellTab(command, isBackground = true, notify = notify, title = title, sourceSessionId = sourceSessionId)
        monitorBackgroundExit(id)
        FileLogger.i(TAG, "后台命令标签 $id: $command")
        id
    }

    override suspend fun startOwnedBackgroundCommand(command: String, title: String?, notify: Boolean, owner: RuntimeOwner): String {
        require(owner.kind == RuntimeOwnerKind.AGENT)
        val execution = WorkspaceExecutionContext.current() ?: throw ExecutionSourceChangedException()
        require(execution.runtimeOwner == owner) { "Terminal execution owner mismatch" }
        execution.requireMode(ExecutionMode.REMOTE_SSH)
        return startBackgroundCommand(command, title, notify, owner.scopeId)
    }

    override suspend fun startPluginCommand(command: String, title: String?, owner: TerminalResourceOwner, onOutput: (ByteArray) -> Unit): String =
        withStartGate {
            val execution = WorkspaceExecutionContext.current() ?: error("Captured execution required")
            execution.requireMode(ExecutionMode.REMOTE_SSH)
            openShellTab(command, true, false, title, null, owner, onOutput)
        }

    override fun pluginTabStatus(id: String, owner: TerminalResourceOwner): TerminalTabStatus? =
        tab(id)?.takeIf { it.isOwnedBy(owner) }?.let { TerminalTabStatus(it.session.isRunning, (it.runState as? RunState.Finished)?.exitCode) }

    override fun writePluginInput(id: String, owner: TerminalResourceOwner, text: String, appendNewline: Boolean): Boolean =
        tab(id)?.takeIf { it.isOwnedBy(owner) }?.let { sendInput(id, text, appendNewline) } ?: false

    override fun interruptPluginTab(id: String, owner: TerminalResourceOwner): Boolean =
        tab(id)?.takeIf { it.isOwnedBy(owner) }?.let { writeBytesToTab(id, 3) } ?: false

    override suspend fun closePluginTab(id: String, owner: TerminalResourceOwner): Boolean = backendSwitchGate.withLock {
        val record = synchronized(managementGate) {
            val tab = tab(id)?.takeIf { it.isOwnedBy(owner) } ?: return@withLock false
            ownedRecordLocked(tab)
        }
        closeRecord(record)
        true
    }

    internal suspend fun closeForBackendSwitch(
        source: ExecutionBackendRegistry.Selection,
        checkCurrent: () -> Unit
    ) = closeForBackendSwitch(source, checkCurrent) {}

    internal suspend fun closeForBackendSwitch(
        source: ExecutionBackendRegistry.Selection,
        checkCurrent: () -> Unit,
        commit: suspend () -> Unit
    ) {
        val caller = currentCoroutineContext()
        fun verifySelection() {
            caller.ensureActive()
            checkCurrent()
            checkNativeSsh(source)
            check(backendRegistry == null || backendRegistry.captureSelection() == source) {
                "SSH terminal backend selection changed"
            }
        }
        verifySelection()
        val identity = connection.captureIdentity()
        fun verifySource() {
            verifySelection()
            connection.checkIdentity(identity)
            caller.ensureActive()
        }
        backendSwitchGate.withLock {
            verifySource()
            synchronized(managementGate) { switchingBackend = true }
            try {
                val departing = synchronized(managementGate) { departingLocked(source, identity) }
                for (record in departing) {
                    verifySource()
                    closeRecord(record)
                }
                synchronized(managementGate) {
                    check(departingLocked(source, identity).isEmpty()) { "SSH terminal cleanup is incomplete" }
                }
                verifySource()
                commit()
            } finally {
                synchronized(managementGate) { switchingBackend = false }
            }
        }
    }

    private fun ownedRecordLocked(tab: TerminalTab): ShellRecord {
        val record = checkNotNull(shellBackends[tab.id]) { "Untracked SSH terminal tab" }
        check(record.tab === tab && record.session === tab.session && record.backend != null &&
            tab.sourceMode == ExecutionMode.REMOTE_SSH.name && tab.capturedExecution === record.execution &&
            tab.channelGeneration == record.identity.generation.toString()) { "SSH terminal ownership changed" }
        return record
    }

    private fun departingLocked(
        source: ExecutionBackendRegistry.Selection,
        identity: RemoteConnectionIdentity
    ): List<ShellRecord> {
        val tabs = _tabs.value + closingTabs.values
        check(tabs.distinctBy { it.id }.size == tabs.size) { "SSH terminal id reused" }
        tabs.forEach { ownedRecordLocked(it) }
        return shellBackends.values.filter { record ->
            checkExclusiveLocked(record)
            check(record.tab == null || tabs.any { it === record.tab }) { "SSH terminal tab ownership is unavailable" }
            if (record.identity !== identity) {
                check(record.identity.generation != identity.generation && record.selection != null && record.selection != source) {
                    "SSH terminal connection changed"
                }
                return@filter false
            }
            check(record.selection == null || record.selection == source) { "SSH terminal publication changed" }
            record.execution?.let { capture ->
                val backend = checkNotNull(source.publication).backend
                check(capture.mode == ExecutionMode.REMOTE_SSH && capture.remoteSource?.identity === identity &&
                    (capture.workspaceRef == null || capture.workspaceRef.backendInstanceId == backend.instanceId) &&
                    (capture.executionBackend == null || capture.executionBackend === backend)) {
                    "SSH terminal execution capture does not match the departing backend"
                }
            }
            true
        }
    }

    private fun checkExclusiveLocked(record: ShellRecord) {
        check(shellBackends[record.id] === record) { "SSH terminal channel record changed" }
        val channels = listOfNotNull(record.backend?.closer?.channel, record.setup?.channel)
        check(shellBackends.values.none { other ->
            other !== record && (channels.any { it === other.backend?.closer?.channel || it === other.setup?.channel } ||
                record.session != null && record.session === other.session)
        }) { "SSH terminal channel was reused" }
    }

    private suspend fun closeRecord(record: ShellRecord) = withContext(NonCancellable) {
        synchronized(managementGate) {
            checkExclusiveLocked(record)
            record.tab?.let { target ->
                check(ownedRecordLocked(target) === record)
                if (tab(target.id) === target) detachLocked(target)
                check(closingTabs[target.id] === target) { "SSH terminal close ownership changed" }
            }
        }
        record.backend?.close()
        record.setup?.close()
        record.session?.finishIfRunning()
        record.backend?.closer?.closeAndJoin(record.session)
        record.setup?.closeAndJoin(null)
        synchronized(managementGate) {
            checkExclusiveLocked(record)
            record.tab?.let { tab -> check(closingTabs.remove(tab.id, tab)) }
            shellBackends.remove(record.id)
        }
        Unit
    }

    /**
     * 开一个 SSH shell channel，分配 PTY，构造 [TerminalSession]（接 [SshShellBackend]），
     * 加入标签列表。交互标签与后台命令共用此路径，区别仅在元数据。
     */
    private suspend fun openShellTab(
        command: String?,
        isBackground: Boolean,
        notify: Boolean,
        title: String?,
        sourceSessionId: String?,
        owner: TerminalResourceOwner? = null,
        onOutput: ((ByteArray) -> Unit)? = null
    ): String {
        val execution = WorkspaceExecutionContext.current()
        execution?.requireMode(ExecutionMode.REMOTE_SSH)
        val selection = selectedSsh()
        val identity = execution?.remoteSource?.identity ?: connection.captureIdentity()
        val channelGeneration = identity.generation.toString()
        val id = nextId()
        val record = ShellRecord(id, identity, selection, execution)
        synchronized(managementGate) {
            check(shellBackends.putIfAbsent(id, record) == null) { "SSH terminal id reused" }
        }
        val caller = currentCoroutineContext()
        fun verifyStart() {
            caller.ensureActive()
            execution?.checkCurrent()
            check(selectedSsh() == selection) { "SSH terminal backend selection changed during startup" }
            connection.checkIdentity(identity)
        }
        try {
            val backend = withContext(Dispatchers.IO) {
                verifyStart()
                val session = identity.owner.startSession()
                synchronized(managementGate) { record.setup = SshChannelCloser(session) }
                verifyStart()
                session.allocateDefaultPTY()
                verifyStart()
                val shell = session.startShell()
                val backend = SshShellBackend(shell)
                synchronized(managementGate) {
                    record.backend = backend
                    if (session === shell) record.setup = null
                }
                verifyStart()
                synchronized(managementGate) { record.setup = null }
                backend
            }
            verifyStart()
            val termSession = TerminalSession(TRANSCRIPT_ROWS, AppRemoteSessionClient(), backend)
            if (onOutput != null) termSession.setRawOutputListener { _, data, length -> onOutput(data.copyOf(length)) }
            synchronized(managementGate) { record.session = termSession }
            termSession.updateSize(DEFAULT_COLUMNS, DEFAULT_ROWS)
            verifyStart()
            connection.gitCredentialEnvironmentPrefix(identity).takeIf { it.isNotEmpty() }?.let { prefix ->
                verifyStart()
                termSession.write(prefix + "\n")
            }
            val wsPath = execution?.remoteSource?.workspaceRoot ?: workspaceRepository.currentPath()
            if (wsPath.isNotBlank() && wsPath != "/") {
                val cd = if (execution == null) {
                    "cd ~/workspace 2>/dev/null || cd ${shellQuote(wsPath.trimEnd('/'))} 2>/dev/null"
                } else {
                    "cd ${shellQuote(wsPath.trimEnd('/'))} || exit"
                }
                verifyStart()
                termSession.write(cd + "\n")
            }
            if (command != null) {
                val init = if (owner != null) {
                    "exec /bin/sh -c ${shellQuote(command)}"
                } else if (notify) {
                    "$command; ec=\$?; echo \"$EXIT_MARKER_PREFIX\$ec]\"; exit \$ec"
                } else {
                    "$command; ec=\$?; echo \"$EXIT_MARKER_PREFIX\$ec]\"; exec /bin/sh"
                }
                verifyStart()
                termSession.write(init + "\n")
            }
            val tab = TerminalTab(
                id = id,
                title = title ?: id,
                session = termSession,
                isBackground = isBackground,
                command = command,
                notifyOnExit = notify,
                sourceSessionId = sourceSessionId,
                runState = RunState.Running,
                sourceMode = ExecutionMode.REMOTE_SSH.name,
                channelGeneration = channelGeneration,
                ownerPluginId = owner?.pluginId,
                ownerResourceId = owner?.resourceId,
                capturedExecution = execution,
                executionGeneration = currentCoroutineContext()[SessionExecutionGeneration]?.forSession(sourceSessionId)
            )
            verifyStart()
            synchronized(managementGate) {
                check(shellBackends[id] === record) { "SSH terminal channel record changed during startup" }
                record.tab = tab
                addTab(tab)
                if (owner == null && _activeTabId.value == null) _activeTabId.value = id
            }
            return id
        } catch (failure: Throwable) {
            runCatching { closeRecord(record) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    override fun sendInput(id: String, input: String, appendNewline: Boolean): Boolean {
        val tab = tab(id) ?: return false
        if (tab.runState !is RunState.Running) return false
        val text = if (appendNewline && !input.endsWith("\n")) input + "\n" else input
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isNotEmpty()) protectInput(tab)
        tab.session.write(bytes, 0, bytes.size)
        return true
    }

    override fun writeToTab(id: String, text: String): Boolean {
        val tab = tab(id) ?: return false
        if (tab.runState !is RunState.Running) return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isNotEmpty()) protectInput(tab)
        tab.session.write(bytes, 0, bytes.size)
        return true
    }

    override fun writeBytesToTab(id: String, vararg bytes: Int): Boolean {
        val tab = tab(id) ?: return false
        if (tab.runState !is RunState.Running) return false
        val arr = ByteArray(bytes.size) { bytes[it].toByte() }
        if (arr.isNotEmpty()) protectInput(tab)
        tab.session.write(arr, 0, arr.size)
        return true
    }

    private fun ownedInputTab(id: String, owner: RuntimeOwner): TerminalTab? =
        tab(id)?.takeIf { it.runState is RunState.Running && it.isAccessibleTo(owner) }
            ?.also { it.checkOwnedInputExecution() }

    override fun sendOwnedInput(id: String, owner: RuntimeOwner, input: String, appendNewline: Boolean): Boolean =
        ownedInputTab(id, owner)?.let { sendInput(it.id, input, appendNewline) } ?: false

    override fun writeOwnedText(id: String, owner: RuntimeOwner, text: String): Boolean =
        ownedInputTab(id, owner)?.let { writeToTab(it.id, text) } ?: false

    override fun writeOwnedBytes(id: String, owner: RuntimeOwner, vararg bytes: Int): Boolean =
        ownedInputTab(id, owner)?.let { writeBytesToTab(it.id, *bytes) } ?: false

    override fun getTabOutput(id: String): String? {
        val tab = tab(id) ?: return null
        return runCatching { tab.readOutput() }.getOrDefault("")
    }

    override fun listTabs(): List<TabInfo> = _tabs.value.filter { it.ownerPluginId == null }.map {
        TabInfo(
            id = it.id,
            title = it.title,
            isBackground = it.isBackground,
            running = it.runState is RunState.Running,
            command = it.command,
            runtimeOwner = it.runtimeOwner
        )
    }

    override fun listAllOwnedTabs(owner: RuntimeOwner): List<TabInfo> = synchronized(managementGate) {
        val closing = closingTabs.values.filter { it.runtimeOwner == owner }.map {
            TabInfo(it.id, it.title, it.isBackground, true, it.command, runtimeOwner = it.runtimeOwner, cleanupStatus = "PENDING")
        }
        listOwnedTabs(owner) + closing + pendingFinishedTabs.values.filter { it.first.runtimeOwner == owner }.map { it.first }
    }

    override fun pendingFinishedEvents(): List<TabFinishedEvent> = synchronized(managementGate) {
        pendingFinishedDeliveries.values.toList()
    }

    override fun acknowledgeFinishedEvent(event: TabFinishedEvent) {
        synchronized(managementGate) {
            val pending = pendingFinishedTabs[event.tabId] ?: return
            if (event.sourceMode == ExecutionMode.REMOTE_SSH.name &&
                ((pending.first.runtimeOwner?.kind == RuntimeOwnerKind.AGENT && pending.first.runtimeOwner?.scopeId == event.sourceSessionId) ||
                    (pending.first.runtimeOwner?.kind == RuntimeOwnerKind.TERMINAL && event.sourceSessionId == null)) &&
                pending.second == event.executionGeneration && pendingFinishedDeliveries[event.tabId]?.deliveryId == event.deliveryId) {
                pendingFinishedTabs.remove(event.tabId)
                pendingFinishedDeliveries.remove(event.tabId)
            }
        }
    }

    override fun resizeOwnedTab(id: String, owner: RuntimeOwner, columns: Int, rows: Int): Boolean {
        require(columns in 1..4096 && rows in 1..4096)
        val tab = tab(id)?.takeIf { it.runState is RunState.Running && it.isAccessibleTo(owner) } ?: return false
        tab.session.updateSize(columns, rows)
        return true
    }

    override fun signalOwnedTab(id: String, owner: RuntimeOwner, signal: Int): Boolean =
        signal == 2 && writeOwnedBytes(id, owner, 3)

    override fun closeTab(id: String): Boolean {
        val record = synchronized(managementGate) {
            if (switchingBackend) return false
            val target = tab(id) ?: return false
            val record = ownedRecordLocked(target)
            checkExclusiveLocked(record)
            detachLocked(target)
            record.backend?.close()
            record
        }
        scheduleCleanup(record)
        return true
    }

    private fun scheduleCleanup(record: ShellRecord) {
        monitorScope.launch {
            backendSwitchGate.withLock {
                val pending = synchronized(managementGate) {
                    shellBackends[record.id] === record && closingTabs[record.id] === record.tab
                }
                if (!pending) return@withLock
                runCatching { closeRecord(record) }.onFailure {
                    FileLogger.w(TAG, "SSH terminal cleanup is unconfirmed for ${record.id}", it)
                }
            }
        }
    }

    private fun detachLocked(tab: TerminalTab) {
        check(closingTabs.putIfAbsent(tab.id, tab) == null) { "SSH terminal is already closing" }
        val remaining = _tabs.value.filterNot { it === tab }
        _tabs.value = remaining
        if (_activeTabId.value == tab.id) _activeTabId.value = remaining.lastOrNull()?.id
        tab.onUserInput = {}
        tab.session.setRawOutputListener(null)
        tab.view = null
        releaseKeepalive(tab.id)
        bumpRevision()
        FileLogger.i(TAG, "关闭远程终端标签 ${tab.id}")
    }

    fun activate(id: String) {
        if (_tabs.value.any { it.id == id }) _activeTabId.value = id
    }

    fun rename(id: String, title: String) {
        tab(id)?.let {
            it.title = title
            bumpRevision()
        }
    }

    /** 向当前活动标签写入文本（额外按键行：方向键/Tab 等）。 */
    fun writeToActive(text: String) {
        _activeTabId.value?.let { writeToTab(it, text) }
    }

    /** 向当前活动标签写入原始字节（控制字符，如 Ctrl-C=0x03）。 */
    fun writeBytesToActive(vararg bytes: Int) {
        _activeTabId.value?.let { writeBytesToTab(it, *bytes) }
    }

    private fun nextId(): String = "term-${idCounter.incrementAndGet()}"

    private fun addTab(tab: TerminalTab) {
        _tabs.value = _tabs.value + tab
        tab.onUserInput = { this.tab(tab.id)?.let { protectInput(it) } }
        TaskKeepaliveController.acquire(context, keepaliveOwner(tab.id), cpu = tab.isBackground, network = tab.isBackground)
        bumpRevision()
    }

    private fun keepaliveOwner(id: String): String = "remote:$id"

    private fun protectInput(tab: TerminalTab) {
        if (tab.runState is RunState.Running) {
            TaskKeepaliveController.acquireForInput(context, "${keepaliveOwner(tab.id)}:input")
        }
    }

    private fun releaseKeepalive(id: String) {
        TaskKeepaliveController.release(context, keepaliveOwner(id))
        TaskKeepaliveController.release(context, "${keepaliveOwner(id)}:input")
    }

    private fun bumpRevision() {
        _revision.value = _revision.value + 1
        KeepaliveNotificationState.updateTerminals(
            TerminalNotificationSource.SSH,
            _tabs.value.filter { it.runState is RunState.Running }.map {
                TerminalNotificationSession(it.id, it.isBackground && !it.commandFinished)
            }
        )
    }

    /**
     * 远程后台命令的退出兜底：交互式 shell channel 不保证在命令结束时及时关闭，单靠
     * onSessionFinished 可能永远收不到；轮询输出中的退出标记强制收尾（与本地实现对齐）。
     */
    private fun monitorBackgroundExit(tabId: String) {
        monitorScope.launch(Dispatchers.Main.immediate) {
            var seenExitCode: Int? = null
            var lastRevision = -1L
            while (true) {
                val current = tab(tabId) ?: return@launch
                if (current.runState !is RunState.Running) return@launch
                if (seenExitCode == null) {
                    if (current.outputRevision != lastRevision) {
                        val output = getTabOutput(tabId) ?: return@launch
                        lastRevision = current.outputRevision
                        seenExitCode = extractExitCode(output)
                        current.markerExitCode = seenExitCode
                    }
                } else {
                    delay(EXIT_MARKER_GRACE_MS)
                    val tab2 = tab(tabId) ?: return@launch
                    if (tab2.runState is RunState.Running) {
                        tab2.commandFinished = true
                        if (tab2.notifyOnExit) {
                            finishTab(tab2, seenExitCode)
                        } else {
                            TaskKeepaliveController.acquire(context, keepaliveOwner(tabId), cpu = false, network = false)
                            bumpRevision()
                        }
                    }
                    return@launch
                }
                delay(EXIT_MARKER_POLL_MS)
            }
        }
    }

    private fun extractExitCode(output: String): Int? = commandExitCode(output)

    private fun finishTab(tab: TerminalTab, exitCode: Int) {
        if (!tab.finish(exitCode)) return
        val completedExitCode = (tab.runState as RunState.Finished).exitCode
        releaseKeepalive(tab.id)
        bumpRevision()
        if (tab.ownerPluginId == null && tab.notifyOnExit && !tab.finishedNotified) {
            synchronized(managementGate) {
                pendingFinishedTabs[tab.id] = TabInfo(tab.id, tab.title, tab.isBackground, false, tab.command,
                    runtimeOwner = tab.runtimeOwner, cleanupStatus = "NOTIFICATION_PENDING") to tab.executionGeneration
            }
            tab.finishedNotified = true
            val event = TabFinishedEvent(
                tab.id, tab.title, tab.command, completedExitCode, tab.sourceSessionId,
                tailOutput = getTabOutput(tab.id)?.takeTailLines(TAIL_LINES),
                sourceMode = tab.sourceMode,
                channelGeneration = tab.channelGeneration,
                executionGeneration = tab.executionGeneration
            )
            synchronized(managementGate) { pendingFinishedDeliveries[tab.id] = event }
            _tabFinishedEvents.tryEmit(event)
        }
    }

    /** 远程模式的 [TerminalSessionClient] 实现，回调与本地一致。 */
    private inner class AppRemoteSessionClient : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            _tabs.value.firstOrNull { it.session === changedSession }?.let { tab ->
                tab.outputState.changed()
                tab.view?.onScreenUpdated()
            }
        }

        override fun onTitleChanged(changedSession: TerminalSession) {}
        override fun onSessionFinished(finishedSession: TerminalSession) {
            _tabs.value.firstOrNull { it.session === finishedSession }?.let { target ->
                val exitCode = if (target.isBackground && target.notifyOnExit) {
                    target.markerExitCode ?: extractExitCode(getTabOutput(target.id).orEmpty()) ?: finishedSession.exitStatus
                } else finishedSession.exitStatus
                finishTab(target, exitCode)
            } ?: synchronized(managementGate) {
                shellBackends.values.singleOrNull { it.session === finishedSession }
            }?.let(::scheduleCleanup)
        }

        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
            if (text.isNullOrEmpty()) return
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("terminal", text))
        }

        override fun onPasteTextFromClipboard(session: TerminalSession?) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val text = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() ?: return
            if (text.isNotEmpty()) {
                session?.let { target -> _tabs.value.firstOrNull { it.session === target }?.let { writeToTab(it.id, text) } }
            }
        }
        override fun onBell(session: TerminalSession) {}
        override fun onColorsChanged(session: TerminalSession) {}
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) { FileLogger.e(tag ?: TAG, message ?: "") }
        override fun logWarn(tag: String?, message: String?) { FileLogger.w(tag ?: TAG, message ?: "") }
        override fun logInfo(tag: String?, message: String?) { FileLogger.i(tag ?: TAG, message ?: "") }
        override fun logDebug(tag: String?, message: String?) { FileLogger.d(tag ?: TAG, message ?: "") }
        override fun logVerbose(tag: String?, message: String?) { FileLogger.d(tag ?: TAG, message ?: "") }
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) { FileLogger.e(tag ?: TAG, message ?: "", e) }
        override fun logStackTrace(tag: String?, e: Exception?) { FileLogger.e(tag ?: TAG, "", e) }
    }
}
