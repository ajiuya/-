package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class ElfHeader(
    val bits: Int,
    val machine: String,
    val endian: String,
    val programHeaders: Int,
    val sectionHeaders: Int,
)

internal fun parseElfHeader(header: ByteArray, size: Long): ElfHeader? {
    if (header.size < 52) return null
    val data = ByteBuffer.wrap(header)
    if (data.getInt(0) != 0x7f454c46 || header[6].toInt() != 1) return null
    val is64 = when (header[4].toInt()) {
        1 -> false
        2 -> true
        else -> return null
    }
    val headerSize = if (is64) 64 else 52
    if (header.size < headerSize || size < headerSize) return null
    val order = when (header[5].toInt()) {
        1 -> ByteOrder.LITTLE_ENDIAN
        2 -> ByteOrder.BIG_ENDIAN
        else -> return null
    }
    data.order(order)
    fun u16(at: Int) = data.getShort(at).toInt() and 0xffff
    fun offset(at: Int) = if (is64) data.getLong(at) else data.getInt(at).toLong() and 0xffff_ffffL
    fun validTable(start: Long, count: Int, stride: Int, expected: Int): Boolean {
        if (count == 0) return start == 0L && (stride == 0 || stride == expected)
        return stride == expected && start >= headerSize && start <= size - count.toLong() * stride
    }

    val sizes = if (is64) 52 else 40
    if (data.getInt(20) != 1 || u16(sizes) != headerSize) return null
    val programOffset = offset(if (is64) 32 else 28)
    val sectionOffset = offset(if (is64) 40 else 32)
    val programs = u16(sizes + 4)
    val sections = u16(sizes + 8)
    val stringTable = u16(sizes + 10)
    if (programs == 0xffff || sections >= 0xff00 || (stringTable != 0 && stringTable >= sections)) return null
    if (!validTable(programOffset, programs, u16(sizes + 2), if (is64) 56 else 32)) return null
    if (!validTable(sectionOffset, sections, u16(sizes + 6), if (is64) 64 else 40)) return null

    val machine = when (val id = u16(18)) {
        3 -> "x86"
        40 -> "ARM"
        62 -> "x86_64"
        183 -> "AArch64"
        243 -> "RISC-V"
        else -> "EM_$id"
    }
    return ElfHeader(
        bits = if (is64) 64 else 32,
        machine = machine,
        endian = if (order == ByteOrder.LITTLE_ENDIAN) "LE" else "BE",
        programHeaders = programs,
        sectionHeaders = sections,
    )
}
