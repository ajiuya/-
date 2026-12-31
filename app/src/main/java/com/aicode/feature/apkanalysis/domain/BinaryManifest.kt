package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

private const val RES_XML_TYPE = 0x0003
private const val RES_STRING_POOL_TYPE = 0x0001
private const val RES_XML_START_ELEMENT_TYPE = 0x0102
private const val RES_XML_END_ELEMENT_TYPE = 0x0103
private const val RES_XML_CDATA_TYPE = 0x0104
private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
private const val UTF8_FLAG = 0x00000100
private const val MAX_MANIFEST_NODES = 10_000
private const val MAX_MANIFEST_DEPTH = 128
private const val MAX_MANIFEST_ATTRIBUTES = 50_000
private const val MAX_MANIFEST_TEXT = 256_000
private const val MAX_MANIFEST_VALUE = 4096
private val dimensionUnits = listOf("px", "dp", "sp", "pt", "in", "mm")
private val fractionUnits = listOf("%", "%p")
private val radixBits = intArrayOf(0, 7, 15, 23)

internal data class ApkBinaryManifest(
    val elements: List<ApkManifestElement>,
    val stringCount: Int,
    val attributeCount: Int,
)

internal data class ApkManifestElement(
    val depth: Int,
    val namespace: String?,
    val name: String,
    val attributes: List<ApkManifestAttribute>,
)

internal data class ApkManifestAttribute(
    val namespace: String?, val name: String, val value: String, val referenceId: Int? = null,
)

/** Decode the bounded Android binary XML chunk stream without resolving resources or executing code. */
internal fun parseBinaryManifest(bytes: ByteArray, checkpoint: () -> Unit = {}): ApkBinaryManifest? =
    parseBinaryXml(bytes, checkpoint)?.takeIf { it.elements.first().name == "manifest" }

internal fun parseBinaryXml(bytes: ByteArray, checkpoint: () -> Unit): ApkBinaryManifest? {
    if (bytes.size !in 8..(4 * 1024 * 1024)) return null
    return try {
        BinaryXml(bytes, checkpoint).parse()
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

private class BinaryXml(private val bytes: ByteArray, private val checkpoint: () -> Unit) {
    private val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    private var strings: List<String>? = null
    private var attributeCount = 0
    private var totalText = 0L
    private val elements = ArrayList<ApkManifestElement>()
    private val stack = ArrayList<Pair<String?, String>>()

    private fun u16(at: Int): Int = data.getShort(at).toInt() and 0xffff
    private fun u32(at: Int): Long = data.getInt(at).toLong() and 0xffff_ffffL
    private fun validRange(start: Long, size: Long, limit: Long = bytes.size.toLong()) =
        start >= 0 && size >= 0 && start <= limit && size <= limit - start

    fun parse(): ApkBinaryManifest? {
        if (u16(0) != RES_XML_TYPE || u16(2) < 8 || u32(4) != bytes.size.toLong()) return null
        var offset = u16(2)
        while (offset < bytes.size) {
            checkpoint()
            if (bytes.size - offset < 8) return null
            val type = u16(offset)
            val header = u16(offset + 2)
            val size = u32(offset + 4)
            if (header < 8 || size < header || !validRange(offset.toLong(), size)) return null
            val end = offset + size.toInt()
            when (type) {
                RES_STRING_POOL_TYPE -> {
                    if (strings != null || elements.isNotEmpty()) return null
                    strings = readStringPool(offset, header, size.toInt()) ?: return null
                }
                RES_XML_RESOURCE_MAP_TYPE -> {
                    if (strings == null || (size - header) % 4L != 0L) return null
                }
                RES_XML_START_ELEMENT_TYPE -> if (!startElement(offset, header, size.toInt())) return null
                RES_XML_END_ELEMENT_TYPE -> if (!endElement(offset, header, size.toInt())) return null
                RES_XML_CDATA_TYPE -> {
                    val pool = strings ?: return null
                    if (header < 16 || size < header + 12L || string(u32(offset + header)) == null) return null
                    if (pool.isEmpty()) return null
                }
                // Namespace start/end chunks are structurally bounded by their enclosing chunk.
                0x0100, 0x0101 -> if (strings == null || header < 16 || size < header + 8L) return null
                else -> return null
            }
            offset = end
        }
        if (offset != bytes.size || stack.isNotEmpty() || elements.isEmpty() || elements.first().depth != 0) return null
        return ApkBinaryManifest(elements.toList(), strings?.size ?: 0, attributeCount)
    }

    private fun readStringPool(offset: Int, header: Int, size: Int): List<String>? {
        if (header < 28 || size < header) return null
        val count = u32(offset + 8)
        val styleCount = u32(offset + 12)
        val flags = u32(offset + 16)
        val stringsStart = u32(offset + 20)
        val stylesStart = u32(offset + 24)
        if (count > 50_000 || styleCount > 50_000 || flags and (UTF8_FLAG or 0x1).toLong().inv() != 0L) return null
        val tablesBytes = 4L * (count + styleCount)
        if (!validRange(offset.toLong() + header, tablesBytes, offset.toLong() + size) ||
            stringsStart < header + tablesBytes || stringsStart > size ||
            (stylesStart != 0L && (stylesStart < stringsStart || stylesStart > size))) return null
        val stringLimit = offset + if (stylesStart == 0L) size else stylesStart.toInt()
        val isUtf8 = flags and UTF8_FLAG.toLong() != 0L
        val result = ArrayList<String>(count.toInt())
        var poolText = 0L
        for (index in 0 until count.toInt()) {
            if (index % 256 == 0) checkpoint()
            val relative = u32(offset + header + index * 4)
            val start = offset.toLong() + stringsStart + relative
            if (!validRange(start, 2, stringLimit.toLong())) return null
            val position = start.toInt()
            val value = (if (isUtf8) readUtf8(position, stringLimit) else readUtf16(position, stringLimit))
                ?: return null
            if (value.length > MAX_MANIFEST_VALUE) return null
            poolText += value.length
            if (poolText > MAX_MANIFEST_TEXT) return null
            result.add(value)
        }
        return result
    }

    private fun readUtf8(start: Int, limit: Int): String? {
        val first = readLength8(start, limit) ?: return null
        val second = readLength8(first.second, limit) ?: return null
        val end = second.second + second.first
        if (first.first > MAX_MANIFEST_VALUE || end >= limit || bytes[end].toInt() != 0) return null
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val decoded = decoder.decode(ByteBuffer.wrap(bytes, second.second, end - second.second)).toString()
        return decoded.takeIf { it.length == first.first && '\u0000' !in it }
    }

    private fun readLength8(at: Int, limit: Int): Pair<Int, Int>? {
        if (at >= limit) return null
        val first = bytes[at].toInt() and 0xff
        if (first and 0x80 == 0) return first to at + 1
        if (at + 1 >= limit) return null
        val value = ((first and 0x7f) shl 8) or (bytes[at + 1].toInt() and 0xff)
        return value to at + 2
    }

    private fun readUtf16(start: Int, limit: Int): String? {
        val first = u16(start)
        val length: Long
        val valueStart: Int
        if (first and 0x8000 == 0) {
            length = first.toLong()
            valueStart = start + 2
        } else {
            if (start + 4 > limit) return null
            length = ((first and 0x7fff).toLong() shl 16) or u16(start + 2).toLong()
            valueStart = start + 4
        }
        if (length > MAX_MANIFEST_VALUE || !validRange(valueStart.toLong(), length * 2 + 2, limit.toLong())) return null
        val chars = CharArray(length.toInt()) { i -> u16(valueStart + i * 2).toChar() }
        val terminator = valueStart + chars.size * 2
        if (u16(terminator) != 0) return null
        val result = String(chars)
        if (result.any { it.isSurrogate() } && !result.toCharArray().toList().let { list ->
                list.indices.all { i -> !list[i].isSurrogate() ||
                    (list[i].isHighSurrogate() && list.getOrNull(i + 1)?.isLowSurrogate() == true) ||
                    (list[i].isLowSurrogate() && i > 0 && list[i - 1].isHighSurrogate()) }
            }) return null
        return result
    }

    private fun validStringReference(index: Long): Boolean = index == 0xffff_ffffL ||
        (index in 0..Int.MAX_VALUE.toLong() && index.toInt() < (strings?.size ?: 0))

    private fun string(index: Long): String? = if (index == 0xffff_ffffL)
        null else if (index in 0..Int.MAX_VALUE.toLong()) strings?.getOrNull(index.toInt()) else null

    private fun startElement(offset: Int, header: Int, size: Int): Boolean {
        val pool = strings ?: return false
        if (header < 16 || size < header + 20) return false
        val ext = offset + header
        val namespaceIndex = u32(ext)
        if (!validStringReference(namespaceIndex)) return false
        val namespace = string(namespaceIndex)
        val name = string(u32(ext + 4)) ?: return false
        if (name.isBlank() || name.length > 512 || name.any { it.isISOControl() }) return false
        val attributeStart = u16(ext + 8)
        val attributeSize = u16(ext + 10)
        val count = u16(ext + 12)
        if (attributeStart < 20 || attributeSize < 20 || count > 200 ||
            elements.size >= MAX_MANIFEST_NODES || attributeCount > MAX_MANIFEST_ATTRIBUTES - count) return false
        val attrs = ext.toLong() + attributeStart
        val end = offset.toLong() + size
        if (attrs > end || attributeSize.toLong() * count > end - attrs) return false
        totalText += name.length + (namespace?.length ?: 0)
        if (totalText > MAX_MANIFEST_TEXT) return false
        val attributes = ArrayList<ApkManifestAttribute>(count)
        for (i in 0 until count) {
            val at = (attrs + attributeSize.toLong() * i).toInt()
            val attrNamespaceIndex = u32(at)
            val rawIndex = u32(at + 8)
            if (!validStringReference(attrNamespaceIndex) || !validStringReference(rawIndex)) return false
            val attrNamespace = string(attrNamespaceIndex)
            val attrName = string(u32(at + 4)) ?: return false
            if (attrName.isBlank() || attrName.length > 512 || attrName.any { it.isISOControl() }) return false
            val raw = string(rawIndex)
            val typedSize = u16(at + 12)
            if (typedSize !in 8..(attributeSize - 12) || bytes[at + 14].toInt() != 0) return false
            val type = bytes[at + 15].toInt() and 0xff
            val valueData = data.getInt(at + 16)
            val nullReference = valueData == 0 && (type == 0x01 || type == 0x07)
            val value = if (nullReference) "@null" else raw ?: when (type) {
                0x01, 0x07 -> "@${valueData.resourceHex()}"
                0x02, 0x08 -> "?${valueData.resourceHex()}"
                0x03 -> string(valueData.toLong())
                0x04 -> Float.fromBits(valueData).toString()
                0x05, 0x06 -> {
                    val fraction = type == 0x06
                    val unit = (if (fraction) fractionUnits else dimensionUnits).getOrNull(valueData and 0xf) ?: return false
                    val divisor = 1 shl radixBits[(valueData ushr 4) and 3]
                    val value = (valueData shr 8).toFloat() / divisor * if (fraction) 100 else 1
                    value.toString().removeSuffix(".0") + unit
                }
                0x10 -> valueData.toString()
                0x11 -> "0x${valueData.toUInt().toString(16)}"
                0x12 -> if (valueData != 0) "true" else "false"
                in 0x1c..0x1f -> "#${valueData.toUInt().toString(16).padStart(8, '0')}"
                else -> "typed(0x${type.toString(16)}:${valueData.toUInt().toString(16)})"
            } ?: return false
            if (value.length > MAX_MANIFEST_VALUE) return false
            totalText += attrName.length + value.length + (attrNamespace?.length ?: 0)
            if (totalText > MAX_MANIFEST_TEXT) return false
            val reference = valueData.takeIf { it != 0 && (type == 0x01 || type == 0x02 || type == 0x07 || type == 0x08) }
            attributes.add(ApkManifestAttribute(attrNamespace, attrName, value, reference))
        }
        attributeCount += count
        if (stack.isEmpty() && elements.isNotEmpty()) return false
        val depth = stack.size
        if (depth >= MAX_MANIFEST_DEPTH) return false
        elements.add(ApkManifestElement(depth, namespace, name, attributes))
        stack.add(namespace to name)
        return true
    }

    private fun endElement(offset: Int, header: Int, size: Int): Boolean {
        if (header < 16 || size < header + 8 || stack.isEmpty()) return false
        val ext = offset + header
        val namespaceIndex = u32(ext)
        if (!validStringReference(namespaceIndex)) return false
        val element = stack.removeAt(stack.lastIndex)
        return element.first == string(namespaceIndex) && element.second == string(u32(ext + 4))
    }
}
