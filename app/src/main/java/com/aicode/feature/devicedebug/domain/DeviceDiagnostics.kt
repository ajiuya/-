package com.aicode.feature.devicedebug.domain

import com.aicode.feature.agent.domain.analysis.ProjectQuery
import com.aicode.feature.agent.domain.analysis.ProjectTool
import com.aicode.feature.agent.domain.analysis.diagnose
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.ceil

object DeviceDiagnostics {
    private const val MAX_INPUT_BYTES = 2 * 1024 * 1024
    private const val MAX_INPUT_LINES = 4000
    private const val MAX_LINE_CHARS = 8192
    private const val MAX_LOG_ITEMS = 200
    private const val MAX_MESSAGE_CHARS = 2048
    private const val MAX_ITEM_BYTES = 48 * 1024
    private const val MAX_FRAME_ITEMS = 300
    private const val MAX_FRAME_NANOS = 60_000_000_000L
    private const val JANK_THRESHOLD_NANOS = 16_666_667L
    private const val MAX_ANDROID_UID = Int.MAX_VALUE - 1
    private const val ABSENCE_NOTICE = "Not observed does not mean absent; capture may omit records."

    private val epochLine = Regex("""^\s*(\d{1,16})\.(\d{3,9})\s+(\S{1,32})\s+(\d{1,10})\s+(\d{1,10})\s+([VDIWEFA])\s+([^:]{1,128}): ?(.*)$""")
    private val appUid = Regex("""u(\d{1,5})_a(\d{1,5})""")
    private val memHeader = Regex("""^\s*\*\* MEMINFO in pid (\d{1,10}) \[([^\]\r\n]{1,255})] \*\*\s*$""")
    private val packagePattern = Regex("""[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+""")
    private val secret = Regex(
        """(?i)\b(?:authorization|proxy-authorization|bearer|basic|cookie|set-cookie|password|passwd|credentials?|private[ _-]?key|api[ _-]?key|access[ _-]?key|token|secret)\b""" +
            """|\b[\w.-]{0,64}(?:password|passwd|token|secret|credential|api[_-]?key|access[_-]?key|private[_-]?key)[\w.-]{0,32}\s*["']?\s*[:=]""" +
            """|-----BEGIN |\b[a-z]+://[^/\s]*@|[?&][\w.%+-]+=|\b(?:sk-|gh[pousr]_|github_pat_|xox[baprs]-|AIza|eyJ)[\w.-]{10,}""",
    )
    private val privatePath = Regex("""(?i)(?:file://)?(?:/(?:data|storage|sdcard|mnt|root|home|Users|private|tmp)(?:/[^\s"'<>]*)?|~/(?:[^\s"'<>]*)|[A-Z]:\\[^\s"'<>]*)""")
    private val ansi = Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]")
    private val opaqueCredential = Regex("""^\s*[A-Za-z0-9+/=_-]{32,}\s*$""")

    fun logs(raw: String, uid: Int, sinceEpochMillis: Long, limit: Int = 200): JsonObject {
        validateLogArguments(uid, sinceEpochMillis, limit)
        val input = boundedInput(raw)
        val scan = scanLogs(input, uid, sinceEpochMillis)
        val selected = mutableListOf<JsonObject>()
        var bytes = 0
        var textTruncated = 0
        var redacted = 0
        val privateBlocks = hashSetOf<Int>()
        for (row in scan.rows) {
            val tag = sanitize(row.tag, 128)
            val message = sanitizeLogMessage(row, privateBlocks)
            if (tag.redacted || message.redacted) redacted++
            if (tag.truncated || message.truncated) textTruncated++
            val item = buildJsonObject {
                put("epochMillis", row.epochMillis)
                put("uid", row.uid)
                put("pid", row.pid)
                put("tid", row.tid)
                put("priority", row.priority)
                put("tag", tag.text)
                put("message", message.text)
            }
            val size = item.toString().toByteArray(Charsets.UTF_8).size
            if (selected.size < limit && bytes + size <= MAX_ITEM_BYTES) {
                selected.add(item)
                bytes += size
            }
        }
        val omitted = scan.rows.size - selected.size
        return buildJsonObject {
            put("source", "uid_scoped_logcat_epoch_uid")
            put("uid", uid)
            put("sinceEpochMillis", sinceEpochMillis)
            put("items", JsonArray(selected))
            put("matchedCount", scan.rows.size)
            put("returnedCount", selected.size)
            put("limit", limit)
            put("redactedCount", redacted)
            put("messageTruncatedCount", textTruncated)
            put("omittedCount", omitted)
            put("truncated", input.truncated || omitted > 0 || textTruncated > 0)
            put("coverage", logCoverage(input, scan))
            put("gaps", strings(logGaps(input, scan) + if (omitted > 0) listOf("output_budget_or_limit") else emptyList()))
            put("absenceIsEvidence", false)
            put("notice", ABSENCE_NOTICE)
        }
    }

    fun crash(raw: String, uid: Int, sinceEpochMillis: Long): JsonObject {
        validateLogArguments(uid, sinceEpochMillis, MAX_LOG_ITEMS)
        val input = boundedInput(raw)
        val scan = scanLogs(input, uid, sinceEpochMillis)
        val groups = linkedMapOf<Int, MutableList<LogRow>>()
        scan.rows.forEach { groups.getOrPut(it.pid) { mutableListOf() }.add(it) }
        val reports = mutableListOf<JsonObject>()
        var omittedProcesses = 0
        var omittedMessages = 0
        var pagedProcesses = 0
        var redacted = 0
        var textTruncated = 0
        var bytesLeft = MAX_ITEM_BYTES
        val request = ProjectQuery(
            tool = ProjectTool.CRASH, path = null, historyId = null, symbol = null,
            language = null, offset = 0, limit = 20, expectedSha256 = null,
        )
        for ((pid, rows) in groups) {
            val text = StringBuilder()
            var processBytes = 0
            var processOmitted = 0
            var processTruncated = false
            val privateBlocks = hashSetOf<Int>()
            for (row in rows) {
                val message = sanitizeLogMessage(row, privateBlocks)
                if (message.redacted) redacted++
                if (message.truncated) { textTruncated++; processTruncated = true }
                val size = message.text.toByteArray(Charsets.UTF_8).size + 1
                if (processOmitted > 0 || processBytes + size > 128 * 1024) {
                    processOmitted++
                } else {
                    text.append(message.text).append('\n')
                    processBytes += size
                }
            }
            omittedMessages += processOmitted
            val result = request.diagnose(text.toString().toByteArray(Charsets.UTF_8),
                partialHistory = input.truncated || processOmitted > 0 || processTruncated) {}
            if (result["format"] == JsonPrimitive("unknown")) continue
            if (result["nextOffset"] != JsonNull) pagedProcesses++
            val report = buildJsonObject {
                put("pid", pid)
                put("omittedMessageCount", processOmitted)
                put("sampleStartEpochMillis", rows.minOf { it.epochMillis })
                put("sampleEndEpochMillis", rows.maxOf { it.epochMillis })
                put("diagnosis", result)
            }
            val size = report.toString().toByteArray(Charsets.UTF_8).size
            if (reports.size < 8 && size <= bytesLeft) {
                reports.add(report)
                bytesLeft -= size
            } else omittedProcesses++
        }
        return buildJsonObject {
            put("source", "uid_scoped_logcat_epoch_uid")
            put("parser", "ProjectQuery.CRASH.diagnose")
            put("uid", uid)
            put("sinceEpochMillis", sinceEpochMillis)
            put("reports", JsonArray(reports))
            put("observedReportCount", reports.size)
            put("omittedProcessCount", omittedProcesses)
            put("omittedMessageCount", omittedMessages)
            put("pagedProcessCount", pagedProcesses)
            put("redactedCount", redacted)
            put("messageTruncatedCount", textTruncated)
            put("truncated", input.truncated || omittedProcesses > 0 || omittedMessages > 0 || pagedProcesses > 0 || textTruncated > 0)
            put("coverage", logCoverage(input, scan))
            put("gaps", strings(logGaps(input, scan) + listOf(
                "uid_filter_excludes_system_anr_and_debuggerd_reports",
                "stack_may_start_before_session_or_outside_buffer",
                "multiple_reports_in_one_pid_have_no_unique_root_cause",
            ) + if (omittedProcesses > 0 || omittedMessages > 0 || pagedProcesses > 0) listOf("output_budget_or_limit") else emptyList()))
            put("absenceIsEvidence", false)
            put("notice", ABSENCE_NOTICE)
        }
    }

    fun memory(raw: String, packageName: String): JsonObject {
        if (packageName.length > 255 || !packagePattern.matches(packageName)) invalidArguments()
        val input = boundedInput(raw)
        val headers = input.lines.mapIndexedNotNull { index, line ->
            memHeader.matchEntire(line)?.let { match ->
                match.groupValues[1].toIntOrNull()?.takeIf { it > 0 }?.let { pid ->
                    MemSection(index, pid, match.groupValues[2])
                }
            }
        }
        val reports = mutableListOf<JsonObject>()
        var omitted = 0
        for (header in headers) {
            if (header.packageName != packageName) continue
            val section = input.lines.drop(header.line + 1)
            val end = section.indexOfFirst { it.trimStart().startsWith("** MEMINFO") || '\u0000' in it }
                .takeIf { it >= 0 } ?: section.size
            val lines = section.subList(0, end)
            val metrics = linkedMapOf<String, Long>()
            val invalid = linkedSetOf<String>()
            fun metric(name: String, value: String?) {
                val number = value?.toLongOrNull()?.takeIf { it >= 0 }
                if (number == null || metrics[name]?.let { it != number } == true) {
                    invalid.add(name)
                    metrics.remove(name)
                } else if (name !in invalid) metrics[name] = number
            }
            val combinedTotal = Regex("""^\s*TOTAL PSS:\s*(\S+)(?:\s+TOTAL RSS:\s*(\S+))?(?:\s+TOTAL SWAP(?: PSS)?:\s*\S+)?\s*$""")
            val rssTotal = Regex("""^\s*TOTAL RSS:\s*(\S+)\s*$""")
            val heapRow = Regex("""^\s*(Native Heap|Dalvik Heap|TOTAL)\s+([\d\s-]+)\s*$""")
            val pssNames = listOf("Java Heap", "Native Heap", "Code", "Stack", "Graphics", "Private Other", "System")
            var summary = false
            var summaryPss = -1
            var summaryRss = -1
            val tableHeading = lines.indexOfFirst { it.trimStart().startsWith("Pss") && it.contains("Heap") }
            val tableColumns = tableHeading.takeIf { it >= 0 }?.let {
                val titles = tokens(lines[it])
                val units = lines.getOrNull(it + 1)?.let(::tokens).orEmpty()
                if (titles.size < 4 || titles.takeLast(3) != listOf("Heap", "Heap", "Heap") ||
                    units.takeLast(3) != listOf("Size", "Alloc", "Free") || units.firstOrNull() != "Total" ||
                    titles.size != units.size || titles.firstOrNull() != "Pss") null
                else titles to units
            }
            for (line in lines) {
                combinedTotal.matchEntire(line)?.let {
                    metric("totalPssKb", it.groupValues[1])
                    it.groupValues[2].takeIf(String::isNotEmpty)?.let { value -> metric("totalRssKb", value) }
                }
                rssTotal.matchEntire(line)?.let { metric("totalRssKb", it.groupValues[1]) }
                if (line.trim() == "App Summary") { summary = true; summaryPss = -1; summaryRss = -1 }
                if (summary && (line.contains("Pss(KB)") || line.contains("Rss(KB)"))) {
                    val titles = tokens(line)
                    summaryPss = titles.indexOf("Pss(KB)")
                    summaryRss = titles.indexOf("Rss(KB)")
                }
                if (summary) {
                    for (name in pssNames) {
                        Regex("""^\s*${Regex.escape(name)}:\s*(.*?)\s*$""").matchEntire(line)?.let {
                            val values = tokens(it.groupValues[1])
                            val prefix = "summary" + name.replace(" ", "")
                            if (summaryPss >= 0) metric(prefix + "PssKb", values.getOrNull(summaryPss))
                            if (summaryRss >= 0) metric(prefix + "RssKb", values.getOrNull(summaryRss))
                        }
                    }
                }
                val row = heapRow.matchEntire(line) ?: continue
                val columns = tableColumns ?: continue
                val values = tokens(row.groupValues[2])
                if (values.size != columns.first.size) continue
                val name = row.groupValues[1]
                val prefix = when (name) { "Native Heap" -> "nativeHeap"; "Dalvik Heap" -> "dalvikHeap"; else -> "total" }
                metric(prefix + "PssKb", values.firstOrNull())
                val rssIndex = columns.first.indexOf("Rss")
                if (rssIndex >= 0) metric(prefix + "RssKb", values[rssIndex])
                val heapPrefix = if (name == "TOTAL") "totalHeap" else prefix
                metric(heapPrefix + "SizeKb", values[values.size - 3])
                metric(heapPrefix + "AllocKb", values[values.size - 2])
                metric(heapPrefix + "FreeKb", values.last())
            }
            val required = listOf("totalPssKb", "totalRssKb", "nativeHeapSizeKb", "nativeHeapAllocKb", "nativeHeapFreeKb",
                "dalvikHeapSizeKb", "dalvikHeapAllocKb", "dalvikHeapFreeKb")
            val missing = required.filter { it !in metrics }
            val report = buildJsonObject {
                put("pid", header.pid)
                put("metrics", buildJsonObject { metrics.forEach { (key, value) -> put(key, value) } })
                put("missing", strings(missing))
                put("invalid", strings(invalid.toList()))
                put("status", if (metrics.isEmpty()) "missing" else if (missing.isNotEmpty() || invalid.isNotEmpty()) "partial" else "parsed")
            }
            if (reports.size < 8) reports.add(report) else omitted++
        }
        val gaps = mutableListOf<String>()
        if (reports.isEmpty()) gaps.add("target_meminfo_header_not_found")
        if (input.truncated) gaps.add("input_budget")
        if (omitted > 0) gaps.add("report_limit")
        if (reports.any { it["status"] != JsonPrimitive("parsed") }) gaps.add("missing_or_unrecognized_meminfo_fields")
        return buildJsonObject {
            put("source", "dumpsys_meminfo")
            put("packageName", packageName)
            put("unit", "KiB")
            put("reports", JsonArray(reports))
            put("matchedReportCount", reports.size + omitted)
            put("omittedReportCount", omitted)
            put("missing", strings(if (reports.isEmpty()) listOf("targetReport") else emptyList()))
            put("status", if (reports.isEmpty()) "missing" else if (gaps.isEmpty()) "parsed" else "partial")
            put("truncated", input.truncated || omitted > 0)
            put("coverage", inputCoverage(input))
            put("gaps", strings(gaps))
            put("notice", ABSENCE_NOTICE)
        }
    }

    fun frames(raw: String, sinceNanos: Long): JsonObject {
        if (sinceNanos < 0) invalidArguments()
        val input = boundedInput(raw)
        val requiredColumns = listOf("Flags", "IntendedVsync", "Vsync", "HandleInputStart", "AnimationStart",
            "PerformTraversalsStart", "DrawStart", "SyncQueued", "SyncStart", "IssueDrawCommandsStart", "SwapBuffers", "FrameCompleted")
        val orderedColumns = requiredColumns.drop(1)
        var inside = false
        var header: List<String>? = null
        var blocks = 0
        var knownHeaders = 0
        var malformed = 0
        var excludedFlags = 0
        var beforeSession = 0
        var duplicates = 0
        var capped = 0
        val observed = mutableListOf<Frame>()
        val seen = hashSetOf<Pair<Long, Long>>()
        for (line in input.lines) {
            val clean = line.trim()
            if (clean == "---PROFILEDATA---") {
                inside = !inside
                if (inside) blocks++
                header = null
                continue
            }
            if (!inside || clean.isEmpty()) continue
            val values = clean.removeSuffix(",").split(',').map(String::trim)
            if (header == null) {
                if (values.distinct().size == values.size && requiredColumns.all { it in values }) {
                    header = values
                    knownHeaders++
                } else malformed++
                continue
            }
            val names = header
            if (values.size != names.size) { malformed++; continue }
            val flags = values[names.indexOf("Flags")].toLongOrNull()
            if (flags == null || flags < 0) { malformed++; continue }
            if (flags != 0L) { excludedFlags++; continue }
            val times = orderedColumns.map { name -> values[names.indexOf(name)].toLongOrNull() }
            if (times.any { it == null || it <= 0 || it == Long.MAX_VALUE }) { malformed++; continue }
            val ordered = times.filterNotNull()
            val start = ordered.first()
            val end = ordered.last()
            if (ordered.zipWithNext().any { (a, b) -> b < a } || end <= start || end - start > MAX_FRAME_NANOS) {
                malformed++
                continue
            }
            if (start < sinceNanos) { beforeSession++; continue }
            if (!seen.add(start to end)) { duplicates++; continue }
            if (observed.size >= MAX_FRAME_ITEMS) { capped++; continue }
            observed.add(Frame(start, end))
        }
        val sorted = observed.sortedBy { it.start }
        val durations = sorted.map { it.end - it.start }.sorted()
        val jank = durations.count { it > JANK_THRESHOLD_NANOS }
        val durationRows = sorted.map { frame ->
            buildJsonObject {
                put("intendedVsyncNanos", frame.start)
                put("completedNanos", frame.end)
                put("durationNanos", frame.end - frame.start)
            }
        }
        val gaps = mutableListOf("bounded_gfxinfo_history_not_realtime_fps", "fixed_jank_threshold_not_display_refresh_rate")
        if (blocks == 0 || knownHeaders == 0) gaps.add("framestats_format_not_recognized")
        if (inside) gaps.add("incomplete_profile_block")
        if (malformed > 0) gaps.add("invalid_or_unsupported_frame_rows")
        if (input.truncated || capped > 0) gaps.add("sample_budget")
        if (sorted.isEmpty()) gaps.add("no_valid_session_frames_observed")
        return buildJsonObject {
            put("source", "gfxinfo_framestats")
            put("clock", "CLOCK_MONOTONIC")
            put("sinceNanos", sinceNanos)
            put("frameCount", sorted.size)
            put("durations", JsonArray(durationRows))
            put("durationStatsNanos", buildJsonObject {
                put("min", durations.firstOrNull())
                put("max", durations.lastOrNull())
                put("mean", durations.takeIf { it.isNotEmpty() }?.average())
                put("p50", percentile(durations, 0.50))
                put("p95", percentile(durations, 0.95))
            })
            put("jank", buildJsonObject {
                put("thresholdNanos", JANK_THRESHOLD_NANOS)
                put("comparison", "duration_gt_threshold")
                put("count", jank)
                put("ratio", sorted.takeIf { it.isNotEmpty() }?.let { jank.toDouble() / it.size })
                put("heuristic", true)
            })
            put("sampleWindow", buildJsonObject {
                val start = sorted.minOfOrNull { it.start }
                val end = sorted.maxOfOrNull { it.end }
                put("startNanos", start)
                put("endNanos", end)
                put("spanNanos", if (start != null && end != null) end - start else null)
            })
            put("filtered", buildJsonObject {
                put("nonzeroFlags", excludedFlags)
                put("beforeSession", beforeSession)
                put("malformed", malformed)
                put("duplicates", duplicates)
                put("sampleLimit", capped)
            })
            put("status", if (knownHeaders == 0 || sorted.isEmpty()) "missing" else if (input.truncated || malformed > 0 || capped > 0 || inside) "partial" else "parsed")
            put("truncated", input.truncated || capped > 0)
            put("coverage", inputCoverage(input))
            put("gaps", strings(gaps))
            put("absenceIsEvidence", false)
            put("notice", ABSENCE_NOTICE)
        }
    }

    private data class Input(val lines: List<String>, val originalChars: Int, val scannedBytes: Int,
        val byteLimited: Boolean, val lineLimited: Boolean, val oversizedLines: Int) {
        val truncated get() = byteLimited || lineLimited || oversizedLines > 0
    }
    private data class LogRow(val epochMillis: Long, val uid: Int, val pid: Int, val tid: Int,
        val priority: String, val tag: String, val message: String)
    private data class LogScan(val rows: List<LogRow>, val parsed: Int, val otherUid: Int, val before: Int,
        val unrecognized: Int, val headers: Int)
    private data class SafeText(val text: String, val redacted: Boolean, val truncated: Boolean)
    private data class MemSection(val line: Int, val pid: Int, val packageName: String)
    private data class Frame(val start: Long, val end: Long)

    private fun boundedInput(raw: String): Input {
        var end = 0
        var bytes = 0
        while (end < raw.length) {
            val c = raw[end]
            val pair = Character.isHighSurrogate(c) && end + 1 < raw.length && Character.isLowSurrogate(raw[end + 1])
            val size = when { pair -> 4; c.code < 0x80 -> 1; c.code < 0x800 -> 2; else -> 3 }
            if (bytes + size > MAX_INPUT_BYTES) break
            bytes += size
            end += if (pair) 2 else 1
        }
        val byteLimited = end < raw.length
        if (byteLimited) end = raw.lastIndexOf('\n', end - 1).let { if (it < 0) 0 else it + 1 }
        val lines = mutableListOf<String>()
        val iterator = raw.substring(0, end).lineSequence().iterator()
        var count = 0
        var oversized = 0
        while (iterator.hasNext() && count < MAX_INPUT_LINES) {
            val line = iterator.next()
            count++
            if (line.length > MAX_LINE_CHARS) {
                oversized++
                lines.add("\u0000")
            } else lines.add(line)
        }
        return Input(lines, raw.length, bytes, byteLimited, iterator.hasNext(), oversized)
    }

    private fun scanLogs(input: Input, uid: Int, since: Long): LogScan {
        val rows = mutableListOf<LogRow>()
        var parsed = 0
        var otherUid = 0
        var before = 0
        var unrecognized = 0
        var headers = 0
        for (line in input.lines) {
            if (line.isBlank()) continue
            if (line.startsWith("--------- beginning of ") || line.startsWith("--------- switch to ")) { headers++; continue }
            val match = epochLine.matchEntire(line)
            val row = match?.let {
                val seconds = it.groupValues[1].toLongOrNull()
                val millis = it.groupValues[2].take(3).toIntOrNull()
                val parsedUid = parseUid(it.groupValues[3])
                val pid = it.groupValues[4].toIntOrNull()?.takeIf { value -> value > 0 }
                val tid = it.groupValues[5].toIntOrNull()?.takeIf { value -> value > 0 }
                if (seconds == null || millis == null || seconds > (Long.MAX_VALUE - millis) / 1000 ||
                    parsedUid == null || pid == null || tid == null) null
                else LogRow(seconds * 1000 + millis, parsedUid, pid, tid, it.groupValues[6], it.groupValues[7].trim(), it.groupValues[8])
            }
            if (row == null || line.any { it == '\u0000' }) { unrecognized++; continue }
            parsed++
            if (row.uid != uid) { otherUid++; continue }
            if (row.epochMillis < since) { before++; continue }
            rows.add(row)
        }
        return LogScan(rows, parsed, otherUid, before, unrecognized, headers)
    }

    private fun parseUid(value: String): Int? {
        if (value.all { it in '0'..'9' }) return value.toLongOrNull()?.takeIf { it in 0..MAX_ANDROID_UID.toLong() }?.toInt()
        val match = appUid.matchEntire(value) ?: return null
        val userId = match.groupValues[1].toLongOrNull() ?: return null
        val appId = match.groupValues[2].toLongOrNull()?.takeIf { it in 0..9999 } ?: return null
        return (userId * 100000 + 10000 + appId).takeIf { it <= MAX_ANDROID_UID }?.toInt()
    }

    private fun sanitizeLogMessage(row: LogRow, privateBlocks: MutableSet<Int>): SafeText {
        if (row.message.contains("-----BEGIN ")) privateBlocks.add(row.pid)
        if (row.pid in privateBlocks) {
            if (row.message.contains("-----END ")) privateBlocks.remove(row.pid)
            return SafeText("[redacted]", redacted = true, truncated = false)
        }
        if (secret.containsMatchIn(row.tag) || opaqueCredential.matches(row.message)) {
            return SafeText("[redacted]", redacted = true, truncated = false)
        }
        return sanitize(row.message, MAX_MESSAGE_CHARS)
    }

    private fun sanitize(raw: String, maxChars: Int): SafeText {
        var text = ansi.replace(raw, "").filterNot { it.isISOControl() && it != '\t' }.replace('\t', ' ')
        var redacted = text != raw
        val cut = secret.find(text)?.range?.first
        if (cut != null) { text = text.take(cut) + "[redacted]"; redacted = true }
        val paths = privatePath.replace(text, "[private-path]")
        if (paths != text) redacted = true
        text = paths
        val truncated = text.length > maxChars
        if (truncated) {
            var length = maxChars - 1
            if (length > 0 && Character.isHighSurrogate(text[length - 1])) length--
            text = text.take(length) + "…"
        }
        return SafeText(text, redacted, truncated)
    }

    private fun inputCoverage(input: Input) = buildJsonObject {
        put("inputCharacters", input.originalChars)
        put("scannedBytesUpperBound", input.scannedBytes)
        put("processedLines", input.lines.size)
        put("maxInputBytes", MAX_INPUT_BYTES)
        put("maxInputLines", MAX_INPUT_LINES)
        put("maxLineCharacters", MAX_LINE_CHARS)
        put("byteLimited", input.byteLimited)
        put("lineLimited", input.lineLimited)
        put("oversizedLines", input.oversizedLines)
        put("complete", false)
    }

    private fun logCoverage(input: Input, scan: LogScan) = buildJsonObject {
        put("input", inputCoverage(input))
        put("expectedFormat", "epoch uid pid tid priority tag: message")
        put("uidFormats", strings(listOf("numeric", "u<userId>_a<appId:0..9999>")))
        put("parsedLines", scan.parsed)
        put("bufferHeaders", scan.headers)
        put("filteredOtherUid", scan.otherUid)
        put("filteredBeforeSession", scan.before)
        put("unrecognizedLines", scan.unrecognized)
        put("sampleStartEpochMillis", scan.rows.minOfOrNull { it.epochMillis })
        put("sampleEndEpochMillis", scan.rows.maxOfOrNull { it.epochMillis })
        put("complete", false)
    }

    private fun logGaps(input: Input, scan: LogScan): List<String> = buildList {
        add("logcat_tail_and_ring_buffers_are_not_complete_history")
        add("uid_scope_is_not_package_or_pid_identity")
        add("redaction_is_best_effort_not_full_pii_detection")
        if (input.truncated) add("input_budget")
        if (scan.unrecognized > 0) add("unrecognized_lines_rejected_without_uid_or_time_inference")
        if (scan.parsed == 0) add("no_recognized_epoch_uid_records")
        if (scan.rows.isEmpty()) add("no_matching_session_records_observed")
    }

    private fun validateLogArguments(uid: Int, since: Long, limit: Int) {
        if (uid !in 0..MAX_ANDROID_UID || since < 0 || limit !in 1..MAX_LOG_ITEMS) invalidArguments()
    }
    private fun tokens(line: String) = line.trim().split(Regex("\\s+"))
    private fun strings(values: List<String>) = JsonArray(values.distinct().map(::JsonPrimitive))
    private fun percentile(values: List<Long>, percentile: Double): Long? =
        if (values.isEmpty()) null else values[(ceil(values.size * percentile).toInt() - 1).coerceAtLeast(0)]
    private fun invalidArguments(): Nothing = throw DeviceFailure("DEVICE_INVALID_ARGUMENTS")
}
