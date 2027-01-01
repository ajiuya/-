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

    @Test fun semanticBatchesRequireAllInputHashesAndRetainTheOriginalScope() {
        val map = "~/workspace/app.map"
        val apk = TracingFixture.apk("classes.dex" to DexCodeFixture.dexCode(insns = intArrayOf(14)).bytes,
            "classes2.dex" to DexCodeFixture.dexCode(owner = "Lcom/example/Other;", insns = intArrayOf(14)).bytes)
        val args = path + mapOf("mappingPath" to JsonPrimitive(map), "dexLimit" to JsonPrimitive(1))
        fun inspect(fields: Map<String, JsonElement>, contents: String = "sample.Home -> com.example.Owner:\n"): JsonObject {
            val query = requireNotNull(ApkQuery.parse(ApkTool.KOTLIN, fields))
            return query.inspect(cache.root, { apk.inputStream() }, {}, indexSource = "sample", openMapping = { contents.byteInputStream() }) { null }
        }
        val first = inspect(args)
        assertEquals(JsonPrimitive(1), first["nextDex"])
        assertEquals(JsonPrimitive(false), first["complete"])
        assertEquals(JsonPrimitive("user_supplied_unverified"), first["mappingMatch"])
        val next = args + mapOf("startDex" to first.getValue("nextDex"), "expectedSha256" to first.getValue("sha256"),
            "expectedMappingSha256" to first.getValue("mappingSha256"), "expectedSetSha256" to first.getValue("setSha256"))
        for (key in listOf("expectedSetSha256", "expectedMappingSha256", "expectedSha256")) {
            assertNull(ApkQuery.parse(ApkTool.KOTLIN, next - key))
        }
        val last = inspect(next)
        assertEquals(first["setSha256"], last["setSha256"])
        assertEquals(JsonPrimitive(1), last["startDex"])
        assertEquals(JsonPrimitive(1), last["dexScanned"])
        assertEquals(JsonPrimitive(50), last["coveragePercent"])
        assertThrows(ApkSourceChanged::class.java) { inspect(next, "sample.Home -> com.example.Other:\n") }
        assertThrows(ApkSourceChanged::class.java) { inspect(next + ("dexLimit" to JsonPrimitive(2))) }
        assertThrows(ApkSourceChanged::class.java) { inspect(next + ("query" to JsonPrimitive("changed"))) }
        assertNull(ApkQuery.parse(ApkTool.COMPOSE_TREE, args + ("startCandidate" to JsonPrimitive(1))))
        assertNull(ApkQuery.parse(ApkTool.ASYNC_TRACE, path + ("startCandidate" to JsonPrimitive(1))))
        assertNull(ApkQuery.parse(ApkTool.ASYNC_TRACE, path + ("dexLimit" to JsonPrimitive(0))))
        assertNull(ApkQuery.parse(ApkTool.ROOM_SCHEMA, args))
        assertTrue(cache.root.listFiles()!!.all { it.name == "apk-index" })
    }

    @Test fun requiresATopLevelBuildIdAndCompleteMarkerScan() {
        val args = path + ("mappingPath" to JsonPrimitive("~/workspace/build.map"))
        val request = requireNotNull(ApkQuery.parse(ApkTool.ASYNC_TRACE, args))
        fun inspect(marker: String, extra: ByteArray? = null): JsonObject {
            val dex = DexCodeFixture.dexCode(insns = intArrayOf(14), extraStrings = listOf(marker)).bytes
            val apk = if (extra == null) TracingFixture.apk("classes.dex" to dex)
                else TracingFixture.apk("classes.dex" to dex, "classes2.dex" to extra)
            return request.inspect(cache.root, { apk.inputStream() }, {}, openMapping = {
                "# pg_map_id: current\ndemo.Screen -> com.example.Owner:\n".byteInputStream()
            }) { null }
        }
        val valid = """~~R8{"pg-map-id":"current"}"""
        assertEquals(JsonPrimitive("id_match"), inspect(valid)["mappingMatch"])
        for (page in listOf(inspect(valid, ByteArray(112)), inspect("""~~R8{"inner":{"pg-map-id":"current"}}"""),
            inspect("""~~R8{"pg-map-id":"old","pg-map-id":"current"}"""))) {
            assertEquals(JsonPrimitive("user_supplied_unverified"), page["mappingMatch"])
            assertEquals(JsonPrimitive(false), page["complete"])
            assertTrue(page.getValue("gaps").toString().contains("unverified_build"))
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
