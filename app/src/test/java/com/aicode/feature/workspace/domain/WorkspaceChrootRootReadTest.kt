package com.aicode.feature.workspace.domain

import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.chroot.ChrootFileAccess
import com.aicode.feature.workspace.domain.chroot.ChrootFileSession
import com.aicode.feature.workspace.domain.chroot.ChrootFileStat
import com.aicode.feature.workspace.domain.chroot.ChrootFileWorkerClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

class WorkspaceChrootRootReadTest {
    @get:Rule val temporary = TemporaryFolder()
    private val mapper = mockk<WorkspacePathMapper>()
    private val remote = mockk<RemoteSftpFileAccess>()
    private val root = "/root/workspace/site"
    private val path = "$root/entry"

    private inner class Fixture {
        val owner = Job()
        val client = mockk<ChrootFileWorkerClient>()
        val stats = mutableMapOf(root to directory(), path to regular(3))
        val resolved = mutableMapOf<String, String>()
        var bytes = byteArrayOf(1, 2, 3)
        var sourceCurrent = true
        var afterOpen: () -> Unit = {}
        var afterRead: () -> Unit = {}
        val streamCloses = AtomicInteger()
        val reads = mutableListOf<Int>()
        var targetStats = 0
        val workerOpens = AtomicInteger()
        val workerCloses = AtomicInteger()
        var expiredThrough = 0
        val access = ChrootFileAccess({ "guest" }, {
            val worker = workerOpens.incrementAndGet()
            ChrootFileSession("guest", client, temporary.root, {
                if (!sourceCurrent) throw CancellationException("Source changed")
                if (worker <= expiredThrough) throw IOException("Idle worker expired")
            }, emptyList(), closeOwner = {})
        })
        val execution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "guest", access, null, null) {
            if (!sourceCurrent) throw CancellationException("Source changed")
        }
        val facade = WorkspaceRootRead(mapper, remote)

        init {
            every { client.stat(any(), any()) } answers {
                if (firstArg<String>() == path) targetStats++
                stats.getValue(firstArg())
            }
            every { client.resolve(any(), any()) } answers { resolved[firstArg()] ?: firstArg() }
            every { client.openRead(any()) } answers {
                object : ByteArrayInputStream(bytes) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
                        reads += len
                        if (it > 0) afterRead()
                    }
                    override fun close() { streamCloses.incrementAndGet() }
                }.also { afterOpen() }
            }
            every { client.close() } answers { workerCloses.incrementAndGet(); Unit }
        }

        fun capture(): RootRead = facade.capture(root, execution, owner)
        fun finish() = owner.cancel()
    }

    @Test fun guestReadsUseOnlyTheWorkerAndNeverExposeOrCopyAHostFile() {
        val fixture = Fixture()
        try {
            val read = fixture.capture()
            assertNull(read.localFile(path))
            assertEquals(3L, read.size(path))
            assertArrayEquals(byteArrayOf(1, 2, 3), read.openRead(path, 3).use { it.readBytes() })
            assertEquals(1, fixture.streamCloses.get())
            verify(exactly = 0) { mapper.resolveFile(any(), any()) }
            verify(exactly = 0) { remote.openRootRead(any(), any(), any()) }
            assertTrue(temporary.root.listFiles().isNullOrEmpty())
        } finally { fixture.finish() }
    }

    @Test fun metadataChecksShareOneWorkerUntilTheCaptureOwnerIsCancelled() {
        val fixture = Fixture()
        val operation = Job()
        try {
            val read = fixture.capture()
            read.checkCurrent()
            assertEquals(3L, read.size(path))
            val scoped = read.forOperation(operation)
            fixture.stats[path] = regular(4)
            scoped.checkCurrent()
            assertEquals(4L, scoped.size(path))
            operation.cancel()
            read.checkCurrent()
            assertEquals(1, fixture.workerOpens.get())
            assertEquals(0, fixture.workerCloses.get())
        } finally { operation.cancel(); fixture.finish() }
        verify(exactly = 1, timeout = 5_000) { fixture.client.close() }
    }

    @Test fun toolReadRechecksTheOriginalDirectoryAfterIdleWorkersExpire() {
        val fixture = Fixture()
        try {
            val read = fixture.facade.capture(root, fixture.execution, fixture.owner, retainDirectoryWorker = false)
            assertEquals(3L, read.size(path))
            fixture.afterRead = { fixture.expiredThrough = fixture.workerOpens.get() - 1 }
            assertArrayEquals(fixture.bytes, read.openRead(path, 3).use { it.readBytes() })
            read.checkCurrent()
            assertEquals(fixture.workerOpens.get(), fixture.workerCloses.get())
            fixture.expiredThrough = fixture.workerOpens.get()
            fixture.stats[root] = directory().copy(inode = 99)
            assertThrows(CancellationException::class.java) { read.checkCurrent() }
            fixture.sourceCurrent = false
            assertThrows(CancellationException::class.java) { read.size(path) }
            assertEquals(fixture.workerOpens.get(), fixture.workerCloses.get())
            verify(exactly = 1) { fixture.client.openRead(path) }
        } finally { fixture.finish() }
    }

    @Test fun toolScanReusesOneWorkerButRevalidatesEachFileAndClosesOnFailure() {
        val fixture = Fixture()
        try {
            val read = fixture.facade.capture(root, fixture.execution, fixture.owner, retainDirectoryWorker = false)
            every { fixture.client.list(root) } returns listOf("entry" to regular(3))
            assertThrows(CancellationException::class.java) {
                read.withScan(fixture.access) { files, scoped ->
                    assertEquals(root, files.resolvePath(root))
                    assertTrue(files.isDirectory(root))
                    assertEquals("entry", files.listFiles(root).single().name)
                    repeat(32) {
                        assertEquals(3L, scoped.size(path))
                        assertArrayEquals(fixture.bytes, scoped.openRead(path, 3).use { it.readBytes() })
                    }
                    assertEquals(2, fixture.workerOpens.get())
                    fixture.afterRead = { fixture.stats[path] = regular(3).copy(inode = 123) }
                    scoped.openRead(path, 3).use { it.readBytes() }
                }
            }
            assertEquals(33, fixture.streamCloses.get())
            assertEquals(2, fixture.workerCloses.get())
            read.checkCurrent()
            assertEquals(3, fixture.workerCloses.get())
        } finally { fixture.finish() }
    }

    @Test fun snapshotBatchesPathChecksButKeepsTheWorkerChunkLimitAndVerifiesEof() {
        val chunk = 64 * 1024
        for (snapshot in listOf(true, false)) {
            val fixture = Fixture()
            try {
                fixture.bytes = ByteArray(17 * chunk + 3) { (it % 127).toByte() }
                val size = fixture.bytes.size.toLong()
                fixture.stats[path] = regular(size)
                val read = fixture.facade.capture(root, fixture.execution, fixture.owner, retainDirectoryWorker = false)
                val actual = read.openRead(path, size, forSnapshot = snapshot).use { stream ->
                    val before = fixture.targetStats
                    val all = java.io.ByteArrayOutputStream()
                    stream.copyTo(all, chunk)
                    val batches = if (snapshot) 2 else 18
                    assertEquals(2 * (batches + 1), fixture.targetStats - before)
                    all.toByteArray()
                }
                assertArrayEquals(fixture.bytes, actual)
                assertEquals(19, fixture.reads.size)
                assertTrue(fixture.reads.all { it in 1..chunk })
                assertEquals(1, fixture.reads.last())
                assertEquals(1, fixture.streamCloses.get())
                assertEquals(fixture.workerOpens.get(), fixture.workerCloses.get())
            } finally { fixture.finish() }
        }
    }

    @Test fun snapshotRejectsReplacementsBeforeReturningAnyBytesAndChecksSourcePerChunk() {
        for (change in listOf("root", "inode", "link", "source")) {
            val fixture = Fixture()
            try {
                fixture.bytes = ByteArray(3 * 64 * 1024) { 1 }
                val size = fixture.bytes.size.toLong()
                fixture.stats[path] = regular(size)
                val read = fixture.facade.capture(root, fixture.execution, fixture.owner, retainDirectoryWorker = false)
                fixture.afterRead = {
                    when (change) {
                        "root" -> fixture.stats[root] = directory().copy(inode = 92)
                        "inode" -> fixture.stats[path] = regular(size).copy(inode = 93)
                        "link" -> fixture.resolved[path] = "/etc/secret"
                        "source" -> fixture.sourceCurrent = false
                    }
                }
                val stream = read.openRead(path, size, forSnapshot = true)
                val destination = ByteArray(64 * 1024)
                if (change == "link") assertThrows(IOException::class.java) { stream.read(destination) }
                else assertThrows(CancellationException::class.java) { stream.read(destination) }
                if (change == "source") assertEquals(1, fixture.reads.size)
                assertTrue(destination.all { it == 0.toByte() })
                assertEquals(1, fixture.streamCloses.get())
                assertEquals(fixture.workerOpens.get(), fixture.workerCloses.get())
            } finally { fixture.finish() }
        }
    }

    @Test fun snapshotRejectsLengthChangesEvenIfMetadataStaysTheSame() {
        val declared = 2L * 64 * 1024
        for (actual in listOf(declared - 1, declared + 1)) {
            val fixture = Fixture()
            try {
                fixture.bytes = ByteArray(actual.toInt())
                fixture.stats[path] = regular(declared)
                val read = fixture.facade.capture(root, fixture.execution, fixture.owner, retainDirectoryWorker = false)
                val error = assertThrows(IOException::class.java) {
                    read.openRead(path, declared, forSnapshot = true).use { it.readBytes() }
                }
                if (actual > declared) assertTrue(error is FileReadTooLargeException)
                assertEquals(1, fixture.streamCloses.get())
                assertEquals(fixture.workerOpens.get(), fixture.workerCloses.get())
            } finally { fixture.finish() }
        }
    }

    @Test fun snapshotOwnerCancellationDiscardsUnreadBufferedBytes() {
        val fixture = Fixture()
        try {
            fixture.bytes = ByteArray(2 * 64 * 1024)
            val size = fixture.bytes.size.toLong()
            fixture.stats[path] = regular(size)
            val read = fixture.facade.capture(root, fixture.execution, fixture.owner, retainDirectoryWorker = false)
            val stream = read.openRead(path, size, forSnapshot = true)
            assertEquals(0, stream.read())
            assertEquals(2, fixture.reads.size)
            fixture.owner.cancel()
            assertTrue(runCatching { stream.read() }.isFailure)
            assertEquals(1, fixture.streamCloses.get())
            assertEquals(fixture.workerOpens.get(), fixture.workerCloses.get())
        } finally { fixture.finish() }
    }

    @Test fun cancellingOneOperationLeavesTheDirectoryAndSiblingStreamUsable() {
        val fixture = Fixture()
        val first = Job()
        val second = Job()
        try {
            val read = fixture.capture()
            val sibling = read.forOperation(second)
            read.forOperation(first).openRead(path, 3).use { cancelled ->
                sibling.openRead(path, 3).use { remaining ->
                    assertEquals(3, fixture.workerOpens.get())
                    assertEquals(0, fixture.workerCloses.get())
                    first.cancel()
                    assertEquals(1, fixture.streamCloses.get())
                    assertTrue(runCatching { cancelled.read() }.isFailure)
                    assertEquals(3L, sibling.size(path))
                    assertArrayEquals(fixture.bytes, remaining.readBytes())
                }
            }
            read.checkCurrent()
            assertEquals(3, fixture.workerOpens.get())
            assertEquals(2, fixture.streamCloses.get())
        } finally { first.cancel(); second.cancel(); fixture.finish() }
        verify(exactly = 3, timeout = 5_000) { fixture.client.close() }
    }

    @Test fun declaredOversizeAndNonRegularTargetsFailBeforeOpening() {
        val fixture = Fixture()
        try {
            val read = fixture.capture()
            assertThrows(FileReadTooLargeException::class.java) { read.openRead(path, 2) }
            fixture.stats[path] = directory()
            assertThrows(IOException::class.java) { read.openRead(path, 3) }
            verify(exactly = 0) { fixture.client.openRead(any()) }
        } finally { fixture.finish() }
    }

    @Test fun aGrowingStreamCannotReturnBytesBeyondItsLimitEvenWithStaleMetadata() {
        val fixture = Fixture()
        fixture.stats[path] = regular(1)
        fixture.bytes = byteArrayOf(1, 2, 3, 4)
        try {
            val input = fixture.capture().openRead(path, 2)
            assertThrows(FileReadTooLargeException::class.java) { input.read(ByteArray(8)) }
            assertEquals(1, fixture.streamCloses.get())
        } finally { fixture.finish() }
    }

    @Test fun inRootLeafAndRootLinksStaySupportedButEscapingLeafLinksAreRejected() {
        val fixture = Fixture()
        val alias = "$root/alias"
        fixture.resolved[alias] = path
        fixture.stats[alias] = regular(3)
        try {
            val read = fixture.capture()
            assertArrayEquals(byteArrayOf(1, 2, 3), read.openRead(alias, 3).use { it.readBytes() })
            val input = read.openRead(alias, 3)
            fixture.resolved[alias] = "/etc/secret"
            assertThrows(IOException::class.java) { input.read() }
            assertThrows(IOException::class.java) { read.size(alias) }
            assertThrows(IOException::class.java) { read.openRead(alias, 3) }
            verify(exactly = 2) { fixture.client.openRead(alias) }
        } finally { fixture.finish() }
        val rootLink = Fixture()
        rootLink.resolved[root] = "/root/workspace/actual"
        rootLink.resolved[path] = "/root/workspace/actual/entry"
        try {
            val read = rootLink.capture()
            assertEquals(3L, read.size(path))
            rootLink.resolved[root] = "/etc"
            assertThrows(CancellationException::class.java) { read.checkCurrent() }
        } finally { rootLink.finish() }
    }

    @Test fun changedRootInodeAndChangedFileIdentityRejectAlreadyOpenedStreams() {
        for (change in listOf<(Fixture) -> Unit>(
            { it.stats[root] = directory().copy(inode = 99) },
            { it.stats[path] = regular(3).copy(inode = 99) },
            { it.stats[path] = regular(3).copy(modifiedMs = 99) },
        )) {
            val fixture = Fixture()
            try {
                val input = fixture.capture().openRead(path, 3)
                change(fixture)
                assertThrows(CancellationException::class.java) { input.read() }
                assertEquals(1, fixture.streamCloses.get())
            } finally { fixture.finish() }
        }
    }

    @Test fun changesImmediatelyAfterOpenAndAfterAChunkNeverPublishChangedBytes() {
        val opening = Fixture()
        opening.afterOpen = { opening.stats[path] = regular(3).copy(device = 99) }
        try {
            assertThrows(CancellationException::class.java) { opening.capture().openRead(path, 3) }
            assertEquals(1, opening.streamCloses.get())
        } finally { opening.finish() }
        val reading = Fixture()
        reading.afterRead = { reading.stats[path] = regular(4) }
        try {
            val input = reading.capture().openRead(path, 4)
            assertThrows(CancellationException::class.java) { input.read() }
            assertEquals(1, reading.streamCloses.get())
        } finally { reading.finish() }
    }

    @Test fun operationOwnerAndOriginalCaptureOwnerEachCloseTheReturnedStream() {
        for (cancelOriginal in listOf(true, false)) {
            val fixture = Fixture()
            val operation = Job()
            try {
                val read = fixture.capture().forOperation(operation)
                val input = read.openRead(path, 3)
                if (cancelOriginal) fixture.owner.cancel() else operation.cancel()
                assertEquals(1, fixture.streamCloses.get())
                assertTrue(runCatching { input.read() }.isFailure)
                assertThrows(CancellationException::class.java) { read.openRead(path, 3) }
            } finally { operation.cancel(); fixture.finish() }
        }
    }

    @Test fun forbiddenRootsAndForbiddenResolvedTargetsNeverOpenAFile() {
        val fixture = Fixture()
        try {
            assertThrows(IOException::class.java) { fixture.facade.capture("/", fixture.execution, fixture.owner) }
            assertThrows(IOException::class.java) { fixture.facade.capture("/proc/self", fixture.execution, fixture.owner) }
            val read = fixture.capture()
            fixture.resolved[path] = "/proc/self/fd/1"
            assertThrows(IOException::class.java) { read.openRead(path, 10) }
            verify(exactly = 0) { fixture.client.openRead(any()) }
            verify(exactly = 0) { mapper.resolveFile(any(), any()) }
        } finally { fixture.finish() }
    }

    private fun directory() = ChrootFileStat(1, 0x41ff, 0, 7, 1, 2)
    private fun regular(size: Long) = ChrootFileStat(2, 0x81a4, size, 7, 1, 3)
}
