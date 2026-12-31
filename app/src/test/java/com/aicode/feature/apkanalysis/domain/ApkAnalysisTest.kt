package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction31c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkAnalysisTest {
    @get:Rule val cache = TemporaryFolder()
    private val entry = "lib/arm64-v8a/libdemo.so"
    private val a = "Ldemo/A;"
    private val b = "Ldemo/B;"
    private val indices get() = File(cache.root, "apk-index").listFiles().orEmpty().filter { it.extension == "idx" }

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

    private fun dex(owner: String, literal: String = "你好 APK"): ByteArray {
        val first = owner == a
        val target = ImmutableMethodReference(if (first) b else a, if (first) "ping" else "go", emptyList(), "V")
        val code = listOf<Instruction>(
            ImmutableInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference(literal)),
            ImmutableInstruction31c(Opcode.CONST_STRING_JUMBO, 0, ImmutableStringReference("再见 APK")),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, target),
            ImmutableInstruction10x(Opcode.RETURN_VOID)
        )
        val methods = listOf(
            ImmutableMethod(owner, if (first) "go" else "ping", emptyList(), "V", 9, emptySet(), emptySet(),
                ImmutableMethodImplementation(1, code, emptyList(), emptyList())),
            ImmutableMethod(owner, if (first) "go" else "play_file", listOf(ImmutableMethodParameter("I", emptySet(), null)),
                "V", 0x109, emptySet(), emptySet(), null)
        )
        val cls = ImmutableClassDef(owner, 1, if (first) "Ljava/lang/Object;" else a,
            if (first) listOf("Ldemo/Task;") else emptyList(), null, emptySet(),
            listOf(ImmutableField(owner, "counter", "I", 9, null, emptySet(), emptySet())), methods)
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), listOf(cls)))
        return store.data
    }

    private fun analyze(
        data: ByteArray, tool: ApkTool, section: String, vararg options: Pair<String, Any>,
        source: String = "local", checkpoint: () -> Unit = {},
    ): JsonObject {
        val args = mapOf("path" to JsonPrimitive("~/workspace/demo.apk"), "section" to JsonPrimitive(section)) +
            options.associate { (key, value) -> key to when (value) {
                is Int -> JsonPrimitive(value)
                is JsonElement -> value
                else -> JsonPrimitive(value as String)
            } }
        return requireNotNull(ApkQuery.parse(tool, args)).inspect(cache.root, { data.inputStream() }, checkpoint,
            indexSource = source) { fail("Should not call PackageManager"); null }
    }

    private fun JsonObject.rows() = getValue("items").jsonArray.map { it.jsonObject }
    private fun JsonObject.value(name: String) = (getValue(name) as JsonPrimitive).content

    @Test fun findsDefinitionsAndLiteralUseSitesAndPagesBetweenDexFiles() {
        val data = apk("classes.dex" to dex(a), "classes2.dex" to dex(b))
        val first = analyze(data, ApkTool.STRINGS, "all", "query" to "你好 apk", "limit" to 1)
        val second = analyze(data, ApkTool.STRINGS, "all", "query" to "你好 apk", "limit" to 1,
            "expectedSha256" to first.getValue("sha256"), "offset" to first.getValue("nextOffset"))
        assertEquals("demo.A", first.rows().single().value("className"))
        assertEquals("classes2.dex", second.rows().single().value("dex"))
        assertEquals("ping", second.rows().single().value("memberName"))
        assertEquals("2", second.value("indexHits"))
        assertEquals("true", second.value("complete"))
        val jumbo = analyze(data, ApkTool.FIND, "string", "query" to "再见", "dex" to "classes2.dex").rows().single()
        assertEquals("const-string/jumbo", jumbo.value("opcode"))
        assertEquals("2", jumbo.value("address"))
        assertEquals("()V", jumbo.value("descriptor"))
        assertEquals("I", analyze(data, ApkTool.FIND, "field", "query" to "counter").rows().first().value("descriptor"))
        assertEquals(setOf("()V", "(I)V"), analyze(data, ApkTool.FIND, "method", "query" to "go").rows()
            .map { it.value("descriptor") }.toSet())
        assertEquals(setOf("class", "method", "field"), analyze(data, ApkTool.FIND, "all", "query" to "demo.A")
            .rows().map { it.value("kind") }.toSet())
        val selected = analyze(data, ApkTool.DEX, "instructions", "dex" to "classes2.dex",
            "expectedSha256" to first.getValue("sha256"), "methodIndex" to jumbo.getValue("methodIndex"))
        assertEquals("ping", selected.value("name"))
    }

    @Test fun followsCrossDexCallsInBothDirectionsAndStopsOnCycles() {
        val data = apk("classes.dex" to dex(a), "classes2.dex" to dex(b))
        fun graph(section: String, vararg options: Pair<String, Any>) = analyze(data, ApkTool.CALL_GRAPH, section,
            "className" to "demo.A", "memberName" to "go", "depth" to 4, *options)
        val down = graph("callees", "descriptor" to "()V")
        assertEquals(listOf("classes.dex", "classes2.dex"), down.rows().map { it.value("dex") })
        assertEquals(listOf("1", "2"), down.rows().map { it.value("depth") })
        assertEquals("5", down.rows().first().value("address"))
        assertEquals("ping", down.rows().first().getValue("callee").jsonObject.value("memberName"))
        assertEquals("true", down.value("complete"))
        assertEquals(listOf("classes2.dex", "classes.dex"), graph("callers").rows().map { it.value("dex") })
        assertTrue(graph("callers", "descriptor" to "(I)V").rows().isEmpty())
        assertTrue(graph("callees", "packagePrefix" to "elsewhere").rows().isEmpty())
        assertEquals(1, graph("callees", "dex" to "classes.dex").rows().size)
        val duplicate = analyze(apk("classes.dex" to dex(a), "classes2.dex" to dex(a)), ApkTool.CALL_GRAPH,
            "callees", "className" to "demo.A", "memberName" to "go")
        assertEquals("true", duplicate.value("ambiguousDefinitions"))
        assertEquals("false", duplicate.value("complete"))
    }

    @Test fun unusedLongPoolStringDoesNotPreventDefinitionLookup() {
        val bytes = DexCodeFixture.dexCode(insns = intArrayOf(0x000e), extraStrings = listOf("x".repeat(1_288_503))).bytes
        val result = analyze(apk("classes.dex" to bytes), ApkTool.FIND, "class", "query" to "Owner")
        assertEquals("true", result.value("complete"))
        assertEquals("com.example.Owner", result.rows().single().value("className"))
    }

    @Test fun reusesOnlyMatchingContentsAcrossVersionsAndResumesAtDexBoundary() {
        val first = apk("classes.dex" to dex(a), "classes2.dex" to dex(b))
        val next = apk("classes.dex" to dex(a, "changed"), "classes2.dex" to dex(b))
        val find = analyze(first, ApkTool.FIND, "class", "query" to "demo")
        val again = analyze(next, ApkTool.XREF, "method", "className" to "demo.A", "memberName" to "go")
        assertEquals("1", again.value("indexHits"))
        assertEquals("classes2.dex", again.rows().single().value("dex"))
        val resumed = analyze(next, ApkTool.FIND, "class", "query" to "demo", "expectedSha256" to again.getValue("sha256"), "startDex" to 1)
        assertEquals("demo.B", resumed.rows().single().value("className"))
        assertEquals("50", resumed.value("coveragePercent"))
        assertThrows(ApkSourceChanged::class.java) {
            analyze(next, ApkTool.FIND, "class", "query" to "demo", "expectedSha256" to find.getValue("sha256"), "startDex" to 1)
        }
    }

    @Test fun tracesShortestPathAndSelectsTheExactJavaOverload() {
        val bytes = apk("classes.dex" to dex(a), "classes2.dex" to dex(b))
        val path = analyze(bytes, ApkTool.CALL_GRAPH, "path", "className" to "demo.A", "memberName" to "go",
            "descriptor" to "()V", "targetClassName" to "demo.B", "targetMemberName" to "ping", "targetDescriptor" to "()V")
        assertEquals("1", path.value("pathLength"))
        val method = path.rows().single()
        val code = analyze(bytes, ApkTool.DECOMPILE, "java", "dex" to "classes.dex", "className" to "demo.A",
            "methodIndex" to method.getValue("methodIndex"), "expectedSha256" to path.getValue("sha256"))
        val text = code.rows().joinToString("\n") { it.value("text") }
        assertTrue(text, text.contains("go()"))
        assertFalse(text, text.contains("go(int") || text.contains("class A"))
        val results = analyze(bytes, ApkTool.STRINGS, "dex", "query" to "再见", "context" to 1,
            "alsoQuery" to JsonArray(listOf(JsonPrimitive("你好"))))
        assertEquals(4, results.rows().size)
        assertEquals(3, results.rows()[1].getValue("context").jsonArray.size)
    }

    @Test fun sdkEvidenceIsDeduplicatedOnlyAfterFilteringBySource() {
        val data = apk(
            "classes.dex" to dex("Lokhttp3/First;"), "classes2.dex" to dex("Lokhttp3/Second;"),
            "assets/flutter_assets/AssetManifest.bin" to ByteArray(128), "assets/flutter_assets/icons/logo.png" to ByteArray(8),
        )
        fun sources(term: String) = analyze(data, ApkTool.SDK_DETECT, "frameworks", "query" to term)
            .rows().map { it.value("source") }
        assertEquals(listOf("okhttp3.Second"), sources("second"))
        assertEquals(listOf("assets/flutter_assets/icons/logo.png"), sources("logo.png"))
        assertEquals(listOf("okhttp3.First"), sources("OkHttp"))
        assertEquals(listOf("assets/flutter_assets/AssetManifest.bin"), sources("Flutter"))
    }

    @Test fun preservesShortestPathFoundBeforeTheFrontierHitsItsLimit() {
        val code = List<Instruction>(1024) { i ->
            val target = ImmutableMethodReference(b, "call$i", emptyList(), "V")
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, target)
        } + ImmutableInstruction10x(Opcode.RETURN_VOID)
        val entry = ImmutableMethod(a, "start", emptyList(), "V", 9, emptySet(), emptySet(),
            ImmutableMethodImplementation(0, code, emptyList(), emptyList()))
        val cls = ImmutableClassDef(a, 1, "Ljava/lang/Object;", emptyList(), null, emptySet(), emptyList(), listOf(entry))
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), listOf(cls)))
        val bytes = apk("classes.dex" to store.data)
        val result = analyze(bytes, ApkTool.CALL_GRAPH, "path", "className" to "demo.A", "memberName" to "start",
            "descriptor" to "()V", "targetClassName" to "demo.B", "targetMemberName" to "call0", "targetDescriptor" to "()V")
        assertEquals("1", result.value("pathLength"))
        assertEquals("call0", result.rows().single().getValue("callee").jsonObject.value("memberName"))
        assertEquals("true", result.value("budgetReached"))
        assertEquals("false", result.value("complete"))
    }

    @Test fun reportsTruncationWhenTooManySubclassesMatch() {
        val classes = List(1025) { i ->
            ImmutableClassDef("Ldemo/Child$i;", 1, a, emptyList(), null, emptySet(), emptyList(), emptyList())
        }
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), classes))
        val data = apk("classes.dex" to store.data)
        val page = analyze(data, ApkTool.CLASS_TREE, "children", "className" to "demo.A")
        assertEquals(20, page.rows().size)
        assertEquals("20", page.value("nextOffset"))
        assertEquals("true", page.value("budgetReached"))
        assertEquals("false", page.value("complete"))
    }

    @Test fun longGeneratedMethodDescriptorsRoundTripThroughTheGraphQuery() {
        val type = "Ldemo/${"x".repeat(240)};"
        val args = List(10) { ImmutableMethodParameter(type, emptySet(), null) }
        val descriptor = "(${type.repeat(10)})V"
        val target = ImmutableMethod(a, "render", args, "V", 0x109, emptySet(), emptySet(), null)
        val cls = ImmutableClassDef(a, 1, "Ljava/lang/Object;", emptyList(), null, emptySet(), emptyList(), listOf(target))
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), listOf(cls)))
        val data = apk("classes.dex" to store.data)
        val row = analyze(data, ApkTool.FIND, "method", "query" to "render").rows().single()
        assertEquals(descriptor, row.value("descriptor"))
        val graph = analyze(data, ApkTool.CALL_GRAPH, "callers", "className" to "demo.A", "memberName" to "render",
            "descriptor" to row.getValue("descriptor"))
        assertEquals("true", graph.value("complete"))
        assertTrue(graph.rows().isEmpty())
    }

    @Test fun separatesSuperclassAndInterfaceEdgesIncludingInheritedImplementations() {
        val data = apk("classes.dex" to dex(a), "classes2.dex" to dex(b))
        fun tree(section: String, cls: String) = analyze(data, ApkTool.CLASS_TREE, section, "className" to cls).rows()
        assertEquals(listOf("demo.A", "java.lang.Object"), tree("parents", "demo.B").map { it.value("parent") })
        assertEquals("demo.B", tree("children", "demo.A").single().value("className"))
        assertEquals("demo.Task", tree("interfaces", "demo.B").single().value("parent"))
        assertEquals(listOf("demo.A", "demo.B"), tree("implementations", "demo.Task").map { it.value("className") })
    }

    @Test fun isolatesSourcesRebuildsCorruptionAndRejectsChangedContent() {
        val data = apk("classes.dex" to dex(a, "x".repeat(6000) + "继续读"))
        fun read(source: String) = analyze(data, ApkTool.STRINGS, "dex", "query" to "继续读", source = source)
        val original = read("one")
        assertTrue(original.rows().single().value("text").endsWith("继续读"))
        assertEquals("true", original.rows().single().value("truncated"))
        assertEquals("1", read("one").value("indexHits"))
        val cached = indices.single()
        RandomAccessFile(cached, "rw").use { it.writeInt(-1) }
        assertEquals(original, read("one"))
        assertEquals("0", read("two").value("indexHits"))
        assertEquals(2, indices.size)
        assertTrue(cached.setLastModified(1))
        assertEquals("0", read("one").value("indexHits"))
        assertThrows(ApkSourceChanged::class.java) {
            analyze(apk("classes.dex" to dex(b)), ApkTool.FIND, "class", "query" to "demo.A",
                "expectedSha256" to original.getValue("sha256"), source = "one")
        }
        assertTrue(cache.root.listFiles()!!.none { it.isFile })
    }

    @Test fun cancellationDoesNotPublishATemporaryIndexAndBadDexIsReported() {
        val data = apk("classes.dex" to dex(a), "classes2.dex" to ByteArray(112))
        assertThrows(CancellationException::class.java) {
            analyze(data, ApkTool.FIND, "class", "query" to "demo") {
                if (File(cache.root, "apk-index").listFiles().orEmpty().any { it.extension == "tmp" }) throw CancellationException()
            }
        }
        assertTrue(File(cache.root, "apk-index").listFiles()!!.isEmpty())
        val partial = analyze(data, ApkTool.FIND, "class", "query" to "demo")
        assertEquals("demo.A", partial.rows().single().value("className"))
        assertEquals("1", partial.value("skipped"))
        assertEquals("false", partial.value("complete"))
    }

    private fun library(): ByteArray {
        val elf = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN)
        elf.put(byteArrayOf(127, 69, 76, 70, 2, 1, 1))
        elf.putShort(18, 183).putInt(20, 1).putLong(40, 64).putShort(52, 64)
        elf.putShort(58, 64).putShort(60, 4).putShort(62, 1)
        val names = "\u0000.dynstr\u0000.dynsym\u0000.dynamic\u0000libc.so\u0000printf\u0000Java_demo_B_play_1file__I\u0000"
        elf.position(320)
        elf.put(names.toByteArray())
        fun section(id: Int, name: String, type: Int, offset: Long, size: Long, link: Int, stride: Long) {
            val start = 64 + id * 64
            elf.putInt(start, names.indexOf(name)).putInt(start + 4, type).putLong(start + 24, offset)
            elf.putLong(start + 32, size).putInt(start + 40, link).putLong(start + 56, stride)
        }
        section(1, ".dynstr", 3, 320, names.length.toLong(), 0, 0)
        section(2, ".dynsym", 11, 400, 72, 1, 24)
        section(3, ".dynamic", 6, 480, 32, 1, 16)
        elf.putInt(424, names.indexOf("printf")).put(428, 0x12)
        elf.putInt(448, names.indexOf("Java_")).put(452, 0x12).putShort(454, 2)
        elf.putLong(480, 1).putLong(488, names.indexOf("libc.so").toLong())
        return elf.array()
    }

    @Test fun readsLinkedElfTablesAndJniCandidatesWithoutLoadingTheLibrary() {
        val data = apk(entry to library(), "classes.dex" to dex(b))
        fun rows(section: String) = analyze(data, ApkTool.NATIVE, section, "entry" to entry).rows()
        assertEquals(entry, analyze(data, ApkTool.NATIVE, "libraries").rows().single().value("entry"))
        assertEquals("libc.so", rows("dependencies").single().value("needed"))
        assertEquals("printf", rows("imports").single().value("symbol"))
        assertEquals("Java_demo_B_play_1file__I", rows("exports").single().value("symbol"))
        assertEquals(".dynamic", rows("sections").last().value("name"))
        assertTrue(indices.isEmpty())
        val match = rows("jni").single()
        assertEquals("play_file", match.value("memberName"))
        assertEquals("demo.B", match.value("className"))
        assertEquals("(I)V", match.value("descriptor"))
    }

    @Test fun versionAuxiliariesCanFollowAllNeededLibraryHeaders() {
        val bytes = library()
        val elf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val header = 64 + 3 * 64
        elf.putInt(header + 4, 0x6ffffffe).putLong(header + 32, 64)
        val name = elf.getLong(488).toInt()
        elf.position(480)
        repeat(2) { elf.putShort(1).putShort(1).putInt(name).putInt(32).putInt(if (it == 0) 16 else 0) }
        repeat(2) { elf.putLong(0).putInt(name).putInt(0) }
        fun read() = analyze(apk(entry to bytes), ApkTool.NATIVE, "versions", "entry" to entry)
        val rows = read().rows()
        assertEquals(2, rows.size)
        assertEquals("libc.so", rows.first().value("version"))
        elf.putInt(488, -1)
        assertEquals("false", read().value("complete"))
    }

    @Test fun extractsSonameAndGnuBuildIdWithoutAssumingDebugSymbols() {
        val bytes = library()
        val elf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        elf.putLong(480, 14)
        val at = 64 + 2 * 64
        elf.putInt(at + 4, 7).putLong(at + 32, 20)
        elf.position(400)
        elf.putInt(4).putInt(4).putInt(3).put(byteArrayOf(71, 78, 85, 0, 12, 34, 56, 78))
        val row = analyze(apk(entry to bytes), ApkTool.NATIVE, "metadata", "entry" to entry).rows().single()
        assertEquals("0c22384e", row.value("buildId"))
        assertEquals("libc.so", row.value("soname"))
        assertEquals("false", row.value("hasSymbolTable"))
        assertEquals("false", row.value("hasDebugInfo"))
    }

    @Test fun failsClosedOnOutOfBoundsElfOffsetsAndMissingEntries() {
        val bytes = library()
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putLong(64 + 2 * 64 + 24, Long.MAX_VALUE)
        val data = apk(entry to bytes)
        val result = analyze(data, ApkTool.NATIVE, "imports", "entry" to entry)
        assertEquals("false", result.value("complete"))
        assertTrue(result.rows().isEmpty())
        assertThrows(ApkEntryMissing::class.java) {
            analyze(data, ApkTool.NATIVE, "sections", "entry" to "lib/x86/libdemo.so")
        }
    }
}
