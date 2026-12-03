package com.aicode.feature.settings.presentation

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.aicode.core.util.AILogger
import com.aicode.core.util.BoundedLineReader
import com.aicode.core.util.FileLogger
import com.aicode.core.util.LINE_TRUNCATED_NOTE
import com.aicode.core.util.MAX_STREAM_LINE_CHARS
import com.aicode.core.util.MediaRedactor
import com.aicode.core.util.TombstoneParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.PushbackInputStream
import java.io.StringReader
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object LogViewerHelper {
    private const val MAX_SCAN_BYTES = 32L * 1024 * 1024
    private const val MAX_DETAIL_READ_BYTES = 4L * 1024 * 1024
    private const val MAX_CRASH_PB_BYTES = 1024 * 1024
    private const val MAX_DIRECTORY_ENTRIES = 4096
    private const val MAX_BLOCK_RANGES = 256
    private const val MAX_INDEX_RANGES = 8192
    private const val MAX_EXPORT_FILES = 128
    private const val MAX_EXPORT_READ_BYTES = 64L * 1024 * 1024
    private const val MAX_EXPORT_BYTES = 32L * 1024 * 1024
    private const val DETAIL_RAW_CHARS = LogViewerUiState.MAX_DETAIL_CHARS / 2
    private const val TRUNCATED_NOTE = "[… 内容已达到读取上限，已截断 …]"
    private val separator = "=".repeat(78)
    private val appName = Regex("log-[0-9]{4}-[0-9]{2}-[0-9]{2}\\.txt")
    private val aiName = Regex("session-[A-Za-z0-9_-]*\\.log(?:\\.[1-3])?")
    private val crashName = Regex("tombstone-[0-9]{8}-[0-9]{6}\\.(?:pb|txt)")
    private val standardLine = Regex(
        """^[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3} (VERBOSE|DEBUG|INFO|WARN|ERROR) \[([^\]\r\n]*)\] (.*)$"""
    )
    private val aiHeader = Regex(
        """^([0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3})  (REQUEST|RESPONSE|ERROR) #([1-9][0-9]{0,9}) {1,3}\[([^\]\r\n]{1,512})\](?: \[call=([A-Za-z0-9._-]{1,128}):([1-9][0-9]{0,9})\])?$"""
    )
    private val methodLine = Regex("(?:GET|POST|PUT|PATCH|DELETE|HEAD|OPTIONS|CONNECT|TRACE) [^\\r\\n ]{1,4096}")
    private val exceptionLine = Regex("(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)+[A-Za-z_$][A-Za-z0-9_$]*(?::.*)?")

    internal class SourceChangedException(cause: Throwable? = null) : IOException(
        "LOG_SOURCE_CHANGED: 日志文件已变化，请刷新后重试", cause
    )

    fun listFiles(source: LogSourceTab): List<LogFileItem> {
        checkInterrupted()
        val root = captureRoot(source) ?: return emptyList()
        val result = ArrayList<LogFileItem>()
        Files.newDirectoryStream(root.path).use { entries ->
            var count = 0
            for (path in entries) {
                checkInterrupted()
                if (++count > MAX_DIRECTORY_ENTRIES) throw IOException("日志目录项目过多")
                val name = path.fileName.toString()
                if (!validName(source, name)) continue
                val attributes = try {
                    attributes(path)
                } catch (_: NoSuchFileException) {
                    continue
                }
                if (!attributes.isRegularFile || attributes.isSymbolicLink) continue
                val snapshot = Snapshot(root, name, attributes)
                snapshot.verify()
                result += LogFileItem(
                    fileName = name,
                    displayName = when (source) {
                        LogSourceTab.APP -> name.removePrefix("log-").removeSuffix(".txt")
                        LogSourceTab.AI -> name.removePrefix("session-").removeSuffix(".log")
                        LogSourceTab.CRASH -> name
                    },
                    sizeBytes = attributes.size(),
                    lastModified = attributes.lastModifiedTime().toMillis(),
                    subLabel = if (name.endsWith(".pb")) "tombstone protobuf" else null,
                    identity = snapshot.identity
                )
            }
        }
        root.verify()
        return result.sortedWith(compareByDescending<LogFileItem> { it.lastModified }.thenByDescending { it.fileName })
    }

    fun readFilteredAppLogTail(
        fileName: String,
        mcpServerName: String?,
        levelFilter: LogLevelFilter,
        tagFilter: String?,
        maxLines: Int
    ): TailLinesResult = withSnapshot(LogSourceTab.APP, fileName) { snapshot, channel ->
        val limit = maxLines.coerceIn(1, LogViewerUiState.MAX_LOG_LINES)
        if (mcpServerName.isNullOrBlank() && tagFilter.isNullOrBlank() && levelFilter == LogLevelFilter.ALL) {
            readTail(snapshot, channel, limit)
        } else {
            val start = (snapshot.size - MAX_SCAN_BYTES).coerceAtLeast(0L)
            val ring = LineRing(limit)
            var keepContinuation = false
            BoundedLineReader(InputStreamReader(rangeInput(channel, start, snapshot.size), Charsets.UTF_8)).use { reader ->
                if (start > 0) reader.readLine()
                while (true) {
                    checkInterrupted()
                    val line = reader.readLine() ?: break
                    val match = standardLine.matchEntire(line.text)
                    if (match != null) {
                        val level = match.groupValues[1]
                        val tag = match.groupValues[2]
                        val passLevel = when (levelFilter) {
                            LogLevelFilter.ALL -> true
                            LogLevelFilter.ERROR -> level == "ERROR"
                            LogLevelFilter.WARN_PLUS -> level == "WARN" || level == "ERROR"
                            LogLevelFilter.INFO_PLUS -> level == "INFO" || level == "WARN" || level == "ERROR"
                        }
                        val passTag = tagFilter.isNullOrBlank() || tag.equals(tagFilter, ignoreCase = true)
                        val passMcp = mcpServerName.isNullOrBlank() || (
                            tag.startsWith("Mcp") && (
                                line.text.contains("[$mcpServerName]") || line.text.contains("mcp__${mcpServerName}__")
                                )
                            )
                        keepContinuation = passLevel && passTag && passMcp
                    }
                    if (keepContinuation) ring.add(line.text, line.truncated)
                }
            }
            ring.result(sourceTruncated = start > 0)
        }
    }

    fun indexAiLogFile(fileName: String): List<AiLogBlock> = withSnapshot(LogSourceTab.AI, fileName) { snapshot, channel ->
        val start = (snapshot.size - MAX_SCAN_BYTES).coerceAtLeast(0L)
        val index = AiIndex(snapshot)
        OffsetLineReader(rangeInput(channel, start, snapshot.size), start).use { reader ->
            if (start > 0) reader.readLine()
            val cursor = LineCursor(reader)
            var previous = ""
            var previousStart = start
            var active: IndexBlock? = null
            var segmentStart = 0L
            while (true) {
                checkInterrupted()
                val line = cursor.next() ?: break
                val header = if (!line.truncated) parseHeader(line.text) else null
                val structural = header != null && when (header.kind) {
                    "REQUEST" -> previous == separator && methodLine.matches(cursor.peek(0)?.text.orEmpty()) &&
                        cursor.peek(1)?.text == "--- request body ---"
                    "RESPONSE" -> cursor.peek(0)?.text in setOf("--- response body ---", "--- raw SSE ---")
                    else -> exceptionLine.matches(cursor.peek(0)?.text.orEmpty()) ||
                        cursor.peek(0)?.text == "--- error response body ---"
                }
                if (structural && header != null) {
                    val end = if (header.kind == "REQUEST" && previous == separator) previousStart else line.start
                    active?.let { index.addSpan(it, segmentStart, end) }
                    active = index.start(header, line.start, cursor.peek(0)?.text.orEmpty())
                    segmentStart = line.start
                }
                previous = if (line.truncated) "" else line.text
                previousStart = line.start
            }
            active?.let { index.addSpan(it, segmentStart, snapshot.size) }
        }
        index.build()
    }

    fun readAiBlockDetail(fileName: String, block: AiLogBlock): AiLogDetail =
        withSnapshot(LogSourceTab.AI, fileName, block.fileIdentity) { snapshot, channel ->
            val ranges = block.byteRanges.take(MAX_BLOCK_RANGES)
            var previousEnd = -1L
            var indexedBytes = 0L
            for (range in ranges) {
                if (range.first < 0 || range.last < range.first || range.last >= snapshot.size || range.first <= previousEnd) {
                    throw IOException("AI 日志字节区间无效")
                }
                previousEnd = range.last
                indexedBytes += range.last - range.first + 1
            }
            var truncated = block.byteRanges.size > MAX_BLOCK_RANGES || block.approxBytes > indexedBytes
            var remainingBytes = MAX_DETAIL_READ_BYTES
            val raw = StringBuilder()
            for ((rangeIndex, range) in ranges.withIndex()) {
                checkInterrupted()
                if (remainingBytes <= 0 || raw.length >= DETAIL_RAW_CHARS) {
                    truncated = true
                    break
                }
                val length = range.last - range.first + 1
                val bytes = minOf(length, remainingBytes)
                val end = if (bytes < length) utf8Boundary(channel, range.first, range.first + bytes) else range.first + bytes
                val input = rangeInput(channel, range.first, end)
                BoundedLineReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        checkInterrupted()
                        val line = reader.readLine() ?: break
                        val value = displayLine(line.text, line.truncated)
                        if (!appendBounded(raw, value + "\n", DETAIL_RAW_CHARS)) {
                            truncated = true
                            break
                        }
                        truncated = truncated || line.truncated
                    }
                }
                remainingBytes -= input.consumed
                if (bytes < length || (raw.length >= DETAIL_RAW_CHARS && rangeIndex < ranges.lastIndex)) truncated = true
            }
            if (truncated) appendTruncation(raw, DETAIL_RAW_CHARS)
            parseSingleAiBlockText(raw.toString()).let { it.copy(truncated = truncated || it.truncated) }
        }

    fun readCrashTraceText(fileName: String): TailLinesResult = withSnapshot(LogSourceTab.CRASH, fileName) { snapshot, channel ->
        crashText(snapshot, channel)
    }

    fun buildShareSingleFileIntent(
        context: Context,
        source: LogSourceTab,
        fileName: String,
        includeRawCrash: Boolean = false
    ): Intent {
        val snapshot = captureSnapshot(source, fileName)
        val workspace = ExportWorkspace(context)
        try {
            val rawPb = source == LogSourceTab.CRASH && fileName.endsWith(".pb") && includeRawCrash
            val outputName = if (source == LogSourceTab.CRASH && fileName.endsWith(".pb") && !rawPb) {
                "$fileName.parsed.txt"
            } else fileName
            val file = workspace.createFile(outputName)
            val budget = ExportBudget()
            workspace.openOutput(file).use { output ->
                exportSnapshot(snapshot, output, budget, rawPb)
            }
            snapshot.verify()
            workspace.verify()
            val intent = createShareIntent(context, file, if (rawPb) "application/octet-stream" else "text/plain")
            snapshot.verify()
            workspace.verify()
            return intent
        } catch (failure: Throwable) {
            workspace.cleanup(failure)
            throw failure
        }
    }

    fun buildShareAllZipIntent(context: Context, includeRawCrash: Boolean = false): Intent? {
        val files = LogSourceTab.entries.flatMap { source -> listFiles(source).map { source to it } }
        if (files.isEmpty()) return null
        val entryCount = files.size + if (includeRawCrash) files.count { (source, item) ->
            source == LogSourceTab.CRASH && item.fileName.endsWith(".pb")
        } else 0
        if (entryCount > MAX_EXPORT_FILES) throw IOException("导出文件数超过 $MAX_EXPORT_FILES 个")
        val snapshots = files.map { (source, file) -> captureSnapshot(source, file.fileName, file.identity) }
        val workspace = ExportWorkspace(context)
        try {
            val zipFile = workspace.createFile("ajiu-logs.zip")
            val budget = ExportBudget()
            ZipOutputStream(workspace.openOutput(zipFile)).use { zip ->
                for (snapshot in snapshots) {
                    checkInterrupted()
                    val folder = when (snapshot.root.source) {
                        LogSourceTab.APP -> "app"
                        LogSourceTab.AI -> "ai"
                        LogSourceTab.CRASH -> "crash"
                    }
                    val pb = snapshot.root.source == LogSourceTab.CRASH && snapshot.name.endsWith(".pb")
                    val entryName = if (pb) "$folder/${snapshot.name}.parsed.txt" else "$folder/${snapshot.name}"
                    zip.putNextEntry(ZipEntry(entryName))
                    exportSnapshot(snapshot, zip, budget, rawPb = false)
                    zip.closeEntry()
                    if (pb && includeRawCrash) {
                        zip.putNextEntry(ZipEntry("$folder/${snapshot.name}"))
                        exportSnapshot(snapshot, zip, budget, rawPb = true)
                        zip.closeEntry()
                    }
                }
            }
            snapshots.forEach { it.verify() }
            workspace.verify()
            val intent = createShareIntent(context, zipFile, "application/zip")
            snapshots.forEach { it.verify() }
            workspace.verify()
            return intent
        } catch (failure: Throwable) {
            workspace.cleanup(failure)
            throw failure
        }
    }

    internal fun parseSingleAiBlockText(raw: String): AiLogDetail {
        val clipped = safePrefix(raw, DETAIL_RAW_CHARS)
        var truncated = clipped.length < raw.length
        val request = StringBuilder()
        var response: StringBuilder? = null
        var inRequest = false
        var inResponse = false
        var previous = ""
        var bodyChars = 0
        fun appendBody(target: StringBuilder, line: String) {
            val remaining = LogViewerUiState.MAX_DETAIL_CHARS - clipped.length - bodyChars
            val before = target.length
            if (!appendBounded(target, line + "\n", target.length + remaining.coerceAtLeast(0))) truncated = true
            bodyChars += target.length - before
        }
        BoundedLineReader(StringReader(clipped)).use { reader ->
            val cursor = ArrayDeque<String>()
            fun peek(): String? {
                if (cursor.isEmpty()) {
                    val line = reader.readLine() ?: return null
                    truncated = truncated || line.truncated
                    cursor.addLast(displayLine(line.text, line.truncated))
                }
                return cursor.peekFirst()
            }
            while (true) {
                checkInterrupted()
                val line = if (cursor.isNotEmpty()) cursor.removeFirst() else {
                    val value = reader.readLine() ?: break
                    truncated = truncated || value.truncated
                    displayLine(value.text, value.truncated)
                }
                val header = parseHeader(line)
                if (header?.kind == "REQUEST" && (previous == separator || (!inRequest && !inResponse))) {
                    inRequest = false
                    inResponse = false
                } else if (header != null && header.kind != "REQUEST" && (
                        peek() in setOf("--- response body ---", "--- raw SSE ---", "--- error response body ---") ||
                            (header.kind == "ERROR" && exceptionLine.matches(peek().orEmpty()))
                        )) {
                    inRequest = false
                    inResponse = true
                    if (response == null) response = StringBuilder()
                } else if (inResponse) {
                    if (line !in setOf("--- response body ---", "--- raw SSE ---", "--- error response body ---")) {
                        response?.let { appendBody(it, line) }
                    }
                } else if (line == "--- request body ---" && !inResponse) {
                    inRequest = true
                } else if (inRequest) {
                    appendBody(request, line)
                }
                previous = line
            }
        }
        return AiLogDetail(
            requestBody = request.toString().trimEnd(),
            responseBody = response?.toString()?.trimEnd(),
            rawText = clipped,
            truncated = truncated
        )
    }

    private fun readTail(snapshot: Snapshot, channel: SeekableByteChannel, maxLines: Int): TailLinesResult {
        val start = (snapshot.size - MAX_SCAN_BYTES).coerceAtLeast(0L)
        val positions = ArrayDeque<Long>()
        var total = 0
        OffsetLineReader(rangeInput(channel, start, snapshot.size), start, prefixBytes = 0).use { reader ->
            if (start > 0) reader.readLine()
            while (true) {
                checkInterrupted()
                val line = reader.readLine() ?: break
                total++
                positions.addLast(line.start)
                if (positions.size > maxLines) positions.removeFirst()
            }
        }
        val tailStart = positions.peekFirst() ?: snapshot.size
        val ring = LineRing(maxLines)
        BoundedLineReader(InputStreamReader(rangeInput(channel, tailStart, snapshot.size), Charsets.UTF_8)).use { reader ->
            while (true) {
                checkInterrupted()
                val line = reader.readLine() ?: break
                ring.add(line.text, line.truncated)
            }
        }
        return ring.result(sourceTruncated = start > 0).copy(
            totalLines = total,
            hasMoreEarlier = start > 0 || total > ring.size
        )
    }

    private fun crashText(snapshot: Snapshot, channel: SeekableByteChannel): TailLinesResult {
        if (!snapshot.name.endsWith(".pb")) return readTail(snapshot, channel, LogViewerUiState.MAX_LOG_LINES)
        if (snapshot.size > MAX_CRASH_PB_BYTES) return TailLinesResult(
            listOf("[tombstone protobuf 超过 1 MiB 解析上限，未读取原始内容]"), 1, false, true
        )
        val bytes = ByteArray(snapshot.size.toInt())
        val input = rangeInput(channel, 0, snapshot.size)
        var offset = 0
        while (offset < bytes.size) {
            checkInterrupted()
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) throw SourceChangedException()
            offset += count
        }
        checkInterrupted()
        val text = if (bytes.isEmpty()) null else TombstoneParser.parse(bytes)
        checkInterrupted()
        if (text == null) return TailLinesResult(
            listOf("[无法解析 tombstone protobuf：${snapshot.name}，${snapshot.size} bytes]"), 1, false, true
        )
        val ring = LineRing(LogViewerUiState.MAX_LOG_LINES)
        BoundedLineReader(StringReader(text)).use { reader ->
            while (true) {
                checkInterrupted()
                val line = reader.readLine() ?: break
                ring.add(line.text, line.truncated)
            }
        }
        return ring.result(sourceTruncated = text.contains("渲染文本超限已截断"))
    }

    private class LineRing(private val maxLines: Int) {
        private val lines = ArrayDeque<String>()
        private var chars = 0
        private var total = 0
        private var truncated = false
        val size: Int get() = lines.size

        fun add(text: String, lineTruncated: Boolean) {
            total++
            truncated = truncated || lineTruncated
            val line = displayLine(text, lineTruncated)
            lines.addLast(line)
            chars += line.length + 1
            while (lines.size > maxLines || chars > LogViewerUiState.MAX_PREVIEW_CHARS) {
                chars -= lines.removeFirst().length + 1
            }
        }

        fun result(sourceTruncated: Boolean) = TailLinesResult(
            visibleLines = lines.toList(),
            totalLines = total,
            hasMoreEarlier = sourceTruncated || total > lines.size,
            truncated = sourceTruncated || truncated || (total > lines.size && lines.size < maxLines)
        )
    }

    private data class Header(val time: String, val kind: String, val seq: Int, val provider: String, val call: String?)

    private fun parseHeader(line: String): Header? {
        val match = aiHeader.matchEntire(line) ?: return null
        val seq = match.groupValues[3].toIntOrNull() ?: return null
        val markerSeq = match.groupValues[6]
        if (markerSeq.isNotEmpty() && markerSeq.toIntOrNull() != seq) return null
        return Header(
            match.groupValues[1], match.groupValues[2], seq, match.groupValues[4],
            match.groupValues[5].takeIf { it.isNotEmpty() }?.let { "$it:$seq" }
        )
    }

    private class IndexBlock(val header: Header, val offset: Long, val id: String, val method: String) {
        var responseHeader: String? = if (header.kind == "REQUEST") null else header.provider
        var responseTime: String? = if (header.kind == "REQUEST") null else header.time
        var isError = header.kind == "ERROR"
        var isStream = header.provider.endsWith(" / stream")
        var approxBytes = 0L
        val ranges = ArrayList<LongRange>()
    }

    private class AiIndex(private val snapshot: Snapshot) {
        private val blocks = LinkedHashMap<String, IndexBlock>()
        private val calls = HashMap<String, IndexBlock>()
        private val ambiguous = HashSet<String>()
        private var rangeCount = 0

        fun start(header: Header, offset: Long, following: String): IndexBlock {
            val existing = header.call?.let { calls[it] }
            val block = if (header.kind != "REQUEST" && existing != null && header.call !in ambiguous) {
                existing
            } else {
                if (header.kind == "REQUEST" && existing != null) {
                    ambiguous.add(header.call!!)
                    calls.remove(header.call)
                }
                val id = "${snapshot.epoch}:$offset:${header.seq}"
                IndexBlock(header, offset, id, if (header.kind == "REQUEST") safePrefix(following, 4096) else "").also {
                    blocks[id] = it
                    if (header.call != null && header.call !in ambiguous) calls[header.call] = it
                }
            }
            if (header.kind != "REQUEST") {
                block.responseHeader = header.provider
                block.responseTime = header.time
                block.isError = block.isError || header.kind == "ERROR"
                block.isStream = block.isStream || header.provider.endsWith(" / stream") || following == "--- raw SSE ---"
            }
            while (blocks.size > LogViewerUiState.MAX_AI_BLOCKS) evictFirst()
            return block
        }

        fun addSpan(block: IndexBlock, start: Long, end: Long) {
            if (end <= start || block.id !in blocks) return
            block.approxBytes += end - start
            val last = block.ranges.lastOrNull()
            if (last != null && last.last + 1 == start) {
                block.ranges[block.ranges.lastIndex] = last.first until end
            } else if (block.ranges.size < MAX_BLOCK_RANGES) {
                while (rangeCount >= MAX_INDEX_RANGES && blocks.values.firstOrNull() !== block) evictFirst()
                if (rangeCount < MAX_INDEX_RANGES) {
                    block.ranges += start until end
                    rangeCount++
                }
            }
        }

        private fun evictFirst() {
            val first = blocks.entries.iterator().next()
            blocks.remove(first.key)
            rangeCount -= first.value.ranges.size
            first.value.header.call?.let {
                if (calls[it] === first.value) calls.remove(it)
                ambiguous.remove(it)
            }
        }

        fun build() = blocks.values.map { block ->
            AiLogBlock(
                id = block.id,
                seq = block.header.seq,
                requestTime = block.header.time,
                providerModel = block.header.provider,
                methodUrl = block.method,
                responseHeader = block.responseHeader,
                responseTime = block.responseTime,
                isError = block.isError,
                isStream = block.isStream,
                byteRanges = block.ranges.toList(),
                approxBytes = block.approxBytes,
                fileIdentity = snapshot.identity
            )
        }
    }

    private data class OffsetLine(val text: String, val start: Long, val end: Long, val truncated: Boolean)

    private class OffsetLineReader(input: InputStream, start: Long, private val prefixBytes: Int = 8192) : AutoCloseable {
        private val input = PushbackInputStream(BufferedInputStream(input, 16 * 1024), 1)
        private var offset = start
        private val bytes = ByteArray(prefixBytes)

        fun readLine(): OffsetLine? {
            val start = offset
            var length = 0
            var captured = 0
            while (true) {
                val byte = input.read()
                if (byte < 0) return if (offset == start) null else finish(start, length, captured)
                offset++
                if (byte == '\r'.code || byte == '\n'.code) {
                    if (byte == '\r'.code) {
                        val next = input.read()
                        if (next == '\n'.code) offset++ else if (next >= 0) input.unread(next)
                    }
                    return finish(start, length, captured)
                }
                if (captured < bytes.size) bytes[captured++] = byte.toByte()
                length++
            }
        }

        private fun finish(start: Long, length: Int, captured: Int) = OffsetLine(
            String(bytes, 0, captured, Charsets.UTF_8), start, offset, length > captured
        )

        override fun close() = input.close()
    }

    private class LineCursor(private val reader: OffsetLineReader) {
        private val pending = ArrayDeque<OffsetLine>()
        fun next(): OffsetLine? = if (pending.isEmpty()) reader.readLine() else pending.removeFirst()
        fun peek(index: Int): OffsetLine? {
            while (pending.size <= index) pending.addLast(reader.readLine() ?: return null)
            return pending.elementAt(index)
        }
    }

    private fun validName(source: LogSourceTab, name: String): Boolean = name.length <= 255 && when (source) {
        LogSourceTab.APP -> appName.matches(name)
        LogSourceTab.AI -> aiName.matches(name)
        LogSourceTab.CRASH -> crashName.matches(name)
    }

    private fun rootPaths(source: LogSourceTab): List<Path>? {
        val base = when (source) {
            LogSourceTab.APP, LogSourceTab.CRASH -> FileLogger.logDirectory()
            LogSourceTab.AI -> AILogger.logDirectory()
        }?.toPath()?.toAbsolutePath()?.normalize() ?: return null
        return if (source == LogSourceTab.CRASH) listOf(base, base.resolve("crash-traces")) else listOf(base)
    }

    private data class DirectoryStamp(val path: Path, val key: String) {
        fun verify() {
            val current = attributes(path)
            if (!current.isDirectory || current.isSymbolicLink || fileKey(current) != key) throw SourceChangedException()
        }
    }

    private class Root(val source: LogSourceTab, val directories: List<DirectoryStamp>) {
        val path: Path get() = directories.last().path
        val identity = directories.joinToString("\n") { "${it.path}:${it.key}" }
        fun verify() {
            try {
                if (rootPaths(source) != directories.map { it.path }) throw SourceChangedException()
                directories.forEach { it.verify() }
            } catch (failure: IOException) {
                if (failure is SourceChangedException) throw failure
                throw SourceChangedException(failure)
            }
        }
    }

    private fun captureRoot(source: LogSourceTab): Root? {
        val paths = rootPaths(source) ?: return null
        val directories = paths.map { path ->
            val attributes = try {
                attributes(path)
            } catch (_: NoSuchFileException) {
                return null
            }
            if (!attributes.isDirectory || attributes.isSymbolicLink) throw IOException("日志来源目录不安全")
            DirectoryStamp(path, fileKey(attributes))
        }
        return Root(source, directories).also { it.verify() }
    }

    private class Snapshot(val root: Root, val name: String, attributes: BasicFileAttributes) {
        val path: Path = root.path.resolve(name)
        val size = attributes.size()
        private val key = fileKey(attributes)
        private val modified = attributes.lastModifiedTime()
        val epoch = digest("${root.identity}\n$name\n$key")
        val identity = digest("$epoch\n$size\n$modified")

        fun verify() {
            try {
                root.verify()
                if (!validName(root.source, name)) throw SourceChangedException()
                val current = attributes(path)
                if (!current.isRegularFile || current.isSymbolicLink || fileKey(current) != key ||
                    current.size() != size || current.lastModifiedTime() != modified
                ) throw SourceChangedException()
            } catch (failure: IOException) {
                if (failure is SourceChangedException) throw failure
                throw SourceChangedException(failure)
            }
        }

        fun <T> read(action: (SeekableByteChannel) -> T): T {
            checkInterrupted()
            verify()
            try {
                return Files.newByteChannel(path, setOf<OpenOption>(READ, NOFOLLOW_LINKS)).use { channel ->
                    verify()
                    if (channel.size() != size) throw SourceChangedException()
                    val result = action(channel)
                    checkInterrupted()
                    if (channel.size() != size) throw SourceChangedException()
                    verify()
                    result
                }
            } catch (failure: Throwable) {
                try {
                    verify()
                } catch (changed: IOException) {
                    changed.addSuppressed(failure)
                    throw changed
                }
                throw failure
            }
        }
    }

    private fun captureSnapshot(source: LogSourceTab, fileName: String, expected: String? = null): Snapshot {
        checkInterrupted()
        if (!validName(source, fileName)) throw IOException("日志文件名无效")
        val root = captureRoot(source) ?: throw SourceChangedException()
        val attributes = try {
            attributes(root.path.resolve(fileName))
        } catch (failure: NoSuchFileException) {
            throw SourceChangedException(failure)
        }
        if (!attributes.isRegularFile || attributes.isSymbolicLink) throw IOException("日志文件必须是普通文件且不能是符号链接")
        val snapshot = Snapshot(root, fileName, attributes)
        if (expected != null && expected != snapshot.identity) throw SourceChangedException()
        snapshot.verify()
        return snapshot
    }

    private fun <T> withSnapshot(
        source: LogSourceTab,
        name: String,
        expected: String? = null,
        action: (Snapshot, SeekableByteChannel) -> T
    ): T {
        val snapshot = captureSnapshot(source, name, expected)
        return snapshot.read { action(snapshot, it) }
    }

    private fun attributes(path: Path): BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    private fun fileKey(attributes: BasicFileAttributes): String = attributes.fileKey()?.toString()
        ?: throw IOException("文件系统未提供可靠文件身份")

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private class RangeInput(
        private val channel: SeekableByteChannel,
        start: Long,
        private val length: Long,
        private val exportBudget: ExportBudget? = null
    ) : InputStream() {
        var consumed = 0L
            private set
        private val one = ByteArray(1)
        init { channel.position(start) }
        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            checkInterrupted()
            if (count == 0) return 0
            if (consumed >= length) return -1
            val size = minOf(count.toLong(), length - consumed).toInt()
            val read = channel.read(ByteBuffer.wrap(bytes, offset, size))
            if (read < 0) throw SourceChangedException()
            consumed += read
            exportBudget?.read(read)
            return read
        }
    }

    private fun rangeInput(channel: SeekableByteChannel, start: Long, end: Long, budget: ExportBudget? = null) =
        RangeInput(channel, start, end - start, budget)

    private fun utf8Boundary(channel: SeekableByteChannel, start: Long, end: Long): Long {
        var boundary = end
        val byte = ByteBuffer.allocate(1)
        repeat(3) {
            if (boundary <= start) return boundary
            checkInterrupted()
            channel.position(boundary)
            byte.clear()
            if (channel.read(byte) != 1) throw SourceChangedException()
            if (byte.array()[0].toInt() and 0xc0 != 0x80) return boundary
            boundary--
        }
        return boundary
    }

    private class ExportBudget {
        private var readBytes = 0L
        private var outputBytes = 0L
        fun read(bytes: Int) {
            checkInterrupted()
            readBytes += bytes
            if (readBytes > MAX_EXPORT_READ_BYTES) throw IOException("导出源数据超过 64 MiB 读取上限")
        }
        fun write(output: OutputStream, bytes: ByteArray) {
            checkInterrupted()
            outputBytes += bytes.size
            if (outputBytes > MAX_EXPORT_BYTES) throw IOException("导出内容超过 32 MiB 上限")
            output.write(bytes)
        }
    }

    private fun exportSnapshot(snapshot: Snapshot, output: OutputStream, budget: ExportBudget, rawPb: Boolean) {
        snapshot.read { channel ->
            if (rawPb) {
                val input = rangeInput(channel, 0, snapshot.size, budget)
                val bytes = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(bytes)
                    if (count < 0) break
                    budget.write(output, if (count == bytes.size) bytes else bytes.copyOf(count))
                }
            } else {
                val redactor = ExportRedactor()
                if (snapshot.root.source == LogSourceTab.CRASH && snapshot.name.endsWith(".pb")) {
                    if (snapshot.size <= MAX_CRASH_PB_BYTES) budget.read(snapshot.size.toInt())
                    val result = crashText(snapshot, channel)
                    for (line in result.visibleLines) writeExportLine(output, budget, redactor.redact(line))
                    if (result.truncated) writeExportLine(output, budget, TRUNCATED_NOTE)
                } else {
                    val input = rangeInput(channel, 0, snapshot.size, budget)
                    BoundedLineReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                        while (true) {
                            checkInterrupted()
                            val line = reader.readLine() ?: break
                            if (line.truncated) throw IOException("日志单行超过 64 Ki 字符，无法完整脱敏导出")
                            writeExportLine(output, budget, redactor.redact(line.text))
                        }
                    }
                }
            }
        }
    }

    private fun writeExportLine(output: OutputStream, budget: ExportBudget, text: String) {
        budget.write(output, (text + "\n").toByteArray(Charsets.UTF_8))
    }

    private class ExportWorkspace(context: Context) {
        private val directories: List<DirectoryStamp>
        private val files = LinkedHashMap<Path, String>()
        private val path: Path

        init {
            checkInterrupted()
            val cache = context.cacheDir.toPath().toAbsolutePath().normalize()
            val cacheAttributes = attributes(cache)
            if (!cacheAttributes.isDirectory || cacheAttributes.isSymbolicLink) throw IOException("分享缓存目录不安全")
            val shared = cache.resolve("shared-logs")
            try {
                Files.createDirectory(shared, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                val existing = attributes(shared)
                if (!existing.isDirectory || existing.isSymbolicLink) throw IOException("分享缓存目录不安全")
            }
            val sharedAttributes = attributes(shared)
            val parents = listOf(DirectoryStamp(cache, fileKey(cacheAttributes)), DirectoryStamp(shared, fileKey(sharedAttributes)))
            parents.forEach { it.verify() }
            path = Files.createTempDirectory(shared, "export-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            directories = parents + DirectoryStamp(path, fileKey(attributes(path)))
            try {
                verify()
            } catch (failure: Throwable) {
                cleanup(failure)
                throw failure
            }
        }

        fun createFile(name: String): Path {
            verify()
            if (name.contains('/') || name.contains('\\') || name == "." || name == "..") throw IOException("分享文件名无效")
            val output = path.resolve(name)
            Files.newByteChannel(
                output, setOf<OpenOption>(CREATE_NEW, WRITE, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            ).use { }
            files[output] = fileKey(attributes(output))
            verify()
            return output
        }

        fun openOutput(file: Path): OutputStream {
            verify()
            verifyFile(file)
            return BufferedOutputStream(Channels.newOutputStream(Files.newByteChannel(file, setOf<OpenOption>(WRITE, NOFOLLOW_LINKS))))
        }

        private fun verifyFile(file: Path) {
            val current = attributes(file)
            if (!current.isRegularFile || current.isSymbolicLink || files[file] != fileKey(current)) throw IOException("分享临时文件已变化")
        }

        fun verify() {
            directories.forEach { it.verify() }
            files.keys.forEach { verifyFile(it) }
        }

        fun cleanup(failure: Throwable) {
            try {
                directories.forEach { it.verify() }
                for (file in files.keys) {
                    verifyFile(file)
                    Files.delete(file)
                }
                Files.delete(path)
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
        }
    }

    private fun createShareIntent(context: Context, file: Path, mimeType: String): Intent {
        checkInterrupted()
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file.toFile())
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.fileName.toString())
            clipData = ClipData.newRawUri("Logs", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private class ExportRedactor {
        private enum class State { NORMAL, AFTER_KEY, VALUE, HIDDEN_STRING, HIDDEN_PRIMITIVE, HIDDEN_CONTAINER }
        private var state = State.NORMAL
        private var escaped = false
        private var hiddenString = false
        private var depth = 0
        private var pendingHeaderValue = false
        private var credentialHeaderContinuation = false

        fun redact(line: String): String {
            checkInterrupted()
            val hideHeaderContinuation = redactHeaderContinuation(line)
            val out = StringBuilder()
            var index = 0
            while (index <= line.length) {
                val char = if (index < line.length) line[index] else '\n'
                var again = true
                while (again) {
                    again = false
                    when (state) {
                        State.NORMAL -> {
                            val keyEnd = if (char == '"') credentialKeyEnd(line, index) else null
                            if (keyEnd == null) {
                                out.append(char)
                            } else {
                                out.append(line, index, keyEnd + 1)
                                index = keyEnd
                                state = State.AFTER_KEY
                            }
                        }
                        State.AFTER_KEY -> when {
                            char.isWhitespace() -> out.append(char)
                            char == ':' -> { out.append(char); state = State.VALUE }
                            else -> { state = State.NORMAL; again = true }
                        }
                        State.VALUE -> if (char.isWhitespace()) out.append(char) else {
                            out.append("\"[REDACTED]\"")
                            escaped = false
                            when (char) {
                                '"' -> state = State.HIDDEN_STRING
                                '{', '[' -> { state = State.HIDDEN_CONTAINER; depth = 1; hiddenString = false }
                                ',', '}', ']' -> { state = State.NORMAL; again = true }
                                else -> state = State.HIDDEN_PRIMITIVE
                            }
                        }
                        State.HIDDEN_STRING -> {
                            if (char == '"' && !escaped) state = State.NORMAL
                            escaped = char == '\\' && !escaped
                        }
                        State.HIDDEN_PRIMITIVE -> if (char.isWhitespace() || char in ",}]") {
                            state = State.NORMAL
                            again = true
                        }
                        State.HIDDEN_CONTAINER -> if (hiddenString) {
                            if (char == '"' && !escaped) hiddenString = false
                            escaped = char == '\\' && !escaped
                        } else when (char) {
                            '"' -> { hiddenString = true; escaped = false }
                            '{', '[' -> depth++
                            '}', ']' -> if (--depth == 0) state = State.NORMAL
                        }
                    }
                }
                index++
            }
            var text = if (hideHeaderContinuation) "[REDACTED]" else out.toString().trimEnd('\n')
            text = credentialHeader.replace(text) { "${it.groupValues[1]}[REDACTED]" }
            text = queryParameter.replace(text) { match ->
                val key = try { URLDecoder.decode(match.groupValues[2], "UTF-8") } catch (_: IllegalArgumentException) { "" }
                if (sensitiveKey(key) || normalizedKey(key) in setOf("key", "sig", "signature", "xamzsignature", "xamzcredential")) {
                    "${match.groupValues[1]}${match.groupValues[2]}=[REDACTED]"
                } else match.value
            }
            text = userInfo.replace(text) { "${it.groupValues[1]}[REDACTED]@" }
            text = bearer.replace(text) { "${it.groupValues[1]} [REDACTED]" }
            text = credentialAssignment.replace(text) { "${it.groupValues[1]}[REDACTED]" }
            return MediaRedactor.redact(text)
        }

        private fun redactHeaderContinuation(line: String): Boolean {
            val header = credentialHeaderPrefix.find(line)
            if (header != null) {
                credentialHeaderContinuation = true
                pendingHeaderValue = line.substring(header.range.last + 1).isBlank()
            } else if (line.isBlank()) {
                if (!pendingHeaderValue) credentialHeaderContinuation = false
            } else if (credentialHeaderContinuation) {
                if (newHeader.containsMatchIn(line)) {
                    credentialHeaderContinuation = false
                    pendingHeaderValue = false
                } else if (pendingHeaderValue || line.first().isWhitespace()) {
                    pendingHeaderValue = false
                    return true
                } else {
                    credentialHeaderContinuation = false
                }
            }
            return false
        }

        private fun credentialKeyEnd(line: String, start: Int): Int? {
            val token = StringBuilder()
            var escaped = false
            for (end in start + 1 until minOf(line.length, start + 514)) {
                val char = line[end]
                if (char == '"' && !escaped) {
                    return if (sensitiveKey(decodeKey(token.toString()))) end else null
                }
                if (char < ' ' || token.length >= 512) return null
                token.append(char)
                escaped = char == '\\' && !escaped
            }
            return null
        }

        private fun decodeKey(value: String): String = unicodeEscape.replace(value) {
            it.groupValues[1].toInt(16).toChar().toString()
        }

        companion object {
            private val keys = setOf(
                "apikey", "xapikey", "apitoken", "accesstoken", "refreshtoken", "idtoken", "authtoken", "token",
                "authorization", "proxyauthorization", "password", "passwd", "secret", "clientsecret", "apisecret",
                "secretkey", "privatekey", "credential", "credentials", "cookie", "setcookie", "sessiontoken"
            )
            private val unicodeEscape = Regex("""\\u([0-9a-fA-F]{4})""")
            private val credentialHeader = Regex("""(?i)(\b(?:authorization|proxy-authorization|x-api-key|api-key|cookie|set-cookie)\s*[:=]\s*)([^\r\n]+)""")
            private val credentialHeaderPrefix = Regex("""(?i)\b(?:authorization|proxy-authorization|x-api-key|api-key|cookie|set-cookie)[\t ]*[:=][\t ]*""")
            private val newHeader = Regex("""^[\t ]*[A-Za-z][A-Za-z0-9_-]*[\t ]*:[\t ]*""")
            private val queryParameter = Regex("""([?&])([A-Za-z0-9_%.-]{1,80})=([^&\s#"'<>]*)""")
            private val bearer = Regex("""(?i)\b(Bearer|Basic)\s+[^\s"'<>},]+""")
            private val userInfo = Regex("""(?i)(https?://)[^\s/@:]+:[^\s/@]+@""")
            private val credentialAssignment = Regex("""(?i)(\b(?:api[_-]?key|api[_-]?token|access[_-]?token|refresh[_-]?token|client[_-]?secret|password|passwd|secret|token)\s*[=:]\s*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;]+)""")
            private fun normalizedKey(value: String) = value.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
            private fun sensitiveKey(value: String) = normalizedKey(value) in keys
        }
    }

    private fun displayLine(text: String, truncated: Boolean): String = if (truncated) {
        safePrefix(text, MAX_STREAM_LINE_CHARS) + " " + LINE_TRUNCATED_NOTE
    } else safePrefix(text, text.length)

    private fun safePrefix(text: String, limit: Int): String {
        var length = minOf(text.length, limit)
        if (length > 0 && text[length - 1].isHighSurrogate()) length--
        return text.substring(0, length)
    }

    private fun appendBounded(target: StringBuilder, value: String, maxChars: Int): Boolean {
        val prefix = safePrefix(value, (maxChars - target.length).coerceAtLeast(0))
        target.append(prefix)
        return prefix.length == value.length
    }

    private fun appendTruncation(target: StringBuilder, maxChars: Int) {
        val room = maxChars - TRUNCATED_NOTE.length - 1
        if (target.length > room) target.setLength(if (room > 0 && target[room - 1].isHighSurrogate()) room - 1 else room)
        target.append('\n').append(TRUNCATED_NOTE)
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("日志操作已取消")
    }
}
