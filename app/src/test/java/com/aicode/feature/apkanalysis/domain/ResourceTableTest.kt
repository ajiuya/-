package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResourceTableTest {
    @Test fun parsesResourceIdsNamesAndValuesAcrossConfigurations() {
        val table = parseResourceTable(arsc(configurations = 2))!!
        assertEquals(1, table.packageCount)
        assertEquals(1, table.resources.size)
        val item = table.resources.single()
        assertEquals(0x7f010000L, item.id)
        assertEquals("com.example:string/app_name", item.name)
        assertEquals("Hello", item.value)
        assertEquals(2, item.configurations)
    }

    @Test fun decodesUtf16StringPools() {
        val table = parseResourceTable(arsc(utf8 = false))!!
        assertEquals("Hello", table.resources.single().value)
        assertEquals("com.example:string/app_name", table.resources.single().name)
    }

    @Test fun formatsNullAndEmptyResourceValuesAccordingToAndroidConstants() {
        assertEquals("null", parseResourceTable(arsc(valueType = 0x00, valueData = 0))!!.resources.single().value)
        assertEquals("empty", parseResourceTable(arsc(valueType = 0x00, valueData = 1))!!.resources.single().value)
    }

    @Test fun rejectsSimpleValuesThatCrossIntoTheNextEntry() {
        assertNull(parseResourceTable(arsc(malformedEntryBoundary = true)))
    }

    @Test fun rejectsExcessiveNestedChunkCountsBeforeAllocatingUnboundedLists() {
        assertNull(parseResourceTable(arsc(extraChunks = 100_001)))
    }

    @Test fun malformedTablesDegradeToUnavailableAndCancellationPropagates() {
        val valid = arsc()
        assertNull(parseResourceTable(valid.copyOf(11)))
        assertNull(parseResourceTable(valid.copyOf().also { it[4] = 0 }))
        assertNull(parseResourceTable(ByteArray(32 * 1024 * 1024 + 1)))
        val cancelled = CancellationException("test")
        try {
            parseResourceTable(valid) { throw cancelled }
            throw AssertionError("cancellation swallowed")
        } catch (actual: CancellationException) {
            assertEquals(cancelled, actual)
        }
    }

    private fun arsc(
        configurations: Int = 1,
        utf8: Boolean = true,
        valueType: Int = 0x03,
        valueData: Int = 0,
        malformedEntryBoundary: Boolean = false,
        extraChunks: Int = 0,
    ): ByteArray {
        val globalPool = stringPool(listOf("Hello"), utf8)
        val typePool = stringPool(listOf("string"), utf8)
        val entryCount = if (malformedEntryBoundary) 2 else 1
        val keyNames = if (malformedEntryBoundary) listOf("first", "second") else listOf("app_name")
        val keyPool = stringPool(keyNames, utf8)
        val spec = chunk(0x0202, 16, 20) {
            put(1); put(0); putShort(0); putInt(entryCount); putInt(0)
        }
        val typeChunks = List(configurations) { index ->
            val configSize = if (index == 0) 4 else 8
            val headerSize = 20 + configSize
            val entriesStart = headerSize + entryCount * 4
            val entriesBytes = if (malformedEntryBoundary) 24 else 16
            chunk(0x0201, headerSize, entriesStart + entriesBytes) {
                put(1); put(0); putShort(0); putInt(entryCount); putInt(entriesStart); putInt(configSize)
                if (configSize == 8) putShort(1).putShort(0) // distinct MCC configuration
                putInt(0)
                if (malformedEntryBoundary) putInt(8)
                putShort(8); putShort(0); putInt(0) // first simple entry, deliberately lacks a value
                if (malformedEntryBoundary) {
                    putShort(8); putShort(0); putInt(1)
                }
                putShort(8); put(0); put(valueType.toByte()); putInt(valueData)
            }
        }
        val packageHeader = ByteArray(288).also { bytes ->
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            data.putInt(8, 0x7f)
            val name = "com.example"
            for (index in name.indices) data.putChar(12 + index * 2, name[index])
            val typeOffset = 288
            val keyOffset = typeOffset + typePool.size
            data.putInt(268, typeOffset)
            data.putInt(276, keyOffset)
        }
        val extra = ByteArrayOutputStream().apply {
            repeat(extraChunks) { write(chunk(0x0203, 8, 8) {}) }
        }.toByteArray()
        val packageChildren = typePool + keyPool + spec + typeChunks.fold(ByteArray(0)) { acc, bytes -> acc + bytes } + extra
        val packageSize = packageHeader.size + packageChildren.size
        val packageChunk = chunk(0x0200, 288, packageSize) {
            put(packageHeader, 8, packageHeader.size - 8)
            put(packageChildren)
        }
        val body = globalPool + packageChunk
        return chunk(0x0002, 12, 12 + body.size) {
            putInt(1)
            put(body)
        }
    }

    private fun stringPool(strings: List<String>, utf8: Boolean): ByteArray {
        val encoded = strings.map { value ->
            if (utf8) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                byteArrayOf(value.length.toByte(), bytes.size.toByte()) + bytes + byteArrayOf(0)
            } else ByteBuffer.allocate(2 + value.length * 2 + 2).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(value.length.toShort()).also { buffer -> value.forEach(buffer::putChar) }
                .putShort(0).array()
        }
        val tableBytes = strings.size * 4
        val stringStart = 28 + tableBytes
        val content = ByteArrayOutputStream().apply { encoded.forEach { write(it) } }.toByteArray()
        return chunk(0x0001, 28, stringStart + content.size) {
            putInt(strings.size); putInt(0); putInt(if (utf8) 0x100 else 0); putInt(stringStart); putInt(0)
            var offset = 0
            encoded.forEach { putInt(offset); offset += it.size }
            put(content)
        }
    }

    private fun chunk(type: Int, header: Int, size: Int, fill: ByteBuffer.() -> Unit): ByteArray {
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(type.toShort()); buffer.putShort(header.toShort()); buffer.putInt(size)
        buffer.fill()
        return buffer.array()
    }
}
