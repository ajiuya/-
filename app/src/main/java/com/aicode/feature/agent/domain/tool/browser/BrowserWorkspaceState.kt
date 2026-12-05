package com.aicode.feature.agent.domain.tool.browser

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class BrowserWorkspaceToken internal constructor(
    internal val generation: Any,
    val workspaceRef: WorkspaceRef?,
    internal val selection: Any,
    internal val backendRevision: Long?,
    internal val publication: ExecutionBackendRegistry.Publication?,
    internal val checkSource: () -> Unit,
    internal val execution: WorkspaceExecutionContext? = null
)

internal class StaleBrowserWorkspaceException : CancellationException("Browser workspace changed")

@Singleton
class BrowserWorkspaceState @Inject constructor() {
    internal val lock = Any()
    private val mutableToken = MutableStateFlow<BrowserWorkspaceToken?>(null)
    val token = mutableToken.asStateFlow()
    private val retired = linkedMapOf<Any, BrowserWorkspaceToken>()
    private val operations = mutableMapOf<Job, BrowserWorkspaceToken>()
    private val cleanupMutex = Mutex()
    private var clearTabs: (suspend (BrowserWorkspaceToken) -> Unit)? = null

    internal fun invalidate() = cancelRetired(synchronized(lock) { retireLocked() })

    internal fun retireLocked(): List<Job> {
        val old = mutableToken.value ?: return emptyList()
        retired[old.generation] = old
        val jobs = operations.filterValues { it.generation === old.generation }.keys.toList()
        mutableToken.value = null
        return jobs
    }

    // Cancellation can synchronously close a CHROOT file session and acquire the Root gate.
    internal fun cancelRetired(jobs: List<Job>) {
        jobs.forEach { it.cancel(StaleBrowserWorkspaceException()) }
    }

    internal fun activate(
        ref: WorkspaceRef?,
        selection: Any,
        backendRevision: Long? = null,
        publication: ExecutionBackendRegistry.Publication? = null,
        checkSource: () -> Unit = {}
    ) = synchronized(lock) {
        check(retired.isEmpty()) { "Browser cleanup is pending" }
        checkSource()
        val current = mutableToken.value
        if (current != null && current.selection === selection && current.workspaceRef == ref &&
            current.backendRevision == backendRevision && current.publication === publication) return@synchronized
        check(current == null) { "Browser generation must be invalidated before activation" }
        mutableToken.value = BrowserWorkspaceToken(Any(), ref, selection, backendRevision, publication, checkSource)
    }

    fun bind(execution: WorkspaceExecutionContext): BrowserWorkspaceToken? =
        mutableToken.value?.let { bind(it, execution) }

    internal fun bind(expected: BrowserWorkspaceToken, execution: WorkspaceExecutionContext): BrowserWorkspaceToken {
        requireCurrent(expected)
        val source = mutableToken.value?.takeIf { it.generation === expected.generation }
            ?: throw StaleBrowserWorkspaceException()
        execution.checkCurrent()
        if (execution.workspaceRef != source.workspaceRef) throw StaleBrowserWorkspaceException()
        return BrowserWorkspaceToken(source.generation, source.workspaceRef, source.selection, source.backendRevision,
            source.publication, source.checkSource, execution).also(::requireCurrent)
    }

    internal fun registerTabCleanup(clear: suspend (BrowserWorkspaceToken) -> Unit) = synchronized(lock) {
        clearTabs = clear
    }

    internal suspend fun drainAndClear() = withContext(NonCancellable) {
        cleanupMutex.withLock {
            while (true) {
                val pending = synchronized(lock) { retired.toMap() }
                if (pending.isEmpty()) break
                val jobs = synchronized(lock) {
                    operations.filterValues { it.generation in pending }.keys.toList()
                }
                jobs.forEach { it.cancel(StaleBrowserWorkspaceException()) }
                jobs.joinAll()
                for (old in pending.values) synchronized(lock) { clearTabs }?.invoke(old)
                synchronized(lock) { pending.keys.forEach { retired.remove(it) } }
            }
        }
    }

    fun requireCurrent(expected: BrowserWorkspaceToken?) {
        if (!isCurrent(expected)) throw StaleBrowserWorkspaceException()
    }

    fun isCurrent(expected: BrowserWorkspaceToken?): Boolean {
        if (expected == null || mutableToken.value?.generation !== expected.generation) return false
        try {
            expected.checkSource()
            expected.publication?.checkCurrent()
        } catch (_: CancellationException) {
            val jobs = synchronized(lock) {
                if (mutableToken.value?.generation === expected.generation) retireLocked() else emptyList()
            }
            cancelRetired(jobs)
            return false
        }
        if (mutableToken.value?.generation !== expected.generation) return false
        // A bound execution can acquire the Root gate. Never hold the browser monitor across this call.
        try {
            expected.execution?.checkCurrent()
        } catch (_: CancellationException) {
            return false
        }
        return synchronized(lock) { mutableToken.value?.generation === expected.generation }
    }

    // The commit only registers a tab or a job. Runtime checks and cleanup may take other locks.
    internal fun commitCurrent(expected: BrowserWorkspaceToken, commit: () -> Unit) {
        requireCurrent(expected)
        synchronized(lock) {
            if (mutableToken.value?.generation !== expected.generation) throw StaleBrowserWorkspaceException()
            commit()
        }
    }

    internal suspend fun <T> withOperation(expected: BrowserWorkspaceToken?, block: suspend () -> T): T = coroutineScope {
        val current = expected ?: throw StaleBrowserWorkspaceException()
        val operation = coroutineContext.job
        commitCurrent(current) {
            operation.ensureActive()
            operations[operation] = current
        }
        operation.invokeOnCompletion { synchronized(lock) { operations.remove(operation) } }
        requireCurrent(current)
        operation.ensureActive()
        block().also { requireCurrent(current) }
    }
}
