package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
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
