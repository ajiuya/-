package com.aicode.feature.apkanalysis.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DexHeaderTest {
    private fun header(version: String = "039") = ByteBuffer.allocate(120).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("dex\n$version\u0000".toByteArray(Charsets.US_ASCII))
        position(32)
        putInt(512).putInt(112).putInt(0x12345678)
        putInt(0).putInt(0).putInt(400)
        putInt(8).putInt(112)
        putInt(3).putInt(144)
        putInt(2).putInt(156)
        putInt(4).putInt(180)
        putInt(5).putInt(212)
        putInt(1).putInt(252)
        putInt(228).putInt(284)
    }

    private fun assertInvalid(at: Int, value: Int) {
        assertNull("offset=$at value=$value", parseDexHeader(header().putInt(at, value).array(), 512))
    }

    @Test
    fun readsClassicVersionsFromHeaderOnly() {
        for (version in listOf("035", "037", "038", "039", "040")) {
            val bytes = header(version).array()
            val expected = DexHeader(version, 8, 3, 4, 5, 1)
            assertEquals(expected, parseDexHeader(bytes.copyOf(112), 512))
            assertEquals(expected, parseDexHeader(bytes, 512))
        }
    }

    @Test
    fun acceptsAbsentTablesWithZeroOffsets() {
        val bytes = header().apply {
            putInt(32, 140)
            putInt(52, 112)
            for (at in 56 until 104 step 4) putInt(at, 0)
            putInt(104, 28).putInt(108, 112)
        }.array().copyOf(112)
        assertEquals(DexHeader("039", 0, 0, 0, 0, 0), parseDexHeader(bytes, 140))
    }

    @Test
    fun rejectsContainersUnknownVersionsAndBadMagic() {
        for (version in listOf("034", "036", "041", "042", "03x")) {
            assertNull(parseDexHeader(header(version).array(), 512))
        }
        assertNull(parseDexHeader(header("041").putInt(36, 120).array(), 512))
        assertNull(parseDexHeader(header().put(0, 0).array(), 512))
        assertNull(parseDexHeader(header().put(7, 1).array(), 512))
    }

    @Test
    fun rejectsTruncatedHeadersSizeMismatchAndWrongEndian() {
        val bytes = header().array()
        assertNull(parseDexHeader(bytes.copyOf(111), 512))
        assertNull(parseDexHeader(bytes, -1))
        assertNull(parseDexHeader(bytes, 511))
        assertNull(parseDexHeader(bytes, (1L shl 32) + 512))
        assertInvalid(36, 120)
        assertInvalid(40, 0x78563412)
    }

    @Test
    fun rejectsMisalignedOverlappingAndOverflowingTables() {
        assertInvalid(60, 108)
        assertInvalid(68, 145)
        assertInvalid(72, 3)
        assertInvalid(80, 0)
        assertInvalid(92, 0)
        assertInvalid(100, 256)
        assertInvalid(56, 0x40000008)
        assertInvalid(88, -1)
        assertInvalid(100, -4)
    }

    @Test
    fun rejectsInconsistentTableCounts() {
        assertInvalid(56, 2)
        val noProtos = header().putInt(72, 0).putInt(76, 0)
        assertNull(parseDexHeader(noProtos.array(), 512))
    }

    @Test
    fun rejectsInvalidDataMapAndLinkRanges() {
        assertInvalid(104, -4)
        assertInvalid(104, 227)
        assertInvalid(108, 288)
        assertInvalid(52, 0)
        assertInvalid(52, 280)
        assertInvalid(52, 401)
        assertInvalid(52, 508)
        assertInvalid(52, 512)
        assertInvalid(48, 512)
        val linked = header().putInt(32, 520).putInt(44, 8).putInt(48, 512)
        assertEquals(DexHeader("039", 8, 3, 4, 5, 1), parseDexHeader(linked.array(), 520))
        assertNull(parseDexHeader(linked.putInt(48, 508).array(), 520))
        assertNull(parseDexHeader(linked.putInt(48, 516).array(), 520))
    }
}
