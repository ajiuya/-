package com.aicode.feature.terminal.domain

import android.content.ContextWrapper
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.ProotInvocation
import com.aicode.feature.agent.domain.container.chroot.ChrootCleanupResult
import com.aicode.feature.agent.domain.container.chroot.ChrootLaunchHandle
import com.aicode.feature.agent.domain.container.chroot.ChrootPublicProcess
import com.aicode.feature.agent.domain.container.chroot.ChrootTaskResult
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeProcess
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeStopReason
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeTaskResult
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.terminal.data.repository.TerminalTaskHistoryRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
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
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalChrootSessionManagerTest {
    private val dispatcher = StandardTestDispatcher()
    private val context = object : ContextWrapper(null) {
        override fun getFilesDir(): File = File(".").absoluteFile
    }
    private val engine = mockk<LinuxContainerEngine>()
    private val runtime = mockk<LocalRuntimeCommands>()
    private val factory = mockk<WorkspaceExecutionContextFactory>()
    private val history = mockk<TerminalTaskHistoryRepository>()
    private val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "origin-session")
    private val other = RuntimeOwner(RuntimeOwnerKind.AGENT, "sibling-session")
    private val profile = ContainerProfile.BUILTIN_ALPINE.copy(
        id = "chroot-fixture", shellPath = "/bin/sh", localRuntime = LocalContainerRuntime.CHROOT,
        chrootInstance = ChrootInstance("a".repeat(24), 1, 2, 1)
    )
    private lateinit var manager: TerminalSessionManager

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(FileLogger, TaskKeepaliveController, KeepaliveNotificationState)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.d(any(), any()) } just Runs
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.acquireForInput(any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        every { KeepaliveNotificationState.updateTerminals(any(), any()) } just Runs
        mockkConstructor(TerminalSession::class)
        every { anyConstructed<TerminalSession>().updateSize(any(), any()) } just Runs
        every { anyConstructed<TerminalSession>().emulator } returns null
        every { anyConstructed<TerminalSession>().pid } returns -2
        every { anyConstructed<TerminalSession>().isRunning } returns true
        every { anyConstructed<TerminalSession>().finishIfRunning() } just Runs
        every { anyConstructed<TerminalSession>().write(any<ByteArray>(), any(), any()) } just Runs
        manager = TerminalSessionManager(context, engine, mockk(), history, runtime, factory)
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
    fun nativeUiReservesTabIdBeforeCaptureAndAuthorizationRetriesKeepTheSameOwner() = runTest(dispatcher) {
        val capturedOwners = mutableListOf<RuntimeOwner>()
        var authorized = false
        coEvery { factory.freeze(any(), any(), any()) } coAnswers {
            val requested = requireNotNull(secondArg<RuntimeOwner?>())
            capturedOwners += requested
            if (!authorized) throw LocalRuntimeAuthorizationRequired()
            execution(requested)
        }
        repeat(2) {
            assertTrue(runCatching { manager.createInteractiveTab() }.exceptionOrNull() is LocalRuntimeAuthorizationRequired)
        }
        assertEquals(listOf(RuntimeOwner(RuntimeOwnerKind.TERMINAL, "term-1"), RuntimeOwner(RuntimeOwnerKind.TERMINAL, "term-1")), capturedOwners)
        coVerify(exactly = 0) { runtime.startPty(any(), any(), any(), any(), any(), any()) }
        authorized = true
        val task = TestTerminalRuntimeProcess()
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returns task
        assertEquals("term-1", manager.createInteractiveTab())
        assertEquals(capturedOwners.first(), manager.tab("term-1")!!.runtimeOwner)
        assertEquals(emptyList<TabInfo>(), manager.listOwnedTabs(owner))
        assertNull(manager.getOwnedTabOutput("term-1", owner))
        assertFalse(manager.sendOwnedInput("term-1", owner, "must-not-write"))
        assertEquals(3, capturedOwners.size)
        coVerify(exactly = 1) {
            runtime.startPty(match { it.owner == capturedOwners.first() },
                listOf("/bin/sh", "/root/.aicode/bin/chroot/aicode", "--first-run", "/bin/sh"), null, emptyMap(), 80, 24)
        }
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
        coVerify(exactly = 0) { engine.ensureInstalled() }
    }

    @Test
    fun longTaskProtectionFollowsOnlyItsInteractiveTabAndPreservesTimedInput() = runTest(dispatcher) {
        val first = TestTerminalRuntimeProcess()
        val second = TestTerminalRuntimeProcess()
        coEvery { factory.freeze(any(), any(), any()) } coAnswers { execution(secondArg()) }
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returnsMany listOf(first, second)
        val a = requireNotNull(manager.tab(manager.createInteractiveTab()))
        assertEquals(false, a.longTaskProtection)
        manager.setLongTaskProtection(a, true)
        manager.setLongTaskProtection(a, true)
        a.onUserInput()
        verify(exactly = 1) { TaskKeepaliveController.acquire(context, "local:term-1", true, true) }
        verify(exactly = 1) { TaskKeepaliveController.acquireForInput(context, "local:term-1:input") }
        val b = requireNotNull(manager.tab(manager.createInteractiveTab()))
        manager.setLongTaskProtection(a, false)
        assertEquals(true, a.longTaskProtection)
        assertEquals(false, b.longTaskProtection)
        manager.setLongTaskProtection(b, true)
        manager.setLongTaskProtection(b, false)
        verify(exactly = 2) { TaskKeepaliveController.acquire(context, "local:term-2", false, false) }
        assertTrue(manager.closeTab(b.id))
        manager.setLongTaskProtection(b, true)
        verify(exactly = 1) { TaskKeepaliveController.acquire(context, "local:term-2", true, true) }
        verify { TaskKeepaliveController.release(context, "local:term-2") }
        verify(exactly = 0) { TaskKeepaliveController.release(context, "local:term-1") }
        assertNull(b.longTaskProtection)
        first.completeTask(LocalRuntimeTaskResult.Unknown)
        first.cleanupState.value = LocalRuntimeCleanup.UNKNOWN
        dispatcher.scheduler.runCurrent()
        assertNull(a.longTaskProtection)
        a.onUserInput()
        verify(exactly = 1) { TaskKeepaliveController.acquireForInput(context, "local:term-1:input") }
        verify { TaskKeepaliveController.release(context, "local:term-1") }
        verify { TaskKeepaliveController.release(context, "local:term-1:input") }
    }

    @Test
    fun revokedAndCompletedTabsCannotAcquireLongTaskProtection() = runTest(dispatcher) {
        var valid = true
        val task = TestTerminalRuntimeProcess()
        coEvery { factory.freeze(any(), any(), any()) } coAnswers {
            execution(secondArg()) { if (!valid) throw CancellationException("revoked") }
        }
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returns task
        val tab = requireNotNull(manager.tab(manager.createInteractiveTab()))
        valid = false
        manager.setLongTaskProtection(tab, true)
        assertEquals(false, tab.longTaskProtection)
        valid = true
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        manager.setLongTaskProtection(tab, true)
        tab.onUserInput()
        verify(exactly = 0) { TaskKeepaliveController.acquireForInput(context, "local:term-1:input") }
        verify(exactly = 0) { TaskKeepaliveController.acquire(context, "local:term-1", true, true) }
        val aiTab = addRuntimeTab("term-2", TestTerminalRuntimeProcess())
        manager.activate(aiTab.id)
        manager.setLongTaskProtection(aiTab, true)
        assertNull(aiTab.longTaskProtection)
    }

    @Test
    fun aiOwnerIsFrozenAtCreationAndDifferentOrNativeOwnersCannotReadWriteResizeSignalOrClose() = runTest(dispatcher) {
        val tab = addRuntimeTab("term-1", TestTerminalRuntimeProcess())
        assertEquals(owner, tab.runtimeOwner)
        assertEquals(listOf("term-1"), manager.listOwnedTabs(owner).map { it.id })
        assertTrue(manager.listOwnedTabs(other).isEmpty())
        for (caller in listOf(other, RuntimeOwner(RuntimeOwnerKind.TERMINAL, "term-1"))) {
            assertNull(manager.getOwnedTabOutput(tab.id, caller))
            assertFalse(manager.sendOwnedInput(tab.id, caller, "private"))
            assertFalse(manager.writeOwnedText(tab.id, caller, "private"))
            assertFalse(manager.writeOwnedBytes(tab.id, caller, 3))
            assertFalse(manager.resizeOwnedTab(tab.id, caller, 100, 30))
            assertFalse(manager.signalOwnedTab(tab.id, caller, 2))
            assertNull(manager.closeOwnedTab(tab.id, caller))
        }
        assertEquals("", manager.getOwnedTabOutput(tab.id, owner))
        withContext(requireNotNull(tab.capturedExecution)) {
            assertTrue(manager.sendOwnedInput(tab.id, owner, "owned", false))
        }
        assertTrue(manager.resizeOwnedTab(tab.id, owner, 100, 30))
        assertTrue(manager.signalOwnedTab(tab.id, owner, 2))
        verify(exactly = 1) { tab.session.write(any<ByteArray>(), any(), any()) }
        verify(exactly = 1) { tab.session.updateSize(100, 30) }
        assertEquals(listOf(2), (tab.runtimeTask as TestTerminalRuntimeProcess).signals)
    }

    @Test
    fun chrootBackgroundUsesOnlyTheCapturedOwnerAndRealTaskWithoutScreenMarkersOrProot() = runTest(dispatcher) {
        var sourceChecks = 0
        val execution = execution(owner) { sourceChecks++ }
        val task = TestTerminalRuntimeProcess()
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returns task
        val previous = execution.updateThreadContext(execution)
        val id = try { manager.startOwnedBackgroundCommand("printf actual", "Task", true, owner) }
            finally { execution.restoreThreadContext(execution, previous) }
        assertEquals(owner, manager.tab(id)!!.runtimeOwner)
        val retained = requireNotNull(manager.tab(id)!!.capturedExecution)
        assertNotSame(execution, retained)
        assertSame(execution.localRuntimeCapture, retained.localRuntimeCapture)
        assertSame(execution.runtimeOwner, retained.runtimeOwner)
        assertSame(execution.profileSnapshot, retained.profileSnapshot)
        assertEquals(execution.mode, retained.mode)
        assertEquals(execution.fileCacheIdentity, retained.fileCacheIdentity)
        val beforeCheck = sourceChecks
        retained.checkCurrent()
        assertTrue(sourceChecks > beforeCheck)
        coVerify(exactly = 1) { runtime.startPty(any(), listOf("/bin/sh", "-c", "printf actual"), null, emptyMap(), 80, 24) }
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
        coVerify(exactly = 0) { engine.ensureInstalled() }
        coVerify(exactly = 0) { history.create(any()) }
    }

    @Test
    fun keepAliveUsesAShellLineBoundaryAndNeverInvokesTheFirstRunMenu() = runTest(dispatcher) {
        val scripts = mutableListOf<List<String>>()
        coEvery { runtime.startPty(any(), capture(scripts), any(), any(), any(), any()) } coAnswers { TestTerminalRuntimeProcess() }
        val commands = listOf("printf ok;", "printf ok\n", "printf ok &", "printf ok # comment", "cat <<'EOF'\nok\nEOF")
        for (command in commands) {
            withContext(execution(owner)) { manager.startOwnedBackgroundCommand(command, null, false, owner) }
            val argv = scripts.last()
            assertEquals(listOf("/bin/sh", "-c", "$command\nexec '/bin/sh' -i"), argv)
            val process = ProcessBuilder(argv).redirectErrorStream(true).start()
            process.outputStream.bufferedWriter().use { it.write("printf continued; exit 0\n") }
            assertTrue(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(command, 0, process.exitValue())
            assertTrue(output, "ok" in output && "continued" in output && "EOF" !in output)
        }
        assertEquals(commands.size, scripts.size)
    }

    @Test
    fun customInteractiveShellIsOneArgumentAndBlankPathsResolveToSh() = runTest(dispatcher) {
        for (configured in listOf("/custom dir/it's a shell", "  ")) {
            coEvery { factory.freeze(any(), any(), any()) } coAnswers {
                execution(requireNotNull(secondArg<RuntimeOwner?>()), selected = profile.copy(shellPath = configured))
            }
            coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returns TestTerminalRuntimeProcess()
            manager.createInteractiveTab()
            coVerify(exactly = 1) {
                runtime.startPty(any(), listOf("/bin/sh", "/root/.aicode/bin/chroot/aicode", "--first-run", configured.ifBlank { "/bin/sh" }),
                    null, emptyMap(), 80, 24)
            }
        }
    }

    @Test
    fun screenExitMarkerCannotFinishChrootOrOverrideItsRealTaskExit() = runTest(dispatcher) {
        val task = TestTerminalRuntimeProcess()
        val tab = addRuntimeTab("term-1", task)
        tab.markerExitCode = 0
        manager.javaClass.getDeclaredMethod("monitorBackgroundExit", String::class.java)
            .apply { isAccessible = true }.invoke(manager, tab.id)
        dispatcher.scheduler.runCurrent()
        assertFalse(tab.finish(0))
        assertEquals(RunState.Running, tab.runState)
        task.completeTask(LocalRuntimeTaskResult.Exited(37, null))
        assertTrue(tab.finish(0))
        assertEquals(RunState.Finished(37), tab.runState)
        assertEquals(0, task.stops)
        assertNull(task.cleanupState.value)
        verify(exactly = 0) { tab.session.finishIfRunning() }
    }

    @Test
    fun unknownTaskExitNotifiesOnceWithUnknownMetadataWhileCleanupIsStillPending() = runTest(dispatcher) {
        val task = TestTerminalRuntimeProcess()
        val tab = addRuntimeTab("term-1", task)
        val events = mutableListOf<TabFinishedEvent>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { manager.tabFinishedEvents.collect { events += it } }
        tab.markerExitCode = 0
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        val finish = manager.javaClass.getDeclaredMethod("finishTab", TerminalTab::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        finish.invoke(manager, tab, 0)
        finish.invoke(manager, tab, 137)
        dispatcher.scheduler.runCurrent()
        assertEquals(RunState.Finished(-1, false), tab.runState)
        assertEquals(1, events.size)
        assertFalse(events.single().exitKnown)
        assertEquals("UNKNOWN", manager.listOwnedTabs(owner).single().taskStatus)
        assertEquals("PENDING", manager.listOwnedTabs(owner).single().cleanupStatus)
        assertNull(manager.listOwnedTabs(owner).single().exitCode)
        assertEquals(0, task.stops)
        collector.cancel()
    }

    @Test
    fun closingOneTabWaitsForItsCleanupWithoutRevokingTheSharedOwnerOrStoppingItsSibling() = runTest(dispatcher) {
        val task = TestTerminalRuntimeProcess()
        val sibling = TestTerminalRuntimeProcess()
        val first = addRuntimeTab("term-1", task)
        addRuntimeTab("term-2", sibling)
        val close = async { manager.closeOwnedTab(first.id, owner) }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, task.stops)
        assertEquals(0, sibling.stops)
        assertFalse(close.isCompleted)
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        dispatcher.scheduler.runCurrent()
        assertFalse(close.isCompleted)
        task.cleanupState.value = LocalRuntimeCleanup.UNKNOWN
        assertEquals(TerminalCloseResult(LocalRuntimeCleanup.UNKNOWN), close.await())
        assertEquals(listOf("term-2"), manager.listOwnedTabs(owner).map { it.id })
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun managementOwnershipSurvivesTabRemovalPendingAndUnknownUntilRealVerifiedCleanup() = runTest(dispatcher) {
        val task = TestTerminalRuntimeProcess()
        val tab = addRuntimeTab("term-managed", task)
        assertTrue(manager.closeTab(tab.id))
        assertTrue(manager.listOwnedTabs(owner).isEmpty())
        assertEquals("PENDING", manager.listAllOwnedTabs(owner).single().cleanupStatus)
        assertTrue(manager.listAllOwnedTabs(other).isEmpty())
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        task.cleanupState.value = LocalRuntimeCleanup.UNKNOWN
        dispatcher.scheduler.runCurrent()
        assertEquals("UNKNOWN", manager.listAllOwnedTabs(owner).single().cleanupStatus)
        assertEquals("UNKNOWN", manager.listAllOwnedTabs(owner).single().taskStatus)
        assertEquals(1, task.stops)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        assertTrue(manager.listAllOwnedTabs(owner).isEmpty())
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun cancellationOfCloseCannotPretendTaskExitIsCleanupOrRevokeSiblingLease() = runTest(dispatcher) {
        val task = TestTerminalRuntimeProcess()
        val tab = addRuntimeTab("term-1", task)
        val close = launch { manager.closeOwnedTab(tab.id, owner) }
        dispatcher.scheduler.runCurrent()
        close.cancel()
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        dispatcher.scheduler.runCurrent()
        assertFalse(close.isCompleted)
        assertNull(task.cleanupState.value)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        close.join()
        assertTrue(close.isCancelled)
        assertEquals(1, task.stops)
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun sourceCancellationAfterLaunchStopsOnlyThatLaunchAndWaitsForItsIndependentCleanup() = runTest(dispatcher) {
        var valid = true
        val execution = execution(owner) { if (!valid) throw CancellationException("source changed") }
        val task = TestTerminalRuntimeProcess()
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } coAnswers { valid = false; task }
        val start = async(execution) { manager.startOwnedBackgroundCommand("must-stop", null, true, owner) }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, task.stops)
        assertFalse(start.isCompleted)
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        dispatcher.scheduler.runCurrent()
        assertFalse(start.isCompleted)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        assertTrue(runCatching { start.await() }.exceptionOrNull() is CancellationException)
        assertTrue(manager.listOwnedTabs(owner).isEmpty())
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun callerCancellationAfterRuntimeReturnBeforeTabRegistrationStopsAndWaitsForCleanup() = runTest(dispatcher) {
        lateinit var task: LocalRuntimeProcess
        lateinit var handle: ChrootLaunchHandle
        var stops = 0
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } coAnswers {
            val caller = requireNotNull(currentCoroutineContext()[Job])
            handle = ChrootLaunchHandle("a".repeat(24), "b".repeat(24), {}, {}, { _, _ -> true }, { true }, { stops++ })
            task = ChrootPublicProcess(handle, backgroundScope, caller, terminalHandoffAllowed = true)
            caller.cancel()
            task
        }
        val start = async(execution(owner)) { manager.startOwnedBackgroundCommand("must-stop", null, true, owner) }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, stops)
        assertTrue(manager.tabs.value.isEmpty())
        assertFalse(start.isCompleted)
        handle.completeTask(ChrootTaskResult.Unknown)
        dispatcher.scheduler.runCurrent()
        assertFalse(start.isCompleted)
        assertNull(task.cleanupState.value)
        handle.completeCleanup(ChrootCleanupResult.VERIFIED)
        assertTrue(runCatching { start.await() }.exceptionOrNull() is CancellationException)
        assertTrue(manager.tabs.value.isEmpty())
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun parentCancellationAfterRegisteredHandoffKeepsTabAndExplicitCloseStillStopsIt() = runTest(dispatcher) {
        lateinit var task: LocalRuntimeProcess
        lateinit var handle: ChrootLaunchHandle
        var stops = 0
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } coAnswers {
            handle = ChrootLaunchHandle("a".repeat(24), "b".repeat(24), {}, {}, { _, _ -> true }, { true }, { stops++ })
            task = ChrootPublicProcess(handle, backgroundScope, currentCoroutineContext()[Job], terminalHandoffAllowed = true)
            task
        }
        every { anyConstructed<TerminalSession>().finishIfRunning() } answers {
            task.stop(LocalRuntimeStopReason.TERMINAL_CLOSED)
        }
        var id: String? = null
        var originalExecution: WorkspaceExecutionContext? = null
        val caller = launch {
            val frozen = execution(owner, requireNotNull(currentCoroutineContext()[Job]))
            originalExecution = frozen
            withContext(frozen) {
                id = manager.startOwnedBackgroundCommand("long-lived", null, false, owner)
                awaitCancellation()
            }
        }
        dispatcher.scheduler.runCurrent()
        val registeredId = requireNotNull(id)
        assertSame(task, manager.tab(registeredId)?.runtimeTask)
        caller.cancel()
        caller.join()
        assertEquals(0, stops)
        assertSame(task, manager.tab(registeredId)?.runtimeTask)
        assertTrue(task.isAlive)
        assertTrue(runCatching { requireNotNull(originalExecution).checkCurrent() }.exceptionOrNull() is CancellationException)
        requireNotNull(manager.tab(registeredId)?.capturedExecution).checkCurrent()
        withContext(execution(owner)) { assertTrue(manager.writeOwnedBytes(registeredId, owner, 3)) }
        assertTrue(manager.signalOwnedTab(registeredId, owner, 2))
        assertTrue(manager.closeTab(registeredId))
        assertEquals(1, stops)
        assertNull(manager.tab(registeredId))
        assertNull(task.cleanupState.value)
        handle.completeTask(ChrootTaskResult.Unknown)
        handle.completeCleanup(ChrootCleanupResult.VERIFIED)
        dispatcher.scheduler.runCurrent()
        assertTrue(manager.listAllOwnedTabs(owner).isEmpty())
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun retainedTabAcceptsFreshOwnedInputAfterCallerCancellationButStillRejectsSourceAndRootRevocation() = runTest(dispatcher) {
        var sourceCurrent = true
        var rootCurrent = true
        val task = TestTerminalRuntimeProcess()
        val callerJob = Job()
        val frozen = execution(owner, callerJob,
            runtimeCheck = { if (!rootCurrent) throw CancellationException("Root authority revoked") }
        ) { if (!sourceCurrent) throw CancellationException("source revoked") }
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returns task
        val id = withContext(frozen) { manager.startOwnedBackgroundCommand("long-lived", null, false, owner) }
        callerJob.cancel()
        assertTrue(runCatching { frozen.checkCurrent() }.exceptionOrNull() is CancellationException)
        val retained = requireNotNull(manager.tab(id)?.capturedExecution)
        retained.checkCurrent()
        withContext(execution(owner)) {
            assertTrue(manager.sendOwnedInput(id, owner, "fresh", false))
            sourceCurrent = false
            assertTrue(runCatching { manager.sendOwnedInput(id, owner, "stale-source", false) }.exceptionOrNull() is CancellationException)
            sourceCurrent = true
            rootCurrent = false
            assertTrue(runCatching { manager.writeOwnedBytes(id, owner, 3) }.exceptionOrNull() is CancellationException)
        }
        verify(exactly = 1) { manager.tab(id)!!.session.write(any<ByteArray>(), any(), any()) }
        assertEquals(0, task.stops)
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
    }

    @Test
    fun cancellationDuringTabRegistrationRollsBackPublishedTabAndAwaitsRealCleanup() = runTest(dispatcher) {
        val task = TestTerminalRuntimeProcess()
        var caller: Job? = null
        var sawRegistered = false
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } coAnswers {
            caller = currentCoroutineContext()[Job]
            task
        }
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } answers {
            sawRegistered = manager.tabs.value.singleOrNull()?.runtimeTask === task
            requireNotNull(caller).cancel()
            false
        }
        val start = async(execution(owner)) { manager.startOwnedBackgroundCommand("must-stop", null, false, owner) }
        dispatcher.scheduler.runCurrent()
        assertTrue(sawRegistered)
        assertEquals(1, task.stops)
        assertTrue(manager.tabs.value.isEmpty())
        assertNull(manager.activeTabId.value)
        assertFalse(start.isCompleted)
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        dispatcher.scheduler.runCurrent()
        assertFalse(start.isCompleted)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        assertTrue(runCatching { start.await() }.exceptionOrNull() is CancellationException)
        assertTrue(manager.listAllOwnedTabs(owner).isEmpty())
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun explicitCloseDuringTabRegistrationRejectsHandoffAndCannotReviveTheClosedLaunch() = runTest(dispatcher) {
        lateinit var task: LocalRuntimeProcess
        lateinit var handle: ChrootLaunchHandle
        var stops = 0
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } coAnswers {
            handle = ChrootLaunchHandle("a".repeat(24), "b".repeat(24), {}, {}, { _, _ -> true }, { true }, { stops++ })
            task = ChrootPublicProcess(handle, backgroundScope, currentCoroutineContext()[Job], terminalHandoffAllowed = true)
            task
        }
        every { anyConstructed<TerminalSession>().finishIfRunning() } answers {
            task.stop(LocalRuntimeStopReason.TERMINAL_CLOSED)
        }
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } answers {
            assertTrue(manager.closeTab(manager.tabs.value.single().id))
            false
        }
        val start = async(execution(owner)) { manager.startOwnedBackgroundCommand("must-stop", null, false, owner) }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, stops)
        assertTrue(manager.tabs.value.isEmpty())
        assertFalse(start.isCompleted)
        handle.completeTask(ChrootTaskResult.Unknown)
        dispatcher.scheduler.runCurrent()
        assertFalse(start.isCompleted)
        handle.completeCleanup(ChrootCleanupResult.VERIFIED)
        assertTrue(runCatching { start.await() }.exceptionOrNull() is CancellationException)
        assertTrue(manager.listAllOwnedTabs(owner).isEmpty())
        assertNull(manager.activeTabId.value)
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun sourceRevokedDuringTabRegistrationRejectsHandoffAndRollsBackTheTab() = runTest(dispatcher) {
        var current = true
        val execution = execution(owner) { if (!current) throw CancellationException("source revoked at registration") }
        val task = TestTerminalRuntimeProcess()
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returns task
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } answers { current = false; false }
        val start = async(execution) { manager.startOwnedBackgroundCommand("must-stop", null, false, owner) }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, task.stops)
        assertTrue(manager.tabs.value.isEmpty())
        assertFalse(start.isCompleted)
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        assertTrue(runCatching { start.await() }.exceptionOrNull() is CancellationException)
        assertTrue(manager.listAllOwnedTabs(owner).isEmpty())
        assertNull(manager.activeTabId.value)
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun uninitializedProotPluginStartNeverInstallsStartsAProcessOrPublishesATab() = runTest(dispatcher) {
        val pluginOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "stable-plugin-source")
        val resource = TerminalResourceOwner("fixture.plugin", "resource-1")
        every { engine.requireInitialized() } throws ContainerNotInitializedException()
        val failure = runCatching {
            withContext(prootExecution(pluginOwner)) { manager.startPluginCommand("must-not-run", null, resource) {} }
        }.exceptionOrNull()
        assertTrue(failure is ContainerNotInitializedException)
        assertTrue(manager.tabs.value.isEmpty())
        assertNull(manager.activeTab)
        verify(exactly = 1) { engine.requireInitialized() }
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
        verify(exactly = 0) { engine.defaultShell() }
        coVerify(exactly = 0) { engine.ensureInstalled() }
        coVerify(exactly = 0) { runtime.startPty(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun readyProotPluginSkipsInstallationWhileOpeningAnInteractiveTerminalStillInitializes() = runTest(dispatcher) {
        val pluginOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "stable-plugin-source")
        val resource = TerminalResourceOwner("fixture.plugin", "resource-1")
        every { engine.requireInitialized() } just Runs
        every { engine.defaultShell() } returns "/bin/sh"
        every { engine.buildProotInvocation(any(), any()) } returns ProotInvocation(listOf("/fixture/proot"), emptyMap())
        every { anyConstructed<TerminalSession>().setRawOutputListener(any()) } just Runs
        val pluginTab = withContext(prootExecution(pluginOwner)) { manager.startPluginCommand("printf ready", "Plugin", resource) {} }
        assertEquals(resource.pluginId, manager.tab(pluginTab)?.ownerPluginId)
        assertNull(manager.activeTab)
        coVerify(exactly = 0) { engine.ensureInstalled() }
        verify(exactly = 1) { engine.requireInitialized() }
        coEvery { factory.freeze(any(), any(), any()) } coAnswers { prootExecution(requireNotNull(secondArg<RuntimeOwner?>())) }
        coEvery { engine.ensureInstalled() } returns Unit
        every { engine.isContainerInstalled() } returns true
        val interactive = manager.createInteractiveTab()
        assertEquals(interactive, manager.activeTabId.value)
        assertFalse(requireNotNull(manager.tab(interactive)).isBackground)
        assertEquals(2, manager.tabs.value.size)
        coVerify(exactly = 1) { engine.ensureInstalled() }
        coVerify(exactly = 0) { runtime.startPty(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun interactiveInitializationSourceRevocationIsNotReportedAsMissingRootfs() = runTest(dispatcher) {
        var current = true
        coEvery { factory.freeze(any(), any(), any()) } coAnswers {
            prootExecution(requireNotNull(secondArg<RuntimeOwner?>())) {
                if (!current) throw CancellationException("Interactive source changed")
            }
        }
        coEvery { engine.ensureInstalled() } returns Unit
        every { engine.isContainerInstalled() } answers { current = false; false }
        val failure = runCatching { manager.createInteractiveTab() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(failure is ContainerNotInitializedException)
        assertTrue(manager.tabs.value.isEmpty())
        assertNull(manager.activeTab)
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
        coVerify(exactly = 1) { engine.ensureInstalled() }
    }

    @Test
    fun revokedPluginSourceIsCancelledBeforeCheckingProotInstallation() = runTest(dispatcher) {
        val pluginOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "stable-plugin-source")
        val resource = TerminalResourceOwner("fixture.plugin", "resource-1")
        val frozen = prootExecution(pluginOwner) { throw CancellationException("Plugin source changed") }
        assertTrue(runCatching {
            withContext(frozen) { manager.startPluginCommand("must-not-run", null, resource) {} }
        }.exceptionOrNull() is CancellationException)
        verify(exactly = 0) { engine.requireInitialized() }
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
        coVerify(exactly = 0) { engine.ensureInstalled() }
        assertTrue(manager.tabs.value.isEmpty())
    }

    @Test
    fun unavailableChrootPluginUsesRuntimeFailureWithoutCheckingOrInitializingProot() = runTest(dispatcher) {
        val pluginOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "stable-plugin-source")
        val resource = TerminalResourceOwner("fixture.plugin", "resource-1")
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } throws LocalRuntimeAuthorizationRequired()
        val failure = runCatching {
            withContext(execution(pluginOwner)) { manager.startPluginCommand("must-not-run", null, resource) {} }
        }.exceptionOrNull()
        assertTrue(failure is LocalRuntimeAuthorizationRequired)
        assertFalse(failure is ContainerNotInitializedException)
        verify(exactly = 0) { engine.requireInitialized() }
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
        coVerify(exactly = 0) { engine.ensureInstalled() }
        assertTrue(manager.tabs.value.isEmpty())
    }

    private fun prootExecution(owner: RuntimeOwner, check: () -> Unit = {}) = WorkspaceExecutionContext(
        ExecutionMode.LOCAL_PROOT, "fixture", mockk(), WorkspacePathMapper.ExecutionMapping(
            ContainerProfile.BUILTIN_ALPINE, File("/fixture/workspace"), File("/fixture/rootfs"), File("/fixture/global"), "/root"
        ), null, runtimeOwner = owner, checkSource = check
    )

    @Test
    fun pluginChrootStartUsesFrozenPluginOwnerRawOutputAndRealTaskInsteadOfProotOrMarkers() = runTest(dispatcher) {
        val pluginOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "stable-plugin-source")
        val resource = TerminalResourceOwner("fixture.plugin", "random-resource-not-the-lease-owner")
        val task = TestTerminalRuntimeProcess()
        val output = mutableListOf<ByteArray>()
        var listener: TerminalSession.RawOutputListener? = null
        every { anyConstructed<TerminalSession>().setRawOutputListener(any()) } answers {
            listener = firstArg<TerminalSession.RawOutputListener?>()
        }
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returns task
        val id = withContext(execution(pluginOwner)) {
            manager.startPluginCommand("printf plugin", "Plugin", resource) { output += it }
        }
        val tab = requireNotNull(manager.tab(id))
        assertEquals(pluginOwner, tab.runtimeOwner)
        assertEquals(resource.pluginId, tab.ownerPluginId)
        assertEquals(resource.resourceId, tab.ownerResourceId)
        assertNull(manager.activeTab)
        val bytes = "raw plugin output".toByteArray()
        requireNotNull(listener).onOutput(tab.session, bytes, bytes.size)
        assertEquals("raw plugin output", output.single().toString(Charsets.UTF_8))
        coVerify(exactly = 1) { runtime.startPty(match { it.owner == pluginOwner }, listOf("/bin/sh", "-c", "printf plugin"), null, emptyMap(), 80, 24) }
        assertTrue(manager.listOwnedTabs(owner).isEmpty())
        assertTrue(manager.listOwnedTabs(pluginOwner).isEmpty())
        assertFalse(manager.sendOwnedInput(id, owner, "must-not-send"))
        assertTrue(manager.writePluginInput(id, resource, "owned input", false))
        assertTrue(manager.interruptPluginTab(id, resource))
        verify(exactly = 2) { tab.session.write(any<ByteArray>(), any(), any()) }
        tab.markerExitCode = 0
        assertFalse(tab.finish(0))
        assertEquals("RUNNING", manager.pluginTabStatus(id, resource)?.taskStatus)
        task.completeTask(LocalRuntimeTaskResult.Exited(23, null))
        assertTrue(tab.finish(0))
        assertEquals(RunState.Finished(23), tab.runState)
        val status = requireNotNull(manager.pluginTabStatus(id, resource))
        assertEquals(23, status.exitCode)
        assertTrue(status.exitKnown)
        assertEquals("EXITED", status.taskStatus)
        assertEquals("PENDING", status.cleanupStatus)
        assertFalse(manager.writePluginInput(id, resource, "after exit", true))
        assertFalse(manager.interruptPluginTab(id, resource))
        assertEquals(0, task.stops)
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
        coVerify(exactly = 0) { engine.ensureInstalled() }
    }

    @Test
    fun pluginAndAiEntryPointsRejectEachOthersFrozenExecutionOwnersBeforeLaunching() = runTest(dispatcher) {
        val resource = TerminalResourceOwner("fixture.plugin", "resource-1")
        val pluginOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "stable-plugin-source")
        for (execution in listOf(execution(owner), WorkspaceExecutionContext(
            ExecutionMode.LOCAL_PROOT, "fixture", mockk(), null, null
        ) {})) {
            assertTrue(runCatching {
                withContext(execution) { manager.startPluginCommand("must-not-run", null, resource) {} }
            }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching {
            withContext(execution(pluginOwner)) { manager.startOwnedBackgroundCommand("must-not-run", null, false, owner) }
        }.exceptionOrNull() is IllegalArgumentException)
        coVerify(exactly = 0) { runtime.startPty(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { engine.ensureInstalled() }
        assertTrue(manager.tabs.value.isEmpty())
    }

    @Test
    fun pluginResourcesSharingAStableOwnerCloseOnlyTheirOwnLaunchAndUnknownIsNotClean() = runTest(dispatcher) {
        val pluginOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "stable-plugin-source")
        val firstOwner = TerminalResourceOwner("fixture.plugin", "resource-1")
        val secondOwner = TerminalResourceOwner("fixture.plugin", "resource-2")
        val firstTask = TestTerminalRuntimeProcess()
        val secondTask = TestTerminalRuntimeProcess()
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returnsMany listOf(firstTask, secondTask)
        val execution = execution(pluginOwner)
        val first = withContext(execution) { manager.startPluginCommand("first", null, firstOwner) {} }
        val second = withContext(execution) { manager.startPluginCommand("second", null, secondOwner) {} }
        assertNull(manager.pluginTabStatus(first, secondOwner))
        assertFalse(manager.writePluginInput(first, secondOwner, "private", true))
        assertFalse(manager.interruptPluginTab(first, secondOwner))
        assertFalse(manager.closePluginTab(first, secondOwner))
        val close = async { manager.closePluginTab(first, firstOwner) }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, firstTask.stops)
        assertEquals(0, secondTask.stops)
        firstTask.completeTask(LocalRuntimeTaskResult.Unknown)
        dispatcher.scheduler.runCurrent()
        assertFalse(close.isCompleted)
        val status = requireNotNull(manager.pluginTabStatus(first, firstOwner))
        assertFalse(status.exitKnown)
        assertNull(status.exitCode)
        assertEquals("UNKNOWN", status.taskStatus)
        assertEquals("PENDING", status.cleanupStatus)
        firstTask.cleanupState.value = LocalRuntimeCleanup.UNKNOWN
        assertFalse(close.await())
        assertNull(manager.tab(first))
        assertEquals(second, manager.tabs.value.single().id)
        secondTask.completeTask(LocalRuntimeTaskResult.Exited(0, null))
        secondTask.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        assertTrue(manager.closePluginTab(second, secondOwner))
        verify(exactly = 0) { runtime.revokeOwner(any()) }
        assertEquals(0, secondTask.stops)
    }

    @Test
    fun pluginCleanupWaitIsBoundedAndTimeoutDoesNotClaimVerifiedCleanup() = runTest(dispatcher) {
        val pluginOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "stable-plugin-source")
        val resource = TerminalResourceOwner("fixture.plugin", "resource-1")
        val task = TestTerminalRuntimeProcess()
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } returns task
        val id = withContext(execution(pluginOwner)) { manager.startPluginCommand("task", null, resource) {} }
        val close = async { manager.closePluginTab(id, resource) }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, task.stops)
        assertFalse(close.isCompleted)
        dispatcher.scheduler.advanceTimeBy(6_000L)
        dispatcher.scheduler.runCurrent()
        assertFalse(close.await())
        assertNull(task.cleanupState.value)
        assertNull(manager.tab(id))
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    @Test
    fun pluginSourceRevocationDuringLaunchStopsItsTaskAndAwaitsCleanupWithoutProotFallback() = runTest(dispatcher) {
        var valid = true
        val pluginOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "stable-plugin-source")
        val execution = execution(pluginOwner) { if (!valid) throw CancellationException("plugin source revoked") }
        val resource = TerminalResourceOwner("fixture.plugin", "resource-1")
        val task = TestTerminalRuntimeProcess()
        coEvery { runtime.startPty(any(), any(), any(), any(), any(), any()) } coAnswers { valid = false; task }
        val start = async(execution) { manager.startPluginCommand("must-stop", null, resource) {} }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, task.stops)
        assertFalse(start.isCompleted)
        task.completeTask(LocalRuntimeTaskResult.Unknown)
        dispatcher.scheduler.runCurrent()
        assertFalse(start.isCompleted)
        task.cleanupState.value = LocalRuntimeCleanup.VERIFIED
        assertTrue(runCatching { start.await() }.exceptionOrNull() is CancellationException)
        assertTrue(manager.tabs.value.isEmpty())
        coVerify(exactly = 0) { engine.ensureInstalled() }
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
        verify(exactly = 0) { runtime.revokeOwner(any()) }
    }

    private fun execution(
        owner: RuntimeOwner,
        cancellationJob: Job? = null,
        runtimeCheck: () -> Unit = {},
        selected: ContainerProfile = profile,
        check: () -> Unit = {}
    ): WorkspaceExecutionContext {
        val capture = LocalRuntimeCapture(owner, profile.id, 1, requireNotNull(profile.chrootInstance),
            "/data/user/0/com.moli/files/projects/fixture", "/root", "fixture-digest", Any()) { check(); runtimeCheck() }
        val snapshot = ContainerProfileSnapshot(selected.id, selected.id, listOf(selected), 1, 1, Any())
        return WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "fixture", mockk(), null, null,
            runtimeOwner = owner, localRuntimeCapture = capture, profileSnapshot = snapshot,
            cancellationJob = cancellationJob, checkSource = check)
    }

    private fun addRuntimeTab(id: String, task: TestTerminalRuntimeProcess): TerminalTab {
        val backend = ChrootSessionBackend(task)
        val session = mockk<TerminalSession>(relaxed = true)
        every { session.emulator } returns null
        every { session.finishIfRunning() } answers { backend.close() }
        val tab = TerminalTab(id, id, session, true, "task", true, owner.scopeId,
            runState = RunState.Running, runtimeOwner = owner, runtimeTask = task, capturedExecution = execution(owner))
        manager.javaClass.getDeclaredMethod("addTab", TerminalTab::class.java)
            .apply { isAccessible = true }.invoke(manager, tab)
        return tab
    }
}
