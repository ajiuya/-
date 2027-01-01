package com.aicode.feature.apkanalysis.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.Adler32

class DexClassIndexTest {
    private fun dex(vararg descriptors: String, version: String = "039"): ByteBuffer {
        val types = (descriptors.toList() + "Ljava/lang/Object;").sorted()
        val typeIds = types.withIndex().associate { it.value to it.index }
        val strings = listOf("A.kt") + types
        val typesOff = 112 + strings.size * 4
        val classesOff = typesOff + types.size * 4
        val dataOff = classesOff + descriptors.size * 32
        val data = ByteArrayOutputStream()
        val offsets = strings.map { s ->
            val offset = dataOff + data.size()
            if (s.length < 128) data.write(s.length) else {
                data.write(s.length or 0x80)
                data.write(s.length ushr 7)
            }
            val encoded = ByteArrayOutputStream()
            DataOutputStream(encoded).writeUTF(s)
            data.write(encoded.toByteArray(), 2, encoded.size() - 2)
            data.write(0)
            offset
        }
        val mapOff = (dataOff + data.size() + 3) and -4
        val sections = listOf(
            Triple(0x0000, 1, 0),
            Triple(0x0001, strings.size, 112),
            Triple(0x0002, types.size, typesOff),
            Triple(0x0006, descriptors.size, classesOff),
            Triple(0x2002, strings.size, dataOff),
            Triple(0x1000, 1, mapOff),
        ).filter { it.second != 0 }
        val size = mapOff + 4 + sections.size * 12
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("dex\n$version\u0000".toByteArray(Charsets.US_ASCII))
            position(32)
            putInt(size).putInt(112).putInt(0x12345678)
            putInt(52, mapOff)
            putInt(56, strings.size).putInt(60, 112)
            putInt(64, types.size).putInt(68, typesOff)
            if (descriptors.isNotEmpty()) putInt(96, descriptors.size).putInt(100, classesOff)
            putInt(104, size - dataOff).putInt(108, dataOff)
            position(112)
            offsets.forEach { putInt(it) }
            types.indices.forEach { putInt(it + 1) }
            descriptors.forEach { descriptor ->
                putInt(typeIds.getValue(descriptor)).putInt(1)
                putInt(typeIds.getValue("Ljava/lang/Object;")).putInt(0)
                putInt(0).putInt(0).putInt(0).putInt(0)
            }
            put(data.toByteArray())
            position(mapOff)
            putInt(sections.size)
            sections.forEach { (type, count, start) -> putInt(type).putInt(count).putInt(start) }
            val digest = MessageDigest.getInstance("SHA-1")
            digest.update(array(), 32, size - 32)
            position(12)
            put(digest.digest())
            val checksum = Adler32()
            checksum.update(array(), 12, size - 12)
            putInt(8, checksum.value.toInt())
        }
    }

    @Test
    fun readsClassDefinitionOrderAndModifiedUtf8() {
        val bytes = dex("Lz/Foo\$Inner;", "La/中é\uD801\uDC00;").array()
        val expected = listOf("z.Foo\$Inner", "a.中é\uD801\uDC00")
        assertEquals(expected, readDexClassNames(bytes, 10))
        assertEquals(expected.take(1), readDexClassNames(bytes, 1))
        assertEquals(emptyList<String>(), readDexClassNames(dex().array(), 1))
        assertEquals(listOf("a.B C"), readDexClassNames(dex("La/B C;", version = "040").array(), 1))
    }

    @Test
    fun rejectsBadHeaderIndicesOffsetsAndMapOverlap() {
        val dex = dex("LA;")
        fun invalid(at: Int, value: Int) {
            val old = dex.getInt(at)
            dex.putInt(at, value)
            assertNull("offset=$at value=$value", readDexClassNames(dex.array(), 1))
            dex.putInt(at, old)
        }
        assertNull(readDexClassNames(dex.array().copyOf(111), 1))
        invalid(dex.getInt(100), dex.getInt(64))
        invalid(dex.getInt(100), -1)
        invalid(dex.getInt(68), dex.getInt(56))
        invalid(dex.getInt(68), -1)
        val stringId = dex.getInt(60) + 4
        invalid(stringId, dex.getInt(108) - 1)
        invalid(stringId, dex.getInt(52) - 1)
        invalid(stringId, dex.getInt(52))
        invalid(stringId, dex.capacity())
        invalid(dex.getInt(52), Int.MAX_VALUE)
    }

    @Test
    fun rejectsBadLengthsOverlongSequencesAndMissingTerminators() {
        val dex = dex("Labcdef;")
        val start = dex.getInt(dex.getInt(60) + 4)
        fun invalid(vararg prefix: Int) {
            val bytes = dex.array().copyOf()
            prefix.forEachIndexed { index, b -> bytes[start + index] = b.toByte() }
            assertNull(readDexClassNames(bytes, 1))
        }
        invalid(7)
        invalid(9)
        invalid(0x80, 0x80)
        invalid(3, 0x4c, 0x41, 0x3b, 1)
        invalid(3, 0x4c, 0xc1, 0x81, 0x3b, 0)
        invalid(3, 0x4c, 0xe0, 0x81, 0x81, 0x3b, 0)
        invalid(3, 0x4c, 0xe2, 0x81, 0x41, 0x3b, 0)
        invalid(4, 0x4c, 0xf0, 0x90, 0x90, 0x80, 0x3b, 0)
    }

    @Test
    fun rejectsMalformedDescriptorsAndNeverReturnsPartialFailures() {
        for (bad in listOf("I", "[LA;", "L;", "LA", "L/A;", "LA/;", "LA//B;", "LA.B;", "LA B;",
            "LA\u0000;", "L\uD801;", "L\uDC00;", "L\uD801x;")) {
            assertNull(readDexClassNames(dex("LValid;", bad).array(), 2))
        }
        assertNull(readDexClassNames(dex("LA;", "LA;").array(), 2))
    }

    @Test
    fun enforcesNameAndTotalUtf16Budgets() {
        val name = "A".repeat(512)
        assertEquals(listOf(name), readDexClassNames(dex("L$name;").array(), 1))
        assertNull(readDexClassNames(dex("L${name}x;").array(), 1))
        val bytes = dex(*Array(3001) { "L${it.toString().padEnd(500, 'x')};" }).array()
        assertEquals(3000, readDexClassNames(bytes, 3000)?.size)
        assertNull(readDexClassNames(bytes, 3001))
    }

    @Test
    fun checkpointsEveryBatchAndPropagatesCancellation() {
        val bytes = dex(*Array(257) { "LClass$it;" }).array()
        var calls = 0
        val cancellation = CancellationException()
        try {
            readDexClassNames(bytes, 257) {
                if (++calls == 2) throw cancellation
            }
            fail("Expected cancellation")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
        assertEquals(2, calls)
    }
}
