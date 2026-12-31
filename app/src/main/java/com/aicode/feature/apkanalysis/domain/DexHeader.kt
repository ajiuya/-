package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class DexHeader(
    val version: String,
    val strings: Int,
    val types: Int,
    val fields: Int,
    val methods: Int,
    val classes: Int,
)

private const val HEADER_SIZE = 112
private const val MIN_MAP_SIZE = 4 + 2 * 12
private val supportedVersions = setOf("035", "037", "038", "039", "040")

internal fun parseDexHeader(header: ByteArray, size: Long): DexHeader? {
    if (header.size < HEADER_SIZE || size < HEADER_SIZE) return null
    val magic = String(header, 0, 8, Charsets.US_ASCII)
    if (!magic.startsWith("dex\n") || magic.last() != '\u0000') return null
    val version = magic.substring(4, 7)
    if (version !in supportedVersions) return null

    val bytes = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    fun uint(at: Int) = bytes.getInt(at).toLong() and 0xffff_ffffL
    if (uint(32) != size || bytes.getInt(36) != HEADER_SIZE || bytes.getInt(40) != 0x12345678) return null

    val dataSize = uint(104)
    val dataOff = uint(108)
    val dataEnd = dataOff + dataSize
    if (dataOff < HEADER_SIZE || dataOff % 4 != 0L || dataSize % 4 != 0L || dataEnd > size) return null
    val mapOff = uint(52)
    if (mapOff % 4 != 0L || mapOff < dataOff || mapOff + MIN_MAP_SIZE > dataEnd) return null
    val linkSize = uint(44)
    val linkOff = uint(48)
    if (linkSize == 0L) {
        if (linkOff != 0L) return null
    } else if (linkOff < dataEnd || linkOff + linkSize > size) return null

    var previousEnd = HEADER_SIZE.toLong()
    fun tableCount(at: Int, width: Int, limit: Int = Int.MAX_VALUE): Int? {
        val count = uint(at)
        val offset = uint(at + 4)
        if (count == 0L) return if (offset == 0L) 0 else null
        if (count > limit || offset < previousEnd || offset % 4 != 0L) return null
        previousEnd = offset + count * width
        return if (previousEnd <= dataOff) count.toInt() else null
    }

    val strings = tableCount(56, 4) ?: return null
    val types = tableCount(64, 4, minOf(strings, 0xffff)) ?: return null
    val protos = tableCount(72, 12, 0xffff) ?: return null
    val fields = tableCount(80, 8) ?: return null
    val methods = tableCount(88, 8) ?: return null
    val classes = tableCount(96, 32, types) ?: return null
    if (types == 0 && (protos != 0 || fields != 0)) return null
    if (protos == 0 && methods != 0) return null
    return DexHeader(version, strings, types, fields, methods, classes)
}
