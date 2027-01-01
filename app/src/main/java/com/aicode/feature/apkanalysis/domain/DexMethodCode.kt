package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer

private const val METHOD_CODE_STRING_BUDGET = 128 * 1024
private const val METHOD_CODE_MAX_LABEL = 256
private const val METHOD_CODE_PARAMETER_BUDGET = 4096
private const val METHOD_CODE_MAX_HANDLERS = 100_000
private const val METHOD_CODE_MAX_HANDLER_ENTRIES = 500_000

internal data class ApkMethodCode(
    val dex: String,
    val methodIndex: Int,
    val ownerClass: String,
    val name: String,
    val signature: String,
    val status: String,
    val registers: Int?,
    val ins: Int?,
    val outs: Int?,
    val tries: Int?,
    val instructionUnits: Long?,
    val debugInfoAvailable: Boolean?,
    val rawUnits: List<String>,
    val complete: Boolean,
    val note: String?,
    val instructions: DexInstructions? = null,
    val unitOffset: Int = 0,
) {
    val nextRawOffset get() = (unitOffset + rawUnits.size).takeIf { it < (instructionUnits ?: 0L) }
}

internal data class DexMethodCodeScan(val complete: Boolean, val code: ApkMethodCode?)

/** The same checked code_item boundaries are used for browsing and for reverse lookup. */
internal class DexCodeItem(
    private val data: ByteBuffer, private val start: Int, val size: Int,
    val registers: Int, val ins: Int, val outs: Int, val tries: Int, val hasDebugInfo: Boolean,
) {
    fun word(index: Int) = data.getShort(start + index * 2).toInt() and 0xffff
}

internal fun readMethodSleb(bytes: ByteBuffer, start: Int, end: Int): Pair<Long, Int>? {
    if (start < 0 || start >= end || end > bytes.limit()) return null
    var cursor = start
    var value = 0L
    repeat(5) { index ->
        if (cursor >= end) return null
        val byte = bytes[cursor++].toInt() and 0xff
        val shift = index * 7
        value = value or ((byte and 0x7f).toLong() shl shift)
        if (byte and 0x80 == 0) {
            if (index == 4 && byte and 0x78 != 0 && byte and 0x78 != 0x78) return null
            if (byte and 0x40 != 0) value = value or (-1L shl (shift + 7))
            return value to cursor
        }
    }
    return null
}

internal fun DexMethodTable.codeItem(
    offset: Int, checkpoint: () -> Unit, chargeHandlers: (Int) -> Boolean = { true },
): DexCodeItem? = codeItem(offset, checkpoint, dataEnd.toInt(), chargeHandlers)

internal fun DexMethodTable.codeItem(
    offset: Int, checkpoint: () -> Unit, end: Int, chargeHandlers: (Int) -> Boolean,
): DexCodeItem? {
    // The entire data section fits within the 48 MiB limit verified by DexMethodTable.open.
    if (end < dataStart || end > dataEnd) return null
    fun u16(at: Int) = bytes.getShort(at).toInt() and 0xffff
    if (offset % 4 != 0 || offset < dataStart || offset > end - 16) return null
    val registers = u16(offset)
    val ins = u16(offset + 2)
    val outs = u16(offset + 4)
    val tries = u16(offset + 6)
    val debug = bytes.getInt(offset + 8)
    val units = bytes.getInt(offset + 12)
    val start = offset + 16
    if (units !in 0..(end - start) / 2 || ins > registers) return null
    if (debug != 0 && (debug < dataStart || debug >= dataEnd)) return null
    val body = DexCodeItem(bytes, start, units, registers, ins, outs, tries, debug != 0)
    if (tries == 0) return body

    var triesStart = start + units * 2
    if (units % 2 != 0) {
        if (triesStart > end - 2 || u16(triesStart) != 0) return null
        triesStart += 2
    }
    val listStart = triesStart + tries * 8
    if (listStart >= end) return null
    var cursor = listStart
    fun uleb(): Long? {
        val (value, next) = readMethodUleb(bytes, cursor, end) ?: return null
        cursor = next
        return value
    }
    val count = uleb() ?: return null
    if (count !in 1L..METHOD_CODE_MAX_HANDLERS.toLong() || !chargeHandlers(count.toInt() + tries)) return null
    val handlerStarts = HashSet<Int>()
    var remaining = METHOD_CODE_MAX_HANDLER_ENTRIES
    repeat(count.toInt()) { i ->
        if (i % 256 == 0) checkpoint()
        handlerStarts.add(cursor - listStart)
        val (size, next) = readMethodSleb(bytes, cursor, end) ?: return null
        cursor = next
        val pairs = kotlin.math.abs(size)
        if (pairs > remaining || !chargeHandlers(pairs.toInt())) return null
        remaining -= pairs.toInt()
        repeat(pairs.toInt()) { j ->
            if (j % 256 == 0) checkpoint()
            if ((uleb() ?: return null) >= header.types || (uleb() ?: return null) >= units) return null
        }
        if (size <= 0L && (uleb() ?: return null) >= units) return null
    }
    var previousEnd = 0
    repeat(tries) { i ->
        if (i % 256 == 0) checkpoint()
        val at = triesStart + i * 8
        val address = bytes.getInt(at)
        val length = u16(at + 4)
        if (length == 0 || address < previousEnd || address > units - length) return null
        if (u16(at + 6) !in handlerStarts) return null
        previousEnd = address + length
    }
    return body
}

/** Reads one precisely selected DEX method definition and its bounded raw code_item units. */
internal fun readDexMethodCode(
    bytes: ByteArray,
    dexPath: String,
    methodIndex: Int,
    decodeInstructions: Boolean = false,
    checkpoint: () -> Unit = {},
): DexMethodCodeScan = readDexMethodCode(ByteBuffer.wrap(bytes), dexPath, methodIndex, decodeInstructions, 0, checkpoint)

internal fun readDexMethodCode(
    bytes: ByteBuffer, dexPath: String, methodIndex: Int, decodeInstructions: Boolean,
    unitOffset: Int, checkpoint: () -> Unit = {},
): DexMethodCodeScan {
    val unavailable = DexMethodCodeScan(false, null)
    val table = DexMethodTable.open(bytes, DexMethodBudget(charsRemaining = METHOD_CODE_STRING_BUDGET), checkpoint)
        ?: return unavailable
    table.parameterBudget = METHOD_CODE_PARAMETER_BUDGET
    table.chargeStringTerminator = true
    val selected = table.identity(methodIndex, requireClass = true) ?: return unavailable
    val definitions = table.collectDefinitions(withCode = true)
    if (!definitions.complete) return unavailable
    val offset = definitions.codeOffsets[methodIndex]
    if (offset < 0) return unavailable
    if (offset == 0) {
        if (unitOffset != 0) throw InvalidDexPosition()
        return DexMethodCodeScan(true, ApkMethodCode(
            dexPath, methodIndex, selected.ownerClass, selected.name, selected.signature, "no_code",
            registers = null, ins = null, outs = null, tries = null, instructionUnits = null,
            debugInfoAvailable = null, rawUnits = emptyList(), complete = true, note = null,
        ))
    }
    val body = table.codeItem(offset, checkpoint) ?: return unavailable
    if (unitOffset < 0 || (unitOffset > 0 && unitOffset >= body.size)) throw InvalidDexPosition()
    if (decodeInstructions && unitOffset != 0 && !isDexInstructionStart(unitOffset, table.header.version, body::word, checkpoint)) {
        throw InvalidDexPosition()
    }
    val previewCount = minOf(body.size - unitOffset, DEX_PREVIEW_UNITS)
    val rawValues = IntArray(previewCount) { index ->
        if (index % 256 == 0) checkpoint()
        body.word(unitOffset + index)
    }
    // Keep raw pool indices even when a name is unavailable. Never cache labels beyond this DEX.
    val labels = mutableMapOf<Pair<DexPool, Long>, DexReference>()
    fun resolvePool(pool: DexPool, index: Long): DexReference {
        val key = pool to index
        labels[key]?.let { return it }
        val method = if (pool == DexPool.METHOD) table.identity(index.toInt()) else null
        val label = when (pool) {
            DexPool.STRING -> table.dexString(index)
            DexPool.TYPE -> table.typeName(index)
            DexPool.FIELD -> table.fieldLabel(index)
            DexPool.METHOD -> method?.label
            DexPool.PROTO -> table.protoSignature(index)
            DexPool.CALL_SITE, DexPool.METHOD_HANDLE -> null
        }?.takeIf { text -> text.length <= (if (method != null) 2048 else METHOD_CODE_MAX_LABEL) && text.none { char ->
            char.isISOControl() || char in '\u2028'..'\u202e' || char in '\u2066'..'\u2069'
        } }
        return DexReference(pool, index, label, method?.takeIf { label != null }).also { labels[key] = it }
    }
    val instructions = if (decodeInstructions) {
        decodeDexWindow(rawValues, unitOffset, body.size.toLong(), body.registers, table.header.version, ::resolvePool, checkpoint)
    } else null
    val complete = unitOffset == 0 && body.size <= DEX_PREVIEW_UNITS
    return DexMethodCodeScan(complete, ApkMethodCode(
        dexPath, methodIndex, selected.ownerClass, selected.name, selected.signature, "available",
        body.registers, body.ins, body.outs, body.tries, body.size.toLong(), body.hasDebugInfo,
        rawValues.map { it.toString(16).padStart(4, '0') }, complete,
        note = if (unitOffset + previewCount < body.size) "raw_units_truncated" else null,
        instructions = instructions, unitOffset = unitOffset,
    ))
}
