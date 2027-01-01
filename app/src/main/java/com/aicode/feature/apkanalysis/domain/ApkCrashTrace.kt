package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.security.MessageDigest
import java.util.BitSet
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private class TraceBudget {
    var units = 4_000_000
    var handlers = 1_000_000
    var debugOps = 1_000_000
    var descriptors = 2_000_000
}

private class TraceCode(
    val status: String, val digest: String? = null, val positions: Map<Int, List<Int>> = emptyMap(),
)

private class TraceMethod(val dex: String, val index: Int, val descriptor: String, val code: TraceCode) {
    fun addresses(line: Int?) = if (line == null) emptyList() else code.positions[line].orEmpty()
}

private fun DexMethodTable.debugExtents(part: DexAnalysisIndex, budget: TraceBudget, checkpoint: () -> Unit): Map<Int, Int> {
    val longest = hashMapOf<Int, Int>()
    part.codeOffsets { offset ->
        if (--budget.debugOps < 0) throw ApkLimitExceeded()
        val code = codeItem(offset, checkpoint) { count ->
            budget.handlers -= count
            if (budget.handlers < 0) throw ApkLimitExceeded()
            true
        } ?: return@codeOffsets
        if (!code.hasDebugInfo || code.size !in 1..524_288) return@codeOffsets
        val id = bytes.getInt(offset + 8)
        if ((longest[id] ?: 0) < code.size) longest[id] = code.size
    }
    return longest
}

private fun DexMethodTable.linePositions(
    offset: Int, body: DexCodeItem, wanted: Set<Int>, budget: TraceBudget, checkpoint: () -> Unit,
    extents: Lazy<Map<Int, Int>>,
): Map<Int, List<Int>>? {
    val starts = BitSet(body.size)
    var pc = 0
    var instructions = 0
    while (pc < body.size) {
        if (instructions++ % 256 == 0) checkpoint()
        val word = body.word(pc)
        val width = dexItemWidth(pc, body.size, header.version, word, body::word)
        if (width == 0) throw InvalidApk()
        if (word == 0 || word and 255 != 0) starts.set(pc)
        pc += width
    }
    val end = dataEnd.toInt()
    val debugOffset = bytes.getInt(offset + 8)
    var cursor = debugOffset
    fun byte(): Int {
        if (cursor >= end) throw InvalidApk()
        return bytes[cursor++].toInt() and 255
    }
    fun unsigned(max: Int): Int {
        val (value, next) = readMethodUleb(bytes, cursor, end) ?: throw InvalidApk()
        if (value > max) throw InvalidApk()
        cursor = next
        return value.toInt()
    }
    fun lineDelta(): Int {
        var value = 0L
        for (shift in 0..28 step 7) {
            val op = byte()
            value = value or ((op and 127).toLong() shl shift)
            if (op < 128) {
                if (op and 64 != 0) value = value or (-1L shl (shift + 7))
                if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) throw InvalidApk()
                return value.toInt()
            }
        }
        throw InvalidApk()
    }
    var line = unsigned(Int.MAX_VALUE).toLong()
    var pcSequence = line == 1L
    repeat(unsigned(512)) { if (unsigned(header.strings) != 0) pcSequence = false }
    var address = 0
    var emitted = false
    var requiresPcSequence = false
    val matches = mutableMapOf<Int, MutableList<Int>>()
    while (true) {
        if (budget.debugOps-- % 256 == 0) checkpoint()
        if (budget.debugOps < 0) throw ApkLimitExceeded()
        val op = byte()
        if (op == 0) {
            if (requiresPcSequence && address < body.size - 1) throw InvalidApk()
            return matches.takeIf { emitted }
        }
        if (op != (if (emitted) 30 else 14)) {
            if (requiresPcSequence) throw InvalidApk()
            pcSequence = false
        }
        when (op) {
            1 -> address += unsigned(body.size - address)
            2 -> line += lineDelta()
            3, 4 -> {
                unsigned(body.registers - 1)
                unsigned(header.strings)
                unsigned(header.types)
                if (op == 4) unsigned(header.strings)
            }
            5, 6 -> unsigned(body.registers - 1)
            7, 8 -> Unit
            9 -> unsigned(header.strings)
            else -> {
                val adjusted = op - 10
                address += adjusted / 15
                line += adjusted % 15 - 4
                if (line !in 0L..Int.MAX_VALUE.toLong()) throw InvalidApk()
                // R8 shares a sequential PC table across methods. Ignore its tail only if a longer body uses this exact table.
                if (address >= body.size) {
                    if (!pcSequence || address >= (extents.value[debugOffset] ?: 0)) throw InvalidApk()
                    requiresPcSequence = true
                    continue
                }
                emitted = true
                if (!starts[address]) {
                    if (!pcSequence) throw InvalidApk()
                    requiresPcSequence = true
                } else if (line.toInt() in wanted) {
                    val hits = matches.getOrPut(line.toInt()) { mutableListOf() }
                    if (hits.lastOrNull() != address) {
                        if (hits.size >= 256) throw ApkLimitExceeded()
                        hits.add(address)
                    }
                }
            }
        }
        if (line !in 0L..Int.MAX_VALUE.toLong()) throw InvalidApk()
    }
}

private fun DexMethodTable.traceCode(
    offset: Int, wanted: Set<Int>, budget: TraceBudget, checkpoint: () -> Unit, extents: Lazy<Map<Int, Int>>,
): TraceCode {
    val body = codeItem(offset, checkpoint) {
        budget.handlers -= it
        if (budget.handlers < 0) throw ApkLimitExceeded()
        true
    } ?: throw InvalidApk()
    if (body.size <= 0) throw InvalidApk()
    if (body.size > 524_288 || body.size > budget.units) throw ApkLimitExceeded()
    budget.units -= body.size
    val code = bytes.duplicate()
    code.position(offset + 16)
    code.limit(code.position() + body.size * 2)
    val digest = MessageDigest.getInstance("SHA-256").apply { update(code) }.digest().digestHex()
    if (wanted.isEmpty()) return TraceCode("missing_frame_line", digest)
    if (!body.hasDebugInfo) return TraceCode("missing_line_table", digest)
    val positions = try {
        linePositions(offset, body, wanted, budget, checkpoint, extents)
    } catch (_: InvalidApk) {
        return TraceCode("invalid_line_table", digest)
    } catch (_: ApkLimitExceeded) {
        return TraceCode("line_table_limit", digest)
    }
    return if (positions == null) TraceCode("missing_line_table", digest) else TraceCode("line_not_found", digest, positions)
}

private val RetraceFrame.key get() = owner to member

private fun ApkReport.traceMethods(
    file: File, source: String, page: AnalysisPage, frames: List<RetraceFrame>, checkpoint: () -> Unit,
): Map<Pair<String, String?>, List<TraceMethod>> {
    val wanted = frames.groupBy { it.key }.mapValues { (_, group) -> group.mapNotNull { it.line }.toSet() }
    val owners = frames.map { it.owner.hashCode() }.toSet()
    val methods = mutableMapOf<Pair<String, String?>, MutableList<TraceMethod>>()
    val budget = TraceBudget()
    val parts = indexDex(file, source, page, checkpoint)
    ZipFile(file).use { zip ->
        for (part in parts) {
            if (!part.membersComplete) page.skip(part.dex, "partial_members")
            val table by lazy {
                val entry = archive.dex.first { it.file.path == part.dex }
                val buffer = zip.entryBuffer(entry.file, requireNotNull(file.parentFile), checkpoint)
                DexMethodTable.open(buffer, DexMethodBudget(), checkpoint) ?: throw InvalidApk()
            }
            val extents = lazy(LazyThreadSafetyMode.NONE) { table.debugExtents(part, budget, checkpoint) }
            part.methods(owners) { index, method, flags ->
                if (flags == -1) return@methods
                val key = method.owner to method.name
                val lines = wanted[key] ?: return@methods
                if ((methods[key]?.size ?: 0) >= 256 || method.descriptor.length > budget.descriptors) {
                    page.skip(part.dex, "method_candidates_limit")
                    return@methods
                }
                budget.descriptors -= method.descriptor.length
                checkpoint()
                val offset = part.codeOffset(index)
                val code = try {
                    if (offset == 0) TraceCode("no_code") else table.traceCode(offset, lines, budget, checkpoint, extents)
                } catch (_: InvalidApk) {
                    TraceCode("invalid_code")
                } catch (_: ApkLimitExceeded) {
                    TraceCode("code_limit")
                }
                if (code.status.startsWith("invalid_") || code.status.endsWith("_limit")) page.skip(part.dex, code.status)
                methods.getOrPut(key) { mutableListOf() }.add(TraceMethod(part.dex, index, method.descriptor, code))
            }
        }
    }
    return methods
}

internal fun ApkReport.crashTrace(
    file: File, request: ApkQuery, source: String, mapping: File?, mappingHash: String?, checkpoint: () -> Unit,
): JsonObject {
    require((mapping == null) == (mappingHash == null))
    val frames = request.retraceFrames()
    val page = AnalysisPage(request)
    val definitions = traceMethods(file, source, page, frames, checkpoint)
    val index = mapping?.let { R8MappingIndex.open(it, requireNotNull(mappingHash), source, checkpoint) }
    val match = mappingMatch(file, index, checkpoint)
    if (match == "user_supplied_unverified") page.skip("mapping", "unverified_build")
    val retraced = if (match == "id_mismatch") {
        page.skip("mapping", "mapping_id_mismatch")
        null
    } else mapping?.let { request.readRetraceMapping(it, frames.filter { frame -> frame.key in definitions }, checkpoint, index) }
    var unresolved = 0
    var ambiguous = 0
    var unlocated = 0
    var unmapped = 0
    for ((frameIndex, frame) in frames.withIndex()) {
        checkpoint()
        val methods = definitions[frame.key].orEmpty()
        val originals = retraced?.matches?.get(frame).orEmpty()
        val descriptors = methods.map { it.descriptor }.toSet()
        val locations = methods.count { it.addresses(frame.line).isNotEmpty() }
        if (methods.isEmpty()) unresolved++
        if (retraced != null && originals.isEmpty()) unmapped++
        if (locations == 0) unlocated++
        if (methods.size > 1 || originals.size > 1 || methods.any { it.addresses(frame.line).size > 1 }) ambiguous++
        for ((candidate, method) in methods.ifEmpty { listOf(null) }.withIndex()) {
            val addresses = method?.addresses(frame.line).orEmpty()
            val status = when {
                method == null -> "unresolved_method"
                frame.line == null -> "missing_frame_line"
                addresses.size > 1 -> "multiple_addresses"
                addresses.isNotEmpty() -> "matched"
                else -> method.code.status
            }
            val emitOriginals = retraced != null && candidate == 0
            for (start in 0 until (if (emitOriginals) maxOf(1, originals.size) else 1) step 8) {
                checkpoint()
                page.add {
                    put("frame", frameIndex)
                    put("className", frame.owner)
                    put("memberName", frame.member)
                    put("line", frame.line)
                    put("methodCandidates", methods.size)
                    put("lineMatchedMethods", locations)
                    put("overloaded", descriptors.size > 1)
                    put("ambiguousDefinitions", descriptors.size < methods.size)
                    put("dex", method?.dex)
                    put("methodIndex", method?.index)
                    put("descriptor", method?.descriptor)
                    put("codeSha256", method?.code?.digest)
                    put("lineStatus", status)
                    put("address", addresses.singleOrNull())
                    if (addresses.size > 1) put("addresses", JsonArray(addresses.map(::JsonPrimitive)))
                    if (retraced != null) {
                        put("mappingCandidates", originals.size)
                        put("ambiguousOrInlined", originals.size > 1)
                    }
                    if (emitOriginals) {
                        if (originals.size > 8) put("mappingOffset", start)
                        put("originals", JsonArray(originals.subList(start, minOf(originals.size, start + 8)).map { original ->
                            buildJsonObject {
                                put("originalClass", original.owner)
                                put("originalMember", original.member)
                                put("originalLine", original.line)
                            }
                        }))
                    }
                }
            }
        }
    }
    page.ambiguous = ambiguous > 0 || unlocated > 0 || unmapped > 0 || (retraced?.skipped ?: 0) > 0 || request.startDex > 0
    return buildJsonObject {
        for ((key, value) in page.result(sha256)) put(key, value)
        put("mappingSha256", mappingHash)
        put("mappingMatch", match)
        if (index != null) put("mappingIndexHit", index.reused)
        if (retraced != null) {
            put("mappingSkipped", retraced.skipped)
            put("mappingUnresolved", unmapped)
            put("mappingScope", "frame_candidates_only")
        }
        put("addressUnit", "code_unit")
        put("codeHashScope", "dex_insns_bytes")
        put("evidenceScope", "method_names_and_line_entries_only")
        put("frames", frames.size)
        put("unresolved", unresolved)
        put("unlocated", unlocated)
        put("ambiguousOrInlined", ambiguous)
    }
}
