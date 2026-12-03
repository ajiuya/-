package com.aicode.core.util

import android.content.Context
import android.content.pm.ApplicationInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.Writer
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileLoggerWorkerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun formattingAndMediaRedactionStayOnTheOrderedWorkerAndFlushKeepsAllRecords() {
        val fields = listOf("logDir", "writer", "writerDate", "flushScheduled").associateWith { name ->
            FileLogger::class.java.getDeclaredField(name).apply { isAccessible = true }
        }
        val executorField = FileLogger::class.java.getDeclaredField("ioExecutor").apply { isAccessible = true }
        val executor = executorField.get(FileLogger) as ScheduledThreadPoolExecutor
        FileLogger.flushSync()
        val previous = fields.mapValues { it.value.get(FileLogger) }
        val oldLevel = FileLogger.minLevel
        val workerThreads = CopyOnWriteArrayList<String>()
        mockkObject(MediaRedactor)
        try {
            executor.submit {
                fields.getValue("writer").set(FileLogger, null)
                fields.getValue("writerDate").set(FileLogger, null)
                fields.getValue("flushScheduled").set(FileLogger, false)
                fields.getValue("logDir").set(FileLogger, null)
            }.get(5, TimeUnit.SECONDS)
            val context = mockk<Context> {
                every { getExternalFilesDir(null) } returns temporary.root
                every { filesDir } returns temporary.root
                every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
            }
            every { MediaRedactor.redact(any()) } answers {
                workerThreads += Thread.currentThread().name
                callOriginal()
            }
            FileLogger.setMinLevel(LogLevel.INFO)
            FileLogger.init(context)
            FileLogger.i("worker-test", "First record")
            FileLogger.e("worker-test", "Second data:image/png;base64," + "a".repeat(2_048), IllegalStateException("Expected diagnostic"))
            FileLogger.i("worker-test", "Third record")
            FileLogger.flushSync()

            val text = File(temporary.root, "logs").listFiles()!!.single { it.name.startsWith("log-") }.readText()
            assertTrue(text.indexOf("First record") < text.indexOf("Second data:"))
            assertTrue(text.indexOf("Second data:") < text.indexOf("Third record"))
            assertTrue(text.contains("[base64 omitted: 2048 chars]"))
            assertTrue(text.contains("Expected diagnostic"))
            assertFalse(text.contains("a".repeat(2_048)))
            assertEquals(4, workerThreads.size)
            assertTrue(workerThreads.all { it == "file-logger" })
        } finally {
            FileLogger.flushSync()
            executor.submit {
                (fields.getValue("writer").get(FileLogger) as? BufferedWriter)?.close()
                previous.forEach { (name, value) -> fields.getValue(name).set(FileLogger, value) }
            }.get(5, TimeUnit.SECONDS)
            FileLogger.setMinLevel(oldLevel)
            unmockkObject(MediaRedactor)
        }
    }

    @Test
    fun deletingTheActiveWriterClosesItAndFollowingRecordsCreateANewFile() = withTemporaryLogger { directory ->
        FileLogger.e("delete-test", "record before deletion")
        drain()
        val file = FileLogger.listLogFiles().single()
        assertTrue(FileLogger.deleteLogFile(file.name))
        assertFalse(file.exists())
        FileLogger.e("delete-test", "record after deletion")
        drain()
        assertEquals(file, directory.listFiles()!!.single())
        val text = file.readText()
        assertFalse(text.contains("record before deletion"))
        assertTrue(text.contains("record after deletion"))
        assertFalse(FileLogger.deleteLogFile("log-1999-01-01.txt"))
    }

    @Test
    fun clearingLogsReportsOnlyDeletedBytesAndKeepsCrashTracesAndEvidence() = withTemporaryLogger { directory ->
        FileLogger.e("clear-test", "before clear")
        drain()
        val appLog = FileLogger.listLogFiles().single()
        val previous = File(directory, "log-1999-01-01.txt").apply { writeText("old log") }
        val unrelated = File(directory, "log-notes.json").apply { writeText("unrelated") }
        val crash = File(directory, "crash-traces").apply { mkdir() }
        val trace = File(crash, "tombstone.pb").apply { writeText("trace") }
        val evidence = File(temporary.newFolder("noBackup"), "evidence.bin").apply { writeText("evidence") }
        val expected = appLog.length() + previous.length()
        assertEquals(expected, FileLogger.clearLogs())
        assertEquals(0L, FileLogger.clearLogs())
        assertTrue(unrelated.exists())
        assertTrue(trace.exists())
        assertEquals("evidence", evidence.readText())
        FileLogger.e("clear-test", "after clear")
        drain()
        assertTrue(appLog.readText().contains("after clear"))
        assertFalse(appLog.readText().contains("before clear"))
    }

    @Test
    fun crashTraceListDeleteAndClearOnlyUseOrdinaryLeaves() = withTemporaryLogger { directory ->
        val crash = File(directory, "crash-traces").apply { mkdir() }
        val first = File(crash, "tombstone-first.pb").apply { writeText("first trace") }
        val second = File(crash, "tombstone-second.txt").apply { writeText("second trace") }
        assertTrue(first.setLastModified(1_000L))
        assertTrue(second.setLastModified(2_000L))
        val nested = File(crash, "nested").apply { mkdir() }
        val nestedEvidence = File(nested, "keep.txt").apply { writeText("nested") }
        val evidence = File(temporary.newFolder("noBackup"), "evidence.bin").apply { writeText("evidence") }
        val link = File(crash, "linked.pb")
        Files.createSymbolicLink(link.toPath(), evidence.toPath())
        assertEquals(listOf(second, first), FileLogger.listCrashTraceFiles())
        assertThrows(IOException::class.java) { FileLogger.deleteCrashTraceFile(link.name) }
        assertThrows(IOException::class.java) { FileLogger.deleteCrashTraceFile(nested.name) }
        assertFalse(FileLogger.deleteCrashTraceFile("missing.pb"))
        assertTrue(FileLogger.deleteCrashTraceFile(first.name))
        assertEquals(second.length(), FileLogger.clearCrashTraces())
        assertEquals(0L, FileLogger.clearCrashTraces())
        assertTrue(FileLogger.listCrashTraceFiles().isEmpty())
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertTrue(nestedEvidence.exists())
        assertEquals("evidence", evidence.readText())
    }

    @Test
    fun traversalAndLinkedApplicationLeavesAreRejected() = withTemporaryLogger { directory ->
        val evidence = File(temporary.newFolder("noBackup"), "log-2000-01-01.txt").apply { writeText("evidence") }
        val link = File(directory, "log-2001-01-01.txt")
        Files.createSymbolicLink(link.toPath(), evidence.toPath())
        val nested = File(directory, "log-2002-01-01.txt").apply { mkdir() }
        File(nested, "keep.txt").writeText("nested")
        assertTrue(FileLogger.listLogFiles().isEmpty())
        assertThrows(IOException::class.java) { FileLogger.deleteLogFile(link.name) }
        assertThrows(IOException::class.java) { FileLogger.deleteLogFile(nested.name) }
        for (name in listOf("../${evidence.name}", "/${evidence.name}", "..\\${evidence.name}", "", ".", "..", "bad\u0000name")) {
            assertThrows(IOException::class.java) { FileLogger.deleteLogFile(name) }
            assertThrows(IOException::class.java) { FileLogger.deleteCrashTraceFile(name) }
        }
        assertEquals(0L, FileLogger.clearLogs())
        assertEquals("evidence", evidence.readText())
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertTrue(nested.exists())
    }

    @Test
    fun activeFileReplacedByALinkCannotRedirectSubsequentWrites() = withTemporaryLogger {
        FileLogger.e("link-test", "create current file")
        drain()
        val current = FileLogger.listLogFiles().single()
        assertTrue(FileLogger.deleteLogFile(current.name))
        val evidence = File(temporary.newFolder("noBackup"), "evidence.bin").apply { writeText("evidence") }
        Files.createSymbolicLink(current.toPath(), evidence.toPath())
        FileLogger.e("link-test", "must not overwrite linked evidence")
        drain()
        assertEquals("evidence", evidence.readText())
        assertTrue(Files.isSymbolicLink(current.toPath()))
        assertTrue(FileLogger.listLogFiles().isEmpty())
    }

    @Test
    fun linkedRootsAndNonDirectoriesPropagateIoFailures() = withTemporaryLogger { directory ->
        val outside = temporary.newFolder("outside")
        val appEvidence = File(outside, "log-2000-01-01.txt").apply { writeText("evidence") }
        val trace = File(outside, "tombstone.pb").apply { writeText("trace evidence") }
        val linkedRoot = File(temporary.root, "linked-logs")
        Files.createSymbolicLink(linkedRoot.toPath(), outside.toPath())
        val logDirField = field("logDir")
        for (root in listOf(linkedRoot, appEvidence)) {
            logDirField.set(FileLogger, root)
            assertThrows(IOException::class.java) { FileLogger.listLogFiles() }
            assertThrows(IOException::class.java) { FileLogger.listCrashTraceFiles() }
            assertThrows(IOException::class.java) { FileLogger.deleteLogFile(appEvidence.name) }
            assertThrows(IOException::class.java) { FileLogger.deleteCrashTraceFile(trace.name) }
            assertThrows(IOException::class.java) { FileLogger.clearLogs() }
            assertThrows(IOException::class.java) { FileLogger.clearCrashTraces() }
        }
        logDirField.set(FileLogger, directory)
        Files.createSymbolicLink(File(directory, "crash-traces").toPath(), outside.toPath())
        assertThrows(IOException::class.java) { FileLogger.listCrashTraceFiles() }
        assertThrows(IOException::class.java) { FileLogger.deleteCrashTraceFile(trace.name) }
        assertThrows(IOException::class.java) { FileLogger.clearCrashTraces() }
        assertEquals("evidence", appEvidence.readText())
        assertEquals("trace evidence", trace.readText())
        logDirField.set(FileLogger, File(temporary.root, "missing"))
        assertTrue(FileLogger.listLogFiles().isEmpty())
        assertTrue(FileLogger.listCrashTraceFiles().isEmpty())
        assertFalse(FileLogger.deleteLogFile(appEvidence.name))
        assertFalse(FileLogger.deleteCrashTraceFile(trace.name))
        assertEquals(0L, FileLogger.clearLogs())
        assertEquals(0L, FileLogger.clearCrashTraces())
    }

    @Test
    fun writerCloseFailureIsPropagatedAndWriterStateResets() = withTemporaryLogger { directory ->
        val file = File(directory, "log-2000-01-01.txt").apply { writeText("keep") }
        val failure = IOException("expected close failure")
        executor().submit {
            field("writerDate").set(FileLogger, "2000-01-01")
            field("writer").set(FileLogger, BufferedWriter(object : Writer() {
                override fun write(chars: CharArray, offset: Int, length: Int) = Unit
                override fun flush() = Unit
                override fun close() { throw failure }
            }))
        }.get(5, TimeUnit.SECONDS)
        assertSame(failure, assertThrows(IOException::class.java) { FileLogger.deleteLogFile(file.name) })
        assertTrue(file.exists())
        assertEquals(null, field("writer").get(FileLogger))
        assertEquals(null, field("writerDate").get(FileLogger))
        assertTrue(FileLogger.deleteLogFile(file.name))
    }

    @Test
    fun timedOutCrashCleanupDoesNotReportSuccessOrDeleteLater() = withTemporaryLogger { directory ->
        val crash = File(directory, "crash-traces").apply { mkdir() }
        val trace = File(crash, "keep.pb").apply { writeText("keep") }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor().execute {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            val error = assertThrows(IOException::class.java) { FileLogger.clearCrashTraces() }
            assertTrue(error.cause is TimeoutException)
            assertTrue(trace.exists())
        } finally {
            release.countDown()
        }
        drain()
        assertEquals("keep", trace.readText())
    }

    @Test
    fun crashWritingAndClearRunInOrderOnTheSameWorker() = withTemporaryLogger { directory ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clearStarted = CountDownLatch(1)
        val workerThreads = CopyOnWriteArrayList<String>()
        val callers = Executors.newFixedThreadPool(2)
        val bytes = byteArrayOf(0, 1, -1, 2, 0)
        mockkObject(LoggerFiles)
        every { LoggerFiles.createDirectory(any()) } answers {
            workerThreads += Thread.currentThread().name
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            callOriginal()
        }
        try {
            val written = callers.submit<File?> { FileLogger.writeCrashTrace("tombstone-ordered.pb", bytes, 15) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val cleared = callers.submit<Long> {
                clearStarted.countDown()
                FileLogger.clearCrashTraces()
            }
            assertTrue(clearStarted.await(5, TimeUnit.SECONDS))
            assertFalse(cleared.isDone)
            release.countDown()
            assertEquals(File(directory, "crash-traces/tombstone-ordered.pb"), written.get(5, TimeUnit.SECONDS))
            assertEquals(bytes.size.toLong(), cleared.get(5, TimeUnit.SECONDS).toLong())
            assertTrue(FileLogger.listCrashTraceFiles().isEmpty())
            assertEquals(listOf("file-logger"), workerThreads)
        } finally {
            release.countDown()
            callers.shutdownNow()
            drain()
            unmockkObject(LoggerFiles)
        }
    }

    @Test
    fun crashWritingPreservesRawBytesAndRetainsOnlyTheNewestOrdinaryFiles() = withTemporaryLogger { directory ->
        val crash = File(directory, "crash-traces").apply { mkdir() }
        val oldest = File(crash, "tombstone-oldest.pb").apply { writeText("oldest") }
        val previous = File(crash, "tombstone-previous.pb").apply { writeText("previous") }
        assertTrue(oldest.setLastModified(1_000L))
        assertTrue(previous.setLastModified(2_000L))
        val nested = File(crash, "nested").apply { mkdir() }
        val nestedEvidence = File(nested, "keep.txt").apply { writeText("nested evidence") }
        val evidence = File(temporary.newFolder("noBackup"), "evidence.bin").apply { writeText("evidence") }
        val link = File(crash, "linked.pb")
        Files.createSymbolicLink(link.toPath(), evidence.toPath())
        val bytes = byteArrayOf(0, 127, -1, -128, 10)
        val target = FileLogger.writeCrashTrace("tombstone-current.pb", bytes, 2)!!
        assertEquals(File(crash, "tombstone-current.pb"), target)
        assertTrue(target.readBytes().contentEquals(bytes))
        assertFalse(oldest.exists())
        assertTrue(previous.exists())
        assertEquals(setOf(previous, target), FileLogger.listCrashTraceFiles().toSet())
        val replacement = byteArrayOf(4, 3)
        assertEquals(target, FileLogger.writeCrashTrace(target.name, replacement, 2))
        assertTrue(target.readBytes().contentEquals(replacement))
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("evidence", evidence.readText())
        assertEquals("nested evidence", nestedEvidence.readText())
    }

    @Test
    fun crashWritingRejectsTraversalLinkedDirectoriesAndNonRegularTargets() = withTemporaryLogger { directory ->
        val bytes = byteArrayOf(1, 2, 3)
        val outside = temporary.newFolder("noBackup")
        val evidence = File(outside, "evidence.pb").apply { writeText("evidence") }
        for (name in listOf("../evidence.pb", "/evidence.pb", "..\\evidence.pb", "", ".", "..", "bad\u0000name")) {
            assertThrows(IOException::class.java) { FileLogger.writeCrashTrace(name, bytes, 15) }
        }
        assertThrows(IllegalArgumentException::class.java) { FileLogger.writeCrashTrace("valid.pb", bytes, 0) }
        assertFalse(File(directory, "crash-traces").exists())
        val linkedRoot = File(temporary.root, "linked-log-root")
        Files.createSymbolicLink(linkedRoot.toPath(), outside.toPath())
        field("logDir").set(FileLogger, linkedRoot)
        assertThrows(IOException::class.java) { FileLogger.writeCrashTrace("evidence.pb", bytes, 15) }
        field("logDir").set(FileLogger, directory)
        val crash = File(directory, "crash-traces")
        Files.createSymbolicLink(crash.toPath(), outside.toPath())
        assertThrows(IOException::class.java) { FileLogger.writeCrashTrace(evidence.name, bytes, 15) }
        Files.delete(crash.toPath())
        assertTrue(crash.mkdir())
        val link = File(crash, evidence.name)
        Files.createSymbolicLink(link.toPath(), evidence.toPath())
        assertThrows(IOException::class.java) { FileLogger.writeCrashTrace(link.name, bytes, 15) }
        val nested = File(crash, "directory.pb").apply { mkdir() }
        assertThrows(IOException::class.java) { FileLogger.writeCrashTrace(nested.name, bytes, 15) }
        assertEquals("evidence", evidence.readText())
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertTrue(FileLogger.listCrashTraceFiles().isEmpty())
        field("logDir").set(FileLogger, File(temporary.root, "missing-logs"))
        assertThrows(IOException::class.java) { FileLogger.writeCrashTrace("missing-root.pb", bytes, 15) }
        field("logDir").set(FileLogger, null)
        assertEquals(null, FileLogger.writeCrashTrace("uninitialized.pb", bytes, 15))
    }

    @Test
    fun crashWritePruningFailurePropagatesInsteadOfReturningAPath() = withTemporaryLogger { directory ->
        val crash = File(directory, "crash-traces").apply { mkdir() }
        val old = File(crash, "tombstone-old.pb").apply { writeText("old") }
        assertTrue(old.setLastModified(1_000L))
        val failure = IOException("expected retention failure")
        mockkObject(LoggerFiles)
        every { LoggerFiles.delete(crash, old.name) } throws failure
        try {
            assertSame(failure, assertThrows(IOException::class.java) {
                FileLogger.writeCrashTrace("tombstone-new.pb", byteArrayOf(1), 1)
            })
            assertTrue(old.exists())
        } finally {
            unmockkObject(LoggerFiles)
        }
    }

    @Test
    fun crashWriteTimeoutDoesNotReturnAPathOrCreateTheFileLater() = withTemporaryLogger { directory ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor().execute {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            val error = assertThrows(IOException::class.java) {
                FileLogger.writeCrashTrace("tombstone-timeout.pb", byteArrayOf(1), 15)
            }
            assertTrue(error.cause is TimeoutException)
            assertFalse(File(directory, "crash-traces").exists())
        } finally {
            release.countDown()
        }
        drain()
        assertFalse(File(directory, "crash-traces").exists())
    }

    private fun withTemporaryLogger(block: (File) -> Unit) {
        FileLogger.flushSync()
        val fields = listOf("logDir", "writer", "writerDate", "flushScheduled").associateWith(::field)
        val previous = executor().submit(Callable {
            fields.mapValues { it.value.get(FileLogger) }
        }).get(5, TimeUnit.SECONDS)
        val oldLevel = FileLogger.minLevel
        val directory = temporary.newFolder("logs")
        executor().submit {
            fields.getValue("writer").set(FileLogger, null)
            fields.getValue("writerDate").set(FileLogger, null)
            fields.getValue("flushScheduled").set(FileLogger, false)
            fields.getValue("logDir").set(FileLogger, directory)
        }.get(5, TimeUnit.SECONDS)
        FileLogger.setMinLevel(LogLevel.INFO)
        try {
            block(directory)
        } finally {
            FileLogger.flushSync()
            executor().submit {
                (fields.getValue("writer").get(FileLogger) as? BufferedWriter)?.close()
                previous.forEach { (name, value) -> fields.getValue(name).set(FileLogger, value) }
            }.get(5, TimeUnit.SECONDS)
            FileLogger.setMinLevel(oldLevel)
        }
    }

    private fun drain() {
        executor().submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun executor(): ScheduledThreadPoolExecutor = field("ioExecutor").get(FileLogger) as ScheduledThreadPoolExecutor

    private fun field(name: String) = FileLogger::class.java.getDeclaredField(name).apply { isAccessible = true }
}
