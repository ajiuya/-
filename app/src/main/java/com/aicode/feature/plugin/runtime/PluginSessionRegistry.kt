package com.aicode.feature.plugin.runtime

import com.aicode.feature.plugin.domain.PluginSessionSourceDefinition
import com.aicode.feature.plugin.domain.PluginExternalSessionDefinition
import com.aicode.feature.plugin.domain.session.PluginSessionGroup
import com.aicode.feature.plugin.domain.session.PluginSessionSummary
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class PluginSessionRegistry @Inject constructor() {
    internal data class Source(val context: PluginInvocationContext, val definition: PluginSessionSourceDefinition)
    internal data class ExternalSource(val context: PluginInvocationContext, val definition: PluginExternalSessionDefinition)
    internal class Ticket internal constructor(internal val identity: Any, internal val revision: Long)
    private class State(val owner: PluginRuntimeOwner, val definition: Any, val name: String, val external: Boolean) {
        var revision = 0L
        var publisherRevision = -1L
        var sessions: List<PluginSessionSummary> = emptyList()
        var loading = !external
        var error: String? = null
        var watcher: Job? = null
    }
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sources = linkedMapOf<String, State>()
    private val _groups = MutableStateFlow<List<PluginSessionGroup>>(emptyList())
    private val _thinking = MutableStateFlow<Map<String, String>>(emptyMap())
    val groups: StateFlow<List<PluginSessionGroup>> = _groups.asStateFlow()
    val thinking: StateFlow<Map<String, String>> = _thinking.asStateFlow()

    internal fun syncSources(current: List<Source>) = synchronized(lock) {
        val keys = current.mapTo(hashSetOf()) { it.definition.key }
        sources.filter { !it.value.external && it.key !in keys }.keys.toList().forEach(::removeSource)
        current.forEach { ensureSource(it.context, it.definition) }
        publish()
    }

    internal fun ensureSource(context: PluginInvocationContext, definition: PluginSessionSourceDefinition) =
        ensure(context, definition.key, definition, false)

    internal fun syncExternalSources(current: List<ExternalSource>) = synchronized(lock) {
        val keys = current.mapTo(hashSetOf()) { it.definition.key }
        sources.filter { it.value.external && it.key !in keys }.keys.toList().forEach(::removeSource)
        current.forEach { ensureExternalSource(it.context, it.definition) }
        publish()
    }

    internal fun ensureExternalSource(context: PluginInvocationContext, definition: PluginExternalSessionDefinition) =
        ensure(context, definition.key, definition, true)

    private fun ensure(context: PluginInvocationContext, key: String, definition: Any, external: Boolean) = synchronized(lock) {
        context.checkCurrent()
        val existing = sources[key]
        if (existing != null && existing.external != external) {
            throw PluginHostException("SESSION_SOURCE_CONFLICT", "Session source IDs must be unique across contributions")
        }
        if (existing != null && existing.definition == definition && runCatching { existing.owner.requireCaller(context) }.isSuccess) return@synchronized
        removeSource(key)
        val name = context.capture.manifest.name.resolve(Locale.getDefault().toLanguageTag())
        val state = State(PluginRuntimeOwner(context), definition, name, external)
        sources[key] = state
        state.watcher = scope.launch {
            context.changes.collect {
                if (runCatching { state.owner.checkCurrent() }.isFailure) synchronized(lock) {
                    if (sources[key] === state) { removeSource(key); publish() }
                }
            }
        }
        publish()
    }

    internal fun setSessions(context: PluginInvocationContext, sourceKey: String, sessions: List<PluginSessionSummary>) = synchronized(lock) {
        val state = requireState(context, sourceKey)
        require(sessions.all { it.sourceKey == sourceKey && it.pluginId == context.capture.id })
        state.sessions = sessions.toList(); state.loading = false; state.error = null
        state.revision++
        val ids = sessions.mapTo(hashSetOf()) { it.id }
        _thinking.value = _thinking.value.filterKeys { !it.startsWith("$sourceKey|") || it in ids }
        publish()
    }

    internal fun setLoading(context: PluginInvocationContext, sourceKey: String, loading: Boolean) = synchronized(lock) {
        requireState(context, sourceKey).loading = loading
        publish()
    }

    internal fun setError(context: PluginInvocationContext, sourceKey: String, error: String?) = synchronized(lock) {
        val state = requireState(context, sourceKey)
        state.loading = false; state.error = error
        publish()
    }

    internal fun setThinking(context: PluginInvocationContext, sourceKey: String, sessionId: String, text: String?) = synchronized(lock) {
        requireSession(context, sourceKey, sessionId)
        val id = "$sourceKey|$sessionId"
        _thinking.value = if (text.isNullOrBlank()) _thinking.value - id else _thinking.value + (id to text)
    }

    internal fun requireSession(context: PluginInvocationContext, sourceKey: String, id: String): PluginSessionSummary = synchronized(lock) {
        requireState(context, sourceKey).sessions.firstOrNull { it.sessionId == id }
            ?: throw PluginHostException("SESSION_NOT_FOUND", "External session is not registered for this source")
    }

    internal fun checkSource(context: PluginInvocationContext, sourceKey: String) = synchronized(lock) { requireState(context, sourceKey); Unit }

    internal fun ticket(context: PluginInvocationContext, sourceKey: String): Ticket = synchronized(lock) {
        val state = requireState(context, sourceKey)
        Ticket(state, state.revision)
    }

    internal fun checkTicket(context: PluginInvocationContext, sourceKey: String, ticket: Ticket) = synchronized(lock) {
        val state = requireState(context, sourceKey)
        if (state !== ticket.identity || state.revision != ticket.revision) {
            throw PluginHostException("SESSION_SOURCE_CHANGED", "Session source changed while the operation was pending")
        }
    }

    internal fun updateSessions(context: PluginInvocationContext, sourceKey: String, ticket: Ticket,
        transform: (List<PluginSessionSummary>) -> List<PluginSessionSummary>) = synchronized(lock) {
        checkTicket(context, sourceKey, ticket)
        setSessions(context, sourceKey, transform(requireState(context, sourceKey).sessions))
        val state = requireState(context, sourceKey)
        Ticket(state, state.revision)
    }

    internal fun publishExternal(context: PluginInvocationContext, sourceKey: String, revision: Long,
        transform: (List<PluginSessionSummary>) -> List<PluginSessionSummary>) = synchronized(lock) {
        val state = requireState(context, sourceKey)
        if (!state.external || revision < 0 || revision <= state.publisherRevision) {
            throw PluginHostException("SESSION_EVENT_STALE", "Session source update is stale or duplicated")
        }
        val next = transform(state.sessions)
        if (next.size > 1000 || next.map { it.sessionId }.distinct().size != next.size) {
            throw PluginHostException("PARAM_INVALID", "Invalid external session list")
        }
        setSessions(context, sourceKey, next)
        state.publisherRevision = revision
    }

    internal fun publishExternalSignal(context: PluginInvocationContext, sourceKey: String, revision: Long, action: () -> Unit) = synchronized(lock) {
        val state = requireState(context, sourceKey)
        if (!state.external || revision < 0 || revision <= state.publisherRevision) {
            throw PluginHostException("SESSION_EVENT_STALE", "Session source signal is stale or duplicated")
        }
        action()
        state.publisherRevision = revision
    }

    internal fun currentSessions(context: PluginInvocationContext, sourceKey: String): List<PluginSessionSummary> =
        synchronized(lock) { requireState(context, sourceKey).sessions.toList() }

    fun pruneRevoked() = synchronized(lock) {
        sources.filterValues { runCatching { it.owner.checkCurrent() }.isFailure }.keys.toList().forEach(::removeSource)
        publish()
    }

    private fun requireState(context: PluginInvocationContext, key: String): State {
        val state = sources[key] ?: throw PluginHostException("SESSION_SOURCE_NOT_FOUND", "Session source is not registered")
        if (state.owner.background && !context.background) state.owner.requireCapture(context) else state.owner.requireCaller(context)
        return state
    }

    private fun removeSource(key: String) {
        sources.remove(key)?.watcher?.cancel()
        _thinking.value = _thinking.value.filterKeys { !it.startsWith("$key|") }
    }

    private fun publish() {
        _groups.value = sources.values.groupBy { it.owner.capture.id }.map { (id, values) ->
            PluginSessionGroup(id, values.first().name,
                values.flatMap { it.sessions }.sortedWith(compareByDescending<PluginSessionSummary> { it.isPinned }
                    .thenByDescending { it.updatedAt ?: 0L }.thenBy { it.title }),
                values.any { it.loading }, values.firstNotNullOfOrNull { it.error })
        }
    }
}
