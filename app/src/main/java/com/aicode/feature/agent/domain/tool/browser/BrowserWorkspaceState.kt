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

    internal fun invalidate() = synchronized(lock) {
        val old = mutableToken.value
        old?.let { retired[it.generation] = it }
        mutableToken.value = null
        if (old != null) operations.filterValues { it.generation === old.generation }.keys.toList()
            .forEach { it.cancel(StaleBrowserWorkspaceException()) }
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

    internal fun bind(expected: BrowserWorkspaceToken, execution: WorkspaceExecutionContext): BrowserWorkspaceToken = synchronized(lock) {
        requireCurrent(expected)
        val current = requireNotNull(mutableToken.value)
        execution.checkCurrent()
        if (execution.workspaceRef != current.workspaceRef) throw StaleBrowserWorkspaceException()
        BrowserWorkspaceToken(current.generation, current.workspaceRef, current.selection, current.backendRevision,
            current.publication, current.checkSource, execution).also(::requireCurrent)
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

    fun isCurrent(expected: BrowserWorkspaceToken?): Boolean = synchronized(lock) {
        if (expected == null || mutableToken.value?.generation !== expected.generation) return@synchronized false
        try {
            expected.checkSource()
            expected.publication?.checkCurrent()
            if (mutableToken.value?.generation !== expected.generation) return@synchronized false
        } catch (_: CancellationException) {
            if (mutableToken.value?.generation === expected.generation) invalidate()
            return@synchronized false
        }
        try {
            expected.execution?.checkCurrent()
            true
        } catch (_: CancellationException) {
            false
        }
    }

    internal suspend fun <T> withOperation(expected: BrowserWorkspaceToken?, block: suspend () -> T): T = coroutineScope {
        val operation = coroutineContext.job
        synchronized(lock) {
            requireCurrent(expected)
            operations[operation] = requireNotNull(expected)
        }
        operation.invokeOnCompletion { synchronized(lock) { operations.remove(operation) } }
        block().also { requireCurrent(expected) }
    }
}
