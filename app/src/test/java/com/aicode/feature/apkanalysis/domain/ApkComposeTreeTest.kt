package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotation
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction12x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkComposeTreeTest {
    @get:Rule val cache = TemporaryFolder()
    private val host = "Lsample/Host;"
    private val body = "Lsample/Content;"
    private val callback = "Lsample/Content\$1;"
    private val composer = "Landroidx/compose/runtime/Composer;"
    private val mask = listOf(composer, "I")
    private val view = "Landroidx/compose/ui/platform/ComposeView;"
    private val function = "Lkotlin/jvm/functions/Function2;"
    private val annotation = ImmutableAnnotation(0, "Landroidx/compose/runtime/Composable;", emptyList())
    private val singleton = ImmutableInstruction21c(Opcode.SGET_OBJECT, 1, ImmutableFieldReference(callback, "INSTANCE", callback))
    private val setContent = ImmutableInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, 0, 2,
        ImmutableMethodReference(view, "setContent", listOf(function), "V"))

    private fun method(
        owner: String, name: String, params: List<String>, code: List<Instruction>, registers: Int = 4,
        flags: Int = 9, composable: Boolean = false,
    ) = ImmutableMethod(owner, name, params.map { ImmutableMethodParameter(it, emptySet(), null) }, "V", flags,
        if (composable) setOf(annotation) else emptySet(), emptySet(), ImmutableMethodImplementation(registers,
            code + ImmutableInstruction10x(Opcode.RETURN_VOID), emptyList(), emptyList()))

    private fun cls(owner: String, vararg methods: ImmutableMethod) = ImmutableClassDef(owner, 1,
        if (owner == callback) "Lkotlin/jvm/internal/Lambda;" else "Ljava/lang/Object;",
        if (owner == callback) listOf(function) else emptyList(), """~~R8{"pg-map-id":"compose-fixture"}""",
        emptyList(), emptyList(), methods.toList())

    private fun dex(vararg classes: ImmutableClassDef): ByteArray {
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), classes.toList()))
        return store.data
    }

    private fun sample(intermediate: List<Instruction> = emptyList(), duplicate: Boolean = false): ByteArray {
        val entry = method(host, "start", listOf(view), listOf(
            ImmutableInstruction12x(Opcode.MOVE_OBJECT, 0, 3), singleton,
        ) + intermediate + setContent)
        val screen = ImmutableMethodReference(body, "Screen", mask, "V")
        val lambda = method(callback, "invoke", mask, listOf(
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 2, 2, 3, 0, 0, 0, screen),
        ), flags = 1)
        val badge = ImmutableMethodReference(body, "Badge", emptyList(), "V")
        val main = method(body, "Screen", mask, listOf(
            ImmutableInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("private-ui-label")),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, badge),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 1, 2, 0, 0, 0, 0,
                ImmutableMethodReference(body, "Text", listOf(composer), "V")),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 2, 2, 3, 0, 0, 0, screen),
        ), composable = true)
        val second = dex(cls(callback, lambda), cls(body, main, method(body, "Badge", emptyList(), emptyList(), composable = true),
            method(body, "Text", listOf(composer), emptyList())))
        val first = dex(cls(host, entry))
        return if (duplicate) apk("classes.dex" to first, "classes2.dex" to second, "classes3.dex" to second)
            else apk("classes.dex" to first, "classes2.dex" to second)
    }

    private fun tree(data: ByteArray, depth: Int, vararg args: Pair<String, Any>) =
        inspect(cache.root, ApkTool.COMPOSE_TREE, data, "className" to "sample.Host", "depth" to depth, *args)

    private fun mapped(data: ByteArray, mapping: String, owner: String? = null, query: String? = null) =
        requireNotNull(ApkQuery.parse(ApkTool.COMPOSE_TREE, buildJsonObject {
            put("path", "~/workspace/sample.apk")
            put("mappingPath", "~/workspace/mapping.txt")
            put("depth", 3)
            if (owner != null) put("className", owner)
            if (query != null) put("query", query)
        })).inspect(cache.root, { data.inputStream() }, {}, openMapping = {
            "# pg_map_id: compose-fixture\n$mapping".byteInputStream()
        }) { null }

    @Test fun restoresHostFactoryAndLambdaAcrossDexWithoutChangingCallSites() {
        val mapping = """demo.Entry -> a.h:
            |    void mount(androidx.compose.ui.platform.ComposeView) -> z
            |androidx.compose.ui.platform.ComposeView -> a.v:
            |    void setContent(kotlin.jvm.functions.Function2) -> y
            |kotlin.jvm.functions.Function2 -> a.f:
            |androidx.compose.runtime.internal.ComposableLambdaKt -> a.g:
            |    androidx.compose.runtime.internal.ComposableLambda composableLambdaInstance(int,boolean,java.lang.Object) -> m
            |androidx.compose.runtime.internal.ComposableLambda -> a.t:
            |androidx.compose.runtime.Composer -> a.c:
            |androidx.compose.runtime.Composable -> a.n:
            |demo.Block -> a.l:
            |    void invoke(androidx.compose.runtime.Composer,int) -> q
            |demo.Panel -> a.b:
            |    void Screen(androidx.compose.runtime.Composer,int) -> u
            |    void Other(int) -> u
            |    void Badge() -> b
        """.trimMargin()
        val entry = method("La/h;", "z", listOf("La/v;"), listOf(
            ImmutableInstruction12x(Opcode.MOVE_OBJECT, 0, 3),
            ImmutableInstruction21c(Opcode.SGET_OBJECT, 1, ImmutableFieldReference("La/l;", "s", "La/l;")),
            ImmutableInstruction11n(Opcode.CONST_4, 2, 1),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 3, 2, 2, 1, 0, 0,
                ImmutableMethodReference("La/g;", "m", listOf("I", "Z", "Ljava/lang/Object;"), "La/t;")),
            ImmutableInstruction11x(Opcode.MOVE_RESULT_OBJECT, 1),
            ImmutableInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, 0, 2,
                ImmutableMethodReference("La/v;", "y", listOf("La/f;"), "V")),
        ))
        val args = listOf("La/c;", "I")
        val lambda = method("La/l;", "q", args, listOf(ImmutableInstruction35c(Opcode.INVOKE_STATIC, 2, 2, 3, 0, 0, 0,
            ImmutableMethodReference("La/b;", "u", args, "V"))), flags = 1)
        val block = ImmutableClassDef("La/l;", 1, "Ljava/lang/Object;", listOf("La/f;"), null, emptyList(), emptyList(), listOf(lambda))
        val screen = method("La/b;", "u", args, listOf(ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
            ImmutableMethodReference("La/b;", "b", emptyList(), "V"))))
        val badge = ImmutableMethod("La/b;", "b", emptyList(), "V", 9, setOf(ImmutableAnnotation(0, "La/n;", emptyList())),
            emptySet(), ImmutableMethodImplementation(0, listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)), emptyList(), emptyList()))
        val bytes = apk("classes.dex" to dex(cls("La/h;", entry)), "classes2.dex" to dex(block, cls("La/b;", screen, badge)))
        val result = mapped(bytes, mapping, "demo.Entry", "MOUNT")
        assertEquals(result.toString(), "true", result.value("complete"))
        assertEquals("id_match", result.value("mappingMatch"))
        assertEquals("candidates", result.value("semanticStatus"))
        assertEquals("2", result.value("dexDecoded"))
        val rows = result.rows()
        assertEquals(rows, mapped(bytes, mapping, "a.h", "z").rows())
        val root = rows.first()
        assertEquals("set_content_signature", root.value("evidence"))
        assertEquals("a.h", root.value("className"))
        assertEquals("z", root.value("memberName"))
        assertEquals("(La/v;)V", root.value("descriptor"))
        assertEquals("demo.Entry", root.value("originalClass"))
        assertEquals("mount", root.value("originalMember"))
        val hostCall = rows.single { it.value("evidence") == "declared_set_content" }
        assertEquals("setContent", hostCall.getValue("callee").jsonObject.value("originalMember"))
        val argument = rows.single { it.value("kind") == "lambda_argument" }
        assertEquals("composable_lambda_factory_argument", argument.value("evidence"))
        assertEquals("function_class_and_composer_mask", argument.value("targetEvidence"))
        assertEquals("classes2.dex", argument.value("targetDex"))
        assertEquals(root.value("methodIndex"), argument.value("methodIndex"))
        assertEquals("8", argument.value("address"))
        assertEquals("4", argument.value("factoryAddress"))
        assertEquals("1", argument.value("originAddress"))
        assertEquals("a.v", argument.value("invokeClass"))
        assertEquals("y", argument.value("invokeName"))
        val call = rows.single { it.value("depth") == "2" }
        assertEquals(argument.value("targetMethodIndex"), call.value("methodIndex"))
        assertEquals("invoke", call.getValue("caller").jsonObject.value("originalMember"))
        val target = call.getValue("callee").jsonObject
        assertEquals("a.b", target.value("className"))
        assertEquals("u", target.value("memberName"))
        assertEquals("(La/c;I)V", target.value("descriptor"))
        assertEquals("Screen", target.value("originalMember"))
        assertEquals("(${composer}I)V", target.value("originalDescriptor"))
        assertEquals("composable_annotation", rows.single { it.value("depth") == "3" }.value("targetEvidence"))
    }

    @Test fun recognizesMappedComposerImplWithTrailingMasksButNotOtherSignaturesOrAnAbsentQuery() {
        val mapping = """androidx.compose.runtime.ComposerImpl -> r.t:
            |demo.Panel -> a.b:
            |    void Render(androidx.compose.runtime.Composer,int,int) -> x
            |      # {"id":"com.android.tools.r8.residualsignature","signature":"(Lr/t;II)V"}
        """.trimMargin()
        val content = method("La/b;", "x", listOf("Lr/t;", "I", "I"), listOf(
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 2, 1, 2, 0, 0, 0,
                ImmutableMethodReference("La/w;", "p", listOf("Lr/t;", "I"), "V"))))
        val bytes = apk("classes.dex" to dex(cls("La/b;", content,
            method("La/b;", "withoutMask", listOf("Lr/t;"), emptyList()),
            method("La/b;", "wrongTail", listOf("Lr/t;", "I", "Z"), emptyList()))))
        val rows = mapped(bytes, mapping, query = "demo.Panel").rows()
        assertEquals(2, rows.size)
        assertEquals("mapped_composer_impl_mask_candidate", rows.first().value("evidence"))
        assertEquals("(Lr/t;II)V", rows.first().value("descriptor"))
        assertEquals("(${composer}II)V", rows.first().value("originalDescriptor"))
        assertEquals("Render", rows.first().value("originalMember"))
        assertEquals("component_candidate", rows.last().value("targetKind"))
        assertEquals("mapped_composer_impl_mask_candidate", rows.last().value("targetEvidence"))
        val missing = mapped(bytes, mapping, query = "unrelated")
        assertTrue(missing.rows().isEmpty())
        assertEquals("no_matches", missing.value("semanticStatus"))
        assertEquals("true", missing.value("complete"))
    }

    @Test fun reportsMissingAbiForPlainInvokeAndUnmappedComposerImplEvenIfAnotherParameterMaps() {
        val ordinary = method(callback, "invoke", listOf("Ljava/lang/Object;", "Ljava/lang/Object;"), emptyList(), flags = 1)
        val unrelated = method(body, "helper", listOf("La/x;", "Landroidx/compose/runtime/ComposerImpl;", "I"), emptyList())
        val bytes = apk("classes.dex" to dex(cls(callback, ordinary), cls(body, unrelated)))
        for (result in listOf(inspect(cache.root, ApkTool.COMPOSE_TREE, bytes), mapped(bytes, "demo.Other -> a.x:\n"))) {
            assertTrue(result.rows().isEmpty())
            assertEquals("unrecognized", result.value("semanticStatus"))
            assertEquals("compose_abi_unavailable", result.value("unrecognizedReason"))
            assertEquals("false", result.value("complete"))
            assertTrue(result.getValue("gaps").toString().contains("semantics: compose_abi_unavailable"))
        }
    }

    @Test fun traversesActualCallsThroughSingletonIntoAnotherDexAndStopsAtDepthAndCycles() {
        val bytes = sample()
        val result = tree(bytes, 4)
        assertEquals(result.toString(), "true", result.value("complete"))
        val rows = result.rows()
        assertEquals("host", rows.first().value("kind"))
        val argument = rows.single { it.value("kind") == "lambda_argument" }
        assertEquals("1", argument.value("argumentRegister"))
        assertEquals("1", argument.value("originAddress"))
        assertEquals("3", argument.value("address"))
        assertEquals("classes2.dex", argument.value("targetDex"))
        assertEquals("sample.Content\$1", argument.getValue("callee").jsonObject.value("className"))
        val screen = rows.single { it.value("depth") == "2" }
        assertEquals("Screen", screen.getValue("callee").jsonObject.value("memberName"))
        assertEquals("composable_annotation_and_composer_mask", screen.value("targetEvidence"))
        val badge = rows.single { it.value("depth") == "3" && it.value("seen") == "false" }
        assertEquals("composable_annotation", badge.value("targetEvidence"))
        assertEquals("Badge", badge.getValue("callee").jsonObject.value("memberName"))
        assertTrue(rows.any { it.value("depth") == "3" && it.value("seen") == "true" })
        assertFalse(result.toString().contains("private-ui-label") || result.toString().contains("Text"))
        assertEquals(rows.filter { it.value("depth").toInt() <= 1 }, tree(bytes, 1).rows())
        assertTrue(tree(bytes, 1, "query" to "wrong").rows().isEmpty())
        val filtered = inspect(cache.root, ApkTool.COMPOSE_TREE, bytes, "query" to "screen", "depth" to 1)
        assertEquals("Screen", filtered.rows().first().value("memberName"))
    }

    @Test fun traversesSharedSubtreesForEachSelectedRoot() {
        fun entry(name: String, target: String) = method(body, name, mask, listOf(
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 2, 2, 3, 0, 0, 0,
                ImmutableMethodReference(body, target, mask, "V"))))
        val bytes = apk("classes.dex" to dex(cls(body, entry("First", "Shared"), entry("Second", "Shared"),
            entry("Shared", "Leaf"), method(body, "Leaf", mask, emptyList()))))
        val result = inspect(cache.root, ApkTool.COMPOSE_TREE, bytes, "className" to "sample.Content", "depth" to 2)
        val roots = result.rows().filter { it.value("depth") == "0" }
        val leaves = result.rows().filter { it.value("depth") == "2" }
        assertEquals(2, leaves.size)
        assertEquals(roots.map { it.value("methodIndex") }, leaves.map { it.value("rootMethodIndex") })
        assertTrue(leaves.all { it.getValue("callee").jsonObject.value("memberName") == "Leaf" })
    }

    @Test fun tracksCompilerLambdaWrapperByItsBlockArgumentNotByNearbyStrings() {
        val wrapper = ImmutableMethodReference("Landroidx/compose/runtime/internal/ComposableLambdaKt;", "composableLambdaInstance",
            listOf("I", "Z", "Ljava/lang/Object;"), "Landroidx/compose/runtime/internal/ComposableLambda;")
        val bytes = sample(listOf(ImmutableInstruction11n(Opcode.CONST_4, 2, 1),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 3, 2, 2, 1, 0, 0, wrapper),
            ImmutableInstruction11x(Opcode.MOVE_RESULT_OBJECT, 1)))
        val row = tree(bytes, 2).rows().single { it.value("kind") == "lambda_argument" }
        assertEquals("composable_lambda_factory_argument", row.value("evidence"))
        assertEquals("4", row.value("factoryAddress"))
        assertEquals("1", row.value("originAddress"))
    }

    @Test fun refusesAmbiguousDefinitionsAndArgumentsOverwrittenOnOneBranch() {
        val conditional = sample(listOf(ImmutableInstruction21t(Opcode.IF_EQZ, 0, 3), ImmutableInstruction11n(Opcode.CONST_4, 1, 0)))
        val result = tree(conditional, 4)
        assertEquals("false", result.value("complete"))
        assertTrue(result.rows().none { it.value("kind") == "lambda_argument" })
        assertTrue(result.value("skipped").toInt() > 0)
        val duplicate = tree(sample(duplicate = true), 3)
        assertEquals("true", duplicate.value("ambiguousDefinitions"))
        assertTrue(duplicate.rows().none { it.value("kind") == "lambda_argument" })
    }
}
