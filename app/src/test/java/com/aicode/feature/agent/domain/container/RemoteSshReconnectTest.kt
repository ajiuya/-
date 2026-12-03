package com.aicode.feature.agent.domain.container

import com.aicode.core.util.FileLogger
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.workspace.domain.remote.RemoteAuth
import io.mockk.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.Connection
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.transport.Transport
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteSshReconnectTest {
    private val settings = mockk<GeneralSettingsRepository> {
        every { sftpChannelLimitFlow } returns flowOf(3)
    }
    private val connection = RemoteSshConnection(mockk(), mockk(), mockk(), mockk(), settings)
    private val config = RemoteConnectionConfig("fixture.invalid", username = "fixture",
        auth = RemoteAuth.Password("test-only"), remoteWorkspacePath = "/workspace")
    private val transport = mockk<Transport>(relaxed = true)
    private val sshConnection = mockk<Connection>(relaxed = true)
    private val session = mockk<Session>(relaxed = true)
    private val command = mockk<Session.Command>(relaxed = true)
    private val channel = mockk<SFTPClient>(relaxed = true)
    private val supervisorDispatcher = StandardTestDispatcher()
    private val supervisorScope = CoroutineScope(SupervisorJob() + supervisorDispatcher)

    @Before fun prepare() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.w(any(), any(), any()) } just Runs
        mockkConstructor(SSHClient::class)
        every { anyConstructed<SSHClient>().addHostKeyVerifier(any<HostKeyVerifier>()) } just Runs
        every { anyConstructed<SSHClient>().connect(any<String>(), any<Int>()) } just Runs
        every { anyConstructed<SSHClient>().authPassword("fixture", "test-only") } just Runs
        every { anyConstructed<SSHClient>().connection } returns sshConnection
        every { anyConstructed<SSHClient>().transport } returns transport
        every { anyConstructed<SSHClient>().isConnected } returns true
        every { anyConstructed<SSHClient>().isAuthenticated } returns true
        every { anyConstructed<SSHClient>().startSession() } returns session
        every { anyConstructed<SSHClient>().newSFTPClient() } returns channel
        every { anyConstructed<SSHClient>().disconnect() } just Runs
        every { anyConstructed<SSHClient>().close() } just Runs
        every { session.exec("echo \$HOME") } returns command
        every { command.inputStream } answers { "/home/fixture\n".byteInputStream() }
    }

    @After fun release() {
        try {
            supervisorScope.cancel()
            supervisorDispatcher.scheduler.runCurrent()
            runBlocking {
                connection.stopSupervisor()
                connection.disconnect()
            }
        } finally {
            (connection.javaClass.getDeclaredField("sftpScope").apply { isAccessible = true }
                .get(connection) as CoroutineScope).cancel()
            unmockkConstructor(SSHClient::class)
            unmockkObject(FileLogger)
        }
    }

    @Test fun reconnectCallbackCanCaptureIdentityAndOpenReadChannelWithoutSelfDeadlock() = runBlocking {
        var callbacks = 0
        var callbackIdentity: RemoteConnectionIdentity? = null
        connection.startSupervisor(supervisorScope) {
            callbacks++
            val identity = connection.captureIdentity()
            callbackIdentity = identity
            connection.openReadChannel(identity).use {
                assertSame(channel, it)
                assertSame(identity, connection.captureIdentity())
            }
        }
        connection.connect(config)
        val initial = connection.captureIdentity()
        assertEquals(0, callbacks)
        connection.disconnect()
        withTimeout(5_000) { connection.connect(config) }
        assertEquals(1, callbacks)
        assertNotSame(initial, callbackIdentity)
        assertSame(callbackIdentity, connection.captureIdentity())
        assertEquals(ConnectionState.CONNECTED, connection.connectionState.value)
        verify(exactly = 1) { anyConstructed<SSHClient>().newSFTPClient(); channel.close() }
    }

    @Test fun suspendedCallbackLeavesConnectionMutexAvailableAndDuplicateConnectDoesNotNotifyAgain() = runBlocking {
        val entered = CompletableDeferred<RemoteConnectionIdentity>()
        val resume = CompletableDeferred<Unit>()
        var callbacks = 0
        connection.startSupervisor(supervisorScope) {
            callbacks++
            entered.complete(connection.captureIdentity())
            resume.await()
        }
        connection.connect(config)
        connection.disconnect()
        val reconnect = async { connection.connect(config) }
        try {
            val identity = withTimeout(5_000) { entered.await() }
            withTimeout(5_000) {
                connection.openReadChannel(identity).use { assertSame(channel, it) }
                connection.connect(config)
            }
            assertSame(identity, connection.captureIdentity())
            assertFalse(reconnect.isCompleted)
            assertEquals(1, callbacks)
            resume.complete(Unit)
            withTimeout(5_000) { reconnect.await() }
            connection.connect(config)
            assertEquals(1, callbacks)
            verify(exactly = 2) { anyConstructed<SSHClient>().connect("fixture.invalid", 22) }
            verify(exactly = 1) { channel.close() }
        } finally {
            resume.complete(Unit)
            reconnect.cancelAndJoin()
        }
    }

    @Test fun callbackCancellationPropagatesWithoutDiscardingThePublishedConnection() = runBlocking {
        val expected = CancellationException("fixture callback cancelled")
        var callbacks = 0
        connection.startSupervisor(supervisorScope) { callbacks++; throw expected }
        connection.connect(config)
        connection.disconnect()
        val actual = runCatching { connection.connect(config) }.exceptionOrNull()
        assertSame(expected, actual)
        assertTrue(connection.isConnected())
        assertSame(connection.identityState.value, connection.captureIdentity())
        assertEquals(ConnectionState.CONNECTED, connection.connectionState.value)
        connection.connect(config)
        assertEquals(1, callbacks)
    }

    @Test fun cancellationWhileCallbackIsSuspendedPropagatesAndFinishesTheCallback() = runBlocking {
        val entered = CompletableDeferred<RemoteConnectionIdentity>()
        val resume = CompletableDeferred<Unit>()
        var finished = false
        connection.startSupervisor(supervisorScope) {
            entered.complete(connection.captureIdentity())
            try { resume.await() } finally { finished = true }
        }
        connection.connect(config)
        connection.disconnect()
        val reconnect = async { connection.connect(config) }
        try {
            val identity = withTimeout(5_000) { entered.await() }
            withTimeout(5_000) { reconnect.cancelAndJoin() }
            assertTrue(finished)
            assertTrue(runCatching { reconnect.await() }.exceptionOrNull() is CancellationException)
            assertSame(identity, connection.captureIdentity())
            assertEquals(ConnectionState.CONNECTED, connection.connectionState.value)
        } finally {
            resume.complete(Unit)
            reconnect.cancelAndJoin()
        }
    }

    @Test fun ordinaryCallbackFailureIsLoggedAndKeepsTheSuccessfulReconnect() = runBlocking {
        val expected = IOException("fixture callback failed")
        var callbacks = 0
        connection.startSupervisor(supervisorScope) { callbacks++; throw expected }
        connection.connect(config)
        connection.disconnect()
        withTimeout(5_000) { connection.connect(config) }
        assertEquals(1, callbacks)
        assertTrue(connection.isConnected())
        assertSame(connection.identityState.value, connection.captureIdentity())
        assertEquals(ConnectionState.CONNECTED, connection.connectionState.value)
        verify(exactly = 1) { FileLogger.w("RemoteSshConnection", "连接恢复后同步工作区状态失败", expected) }
    }

    @Test fun disconnectDuringSuspendedCallbackRejectsTheStaleReconnectCompletion() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        connection.startSupervisor(supervisorScope) {
            entered.complete(Unit)
            resume.await()
        }
        connection.connect(config)
        connection.disconnect()
        val reconnect = async { runCatching { connection.connect(config) }.exceptionOrNull() }
        try {
            withTimeout(5_000) { entered.await() }
            withTimeout(5_000) { connection.disconnect() }
            resume.complete(Unit)
            assertTrue(withTimeout(5_000) { reconnect.await() } is CancellationException)
            assertNull(connection.identityState.value)
            assertFalse(connection.isConnected())
            assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)
        } finally {
            resume.complete(Unit)
            reconnect.cancelAndJoin()
        }
    }
}
