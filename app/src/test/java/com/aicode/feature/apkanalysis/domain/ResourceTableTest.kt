package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.TracingFixture.Variant
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResourceTableTest {
    @Test fun parsesResourceIdsNamesAndValuesAcrossConfigurations() {
        val table = parseResourceTable(arsc(configurations = 2))!!
        assertEquals(1, table.packageCount)
        assertEquals(1, table.resources.size)
        val item = table.resources.single()
        assertEquals(0x7f010000L, item.id)
        assertEquals("com.example:string/app_name", item.name)
        assertEquals("Hello", item.value)
        assertEquals(2, item.configurations)
    }

    @Test fun decodesUtf16StringPools() {
        val table = parseResourceTable(arsc(utf8 = false))!!
        assertEquals("Hello", table.resources.single().value)
        assertEquals("com.example:string/app_name", table.resources.single().name)
    }

    @Test fun formatsNullAndEmptyResourceValuesAccordingToAndroidConstants() {
        assertEquals("null", parseResourceTable(arsc(valueType = 0x00, valueData = 0))!!.resources.single().value)
        assertEquals("empty", parseResourceTable(arsc(valueType = 0x00, valueData = 1))!!.resources.single().value)
    }

    @Test fun rejectsSimpleValuesThatCrossIntoTheNextEntry() {
        assertNull(parseResourceTable(arsc(malformedEntryBoundary = true)))
    }

    @Test fun rejectsExcessiveNestedChunkCountsBeforeAllocatingUnboundedLists() {
        assertNull(parseResourceTable(arsc(extraChunks = 100_001)))
    }

    @Test fun malformedTablesDegradeToUnavailableAndCancellationPropagates() {
        val valid = arsc()
        assertNull(parseResourceTable(valid.copyOf(11)))
        assertNull(parseResourceTable(valid.copyOf().also { it[4] = 0 }))
        assertNull(parseResourceTable(ByteArray(32 * 1024 * 1024 + 1)))
        val cancelled = CancellationException("test")
        try {
            parseResourceTable(valid) { throw cancelled }
            throw AssertionError("cancellation swallowed")
        } catch (actual: CancellationException) {
            assertEquals(cancelled, actual)
        }
    }

    @Test fun matchesAnAlternateStringConfigurationAndIgnoresNonStringValues() {
        val data = arsc(configurations = 2)
        assertEquals("你好", parseResourceTable(data, "你好")!!.resources.single().value)
        assertNull(parseResourceTable(data, "absent")!!.resources.single().value)
        assertNull(parseResourceTable(arsc(valueType = 0x10, valueData = 123), "123")!!.resources.single().value)
    }

    @Test fun preservesConfigurationsAndStopsOnCircularAndExternalReferences() {
        val configs = parseResourceTable(arsc(configurations = 2), collectValues = true)!!.values.getValue(0x7f010000L)
        assertEquals(listOf("Hello", "你好"), configs.map { it.value })
        assertEquals(2, configs.map { it.config.raw }.distinct().size)
        val query = ApkQuery.parse(ApkTool.RESOURCE_VALUES, mapOf("path" to JsonPrimitive("~/workspace/test.apk"),
            "section" to JsonPrimitive("references"), "query" to JsonPrimitive("string/app_name")))!!
        fun read(target: Int): kotlinx.serialization.json.JsonObject {
            val table = parseResourceTable(arsc(valueType = 1, valueData = target), collectValues = true)!!
            val archive = ApkArchive(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), resourceTable = table)
            return ApkReport("a".repeat(64), 0, archive, null).resourceValues(query) {}
        }
        assertEquals(JsonPrimitive(true), read(0x7f010000)["cycle"])
        assertEquals(JsonPrimitive(true), read(0x01010000)["unresolved"])
        assertEquals(JsonPrimitive(false), read(0x01010000)["complete"])
    }

    private val a = 0x7f010000
    private val b = a + 1
    private val c = a + 2

    private fun references(vararg variants: Variant, offset: Int = 0, limit: Int = 20): JsonObject {
        val bytes = TracingFixture.resources("string", listOf("a", "b", "c"), *variants)
        val table = parseResourceTable(bytes, collectValues = true)!!
        val archive = ApkArchive(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), resourceTable = table)
        val hash = "a".repeat(64)
        val query = ApkQuery.parse(ApkTool.RESOURCE_VALUES, mapOf(
            "path" to JsonPrimitive("~/workspace/test.apk"), "section" to JsonPrimitive("references"),
            "query" to JsonPrimitive("string/a"), "expectedSha256" to JsonPrimitive(hash),
            "offset" to JsonPrimitive(offset), "limit" to JsonPrimitive(limit),
        ))!!
        return ApkReport(hash, 0, archive, null).resourceValues(query) {}
    }

    @Test fun oppositeOrientationReferencesAreNotACycleAndOnlyCompatibleRowsArePaged() {
        val land = Variant(b, "Wide", orientation = 2)
        val port = Variant("Tall", a, orientation = 1)
        val result = references(land, port)
        assertEquals("false", result.value("cycle"))
        assertEquals("true", result.value("complete"))
        assertEquals(listOf("@0x7f010001", "Wide", "Tall"), result.rows().map { it.value("value") })
        assertEquals(listOf("0", "1", "0"), result.rows().map { it.value("depth") })
        val first = references(land, port, limit = 2)
        assertEquals("2", first.value("nextOffset"))
        val last = references(land, port, offset = 2, limit = 2)
        assertEquals(JsonNull, last["nextOffset"])
        assertEquals(result.rows(), first.rows() + last.rows())
    }

    @Test fun retainsAllConfigurationConstraintsAcrossDefaultIntermediateReferences() {
        val incompatible = listOf(
            Variant(b, orientation = 1) to Variant(null, null, a, orientation = 2),
            Variant(b, night = 0x10) to Variant(null, null, a, night = 0x20),
            Variant(b, language = "en") to Variant(null, null, a, language = "fr"),
            Variant(b, language = "en", region = "US") to Variant(null, null, a, language = "en", region = "GB"),
            Variant(b, language = "zh", script = "Hans") to Variant(null, null, a, language = "zh", script = "Hant"),
        )
        for ((first, last) in incompatible) {
            val result = references(first, Variant(null, c, "fallback"), last)
            assertEquals("false", result.value("cycle"))
            assertEquals("true", result.value("complete"))
            assertEquals(listOf("@0x7f010001", "@0x7f010002", "fallback"), result.rows().map { it.value("value") })
        }
    }

    @Test fun preservesFeasibleCyclesOnIndependentBranchesAndWithUnknownQualifiers() {
        val result = references(Variant(b, orientation = 1), Variant(b, orientation = 2, language = "zh", region = "CN"),
            Variant(null, c, night = 0x20), Variant(null, null, a, orientation = 2, language = "zh"))
        assertEquals("true", result.value("cycle"))
        assertEquals("false", result.value("complete"))
        assertEquals(listOf("0", "1", "0", "1", "2"), result.rows().map { it.value("depth") })
        assertEquals("true", result.rows().last().value("cycle"))
        val unknown = references(Variant(b, orientation = 1, night = 0x10), Variant(null, a, orientation = 255, night = 0x30))
        assertEquals("true", unknown.value("cycle"))
    }

    private fun arsc(
        configurations: Int = 1,
        utf8: Boolean = true,
        valueType: Int = 0x03,
        valueData: Int = 0,
        malformedEntryBoundary: Boolean = false,
        extraChunks: Int = 0,
    ): ByteArray {
        val globalPool = stringPool(listOf("Hello", "你好"), utf8)
        val typePool = stringPool(listOf("string"), utf8)
        val entryCount = if (malformedEntryBoundary) 2 else 1
        val keyNames = if (malformedEntryBoundary) listOf("first", "second") else listOf("app_name")
        val keyPool = stringPool(keyNames, utf8)
        val spec = chunk(0x0202, 16, 20) {
            put(1); put(0); putShort(0); putInt(entryCount); putInt(0)
        }
        val typeChunks = List(configurations) { index ->
            val configSize = if (index == 0) 4 else 8
            val headerSize = 20 + configSize
            val entriesStart = headerSize + entryCount * 4
            val entriesBytes = if (malformedEntryBoundary) 24 else 16
            chunk(0x0201, headerSize, entriesStart + entriesBytes) {
                put(1); put(0); putShort(0); putInt(entryCount); putInt(entriesStart); putInt(configSize)
                if (configSize == 8) putShort(1).putShort(0) // distinct MCC configuration
                putInt(0)
                if (malformedEntryBoundary) putInt(8)
                putShort(8); putShort(0); putInt(0) // first simple entry, deliberately lacks a value
                if (malformedEntryBoundary) {
                    putShort(8); putShort(0); putInt(1)
                }
                putShort(8); put(0); put(valueType.toByte()); putInt(if (index == 1 && valueType == 3) 1 else valueData)
            }
        }
        val packageHeader = ByteArray(288).also { bytes ->
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            data.putInt(8, 0x7f)
            val name = "com.example"
            for (index in name.indices) data.putChar(12 + index * 2, name[index])
            val typeOffset = 288
            val keyOffset = typeOffset + typePool.size
            data.putInt(268, typeOffset)
            data.putInt(276, keyOffset)
        }
        val extra = ByteArrayOutputStream().apply {
            repeat(extraChunks) { write(chunk(0x0203, 8, 8) {}) }
        }.toByteArray()
        val packageChildren = typePool + keyPool + spec + typeChunks.fold(ByteArray(0)) { acc, bytes -> acc + bytes } + extra
        val packageSize = packageHeader.size + packageChildren.size
        val packageChunk = chunk(0x0200, 288, packageSize) {
            put(packageHeader, 8, packageHeader.size - 8)
            put(packageChildren)
        }
        val body = globalPool + packageChunk
        return chunk(0x0002, 12, 12 + body.size) {
            putInt(1)
            put(body)
        }
    }

    private fun stringPool(strings: List<String>, utf8: Boolean): ByteArray {
        val encoded = strings.map { value ->
            if (utf8) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                byteArrayOf(value.length.toByte(), bytes.size.toByte()) + bytes + byteArrayOf(0)
            } else ByteBuffer.allocate(2 + value.length * 2 + 2).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(value.length.toShort()).also { buffer -> value.forEach(buffer::putChar) }
                .putShort(0).array()
        }
        val tableBytes = strings.size * 4
        val stringStart = 28 + tableBytes
        val content = ByteArrayOutputStream().apply { encoded.forEach { write(it) } }.toByteArray()
        return chunk(0x0001, 28, stringStart + content.size) {
            putInt(strings.size); putInt(0); putInt(if (utf8) 0x100 else 0); putInt(stringStart); putInt(0)
            var offset = 0
            encoded.forEach { putInt(offset); offset += it.size }
            put(content)
        }
    }

    private fun chunk(type: Int, header: Int, size: Int, fill: ByteBuffer.() -> Unit): ByteArray {
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(type.toShort()); buffer.putShort(header.toShort()); buffer.putInt(size)
        buffer.fill()
        return buffer.array()
    }
}
