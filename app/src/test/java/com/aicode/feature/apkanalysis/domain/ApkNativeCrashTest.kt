package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkNativeCrashTest {
    @get:Rule val cache = TemporaryFolder()
    private val entry = "lib/arm64-v8a/libdemo.so"
    private val symbolsPath = "~/workspace/demo.so.debug"
    private val stack = "ABI: 'arm64'\nsecret_message\n#00 pc 00001006 /secret/base.apk!$entry (BuildId: 0123ABCD)"

    private fun elf(table: Int = 2, machine: Short = 183, id: Int? = 0x0123abcd, alias: Boolean = false): ByteArray {
        val data = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN)
        data.put(byteArrayOf(127, 69, 76, 70, 2, 1, 1))
        data.putShort(16, 3).putShort(18, machine).putInt(20, 1).putLong(40, 64).putShort(52, 64)
        data.putShort(58, 64).putShort(60, 5)
        val names = "\u0000render\u0000secret_import\u0000alias\u0000"
        fun section(i: Int, type: Int, at: Long, size: Long, link: Int = 0, stride: Long = 0) {
            val start = 64 + i * 64
            data.putInt(start + 4, type).putLong(start + 24, at).putLong(start + 32, size)
                .putInt(start + 40, link).putLong(start + 56, stride)
        }
        section(1, 3, 384, names.length.toLong())
        data.position(384)
        data.put(names.toByteArray())
        section(2, table, 416, 96, 1, 24)
        fun symbol(at: Int, name: String, section: Short, size: Long) {
            data.putInt(at, names.indexOf(name)).put(at + 4, 0x12).putShort(at + 6, section)
                .putLong(at + 8, 0x1000).putLong(at + 16, size)
        }
        symbol(440, "render", 4, 16)
        symbol(464, "secret_import", 0, 32)
        symbol(488, "alias", 4, if (alias) 12 else 0)
        if (id != null) {
            section(3, 7, 512, 20)
            data.position(512)
            data.putInt(4).putInt(4).putInt(3).put(byteArrayOf(71, 78, 85, 0))
            data.order(ByteOrder.BIG_ENDIAN).putInt(id).order(ByteOrder.LITTLE_ENDIAN)
        }
        section(4, 1, 544, 48)
        data.putLong(64 + 4 * 64 + 8, 6).putLong(64 + 4 * 64 + 16, 0x1000)
        return data.array()
    }

    private fun symbolsWith(
        lines: ByteArray, base: ByteArray = elf(), name: String = ".debug_line", flags: Long = 0,
        extra: Pair<String, ByteArray>? = null,
    ): ByteArray {
        val debug = listOfNotNull(name to lines, extra)
        val names = "\u0000.shstrtab\u0000" + debug.joinToString("") { "${it.first}\u0000" }
        val count = 6 + debug.size
        val start = base.size
        val bytes = base.copyOf(start + count * 64 + names.length + debug.sumOf { it.second.size })
        base.copyInto(bytes, start, 64, 64 + 5 * 64)
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        data.putLong(40, start.toLong()).putShort(60, count.toShort()).putShort(62, 5)
        data.position(start + count * 64)
        fun section(index: Int, label: String, contents: ByteArray) {
            val at = start + index * 64
            data.putInt(at, names.indexOf(label)).putInt(at + 4, if (index == 5) 3 else 1)
            data.putLong(at + 24, data.position().toLong()).putLong(at + 32, contents.size.toLong())
            data.put(contents)
        }
        section(5, ".shstrtab", names.toByteArray())
        debug.forEachIndexed { i, (label, contents) -> section(6 + i, label, contents) }
        data.putLong(start + 6 * 64 + 8, flags)
        return bytes
    }

    private fun ByteBuffer.address(pc: Long = 0x1000, width: Int = 8) {
        put(0).put((width + 1).toByte()).put(2)
        if (width == 8) putLong(pc) else putInt(pc.toInt())
    }

    private fun ByteBuffer.endSequence() {
        put(0).put(1).put(1)
    }

    private fun lineUnit(
        version: Int = 4, name: String = "/secret/build/draw.cpp", wide: Boolean = false, form: Int = 0x1f,
        program: ByteBuffer.() -> Unit = {
            address()
            if (version == 5) put(4).put(0)
            put(3).put(41).put(1).put(2).put(4)
            endSequence()
        },
    ): ByteArray {
        val data = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        fun length(at: Int, size: Int) {
            if (wide) data.putLong(at, size.toLong()) else data.putInt(at, size)
        }
        if (wide) data.putInt(-1)
        val unitLength = data.position()
        val width = if (wide) 8 else 4
        data.position(unitLength + width)
        data.putShort(version.toShort())
        if (version == 5) data.put(8).put(0)
        val headerLength = data.position()
        data.position(headerLength + width)
        data.put(2)
        if (version >= 4) data.put(1)
        data.put(1).put(-5).put(14).put(13)
        data.put(byteArrayOf(0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1))
        if (version == 5) {
            data.put(byteArrayOf(1, 1, 8, 1)).put("/secret/root\u0000".toByteArray())
            data.put(byteArrayOf(3, 1, form.toByte(), 2, 0x0f, 5, 0x1e, 1))
            if (form == 8) data.put(name.toByteArray()).put(0) else {
                length(data.position(), 1)
                data.position(data.position() + width)
            }
            data.put(0).put(ByteArray(16))
        } else {
            data.put("/secret/root\u0000\u0000".toByteArray())
            for (file in listOf(name, "C:\\secret\\tile.hpp")) {
                data.put(file.toByteArray()).put(byteArrayOf(0, 1, 0, 0))
            }
            data.put(0)
        }
        length(headerLength, data.position() - headerLength - width)
        data.program()
        length(unitLength, data.position() - unitLength - width)
        return data.array().copyOf(data.position())
    }

    private fun crash(symbols: ByteArray = elf(), frames: String = stack, packed: ByteArray = elf(0)): JsonObject {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(8))
            zip.putNextEntry(ZipEntry(entry))
            zip.write(packed)
        }
        val request = requireNotNull(ApkQuery.parse(ApkTool.NATIVE_CRASH, buildJsonObject {
            put("path", "~/workspace/demo.apk")
            put("entry", entry)
            put("symbolsPath", symbolsPath)
            put("stackTrace", frames)
        }))
        return request.inspect(cache.root, { output.toByteArray().inputStream() }, {}, openSplit = {
            assertEquals(symbolsPath, it)
            symbols.inputStream()
        }) { null }
    }

    private fun JsonObject.rows() = getValue("items").jsonArray.map { it.jsonObject }

    @Test fun usesHalfOpenFunctionRangesAndDoesNotEchoStackPathsOrImportedSymbols() {
        val result = crash(frames = "$stack\n#01 pc 1010 libdemo.so\n#02 pc 1000 libdemo.so\n#03 pc 1001 secret_libdemo.so")
        assertFalse(result.toString().contains("secret"))
        val rows = result.rows()
        assertEquals(3, rows.size)
        val first = rows.first()
        assertEquals(JsonPrimitive("0123abcd"), first["buildId"])
        assertEquals(JsonPrimitive(true), first["frameBuildIdVerified"])
        assertEquals(JsonPrimitive("render"), first["symbol"])
        assertEquals(JsonPrimitive(6), first["symbolOffset"])
        assertEquals(JsonPrimitive(".symtab"), first["table"])
        assertEquals(JsonNull, rows[1]["symbol"])
        assertEquals(JsonPrimitive(0), rows[2]["symbolOffset"])
        assertEquals(JsonPrimitive(false), rows[2]["frameBuildIdVerified"])
        assertEquals(JsonPrimitive(false), result["complete"])
        assertEquals(JsonPrimitive(".dynsym"), crash(elf(11)).rows().single()["table"])
        assertTrue(cache.root.listFiles()!!.none { it.isFile })
    }

    @Test fun rejectsMismatchedAbiBuildIdsAndUnrelatedLibraries() {
        val cases = listOf(
            crash(elf(machine = 62)), crash(packed = elf(machine = 62)), crash(elf(id = 17)),
            crash(elf(id = null)), crash(packed = elf(id = null)), crash(ByteArray(64)),
            crash(frames = stack.replace("0123ABCD", "bad_id")), crash(frames = stack.replace("0123ABCD", "0123abce")),
            crash(frames = stack.replace("arm64-v8a", "x86_64")), crash(frames = stack.replace("'arm64'", "'x86'")),
            crash(frames = stack.replace("libdemo.so", "libother.so")),
        )
        for (result in cases) {
            assertTrue(result.toString(), result.rows().isEmpty())
            assertEquals(JsonPrimitive(false), result["complete"])
            assertTrue(result.getValue("gaps").jsonArray.isNotEmpty())
        }
    }

    @Test fun optionalLineTableDoesNotWeakenVerificationOrInvalidateAFunction() {
        val noLines = crash()
        assertEquals(JsonPrimitive(true), noLines["complete"])
        assertEquals(JsonPrimitive("missing_line_table"), noLines.rows().single()["lineStatus"])
        val withLines = symbolsWith(lineUnit())
        for (result in listOf(
            crash(symbolsWith(lineUnit(), base = elf(machine = 62))),
            crash(symbolsWith(lineUnit(), base = elf(id = 17))),
            crash(withLines, stack.replace("0123ABCD", "0123ABCE")),
            crash(withLines, stack.replace("00001006", "ffffffffffffffff")),
            crash(withLines, stack.replace("'arm64'", "'x86'")),
        )) {
            assertTrue(result.rows().isEmpty())
            assertFalse(result.toString().contains("draw.cpp"))
        }
    }

    @Test fun matchesOnlyHalfOpenIntervalsAndResetsFileAndLineAfterEndSequence() {
        val lines = lineUnit {
            address()
            put(3).put(42).put(1)
            put(4).put(2).put(3).put(0x7f).put(1)
            put(47)
            put(9).putShort(4)
            endSequence()
            address(0x100a)
            put(1).put(2).put(2)
            endSequence()
        }
        val pcs = listOf("1000", "1003", "1004", "1007", "1008", "1009", "100a", "100e")
        val result = crash(symbolsWith(lines), pcs.joinToString("\n") { "pc $it libdemo.so" })
        assertFalse(result.toString().contains("secret"))
        val rows = result.rows()
        assertEquals(listOf(42, 42, 43, 43, null, null, 1, null).map { JsonPrimitive(it) }, rows.map { it["line"] })
        assertEquals(JsonPrimitive("tile.hpp"), rows[0]["sourceFile"])
        assertEquals(JsonPrimitive("line_not_found"), rows[4]["lineStatus"])
        assertEquals(JsonNull, rows[4]["sourceFile"])
        assertEquals(JsonPrimitive("draw.cpp"), rows[6]["sourceFile"])
        assertEquals(JsonPrimitive(10), rows[6]["symbolOffset"])
    }

    @Test fun supportsLegacyUnitsDwarf64AndCommonVersionFiveStringForms() {
        val strings = "\u0000C:\\secret\\draw.cpp\u0000".toByteArray()
        for (bytes in listOf(
            symbolsWith(lineUnit(version = 2)), symbolsWith(lineUnit(version = 3)),
            symbolsWith(lineUnit(wide = true)), symbolsWith(lineUnit(version = 5, form = 8)),
            symbolsWith(lineUnit(version = 5), extra = ".debug_line_str" to strings),
            symbolsWith(lineUnit(version = 5, wide = true, form = 0x0e), extra = ".debug_str" to strings),
        )) {
            val result = crash(bytes)
            assertEquals(result.toString(), JsonPrimitive(true), result["complete"])
            assertFalse(result.toString().contains("secret"))
            val row = result.rows().single()
            assertEquals(JsonPrimitive("matched"), row["lineStatus"])
            assertEquals(JsonPrimitive(1), row["lineCandidates"])
            assertEquals(JsonPrimitive("draw.cpp"), row["sourceFile"])
            assertEquals(JsonPrimitive(42), row["line"])
            assertEquals(JsonPrimitive(6), row["symbolOffset"])
        }
    }

    @Test fun zeroLineDoesNotBorrowANeighbourAndDefinedFilesUseTheirOwnIndex() {
        val lines = lineUnit {
            val name = "/secret/inline.hpp".toByteArray()
            address()
            put(0).put((name.size + 5).toByte()).put(3).put(name).putInt(0)
            put(4).put(3).put(3).put(0x7f).put(1)
            put(2).put(2).put(3).put(1).put(1).put(8)
            endSequence()
        }
        val result = crash(symbolsWith(lines), "$stack\n#01 pc 1000 libdemo.so")
        assertFalse(result.toString().contains("secret"))
        val rows = result.rows()
        assertEquals(JsonPrimitive("inline.hpp"), rows[0]["sourceFile"])
        assertEquals(JsonPrimitive(1), rows[0]["line"])
        assertEquals(JsonPrimitive("line_not_found"), rows[1]["lineStatus"])
        assertEquals(JsonNull, rows[1]["line"])
    }

    @Test fun overlappingSequencesRemainCandidatesNotAnArbitrarySingleLocation() {
        val second = lineUnit(name = "C:\\secret\\tile.cpp") {
            address(0x1004)
            put(1).put(2).put(3)
            endSequence()
        }
        val result = crash(symbolsWith(lineUnit() + second))
        assertFalse(result.toString().contains("secret"))
        assertEquals(JsonPrimitive(false), result["complete"])
        assertEquals(JsonPrimitive(true), result["ambiguousDefinitions"])
        val row = result.rows().single()
        assertEquals(JsonPrimitive("multiple_lines"), row["lineStatus"])
        assertEquals(JsonPrimitive(2), row["lineCandidates"])
        assertEquals(JsonNull, row["sourceFile"])
        assertEquals(JsonNull, row["line"])
        val options = row.getValue("lines").jsonArray.map { it.jsonObject }
        assertEquals(listOf("draw.cpp", "tile.cpp").map(::JsonPrimitive), options.map { it["sourceFile"] })
        assertEquals(listOf(42, 1).map(::JsonPrimitive), options.map { it["line"] })
    }

    @Test fun invalidOrUnsupportedDebugDataNeverLosesFunctionsOrLeaksEarlierMatches() {
        val valid = lineUnit()
        val truncated = valid.copyOf(valid.size - 1)
        val badStringOffset = symbolsWith(lineUnit(version = 5), extra = ".debug_line_str" to byteArrayOf(0))
        val overlap = symbolsWith(valid).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putLong(640 + 6 * 64 + 24, 544)
        }
        val noEnd = lineUnit { address(); put(1).put(2).put(4).put(1) }
        val wrapped = lineUnit { address(Long.MAX_VALUE - 1); put(1).put(2).put(2); endSequence() }
        val backwards = lineUnit { address(0x1008); put(1); address(0x1000); endSequence() }
        val badLeb = lineUnit { address(); put(1).put(2).put(ByteArray(10) { -1 }); endSequence() }
        val badLine = lineUnit { address(); put(byteArrayOf(3, -1, -1, -1, -1, 7, 1)); endSequence() }
        val badWidth = lineUnit { address(width = 4); put(1); endSequence() }
        val badFile = lineUnit { address(); put(4).put(3).put(1); endSequence() }
        val badLength = lineUnit { address(); put(1).put(2).put(4).put(0).put(2).put(1).put(1) }
        val badVersion = valid.copyOf().also { it[4] = 6 }
        val cases = listOf(
            symbolsWith(valid + truncated) to "invalid_line_table", symbolsWith(noEnd) to "invalid_line_table",
            symbolsWith(wrapped) to "invalid_line_table", symbolsWith(backwards) to "invalid_line_table",
            symbolsWith(badLeb) to "invalid_line_table", symbolsWith(badFile) to "invalid_line_table",
            symbolsWith(badLine) to "invalid_line_table", symbolsWith(badWidth) to "invalid_line_table",
            symbolsWith(badLength) to "invalid_line_table", badStringOffset to "invalid_line_table",
            overlap to "invalid_line_table", symbolsWith(badVersion) to "unsupported_line_version",
            symbolsWith(lineUnit(version = 5, form = 0x1a)) to "unsupported_line_form",
            symbolsWith(valid, flags = 0x800) to "compressed_line_table",
            symbolsWith(valid, name = ".zdebug_line") to "compressed_line_table",
            symbolsWith(lineUnit(name = "a".repeat(4097))) to "line_table_limit",
            symbolsWith(ByteArray(9 * valid.size) { valid[it % valid.size] }) to "line_table_limit",
        )
        for ((bytes, expected) in cases) {
            val result = crash(bytes)
            assertEquals(JsonPrimitive(false), result["complete"])
            val row = result.rows().single()
            assertEquals(result.toString(), JsonPrimitive(expected), row["lineStatus"])
            assertEquals(JsonPrimitive(0), row["lineCandidates"])
            assertEquals(JsonNull, row["line"])
            assertEquals(JsonNull, row["sourceFile"])
            assertEquals(JsonPrimitive("render"), row["symbol"])
            assertEquals(JsonPrimitive(6), row["symbolOffset"])
            assertEquals(JsonPrimitive(expected.endsWith("limit")), result["budgetReached"])
        }
    }

    @Test(expected = java.util.concurrent.CancellationException::class)
    fun propagatesCancellationDuringTheLineProgram() {
        val bytes = symbolsWith(lineUnit { address(); repeat(1024) { put(6) }; endSequence() })
        val header = requireNotNull(parseElfHeader(bytes, bytes.size.toLong()))
        var checks = 0
        ElfTables(ByteBuffer.wrap(bytes), header) {}.dwarfLines(8, listOf(0x1006L)) {
            if (++checks == 2) throw java.util.concurrent.CancellationException()
        }
    }

    @Test fun retainsOverlappingFunctionsAndFailsClosedOnBogusSizes() {
        val result = crash(elf(alias = true))
        assertEquals(setOf("render", "alias").map(::JsonPrimitive).toSet(), result.rows().map { it["symbol"] }.toSet())
        assertEquals(JsonPrimitive(false), result["complete"])
        val broken = elf()
        ByteBuffer.wrap(broken).order(ByteOrder.LITTLE_ENDIAN).putLong(456, Long.MAX_VALUE)
        assertTrue(crash(broken).rows().isEmpty())
    }
}
