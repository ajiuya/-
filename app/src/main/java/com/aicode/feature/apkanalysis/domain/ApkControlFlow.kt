package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.dexbacked.DexBackedMethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.PayloadInstruction
import com.android.tools.smali.dexlib2.iface.instruction.SwitchPayload
import com.android.tools.smali.dexlib2.iface.instruction.formats.UnknownInstruction
import java.io.File
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class FlowEdge(val from: Int, val to: Int, val kind: String, val key: Int? = null, val exception: String? = null)
internal data class FlowBlock(val start: Int, val last: Int, val end: Int, val opcode: String)
internal data class FlowHandler(val target: Int, val type: String)
internal class MethodFlow(
    val blocks: List<FlowBlock>,
    val edges: List<FlowEdge>,
    val code: DexBackedMethodImplementation,
    val instructions: Map<Int, Instruction>,
    private val handlers: Array<List<FlowHandler>?>,
) {
    fun handlersAt(pc: Int, instruction: Instruction): List<FlowHandler> {
        if (!instruction.opcode.canThrow()) return emptyList()
        val dispatch = if (instruction.opcode == Opcode.MONITOR_EXIT) pc + instruction.codeUnits else pc
        return handlers.getOrNull(dispatch).orEmpty()
    }
}

internal fun ApkReport.methodFlow(
    file: File, request: ApkQuery, checkpoint: () -> Unit, unknownOpcode: (Int) -> Nothing = { throw InvalidApk() },
): MethodFlow {
    val entry = archive.dex.singleOrNull { it.file.path == request.dex } ?: throw ApkEntryMissing()
    val bytes = ZipFile(file).use { it.readAnalysisDex(entry, checkpoint) }
    return try {
        val cls = DexBackedDexFile(null, bytes).classes.firstOrNull {
            checkpoint()
            it.type == request.className!!.dexDescriptor()
        } ?: throw ApkEntryMissing()
        val method = cls.methods.firstOrNull { checkpoint(); it.methodIndex == request.methodIndex } ?: throw ApkEntryMissing()
        val body = method.implementation ?: throw ApkEntryMissing()
        buildFlow(body, checkpoint, unknownOpcode)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        throw ApkDecodeFailed()
    }
}

internal fun ApkReport.controlFlow(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val page = ApkPage(request)
    val graph = methodFlow(file, request, checkpoint)
    val blocks = graph.blocks
    val edges = graph.edges
    if (request.section == "edges") for (edge in edges) {
        if (!page.add { buildJsonObject {
            put("from", edge.from)
            put("to", edge.to)
            put("kind", edge.kind)
            put("backward", edge.to <= edge.from)
            if (edge.key != null) put("case", edge.key)
            if (edge.exception != null) put("exception", edge.exception)
        } }) break
    } else for (block in blocks) {
        if (!page.add { buildJsonObject {
            put("start", block.start)
            put("endExclusive", block.end)
            put("lastAddress", block.last)
            put("lastOpcode", block.opcode)
        } }) break
    }
    return buildJsonObject {
        put("sha256", sha256)
        put("dex", request.dex)
        put("className", request.className)
        put("methodIndex", request.methodIndex)
        put("section", request.section)
        put("addressUnit", "code_unit")
        put("blocks", blocks.size)
        put("edges", edges.size)
        put("backwardBranches", edges.count { it.to <= it.from && it.kind != "exception" })
        put("items", page.items)
        put("nextOffset", page.nextOffset)
        put("complete", page.nextOffset == null)
    }
}

internal fun buildFlow(code: DexBackedMethodImplementation, checkpoint: () -> Unit, unknownOpcode: (Int) -> Nothing): MethodFlow {
    val length = code.instructionsSize
    if (length !in 1..32768 || code.tryBlocks.size > 1024) throw ApkLimitExceeded()
    val instructions = linkedMapOf<Int, Instruction>()
    var pc = 0
    for (instruction in code.instructions) {
        if (instructions.size % 256 == 0) checkpoint()
        if (instruction is UnknownInstruction) unknownOpcode(pc)
        if (instruction.codeUnits !in 1..length - pc) throw InvalidApk()
        instructions[pc] = instruction
        pc += instruction.codeUnits
    }
    if (pc != length || instructions[0] is PayloadInstruction) throw InvalidApk()
    val leaders = sortedSetOf(0)
    val branches = mutableMapOf<Int, MutableList<FlowEdge>>()
    var branchCount = 0
    fun leader(at: Int) {
        if (instructions[at] == null || instructions[at] is PayloadInstruction) throw InvalidApk()
        leaders.add(at)
        if (leaders.size > 4096) throw ApkLimitExceeded()
    }
    for ((index, record) in instructions.entries.withIndex()) {
        if (index % 128 == 0) checkpoint()
        val (at, instruction) = record
        val next = at + instruction.codeUnits
        val op = instruction.opcode
        fun branch(offset: Int, kind: String, key: Int? = null) {
            if (++branchCount > 8192) throw ApkLimitExceeded()
            val target = at + offset
            leader(target)
            branches.getOrPut(at) { mutableListOf() }.add(FlowEdge(at, target, kind, key))
        }
        if (instruction is OffsetInstruction) {
            val offset = instruction.codeOffset
            when (op) {
                Opcode.PACKED_SWITCH, Opcode.SPARSE_SWITCH -> {
                    val table = instructions[at + offset] as? SwitchPayload ?: throw InvalidApk()
                    if ((at + offset) % 2 != 0 || (op == Opcode.PACKED_SWITCH) != (table.opcode == Opcode.PACKED_SWITCH_PAYLOAD)) throw InvalidApk()
                    for (item in table.switchElements) branch(item.offset, "case", item.key)
                }
                Opcode.FILL_ARRAY_DATA -> if ((at + offset) % 2 != 0 || instructions[at + offset]?.opcode != Opcode.ARRAY_PAYLOAD) throw InvalidApk()
                else -> {
                    if (offset == 0 && op != Opcode.GOTO_32) throw InvalidApk()
                    branch(offset, if (op.canContinue()) "true" else "goto")
                }
            }
        }
        if (next < length && instructions[next] !is PayloadInstruction && (instruction is PayloadInstruction ||
                !op.canContinue() || instruction is OffsetInstruction && op != Opcode.FILL_ARRAY_DATA)) leader(next)
    }
    val handlers = arrayOfNulls<List<FlowHandler>>(length)
    var handlerCount = 0
    var previousEnd = 0
    for (block in code.tryBlocks) {
        checkpoint()
        val start = block.startCodeAddress
        val end = start + block.codeUnitCount
        if (start < previousEnd || end <= start || end > length) throw InvalidApk()
        previousEnd = end
        leader(start)
        if (end != length && instructions[end] !is PayloadInstruction) leader(end)
        val catches = mutableListOf<FlowHandler>()
        for (handler in block.exceptionHandlers) {
            if (++handlerCount > 2048) throw ApkLimitExceeded()
            leader(handler.handlerCodeAddress)
            val type = handler.exceptionType ?: "catch_all"
            if (type.length > 512) throw ApkLimitExceeded()
            catches.add(FlowHandler(handler.handlerCodeAddress, type))
        }
        handlers.fill(catches, start, end)
    }
    val blocks = mutableListOf<FlowBlock>()
    val edges = mutableListOf<FlowEdge>()
    val graph = MethodFlow(blocks, edges, code, instructions, handlers)
    for (start in leaders) {
        checkpoint()
        var address = start
        val blockHandlers = linkedSetOf<FlowHandler>()
        var previousHandlers: List<FlowHandler> = emptyList()
        while (true) {
            val instruction = instructions.getValue(address)
            val next = address + instruction.codeUnits
            val op = instruction.opcode
            val active = graph.handlersAt(address, instruction)
            if (active.isNotEmpty() && active !== previousHandlers) {
                blockHandlers.addAll(active)
                previousHandlers = active
            }
            if (next < length && next !in leaders && instructions[next] !is PayloadInstruction) {
                address = next
                continue
            }
            blocks.add(FlowBlock(start, address, next, op.toString()))
            branches[address]?.forEach { edges.add(it.copy(from = start)) }
            if (op.canContinue()) {
                val kind = when {
                    op == Opcode.PACKED_SWITCH || op == Opcode.SPARSE_SWITCH -> "default"
                    instruction is OffsetInstruction && op != Opcode.FILL_ARRAY_DATA -> "false"
                    else -> "fallthrough"
                }
                if (next in leaders) edges.add(FlowEdge(start, next, kind))
                else if (op != Opcode.NOP || instructions[next] !is PayloadInstruction) throw InvalidApk()
            }
            for ((target, type) in blockHandlers) {
                edges.add(FlowEdge(start, target, "exception", exception = type))
            }
            if (edges.size > 8192) throw ApkLimitExceeded()
            break
        }
    }
    return graph
}
