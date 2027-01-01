package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DexMembersTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun uleb(value: Int): ByteArray {
        var rest = value
        val result = ByteArrayOutputStream()
        do {
            var byte = rest and 0x7f
            rest = rest ushr 7
            if (rest != 0) byte = byte or 0x80
            result.write(byte)
        } while (rest != 0)
        return result.toByteArray()
    }

    private fun fixture(type: String = "I"): ByteArray {
        val shorty = if (type == "I") "VI" else "VL"
        val strings = listOf("A.kt", type, "Ldemo/Widget;", "Ljava/lang/Object;", "V", shorty, "count", "run")
        val stringIdOffset = 112
        val typeStrings = listOf(type, "Ldemo/Widget;", "Ljava/lang/Object;", "V")
        val typeOffset = stringIdOffset + strings.size * 4
        val protoOffset = typeOffset + typeStrings.size * 4
        val fieldOffset = protoOffset + 12
        val methodOffset = fieldOffset + 8
        val classOffset = methodOffset + 8
        val dataStart = classOffset + 32
        val data = ByteArrayOutputStream()
        val stringOffsets = strings.associateWith { text ->
            val offset = dataStart + data.size()
            data.write(uleb(text.length))
            data.write(text.toByteArray(Charsets.UTF_8))
            data.write(0)
            offset
        }
        val classDataOffset = dataStart + data.size()
        data.write(uleb(1)); data.write(uleb(0)); data.write(uleb(1)); data.write(uleb(0))
        data.write(uleb(0)); data.write(uleb(0x9))
        data.write(uleb(0)); data.write(uleb(0x1)); data.write(uleb(0))
        while ((dataStart + data.size()) % 4 != 0) data.write(0)
        val typeListOffset = dataStart + data.size()
        data.write(byteArrayOf(1, 0, 0, 0))
        data.write(byteArrayOf(0, 0, 0, 0))
        while ((dataStart + data.size()) % 4 != 0) data.write(0)
        val mapOffset = dataStart + data.size()
        val sections = listOf(
            Triple(0, 1, 0), Triple(1, strings.size, stringIdOffset), Triple(2, typeStrings.size, typeOffset),
            Triple(3, 1, protoOffset), Triple(4, 1, fieldOffset), Triple(5, 1, methodOffset),
            Triple(6, 1, classOffset), Triple(0x1001, 1, typeListOffset),
            Triple(0x2000, 1, classDataOffset), Triple(0x2002, strings.size, dataStart), Triple(0x1000, 1, mapOffset),
        ).sortedBy { it.third }
        val dataSize = data.size() + 4 + sections.size * 12
        val totalSize = dataStart + dataSize
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("dex\n039\u0000".toByteArray(Charsets.US_ASCII))
            putInt(32, totalSize).putInt(36, 112).putInt(40, 0x12345678)
            putInt(52, mapOffset)
            putInt(56, strings.size).putInt(60, stringIdOffset)
            putInt(64, typeStrings.size).putInt(68, typeOffset)
            putInt(72, 1).putInt(76, protoOffset)
            putInt(80, 1).putInt(84, fieldOffset)
            putInt(88, 1).putInt(92, methodOffset)
            putInt(96, 1).putInt(100, classOffset)
            putInt(104, dataSize).putInt(108, dataStart)
            position(stringIdOffset); strings.forEach { putInt(stringOffsets.getValue(it)) }
            position(typeOffset); typeStrings.forEach { putInt(strings.indexOf(it)) }
            putInt(protoOffset, strings.indexOf(shorty)); putInt(protoOffset + 4, typeStrings.indexOf("V")); putInt(protoOffset + 8, typeListOffset)
            putShort(fieldOffset, typeStrings.indexOf("Ldemo/Widget;").toShort())
            putShort(fieldOffset + 2, typeStrings.indexOf(type).toShort()); putInt(fieldOffset + 4, strings.indexOf("count"))
            putShort(methodOffset, typeStrings.indexOf("Ldemo/Widget;").toShort()); putShort(methodOffset + 2, 0)
            putInt(methodOffset + 4, strings.indexOf("run"))
            putInt(classOffset, typeStrings.indexOf("Ldemo/Widget;")); putInt(classOffset + 4, 1)
            putInt(classOffset + 8, typeStrings.indexOf("Ljava/lang/Object;")); putInt(classOffset + 12, 0)
            putInt(classOffset + 16, strings.indexOf("A.kt")); putInt(classOffset + 20, 0)
            putInt(classOffset + 24, classDataOffset); putInt(classOffset + 28, 0)
            position(dataStart); put(data.toByteArray())
            putInt(mapOffset, sections.size)
            position(mapOffset + 4)
            sections.forEach { (type, count, offset) -> putShort(type.toShort()); putShort(0); putInt(count); putInt(offset) }
        }.array()
    }

    @Test fun readsOnlyTheRequestedClassAndResolvesFieldAndMethodSignatures() {
        val result = readDexClassMembers(fixture(), "demo.Widget", "classes.dex")!!
        assertEquals("demo.Widget", result.className)
        assertEquals("field", result.items[0].kind)
        assertEquals("count: int", result.items[0].signature)
        assertEquals(0x9L, result.items[0].accessFlags)
        assertEquals("method", result.items[1].kind)
        assertEquals("run(int): void", result.items[1].signature)
    }

    @Test fun membersAndSearchAgreeThrough255ArrayDimensions() {
        for (dimensions in listOf(9, 255)) {
            val bytes = fixture("[".repeat(dimensions) + "I")
            val label = "int" + "[]".repeat(dimensions)
            val members = readDexClassMembers(bytes, "demo.Widget", "classes.dex")!!.items
            assertEquals("count: $label", members.first().signature)
            assertEquals("run($label): void", members.last().signature)
            val hit = searchDexMethods(bytes, "classes.dex", "run", DexMethodBudget()).hits.single()
            assertEquals(hit.name + hit.signature, members.last().signature)
        }
        for (type in listOf("[".repeat(256) + "I", "[V", "[")) {
            val bytes = fixture(type)
            assertNull(readDexClassMembers(bytes, "demo.Widget", "classes.dex"))
            assertEquals(false, searchDexMethods(bytes, "classes.dex", "run", DexMethodBudget()).complete)
        }
    }

    @Test fun archiveReadsMembersOnlyOnRequestAndDistinguishesCompleteAbsence() {
        val file = temporary.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml")); zip.write(byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0)); zip.closeEntry()
            zip.putNextEntry(ZipEntry("classes.dex")); zip.write(fixture()); zip.closeEntry()
        }
        val indexed = inspectApkArchive(file, indexClasses = false, memberClassName = "demo.Widget")
        assertEquals(emptyList<ApkClass>(), indexed.classes)
        assertEquals("demo.Widget", indexed.memberIndex?.requestedClass)
        assertEquals("classes.dex", indexed.memberIndex?.dex)
        assertEquals(true, indexed.memberIndex?.complete)
        assertEquals(2, indexed.memberIndex?.items?.size)
        val absent = inspectApkArchive(file, indexClasses = false, memberClassName = "demo.Missing").memberIndex!!
        assertEquals(false, absent.classFound)
        assertEquals(false, absent.complete)
        assertEquals(true, absent.lookupComplete)
    }

    @Test fun rejectsUnavailableClassesMalformedIndicesAndOversizedMemberCounts() {
        val original = fixture()
        assertNull(readDexClassMembers(original, "demo.Missing", "classes.dex"))
        val badField = original.copyOf()
        ByteBuffer.wrap(badField).order(ByteOrder.LITTLE_ENDIAN).putShort(172, 0x7fff.toShort())
        assertNull(readDexClassMembers(badField, "demo.Widget", "classes.dex"))
        val count = original.copyOf()
        val dex = ByteBuffer.wrap(count).order(ByteOrder.LITTLE_ENDIAN)
        val classDataOffset = dex.getInt(dex.getInt(100) + 24)
        count[classDataOffset] = 0xff.toByte()
        count[classDataOffset + 1] = 0x7f
        assertNull(readDexClassMembers(count, "demo.Widget", "classes.dex"))
    }

    @Test fun propagatesCancellationFromBoundedMemberTraversal() {
        val cancelled = CancellationException("stop")
        var checkpoints = 0
        try {
            readDexClassMembers(fixture(), "demo.Widget", "classes.dex", { if (++checkpoints == 2) throw cancelled })
            throw AssertionError("expected cancellation")
        } catch (actual: CancellationException) {
            assertSame(cancelled, actual)
        }
    }
}
