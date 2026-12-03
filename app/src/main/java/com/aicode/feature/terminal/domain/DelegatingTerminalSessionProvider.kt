package com.aicode.feature.terminal.domain

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    private class Source(val execution: WorkspaceExecutionContext, val provider: TerminalSessionProvider) {
        val resources = LinkedHashMap<String, Resource>()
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
    private val nativePluginResources = LinkedHashMap<Pair<String, TerminalResourceOwner>, TerminalSessionProvider>()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override val tabFinishedEvents: SharedFlow<TabFinishedEvent> =
        merge(local.tabFinishedEvents, remote.tabFinishedEvents, pluginEvents)
            .shareIn(scope, SharingStarted.Eagerly, replay = 0)

    private fun delegate(): TerminalSessionProvider {
        val execution = WorkspaceExecutionContext.current()
        execution?.checkCurrent()
        execution?.executionBackend?.let { backend ->
            if (!backend.capabilities.terminal) unsupported()
            val provider = backend.terminalSessionProvider ?: unsupported()
            remember(execution, provider)
            return provider
        }
        if (execution?.workspaceRef?.backendKind == WorkspaceRef.BackendKind.PLUGIN || execution == null &&
            (backendRegistry?.activeBackend?.value?.let { WorkspaceRef.kindOf(it.instanceId) == WorkspaceRef.BackendKind.PLUGIN } == true ||
                workspaces?.get()?.selection?.value?.workspace?.type == WorkspaceType.PLUGIN)) {
            throw CancellationException("A captured plugin terminal backend is required")
        }
        return if ((execution?.mode ?: modeHolder.currentMode()) == ExecutionMode.REMOTE_SSH) remote else local
    }

    private fun remember(execution: WorkspaceExecutionContext, provider: TerminalSessionProvider): Source = synchronized(lock) {
        sources.firstOrNull { it.provider === provider } ?: Source(execution, provider).also { source ->
            sources += source
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                provider.tabFinishedEvents.collect { event ->
                    pluginEvents.emit(expose(source, event))
                }
            }
        }
    }

    private fun source(provider: TerminalSessionProvider): Source? = synchronized(lock) { sources.firstOrNull { it.provider === provider } }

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

    private fun expose(source: Source, tab: TabInfo): TabInfo = synchronized(lock) {
        val resource = resource(source, tab.id)
        tab.copy(id = resource.id, runtimeOwner = resource.owner ?: tab.runtimeOwner).also { resource.snapshot = it }
    }

    private fun check(resource: Resource) {
        if (resource.closed) throw CancellationException("Terminal resource is closed")
        val current = WorkspaceExecutionContext.current()
        current?.checkCurrent()
        if (current != null && (current.workspaceRef != resource.source.execution.workspaceRef ||
                current.executionBackend?.terminalSessionProvider !== resource.source.provider)) {
            throw CancellationException("Terminal resource belongs to another captured backend")
        }
        resource.source.execution.checkCurrent()
    }

    private fun owned(id: String, owner: RuntimeOwner): Resource? = synchronized(lock) {
        resources[id]?.takeIf { it.owner == owner }
    }

    private fun pluginOwned(id: String, owner: TerminalResourceOwner): Resource? = synchronized(lock) {
        resources[id]?.takeIf { it.pluginOwner == owner }
    }

    private fun <T> use(resource: Resource, block: (TerminalSessionProvider, String) -> T): T {
        check(resource)
        return resource.source.execution.useCaptured {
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
        val provider = delegate()
        val source = source(provider)
        execution?.checkCurrent()
        val rawId = block(provider)
        if (source == null) {
            if (pluginOwner != null) synchronized(lock) { nativePluginResources[rawId to pluginOwner] = provider }
            execution?.checkCurrent()
            return rawId
        }
        val resource = resource(source, rawId)
        synchronized(lock) {
            if (resource.claimed) throw CancellationException("Terminal backend reused a resource identity")
            resource.claimed = true
            resource.owner = owner
            resource.pluginOwner = pluginOwner
        }
        execution?.checkCurrent()
        return resource.id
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
        val backend = delegate()
        return block(backend, id).also { execution?.checkCurrent() }
    }

    override fun sendInput(id: String, input: String, appendNewline: Boolean): Boolean = raw(id, false) { provider, raw -> provider.sendInput(raw, input, appendNewline) }
    override fun writeToTab(id: String, text: String): Boolean = raw(id, false) { provider, raw -> provider.writeToTab(raw, text) }
    override fun writeBytesToTab(id: String, vararg bytes: Int): Boolean = raw(id, false) { provider, raw -> provider.writeBytesToTab(raw, *bytes) }
    override fun getTabOutput(id: String): String? = raw(id, null) { provider, raw -> provider.getTabOutput(raw) }
    override fun closeTab(id: String): Boolean = raw(id, false) { provider, raw -> provider.closeTab(raw) }

    override fun listTabs(): List<TabInfo> {
        val execution = WorkspaceExecutionContext.current()
        val provider = delegate()
        val source = source(provider)
        return provider.listTabs().map { if (source == null) it else expose(source, it) }.also { execution?.checkCurrent() }
    }

    override fun listOwnedTabs(owner: RuntimeOwner): List<TabInfo> {
        val execution = WorkspaceExecutionContext.current()
        val provider = delegate()
        val source = source(provider)
        return provider.listOwnedTabs(owner).map { tab ->
            if (source == null) tab else {
                synchronized(lock) { resource(source, tab.id).owner = owner }
                expose(source, tab)
            }
        }.also { execution?.checkCurrent() }
    }

    override fun listAllOwnedTabs(owner: RuntimeOwner): List<TabInfo> {
        val result = ArrayList<TabInfo>()
        result += local.listAllOwnedTabs(owner)
        result += remote.listAllOwnedTabs(owner)
        val captured = synchronized(lock) { sources.toList() }
        captured.forEach { source ->
            try {
                source.execution.checkCurrent()
                result += source.provider.listAllOwnedTabs(owner).map { tab ->
                    synchronized(lock) { resource(source, tab.id).owner = owner }
                    expose(source, tab)
                }
            } catch (failure: Exception) {
                if (runCatching { source.execution.checkCurrent() }.isSuccess) throw failure
                result += synchronized(lock) {
                    source.resources.values.filter { it.owner == owner && !it.closed }.map { resource ->
                        val snapshot = resource.snapshot
                        if (snapshot != null && !snapshot.running) snapshot else
                            (snapshot ?: TabInfo(resource.id, resource.id, true, false, null, runtimeOwner = owner)).copy(
                                running = false, exitCode = null, exitKnown = false, taskStatus = "UNKNOWN", cleanupStatus = "UNKNOWN"
                            )
                    }
                }
            }
        }
        return result
    }

    override fun pendingFinishedEvents(): List<TabFinishedEvent> {
        val captured = synchronized(lock) { sources.toList() }
        captured.forEach { source ->
            try { source.provider.pendingFinishedEvents().forEach { expose(source, it) } }
            catch (failure: Exception) { if (runCatching { source.execution.checkCurrent() }.isSuccess) throw failure }
        }
        return local.pendingFinishedEvents() + remote.pendingFinishedEvents() + synchronized(lock) { finished.values.map { it.exposed } }
    }

    override fun acknowledgeFinishedEvent(event: TabFinishedEvent) {
        val binding = synchronized(lock) { finished.remove(event.deliveryId) }
        if (binding != null) binding.source.provider.acknowledgeFinishedEvent(binding.original) else {
            local.acknowledgeFinishedEvent(event)
            remote.acknowledgeFinishedEvent(event)
        }
    }

    private fun <T> useOwned(id: String, owner: RuntimeOwner, missing: T, block: (TerminalSessionProvider, String) -> T): T {
        val resource = owned(id, owner)
        if (resource != null) return use(resource, block)
        if (id.startsWith("backend-tab:")) return missing
        val execution = WorkspaceExecutionContext.current()
        val backend = delegate()
        return block(backend, id).also { execution?.checkCurrent() }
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
            return useSuspending(resource) { provider, raw -> provider.closeOwnedTab(raw, owner) }.also {
                if (it?.cleanup != com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.UNKNOWN && it != null) {
                    synchronized(lock) { resource.closed = true }
                }
            }
        }
        if (id.startsWith("backend-tab:")) return null
        val execution = WorkspaceExecutionContext.current()
        return delegate().closeOwnedTab(id, owner).also { execution?.checkCurrent() }
    }

    private fun unsupported(): Nothing = throw UnsupportedOperationException("This execution backend does not support terminals")
}
