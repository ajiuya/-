package com.aicode.feature.agent.domain.container

import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.agent.domain.tool.browser.BrowserWorkspaceState
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine

@Singleton
class ExecutionBackendRegistry @Inject constructor(
    internal val browserWorkspaceState: BrowserWorkspaceState
) {
    constructor() : this(BrowserWorkspaceState())

    inner class Publication internal constructor(
        val backend: ExecutionBackend,
        val owner: Any,
        private val verify: () -> Unit
    ) {
        @Volatile internal var revoked = false
        fun checkCurrent() {
            checkRegistered()
            verify()
            checkRegistered()
        }

        private fun checkRegistered() {
            if (registered[backend.id] !== this || revoked) {
                throw CancellationException("Execution backend publication changed")
            }
        }
    }

    internal data class Selection(val revision: Long, val id: String?, val publication: Publication?)
    internal data class Snapshot(val selection: Selection, val publications: List<Publication>)

    private val lock = browserWorkspaceState.lock
    @Volatile private var registered: Map<String, Publication> = emptyMap()
    private val mutableBackends = MutableStateFlow<List<ExecutionBackend>>(emptyList())
    val backends: StateFlow<List<ExecutionBackend>> = mutableBackends.asStateFlow()
    private val mutableActiveId = MutableStateFlow<String?>(null)
    val activeBackendId: StateFlow<String?> = mutableActiveId.asStateFlow()
    private val mutableActive = MutableStateFlow<ExecutionBackend?>(null)
    val activeBackend: StateFlow<ExecutionBackend?> = mutableActive.asStateFlow()
    private var selectedPublication: Publication? = null
    private val mutableSelectionRevision = MutableStateFlow(0L)
    val selectionRevisions: StateFlow<Long> = mutableSelectionRevision.asStateFlow()
    val selectionRevision: Long get() = mutableSelectionRevision.value
    private val mutablePublicationRevision = MutableStateFlow(0L)
    val publicationRevisions: StateFlow<Long> = mutablePublicationRevision.asStateFlow()
    internal val snapshots = combine(selectionRevisions, publicationRevisions) { _, _ ->
        synchronized(lock) { Snapshot(captureSelection(), registered.values.toList()) }
    }

    fun publish(backend: ExecutionBackend, owner: Any, checkCurrent: () -> Unit): Publication {
        val ref = WorkspaceRef(backend.instanceId, "/registry")
        require(when (ref.backendKind) {
            WorkspaceRef.BackendKind.NATIVE_LOCAL -> backend.id == BUILTIN_LOCAL_PROOT_ID
            WorkspaceRef.BackendKind.NATIVE_SSH -> backend.id == BUILTIN_REMOTE_SSH_ID
            WorkspaceRef.BackendKind.PLUGIN -> backend.id == "${ref.pluginId}:${ref.backendLocalId}"
        })
        checkCurrent()
        val publication = Publication(backend, owner, checkCurrent)
        val jobs = synchronized(lock) {
            checkCurrent()
            registered[backend.id]?.revoked = true
            updateLocked(registered + (backend.id to publication))
        }
        browserWorkspaceState.cancelRetired(jobs)
        return publication
    }

    fun publication(id: String): Publication? = synchronized(lock) { registered[id] }?.also { it.checkCurrent() }
    fun find(id: String): ExecutionBackend? = publication(id)?.backend
    fun findInstance(instanceId: String): ExecutionBackend? = synchronized(lock) {
        registered.values.firstOrNull { it.backend.instanceId == instanceId }
    }?.also { it.checkCurrent() }?.backend

    fun currentBackend(): ExecutionBackend = activeBackendId.value?.let(::find)
        ?: throw IllegalStateException("Execution backend is not selected")

    internal fun captureSelection(): Selection = synchronized(lock) {
        Selection(selectionRevision, mutableActiveId.value, selectedPublication)
    }

    fun setActiveBackend(id: String): Boolean {
        val target = publication(id) ?: return false
        val jobs = synchronized(lock) {
            target.checkCurrent()
            selectLocked(id, target)
        }
        browserWorkspaceState.cancelRetired(jobs)
        return true
    }

    internal inner class Switch internal constructor(val source: Selection, val target: Publication) {
        private fun checkIdentityLocked() {
            if (captureSelection() != source || registered[target.backend.id] !== target) {
                throw CancellationException("Backend selection or publication changed")
            }
        }

        fun checkCurrent() = synchronized(lock) {
            checkIdentityLocked()
            source.publication?.checkCurrent()
            target.checkCurrent()
            checkIdentityLocked()
        }

        fun commit(checkEnvironment: () -> Unit = {}) {
            val jobs = synchronized(lock) {
                checkCurrent()
                checkEnvironment()
                checkIdentityLocked()
                selectLocked(target.backend.id, target)
            }
            browserWorkspaceState.cancelRetired(jobs)
        }
    }

    internal fun captureSwitch(target: Publication, source: Selection): Switch =
        Switch(source, target).also { it.checkCurrent() }

    fun restoreSelection(id: String?) {
        val jobs = synchronized(lock) {
            require(id == null || id.isNotBlank() && id.length <= 256 && id.none(Char::isISOControl))
            selectLocked(id, id?.let { registered[it] })
        }
        browserWorkspaceState.cancelRetired(jobs)
    }

    fun revoke(publication: Publication): Boolean {
        val jobs = synchronized(lock) {
            publication.revoked = true
            val id = publication.backend.id
            if (registered[id] !== publication) return false
            updateLocked(registered - id)
        }
        browserWorkspaceState.cancelRetired(jobs)
        return true
    }

    fun revokeOwner(owner: Any) {
        val jobs = synchronized(lock) {
            val retired = registered.filterValues { it.owner === owner }
            if (retired.isEmpty()) return
            retired.values.forEach { it.revoked = true }
            updateLocked(registered - retired.keys)
        }
        browserWorkspaceState.cancelRetired(jobs)
    }

    private fun selectLocked(id: String?, next: Publication?): List<Job> {
        if (mutableActiveId.value == id && selectedPublication === next) return emptyList()
        val jobs = browserWorkspaceState.retireLocked()
        selectedPublication = next
        mutableActiveId.value = id
        mutableActive.value = next?.backend
        mutableSelectionRevision.value++
        return jobs
    }

    private fun updateLocked(updated: Map<String, Publication>): List<Job> {
        registered = Collections.unmodifiableMap(updated)
        mutableBackends.value = Collections.unmodifiableList(registered.values.map { it.backend })
        val id = mutableActiveId.value
        val jobs = selectLocked(id, id?.let { registered[it] })
        mutablePublicationRevision.value++
        return jobs
    }

    companion object {
        const val BUILTIN_LOCAL_PROOT_ID = "builtin:local-proot"
        const val BUILTIN_REMOTE_SSH_ID = "builtin:remote-ssh"
    }
}
