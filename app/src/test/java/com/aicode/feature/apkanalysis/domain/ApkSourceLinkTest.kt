package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonArray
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

class ApkSourceLinkTest {
    @get:Rule val cache = TemporaryFolder()
    private val kotlinPath = "~/workspace/src/Screen.kt"
    private val javaPath = "~/workspace/src/Screen.java"
    private val source = """package demo
        |class Screen {
        |    // fun show(secret: Int) {}
        |    val label = "fun show(x: Int) = secret"
        |    fun show(value: String) = value
        |    fun show(value: Int) { println("secret") }
        |    fun other() { show(0) }
        |}
        |class Another { fun show(value: Int) {} }
    """.trimMargin()

    private fun link(
        files: Map<String, String> = mapOf(kotlinPath to source), owner: String = "demo.Screen", member: String? = "show",
        descriptor: String? = null, mapping: String? = null, checkpoint: () -> Unit = {},
    ): JsonObject {
        val dex = DexCodeFixture.dexCode(owner = "L${owner.replace('.', '/')};", targetName = "show",
            referencedName = "referenced", insns = intArrayOf(14)).bytes
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(8))
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(dex)
        }
        val request = requireNotNull(ApkQuery.parse(ApkTool.SOURCE_LINK, buildJsonObject {
            put("path", "~/workspace/demo.apk")
            put("className", owner)
            if (member != null) put("memberName", member)
            if (descriptor != null) put("descriptor", descriptor)
            if (mapping != null) put("mappingPath", "~/workspace/demo.map")
            put("sourcePaths", JsonArray(files.keys.map(::JsonPrimitive)))
        }))
        return request.inspect(cache.root, { output.toByteArray().inputStream() }, checkpoint,
            openSplit = { files.getValue(it).byteInputStream() }, openMapping = { requireNotNull(mapping).byteInputStream() }) { null }
    }

    private fun JsonObject.rows() = getValue("items").jsonArray.map { it.jsonObject }

    private fun compiledArgs(line: Int, column: Int? = null, file: String = kotlinPath) = buildJsonObject {
        put("path", "~/workspace/demo.apk")
        put("section", "compiled")
        put("sourcePaths", JsonArray(listOf(JsonPrimitive(file))))
        put("sourceLine", line)
        if (column != null) put("sourceColumn", column)
    }

    private fun compiled(
        line: Int, column: Int? = null, text: String = source, file: String = kotlinPath,
        owner: String = "Ldemo/Screen;", mapping: String? = null,
        bytes: ByteArray = TracingFixture.apk("classes.dex" to DexCodeFixture.dexCode(owner = owner, targetName = "show",
            referencedName = "referenced", insns = intArrayOf(14)).bytes),
    ): JsonObject {
        val args = compiledArgs(line, column, file).toMutableMap()
        if (mapping != null) args["mappingPath"] = JsonPrimitive("~/workspace/demo.map")
        val request = requireNotNull(ApkQuery.parse(ApkTool.SOURCE_LINK, args))
        return request.inspect(cache.root, { bytes.inputStream() }, {}, openSplit = { text.byteInputStream() },
            openMapping = { requireNotNull(mapping).byteInputStream() }) { null }
    }

    @Test fun compiledRequiresOneExplicitSourceAndOnlyOneBasedDeclarationCoordinates() {
        val tool = ApkTool.SOURCE_LINK
        val args = compiledArgs(6, 9)
        assertNotNull(ApkQuery.parse(tool, args))
        assertNotNull(ApkQuery.parse(tool, args - "sourceColumn"))
        for (key in listOf("sourcePaths", "sourceLine")) assertNull(ApkQuery.parse(tool, args - key))
        for (key in listOf("sourceLine", "sourceColumn")) {
            for (bad in listOf(JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive("6"), JsonPrimitive(1.5))) {
                assertNull(ApkQuery.parse(tool, args + (key to bad)))
            }
        }
        for (key in listOf("className", "memberName", "descriptor")) {
            assertNull(ApkQuery.parse(tool, args + (key to JsonPrimitive("demo.Screen"))))
        }
        val both = JsonArray(listOf(kotlinPath, javaPath).map(::JsonPrimitive))
        assertNull(ApkQuery.parse(tool, args + ("sourcePaths" to both)))
        assertNull(ApkQuery.parse(tool, args - "section" + ("className" to JsonPrimitive("demo.Screen"))))
    }

    @Test fun compiledUsesOnlyDeclarationNamesAndDefinedDexMethods() {
        val result = compiled(6, 9, text = "\uFEFF" + source.replace("\n", "\r\n"))
        val row = result.rows().single()
        assertFalse(result.toString().contains("secret"))
        assertEquals(JsonPrimitive(true), result["complete"])
        assertEquals(JsonPrimitive("demo.Screen"), row["className"])
        assertEquals(JsonPrimitive("show"), row["memberName"])
        assertEquals(JsonPrimitive("(I)V"), row["descriptor"])
        assertEquals(JsonPrimitive("classes.dex"), row["dex"])
        assertEquals(JsonPrimitive(0), row["methodIndex"])
        assertEquals(JsonPrimitive(6), row["line"])
        assertEquals(JsonPrimitive(9), row["column"])
        assertEquals(JsonPrimitive("original_name"), row["mappingEvidence"])
        assertEquals(JsonPrimitive("not_supplied"), row["mappingMatch"])
        assertEquals(JsonPrimitive(0), compiled(2).rows().single()["classDefIndex"])
        for (miss in listOf(compiled(3), compiled(4), compiled(5), compiled(7), compiled(9), compiled(6, 10),
            compiled(6, text = source.replace("show", "referenced")), compiled(6, text = source + "{"),
            compiled(3, text = "package demo\nclass Screen { fun outer() {\nfun show(n: Int) {} } }"))) {
            assertTrue(miss.rows().isEmpty())
            assertEquals(JsonPrimitive(false), miss["complete"])
        }
        val facade = compiled(2, text = "package demo\nfun show(n: Int) {}", owner = "Ldemo/ScreenKt;")
        assertEquals(JsonPrimitive("package_file_facade_and_function"), facade.rows().single()["evidence"])
    }

    @Test fun compiledPreservesOverloadsAndDuplicateDefinitionsAcrossDex() {
        val owner = "Ldemo/Screen;"
        val end = listOf(ImmutableInstruction10x(Opcode.RETURN_VOID))
        val dex = with(ValueTraceDex) { dex(cls(owner, method(owner, "show", 1, end, listOf("I")),
            method(owner, "show", 1, end, listOf("Ljava/lang/String;")))) }
        val bytes = TracingFixture.apk("classes.dex" to dex)
        val line = "  fun show(n: Int) {}; fun show(n: String) {}"
        val text = "package demo\nclass Screen {\n$line\n}"
        val both = compiled(3, text = text, bytes = bytes)
        assertEquals(setOf("(I)V", "(Ljava/lang/String;)V").map(::JsonPrimitive).toSet(), both.rows().map { it["descriptor"] }.toSet())
        assertTrue(both.rows().all { it["candidates"] == JsonPrimitive(2) })
        assertEquals(JsonPrimitive(true), both["ambiguousDefinitions"])
        assertEquals(JsonPrimitive(false), both["complete"])
        val chosen = compiled(3, line.lastIndexOf("show") + 1, text, bytes = bytes)
        assertEquals(JsonPrimitive("(Ljava/lang/String;)V"), chosen.rows().single()["descriptor"])
        assertEquals(JsonPrimitive(true), chosen["complete"])
        val duplicates = compiled(6, bytes = TracingFixture.apk("classes.dex" to dex, "classes2.dex" to dex))
        assertEquals(listOf("classes.dex", "classes2.dex").map(::JsonPrimitive), duplicates.rows().map { it["dex"] })
        assertEquals(JsonPrimitive(false), duplicates["complete"])
        val weak = compiled(3, text = "package demo\nclass Screen {\n fun <T> show(n: T) {} }", bytes = bytes)
        assertEquals(2, weak.rows().size)
        assertEquals(JsonPrimitive(false), weak["complete"])
    }

    @Test fun compiledChecksQualifiedAndBoxedParameterTypesAfterRetracing() {
        val owner = "La;"
        val end = listOf(ImmutableInstruction10x(Opcode.RETURN_VOID))
        val data = with(ValueTraceDex) { dex(cls(owner, method(owner, "x", 1, end, listOf("Lb;")),
            method(owner, "x", 1, end, listOf("Lc;")), method(owner, "x", 1, end, listOf("I")),
            method(owner, "x", 1, end, listOf("Ljava/lang/Integer;")))) }
        val bytes = TracingFixture.apk("classes.dex" to data)
        val map = """demo.Screen -> a:
            |    void show(first.Payload) -> x
            |    void show(second.Payload) -> x
            |    void show(java.lang.Integer) -> x
            |    void show(int) -> x
            |first.Payload -> b:
            |second.Payload -> c:
        """.trimMargin()
        fun lookup(type: String) = compiled(6, text = source.replace("value: Int", "value: $type"), mapping = map, bytes = bytes)
        assertEquals(JsonPrimitive("(Lb;)V"), lookup("first.Payload").rows().single()["descriptor"])
        assertEquals(2, lookup("Payload").rows().size)
        assertEquals(JsonPrimitive("(Ljava/lang/Integer;)V"), lookup("Int?").rows().single()["descriptor"])
        assertEquals(JsonPrimitive("(I)V"), lookup("Int").rows().single()["descriptor"])
    }

    @Test fun compiledChecksOriginalAndResidualSignaturesForNestedJavaMethods() {
        val java = "package demo;\nclass Main {\n  class Panel {\n    public void render(int n) {}\n  }\n}"
        val mapping = """demo.Main${'$'}Panel -> a:
            |    3:6:void render(int):4:4 -> show
            |    void secret_other(java.lang.String) -> show
        """.trimMargin()
        fun lookup(map: String, text: String = java, line: Int = 4) =
            compiled(line, text = text, file = javaPath, owner = "La;", mapping = map)
        val result = lookup(mapping)
        assertFalse(result.toString().contains("secret"))
        val method = result.rows().single()
        assertEquals(JsonPrimitive("a"), method["className"])
        assertEquals(JsonPrimitive("show"), method["memberName"])
        assertEquals(JsonPrimitive("demo.Main\$Panel"), method["sourceClass"])
        assertEquals(JsonPrimitive("render"), method["sourceMember"])
        assertEquals(JsonPrimitive("r8_method_signature"), method["mappingEvidence"])
        assertEquals(JsonPrimitive("user_supplied_unverified"), method["mappingMatch"])
        assertEquals(JsonPrimitive(false), result["complete"])
        assertEquals(JsonPrimitive("a"), lookup(mapping, line = 3).rows().single()["className"])
        assertTrue(lookup(mapping.replace("void render", "int render")).rows().isEmpty())
        assertTrue(lookup(mapping.replace("render(int)", "render(java.lang.String)")).rows().isEmpty())
        assertTrue(lookup(mapping.replace("-> show", "-> referenced")).rows().isEmpty())
        val residual = """demo.Main${'$'}Panel -> a:
            |    void render(int,java.lang.String) -> show
            |      # {"id":"com.android.tools.r8.residualsignature","signature":"(I)V"}
        """.trimMargin()
        val extra = java.replace("int n", "int n, String s")
        val rewritten = lookup(residual, extra).rows().single()
        assertEquals(JsonPrimitive("(I)V"), rewritten["descriptor"])
        assertEquals(JsonPrimitive("r8_residual_signature"), rewritten["mappingEvidence"])
        assertTrue(lookup(residual.replace("(I)V", "()V"), extra).rows().isEmpty())
        assertTrue(lookup(residual).rows().isEmpty())
    }

    @Test fun compiledUsesTheBuildMarkerAndIgnoresUnrelatedSpecialMembers() {
        val map = """# pg_map_id: selected
            |demo.Screen -> a:
            |    void <clinit>() -> <clinit>
            |    void <init>() -> <init>
            |    void secret_other(int) -> <other>
            |    void show(int) -> x
        """.trimMargin()
        val marker = """~~R8{"pg-map-id":"selected"}"""
        val dex = DexCodeFixture.dexCode(owner = "La;", targetName = "x", insns = intArrayOf(14), extraStrings = listOf(marker)).bytes
        val bytes = TracingFixture.apk("classes.dex" to dex)
        val result = compiled(6, mapping = map, bytes = bytes)
        assertEquals(JsonPrimitive("id_match"), result.rows().single()["mappingMatch"])
        assertEquals(JsonPrimitive(true), result["complete"])
        assertTrue(result.getValue("gaps").jsonArray.isEmpty())
        assertFalse(result.toString().contains("secret"))
        val mismatch = compiled(6, mapping = map.replace("selected", "other"), bytes = bytes)
        assertTrue(mismatch.rows().isEmpty())
        assertEquals(JsonPrimitive("id_mismatch"), mismatch["mappingMatch"])
        assertEquals(JsonPrimitive(false), mismatch["complete"])
    }

    @Test fun compiledMarksInlineGroupsAndNeverReturnsUnrelatedOwners() {
        val map = """demo.Screen -> a:
            |    1:3:void show(int):6:6 -> show
            |    1:3:void secret_caller(int):8 -> show
        """.trimMargin()
        val result = compiled(6, owner = "La;", mapping = map)
        val row = result.rows().single()
        assertEquals(JsonPrimitive("declared_owner_only"), row["mappingScope"])
        assertEquals(JsonPrimitive("r8_inline_group"), row["mappingEvidence"])
        assertEquals(JsonPrimitive(true), row["ambiguousOrInlined"])
        assertEquals(JsonPrimitive(false), result["complete"])
        assertFalse(result.toString().contains("secret"))
        val unrelated = map.replace("void show", "void demo.Other.show")
        assertTrue(compiled(6, owner = "La;", mapping = unrelated).rows().isEmpty())
    }

    @Test fun linksOnlyDexDefinitionsInTheDeclaredPackageAndOwnerWithoutSourceEcho() {
        val files = mapOf(kotlinPath to source, javaPath to "package other; class Screen { void show(int value) {} }")
        val result = link(files, descriptor = "(I)V")
        assertFalse(result.toString().contains("secret"))
        val row = result.rows().single()
        assertEquals(JsonPrimitive(kotlinPath), row["sourcePath"])
        assertEquals(JsonPrimitive(6), row["line"])
        assertEquals(JsonPrimitive(0), row["methodIndex"])
        assertEquals(JsonPrimitive("(I)V"), row["descriptor"])
        assertEquals(JsonPrimitive("function"), row["kind"])
        assertEquals(JsonPrimitive("package_owner_method_and_parameter_types"), row["evidence"])
        val type = link(files, member = null).rows().single()
        assertEquals(JsonPrimitive(2), type["line"])
        assertEquals(JsonNull, type["methodIndex"])
        assertTrue(link(files, descriptor = "()V").rows().isEmpty())
        assertTrue(link(mapOf(kotlinPath to source.replace("show", "referenced")), member = "referenced").rows().isEmpty())
    }

    @Test fun retracesObfuscatedNamesBeforeMatchingJavaMethodsAndNestedClasses() {
        val mapping = """# pg_map_id: secret_id
            |demo.Main${'$'}Panel -> a:
            |    3:6:void render(int):81:84 -> show
            |    void secret_other() -> show
        """.trimMargin()
        val files = mapOf(javaPath to "package demo;\nclass Main {\n  class Panel {\n    public void render(int n) {}\n  }\n}")
        val result = link(files, owner = "a", mapping = mapping)
        assertFalse(result.toString().contains("secret"))
        val method = result.rows().single()
        assertEquals(JsonPrimitive("user_supplied_unverified"), method["mappingMatch"])
        assertEquals(JsonPrimitive("demo.Main\$Panel"), method["sourceClass"])
        assertEquals(JsonPrimitive("render"), method["sourceMember"])
        assertEquals(JsonPrimitive(4), method["line"])
        assertEquals(JsonPrimitive(3), link(files, owner = "a", member = null, mapping = mapping).rows().single()["line"])
        assertTrue(link(files, owner = "a").rows().isEmpty())
    }

    @Test fun marksAmbiguousSourcesAndRecognizesKotlinFileFacades() {
        val duplicate = link(mapOf(kotlinPath to source, "~/workspace/other/Screen.kt" to source))
        assertEquals(2, duplicate.rows().size)
        assertEquals(JsonPrimitive(false), duplicate["complete"])
        val top = link(mapOf(kotlinPath to "package demo\nfun show(x: Int) = x"), owner = "demo.ScreenKt")
        assertEquals(JsonPrimitive(2), top.rows().single()["line"])
        assertEquals(JsonPrimitive("package_file_facade_and_function"), top.rows().single()["evidence"])
        val partial = link(mapOf(kotlinPath to "package demo\nclass Screen { fun show(n: Int) {"))
        assertTrue(partial.rows().isEmpty())
        assertEquals(JsonPrimitive(false), partial["complete"])
    }

    @Test fun matchesOnlySuspendDeclarationsToAnImplicitContinuation() {
        val owner = "Ldemo/Screen;"
        val result = "Ljava/lang/Object;"
        val continuation = "Lkotlin/coroutines/Continuation;"
        val data = with(ValueTraceDex) {
            dex(cls(owner,
                method(owner, "show", 4, listOf(ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                    ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)), listOf("I", continuation), result, static = false),
                method(owner, "show", 3, listOf(ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                    ImmutableInstruction11x(Opcode.RETURN, 0)), listOf("Ljava/lang/String;"), "I", static = false),
            ))
        }
        val bytes = TracingFixture.apk("classes.dex" to data)
        val contents = """package demo
            |class Screen {
            |    suspend override fun show(code: Int): String? = null
            |    fun show(code: String): Int = 0
            |    fun show(code: Int): Any = 0
            |    suspend fun show(code: String): Int = 0
            |}
        """.trimMargin()
        val request = requireNotNull(ApkQuery.parse(ApkTool.SOURCE_LINK, buildJsonObject {
            put("path", "~/workspace/demo.apk")
            put("className", "demo.Screen")
            put("memberName", "show")
            put("sourcePaths", JsonArray(listOf(JsonPrimitive(kotlinPath))))
        }))
        val rows = request.inspect(cache.root, { bytes.inputStream() }, {}, openSplit = { contents.byteInputStream() }) { null }.rows()
        assertEquals(listOf(3, 4).map(::JsonPrimitive), rows.map { it["line"] })
        assertEquals(JsonPrimitive("kotlin_suspend_continuation_abi"), rows.first()["evidence"])
        assertEquals(JsonPrimitive("(I$continuation)$result"), rows.first()["descriptor"])
        assertEquals(JsonPrimitive("(Ljava/lang/String;)I"), rows.last()["descriptor"])
        val compiledSuspend = compiled(3, text = contents, bytes = bytes).rows().single()
        assertEquals(JsonPrimitive("kotlin_suspend_continuation_abi"), compiledSuspend["evidence"])
        assertEquals(JsonPrimitive("(I$continuation)$result"), compiledSuspend["descriptor"])
        assertEquals(JsonPrimitive("(Ljava/lang/String;)I"), compiled(4, text = contents, bytes = bytes).rows().single()["descriptor"])
        for (line in 5..6) assertTrue(compiled(line, text = contents, bytes = bytes).rows().isEmpty())
    }

    @Test fun propagatesCancellationAndReleasesSnapshots() {
        val stop = CancellationException("stop")
        val actual = assertThrows(CancellationException::class.java) {
            link(checkpoint = { if (cache.root.resolve("apk-index").isDirectory) throw stop })
        }
        assertSame(stop, actual)
        assertTrue(cache.root.listFiles()!!.none { it.isFile })
    }
}
