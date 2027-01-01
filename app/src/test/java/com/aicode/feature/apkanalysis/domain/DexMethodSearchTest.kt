package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DexMethodSearchTest {
    @Test fun parsesOwnerNamePrototypeAndDefinitionState() {
        val fixture = dexMethods()
        val scan = searchDexMethods(fixture.bytes, "classes.dex", "OWNER", DexMethodBudget())

        assertTrue(scan.complete)
        assertTrue(scan.definitionsComplete)
        assertEquals(3, scan.methodIdsScanned)
        assertEquals(3, scan.hits.size)
        assertEquals(
            ApkMethodHit("classes.dex", 0, "com.example.Owner", "directFoo", "(int): void", "defined", 0x1),
            scan.hits[0],
        )
        assertEquals(
            ApkMethodHit("classes.dex", 1, "com.example.Owner", "virtualBar", "(int): void", "defined", 0x2),
            scan.hits[1],
        )
        assertEquals(
            ApkMethodHit("classes.dex", 2, "com.example.Owner", "externalBaz", "(int): void", "referenced", null),
            scan.hits[2],
        )
    }

    @Test fun filtersCaseInsensitivelyAcrossClassNameMethodNameAndSignature() {
        val bytes = dexMethods().bytes

        val byName = searchDexMethods(bytes, "classes.dex", "FOO", DexMethodBudget())
        assertTrue(byName.complete)
        assertEquals(listOf("directFoo"), byName.hits.map { it.name })

        val bySignature = searchDexMethods(bytes, "classes.dex", "INT", DexMethodBudget())
        assertTrue(bySignature.complete)
        assertEquals(3, bySignature.hits.size)

        val none = searchDexMethods(bytes, "classes.dex", "missing", DexMethodBudget())
        assertTrue(none.complete)
        assertTrue(none.hits.isEmpty())
    }

    @Test fun malformedClassDataMakesUnconfirmedDefinitionsUnknownButKeepsConfirmedOnes() {
        val fixture = dexMethods()
        val bytes = fixture.bytes.copyOf()
        bytes[fixture.virtualMethodCodeOffOffset] = 0x7f

        val scan = searchDexMethods(bytes, "classes.dex", "Owner", DexMethodBudget())

        assertFalse(scan.complete)
        assertFalse(scan.definitionsComplete)
        assertEquals("defined", scan.hits.single { it.methodIndex == 0 }.definition)
        assertEquals(0x1L, scan.hits.single { it.methodIndex == 0 }.accessFlags)
        assertEquals("unknown", scan.hits.single { it.methodIndex == 1 }.definition)
        assertNull(scan.hits.single { it.methodIndex == 1 }.accessFlags)
        assertEquals("unknown", scan.hits.single { it.methodIndex == 2 }.definition)
    }

    @Test fun malformedUlebAndInvalidCodeOffsetsAreIncomplete() {
        val fixture = dexMethods()

        val malformedUleb = fixture.bytes.copyOf()
        repeat(5) { malformedUleb[fixture.classDataOffset + it] = 0x80.toByte() }
        val malformedScan = searchDexMethods(malformedUleb, "classes.dex", "Owner", DexMethodBudget())
        assertFalse(malformedScan.complete)
        assertFalse(malformedScan.definitionsComplete)
        assertTrue(malformedScan.hits.all { it.definition == "unknown" })

        val badCodeOffset = fixture.bytes.copyOf()
        badCodeOffset[fixture.directMethodCodeOffOffset] = 1
        val badCodeScan = searchDexMethods(badCodeOffset, "classes.dex", "Owner", DexMethodBudget())
        assertFalse(badCodeScan.complete)
        assertFalse(badCodeScan.definitionsComplete)
        assertTrue(badCodeScan.hits.all { it.definition == "unknown" })

        val unalignedFixture = dexMethods(directCodeOffset = fixture.dataStart + 1)
        val unalignedScan = searchDexMethods(unalignedFixture.bytes, "classes.dex", "Owner", DexMethodBudget())
        assertFalse(unalignedScan.complete)
        assertFalse(unalignedScan.definitionsComplete)
        assertTrue(unalignedScan.hits.all { it.definition == "unknown" })
    }

    @Test fun rejectsVoidMethodParametersAsMalformedMetadata() {
        val fixture = dexMethods()
        val bytes = fixture.bytes.copyOf()
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val protoOffset = data.getInt(76)
        val parametersOffset = data.getInt(protoOffset + 8)
        data.putShort(parametersOffset + 4, 1)

        val scan = searchDexMethods(bytes, "classes.dex", "Owner", DexMethodBudget())

        assertFalse(scan.complete)
        assertTrue(scan.definitionsComplete)
        assertTrue(scan.hits.isEmpty())
    }

    @Test fun malformedMethodRowsAreIncompleteWithoutCrashingOtherRows() {
        val fixture = dexMethods()
        val bytes = fixture.bytes.copyOf()
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        data.putShort(fixture.methodsOffset + 8 + 2, 0xffff.toShort())

        val scan = searchDexMethods(bytes, "classes.dex", "Owner", DexMethodBudget())

        assertFalse(scan.complete)
        assertEquals(3, scan.methodIdsScanned)
        assertEquals(listOf(0, 2), scan.hits.map { it.methodIndex })
    }

    @Test fun rejectsInvalidQueryAndDexByteBudgetBeforeScanning() {
        val bytes = dexMethods().bytes
        assertFalse(searchDexMethods(bytes, "classes.dex", "", DexMethodBudget()).complete)
        assertFalse(searchDexMethods(bytes, "classes.dex", "x".repeat(129), DexMethodBudget()).complete)

        val budget = DexMethodBudget(bytesRemaining = bytes.size.toLong() - 1)
        val scan = searchDexMethods(bytes, "classes.dex", "Owner", budget)
        assertFalse(scan.complete)
        assertEquals(0, scan.methodIdsScanned)
        assertEquals(bytes.size.toLong() - 1, budget.bytesRemaining)
    }

    @Test fun enforcesIdsCharsAndHitsBudgets() {
        val bytes = dexMethods().bytes

        val ids = DexMethodBudget(idsRemaining = 1)
        val idsScan = searchDexMethods(bytes, "classes.dex", "Owner", ids)
        assertFalse(idsScan.complete)
        assertEquals(1, idsScan.methodIdsScanned)
        assertEquals(0, ids.idsRemaining)

        val chars = DexMethodBudget(charsRemaining = 2)
        val charsScan = searchDexMethods(bytes, "classes.dex", "Owner", chars)
        assertFalse(charsScan.complete)
        assertTrue(chars.hitsRemaining == 2_000)
        assertEquals(0, chars.charsRemaining)

        val hits = DexMethodBudget(hitsRemaining = 1)
        val hitsScan = searchDexMethods(bytes, "classes.dex", "Owner", hits)
        assertFalse(hitsScan.complete)
        assertEquals(1, hitsScan.hits.size)
        assertEquals(0, hits.hitsRemaining)
    }

    @Test fun preservesDexSourceAndMethodIndexAcrossIndependentScans() {
        val bytes = dexMethods().bytes
        val first = searchDexMethods(bytes, "classes.dex", "external", DexMethodBudget()).hits.single()
        val second = searchDexMethods(bytes, "classes2.dex", "external", DexMethodBudget()).hits.single()

        assertEquals(2, first.methodIndex)
        assertEquals(2, second.methodIndex)
        assertEquals("classes.dex", first.dex)
        assertEquals("classes2.dex", second.dex)
    }

    @Test fun globalCursorCountsNonMatchesAcrossDexBoundaries() {
        val bytes = dexMethods().bytes
        val size = bytes.size.toLong()
        val dex = listOf("classes.dex", "classes2.dex", "classes3.dex").map {
            ApkDex(ApkFile(it, size, size), parseDexHeader(bytes, size))
        }
        fun scan(offset: Int, limit: Int) = scanMethods(dex, "Bar", offset, limit, {}) { ByteBuffer.wrap(bytes) }
        val first = scan(0, 2)
        assertEquals(listOf(1, 4), first.hits.map { it.globalIndex })
        assertEquals(listOf(1, 1), first.hits.map { it.methodIndex })
        assertEquals(7, first.nextIndex)
        val last = scan(first.nextIndex!!, 1)
        assertEquals(7, last.hits.single().globalIndex)
        assertEquals("classes3.dex", last.hits.single().dex)
        assertNull(last.nextIndex)
    }

    @Test fun propagatesCancellationFromCheckpoint() {
        val cancelled = CancellationException("stop")
        try {
            searchDexMethods(dexMethods().bytes, "classes.dex", "Owner", DexMethodBudget()) { throw cancelled }
            throw AssertionError("cancellation swallowed")
        } catch (actual: CancellationException) {
            assertSame(cancelled, actual)
        }
    }

    private data class Fixture(
        val bytes: ByteArray,
        val methodsOffset: Int,
        val classDataOffset: Int,
        val directMethodCodeOffOffset: Int,
        val virtualMethodCodeOffOffset: Int,
        val dataStart: Int,
    )

    private fun dexMethods(directCodeOffset: Int = 0): Fixture {
        val strings = listOf(
            "Lcom/example/Owner;",
            "V",
            "I",
            "directFoo",
            "virtualBar",
            "externalBaz",
            "VI",
        )
        val stringIdsOffset = 112
        val typeIdsOffset = align4(stringIdsOffset + strings.size * 4)
        val protoIdsOffset = align4(typeIdsOffset + 3 * 4)
        val methodsOffset = align4(protoIdsOffset + 12)
        val classDefsOffset = align4(methodsOffset + 3 * 8)
        val dataStart = align4(classDefsOffset + 32)

        val data = ByteArrayOutputStream()
        val typeListOffset = dataStart + data.size()
        writeIntLe(data, 1)
        writeShortLe(data, 2)
        while ((dataStart + data.size()) % 4 != 0) data.write(0)

        val classDataOffset = dataStart + data.size()
        data.write(uleb(0))
        data.write(uleb(0))
        data.write(uleb(1))
        data.write(uleb(1))
        data.write(uleb(0))
        data.write(uleb(1))
        val directMethodCodeOffOffset = dataStart + data.size()
        data.write(uleb(directCodeOffset))
        data.write(uleb(1))
        data.write(uleb(2))
        val virtualMethodCodeOffOffset = dataStart + data.size()
        data.write(uleb(0))

        val stringOffsets = ArrayList<Int>(strings.size)
        strings.forEach { value ->
            stringOffsets += dataStart + data.size()
            data.write(uleb(value.length))
            data.write(mutf8(value))
            data.write(0)
        }
        while ((dataStart + data.size()) % 4 != 0) data.write(0)
        val mapOffset = dataStart + data.size()
        writeIntLe(data, 2)
        writeShortLe(data, 0)
        writeShortLe(data, 0)
        writeIntLe(data, 1)
        writeIntLe(data, 0)
        writeShortLe(data, 0x1000)
        writeShortLe(data, 0)
        writeIntLe(data, 1)
        writeIntLe(data, mapOffset)

        val totalSize = dataStart + data.size()
        val bytes = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("dex\n039\u0000".toByteArray(Charsets.US_ASCII))
            putInt(32, totalSize)
            putInt(36, 112)
            putInt(40, 0x12345678)
            putInt(52, mapOffset)
            putInt(56, strings.size)
            putInt(60, stringIdsOffset)
            putInt(64, 3)
            putInt(68, typeIdsOffset)
            putInt(72, 1)
            putInt(76, protoIdsOffset)
            putInt(88, 3)
            putInt(92, methodsOffset)
            putInt(96, 1)
            putInt(100, classDefsOffset)
            putInt(104, totalSize - dataStart)
            putInt(108, dataStart)

            position(stringIdsOffset)
            stringOffsets.forEach(::putInt)

            position(typeIdsOffset)
            putInt(0)
            putInt(1)
            putInt(2)

            position(protoIdsOffset)
            putInt(6)
            putInt(1)
            putInt(typeListOffset)

            position(methodsOffset)
            putShort(0)
            putShort(0)
            putInt(3)
            putShort(0)
            putShort(0)
            putInt(4)
            putShort(0)
            putShort(0)
            putInt(5)

            position(classDefsOffset)
            putInt(0)
            putInt(1)
            putInt(-1)
            putInt(0)
            putInt(-1)
            putInt(0)
            putInt(classDataOffset)
            putInt(0)

            position(dataStart)
            put(data.toByteArray())
        }.array()
        return Fixture(bytes, methodsOffset, classDataOffset, directMethodCodeOffOffset, virtualMethodCodeOffOffset, dataStart)
    }

    private fun align4(value: Int): Int = (value + 3) and 3.inv()

    private fun writeIntLe(output: ByteArrayOutputStream, value: Int) {
        repeat(4) { shift -> output.write(value ushr (shift * 8) and 0xff) }
    }

    private fun writeShortLe(output: ByteArrayOutputStream, value: Int) {
        output.write(value and 0xff)
        output.write(value ushr 8 and 0xff)
    }

    private fun mutf8(value: String): ByteArray = ByteArrayOutputStream().apply {
        for (unit in value) when (val code = unit.code) {
            0 -> { write(0xc0); write(0x80) }
            in 1..0x7f -> write(code)
            in 0x80..0x7ff -> {
                write(0xc0 or (code ushr 6))
                write(0x80 or (code and 0x3f))
            }
            else -> {
                write(0xe0 or (code ushr 12))
                write(0x80 or (code ushr 6 and 0x3f))
                write(0x80 or (code and 0x3f))
            }
        }
    }.toByteArray()

    private fun uleb(value: Int): ByteArray = ByteArrayOutputStream().apply {
        var remaining = value
        do {
            var byte = remaining and 0x7f
            remaining = remaining ushr 7
            if (remaining != 0) byte = byte or 0x80
            write(byte)
        } while (remaining != 0)
    }.toByteArray()
}
