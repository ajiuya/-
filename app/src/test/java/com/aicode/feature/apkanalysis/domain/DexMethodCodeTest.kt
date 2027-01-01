package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.DexCodeFixture.dexCode
import com.aicode.feature.apkanalysis.domain.DexCodeFixture.uleb
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DexMethodCodeTest {
    @Test fun readsMethodIdentityHeaderAndRawUnits() {
        val fixture = dexCode(insns = intArrayOf(0x1234, 0xabcd, 0x000e), registers = 3, ins = 1, outs = 2)

        val scan = readDexMethodCode(fixture.bytes, "classes.dex", 0)

        assertTrue(scan.complete)
        val code = scan.code!!
        assertEquals("classes.dex", code.dex)
        assertEquals(0, code.methodIndex)
        assertEquals("com.example.Owner", code.ownerClass)
        assertEquals("target", code.name)
        assertEquals("(int): void", code.signature)
        assertEquals("available", code.status)
        assertEquals(3, code.registers)
        assertEquals(1, code.ins)
        assertEquals(2, code.outs)
        assertEquals(0, code.tries)
        assertEquals(3L, code.instructionUnits)
        assertEquals(false, code.debugInfoAvailable)
        assertEquals(listOf("1234", "abcd", "000e"), code.rawUnits)
        assertTrue(code.complete)
        assertNull(code.note)
    }

    @Test fun codeOffZeroReturnsCompleteNoCodeIdentity() {
        val fixture = dexCode(codeOffZero = true)

        val scan = readDexMethodCode(fixture.bytes, "classes.dex", 0)

        assertTrue(scan.complete)
        val code = scan.code!!
        assertEquals("no_code", code.status)
        assertEquals("com.example.Owner", code.ownerClass)
        assertEquals("target", code.name)
        assertEquals("(int): void", code.signature)
        assertNull(code.registers)
        assertNull(code.instructionUnits)
        assertTrue(code.rawUnits.isEmpty())
        assertTrue(code.complete)
    }

    @Test fun codeOffsetMustAgreeWithNativeOrAbstractAccessFlags() {
        val noCode = dexCode(codeOffZero = true, methodAccessFlags = 1)
        val hasCode = dexCode(methodAccessFlags = 0x401)

        assertFalse(readDexMethodCode(noCode.bytes, "classes.dex", 0).complete)
        assertFalse(readDexMethodCode(hasCode.bytes, "classes.dex", 0).complete)
    }

    @Test fun malformedClassDataIsIncomplete() {
        val fixture = dexCode()
        val bytes = fixture.bytes.copyOf()
        repeat(5) { bytes[fixture.classDataOffset + it] = 0x80.toByte() }

        val scan = readDexMethodCode(bytes, "classes.dex", 0)

        assertFalse(scan.complete)
        assertNull(scan.code)
    }

    @Test fun unalignedCodeOffsetIsIncomplete() {
        val fixture = dexCode(codeOffsetDelta = 1)

        val scan = readDexMethodCode(fixture.bytes, "classes.dex", 0)

        assertFalse(scan.complete)
        assertNull(scan.code)
    }

    @Test fun duplicateMethodDefinitionIsIncomplete() {
        val fixture = dexCode()
        val bytes = fixture.bytes.copyOf()
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val classData = fixture.classDataOffset
        bytes[classData + 2] = 2
        val original = bytes.copyOfRange(classData + 4, classData + 4 + 7)
        val replacement = ByteArrayOutputStream().apply {
            write(bytes, 0, classData + 4)
            write(original)
            write(uleb(0))
            write(uleb(1))
            write(uleb(0))
            write(bytes, classData + 11, bytes.size - classData - 11)
        }.toByteArray()
        data.putInt(32, replacement.size)

        val scan = readDexMethodCode(replacement, "classes.dex", 0)

        assertFalse(scan.complete)
        assertNull(scan.code)
    }

    @Test fun codeItemBoundsAreValidated() {
        val fixture = dexCode()
        val bytes = fixture.bytes.copyOf()
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(fixture.codeOffset + 12, 16_384)

        val scan = readDexMethodCode(bytes, "classes.dex", 0)

        assertFalse(scan.complete)
        assertNull(scan.code)
    }

    @Test fun rejectsInvalidTryRangeAndHandlerOffset() {
        val invalidRange = dexCode(withTry = true)
        val rangeBytes = invalidRange.bytes.copyOf()
        val rangeBuffer = ByteBuffer.wrap(rangeBytes).order(ByteOrder.LITTLE_ENDIAN)
        rangeBuffer.putInt(invalidRange.tryOffset, 2)
        rangeBuffer.putShort(invalidRange.tryOffset + 4, 2)
        assertFalse(readDexMethodCode(rangeBytes, "classes.dex", 0).complete)

        val invalidHandler = dexCode(withTry = true)
        val handlerBytes = invalidHandler.bytes.copyOf()
        ByteBuffer.wrap(handlerBytes).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(invalidHandler.tryOffset + 6, 0x7fff.toShort())
        val handlerScan = readDexMethodCode(handlerBytes, "classes.dex", 0)
        assertFalse(handlerScan.complete)
        assertNull(handlerScan.code)
    }

    @Test fun validTryAndCatchHandlerAreAccepted() {
        val fixture = dexCode(withTry = true)

        val scan = readDexMethodCode(fixture.bytes, "classes.dex", 0)

        assertTrue(scan.complete)
        assertEquals(1, scan.code!!.tries)
        assertEquals(listOf("1111", "2222", "3333"), scan.code!!.rawUnits)
    }

    @Test fun rejectsNonZeroTryPadding() {
        val fixture = dexCode(withTry = true)
        val bytes = fixture.bytes.copyOf()
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putShort(fixture.tryPaddingOffset, 1)

        val scan = readDexMethodCode(bytes, "classes.dex", 0)

        assertFalse(scan.complete)
        assertNull(scan.code)
    }

    @Test fun rejectsUnsortedOrOverlappingTryRanges() {
        val unsorted = dexCode(tryRanges = listOf(1 to 1, 0 to 1))
        val overlapping = dexCode(tryRanges = listOf(0 to 2, 1 to 1))

        assertFalse(readDexMethodCode(unsorted.bytes, "classes.dex", 0).complete)
        assertFalse(readDexMethodCode(overlapping.bytes, "classes.dex", 0).complete)
    }

    @Test fun largeMethodReturnsOnlyTheBoundedRawPrefix() {
        val units = IntArray(16_385) { it and 0xffff }
        val fixture = dexCode(insns = units)

        val scan = readDexMethodCode(fixture.bytes, "classes.dex", 0)

        assertFalse(scan.complete)
        val code = scan.code!!
        assertEquals(16_385L, code.instructionUnits)
        assertEquals(512, code.rawUnits.size)
        assertEquals("0000", code.rawUnits.first())
        assertEquals("01ff", code.rawUnits.last())
        assertFalse(code.complete)
        assertEquals("raw_units_truncated", code.note)
    }

    @Test fun invalidMethodIndexIsIncomplete() {
        val bytes = dexCode().bytes

        assertFalse(readDexMethodCode(bytes, "classes.dex", -1).complete)
        assertNull(readDexMethodCode(bytes, "classes.dex", 1).code)
    }

    @Test fun archiveReadsOnlyTheSelectedDexMethod() {
        val file = Files.createTempFile("apk-method-code", ".apk").toFile()
        try {
            ZipOutputStream(file.outputStream()).use { output ->
                output.putNextEntry(ZipEntry("AndroidManifest.xml"))
                output.write(byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0))
                output.closeEntry()
                output.putNextEntry(ZipEntry("classes.dex"))
                output.write(dexCode(insns = intArrayOf(0xaaaa)).bytes)
                output.closeEntry()
                output.putNextEntry(ZipEntry("classes2.dex"))
                output.write(dexCode(insns = intArrayOf(0x1234, 0x5678)).bytes)
                output.closeEntry()
            }

            val archive = inspectApkArchive(file, indexClasses = false,
                codeDexPath = "classes2.dex", codeMethodIndex = 0)

            val selected = archive.methodCodeScan!!
            assertTrue(selected.complete)
            assertEquals("classes2.dex", selected.code!!.dex)
            assertEquals(listOf("1234", "5678"), selected.code!!.rawUnits)
        } finally {
            file.delete()
        }
    }

    @Test fun cancellationPropagates() {
        val cancelled = CancellationException("stop")
        try {
            readDexMethodCode(dexCode().bytes, "classes.dex", 0) { throw cancelled }
            throw AssertionError("cancellation swallowed")
        } catch (actual: CancellationException) {
            assertSame(cancelled, actual)
        }
    }

    @Test fun referenceLabelsAreResolvedOnlyForTheInstructionPreview() {
        val bytes = dexCode(insns = intArrayOf(0x001a, 6, 0x011c, 0, 0x0060, 0, 0x1071, 0, 0, 0x00ff, 0, 0x000e),
            methodAccessFlags = 9, outs = 1, extraStrings = listOf("hello")).bytes
        val raw = readDexMethodCode(bytes, "classes.dex", 0).code!!
        assertNull(raw.instructions)
        val code = readDexMethodCode(bytes, "classes.dex", 0, decodeInstructions = true).code!!
        assertEquals(raw, code.copy(instructions = null))
        val preview = code.instructions!!
        assertTrue(preview.complete)
        assertTrue(preview.referencesComplete)
        assertEquals(12, preview.decodedUnits)
        assertEquals(listOf("hello", "com.example.Owner", "com.example.Owner.count: int",
            "com.example.Owner.target(int): void", "(int): void"), preview.rows.flatMap { row -> row.references.map { it.label } })
    }

    @Test fun missingOversizedOrMultilineLabelsKeepIndicesAndDoNotStopDecoding() {
        val fixture = dexCode(insns = intArrayOf(0x001a, 6, 0x011a, 7, 0x001a, 99, 0x001a, 8, 0x000e),
            extraStrings = listOf("a\nb", "a".repeat(257), "ok"))
        val preview = readDexMethodCode(fixture.bytes, "classes.dex", 0, decodeInstructions = true).code!!.instructions!!
        assertTrue(preview.complete)
        assertFalse(preview.referencesComplete)
        val refs = preview.rows.flatMap { it.references }
        assertEquals(listOf(6L, 7L, 99L, 8L), refs.map { it.index })
        assertEquals(listOf(null, null, null, "ok"), refs.map { it.label })
    }

    @Test fun previewBoundaryNeverReturnsHalfOfAnInstruction() {
        val words = IntArray(514).apply { this[511] = 0x0014 }
        val code = readDexMethodCode(dexCode(insns = words).bytes, "classes.dex", 0, decodeInstructions = true).code!!
        assertFalse(code.complete)
        assertEquals(512, code.rawUnits.size)
        assertEquals("0014", code.rawUnits.last())
        assertEquals("preview_limit", code.instructions!!.stopReason)
        assertEquals(511, code.instructions!!.decodedUnits)
    }
}

/** Minimal single-definition DEX for method, query, UI and agent integration tests. */
internal object DexCodeFixture {
    data class Fixture(
        val bytes: ByteArray,
        val classDataOffset: Int,
        val codeOffset: Int,
        val tryOffset: Int,
        val tryPaddingOffset: Int,
    )

    fun dexCode(
        insns: IntArray = intArrayOf(0x1111, 0x2222, 0x3333),
        registers: Int = 2,
        ins: Int = 1,
        outs: Int = 0,
        codeOffZero: Boolean = false,
        methodAccessFlags: Int? = null,
        codeOffsetDelta: Int = 0,
        withTry: Boolean = false,
        tryRanges: List<Pair<Int, Int>>? = null,
        extraStrings: List<String> = emptyList(),
        targetName: String = "target",
        referencedName: String? = null,
        parameterType: Int = 2,
        owner: String = "Lcom/example/Owner;",
        parameterCount: Int = 1,
    ): Fixture {
        val ranges = tryRanges ?: if (withTry) listOf(0 to insns.size) else emptyList()
        val strings = listOf(owner, "V", "I", targetName, "V" + (if (parameterType == 2) "I" else "L").repeat(parameterCount),
            "count") + extraStrings + listOfNotNull(referencedName)
        val methodCount = if (referencedName == null) 1 else 2
        val stringIdsOffset = 112
        val typeIdsOffset = align4(stringIdsOffset + strings.size * 4)
        val protoIdsOffset = align4(typeIdsOffset + 3 * 4)
        val fieldsOffset = align4(protoIdsOffset + 12)
        val methodsOffset = align4(fieldsOffset + 8)
        val classDefsOffset = align4(methodsOffset + 8 * methodCount)
        val dataStart = align4(classDefsOffset + 32)

        val data = ByteArrayOutputStream()
        val typeListOffset = dataStart + data.size()
        writeIntLe(data, parameterCount)
        repeat(parameterCount) { writeShortLe(data, parameterType) }
        while ((dataStart + data.size()) % 4 != 0) data.write(0)

        val classDataOffset = dataStart + data.size()
        repeat(2) { data.write(uleb(0)) }
        data.write(uleb(1))
        data.write(uleb(0))
        data.write(uleb(0))
        data.write(uleb(methodAccessFlags ?: if (codeOffZero) 0x401 else 0x1))
        val codeOffsetPatch = data.size()
        data.write(ByteArray(5))
        while ((dataStart + data.size()) % 4 != 0) data.write(0)

        val actualCodeOffset = dataStart + data.size()
        val encodedCodeOffset = if (codeOffZero) 0 else actualCodeOffset + codeOffsetDelta
        val codeOffBytes = uleb(encodedCodeOffset)
        val rawData = data.toByteArray()
        val rebuilt = ByteArrayOutputStream().apply {
            write(rawData, 0, codeOffsetPatch)
            write(codeOffBytes)
            write(rawData, codeOffsetPatch + 5, rawData.size - codeOffsetPatch - 5)
        }
        data.reset()
        data.write(rebuilt.toByteArray())
        while ((dataStart + data.size()) % 4 != 0) data.write(0)
        val codeOffset = dataStart + data.size()

        writeShortLe(data, registers)
        writeShortLe(data, ins)
        writeShortLe(data, outs)
        writeShortLe(data, ranges.size)
        writeIntLe(data, 0)
        writeIntLe(data, insns.size)
        insns.forEach { writeShortLe(data, it) }
        val tryPaddingOffset = if (ranges.isNotEmpty() && insns.size % 2 != 0) dataStart + data.size() else -1
        if (tryPaddingOffset >= 0) writeShortLe(data, 0)
        val tryOffset = dataStart + data.size()
        if (ranges.isNotEmpty()) {
            val handlerListSize = uleb(1)
            val firstHandlerOffset = handlerListSize.size
            ranges.forEach { (start, count) ->
                writeIntLe(data, start)
                writeShortLe(data, count)
                writeShortLe(data, firstHandlerOffset)
            }
            data.write(handlerListSize)
            data.write(sleb(1))
            data.write(uleb(0))
            data.write(uleb(0))
        }

        val stringOffsets = ArrayList<Int>(strings.size)
        strings.forEach { value ->
            stringOffsets += dataStart + data.size()
            data.write(uleb(value.length))
            data.write(value.toByteArray(Charsets.US_ASCII))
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
            putInt(80, 1)
            putInt(84, fieldsOffset)
            putInt(88, methodCount)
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
            putInt(4)
            putInt(1)
            putInt(typeListOffset)
            position(fieldsOffset)
            putShort(0)
            putShort(2)
            putInt(5)
            position(methodsOffset)
            putShort(0)
            putShort(0)
            putInt(3)
            if (referencedName != null) {
                putShort(0)
                putShort(0)
                putInt(strings.lastIndex)
            }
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
        return Fixture(bytes, classDataOffset, codeOffset, tryOffset, tryPaddingOffset)
    }

    private fun align4(value: Int): Int = (value + 3) and 3.inv()

    private fun writeIntLe(output: ByteArrayOutputStream, value: Int) {
        repeat(4) { shift -> output.write(value ushr (shift * 8) and 0xff) }
    }

    private fun writeShortLe(output: ByteArrayOutputStream, value: Int) {
        output.write(value and 0xff)
        output.write(value ushr 8 and 0xff)
    }

    fun uleb(value: Int): ByteArray = ByteArrayOutputStream().apply {
        var remaining = value
        do {
            var byte = remaining and 0x7f
            remaining = remaining ushr 7
            if (remaining != 0) byte = byte or 0x80
            write(byte)
        } while (remaining != 0)
    }.toByteArray()

    private fun sleb(value: Int): ByteArray = ByteArrayOutputStream().apply {
        var remaining = value
        var more = true
        while (more) {
            var byte = remaining and 0x7f
            remaining = remaining shr 7
            val signBit = byte and 0x40 != 0
            more = !((remaining == 0 && !signBit) || (remaining == -1 && signBit))
            if (more) byte = byte or 0x80
            write(byte)
        }
    }.toByteArray()
}
