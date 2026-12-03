package com.aicode.feature.plugin.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.aicode.feature.plugin.domain.session.PluginMessageBlock
import com.aicode.feature.plugin.domain.session.PluginSessionMutationResult
import com.aicode.feature.plugin.domain.session.PluginSessionPage
import com.aicode.feature.plugin.domain.session.PluginSessionSummary
import com.aicode.feature.plugin.domain.session.pluginSessionToolMessageId
import com.aicode.feature.plugin.runtime.PluginChatUiRequests
import com.aicode.feature.plugin.runtime.PluginHostGateway
import com.aicode.feature.plugin.runtime.PluginInvocationContext
import com.aicode.feature.plugin.runtime.PluginRemoteRunManager
import com.aicode.feature.plugin.runtime.PluginSessionCodec
import com.aicode.feature.plugin.runtime.PluginSessionEventBus
import com.aicode.feature.plugin.runtime.PluginSessionRegistry
import com.aicode.feature.plugin.runtime.PluginSessionSourceService
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class PluginSessionCreationSource(val pluginId: String, val sourceKey: String, val title: String)

internal data class PluginConversationState(
    val selected: PluginSessionSummary? = null,
    val page: PluginSessionPage? = null,
    val draft: String = "",
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val mutating: Boolean = false,
    val problem: PluginProblem? = null,
    val tools: Map<String, PluginMessageBlock.Tool> = emptyMap()
)

internal fun pluginSessionMenuActions(summary: PluginSessionSummary, handlers: Set<String>): Set<String> =
    handlers.filterTo(linkedSetOf()) { it in setOf("delete", "rename", "pin") &&
        (summary.managementCapabilities.isEmpty() || it in summary.managementCapabilities) }

@HiltViewModel
class PluginConversationViewModel @Inject constructor(
    private val manager: PluginManager,
    private val gateway: PluginHostGateway,
    private val service: PluginSessionSourceService,
    private val registry: PluginSessionRegistry,
    private val eventBus: PluginSessionEventBus,
    private val remote: PluginRemoteRunManager,
    private val workspaces: WorkspaceRepository,
    val requests: PluginChatUiRequests,
    private val workflowRegistry: AgentWorkflowRegistry = AgentWorkflowRegistry()
) : ViewModel() {
    val groups = registry.groups
    val thinking = registry.thinking
    internal val runStates = remote.states
    val availableWorkflows get() = workflowRegistry.workflows
    private val mutableState = MutableStateFlow(PluginConversationState())
    internal val state = mutableState.asStateFlow()
    internal val creationSources = manager.snapshot.map {
        val language = Locale.getDefault().toLanguageTag()
        manager.externalSessions().filter { it.value.handlers.createSession != null }.map {
            PluginSessionCreationSource(it.capture.id, it.value.key, it.value.title.resolve(language))
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    internal val menuActions = combine(manager.snapshot, groups) { _, groups ->
        val definitions = manager.externalSessions().associate { contribution ->
            contribution.value.key to buildSet {
                if (contribution.value.handlers.deleteSession != null) add("delete")
                if (contribution.value.handlers.renameSession != null) add("rename")
                if (contribution.value.handlers.pinSession != null) add("pin")
            }
        }
        groups.flatMap { it.sessions }.associate { it.id to pluginSessionMenuActions(it, definitions[it.sourceKey].orEmpty()) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    internal var operationDispatcher: CoroutineDispatcher = Dispatchers.IO
    @Volatile private var selectedContext: PluginInvocationContext? = null
    @Volatile private var selectedPublisher: PluginInvocationContext? = null
    @Volatile private var selectionRevision = 0L
    @Volatile private var pageRevision = 0L
    private var loadJob: Job? = null
    private var contextJob: Job? = null

    init {
        service.start()
        viewModelScope.launch {
            registry.groups.collect { groups ->
                val selected = state.value.selected ?: return@collect
                val latest = groups.flatMap { it.sessions }.firstOrNull {
                    it.id == selected.id && it.pluginId == selected.pluginId && it.sourceKey == selected.sourceKey
                }
                if (latest == null && !state.value.mutating) closeWithProblem()
                else if (latest != null) mutableState.update { if (it.selected?.id == selected.id) it.copy(selected = latest) else it }
            }
        }
        viewModelScope.launch { workspaces.selection.collect { close() } }
        viewModelScope.launch {
            withContext(operationDispatcher) {
            eventBus.events.collect { event ->
                val selected = state.value.selected ?: return@collect
                val context = selectedContext ?: return@collect
                val publisher = selectedPublisher ?: return@collect
                val revision = selectionRevision
                if (event.sessionId != selected.id || event.sourceIdentity != publisher.sourceIdentity ||
                    event.pluginId != context.capture.id || event.installRevision != context.capture.installRevision ||
                    event.contentHash != context.capture.contentHash || event.activationEpoch != context.capture.activationEpoch) return@collect
                try {
                    event.checkCurrent(); context.checkCurrent(); publisher.checkCurrent()
                    if (!isSelected(revision, context, selected)) return@collect
                    val root = event.payload
                    when ((root["type"] as? JsonPrimitive)?.contentOrNull) {
                        "snapshot" -> {
                            val page = PluginSessionCodec.page(root["page"]!!, selected.sessionId)
                            pageRevision++
                            mutableState.update { if (isSelected(revision, context, selected)) it.copy(page = page, tools = emptyMap(), loadingMore = false) else it }
                        }
                        "message" -> {
                            val message = PluginSessionCodec.message(root["message"]!!)
                            pageRevision++
                            mutableState.update { current ->
                                if (!isSelected(revision, context, selected)) current else current.copy(
                                    page = current.page?.let { it.copy(messages = (it.messages.filterNot { it.id == message.id } + message).takeLast(500)) },
                                    tools = current.tools - message.id,
                                    loadingMore = false
                                )
                            }
                        }
                        "tool-start", "tool-output", "tool-end" -> {
                            val id = (root["callId"] as JsonPrimitive).content
                            val key = pluginSessionToolMessageId(id)
                            val name = (root["name"] as? JsonPrimitive)?.contentOrNull ?: "tool"
                            val output = (root["output"] as? JsonPrimitive)?.contentOrNull ?: root["output"]?.toString()
                            mutableState.update { current ->
                                if (!isSelected(revision, context, selected)) current else {
                                    val previous = current.tools[key]
                                    val tool = PluginMessageBlock.Tool(id, previous?.name ?: name,
                                        if ((root["type"] as JsonPrimitive).content == "tool-end") "done" else "running",
                                        root["input"]?.toString() ?: previous?.input,
                                        (previous?.output.orEmpty() + output.orEmpty()).takeLast(128 * 1024))
                                    current.copy(tools = (current.tools + (key to tool)).entries.toList().takeLast(64).associate { it.toPair() })
                                }
                            }
                        }
                        "turn-end" -> refreshSelected()
                    }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (isSelected(revision, context, selected)) fail("SESSION_SOURCE_CHANGED")
                }
            }
            }
        }
    }

    fun refresh() {
        viewModelScope.launch(operationDispatcher) {
            try { service.requestRefresh() }
            catch (_: Exception) { currentCoroutineContext().ensureActive(); fail() }
        }
    }

    fun select(session: PluginSessionSummary) {
        close()
        val revision = ++selectionRevision
        mutableState.value = PluginConversationState(selected = session, loading = true)
        loadJob = viewModelScope.launch(operationDispatcher) {
            var context: PluginInvocationContext? = null
            var publisher: PluginInvocationContext? = null
            try {
                val capture = manager.capture(session.pluginId) ?: error("SESSION_PLUGIN_UNAVAILABLE")
                val captured = gateway.captureContext(capture)
                context = captured
                publisher = gateway.captureBackgroundContext(capture)
                val ticket = registry.ticket(captured, session.sourceKey)
                val page = service.readSession(captured, session.sourceKey, session.sessionId)
                captured.checkCurrent()
                registry.checkTicket(captured, session.sourceKey, ticket)
                if (selectionRevision != revision) return@launch
                selectedContext = captured
                selectedPublisher = publisher
                pageRevision++
                mutableState.update { if (isSelected(revision, captured, session)) it.copy(page = page, loading = false) else it }
                contextJob = viewModelScope.launch {
                    captured.changes.collect {
                        if (runCatching { captured.checkCurrent(); registry.checkSource(captured, session.sourceKey) }.isFailure &&
                            isSelected(revision, captured, session)) closeWithProblem()
                    }
                }
                if (capture.content.sessionSources.any { it.key == session.sourceKey }) service.followSession(captured, session.sourceKey, session.sessionId)
                if (capture.content.sessionSources.any { it.key == session.sourceKey } &&
                    session.executionMode == "remote" && session.providerId != null) {
                    remote.start(captured, session, null, ::refreshSelectedNow)
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (selectionRevision == revision) fail()
            } finally {
                if (selectedContext !== context) { context?.close(); publisher?.close() }
            }
        }
    }

    fun close() {
        selectionRevision++
        pageRevision++
        loadJob?.cancel()
        contextJob?.cancel()
        val selected = state.value.selected
        val context = selectedContext
        selectedPublisher?.close()
        selectedPublisher = null
        selectedContext = null
        mutableState.value = PluginConversationState()
        if (context != null && selected != null) viewModelScope.launch(operationDispatcher) {
            try {
                if (context.capture.content.sessionSources.any { it.key == selected.sourceKey }) service.unfollowSession(context, selected.sourceKey, selected.sessionId)
            }
            catch (_: Exception) { currentCoroutineContext().ensureActive() }
            finally { context.close() }
        }
    }

    private fun closeWithProblem() { close(); fail("SESSION_SOURCE_CHANGED") }

    fun updateDraft(text: String) { mutableState.update { it.copy(draft = text.take(32000)) } }

    fun send() {
        val selected = state.value.selected ?: return
        val context = selectedContext ?: return
        val text = state.value.draft.trim().takeIf { it.isNotBlank() } ?: return
        val revision = selectionRevision
        viewModelScope.launch(operationDispatcher) {
            try {
                if (selected.workflowId != null || selected.providerId != null) remote.start(context, selected, text, ::refreshSelectedNow)
                else service.sendMessage(context, selected.sourceKey, selected.sessionId, text)
                context.checkCurrent()
                if (isSelected(revision, context, selected)) {
                    mutableState.update { if (it.draft.trim() == text) it.copy(draft = "") else it }
                    refreshSelectedNow()
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (isSelected(revision, context, selected)) fail()
            }
        }
    }

    fun stop() {
        val selected = state.value.selected ?: return
        val context = selectedContext ?: return
        val revision = selectionRevision
        viewModelScope.launch(operationDispatcher) {
            try {
                remote.stop(context, selected.id)
                if (context.capture.content.sessionSources.any { it.key == selected.sourceKey && it.handlers.interruptSession != null }) {
                    service.interruptSession(context, selected.sourceKey, selected.sessionId)
                }
            }
            catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (isSelected(revision, context, selected)) fail()
            }
        }
    }

    fun loadMore() {
        val selected = state.value.selected ?: return
        val context = selectedContext ?: return
        val page = state.value.page?.takeIf { it.hasMore } ?: return
        if (state.value.loadingMore) return
        val revision = selectionRevision
        val expectedPageRevision = pageRevision
        mutableState.update { it.copy(loadingMore = true) }
        viewModelScope.launch(operationDispatcher) {
            try {
                val ticket = registry.ticket(context, selected.sourceKey)
                val older = service.readSession(context, selected.sourceKey, selected.sessionId, page.nextCursor)
                context.checkCurrent()
                registry.checkTicket(context, selected.sourceKey, ticket)
                if (isSelected(revision, context, selected) && pageRevision == expectedPageRevision) {
                    pageRevision++
                    mutableState.update {
                        if (isSelected(revision, context, selected) && it.page === page) it.copy(
                            page = older.copy(messages = (older.messages + page.messages).distinctBy { message -> message.id }.takeLast(500)),
                            loadingMore = false
                        ) else it
                    }
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (isSelected(revision, context, selected) && pageRevision == expectedPageRevision) fail("SESSION_PAGE_CHANGED")
            } finally {
                if (isSelected(revision, context, selected)) mutableState.update { it.copy(loadingMore = false) }
            }
        }
    }

    internal fun createSession(source: PluginSessionCreationSource, title: String) {
        mutate(source.pluginId, source.sourceKey, null) { context ->
            service.createManagedSession(context, source.sourceKey, buildJsonObject { title.trim().takeIf { it.isNotEmpty() }?.let { put("title", it) } })
        }
    }

    fun deleteSession(session: PluginSessionSummary) = mutateSession(session, "delete") { context ->
        service.deleteSession(context, session.sourceKey, session.sessionId)
    }

    fun renameSession(session: PluginSessionSummary, title: String) = mutateSession(session, "rename") { context ->
        service.renameSession(context, session.sourceKey, session.sessionId, title.trim())
    }

    fun pinSession(session: PluginSessionSummary) = mutateSession(session, "pin") { context ->
        service.pinSession(context, session.sourceKey, session.sessionId, !session.isPinned)
    }

    private fun mutateSession(session: PluginSessionSummary, action: String, operation: suspend (PluginInvocationContext) -> PluginSessionMutationResult) {
        if (action !in menuActions.value[session.id].orEmpty()) { fail("SESSION_MUTATION_UNSUPPORTED", true); return }
        mutate(session.pluginId, session.sourceKey, session, action == "delete", operation)
    }

    private fun mutate(
        pluginId: String,
        sourceKey: String,
        session: PluginSessionSummary?,
        deleting: Boolean = false,
        operation: suspend (PluginInvocationContext) -> PluginSessionMutationResult
    ) {
        if (state.value.mutating) return
        val revision = selectionRevision
        val selection = workspaces.selection.value
        mutableState.update { it.copy(mutating = true, problem = null) }
        viewModelScope.launch(operationDispatcher) {
            var context: PluginInvocationContext? = null
            try {
                val capture = manager.capture(pluginId) ?: error("SESSION_PLUGIN_UNAVAILABLE")
                val captured = gateway.captureContext(capture)
                context = captured
                captured.checkCurrent()
                registry.checkSource(captured, sourceKey)
                val result = operation(captured)
                captured.checkCurrent()
                if (selectionRevision != revision || workspaces.selection.value !== selection) return@launch
                when (result) {
                    is PluginSessionMutationResult.Rejected -> fail(result.code, true)
                    is PluginSessionMutationResult.Success -> {
                        if (deleting && session?.id == state.value.selected?.id) close()
                        else result.summary?.let { summary -> mutableState.update {
                            if (it.selected?.id == summary.id) it.copy(selected = summary) else it
                        } }
                    }
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (selectionRevision == revision && workspaces.selection.value === selection) fail("SESSION_MUTATION_FAILED", true)
            } finally {
                context?.close()
                if (selectionRevision == revision) mutableState.update { it.copy(mutating = false) }
            }
        }
    }

    private fun refreshSelected() {
        val revision = selectionRevision
        viewModelScope.launch(operationDispatcher) {
            try { refreshSelectedNow() }
            catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (selectionRevision == revision) fail("SESSION_PAGE_CHANGED")
            }
        }
    }

    private suspend fun refreshSelectedNow() {
        val selected = state.value.selected ?: return
        val context = selectedContext ?: return
        val revision = selectionRevision
        val expectedPageRevision = ++pageRevision
        val ticket = registry.ticket(context, selected.sourceKey)
        val page = service.readSession(context, selected.sourceKey, selected.sessionId)
        context.checkCurrent()
        registry.checkTicket(context, selected.sourceKey, ticket)
        if (isSelected(revision, context, selected) && pageRevision == expectedPageRevision) mutableState.update {
            if (isSelected(revision, context, selected) && pageRevision == expectedPageRevision) it.copy(page = page, loading = false, loadingMore = false,
                tools = it.tools.filterKeys { id -> page.messages.none { message -> message.id == id } }) else it
        }
    }

    private fun isSelected(revision: Long, context: PluginInvocationContext, session: PluginSessionSummary): Boolean {
        val selected = state.value.selected
        return selectionRevision == revision && selectedContext === context && selected?.id == session.id &&
            selected.pluginId == session.pluginId && selected.sourceKey == session.sourceKey && selected.sessionId == session.sessionId
    }

    override fun onCleared() {
        loadJob?.cancel(); contextJob?.cancel(); selectedContext?.close(); selectedPublisher?.close()
        selectedContext = null; selectedPublisher = null
        super.onCleared()
    }

    private fun fail(code: String = "SESSION_SOURCE_FAILED", mutation: Boolean = false) {
        mutableState.update { it.copy(loading = false, loadingMore = false, mutating = false,
            problem = PluginProblem(code, if (mutation) R.string.plugin_session_mutation_failed else R.string.plugin_session_operation_failed)) }
    }
}
