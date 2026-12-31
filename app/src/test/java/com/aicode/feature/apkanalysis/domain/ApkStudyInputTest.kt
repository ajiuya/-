package com.aicode.feature.apkanalysis.domain

import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkStudyInputTest {
    @get:Rule val cache = TemporaryFolder()
    private val path = mapOf("path" to JsonPrimitive("~/workspace/current.apk"))
    private val source = "~/workspace/Owner.kt"
    private val helper = "~/workspace/Helper.java"
    private val files = linkedMapOf(
        source to "package com.example\nclass Owner { fun target(i: Int) {} }".toByteArray(),
        helper to "package com.example; class Helper {}".toByteArray(),
    )
    private val data = TracingFixture.apk("classes.dex" to DexCodeFixture.dexCode(insns = intArrayOf(14)).bytes)
    private val options = path + mapOf(
        "className" to JsonPrimitive("com.example.Owner"),
        "sourcePaths" to JsonArray(files.keys.map(::JsonPrimitive)),
    )

    private fun read(args: Map<String, JsonElement>, inputs: Map<String, ByteArray> = files, identity: String = "current"): JsonObject {
        val request = requireNotNull(ApkQuery.parse(ApkTool.SOURCE_LINK, args))
        return request.inspect(cache.root, { data.inputStream() }, {}, indexSource = identity,
            openSplit = { inputs.getValue(it).inputStream() }) { error("Not a signer query") }
    }

    @Test fun pagesBindWorkspaceFiltersOrderedSourcesAndContents() {
        val first = read(options)
        val hash = first.getValue("sha256")
        val expected = first.getValue("setSha256")
        val page = options + mapOf("expectedSha256" to hash, "expectedSetSha256" to expected, "offset" to JsonPrimitive(1))
        assertEquals(expected, read(page).getValue("setSha256"))
        for (key in listOf("expectedSetSha256", "expectedSha256")) assertNull(ApkQuery.parse(ApkTool.SOURCE_LINK, page - key))
        assertThrows(ApkSourceChanged::class.java) { read(page, identity = "changed") }
        assertThrows(ApkSourceChanged::class.java) { read(page, files + (helper to "changed".toByteArray())) }
        assertThrows(ApkSourceChanged::class.java) { read(page + ("className" to JsonPrimitive("com.example.Other"))) }
        assertThrows(ApkSourceChanged::class.java) {
            read(page + ("sourcePaths" to JsonArray(listOf(helper, source).map(::JsonPrimitive))))
        }
        assertTrue(cache.root.listFiles()!!.all { it.name == "apk-index" })
    }

    @Test fun rejectsOutOfScopeInputsAndUnsupportedFilters() {
        for (bad in listOf("/data/Owner.kt", "~/workspace/../Owner.kt", "~/workspace/a.apk", "~/workspace//Owner.kt", "~/workspace/x\n.kt")) {
            assertNull(ApkQuery.parse(ApkTool.SOURCE_LINK, options + ("sourcePaths" to JsonArray(listOf(JsonPrimitive(bad))))))
        }
        assertNull(ApkQuery.parse(ApkTool.SOURCE_LINK, options + ("sourcePaths" to JsonArray(List(2) { JsonPrimitive(source) }))))
        assertNull(ApkQuery.parse(ApkTool.ASYNC_TRACE, path + ("apiPath" to JsonPrimitive("~/workspace/api.xml"))))
        assertNull(ApkQuery.parse(ApkTool.PERFORMANCE_TRACE, path + ("logPath" to JsonPrimitive("~/workspace/log.apk"))))
        assertNull(ApkQuery.parse(ApkTool.SPLIT_VIEW, path + ("splitPaths" to JsonArray(listOf(path.getValue("path"))))))
        assertNull(ApkQuery.parse(ApkTool.BUNDLE, path))
        for (key in listOf("sdk", "density", "smallestWidthDp", "night", "locale", "orientation")) {
            val resource = path + ("query" to JsonPrimitive("drawable/icon"))
            assertNull(ApkQuery.parse(ApkTool.RESOURCE_RESOLVE, resource + (key to JsonPrimitive("false"))))
        }
    }

    @Test fun auxiliaryLimitAndCancellationReleaseAllSnapshots() {
        val request = requireNotNull(ApkQuery.parse(ApkTool.SOURCE_LINK, options))
        assertThrows(ApkLimitExceeded::class.java) { read(options, files + (source to ByteArray(1_048_577))) }
        var opened = 0
        assertThrows(CancellationException::class.java) {
            request.inspect(cache.root, { data.inputStream() }, { if (opened == 2) throw CancellationException() },
                openSplit = { opened++; files.getValue(it).inputStream() }) { null }
        }
        assertEquals(2, opened)
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun protoWireTypesAreBoundedAndRejectTruncationAndOverflow() {
        val fields = mutableListOf<Long>()
        val input = byteArrayOf(8, -84, 2, 17, 1, 2, 0, 0, 0, 0, 0, 0, 26, 2, 3, 4, 37, -1, -1, -1, -1)
        ApkProto(input).fields { number, _, value, bytes ->
            assertEquals(fields.size + 1, number)
            fields.add(value)
            if (number == 3) assertArrayEquals(byteArrayOf(3, 4), bytes) else assertNull(bytes)
        }
        assertEquals(listOf(300L, 513L, 0L, 4294967295L), fields)
        for (bad in listOf(byteArrayOf(0), byteArrayOf(9, 1), byteArrayOf(10, 3, 1), byteArrayOf(13),
            byteArrayOf(11), byteArrayOf(8) + ByteArray(10) { -1 }, byteArrayOf(10) + ByteArray(9) { -1 } + 1.toByte())) {
            assertThrows(ApkDecodeFailed::class.java) { ApkProto(bad).fields { _, _, _, _ -> fail() } }
        }
        assertThrows(CancellationException::class.java) {
            ApkProto(input) { throw CancellationException() }.fields { _, _, _, _ -> fail() }
        }
    }
}
