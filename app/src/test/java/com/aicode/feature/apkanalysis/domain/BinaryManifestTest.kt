package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.BinaryXmlFixture.encodedManifest
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal object BinaryXmlFixture {
    fun encodedManifest(layout: Boolean = false, referenceId: Int = 0x7f010000, rawReference: Boolean = true): ByteArray {
        val strings = if (layout) listOf("FrameLayout", "color", "@color/sky", "TextView", "padding", "alpha", "ratio") else
            listOf("manifest", "package", "com.example.app", "android", "versionCode",
                "application", "name", "Demo", "uses-sdk", "minSdkVersion")
        val poolBody = ByteArrayOutputStream()
        val offsets = mutableListOf<Int>()
        fun u8(value: Int) { poolBody.write(value and 0xff) }
        for (text in strings) {
            offsets += poolBody.size()
            u8(text.length)
            u8(text.toByteArray(Charsets.UTF_8).size)
            poolBody.write(text.toByteArray(Charsets.UTF_8))
            u8(0)
        }
        while (poolBody.size() % 4 != 0) u8(0)
        val poolHeader = 28 + offsets.size * 4
        val poolSize = poolHeader + poolBody.size()
        val pool = ByteBuffer.allocate(poolSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0, 1); putShort(2, 28); putInt(4, poolSize)
            putInt(8, strings.size); putInt(12, 0); putInt(16, 0x100)
            putInt(20, poolHeader); putInt(24, 0)
            position(28); offsets.forEach { putInt(it) }; position(poolHeader); put(poolBody.toByteArray())
        }.array()
        fun start(nameIndex: Int, attrs: List<IntArray> = emptyList()): ByteArray {
            val size = 36 + attrs.size * 20
            return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0, 0x0102); putShort(2, 16); putInt(4, size)
                putInt(8, 1); putInt(12, -1); putInt(16, -1); putInt(20, nameIndex)
                putShort(24, 20); putShort(26, 20); putShort(28, attrs.size.toShort())
                position(36)
                for ((namespace, name, raw, type, value) in attrs) {
                    putInt(namespace); putInt(name); putInt(raw); putShort(8); put(0); put(type.toByte()); putInt(value)
                }
            }.array()
        }
        fun end(nameIndex: Int) = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0, 0x0103); putShort(2, 16); putInt(4, 24)
            putInt(8, 1); putInt(12, -1); putInt(16, -1); putInt(20, nameIndex)
        }.array()
        val nodes = if (layout) listOf(
            start(0, listOf(intArrayOf(-1, 4, -1, 5, (16 shl 8) or 1),
                intArrayOf(-1, 5, -1, 4, 0.5f.toBits()), intArrayOf(-1, 6, -1, 6, 0x4010))),
            start(3, listOf(intArrayOf(-1, 1, if (rawReference) 2 else -1, 1, referenceId))), end(3), end(0),
        ) else listOf(
            start(0, listOf(intArrayOf(-1, 1, 2, 3, 0))),
            start(8, listOf(intArrayOf(3, 9, -1, 0x10, 28))), end(8),
            start(5, listOf(intArrayOf(3, 6, 7, 3, 0))), end(5), end(0),
        )
        val total = 8 + pool.size + nodes.sumOf { it.size }
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0, 3); putShort(2, 8); putInt(4, total)
            position(8); put(pool); nodes.forEach { put(it) }
        }.array()
    }
}

class BinaryManifestTest {
    @Test fun decodesDimensionsFloatsAndFractionsInLayouts() {
        val xml = parseBinaryXml(encodedManifest(layout = true)) {}!!
        assertEquals(listOf("16dp", "0.5", "50%"), xml.elements.first().attributes.map { it.value })
    }

    @Test fun zeroReferencesAreNullEvenWithRawText() {
        for (raw in listOf(true, false)) {
            val bytes = encodedManifest(layout = true, referenceId = 0, rawReference = raw)
            val attr = parseBinaryXml(bytes) {}!!.elements.last().attributes.single()
            assertEquals("@null", attr.value)
            assertNull(attr.referenceId)
        }
    }

    @Test fun readsPackageSdkAndApplicationAttributes() {
        val parsed = parseBinaryManifest(encodedManifest())!!
        assertEquals(10, parsed.stringCount)
        assertEquals(3, parsed.attributeCount)
        assertEquals(listOf("manifest", "uses-sdk", "application"), parsed.elements.map { it.name })
        assertEquals(listOf(0, 1, 1), parsed.elements.map { it.depth })
        assertEquals(ApkManifestAttribute(null, "package", "com.example.app"), parsed.elements[0].attributes.single())
        assertEquals(ApkManifestAttribute("android", "minSdkVersion", "28"), parsed.elements[1].attributes.single())
        assertEquals(ApkManifestAttribute("android", "name", "Demo"), parsed.elements[2].attributes.single())
    }

    @Test fun rejectsMismatchedUtf8ByteLengthEvenWithATerminator() {
        val bytes = encodedManifest()
        val first = 8 + ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(8 + 20)
        bytes[first + 1] = 4
        assertNull(parseBinaryManifest(bytes))
    }

    @Test fun rejectsBadChunksStringsAndUnbalancedElementsWithoutThrowing() {
        val valid = encodedManifest()
        assertNull(parseBinaryManifest(valid.copyOf(7)))
        val wrongSize = valid.copyOf()
        ByteBuffer.wrap(wrongSize).order(ByteOrder.LITTLE_ENDIAN).putInt(4, wrongSize.size - 1)
        assertNull(parseBinaryManifest(wrongSize))
        val wrongChunk = valid.copyOf()
        ByteBuffer.wrap(wrongChunk).order(ByteOrder.LITTLE_ENDIAN).putShort(8, 9)
        assertNull(parseBinaryManifest(wrongChunk))
        val unbalanced = valid.copyOf()
        val firstEnd = 8 + ByteBuffer.wrap(valid).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        unbalanced[firstEnd] = 0
        assertNull(parseBinaryManifest(unbalanced))
        assertNull(parseBinaryManifest(ByteArray(4 * 1024 * 1024 + 1)))
    }

    @Test fun propagatesCancellationAndKeepsItOutOfMalformedFallback() {
        val cancelled = java.util.concurrent.CancellationException("cancel")
        try {
            parseBinaryManifest(encodedManifest()) { throw cancelled }
            throw AssertionError("expected cancellation")
        } catch (actual: java.util.concurrent.CancellationException) {
            assertEquals(cancelled, actual)
        }
    }
}
