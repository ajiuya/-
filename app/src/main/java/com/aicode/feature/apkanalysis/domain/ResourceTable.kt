package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

private const val TABLE_TYPE = 0x0002
private const val STRING_POOL_TYPE = 0x0001
private const val PACKAGE_TYPE = 0x0200
private const val TYPE_TYPE = 0x0201
private const val TYPE_SPEC_TYPE = 0x0202
private const val FLAG_SPARSE = 0x01
private const val FLAG_OFFSET16 = 0x02
private const val NO_ENTRY = 0xffff_ffffL
private const val MAX_RESOURCE_ITEMS = 100_000
private const val MAX_RESOURCE_CHUNKS = 100_000
private const val MAX_POOL_STRINGS = 100_000
private const val MAX_RESOURCE_STRING = 4096
private const val MAX_RESOURCE_TEXT = 4_000_000L

internal data class ApkResourceTable(
    val packageCount: Int, val resources: List<ApkResource>, val values: Map<Long, List<ResourceValue>> = emptyMap(),
)
internal data class ResourceConfig(val locale: String, val density: Int, val sdk: Int, val raw: String) {
    val orientation get() = byteAt(12)
    val nightMode get() = byteAt(29) and 0x30

    private fun byteAt(index: Int): Int = if (raw.length < 2 * index + 2) 0 else
        raw.substring(2 * index, 2 * index + 2).toIntOrNull(16) ?: 0
}
internal data class ResourceValue(
    val config: ResourceConfig, val type: Int, val value: String, val reference: Long? = null,
    val attribute: Long? = null, val parent: Long? = null,
)
internal data class ApkResource(val id: Long, val name: String, val value: String?, val configurations: Int)

internal fun parseResourceTable(
    bytes: ByteArray, stringQuery: String? = null, extraQueries: List<String> = emptyList(), collectValues: Boolean = false,
    checkpoint: () -> Unit = {},
): ApkResourceTable? {
    if (bytes.size !in 12..(32 * 1024 * 1024)) return null
    return try {
        ResourceTableReader(bytes, listOfNotNull(stringQuery) + extraQueries, collectValues, checkpoint).parse()
    } catch (_: java.nio.BufferUnderflowException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }
}

private data class ResChunk(val type: Int, val headerSize: Int, val size: Int, val start: Int) {
    val end: Int get() = start + size
}

private class ResourceTextBudget(var remaining: Long = MAX_RESOURCE_TEXT)

private class ResourceTableReader(
    private val bytes: ByteArray, private val queries: List<String>, private val collectValues: Boolean,
    private val checkpoint: () -> Unit,
) {
    private val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    private val textBudget = ResourceTextBudget()
    private val resources = LinkedHashMap<Long, MutableResource>()
    private val values = HashMap<Long, MutableList<ResourceValue>>()
    private var valuesLeft = 200_000

    private data class MutableResource(val name: String, var value: String?, var configurations: Int)
    private data class TypeSpec(val id: Int, val entryCount: Int)

    private fun u16(at: Int): Int = data.getShort(at).toInt() and 0xffff
    private fun u32(at: Int): Long = data.getInt(at).toLong() and 0xffff_ffffL

    private fun chunk(start: Int, limit: Int): ResChunk? {
        if (start < 0 || limit > bytes.size || start > limit - 8) return null
        val type = u16(start)
        val header = u16(start + 2)
        val size = u32(start + 4)
        if (header < 8 || size < header || size > limit.toLong() - start || size > Int.MAX_VALUE) return null
        return ResChunk(type, header, size.toInt(), start)
    }

    fun parse(): ApkResourceTable? {
        val root = chunk(0, bytes.size) ?: return null
        if (root.type != TABLE_TYPE || root.headerSize < 12 || root.size != bytes.size) return null
        val declaredPackages = u32(8)
        if (declaredPackages !in 1..255) return null
        var offset = root.headerSize
        var globalStrings: List<String>? = null
        var packages = 0
        while (offset < root.end) {
            checkpoint()
            val current = chunk(offset, root.end) ?: return null
            when (current.type) {
                STRING_POOL_TYPE -> {
                    if (globalStrings != null || packages != 0) return null
                    globalStrings = readStringPool(current) ?: return null
                }
                PACKAGE_TYPE -> {
                    val global = globalStrings ?: return null
                    if (parsePackage(current, global) != true) return null
                    packages++
                }
                else -> return null
            }
            offset = current.end
        }
        if (offset != root.end || packages.toLong() != declaredPackages) return null
        return ApkResourceTable(packages, resources.entries
            .sortedBy { it.key }
            .map { (id, item) -> ApkResource(id, item.name, item.value, item.configurations) }, values)
    }

    private fun parsePackage(packageChunk: ResChunk, globalStrings: List<String>): Boolean {
        if (packageChunk.headerSize < 284 || packageChunk.size < packageChunk.headerSize) return false
        val packageId = u32(packageChunk.start + 8)
        if (packageId !in 1..255) return false
        val packageName = fixedUtf16(packageChunk.start + 12, 128) ?: return false
        if (packageName.isBlank() || packageName.any { it.isISOControl() }) return false
        val typePoolOffset = u32(packageChunk.start + 268)
        val keyPoolOffset = u32(packageChunk.start + 276)
        val typeIdOffset = if (packageChunk.headerSize >= 288) u32(packageChunk.start + 284) else 0L
        if (typePoolOffset < packageChunk.headerSize || keyPoolOffset < packageChunk.headerSize || typeIdOffset > 254) return false
        val typePoolStart = packageChunk.start.toLong() + typePoolOffset
        val keyPoolStart = packageChunk.start.toLong() + keyPoolOffset
        if (typePoolStart > Int.MAX_VALUE || keyPoolStart > Int.MAX_VALUE ||
            typePoolStart >= packageChunk.end || keyPoolStart >= packageChunk.end) return false
        val typePoolChunk = chunk(typePoolStart.toInt(), packageChunk.end) ?: return false
        val keyPoolChunk = chunk(keyPoolStart.toInt(), packageChunk.end) ?: return false
        if (typePoolChunk.type != STRING_POOL_TYPE || keyPoolChunk.type != STRING_POOL_TYPE) return false
        val types = readStringPool(typePoolChunk) ?: return false
        val keys = readStringPool(keyPoolChunk) ?: return false

        val nested = ArrayList<ResChunk>()
        var offset = packageChunk.start + packageChunk.headerSize
        while (offset < packageChunk.end) {
            checkpoint()
            val item = chunk(offset, packageChunk.end) ?: return false
            if (nested.size >= MAX_RESOURCE_CHUNKS) return false
            nested.add(item)
            offset = item.end
        }
        if (offset != packageChunk.end || typePoolChunk.start == keyPoolChunk.start ||
            nested.none { it.start == typePoolChunk.start } || nested.none { it.start == keyPoolChunk.start }) return false

        val specs = HashMap<Int, TypeSpec>()
        for (item in nested) {
            if (item.type != TYPE_SPEC_TYPE) continue
            if (item.headerSize < 16 || item.size < item.headerSize) return false
            val rawId = bytes[item.start + 8].toInt() and 0xff
            val count = u32(item.start + 12)
            if (rawId == 0 || rawId > types.size || count > MAX_RESOURCE_ITEMS ||
                item.size.toLong() < item.headerSize.toLong() + count * 4L) return false
            val effectiveId = rawId + typeIdOffset.toInt()
            if (effectiveId !in 1..255 || specs.put(rawId, TypeSpec(effectiveId, count.toInt())) != null) return false
        }
        for (item in nested) {
            if (item.type != TYPE_TYPE) continue
            if (!parseType(item, packageId.toInt(), packageName, typeIdOffset.toInt(), types, keys,
                    globalStrings, specs)) return false
        }
        return true
    }

    private fun parseType(
        type: ResChunk,
        packageId: Int,
        packageName: String,
        typeIdOffset: Int,
        typeNames: List<String>,
        keyNames: List<String>,
        globalStrings: List<String>,
        specs: Map<Int, TypeSpec>,
    ): Boolean {
        if (type.headerSize < 24 || type.size < type.headerSize) return false
        val rawId = bytes[type.start + 8].toInt() and 0xff
        val flags = bytes[type.start + 9].toInt() and 0xff
        val entryCount = u32(type.start + 12)
        val entriesStart = u32(type.start + 16)
        val configSize = u32(type.start + 20)
        val spec = specs[rawId] ?: return false
        if (rawId == 0 || rawId > typeNames.size || entryCount > MAX_RESOURCE_ITEMS || entryCount > spec.entryCount ||
            configSize < 4 || configSize > type.headerSize - 20L ||
            (flags and (FLAG_SPARSE or FLAG_OFFSET16)).countOneBits() > 1 ||
            flags and (FLAG_SPARSE or FLAG_OFFSET16).inv() != 0) return false
        val config = if (collectValues) configuration(type.start + 20, configSize.toInt()) else null
        val effectiveTypeId = rawId + typeIdOffset
        if (effectiveTypeId != spec.id || effectiveTypeId !in 1..255) return false
        val typeName = typeNames[rawId - 1]
        if (typeName.isBlank() || typeName.any { it.isISOControl() }) return false
        val offsetWidth = if (flags and FLAG_SPARSE != 0) 4 else if (flags and FLAG_OFFSET16 != 0) 2 else 4
        val offsetsStart = type.start.toLong() + type.headerSize
        val offsetsEnd = offsetsStart + entryCount * offsetWidth
        val entriesBase = type.start.toLong() + entriesStart
        if (entriesStart < type.headerSize + entryCount * offsetWidth || offsetsEnd > type.end ||
            entriesBase < offsetsEnd || entriesBase > type.end) return false

        val seenIndices = HashSet<Long>(entryCount.toInt().coerceAtMost(100_000))
        val seenOffsets = HashSet<Long>(entryCount.toInt().coerceAtMost(100_000))
        val entryOffsets = LongArray(entryCount.toInt()) { NO_ENTRY }
        val entryIndices = LongArray(entryCount.toInt()) { -1L }
        var previousSparseIndex = -1L
        repeat(entryCount.toInt()) { ordinal ->
            if (ordinal % 256 == 0) checkpoint()
            val entryIndex: Long
            val relative: Long
            when {
                flags and FLAG_SPARSE != 0 -> {
                    val pair = (offsetsStart + ordinal * 4L).toInt()
                    entryIndex = u16(pair).toLong()
                    relative = u16(pair + 2) * 4L
                }
                flags and FLAG_OFFSET16 != 0 -> {
                    entryIndex = ordinal.toLong()
                    val encoded = u16((offsetsStart + ordinal * 2L).toInt())
                    if (encoded == 0xffff) return@repeat
                    relative = encoded * 4L
                }
                else -> {
                    entryIndex = ordinal.toLong()
                    relative = u32((offsetsStart + ordinal * 4L).toInt())
                    if (relative == NO_ENTRY) return@repeat
                }
            }
            if (entryIndex >= spec.entryCount || entryIndex > 0xffff || !seenIndices.add(entryIndex) ||
                !seenOffsets.add(relative) || (flags and FLAG_SPARSE != 0 && entryIndex <= previousSparseIndex)) return false
            previousSparseIndex = entryIndex
            val entryStart = entriesBase + relative
            if (entryStart < entriesBase || entryStart > type.end - 8L) return false
            entryOffsets[ordinal] = relative
            entryIndices[ordinal] = entryIndex
        }
        val orderedOffsets = entryOffsets.filter { it != NO_ENTRY }.sorted()
        repeat(entryOffsets.size) { ordinal ->
            if (ordinal % 256 == 0) checkpoint()
            val relative = entryOffsets[ordinal]
            if (relative == NO_ENTRY) return@repeat
            val entryIndex = entryIndices[ordinal]
            if (entryIndex < 0) return false
            val entryStart = entriesBase + relative
            val orderedIndex = orderedOffsets.binarySearch(relative)
            if (orderedIndex < 0) return false
            val nextEntry = orderedOffsets.getOrNull(orderedIndex + 1)?.let { entriesBase + it } ?: type.end.toLong()
            if (nextEntry <= entryStart) return false
            val at = entryStart.toInt()
            val entryFlags = u16(at + 2)
            val compact = entryFlags and 8 != 0
            if (entryFlags and 0xf0 != 0 || compact && entryFlags and 1 != 0 || !compact && entryFlags > 7) return false
            val entrySize = if (compact) 8 else u16(at)
            val keyIndex = if (compact) u16(at).toLong() else u32(at + 4)
            if (entrySize < 8 || entryStart + entrySize > nextEntry || keyIndex >= keyNames.size) return false
            val keyName = keyNames[keyIndex.toInt()]
            if (keyName.isBlank() || keyName.any { it.isISOControl() }) return false
            val id = (packageId.toLong() shl 24) or (effectiveTypeId.toLong() shl 16) or entryIndex
            val name = "$packageName:$typeName/$keyName"
            if (name.length > 512 || name.length.toLong() > textBudget.remaining) return false
            textBudget.remaining -= name.length
            val complex = entryFlags and 1 != 0
            val valueAt = if (compact) at else at + entrySize
            val value = when {
                complex -> {
                    if (entrySize < 16) return false
                    "complex"
                }
                compact -> formatValue(entryFlags ushr 8, u32(at + 4), globalStrings) ?: return false
                else -> readValue(valueAt.toLong(), nextEntry, globalStrings) ?: return false
            }
            val kind = if (complex) -1 else bytes[valueAt + 3].toInt() and 255
            if (config != null) {
                val rows = values.getOrPut(id) { mutableListOf() }
                fun record(type: Int, raw: Long, text: String, key: Long? = null, parent: Long? = null) {
                    if (--valuesLeft < 0) throw ApkLimitExceeded()
                    val reference = raw.takeIf { it != 0L && (type == 1 || type == 2 || type == 7 || type == 8) }
                    rows.add(ResourceValue(config, type, text, reference, key, parent))
                }
                if (complex) {
                    val parent = u32(at + 8).takeIf { it != 0L }
                    val size = u32(at + 12)
                    if (size > (nextEntry - valueAt) / 12) return false
                    record(-1, 0L, value, parent = parent)
                    repeat(size.toInt()) { n ->
                        if (n % 256 == 0) checkpoint()
                        val pair = valueAt + n * 12
                        val text = readValue(pair + 4L, pair + 12L, globalStrings) ?: return false
                        record(bytes[pair + 7].toInt() and 255, u32(pair + 8), text, u32(pair))
                    }
                } else record(kind, u32(valueAt + 4), value)
            }
            val selected = if (queries.isEmpty()) value else value.takeIf { text ->
                typeName == "string" && kind == 3 && queries.any { text.contains(it, ignoreCase = true) }
            }
            val current = resources[id]
            if (current == null) {
                if (resources.size >= MAX_RESOURCE_ITEMS) return false
                resources[id] = MutableResource(name, selected, 1)
            } else {
                if (current.name != name || current.configurations == Int.MAX_VALUE) return false
                current.configurations++
                if (current.value == null) current.value = selected
            }
        }
        return true
    }

    private fun readValue(start: Long, limit: Long, strings: List<String>): String? {
        if (start < 0 || limit > bytes.size || start > limit - 8) return null
        val at = start.toInt()
        val valueSize = u16(at)
        if (valueSize < 8 || start + valueSize > limit || bytes[at + 2].toInt() != 0) return null
        return formatValue(bytes[at + 3].toInt() and 255, u32(at + 4), strings)
    }

    private fun configuration(at: Int, size: Int): ResourceConfig {
        if (size > 256) throw ApkLimitExceeded()
        fun code(offset: Int, base: Char): String {
            if (size < offset + 2) return ""
            val a = bytes[at + offset].toInt() and 255
            val b = bytes[at + offset + 1].toInt() and 255
            if (a == 0) return ""
            if (a and 128 == 0) return "${a.toChar()}${b.toChar()}"
            return "${base + (b and 31)}${base + ((b ushr 5) or ((a and 3) shl 3))}${base + ((a ushr 2) and 31)}"
        }
        val script = if (size >= 40) String(bytes, at + 36, 4, Charsets.US_ASCII).trimEnd('\u0000') else ""
        val locale = listOf(code(8, 'a'), script, code(10, '0')).filter { it.isNotEmpty() }.joinToString("-")
        return ResourceConfig(locale, if (size >= 16) u16(at + 14) else 0, if (size >= 26) u16(at + 24) else 0,
            bytes.copyOfRange(at, at + size).digestHex())
    }

    private fun formatValue(kind: Int, value: Long, strings: List<String>): String? {
        return when (kind) {
            0x00 -> when (value) {
                0L -> "null"
                1L -> "empty"
                else -> "typed(0x0:${value.toString(16)})"
            }
            0x01 -> "@0x${value.toString(16).padStart(8, '0')}"
            0x02 -> "?0x${value.toString(16).padStart(8, '0')}"
            0x03 -> value.toIntOrNull()?.let(strings::getOrNull)
            0x04 -> java.lang.Float.intBitsToFloat(value.toInt()).toString()
            0x05, 0x06 -> {
                val scale = intArrayOf(0, 7, 15, 23)[(value.toInt() ushr 4) and 3]
                val number = (value.toInt() shr 8).toDouble() / (1 shl scale)
                val unit = value.toInt() and 15
                if (kind == 5) "$number${listOf("px", "dp", "sp", "pt", "in", "mm").getOrNull(unit) ?: "?"}"
                else "${number * 100}${if (unit == 1) "%p" else "%"}"
            }
            0x07 -> "@${value.toInt().resourceHex()}"
            0x08 -> "?${value.toInt().resourceHex()}"
            0x10 -> value.toInt().toString()
            0x11 -> "0x${value.toString(16)}"
            0x12 -> if (value != 0L) "true" else "false"
            in 0x1c..0x1f -> "#${value.toString(16).padStart(8, '0')}"
            else -> "typed(0x${kind.toString(16)}:${value.toString(16)})"
        }
    }

    private fun readStringPool(pool: ResChunk): List<String>? {
        if (pool.type != STRING_POOL_TYPE || pool.headerSize < 28) return null
        val count = u32(pool.start + 8)
        val styleCount = u32(pool.start + 12)
        val flags = u32(pool.start + 16)
        val stringsStart = u32(pool.start + 20)
        val stylesStart = u32(pool.start + 24)
        if (count > MAX_POOL_STRINGS || styleCount > MAX_POOL_STRINGS || flags and 0xffff_fefeL != 0L) return null
        val tablesEnd = pool.start.toLong() + pool.headerSize + (count + styleCount) * 4L
        val stringStart = pool.start.toLong() + stringsStart
        val stringLimit = if (stylesStart == 0L) pool.end.toLong() else pool.start.toLong() + stylesStart
        if (tablesEnd > pool.end || stringsStart < pool.headerSize + (count + styleCount) * 4L ||
            stringStart > stringLimit || stringLimit > pool.end) return null
        val utf8 = flags and 0x100L != 0L
        val result = ArrayList<String>(count.toInt())
        repeat(count.toInt()) { index ->
            if (index % 256 == 0) checkpoint()
            val rel = u32(pool.start + pool.headerSize + index * 4)
            val atLong = stringStart + rel
            if (atLong < stringStart || atLong >= stringLimit) return null
            val value = if (utf8) utf8String(atLong.toInt(), stringLimit.toInt())
                else utf16String(atLong.toInt(), stringLimit.toInt())
            if (value == null || value.length > MAX_RESOURCE_STRING || value.length.toLong() > textBudget.remaining) return null
            textBudget.remaining -= value.length
            result.add(value)
        }
        return result
    }

    private fun utf8String(start: Int, limit: Int): String? {
        val chars = length8(start, limit) ?: return null
        val bytesLength = length8(chars.second, limit) ?: return null
        val end = bytesLength.second.toLong() + bytesLength.first
        if (chars.first > MAX_RESOURCE_STRING || bytesLength.first > MAX_RESOURCE_STRING * 4 || end >= limit) return null
        val decoded = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, bytesLength.second, bytesLength.first)).toString()
        return decoded.takeIf { it.length == chars.first && bytes[end.toInt()].toInt() == 0 }
    }

    private fun length8(at: Int, limit: Int): Pair<Int, Int>? {
        if (at < 0 || at >= limit) return null
        val first = bytes[at].toInt() and 0xff
        if (first and 0x80 == 0) return first to at + 1
        if (at + 1 >= limit) return null
        return (((first and 0x7f) shl 8) or (bytes[at + 1].toInt() and 0xff)) to (at + 2)
    }

    private fun utf16String(start: Int, limit: Int): String? {
        if (start > limit - 2) return null
        val first = u16(start)
        val length: Long
        val body: Int
        if (first and 0x8000 == 0) {
            length = first.toLong()
            body = start + 2
        } else {
            if (start > limit - 4) return null
            length = ((first and 0x7fff).toLong() shl 16) or u16(start + 2).toLong()
            body = start + 4
        }
        if (length > MAX_RESOURCE_STRING || body.toLong() + length * 2 + 2 > limit) return null
        val chars = CharArray(length.toInt()) { index -> u16(body + index * 2).toChar() }
        val value = String(chars)
        if (u16(body + chars.size * 2) != 0 || !validSurrogates(value)) return null
        return value
    }

    private fun fixedUtf16(at: Int, units: Int): String? {
        if (at < 0 || at.toLong() + units * 2L > bytes.size) return null
        val chars = ArrayList<Char>(units)
        for (index in 0 until units) {
            val char = u16(at + index * 2).toChar()
            if (char == '\u0000') break
            chars.add(char)
        }
        val value = chars.joinToString("")
        return value.takeIf { validSurrogates(it) }
    }

    private fun validSurrogates(value: String): Boolean = value.indices.all { index ->
        val char = value[index]
        !char.isSurrogate() || (char.isHighSurrogate() && value.getOrNull(index + 1)?.isLowSurrogate() == true) ||
            (char.isLowSurrogate() && index > 0 && value[index - 1].isHighSurrogate())
    }

    private fun Long.toIntOrNull(): Int? = takeIf { it <= Int.MAX_VALUE }?.toInt()
}
