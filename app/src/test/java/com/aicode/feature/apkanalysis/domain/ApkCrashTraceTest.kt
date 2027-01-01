package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CancellationException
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

class ApkCrashTraceTest {
    @get:Rule val cache = TemporaryFolder()

    private fun apk(vararg dex: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(8))
            zip.closeEntry()
            for ((index, bytes) in dex.withIndex()) {
                zip.putNextEntry(ZipEntry(if (index == 0) "classes.dex" else "classes${index + 1}.dex"))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun dex(debug: ByteArray? = null): ByteArray {
        val fixture = DexCodeFixture.dexCode(owner = "La;", targetName = "b", referencedName = "ref",
            insns = intArrayOf(0x0013, 7, 14, 14), extraStrings = listOf("secret_literal"))
        if (debug == null) return fixture.bytes
        val start = fixture.bytes.size
        val bytes = fixture.bytes.copyOf((start + debug.size + 3) and -4)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(32, bytes.size)
        buffer.putInt(104, bytes.size - buffer.getInt(108))
        buffer.putInt(fixture.codeOffset + 8, start)
        debug.copyInto(bytes, start)
        return bytes
    }

    private fun hash(data: ByteArray) = JsonPrimitive(MessageDigest.getInstance("SHA-256").digest(data).digestHex())
    private fun JsonObject.items() = getValue("items").jsonArray.map { it.jsonObject }

    private fun trace(
        data: ByteArray, stack: String, mapping: String? = null, limit: Int = 20, offset: Int = 0, startDex: Int = 0,
        checkpoint: () -> Unit = {},
    ): JsonObject {
        val query = requireNotNull(ApkQuery.parse(ApkTool.CRASH_TRACE, buildJsonObject {
            put("path", "~/workspace/demo.apk")
            put("stackTrace", stack)
            put("limit", limit)
            if (mapping != null) put("mappingPath", "~/workspace/app.map")
            if (offset != 0) put("offset", offset)
            if (startDex != 0) put("startDex", startDex)
            if (offset != 0 || startDex != 0) {
                put("expectedSha256", hash(data))
                if (mapping != null) put("expectedMappingSha256", hash(mapping.toByteArray()))
            }
        }))
        return query.inspect(cache.root, { data.inputStream() }, checkpoint, indexSource = "local",
            openMapping = { requireNotNull(mapping).byteInputStream() }) { error("Unexpected signer lookup") }
    }

    @Test fun usesObfuscatedLineAndMethodBeforeRetracingWithoutEchoingSourceOrMessages() {
        val data = apk(dex(byteArrayOf(6, 1, 0, 14, 1, 2, 2, 0x7f, 14, 0)))
        val mapping = """# pg_map_id: secret_id
            |demo.Home -> a:
            |    4:6:void demo.Helper.call():40:42 -> b
            |    4:6:void render():80 -> b
            |    7:8:void fallback():100:101 -> b
            |    void secret_unused() -> other
            |    void secret_reference() -> ref
        """.trimMargin()
        val stack = "java.lang.IllegalStateException: secret_message()\n\tat a.b(secret_file.kt:5)\n" +
            "Caused by: secret_error\n at a.ref(SourceFile:9)\n at a.b(Unknown Source)"
        val result = trace(data, stack, mapping)
        assertEquals(hash(data), result["sha256"])
        assertEquals(hash(mapping.toByteArray()), result["mappingSha256"])
        assertEquals(JsonPrimitive("user_supplied_unverified"), result["mappingMatch"])
        assertFalse(result.toString().contains("secret"))
        val rows = result.items()
        assertEquals(listOf(0, 1, 2).map(::JsonPrimitive), rows.map { it["frame"] })
        val method = rows.first()
        assertEquals(JsonPrimitive("a"), method["className"])
        assertEquals(JsonPrimitive("b"), method["memberName"])
        assertEquals(JsonPrimitive("(I)V"), method["descriptor"])
        assertEquals(JsonPrimitive("classes.dex"), method["dex"])
        assertEquals(JsonPrimitive(0), method["methodIndex"])
        assertEquals(hash(byteArrayOf(19, 0, 7, 0, 14, 0, 14, 0)), method["codeSha256"])
        assertEquals(JsonPrimitive(5), method["line"])
        assertEquals(JsonPrimitive(2), method["address"])
        assertEquals(JsonPrimitive(true), method["ambiguousOrInlined"])
        val originals = method.getValue("originals").jsonArray.map { it.jsonObject }
        assertEquals(listOf("demo.Helper", "demo.Home").map(::JsonPrimitive), originals.map { it["originalClass"] })
        assertEquals(listOf("call", "render").map(::JsonPrimitive), originals.map { it["originalMember"] })
        assertEquals(listOf(41, 80).map(::JsonPrimitive), originals.map { it["originalLine"] })
        assertEquals(JsonPrimitive("unresolved_method"), rows[1]["lineStatus"])
        assertEquals(JsonNull, rows[1]["methodIndex"])
        assertEquals(JsonPrimitive("missing_frame_line"), rows[2]["lineStatus"])
        assertEquals(JsonNull, rows[2]["address"])
        assertEquals(JsonPrimitive(3), rows[2]["mappingCandidates"])
        val unknown = rows[2].getValue("originals").jsonArray.map { it.jsonObject }
        assertEquals(JsonPrimitive("fallback"), unknown.last()["originalMember"])
        assertTrue(unknown.all { it["originalLine"] == JsonNull })
        assertEquals(JsonPrimitive(false), result["complete"])
    }

    @Test fun keepsAllLineEntriesAndResumesByFrameWithBothFingerprints() {
        val data = apk(dex(byteArrayOf(5, 1, 0, 14, 44, 29, 0)))
        val stack = "at a.b(Unknown Source:5)\nat a.b(SourceFile:8)"
        val mapping = "demo.Home -> a:\n    void run(int) -> b"
        val first = trace(data, stack, mapping, limit = 1)
        assertEquals(JsonPrimitive(1), first["nextOffset"])
        val row = first.items().single()
        assertEquals(JsonPrimitive("multiple_addresses"), row["lineStatus"])
        assertEquals(JsonNull, row["address"])
        assertEquals(listOf(0, 2, 3).map(::JsonPrimitive), row.getValue("addresses").jsonArray.toList())
        val last = trace(data, stack, mapping, limit = 1, offset = 1)
        assertEquals(JsonPrimitive(1), last["indexHits"])
        assertEquals(JsonPrimitive(1), last.items().single()["frame"])
        assertEquals(JsonPrimitive("line_not_found"), last.items().single()["lineStatus"])
        assertEquals(JsonNull, last["nextOffset"])
    }

    @Test fun differentiatesOverloadsAndNativeDefinitionsFromMissingLineTables() {
        val code = ImmutableMethodImplementation(1, listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)), emptyList(), emptyList())
        val methods = listOf(
            ImmutableMethod("La;", "b", emptyList(), "V", 9, emptySet(), emptySet(), code),
            ImmutableMethod("La;", "b", listOf(ImmutableMethodParameter("I", emptySet(), null)), "V", 0x109, emptySet(), emptySet(), null),
        )
        val cls = ImmutableClassDef("La;", 1, "Ljava/lang/Object;", emptyList(), null, emptySet(), emptyList(), methods)
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), listOf(cls)))
        val result = trace(apk(store.data), "at module@1/a.b(SourceFile:5)")
        val rows = result.items()
        assertEquals(setOf("()V", "(I)V").map(::JsonPrimitive).toSet(), rows.map { it["descriptor"] }.toSet())
        assertTrue(rows.all { it["overloaded"] == JsonPrimitive(true) && it["methodCandidates"] == JsonPrimitive(2) })
        assertEquals(setOf("no_code", "missing_line_table").map(::JsonPrimitive).toSet(), rows.map { it["lineStatus"] }.toSet())
        assertEquals(JsonNull, result["mappingSha256"])
        assertEquals(JsonPrimitive(false), result["complete"])
    }

    @Test fun neverInfersUniquenessAcrossGapsOrDexBatches() {
        val bytes = dex(byteArrayOf(5, 1, 0, 14, 0))
        val stack = "at a.b(File.kt:5)"
        val complete = trace(apk(bytes), stack)
        assertEquals(JsonPrimitive(true), complete["complete"])
        assertEquals(JsonPrimitive(0), complete.items().single()["address"])
        val partial = trace(apk(bytes, ByteArray(112)), stack)
        assertEquals(JsonPrimitive(1), partial["skipped"])
        assertEquals(JsonPrimitive(false), partial["complete"])
        val data = apk(bytes, bytes)
        assertTrue(trace(data, stack).items().all { it["ambiguousDefinitions"] == JsonPrimitive(true) })
        val second = trace(data, stack, startDex = 1)
        assertEquals(JsonPrimitive("classes2.dex"), second.items().single()["dex"])
        assertEquals(JsonPrimitive("dex_batch"), second["scope"])
        assertEquals(JsonPrimitive(50), second["coveragePercent"])
        assertEquals(JsonPrimitive(false), second["complete"])
    }

    @Test fun pcBasedDebugInfoMatchesOnlyInstructionStarts() {
        val data = apk(dex(byteArrayOf(1, 1, 0, 14, 30, 30, 30, 0)))
        val result = trace(data, "at a.b(SourceFile:3)")
        assertEquals(JsonPrimitive(true), result["complete"])
        val row = result.items().single()
        assertEquals(JsonPrimitive("matched"), row["lineStatus"])
        assertEquals(JsonPrimitive(2), row["address"])
        val interior = trace(data, "at a.b(SourceFile:2)").items().single()
        assertEquals(JsonPrimitive("line_not_found"), interior["lineStatus"])
        assertEquals(JsonNull, interior["address"])
    }

    @Test fun boundsSharedPcTablesByTheLongestReferencingBodyButReturnsOnlyLocalAddresses() {
        val source = with(ValueTraceDex) {
            fun body(name: String, size: Int) = method("La;", name, 1, List(size - 1) { ImmutableInstruction10x(Opcode.NOP) } +
                ImmutableInstruction10x(Opcode.RETURN_VOID))
            dex(cls("La;", body("b", 2), body("c", 5)))
        }
        val offsets = requireNotNull(DexMethodTable.open(ByteBuffer.wrap(source), DexMethodBudget()) {})
            .collectDefinitions(withCode = true).codeOffsets.filter { it > 0 }
        assertEquals(2, offsets.size)
        fun shared(length: Int): ByteArray {
            val program = byteArrayOf(1, 0, 14) + ByteArray(length - 1) { 30 } + 0.toByte()
            val bytes = source.copyOf((source.size + program.size + 3) and -4)
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            data.putInt(32, bytes.size)
            data.putInt(104, bytes.size - data.getInt(108))
            for (offset in offsets) data.putInt(offset + 8, source.size)
            program.copyInto(bytes, source.size)
            return apk(bytes)
        }
        val local = trace(shared(5), "at a.b(SourceFile:2)\nat a.b(SourceFile:4)").items()
        assertEquals(JsonPrimitive(1), local.first()["address"])
        assertEquals(JsonPrimitive("line_not_found"), local.last()["lineStatus"])
        assertEquals(JsonPrimitive("invalid_line_table"), trace(shared(6), "at a.b(SourceFile:2)").items().single()["lineStatus"])
    }

    @Test fun rejectsIncompleteOrNonCanonicalPcSequencesEvenAfterMatchingAStart() {
        for (debug in listOf(
            byteArrayOf(1, 1, 0, 14, 30, 30, 0),
            byteArrayOf(1, 1, 0, 14, 30, 30, 30, 30, 0),
            byteArrayOf(1, 1, 0, 14, 30, 30, 29, 0),
            byteArrayOf(1, 1, 0, 14, 7, 30, 30, 30, 0),
            byteArrayOf(1, 1, 1, 14, 30, 30, 30, 0),
            byteArrayOf(2, 1, 0, 14, 30, 30, 30, 0),
        )) {
            val row = trace(apk(dex(debug)), "at a.b(SourceFile:3)").items().single()
            assertEquals(JsonPrimitive("invalid_line_table"), row["lineStatus"])
            assertEquals(JsonNull, row["address"])
        }
    }

    @Test fun rangedMappingWithoutOriginalLinesKeepsTheFrameLineWhenPresent() {
        val mapping = "demo.Home -> a:\n    20:29:void render() -> b"
        val stack = "at a.b(SourceFile:23)\nat a.b(Unknown Source)\nat a.b(SourceFile:30)"
        val rows = trace(apk(dex(byteArrayOf(23, 1, 0, 14, 0))), stack, mapping).items()
        val originals = rows.map { it.getValue("originals").jsonArray }
        assertEquals(JsonPrimitive("render"), originals[0].single().jsonObject["originalMember"])
        assertEquals(JsonPrimitive(23), originals[0].single().jsonObject["originalLine"])
        assertEquals(JsonNull, originals[1].single().jsonObject["originalLine"])
        assertTrue(originals[2].isEmpty())
    }

    @Test fun rejectsInvalidLineProgramsIncludingPositionsInsideInstructions() {
        for (debug in listOf(byteArrayOf(5, 1, 0, 14, 29, 0), byteArrayOf(5, 1, 0, 1, 4, 14, 0),
                byteArrayOf(5, 1, 0, 2, -1, -1, -1, -1, -1))) {
            val result = trace(apk(dex(debug)), "at a.b(File.kt:5)")
            val row = result.items().single()
            assertEquals(JsonPrimitive("invalid_line_table"), row["lineStatus"])
            assertEquals(JsonNull, row["address"])
            assertEquals(JsonPrimitive(false), result["complete"])
        }
    }

    @Test fun boundsInputAndPropagatesCancellation() {
        val data = apk(dex())
        val stack = "at a.b(SourceFile:5)\n"
        assertThrows(InvalidDexPosition::class.java) { trace(data, "java.lang.Exception: secret") }
        assertThrows(ApkLimitExceeded::class.java) { trace(data, stack.repeat(129)) }
        assertThrows(ApkLimitExceeded::class.java) { trace(data, stack, "demo.Home -> a:\n" + "    void run() -> b\n".repeat(257)) }
        val stop = CancellationException("stop")
        val result = assertThrows(CancellationException::class.java) {
            trace(data, stack) { if (cache.root.resolve("apk-index").isDirectory) throw stop }
        }
        assertSame(stop, result)
        assertTrue(cache.root.listFiles()!!.none { it.isFile })
    }
}
