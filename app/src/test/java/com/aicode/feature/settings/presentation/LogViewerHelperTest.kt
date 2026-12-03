package com.aicode.feature.settings.presentation

import com.aicode.core.util.AILogger
import com.aicode.core.util.FileLogger
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogViewerHelperTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var appRoot: File
    private lateinit var aiRoot: File
    private lateinit var crashRoot: File
    private val appFileName = "log-2026-11-29.txt"
    private val aiFileName = "session-synthetic.log"
    private val crashFileName = "tombstone-20261129-090000.pb"
    private val separator = "=".repeat(78)

    @Before
    fun setUp() {
        appRoot = temporary.newFolder("logs")
        aiRoot = temporary.newFolder("ai-logs")
        crashRoot = File(appRoot, "crash-traces").apply { mkdir() }
        mockkObject(FileLogger, AILogger)
        every { FileLogger.logDirectory() } returns appRoot
        every { AILogger.logDirectory() } returns aiRoot
    }

    @After
    fun tearDown() {
        Thread.interrupted()
        unmockkObject(FileLogger, AILogger)
    }

    @Test
    fun tailPaginationPreservesUtf8CrLfCrAndTrailingBlankLines() {
        val file = File(appRoot, appFileName)
        val lines = listOf("中文😀" + "界".repeat(2_730), "second", "", "fourth", "")
        for (ending in listOf("\n", "\r", "\r\n")) {
            file.writeText(lines.joinToString(ending) + ending)
            val initial = tail(maxLines = 2)
            assertEquals(lines.takeLast(2), initial.visibleLines)
            assertEquals(5, initial.totalLines)
            assertTrue(initial.hasMoreEarlier)
            assertFalse(initial.truncated)
            assertEquals(lines, tail(maxLines = 10).visibleLines)
        }
        file.writeText("one\r\ntwo\rthree\nfour")
        assertEquals(listOf("one", "two", "three", "four"), tail().visibleLines)
        file.writeText("")
        assertEquals(TailLinesResult(emptyList(), 0, false), tail())
        file.writeText("\r\n")
        assertEquals(listOf(""), tail().visibleLines)
    }

    @Test
    fun filteringKeepsOnlyTheMatchedHeadersAndTheirStackContinuations() {
        File(appRoot, appFileName).writeText(
            listOf(
                "orphan continuation",
                appLine("DEBUG", "McpClient", "[alpha] low severity"),
                "debug continuation",
                appLine("ERROR", "McpClient", "[alpha] failed"),
                "java.lang.IllegalStateException: synthetic",
                "    at synthetic.Frame.run(Frame.kt:9)",
                appLine("WARN", "McpClient", "mcp__alpha__list warning"),
                "warn continuation",
                appLine("ERROR", "McpClient", "[beta] other server"),
                "beta continuation",
                appLine("ERROR", "Other", "[alpha] wrong tag"),
                "other continuation"
            ).joinToString("\r\n", postfix = "\r\n")
        )
        val errors = tail("alpha", LogLevelFilter.ERROR, "mcpclient", 100)
        assertEquals(
            listOf(
                appLine("ERROR", "McpClient", "[alpha] failed"),
                "java.lang.IllegalStateException: synthetic",
                "    at synthetic.Frame.run(Frame.kt:9)"
            ), errors.visibleLines
        )
        assertEquals(3, errors.totalLines)
        val warnings = tail("alpha", LogLevelFilter.WARN_PLUS, "McpClient", 2)
        assertEquals(listOf(appLine("WARN", "McpClient", "mcp__alpha__list warning"), "warn continuation"), warnings.visibleLines)
        assertEquals(5, warnings.totalLines)
        assertTrue(warnings.hasMoreEarlier)
        assertFalse(warnings.truncated)
        assertEquals(0, tail("missing", LogLevelFilter.INFO_PLUS).totalLines)
    }

    @Test
    fun lineAndPreviewBudgetsApplyToBothFilteredAndUnfilteredReads() {
        val file = File(appRoot, appFileName)
        file.bufferedWriter().use { writer ->
            writer.append(appLine("ERROR", "Budget", "huge "))
            repeat(300_000) { writer.append('界') }
            writer.append("\nlast\n")
        }
        for (result in listOf(tail(), tail(level = LogLevelFilter.ERROR, tag = "Budget"))) {
            assertEquals(2, result.totalLines)
            assertEquals("last", result.visibleLines.last())
            assertTrue(result.truncated)
            assertTrue(result.visibleLines.first().length < 66_000)
            assertTrue(result.visibleLines.first().contains("已截断"))
            assertFalse(result.visibleLines.joinToString("\n").contains('\uFFFD'))
        }
        file.bufferedWriter().use { writer ->
            writer.append(appLine("ERROR", "Budget", "start")).append('\n')
            repeat(2_000) { writer.append("word ".repeat(300)).append('\n') }
        }
        for (result in listOf(tail(maxLines = 10_000), tail(level = LogLevelFilter.ERROR, maxLines = 10_000))) {
            assertEquals(2_001, result.totalLines)
            assertTrue(result.visibleLines.sumOf { it.length + 1 } <= LogViewerUiState.MAX_PREVIEW_CHARS)
            assertTrue(result.hasMoreEarlier)
            assertTrue(result.truncated)
        }
    }

    @Test
    fun oversizedFileIsReadFromABoundedTailWindow() {
        val file = File(appRoot, appFileName)
        RandomAccessFile(file, "rw").use { output ->
            output.setLength(40L * 1024 * 1024)
            output.seek(output.length())
            output.write("\r\nlatest 😀\r\n".toByteArray(Charsets.UTF_8))
        }
        val result = tail(maxLines = 1)
        assertEquals(listOf("latest 😀"), result.visibleLines)
        assertTrue(result.truncated)
        assertTrue(result.hasMoreEarlier)
    }

    @Test
    fun indexAssociatesInterleavedSseChunksByCallAndKeepsRestartEpochsSeparate() {
        File(aiRoot, aiFileName).writeText(
            request(1, "processA", "request A") +
                request(2, "processA", "request B") +
                response(1, "processA", "data: chunk A1", stream = true) +
                response(2, "processA", "data: chunk B1", stream = true) +
                response(1, "processA", "data: chunk A2\ndata: [DONE]", stream = true) +
                request(1, "processB", "request after restart") +
                response(1, "processB", "restart response")
        )
        val blocks = LogViewerHelper.indexAiLogFile(aiFileName)
        assertEquals(3, blocks.size)
        assertEquals(listOf(1, 2, 1), blocks.map { it.seq })
        assertEquals(3, blocks.map { it.id }.toSet().size)
        assertTrue(blocks.all { it.fileIdentity.isNotBlank() })
        assertEquals(blocks.map { it.id }, LogViewerHelper.indexAiLogFile(aiFileName).map { it.id })
        assertEquals(3, blocks.first().byteRanges.size)
        assertTrue(blocks.first().isStream)
        val a = LogViewerHelper.readAiBlockDetail(aiFileName, blocks[0])
        assertEquals("request A", a.requestBody)
        assertEquals("data: chunk A1\ndata: chunk A2\ndata: [DONE]", a.responseBody)
        assertFalse(a.rawText.contains("request B"))
        assertFalse(a.rawText.contains("chunk B1"))
        assertFalse(a.rawText.contains("restart response"))
        assertFalse(a.truncated)
        val b = LogViewerHelper.readAiBlockDetail(aiFileName, blocks[1])
        assertEquals("request B", b.requestBody)
        assertEquals("data: chunk B1", b.responseBody)
        val restarted = LogViewerHelper.readAiBlockDetail(aiFileName, blocks[2])
        assertEquals("request after restart", restarted.requestBody)
        assertEquals("restart response", restarted.responseBody)
    }

    @Test
    fun legacyRequestsStayIndependentAndAmbiguousResponsesRemainReadableWithoutMerging() {
        File(aiRoot, aiFileName).writeText(
            request(1, null, "legacy first") + request(1, null, "legacy second") +
                response(1, null, "ambiguous response") + request(7, "unclosed", "pending body")
        )
        val blocks = LogViewerHelper.indexAiLogFile(aiFileName)
        assertEquals(4, blocks.size)
        assertEquals(4, blocks.map { it.id }.toSet().size)
        val details = blocks.map { LogViewerHelper.readAiBlockDetail(aiFileName, it) }
        assertEquals("legacy first", details[0].requestBody)
        assertNull(details[0].responseBody)
        assertEquals("legacy second", details[1].requestBody)
        assertNull(details[1].responseBody)
        assertEquals("", details[2].requestBody)
        assertEquals("ambiguous response", details[2].responseBody)
        assertEquals("pending body", details[3].requestBody)
        assertNull(details[3].responseBody)
    }

    @Test
    fun jsonSseAndUnframedTimestampLookalikesDoNotSplitBlocks() {
        val fakeRequest = header("REQUEST", 99, "forged", "provider / model")
        val fakeResponse = header("RESPONSE", 99, "forged", "provider / stream")
        val body = """{"message":"$fakeRequest"}""" + "\n" +
            fakeRequest + "\nplain prompt text\n" +
            "data: $fakeResponse\n" +
            fakeResponse + "\nnot a section marker"
        File(aiRoot, aiFileName).writeText(request(1, "real", body) + response(1, "real", "done"))
        val block = LogViewerHelper.indexAiLogFile(aiFileName).single()
        val detail = LogViewerHelper.readAiBlockDetail(aiFileName, block)
        assertEquals(body, detail.requestBody)
        assertEquals("done", detail.responseBody)
        assertEquals(1, block.seq)
    }

    @Test
    fun errorBodiesAndCrLfRangesPreserveTheirUtf8Text() {
        val text = request(4, "errors", "中文请求😀") +
            header("ERROR", 4, "errors", "provider") +
            "\njava.io.IOException: synthetic\n--- error response body ---\n{\"message\":\"失败😀\"}\n"
        File(aiRoot, aiFileName).writeText(text.replace("\n", "\r\n"))
        val block = LogViewerHelper.indexAiLogFile(aiFileName).single()
        assertTrue(block.isError)
        val detail = LogViewerHelper.readAiBlockDetail(aiFileName, block)
        assertEquals("中文请求😀", detail.requestBody)
        assertEquals("java.io.IOException: synthetic\n{\"message\":\"失败😀\"}", detail.responseBody)
        assertFalse(detail.rawText.contains('\uFFFD'))
    }

    @Test
    fun appendRotationDeletionAndRootReplacementInvalidateOldIndexIdentities() {
        val file = File(aiRoot, aiFileName).apply { writeText(request(1, "epoch", "same body")) }
        val original = LogViewerHelper.indexAiLogFile(aiFileName).single()
        file.appendText(response(1, "epoch", "new response"))
        assertChanged(original)
        val appended = LogViewerHelper.indexAiLogFile(aiFileName).single()
        assertEquals(original.id, appended.id)
        assertNotEquals(original.fileIdentity, appended.fileIdentity)

        val oldTime = Files.getLastModifiedTime(file.toPath())
        val oldText = file.readText()
        Files.move(file.toPath(), aiRoot.resolve("session-previous.log").toPath())
        file.writeText(oldText)
        Files.setLastModifiedTime(file.toPath(), oldTime)
        assertChanged(appended)
        val rotated = LogViewerHelper.indexAiLogFile(aiFileName).single()
        assertNotEquals(appended.id, rotated.id)

        val replacement = temporary.newFolder("replacement-ai")
        File(replacement, aiFileName).writeText(oldText)
        every { AILogger.logDirectory() } returns replacement
        assertChanged(rotated)
        every { AILogger.logDirectory() } returns aiRoot
        Files.delete(file.toPath())
        assertChanged(rotated)
    }

    @Test
    fun detailsEnforceTheCombinedCharacterAndAggregateRangeBudgets() {
        val file = File(aiRoot, aiFileName)
        file.bufferedWriter().use { writer ->
            writer.append(request(1, "large", "start"))
            repeat(450) { part ->
                writer.append(response(1, "large", "data: part $part " + "界😀".repeat(1_000), stream = true))
                writer.append(response(2, "other", "interleaved $part", stream = true))
            }
        }
        val block = LogViewerHelper.indexAiLogFile(aiFileName).first { it.seq == 1 }
        assertTrue(block.byteRanges.size <= 256)
        assertTrue(block.approxBytes > block.byteRanges.sumOf { it.last - it.first + 1 })
        val detail = LogViewerHelper.readAiBlockDetail(aiFileName, block)
        assertTrue(detail.truncated)
        assertTrue(detail.rawText.length + detail.requestBody.length + detail.responseBody.orEmpty().length <= LogViewerUiState.MAX_DETAIL_CHARS)
        assertFalse(detail.rawText.contains("interleaved"))
        assertFalse(detail.rawText.contains('\uFFFD'))

        val invalid = block.copy(byteRanges = listOf(0L..file.length()))
        assertThrows(IOException::class.java) { LogViewerHelper.readAiBlockDetail(aiFileName, invalid) }
        val overlapping = block.copy(byteRanges = listOf(0L..10L, 5L..15L))
        assertThrows(IOException::class.java) { LogViewerHelper.readAiBlockDetail(aiFileName, overlapping) }
        val longSingle = block.copy(byteRanges = listOf(0L until file.length()), approxBytes = file.length())
        val single = LogViewerHelper.readAiBlockDetail(aiFileName, longSingle)
        assertTrue(single.truncated)
        assertTrue(single.rawText.length + single.requestBody.length + single.responseBody.orEmpty().length <= LogViewerUiState.MAX_DETAIL_CHARS)
    }

    @Test
    fun detailByteBudgetDoesNotProducePartialUtf8CharactersOrReadAnEntireHugeLine() {
        val file = File(aiRoot, aiFileName)
        file.bufferedWriter().use { writer ->
            writer.append(request(1, "one-line", ""))
            repeat(2_000_000) { writer.append("😀界") }
        }
        val block = LogViewerHelper.indexAiLogFile(aiFileName).single()
        val detail = LogViewerHelper.readAiBlockDetail(aiFileName, block)
        assertTrue(detail.truncated)
        assertTrue(detail.rawText.length < 70_000)
        assertFalse(detail.rawText.contains('\uFFFD'))
    }

    @Test
    fun indexKeepsAtMostTheNewestThousandBlocks() {
        File(aiRoot, aiFileName).bufferedWriter().use { writer ->
            for (seq in 1..1_105) writer.append(request(seq, "bounded-index", "body $seq"))
        }
        val blocks = LogViewerHelper.indexAiLogFile(aiFileName)
        assertEquals(1_000, blocks.size)
        assertEquals(106, blocks.first().seq)
        assertEquals(1_105, blocks.last().seq)
        assertTrue(blocks.sumOf { it.byteRanges.size } <= 8192)
    }

    @Test
    fun fileListingAllowsOnlyLoggerNamesAndRegularLeavesAndSortsNewestFirst() {
        val old = File(appRoot, "log-2026-11-28.txt").apply { writeText("old") }
        val recent = File(appRoot, appFileName).apply { writeText("recent") }
        Files.setLastModifiedTime(old.toPath(), FileTime.fromMillis(1_000))
        Files.setLastModifiedTime(recent.toPath(), FileTime.fromMillis(2_000))
        File(appRoot, "log-secret.txt").writeText("ignored")
        File(appRoot, "log-2026-11-27.txt").mkdir()
        val outside = temporary.newFile("outside.txt").apply { writeText("outside synthetic text") }
        Files.createSymbolicLink(appRoot.resolve("log-2026-11-26.txt").toPath(), outside.toPath())
        val items = LogViewerHelper.listFiles(LogSourceTab.APP)
        assertEquals(listOf(appFileName, old.name), items.map { it.fileName })
        assertTrue(items.all { it.identity.length == 64 })
        File(aiRoot, "session-safe.log.1").writeText("archive")
        File(aiRoot, "session-.log").writeText("empty session ID")
        File(aiRoot, "session-safe.log.4").writeText("not supported")
        assertEquals(setOf("session-safe.log.1", "session-.log"), LogViewerHelper.listFiles(LogSourceTab.AI).map { it.fileName }.toSet())
    }

    @Test
    fun traversalAbsolutePathsLeafSymlinksAndSourceRootSymlinksAreRejected() {
        File(appRoot, appFileName).writeText("inside")
        for (name in listOf("../$appFileName", "/$appFileName", "sub/$appFileName", "..\\$appFileName", "$appFileName\u0000")) {
            assertThrows(IOException::class.java) { tail(fileName = name) }
        }
        val outside = temporary.newFile("synthetic-outside.txt").apply { writeText("outside") }
        val link = appRoot.resolve("log-2026-11-27.txt").toPath()
        Files.createSymbolicLink(link, outside.toPath())
        assertThrows(IOException::class.java) { tail(fileName = link.fileName.toString()) }
        val rootLink = temporary.root.resolve("logs-link").toPath()
        Files.createSymbolicLink(rootLink, appRoot.toPath())
        every { FileLogger.logDirectory() } returns rootLink.toFile()
        assertThrows(IOException::class.java) { LogViewerHelper.listFiles(LogSourceTab.APP) }
        assertThrows(IOException::class.java) { tail() }
        every { FileLogger.logDirectory() } returns appRoot
        Files.delete(crashRoot.toPath())
        Files.createSymbolicLink(crashRoot.toPath(), aiRoot.toPath())
        assertThrows(IOException::class.java) { LogViewerHelper.listFiles(LogSourceTab.CRASH) }
    }

    @Test
    fun crashParsingRejectsOversizedAndMalformedProtobufWithBoundedText() {
        val file = File(crashRoot, crashFileName)
        file.writeBytes(byteArrayOf(0xff.toByte()))
        val malformed = LogViewerHelper.readCrashTraceText(crashFileName)
        assertTrue(malformed.truncated)
        assertTrue(malformed.visibleLines.single().contains("无法解析"))
        RandomAccessFile(file, "rw").use { it.setLength(2L * 1024 * 1024) }
        val huge = LogViewerHelper.readCrashTraceText(crashFileName)
        assertTrue(huge.truncated)
        assertTrue(huge.visibleLines.single().contains("超过 1 MiB"))
        file.writeBytes(byteArrayOf(0x08, 0x01, 0x28, 0x7b, 0x30, 0x7b))
        val valid = LogViewerHelper.readCrashTraceText(crashFileName)
        assertFalse(valid.truncated)
        assertTrue(valid.visibleLines.joinToString("\n").contains("pid=123 tid=123"))
        val txtName = crashFileName.removeSuffix(".pb") + ".txt"
        File(crashRoot, txtName).writeText("text trace\r\nframe 😀\r\n")
        assertEquals(listOf("text trace", "frame 😀"), LogViewerHelper.readCrashTraceText(txtName).visibleLines)
    }

    @Test
    fun cancellationStopsListingReadingIndexingAndParsing() {
        File(appRoot, appFileName).writeText("synthetic")
        File(aiRoot, aiFileName).writeText(request(1, "cancel", "synthetic"))
        Thread.currentThread().interrupt()
        try {
            assertThrows(InterruptedIOException::class.java) { tail() }
            assertThrows(InterruptedIOException::class.java) { LogViewerHelper.listFiles(LogSourceTab.APP) }
            assertThrows(InterruptedIOException::class.java) { LogViewerHelper.indexAiLogFile(aiFileName) }
            assertThrows(InterruptedIOException::class.java) { LogViewerHelper.parseSingleAiBlockText("synthetic") }
        } finally {
            Thread.interrupted()
        }
    }

    private fun tail(
        server: String? = null,
        level: LogLevelFilter = LogLevelFilter.ALL,
        tag: String? = null,
        maxLines: Int = 100,
        fileName: String = appFileName
    ) = LogViewerHelper.readFilteredAppLogTail(fileName, server, level, tag, maxLines)

    private fun assertChanged(block: AiLogBlock) {
        val failure = assertThrows(LogViewerHelper.SourceChangedException::class.java) {
            LogViewerHelper.readAiBlockDetail(aiFileName, block)
        }
        assertTrue(failure.message.orEmpty().startsWith("LOG_SOURCE_CHANGED"))
    }

    private fun appLine(level: String, tag: String, message: String) = "2026-11-29 09:00:00.000 $level [$tag] $message"

    private fun header(kind: String, seq: Int, nonce: String?, provider: String): String =
        "2026-11-29 09:00:00.000  $kind #$seq   [$provider]" + (nonce?.let { " [call=$it:$seq]" } ?: "")

    private fun request(seq: Int, nonce: String?, body: String): String =
        "\n$separator\n" + header("REQUEST", seq, nonce, "provider / model") +
            "\nPOST https://synthetic.invalid/v1/messages\n--- request body ---\n$body\n"

    private fun response(seq: Int, nonce: String?, body: String, stream: Boolean = false): String =
        header("RESPONSE", seq, nonce, if (stream) "provider / stream" else "provider") +
            (if (stream) "\n--- raw SSE ---\n" else "\n--- response body ---\n") + "$body\n"
}
