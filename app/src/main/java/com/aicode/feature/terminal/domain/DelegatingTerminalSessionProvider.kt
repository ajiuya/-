package com.aicode.feature.terminal.domain

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import dagger.Lazy
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Singleton
class DelegatingTerminalSessionProvider @Inject constructor(
    private val modeHolder: ExecutionModeHolder,
    private val local: TerminalSessionManager,
    private val remote: RemoteTerminalSessionManager,
    private val backendRegistry: ExecutionBackendRegistry? = null,
    private val workspaces: Lazy<WorkspaceRepository>? = null
) : TerminalSessionProvider {
    private data class Route(val provider: TerminalSessionProvider, val source: Source? = null)

    private class Source(
        val execution: WorkspaceExecutionContext,
        val provider: TerminalSessionProvider,
        val selection: ExecutionBackendRegistry.Selection?
    ) {
        val publication = selection?.publication
        val resources = LinkedHashMap<String, Resource>()
        var ambiguousIdentity = false
    }
    private class Resource(val source: Source, val rawId: String) {
        val id = "backend-tab:${UUID.randomUUID()}"
        var owner: RuntimeOwner? = null
        var pluginOwner: TerminalResourceOwner? = null
        var snapshot: TabInfo? = null
        var claimed = false
        var closed = false
    }
    private class Finished(val source: Source, val original: TabFinishedEvent, val exposed: TabFinishedEvent)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val sources = ArrayList<Source>()
    private val resources = LinkedHashMap<String, Resource>()
    private val finished = LinkedHashMap<String, Finished>()
    private val pluginEvents = MutableSharedFlow<TabFinishedEvent>(extraBufferCapacity = 64)

    private class BackendRetirement {
        var starts = 0
        var drained: CompletableDeferred<Unit>? = null
    }

    private val nativePluginResources = LinkedHashMap<Pair<String, TerminalResourceOwner>, TerminalSessionProvider>()
    private val backendRetirements = LinkedHashMap<ExecutionBackendRegistry.Publication, BackendRetirement>()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override val tabFinishedEvents: SharedFlow<TabFinishedEvent> =
        merge(local.tabFinishedEvents, remote.tabFinishedEvents, pluginEvents)
            .shareIn(scope, SharingStarted.Eagerly, replay = 0)

    private fun route(): Route {
        val execution = WorkspaceExecutionContext.current()
        execution?.checkCurrent()
        val selection = backendRegistry?.captureSelection()
        val publication = selection?.publication
        if (selection?.id != null && publication == null) {
            throw CancellationException("The selected terminal backend publication is unavailable")
        }
        publication?.checkCurrent()
        val selected = publication?.backend
        if (execution?.workspaceRef?.backendKind == WorkspaceRef.BackendKind.PLUGIN) {
            val backend = execution.executionBackend ?: unsupported()
            if (selection != null && (selected == null || selected.id != backend.id || selected.instanceId != backend.instanceId)) {
                throw CancellationException("The captured terminal backend publication changed")
            }
            val source = remember(execution, selection)
            source.checkCurrent()
            return Route(source.provider, source)
        }
        if (selected?.let { WorkspaceRef.kindOf(it.instanceId) == WorkspaceRef.BackendKind.PLUGIN } == true ||
            execution == null && workspaces?.get()?.selection?.value?.workspace?.type == WorkspaceType.PLUGIN) {
            throw CancellationException("A captured plugin terminal backend is required")
        }
        val mode = execution?.mode ?: modeHolder.currentMode()
        return Route(if (mode == ExecutionMode.REMOTE_SSH) remote else local)
    }

    private fun Source.checkCurrent() {
        if (selection != null && backendRegistry?.captureSelection() != selection) {
            throw CancellationException("The captured terminal backend selection changed")
        }
        publication?.checkCurrent()
        execution.checkCurrent()
    }

    private fun registerStart(publication: ExecutionBackendRegistry.Publication) {
        synchronized(lock) {
            val state = backendRetirements.getOrPut(publication) { BackendRetirement() }
            if (state.drained != null) throw CancellationException("Terminal backend is switching")
            state.starts++
        }
    }

    private fun releaseStart(publication: ExecutionBackendRegistry.Publication) {
        val drained = synchronized(lock) {
            val state = backendRetirements.getValue(publication)
            if (--state.starts != 0) return
            if (state.drained == null) backendRetirements.remove(publication)
            state.drained
        }
        drained?.complete(Unit)
    }

    private fun remember(execution: WorkspaceExecutionContext, selection: ExecutionBackendRegistry.Selection?): Source {
        val backend = execution.executionBackend ?: unsupported()
        fun existingLocked(): Source? {
            if (selection?.publication?.let { backendRetirements[it]?.drained } != null) {
                throw CancellationException("Terminal backend is switching")
            }
            val existing = sources.firstOrNull { it.execution.executionBackend === backend }
            if (existing != null && (existing.selection != selection || existing.execution.workspaceRef != execution.workspaceRef)) {
                throw CancellationException("Terminal backend capture changed")
            }
            return existing
        }
        synchronized(lock) { existingLocked() }?.let { return it }
        if (!backend.capabilities.terminal) unsupported()
        val provider = backend.terminalSessionProvider ?: unsupported()
        if (provider === local || provider === remote || provider === this) unsupported()
        execution.checkCurrent()
        val source = Source(
            execution = WorkspaceExecutionContext(
                mode = execution.mode,
                fileCacheIdentity = execution.fileCacheIdentity,
                fileAccess = execution.fileAccess,
                localMapping = execution.localMapping,
                remoteSource = execution.remoteSource,
                localFolderSnapshot = execution.localFolderSnapshot,
                runtimeOwner = execution.runtimeOwner,
                localRuntimeCapture = execution.localRuntimeCapture,
                profileSnapshot = execution.profileSnapshot,
                runtimeWorkspaceSource = execution.runtimeWorkspaceSource,
                cancellationJob = null,
                workspaceRef = execution.workspaceRef,
                executionBackend = execution.executionBackend,
                workspacePath = execution.workspacePath,
                checkSource = execution::checkStableSource
            ),
            provider = provider,
            selection = selection
        )
        source.checkCurrent()
        val events = provider.tabFinishedEvents
        synchronized(lock) {
            existingLocked()?.let { return it }
            sources += source
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                events.collect { event -> pluginEvents.emit(expose(source, event)) }
            }
        }
        return source
    }

    private fun resource(source: Source, rawId: String): Resource = synchronized(lock) {
        source.resources.getOrPut(rawId) { Resource(source, rawId).also { resources[it.id] = it } }
    }

    private fun expose(source: Source, event: TabFinishedEvent): TabFinishedEvent = synchronized(lock) {
        val resource = resource(source, event.tabId)
        resource.snapshot = (resource.snapshot ?: TabInfo(resource.id, event.title, true, false, event.command,
            runtimeOwner = resource.owner)).copy(running = false, exitCode = event.exitCode.takeIf { event.exitKnown },
            exitKnown = event.exitKnown, taskStatus = if (event.exitKnown) "EXITED" else "UNKNOWN")
        finished.values.firstOrNull { it.source === source && it.original.deliveryId == event.deliveryId }?.exposed
            ?: event.copy(tabId = resource.id,
                sourceMode = event.sourceMode ?: "PLUGIN", channelGeneration = event.channelGeneration ?: source.execution.fileCacheIdentity).also { exposed ->
                finished[exposed.deliveryId] = Finished(source, event, exposed)
            }
    }

    private fun expose(source: Source, tab: TabInfo, owner: RuntimeOwner? = tab.runtimeOwner): TabInfo = synchronized(lock) {
        val resource = resource(source, tab.id)
        if (!resource.claimed && resource.owner == null) resource.owner = owner
        check(owner == null || owner == resource.owner) { "Terminal resource ownership changed" }
        tab.copy(id = resource.id, runtimeOwner = resource.owner).also { resource.snapshot = it }
    }

    private fun check(resource: Resource) {
        if (synchronized(lock) { resource.closed }) throw CancellationException("Terminal resource is closed")
        val current = WorkspaceExecutionContext.current()
        current?.checkCurrent()
        if (current != null && (current.workspaceRef != resource.source.execution.workspaceRef ||
                current.executionBackend !== resource.source.execution.executionBackend)) {
            throw CancellationException("Terminal resource belongs to another captured backend")
        }
        resource.source.checkCurrent()
    }

    private fun owned(id: String, owner: RuntimeOwner): Resource? = synchronized(lock) {
        resources[id]?.takeIf { it.owner == owner }
    }

    private fun pluginOwned(id: String, owner: TerminalResourceOwner): Resource? = synchronized(lock) {
        resources[id]?.takeIf { it.pluginOwner == owner }
    }

    private fun <T> use(resource: Resource, block: (TerminalSessionProvider, String) -> T): T {
        check(resource)
        return (WorkspaceExecutionContext.current() ?: resource.source.execution).useCaptured {
            block(resource.source.provider, resource.rawId).also { check(resource) }
        }
    }

    private suspend fun <T> useSuspending(resource: Resource, block: suspend (TerminalSessionProvider, String) -> T): T {
        check(resource)
        return withContext(resource.source.execution) {
            block(resource.source.provider, resource.rawId).also { check(resource) }
        }
    }

    private suspend fun start(
        owner: RuntimeOwner? = null,
        pluginOwner: TerminalResourceOwner? = null,
        block: suspend (TerminalSessionProvider) -> String
    ): String {
        val execution = WorkspaceExecutionContext.current()
        val (provider, source) = route()
        if (source == null) {
            val rawId = block(provider)
            if (pluginOwner != null) synchronized(lock) { nativePluginResources[rawId to pluginOwner] = provider }
            execution?.checkCurrent()
            return rawId
        }
        val publication = source.publication
        publication?.let(::registerStart)
        var started: Resource? = null
        try {
            currentCoroutineContext().ensureActive()
            execution?.checkCurrent()
            source.checkCurrent()
            val rawId = block(provider)
            val binding = synchronized(lock) {
                val resource = resource(source, rawId)
                if (resource.claimed || resource.closed || resource.owner != null && resource.owner != owner) {
                    source.ambiguousIdentity = true
                    throw CancellationException("Terminal backend reused a resource identity")
                }
                resource.claimed = true
                resource.owner = owner
                resource.pluginOwner = pluginOwner
                resource
            }
            started = binding
            currentCoroutineContext().ensureActive()
            execution?.checkCurrent()
            source.checkCurrent()
            return binding.id
        } catch (failure: Throwable) {
            started?.let { resource ->
                runCatching { withContext(NonCancellable) { closeCaptured(resource) } }
                    .exceptionOrNull()?.let(failure::addSuppressed)
            }
            throw failure
        } finally {
            publication?.let(::releaseStart)
        }
    }

    override suspend fun startBackgroundCommand(command: String, title: String?, notify: Boolean, sourceSessionId: String?): String =
        start { it.startBackgroundCommand(command, title, notify, sourceSessionId) }

    override suspend fun startOwnedBackgroundCommand(command: String, title: String?, notify: Boolean, owner: RuntimeOwner): String =
        start(owner = owner) { it.startOwnedBackgroundCommand(command, title, notify, owner) }

    override suspend fun startPluginCommand(command: String, title: String?, owner: TerminalResourceOwner, onOutput: (ByteArray) -> Unit): String {
        val execution = WorkspaceExecutionContext.current()
        return start(pluginOwner = owner) { provider ->
            provider.startPluginCommand(command, title, owner) { bytes ->
                execution?.checkCurrent()
                onOutput(bytes)
                execution?.checkCurrent()
            }
        }
    }

    private fun nativePluginBackend(id: String, owner: TerminalResourceOwner): TerminalSessionProvider? {
        synchronized(lock) { nativePluginResources[id to owner] }?.let { return it }
        val selected = backendRegistry?.captureSelection()
        if (WorkspaceExecutionContext.current()?.workspaceRef?.backendKind == WorkspaceRef.BackendKind.PLUGIN ||
            selected?.id != null && selected.id != ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID &&
                selected.id != ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID) return null
        return listOf(local, remote).firstOrNull { it.pluginTabStatus(id, owner) != null }
    }

    override fun pluginTabStatus(id: String, owner: TerminalResourceOwner): TerminalTabStatus? =
        pluginOwned(id, owner)?.let { resource -> use(resource) { provider, raw -> provider.pluginTabStatus(raw, owner) } }
            ?: if (id.startsWith("backend-tab:")) null else nativePluginBackend(id, owner)?.pluginTabStatus(id, owner)

    override fun writePluginInput(id: String, owner: TerminalResourceOwner, text: String, appendNewline: Boolean): Boolean =
        pluginOwned(id, owner)?.let { resource -> use(resource) { provider, raw -> provider.writePluginInput(raw, owner, text, appendNewline) } }
            ?: (!id.startsWith("backend-tab:") && nativePluginBackend(id, owner)?.writePluginInput(id, owner, text, appendNewline) == true)

    override fun interruptPluginTab(id: String, owner: TerminalResourceOwner): Boolean =
        pluginOwned(id, owner)?.let { resource -> use(resource) { provider, raw -> provider.interruptPluginTab(raw, owner) } }
            ?: (!id.startsWith("backend-tab:") && nativePluginBackend(id, owner)?.interruptPluginTab(id, owner) == true)

    override suspend fun closePluginTab(id: String, owner: TerminalResourceOwner): Boolean {
        val resource = pluginOwned(id, owner)
        if (resource != null) {
            val result = useSuspending(resource) { provider, raw -> provider.closePluginTab(raw, owner) }
            if (result) synchronized(lock) { resource.closed = true }
            return result
        }
        if (id.startsWith("backend-tab:")) return false
        val backend = nativePluginBackend(id, owner) ?: return false
        return backend.closePluginTab(id, owner).also { closed ->
            if (closed) synchronized(lock) { nativePluginResources.remove(id to owner, backend) }
        }
    }

    private fun <T> raw(id: String, missing: T, block: (TerminalSessionProvider, String) -> T): T {
        val resource = synchronized(lock) { resources[id] }
        if (resource != null) {
            if (resource.owner != null || resource.pluginOwner != null) return missing
            return use(resource, block)
        }
        if (id.startsWith("backend-tab:")) return missing
        val execution = WorkspaceExecutionContext.current()
        val (provider, source) = route()
        if (source != null) return missing
        return block(provider, id).also { execution?.checkCurrent() }
    }

    override fun sendInput(id: String, input: String, appendNewline: Boolean): Boolean = raw(id, false) { provider, raw -> provider.sendInput(raw, input, appendNewline) }
    override fun writeToTab(id: String, text: String): Boolean = raw(id, false) { provider, raw -> provider.writeToTab(raw, text) }
    override fun writeBytesToTab(id: String, vararg bytes: Int): Boolean = raw(id, false) { provider, raw -> provider.writeBytesToTab(raw, *bytes) }
    override fun getTabOutput(id: String): String? = raw(id, null) { provider, raw -> provider.getTabOutput(raw) }
    override fun closeTab(id: String): Boolean = raw(id, false) { provider, raw -> provider.closeTab(raw) }.also { closed ->
        if (closed) synchronized(lock) { resources[id]?.closed = true }
    }

    override fun listTabs(): List<TabInfo> {
        val execution = WorkspaceExecutionContext.current()
        val (provider, source) = route()
        return provider.listTabs().map { if (source == null) it else expose(source, it) }.also {
            source?.checkCurrent()
            execution?.checkCurrent()
        }
    }

    override fun listOwnedTabs(owner: RuntimeOwner): List<TabInfo> {
        val execution = WorkspaceExecutionContext.current()
        val (provider, source) = route()
        val tabs = provider.listOwnedTabs(owner)
        execution?.checkCurrent()
        source?.checkCurrent()
        return if (source == null) tabs else ownedSnapshots(source, owner, tabs)
    }

    override fun listAllOwnedTabs(owner: RuntimeOwner): List<TabInfo> {
        val result = ArrayList<TabInfo>()
        result += local.listAllOwnedTabs(owner)
        result += remote.listAllOwnedTabs(owner)
        val captured = synchronized(lock) { sources.toList() }
        captured.forEach { source ->
            val tabs = try {
                source.checkCurrent()
                source.provider.listAllOwnedTabs(owner).also { source.checkCurrent() }
            } catch (failure: Exception) {
                if (runCatching { source.checkCurrent() }.isSuccess) throw failure
                emptyList()
            }
            result += ownedSnapshots(source, owner, tabs)
        }
        return result
    }

    private fun ownedSnapshots(source: Source, owner: RuntimeOwner, tabs: List<TabInfo>): List<TabInfo> = synchronized(lock) {
        val visible = tabs.associate { tab -> tab.id to expose(source, tab, owner) }
        source.resources.values.filter { it.owner == owner && !it.closed }.map { resource ->
            visible[resource.rawId] ?: resource.snapshot?.takeUnless { it.running }?.copy(cleanupStatus = "UNKNOWN")
                ?: (resource.snapshot ?: TabInfo(resource.id, resource.id, true, false, null, runtimeOwner = owner)).copy(
                    running = false, exitCode = null, exitKnown = false, taskStatus = "UNKNOWN", cleanupStatus = "UNKNOWN"
                )
        }
    }

    override fun pendingFinishedEvents(): List<TabFinishedEvent> {
        val captured = synchronized(lock) { sources.toList() }
        captured.forEach { source ->
            try {
                source.checkCurrent()
                source.provider.pendingFinishedEvents().forEach { expose(source, it) }
            } catch (failure: Exception) {
                if (runCatching { source.checkCurrent() }.isSuccess) throw failure
            }
        }
        return local.pendingFinishedEvents() + remote.pendingFinishedEvents() + synchronized(lock) { finished.values.map { it.exposed } }
    }

    override fun acknowledgeFinishedEvent(event: TabFinishedEvent) {
        val binding = synchronized(lock) { finished.remove(event.deliveryId) }
        if (binding != null) {
            if (runCatching { binding.source.checkCurrent() }.isSuccess) {
                binding.source.provider.acknowledgeFinishedEvent(binding.original)
            }
        } else if (!event.tabId.startsWith("backend-tab:")) {
            local.acknowledgeFinishedEvent(event)
            remote.acknowledgeFinishedEvent(event)
        }
    }

    private fun <T> useOwned(id: String, owner: RuntimeOwner, missing: T, block: (TerminalSessionProvider, String) -> T): T {
        val resource = owned(id, owner)
        if (resource != null) return use(resource, block)
        if (id.startsWith("backend-tab:")) return missing
        val execution = WorkspaceExecutionContext.current()
        val (provider, source) = route()
        if (source != null) return missing
        return block(provider, id).also { execution?.checkCurrent() }
    }

    override fun getOwnedTabOutput(id: String, owner: RuntimeOwner): String? =
        useOwned(id, owner, null) { provider, raw -> provider.getOwnedTabOutput(raw, owner) }
    override fun sendOwnedInput(id: String, owner: RuntimeOwner, input: String, appendNewline: Boolean): Boolean =
        useOwned(id, owner, false) { provider, raw -> provider.sendOwnedInput(raw, owner, input, appendNewline) }
    override fun writeOwnedText(id: String, owner: RuntimeOwner, text: String): Boolean =
        useOwned(id, owner, false) { provider, raw -> provider.writeOwnedText(raw, owner, text) }
    override fun writeOwnedBytes(id: String, owner: RuntimeOwner, vararg bytes: Int): Boolean =
        useOwned(id, owner, false) { provider, raw -> provider.writeOwnedBytes(raw, owner, *bytes) }
    override fun resizeOwnedTab(id: String, owner: RuntimeOwner, columns: Int, rows: Int): Boolean =
        useOwned(id, owner, false) { provider, raw -> provider.resizeOwnedTab(raw, owner, columns, rows) }
    override fun signalOwnedTab(id: String, owner: RuntimeOwner, signal: Int): Boolean =
        useOwned(id, owner, false) { provider, raw -> provider.signalOwnedTab(raw, owner, signal) }

    override suspend fun closeOwnedTab(id: String, owner: RuntimeOwner): TerminalCloseResult? {
        val resource = owned(id, owner)
        if (resource != null) {
            val result = useSuspending(resource) { provider, raw -> provider.closeOwnedTab(raw, owner) } ?: return null
            if (result.cleanup == LocalRuntimeCleanup.VERIFIED) synchronized(lock) { resource.closed = true }
            return if (result.cleanup == null) TerminalCloseResult(LocalRuntimeCleanup.UNKNOWN) else result
        }
        if (id.startsWith("backend-tab:")) return null
        val execution = WorkspaceExecutionContext.current()
        val (provider, source) = route()
        if (source != null) return null
        return provider.closeOwnedTab(id, owner).also { execution?.checkCurrent() }
    }

    internal suspend fun closeForBackendSwitch(
        selection: ExecutionBackendRegistry.Selection,
        checkCurrent: () -> Unit,
        commit: suspend () -> Unit
    ) {
        val publication = selection.publication ?: error("Departing backend publication is unavailable")
        val caller = currentCoroutineContext()
        fun verify() {
            caller.ensureActive()
            checkCurrent()
            publication.checkCurrent()
            if (backendRegistry != null && backendRegistry.captureSelection() != selection) {
                throw CancellationException("Departing terminal backend selection changed")
            }
        }
        verify()
        val backend = publication.backend
        check(selection.id == backend.id) { "Departing backend publication does not match selection" }
        when (WorkspaceRef.kindOf(backend.instanceId)) {
            WorkspaceRef.BackendKind.NATIVE_LOCAL -> {
                check(backend is NativeExecutionBackend && backend.terminalSessionProvider === local &&
                    !backend.capabilities.isRemoteEnvironment) { "Departing local terminal manager changed" }
                local.closeForBackendSwitch(selection, ::verify, commit)
            }
            WorkspaceRef.BackendKind.NATIVE_SSH -> {
                check(backend is NativeExecutionBackend && backend.terminalSessionProvider === remote &&
                    backend.capabilities.isRemoteEnvironment) { "Departing SSH terminal manager changed" }
                remote.closeForBackendSwitch(selection, ::verify, commit)
            }
            WorkspaceRef.BackendKind.PLUGIN -> {
                check(backendRegistry != null) { "Plugin terminal publication registry is unavailable" }
                closePluginBackend(publication, ::verify, commit)
            }
        }
    }

    private suspend fun closePluginBackend(
        publication: ExecutionBackendRegistry.Publication,
        checkCurrent: () -> Unit,
        commit: suspend () -> Unit
    ) {
        val drained = CompletableDeferred<Unit>()
        val pending = synchronized(lock) {
            val state = backendRetirements.getOrPut(publication) { BackendRetirement() }
            check(state.drained == null) { "Backend terminal cleanup is already in progress" }
            state.drained = drained
            state.starts != 0
        }
        try {
            if (pending) drained.await()
            checkCurrent()
            val captured = synchronized(lock) { sources.filter { it.publication === publication } }
            for (source in captured) {
                val pendingResources = synchronized(lock) {
                    check(!source.ambiguousIdentity) { "Terminal resource identity is ambiguous" }
                    source.resources.values.filterNot { it.closed }
                }
                for (resource in pendingResources) {
                    checkCurrent()
                    closeCaptured(resource)
                }
                checkCurrent()
                withContext(Dispatchers.IO + source.execution) {
                    try {
                        source.checkCurrent()
                    } catch (failure: Exception) {
                        if (synchronized(lock) { source.resources.values.any { !it.closed } }) throw failure
                        return@withContext
                    }
                    val remaining = source.provider.listTabs()
                    source.checkCurrent()
                    synchronized(lock) {
                        remaining.forEach { tab ->
                            resource(source, tab.id).closed = false
                            expose(source, tab)
                        }
                    }
                    check(remaining.isEmpty()) { "Backend still has terminal tabs after cleanup" }
                }
            }
            synchronized(lock) {
                check(captured.all { source -> source.resources.values.all { it.closed } }) {
                    "Backend terminal cleanup remains unconfirmed"
                }
            }
            checkCurrent()
            commit()
        } finally {
            synchronized(lock) {
                val state = backendRetirements.getValue(publication)
                state.drained = null
                if (state.starts == 0) backendRetirements.remove(publication)
            }
        }
    }

    private suspend fun closeCaptured(resource: Resource) {
        val source = resource.source
        withContext(Dispatchers.IO + source.execution) {
            source.checkCurrent()
            val (owner, pluginOwner) = synchronized(lock) {
                if (resource.closed) return@withContext
                resource.owner to resource.pluginOwner
            }
            val closed = when {
                pluginOwner != null -> source.provider.closePluginTab(resource.rawId, pluginOwner)
                owner != null -> source.provider.closeOwnedTab(resource.rawId, owner)?.cleanup == LocalRuntimeCleanup.VERIFIED
                else -> source.provider.closeTab(resource.rawId)
            }
            source.checkCurrent()
            check(closed) { "Terminal backend cleanup was not confirmed" }
            synchronized(lock) { resource.closed = true }
        }
    }

    private fun unsupported(): Nothing = throw UnsupportedOperationException("This execution backend does not support terminals")
}
