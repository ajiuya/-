package com.aicode.feature.apkanalysis.domain

internal const val DEX_PREVIEW_UNITS = 512
internal data class DexReference(val pool: DexPool, val index: Long, val label: String?, val method: MethodIdentity? = null)
internal data class DexInstruction(
    val address: Int,
    val width: Int,
    val opcode: Int,
    val mnemonic: String,
    val operands: String,
    val target: Int? = null,
    val references: List<DexReference> = emptyList(),
) {
    val isPayload get() = opcode > 0xff
    val isCall get() = opcode in 0x6e..0x72 || opcode in 0x74..0x78 || opcode in 0xfa..0xfd
    val callee get() = references.firstOrNull()?.method
    val opcodeHex get() = opcode.toString(16).padStart(if (isPayload) 4 else 2, '0')
}

internal data class DexInstructions(val rows: List<DexInstruction>, val stopReason: String?, val unitOffset: Int = 0) {
    val decodedUnits = rows.lastOrNull()?.let { it.address + it.width - unitOffset } ?: 0
    val nextUnitOffset = (unitOffset + decodedUnits).takeIf { stopReason == "preview_limit" && decodedUnits > 0 }
    val complete get() = stopReason == null
    val referencesComplete = rows.all { row -> row.references.all { it.label != null } }
}

// pc, widths and absolute targets are relative to the start of insns, in 16-bit units.
// This is a linear preview, not a verifier of execution paths, types or method signatures.
internal fun decodeDexInstructions(
    words: IntArray,
    totalUnits: Long,
    registers: Int,
    version: String,
    resolve: (DexPool, Long) -> String? = { _, _ -> null },
    checkpoint: () -> Unit = {},
): DexInstructions {
    return decodeDexWindow(words, 0, totalUnits, registers, version,
        { pool, index -> DexReference(pool, index, resolve(pool, index)) }, checkpoint)
}

internal fun payloadUnits(first: Int, size: Int, count: Long): Long = when (first) {
    0x0100 -> 4L + 2L * size
    0x0200 -> 2L + 4L * size
    0x0300 -> if (size == 1 || size == 2 || size == 4 || size == 8) 4L + (count * size + 1) / 2 else -1L
    else -> -1L
}

// Return zero for unrecognized, misaligned or truncated items. Seeking and reverse lookup
// use identical boundaries, including when a single data payload spans several windows.
internal inline fun dexItemWidth(pc: Int, end: Int, version: String, first: Int, word: (Int) -> Int): Int {
    val op = first and 255
    if (op != 0 || first == 0) {
        val width = dexOpcode(op, version)?.format?.width ?: return 0
        return if (width <= end - pc) width else 0
    }
    if (pc % 2 != 0 || end - pc < (if (first == 0x0300) 4 else 2)) return 0
    val count = if (first == 0x0300) word(pc + 2).toLong() or (word(pc + 3).toLong() shl 16) else 0L
    val width = payloadUnits(first, word(pc + 1), count)
    return if (width > 0 && width <= end - pc) width.toInt() else 0
}

// A caller-supplied offset is not trusted to be a boundary. Walk widths without resolving labels,
// building strings, or treating the interiors of switch tables and arrays as instructions.
internal fun isDexInstructionStart(offset: Int, version: String, word: (Int) -> Int, checkpoint: () -> Unit): Boolean {
    var pc = 0
    var steps = 0
    while (pc < offset) {
        if (steps++ % 256 == 0) checkpoint()
        val width = dexItemWidth(pc, offset, version, word(pc), word)
        if (width == 0) return false
        pc += width
    }
    return pc == offset
}

internal fun decodeDexWindow(
    words: IntArray, base: Int, totalUnits: Long, registers: Int, version: String,
    resolve: (DexPool, Long) -> DexReference, checkpoint: () -> Unit,
): DexInstructions {
    if (base < 0 || words.size > DEX_PREVIEW_UNITS || words.size > totalUnits - base || registers !in 0..0xffff ||
        words.any { it !in 0..0xffff }) return DexInstructions(emptyList(), "invalid_input", base)
    if (totalUnits == 0L) return DexInstructions(emptyList(), "empty_code", base)
    val rows = ArrayList<DexInstruction>()
    var pc = 0
    var reason: String? = null
    while (pc < words.size) {
        checkpoint()
        val first = words[pc]
        val op = first and 0xff
        val remaining = words.size - pc
        val address = base + pc
        val row = if (op == 0 && first != 0) {
            // Payloads are opaque data. Validate length before advancing, never allocate by element count.
            if (first !in setOf(0x0100, 0x0200, 0x0300) || address % 2 != 0) {
                reason = "invalid_payload"
                break
            }
            val headerWidth = if (first == 0x0300) 4 else 2
            if (remaining < headerWidth) {
                reason = if (totalUnits - address >= headerWidth) "preview_limit" else "truncated_payload"
                break
            }
            val size = words[pc + 1]
            val count = if (first == 0x0300) words.intAt(pc + 2).toLong() and 0xffff_ffffL else 0L
            val width = payloadUnits(first, size, count)
            if (width < 0) {
                reason = "invalid_payload"
                break
            }
            if (width > totalUnits - address || width > Int.MAX_VALUE - address) {
                reason = "truncated_payload"
                break
            }
            // A single large payload may occupy more than one window. Emit its checked header once
            // at the start of a full window, then advance past the data without allocating its contents.
            if (width > remaining && (pc != 0 || remaining != DEX_PREVIEW_UNITS)) {
                reason = "preview_limit"
                break
            }
            val name = when (first) {
                0x0100 -> "packed-switch-payload"
                0x0200 -> "sparse-switch-payload"
                else -> "fill-array-data-payload"
            }
            val operands = if (first == 0x0300) "size=$count, elementWidth=$size" else "size=$size"
            DexInstruction(address, width.toInt(), first, name, operands)
        } else {
            val spec = dexOpcode(op, version)
            if (spec == null) {
                reason = "unsupported_opcode"
                break
            }
            if (spec.format.width > remaining) {
                reason = if (spec.format.width <= totalUnits - address) "preview_limit" else "truncated_instruction"
                break
            }
            val decoded = words.decodeRow(pc, address, op, spec, registers, resolve)
            if (decoded == null) {
                reason = "invalid_operands"
                break
            }
            decoded
        }
        rows.add(row)
        pc += row.width
    }
    // Forward references can only be checked against row boundaries after the linear pass.
    val starts = rows.associateBy { it.address }
    for ((index, row) in rows.withIndex()) {
        val target = row.target ?: continue
        val payload = when (row.opcode) {
            0x26 -> 0x0300
            0x2b -> 0x0100
            0x2c -> 0x0200
            else -> null
        }
        val destination = starts[target]
        val valid = when {
            target < 0 || target >= totalUnits -> false
            target == row.address && row.opcode != 0x2a -> false
            payload != null && target % 2 != 0 -> false
            target < base || target >= base + pc -> true // Outside this window only range/alignment are known.
            payload != null -> destination?.opcode == payload
            else -> destination != null && !destination.isPayload
        }
        if (!valid) return DexInstructions(rows.take(index), "invalid_target", base)
    }
    return DexInstructions(rows, reason ?: if (base + pc.toLong() < totalUnits) "preview_limit" else null, base)
}

private fun IntArray.intAt(i: Int) = this[i] or (this[i + 1] shl 16)

// https://source.android.com/docs/core/runtime/instruction-formats
internal fun IntArray.decodeRow(
    pc: Int, methodAddress: Int, op: Int, spec: DexOpcode, registers: Int, resolve: (DexPool, Long) -> DexReference,
): DexInstruction? {
    val width = spec.format.width
    val aa = this[pc] ushr 8
    val a = aa and 15
    val b = aa ushr 4
    val word = if (width >= 2) this[pc + 1] else 0
    val signed = word.toShort().toInt()
    val refs = mutableListOf<DexReference>()
    var target: Int? = null
    var valid = true
    fun reg(index: Int, slot: Int = 0): String {
        if (index + (if (wideOperand(op, slot)) 1 else 0) >= registers) valid = false
        return "v$index"
    }
    fun address(delta: Int): String {
        val absolute = methodAddress.toLong() + delta
        if (absolute !in 0..Int.MAX_VALUE.toLong()) valid = false
        target = absolute.toInt()
        return "0x${absolute.toString(16).padStart(4, '0')}"
    }
    fun ref(index: Long = word.toLong(), pool: DexPool = checkNotNull(spec.pool)): String {
        refs += resolve(pool, index)
        return "${pool.key}@$index"
    }
    fun invocation(args: String): String {
        val primary = ref()
        return if (width == 4) "$args, $primary, ${ref(this[pc + 3].toLong(), DexPool.PROTO)}" else "$args, $primary"
    }
    val operands = when (spec.format) {
        DexFormat.F10x -> if (aa == 0) "" else return null
        DexFormat.F12x -> "${reg(a)}, ${reg(b, 1)}"
        DexFormat.F11n -> "${reg(a)}, #${aa.toByte().toInt() shr 4}"
        DexFormat.F11x -> reg(aa)
        DexFormat.F10t -> address(aa.toByte().toInt())
        DexFormat.F20t -> if (aa == 0) address(signed) else return null
        DexFormat.F22x -> "${reg(aa)}, ${reg(word, 1)}"
        DexFormat.F21t -> "${reg(aa)}, ${address(signed)}"
        DexFormat.F21s -> "${reg(aa)}, #$signed"
        DexFormat.F21h -> "${reg(aa)}, #${signed.toLong() shl (if (op == 0x19) 48 else 16)}"
        DexFormat.F21c -> "${reg(aa)}, ${ref()}"
        DexFormat.F23x -> "${reg(aa)}, ${reg(word and 255, 1)}, ${reg(word ushr 8, 2)}"
        DexFormat.F22b -> "${reg(aa)}, ${reg(word and 255, 1)}, #${signed shr 8}"
        DexFormat.F22t -> "${reg(a)}, ${reg(b, 1)}, ${address(signed)}"
        DexFormat.F22s -> "${reg(a)}, ${reg(b, 1)}, #$signed"
        DexFormat.F22c -> "${reg(a)}, ${reg(b, 1)}, ${ref()}"
        DexFormat.F30t -> if (aa == 0) address(intAt(pc + 1)) else return null
        DexFormat.F32x -> if (aa == 0) "${reg(word)}, ${reg(this[pc + 2], 1)}" else return null
        DexFormat.F31i -> "${reg(aa)}, #${intAt(pc + 1)}"
        DexFormat.F31t -> "${reg(aa)}, ${address(intAt(pc + 1))}"
        DexFormat.F31c -> "${reg(aa)}, ${ref(intAt(pc + 1).toLong() and 0xffff_ffffL)}"
        DexFormat.F35c, DexFormat.F45cc -> {
            if (b > 5) return null
            val packed = this[pc + 2]
            invocation((0 until b).joinToString(", ", "{", "}") { i ->
                reg(if (i == 4) a else (packed ushr (4 * i)) and 15)
            })
        }
        DexFormat.F3rc, DexFormat.F4rcc -> {
            val start = this[pc + 2]
            if (aa != 0 && start + aa > registers) return null
            invocation(if (aa == 0) "{}" else "{v$start .. v${start + aa - 1}}")
        }
        DexFormat.F51l -> {
            val literal = (intAt(pc + 1).toLong() and 0xffff_ffffL) or (intAt(pc + 3).toLong() shl 32)
            "${reg(aa)}, #$literal"
        }
    }
    if (!valid) return null
    return DexInstruction(methodAddress, width, op, spec.mnemonic, operands, target, refs)
}

// Wide scalars consume adjacent registers. Long shifts take a single-word distance.
private fun wideOperand(op: Int, slot: Int) = when (op) {
    in 0x04..0x06, 0x7d, 0x7e, 0x80, 0x86, 0x8b, in 0xab..0xaf, in 0xcb..0xcf -> true
    0x0b, 0x10, in 0x16..0x19, 0x45, 0x4c, 0x53, 0x5a, 0x61, 0x68, 0x81, 0x83, 0x88, 0x89 -> slot == 0
    in 0x2f..0x31, 0x84, 0x85, 0x8a, 0x8c -> slot != 0
    in 0x9b..0xa5 -> op <= 0xa2 || slot != 2
    in 0xbb..0xc5 -> op <= 0xc2 || slot != 1
    else -> false
}
