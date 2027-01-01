package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val MAX_NAME_LENGTH = 512
private const val MAX_TOTAL_LENGTH = 1_500_000

internal fun readDexClassNames(
    bytes: ByteArray,
    limit: Int,
    checkpoint: () -> Unit = {},
): List<String>? {
    if (limit !in 1..30_000) return null
    val header = parseDexHeader(bytes, bytes.size.toLong()) ?: return null
    val count = minOf(limit, header.classes)
    if (count == 0) return emptyList()

    val dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val strings = dex.getInt(60)
    val types = dex.getInt(68)
    val classes = dex.getInt(100)
    val dataStart = dex.getInt(108)
    val dataEnd = dataStart + dex.getInt(104)
    val mapStart = dex.getInt(52)
    val mapCount = dex.getInt(mapStart)
    if (mapCount !in 2..(dataEnd - mapStart - 4) / 12) return null
    val mapEnd = mapStart + 4 + mapCount * 12

    var total = 0
    val names = LinkedHashSet<String>(count)
    repeat(count) { index ->
        if (index % 256 == 0) checkpoint()
        val type = dex.getInt(classes + index * 32)
        if (type !in 0 until header.types) return null
        val string = dex.getInt(types + type * 4)
        if (string !in 0 until header.strings) return null
        val offset = dex.getInt(strings + string * 4)
        val end = when (offset) {
            in dataStart until mapStart -> mapStart
            in mapEnd until dataEnd -> dataEnd
            else -> return null
        }
        val name = bytes.classNameAt(offset, end, header.version == "040") ?: return null
        total += name.length
        if (total > MAX_TOTAL_LENGTH || !names.add(name)) return null
    }
    return names.toList()
}

private fun ByteArray.classNameAt(offset: Int, end: Int, allowSpaces: Boolean): String? {
    var position = offset
    fun next() = if (position < end) this[position++].toInt() and 0xff else -1

    var length = next()
    if (length >= 0x80) {
        val high = next()
        if (high !in 1..4) return null
        length = (high shl 7) or (length and 0x7f)
    }
    if (length !in 3..MAX_NAME_LENGTH + 2 || next() != 'L'.code) return null

    val name = CharArray(length - 2)
    for (i in name.indices) {
        val unit = when (val a = next()) {
            in 1..0x7f -> a
            in 0xc2..0xef -> {
                val b = next() - 0x80
                if (b !in 0..63 || (a == 0xe0 && b < 32)) return null
                if (a < 0xe0) {
                    ((a and 0x1f) shl 6) + b
                } else {
                    val c = next() - 0x80
                    if (c !in 0..63) return null
                    ((a and 0x0f) shl 12) + (b shl 6) + c
                }
            }
            else -> return null
        }.toChar()
        if (unit.isLowSurrogate() != (i > 0 && name[i - 1].isHighSurrogate())) return null
        name[i] = when (unit) {
            '/' -> if (i == 0 || name[i - 1] == '.') return null else '.'
            in 'A'..'Z', in 'a'..'z', in '0'..'9', '$', '-', '_',
            in '\u00a1'..'\u1fff', in '\u2010'..'\u2027', in '\u2030'..'\uffef' -> unit
            ' ', '\u00a0', in '\u2000'..'\u200a', '\u202f' -> if (allowSpaces) unit else return null
            else -> return null
        }
    }
    if (name.last() == '.' || name.last().isHighSurrogate() || next() != ';'.code || next() != 0) return null
    return String(name)
}
