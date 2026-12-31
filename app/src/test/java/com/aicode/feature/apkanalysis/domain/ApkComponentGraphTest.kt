package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction12x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction22x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction32x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.aicode.feature.apkanalysis.domain.TracingFixture.Node
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.dex
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import com.aicode.feature.apkanalysis.domain.TracingFixture.xml
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkComponentGraphTest {
    @get:Rule val cache = TemporaryFolder()
    private val intent = "Landroid/content/Intent;"
    private val context = "Landroid/content/Context;"
    private val string = "Ljava/lang/String;"
    private val target = "Lsample/Detail;"
    private val filter = Node("intent-filter", children = listOf(
        Node("action", mapOf("name" to "android.intent.action.VIEW")),
        Node("category", mapOf("name" to "android.intent.category.DEFAULT")),
        Node("data", mapOf("scheme" to "sample", "host" to "detail")),
    ))
    private val manifest = xml(Node("manifest", mapOf("package" to "sample"), listOf(
        Node("queries", children = listOf(Node("activity", mapOf("name" to "ignored")))),
        Node("application", children = listOf(
            Node("activity", mapOf("name" to "Home")),
            Node("activity", mapOf("name" to ".Detail")),
            Node("activity-alias", mapOf("name" to ".Shortcut", "targetActivity" to ".Detail"), listOf(filter)),
            Node("receiver", mapOf("name" to "sample.SyncReceiver")),
            Node("service", mapOf("name" to ".Job")),
            Node("provider", mapOf("name" to ".Store")),
        )),
    )))
    private val literal = ImmutableInstruction21c(Opcode.CONST_CLASS, 1, ImmutableTypeReference(target))
    private val newIntent = ImmutableInstruction21c(Opcode.NEW_INSTANCE, 0, ImmutableTypeReference(intent))
    private val construct = ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 3, 0, 5, 1, 0, 0,
        ImmutableMethodReference(intent, "<init>", listOf(context, "Ljava/lang/Class;"), "V"))
    private val launch = ImmutableMethodReference(context, "startActivity", listOf(intent), "V")
    private fun start(reg: Int) = ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 5, reg, 0, 0, 0, launch)
    private fun graph(bytes: ByteArray, vararg args: Pair<String, Any>) = inspect(cache.root, ApkTool.COMPONENT_GRAPH, bytes, *args)

    @Test fun normalizesManifestNamesAndAssociatesEachIntentFilterOnlyWithItsParent() {
        val data = apk("classes.dex" to ByteArray(12), manifest = manifest)
        val result = graph(data, "section" to "manifest")
        assertEquals("true", result.value("complete"))
        assertEquals("0", result.value("dexScanned"))
        val components = result.rows().filter { it.value("kind") == "component" }
        assertEquals(listOf("sample.Home", "sample.Detail", "sample.Shortcut", "sample.SyncReceiver", "sample.Job", "sample.Store"),
            components.map { it.value("name") })
        val alias = components.single { it.value("componentType") == "activity-alias" }
        assertEquals("sample.Detail", alias.value("targetActivity"))
        val intentFilter = result.rows().single { it.value("kind") == "intent_filter" }
        assertEquals(alias.value("index"), intentFilter.value("componentIndex"))
        assertEquals(JsonPrimitive("android.intent.action.VIEW"), intentFilter.getValue("actions").jsonArray.single())
        assertEquals(JsonPrimitive("android.intent.category.DEFAULT"), intentFilter.getValue("categories").jsonArray.single())
        assertEquals("detail", intentFilter.getValue("data").jsonArray.single().jsonObject.value("host"))
        val filtered = graph(data, "section" to "manifest", "query" to "shortcut")
        assertEquals(listOf("component", "intent_filter"), filtered.rows().map { it.value("kind") })
    }

    @Test fun followsExactIntentRegisterIncludingObjectMovesAndResumedDex() {
        val body = dex(listOf(newIntent, literal, construct, ImmutableInstruction12x(Opcode.MOVE_OBJECT, 2, 0), start(2)))
        val data = apk("classes.dex" to body, "classes2.dex" to body, manifest = manifest)
        val first = graph(data, "section" to "navigation", "limit" to 1)
        val candidate = first.rows().single()
        assertEquals("navigation_candidate", candidate.value("kind"))
        assertEquals("sample.Home", candidate.value("className"))
        assertEquals("sample.Detail", candidate.value("targetClassName"))
        assertTrue(candidate.value("methodIndex").toInt() >= 0)
        assertEquals("2", candidate.value("literalAddress"))
        assertEquals("4", candidate.value("intentAddress"))
        assertEquals("8", candidate.value("address"))
        assertEquals("2", candidate.value("intentRegister"))
        val hash = first.getValue("sha256")
        val next = graph(data, "section" to "navigation", "limit" to 1, "expectedSha256" to hash, "offset" to first.getValue("nextOffset"))
        val resumed = graph(data, "expectedSha256" to hash, "startDex" to 1)
        assertEquals(next.rows(), resumed.rows())
        assertEquals("classes2.dex", resumed.rows().single().value("dex"))
        assertTrue(graph(data, "section" to "navigation", "query" to "Job").rows().isEmpty())
    }

    private val home = ImmutableInstruction21c(Opcode.CONST_CLASS, 1, ImmutableTypeReference("Lsample/Home;"))
    private fun setClass(reg: Int) = ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 3, reg, 5, 1, 0, 0,
        ImmutableMethodReference(intent, "setClass", listOf(context, "Ljava/lang/Class;"), intent))

    private fun navigation(code: List<Instruction>, parameters: List<String> = listOf(intent)) = run {
        val owner = "Lsample/Home;"
        val words = parameters.fold(6) { count, type -> count + if (type == "J" || type == "D") 2 else 1 }
        val body = ImmutableMethodImplementation(words, code + ImmutableInstruction10x(Opcode.RETURN_VOID), emptyList(), emptyList())
        val method = ImmutableMethod(owner, "open", parameters.map { ImmutableMethodParameter(it, emptySet(), null) },
            "V", 1, emptySet(), emptySet(), body)
        val cls = ImmutableClassDef(owner, 1, "Landroid/app/Activity;", emptyList(), null, emptyList(), emptyList(), listOf(method))
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), listOf(cls)))
        graph(apk("classes.dex" to store.data, manifest = manifest), "section" to "navigation")
    }

    @Test fun tracksIntentParameterAliasesMadeBeforeTheFirstSetter() {
        val result = navigation(listOf(
            ImmutableInstruction12x(Opcode.MOVE_OBJECT, 0, 6), home, setClass(6), literal, setClass(0), start(6),
        ))
        assertEquals("true", result.value("complete"))
        val row = result.rows().single()
        assertEquals("sample.Detail", row.value("targetClassName"))
        assertEquals("6", row.value("literalAddress"))
        assertEquals("8", row.value("intentAddress"))
        assertEquals("11", row.value("address"))
        assertEquals("6", row.value("intentRegister"))
    }

    @Test fun reassigningAnAliasDoesNotMergeDistinctInputsOrReviveAnUnknownResult() {
        val result = navigation(listOf(
            ImmutableInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, 6), home, setClass(0),
            ImmutableInstruction32x(Opcode.MOVE_OBJECT_16, 0, 10), literal, setClass(0), start(6), start(10),
        ), listOf(intent, "J", "[$intent", intent, "D"))
        assertEquals(listOf("sample.Home", "sample.Detail"), result.rows().map { it.value("targetClassName") })
        val unknown = navigation(listOf(
            ImmutableInstruction12x(Opcode.MOVE_OBJECT, 0, 6), home, setClass(6),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 5, 0, 0, 0, 0,
                ImmutableMethodReference("Landroid/app/Activity;", "getIntent", emptyList(), intent)),
            ImmutableInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0), literal, setClass(0), start(0),
        ))
        assertTrue(unknown.rows().isEmpty())
        assertEquals("false", unknown.value("complete"))
    }

    @Test fun discardsTheLastPhysicalArmAtAJoinButKeepsIndependentCandidates() {
        val result = navigation(listOf(
            ImmutableInstruction21t(Opcode.IF_EQZ, 7, 10),
            newIntent, home, construct, ImmutableInstruction10t(Opcode.GOTO, 8),
            newIntent, literal, construct, start(0),
            newIntent, home, construct, start(0),
        ), listOf(intent, "Z"))
        assertEquals("false", result.value("complete"))
        assertTrue(JsonPrimitive("classes.dex: partial_intent_flow") in result.getValue("gaps").jsonArray)
        assertEquals("sample.Home", result.rows().single().value("targetClassName"))
        assertEquals("27", result.rows().single().value("address"))
        val skipped = navigation(listOf(
            ImmutableInstruction21t(Opcode.IF_EQZ, 7, 7), literal, setClass(6), start(6),
        ), listOf(intent, "Z"))
        assertTrue(skipped.rows().isEmpty())
        assertEquals("false", skipped.value("complete"))
    }

    @Test fun ignoresMereCoOccurrenceOverwritesAndWrongComponentKinds() {
        val wrong = ImmutableInstruction21c(Opcode.CONST_CLASS, 1, ImmutableTypeReference("Lsample/Job;"))
        val unrelated = ImmutableInstruction21c(Opcode.CONST_CLASS, 1, ImmutableTypeReference("Lsample/NotDeclared;"))
        for (instructions in listOf<List<Instruction>>(
            listOf(literal, start(0)),
            listOf(newIntent, literal, construct, start(2)),
            listOf(newIntent, literal, construct, ImmutableInstruction11n(Opcode.CONST_4, 0, 0), start(0)),
            listOf(newIntent, wrong, construct, start(0)),
            listOf(newIntent, unrelated, construct, start(0)),
        )) {
            val result = graph(apk("classes.dex" to dex(instructions), manifest = manifest), "section" to "navigation")
            assertTrue(result.toString(), result.rows().isEmpty())
        }
    }

    @Test fun checksServiceAndBroadcastTargetsThroughComponentNames() {
        val component = "Landroid/content/ComponentName;"
        val makeComponent = ImmutableMethodReference(component, "<init>", listOf(context, "Ljava/lang/Class;"), "V")
        val init = ImmutableMethodReference(intent, "<init>", emptyList(), "V")
        val setComponent = ImmutableMethodReference(intent, "setComponent", listOf(component), intent)
        fun route(name: String, delivery: String, result: String): List<Instruction> = listOf(
            newIntent,
            ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 1, 0, 0, 0, 0, 0, init),
            ImmutableInstruction21c(Opcode.CONST_CLASS, 1, ImmutableTypeReference("Lsample/$name;")),
            ImmutableInstruction21c(Opcode.NEW_INSTANCE, 2, ImmutableTypeReference(component)),
            ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 3, 2, 5, 1, 0, 0, makeComponent),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 2, 0, 0, 0, setComponent),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 5, 0, 0, 0, 0,
                ImmutableMethodReference(context, delivery, listOf(intent), result)),
        )
        val code = dex(route("Job", "startService", component) + route("SyncReceiver", "sendBroadcast", "V"))
        val rows = graph(apk("classes.dex" to code, manifest = manifest), "section" to "navigation").rows()
        assertEquals(listOf("service", "receiver"), rows.map { it.value("componentType") })
        assertTrue(rows.all { it.value("intentMethod") == "setComponent" && "componentAddress" in it })
    }

    @Test fun recognizesExplicitAliasByPackageAndNameAndChecksPackageIdentity() {
        fun open(pkg: String): ByteArray {
            val init = ImmutableMethodReference(intent, "<init>", emptyList(), "V")
            val setter = ImmutableMethodReference(intent, "setClassName", listOf(string, string), intent)
            val body = dex(listOf(newIntent,
                ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 1, 0, 0, 0, 0, 0, init),
                ImmutableInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference(pkg)),
                ImmutableInstruction21c(Opcode.CONST_STRING, 2, ImmutableStringReference("sample.Shortcut")),
                ImmutableInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, 0, 3, setter),
                ImmutableInstruction11x(Opcode.MOVE_RESULT_OBJECT, 3), start(3)))
            return apk("classes.dex" to body, manifest = manifest)
        }
        val row = graph(open("sample"), "section" to "navigation", "query" to "detail").rows().single()
        assertEquals("sample.Shortcut", row.value("targetClassName"))
        assertEquals("sample.Detail", row.value("targetActivity"))
        assertEquals("setClassName", row.value("intentMethod"))
        assertTrue(graph(open("other"), "section" to "navigation").rows().isEmpty())
    }

    @Test fun reportsIncompleteCoverageForUnreadableManifestsAndBoundedFilterDetails() {
        val missing = graph(apk(manifest = ByteArray(8)))
        assertEquals("false", missing.value("complete"))
        assertEquals("1", missing.value("skipped"))
        val repeated = Node("intent-filter", children = List(180) { Node("action", mapOf("name" to "测试".repeat(15) + it)) })
        val detail = Node("activity", mapOf("name" to ".Detail"), listOf(repeated))
        val large = xml(Node("manifest", mapOf("package" to "sample"), listOf(Node("application", children = List(12) { i ->
            detail.copy(attrs = mapOf("name" to ".Detail$i"))
        }))))
        val bytes = apk(manifest = large)
        val result = graph(bytes, "section" to "manifest")
        assertEquals("true", result.value("budgetReached"))
        assertEquals("true", result.rows().first { it.value("kind") == "intent_filter" }.value("truncated"))
        assertTrue(result.toString().toByteArray().size <= 64 * 1024)
        assertTrue(result.rows().size in 1..19)
        assertEquals(result.rows().size, result.value("nextOffset").toInt())
        val next = graph(bytes, "section" to "manifest", "offset" to result.getValue("nextOffset"),
            "expectedSha256" to result.getValue("sha256"))
        assertTrue(next.rows().isNotEmpty())
        assertTrue(next.rows().none { it in result.rows() })
        val query = ApkQuery.parse(ApkTool.COMPONENT_GRAPH, mapOf("path" to JsonPrimitive("~/workspace/app.apk")))!!
        assertThrows(CancellationException::class.java) {
            AnalysisPage(query).componentGraph(cache.root, ApkArchive(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()), emptyList()) {
                throw CancellationException()
            }
        }
    }
}
