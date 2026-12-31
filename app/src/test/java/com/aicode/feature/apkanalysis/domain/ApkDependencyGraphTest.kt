package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkDependencyGraphTest {
    @get:Rule val cache = TemporaryFolder()
    private val args = mapOf("path" to JsonPrimitive("~/workspace/demo.apk"))
    private val entry = "lib/arm64-v8a/libclient.so"
    private val alias = "lib/arm64-v8a/libalias.so"
    private val needed = "libservice.so"

    private fun apk(vararg files: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, data) in listOf("AndroidManifest.xml" to ByteArray(8)) + files) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(data)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun dex(classes: List<ImmutableClassDef>): ByteArray {
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), classes))
        return store.data
    }

    private fun client(name: String): ByteArray {
        val owner = "Lclient/$name;"
        val target = ImmutableMethodReference("Lservice/Api;", "read", emptyList(), "V")
        val invoke = ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, target)
        val method = ImmutableMethod(owner, "go", emptyList(), "V", 9, emptySet(), emptySet(),
            ImmutableMethodImplementation(1, listOf(invoke, invoke, ImmutableInstruction10x(Opcode.RETURN_VOID)), emptyList(), emptyList()))
        return dex(listOf(ImmutableClassDef(owner, 1, "Lbase/Parent;", listOf("Lapi/Task;"), null, emptySet(), emptyList(), listOf(method))))
    }

    private fun graph(data: ByteArray, section: String, vararg options: Pair<String, JsonPrimitive>): JsonObject {
        val input = args + ("section" to JsonPrimitive(section)) + options
        val request = requireNotNull(ApkQuery.parse(ApkTool.DEPENDENCY_GRAPH, input))
        return request.inspect(cache.root, { data.inputStream() }, {}) { error("Unexpected signer read") }
    }

    private fun JsonObject.rows() = getValue("items").jsonArray.map { it.jsonObject }
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test fun aggregatesDeclaredSitesAcrossDexAndKeepsBatchScope() {
        val data = apk("classes.dex" to client("One"), "classes2.dex" to client("Two"))
        val calls = graph(data, "packages", "query" to JsonPrimitive("SERVICE"))
        val edge = calls.rows().single()
        assertEquals("client", edge.text("fromPackage"))
        assertEquals("service", edge.text("toPackage"))
        assertEquals("4", edge.text("count"))
        assertEquals("invoke-static", edge.getValue("sample").jsonObject.text("opcode"))
        assertEquals("read", edge.getValue("sample").jsonObject.text("targetMemberName"))
        assertEquals("declared_targets_only", calls.text("dispatch"))
        assertEquals("true", calls.text("complete"))
        val batch = graph(data, "packages", "startDex" to JsonPrimitive(1), "expectedSha256" to calls.getValue("sha256").jsonPrimitive)
        assertEquals("2", batch.rows().single().text("count"))
        assertEquals("classes2.dex", batch.rows().single().getValue("sample").jsonObject.text("dex"))
        assertEquals("dex_batch", batch.text("scope"))
        assertTrue(graph(data, "packages", "query" to JsonPrimitive("unrelated")).rows().isEmpty())
    }

    @Test fun separatesDirectInterfacesAndSuperclassesAndKeepsAmbiguity() {
        val data = apk("classes.dex" to client("One"), "classes2.dex" to client("One"), "classes3.dex" to ByteArray(112))
        val first = graph(data, "inheritance", "limit" to JsonPrimitive(1))
        assertEquals("true", first.text("ambiguousDefinitions"))
        assertEquals("1", first.text("skipped"))
        assertEquals("false", first.text("complete"))
        val second = graph(data, "inheritance", "expectedSha256" to first.getValue("sha256").jsonPrimitive,
            "offset" to first.getValue("nextOffset").jsonPrimitive)
        val rows = first.rows() + second.rows()
        assertEquals(mapOf("api" to "interface", "base" to "superclass"), rows.associate { it.text("toPackage") to it.text("relation") })
        assertTrue(rows.all { it.text("count") == "2" })
        assertEquals("true", graph(data, "packages").text("ambiguousDefinitions"))
    }

    @Test fun limitsDistinctPackageEdgesAndAllowsNarrowerQuery() {
        val classes = List(4097) { i ->
            ImmutableClassDef("Lp$i/Child;", 1, "Lbase/Parent;", emptyList(), null, emptySet(), emptyList(), emptyList())
        }
        val data = apk("classes.dex" to dex(classes))
        val partial = graph(data, "inheritance")
        assertEquals("true", partial.text("budgetReached"))
        assertEquals("false", partial.text("complete"))
        assertEquals("20", partial.text("nextOffset"))
        val narrow = graph(data, "inheritance", "query" to JsonPrimitive("p4096"))
        assertEquals("p4096", narrow.rows().single().text("fromPackage"))
        assertEquals("true", narrow.text("complete"))
    }

    private fun elf(client: Boolean = false, soname: String? = null, machine: Short = 183): ByteArray {
        val elf = ByteBuffer.allocate(896).order(ByteOrder.LITTLE_ENDIAN)
        elf.put(byteArrayOf(127, 69, 76, 70, 2, 1, 1))
        elf.putShort(18, machine).putInt(20, 1).putLong(40, 64).putShort(52, 64)
        elf.putShort(58, 64).putShort(60, 6).putShort(62, 1)
        val names = "\u0000.dynstr\u0000.dynsym\u0000.dynamic\u0000.debug_info\u0000.symtab\u0000$needed\u0000public_call\u0000Java_demo_Client_run\u0000"
        elf.position(448)
        elf.put(names.toByteArray())
        fun section(id: Int, name: String, type: Int, offset: Long, size: Long, link: Int, stride: Long) {
            val at = 64 + id * 64
            elf.putInt(at, names.indexOf(name)).putInt(at + 4, type).putLong(at + 24, offset)
            elf.putLong(at + 32, size).putInt(at + 40, link).putLong(at + 56, stride)
        }
        section(1, ".dynstr", 3, 448, names.length.toLong(), 0, 0)
        section(2, ".dynsym", 11, 640, if (client) 72 else 48, 1, 24)
        section(3, ".dynamic", 6, 736, 32, 1, 16)
        section(4, ".debug_info", 1, 768, 4, 0, 0)
        section(5, ".symtab", 2, 800, 24, 1, 24)
        elf.putInt(664, names.indexOf("public_call")).put(668, 0x12)
        if (client) {
            elf.putInt(688, names.indexOf("Java_")).put(692, 0x12).putShort(694, 2)
            elf.putLong(736, 1).putLong(744, names.indexOf(needed).toLong())
        } else {
            elf.putShort(670, 2)
            if (soname != null) elf.putLong(736, 14).putLong(744, names.indexOf(soname).toLong())
        }
        return elf.array()
    }

    @Test fun nativeEdgesMatchSonameWithinAbiAndArchitectureWithStaticEvidenceOnly() {
        val data = apk(entry to elf(client = true), alias to elf(soname = needed),
            "lib/x86_64/$needed" to elf(), "lib/arm64-v8a/$needed" to elf(machine = 62), "classes.dex" to ByteArray(112))
        val page = graph(data, "native", "query" to JsonPrimitive("JAVA_DEMO"))
        assertEquals("0", page.text("dexScanned"))
        assertEquals("true", page.text("complete"))
        val row = page.rows().single()
        assertEquals("soname", row.text("matchedBy"))
        assertEquals("1", row.text("candidates"))
        assertEquals(alias, row.getValue("target").jsonObject.text("entry"))
        assertEquals("public_call", row.text("matchExample"))
        val from = row.getValue("source").jsonObject
        assertEquals("Java_demo_Client_run", from.text("jniExample"))
        assertEquals("true", from.text("hasDebugInfo"))
        assertEquals("true", from.text("hasSymbolTable"))
        assertTrue(cache.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun nativeGraphDoesNotPickAnArbitraryProviderOrSilentlyDropGaps() {
        val source = entry to elf(client = true)
        val multiple = apk(source, alias to elf(soname = needed), "lib/arm64-v8a/$needed" to elf())
        val first = graph(multiple, "native", "query" to JsonPrimitive("libclient"))
        assertEquals("true", first.text("ambiguousDefinitions"))
        assertEquals("false", first.text("complete"))
        assertEquals(2, first.rows().size)
        assertTrue(first.rows().all { it.text("resolution") == "ambiguous" && it.text("candidates") == "2" })
        val none = graph(apk(source, "lib/x86_64/$needed" to elf()), "native", "query" to JsonPrimitive("libclient"))
        assertEquals("incompatible_abi_or_architecture", none.rows().single().text("resolution"))
        val broken = graph(apk(source, alias to ByteArray(64)), "native")
        assertEquals("unresolved", broken.rows().single().text("resolution"))
        assertEquals("false", broken.text("complete"))
        assertTrue(broken.getValue("gaps").toString().contains("header_unavailable"))
    }

    @Test fun cancellationIsNotReportedAsAnElfGap() {
        val file = cache.newFile("cancel.apk").apply { writeBytes(apk(entry to elf(client = true))) }
        val archive = inspectApkArchive(file, false)
        val query = requireNotNull(ApkQuery.parse(ApkTool.DEPENDENCY_GRAPH, args + ("section" to JsonPrimitive("native"))))
        val page = AnalysisPage(query)
        var calls = 0
        assertThrows(CancellationException::class.java) {
            page.dependencyGraph(file, archive, emptyList()) { if (++calls == 3) throw CancellationException() }
        }
        assertEquals("0", page.result("").text("skipped"))
    }
}
