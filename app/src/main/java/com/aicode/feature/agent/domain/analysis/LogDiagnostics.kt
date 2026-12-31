package com.aicode.feature.agent.domain.analysis

import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

internal const val MAX_LOG_BYTES = 4L * 1024 * 1024
private val ansi = Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]")
private val secret = Regex(
    """(?i)\b(?:authorization|bearer|basic|cookie|password|passwd|secret|token|credentials?|private[ _-]?key|api[ _-]?key|access[ _-]?key)\b""" +
        """|\b[\w.-]{0,64}(?:password|passwd|token|secret|credential|api[_-]?key|private[_-]?key)[\w.-]{0,32}\s*["']?\s*[:=]""" +
        """|-----BEGIN |\b[a-z]+://[^/\s]*@|[?&][\w.-]+=|\b(?:sk-|gh[pousr]_|github_pat_|eyJ)[\w-]{10,}""",
)
internal fun String.summary(): String {
    val value = trim().take(512).filterNot(Char::isISOControl)
    val cut = secret.find(value)?.range?.first ?: return value
    return value.take(cut) + "[redacted]"
}

private val location = Regex("""(?i)^(.+?\.(?:kt|kts|java|xml|gradle|aidl|cpp|cc|c|h)):\s*\(?(\d{1,9})(?:[:,]\s*(\d{1,9}))?\)?(?:-\d+(?::\d+)?)?\s*:?\s*(.*)$""")
private val gradleAt = Regex("""(?i)^(?:Build|Settings) file '([^']+)' line: (\d{1,9})""")
private val severity = Regex("""(?i)^(error|warning|e|w):\s*""")
private val informational = Regex("""(?i)^(?:note|info|i):""")
private val task = Regex("""(?:^> Task |^Execution failed for task ')(:[\w.:-]+)""")
private val logPrefix = Regex("""^.*?\b(?:AndroidRuntime|ActivityManager|DEBUG|debuggerd|libc)(?:\(\s*\d+\))?\s*:\s*""")
private val exception = Regex("""^(Caused by: |Suppressed: )?([\w.$]+(?:Exception|Error|Throwable))(?::\s*(.*))?$""")
private val frame = Regex("""^at\s+([\w.$<>/-]+)\(([^():]*)(?::(\d{1,9}))?\)""")
private val nativeFrame = Regex("""^#(\d+)\s+pc\s+([a-fA-F0-9]+)\s+(\S+)(?:\s+\(([^)]*)\))?""")
private val signal = Regex("""(?i)^(?:fatal )?signal\s+(\d+)\s*\((SIG\w+)\)""")
private val nativePid = Regex("""(?i)\bpid:?\s*(\d+)\b""")
private val nativeTid = Regex("""(?i)\btid:?\s*(\d+)\b""")
private data class NativeFatal(val index: Int, val code: String, val pid: String?, val tid: String?) {
    fun matchesIds(line: String): Boolean {
        val otherPid = nativePid.find(line)?.groupValues?.get(1)
        val otherTid = nativeTid.find(line)?.groupValues?.get(1)
        return (pid == null || otherPid == null || pid == otherPid) && (tid == null || otherTid == null || tid == otherTid)
    }
}
private val thread = Regex("""^"([^"]+)"\s+.*\b(?:tid|sysTid)=\d+""")
private val frameworkPrefixes = listOf("android.", "com.android.", "androidx.", "java.", "javax.", "dalvik.", "kotlin.", "kotlinx.", "sun.")

internal fun ProjectQuery.diagnose(
    bytes: ByteArray, historyStatus: String? = null, exitCode: Int? = null,
    partialHistory: Boolean = false, checkpoint: () -> Unit,
): JsonObject {
    if (bytes.size > MAX_LOG_BYTES) throw AnalysisLimit()
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    if ('\u0000' in text) throw AnalysisInput()
    val page = AnalysisPage(this)
    page.incomplete = partialHistory
    val digest = MessageDigest.getInstance("SHA-256").apply {
        if (historyId != null) update("$historyId:$historyStatus:$exitCode:$partialHistory\u0000".toByteArray())
        update(bytes)
    }
    val lines = text.lineSequence().mapIndexed { i, raw ->
        if (i % 128 == 0) checkpoint()
        if (raw.length > 4096) page.incomplete = true
        ansi.replace(raw.take(4096), "").trim()
    }
    return if (tool == ProjectTool.BUILD) buildIssues(lines, page, digest, historyStatus, exitCode)
    else crashReport(lines, page, digest)
}

private fun buildIssues(
    lines: Sequence<String>, page: AnalysisPage, digest: MessageDigest, historyStatus: String?, exitCode: Int?,
): JsonObject {
    var errors = 0
    var warnings = 0
    var taskName: String? = null
    var gradleFailure = false
    var failureTitle = false
    var script: MatchResult? = null
    for ((index, line) in lines.withIndex()) {
        if (line.isEmpty()) continue
        if (line.startsWith("* ")) {
            gradleFailure = line == "* What went wrong:"
            failureTitle = gradleFailure
            continue
        }
        val buildFile = gradleAt.find(line)
        if (buildFile != null) { script = buildFile; continue }
        val clean = line.removePrefix("> ").trimStart()
        if (clean.startsWith("at ") || clean.startsWith("...")) continue
        (task.find(line) ?: task.find(clean))?.let { taskName = it.groupValues[1].take(160).summary() }
        val prefix = severity.find(clean)
        val content = clean.substring(prefix?.value?.length ?: 0).removePrefix("file://")
        val at = location.matchEntire(content)
        val details = at?.groupValues?.get(4) ?: content
        if (informational.containsMatchIn(clean) || at != null && informational.containsMatchIn(details)) continue
        val inner = severity.find(details)
        val explicit = inner ?: prefix
        val isFailure = clean.startsWith("Execution failed for task") || clean.startsWith("Caused by:") ||
            clean.startsWith("Could not ") || clean.startsWith("SDK location not found") ||
            clean.startsWith("Android resource linking failed") || clean.startsWith("AAPT:") ||
            failureTitle || gradleFailure && line.startsWith('>')
        failureTitle = false
        if (explicit == null && !isFailure && at == null) continue
        val warning = explicit?.groupValues?.get(1)?.startsWith('w', true) == true
        if (warning) warnings++ else errors++
        val file = (at ?: script)?.groupValues?.get(1)
        val row = (at ?: script)?.groupValues?.get(2)?.toIntOrNull()
        val column = at?.groupValues?.get(3)?.toIntOrNull()
        page.add {
            put("logLine", index + 1)
            put("severity", if (warning) "warning" else "error")
            put("message", details.substring(inner?.value?.length ?: 0).summary())
            if (file != null) put("file", file.summary())
            if (row != null) put("line", row)
            if (column != null) put("column", column)
            if (taskName != null) put("task", taskName)
        }
        script = null
    }
    return page.result(digest) {
        put("errors", errors)
        put("warnings", warnings)
        if (historyStatus != null) {
            put("source", "bounded_history")
            put("taskStatus", historyStatus)
            put("exitCode", exitCode)
        } else put("source", "file")
    }
}

private fun crashReport(lines: Sequence<String>, page: AnalysisPage, digest: MessageDigest): JsonObject {
    val kinds = linkedSetOf<String>()
    var process: String? = null
    var currentThread: String? = null
    var cause: String? = null
    var candidate: String? = null
    var crashes = 0
    var pendingFatal: NativeFatal? = null
    for ((index, raw) in lines.withIndex()) {
        if (raw.isBlank()) continue
        val line = logPrefix.replaceFirst(raw, "").trimStart()
        fun event(kind: String, detail: String) = page.add {
            put("logLine", index + 1)
            put("kind", kind)
            put("detail", detail.summary())
            currentThread?.let { put("thread", it) }
        }
        when {
            line.startsWith("FATAL EXCEPTION:") -> {
                kinds.add("java")
                pendingFatal = null
                crashes++
                currentThread = line.substringAfter(':').summary()
                event("fatal", line)
                continue
            }
            line.startsWith("Process: ") || line.startsWith("Cmdline: ") || line.startsWith("Cmd line: ") -> {
                process = line.substringAfter(": ").substringBefore(',').substringBefore(' ').summary()
                continue
            }
            line.startsWith("ANR in ") -> {
                kinds.add("anr")
                pendingFatal = null
                crashes++
                currentThread = null
                process = line.removePrefix("ANR in ").substringBefore(' ').summary()
                event("anr", line)
                continue
            }
            line.startsWith("Reason:") || line.startsWith("Subject:") -> {
                if ("anr" in kinds || line.contains("not responding", true) || line.contains("timed out", true)) {
                    kinds.add("anr")
                    event("reason", line.substringAfter(':'))
                }
                continue
            }
            line.startsWith("Abort message:") -> { kinds.add("native"); event("abort", line.substringAfter(':')); continue }
        }
        if (line.startsWith("pid:", true) && pendingFatal?.matchesIds(line) == false) pendingFatal = null
        val sig = signal.find(line)
        if (sig != null) {
            kinds.add("native")
            currentThread = null
            val code = sig.groupValues[1] + sig.groupValues[2].uppercase()
            val previous = pendingFatal
            pendingFatal = if (sig.value.startsWith("fatal", true)) {
                NativeFatal(index, code, nativePid.find(line)?.groupValues?.get(1), nativeTid.find(line)?.groupValues?.get(1))
            } else null
            if (pendingFatal == null && previous != null && index - previous.index <= 128 &&
                previous.code == code && previous.matchesIds(line)) continue
            crashes++
            event("signal", sig.value)
            continue
        }
        val threadHeader = thread.find(line)
        if (threadHeader != null) {
            currentThread = threadHeader.groupValues[1].summary()
            if (currentThread == "main") {
                if (kinds.isEmpty()) kinds.add("thread_dump")
                event("thread", line)
            }
            continue
        }
        val error = exception.matchEntire(line)
        if (error != null) {
            kinds.add("java")
            val relation = error.groupValues[1]
            if (!relation.startsWith("Suppressed")) cause = error.groupValues[2].summary()
            event(when { relation.isEmpty() -> "exception"; relation.startsWith("Caused") -> "cause"; else -> "suppressed" }, line)
            continue
        }
        val java = frame.find(line)
        if (java != null) {
            val symbol = java.groupValues[1].summary()
            val app = !frameworkPrefixes.any { symbol.startsWith(it) }
            if (kinds.isEmpty()) kinds.add("java")
            if (app && candidate == null && ("anr" !in kinds || currentThread == "main")) candidate = symbol
            page.add {
                put("kind", "frame")
                put("logLine", index + 1)
                put("symbol", symbol)
                put("file", java.groupValues[2].summary())
                put("line", java.groupValues[3].toIntOrNull())
                put("appCandidate", app)
                currentThread?.let { put("thread", it) }
            }
            continue
        }
        val native = nativeFrame.find(line) ?: continue
        pendingFatal = null
        kinds.add("native")
        page.add {
            put("kind", "native_frame")
            put("logLine", index + 1)
            put("pc", native.groupValues[2].take(16))
            put("library", native.groupValues[3].substringAfterLast('/').summary())
            put("symbol", native.groupValues[4].summary())
            currentThread?.let { put("thread", it) }
        }
    }
    return page.result(digest) {
        put("format", kinds.singleOrNull() ?: if (kinds.isEmpty()) "unknown" else "mixed")
        put("multipleReports", crashes > 1)
        if (crashes <= 1) {
            put("process", process)
            put("deepestException", cause)
            put("firstAppFrameCandidate", candidate)
        }
    }
}
