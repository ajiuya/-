package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class RetraceFrame(val owner: String, val member: String?, val line: Int?)
internal data class RetraceOriginal(val owner: String, val signature: String?, val line: Int?) {
    val member get() = signature?.substringAfter(' ')?.substringBefore('(')?.substringAfterLast('.')
}
internal class RetraceMapping(
    val matches: Map<RetraceFrame, List<RetraceOriginal>>, val mapId: String?, val skipped: Int,
)

private val lineRange = Regex("^(\\d+):(\\d+):")
private val originalLines = Regex(":(\\d+)(?::(\\d+))?$")

internal fun stackFrame(value: String, strict: Boolean): RetraceFrame? {
    val text = value.trim().removePrefix("at ")
    val qualified = text.substringBefore('(')
    val method = qualified.substringAfterLast('/')
    if ('(' !in text || ')' !in text || '.' !in method || method.any(Char::isWhitespace)) return null
    val location = text.substringAfter('(').substringBefore(')')
    val line = location.substringAfterLast(':', "").toIntOrNull()
    val owner = method.substringBeforeLast('.')
    val member = method.substringAfterLast('.')
    if (strict) {
        if (!text.endsWith(')') || qualified.any { it.isWhitespace() || it == ':' } ||
            !owner.isTraceClass() || !member.isTraceMember()) return null
        if (!value.trimStart().startsWith("at ") && line == null && location != "Native Method" && location != "Unknown Source") return null
    }
    return RetraceFrame(owner, member, line?.takeIf { !strict || it >= 0 })
}

private fun String.isTraceIdentifier() = isNotEmpty() && all { it.isLetterOrDigit() || it == '_' || it == '$' || it == '-' }
private fun String.isTraceClass() = length <= 512 && split('.').all { it.isTraceIdentifier() }
private fun String.isTraceMember() = length <= 512 && (isTraceIdentifier() || this == "<init>" || this == "<clinit>")

private fun RetraceFrame.original(owner: String, mapping: String): RetraceOriginal? {
    val range = lineRange.find(mapping)
    val start = range?.groupValues?.get(1)?.toIntOrNull()
    val end = range?.groupValues?.get(2)?.toIntOrNull()
    if (range != null && (start == null || end == null || start > end || line != null && line !in start..end)) return null
    val raw = if (range != null) mapping.substring(range.value.length) else mapping
    if (' ' !in raw || line != null && '(' !in raw) return null
    val original = originalLines.find(raw)
    val source = original?.groupValues?.get(1)?.toIntOrNull()
    val last = original?.groupValues?.get(2)?.toIntOrNull()
    val sourceLine = when {
        line == null -> null
        source == null -> line.takeIf { original == null || range == null }
        last == null || last == source || start == null -> source
        else -> (source.toLong() + line - start).takeIf { it in source.toLong()..last.toLong() }?.toInt()
    }
    val signature = raw.take(original?.range?.first ?: raw.length)
    val qualified = signature.substringAfter(' ').substringBefore('(')
    return RetraceOriginal(qualified.substringBeforeLast('.', owner), signature, sourceLine)
}

internal fun ApkQuery.retraceFrames(): List<RetraceFrame> {
    if (section != "stack") return listOf(RetraceFrame(requireNotNull(className), memberName, null))
    val frames = requireNotNull(stackTrace).lineSequence().mapNotNull { stackFrame(it, tool == ApkTool.CRASH_TRACE) }
        .take(129).toList()
    if (frames.isEmpty()) throw InvalidDexPosition()
    if (frames.size > 128) throw ApkLimitExceeded()
    return frames
}

internal fun ApkQuery.readRetraceMapping(
    file: File, frames: List<RetraceFrame>, checkpoint: () -> Unit,
): RetraceMapping {
    val wanted = frames.distinct().groupBy { it.owner }
    val matches = mutableMapOf<RetraceFrame, MutableList<RetraceOriginal>>()
    var remaining = 2_000_000
    var skipped = 0
    fun record(frame: RetraceFrame, original: RetraceOriginal) {
        if (tool == ApkTool.CRASH_TRACE && (!original.owner.isTraceClass() || original.member?.isTraceMember() != true ||
                original.signature?.endsWith(')') != true)) {
            skipped++
            return
        }
        val list = matches.getOrPut(frame) { mutableListOf() }
        remaining -= original.owner.length + (original.signature?.length ?: 0)
        if (list.size >= 256 || remaining < 0) throw ApkLimitExceeded()
        list.add(original)
    }
    var owner: String? = null
    var selected = emptyList<RetraceFrame>()
    var classes = 0
    var mapId: String? = null
    fun parseLine(raw: String) {
        val line = raw.trimEnd().removePrefix("\uFEFF")
        if (line.isEmpty()) return
        if (line.trimStart().startsWith('#')) {
            if (line.startsWith("# pg_map_id:")) mapId = line.substringAfter(':').trim().take(128)
            return
        }
        val arrow = line.lastIndexOf(" -> ")
        if (!line.first().isWhitespace()) {
            selected = emptyList()
            owner = null
            if (arrow < 1 || !line.endsWith(':')) { skipped++; return }
            val obfuscated = line.substring(arrow + 4).dropLast(1)
            val original = line.substring(0, arrow)
            if (obfuscated.isBlank() || original.any(Char::isWhitespace) || original.length > 1024) { skipped++; return }
            classes++
            owner = original
            selected = wanted[obfuscated].orEmpty()
            for (frame in selected) if (frame.member == null) record(frame, RetraceOriginal(original, null, null))
        } else if (selected.isNotEmpty()) {
            if (arrow < 1) { skipped++; return }
            val name = line.substring(arrow + 4)
            val signature = line.substring(0, arrow).trimStart()
            if (section == "stack" && '(' !in signature) return
            for (frame in selected) if (frame.member == name) {
                frame.original(requireNotNull(owner), signature)?.let { record(frame, it) }
            }
        }
    }
    file.inputStream().reader(StandardCharsets.UTF_8).use { input ->
        val buffer = CharArray(16 * 1024)
        val line = StringBuilder()
        while (true) {
            checkpoint()
            val size = input.read(buffer)
            if (size < 0) break
            for (i in 0 until size) {
                if (buffer[i] == '\n') {
                    parseLine(line.toString())
                    line.setLength(0)
                } else {
                    if (line.length >= 8192) throw ApkLimitExceeded()
                    line.append(buffer[i])
                }
            }
        }
        if (line.isNotEmpty()) parseLine(line.toString())
    }
    if (classes == 0) throw ApkDecodeFailed()
    return RetraceMapping(matches, mapId, skipped)
}

internal fun ApkQuery.retrace(file: File, hash: String, checkpoint: () -> Unit): JsonObject {
    val frames = retraceFrames()
    val mapping = readRetraceMapping(file, frames, checkpoint)
    val matches = mapping.matches
    val page = ApkPage(this)
    for ((index, frame) in frames.withIndex()) {
        val candidates = matches[frame].orEmpty()
        for (candidate in candidates.ifEmpty { listOf(null) }) {
            page.add { buildJsonObject {
                put("frame", index)
                put("className", frame.owner)
                put("memberName", frame.member)
                put("line", frame.line)
                put("originalClass", candidate?.owner)
                put("originalSignature", candidate?.signature)
                put("originalLine", candidate?.line)
                put("candidates", candidates.size)
            } }
        }
    }
    return buildJsonObject {
        put("sha256", hash)
        put("section", section)
        put("mappingId", mapping.mapId)
        put("mappingMatch", "user_supplied_unverified")
        put("unresolved", frames.count { it !in matches })
        put("ambiguousOrInlined", frames.count { matches[it].orEmpty().size > 1 })
        put("skipped", mapping.skipped)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
        put("complete", page.nextOffset == null && mapping.skipped == 0 && frames.all { it in matches })
    }
}
