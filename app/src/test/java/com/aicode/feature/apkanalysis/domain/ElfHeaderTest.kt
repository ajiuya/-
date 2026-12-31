package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ElfHeaderTest {
    private fun elf64() = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 2, 1, 1))
        putShort(16, 3)
        putShort(18, 183)
        putInt(20, 1)
        putLong(32, 64)
        putLong(40, 176)
        putShort(52, 64)
        putShort(54, 56)
        putShort(56, 2)
        putShort(58, 64)
        putShort(60, 3)
        putShort(62, 2)
    }

    @Test fun readsLittleEndian64FromJustTheHeader() {
        assertEquals(ElfHeader(64, "AArch64", "LE", 2, 3), parseElfHeader(elf64().array(), 368))
        for ((id, name) in listOf(62 to "x86_64", 243 to "RISC-V", 65534 to "EM_65534")) {
            assertEquals(name, parseElfHeader(elf64().putShort(18, id.toShort()).array(), 368)?.machine)
        }
    }

    private fun elf32(order: ByteOrder, machine: Short) = ByteBuffer.allocate(52).order(order).apply {
        put(byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 1, if (order == ByteOrder.LITTLE_ENDIAN) 1 else 2, 1))
        putShort(16, 3)
        putShort(18, machine)
        putInt(20, 1)
        putShort(40, 52)
    }

    @Test fun acceptsAbsentTablesOnlyWhenHeaderFits() {
        val data = elf32(ByteOrder.LITTLE_ENDIAN, 3).array()
        assertEquals(ElfHeader(32, "x86", "LE", 0, 0), parseElfHeader(data, 52))
        assertNull(parseElfHeader(data, 51))
    }

    @Test fun readsBigEndian32WithUnsignedOffsets() {
        val data = elf32(ByteOrder.BIG_ENDIAN, 40)
        data.putInt(28, 52).putInt(32, Int.MIN_VALUE)
        data.putShort(42, 32).putShort(44, 1).putShort(46, 40).putShort(48, 2)
        assertEquals(ElfHeader(32, "ARM", "BE", 1, 2), parseElfHeader(data.array(), 0x8000_0050L))
        assertNull(parseElfHeader(data.array(), 0x8000_004fL))
    }

    @Test fun rejectsTruncationAndInvalidIdentificationOrVersions() {
        for (length in 0 until 64) assertNull(parseElfHeader(elf64().array().copyOf(length), 368))
        for (at in listOf(0, 4, 5, 6, 20, 52)) assertNull(parseElfHeader(elf64().put(at, 0).array(), 368))
        assertNull(parseElfHeader(elf64().array(), -1))
        assertNull(parseElfHeader(elf64().array(), 367))
    }

    @Test fun rejectsInvalidTableSizesOffsetsAndStringTableIndex() {
        for (at in listOf(54, 58)) assertNull(parseElfHeader(elf64().putShort(at, 1).array(), 368))
        assertNull(parseElfHeader(elf64().putLong(32, 63).array(), 368))
        assertNull(parseElfHeader(elf64().putLong(32, 257).array(), 368))
        assertNull(parseElfHeader(elf64().putLong(40, Long.MAX_VALUE).array(), Long.MAX_VALUE))
        assertNull(parseElfHeader(elf64().putLong(40, Long.MIN_VALUE).array(), Long.MAX_VALUE))
        assertNull(parseElfHeader(elf64().putShort(62, 3).array(), 368))
    }

    @Test fun rejectsExtendedCountsWithoutReadingSectionZero() {
        assertNull(parseElfHeader(elf64().putShort(56, -1).array(), Long.MAX_VALUE))
        assertNull(parseElfHeader(elf64().putShort(60, 0).putShort(62, 0).array(), 368))
        assertNull(parseElfHeader(elf64().putShort(60, 0xff00.toShort()).array(), Long.MAX_VALUE))
        assertNull(parseElfHeader(elf64().putShort(62, -1).array(), 368))
    }
}
