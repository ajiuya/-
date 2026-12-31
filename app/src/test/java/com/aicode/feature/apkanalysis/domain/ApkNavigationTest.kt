package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction12x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction31i
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.aicode.feature.apkanalysis.domain.TracingFixture.Node
import com.aicode.feature.apkanalysis.domain.TracingFixture.Variant
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.chunk
import com.aicode.feature.apkanalysis.domain.TracingFixture.dex
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.pool
import com.aicode.feature.apkanalysis.domain.TracingFixture.resources
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import com.aicode.feature.apkanalysis.domain.TracingFixture.xml
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkNavigationTest {
    @get:Rule val cache = TemporaryFolder()
    private val graphId = 0x7f010000
    private val home = 0x7f010001
    private val detail = 0x7f010002
    private val open = 0x7f010003
    private val path = "res/navigation/main.xml"
    private val controller = "Landroidx/navigation/NavController;"
    private val string = "Ljava/lang/String;"
    private val xmlGraph = Node("navigation", mapOf("id" to graphId, "startDestination" to home), listOf(
        Node("fragment", mapOf("id" to home, "name" to ".Home"), listOf(
            Node("action", mapOf("id" to open, "destination" to detail, "popUpTo" to home)))),
        Node("fragment", mapOf("id" to detail, "name" to "sample.Detail", "route" to "item/{id}"), listOf(
            Node("argument", mapOf("name" to "id", "defaultValue" to "private-default")),
            Node("deepLink", mapOf("uri" to "sample://private-domain/private-link")),
        )),
    ))
    private val manifest = xml(Node("manifest", mapOf("package" to "sample"), listOf(Node("application"))))

    private fun navigationXml(root: Node): ByteArray {
        val body = ByteArrayOutputStream()
        val strings = linkedMapOf<String, Int>()
        fun index(s: String) = strings.getOrPut(s) { strings.size }
        fun write(node: Node) {
            body.write(chunk(0x102, 16, 36 + 20 * node.attrs.size) {
                putInt(1); putInt(-1); putInt(-1); putInt(index(node.name))
                putShort(20); putShort(20); putShort(node.attrs.size.toShort()); position(36)
                for ((key, value) in node.attrs) {
                    val namespace = if (key == "id" || key == "name" || key == "defaultValue") "android" else "auto"
                    putInt(index(if (namespace == "auto") "http://schemas.android.com/apk/res-auto" else "http://schemas.android.com/apk/res/android"))
                    putInt(index(key)); putInt(-1); putShort(8); put(0)
                    if (value is Int) put(1).putInt(value) else put(3).putInt(index(value as String))
                }
            })
            node.children.forEach(::write)
            body.write(chunk(0x103, 16, 24) { putInt(1); putInt(-1); putInt(-1); putInt(index(node.name)) })
        }
        write(root)
        val pool = pool(strings.keys.toList())
        return chunk(3, 8, 8 + pool.size + body.size()) { put(pool); put(body.toByteArray()) }
    }

    private fun navigate(type: String, reg: Int = 1, owner: String = controller) = ImmutableInstruction35c(
        Opcode.INVOKE_VIRTUAL, 2, 5, reg, 0, 0, 0, ImmutableMethodReference(owner, "navigate", listOf(type), "V"))
    private fun text(value: String, reg: Int = 1) = ImmutableInstruction21c(Opcode.CONST_STRING, reg, ImmutableStringReference(value))
    private fun sample(code: List<Instruction>) = apk(path to navigationXml(xmlGraph), "classes.dex" to dex(code),
        "resources.arsc" to resources("id", listOf("main", "home", "detail", "open_detail"), Variant("a", "b", "c", "d")), manifest = manifest)
    private fun read(data: ByteArray, vararg args: Pair<String, Any>) = inspect(cache.root, ApkTool.NAVIGATION, data, *args)

    @Test fun joinsTypedActionAndResourceFieldWithDeclaredDestinationAndParent() {
        val bytes = sample(listOf(
            ImmutableInstruction31i(Opcode.CONST, 1, open), ImmutableInstruction12x(Opcode.MOVE, 2, 1), navigate("I", 2),
            ImmutableInstruction21c(Opcode.SGET, 1, ImmutableFieldReference("Lsample/R\$id;", "detail", "I")), navigate("I"),
        ))
        val result = read(bytes)
        assertEquals(result.toString(), "true", result.value("complete"))
        assertFalse(result.toString().contains("private-"))
        val rows = result.rows()
        assertEquals("sample.Home", rows.first().value("targetClassName"))
        val action = rows.single { it.value("kind") == "action" }
        assertEquals(home.resourceHex(), action.value("sourceId"))
        assertEquals(home.resourceHex(), action.value("popUpToId"))
        assertEquals("sample.Detail", action.value("targetClassName"))
        val calls = rows.filter { it.value("kind") == "navigation_call" }
        assertEquals(2, calls.size)
        assertEquals("unique_resource_constant_argument", calls[0].value("evidence"))
        assertEquals(action.value("index"), calls[0].value("targetIndex"))
        assertEquals("sample.Detail", calls[0].value("destinationClass"))
        assertEquals("2", calls[0].value("argumentRegister"))
        assertEquals("0", calls[0].value("originAddress"))
        assertEquals("unique_resource_field_argument", calls[1].value("evidence"))
        assertEquals("sample.Detail", calls[1].value("targetClassName"))
        assertEquals(calls, read(bytes, "section" to "code", "query" to "Detail").rows())
        val xml = read(bytes, "section" to "xml")
        assertEquals("0", xml.value("dexScanned"))
        assertEquals(rows.dropLast(2), xml.rows())
    }

    @Test fun associatesExactAndPathTemplateRoutesWithoutReturningAnyValues() {
        val declaration = ImmutableMethodReference("Landroidx/navigation/compose/NavGraphBuilderKt;", "composable", listOf(
            "Landroidx/navigation/NavGraphBuilder;", string, "Ljava/util/List;", "Ljava/util/List;", "Lkotlin/jvm/functions/Function3;"), "V")
        val bytes = sample(listOf(
            text("private-screen"), ImmutableInstruction3rc(Opcode.INVOKE_STATIC_RANGE, 0, 5, declaration),
            text("private-screen"), ImmutableInstruction12x(Opcode.MOVE_OBJECT, 3, 1), navigate(string, 3),
            text("item/private-id"), navigate(string), text("item?token=private-query"), navigate(string),
            text("unused-literal"), navigate(string, owner = "Lsample/Fake;"),
        ))
        val result = read(bytes, "section" to "code")
        assertFalse(result.toString().contains("private-") || result.toString().contains("unused-literal"))
        val rows = result.rows()
        assertEquals(4, rows.size)
        assertEquals("route_declaration", rows[0].value("kind"))
        assertEquals(rows[0].value("routeId"), rows[1].value("routeId"))
        assertEquals(rows[0].value("address"), rows[1].value("declarationAddress"))
        assertEquals("path_template_candidate", rows[2].value("match"))
        assertEquals("sample.Detail", rows[2].value("targetClassName"))
        assertEquals("0", rows[3].value("xmlCandidates"))
        assertTrue(read(bytes, "query" to "private-query").rows().isEmpty())
        val page = read(bytes, "section" to "code", "limit" to 2)
        val more = read(bytes, "section" to "code", "offset" to page.getValue("nextOffset"),
            "expectedSetSha256" to page.getValue("setSha256"), "expectedSha256" to page.getValue("sha256"))
        assertEquals(rows, page.rows() + more.rows())
    }

    @Test fun neverPicksAnArbitraryTemplateWhenMoreThanOneGraphMatches() {
        val another = Node("fragment", mapOf("id" to 0x7f010004, "name" to "sample.Other", "route" to "item/{other}"))
        val bytes = apk(path to navigationXml(xmlGraph.copy(children = xmlGraph.children + another)),
            "classes.dex" to dex(listOf(text("item/private-id"), navigate(string))), manifest = manifest)
        val result = read(bytes, "section" to "code")
        assertEquals("true", result.value("ambiguousDefinitions"))
        assertFalse(result.toString().contains("private-id"))
        val row = result.rows().single()
        assertFalse("targetClassName" in row || "matchedRouteId" in row)
    }

    @Test fun rejectsUnrelatedLiteralsAndAmbiguousReachingDefinitions() {
        val bytes = sample(listOf(
            text("item/other", 2), navigate(string, 3),
            ImmutableInstruction21t(Opcode.IF_EQZ, 5, 5), text("item/one"), ImmutableInstruction10t(Opcode.GOTO, 3),
            text("item/two"), navigate(string), text("https://private-token"), navigate(string),
        ))
        val result = read(bytes, "section" to "code")
        assertTrue(result.toString(), result.rows().isEmpty())
        assertEquals("false", result.value("complete"))
        assertTrue(JsonPrimitive("classes.dex: unresolved_navigation_argument") in result.getValue("gaps").jsonArray)
        assertFalse(result.toString().contains("private-token"))
    }

    @Test fun readsResourceMappedGraphOutsideNavigationDirectoryAndReportsBadXml() {
        val bytes = apk("res/a.xml" to navigationXml(xmlGraph), "res/navigation/broken.xml" to ByteArray(16),
            "resources.arsc" to resources("navigation", listOf("main"), Variant("res/a.xml")),
            "classes.dex" to dex(listOf(ImmutableInstruction31i(Opcode.CONST, 1, graphId),
                ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 5, 1, 0, 0, 0,
                    ImmutableMethodReference(controller, "setGraph", listOf("I"), "V")))), manifest = manifest)
        val result = read(bytes)
        assertEquals("false", result.value("complete"))
        val call = result.rows().single { it.value("kind") == "navigation_call" }
        assertEquals("res/a.xml", call.value("targetEntry"))
        assertEquals("graph", call.value("operation"))
        assertEquals("sample.Home", call.value("destinationClass"))
    }
}
