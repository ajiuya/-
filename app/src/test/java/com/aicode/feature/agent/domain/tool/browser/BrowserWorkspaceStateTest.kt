package com.aicode.feature.agent.domain.tool.browser

import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.root.RootAuthorityCoordinator
import com.aicode.feature.agent.domain.root.RootMemoryDataStore
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.RootAccessSettingsRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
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
    private fun nativeBackend(ref: WorkspaceRef) = NativeExecutionBackend(
        ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, ref.backendInstanceId, "Local",
        BackendCapabilities(), mockk(), mockk(), null
    )

    private fun execution(ref: WorkspaceRef, check: () -> Unit = {}) = WorkspaceExecutionContext(
        ExecutionMode.LOCAL_PROOT, ref.workspaceId, mockk(), null, null, workspaceRef = ref, checkSource = check
    )

    private suspend fun BrowserWorkspaceState.assertStaleBeforeBody(old: BrowserWorkspaceToken) {
        val bodyCount = AtomicInteger()
        val failure = runCatching { withOperation(old) { bodyCount.incrementAndGet() } }.exceptionOrNull()
        assertTrue("Expected StaleBrowserWorkspaceException, got $failure", failure is StaleBrowserWorkspaceException)
        assertEquals("Revoked operation entered its body", 0, bodyCount.get())
    }

    @Test
    fun rootHeldPublicationCheckAndBoundExecutionCheckCanBothFinish() = runTest {
        val repository = RootAccessSettingsRepository(RootMemoryDataStore(), backgroundScope)
        val root = RootAuthorityCoordinator(repository, backgroundScope)
        root.setEnabled(true)
        val state = BrowserWorkspaceState()
        val registry = ExecutionBackendRegistry(state)
        val ref = WorkspaceRef.nativeLocal("local", "/work")
        val backend = nativeBackend(ref)
        val rootThread = Thread.currentThread()
        val armed = AtomicBoolean()
        val inPublication = CountDownLatch(1)
        val enteringRoot = CountDownLatch(1)
        val holdsBrowserAtRoot = AtomicBoolean()
        val timeoutSeconds = 5L
        val publication = registry.publish(backend, Any()) {
            if (armed.get() && Thread.currentThread() === rootThread) {
                inPublication.countDown()
                assertTrue("Execution never reached Root validation", enteringRoot.await(timeoutSeconds, TimeUnit.SECONDS))
                // checkCurrent takes the registry monitor again after this callback. Break the cycle on RED.
                assertFalse("Bound execution is entering Root with the browser monitor held", holdsBrowserAtRoot.get())
            }
        }
        assertTrue(registry.setActiveBackend(backend.id))
        state.activate(ref, Any(), registry.selectionRevision, publication)
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "browser")
        val runtime = LocalRuntimeCapture(owner, "local", 1, ChrootInstance("instance", 1, 2, 1),
            ref.workspaceId, "/root", "browser", Any()) {
            if (armed.get()) {
                holdsBrowserAtRoot.set(Thread.holdsLock(state.lock))
                enteringRoot.countDown()
            }
            root.withLock { assertTrue(it.enabled) }
        }
        val context = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "browser", backend.fileAccess, null, null,
            runtimeOwner = owner, localRuntimeCapture = runtime, workspaceRef = ref, checkSource = publication::checkCurrent)
        val bound = requireNotNull(state.bind(context))
        val check = FutureTask {
            assertTrue("Root never reached the captured publication", inPublication.await(timeoutSeconds, TimeUnit.SECONDS))
            state.requireCurrent(bound)
            true
        }
        val worker = Thread(check, "browser-require-current")
        armed.set(true)
        worker.start()
        try {
            root.withLock { publication.checkCurrent() }
            assertTrue(check.get(timeoutSeconds, TimeUnit.SECONDS))
        } finally {
            inPublication.countDown()
            worker.join(TimeUnit.SECONDS.toMillis(timeoutSeconds))
            assertFalse("Bound execution did not leave Root", worker.isAlive)
        }
    }

    @Test
    fun bindAndOperationValidateExecutionOutsideTheBrowserMonitor() = runTest {
        val state = BrowserWorkspaceState()
        val ref = WorkspaceRef.nativeLocal("local", "/work")
        state.activate(ref, Any())
        var phase = "bind"
        val checks = mutableSetOf<Pair<String, Boolean>>()
        val bound = requireNotNull(state.bind(execution(ref) { checks += phase to Thread.holdsLock(state.lock) }))
        phase = "before body"
        state.withOperation(bound) { phase = "after body" }
        assertEquals(setOf("bind" to false, "before body" to false, "after body" to false), checks)
    }

    @Test
    fun invalidationInsideExecutionCheckRejectsTheOperationBeforeItsBody() = runTest {
        val state = BrowserWorkspaceState()
        val ref = WorkspaceRef.nativeLocal("local", "/work")
        state.activate(ref, Any())
        var armed = false
        val bound = requireNotNull(state.bind(execution(ref) {
            if (armed) {
                armed = false
                state.invalidate()
            }
        }))
        armed = true
        state.assertStaleBeforeBody(bound)
        assertNull(state.token.value)
    }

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
        try {
            runCurrent()
            assertTrue(cleanupEntered.isCompleted)
            assertFalse(operation.isCompleted)
            assertFalse(drain.isCompleted)
            assertTrue(cleared.isEmpty())
            assertTrue(runCatching { state.activate(ref, Any()) }.isFailure)
            assertFalse(state.isCurrent(old))
        } finally {
            releaseCleanup.complete(Unit)
        }
        drain.await()
        assertTrue(operation.isCompleted)
        assertEquals(listOf(old), cleared)
        state.activate(ref, Any())
        assertNotSame(old, state.token.value)
        assertFalse(state.isCurrent(old))
    }

    @Test
    fun validationAcrossWorkspaceRoundTripCannotRestoreOldOrRevokeReplacement() {
        val a = WorkspaceRef.nativeLocal("local", "/a")
        val b = WorkspaceRef.nativeLocal("local", "/b")
        for (sourceExpires in listOf(false, true)) {
            val state = BrowserWorkspaceState()
            val selectionA = Any()
            var fresh: BrowserWorkspaceToken? = null
            var armed = false
            val switchDuringCheck: () -> Unit = {
                if (armed) {
                    armed = false
                    runBlocking {
                        state.invalidate()
                        state.drainAndClear()
                        state.activate(b, Any())
                        state.invalidate()
                        state.drainAndClear()
                        state.activate(a, selectionA)
                    }
                    fresh = requireNotNull(state.token.value)
                    if (sourceExpires) throw CancellationException("Previous workspace source expired")
                }
            }
            val noop = {}
            state.activate(a, selectionA, checkSource = if (sourceExpires) switchDuringCheck else noop)
            val bound = requireNotNull(state.bind(execution(a, if (sourceExpires) noop else switchDuringCheck)))
            armed = true
            assertFalse("Validation crossed workspace generations", state.isCurrent(bound))
            assertNotSame(bound.generation, requireNotNull(fresh).generation)
            assertSame(fresh, state.token.value)
            assertTrue(state.isCurrent(fresh))
        }
    }

    @Test
    fun registeredOperationCancellationRunsOutsideBrowserMonitorForInvalidateAndRevoke() = runTest {
        for (revokePublication in listOf(false, true)) {
            val state = BrowserWorkspaceState()
            val registry = ExecutionBackendRegistry(state)
            val ref = WorkspaceRef.nativeLocal("local", "/work")
            val backend = nativeBackend(ref)
            val publication = registry.publish(backend, Any()) {}
            assertTrue(registry.setActiveBackend(backend.id))
            state.activate(ref, Any(), registry.selectionRevision, publication)
            val old = requireNotNull(state.token.value)
            val heldMonitor = mutableListOf<Boolean>()
            val visibleToken = mutableListOf<BrowserWorkspaceToken?>()
            val cleanups = AtomicInteger()
            val operation = launch(start = CoroutineStart.UNDISPATCHED) {
                state.withOperation(old) {
                    try {
                        suspendCancellableCoroutine<Unit> { pending ->
                            pending.invokeOnCancellation {
                                heldMonitor += Thread.holdsLock(state.lock)
                                visibleToken += state.token.value
                            }
                        }
                    } finally {
                        cleanups.incrementAndGet()
                    }
                }
            }
            try {
                if (revokePublication) assertTrue(registry.revoke(publication)) else state.invalidate()
                assertEquals("revokePublication=$revokePublication", listOf(false), heldMonitor)
                assertEquals(listOf<BrowserWorkspaceToken?>(null), visibleToken)
                assertNull(state.token.value)
                runCurrent()
                assertTrue(operation.isCancelled && operation.isCompleted)
                assertEquals(1, cleanups.get())
                state.assertStaleBeforeBody(old)
            } finally {
                operation.cancelAndJoin()
            }
        }
    }

    @Test
    fun workspaceRoundTripAndCancelledExecutionCannotRestoreOrRevokeAnotherCapture() = runTest {
        val state = BrowserWorkspaceState()
        val a = WorkspaceRef.nativeLocal("local", "/a")
        val b = WorkspaceRef.nativeLocal("local", "/b")
        state.activate(a, Any())
        val old = requireNotNull(state.bind(execution(a)))
        state.invalidate()
        state.drainAndClear()
        state.activate(b, Any())
        state.invalidate()
        state.drainAndClear()
        state.activate(a, Any())
        assertFalse(state.isCurrent(old))
        state.assertStaleBeforeBody(old)
        val fresh = requireNotNull(state.token.value)
        var executionCurrent = true
        val other = execution(a) { if (!executionCurrent) throw CancellationException("request ended") }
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
        state.assertStaleBeforeBody(old)
    }
}
