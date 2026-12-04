package com.aicode.feature.agent.domain.container

import android.app.Application
import com.aicode.core.util.FileLogger
import com.aicode.feature.credentials.domain.model.GitCredential
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import io.mockk.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.RenameFlags
import net.schmizz.sshj.sftp.SFTPClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
class RemoteGitCredentialConfigTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = mockk<SSHClient>(relaxed = true)
    private val channel = mockk<SFTPClient>(relaxed = true)
    private val installer = mockk<ContainerInstaller>()
    private lateinit var connection: RemoteSshConnection
    private lateinit var disk: File
    private val home = "/home/fixture"
    private val root = "/projects/selected"
    private var onWrite: (String) -> Unit = {}
    private var onRename: (String) -> Unit = {}
    private var onRemove: (String) -> Unit = {}
    private val permissions = mutableMapOf<String, Int>()

    private fun remote(path: String) = File(disk, path.removePrefix("/"))

    private fun field(name: String, value: Any?) {
        connection.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(connection, value)
    }

    @Before
    fun prepare() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.w(any(), any(), any()) } just Runs
        disk = temp.newFolder()
        val local = temp.newFolder()
        File(local, "git-credential-aicode").writeText("#!/bin/sh\nexit 0\n")
        every { installer.aicodeDir } returns local
        every { installer.extractCredentialHelper() } just Runs
        every { installer.credentialHelperForRemote() } returns "#!/bin/sh\nexit 0\n"
        every { owner.isConnected } returns true
        every { owner.isAuthenticated } returns true
        every { owner.newSFTPClient() } returns channel
        every { channel.sftpEngine.subsystem.isOpen } returns true
        every { channel.mkdirs(any()) } answers { remote(firstArg()).mkdirs(); Unit }
        every { channel.open(any<String>(), any<Set<OpenMode>>()) } answers {
            val path = firstArg<String>()
            assertEquals(setOf(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL), secondArg<Set<OpenMode>>())
            assertTrue(remote(path).createNewFile())
            mockk<RemoteFile>(relaxed = true).also { handle ->
                every { handle.write(any(), any(), any(), any()) } answers {
                    RandomAccessFile(remote(path), "rw").use { file ->
                        file.seek(firstArg())
                        file.write(secondArg<ByteArray>(), thirdArg(), arg(3))
                    }
                    onWrite(path)
                }
            }
        }
        every { channel.chmod(any(), any()) } answers {
            permissions[firstArg()] = secondArg()
            Unit
        }
        every { channel.size(any()) } answers { remote(firstArg()).length() }
        every { channel.rename(any(), any(), any<Set<RenameFlags>>()) } answers {
            val from = firstArg<String>()
            val to = secondArg<String>()
            assertEquals(setOf(RenameFlags.ATOMIC, RenameFlags.OVERWRITE), thirdArg<Set<RenameFlags>>())
            Files.move(remote(from).toPath(), remote(to).toPath(), REPLACE_EXISTING)
            onRename(to)
            Unit
        }
        every { channel.statExistence(any()) } answers {
            remote(firstArg()).takeIf { it.exists() }?.let { FileAttributes.Builder().withSize(it.length()).build() }
        }
        every { channel.rm(any()) } answers {
            val path = firstArg<String>()
            onRemove(path)
            remote(path).delete()
            Unit
        }
        val settings = mockk<GeneralSettingsRepository> {
            every { sftpChannelLimitFlow } returns flowOf(3)
        }
        connection = RemoteSshConnection(mockk(), mockk(), mockk(), installer, settings)
        field("sshClient", owner)
        field("remoteHome", home)
        field("activeIdentity", RemoteConnectionIdentity(owner, home))
        field("sftpSshClient", owner)
        field("sftpIdentity", connection.captureIdentity())
    }

    @After
    fun release() {
        try {
            runBlocking { connection.disconnect() }
        } finally {
            (connection.javaClass.getDeclaredField("sftpScope").apply { isAccessible = true }
                .get(connection) as CoroutineScope).cancel()
            unmockkObject(FileLogger)
        }
    }

    @Test
    fun uploadPublishesOnlyAfterThreeAtomicFilesAndPreservesServerConfigs() = runBlocking {
        val legacy = remote("$home/.aicode/gitconfig").apply { parentFile!!.mkdirs(); writeText("legacy user config") }
        val global = remote("$home/.gitconfig").apply { writeText("global identity") }
        val xdg = remote("$home/.config/git/config").apply { parentFile!!.mkdirs(); writeText("xdg proxy") }
        onRename = { assertNull(connection.gitCredentialWorkspaceRoot) }
        assertTrue(connection.uploadGitCredentialConfig(emptyList(), "$root/"))
        assertEquals(root, connection.gitCredentialWorkspaceRoot)
        assertEquals("legacy user config", legacy.readText())
        assertEquals("global identity", global.readText())
        assertEquals("xdg proxy", xdg.readText())
        assertEquals(setOf("gitconfig", "git-credential-aicode", "git-credentials", "gitconfig.credential"), legacy.parentFile!!.list()!!.toSet())
        assertTrue(remote("$home/.aicode/git-credential-aicode").readText().contains("export AICODE_CRED_NO_PROMPT=1"))
        assertTrue(remote("$home/.aicode/gitconfig.credential").readText().contains("helper = \"!AICODE_CRED_NO_PROMPT=1 '"))
        assertEquals(1, permissions.values.count { it == 448 })
        assertEquals(2, permissions.values.count { it == 384 })
        verify(exactly = 1) { owner.newSFTPClient() }
        verify(exactly = 0) { channel.close(); owner.startSession() }
        connection.acquireSftp().use { assertSame(channel, it.client) }
        verify(exactly = 1) { owner.newSFTPClient() }
        verify(exactly = 0) { channel.close() }
        connection.disconnect()
        verify(exactly = 1) { channel.close() }
    }

    @Test
    fun missingTrustedHelperDoesNotUploadALegacyLocalScriptOrPublishScope() = runBlocking {
        every { installer.credentialHelperForRemote() } throws IOException("synthetic asset unavailable")
        assertFalse(connection.uploadGitCredentialConfig(emptyList(), root))
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertFalse(remote("$home/.aicode/git-credential-aicode").exists())
        assertFalse(remote("$home/.aicode/git-credentials").exists())
        verify(exactly = 0) { installer.extractCredentialHelper() }
        verify(exactly = 0) { channel.open(any<String>(), any<Set<OpenMode>>()) }
    }

    @Test
    fun failedRefreshDisablesInjectionAndKeepsThePreviousAtomicCredentialFile() = runBlocking {
        connection.uploadGitCredentialConfig(emptyList(), root)
        val credentials = remote("$home/.aicode/git-credentials").apply { writeText("previous encoded fixture") }
        onWrite = { if (it.contains("/git-credentials.tmp.")) throw IOException("fixture write failed") }
        assertFalse(connection.uploadGitCredentialConfig(listOf(GitCredential("fixture.invalid", "fixture.invalid", "fixture", "fixture-only")), "/projects/next"))
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertEquals("previous encoded fixture", credentials.readText())
        assertTrue(credentials.parentFile!!.list()!!.none { it.contains(".tmp.") })
        verify(exactly = 1) { owner.newSFTPClient(); channel.close() }
    }

    @Test
    fun reconnectDuringUploadCannotPublishOldScopeOrWriteToNewTransport() = runBlocking {
        val replacement = mockk<SSHClient>(relaxed = true)
        onRename = { path ->
            if (path.endsWith("/git-credential-aicode")) {
                field("sshClient", replacement)
                field("activeIdentity", RemoteConnectionIdentity(replacement, home))
            }
        }
        val failure = runCatching { connection.uploadGitCredentialConfig(emptyList(), root) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertFalse(remote("$home/.aicode/git-credentials").exists())
        verify(exactly = 0) { replacement.newSFTPClient() }
        verify(exactly = 1) { channel.close() }
    }

    @Test
    fun sameHomeReconnectDoesNotReuseAnEarlierInjection() = runBlocking {
        connection.uploadGitCredentialConfig(emptyList(), root)
        field("activeIdentity", RemoteConnectionIdentity(owner, home))
        field("sftpIdentity", connection.captureIdentity())
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertTrue(connection.uploadGitCredentialConfig(emptyList(), root))
        assertEquals(root, connection.gitCredentialWorkspaceRoot)
        connection.disconnect()
        assertNull(connection.gitCredentialWorkspaceRoot)
        field("sshClient", owner)
        field("remoteHome", home)
        field("activeIdentity", RemoteConnectionIdentity(owner, home))
        assertNull(connection.gitCredentialWorkspaceRoot)
    }

    @Test
    fun revokeClearsScopeBeforeDeletingAndKeepsLegacyUserConfig() = runBlocking {
        connection.uploadGitCredentialConfig(emptyList(), root)
        val legacy = remote("$home/.aicode/gitconfig").apply { writeText("user identity") }
        onRemove = { assertNull(connection.gitCredentialWorkspaceRoot) }
        assertTrue(connection.removeGitCredentialConfig())
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertEquals("user identity", legacy.readText())
        assertEquals(listOf("gitconfig"), legacy.parentFile!!.list()!!.toList())
        verify(exactly = 1) { owner.newSFTPClient() }
        verify(exactly = 0) { channel.close() }
        connection.disconnect()
        verify(exactly = 1) { channel.close() }
    }

    @Test
    fun revokeFailureStillDisablesNewCommandsWithoutDeletingLegacyConfig() = runBlocking {
        connection.uploadGitCredentialConfig(emptyList(), root)
        val legacy = remote("$home/.aicode/gitconfig").apply { writeText("user proxy") }
        onRemove = { throw IOException("fixture revoke failed") }
        assertFalse(connection.removeGitCredentialConfig())
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertEquals("user proxy", legacy.readText())
        assertTrue(remote("$home/.aicode/gitconfig.credential").exists())
        verify(exactly = 1) { owner.newSFTPClient(); channel.close() }
    }

    @Test
    fun cancellationPropagatesAndNeverPublishesAPartialInjection() = runBlocking {
        onWrite = { throw CancellationException("fixture cancelled") }
        assertTrue(runCatching { connection.uploadGitCredentialConfig(emptyList(), root) }.exceptionOrNull() is CancellationException)
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertTrue(remote("$home/.aicode").list()!!.none { it.contains(".tmp.") })
        verify(exactly = 1) { channel.close() }
    }

    @Test
    fun queuedUploadKeepsTheIdentityFromBeforeItWaitedForTheCredentialLock() = runBlocking {
        val lock = connection.javaClass.getDeclaredField("credentialSyncMutex").apply { isAccessible = true }.get(connection) as Mutex
        lock.lock()
        var failure: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            failure = runCatching { connection.uploadGitCredentialConfig(emptyList(), root) }.exceptionOrNull()
        }
        val replacement = mockk<SSHClient>(relaxed = true)
        field("sshClient", replacement)
        field("activeIdentity", RemoteConnectionIdentity(replacement, home))
        lock.unlock()
        job.join()
        assertTrue(failure is CancellationException)
        verify(exactly = 0) { owner.newSFTPClient() }
        verify(exactly = 0) { replacement.newSFTPClient() }
        verify(exactly = 0) { channel.mkdirs(any()) }
    }

    @Test
    fun queuedRevokeCannotDeleteFilesFromAReplacementConnection() = runBlocking {
        val lock = connection.javaClass.getDeclaredField("credentialSyncMutex").apply { isAccessible = true }.get(connection) as Mutex
        lock.lock()
        var failure: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            failure = runCatching { connection.removeGitCredentialConfig() }.exceptionOrNull()
        }
        val replacement = mockk<SSHClient>(relaxed = true)
        field("sshClient", replacement)
        field("activeIdentity", RemoteConnectionIdentity(replacement, home))
        lock.unlock()
        job.join()
        assertTrue(failure is CancellationException)
        verify(exactly = 0) { owner.newSFTPClient() }
        verify(exactly = 0) { replacement.newSFTPClient() }
        verify(exactly = 0) { channel.rm(any()) }
    }

    @Test
    fun cancellationAfterScopePublicationClearsItAtTheIoReturnBoundary() = runBlocking {
        val published = CountDownLatch(1)
        val resumes = ConcurrentLinkedQueue<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                resumes.add(block)
                published.countDown()
            }
        }
        var result: Boolean? = null
        val job = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            result = connection.uploadGitCredentialConfig(emptyList(), root)
        }
        try {
            assertTrue(published.await(5, TimeUnit.SECONDS))
            assertEquals(root, connection.gitCredentialWorkspaceRoot)
            verify(exactly = 0) { channel.close() }
            job.cancel()
            while (true) (resumes.poll() ?: break).run()
            withTimeout(5_000) { job.join() }
            assertTrue(job.isCancelled)
            assertNull(result)
            assertNull(connection.gitCredentialWorkspaceRoot)
            assertTrue(remote("$home/.aicode/gitconfig.credential").isFile)
            verify(exactly = 0) { channel.close() }
            connection.disconnect()
            verify(exactly = 1) { channel.close() }
        } finally {
            job.cancel()
            while (true) (resumes.poll() ?: break).run()
        }
    }

    @Test
    fun scopedUploadAndRevokeReturnTrueAndReuseTheSamePooledChannel() = runBlocking {
        val identity = connection.captureIdentity()
        assertTrue(connection.uploadGitCredentialConfig(emptyList(), root, identity) {})
        assertEquals(root, connection.gitCredentialWorkspaceRoot)
        assertTrue(connection.removeGitCredentialConfig(identity) {})
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertTrue(remote("$home/.aicode").list()!!.isEmpty())
        verify(exactly = 1) { owner.newSFTPClient() }
        verify(exactly = 0) { channel.close() }
        connection.disconnect()
        verify(exactly = 1) { channel.close() }
    }

    @Test
    fun emptyWorkspaceReturnsFalseWithoutOpeningAChannelAndDisablesTheOldScope() = runBlocking {
        val identity = connection.captureIdentity()
        assertTrue(connection.uploadGitCredentialConfig(emptyList(), root, identity) {})
        assertFalse(connection.uploadGitCredentialConfig(emptyList(), "///", identity) {})
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertTrue(remote("$home/.aicode/gitconfig.credential").isFile)
        verify(exactly = 1) { owner.newSFTPClient() }
        verify(exactly = 0) { channel.close() }
    }

    @Test
    fun scopedRevokeChecksCurrentSourceBeforeEachDeleteAndPropagatesCancellation() = runBlocking {
        val identity = connection.captureIdentity()
        assertTrue(connection.uploadGitCredentialConfig(emptyList(), root, identity) {})
        var current = true
        val cancelled = CancellationException("fixture source changed")
        onRemove = { path ->
            assertNull(connection.gitCredentialWorkspaceRoot)
            if (path.endsWith("/gitconfig.credential")) current = false
        }
        val failure = runCatching {
            connection.removeGitCredentialConfig(identity) { if (!current) throw cancelled }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(cancelled.message, failure?.message)
        assertTrue(generateSequence(failure) { it.cause }.any { it === cancelled })
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertFalse(remote("$home/.aicode/gitconfig.credential").exists())
        assertTrue(remote("$home/.aicode/git-credentials").isFile)
        assertTrue(remote("$home/.aicode/git-credential-aicode").isFile)
        verify(exactly = 1) { owner.newSFTPClient(); channel.close() }
    }

    @Test
    fun scopedUploadRejectsAnAlreadyChangedSourceBeforeAnyMutation() = runBlocking {
        val identity = connection.captureIdentity()
        val cancelled = CancellationException("fixture source changed")
        val failure = runCatching {
            connection.uploadGitCredentialConfig(emptyList(), root, identity) { throw cancelled }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        assertNull(connection.gitCredentialWorkspaceRoot)
        assertFalse(remote("$home/.aicode").exists())
        verify(exactly = 0) { owner.newSFTPClient(); channel.mkdirs(any()) }
    }

    @Test
    fun disconnectedUploadAndRevokeDoNotOpenASftpChannel() = runBlocking {
        every { owner.isConnected } returns false
        assertFalse(connection.uploadGitCredentialConfig(emptyList(), root))
        assertFalse(connection.removeGitCredentialConfig())
        assertNull(connection.gitCredentialWorkspaceRoot)
        verify(exactly = 0) { owner.newSFTPClient() }
    }
}
