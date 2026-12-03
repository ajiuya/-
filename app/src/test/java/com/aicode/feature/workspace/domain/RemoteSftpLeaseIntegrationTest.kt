package com.aicode.feature.workspace.domain

import com.aicode.core.util.MAX_STREAM_LINE_CHARS
import com.aicode.feature.agent.domain.container.RemoteConnectionConfig
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.SftpChannelPool
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.remote.RemoteAuth
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.FileAlreadyExistsException
import java.nio.file.FileSystemLoopException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RemoteSftpLeaseIntegrationTest {
    private val connection = mockk<RemoteSshConnection>()
    private val workspace = mockk<WorkspaceRepository>()
    private val cache = mockk<RemoteAgentConfigCache>(relaxed = true)
    private var identity = RemoteConnectionIdentity(mockk(), "/home/alice")
    private var root = "/projects/one"
    private var bytes = "first\nsecond\nthird\n".toByteArray()
    private var afterAcquire: () -> Unit = {}
    private var onPooledChannel: (SFTPClient) -> Unit = {}
    private val pooled = CopyOnWriteArrayList<SFTPClient>()
    private val dedicated = CopyOnWriteArrayList<SFTPClient>()
    private val handles = CopyOnWriteArrayList<RemoteFile>()
    private val reads = CopyOnWriteArrayList<Int>()
    private lateinit var pool: SftpChannelPool
    private lateinit var access: RemoteSftpFileAccess

    @Before
    fun prepare() {
        every { connection.config } returns RemoteConnectionConfig(
            "test.invalid", username = "alice", auth = RemoteAuth.Password("fixture"), remoteWorkspacePath = root
        )
        every { connection.remoteHome } answers { identity.home }
        every { connection.captureIdentity() } answers { identity }
        every { connection.checkIdentity(any()) } answers {
            if (firstArg<RemoteConnectionIdentity>() !== identity) throw CancellationException("Connection changed")
        }
        every { workspace.currentPath() } answers { root }
        every { cache.captureProfile() } returns RemoteAgentConfigProfile("fixture", 0)
        every { cache.invalidation(any()) } returns {}
        pool = SftpChannelPool(
            openChannel = { newChannel().also { pooled += it; onPooledChannel(it) } },
            checkIdentity = { connection.checkIdentity(it) },
            isOpen = { true },
            initialLimit = 1
        )
        coEvery { connection.acquireSftp(any()) } coAnswers {
            pool.acquire(firstArg()).also { afterAcquire() }
        }
        coEvery { connection.openReadChannel(any()) } answers {
            connection.checkIdentity(firstArg())
            newChannel().also { dedicated += it }
        }
        access = RemoteSftpFileAccess(connection, workspace, cache)
    }

    @After
    fun release() { pool.reset() }

    private fun newChannel(): SFTPClient = mockk<SFTPClient>(relaxed = true).also { channel ->
        every { channel.statExistence(any()) } answers {
            FileAttributes.Builder().withType(FileMode.Type.REGULAR).withSize(bytes.size.toLong()).build()
        }
        every { channel.open(any<String>()) } answers {
            mockk<RemoteFile>(relaxed = true).also { file ->
                handles += file
                every { file.read(any(), any(), any(), any()) } answers {
                    val offset = firstArg<Long>().toInt()
                    val count = minOf(arg<Int>(3), bytes.size - offset)
                    reads += arg<Int>(3)
                    if (count <= 0) -1 else {
                        bytes.copyInto(secondArg(), thirdArg(), offset, offset + count)
                        count
                    }
                }
            }
        }
    }

    private inner class ConcurrentWrites {
        val target = "/projects/one/out"
        val files = ConcurrentHashMap<String, ByteArray>()
        val staged = ConcurrentHashMap<String, String>()
        val published = CopyOnWriteArrayList<String>()
        val removed = CopyOnWriteArrayList<String>()
        var beforeClose: (String, String) -> Unit = { _, _ -> }
        var beforeStat: (String) -> Unit = {}
        var beforeRename: (String) -> Unit = {}

        init {
            pool.updateLimit(2)
            onPooledChannel = { channel ->
                every { channel.statExistence(any()) } answers {
                    val path = firstArg<String>()
                    val snapshot = files[path]
                    beforeStat(path)
                    snapshot?.let { FileAttributes.Builder().withType(FileMode.Type.REGULAR).withSize(it.size.toLong()).build() }
                }
                every { channel.open(any<String>(), any<Set<OpenMode>>()) } answers {
                    val path = firstArg<String>()
                    val modes = secondArg<Set<OpenMode>>()
                    assertEquals(setOf(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL), modes)
                    assertTrue(path.startsWith("$target.aicode-part-"))
                    val token = path.removePrefix("$target.aicode-part-")
                    assertEquals(token, java.util.UUID.fromString(token).toString())
                    if (files.putIfAbsent(path, byteArrayOf()) != null) throw SFTPException(StatusCode.FAILURE, "Stage already exists")
                    mockk<RemoteFile>(relaxed = true).also { file ->
                        every { file.write(any(), any(), any(), any()) } answers {
                            val offset = firstArg<Long>().toInt()
                            val count = arg<Int>(3)
                            files.compute(path) { _, old ->
                                val previous = checkNotNull(old)
                                previous.copyOf(maxOf(previous.size, offset + count)).also { contents ->
                                    secondArg<ByteArray>().copyInto(contents, offset, thirdArg(), thirdArg<Int>() + count)
                                }
                            }
                            Unit
                        }
                        every { file.close() } answers {
                            val body = checkNotNull(files[path]).toString(Charsets.UTF_8)
                            staged[path] = body
                            beforeClose(path, body)
                            Unit
                        }
                    }
                }
                every { channel.rename(any(), any()) } answers {
                    val from = firstArg<String>()
                    assertEquals(target, secondArg<String>())
                    val contents = files[from] ?: throw SFTPException(StatusCode.NO_SUCH_FILE, "Missing stage")
                    beforeRename(contents.toString(Charsets.UTF_8))
                    files.remove(from)
                    files[target] = contents
                    published += contents.toString(Charsets.UTF_8)
                    Unit
                }
                every { channel.rm(any()) } answers {
                    val path = firstArg<String>()
                    removed += path
                    files.remove(path)
                    Unit
                }
            }
        }
    }

    private fun frozen(): WorkspaceExecutionContext {
        val source = access.captureExecutionSource()
        return WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, access.cacheIdentity(), access, null, source) {
            access.checkExecutionSource(source)
        }
    }

    @Test
    fun ordinaryAndCapturedOperationsReturnTheirLeasesForTheNextBorrower() = runBlocking {
        assertTrue(access.exists("~/workspace/first"))
        val execution = frozen()
        withContext(execution) { assertTrue(access.exists("~/workspace/second")) }
        assertEquals(1, pooled.size)
        verify(exactly = 1) { pooled.single().statExistence("/projects/one/first") }
        verify(exactly = 1) { pooled.single().statExistence("/projects/one/second") }
        verify(exactly = 0) { pooled.single().close() }
        coVerify(exactly = 2) { connection.acquireSftp(identity) }
        coVerify(exactly = 0) { connection.openReadChannel(any()) }
    }

    @Test
    fun failedWriteRetiresOnlyItsOwnLeaseWithoutRetryingOrClosingAnotherBorrower() = runBlocking {
        pool.updateLimit(2)
        val other = pool.acquire(identity)
        val failure = IOException("Broken channel")
        onPooledChannel = { channel ->
            every { channel.open(any<String>(), any<Set<OpenMode>>()) } throws failure
        }
        try {
            assertSame(failure, assertThrows(IOException::class.java) { access.writeBytes("out", byteArrayOf(1)) })
            assertEquals(2, pooled.size)
            val failed = pooled.last()
            verify(exactly = 1) {
                failed.open(match { it.startsWith("/projects/one/out.aicode-part-") },
                    match { OpenMode.WRITE in it && OpenMode.CREAT in it && OpenMode.EXCL in it && OpenMode.TRUNC !in it })
            }
            verify(exactly = 1) { failed.close() }
            verify(exactly = 0) { other.client.close() }
            verify(exactly = 0) { failed.rename(any(), any()) }
            verify(exactly = 0) { failed.rm(any()) }
            coVerify(exactly = 1) { connection.acquireSftp(identity) }
        } finally { other.close() }
        onPooledChannel = {}
        assertTrue(access.exists("after"))
        verify(exactly = 1) { other.client.statExistence("/projects/one/after") }
    }

    @Test
    fun brokenReplacementRenameCannotDeleteTheTargetOrRetryWriting() {
        assertTrue(access.exists("warm"))
        val channel = pooled.single()
        every { channel.open(any<String>(), any<Set<OpenMode>>()) } returns mockk(relaxed = true)
        val failure = IOException("Broken replacement channel")
        every { channel.rename(match { it.startsWith("/projects/one/out.aicode-part-") }, "/projects/one/out") } throws failure
        assertSame(failure, assertThrows(IOException::class.java) { access.writeBytes("out", byteArrayOf(1)) })
        verify(exactly = 1) { channel.rename(match { it.startsWith("/projects/one/out.aicode-part-") }, "/projects/one/out") }
        verify(exactly = 1) { channel.rm(match { it.startsWith("/projects/one/out.aicode-part-") }) }
        verify(exactly = 0) { channel.rm("/projects/one/out") }
        verify(exactly = 1) { channel.close() }
        coVerify(exactly = 2) { connection.acquireSftp(identity) }
        assertEquals(1, pooled.size)
    }

    @Test
    fun concurrentBytesAndStreamPublishTheirOwnUniqueStagesWithoutTruncatingEachOther() = runBlocking {
        val writes = ConcurrentWrites()
        val firstReady = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        writes.beforeClose = { _, body ->
            if (body == "bytes-A") {
                firstReady.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS)) { "First write was not released" }
            }
        }
        val first = async(Dispatchers.IO) { runCatching { access.writeBytes("out", "bytes-A".toByteArray()) } }
        try {
            assertTrue(withContext(Dispatchers.IO) { firstReady.await(3, TimeUnit.SECONDS) })
            var inputClosed = false
            val input = object : ByteArrayInputStream("stream-B".toByteArray()) {
                override fun close() { inputClosed = true; super.close() }
            }
            val second = async(Dispatchers.IO) { access.writeStream("out", input) }
            assertEquals(8L, withTimeout(3_000) { second.await() })
            assertFalse(inputClosed)
            assertEquals(listOf("stream-B"), writes.published)
            assertArrayEquals("stream-B".toByteArray(), writes.files[writes.target])
            assertEquals(2, writes.staged.size)
            assertEquals(setOf("bytes-A", "stream-B"), writes.staged.values.toSet())
            assertTrue(writes.files.containsKey(writes.staged.entries.single { it.value == "bytes-A" }.key))
            releaseFirst.countDown()
            withTimeout(3_000) { first.await().getOrThrow() }
            assertEquals(listOf("stream-B", "bytes-A"), writes.published)
            assertArrayEquals("bytes-A".toByteArray(), writes.files[writes.target])
            assertEquals(setOf(writes.target), writes.files.keys)
            assertTrue(writes.removed.isEmpty())
            assertEquals(2, pooled.size)
            coVerify(exactly = 2) { connection.acquireSftp(identity) }
        } finally { releaseFirst.countDown(); first.cancelAndJoin() }
    }

    @Test
    fun concurrentNoOverwriteCommitsOnceAndCleansOnlyTheLosingStage() = runBlocking {
        val writes = ConcurrentWrites()
        val firstCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val secondStaged = CountDownLatch(1)
        val secondFinished = CountDownLatch(1)
        val pause = AtomicBoolean(true)
        writes.beforeStat = { path ->
            if (path == writes.target && writes.staged.containsValue("bytes-A") && pause.compareAndSet(true, false)) {
                firstCommit.countDown()
                check(releaseCommit.await(5, TimeUnit.SECONDS)) { "Commit was not released" }
            }
        }
        writes.beforeClose = { _, body -> if (body == "stream-B") secondStaged.countDown() }
        val first = async(Dispatchers.IO) { runCatching { access.writeBytes("out", "bytes-A".toByteArray(), overwrite = false) } }
        try {
            assertTrue(withContext(Dispatchers.IO) { firstCommit.await(3, TimeUnit.SECONDS) })
            val second = async(Dispatchers.IO) {
                runCatching { access.writeStream("out", ByteArrayInputStream("stream-B".toByteArray()), overwrite = false) }
                    .also { secondFinished.countDown() }
            }
            assertTrue(withContext(Dispatchers.IO) { secondStaged.await(3, TimeUnit.SECONDS) })
            assertFalse(withContext(Dispatchers.IO) { secondFinished.await(200, TimeUnit.MILLISECONDS) })
            releaseCommit.countDown()
            withTimeout(3_000) { first.await().getOrThrow() }
            assertTrue(withTimeout(3_000) { second.await() }.exceptionOrNull() is FileAlreadyExistsException)
            assertEquals(listOf("bytes-A"), writes.published)
            assertArrayEquals("bytes-A".toByteArray(), writes.files[writes.target])
            val secondStage = writes.staged.entries.single { it.value == "stream-B" }.key
            assertEquals(listOf(secondStage), writes.removed)
            assertEquals(setOf(writes.target), writes.files.keys)
            assertEquals(2, pooled.size)
            pooled.forEach { channel -> verify(exactly = 0) { channel.close() } }
        } finally { releaseCommit.countDown(); first.cancelAndJoin() }
    }

    @Test
    fun failedStreamRenameCleansItsOwnStageWhileAnotherWriteKeepsItsStageAndTarget() = runBlocking {
        val writes = ConcurrentWrites()
        writes.files[writes.target] = "original".toByteArray()
        val firstReady = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        writes.beforeClose = { _, body ->
            if (body == "bytes-A") {
                firstReady.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS)) { "First write was not released" }
            }
        }
        val failure = IOException("Stream rename channel failed")
        writes.beforeRename = { body -> if (body == "stream-B") throw failure }
        val first = async(Dispatchers.IO) { runCatching { access.writeBytes("out", "bytes-A".toByteArray()) } }
        try {
            assertTrue(withContext(Dispatchers.IO) { firstReady.await(3, TimeUnit.SECONDS) })
            val second = async(Dispatchers.IO) {
                runCatching { access.writeStream("out", ByteArrayInputStream("stream-B".toByteArray())) }
            }
            assertSame(failure, withTimeout(3_000) { second.await() }.exceptionOrNull())
            assertArrayEquals("original".toByteArray(), writes.files[writes.target])
            val firstStage = writes.staged.entries.single { it.value == "bytes-A" }.key
            val secondStage = writes.staged.entries.single { it.value == "stream-B" }.key
            assertTrue(writes.files.containsKey(firstStage))
            assertFalse(writes.files.containsKey(secondStage))
            assertEquals(listOf(secondStage), writes.removed)
            releaseFirst.countDown()
            withTimeout(3_000) { first.await().getOrThrow() }
            assertEquals(listOf("bytes-A"), writes.published)
            assertArrayEquals("bytes-A".toByteArray(), writes.files[writes.target])
            assertEquals(setOf(writes.target), writes.files.keys)
            assertEquals(2, pooled.size)
            verify(exactly = 0) { pooled.first().close() }
            verify(exactly = 1) { pooled.last().close() }
        } finally { releaseFirst.countDown(); first.cancelAndJoin() }
    }

    @Test
    fun cancellationThrownByTransportInvalidatesTheLeaseAndKeepsItsExceptionType() {
        assertTrue(access.exists("warm"))
        val channel = pooled.single()
        val failure = CancellationException("Cancelled request")
        every { channel.statExistence("/projects/one/cancelled") } throws failure
        val reported = assertThrows(CancellationException::class.java) { access.exists("cancelled") }
        assertTrue(reported === failure || reported.cause === failure)
        verify(exactly = 1) { channel.close() }
        assertTrue(access.exists("next"))
        assertEquals(2, pooled.size)
    }

    @Test
    fun cancellingBlockedCapturedRequestRetiresItsChannelAndReleasesPoolCapacity() = runBlocking {
        val execution = frozen()
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        onPooledChannel = { channel ->
            every { channel.close() } answers { closed.countDown(); Unit }
            every { channel.statExistence(any()) } answers {
                entered.countDown()
                check(closed.await(3, TimeUnit.SECONDS)) { "Cancellation did not invalidate blocked SFTP" }
                throw IOException("Channel closed")
            }
        }
        val job = launch(execution + Dispatchers.IO) { access.exists("blocking") }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertEquals(0L, closed.count)
            verify(exactly = 1) { pooled.single().close() }
        } finally { job.cancelAndJoin(); closed.countDown() }
        onPooledChannel = {}
        withContext(execution) { assertTrue(access.exists("next")) }
        assertEquals(2, pooled.size)
        coVerify(exactly = 0) { connection.openReadChannel(any()) }
    }

    @Test
    fun workspaceSwitchWhileAcquiringNeverExecutesAgainstEitherOldOrNewPath() {
        afterAcquire = { root = "/projects/two" }
        assertThrows(CancellationException::class.java) { access.exists("~/workspace/file") }
        val channel = pooled.single()
        verify(exactly = 0) { channel.statExistence(any()) }
        verify(exactly = 0) { channel.close() }
        afterAcquire = {}
        assertTrue(access.exists("~/workspace/file"))
        assertEquals(1, pooled.size)
        verify(exactly = 1) { channel.statExistence("/projects/two/file") }
        verify(exactly = 0) { channel.statExistence("/projects/one/file") }
    }

    @Test
    fun sourceSwitchBeforeReturningRejectsStaleResultsWithoutDiscardingHealthyChannel() {
        assertTrue(access.exists("warm"))
        val channel = pooled.single()
        every { channel.statExistence("/projects/one/file") } answers {
            root = "/projects/two"
            FileAttributes.Builder().withType(FileMode.Type.REGULAR).withSize(1L).build()
        }
        assertThrows(CancellationException::class.java) { access.exists("file") }
        verify(exactly = 0) { channel.close() }
        assertTrue(access.exists("next"))
        assertEquals(1, pooled.size)
        verify(exactly = 1) { channel.statExistence("/projects/two/next") }
    }

    @Test
    fun staleCapturedSourceCannotBorrowOrDriftOntoTheReconnectedIdentity() {
        val execution = frozen()
        identity = RemoteConnectionIdentity(mockk(), "/home/alice")
        assertThrows(CancellationException::class.java) { runBlocking(execution) { access.exists("file") } }
        coVerify(exactly = 0) { connection.acquireSftp(any()) }
        assertTrue(pooled.isEmpty())
    }

    @Test
    fun businessStatusLoopAndReadBudgetFailuresReturnTheHealthyLease() {
        assertTrue(access.exists("warm"))
        val channel = pooled.single()
        val denied = SFTPException(StatusCode.PERMISSION_DENIED, "Denied")
        every { channel.statExistence("/projects/one/denied") } throws denied
        assertSame(denied, assertThrows(SFTPException::class.java) { access.exists("denied") })
        val bounded = FileReadTooLargeException(10)
        every { channel.lstat("/projects") } throws bounded
        assertSame(bounded, assertThrows(FileReadTooLargeException::class.java) { access.resolvePath("file") })
        every { channel.lstat(any()) } returns FileAttributes.Builder().withType(FileMode.Type.DIRECTORY).build()
        every { channel.lstat("/projects/one/link") } returns FileAttributes.Builder().withType(FileMode.Type.SYMLINK).build()
        every { channel.readlink("/projects/one/link") } returns "link"
        assertThrows(FileSystemLoopException::class.java) { access.resolvePath("link") }
        every { channel.statExistence("/projects/one/large") } returns
            FileAttributes.Builder().withType(FileMode.Type.REGULAR).withSize(8L * 1024 * 1024 + 1).build()
        assertThrows(RemoteOutputTooLargeException::class.java) { access.readBytes("large") }
        verify(exactly = 0) { channel.close() }
        assertTrue(access.exists("after"))
        assertEquals(1, pooled.size)
        verify(exactly = 0) { channel.open(any<String>()) }
    }

    @Test
    fun earlyTakeUsesDedicatedReadsAndLeavesTheSinglePoolSlotAvailable() = runBlocking {
        val execution = frozen()
        val consumed = CompletableDeferred<Unit>()
        val owner = launch(execution + Dispatchers.IO) {
            val lines = access.readLines("~/workspace/lines")
            assertEquals(listOf("first"), lines.take(1).toList())
            assertTrue(access.exists("~/workspace/metadata"))
            assertEquals(listOf("first", "second", "third"), lines.toList())
            consumed.complete(Unit)
            awaitCancellation()
        }
        try {
            withTimeout(3_000) { consumed.await() }
            assertTrue(owner.isActive)
            assertEquals(2, dedicated.size)
            assertEquals(1, pooled.size)
            coVerify(exactly = 2) { connection.openReadChannel(identity) }
            coVerify(exactly = 1) { connection.acquireSftp(identity) }
        } finally { owner.cancelAndJoin() }
        dedicated.forEach { channel -> verify(exactly = 1) { channel.close() } }
        handles.forEach { file -> verify(exactly = 1) { file.close() } }
    }

    @Test
    fun unboundEarlyTakeNeverBorrowsAPoolLeaseAndRetainsBoundedLineOutput() {
        bytes = ("x".repeat(MAX_STREAM_LINE_CHARS + 100) + "\nsecond\n").toByteArray()
        val lines = access.readLines("~/workspace/lines")
        assertEquals(listOf("x".repeat(MAX_STREAM_LINE_CHARS)), lines.take(1).toList())
        assertTrue(pooled.isEmpty())
        coVerify(exactly = 0) { connection.acquireSftp(any()) }
        coVerify(exactly = 1) { connection.openReadChannel(identity) }
        assertTrue(reads.all { it <= 32 * 1024 })
        assertTrue(access.exists("metadata"))
        assertEquals(1, pooled.size)
        dedicated.single().close()
        handles.forEach { it.close() }
    }
}
