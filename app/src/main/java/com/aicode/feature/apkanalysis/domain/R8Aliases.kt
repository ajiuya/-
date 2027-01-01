package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.nio.ByteOrder
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

private val mapIdField = Regex(""""pg-map-id"\s*:""")
private val markerPrefix = "~~R8{".toByteArray()

internal fun ApkReport.mappingMatch(file: File, mapping: R8MappingIndex?, checkpoint: () -> Unit): String {
    if (mapping == null) return "not_supplied"
    val expected = mapping.mapId ?: return "user_supplied_unverified"
    var found = false
    var partial = false
    var bytesLeft = 192L shl 20
    var stringsLeft = 2_000_000
    var markersLeft = 128
    ZipFile(file).use { zip ->
        for (entry in archive.dex) {
            checkpoint()
            val header = entry.header
            if (header == null || entry.file.bytes > minOf(DEX_BATCH_BYTES, bytesLeft) || header.strings > stringsLeft) {
                partial = true
                continue
            }
            bytesLeft -= entry.file.bytes
            stringsLeft -= header.strings
            val data = zip.entryBuffer(entry.file, requireNotNull(file.parentFile), checkpoint).order(ByteOrder.LITTLE_ENDIAN)
            val table = DexMethodTable.open(data, DexMethodBudget(), checkpoint)
            if (table == null) {
                partial = true
                continue
            }
            val base = data.getInt(60)
            val end = table.dataEnd.toInt()
            for (id in 0 until header.strings) {
                if (id % 1024 == 0) checkpoint()
                val at = data.getInt(base + id * 4)
                if (at !in table.dataStart.toInt() until end) { partial = true; continue }
                val length = readMethodUleb(data, at, end)
                if (length == null) { partial = true; continue }
                val start = length.second
                if (start > end - markerPrefix.size || data[start] != markerPrefix[0] ||
                    !markerPrefix.indices.all { data[start + it] == markerPrefix[it] }) continue
                if (--markersLeft < 0) return "user_supplied_unverified"
                val marker = table.literal(id.toLong(), 4096)
                if (marker == null) { partial = true; continue }
                if (!marker.endsWith('}')) continue
                val fields = try {
                    Json.parseToJsonElement(marker.substring(4)) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (fields == null) { partial = true; continue }
                val field = fields["pg-map-id"] ?: continue
                if (field !is JsonPrimitive || !field.isString || mapIdField.findAll(marker).singleOrNull() == null) {
                    partial = true
                    continue
                }
                if (expected != field.content) return "id_mismatch"
                found = true
            }
        }
    }
    return if (found && !partial) "id_match" else "user_supplied_unverified"
}

private val jvmPrimitives = mapOf("boolean" to "Z", "byte" to "B", "short" to "S", "char" to "C", "int" to "I",
    "long" to "J", "float" to "F", "double" to "D", "void" to "V")

private fun String.r8Type(): String? {
    var end = length
    while (end >= 2 && this[end - 2] == '[' && this[end - 1] == ']') end -= 2
    val name = substring(0, end)
    val dimensions = (length - end) / 2
    if (dimensions > 255 || dimensions > 0 && name == "void") return null
    val type = jvmPrimitives[name] ?: name.takeIf { it.uiClassName() }?.dexDescriptor() ?: return null
    return "[".repeat(dimensions) + type
}

internal fun RetraceOriginal.prototype(): String? {
    val text = signature?.takeIf { it.endsWith(')') && '(' in it } ?: return null
    val result = text.substringBefore(' ').r8Type() ?: return null
    val params = text.substringAfter('(').dropLast(1)
    return buildString {
        append('(')
        if (params.isNotEmpty()) {
            if (params.count { it == ',' } >= 512) return null
            for (param in params.split(',')) append(param.trim().r8Type()?.takeUnless { it == "V" } ?: return null)
        }
        append(')').append(result)
    }.takeIf { it.length <= MAX_METHOD_SIGNATURE_LENGTH }
}

internal class R8Aliases(
    private val mapping: R8MappingIndex?, private val page: AnalysisPage, private val checkpoint: () -> Unit,
) {
    private val members = LinkedHashMap<String, Map<String, MethodKey?>>(64, 0.75f, true)
    private var remaining = 2_000_000
    private var remainingClasses = 4096
    private var storedChars = 0
    // Eviction affects the lookup budget, so the limit must not vary with GC between pages.
    private val cacheLimit = (Runtime.getRuntime().maxMemory() / 128).coerceIn(256_000, 2_000_000).toInt()

    fun owner(compiled: String): String {
        val candidates = mapping?.originals(compiled) ?: return compiled
        if (candidates.size > 1) page.ambiguous = true
        return candidates.singleOrNull()?.takeIf { it.uiClassName() } ?: compiled
    }

    fun compiledNames(owner: String): Set<String> = buildSet {
        add(owner)
        for (name in mapping?.compiled(owner).orEmpty()) if (!name.startsWith("R8\$\$REMOVED\$\$") && name.uiClassName()) add(name)
    }

    fun descriptor(value: String): String {
        if (mapping == null || 'L' !in value) return value
        var offset = 0
        val mapped = StringBuilder(value.length)
        while (true) {
            val start = value.indexOf('L', offset)
            if (start < 0) break
            val end = value.indexOf(';', start)
            if (end < 0) return value
            val name = value.substring(start + 1, end).replace('/', '.')
            mapped.append(value, offset, start).append(owner(name).dexDescriptor())
            if (mapped.length > MAX_METHOD_SIGNATURE_LENGTH) {
                page.skip("mapping", "mapped_signature_limit")
                return value
            }
            offset = end + 1
        }
        if (mapped.length + value.length - offset > MAX_METHOD_SIGNATURE_LENGTH) {
            page.skip("mapping", "mapped_signature_limit")
            return value
        }
        return mapped.append(value, offset, value.length).toString()
    }

    fun types(key: MethodKey): MethodKey {
        if (mapping == null) return key
        val name = owner(key.owner)
        val signature = descriptor(key.descriptor)
        return if (name == key.owner && signature == key.descriptor) key else MethodKey(name, key.name, signature)
    }

    fun method(key: MethodKey): MethodKey {
        if (mapping == null) return key
        val typed = types(key)
        val source = original(key, typed) ?: return typed
        // Argument registers always refer to the compiled ABI, even if R8 dropped parameters.
        return if (source.name == typed.name) typed else typed.copy(name = source.name)
    }

    fun original(key: MethodKey, typed: MethodKey = types(key)): MethodKey? {
        if (mapping?.originals(key.owner)?.size != 1 || key.name.startsWith('<')) return null
        val names = members[key.owner] ?: loadMembers(key.owner, typed.owner)
        val residual = key.name + ':' + key.descriptor
        val signature = key.name + typed.descriptor
        val match = if (residual in names) residual else signature
        val member = names[match]
        if (member == null && match in names || residual in names && signature in names && names[signature] != member) {
            page.ambiguous = true
            return null
        }
        return member
    }

    private fun loadMembers(compiled: String, original: String): Map<String, MethodKey?> {
        checkpoint()
        if (--remainingClasses < 0 || remaining <= 0) {
            page.skip("mapping", "alias_lookup_limit")
            return emptyMap()
        }
        val frame = RetraceFrame(original, null, null)
        val names = mutableMapOf<String, MethodKey?>()
        var size = 0
        val index = requireNotNull(mapping)
        if (index.skippedMembers(compiled) > 0) page.skip("mapping", "partial_mapping")
        index.visitSignatures(compiled) { owner, signature, name, residual ->
            if (--remaining < 0 || size > 250_000 || names.size >= 4096 || owner != original || '(' !in signature) return@visitSignatures
            val candidate = frame.original(owner, signature) ?: return@visitSignatures
            if (candidate.owner != original) return@visitSignatures
            val member = candidate.member?.takeIf { it.uiIdentifier() } ?: return@visitSignatures
            val prototype = candidate.prototype() ?: return@visitSignatures
            val key = if (residual != null) name + ':' + residual else name + prototype
            val source = MethodKey(owner, member, prototype)
            if (key !in names) {
                names[key] = source
                size += key.length + member.length + prototype.length
            } else if (names[key] != source) {
                names[key]?.let { size -= it.name.length + it.descriptor.length }
                names[key] = null
            }
        }
        if (remaining < 0 || size > 250_000 || names.size >= 4096) {
            page.skip("mapping", "alias_member_limit")
            names.clear()
            size = 0
        }
        while (members.size >= 256 || storedChars + size > cacheLimit) {
            val previous = members.entries.iterator().run { next().value.also { remove() } }
            for ((key, method) in previous) storedChars -= key.length + (method?.name?.length ?: 0) + (method?.descriptor?.length ?: 0)
            if (members.isEmpty()) storedChars = 0
        }
        members[compiled] = names
        storedChars += size
        return names
    }
}

internal fun JsonObjectBuilder.mappedMethod(key: MethodKey, aliases: R8Aliases) {
    val owner = aliases.owner(key.owner)
    if (owner != key.owner) put("originalClass", owner)
    val original = aliases.original(key) ?: return
    if (original.name != key.name) put("originalMember", original.name)
    if (original.descriptor != key.descriptor) put("originalDescriptor", original.descriptor)
}
