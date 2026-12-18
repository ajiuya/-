package com.aicode.feature.terminal.domain

import android.content.ContextWrapper
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.chroot.ChrootMobileBuildSyncException
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.MobileBuildRecovery
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.terminal.data.repository.TerminalTaskHistoryRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.termux.terminal.TerminalSession
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalLocalBackendSwitchTest {
    private val dispatcher = StandardTestDispatcher()
    private val context = object : ContextWrapper(null) {
        override fun getFilesDir(): File = File(".").absoluteFile
    }
    private val runtime = mockk<LocalRuntimeCommands>()
    private val factory = mockk<WorkspaceExecutionContextFactory>()
    private val registry = ExecutionBackendRegistry()
    private var constructedSessionRunning = true
    private var closeConstructedSession: (() -> Unit)? = null
    private val manager = TerminalSessionManager(
        context,
        mockk<LinuxContainerEngine>(),
        mockk(),
        mockk<TerminalTaskHistoryRepository>(),
        runtime,
        factory,
        registry
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(FileLogger, TaskKeepaliveController, KeepaliveNotificationState)
        mockkConstructor(TerminalSession::class)
        constructedSessionRunning = true
        closeConstructedSession = null
        every { anyConstructed<TerminalSession>().updateSize(any(), any()) } just Runs
        every { anyConstructed<TerminalSession>().pid } returns -2
        every { anyConstructed<TerminalSession>().emulator } returns null
        every { anyConstructed<TerminalSession>().isRunning } answers { constructedSessionRunning }
        every { anyConstructed<TerminalSession>().finishIfRunning() } answers {
            constructedSessionRunning = false
            closeConstructedSession?.invoke()
        }
        every { anyConstructed<TerminalSession>().awaitIoThreads(any()) } returns true
        every { FileLogger.i(any(), any()) } just Runs
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.acquireForInput(any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        every { KeepaliveNotificationState.updateTerminals(any(), any()) } just Runs
    }

    @After
    fun tearDown() {
        (manager.javaClass.getDeclaredField("monitorScope").apply { isAccessible = true }.get(manager) as CoroutineScope).cancel()
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
        unmockkConstructor(TerminalSession::class)
        unmockkObject(FileLogger, TaskKeepaliveController, KeepaliveNotificationState)
    }

    @Test
    fun switchClosesOnlyFrozenDepartingLocalTabsIncludingInteractiveOwnerlessTab() = runTest(dispatcher) {
        val selection = localSelection()
        val taskTab = addTab("term-task", "local-profile", RuntimeOwner(RuntimeOwnerKind.AGENT, "session-a"), isBackground = true)
        val interactiveOwner = RuntimeOwner(RuntimeOwnerKind.TERMINAL, "term-interactive")
        val interactiveTab = addTab("term-interactive", "local-profile", interactiveOwner, isBackground = false)
        val siblingTab = addTab("term-sibling", "other-profile", RuntimeOwner(RuntimeOwnerKind.AGENT, "session-b"), isBackground = true)
        var commits = 0

        val switch = async { manager.closeForBackendSwitch(selection, {}, { commits++ }) }
        dispatcher.scheduler.runCurrent()

        assertEquals(1, (taskTab.runtimeTask as TestTerminalRuntimeProcess).stops)
        assertEquals(1, (interactiveTab.runtimeTask as TestTerminalRuntimeProcess).stops)
        assertEquals(0, (siblingTab.runtimeTask as TestTerminalRuntimeProcess).stops)
        assertFalse(switch.isCompleted)
        assertEquals(0, commits)

        (taskTab.runtimeTask as TestTerminalRuntimeProcess).cleanupState.value = LocalRuntimeCleanup.VERIFIED
        (interactiveTab.runtimeTask as TestTerminalRuntimeProcess).cleanupState.value = LocalRuntimeCleanup.VERIFIED
        switch.await()

        assertEquals(1, commits)
        assertNull(manager.tab(taskTab.id))
        assertNull(manager.tab(interactiveTab.id))
        assertSame(siblingTab, manager.tab(siblingTab.id))
        assertEquals(0, (siblingTab.runtimeTask as TestTerminalRuntimeProcess).stops)
    }

    @Test
    fun unknownChrootCleanupDoesNotCommitBackendSwitch() = runTest(dispatcher) {
        val selection = localSelection()
        val tab = addTab("term-unknown", "local-profile", RuntimeOwner(RuntimeOwnerKind.AGENT, "session-a"), isBackground = true)
        var commits = 0
        val switch = async { runCatching { manager.closeForBackendSwitch(selection, {}) { commits++ } } }
        dispatcher.scheduler.runCurrent()

        (tab.runtimeTask as TestTerminalRuntimeProcess).cleanupState.value = LocalRuntimeCleanup.UNKNOWN
        assertTrue(switch.await().exceptionOrNull() is IllegalStateException)
        assertEquals(0, commits)
        assertNull(manager.tab(tab.id))
    }

    @Test
    fun cancellationWhileChrootCleanupIsPendingNeverCommits() = runTest(dispatcher) {
        val selection = localSelection()
        val tab = addTab("term-cancel", "local-profile", RuntimeOwner(RuntimeOwnerKind.AGENT, "session-a"), isBackground = true)
        var commits = 0
        val caller = Job()
        val switch = launch(caller) {
            manager.closeForBackendSwitch(selection, { caller.ensureActive() }) { commits++ }
        }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, (tab.runtimeTask as TestTerminalRuntimeProcess).stops)

        caller.cancel()
        dispatcher.scheduler.runCurrent()
        assertFalse(switch.isCompleted)
        (tab.runtimeTask as TestTerminalRuntimeProcess).cleanupState.value = LocalRuntimeCleanup.VERIFIED
        switch.join()

        assertTrue(switch.isCancelled)
        assertEquals(0, commits)
    }

    @Test
    fun switchWaitsForAnInFlightStartAndClosesItsCapturedSourceTab() = runTest(dispatcher) {
        val selection = localSelection()
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "launching-session")
        val execution = chrootExecution(owner)
        val startReturned = CompletableDeferred<Unit>()
        val startedTask = TestTerminalRuntimeProcess()
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } coAnswers {
            startReturned.await()
            startedTask
        }
        closeConstructedSession = ChrootSessionBackend(startedTask)::close
        val start = async {
            withContext(execution) { manager.startOwnedBackgroundCommand("launch", null, false, owner) }
        }
        dispatcher.scheduler.runCurrent()
        assertFalse(start.isCompleted)
        assertTrue(manager.tabs.value.isEmpty())

        var commits = 0
        val switch = async { manager.closeForBackendSwitch(selection, {}, { commits++ }) }
        dispatcher.scheduler.runCurrent()
        assertFalse(switch.isCompleted)
        assertEquals(0, commits)
        startReturned.complete(Unit)
        val id = start.await()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, startedTask.stops)
        assertFalse(switch.isCompleted)
        assertNull(manager.tab(id))
        assertEquals(0, commits)

        startedTask.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        switch.await()
        assertEquals(1, commits)
        assertNull(manager.tab(id))
    }

    @Test
    fun ptyTabCannotCommitUntilSessionIoWorkersHaveStopped() = runTest(dispatcher) {
        val selection = localSelection()
        val tab = addTab("term-pty", "local-profile", RuntimeOwner(RuntimeOwnerKind.AGENT, "session-pty"),
            isBackground = true, task = null, ioWorkersInitiallyStopped = false)
        var commits = 0
        val failure = runCatching { manager.closeForBackendSwitch(selection, {}) { commits++ } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, commits)
        assertNull(manager.tab(tab.id))
        every { tab.session.awaitIoThreads(any()) } returns true
        manager.closeForBackendSwitch(selection, {}) { commits++ }
        assertEquals(1, commits)
    }

    @Test
    fun closingTaskTimesOutEvenWhenPtyAndReaderHaveStoppedAndCanBeRetried() = runTest(dispatcher) {
        val selection = localSelection()
        val task = TestTerminalRuntimeProcess()
        val tab = addTab("term-closing", "local-profile", RuntimeOwner(RuntimeOwnerKind.TERMINAL, "term-closing"), false, task)
        assertTrue(manager.closeTab(tab.id))
        var commits = 0
        val failure = runCatching { manager.closeForBackendSwitch(selection, {}) { commits++ } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, commits)
        assertEquals(1, task.stops)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        manager.closeForBackendSwitch(selection, {}) { commits++ }
        assertEquals(1, commits)
    }

    @Test
    fun queuedInteractiveStartCannotReopenDepartingLocalBackendDuringCommit() = runTest(dispatcher) {
        val selection = localSelection()
        val target = NativeExecutionBackend(
            ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID, WorkspaceRef.nativeSsh("example.test", 22, "user", "/").backendInstanceId,
            "Remote", BackendCapabilities(terminal = true), mockk(), mockk(), mockk()
        )
        registry.publish(target, Any()) {}
        val ready = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val switch = async {
            manager.closeForBackendSwitch(selection, {}) {
                ready.complete(Unit)
                proceed.await()
                assertTrue(registry.setActiveBackend(target.id))
            }
        }
        ready.await()
        val queued = async { runCatching { manager.createInteractiveTab() } }
        dispatcher.scheduler.runCurrent()
        assertFalse(queued.isCompleted)
        proceed.complete(Unit)
        switch.await()
        assertTrue(queued.await().exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { factory.freeze(any(), any(), any()) }
        assertTrue(manager.tabs.value.isEmpty())
    }

    @Test
    fun republishingSameBackendObjectDoesNotRetireAnOlderPublication() = runTest(dispatcher) {
        val original = localSelection()
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "previous-session")
        val task = TestTerminalRuntimeProcess()
        closeConstructedSession = ChrootSessionBackend(task)::close
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returns task
        val id = withContext(chrootExecution(owner)) { manager.startOwnedBackgroundCommand("launch", null, false, owner) }
        registry.publish(requireNotNull(original.publication).backend, Any()) {}
        val stale = runCatching { manager.closeForBackendSwitch(original) {} }.exceptionOrNull()
        assertTrue(stale is CancellationException)
        var commits = 0
        val replacement = runCatching {
            manager.closeForBackendSwitch(registry.captureSelection(), {}) { commits++ }
        }.exceptionOrNull()
        assertTrue(replacement is IllegalStateException)
        assertEquals(0, commits)
        assertSame(task, manager.tab(id)?.runtimeTask)
        assertEquals(0, task.stops)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
    }

    @Test
    fun failedStartupWithoutATabRetainsAnUnknownRuntimeForTheDepartingPublication() = runTest(dispatcher) {
        val selection = localSelection()
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "failed-session")
        var revoked = false
        val execution = chrootExecution(owner) { if (revoked) throw CancellationException("source changed") }
        val task = TestTerminalRuntimeProcess()
        task.cleanupState.value = LocalRuntimeCleanup.UNKNOWN
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } coAnswers { revoked = true; task }
        val start = runCatching {
            withContext(execution) { manager.startOwnedBackgroundCommand("launch", null, false, owner) }
        }.exceptionOrNull()
        assertTrue(start is CancellationException)
        assertTrue(manager.tabs.value.isEmpty())
        assertEquals(1, task.stops)
        var commits = 0
        val failure = runCatching { manager.closeForBackendSwitch(selection, {}) { commits++ } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, commits)
    }

    @Test
    fun recoveryRefreezesThePendingInteractiveOwnerAndHandsOffOnlyTheNewPty() = runTest(dispatcher) {
        val selection = localSelection()
        val recovery = MobileBuildRecovery()
        val failed = ChrootMobileBuildSyncException("Sync failed", java.io.IOException(), recovery)
        val task = TestTerminalRuntimeProcess()
        val captures = mutableListOf<LocalRuntimeCapture>()
        coEvery { factory.freeze(any(), any(), any()) } coAnswers {
            chrootExecution(secondArg()).also { captures.add(requireNotNull(it.localRuntimeCapture)) }
        }
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } throws failed
        coEvery { runtime.startMobileBuildRecoveryPty(any(), recovery, 80, 24) } returns task
        assertTrue(runCatching { manager.createMobileBuildRecoveryTab(recovery) }.exceptionOrNull() is IllegalStateException)
        assertSame(failed, runCatching { manager.ensureInitialTab() }.exceptionOrNull())
        assertTrue(manager.tabs.value.isEmpty())
        closeConstructedSession = ChrootSessionBackend(task)::close
        val id = manager.createMobileBuildRecoveryTab(recovery)
        val tab = requireNotNull(manager.activeTab)
        assertEquals(id, tab.id)
        assertFalse(tab.isBackground)
        assertNull(tab.command)
        assertSame(task, tab.runtimeTask)
        assertEquals(2, captures.size)
        assertTrue(captures.first() !== captures.last())
        assertEquals(RuntimeOwner(RuntimeOwnerKind.TERMINAL, id), captures.first().owner)
        assertEquals(captures.first().owner, captures.last().owner)
        coVerify(exactly = 1) { runtime.startMobileBuildRecoveryPty(captures.last(), recovery, 80, 24) }
        coVerify(exactly = 1) { runtime.startPty(any(), any(), any(), any(), any(), any()) }
        assertTrue(runCatching { manager.createMobileBuildRecoveryTab(recovery) }.exceptionOrNull() is IllegalStateException)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        manager.closeForBackendSwitch(selection) {}
        assertNull(manager.tab(id))
    }

    @Test
    fun rejectedStartWithoutAHandleDoesNotPermanentlyBlockSwitching() = runTest(dispatcher) {
        val selection = localSelection()
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "no-handle")
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } throws LocalRuntimeAuthorizationRequired()
        val failure = runCatching {
            withContext(chrootExecution(owner)) { manager.startOwnedBackgroundCommand("launch", null, false, owner) }
        }.exceptionOrNull()
        assertTrue(failure is LocalRuntimeAuthorizationRequired)
        assertTrue(manager.tabs.value.isEmpty())
        var commits = 0
        manager.closeForBackendSwitch(selection, {}) { commits++ }
        assertEquals(1, commits)
    }

    @Test
    fun missingFrozenExecutionBlocksBeforeAnyTabIsClosed() = runTest(dispatcher) {
        val selection = localSelection()
        val task = TestTerminalRuntimeProcess()
        val tab = addTab("term-known", "local-profile", RuntimeOwner(RuntimeOwnerKind.TERMINAL, "term-known"), false, task)
        val unknown = addTab("term-unknown", null, RuntimeOwner(RuntimeOwnerKind.TERMINAL, "term-unknown"), false)
        var commits = 0
        val failure = runCatching { manager.closeForBackendSwitch(selection, {}) { commits++ } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, commits)
        assertEquals(0, task.stops)
        assertSame(tab, manager.tab(tab.id))
        assertSame(unknown, manager.tab(unknown.id))
    }

    @Test
    fun unresolvedStartTimesOutWithoutPublishingAndDoesNotLeakTheGate() = runTest(dispatcher) {
        val selection = localSelection()
        val release = CompletableDeferred<Unit>()
        coEvery { factory.freeze(any(), any(), any()) } coAnswers {
            release.await()
            throw CancellationException("start withdrawn before allocation")
        }
        val start = async { runCatching { manager.createInteractiveTab() } }
        dispatcher.scheduler.runCurrent()
        var commits = 0
        val failure = runCatching { manager.closeForBackendSwitch(selection, {}) { commits++ } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(start.isCompleted)
        assertEquals(0, commits)
        release.complete(Unit)
        assertTrue(start.await().exceptionOrNull() is CancellationException)
        manager.closeForBackendSwitch(selection, {}) { commits++ }
        assertEquals(1, commits)
    }

    private fun localSelection(): ExecutionBackendRegistry.Selection {
        val backend = NativeExecutionBackend(
            ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID,
            WorkspaceRef.nativeLocal("local-profile", "/").backendInstanceId,
            "Local", BackendCapabilities(terminal = true, isRemoteEnvironment = false), mockk(), mockk(), manager
        )
        registry.publish(backend, Any()) {}
        registry.setActiveBackend(backend.id)
        return registry.captureSelection()
    }

    private fun chrootExecution(owner: RuntimeOwner, check: () -> Unit = {}): WorkspaceExecutionContext {
        val profile = ContainerProfile.BUILTIN_ALPINE.copy(
            id = "local-profile", localRuntime = LocalContainerRuntime.CHROOT,
            chrootInstance = ChrootInstance("c".repeat(24), 1, 2, 1)
        )
        val capture = LocalRuntimeCapture(owner, profile.id, 1, requireNotNull(profile.chrootInstance),
            "/fixture/workspace", "/root", "fixture-digest", Any(), check)
        return WorkspaceExecutionContext(
            ExecutionMode.LOCAL_PROOT, "fixture", mockk(), null, null,
            runtimeOwner = owner, localRuntimeCapture = capture,
            profileSnapshot = ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), 1, 1, Any()),
            workspaceRef = WorkspaceRef.nativeLocal(profile.id, "/"), checkSource = check
        )
    }

    private fun addTab(
        id: String,
        profileId: String?,
        owner: RuntimeOwner,
        isBackground: Boolean,
        task: TestTerminalRuntimeProcess? = TestTerminalRuntimeProcess(),
        ioWorkersInitiallyStopped: Boolean = true
    ): TerminalTab {
        val session = mockk<TerminalSession>(relaxed = true)
        var running = true
        val backend = task?.let(::ChrootSessionBackend)
        every { session.isRunning } answers { running }
        every { session.finishIfRunning() } answers {
            running = false
            backend?.close()
        }
        every { session.awaitIoThreads(any()) } returns ioWorkersInitiallyStopped
        val execution = profileId?.let {
            WorkspaceExecutionContext(
                ExecutionMode.LOCAL_PROOT, "fixture:$it", mockk(), null, null,
                runtimeOwner = owner, workspaceRef = WorkspaceRef.nativeLocal(it, "/")
            ) {}
        }
        val tab = TerminalTab(
            id = id,
            title = id,
            session = session,
            isBackground = isBackground,
            command = if (isBackground) "fixture" else null,
            sourceSessionId = owner.scopeId.takeIf { owner.kind == RuntimeOwnerKind.AGENT },
            runState = RunState.Running,
            runtimeOwner = owner,
            runtimeTask = task,
            capturedExecution = execution
        )
        manager.javaClass.getDeclaredMethod("addTab", TerminalTab::class.java)
            .apply { isAccessible = true }.invoke(manager, tab)
        return tab
    }
}
