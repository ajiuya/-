package com.aicode.feature.agent.domain.tool.browser

import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserWorkspaceStateTest {
    @Test
    fun switchRevokesImmediatelyButActivationWaitsForDocumentCleanupAndStructuredChildren() = runTest {
        val state = BrowserWorkspaceState()
        val ref = WorkspaceRef.nativeLocal("local", "/work")
        state.activate(ref, Any())
        val old = requireNotNull(state.token.value)
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val cleared = mutableListOf<BrowserWorkspaceToken>()
        state.registerTabCleanup { cleared += it }
        val operation = launch(start = CoroutineStart.UNDISPATCHED) {
            state.withOperation(old) {
                kotlinx.coroutines.coroutineScope {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally {
                            withContext(NonCancellable) {
                                cleanupEntered.complete(Unit)
                                releaseCleanup.await()
                            }
                        }
                    }
                    awaitCancellation()
                }
            }
        }
        state.invalidate()
        assertNull(state.token.value)
        val drain = async { state.drainAndClear() }
        runCurrent()
        assertTrue(cleanupEntered.isCompleted)
        assertFalse(operation.isCompleted)
        assertFalse(drain.isCompleted)
        assertTrue(cleared.isEmpty())
        assertTrue(runCatching { state.activate(ref, Any()) }.isFailure)
        assertFalse(state.isCurrent(old))
        releaseCleanup.complete(Unit)
        drain.await()
        assertTrue(operation.isCompleted)
        assertEquals(listOf(old), cleared)
        state.activate(ref, Any())
        assertNotSame(old, state.token.value)
        assertFalse(state.isCurrent(old))
    }

    @Test
    fun workspaceRoundTripAndCancelledExecutionCannotRestoreOrRevokeAnotherCapture() = runTest {
        val state = BrowserWorkspaceState()
        val a = WorkspaceRef.nativeLocal("local", "/a")
        val b = WorkspaceRef.nativeLocal("local", "/b")
        state.activate(a, Any())
        val execution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "a", mockk(), null, null,
            workspaceRef = a) {}
        val old = requireNotNull(state.bind(execution))
        state.invalidate()
        state.drainAndClear()
        state.activate(b, Any())
        state.invalidate()
        state.drainAndClear()
        state.activate(a, Any())
        assertFalse(state.isCurrent(old))
        assertTrue(runCatching { state.withOperation(old) { error("Old request executed") } }.isFailure)
        val fresh = requireNotNull(state.token.value)
        var executionCurrent = true
        val other = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "a", mockk(), null, null,
            workspaceRef = a) { if (!executionCurrent) throw kotlinx.coroutines.CancellationException("request ended") }
        val bound = requireNotNull(state.bind(other))
        executionCurrent = false
        assertFalse(state.isCurrent(bound))
        assertSame(fresh, state.token.value)
        assertTrue(state.isCurrent(fresh))
    }

    @Test
    fun republishedBackendWithTheSameIdAndObjectNeverRestoresTheRevokedBrowserToken() = runTest {
        val state = BrowserWorkspaceState()
        val registry = ExecutionBackendRegistry(state)
        val ref = WorkspaceRef(WorkspaceRef.pluginBackendId("sample.plugin", "cloud"), "workspace")
        val backend = NativeExecutionBackend("sample.plugin:cloud", ref.backendInstanceId, "Cloud",
            BackendCapabilities(), mockk(), mockk(), null)
        val first = registry.publish(backend, Any()) {}
        registry.setActiveBackend(backend.id)
        state.activate(ref, Any(), registry.selectionRevision, first)
        val old = requireNotNull(state.token.value)
        registry.revoke(first)
        assertNull(state.token.value)
        val next = registry.publish(backend, Any()) {}
        state.drainAndClear()
        state.activate(ref, Any(), registry.selectionRevision, next)
        assertTrue(state.isCurrent(state.token.value))
        assertFalse(state.isCurrent(old))
        assertTrue(runCatching { first.checkCurrent() }.isFailure)
        assertTrue(runCatching { state.withOperation(old) { error("Revoked permit executed") } }.isFailure)
    }
}
