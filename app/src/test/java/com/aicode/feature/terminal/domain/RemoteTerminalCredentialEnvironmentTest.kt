package com.aicode.feature.terminal.domain

import android.content.ContextWrapper
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.RemoteAgentConfigProfile
import com.aicode.feature.workspace.domain.RemoteSftpFileAccess
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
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
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteTerminalCredentialEnvironmentTest {
    private val dispatcher = StandardTestDispatcher()
    private val connection = mockk<RemoteSshConnection>()
    private val workspace = mockk<WorkspaceRepository>()
    private val modes = ExecutionModeHolder()
    private val identity = RemoteConnectionIdentity(mockk(), "/home/fixture")
    private var currentIdentity = identity
    private val session = mockk<Session>(relaxed = true)
    private val shell = mockk<Session.Shell>(relaxed = true)
    private val writes = mutableListOf<String>()
    private var prefix = "export FIXTURE_CREDENTIAL_CONFIG=1; "
    private lateinit var manager: RemoteTerminalSessionManager

    @Before fun prepare() {
        Dispatchers.setMain(dispatcher)
        modes.setMode(ExecutionMode.REMOTE_SSH)
        mockkObject(FileLogger, TaskKeepaliveController, KeepaliveNotificationState)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.d(any(), any()) } just Runs
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.acquireForInput(any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        every { KeepaliveNotificationState.updateTerminals(any(), any()) } just Runs
        mockkConstructor(TerminalSession::class)
        every { anyConstructed<TerminalSession>().updateSize(any(), any()) } just Runs
        every { anyConstructed<TerminalSession>().write(any<String>()) } answers { writes += firstArg<String>() }
        every { anyConstructed<TerminalSession>().emulator } returns null
        every { anyConstructed<TerminalSession>().pid } returns -2
        every { anyConstructed<TerminalSession>().isRunning } returns true
        every { anyConstructed<TerminalSession>().finishIfRunning() } just Runs
        every { workspace.currentPath() } returns "/work/fixture"
        every { connection.isConnected() } returns true
        every { connection.captureIdentity() } answers { currentIdentity }
        every { connection.checkIdentity(any()) } answers {
            if (firstArg<RemoteConnectionIdentity>() !== currentIdentity) throw CancellationException("Changed connection")
        }
        every { connection.gitCredentialEnvironmentPrefix(any()) } answers {
            assertTrue(firstArg<RemoteConnectionIdentity>() === identity)
            prefix
        }
        every { identity.owner.startSession() } returns session
        every { session.startShell() } returns shell
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = File(".").absoluteFile
        }
        manager = RemoteTerminalSessionManager(connection, modes, workspace, context)
    }

    @After fun release() {
        val scope = manager.javaClass.getDeclaredField("monitorScope").apply { isAccessible = true }
        val monitor = (scope.get(manager) as CoroutineScope).coroutineContext.job
        monitor.cancel()
        dispatcher.scheduler.runCurrent()
        // A channel close can still be finishing on IO after its tab disappeared.
        runBlocking { withTimeout(10_000) { monitor.join() } }
        Dispatchers.resetMain()
        unmockkConstructor(TerminalSession::class)
        unmockkObject(FileLogger, TaskKeepaliveController, KeepaliveNotificationState)
    }

    @Test fun interactiveShellWritesSharedPrefixBeforeChangingDirectory() = runTest(dispatcher) {
        val id = manager.createInteractiveTab()
        assertEquals(listOf(prefix + "\n", "cd ~/workspace 2>/dev/null || cd '/work/fixture' 2>/dev/null\n"), writes)
        assertEquals(id, manager.activeTabId.value)
        verify(exactly = 1) { connection.gitCredentialEnvironmentPrefix(identity) }
    }

    @Test fun disabledInjectionLeavesNewShellEnvironmentUntouched() = runTest(dispatcher) {
        prefix = ""
        manager.createInteractiveTab()
        assertEquals(listOf("cd ~/workspace 2>/dev/null || cd '/work/fixture' 2>/dev/null\n"), writes)
        assertTrue(writes.none { it.contains("GIT_CONFIG") || it.startsWith("export") })
    }

    @Test fun existingShellIsNotReinjectedWhenScopeChangesOrInitialTabIsEnsured() = runTest(dispatcher) {
        manager.createInteractiveTab()
        val originalWrites = writes.toList()
        prefix = "export FIXTURE_CREDENTIAL_CONFIG=2; "
        manager.ensureInitialTab()
        assertEquals(originalWrites, writes)
        manager.createInteractiveTab()
        assertEquals(originalWrites + listOf(prefix + "\n", "cd ~/workspace 2>/dev/null || cd '/work/fixture' 2>/dev/null\n"), writes)
        assertEquals(2, manager.tabs.value.size)
        verify(exactly = 2) { connection.gitCredentialEnvironmentPrefix(identity) }
    }

    @Test fun backgroundShellInheritsPrefixBeforeDirectoryAndUserCommand() = runTest(dispatcher) {
        val id = manager.startBackgroundCommand("git status", "Git fixture", true, null)
        try {
            assertEquals(prefix + "\n", writes[0])
            assertTrue(writes[1].startsWith("cd "))
            assertTrue(writes[2].startsWith("git status; ec="))
            assertEquals(3, writes.size)
        } finally {
            manager.closeTab(id)
        }
    }

    @Test fun capturedWorkspaceAndConnectionAreUsedInsteadOfMutableUiPath() = runTest(dispatcher) {
        val execution = WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, "fixture", mockk(), null,
            RemoteSftpFileAccess.ExecutionSource(identity, "/captured/work [x]", RemoteAgentConfigProfile("fixture", 0))) {}
        withContext(execution) { manager.createInteractiveTab() }
        assertEquals(listOf(prefix + "\n", "cd '/captured/work [x]' || exit\n"), writes)
        verify(exactly = 0) { workspace.currentPath() }
        verify(exactly = 1) { connection.gitCredentialEnvironmentPrefix(identity) }
    }

    @Test fun reconnectWhileOpeningShellRejectsInitializationAndPublishesNoTab() = runTest(dispatcher) {
        every { session.startShell() } answers {
            currentIdentity = RemoteConnectionIdentity(mockk(), identity.home)
            shell
        }
        val observed = runCatching { manager.createInteractiveTab() }.exceptionOrNull()
        assertTrue(observed is CancellationException)
        assertTrue(manager.tabs.value.isEmpty())
        assertTrue(writes.isEmpty())
        verify(exactly = 0) { connection.gitCredentialEnvironmentPrefix(any()) }
        verify(atLeast = 1) { session.close() }
    }

    @Test fun reconnectWhileComputingPrefixCannotWriteOldEnvironmentToNewSession() = runTest(dispatcher) {
        every { connection.gitCredentialEnvironmentPrefix(identity) } answers {
            currentIdentity = RemoteConnectionIdentity(mockk(), identity.home)
            prefix
        }
        val observed = runCatching { manager.createInteractiveTab() }.exceptionOrNull()
        assertTrue(observed is CancellationException)
        assertTrue(manager.tabs.value.isEmpty())
        assertTrue(writes.isEmpty())
        verify(atLeast = 1) { shell.close() }
    }
}
