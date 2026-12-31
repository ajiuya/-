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

    @Test fun retainsOverlappingFunctionsAndFailsClosedOnBogusSizes() {
        val result = crash(elf(alias = true))
        assertEquals(setOf("render", "alias").map(::JsonPrimitive).toSet(), result.rows().map { it["symbol"] }.toSet())
        assertEquals(JsonPrimitive(false), result["complete"])
        val broken = elf()
        ByteBuffer.wrap(broken).order(ByteOrder.LITTLE_ENDIAN).putLong(456, Long.MAX_VALUE)
        assertTrue(crash(broken).rows().isEmpty())
    }
}
