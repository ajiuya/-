package com.aicode.feature.agent.domain.container

import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.agent.domain.tool.browser.BrowserWorkspaceState
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
            synchronized(lock) {
                if (revoked || registered[backend.id] !== this) throw CancellationException("Execution backend publication changed")
            }
            verify()
            synchronized(lock) {
                if (revoked || registered[backend.id] !== this) throw CancellationException("Execution backend publication changed")
            }
        }
    }

    private val lock = browserWorkspaceState.lock
    private val registered = LinkedHashMap<String, Publication>()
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

    fun publish(backend: ExecutionBackend, owner: Any, checkCurrent: () -> Unit): Publication {
        val ref = WorkspaceRef(backend.instanceId, "/registry")
        require(when (ref.backendKind) {
            WorkspaceRef.BackendKind.NATIVE_LOCAL -> backend.id == BUILTIN_LOCAL_PROOT_ID
            WorkspaceRef.BackendKind.NATIVE_SSH -> backend.id == BUILTIN_REMOTE_SSH_ID
            WorkspaceRef.BackendKind.PLUGIN -> backend.id == "${ref.pluginId}:${ref.backendLocalId}"
        })
        checkCurrent()
        return synchronized(lock) {
            checkCurrent()
            registered[backend.id]?.revoked = true
            Publication(backend, owner, checkCurrent).also {
                registered[backend.id] = it
                updateLocked()
            }
        }
    }

    fun publication(id: String): Publication? = synchronized(lock) { registered[id] }?.also { it.checkCurrent() }
    fun find(id: String): ExecutionBackend? = publication(id)?.backend
    fun findInstance(instanceId: String): ExecutionBackend? = synchronized(lock) {
        registered.values.firstOrNull { it.backend.instanceId == instanceId }
    }?.also { it.checkCurrent() }?.backend

    fun currentBackend(): ExecutionBackend = activeBackendId.value?.let(::find)
        ?: throw IllegalStateException("Execution backend is not selected")

    fun setActiveBackend(id: String): Boolean {
        val target = publication(id) ?: return false
        synchronized(lock) {
            target.checkCurrent()
            if (mutableActiveId.value != id || selectedPublication !== target) {
                browserWorkspaceState.invalidate()
                selectedPublication = target
                mutableActiveId.value = id
                mutableActive.value = target.backend
                mutableSelectionRevision.value++
            }
        }
        return true
    }

    fun restoreSelection(id: String?) = synchronized(lock) {
        require(id == null || id.isNotBlank() && id.length <= 256 && id.none(Char::isISOControl))
        val next = id?.let { registered[it] }
        if (mutableActiveId.value != id || selectedPublication !== next) {
            browserWorkspaceState.invalidate()
            selectedPublication = next
            mutableActiveId.value = id
            mutableActive.value = next?.backend
            mutableSelectionRevision.value++
        }
    }

    fun revoke(publication: Publication): Boolean = synchronized(lock) {
        publication.revoked = true
        if (registered[publication.backend.id] !== publication) return@synchronized false
        registered.remove(publication.backend.id)
        updateLocked()
        true
    }

    fun revokeOwner(owner: Any) = synchronized(lock) {
        val retired = registered.values.filter { it.owner === owner }
        retired.forEach { it.revoked = true; registered.remove(it.backend.id) }
        if (retired.isNotEmpty()) updateLocked()
    }

    private fun updateLocked() {
        mutableBackends.value = java.util.Collections.unmodifiableList(registered.values.map { it.backend })
        val next = mutableActiveId.value?.let { registered[it] }
        if (next !== selectedPublication) {
            browserWorkspaceState.invalidate()
            selectedPublication = next
            mutableActive.value = next?.backend
            mutableSelectionRevision.value++
        }
        mutablePublicationRevision.value++
    }

    companion object {
        const val BUILTIN_LOCAL_PROOT_ID = "builtin:local-proot"
        const val BUILTIN_REMOTE_SSH_ID = "builtin:remote-ssh"
    }
}
