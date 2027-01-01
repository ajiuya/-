package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CancellationException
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

class ApkRetraceTest {
    @get:Rule val cache = TemporaryFolder()
    private val directory get() = File(cache.root, ApkIndexCache.DIRECTORY_NAME)
    private val padding = "demo.Unrelated -> z:\n" + "    void unmappedBody() -> q\n".repeat(4096)
    private val sample = "# pg_map_id: build_1\n" + padding + "demo.Home -> a:\n" +
        "    2:4:void demo.Inline.run():7:9 -> b\n    2:4:void show(int):12 -> b"
    private val query = requireNotNull(ApkQuery.parse(ApkTool.RETRACE, buildJsonObject {
        put("path", "~/workspace/mapping.txt")
        put("section", "stack")
        put("stackTrace", "at a.b(F.kt:3)\nat x.y(Unknown Source)")
        put("limit", 1)
    }))

    private fun String.hash() = MessageDigest.getInstance("SHA-256").digest(toByteArray()).digestHex()
    private fun JsonObject.row() = getValue("items").jsonArray.single().jsonObject
    private fun ApkQuery.read(text: String = sample, source: String = "local", checkpoint: () -> Unit = {}) =
        inspect(cache.root, { text.byteInputStream() }, checkpoint, indexSource = source) { error("Not an APK") }

    @Test fun pagesInlineFramesAcrossSnapshotsWithoutPersistingMembers() {
        val first = query.read()
        assertEquals(JsonPrimitive(false), first["mappingIndexHit"])
        assertEquals(JsonPrimitive("build_1"), first["mappingId"])
        assertEquals(JsonPrimitive(1), first["nextOffset"])
        assertEquals(JsonPrimitive(2), first.row()["candidates"])
        assertEquals(JsonPrimitive("demo.Inline"), first.row()["originalClass"])
        assertEquals(JsonPrimitive("void demo.Inline.run()"), first.row()["originalSignature"])
        assertEquals(JsonPrimitive(8), first.row()["originalLine"])
        val second = query.copy(offset = 1, expectedSha256 = sample.hash()).read()
        assertEquals(JsonPrimitive(true), second["mappingIndexHit"])
        assertEquals(JsonPrimitive(2), second["nextOffset"])
        assertEquals(JsonPrimitive("demo.Home"), second.row()["originalClass"])
        assertEquals(JsonPrimitive("void show(int)"), second.row()["originalSignature"])
        assertEquals(JsonPrimitive(12), second.row()["originalLine"])
        val unknown = query.copy(offset = 2, expectedSha256 = sample.hash()).read()
        assertEquals(JsonNull, unknown["nextOffset"])
        assertEquals(JsonNull, unknown.row()["originalClass"])
        assertEquals(JsonPrimitive(1), unknown["unresolved"])
        assertEquals(JsonPrimitive(1), unknown["ambiguousOrInlined"])
        assertEquals(listOf(directory), cache.root.listFiles()!!.toList())
        val shard = directory.listFiles()!!.single()
        assertEquals("idx", shard.extension)
        assertTrue(shard.length() < 1024)
        val text = shard.readText()
        assertFalse(listOf("unmappedBody", "demo.Inline", "show(int)", "workspace").any { it in text })
    }

    @Test fun isolatesScopeAndDigestRebuildsBrokenAndExpiredShardsAndClearsThroughIndexCache() {
        fun hit(source: String = "one", data: String = sample) = query.read(data, source)["mappingIndexHit"]
        assertEquals(JsonPrimitive(false), hit())
        assertEquals(JsonPrimitive(true), hit())
        val index = directory.listFiles()!!.single()
        RandomAccessFile(index, "rw").use {
            val last = it.length() - 1
            it.seek(last)
            val saved = it.readUnsignedByte()
            it.seek(last)
            it.writeByte(saved xor 1)
        }
        assertEquals(JsonPrimitive(false), hit())
        assertTrue(index.setLastModified(1))
        assertEquals(JsonPrimitive(false), hit())
        assertEquals(JsonPrimitive(false), hit(source = "two"))
        assertEquals(JsonPrimitive(false), hit(data = sample.replace("Home", "View")))
        assertEquals(3, directory.listFiles()!!.size)
        val bytes = ApkIndexCache.bytes(cache.root)
        assertTrue(bytes > 0)
        assertEquals(bytes, ApkIndexCache.clear(cache.root))
        assertEquals(JsonPrimitive(false), hit())
    }

    @Test fun readsUtf8AcrossBoundariesAndKeepsClassBlocksSeparateAfterInvalidHeaders() {
        val prefix = "\uFEFF# pg_map_id: test-9.2\r\n" + ("#".repeat(8191) + "\n").repeat(3)
        val data = prefix + "#".repeat(32766 - prefix.toByteArray().size) + "\n" +
            "示例.屏幕 -> a:\r\n\tint 标题 -> t\r\n    -> x\n    bad\n    int field -> x\u0000y\n" +
            "broken header\n    void unrelated() -> b\n" +
            "demo.Empty -> b:\n示例.屏幕 -> c:\n    another bad member\n" +
            "demo.Other -> a:\n    2:4:void test():10:12 -> b"
        val file = cache.newFile().apply { writeText(data) }
        val index = R8MappingIndex.open(file, data.hash(), "local") {}
        assertEquals("test-9.2", index.mapId)
        assertFalse(index.reused)
        assertFalse(directory.exists())
        assertEquals(listOf("示例.屏幕", "demo.Other"), index.originals("a"))
        assertEquals(listOf("a", "c"), index.compiled("示例.屏幕"))
        assertEquals(listOf("demo.Empty"), index.originals("b"))
        assertEquals(1, index.skipped)
        assertEquals(3, index.skippedMembers("a"))
        assertEquals(1, index.skippedMembers("c"))
        val members = mutableListOf<Triple<String, String, String>>()
        index.visitMembers("a") { owner, signature, name -> members.add(Triple(owner, signature, name)) }
        assertEquals(listOf(Triple("示例.屏幕", "int 标题", "t"), Triple("demo.Other", "2:4:void test():10:12", "b")), members)
        for (name in listOf("b", "missing")) index.visitMembers(name) { _, _, _ -> fail("No members expected") }
        val mapping = query.readRetraceMapping(file, query.retraceFrames(), {}, index)
        assertEquals(4, mapping.skipped)
        assertEquals(11, mapping.matches.values.single().single().line)
        val frame = RetraceFrame("a", null, null)
        val names = query.copy(section = "class").readRetraceMapping(file, listOf(frame), {})
        assertEquals(index.originals("a"), names.matches.getValue(frame).map { it.owner })
        assertEquals(4, names.skipped)
        assertFalse(directory.exists())
    }

    @Test fun onlyAttachesValidResidualMetadataToThePrecedingMemberInItsBlock() {
        val data = """demo.Home -> a:
            |    2:3:void demo.Inline.call():11 -> b
            |    2:3:void show(int):6 -> b
            |      # {"id":"com.android.tools.r8.synthesized"}
            |      # {"signature":"([Ljava/lang/String;)V", "id":"com.android.tools.r8.residualsignature"}
            |    void malformed() -> c
            |      # {"id":"com.android.tools.r8.residualsignature","signature":"(Q)V"}
            |    int field -> d
            |      # {"id":"com.android.tools.r8.residualsignature","signature":"I"}
            |    void end() -> e
            |demo.After -> a:
            |      # {"id":"com.android.tools.r8.residualsignature","signature":"(F)V"}
            |    void next() -> f
            |      # {"id":"com.android.tools.r8.residualsignature","signature":"()V"}
        """.trimMargin()
        val file = cache.newFile().apply { writeText(data) }
        val index = R8MappingIndex.open(file, data.hash(), "local") {}
        val signatures = mutableListOf<String?>()
        index.visitSignatures("a") { _, _, _, residual -> signatures.add(residual) }
        assertEquals(listOf(null, "([Ljava/lang/String;)V", null, "I", null, "()V"), signatures)
    }

    @Test fun malformedMetadataAndUtf8NeverProduceAValidBuildIdOrAnIndex() {
        val invalidIds = listOf("# pg_map_id: a\n# pg_map_id: b\n", "# pg_map_id: " + "a".repeat(129) + "\n")
        for (prefix in invalidIds) {
            val result = query.read(prefix + "demo.Home -> a:\n    void show() -> b\n")
            assertEquals(JsonNull, result["mappingId"])
            assertEquals(JsonPrimitive(1), result["skipped"])
        }
        val file = cache.newFile().apply { writeBytes(padding.toByteArray() + byteArrayOf(0xc3.toByte(), 0x28)) }
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).digestHex()
        assertThrows(ApkDecodeFailed::class.java) { R8MappingIndex.open(file, digest, "local") {} }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertThrows(ApkDecodeFailed::class.java) { query.read("# no classes\n") }
    }

    @Test fun boundsLinesAliasesAndMatchingCandidatesOnBothColdAndWarmReads() {
        val entry = "demo.Home -> a:\n    void show() -> b\n"
        val exact = "#" + "测".repeat(8191)
        assertEquals(JsonPrimitive(1), query.read(entry + exact).row()["candidates"])
        assertThrows(ApkLimitExceeded::class.java) { query.read(padding + entry + exact + "!") }
        assertThrows(ApkLimitExceeded::class.java) { query.read(entry.repeat(257)) }
        assertThrows(ApkLimitExceeded::class.java) { query.copy(stackTrace = "at a.b(F:3)\n".repeat(129)).read(entry) }
        val tooMany = padding + entry + "    void another() -> b\n".repeat(256)
        repeat(2) { assertThrows(ApkLimitExceeded::class.java) { query.read(tooMany) } }
        assertEquals("idx", directory.listFiles()!!.single().extension)
    }

    @Test fun cancellationCleansPartialFilesAndStopsBlockReads() {
        val stop = CancellationException("stop")
        val thrown = assertThrows(CancellationException::class.java) {
            query.read { if (directory.listFiles().orEmpty().any { it.extension == "tmp" }) throw stop }
        }
        assertSame(stop, thrown)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertTrue(cache.root.listFiles()!!.none { it.isFile })
        val file = cache.newFile().apply { writeText(sample) }
        var visited = 0
        val index = R8MappingIndex.open(file, sample.hash(), "local") { if (visited != 0) throw stop }
        val interrupted = assertThrows(CancellationException::class.java) {
            index.visitMembers("z") { _, _, _ -> visited++ }
        }
        assertSame(stop, interrupted)
        assertTrue(visited in 1 until 4096)
    }
}
