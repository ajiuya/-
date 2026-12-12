package com.aicode.feature.terminal.domain

import android.content.ContextWrapper
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.RemoteAgentConfigProfile
import com.aicode.feature.workspace.domain.RemoteSftpFileAccess
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.termux.terminal.TerminalSession
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalSshBackendSwitchTest {
    private val registry = ExecutionBackendRegistry()
    private val connection = mockk<RemoteSshConnection>()
    private val workspace = mockk<WorkspaceRepository>()
    private val mode = ExecutionModeHolder()
    private val identity = RemoteConnectionIdentity(mockk(), "/home/fixture")
    @Volatile private var current = identity
    private val session = mockk<Session>(relaxed = true)
    private val shell = mockk<Session.Shell>(relaxed = true)
    private val workersStopped = AtomicBoolean(true)
    private val manager = RemoteTerminalSessionManager(connection, mode, workspace, object : ContextWrapper(null) {}, registry)
    private lateinit var source: ExecutionBackendRegistry.Selection
    private var commits = 0

    @Before fun prepare() {
        Dispatchers.setMain(StandardTestDispatcher())
        mode.setMode(ExecutionMode.REMOTE_SSH)
        mockkObject(FileLogger, TaskKeepaliveController, KeepaliveNotificationState)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.w(any(), any(), any()) } just Runs
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        every { KeepaliveNotificationState.updateTerminals(any(), any()) } just Runs
        mockkConstructor(TerminalSession::class)
        every { anyConstructed<TerminalSession>().updateSize(any(), any()) } just Runs
        every { anyConstructed<TerminalSession>().write(any<String>()) } just Runs
        every { anyConstructed<TerminalSession>().setRawOutputListener(any()) } just Runs
        every { anyConstructed<TerminalSession>().setRawOutputListener(null) } just Runs
        every { anyConstructed<TerminalSession>().finishIfRunning() } just Runs
        every { anyConstructed<TerminalSession>().isRunning } returns false
        every { anyConstructed<TerminalSession>().awaitIoThreads(any()) } answers {
            firstArg<Long>() > 0 && workersStopped.get()
        }
        every { workspace.currentPath() } returns "/"
        every { connection.isConnected() } returns true
        every { connection.captureIdentity() } answers { current }
        every { connection.checkIdentity(any()) } answers {
            if (firstArg<RemoteConnectionIdentity>() !== current) throw CancellationException("SSH identity changed")
        }
        every { connection.gitCredentialEnvironmentPrefix(any()) } returns ""
        every { identity.owner.startSession() } returns session
        every { session.startShell() } returns shell
        source = publishSsh()
    }

    @After fun tearDown() {
        val scope = manager.javaClass.getDeclaredField("monitorScope").apply { isAccessible = true }
            .get(manager) as CoroutineScope
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        Dispatchers.resetMain()
        unmockkConstructor(TerminalSession::class)
        unmockkObject(FileLogger, TaskKeepaliveController, KeepaliveNotificationState)
    }

    private fun publishSsh(): ExecutionBackendRegistry.Selection {
        val backend = NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID,
            WorkspaceRef.nativeSsh("fixture", 22, "user", "/").backendInstanceId, "SSH",
            BackendCapabilities(terminal = true), mockk(), mockk(), manager)
        registry.publish(backend, Any()) {}
        check(registry.setActiveBackend(backend.id))
        return registry.captureSelection()
    }

    private suspend fun switch() = manager.closeForBackendSwitch(source, {}) { commits++ }

    private suspend fun assertBlocked() {
        assertTrue(runCatching { switch() }.isFailure)
        assertEquals(0, commits)
    }

    @Test fun failedCommitReopensTheGateWithoutReusingTheOldTab() = runBlocking {
        val id = manager.createInteractiveTab()
        val failure = runCatching {
            manager.closeForBackendSwitch(source, {}) { throw CancellationException("commit rejected") }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertNull(manager.tab(id))
        val replacement = mockk<Session.Shell>(relaxed = true)
        every { session.startShell() } returns replacement
        assertTrue(manager.createInteractiveTab() != id)
        verify(exactly = 0) { replacement.close() }
    }

    @Test fun activeAndPluginTabsWaitForTheirOwnChannelsAndThreeWorkers() = runBlocking {
        val pluginShell = mockk<Session.Shell>(relaxed = true)
        every { session.startShell() } returnsMany listOf(shell, pluginShell)
        manager.createInteractiveTab()
        val execution = WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, "fixture", mockk(), null,
            RemoteSftpFileAccess.ExecutionSource(identity, "/", RemoteAgentConfigProfile("fixture", 0))) {}
        withContext(execution) { manager.startPluginCommand("fixture", null, TerminalResourceOwner("owner", "resource")) {} }
        manager.closeForBackendSwitch(source, {}) {
            verify(exactly = 2) { anyConstructed<TerminalSession>().awaitIoThreads(any()) }
            verify(exactly = 1) { shell.join(any<Long>(), any<TimeUnit>()) }
            verify(exactly = 1) { pluginShell.join(any<Long>(), any<TimeUnit>()) }
            commits++
        }
        assertTrue(manager.tabs.value.isEmpty())
        assertNull(manager.activeTabId.value)
        assertEquals(1, commits)
        verify(exactly = 1) { shell.close() }
        verify(exactly = 1) { pluginShell.close() }
        verify(exactly = 0) { identity.owner.disconnect(); identity.owner.close() }
    }

    @Test fun republishedGenerationLeavesASeparatePriorTransportUntouched() = runBlocking {
        val old = manager.tab(manager.createInteractiveTab())!!
        val newShell = mockk<Session.Shell>(relaxed = true)
        current = RemoteConnectionIdentity(identity.owner, identity.home)
        source = publishSsh()
        every { session.startShell() } returns newShell
        val id = manager.createInteractiveTab()
        manager.closeForBackendSwitch(source) {}
        assertNull(manager.tab(id))
        assertSame(old, manager.tab(old.id))
        verify(exactly = 0) { shell.close() }
        verify(exactly = 1) { newShell.close() }
    }

    @Test fun changedIdentityEvenWithMatchingUuidCannotAuthorizeTheOldShell() = runBlocking {
        manager.createInteractiveTab()
        current = RemoteConnectionIdentity(identity.owner, identity.home, identity.generation)
        assertBlocked()
        verify(exactly = 0) { shell.close() }
        assertEquals(1, manager.tabs.value.size)
    }

    @Test fun conflictingCapturedWorkspaceRefBlocksBeforeAnyClose() = runBlocking {
        val capture = WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, "fixture", mockk(), null,
            RemoteSftpFileAccess.ExecutionSource(identity, "/", RemoteAgentConfigProfile("fixture", 0)),
            workspaceRef = WorkspaceRef.nativeSsh("another", 22, "user", "/")) {}
        withContext(capture) { manager.createInteractiveTab() }
        assertBlocked()
        verify(exactly = 0) { shell.close() }
    }

    @Test fun reusedShellFailsBeforeEitherTabCanCloseIt() = runBlocking {
        manager.createInteractiveTab()
        manager.createInteractiveTab()
        assertBlocked()
        verify(exactly = 0) { shell.close() }
    }

    @Test fun untrackedSameIdNeverUsesIdAsAuthority() = runBlocking {
        val first = manager.createInteractiveTab()
        val foreign = TerminalTab(first, "other", mockk(relaxed = true), false, null,
            runState = RunState.Running, sourceMode = ExecutionMode.REMOTE_SSH.name,
            channelGeneration = identity.generation.toString())
        manager.javaClass.getDeclaredMethod("addTab", TerminalTab::class.java)
            .apply { isAccessible = true }.invoke(manager, foreign)
        assertBlocked()
        verify(exactly = 0) { shell.close(); foreign.session.finishIfRunning() }
    }

    @Test fun removedTabIsStillTrackedUntilWorkersStopAndRetryDoesNotCloseTwice() = runBlocking {
        val tab = manager.tab(manager.createInteractiveTab())!!
        workersStopped.set(false)
        assertTrue(manager.closeTab(tab.id))
        assertBlocked()
        assertEquals("PENDING", manager.listAllOwnedTabs(tab.runtimeOwner).single().cleanupStatus)
        workersStopped.set(true)
        switch()
        assertTrue(manager.listAllOwnedTabs(tab.runtimeOwner).isEmpty())
        verify(exactly = 1) { shell.close() }
        assertEquals(1, commits)
    }

    @Test fun partiallyStartedSessionWithUnconfirmedWorkersBlocksUntilRecovered() = runBlocking {
        every { connection.gitCredentialEnvironmentPrefix(identity) } throws IOException("startup failed")
        workersStopped.set(false)
        val failure = runCatching { manager.createInteractiveTab() }.exceptionOrNull()
        assertTrue(failure is IOException && failure.suppressed.isNotEmpty())
        assertTrue(manager.tabs.value.isEmpty())
        assertBlocked()
        workersStopped.set(true)
        switch()
        verify(exactly = 1) { shell.close() }
        assertEquals(1, commits)
    }

    @Test fun setupChannelCloseFailureSurvivesFailedStartWithoutPublishedTab() = runBlocking {
        every { session.allocateDefaultPTY() } throws IOException("setup failed")
        every { session.close() } throws IOException("close failed")
        assertTrue(runCatching { manager.createInteractiveTab() }.exceptionOrNull() is IOException)
        assertBlocked()
        verify(exactly = 1) { session.close() }
        verify(exactly = 0) { session.startShell() }
    }

    @Test fun closeRequestWithoutChannelAcknowledgementCannotCommit() = runBlocking {
        manager.createInteractiveTab()
        every { shell.join(any<Long>(), any<TimeUnit>()) } throws IOException("unconfirmed")
        assertBlocked()
        assertBlocked()
        verify(exactly = 1) { shell.close() }
    }

    @Test fun closeCannotCommitIfChannelStillOpen() = runBlocking {
        manager.createInteractiveTab()
        every { shell.isOpen } returns true
        assertBlocked()
        verify(exactly = 0) { anyConstructed<TerminalSession>().awaitIoThreads(any()) }
    }

    @Test fun sessionStillRunningAfterJoinDoesNotCommit() = runBlocking {
        manager.createInteractiveTab()
        every { anyConstructed<TerminalSession>().isRunning } returns true
        assertBlocked()
        verify(exactly = 1) { anyConstructed<TerminalSession>().awaitIoThreads(any()) }
    }

    @Test fun sameIdentityUnderAReplacementPublicationDoesNotAdoptThePreviousTabs() = runBlocking {
        manager.createInteractiveTab()
        val old = source
        val replacement = publishSsh()
        assertBlocked()
        source = replacement
        assertBlocked()
        assertTrue(old.publication !== replacement.publication)
        verify(exactly = 0) { shell.close() }
    }

    @Test fun reconnectDuringChannelWaitDoesNotCommitOrTouchReplacementTransport() = runBlocking {
        manager.createInteractiveTab()
        val replacement = RemoteConnectionIdentity(mockk(), identity.home)
        every { shell.join(any<Long>(), any<TimeUnit>()) } answers { current = replacement }
        assertBlocked()
        verify(exactly = 0) { replacement.owner.close(); replacement.owner.startSession() }
    }

    @Test fun cancellationCannotCommitWhileWorkersAreBeingJoined() = runBlocking {
        manager.createInteractiveTab()
        val waiting = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        every { anyConstructed<TerminalSession>().awaitIoThreads(any()) } answers {
            waiting.complete(Unit)
            release.await(5, TimeUnit.SECONDS)
        }
        val switching = launch { switch() }
        try {
            withTimeout(5_000) { waiting.await() }
            switching.cancel()
            assertEquals(0, commits)
        } finally {
            release.countDown()
            switching.join()
        }
        assertTrue(switching.isCancelled)
        assertEquals(0, commits)
    }

    @Test fun switchDrainsAcceptedStartAndQueuedUiCannotReopenAfterCommit() = runBlocking {
        val target = NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID,
            WorkspaceRef.nativeLocal("local", "/").backendInstanceId, "Local",
            BackendCapabilities(isRemoteEnvironment = false), mockk(), mockk(), null)
        val targetPublication = registry.publish(target, Any()) {}
        val request = registry.captureSwitch(targetPublication, source)
        val opening = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        every { session.startShell() } answers {
            opening.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            shell
        }
        val start = async { manager.createInteractiveTab() }
        try {
            withTimeout(5_000) { opening.await() }
            val switching = async(start = CoroutineStart.UNDISPATCHED) {
                manager.closeForBackendSwitch(request.source, request::checkCurrent) {
                    assertTrue(manager.tabs.value.isEmpty())
                    request.commit()
                    commits++
                }
            }
            val queued = async(start = CoroutineStart.UNDISPATCHED) { runCatching { manager.createInteractiveTab() } }
            assertFalse(switching.isCompleted)
            assertFalse(queued.isCompleted)
            release.countDown()
            start.await()
            switching.await()
            assertTrue(queued.await().isFailure)
            assertEquals(1, commits)
            assertSame(target, registry.activeBackend.value)
            verify(exactly = 1) { session.startShell(); shell.close() }
        } finally {
            release.countDown()
        }
    }
}
