package com.aicode.feature.terminal.domain

import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DelegatingTerminalBackendSwitchTest {
    private val registry = ExecutionBackendRegistry()
    private val local = mockk<TerminalSessionManager>()
    private val remote = mockk<RemoteTerminalSessionManager>()
    private val ref = WorkspaceRef.plugin("fixture.plugin", "cloud", "work")
    private val raw = mockk<ExecutionBackend> {
        every { id } returns "fixture.plugin:cloud"
        every { instanceId } returns ref.backendInstanceId
        every { capabilities } returns BackendCapabilities(terminal = true)
        every { terminalSessionProvider } throws AssertionError("A frozen plugin workspace is required")
    }
    private val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "session")
    private val pluginOwner = TerminalResourceOwner("fixture.caller", "resource")
    private val verified = TerminalCloseResult(LocalRuntimeCleanup.VERIFIED)
    private val terminal = provider()
    private lateinit var delegate: DelegatingTerminalSessionProvider
    private lateinit var execution: WorkspaceExecutionContext
    private var commits = 0

    @Before
    fun setUp() {
        every { local.tabFinishedEvents } returns MutableSharedFlow()
        every { remote.tabFinishedEvents } returns MutableSharedFlow()
        every { local.listAllOwnedTabs(owner) } returns emptyList()
        every { remote.listAllOwnedTabs(owner) } returns emptyList()
        delegate = DelegatingTerminalSessionProvider(ExecutionModeHolder(), local, remote, registry)
        registry.publish(raw, Any()) {}
        assertTrue(registry.setActiveBackend(raw.id))
        execution = capture(terminal)
    }

    @After
    fun tearDown() {
        val field = delegate.javaClass.getDeclaredField("scope").apply { isAccessible = true }
        (field.get(delegate) as CoroutineScope).cancel()
    }

    private fun provider() = mockk<TerminalSessionProvider> {
        every { tabFinishedEvents } returns MutableSharedFlow()
        every { listTabs() } returns emptyList()
        every { listAllOwnedTabs(owner) } returns emptyList()
    }

    private fun capture(
        provider: TerminalSessionProvider,
        job: Job? = null,
        checkSource: () -> Unit = {}
    ): WorkspaceExecutionContext {
        val bound = NativeExecutionBackend(raw.id, ref.backendInstanceId, "Cloud", raw.capabilities, mockk(), mockk(), provider)
        return WorkspaceExecutionContext(
            ExecutionMode.LOCAL_PROOT, ref.stableKey, bound.fileAccess, null, null, cancellationJob = job,
            workspaceRef = ref, executionBackend = bound, workspacePath = "/work", checkSource = checkSource
        )
    }

    private suspend fun start(command: String = "run"): String = withContext(execution) {
        delegate.startOwnedBackgroundCommand(command, null, false, owner)
    }

    private suspend fun retire(commit: suspend () -> Unit = { commits++ }) {
        delegate.closeForBackendSwitch(registry.captureSelection(), {}, commit)
    }

    @Test
    fun retirementWaitsForStartsAndHiddenPluginCleanupAndRejectsNewStartsThroughCommit() = runBlocking<Unit> {
        withTimeout(10_000) {
            val allowStart = CompletableDeferred<Unit>()
            val closing = CompletableDeferred<Unit>()
            val allowClose = CompletableDeferred<Unit>()
            val committing = CompletableDeferred<Unit>()
            val allowCommit = CompletableDeferred<Unit>()
            coEvery { terminal.startPluginCommand("hidden", null, pluginOwner, any()) } coAnswers {
                allowStart.await()
                "plugin-id"
            }
            coEvery { terminal.closePluginTab("plugin-id", pluginOwner) } coAnswers {
                assertSame(execution.executionBackend, WorkspaceExecutionContext.current()?.executionBackend)
                closing.complete(Unit)
                allowClose.await()
                true
            }
            val launch = async(start = CoroutineStart.UNDISPATCHED) {
                withContext(execution) { delegate.startPluginCommand("hidden", null, pluginOwner) {} }
            }
            val switch = async(start = CoroutineStart.UNDISPATCHED) {
                retire {
                    committing.complete(Unit)
                    allowCommit.await()
                    commits++
                }
            }
            assertFalse(switch.isCompleted)
            assertTrue(runCatching { start("late") }.exceptionOrNull() is CancellationException)
            assertFalse(closing.isCompleted)
            allowStart.complete(Unit)
            assertTrue(launch.await().startsWith("backend-tab:"))
            closing.await()
            assertFalse(committing.isCompleted)
            allowClose.complete(Unit)
            committing.await()
            assertTrue(runCatching { start("during commit") }.exceptionOrNull() is CancellationException)
            allowCommit.complete(Unit)
            switch.await()
            assertEquals(1, commits)
            coVerify(exactly = 0) { terminal.startOwnedBackgroundCommand(any(), any(), any(), any()) }
            coVerify(exactly = 1) { terminal.closePluginTab("plugin-id", pluginOwner) }
            verify(exactly = 0) { raw.terminalSessionProvider }
        }
    }

    @Test
    fun cancelledRetirementReopensAdmissionButNextRetirementStillWaitsForOriginalStart() = runBlocking<Unit> {
        withTimeout(10_000) {
            val allowStart = CompletableDeferred<Unit>()
            coEvery { terminal.startOwnedBackgroundCommand("first", null, false, owner) } coAnswers {
                allowStart.await()
                "first-id"
            }
            coEvery { terminal.startOwnedBackgroundCommand("second", null, false, owner) } returns "second-id"
            coEvery { terminal.closeOwnedTab(any(), owner) } returns verified
            val first = async(start = CoroutineStart.UNDISPATCHED) { start("first") }
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { retire() }
            assertFalse(cancelled.isCompleted)
            cancelled.cancelAndJoin()
            val second = start("second")
            val retry = async(start = CoroutineStart.UNDISPATCHED) { retire() }
            assertFalse(retry.isCompleted)
            assertEquals(0, commits)
            allowStart.complete(Unit)
            assertNotEquals(first.await(), second)
            retry.await()
            assertEquals(1, commits)
            coVerify(exactly = 1) { terminal.closeOwnedTab("first-id", owner) }
            coVerify(exactly = 1) { terminal.closeOwnedTab("second-id", owner) }
        }
    }

    @Test
    fun cancelledStartKeepsUnconfirmedBindingEvenIfProviderNoLongerListsIt() = runBlocking<Unit> {
        val caller = Job()
        execution = capture(terminal, caller)
        coEvery { terminal.startOwnedBackgroundCommand("run", null, false, owner) } coAnswers {
            caller.cancel()
            "late-id"
        }
        coEvery { terminal.closeOwnedTab("late-id", owner) } returns null
        assertTrue(runCatching { start() }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 1) { terminal.closeOwnedTab("late-id", owner) }
        assertTrue(runCatching { retire() }.exceptionOrNull() is IllegalStateException)
        val retained = delegate.listAllOwnedTabs(owner).single()
        assertEquals("UNKNOWN", retained.cleanupStatus)
        assertFalse(retained.exitKnown)
        assertEquals(0, commits)
        coEvery { terminal.closeOwnedTab("late-id", owner) } returns verified
        retire()
        assertEquals(1, commits)
        assertTrue(delegate.listAllOwnedTabs(owner).isEmpty())
    }

    @Test
    fun absentDefaultAndUnknownResultsNeverConfirmOwnedCleanupOrHideAnUnverifiedTab() = runBlocking<Unit> {
        coEvery { terminal.startOwnedBackgroundCommand("run", null, false, owner) } returns "owned-id"
        val id = start()
        for (result in listOf(null, TerminalCloseResult(), TerminalCloseResult(LocalRuntimeCleanup.UNKNOWN))) {
            coEvery { terminal.closeOwnedTab("owned-id", owner) } returns result
            val returned = delegate.closeOwnedTab(id, owner)
            assertTrue(returned == null || returned.cleanup == LocalRuntimeCleanup.UNKNOWN)
            assertTrue(runCatching { retire() }.exceptionOrNull() is IllegalStateException)
            assertEquals(0, commits)
            assertEquals(id, delegate.listAllOwnedTabs(owner).single().id)
        }
        coEvery { terminal.closeOwnedTab("owned-id", owner) } returns verified
        retire()
        assertEquals(1, commits)
        assertTrue(delegate.listAllOwnedTabs(owner).isEmpty())
    }

    @Test
    fun staleFrozenSourceNeverDispatchesToTheCurrentBackendOrReadsItsProvider() = runBlocking<Unit> {
        var current = true
        execution = capture(terminal) { if (!current) throw CancellationException("Source expired") }
        coEvery { terminal.startOwnedBackgroundCommand("run", null, false, owner) } returns "owned-id"
        val id = start()
        current = false
        assertTrue(runCatching { retire() }.exceptionOrNull() is CancellationException)
        assertEquals(0, commits)
        assertEquals(id, delegate.listAllOwnedTabs(owner).single().id)
        coVerify(exactly = 0) { terminal.closeOwnedTab(any(), any()) }
        verify(exactly = 0) { terminal.listTabs() }
        verify(exactly = 0) { terminal.listAllOwnedTabs(any()) }
        verify(exactly = 0) { raw.terminalSessionProvider }
        coVerify(exactly = 0) { local.closeOwnedTab(any(), any()) }
        coVerify(exactly = 0) { remote.closeOwnedTab(any(), any()) }
    }

    @Test
    fun staleSourcesWithoutPendingResourcesDoNotBlockTheCurrentWorkspace() = runBlocking<Unit> {
        var oldWorkspace = true
        val queried = provider()
        val previous = capture(queried) { if (!oldWorkspace) throw CancellationException("Query source expired") }
        withContext(previous) { assertTrue(delegate.listTabs().isEmpty()) }
        execution = capture(terminal) { if (!oldWorkspace) throw CancellationException("Closed source expired") }
        coEvery { terminal.startOwnedBackgroundCommand("run", null, false, owner) } returns "old"
        coEvery { terminal.closeOwnedTab("old", owner) } returns verified
        assertEquals(verified, delegate.closeOwnedTab(start(), owner))
        oldWorkspace = false
        val replacement = provider()
        execution = capture(replacement)
        coEvery { replacement.startOwnedBackgroundCommand("run", null, false, owner) } returns "current"
        coEvery { replacement.closeOwnedTab("current", owner) } returns verified
        start()
        retire()
        assertEquals(1, commits)
        verify(exactly = 1) { queried.listTabs() }
        verify(exactly = 0) { terminal.listTabs() }
        coVerify(exactly = 1) { terminal.closeOwnedTab("old", owner) }
        coVerify(exactly = 1) { replacement.closeOwnedTab("current", owner) }
    }

    @Test
    fun contradictedCloseMustBeConfirmedAgainEvenIfTheNextListingIsEmpty() = runBlocking<Unit> {
        coEvery { terminal.startOwnedBackgroundCommand("run", null, false, owner) } returns "owned-id"
        val id = start()
        coEvery { terminal.closeOwnedTab("owned-id", owner) } returns verified
        every { terminal.listTabs() } returns listOf(TabInfo("owned-id", "task", true, true, "run", runtimeOwner = owner))
        assertTrue(runCatching { retire() }.exceptionOrNull() is IllegalStateException)
        every { terminal.listTabs() } returns emptyList()
        coEvery { terminal.closeOwnedTab("owned-id", owner) } returns null
        assertTrue(runCatching { retire() }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, commits)
        assertEquals(id, delegate.listAllOwnedTabs(owner).single().id)
    }

    @Test
    fun republishingSameBackendAndReusingRawIdOnlyClosesCurrentPublication() = runBlocking<Unit> {
        val oldSelection = registry.captureSelection()
        coEvery { terminal.startOwnedBackgroundCommand("run", null, false, owner) } returns "same"
        val oldId = start()
        registry.publish(raw, Any()) {}
        assertTrue(runCatching { start() }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 1) { terminal.startOwnedBackgroundCommand("run", null, false, owner) }
        val replacement = provider()
        execution = capture(replacement)
        coEvery { replacement.startOwnedBackgroundCommand("run", null, false, owner) } returns "same"
        coEvery { replacement.closeOwnedTab("same", owner) } returns verified
        assertNotEquals(oldId, start())
        val stale = runCatching { delegate.closeForBackendSwitch(oldSelection, {}) { commits++ } }
        assertTrue(stale.exceptionOrNull() is CancellationException)
        retire()
        assertEquals(1, commits)
        coVerify(exactly = 1) { replacement.closeOwnedTab("same", owner) }
        coVerify(exactly = 0) { terminal.closeOwnedTab(any(), any()) }
        verify(exactly = 0) { terminal.listTabs() }
        assertEquals(oldId, delegate.listAllOwnedTabs(owner).single().id)
    }

    @Test
    fun reusedHiddenIdentityCannotBeMistakenForAPreviouslyClosedResource() = runBlocking<Unit> {
        coEvery { terminal.startPluginCommand("hidden", null, pluginOwner, any()) } returns "duplicate"
        coEvery { terminal.closePluginTab("duplicate", pluginOwner) } returns true
        val first = withContext(execution) { delegate.startPluginCommand("hidden", null, pluginOwner) {} }
        assertTrue(delegate.closePluginTab(first, pluginOwner))
        val duplicate = runCatching { withContext(execution) { delegate.startPluginCommand("hidden", null, pluginOwner) {} } }
        assertTrue(duplicate.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { retire() }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, commits)
    }

    @Test
    fun failedStartAndFailedCommitReleaseGateAndRawCloseRunsWithTheFrozenSource() = runBlocking<Unit> {
        withTimeout(10_000) {
            coEvery { terminal.startOwnedBackgroundCommand("run", null, false, owner) } throws IllegalStateException("rejected")
            assertTrue(runCatching { start() }.exceptionOrNull() is IllegalStateException)
            val failure = runCatching { retire { error("commit failed") } }
            assertEquals("commit failed", failure.exceptionOrNull()?.message)
            coEvery { terminal.startBackgroundCommand("raw", null, false, null) } returns "raw-id"
            withContext(execution) { delegate.startBackgroundCommand("raw") }
            val mainThread = Thread.currentThread()
            every { terminal.closeTab("raw-id") } answers {
                assertSame(execution.executionBackend, WorkspaceExecutionContext.current()?.executionBackend)
                assertNotEquals(mainThread, Thread.currentThread())
                true
            }
            every { terminal.listTabs() } answers {
                assertSame(execution.executionBackend, WorkspaceExecutionContext.current()?.executionBackend)
                assertNotEquals(mainThread, Thread.currentThread())
                emptyList()
            }
            retire()
            assertEquals(1, commits)
            verify(exactly = 1) { terminal.closeTab("raw-id") }
        }
    }

    @Test
    fun nativeManagersReceiveCommitInsideTheirThreeArgumentCleanupCall() = runBlocking<Unit> {
        val localBackend = NativeExecutionBackend(
            ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, WorkspaceRef.nativeLocal("profile", "/").backendInstanceId,
            "Local", BackendCapabilities(terminal = true, isRemoteEnvironment = false), mockk(), mockk(), local
        )
        val sshBackend = NativeExecutionBackend(
            ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID, WorkspaceRef.nativeSsh("fixture", 22, "user", "/").backendInstanceId,
            "SSH", BackendCapabilities(terminal = true), mockk(), mockk(), remote
        )
        registry.publish(localBackend, Any()) {}
        registry.publish(sshBackend, Any()) {}
        var inside: TerminalSessionProvider? = null
        coEvery { local.closeForBackendSwitch(any(), any(), any()) } coAnswers {
            inside = local
            arg<() -> Unit>(1)()
            arg<suspend () -> Unit>(2)()
            inside = null
        }
        coEvery { remote.closeForBackendSwitch(any(), any(), any()) } coAnswers {
            inside = remote
            arg<() -> Unit>(1)()
            arg<suspend () -> Unit>(2)()
            inside = null
        }
        for (backend in listOf(localBackend, sshBackend)) {
            assertTrue(registry.setActiveBackend(backend.id))
            retire {
                assertSame(backend.terminalSessionProvider, inside)
                commits++
            }
        }
        assertEquals(2, commits)
    }
}
