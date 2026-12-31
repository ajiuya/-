package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.dexbacked.instruction.DexBackedInstruction
import com.android.tools.smali.dexlib2.dexbacked.raw.CodeItem
import com.android.tools.smali.dexlib2.iface.instruction.DualReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodProtoReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MAX_FRAME_WORDS = 1024
private const val MAX_STATE_CELLS = 98_304
private const val MAX_FLOW_SITES = 16_384
private const val MAX_REACHING = 12
private const val MAX_USE_PREVIEW = 24
private const val MAX_FLOW_WORK = 2_000_000
private const val UNDEFINED = -1

internal class FlowStop(val reason: String, val address: Int? = null) : IOException()

internal class RegisterSite(
    val address: Int?, val register: Int, val width: Int, val kind: String,
    val operand: Int? = null, val parameter: Int? = null, val producer: Int? = null,
    var unknown: Boolean = false,
) {
    var ambiguous = unknown
    var useCount = 0
    val links = mutableListOf<RegisterSite>()

    fun matches(request: ApkQuery) = (request.address == null || request.address == address) &&
        (request.register == null || request.register in register until register + width)
}

internal class RegisterFlow(private val graph: MethodFlow, private val checkpoint: () -> Unit) {
    private val words = graph.code.registerCount
    private val length = graph.code.instructionsSize
    private val blocks = graph.blocks.associateBy { it.start }
    private val incoming = graph.edges.groupBy { it.to }
    private val outgoing = graph.edges.groupBy { it.from }
    private val writes = arrayOfNulls<IntArray>(length)
    private val entries = arrayOfNulls<Array<IntArray>>(length)
    private val writesBySite = mutableListOf<RegisterSite>()
    private val readsBySite = mutableListOf<RegisterSite>()
    val definitions: List<RegisterSite> get() = writesBySite
    val uses: List<RegisterSite> get() = readsBySite
    private var work = MAX_FLOW_WORK
    private var typeChars = 262_144
    private var previous = -1
    private var result: Char? = null
    var reachableBlocks = 0
        private set
    val issues = linkedSetOf<String>()
    var ambiguous = false
        private set
    var unknownWrites = false
        private set

    private fun charge(amount: Int = 1) {
        if (work / 512 != (work - amount) / 512) checkpoint()
        work -= amount
        if (work < 0) throw FlowStop("work_limit")
    }

    private fun typeKind(type: CharSequence): Char {
        typeChars -= type.length
        if (typeChars < 0) throw FlowStop("signature_limit")
        return when {
            type.startsWith('L') || type.startsWith('[') -> 'L'
            type.length != 1 -> throw InvalidApk()
            type[0] == 'D' || type[0] == 'J' -> 'J'
            type[0] == 'V' -> 'V'
            type[0] in "ZBSCIF" -> 'I'
            else -> throw InvalidApk()
        }
    }

    private fun width(type: CharSequence): Int = when (typeKind(type)) {
        'J' -> 2
        'V' -> throw InvalidApk()
        else -> 1
    }

    private fun add(site: RegisterSite, write: Boolean) {
        if (site.register < 0 || site.register + site.width > words) throw InvalidApk()
        if (definitions.size + uses.size >= MAX_FLOW_SITES) throw FlowStop("site_limit", site.address)
        if (write) {
            if (site.unknown) unknownWrites = true
            if (site.address != null) writes[site.address] = intArrayOf(definitions.size)
            writesBySite.add(site)
        } else readsBySite.add(site)
    }

    private fun parameters() {
        val method = graph.code.method
        val start = (graph.instructions.getValue(0) as DexBackedInstruction).instructionStart
        val ins = graph.code.dexFile.dataBuffer.readUshort(start - CodeItem.INSTRUCTION_START_OFFSET + CodeItem.INS_OFFSET)
        if (ins > words) throw InvalidApk()
        val receiver = !AccessFlags.STATIC.isSet(method.accessFlags)
        val types = method.parameterTypes
        if (types.size !in 0..512) throw FlowStop("signature_limit")
        val widths = IntArray(types.size) { i ->
            if (i % 64 == 0) checkpoint()
            width(types[i])
        }
        if (widths.sum() + (if (receiver) 1 else 0) != ins) {
            issues.add("unknown_parameters")
            unknownWrites = true
            return
        }
        var register = words - ins
        if (receiver) add(RegisterSite(null, register++, 1, "receiver"), true)
        for ((i, width) in widths.withIndex()) {
            add(RegisterSite(null, register, width, "parameter", parameter = i), true)
            register += width
        }
    }

    private fun arguments(pc: Int, instruction: Instruction): Char? {
        val registers = when (instruction) {
            is FiveRegisterInstruction -> {
                if (instruction.registerCount > 5) throw InvalidApk()
                intArrayOf(instruction.registerC, instruction.registerD, instruction.registerE, instruction.registerF,
                    instruction.registerG).copyOf(instruction.registerCount)
            }
            is RegisterRangeInstruction -> IntArray(instruction.registerCount) { instruction.startRegister + it }
            else -> throw FlowStop("unknown_opcode", pc)
        }
        val op = instruction.opcode
        if (op == Opcode.FILLED_NEW_ARRAY || op == Opcode.FILLED_NEW_ARRAY_RANGE) {
            for ((i, reg) in registers.withIndex()) add(RegisterSite(pc, reg, 1, "element", i), false)
            return 'L'
        }
        val ref = when {
            op == Opcode.INVOKE_CUSTOM || op == Opcode.INVOKE_CUSTOM_RANGE -> null
            instruction is DualReferenceInstruction -> instruction.reference2
            else -> (instruction as ReferenceInstruction).reference
        }
        val types: List<CharSequence>? = when (ref) {
            is MethodProtoReference -> ref.parameterTypes
            is MethodReference -> ref.parameterTypes
            else -> null
        }
        if (types != null && types.size !in 0..512) throw FlowStop("signature_limit", pc)
        val receiver = op != Opcode.INVOKE_STATIC && op != Opcode.INVOKE_STATIC_RANGE
        val sizes = if (types == null) null else IntArray(types.size + (if (receiver) 1 else 0)) { i ->
            if (i % 64 == 0) checkpoint()
            if (receiver && i == 0) 1 else width(types[if (receiver) i - 1 else i])
        }
        if (sizes == null || sizes.sum() != registers.size) {
            issues.add("unknown_arguments")
            ambiguous = true
            for ((i, reg) in registers.withIndex()) add(RegisterSite(pc, reg, 1, "argument_word", i, unknown = true), false)
            return null
        }
        var at = 0
        for ((i, size) in sizes.withIndex()) {
            val register = registers[at]
            if (size == 2 && registers[at + 1] != register + 1) throw InvalidApk()
            add(RegisterSite(pc, register, size, if (receiver && i == 0) "instance" else "argument", i), false)
            at += size
        }
        return when (ref) {
            is MethodProtoReference -> typeKind(ref.returnType)
            is MethodReference -> typeKind(ref.returnType)
            else -> null
        }
    }

    private fun decode(pc: Int, instruction: Instruction) {
        val op = instruction.opcode
        val value = graph.code.dexFile.opcodes.getOpcodeValue(op)?.toInt() ?: throw FlowStop("unknown_opcode", pc)
        if (op.odexOnly() || dexOpcode(value, "040") == null) throw FlowStop("unknown_opcode", pc)
        if (instruction is OneRegisterInstruction) {
            val reg = instruction.registerA
            val wide = op.setsWideRegister() || op == Opcode.RETURN_WIDE || op == Opcode.APUT_WIDE ||
                op == Opcode.IPUT_WIDE || op == Opcode.SPUT_WIDE
            if (!op.setsRegister() || op == Opcode.CHECK_CAST || value in 0xb0..0xcf) {
                val kind = if (value in 0x0f..0x11) "return" else "operand"
                add(RegisterSite(pc, reg, if (wide) 2 else 1, kind, 0), false)
            }
            if (op.setsRegister()) {
                val width = if (wide) 2 else 1
                val site = when (op) {
                    Opcode.MOVE_RESULT, Opcode.MOVE_RESULT_WIDE, Opcode.MOVE_RESULT_OBJECT -> {
                        val expected = if (wide) 'J' else if (op == Opcode.MOVE_RESULT_OBJECT) 'L' else 'I'
                        val valid = result == expected && (pc !in blocks || incoming[pc]?.singleOrNull()?.kind == "fallthrough")
                        if (!valid) issues.add("unknown_result")
                        RegisterSite(pc, reg, width, "result", producer = previous.takeIf { valid }, unknown = !valid)
                    }
                    Opcode.MOVE_EXCEPTION -> {
                        val parents = incoming[pc].orEmpty()
                        val valid = pc != 0 && parents.isNotEmpty() && parents.all { it.kind == "exception" }
                        if (!valid) issues.add("unknown_exception")
                        RegisterSite(pc, reg, width, "exception", unknown = !valid)
                    }
                    else -> RegisterSite(pc, reg, width, "write")
                }
                add(site, true)
            }
        } else if (op.setsRegister()) throw FlowStop("unknown_opcode", pc)
        if (instruction is TwoRegisterInstruction) {
            val wide = when (value) {
                in 0x04..0x06, in 0x2f..0x31, 0x7d, 0x7e, 0x80, in 0x84..0x86, in 0x8a..0x8c,
                in 0x9b..0xa5, in 0xab..0xaf, in 0xbb..0xc2, in 0xcb..0xcf -> true
                else -> false
            }
            add(RegisterSite(pc, instruction.registerB, if (wide) 2 else 1, "operand", 1), false)
        }
        if (instruction is ThreeRegisterInstruction) {
            val wide = value in 0x2f..0x31 || value in 0x9b..0xa2 || value in 0xab..0xaf
            add(RegisterSite(pc, instruction.registerC, if (wide) 2 else 1, "operand", 2), false)
        }
        result = if (op.setsResult()) arguments(pc, instruction) else null
        previous = pc
    }

    private fun merge(old: IntArray, added: IntArray): IntArray {
        if (old === added) return old
        if (old.size > 1 || added.size > 1) charge(old.size * added.size)
        val extra = added.count { it !in old }
        if (extra == 0) return old
        if (old.size + extra > MAX_REACHING) throw FlowStop("reaching_limit")
        val joined = old.copyOf(old.size + extra)
        var at = old.size
        for (id in added) if (id !in old) joined[at++] = id
        return joined
    }

    private fun invalidateHalf(frame: Array<IntArray>, register: Int, pairStart: Int) {
        if (register !in frame.indices) return
        val ids = frame[register]
        fun overwritten(id: Int) = id != UNDEFINED && definitions[id].width == 2 && definitions[id].register == pairStart
        if (ids.none { overwritten(it) }) return
        val kept = IntArray(ids.size)
        kept[0] = UNDEFINED
        var n = 1
        for (id in ids) if (id != UNDEFINED && !overwritten(id)) kept[n++] = id
        frame[register] = kept.copyOf(n)
    }

    private fun applyWrite(pc: Int, frame: Array<IntArray>) {
        val ids = writes[pc] ?: return
        val site = definitions[ids[0]]
        val end = site.register + site.width
        invalidateHalf(frame, site.register - 1, site.register - 1)
        invalidateHalf(frame, end, end - 1)
        frame[site.register] = ids
        if (site.width == 2) frame[site.register + 1] = ids
    }

    private fun solve() {
        val queue = ArrayDeque<Int>()
        val queued = BooleanArray(length)
        fun offer(start: Int, frame: Array<IntArray>) {
            charge(words + 1)
            val current = entries[start]
            var changed = current == null
            if (current == null) entries[start] = frame.copyOf() else for (r in frame.indices) {
                val merged = merge(current[r], frame[r])
                if (merged !== current[r]) {
                    current[r] = merged
                    changed = true
                }
            }
            if (changed && !queued[start]) {
                queued[start] = true
                queue.addLast(start)
            }
        }
        val unset = intArrayOf(UNDEFINED)
        val initial = Array(words) { unset }
        for ((id, site) in definitions.withIndex()) {
            if (site.address != null) break
            val ids = intArrayOf(id)
            repeat(site.width) { initial[site.register + it] = ids }
        }
        offer(0, initial)
        while (queue.isNotEmpty()) {
            checkpoint()
            val start = queue.removeFirst()
            queued[start] = false
            val block = blocks.getValue(start)
            val frame = entries[start]!!.copyOf()
            var pc = start
            while (pc < block.end) {
                charge()
                val instruction = graph.instructions.getValue(pc)
                for (handler in graph.handlersAt(pc, instruction)) offer(handler.target, frame)
                applyWrite(pc, frame)
                pc += instruction.codeUnits
            }
            for (edge in outgoing[start].orEmpty()) if (edge.kind != "exception") offer(edge.to, frame)
        }
    }

    private fun link(use: RegisterSite, frame: Array<IntArray>) {
        val low = frame[use.register]
        val high = if (use.width == 2) frame[use.register + 1] else low
        if (low.size != high.size) use.unknown = true
        for (id in low) {
            if (id == UNDEFINED || id !in high) {
                use.unknown = true
                continue
            }
            val definition = definitions[id]
            if (use.kind != "argument_word" && (definition.register != use.register || definition.width != use.width)) {
                use.unknown = true
                continue
            }
            use.links.add(definition)
            if (definition.unknown) use.unknown = true
        }
        if (use.unknown) issues.add("unknown_source")
        use.ambiguous = use.unknown || use.links.size > 1
        for (definition in use.links) {
            if (definition.useCount++ < MAX_USE_PREVIEW) definition.links.add(use)
            if (use.ambiguous) definition.ambiguous = true
        }
        if (use.ambiguous) ambiguous = true
    }

    private fun collectLinks() {
        var index = 0
        for (block in graph.blocks) {
            val frame = entries[block.start] ?: continue
            checkpoint()
            var pc = block.start
            while (pc < block.end) {
                charge()
                while (index < uses.size && uses[index].address == pc) link(uses[index++], frame)
                applyWrite(pc, frame)
                pc += graph.instructions.getValue(pc).codeUnits
            }
        }
    }

    private fun RegisterSite.evidence(detail: Boolean = false): JsonObject = buildJsonObject {
        put("address", address)
        if (address != null) put("opcode", graph.instructions.getValue(address).opcode.toString())
        put("register", register)
        put("width", width)
        put("kind", kind)
        if (parameter != null) put("parameterIndex", parameter)
        if (operand != null) put("operand", operand)
        if (producer != null) {
            put("producerAddress", producer)
            put("producerOpcode", graph.instructions.getValue(producer).opcode.toString())
        }
        put("unknown", unknown)
        put("ambiguous", ambiguous)
        if (detail) {
            val read = operand != null
            put(if (read) "reachingDefinitions" else "uses", JsonArray(links.map { it.evidence() }))
            if (!read) {
                put("useCount", useCount)
                put("truncated", useCount > links.size)
            }
        }
    }

    fun resolve() {
        if (words > MAX_FRAME_WORDS || words * blocks.size > MAX_STATE_CELLS) throw FlowStop("state_limit")
        parameters()
        val reachable = BooleanArray(length)
        val pending = ArrayDeque<Int>()
        pending.addLast(0)
        while (pending.isNotEmpty()) {
            val start = pending.removeFirst()
            if (reachable[start]) continue
            reachable[start] = true
            reachableBlocks++
            charge()
            for (edge in outgoing[start].orEmpty()) pending.addLast(edge.to)
        }
        for (block in graph.blocks) {
            if (!reachable[block.start]) continue
            var pc = block.start
            if (previous < 0 || previous + graph.instructions.getValue(previous).codeUnits != pc) result = null
            while (pc < block.end) {
                charge()
                val instruction = graph.instructions.getValue(pc)
                decode(pc, instruction)
                pc += instruction.codeUnits
            }
        }
        solve()
        collectLinks()
    }

    fun analyze(request: ApkQuery, page: ApkPage) {
        resolve()
        val sites = if (request.section == "uses") uses else definitions
        for ((i, site) in sites.withIndex()) {
            if (i % 128 == 0) checkpoint()
            if (!site.matches(request)) continue
            if (site.useCount > site.links.size) issues.add("use_preview_limit")
            page.add { site.evidence(detail = true) }
        }
    }
}

internal fun ApkReport.dataFlow(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    if (request.expectedSha256 != sha256) throw ApkSourceChanged()
    val page = ApkPage(request)
    val issues = linkedSetOf<String>()
    var ambiguous = false
    var unknownWrites = false
    var stoppedAt: Int? = null
    var unreachableBlocks: Int? = null
    try {
        val graph = methodFlow(file, request, checkpoint) { throw FlowStop("unknown_opcode", it) }
        val flow = RegisterFlow(graph, checkpoint)
        flow.analyze(request, page)
        issues.addAll(flow.issues)
        unreachableBlocks = graph.blocks.size - flow.reachableBlocks
        ambiguous = flow.ambiguous || flow.unknownWrites
        unknownWrites = flow.unknownWrites
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (stop: FlowStop) {
        ambiguous = true
        issues.add(stop.reason)
        stoppedAt = stop.address
        unknownWrites = true
    } catch (_: ApkLimitExceeded) {
        ambiguous = true
        unknownWrites = true
        issues.add("analysis_limit")
    } catch (_: RuntimeException) {
        throw ApkDecodeFailed()
    }
    checkpoint()
    return buildJsonObject {
        put("sha256", sha256)
        put("dex", request.dex)
        put("className", request.className)
        put("methodIndex", request.methodIndex)
        put("section", request.section)
        put("addressUnit", "code_unit")
        put("scope", "reachable_registers")
        if (unreachableBlocks != null) put("unreachableBlocks", unreachableBlocks)
        put("offset", request.offset)
        put("matched", page.matched)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
        put("issues", JsonArray(issues.map { JsonPrimitive(it) }))
        if (stoppedAt != null) put("stoppedAt", stoppedAt)
        put("unknownWrites", unknownWrites)
        put("ambiguous", ambiguous)
        put("budgetReached", issues.any { it.endsWith("_limit") })
        put("analysisComplete", issues.isEmpty())
        put("complete", issues.isEmpty() && page.nextOffset == null)
    }
}
