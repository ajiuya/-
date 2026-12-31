package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val MAX_MEMBERS_PER_CLASS = 20_000
private const val MAX_DESCRIPTOR_LENGTH = 512

internal data class ApkClassMember(val kind: String, val signature: String, val accessFlags: Long, val methodIndex: Int?)
internal data class ApkClassMembers(val className: String, val dex: String, val items: List<ApkClassMember>)

/** Parse one class_data_item only. No code_item or method body is interpreted. */
internal fun readDexClassMembers(
    bytes: ByteArray,
    className: String,
    dexPath: String,
    checkpoint: () -> Unit = {},
    classNames: List<String>? = null,
): ApkClassMembers? {
    if (className.isBlank() || className.length > MAX_DESCRIPTOR_LENGTH) return null
    val header = parseDexHeader(bytes, bytes.size.toLong()) ?: return null
    val names = classNames ?: readDexClassNames(bytes, minOf(header.classes, 30_000), checkpoint) ?: return null
    val classIndex = names.indexOf(className)
    if (classIndex < 0) return null
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun uint(at: Int): Long = data.getInt(at).toLong() and 0xffff_ffffL
    fun u16(at: Int): Int = data.getShort(at).toInt() and 0xffff
    fun tableIndex(index: Long, count: Int, width: Int, offset: Int): Int? {
        if (index !in 0 until count.toLong()) return null
        val start = offset.toLong() + index * width
        return start.takeIf { it >= 0 && it + width <= bytes.size }?.toInt()
    }

    val stringCount = header.strings
    val typeCount = header.types
    val fieldCount = header.fields
    val methodCount = header.methods
    val typeOffset = uint(68)
    val stringOffset = uint(60)
    val classDefsOffset = uint(100)
    val dataStart = uint(108)
    val dataEnd = dataStart + uint(104)

    fun dexString(index: Long): String? {
        val id = tableIndex(index, stringCount, 4, stringOffset.toInt()) ?: return null
        val offset = uint(id)
        if (offset < dataStart || offset >= dataEnd) return null
        var position = offset.toInt()
        val (declaredUnits, afterLength) = readUleb(bytes, position, dataEnd.toInt()) ?: return null
        if (declaredUnits > MAX_DESCRIPTOR_LENGTH) return null
        position = afterLength
        val chars = StringBuilder(declaredUnits.toInt())
        var units = 0L
        while (position < dataEnd.toInt()) {
            val first = bytes[position++].toInt() and 0xff
            if (first == 0) return chars.toString().takeIf { units == declaredUnits }
            val code = when (first) {
                in 1..0x7f -> first
                in 0xc0..0xdf -> {
                    if (position >= bytes.size) return null
                    val second = bytes[position++].toInt() and 0xff
                    if (second !in 0x80..0xbf || (first == 0xc0 && second != 0x80)) return null
                    if (first == 0xc0) 0 else ((first and 0x1f) shl 6) or (second and 0x3f)
                }
                in 0xe0..0xef -> {
                    if (position + 1 >= bytes.size) return null
                    val second = bytes[position++].toInt() and 0xff
                    val third = bytes[position++].toInt() and 0xff
                    if (second !in 0x80..0xbf || third !in 0x80..0xbf ||
                        (first == 0xe0 && second < 0xa0)) return null
                    ((first and 0x0f) shl 12) or ((second and 0x3f) shl 6) or (third and 0x3f)
                }
                else -> return null
            }
            units++
            if (units > declaredUnits) return null
            chars.append(code.toChar())
        }
        return null
    }

    fun typeName(index: Long): String? {
        val type = tableIndex(index, typeCount, 4, typeOffset.toInt()) ?: return null
        val descriptor = dexString(uint(type)) ?: return null
        if (descriptor.isEmpty() || descriptor.length > MAX_DESCRIPTOR_LENGTH) return null
        return descriptorToName(descriptor)
    }

    val def = classDefsOffset + classIndex.toLong() * 32L
    if (def < 0 || def + 32 > bytes.size) return null
    val classTypeIndex = uint(def.toInt())
    val classDataOffset = uint(def.toInt() + 24)
    val resolvedClass = typeName(classTypeIndex) ?: return null
    if (resolvedClass != className) return null
    if (classDataOffset == 0L) return ApkClassMembers(className, dexPath, emptyList())
    if (classDataOffset < dataStart || classDataOffset >= dataEnd) return null

    var cursor = classDataOffset.toInt()
    fun readCount(): Long? {
        val result = readUleb(bytes, cursor, dataEnd.toInt()) ?: return null
        cursor = result.second
        return result.first
    }
    val staticFields = readCount() ?: return null
    val instanceFields = readCount() ?: return null
    val directMethods = readCount() ?: return null
    val virtualMethods = readCount() ?: return null
    val totalFields = staticFields + instanceFields
    val totalMethods = directMethods + virtualMethods
    if (totalFields > MAX_MEMBERS_PER_CLASS || totalMethods > MAX_MEMBERS_PER_CLASS ||
        totalFields + totalMethods > MAX_MEMBERS_PER_CLASS ||
        staticFields + instanceFields + directMethods + virtualMethods > MAX_MEMBERS_PER_CLASS) return null
    val items = ArrayList<ApkClassMember>((totalFields + totalMethods).toInt())
    var signatureBudget = 1_500_000

    fun readEncodedIds(count: Long, limit: Int, width: Int, label: String, render: (Int) -> String?): Boolean {
        var previous = 0L
        repeat(count.toInt()) { index ->
            if (index % 256 == 0) checkpoint()
            val diff = readCount() ?: return false
            val flags = readCount() ?: return false
            if (diff > Int.MAX_VALUE || (index > 0 && diff == 0L)) return false
            previous += diff
            if (previous !in 0 until limit.toLong()) return false
            val id = tableIndex(previous, limit, width, if (label == "field") uint(84).toInt() else uint(92).toInt())
                ?: return false
            if (u16(id) != classTypeIndex.toInt()) return false
            val signature = render(id) ?: return false
            signatureBudget -= signature.length
            if (signatureBudget < 0 || signature.length > MAX_METHOD_SIGNATURE_LENGTH) return false
            items.add(ApkClassMember(label, signature, flags, previous.toInt().takeIf { label == "method" }))
            if (label == "method") {
                val codeOffset = readCount() ?: return false
                if (codeOffset != 0L && (codeOffset < dataStart || codeOffset >= dataEnd)) return false
            }
        }
        return true
    }

    fun fieldSignature(id: Int): String? {
        val type = typeName(u16(id + 2).toLong()) ?: return null
        val name = dexString(uint(id + 4)) ?: return null
        if (name.isEmpty() || name.length > MAX_DESCRIPTOR_LENGTH || name.any { it.isISOControl() }) return null
        return "$name: $type"
    }
    fun methodSignature(id: Int): String? {
        val protoIndex = u16(id + 2)
        val name = dexString(uint(id + 4)) ?: return null
        if (name.isEmpty() || name.length > MAX_DESCRIPTOR_LENGTH || name.any { it.isISOControl() }) return null
        val proto = tableIndex(protoIndex.toLong(), uint(72).toInt(), 12, uint(76).toInt()) ?: return null
        val returnType = typeName(uint(proto + 4)) ?: return null
        val paramsOffset = uint(proto + 8)
        val params = if (paramsOffset == 0L) emptyList() else {
            if (paramsOffset < dataStart || paramsOffset > dataEnd - 4L) return null
            val count = uint(paramsOffset.toInt())
            if (count > 512 || paramsOffset + 4L + count * 2L > dataEnd) return null
            List(count.toInt()) { i -> typeName(u16(paramsOffset.toInt() + 4 + i * 2).toLong()) ?: return null }
        }
        return "$name(${params.joinToString(",")}): $returnType"
    }

    if (!readEncodedIds(staticFields, fieldCount, 8, "field", ::fieldSignature) ||
        !readEncodedIds(instanceFields, fieldCount, 8, "field", ::fieldSignature) ||
        !readEncodedIds(directMethods, methodCount, 8, "method", ::methodSignature) ||
        !readEncodedIds(virtualMethods, methodCount, 8, "method", ::methodSignature)) return null
    return ApkClassMembers(className, dexPath, items)
}

private fun descriptorToName(descriptor: String): String? {
    var arrays = 0
    while (arrays < descriptor.length && descriptor[arrays] == '[') arrays++
    if (arrays > 8 || arrays >= descriptor.length) return null
    val base = descriptor.substring(arrays)
    val name = when {
        base.startsWith("L") && base.endsWith(";") && base.length > 2 -> {
            val body = base.substring(1, base.length - 1)
            if (body.startsWith('/') || body.endsWith('/') || body.contains("//") ||
                body.any { it == '.' || it == ';' || it.isISOControl() }) return null
            body.replace('/', '.')
        }
        else -> when (base) {
            "V" -> if (arrays == 0) "void" else return null; "Z" -> "boolean"; "B" -> "byte"; "S" -> "short"
            "C" -> "char"; "I" -> "int"; "J" -> "long"; "F" -> "float"; "D" -> "double"
            else -> return null
        }
    }
    if (name.any { it.isISOControl() } || name.contains("..") || name.startsWith('.') || name.endsWith('.')) return null
    return name + "[]".repeat(arrays)
}

private fun readUleb(bytes: ByteArray, start: Int, limit: Int): Pair<Long, Int>? {
    if (start < 0 || start >= limit || limit > bytes.size) return null
    var value = 0L
    var shift = 0
    var offset = start
    repeat(5) {
        if (offset >= limit) return null
        val byte = bytes[offset++].toInt() and 0xff
        if (shift == 28 && byte and 0xf0 != 0) return null
        value = value or ((byte and 0x7f).toLong() shl shift)
        if (byte and 0x80 == 0) return value to offset
        shift += 7
    }
    return null
}
