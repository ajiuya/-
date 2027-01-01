package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val MAX_METHOD_IDS_PER_DEX = 65_536
private const val MAX_METHOD_STRING_CACHE = 100_000
private const val MAX_METHOD_STRING_LENGTH = 4096
// A generated Kotlin method can have more than a hundred fully qualified parameters.
internal const val MAX_METHOD_SIGNATURE_LENGTH = 8192
private const val MAX_PROTO_PARAMETERS = 512
private const val MAX_CLASS_DATA_MEMBERS = 100_000
private const val MAX_CLASS_DATA_MEMBERS_TOTAL = 500_000

internal class InvalidDexPosition : IllegalArgumentException("Invalid DEX position")

internal data class MethodIdentity(val ownerClass: String, val name: String, val signature: String) {
    val label get() = "$ownerClass.$name$signature"
}

internal data class ApkMethodHit(
    val dex: String,
    val methodIndex: Int,
    val ownerClass: String,
    val name: String,
    val signature: String,
    val definition: String,
    val accessFlags: Long?,
    val globalIndex: Int = methodIndex,
)

internal data class DexMethodScan(
    val complete: Boolean,
    val definitionsComplete: Boolean,
    val methodIdsScanned: Int,
    val hits: List<ApkMethodHit>,
    val nextIndex: Int? = null,
    val hasGaps: Boolean = !complete,
)

internal class DexMethodBudget(
    var bytesRemaining: Long = DEX_BATCH_BYTES,
    var idsRemaining: Int = 500_000,
    var charsRemaining: Int = 4_000_000,
    var hitsRemaining: Int = 2_000,
)

// The cursor counts method IDs in ZIP order, including references and non-matches.
internal fun scanMethods(
    dex: List<ApkDex>, query: String, offset: Int, limit: Int, checkpoint: () -> Unit,
    read: (ApkDex) -> ByteBuffer,
): DexMethodScan {
    val budget = DexMethodBudget(hitsRemaining = limit)
    val hits = mutableListOf<ApkMethodHit>()
    var base = 0
    var scanned = 0
    var gaps = false
    var definitions = true
    fun result(next: Int?) = DexMethodScan(
        !gaps && next == null && offset == 0, definitions, scanned, hits, next, gaps,
    )
    for (entry in dex) {
        checkpoint()
        val count = entry.header?.methods
        if (count == null || count > MAX_METHOD_IDS_PER_DEX || entry.file.bytes > DEX_BATCH_BYTES) {
            gaps = true
            definitions = false
            continue
        }
        val first = maxOf(0, offset - base)
        if (first < count) {
            if (budget.idsRemaining <= 0 || budget.charsRemaining <= 0 ||
                budget.bytesRemaining < entry.file.bytes) return result(base + first)
            val part = searchDexMethods(read(entry), entry.file.path, query, budget, first, checkpoint)
            part.hits.mapTo(hits) { it.copy(globalIndex = base + it.methodIndex) }
            scanned += part.methodIdsScanned
            definitions = definitions && part.definitionsComplete
            gaps = gaps || part.hasGaps
            if (part.nextIndex != null) {
                val next = base + part.nextIndex
                if (next > offset) return result(next)
                throw ApkLimitExceeded()
            }
        }
        base += count
    }
    if (offset > 0 && offset >= base) throw InvalidDexPosition()
    return result(null)
}

internal fun searchDexMethods(
    bytes: ByteArray,
    dexPath: String,
    query: String,
    budget: DexMethodBudget,
    startIndex: Int = 0,
    checkpoint: () -> Unit = {},
) = searchDexMethods(ByteBuffer.wrap(bytes), dexPath, query, budget, startIndex, checkpoint)

internal fun searchDexMethods(
    bytes: ByteBuffer, dexPath: String, query: String, budget: DexMethodBudget,
    startIndex: Int, checkpoint: () -> Unit,
): DexMethodScan {
    if (query.isBlank() || query.length > 128 || bytes.limit().toLong() > budget.bytesRemaining) {
        return DexMethodScan(false, false, 0, emptyList())
    }
    budget.bytesRemaining -= bytes.limit().toLong()
    val table = DexMethodTable.open(bytes, budget, checkpoint) ?: return DexMethodScan(false, false, 0, emptyList())
    return table.search(dexPath, query, startIndex)
}

/** One bounded metadata cache per DEX. A pool ID has no meaning outside this table. */
internal class DexMethodTable private constructor(
    val bytes: ByteBuffer, val header: DexHeader, private val budget: DexMethodBudget,
    private val checkpoint: () -> Unit,
) {
    companion object {
        fun open(bytes: ByteBuffer, budget: DexMethodBudget, checkpoint: () -> Unit): DexMethodTable? {
            if (bytes.limit().toLong() !in 112L..DEX_BATCH_BYTES) return null
            val prefix = ByteArray(112)
            bytes.duplicate().apply { position(0); get(prefix) }
            val header = parseDexHeader(prefix, bytes.limit().toLong()) ?: return null
            if (header.methods > MAX_METHOD_IDS_PER_DEX) return null
            return DexMethodTable(bytes.duplicate().order(ByteOrder.LITTLE_ENDIAN), header, budget, checkpoint)
        }
    }

    private fun uint(at: Int): Long = bytes.getInt(at).toLong() and 0xffff_ffffL
    private fun u16(at: Int): Int = bytes.getShort(at).toInt() and 0xffff
    private fun tableOffset(index: Long, count: Int, width: Int, base: Long): Int? {
        if (index !in 0 until count.toLong()) return null
        val offset = base + index * width.toLong()
        if (offset < base || offset > Int.MAX_VALUE || offset + width > bytes.limit().toLong()) return null
        return offset.toInt()
    }

    private val stringsOffset = uint(60)
    private val typesOffset = uint(68)
    val protosCount = uint(72).toInt()
    private val protosOffset = uint(76)
    private val methodsOffset = uint(92)
    private val classesOffset = uint(100)
    val dataStart = uint(108)
    val dataEnd = dataStart + uint(104) // dexHeader checked the data section and all table ranges.

    private val stringCache = HashMap<Int, String?>()
    var complete = true
        private set
    var exhausted = false
        private set
    var parameterBudget = Int.MAX_VALUE
    var chargeStringTerminator = false

    fun dexString(index: Long): String? {
        if (index !in 0 until header.strings.toLong()) return null
        val key = index.toInt()
        if (stringCache.containsKey(key)) return stringCache[key]
        if (stringCache.size >= MAX_METHOD_STRING_CACHE || budget.charsRemaining <= 0) {
            exhausted = true
            return null
        }
        val idOffset = tableOffset(index, header.strings, 4, stringsOffset)
        if (idOffset == null) {
            complete = false
            stringCache[key] = null
            return null
        }
        val stringDataOffset = uint(idOffset)
        if (stringDataOffset < dataStart || stringDataOffset >= dataEnd || stringDataOffset > Int.MAX_VALUE) {
            complete = false
            stringCache[key] = null
            return null
        }
        if (chargeStringTerminator) budget.charsRemaining--
        val maxUnits = minOf(MAX_METHOD_STRING_LENGTH, budget.charsRemaining)
        val decoded = readMethodDexString(bytes, stringDataOffset.toInt(), dataEnd.toInt(), maxUnits)
        if (decoded == null) {
            budget.charsRemaining -= maxUnits
            if (maxUnits < MAX_METHOD_STRING_LENGTH) exhausted = true else complete = false
            stringCache[key] = null
            return null
        }
        budget.charsRemaining -= decoded.length
        stringCache[key] = decoded
        return decoded
    }

    fun literal(index: Long, maxUnits: Int): String? {
        val id = tableOffset(index, header.strings, 4, stringsOffset) ?: return null
        val offset = uint(id)
        if (offset !in dataStart until dataEnd) return null
        return readMethodDexString(bytes, offset.toInt(), dataEnd.toInt(), maxUnits)
    }

    fun typeDescriptor(index: Long): String? {
        val typeOffset = tableOffset(index, header.types, 4, typesOffset) ?: return null
        return dexString(uint(typeOffset))
    }

    fun typeName(index: Long): String? = typeDescriptor(index)?.let(::methodDescriptorToName)

    data class DefinitionIndex(val complete: Boolean, val accessFlags: LongArray, val codeOffsets: IntArray)

    data class MethodPosition(val classOffset: Int, val start: Int, val previous: Int, val codeOffset: Int)

    fun methodPositions(ids: Set<Int>, chargeMembers: (Int) -> Unit): Map<Int, MethodPosition> {
        val owners = ids.mapTo(hashSetOf()) { id ->
            val at = tableOffset(id.toLong(), header.methods, 8, methodsOffset) ?: throw InvalidApk()
            u16(at).toLong()
        }
        val positions = mutableMapOf<Int, MethodPosition>()
        val result = readDefinitions(true, null, owners, chargeMembers) { id, cls, start, previous, code ->
            if (id in ids) positions[id] = MethodPosition(cls, start, previous, code)
        }
        if (!result.complete) throw InvalidApk()
        return positions
    }

    fun collectDefinitions(withCode: Boolean = false, definedFields: BooleanArray? = null): DefinitionIndex =
        readDefinitions(withCode, definedFields)

    private fun readDefinitions(
        withCode: Boolean, definedFields: BooleanArray?, owners: Set<Long>? = null,
        chargeMembers: ((Int) -> Unit)? = null, position: ((Int, Int, Int, Int, Int) -> Unit)? = null,
    ): DefinitionIndex {
        val definitions = LongArray(header.methods) { -1L }
        val codeOffsets = IntArray(if (withCode) header.methods else 0) { -1 }
        val seenClassTypes = HashSet<Long>()
        val seenClassDataOffsets = HashSet<Long>()
        var visitedClassDataMembers = 0L
        var definitionsComplete = true

        fun parseClassData(classDefOffset: Int, classTypeIndex: Long, classDataOffset: Long): Boolean {
            if (classDataOffset < dataStart || classDataOffset >= dataEnd || classDataOffset > Int.MAX_VALUE) return false
            var cursor = classDataOffset.toInt()

            fun readUleb(): Long? {
                val result = readMethodUleb(bytes, cursor, dataEnd.toInt()) ?: return null
                cursor = result.second
                return result.first
            }

            val staticFields = readUleb() ?: return false
            val instanceFields = readUleb() ?: return false
            val directMethods = readUleb() ?: return false
            val virtualMethods = readUleb() ?: return false
            if (staticFields > MAX_CLASS_DATA_MEMBERS || instanceFields > MAX_CLASS_DATA_MEMBERS ||
                directMethods > MAX_CLASS_DATA_MEMBERS || virtualMethods > MAX_CLASS_DATA_MEMBERS ||
                staticFields + instanceFields > MAX_CLASS_DATA_MEMBERS ||
                directMethods + virtualMethods > MAX_CLASS_DATA_MEMBERS) return false
            val entries = staticFields + instanceFields + directMethods + virtualMethods
            if (entries > MAX_CLASS_DATA_MEMBERS_TOTAL - visitedClassDataMembers) return false
            visitedClassDataMembers += entries
            chargeMembers?.invoke(entries.toInt())

            fun skipFields(count: Long): Boolean {
                var previous = 0L
                repeat(count.toInt()) { index ->
                    if (index % 256 == 0) checkpoint()
                    val diff = readUleb() ?: return false
                    readUleb() ?: return false
                    if (index > 0 && diff == 0L) return false
                    if (previous > Long.MAX_VALUE - diff) return false
                    previous += diff
                    if (previous !in 0 until header.fields.toLong()) return false
                    val fieldOffset = tableOffset(previous, header.fields, 8, uint(84)) ?: return false
                    if (u16(fieldOffset).toLong() != classTypeIndex) return false
                    if (definedFields != null) {
                        if (definedFields[previous.toInt()]) return false
                        definedFields[previous.toInt()] = true
                    }
                }
                return true
            }

            fun readMethods(count: Long): Boolean {
                var previous = 0L
                repeat(count.toInt()) { index ->
                    if (index % 256 == 0) checkpoint()
                    val start = cursor
                    val diff = readUleb() ?: return false
                    val flags = readUleb() ?: return false
                    val codeOffset = readUleb() ?: return false
                    if (index > 0 && diff == 0L) return false
                    if (previous > Long.MAX_VALUE - diff) return false
                    previous += diff
                    if (previous !in 0 until header.methods.toLong()) return false
                    if (codeOffset != 0L && (codeOffset < dataStart || codeOffset >= dataEnd || codeOffset % 4L != 0L)) return false
                    val methodOffset = tableOffset(previous, header.methods, 8, methodsOffset) ?: return false
                    if (u16(methodOffset).toLong() != classTypeIndex) return false
                    val methodIndex = previous.toInt()
                    if (definitions[methodIndex] != -1L) return false
                    if (withCode) {
                        val bodyless = flags and 0x500L != 0L // native or abstract
                        if (bodyless != (codeOffset == 0L)) return false
                        codeOffsets[methodIndex] = codeOffset.toInt()
                        position?.invoke(methodIndex, classDefOffset, start, (previous - diff).toInt(), codeOffset.toInt())
                    }
                    definitions[methodIndex] = flags
                }
                return true
            }

            return skipFields(staticFields) &&
                skipFields(instanceFields) &&
                readMethods(directMethods) &&
                readMethods(virtualMethods)
        }

        for (classIndex in 0 until header.classes) {
            if (classIndex % 128 == 0) checkpoint()
            val classDefOffset = tableOffset(classIndex.toLong(), header.classes, 32, classesOffset)
            if (classDefOffset == null) {
                definitionsComplete = false
                continue
            }
            val classTypeIndex = uint(classDefOffset)
            if (owners != null && classTypeIndex !in owners) continue
            val classDataOffset = uint(classDefOffset + 24)
            if (classTypeIndex !in 0 until header.types.toLong() || !seenClassTypes.add(classTypeIndex)) {
                definitionsComplete = false
                continue
            }
            if (classDataOffset != 0L && !seenClassDataOffsets.add(classDataOffset)) {
                definitionsComplete = false
                continue
            }
            if (classDataOffset != 0L && !parseClassData(classDefOffset, classTypeIndex, classDataOffset)) {
                definitionsComplete = false
            }
        }
        return DefinitionIndex(definitionsComplete, definitions, codeOffsets)
    }

    fun fieldLabel(index: Long): String? {
        val offset = tableOffset(index, header.fields, 8, uint(84)) ?: return null
        val owner = typeName(u16(offset).toLong()) ?: return null
        val type = typeName(u16(offset + 2).toLong()) ?: return null
        val name = dexString(uint(offset + 4))?.takeIf { it.isNotEmpty() } ?: return null
        return "$owner.$name: $type"
    }

    fun identity(index: Int, requireClass: Boolean = false): MethodIdentity? {
        val methodOffset = tableOffset(index.toLong(), header.methods, 8, methodsOffset) ?: return null
        val classIndex = u16(methodOffset).toLong()
        val protoIndex = u16(methodOffset + 2).toLong()
        val nameIndex = uint(methodOffset + 4)
        val ownerDescriptor = dexString(uint(tableOffset(classIndex, header.types, 4, typesOffset) ?: return null))
            ?: return null
        if (!ownerDescriptor.startsWith('L') && (requireClass || !ownerDescriptor.startsWith('['))) return null
        val owner = methodDescriptorToName(ownerDescriptor) ?: return null
        val name = dexString(nameIndex) ?: return null
        if (name.isEmpty() || name.any { it.isISOControl() }) return null
        return MethodIdentity(owner, name, protoSignature(protoIndex) ?: return null)
    }

    fun protoSignature(protoIndex: Long, raw: Boolean = false): String? {
        val protoOffset = tableOffset(protoIndex, protosCount, 12, protosOffset) ?: return null
        fun type(index: Long): String? {
            val label = typeName(index) ?: return null
            return if (raw) typeDescriptor(index) else label
        }
        val returnType = type(uint(protoOffset + 4)) ?: return null
        val parametersOffset = uint(protoOffset + 8)
        var length = returnType.length + 4
        val parameters = if (parametersOffset == 0L) {
            emptyList()
        } else {
            if (parametersOffset < dataStart || parametersOffset % 4L != 0L ||
                parametersOffset > dataEnd - 4L || parametersOffset > Int.MAX_VALUE) return null
            val count = uint(parametersOffset.toInt())
            if (count > minOf(MAX_PROTO_PARAMETERS, parameterBudget) || parametersOffset + 4L + count * 2L > dataEnd) return null
            parameterBudget -= count.toInt()
            ArrayList<String>(count.toInt()).apply {
                repeat(count.toInt()) { index ->
                    if (index % 64 == 0) checkpoint()
                    val typeIndex = u16(parametersOffset.toInt() + 4 + index * 2).toLong()
                    val parameterType = type(typeIndex) ?: return null
                    length += parameterType.length + if (index == 0) 0 else 1
                    if (parameterType == (if (raw) "V" else "void") || length > MAX_METHOD_SIGNATURE_LENGTH) return null
                    add(parameterType)
                }
            }
        }
        val signature = if (raw) "(${parameters.joinToString("")})$returnType" else "(${parameters.joinToString(",")}): $returnType"
        if (signature.length > MAX_METHOD_SIGNATURE_LENGTH) return null
        return signature
    }

    private fun checkedIdentity(id: Int): MethodIdentity? {
        val metadata = identity(id)
        if (metadata == null) {
            if (!exhausted) complete = false
            return null
        }
        val cost = metadata.ownerClass.length + metadata.name.length + metadata.signature.length
        if (cost > budget.charsRemaining) {
            budget.charsRemaining = 0
            exhausted = true
            return null
        }
        budget.charsRemaining -= cost
        return metadata
    }

    fun search(dexPath: String, query: String, startIndex: Int): DexMethodScan {
        if (startIndex != 0 && startIndex !in 1 until header.methods) throw InvalidDexPosition()
        val definitions = collectDefinitions()
        if (!definitions.complete) complete = false
        val hits = ArrayList<ApkMethodHit>(minOf(64, budget.hitsRemaining.coerceAtLeast(0)))
        fun pause(index: Int) = DexMethodScan(false, definitions.complete, index - startIndex, hits, index, !complete)
        for (id in startIndex until header.methods) {
            if (id % 256 == 0) checkpoint()
            if (budget.idsRemaining <= 0 || budget.charsRemaining <= 0) return pause(id)
            budget.idsRemaining--
            val flags = definitions.accessFlags[id].takeIf { it >= 0L }
            val metadata = checkedIdentity(id)
            if (exhausted) return pause(id)
            if (metadata == null) continue
            val (owner, name, signature) = metadata
            if (!owner.contains(query, true) && !name.contains(query, true) &&
                !signature.contains(query, true)) continue
            if (budget.hitsRemaining <= 0) return pause(id)
            val definition = when {
                flags != null -> "defined"
                definitions.complete -> "referenced"
                else -> "unknown"
            }
            hits += ApkMethodHit(dexPath, id, owner, name, signature, definition, flags)
            budget.hitsRemaining--
        }
        return DexMethodScan(complete, definitions.complete, header.methods - startIndex, hits)
    }
}

internal fun methodDescriptorToName(descriptor: String): String? {
    if (descriptor.isEmpty() || descriptor.length > MAX_METHOD_STRING_LENGTH) return null
    var dimensions = 0
    while (dimensions < descriptor.length && descriptor[dimensions] == '[') dimensions++
    if (dimensions > 255 || dimensions >= descriptor.length) return null
    val base = descriptor.substring(dimensions)
    val name = when {
        base.length == 1 -> when (base[0]) {
            'V' -> if (dimensions == 0) "void" else return null
            'Z' -> "boolean"
            'B' -> "byte"
            'S' -> "short"
            'C' -> "char"
            'I' -> "int"
            'J' -> "long"
            'F' -> "float"
            'D' -> "double"
            else -> return null
        }
        base.startsWith('L') && base.endsWith(';') && base.length > 2 -> {
            val body = base.substring(1, base.length - 1)
            if (body.startsWith('/') || body.endsWith('/') || body.contains("//") ||
                body.any { it == '.' || it == ';' || it.isISOControl() }) return null
            body.replace('/', '.')
        }
        else -> return null
    }
    return name + "[]".repeat(dimensions)
}

private fun readMethodDexString(bytes: ByteBuffer, start: Int, end: Int, maxUnits: Int): String? {
    if (start < 0 || start >= end || end > bytes.limit() || maxUnits < 0) return null
    val length = readMethodUleb(bytes, start, end) ?: return null
    val declaredUnits = length.first
    if (declaredUnits > maxUnits.toLong()) return null
    var position = length.second
    var units = 0L
    val output = StringBuilder(declaredUnits.toInt())
    while (position < end) {
        val first = bytes[position++].toInt() and 0xff
        if (first == 0) return output.toString().takeIf { units == declaredUnits }
        val codeUnit = when (first) {
            in 1..0x7f -> first
            in 0xc0..0xdf -> {
                if (position >= end) return null
                val second = bytes[position++].toInt() and 0xff
                if (second !in 0x80..0xbf || first == 0xc1 || (first == 0xc0 && second != 0x80)) return null
                if (first == 0xc0) 0 else ((first and 0x1f) shl 6) or (second and 0x3f)
            }
            in 0xe0..0xef -> {
                if (position + 1 >= end) return null
                val second = bytes[position++].toInt() and 0xff
                val third = bytes[position++].toInt() and 0xff
                if (second !in 0x80..0xbf || third !in 0x80..0xbf || (first == 0xe0 && second < 0xa0)) return null
                ((first and 0x0f) shl 12) or ((second and 0x3f) shl 6) or (third and 0x3f)
            }
            else -> return null
        }
        units++
        if (units > declaredUnits || units > maxUnits) return null
        output.append(codeUnit.toChar())
    }
    return null
}

internal fun readMethodUleb(bytes: ByteBuffer, start: Int, end: Int): Pair<Long, Int>? {
    if (start < 0 || start >= end || end > bytes.limit()) return null
    var value = 0L
    var shift = 0
    var position = start
    repeat(5) {
        if (position >= end) return null
        val byte = bytes[position++].toInt() and 0xff
        if (shift == 28 && byte and 0xf0 != 0) return null
        value = value or ((byte and 0x7f).toLong() shl shift)
        if (byte and 0x80 == 0) return value to position
        shift += 7
    }
    return null
}
