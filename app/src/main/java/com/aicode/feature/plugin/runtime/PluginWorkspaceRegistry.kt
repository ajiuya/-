package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.workspace.domain.model.Workspace
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class PluginWorkspaceRegistry @Inject constructor(private val backends: ExecutionBackendRegistry) {
    internal class Metadata(val publication: ExecutionBackendRegistry.Publication, val revision: Long) {
        var scanned: List<Workspace> = emptyList()
        var scan: Registration? = null
        var push: Registration? = null
    }

    inner class Registration internal constructor(
        val publication: ExecutionBackendRegistry.Publication,
        val source: Any,
        val selectionRevision: Long,
        private val metadata: Metadata,
        private val scan: Boolean,
        private val verify: () -> Unit
    ) {
        internal val registered = LinkedHashMap<String, Workspace>()
        internal var observer: Job? = null
        fun checkCurrent() {
            publication.checkCurrent()
            verify()
            synchronized(lock) {
                val current = if (scan) metadata.scan else metadata.push
                if (slots[publication.backend.id] !== metadata || current !== this || backends.selectionRevision != selectionRevision) {
                    throw CancellationException("Plugin workspace registration changed")
                }
            }
            publication.checkCurrent()
            verify()
        }
    }

    private val lock = Any()
    private val slots = LinkedHashMap<String, Metadata>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableWorkspaces = MutableStateFlow<Map<String, List<Workspace>>>(emptyMap())
    val workspacesByBackend: StateFlow<Map<String, List<Workspace>>> = mutableWorkspaces.asStateFlow()

    init {
        scope.launch {
            combine(backends.publicationRevisions, backends.selectionRevisions) { _, _ -> Unit }.collect {
                synchronized(lock) { publishLocked() }
            }
        }
    }

    internal fun preparePush(publication: ExecutionBackendRegistry.Publication, context: PluginInvocationContext,
        method: String, items: List<Workspace>, ids: Collection<String>): () -> Unit {
        publication.checkCurrent()
        context.checkCurrent()
        validate(publication, items)
        require(method in setOf("workspaces.upsert", "workspaces.set", "workspaces.remove"))
        require(ids.size <= PluginExecutionBackendAdapter.MAX_WORKSPACES && ids.all { it.isNotBlank() })
        val revision = backends.selectionRevision
        val changes = context.changes
        val (expected, previous) = synchronized(lock) { slots[publication.backend.id].let { it to it?.push } }
        return {
            publication.checkCurrent()
            context.checkCurrent()
            synchronized(lock) {
                if (backends.selectionRevision != revision || slots[publication.backend.id] !== expected || expected?.push !== previous) {
                    throw CancellationException("Plugin workspace registration changed during approval")
                }
                val slot = expected?.takeIf { it.publication === publication && it.revision == revision }
                    ?: Metadata(publication, revision)
                val registration = previous?.takeIf { slot === expected && it.source == context.sourceIdentity && runCatching { it.checkCurrent() }.isSuccess }
                    ?: Registration(publication, context.sourceIdentity, revision, slot, false, context::checkCurrent)
                val values = LinkedHashMap(registration.registered)
                var scanned = slot.scanned
                when (method) {
                    "workspaces.upsert" -> items.forEach { values[it.id] = it }
                    "workspaces.set" -> { values.clear(); items.forEach { values[it.id] = it } }
                    "workspaces.remove" -> { ids.forEach { values.remove(it) }; scanned = scanned.filterNot { it.id in ids } }
                }
                merge(scanned, values)
                publication.checkCurrent()
                context.checkCurrent()
                if (backends.selectionRevision != revision) throw CancellationException("Workspace backend selection changed")
                if (registration !== previous) previous?.observer?.cancel()
                slot.scanned = java.util.Collections.unmodifiableList(scanned.toList())
                registration.registered.clear()
                registration.registered.putAll(values)
                slot.push = registration
                slots[publication.backend.id] = slot
                if (registration !== previous) observe(registration, changes)
                publishLocked()
            }
        }
    }

    private fun observe(registration: Registration, changes: Flow<Unit>) {
        registration.observer = scope.launch(start = CoroutineStart.LAZY) {
            changes.collect {
                if (runCatching { registration.checkCurrent() }.isFailure) {
                    synchronized(lock) {
                        val slot = slots[registration.publication.backend.id]
                        if (slot?.push === registration) {
                            slot.push = null
                            publishLocked()
                        }
                    }
                    throw CancellationException("Plugin workspace registration source changed")
                }
            }
        }.also { it.start() }
    }

    fun open(publication: ExecutionBackendRegistry.Publication, source: Any, checkCurrent: () -> Unit): Registration =
        open(publication, source, false, checkCurrent)

    private fun open(publication: ExecutionBackendRegistry.Publication, source: Any, scan: Boolean, checkCurrent: () -> Unit): Registration {
        publication.checkCurrent()
        checkCurrent()
        return synchronized(lock) {
            publication.checkCurrent()
            checkCurrent()
            val previous = slots[publication.backend.id]
            val slot = previous?.takeIf { it.publication === publication && it.revision == backends.selectionRevision }
                ?: Metadata(publication, backends.selectionRevision).also { slots[publication.backend.id] = it }
            val current = if (scan) slot.scan else slot.push
            if (!scan && current != null && current.source == source && runCatching { current.checkCurrent() }.isSuccess) current
            else Registration(publication, source, backends.selectionRevision, slot, scan, checkCurrent).also {
                if (scan) slot.scan = it else { current?.observer?.cancel(); slot.push = it }
                if (slot !== previous) previous?.push?.observer?.cancel()
                publishLocked()
            }
        }
    }

    fun workspacesFor(backendId: String): List<Workspace> {
        val slot = synchronized(lock) { slots[backendId] } ?: return emptyList()
        slot.publication.checkCurrent()
        if (backends.selectionRevision != slot.revision) throw CancellationException("Workspace backend selection changed")
        return synchronized(lock) {
            if (slots[backendId] !== slot) throw CancellationException("Workspace publication changed")
            publishLocked()
            mutableWorkspaces.value[backendId].orEmpty()
        }.also { slot.publication.checkCurrent() }
    }

    fun upsert(registration: Registration, items: List<Workspace>) = update(registration) {
        validate(registration, items)
        val values = LinkedHashMap(registration.registered)
        items.forEach { values[it.id] = it }
        merge(requireNotNull(slots[registration.publication.backend.id]), values)
        registration.registered.clear()
        registration.registered.putAll(values)
    }

    fun set(registration: Registration, items: List<Workspace>) = update(registration) {
        validate(registration, items)
        merge(requireNotNull(slots[registration.publication.backend.id]), items.associateBy { it.id })
        registration.registered.clear()
        items.forEach { registration.registered[it.id] = it }
    }

    fun remove(registration: Registration, ids: Collection<String>) = update(registration) {
        require(ids.size <= PluginExecutionBackendAdapter.MAX_WORKSPACES && ids.all { it.isNotBlank() })
        ids.forEach { registration.registered.remove(it) }
        val slot = requireNotNull(slots[registration.publication.backend.id])
        slot.scanned = slot.scanned.filterNot { it.id in ids }
    }

    suspend fun scan(adapter: PluginExecutionBackendAdapter, context: PluginInvocationContext): List<Workspace> {
        val publication = backends.publication(adapter.id)?.takeIf { it.backend === adapter }
            ?: throw PluginHostException("BACKEND_NOT_FOUND", "Plugin backend is unavailable")
        val registration = open(publication, context.sourceIdentity, true, context::checkCurrent)
        val items = adapter.scan(context)
        update(registration) {
            validate(registration, items)
            val slot = requireNotNull(slots[adapter.id])
            val push = slot.push?.takeIf { runCatching { it.checkCurrent() }.isSuccess }
            require((items.map { it.id } + push?.registered.orEmpty().keys).distinct().size <= PluginExecutionBackendAdapter.MAX_WORKSPACES)
            slot.scanned = java.util.Collections.unmodifiableList(items.toList())
        }
        return workspacesFor(adapter.id)
    }

    fun revoke(publication: ExecutionBackendRegistry.Publication) = synchronized(lock) {
        val slot = slots[publication.backend.id] ?: return@synchronized
        if (slot.publication !== publication) return@synchronized
        slots.remove(publication.backend.id)
        slot.push?.observer?.cancel()
        publishLocked()
    }

    private fun update(registration: Registration, action: () -> Unit) {
        registration.checkCurrent()
        synchronized(lock) {
            registration.checkCurrent()
            action()
            publishLocked()
        }
        registration.checkCurrent()
    }

    private fun validate(registration: Registration, items: List<Workspace>) = validate(registration.publication, items)

    private fun validate(publication: ExecutionBackendRegistry.Publication, items: List<Workspace>) {
        require(items.size <= PluginExecutionBackendAdapter.MAX_WORKSPACES)
        require(items.map { it.id }.distinct().size == items.size)
        require(items.all { it.id.isNotBlank() && it.ref?.backendInstanceId == publication.backend.instanceId &&
            it.ref?.workspaceId == it.id && it.backendId == publication.backend.id })
    }

    private fun merge(slot: Metadata, registered: Map<String, Workspace>): List<Workspace> = merge(slot.scanned, registered)

    private fun merge(scanned: List<Workspace>, registered: Map<String, Workspace>): List<Workspace> {
        val values = LinkedHashMap<String, Workspace>()
        scanned.forEach { values[it.id] = it }
        values.putAll(registered)
        require(values.size <= PluginExecutionBackendAdapter.MAX_WORKSPACES)
        return java.util.Collections.unmodifiableList(values.values.toList())
    }

    private fun publishLocked() {
        val projection = LinkedHashMap<String, List<Workspace>>()
        val iterator = slots.entries.iterator()
        while (iterator.hasNext()) {
            val (id, slot) = iterator.next()
            if (slot.revision != backends.selectionRevision || runCatching { slot.publication.checkCurrent() }.isFailure) {
                slot.push?.observer?.cancel()
                iterator.remove()
                continue
            }
            val push = slot.push
            if (push != null && runCatching { push.checkCurrent() }.isFailure) {
                push.observer?.cancel()
                slot.push = null
            }
            projection[id] = merge(slot, slot.push?.registered.orEmpty())
        }
        mutableWorkspaces.value = java.util.Collections.unmodifiableMap(projection)
    }
}
