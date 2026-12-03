package com.aicode.core.util

import android.content.Context
import android.content.pm.ApplicationInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AILoggerLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()

    private val fields = listOf("logDir", "minLevel", "levelConfigured", "recordingEpoch").associateWith(::field)
    private val executor = field("ioExecutor").get(AILogger) as ExecutorService
    private val lifecycleLock = field("lifecycleLock").get(AILogger)
    @Suppress("UNCHECKED_CAST")
    private val counters = field("counters").get(AILogger) as MutableMap<String, Any>
    private lateinit var previous: Map<String, Any?>
    private lateinit var previousCounters: Map<String, Any>
    private lateinit var directory: File

    @Before
    fun isolateLoggerInTemporaryDirectory() {
        drain()
        directory = temporary.newFolder("ai-logs")
        synchronized(lifecycleLock) {
            previous = fields.mapValues { it.value.get(AILogger) }
            previousCounters = counters.toMap()
            counters.clear()
            fields.getValue("logDir").set(AILogger, directory)
            fields.getValue("minLevel").set(AILogger, LogLevel.VERBOSE)
            fields.getValue("levelConfigured").set(AILogger, true)
            fields.getValue("recordingEpoch").set(AILogger, (previous.getValue("recordingEpoch") as Long) + 1)
        }
    }

    @After
    fun restoreLogger() {
        drain()
        synchronized(lifecycleLock) {
            counters.clear()
            counters.putAll(previousCounters)
            previous.forEach { (name, value) -> fields.getValue(name).set(AILogger, value) }
        }
    }

    @Test
    fun allSixLevelsGateRecordingBeforeCountersAndSerialization() {
        val body = ObservedBody()
        for (level in LogLevel.entries) {
            AILogger.setMinLevel(level)
            val enabled = level == LogLevel.VERBOSE || level == LogLevel.DEBUG
            assertEquals(enabled, AILogger.isLoggingEnabled())
            val seq = request(level.name, body)
            assertEquals(if (enabled) 1 else 0, seq)
            AILogger.logResponse(level.name, "Fixture", body, seq)
            AILogger.logError(level.name, "Fixture", AssertionError("diagnostic"), seq)
            AILogger.beginRawSse(level.name, "Fixture", seq).apply {
                append("data: value")
                finish()
            }
            drain()
        }
        assertEquals(setOf("VERBOSE", "DEBUG"), counters.keys)
        assertEquals(listOf("session-DEBUG.log", "session-VERBOSE.log"), AILogger.listLogFiles().map { it.name })
        assertEquals(4, body.serializedOn.size)
        assertTrue(body.serializedOn.all { it == "ai-logger" })
    }

    @Test
    fun offAndInvalidSequenceNeverSerializeOrCreateFiles() {
        val body = ObservedBody()
        AILogger.setMinLevel(LogLevel.NONE)
        assertEquals(0, request("off", body))
        val disabled = AILogger.beginRawSse("off", "Fixture", 1)
        disabled.append("data: disabled")
        AILogger.logResponse("off", "Fixture", body, 1)
        AILogger.logError("off", "Fixture", AssertionError("off"), 1)
        AILogger.setMinLevel(LogLevel.DEBUG)
        disabled.append("data: must not revive")
        disabled.finish()
        for (seq in listOf(0, -1)) {
            AILogger.logResponse("invalid", "Fixture", body, seq)
            AILogger.logError("invalid", "Fixture", AssertionError("invalid"), seq)
            AILogger.beginRawSse("invalid", "Fixture", seq).apply {
                append("data: invalid")
                finish()
            }
        }
        drain()
        assertTrue(body.serializedOn.isEmpty())
        assertTrue(counters.isEmpty())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun queuedWorkAndOldResponsesStayInvalidAfterDisableAndReenable() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor.execute {
            blocked.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        assertTrue(blocked.await(5, TimeUnit.SECONDS))
        val body = ObservedBody()
        try {
            val old = request("lifecycle", body)
            AILogger.logResponse("lifecycle", "Fixture", body, old)
            AILogger.logError("lifecycle", "Fixture", AssertionError("queued old error"), old)
            val oldSse = AILogger.beginRawSse("lifecycle", "Fixture", old)
            oldSse.append("data: queued " + "word ".repeat(14_000))
            oldSse.append("data: buffered old chunk")
            AILogger.setMinLevel(LogLevel.INFO)
            assertEquals(0, request("lifecycle", body))
            AILogger.setMinLevel(LogLevel.DEBUG)
            oldSse.append("data: old append after reenable")
            oldSse.finish()
            AILogger.logResponse("lifecycle", "Fixture", body, old)
            AILogger.logError("lifecycle", "Fixture", AssertionError("late old error"), old)
            AILogger.beginRawSse("lifecycle", "Fixture", old).apply {
                append("data: newly opened old handle")
                finish()
            }
            assertEquals(old + 1, request("lifecycle", "new request"))
        } finally {
            release.countDown()
        }
        drain()
        assertTrue(body.serializedOn.isEmpty())
        val text = File(directory, "session-lifecycle.log").readText()
        assertFalse(text.contains("REQUEST #1"))
        assertFalse(text.contains("RESPONSE #1"))
        assertFalse(text.contains("ERROR #1"))
        assertTrue(text.contains("REQUEST #2"))
        assertTrue(text.contains("new request"))
    }

    @Test
    fun disablingDoesNotWaitForSerializationThatAlreadyStarted() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val body = ObservedBody {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val setter = Executors.newSingleThreadExecutor()
        try {
            request("started", body)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            setter.submit { AILogger.setMinLevel(LogLevel.INFO) }.get(1, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            setter.shutdownNow()
        }
        drain()
        assertTrue(File(directory, "session-started.log").readText().contains("observed body"))
    }

    @Test
    fun switchingBetweenDebugAndVerboseKeepsExistingStreamAndRawLines() {
        val seq = request("raw", "request")
        val sse = AILogger.beginRawSse("raw", "Fixture", seq)
        val lines = listOf(": heartbeat", "event: chunk", "id: 9", "data: {\"text\":\"hello\"}", "", "data: [DONE]")
        sse.append(lines.first())
        AILogger.setMinLevel(LogLevel.DEBUG)
        lines.drop(1).forEach(sse::append)
        AILogger.setMinLevel(LogLevel.VERBOSE)
        sse.finish()
        sse.finish()
        drain()
        val text = File(directory, "session-raw.log").readText()
        assertEquals(lines.joinToString("\n", postfix = "\n"), text.substringAfter("--- raw SSE ---\n"))
        assertEquals(1, text.lineSequence().count { it.contains(" RESPONSE #$seq ") })
    }

    @Test
    fun concurrentStreamsWriteAnOwnershipHeaderForEveryChunk() {
        val session = "interleaved"
        val first = request(session, "first request")
        val second = request(session, "second request")
        val expected = listOf(first, second).associateWith { seq ->
            (0..2).map { part -> "data: {\"seq\":$seq,\"part\":$part,\"text\":\"${"x ".repeat(34_000)}\"}" }
        }
        val barrier = CyclicBarrier(2)
        val callers = Executors.newFixedThreadPool(2)
        try {
            expected.map { (seq, lines) ->
                callers.submit {
                    val sse = AILogger.beginRawSse(session, "Fixture", seq)
                    lines.forEach { line ->
                        barrier.await(5, TimeUnit.SECONDS)
                        sse.append(line)
                    }
                    sse.finish()
                }
            }.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            callers.shutdownNow()
        }
        drain()
        val headers = Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}  (REQUEST|RESPONSE) #(\d+)   \[Fixture(?: / model| / stream)?\] \[call=([a-f0-9]{32}):(\d+)\]$""")
        val chunks = mutableMapOf<Int, MutableList<String>>()
        val nonces = mutableSetOf<String>()
        var current: Int? = null
        var responseHeaders = 0
        File(directory, "session-$session.log").forEachLine { line ->
            val header = headers.matchEntire(line)
            if (header != null) {
                val seq = header.groupValues[2].toInt()
                assertEquals(seq.toString(), header.groupValues[4])
                nonces += header.groupValues[3]
                current = if (header.groupValues[1] == "RESPONSE") seq else null
                if (current != null) responseHeaders++
            } else if (line.startsWith("data: ")) {
                assertNotNull("SSE chunk lacks a call ownership header", current)
                chunks.getOrPut(current!!) { mutableListOf() } += line
                current = null
            }
        }
        assertEquals(6, responseHeaders)
        assertEquals(1, nonces.size)
        assertEquals(expected, chunks)
    }

    @Test
    fun deleteAndClearKeepSequencesMonotonicForInFlightCalls() {
        val first = request("monotonic", "first")
        drain()
        assertTrue(AILogger.deleteLogFile("session-monotonic.log"))
        val second = request("monotonic", "second")
        assertEquals(first + 1, second)
        drain()
        val bytes = File(directory, "session-monotonic.log").length()
        assertEquals(bytes, AILogger.clearLogs())
        assertEquals(0L, AILogger.clearLogs())
        val third = request("monotonic", "third")
        assertEquals(second + 1, third)
        AILogger.logResponse("monotonic", "Fixture", "late first response", first)
        AILogger.logResponse("monotonic", "Fixture", "third response", third)
        drain()
        val text = File(directory, "session-monotonic.log").readText()
        assertTrue(text.contains("RESPONSE #$first"))
        assertTrue(text.contains("RESPONSE #$third"))
        assertFalse(AILogger.deleteLogFile("session-missing.log"))
    }

    @Test
    fun concurrentlyAllocatedSequencesRemainUniqueAcrossDisableAndCleanup() {
        val callers = Executors.newFixedThreadPool(4)
        val sequences = try {
            (1..20).map { callers.submit<Int> { request("counter", "concurrent request") } }
                .map { it.get(5, TimeUnit.SECONDS) }
        } finally {
            callers.shutdownNow()
        }
        assertEquals((1..20).toList(), sequences.sorted())
        drain()
        AILogger.clearLogs()
        AILogger.setMinLevel(LogLevel.INFO)
        AILogger.setMinLevel(LogLevel.DEBUG)
        val stale = ObservedBody()
        sequences.forEach { AILogger.logResponse("counter", "Fixture", stale, it) }
        assertEquals(21, request("counter", "new request"))
        drain()
        assertTrue(stale.serializedOn.isEmpty())
        val text = File(directory, "session-counter.log").readText()
        assertTrue(text.contains("REQUEST #21"))
        assertFalse(text.contains("RESPONSE #"))
    }

    @Test
    fun rawErrorCarrierAndMediaRedactionSurviveActualDiskWrites() {
        val media = "a".repeat(2_048)
        val rawBody = "{\"error\":{\"message\":\"original server error\"},\"url\":\"data:image/png;base64,$media\"}"
        val seq = request("privacy", mapOf("source" to mapOf("data" to media), "text" to "keep request"))
        AILogger.logResponse("privacy", "Fixture", mapOf("base64Data" to media, "text" to "keep response"), seq)
        AILogger.logError("privacy", "Fixture", CarrierError(rawBody), seq)
        AILogger.beginRawSse("privacy", "Fixture", seq).apply {
            append("data: {\"image\":\"data:image/png;base64,$media\"}")
            finish()
        }
        drain()
        val text = File(directory, "session-privacy.log").readText()
        assertFalse(text.contains(media))
        assertTrue(text.contains("[base64 omitted:"))
        assertTrue(text.contains("keep request"))
        assertTrue(text.contains("keep response"))
        val expectedRawBody = "{\"error\":{\"message\":\"original server error\"},\"url\":\"[base64 omitted: ${media.length + "data:image/png;base64,".length} chars]\"}"
        assertTrue(text.contains("--- error response body ---\n$expectedRawBody\n"))
        assertTrue(text.contains("ERROR #$seq   [Fixture] [call="))
    }

    @Test
    fun twentyMegabyteRotationPreservesThreeArchives() {
        val file = File(directory, "session-rotation.log")
        RandomAccessFile(file, "rw").use { it.setLength(20L * 1024 * 1024 + 1) }
        File(directory, "${file.name}.1").writeText("previous first")
        File(directory, "${file.name}.2").writeText("previous second")
        File(directory, "${file.name}.3").writeText("expired third")
        request("rotation", "new current")
        drain()
        assertTrue(file.readText().contains("new current"))
        assertEquals(20L * 1024 * 1024 + 1, File(directory, "${file.name}.1").length())
        assertEquals("previous first", File(directory, "${file.name}.2").readText())
        assertEquals("previous second", File(directory, "${file.name}.3").readText())
        assertEquals(4, AILogger.listLogFiles().size)
    }

    @Test
    fun listsAndCleanupOnlyTouchRecognizedRegularLeaves() {
        val evidence = File(temporary.newFolder("noBackup"), "evidence.bin").apply { writeText("evidence") }
        val current = File(directory, "session-safe.log").apply { writeText("current") }
        val archive = File(directory, "session-safe.log.1").apply { writeText("archive") }
        val unrelated = File(directory, "session-other.json").apply { writeText("unrelated") }
        val nested = File(directory, "session-nested.log").apply { mkdir() }
        File(nested, "keep.txt").writeText("nested evidence")
        val link = File(directory, "session-linked.log")
        Files.createSymbolicLink(link.toPath(), evidence.toPath())
        request("linked", "must not overwrite linked evidence")
        drain()
        assertEquals(listOf(current.name, archive.name), AILogger.listLogFiles().map { it.name })
        for (name in listOf("../${evidence.name}", "/session-safe.log", "session-..\\escape.log", "", ".", "..")) {
            assertThrows(IOException::class.java) { AILogger.deleteLogFile(name) }
        }
        assertThrows(IOException::class.java) { AILogger.deleteLogFile(link.name) }
        assertThrows(IOException::class.java) { AILogger.deleteLogFile(nested.name) }
        assertEquals(current.length() + archive.length(), AILogger.clearLogs())
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertTrue(unrelated.exists())
        assertTrue(nested.exists())
        assertEquals("evidence", evidence.readText())
    }

    @Test
    fun linkedOrNonDirectoryRootPropagatesFailureWithoutTouchingEvidence() {
        val outside = temporary.newFolder("outside")
        val evidence = File(outside, "session-evidence.log").apply { writeText("evidence") }
        val link = File(temporary.root, "linked-ai-logs")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        for (root in listOf(link, evidence)) {
            fields.getValue("logDir").set(AILogger, root)
            assertThrows(IOException::class.java) { AILogger.listLogFiles() }
            assertThrows(IOException::class.java) { AILogger.deleteLogFile(evidence.name) }
            assertThrows(IOException::class.java) { AILogger.clearLogs() }
        }
        assertEquals("evidence", evidence.readText())
        fields.getValue("logDir").set(AILogger, File(temporary.root, "missing"))
        assertFalse(AILogger.deleteLogFile(evidence.name))
        assertEquals(0L, AILogger.clearLogs())
        assertTrue(AILogger.listLogFiles().isEmpty())
    }

    @Test
    fun cleanupTimeoutIsAnErrorAndCancelledQueuedDeleteDoesNotRunLater() {
        val file = File(directory, "session-timeout.log").apply { writeText("keep") }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor.execute {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            val error = assertThrows(IOException::class.java) { AILogger.deleteLogFile(file.name) }
            assertTrue(error.cause is TimeoutException)
            assertTrue(file.exists())
        } finally {
            release.countDown()
        }
        drain()
        assertEquals("keep", file.readText())
    }

    @Test
    fun releaseDefaultDisablesRecordingButExplicitVerboseIsRespected() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        try {
            fields.getValue("logDir").set(AILogger, null)
            fields.getValue("levelConfigured").set(AILogger, false)
            val context = mockk<Context> {
                every { getExternalFilesDir(null) } returns temporary.root
                every { filesDir } returns temporary.root
                every { applicationInfo } returns ApplicationInfo().apply { flags = 0 }
            }
            AILogger.init(context)
            assertEquals(LogLevel.INFO, AILogger.minLevel)
            assertEquals(0, request("release", ObservedBody()))
            drain()
            fields.getValue("logDir").set(AILogger, null)
            AILogger.setMinLevel(LogLevel.VERBOSE)
            AILogger.init(context)
            assertTrue(AILogger.isLoggingEnabled())
            assertEquals(directory, AILogger.logDirectory())
        } finally {
            drain()
            unmockkObject(FileLogger)
        }
    }

    private fun request(session: String, body: Any?): Int =
        AILogger.logRequest(session, "Fixture", "model", "POST", "https://example.test", body)

    private fun drain() {
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }

    private class ObservedBody(private val beforeEntries: () -> Unit = {}) : AbstractMap<String, String>() {
        val serializedOn = CopyOnWriteArrayList<String>()
        override val entries: Set<Map.Entry<String, String>>
            get() {
                serializedOn += Thread.currentThread().name
                beforeEntries()
                return mapOf("text" to "observed body").entries
            }
    }

    private class CarrierError(override val upstreamErrorBody: String) :
        IOException("diagnostic wrapper"), UpstreamErrorBodyCarrier

    companion object {
        private fun field(name: String) = AILogger::class.java.getDeclaredField(name).apply { isAccessible = true }
    }
}
