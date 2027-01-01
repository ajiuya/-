package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import com.aicode.feature.apkanalysis.domain.ValueTraceDex.cls
import com.aicode.feature.apkanalysis.domain.ValueTraceDex.dex
import com.aicode.feature.apkanalysis.domain.ValueTraceDex.method
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableExceptionHandler
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.ImmutableTryBlock
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction12x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction23x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.value.ImmutableStringEncodedValue
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal object ValueTraceDex {
    fun method(
        owner: String, name: String, registers: Int, instructions: List<Instruction>,
        args: List<String> = emptyList(), result: String = "V", static: Boolean = true, tries: List<ImmutableTryBlock> = emptyList(),
    ) = ImmutableMethod(owner, name, args.map { ImmutableMethodParameter(it, emptySet(), null) }, result,
        if (static) 9 else 1, emptySet(), emptySet(), ImmutableMethodImplementation(registers, instructions, tries, emptyList()))

    fun cls(
        owner: String, vararg methods: ImmutableMethod, parent: String = "Ljava/lang/Object;",
        interfaces: List<String> = emptyList(), fields: List<ImmutableField> = emptyList(),
    ) = ImmutableClassDef(owner, 1, parent, interfaces, null, emptyList(), fields, methods.toList())

    fun large(bytes: ByteArray) = bytes.copyOf(MAX_DEX_BYTES.toInt() + 4).also { padded ->
        ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(32, padded.size)
            putInt(104, padded.size - getInt(108))
        }
    }

    fun dex(vararg classes: ImmutableClassDef): ByteArray {
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), classes.toList()))
        return store.data
    }
}

class ApkValueTraceTest {
    @get:Rule val cache = TemporaryFolder()
    private val main = "Lsample/Home;"
    private val worker = "Lsample/Worker;"
    private val field = ImmutableFieldReference(main, "count", "J")
    private val pass = ImmutableMethodReference(worker, "pass", listOf("J"), "J")
    private val relay = ImmutableMethodReference(worker, "relay", listOf("J"), "J")
    private val end = ImmutableInstruction10x(Opcode.RETURN_VOID)
    private val otherDex = dex(cls(worker,
        method(worker, "relay", 5, listOf(
            ImmutableInstruction12x(Opcode.MOVE_WIDE, 0, 3),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 2, 0, 1, 0, 0, 0, pass),
            ImmutableInstruction11x(Opcode.MOVE_RESULT_WIDE, 0),
            ImmutableInstruction11x(Opcode.RETURN_WIDE, 0),
        ), listOf("J"), "J", false),
        method(worker, "relay", 2, listOf(ImmutableInstruction11x(Opcode.RETURN, 1)), listOf("I"), "I", false),
        method(worker, "pass", 2, listOf(ImmutableInstruction11x(Opcode.RETURN_WIDE, 0)), listOf("J"), "J"),
        method(worker, "read", 2, listOf(ImmutableInstruction21c(Opcode.SGET_WIDE, 0, field), ImmutableInstruction11x(Opcode.RETURN_WIDE, 0)), result = "J"),
        method(worker, "unrelated", 1, listOf(ImmutableInstruction21c(Opcode.SGET, 0, ImmutableFieldReference(worker, "count", "I")), end)),
    ))
    private val primary = dex(cls(main,
        method(main, "root", 5, listOf(
            ImmutableInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, 2, 3, relay),
            ImmutableInstruction11x(Opcode.MOVE_RESULT_WIDE, 0),
            ImmutableInstruction21c(Opcode.SPUT_WIDE, 0, field),
            ImmutableInstruction11x(Opcode.RETURN_WIDE, 0),
        ), listOf(worker, "J"), "J"),
        method(main, "narrow", 2, listOf(
            ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 1, 0, 0, 0,
                ImmutableMethodReference(worker, "relay", listOf("I"), "I")),
            ImmutableInstruction11x(Opcode.MOVE_RESULT, 0), ImmutableInstruction11x(Opcode.RETURN, 0),
        ), listOf(worker, "I"), "I"),
        fields = listOf(ImmutableField(main, "count", "J", 9, null, emptySet(), emptySet())),
    ))
    private val bytes = apk("classes.dex" to primary, "classes2.dex" to otherDex)

    private fun trace(
        data: ByteArray = bytes, section: String = "all", depth: Int = 1, owner: String = "sample.Home", member: String = "root",
        vararg extra: Pair<String, Any>,
    ) = inspect(cache.root, ApkTool.VALUE_TRACE, data, "className" to owner, "memberName" to member,
        "section" to section, "depth" to depth, *extra)

    private fun JsonObject.source() = getValue("sources").jsonArray.single().jsonObject
    private fun JsonObject.callee() = getValue("callee").jsonObject

    @Test fun mapsWideRangeArgumentsAndReceiverToActualEntryWordsAcrossDex() {
        val items = trace(section = "arguments").rows()
        val argument = items.single { it.value("kind") == "argument" }
        assertEquals("classes.dex", argument.value("dex"))
        assertEquals("classes2.dex", argument.callee().value("dex"))
        assertEquals("(J)J", argument.callee().value("descriptor"))
        assertEquals("0", argument.value("address"))
        assertEquals("3", argument.value("register"))
        assertEquals("2", argument.value("width"))
        assertEquals("0", argument.value("parameterIndex"))
        assertEquals("3", argument.value("parameterRegister"))
        assertEquals("1", argument.source().value("parameterIndex"))
        assertEquals("2", items.single { it.value("kind") == "receiver" }.value("parameterRegister"))
        val nested = trace(section = "arguments", depth = 2).rows().single { it.value("depth") == "2" }
        assertEquals("pass", nested.callee().value("memberName"))
        assertEquals("0", nested.value("parameterRegister"))
        assertEquals("0", nested.value("register"))
        assertEquals("3", nested.source().value("register"))
    }

    @Test fun readsOnlySelectedBodiesDespiteAnOversizedUnrelatedStringAndAnUnrelatedLargeFrame() {
        val text = ImmutableStringEncodedValue("hidden-oversized-" + "X".repeat(1_277_441))
        val stub = cls("Lsample/Unused;", method("Lsample/Unused;", "tooBig", 2048, listOf(end)),
            fields = listOf(ImmutableField("Lsample/Unused;", "text", "Ljava/lang/String;", 25, text, emptySet(), emptySet())))
        val root = method(main, "root", 5, listOf(
            ImmutableInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, 2, 3, relay), end,
        ), listOf(worker, "J"))
        val sample = apk("classes.dex" to ValueTraceDex.large(dex(cls(main, root), stub)), "classes2.dex" to otherDex)
        val result = trace(sample, "arguments")
        val argument = result.rows().single { it.value("kind") == "argument" }
        assertEquals("2", result.value("dexDecoded"))
        assertEquals("2", result.value("decodedMethods"))
        assertEquals("false", result.value("budgetReached"))
        assertEquals("3", argument.value("parameterRegister"))
        assertEquals("2", argument.value("width"))
        assertEquals("1", argument.source().value("parameterIndex"))
        assertFalse(result.toString().contains("hidden-oversized-"))
        assertTrue(cache.root.listFiles().orEmpty().none { it.name.startsWith("apk-entry-") })
    }

    @Test fun mappedExceptionEdgesUseThePreThrowFrameAndOmitUnreachableInvokesBeyondPreview() {
        val consume = ImmutableMethodReference(main, "consume", listOf("I"), "V")
        val call = ImmutableInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, consume)
        val pad = List(DEX_PREVIEW_UNITS) { ImmutableInstruction10x(Opcode.NOP) }
        val code = pad + listOf(ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
            ImmutableInstruction23x(Opcode.DIV_INT, 0, 0, 2), end, ImmutableInstruction11x(Opcode.MOVE_EXCEPTION, 1),
            call, end, call, end)
        val handler = ImmutableExceptionHandler("Ljava/lang/ArithmeticException;", pad.size + 4)
        val root = method(main, "root", 3, code, listOf("I"), tries = listOf(ImmutableTryBlock(pad.size + 1, 2, listOf(handler))))
        val sample = apk("classes.dex" to ValueTraceDex.large(dex(cls(main, root, method(main, "consume", 1, listOf(end), listOf("I"))))))
        val page = trace(sample, "arguments")
        val row = page.rows().single()
        assertEquals("1", page.value("dexDecoded"))
        assertEquals("2", page.value("decodedMethods"))
        assertEquals((pad.size + 5).toString(), row.value("address"))
        assertEquals(pad.size.toString(), row.source().value("address"))
        assertEquals("false", row.value("unknown"))
    }

    @Test fun mismatchingOffsetsAndMalformedCodeCannotBecomeDecodedEvidence() {
        val table = requireNotNull(DexMethodTable.open(ByteBuffer.wrap(primary.copyOf()), DexMethodBudget()) {})
        val id = (0 until table.header.methods).single { table.identity(it)?.name == "root" }
        val position = table.methodPositions(setOf(id)) {}.getValue(id)
        val location = ValueLocation("classes.dex", id, MethodKey("sample.Home", "root", "(Lsample/Worker;J)J"))
        val reader = DexTraceReader(table) {}
        val bad = assertThrows(FlowStop::class.java) {
            reader.read(location, position, position.codeOffset + 4, { true }) {}
        }
        assertEquals("mismatched_code_offset", bad.reason)
        table.bytes.putInt(position.codeOffset + 12, Int.MAX_VALUE)
        val page = trace(apk("classes.dex" to ValueTraceDex.large(table.bytes.array())), "arguments")
        assertEquals("0", page.value("decodedMethods"))
        assertEquals("0", page.value("dexDecoded"))
        assertEquals("false", page.value("complete"))
        assertTrue(page.getValue("gaps").toString().contains("invalid_code"))
        assertTrue(page.rows().isEmpty())
    }

    @Test fun mappedReadPropagatesCancellationAndDeduplicatesExplicitTargets() {
        val query = requireNotNull(ApkQuery.parse(ApkTool.VALUE_TRACE, mapOf("path" to JsonPrimitive("~/workspace/demo.apk"),
            "className" to JsonPrimitive("sample.Home"), "memberName" to JsonPrimitive("root"))))
        val sample = cache.newFile().apply { writeBytes(apk("classes.dex" to ValueTraceDex.large(primary))) }
        val stop = CancellationException("cancel mapped entry")
        var remaining = Int.MAX_VALUE
        val study = ApkStudy(query, sample, "mapped-cancellation", sample.path, emptyMap()) { if (--remaining == 0) throw stop }
        val part = study.parts.single()
        val id = (0 until part.count).single { part.method(it).name == "root" }
        val root = ValueLocation(part.dex, id, part.method(id))
        remaining = 10
        assertSame(stop, assertThrows(CancellationException::class.java) { ValueDecoder(study).decode(listOf(root)) {} })
        assertTrue(cache.root.listFiles().orEmpty().none { it.name.startsWith("apk-entry-") })
        remaining = Int.MAX_VALUE
        val decoder = ValueDecoder(study)
        val accepted = mutableListOf<ValueLocation>()
        repeat(2) { decoder.decode(listOf(root, root)) { body -> accepted.add(body.location) } }
        assertEquals(listOf(root), accepted)
        assertEquals("1", study.page.result(study.hash).value("decodedMethods"))
    }

    @Test fun followsReturnSourcesThroughMoveResultAndDoesNotCrossOverloads() {
        val (outer, inner) = trace(section = "returns", depth = 2).rows()
        assertEquals("5", outer.value("returnAddress"))
        assertEquals("3", outer.value("resultAddress"))
        assertEquals("1", outer.source().value("producerAddress"))
        assertEquals("2", inner.value("depth"))
        assertEquals("pass", inner.callee().value("memberName"))
        assertEquals("parameter", inner.source().value("kind"))
        val selected = trace(bytes, "returns", 1, "sample.Worker", "relay", "descriptor" to "(I)I").rows().single()
        assertEquals("narrow", selected.value("memberName"))
        assertEquals("(I)I", selected.value("rootDescriptor"))
        val all = trace(bytes, "returns", 1, "sample.Worker", "relay").rows()
        assertEquals(setOf("(I)I", "(J)J"), all.map { it.value("rootDescriptor") }.toSet())
        assertTrue(all.none { it.value("memberName") == "narrow" && it.value("rootDescriptor") != "(I)I" })
    }

    @Test fun pairsFieldsByExactOwnerNameAndTypeWithoutClaimingAnOrder() {
        val write = trace(section = "fields").rows().single()
        assertEquals("field_write", write.value("kind"))
        assertEquals("4", write.value("address"))
        assertEquals("0", write.source().value("producerAddress"))
        assertEquals("order_unknown", write.value("uncertainty"))
        assertEquals("J", write.getValue("field").jsonObject.value("descriptor"))
        val read = write.getValue("related").jsonObject
        assertEquals("read", read.value("memberName"))
        assertEquals("0", read.value("address"))
        assertEquals("classes2.dex", read.value("dex"))
        val back = trace(bytes, "fields", 1, "sample.Worker", "read").rows().single()
        assertEquals("field_read", back.value("kind"))
        assertEquals("root", back.getValue("related").jsonObject.value("memberName"))
    }

    @Test fun retainsCfgAlternativesAndHidesLiteralsUnreachableCallsAndInvalidResults() {
        val string = "Ljava/lang/String;"
        val consume = ImmutableMethodReference(main, "consume", listOf(string), "V")
        val call = ImmutableInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, consume)
        val sample = apk("classes.dex" to dex(cls(main,
            method(main, "root", 2, listOf(
                ImmutableInstruction21t(Opcode.IF_EQZ, 1, 5),
                ImmutableInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("hidden-sample-a")),
                ImmutableInstruction10t(Opcode.GOTO, 3),
                ImmutableInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("hidden-sample-b")),
                call, ImmutableInstruction11x(Opcode.MOVE_RESULT, 0), end, call, end,
            ), listOf("I")),
            method(main, "consume", 1, listOf(end), listOf(string)),
        )))
        val result = trace(sample)
        val item = result.rows().single()
        assertEquals("7", item.value("address"))
        assertEquals("true", item.value("ambiguous"))
        assertEquals(setOf("2", "5"), item.getValue("sources").jsonArray.map { it.jsonObject.value("address") }.toSet())
        assertFalse(result.toString().contains("hidden-sample"))
        assertTrue(result.value("complete") == "false")
        assertTrue(result.getValue("gaps").toString().contains("unknown_result"))
    }

    @Test fun doesNotPropagateAnOverwrittenFormalOrGuessBetweenDuplicateBodies() {
        val sample = apk("classes.dex" to dex(cls(main,
            method(main, "root", 1, listOf(
                ImmutableInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, ImmutableMethodReference(main, "overwrite", listOf("I"), "V")), end,
            ), listOf("I")),
            method(main, "overwrite", 1, listOf(ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                ImmutableInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, ImmutableMethodReference(main, "unused", listOf("I"), "V")), end,
            ), listOf("I")),
            method(main, "unused", 1, listOf(end), listOf("I")),
        )))
        assertEquals("overwrite", trace(sample, "arguments", 4).rows().single().callee().value("memberName"))
        val duplicate = trace(apk("classes.dex" to primary, "classes2.dex" to otherDex, "classes3.dex" to otherDex), "arguments")
        assertTrue(duplicate.getValue("gaps").toString().contains("ambiguous_definition"))
        assertTrue(duplicate.rows().all { "parameterRegister" !in it && "dex" !in it.callee() })
    }

    @Test fun boundsLargeFramesAndPropagatesCancellation() {
        val large = apk("classes.dex" to dex(cls(main, method(main, "root", 2048, listOf(end)))))
        val page = trace(large)
        assertEquals("true", page.value("budgetReached"))
        assertTrue(page.rows().isEmpty())
        val query = requireNotNull(ApkQuery.parse(ApkTool.VALUE_TRACE, mapOf("path" to JsonPrimitive("~/workspace/demo.apk"),
            "className" to JsonPrimitive("sample.Home"), "memberName" to JsonPrimitive("root"))))
        val stop = CancellationException("cancel")
        val study = ApkStudy(query, cache.newFile().apply { writeBytes(bytes) }, "unused", "", emptyMap()) { throw stop }
        assertSame(stop, assertThrows(CancellationException::class.java) { study.valueTrace() })
    }
}
