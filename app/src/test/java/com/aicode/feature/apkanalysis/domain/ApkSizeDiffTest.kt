package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkSizeDiffTest {
    @get:Rule val cache = TemporaryFolder()
    private val arm = "lib/arm64-v8a/libdemo.so"
    private val x86 = "lib/x86_64/libdemo.so"
    private val model = "assets/model.bin"
    private val args = mapOf("path" to JsonPrimitive("~/workspace/new.apk"), "basePath" to JsonPrimitive("~/workspace/old.apk"))

    private fun elf(size: Int, machine: Short): ByteArray {
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(byteArrayOf(127, 69, 76, 70, 2, 1, 1))
        buffer.putShort(18, machine).putInt(20, 1).putShort(52, 64)
        return buffer.array()
    }

    private fun apk(new: Boolean): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            fun entry(path: String, data: ByteArray, store: Boolean = true) {
                val item = ZipEntry(path).apply {
                    time = 0
                    if (store) {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                    }
                }
                zip.putNextEntry(item)
                zip.write(data)
                zip.closeEntry()
            }
            entry("AndroidManifest.xml", ByteArray(8))
            entry("classes.dex", ByteArray(if (new) 12 else 8))
            entry("resources.arsc", ByteArray(8))
            if (!new) entry("res/raw/base.dat", ByteArray(6))
            entry("assets/classes.dex", ByteArray(10))
            entry(model, ByteArray(4096), store = !new)
            entry("META-INF/MANIFEST.MF", ByteArray(2))
            entry("misc", byteArrayOf(if (new) 1 else 0))
            entry(arm, elf(if (new) 80 else 64, 183))
            if (new) {
                entry(x86, elf(64, 62))
                entry("lib/x86_64/libbad.so", ByteArray(4))
            }
        }
        return bytes.toByteArray()
    }

    private fun diff(section: String? = null, vararg options: Pair<String, JsonPrimitive>): JsonObject {
        val input = if (section == null) args else args + ("section" to JsonPrimitive(section))
        return requireNotNull(ApkQuery.parse(ApkTool.SIZE_DIFF, input + options)).inspect(
            cache.root, { apk(true).inputStream() }, {}, openBase = { apk(false).inputStream() },
        ) { error("Size analysis should not call PackageManager") }
    }

    private fun JsonObject.rows(key: String = "items") = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long

    @Test fun categorySumsIncludeExactlyOneOverheadAndSeparateCompressionOnlyChanges() {
        val result = diff()
        val entries = result.getValue("entries").jsonObject
        val groups = result.rows("categories").associateBy { it.text("category") }
        assertEquals(setOf("manifest", "dex", "resources", "native", "assets", "metadata", "other", "overhead"), groups.keys)
        assertEquals(2L, groups.getValue("assets").number("beforeFiles"))
        assertEquals(2L, entries.number("added"))
        assertEquals(1L, entries.number("removed"))
        assertEquals(3L, entries.number("modified"))
        assertEquals(1L, entries.number("compressionOnly"))
        assertTrue(entries.number("compressionOnlyDeltaPackedBytes") < 0)
        for ((prefix, length) in listOf("before" to apk(false).size, "after" to apk(true).size)) {
            assertEquals(length.toLong(), result.number("${prefix}ApkBytes"))
            assertEquals(length.toLong(), groups.values.sumOf { it.number("${prefix}PackedBytes") })
            assertEquals(entries.number("${prefix}Bytes"), groups.values.sumOf { it.number("${prefix}Bytes") })
            assertEquals(length - entries.number("${prefix}PackedBytes"), groups.getValue("overhead").number("${prefix}PackedBytes"))
        }
        assertEquals(result.number("deltaApkBytes"), groups.values.sumOf { it.number("deltaPackedBytes") })
        assertEquals(groups.getValue("dex"), diff("categories", "query" to JsonPrimitive("DEX")).rows().single())
        assertEquals("50.0", groups.getValue("dex").text("packedDeltaPercent"))
        assertTrue(cache.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun ordersChangesByPackedMagnitudeAndPinsBothSnapshotsForPaging() {
        val first = diff("files", "limit" to JsonPrimitive(1))
        val row = first.rows().single()
        assertEquals(model, row.text("path"))
        assertEquals("compression_only", row.text("change"))
        assertEquals(0L, row.number("deltaBytes"))
        assertEquals(1L, first.number("nextOffset"))
        val page = arrayOf("offset" to JsonPrimitive(1), "expectedSha256" to first.getValue("sha256").jsonPrimitive)
        val second = diff("files", *page, "expectedBaseSha256" to first.getValue("baseSha256").jsonPrimitive)
        assertEquals(x86, second.rows().first().text("path"))
        assertEquals(JsonNull, second.rows().first().getValue("packedDeltaPercent"))
        assertEquals("-100.0", second.rows().single { it.text("change") == "removed" }.text("bytesDeltaPercent"))
        assertEquals(listOf("classes.dex", "lib/x86_64/libbad.so"), second.rows().filter { it.number("deltaPackedBytes") == 4L }.map { it.text("path") })
        assertEquals("misc", second.rows().last().text("path"))
        assertEquals(JsonNull, second.getValue("nextOffset"))
        assertThrows(ApkSourceChanged::class.java) {
            diff("files", *page, "expectedBaseSha256" to JsonPrimitive("0".repeat(64)))
        }
    }

    @Test fun sameBasenameKeepsDistinctAbisAndReportsMissingElfHeaders() {
        val rows = diff("libraries").rows().associateBy { it.text("path") }
        assertEquals("added", rows.getValue(x86).text("change"))
        assertEquals("modified", rows.getValue(arm).text("change"))
        assertEquals("AArch64", rows.getValue(arm).getValue("beforeElf").jsonObject.text("machine"))
        assertEquals("x86_64", rows.getValue(x86).getValue("afterElf").jsonObject.text("machine"))
        assertEquals("false", rows.getValue("lib/x86_64/libbad.so").text("afterElfAvailable"))
        assertEquals(rows.getValue(arm), diff("libraries", "query" to JsonPrimitive("aarch64")).rows().single())
        val abi = diff("abi", "query" to JsonPrimitive("X86")).rows().single()
        assertEquals(68L, abi.number("deltaBytes"))
        assertEquals(2L, abi.number("added"))
    }

    @Test fun cancellationPropagatesWhileCollectingFiles() {
        val request = requireNotNull(ApkQuery.parse(ApkTool.SIZE_DIFF, args))
        val archive = ApkArchive(listOf(ApkFile("classes.dex", 8, 4)), emptyList(), emptyList(), emptyList(), emptyList())
        val report = ApkReport("0".repeat(64), 20, archive, null)
        assertThrows(CancellationException::class.java) { report.sizeDiff(report, request) { throw CancellationException() } }
    }
}
