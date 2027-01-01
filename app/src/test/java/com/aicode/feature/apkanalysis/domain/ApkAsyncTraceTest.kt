package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import com.aicode.feature.apkanalysis.domain.ValueTraceDex.cls
import com.aicode.feature.apkanalysis.domain.ValueTraceDex.dex
import com.aicode.feature.apkanalysis.domain.ValueTraceDex.method
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction12x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkAsyncTraceTest {
    @get:Rule val cache = TemporaryFolder()
    private val main = "Lsample/Screen;"
    private val task = "Lsample/Task;"
    private val handler = "Landroid/os/Handler;"
    private val executor = "Ljava/util/concurrent/Executor;"
    private val runnable = "Ljava/lang/Runnable;"
    private val function = "Lkotlin/jvm/functions/Function2;"
    private val obj = "Ljava/lang/Object;"
    private val continuation = "Lkotlin/coroutines/Continuation;"
    private val flow = "Lkotlinx/coroutines/flow/Flow;"
    private val block = "Lsample/Load;"
    private val end = ImmutableInstruction10x(Opcode.RETURN_VOID)
    private val post = ImmutableMethodReference(handler, "post", listOf(runnable), "Z")
    private val run = method(task, "run", 1, listOf(end), static = false)
    private val targets = dex(cls(task, run, method(task, "run", 2, listOf(end), listOf("I"), static = false), interfaces = listOf(runnable)),
        cls(block, method(block, "invokeSuspend", 2, listOf(ImmutableInstruction11x(Opcode.RETURN_OBJECT, 1)),
            listOf(obj), obj, false), parent = "Lkotlin/coroutines/jvm/internal/SuspendLambda;", interfaces = listOf(function)))

    private fun async(bytes: ByteArray, vararg args: Pair<String, Any>) = inspect(cache.root, ApkTool.ASYNC_TRACE, bytes, *args)
    private fun JsonObject.callback() = getValue("callback").jsonObject
    private fun JsonObject.source() = getValue("sources").jsonArray.single().jsonObject
    private fun allocate(type: String, register: Int) = ImmutableInstruction21c(Opcode.NEW_INSTANCE, register, ImmutableTypeReference(type))
    private fun init(type: String, register: Int) = ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 1, register, 0, 0, 0, 0,
        ImmutableMethodReference(type, "<init>", emptyList<String>(), "V"))

    @Test fun mapsOnlyActualHandlerAndExecutorArgumentsThroughMovesToTypedCrossDexCallbacks() {
        val code = dex(cls(main, method(main, "dispatch", 4, listOf(
            allocate(task, 0), init(task, 0), ImmutableInstruction12x(Opcode.MOVE_OBJECT, 1, 0),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 1, 0, 0, 0, post),
            ImmutableInstruction35c(Opcode.INVOKE_INTERFACE, 2, 3, 0, 0, 0, 0,
                ImmutableMethodReference(executor, "execute", listOf(runnable), "V")),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 1, 0, 0, 0,
                ImmutableMethodReference("Lsample/Fake;", "post", listOf(runnable), "Z")),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 1, 0, 0, 0,
                ImmutableMethodReference(handler, "post", listOf(obj), "Z")),
            end, ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 1, 0, 0, 0, post), end,
        ), listOf(handler, executor))))
        val bytes = apk("classes.dex" to code, "classes2.dex" to targets)
        val result = async(bytes, "section" to "callbacks")
        assertEquals(listOf("handler", "executor"), result.rows().map { it.value("kind") })
        val (post, execute) = result.rows()
        assertEquals("6", post.value("address"))
        assertEquals("1", post.value("register"))
        assertEquals("0", post.source().value("address"))
        assertEquals("9", execute.value("address"))
        for (item in result.rows()) {
            assertEquals("classes2.dex", item.callback().value("dex"))
            assertEquals("sample.Task", item.callback().value("className"))
            assertEquals("()V", item.callback().value("descriptor"))
            assertEquals("true", item.value("candidate"))
            assertEquals("false", item.value("unresolved"))
        }
        assertEquals(2, async(bytes, "query" to "sample.task").rows().size)
        assertEquals("executor", async(bytes, "query" to "executor").rows().single().value("kind"))
        assertTrue(async(bytes, "section" to "coroutines").rows().isEmpty())
    }

    @Test fun largeIndexedDexAndLaterSmallDexShareTheCallbackBudget() {
        val code = listOf(allocate(task, 0), init(task, 0),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 1, 0, 0, 0, 0, post), end)
        val many = dex(cls(main, *Array(512) { method(main, "post$it", 2, code, listOf(handler)) }))
        val large = ValueTraceDex.large(many)
        val later = dex(cls("Lsample/Later;", method("Lsample/Later;", "dispatch", 2, code, listOf(handler))))
        fun sample(first: ByteArray) = apk("classes.dex" to first, "classes2.dex" to later, "classes3.dex" to targets)
        val result = async(sample(large))
        assertEquals("3", result.value("dexScanned"))
        assertEquals("false", result.value("complete"))
        assertEquals("2", result.value("dexDecoded"))
        assertEquals("512", result.value("decodedMethods"))
        assertTrue(result.getValue("gaps").toString().contains("async_method_limit"))
        assertFalse(result.getValue("gaps").toString().contains("trace_dex_limit"))
        assertEquals(listOf("sample.Screen", "sample.Later"), result.rows().take(2).map { it.value("className") })
        assertTrue(result.rows().all { it.callback().value("className") == "sample.Task" && it.value("unresolved") == "false" })
        assertEquals("classes3.dex", result.rows().first().callback().value("dex"))
        val small = sample(many)
        val filtered = async(small, "query" to "sample.Later")
        assertEquals("true", filtered.value("budgetReached"))
        assertEquals("sample.Later", filtered.rows().single().value("className"))
        assertEquals("512", filtered.value("nextCandidate"))
        val cursor = arrayOf("startCandidate" to filtered.getValue("nextCandidate"),
            "expectedSha256" to filtered.getValue("sha256"), "expectedSetSha256" to filtered.getValue("setSha256"))
        val rest = async(small, "query" to "sample.Later", *cursor)
        assertEquals("1", rest.value("decodedMethods"))
        assertEquals("3", rest.value("candidateCacheHits"))
        assertEquals("null", rest.value("nextCandidate"))
        assertTrue(rest.rows().isEmpty())
        assertThrows(ApkSourceChanged::class.java) { async(small, "query" to "sample.Task", *cursor) }
        ApkIndexCache.clear(cache.root)
        assertEquals("0", async(small, "query" to "sample.Later", *cursor).value("candidateCacheHits"))
    }

    @Test fun usesOnlyVerifiedAliasesAndKeepsResidualRegistersSeparateFromTheOriginalSignature() {
        val code = dex(cls(main, method(main, "a", 2, listOf(
            allocate(task, 0), init(task, 0),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 1, 0, 0, 0, 0, post), end,
        ), listOf(handler))))
        val marker = DexCodeFixture.dexCode(insns = intArrayOf(14), extraStrings = listOf("""~~R8{"pg-map-id":"async"}""")).bytes
        val bytes = apk("classes.dex" to code, "classes2.dex" to targets, "classes3.dex" to marker)
        val mapping = """demo.Owner -> sample.Screen:
            |    void dispatch(android.os.Handler,int) -> a
            |      # {"id":"com.android.tools.r8.residualsignature","signature":"(Landroid/os/Handler;)V"}
        """.trimMargin()
        fun result(symbols: String, query: String = "demo.Owner") = requireNotNull(ApkQuery.parse(ApkTool.ASYNC_TRACE, buildJsonObject {
            put("path", "~/workspace/sample.apk")
            put("mappingPath", "~/workspace/sample.map")
            put("query", query)
        })).inspect(cache.root, { bytes.inputStream() }, {}, openMapping = { symbols.byteInputStream() }) { null }
        val unverified = result(mapping)
        assertTrue(unverified.rows().isEmpty())
        assertEquals("false", unverified.value("complete"))
        assertTrue(unverified.getValue("gaps").toString().contains("unverified_build"))
        assertFalse("originalClass" in result(mapping, "sample.Screen").rows().single())
        val symbols = "# pg_map_id: async\n$mapping"
        val first = result(symbols)
        val row = first.rows().single()
        assertEquals("id_match", first.value("mappingMatch"))
        assertEquals("($handler)V", row.value("descriptor"))
        assertEquals("(${handler}I)V", row.value("originalDescriptor"))
        assertEquals("dispatch", row.value("originalMember"))
        assertEquals("0", row.value("register"))
        val warm = result(symbols)
        assertEquals("0", warm.value("candidateCacheHits"))
        assertEquals(first.rows(), warm.rows())
        ApkIndexCache.clear(cache.root)
        assertEquals(first.rows(), result(symbols).rows())
    }

    @Test fun mappedBranchAlternativesDoNotInventOneLinearCallbackOrIncludeDeadCalls() {
        val other = "Lsample/Alt;"
        val call = ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 1, 0, 0, 0, 0, post)
        val code = dex(cls(main, method(main, "dispatch", 3, listOf(
            ImmutableInstruction21t(Opcode.IF_EQZ, 2, 8), allocate(task, 0), init(task, 0),
            ImmutableInstruction10t(Opcode.GOTO, 6), allocate(other, 0), init(other, 0), call, end, call, end,
        ), listOf(handler, "I"))), cls(other, method(other, "run", 1, listOf(end), static = false), interfaces = listOf(runnable)))
        val result = async(apk("classes.dex" to ValueTraceDex.large(code), "classes2.dex" to targets))
        assertEquals("1", result.value("decodedMethods"))
        assertEquals("1", result.value("dexDecoded"))
        assertEquals(2, result.rows().size)
        assertEquals(setOf("sample.Task", "sample.Alt"), result.rows().map { it.callback().value("className") }.toSet())
        assertTrue(result.rows().all { it.value("ambiguous") == "true" && it.value("address") == "13" })
    }

    @Test fun linksDefaultCoroutineAndFlowCollectorViaPrototypeAndUpstreamMoveResult() {
        val args = listOf("Lkotlinx/coroutines/CoroutineScope;", "Lkotlin/coroutines/CoroutineContext;",
            "Lkotlinx/coroutines/CoroutineStart;", function, "I", obj)
        val builder = ImmutableMethodReference("Lkotlinx/coroutines/BuildersKt;", "launch\$default", args, "Lkotlinx/coroutines/Job;")
        val flowKt = "Lkotlinx/coroutines/flow/FlowKt;"
        val code = dex(cls(main, method(main, "collect", 7, listOf(
            ImmutableInstruction11n(Opcode.CONST_4, 0, 0), ImmutableInstruction11n(Opcode.CONST_4, 1, 0),
            ImmutableInstruction11n(Opcode.CONST_4, 2, 0), allocate(block, 3), init(block, 3),
            ImmutableInstruction11n(Opcode.CONST_4, 4, 0), ImmutableInstruction11n(Opcode.CONST_4, 5, 0),
            ImmutableInstruction3rc(Opcode.INVOKE_STATIC_RANGE, 0, 6, builder),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 1, 3, 0, 0, 0, 0, ImmutableMethodReference(flowKt, "flow", listOf(function), flow)),
            ImmutableInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 3, 0, 3, 6, 0, 0,
                ImmutableMethodReference(flowKt, "collectLatest", listOf(flow, function, continuation), obj)), end,
        ), listOf(continuation))))
        val bytes = apk("classes.dex" to code, "classes2.dex" to targets)
        val result = async(bytes, "section" to "coroutines")
        assertEquals(listOf("coroutine", "flow", "flow"), result.rows().map { it.value("kind") })
        val (launch, upstream, downstream) = result.rows()
        assertEquals("3", launch.value("parameterIndex"))
        assertEquals("3", launch.source().value("address"))
        assertEquals("invokeSuspend", launch.callback().value("memberName"))
        assertEquals("sample.Load", downstream.callback().value("className"))
        assertEquals(upstream.value("address"), downstream.getValue("upstream").jsonObject.source().value("producerAddress"))
        assertTrue(async(bytes, "section" to "callbacks").rows().isEmpty())
    }

    @Test fun dropsStaleAllocationAndRejectsMethodNameWithoutImplementedContract() {
        val fake = "Lsample/Fake;"
        val bytes = apk("classes.dex" to dex(cls(main, method(main, "dispatch", 2, listOf(
            allocate(task, 0), init(task, 0), allocate(fake, 0), init(fake, 0),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 1, 0, 0, 0, 0, post),
            ImmutableInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("not-a-callback")),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 1, 0, 0, 0, 0, post), end,
        ), listOf(handler))), cls(fake, method(fake, "run", 1, listOf(end), static = false))), "classes2.dex" to targets)
        val result = async(bytes)
        assertEquals(2, result.rows().size)
        assertTrue(result.rows().all { "callback" !in it && it.value("unresolved") == "true" })
        assertFalse(result.toString().contains("not-a-callback"))
        assertTrue(async(bytes, "query" to "sample.Task").rows().isEmpty())
        assertTrue(result.getValue("gaps").toString().contains("unresolved_callback"))
    }

    @Test fun reportsBranchAmbiguityAndPagesWithoutCrossingCallbackAlternatives() {
        val second = "Lsample/Second;"
        val code = dex(cls(main, method(main, "dispatch", 3, listOf(
            ImmutableInstruction21t(Opcode.IF_EQZ, 2, 8), allocate(task, 0), init(task, 0),
            ImmutableInstruction10t(Opcode.GOTO, 6), allocate(second, 0), init(second, 0),
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 1, 0, 0, 0, 0, post), end,
        ), listOf(handler, "I"))), cls(second, method(second, "run", 1, listOf(end), static = false), interfaces = listOf(runnable)))
        val bytes = apk("classes.dex" to code, "classes2.dex" to targets)
        val first = async(bytes, "limit" to 1)
        val next = async(bytes, "limit" to 1, "expectedSha256" to first.getValue("sha256"),
            "expectedSetSha256" to first.getValue("setSha256"), "offset" to first.getValue("nextOffset"))
        val items = first.rows() + next.rows()
        assertEquals(setOf("sample.Task", "sample.Second"), items.map { it.callback().value("className") }.toSet())
        assertTrue(items.all { it.value("ambiguous") == "true" && it.value("address") == "13" })
    }
}
