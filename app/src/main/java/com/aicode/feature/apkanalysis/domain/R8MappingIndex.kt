package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.json.Json

private const val CACHE_THRESHOLD = 64 * 1024
private const val INDEX_BYTES = 16 * 1024 * 1024
private const val MAX_BLOCKS = 65_536
private const val MAX_NAME_CHARS = 4 * 1024 * 1024
private const val MAX_LINES = 4_000_000
private const val MAX_LINE_CHARS = 8192
private const val MAX_NAME = 1024
private const val MAX_ALIASES = 256
private const val RESIDUAL_ID = "com.android.tools.r8.residualsignature"
private val mappingId = Regex("[a-zA-Z0-9._-]{1,128}")

private class ClassBlock(val owner: String, val start: Int, val end: Int)
private class CompiledClass {
    val originals = ArrayList<String>(1)
    val blocks = ArrayList<ClassBlock>(1)
    var skipped = 0
}

internal class R8MappingIndex private constructor(
    private val file: File,
    private val bytes: Int,
    private val checkpoint: () -> Unit,
    private val byCompiled: Map<String, CompiledClass>,
    private val byOriginal: Map<String, List<String>>,
    val mapId: String?,
    val reused: Boolean,
    val skipped: Int,
) {
    companion object {
        fun open(file: File, hash: String, source: String, checkpoint: () -> Unit): R8MappingIndex {
            checkpoint()
            val size = file.length()
            if (size > MAX_MAPPING_BYTES) throw ApkLimitExceeded()
            val bytes = size.toInt()
            fun decode(data: ByteBuffer, reused: Boolean): R8MappingIndex {
                if (data.number() != bytes) throw ApkDecodeFailed()
                val byCompiled = HashMap<String, CompiledClass>()
                val byOriginal = HashMap<String, ArrayList<String>>()
                var count = 0
                var remaining = MAX_NAME_CHARS
                var previous = 0
                while (true) {
                    val start = data.number()
                    if (start == -1) break
                    if (count++ % 256 == 0) checkpoint()
                    val end = data.number()
                    val bad = data.number()
                    if (count > MAX_BLOCKS || start <= previous || start > end || end > bytes || bad !in 0..(end - start)) {
                        throw ApkDecodeFailed()
                    }
                    previous = end
                    val owner = data.text(MAX_NAME)
                    val compiled = data.text(MAX_NAME)
                    remaining -= owner.length + compiled.length
                    if (remaining < 0 || !owner.mappingClass() || !compiled.mappingClass()) throw ApkDecodeFailed()
                    val group = byCompiled.getOrPut(compiled) { CompiledClass() }
                    val names = byOriginal.getOrPut(owner) { ArrayList(1) }
                    if (group.blocks.size >= MAX_ALIASES || names.size >= MAX_ALIASES) throw ApkLimitExceeded()
                    group.originals.add(owner)
                    group.blocks.add(ClassBlock(owner, start, end))
                    group.skipped += bad
                    names.add(compiled)
                }
                val skipped = data.number()
                val id = data.text(128).ifEmpty { null }
                if (count == 0 || skipped !in 0..bytes || id != null && !mappingId.matches(id) || data.hasRemaining()) {
                    throw ApkDecodeFailed()
                }
                checkpoint()
                return R8MappingIndex(file, bytes, checkpoint, byCompiled, byOriginal, id, reused, skipped)
            }
            if (bytes < CACHE_THRESHOLD || hash.isEmpty()) {
                val buffer = ByteArrayOutputStream()
                DataOutputStream(buffer).use { file.writeBlocks(it, bytes, checkpoint) }
                return decode(ByteBuffer.wrap(buffer.toByteArray()), false)
            }
            val cache = ApkIndexCache(requireNotNull(file.parentFile), source, hash, checkpoint)
            return cache.mapping(INDEX_BYTES, ::decode) { file.writeBlocks(it, bytes, checkpoint) }
        }
    }

    private var readBudget = 2 * MAX_MAPPING_BYTES

    fun originals(compiled: String): List<String> = byCompiled[compiled]?.originals.orEmpty()
    fun compiled(original: String): List<String> = byOriginal[original].orEmpty()
    fun skippedMembers(compiled: String): Int = byCompiled[compiled]?.skipped ?: 0

    fun visitMembers(compiled: String, accept: (owner: String, signature: String, name: String) -> Unit) {
        visit(compiled, false) { owner, signature, name, _ -> accept(owner, signature, name) }
    }

    fun visitSignatures(compiled: String, accept: (owner: String, signature: String, name: String, residual: String?) -> Unit) {
        visit(compiled, true, accept)
    }

    private fun visit(compiled: String, signatures: Boolean, accept: (String, String, String, String?) -> Unit) {
        checkpoint()
        val blocks = byCompiled[compiled]?.blocks ?: return
        file.inputStream().use { input ->
            if (input.channel.size() != bytes.toLong()) throw ApkSourceChanged()
            for (block in blocks) {
                readBudget -= block.end - block.start
                if (readBudget < 0) throw ApkLimitExceeded()
                var pending: String? = null
                var name = ""
                var residual: String? = null
                fun emit() {
                    val signature = pending ?: return
                    accept(block.owner, signature, name, residual)
                    pending = null
                    residual = null
                }
                input.lines(block.start, block.end, checkpoint) { line, _, _ ->
                    val first = line.indexOfFirst { !it.isWhitespace() }
                    if (first >= 0 && line[first] == '#') {
                        val signature = pending
                        if (signature != null && RESIDUAL_ID in line) {
                            residual = line.substring(first + 1).residualSignature('(' in signature)
                        }
                        return@lines
                    }
                    emit()
                    if (first <= 0) return@lines
                    val arrow = line.memberArrow(first)
                    if (arrow < 0) return@lines
                    name = line.substring(arrow + 4)
                    val signature = line.substring(first, arrow)
                    if (signatures) pending = signature else accept(block.owner, signature, name, null)
                }
                emit()
            }
        }
        checkpoint()
    }
}

private fun String.memberArrow(first: Int): Int {
    val arrow = lastIndexOf(" -> ")
    if (arrow <= first || arrow + 4 >= length) return -1
    for (i in arrow + 4 until length) if (this[i].isWhitespace() || this[i].isISOControl()) return -1
    return arrow
}

private fun String.residualSignature(method: Boolean): String? {
    val metadata = try {
        Json.decodeFromString<Map<String, String>>(this)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (metadata["id"] != RESIDUAL_ID) return null
    val signature = metadata["signature"] ?: return null
    if (signature.length !in 1..MAX_METHOD_SIGNATURE_LENGTH || signature.any { it.isWhitespace() || it.isISOControl() }) return null
    if (!method) return signature.takeIf { it != "V" && methodDescriptorToName(it) != null }
    if (!signature.startsWith('(') || methodDescriptorToName(signature.substringAfter(')', "")) == null) return null
    return try {
        signature.takeIf { it.uiParameters().all { type -> methodDescriptorToName(type) != null } }
    } catch (_: InvalidApk) {
        null
    }
}

private fun String.mappingClass() = length in 1..MAX_NAME && none { it.isWhitespace() || it.isISOControl() || it in "/;:()" }

private fun ByteBuffer.number(): Int {
    if (remaining() < 4) throw ApkDecodeFailed()
    return int
}

private fun ByteBuffer.text(maxChars: Int): String {
    val length = number()
    if (length !in 0..minOf(remaining(), maxChars * 3)) throw ApkDecodeFailed()
    return ByteArray(length).also { get(it) }.utf8(0, length)
}

private fun DataOutputStream.text(value: String) {
    val encoded = value.toByteArray()
    writeInt(encoded.size)
    write(encoded)
}

private fun File.writeBlocks(output: DataOutputStream, bytes: Int, checkpoint: () -> Unit) {
    var lines = 0
    var count = 0
    var remaining = MAX_NAME_CHARS
    var skipped = 0
    var mapId: String? = null
    var invalidId = false
    var owner: String? = null
    var compiled = ""
    var start = 0
    var badMembers = 0
    fun finish(end: Int) {
        val original = owner ?: return
        output.writeInt(start)
        output.writeInt(end)
        output.writeInt(badMembers)
        output.text(original)
        output.text(compiled)
        owner = null
        badMembers = 0
    }
    output.writeInt(bytes)
    inputStream().use { input ->
        input.lines(0, bytes, checkpoint) { line, offset, next ->
            if (++lines > MAX_LINES) throw ApkLimitExceeded()
            if (line.isEmpty()) return@lines
            if (line.startsWith("# pg_map_id:")) {
                val id = line.substringAfter(':').trim()
                if (count != 0 || !mappingId.matches(id) || mapId != null && mapId != id) {
                    invalidId = true
                    skipped++
                } else mapId = id
                return@lines
            }
            if (line.first() == '#') return@lines
            if (line.first().isWhitespace()) {
                val first = line.indexOfFirst { !it.isWhitespace() }
                if (owner != null && first >= 0 && line[first] != '#' && line.memberArrow(first) < 0) badMembers++
                return@lines
            }
            finish(offset)
            val arrow = line.lastIndexOf(" -> ")
            if (arrow < 1 || !line.endsWith(':')) {
                skipped++
                return@lines
            }
            val original = line.substring(0, arrow)
            compiled = line.substring(arrow + 4, line.lastIndex)
            if (!original.mappingClass() || !compiled.mappingClass()) {
                skipped++
                return@lines
            }
            remaining -= original.length + compiled.length
            if (++count > MAX_BLOCKS || remaining < 0) throw ApkLimitExceeded()
            owner = original
            start = next
        }
    }
    if (count == 0) throw ApkDecodeFailed()
    finish(bytes)
    output.writeInt(-1)
    output.writeInt(skipped)
    output.text(if (invalidId) "" else mapId.orEmpty())
}

private inline fun FileInputStream.lines(
    start: Int, end: Int, checkpoint: () -> Unit, consume: (String, Int, Int) -> Unit,
) {
    if (start == end) return
    channel.position(start.toLong())
    val buffer = ByteArray(minOf(32 * 1024, end - start))
    var offset = start
    var left = 0
    while (offset + left < end) {
        checkpoint()
        val read = read(buffer, left, minOf(buffer.size, end - offset) - left)
        if (read <= 0) throw ApkSourceChanged()
        val size = left + read
        var from = 0
        for (i in left until size) {
            if (buffer[i] != '\n'.code.toByte()) continue
            consume(buffer.mappingLine(from, i), offset + from, offset + i + 1)
            from = i + 1
        }
        left = size - from
        if (left > MAX_LINE_CHARS * 3) throw ApkLimitExceeded()
        if (left > 0 && from != 0) buffer.copyInto(buffer, 0, from, size)
        offset += from
    }
    if (left != 0) consume(buffer.mappingLine(0, left), offset, end)
}

private fun ByteArray.mappingLine(start: Int, end: Int): String {
    if (end - start > MAX_LINE_CHARS * 3) throw ApkLimitExceeded()
    val line = utf8(start, end)
    if (line.length > MAX_LINE_CHARS) throw ApkLimitExceeded()
    return line.trimEnd().removePrefix("\uFEFF")
}

private fun ByteArray.utf8(start: Int, end: Int): String {
    val text = String(this, start, end - start, Charsets.UTF_8)
    if ('\uFFFD' !in text) return text
    return try {
        decodeToString(start, end, throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        throw ApkDecodeFailed()
    }
}
