package com.aicode.feature.apkanalysis.domain

import java.io.File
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

internal fun RetraceFrame.original(owner: String, mapping: String): RetraceOriginal? {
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
    file: File, frames: List<RetraceFrame>, checkpoint: () -> Unit, index: R8MappingIndex? = null,
): RetraceMapping {
    if (frames.size > 128) throw ApkLimitExceeded()
    val blocks = index ?: R8MappingIndex.open(file, "", "", checkpoint)
    val wanted = frames.distinct().groupBy { it.owner }
    val matches = mutableMapOf<RetraceFrame, MutableList<RetraceOriginal>>()
    var remaining = 2_000_000
    var skipped = blocks.skipped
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
    for ((compiled, selected) in wanted) {
        checkpoint()
        skipped += blocks.skippedMembers(compiled)
        for (frame in selected) if (frame.member == null) {
            for (owner in blocks.originals(compiled)) record(frame, RetraceOriginal(owner, null, null))
        }
        val byName = selected.filter { it.member != null }.groupBy { it.member }
        if (byName.isEmpty()) continue
        blocks.visitMembers(compiled) { owner, signature, name ->
            val candidates = byName[name] ?: return@visitMembers
            if (section == "stack" && '(' !in signature) return@visitMembers
            for (frame in candidates) frame.original(owner, signature)?.let { record(frame, it) }
        }
    }
    return RetraceMapping(matches, blocks.mapId, skipped)
}

internal fun ApkQuery.retrace(file: File, hash: String, source: String = "", checkpoint: () -> Unit): JsonObject {
    val frames = retraceFrames()
    val blocks = R8MappingIndex.open(file, hash, source, checkpoint)
    val mapping = readRetraceMapping(file, frames, checkpoint, blocks)
    val matches = mapping.matches
    val page = ApkPage(this)
    for ((index, frame) in frames.withIndex()) {
        checkpoint()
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
        put("mappingIndexHit", blocks.reused)
        put("mappingMatch", "user_supplied_unverified")
        put("unresolved", frames.count { it !in matches })
        put("ambiguousOrInlined", frames.count { matches[it].orEmpty().size > 1 })
        put("skipped", mapping.skipped)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
        put("complete", page.nextOffset == null && mapping.skipped == 0 && frames.all { it in matches })
    }
}
