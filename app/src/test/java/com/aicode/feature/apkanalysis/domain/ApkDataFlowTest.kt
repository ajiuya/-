package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.DexCodeFixture.dexCode
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableExceptionHandler
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.ImmutableTryBlock
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction12x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21s
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction23x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkDataFlowTest {
    @get:Rule val cache = TemporaryFolder()
    private val owner = "Lcom/example/Owner;"

    private fun apk(dex: ByteArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(dex)
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }

    private fun sample(vararg code: Int, registers: Int = 2) = apk(dexCode(
        insns = code, registers = registers, methodAccessFlags = 9,
    ).bytes)

    private fun typed(
        words: Int, argument: String, returns: String, instructions: List<Instruction>, tries: List<ImmutableTryBlock> = emptyList(),
    ): ByteArray {
        val code = ImmutableMethodImplementation(words, instructions, tries, emptyList())
        val method = ImmutableMethod(owner, "target", listOf(ImmutableMethodParameter(argument, emptySet(), null)),
            returns, 9, emptySet(), emptySet(), code)
        val cls = ImmutableClassDef(owner, 1, "Ljava/lang/Object;", emptyList(), null, emptyList(), emptyList(), listOf(method))
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), listOf(cls)))
        return apk(store.data)
    }

    private fun read(
        bytes: ByteArray, section: String = "definitions", address: Int? = null, register: Int? = null,
        offset: Int = 0, limit: Int = 20, tool: ApkTool = ApkTool.DATA_FLOW, checkpoint: () -> Unit = {},
    ): JsonObject {
        val args = mutableMapOf(
            "path" to JsonPrimitive("~/workspace/demo.apk"), "dex" to JsonPrimitive("classes.dex"),
            "className" to JsonPrimitive("com.example.Owner"), "methodIndex" to JsonPrimitive(0),
            "expectedSha256" to JsonPrimitive(MessageDigest.getInstance("SHA-256").digest(bytes).digestHex()),
            "section" to JsonPrimitive(section), "offset" to JsonPrimitive(offset), "limit" to JsonPrimitive(limit),
        )
        if (address != null) args["address"] = JsonPrimitive(address)
        if (register != null) args["register"] = JsonPrimitive(register)
        val query = requireNotNull(ApkQuery.parse(tool, args))
        return query.inspect(cache.root, { bytes.inputStream() }, checkpoint) { null }
    }

    private fun JsonObject.rows(key: String = "items") = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.item() = rows().single()
    private fun JsonObject.sources() = rows("reachingDefinitions").map { it.getValue("address") }.toSet()

    @Test fun distinguishesReceiverParametersAndReadsBeforeWrites() {
        val bytes = apk(dexCode(insns = intArrayOf(0x1007, 0x2001, 0x20b0, 0x0001, 0x000e), registers = 3, ins = 2).bytes)
        val first = read(bytes, limit = 2)
        assertEquals(JsonPrimitive(6), first["matched"])
        assertEquals(JsonPrimitive(2), first["nextOffset"])
        assertEquals(JsonPrimitive(false), first["complete"])
        val (receiver, parameter) = first.rows()
        assertEquals(JsonNull, receiver["address"])
        assertEquals(JsonPrimitive("receiver"), receiver["kind"])
        assertEquals(JsonPrimitive(1), receiver["register"])
        assertEquals(JsonPrimitive(0), receiver.rows("uses").single()["address"])
        assertEquals(JsonPrimitive("parameter"), parameter["kind"])
        assertEquals(JsonPrimitive(0), parameter["parameterIndex"])
        assertEquals(JsonPrimitive(2), parameter["register"])
        assertEquals(listOf(1, 2).map { JsonPrimitive(it) }, parameter.rows("uses").map { it["address"] })
        val writes = read(bytes, offset = 2)
        assertEquals(JsonPrimitive(true), writes["complete"])
        assertEquals((0..3).map { JsonPrimitive(it) }, writes.rows().map { it["address"] })
        assertEquals(setOf(JsonPrimitive(1)), read(bytes, "uses", 2, 0).item().sources())
        assertEquals(setOf(JsonPrimitive(2)), read(bytes, "uses", 3).item().sources())
        assertTrue(read(bytes, address = 0, register = 1).rows().isEmpty())
    }

    @Test fun mergesBothPathsAndBackEdgesWithoutInventingSources() {
        val branch = sample(0x0138, 4, 0x1012, 0x0228, 0x2012, 0x0101, 0x000e)
        val joined = read(branch, "uses", 5)
        assertEquals(setOf(JsonPrimitive(2), JsonPrimitive(4)), joined.item().sources())
        assertEquals(JsonPrimitive(true), joined.item()["ambiguous"])
        assertEquals(JsonPrimitive(false), joined.item()["unknown"])
        assertEquals(JsonPrimitive(true), joined["analysisComplete"])
        val loop = sample(0x0012, 0x00d8, 0x0100, 0x1034, 0xfffe, 0x000e)
        assertEquals(setOf(JsonPrimitive(0), JsonPrimitive(1)), read(loop, "uses", 1).item().sources())
        assertEquals(JsonPrimitive(2), read(loop, address = 1).item()["useCount"])
        val missing = read(sample(0x0138, 3, 0x1012, 0x0101, 0x000e), "uses", 3)
        assertEquals(JsonPrimitive(true), missing.item()["unknown"])
        assertEquals(setOf(JsonPrimitive(2)), missing.item().sources())
        assertEquals(JsonPrimitive(false), missing["complete"])
        assertTrue(read(sample(0x0228, 0x0012, 0x000e), address = 1).rows().isEmpty())
    }

    @Test fun switchIncludesDefaultAndDoesNotPresentCappedSourcesAsExhaustive() {
        fun joined(count: Int): JsonObject {
            val end = 3 + 2 * count
            val words = mutableListOf(0x012b, end + 3, 0)
            repeat(count) {
                words.add(0x0012)
                words.add(((end - words.size) shl 8) or 0x28)
            }
            words.addAll(listOf(0x0101, 0x000e, 0x0000, 0x0100, count - 1, 0, 0))
            repeat(count - 1) { words.addAll(listOf(5 + 2 * it, 0)) }
            return read(sample(*words.toIntArray()), "uses", end)
        }
        val full = joined(12)
        assertEquals((3..25 step 2).map { JsonPrimitive(it) }.toSet(), full.item().sources())
        assertEquals(JsonPrimitive(true), full["analysisComplete"])
        val capped = joined(13)
        assertTrue(capped.rows().isEmpty())
        assertTrue(capped.getValue("issues").jsonArray.contains(JsonPrimitive("reaching_limit")))
        assertEquals(JsonPrimitive(true), capped["budgetReached"])
        assertEquals(JsonPrimitive(false), capped["complete"])
    }

    @Test fun handlerReceivesEachThrowingInputButNotItsDestination() {
        val bytes = typed(3, "I", "I", listOf(
            ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
            ImmutableInstruction23x(Opcode.DIV_INT, 0, 0, 2),
            ImmutableInstruction11n(Opcode.CONST_4, 0, 2),
            ImmutableInstruction23x(Opcode.DIV_INT, 0, 0, 2),
            ImmutableInstruction11x(Opcode.RETURN, 0),
            ImmutableInstruction11x(Opcode.MOVE_EXCEPTION, 1),
            ImmutableInstruction11x(Opcode.RETURN, 0),
        ), listOf(ImmutableTryBlock(1, 5, listOf(ImmutableExceptionHandler("Ljava/lang/ArithmeticException;", 7)))))
        assertEquals(setOf(JsonPrimitive(4)), read(bytes, "uses", 6).item().sources())
        assertEquals(setOf(JsonPrimitive(0), JsonPrimitive(3)), read(bytes, "uses", 8).item().sources())
        val exception = read(bytes, address = 7).item()
        assertEquals(JsonPrimitive("exception"), exception["kind"])
        assertEquals(JsonPrimitive(false), exception["unknown"])
    }

    private fun exceptionEdges(bytes: ByteArray) = read(bytes, "edges", tool = ApkTool.CONTROL_FLOW).rows()
        .filter { it["kind"] == JsonPrimitive("exception") }
        .map { it.getValue("from").jsonPrimitive.content.toInt() to it.getValue("to").jsonPrimitive.content.toInt() }

    @Test fun synchronizedCleanupDoesNotCatchItsOwnMonitorExitAtTryEnd() {
        val bytes = typed(3, "Ljava/lang/Object;", "I", listOf(
            ImmutableInstruction21s(Opcode.CONST_16, 0, 1),
            ImmutableInstruction11x(Opcode.MONITOR_ENTER, 2),
            ImmutableInstruction23x(Opcode.DIV_INT, 0, 0, 0),
            ImmutableInstruction11n(Opcode.CONST_4, 0, 2),
            ImmutableInstruction11x(Opcode.MONITOR_EXIT, 2),
            ImmutableInstruction11x(Opcode.RETURN, 0),
            ImmutableInstruction11x(Opcode.MOVE_EXCEPTION, 1),
            ImmutableInstruction11x(Opcode.MONITOR_EXIT, 2),
            ImmutableInstruction11x(Opcode.THROW, 1),
        ), listOf(ImmutableTryBlock(3, 7, listOf(ImmutableExceptionHandler(null, 8)))))
        assertEquals(listOf(3 to 8), exceptionEdges(bytes))
        assertEquals(setOf(JsonPrimitive(8)), read(bytes, "uses", 10).item().sources())
        assertEquals(setOf(JsonNull), read(bytes, "uses", 9).item().sources())
    }

    @Test fun throwingSitesInOneBlockSendOnlyTheirOwnInputsToAdjacentHandlers() {
        val bytes = typed(3, "[I", "I", listOf(
            ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
            ImmutableInstruction11x(Opcode.MONITOR_ENTER, 2),
            ImmutableInstruction12x(Opcode.ARRAY_LENGTH, 0, 2),
            ImmutableInstruction11x(Opcode.MONITOR_EXIT, 2),
            ImmutableInstruction11x(Opcode.RETURN, 0),
            ImmutableInstruction11x(Opcode.MOVE_EXCEPTION, 1),
            ImmutableInstruction11x(Opcode.MONITOR_EXIT, 2),
            ImmutableInstruction11x(Opcode.RETURN, 0),
            ImmutableInstruction11x(Opcode.MOVE_EXCEPTION, 1),
            ImmutableInstruction11x(Opcode.RETURN, 0),
        ), listOf(
            ImmutableTryBlock(2, 2, listOf(ImmutableExceptionHandler(null, 5))),
            ImmutableTryBlock(4, 1, listOf(ImmutableExceptionHandler(null, 8))),
        ))
        assertEquals(listOf(2 to 5, 2 to 8), exceptionEdges(bytes))
        assertEquals(setOf(JsonPrimitive(0)), read(bytes, "uses", 7).item().sources())
        val afterExit = read(bytes, "uses", 9)
        assertEquals(setOf(JsonPrimitive(2)), afterExit.item().sources())
        assertEquals(JsonPrimitive(false), afterExit["ambiguous"])
        assertEquals(JsonPrimitive(true), afterExit["complete"])
    }

    @Test fun followsWideArgumentsResultsAndReturnsAcrossBothWords() {
        val callee = ImmutableMethodReference(owner, "twice", listOf("J"), "J")
        val bytes = typed(4, "J", "J", listOf(
            ImmutableInstruction3rc(Opcode.INVOKE_STATIC_RANGE, 2, 2, callee),
            ImmutableInstruction11x(Opcode.MOVE_RESULT_WIDE, 0),
            ImmutableInstruction11x(Opcode.RETURN_WIDE, 0),
        ))
        val argument = read(bytes, "uses", 0, 3).item()
        assertEquals(JsonPrimitive(2), argument["width"])
        assertEquals(JsonPrimitive(2), argument["register"])
        assertEquals(JsonPrimitive("parameter"), argument.rows("reachingDefinitions").single()["kind"])
        val result = read(bytes, address = 3, register = 1)
        assertEquals(JsonPrimitive(true), result["complete"])
        assertEquals(JsonPrimitive(0), result.item()["producerAddress"])
        assertEquals(JsonPrimitive("return"), result.item().rows("uses").single()["kind"])
        assertEquals(setOf(JsonPrimitive(3)), read(bytes, "uses", 4, 1).item().sources())
        assertTrue(read(bytes, "uses", 1).rows().isEmpty())
    }

    @Test fun respectsSingleWordShiftAndRejectsSplitPairs() {
        val bytes = typed(3, "I", "J", listOf(
            ImmutableInstruction21s(Opcode.CONST_WIDE_16, 0, 1),
            ImmutableInstruction12x(Opcode.SHL_LONG_2ADDR, 0, 2),
            ImmutableInstruction11x(Opcode.RETURN_WIDE, 0),
        ))
        val shift = read(bytes, "uses", 2)
        assertEquals(listOf(JsonPrimitive(2), JsonPrimitive(1)), shift.rows().map { it["width"] })
        assertEquals(JsonPrimitive(true), shift["complete"])
        val split = read(sample(0x0016, 1, 0x1112, 0x0204, 0x000e, registers = 4), "uses", 3)
        assertTrue(split.item().sources().isEmpty())
        assertEquals(JsonPrimitive(true), split.item()["unknown"])
        assertEquals(JsonPrimitive(false), split["analysisComplete"])
        assertThrows(InvalidApk::class.java) { read(sample(0x0116, 1, 0x000e)) }
    }

    @Test fun readsPackedInvokeArgumentsAndDoesNotFabricateAVoidResult() {
        val bytes = apk(dexCode(insns = intArrayOf(0x1071, 0, 1, 0x000a, 0x000e), methodAccessFlags = 9, outs = 1).bytes)
        val argument = read(bytes, "uses", 0).item()
        assertEquals(JsonPrimitive("argument"), argument["kind"])
        assertEquals(JsonPrimitive(1), argument["register"])
        assertEquals(setOf(JsonNull), argument.sources())
        val result = read(bytes, address = 3).item()
        assertEquals(JsonPrimitive(true), result["unknown"])
        assertNull(result["producerAddress"])
    }

    @Test fun incompleteWritesNeverLeakAnOlderDefinition() {
        val orphan = read(sample(0x0012, 0x000a, 0x0101, 0x000e), "uses", 2)
        assertEquals(setOf(JsonPrimitive(1)), orphan.item().sources())
        assertEquals(JsonPrimitive(true), orphan.item()["unknown"])
        assertEquals(JsonPrimitive(true), orphan["unknownWrites"])
        assertEquals(JsonPrimitive(false), orphan["complete"])
        val unsupported = read(sample(0x0012, 0x003e, 0x0101, 0x000e))
        assertEquals(JsonPrimitive(1), unsupported["stoppedAt"])
        assertEquals(JsonPrimitive(true), unsupported["unknownWrites"])
        assertEquals(JsonPrimitive(false), unsupported["complete"])
        assertTrue(unsupported.rows().isEmpty())
    }

    @Test fun boundsFramesSitesAndEncodedPages() {
        val huge = read(sample(0x000e, registers = 0xffff))
        assertEquals(JsonPrimitive(true), huge["budgetReached"])
        assertEquals(JsonPrimitive(false), huge["complete"])
        val dense = read(sample(*(IntArray(16_385) { 0x0012 } + 0x000e)))
        assertTrue(dense.getValue("issues").jsonArray.contains(JsonPrimitive("site_limit")))
        assertTrue(dense.rows().isEmpty())
        val bytes = sample(*(IntArray(20 * 26) { if (it % 26 == 0) 0x0012 else 0x0101 } + 0x000e))
        val page = read(bytes, register = 0)
        assertTrue(page.toString().toByteArray().size <= 64 * 1024)
        assertEquals(JsonPrimitive(20), page["matched"])
        assertEquals(JsonPrimitive(true), page["budgetReached"])
        assertEquals(JsonPrimitive(true), page.rows().first()["truncated"])
        assertEquals(JsonPrimitive(25), page.rows().first()["useCount"])
        val next = page.getValue("nextOffset").jsonPrimitive.content.toInt()
        assertTrue(next in 1..19)
        assertEquals(JsonPrimitive(26 * next), read(bytes, register = 0, offset = next).rows().first()["address"])
    }

    @Test fun cancellationEscapesAndSnapshotIsRemoved() {
        val stop = CancellationException("cancel analysis")
        var calls = 0
        val bytes = sample(*(IntArray(8192) + 0x000e))
        assertSame(stop, assertThrows(CancellationException::class.java) {
            read(bytes) { if (++calls == 120) throw stop }
        })
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }
}
