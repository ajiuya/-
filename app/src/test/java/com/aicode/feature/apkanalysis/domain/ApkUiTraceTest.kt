package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction31i
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.aicode.feature.apkanalysis.domain.TracingFixture.Node
import com.aicode.feature.apkanalysis.domain.TracingFixture.Variant
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.chunk
import com.aicode.feature.apkanalysis.domain.TracingFixture.dex
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.pool
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import com.aicode.feature.apkanalysis.domain.TracingFixture.xml
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal object TracingFixture {
    data class Node(val name: String, val attrs: Map<String, Any> = emptyMap(), val children: List<Node> = emptyList())

    fun chunk(type: Int, header: Int, size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(type.toShort()); putShort(header.toShort()); putInt(size); fill()
        }.array()

    fun pool(strings: List<String>): ByteArray {
        val offset = 28 + strings.size * 4
        val values = ByteArrayOutputStream()
        val indices = strings.map { name ->
            val start = values.size()
            val bytes = name.toByteArray()
            require(bytes.size < 128)
            values.write(name.length); values.write(bytes.size); values.write(bytes); values.write(0)
            start
        }
        while (values.size() % 4 != 0) values.write(0)
        return chunk(1, 28, offset + values.size()) {
            putInt(strings.size); putInt(0); putInt(0x100); putInt(offset); putInt(0)
            indices.forEach { putInt(it) }; put(values.toByteArray())
        }
    }

    class Variant(
        vararg val values: Any?, val orientation: Int = 0, val night: Int = 0,
        val language: String = "", val region: String = "", val script: String = "",
    )

    fun resources(type: String, names: List<String>, vararg variants: Variant): ByteArray {
        val types = pool(listOf(type))
        val strings = linkedMapOf<String, Int>()
        val count = names.size
        val children = ByteArrayOutputStream().apply {
            write(types); write(pool(names))
            write(chunk(0x202, 16, 16 + count * 4) { putInt(1); putInt(count) })
            for (variant in variants) {
                val values = variant.values
                require(values.size <= count)
                val header = 20 + 64
                val start = header + count * 4
                write(chunk(0x201, header, start + 16 * values.count { it != null }) {
                    putInt(1); putInt(count); putInt(start); putInt(64)
                    position(28); put(variant.language.toByteArray())
                    position(30); put(variant.region.toByteArray())
                    put(32, variant.orientation.toByte()); put(49, variant.night.toByte())
                    position(56); put(variant.script.toByteArray())
                    position(header)
                    var offset = 0
                    repeat(count) { index ->
                        if (values.getOrNull(index) == null) putInt(-1) else { putInt(offset); offset += 16 }
                    }
                    for ((key, value) in values.withIndex()) {
                        if (value == null) continue
                        putShort(8); putShort(0); putInt(key); putShort(8); put(0)
                        if (value is Int) put(1).putInt(value)
                        else put(3).putInt(strings.getOrPut(value as String) { strings.size })
                    }
                })
            }
        }.toByteArray()
        val pkg = chunk(0x200, 288, 288 + children.size) {
            putInt(0x7f); "sample".forEach { putChar(it) }; putInt(268, 288); putInt(276, 288 + types.size)
            position(288); put(children)
        }
        val global = pool(strings.keys.toList())
        return chunk(2, 12, 12 + global.size + pkg.size) { putInt(1); put(global); put(pkg) }
    }

    fun xml(root: Node): ByteArray {
        val body = ByteArrayOutputStream()
        val strings = linkedMapOf<String, Int>()
        fun index(value: String) = strings.getOrPut(value) { strings.size }
        fun element(node: Node) {
            body.write(chunk(0x102, 16, 36 + node.attrs.size * 20) {
                putInt(1); putInt(-1); putInt(-1); putInt(index(node.name))
                putShort(20); putShort(20); putShort(node.attrs.size.toShort()); position(36)
                for ((key, value) in node.attrs) {
                    putInt(if (key == "package") -1 else index("http://schemas.android.com/apk/res/android"))
                    putInt(index(key)); putInt(-1); putShort(8); put(0)
                    if (value is Int) put(1).putInt(value) else put(3).putInt(index(value as String))
                }
            })
            node.children.forEach(::element)
            body.write(chunk(0x103, 16, 24) { putInt(1); putInt(-1); putInt(-1); putInt(index(node.name)) })
        }
        element(root)
        val pool = pool(strings.keys.toList())
        return chunk(3, 8, 8 + pool.size + body.size()) { put(pool); put(body.toByteArray()) }
    }

    fun dex(instructions: List<Instruction>, click: Boolean = false): ByteArray {
        val owner = "Lsample/Home;"
        val end = ImmutableInstruction10x(Opcode.RETURN_VOID)
        val methods = mutableListOf(ImmutableMethod(owner, "bind", emptyList(), "V", 1, emptySet(), emptySet(),
            ImmutableMethodImplementation(6, instructions + end, emptyList(), emptyList())))
        if (click) for (type in listOf("Landroid/view/View;", "I")) {
            methods.add(ImmutableMethod(owner, "send", listOf(ImmutableMethodParameter(type, emptySet(), null)), "V",
                1, emptySet(), emptySet(), ImmutableMethodImplementation(2, listOf(end), emptyList(), emptyList())))
        }
        val cls = ImmutableClassDef(owner, 1, "Landroid/app/Activity;", emptyList(), null, emptySet(), emptyList(), methods)
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), listOf(cls)))
        return store.data
    }

    fun apk(vararg files: Pair<String, ByteArray>, manifest: ByteArray = BinaryXmlFixture.encodedManifest()): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, data) in listOf("AndroidManifest.xml" to manifest) + files) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(data)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    fun inspect(cache: File, tool: ApkTool, bytes: ByteArray, vararg args: Pair<String, Any>): JsonObject {
        val parameters = args.associate { (key, value) -> key to when (value) {
            is JsonElement -> value
            is Int -> JsonPrimitive(value)
            else -> JsonPrimitive(value as String)
        } } + ("path" to JsonPrimitive("~/workspace/sample.apk"))
        return requireNotNull(ApkQuery.parse(tool, parameters)).inspect(cache, { bytes.inputStream() }, {}) {
            fail("No signature access"); null
        }
    }

    fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content
    fun JsonObject.rows() = getValue("items").jsonArray.map { it.jsonObject }
}

class ApkUiTraceTest {
    @get:Rule val cache = TemporaryFolder()
    private val entry = "res/a.xml"
    private val viewId = 0x7f030000
    private val layout = xml(Node("FrameLayout", children = listOf(
        Node("Button", mapOf("text" to 0x7f010001, "id" to viewId, "onClick" to "send")),
        Node("Button", mapOf("text" to "Cancel", "onClick" to "cancel")),
    )))

    private fun table(): ByteArray {
        val strings = pool(listOf("Send", "发送", entry))
        val types = pool(listOf("string", "layout", "id"))
        val keys = pool(listOf("label", "title_alias", "main", "send_button"))
        fun spec(type: Int, count: Int) = chunk(0x202, 16, 16 + count * 4) {
            putInt(type); putInt(count)
        }
        fun type(id: Int, key: Int, value: Int, translated: Boolean = false): ByteArray {
            val alias = id == 1 && !translated
            val count = if (alias) 2 else 1
            val start = 32 + count * 4
            return chunk(0x201, 32, start + 16 * count) {
                putInt(id); putInt(count); putInt(start); putInt(12); putInt(0)
                putInt(if (translated) 0x687a else 0)
                putInt(0); if (alias) putInt(16)
                putShort(8); putShort(0); putInt(key); putShort(8); put(0); put(if (id == 3) 0x12.toByte() else 3.toByte()); putInt(value)
                if (alias) {
                    putShort(8); putShort(0); putInt(1); putShort(8); put(0); put(1); putInt(0x7f010000)
                }
            }
        }
        val children = types + keys + spec(1, 2) + spec(2, 1) + spec(3, 1) + type(1, 0, 0) +
            type(1, 0, 1, true) + type(2, 2, 2) + type(3, 3, 0)
        val pkg = chunk(0x200, 288, 288 + children.size) {
            putInt(0x7f); "sample".forEach { putChar(it) }; putInt(268, 288); putInt(276, 288 + types.size)
            position(288); put(children)
        }
        return chunk(2, 12, 12 + strings.size + pkg.size) { putInt(1); put(strings); put(pkg) }
    }

    private fun code() = dex(listOf(
        ImmutableInstruction31i(Opcode.CONST, 0, viewId),
        ImmutableInstruction21c(Opcode.SGET, 1, ImmutableFieldReference("Lsample/R\$id;", "send_button", "I")),
        ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 3, 0, 0, 0, ImmutableMethodReference("Landroid/view/View;",
            "setOnClickListener", listOf("Landroid/view/View\$OnClickListener;"), "V")),
        ImmutableInstruction21c(Opcode.CONST_STRING, 4, ImmutableStringReference("Compose label")),
        ImmutableInstruction35c(Opcode.INVOKE_STATIC, 1, 4, 0, 0, 0, 0, ImmutableMethodReference("Landroidx/compose/material3/TextKt;",
            "Text-x", listOf("Ljava/lang/String;"), "V")),
    ), click = true)

    private fun trace(bytes: ByteArray, vararg args: Pair<String, Any>) = inspect(cache.root, ApkTool.UI_TRACE, bytes, *args)

    @Test fun joinsTranslatedStringsAliasesObfuscatedLayoutPathsAndStaticClickEvidence() {
        val bytes = apk("resources.arsc" to table(), entry to layout, "classes.dex" to code())
        val result = trace(bytes, "query" to "发送")
        val items = result.rows().associateBy { it.value("kind") }
        assertEquals("zh", items.getValue("resource").value("locale"))
        assertEquals("0x7f010000", items.getValue("resource_alias").value("targetId"))
        val node = items.getValue("layout")
        assertEquals(entry, node.value("entry"))
        assertEquals("0x7f020000", node.value("layoutId"))
        assertEquals(viewId.resourceHex(), node.value("viewId"))
        assertEquals("send", node.value("onClick"))
        assertEquals("(Landroid/view/View;)V", items.getValue("xml_handler_candidate").value("descriptor"))
        assertEquals(1, result.rows().count { it.value("kind") == "xml_handler_candidate" })
        assertEquals("numeric_equality_only", items.getValue("integer_candidate").value("evidence"))
        assertEquals("send_button", items.getValue("resource_field").value("fieldName"))
        val listener = items.getValue("listener_candidate")
        assertEquals("invoke_in_same_method_only", listener.value("evidence"))
        assertEquals("classes.dex", listener.value("dex"))
        assertEquals(items.getValue("integer_candidate").value("methodIndex"), listener.value("methodIndex"))
        assertEquals("true", result.value("complete"))
        val translated = trace(bytes, "section" to "xml", "query" to "@string/label")
        assertEquals(listOf("Send", "发送"), translated.rows().filter { it.value("kind") == "resource" }.map { it.value("text") })
        assertEquals("0", translated.value("dexScanned"))
        val selected = trace(bytes, "section" to "dex", "resourceId" to viewId.resourceHex())
        assertTrue(selected.rows().all { "methodIndex" in it })
        assertEquals(1, selected.rows().count { it.value("kind") == "listener_candidate" })
    }

    @Test fun tracesLayoutAliasByNameAndIdToControlsAndCodeWithoutFollowingSiblingAliases() {
        val main = 0x7f010000
        val alias = main + 1
        val table = TracingFixture.resources("layout", listOf("main", "entry", "sibling", "nested", "other"),
            Variant(entry, main, main, alias, "res/other.xml"), Variant(null, null, null, main + 4, orientation = 2))
        val button = Node("Button", mapOf("id" to viewId, "onClick" to "send"))
        val bytes = apk("resources.arsc" to table, entry to xml(Node("merge", children = listOf(button))),
            "res/other.xml" to xml(Node("include", mapOf("layout" to main + 2))), "classes.dex" to code())
        for (term in listOf("query" to "layout/entry", "resourceId" to alias.resourceHex())) {
            val result = trace(bytes, term)
            val rows = result.rows()
            val control = rows.single { it["element"] == JsonPrimitive("Button") }
            assertEquals(entry, control.value("entry"))
            assertEquals(main.resourceHex(), control.value("layoutId"))
            assertEquals(viewId.resourceHex(), control.value("viewId"))
            assertEquals("send", rows.single { it.value("kind") == "xml_handler_candidate" }.value("memberName"))
            assertEquals(viewId.resourceHex(), rows.single { it.value("kind") == "integer_candidate" }.value("resourceId"))
            assertTrue(rows.any { it.value("kind") == "listener_candidate" })
            assertTrue(rows.any { it.value("kind") == "resource_alias" && it.value("targetId") == alias.resourceHex() })
            assertFalse(rows.any { it["name"] == JsonPrimitive("sample:layout/sibling") })
            assertFalse(rows.any { it["entry"] == JsonPrimitive("res/other.xml") })
            assertEquals("true", result.value("complete"))
        }
    }

    @Test fun tracesMultiHopLayoutTargetsAndStopsAtCyclesInBothDirections() {
        val main = 0x7f010000
        val table = TracingFixture.resources("layout", listOf("main", "entry", "bridge", "loop"),
            Variant(entry, main + 2, main, main + 3), Variant(null, null, main + 1, orientation = 2))
        val bytes = apk("resources.arsc" to table, entry to xml(Node("TextView")))
        val forward = trace(bytes, "section" to "xml", "query" to "R.layout.entry").rows()
        assertEquals(entry, forward.single { it.value("kind") == "layout" }.value("entry"))
        assertEquals(2, forward.count { it.value("kind") == "resource_alias" })
        val reverse = trace(bytes, "section" to "xml", "query" to "@layout/main").rows()
        assertEquals(2, reverse.count { it.value("kind") == "resource_alias" })
        val self = trace(bytes, "section" to "xml", "query" to "layout/loop").rows()
        assertEquals("resource", self.single().value("kind"))
    }

    @Test fun matchesLiteralTextAndComposeCallsWithoutTreatingAnEmptyQueryAsAWildcard() {
        val bytes = apk("res/layout-land/main.xml" to layout, "classes.dex" to code())
        assertEquals("Cancel", trace(bytes, "section" to "xml", "query" to "cancel").rows().single().value("text"))
        val compose = trace(bytes, "section" to "dex", "query" to "compose label").rows()
        assertEquals("Text-x", compose.single { it.value("kind") == "compose_candidate" }.value("calleeName"))
        assertEquals("dex_literal", compose.first().value("evidence"))
        val missing = trace(bytes, "resourceId" to "0x7f010099")
        assertTrue(missing.rows().isEmpty())
        assertEquals("false", missing.value("complete"))
    }

    @Test fun pagesAndRebuildsLayoutLinksForResumedDexWithoutRepeatingXml() {
        val bytes = apk("resources.arsc" to table(), entry to layout, "classes.dex" to code(), "classes2.dex" to code())
        val first = trace(bytes, "query" to "发送", "limit" to 1)
        val hash = first.getValue("sha256")
        assertEquals("resource", first.rows().single().value("kind"))
        val next = trace(bytes, "query" to "发送", "expectedSha256" to hash, "offset" to first.getValue("nextOffset"))
        assertEquals("resource_alias", next.rows().first().value("kind"))
        val resumed = trace(bytes, "query" to "发送", "expectedSha256" to hash, "startDex" to 1)
        assertTrue(resumed.rows().all { it.value("dex") == "classes2.dex" })
        assertTrue(resumed.rows().any { it.value("kind") == "xml_handler_candidate" })
        assertTrue(resumed.rows().any { it.value("kind") == "integer_candidate" })
    }

    @Test fun reportsMissingXmlCoverageAndPropagatesCancellation() {
        val bytes = apk("res/layout/bad.xml" to ByteArray(3), "res/layout/large.xml" to ByteArray(XML_ENTRY_LIMIT.toInt() + 1))
        val result = trace(bytes, "section" to "xml", "query" to "label")
        assertEquals("2", result.value("skipped"))
        assertEquals("true", result.value("budgetReached"))
        assertEquals("false", result.value("complete"))
        val query = ApkQuery.parse(ApkTool.UI_TRACE, mapOf("path" to JsonPrimitive("~/workspace/app.apk"), "query" to JsonPrimitive("test")))!!
        assertThrows(CancellationException::class.java) {
            AnalysisPage(query).uiTrace(cache.root, ApkArchive(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()), emptyList()) {
                throw CancellationException()
            }
        }
    }
}
